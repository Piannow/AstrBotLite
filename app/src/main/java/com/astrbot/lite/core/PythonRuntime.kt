package com.astrbot.lite.core

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock

/**
 * AstrBot 市场 Python 插件的统一运行环境（Chaquopy，v15 API）。
 *
 * 设计（对应"给一个环境"的诉求）：
 * - 全部 AstrBot 市场 Python 插件共享**同一个常驻 CPython 解释器**（APK 内置）+ 共享 site-packages；
 * - 每个插件解压到 filesDir/apy/{id}/（保留原始 main.py / webui 资源，不转换）；
 * - 垫片 astralite_shim 导入各插件注册命令/hook，每条消息由垫片分发；
 * - 带 webui 的插件**不启动 http 服务**，App 端单独入口用 WebView 直读其本地资源（[pythonPluginWebRoot]）；
 * - 插件要求更高 AstrBot/astralcore 版本 → 垫片提供最小 API 面，降级为"命令可用、webui 不启动"。
 *
 * 线程模型：Chaquopy 解释器线程安全（GIL 在 native 层），首次 init 创建，之后各线程直接调用。
 */
object PythonRuntime {

    private var ctxRef: Context? = null
    private lateinit var apyDir: File

    /** 1.7.479：懒解压——未使用的插件只保留压缩包（省掉解压副本），目录在首次触发时才生成 */
    private lateinit var apyZipDir: File
    private val extractLock = Any()
    private val ready = AtomicBoolean(false)
    private val lock = java.util.concurrent.locks.ReentrantLock()

    /** App 启动时调一次（惰性创建解释器；失败仅记录，不阻断启动） */
    fun init(context: Context) {
        if (ready.get()) return
        val ctx = context.applicationContext
        ctxRef = ctx
        apyDir = File(ctx.filesDir, "apy").apply { mkdirs() }
        apyZipDir = File(ctx.filesDir, "apy_zip").apply { mkdirs() }
        // 释放垫片
        val shimDir = File(apyDir, "_shim").apply { mkdirs() }
        try {
            ctx.assets.open("apy/astralite_shim.py").bufferedReader().use { src ->
                File(shimDir, "astralite_shim.py").writeText(src.readText())
            }
        } catch (e: Exception) {
            Logs.err("释放 Python 垫片失败: ${e.message}")
        }
        // 1.7.426：释放兼容垫片包（curl_cffi / fitz / Cryptodome），
        // 让依赖原生库的插件能在本环境里跑起来（详见各垫片文件头注释）
        try {
            copyAssetTree(ctx, "apy/shims", shimDir)
        } catch (e: Exception) {
            Logs.warn("释放兼容垫片包失败: ${e.message}")
        }
        // 启动解释器（后台线程，避免阻塞主线程）
        Thread {
            lock.withLock {
                if (ready.get()) return@Thread
                try {
                    if (!Python.isStarted()) {
                        Python.start(AndroidPlatform(ctx))
                    }
                    val py = Python.getInstance()
                    // 把垫片目录加进 sys.path，让 astralite_shim 可被 import
                    val shimDir = File(apyDir, "_shim")
                    if (shimDir.exists()) {
                        py.getModule("sys")?.get("path")?.callAttr("insert", 0, shimDir.absolutePath)
                    }
                    // 1.7.479：禁止写 .pyc 缓存——插件 import 时不再生成 __pycache__
                    //（.pyc 通常是 .py 的 1.5~2 倍，装十几个插件能白占好几 MB）
                    try {
                        py.getModule("sys")?.put("dont_write_bytecode", true)
                    } catch (e: Exception) {
                        Logs.warn("关闭 pycache 写入失败: ${e.message}")
                    }
                    ready.set(true)
                    Logs.info("Python 统一环境就绪")
                } catch (e: Exception) {
                    Logs.err("Python 环境初始化失败: ${e.message}")
                }
            }
        }.start()
    }

    /** 环境是否就绪（UI 展示用） */
    fun isReady(): Boolean = ready.get()

    /** 递归把 assets 目录拷到私有目录（assets 里没有空目录，叶子即文件） */
    private fun copyAssetTree(ctx: Context, assetPath: String, target: File) {
        val children = ctx.assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            try {
                ctx.assets.open(assetPath).use { input ->
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out -> input.copyTo(out) }
                }
            } catch (_: Exception) {
            }
            return
        }
        target.mkdirs()
        for (name in children) {
            copyAssetTree(ctx, "$assetPath/$name", File(target, name))
        }
    }

    /**
     * 确保 Python 统一环境的 asyncio loop 处于可用状态（1.7.222 补丁 3）。
     * Android 后台冻结后，Chaquopy 的 loop 线程可能被挂起/冻结，
     * 导致后续 call_web_api / dispatch 调用时 loop 无响应或抛 "no current event loop"。
     * 此方法尝试唤醒/重建 loop，供 WebUI 健康检查失败时调用。
     */
    fun ensureShimLoop(): Boolean {
        if (!ready.get()) return false
        return try {
            val py = Python.getInstance()
            // 尝试在 Python 侧执行一个简单的协程任务，验证 loop 可用
            val fn = py.getModule("astralite_shim")?.get("ensure_loop_alive")
            if (fn == null) {
                Logs.warn("[PythonRuntime] 垫片缺 ensure_loop_alive，尝试直接运行简单协程")
                // 回退：直接运行一个简单协程测试 loop
                val loopTest = py.getModule("asyncio")?.get("get_event_loop")?.call()?.get("run_until_complete")
                if (loopTest != null) {
                    val sleepFn = py.getModule("asyncio")?.get("sleep")
                    if (sleepFn != null) {
                        val sleepTask = sleepFn.call(0.01)
                        if (sleepTask != null) loopTest.call(sleepTask)
                    }
                    return true
                }
                return false
            }
            val result = fn.call()?.toString()
            "true" == result
        } catch (e: Exception) {
            Logs.warn("[PythonRuntime] ensureShimLoop 失败: ${e.message}")
            false
        }
    }

    // ---------------- 插件安装 ----------------

    /**
     * 把 AstrBot 插件 zip（原始）装进统一 Python 目录。返回是否成功。
     *
     * 1.7.479 起分两种落盘方式（对插件行为无差别）：
     * - 含 Web 视图（views/pages/webui…）→ 立即解压：WebView 与离线 Web 转换必须读真实文件；
     * - 其余（纯命令/工具插件）→ **只保存压缩包**，首次被命令/工具/接口触发时才解压（懒解压），
     *   插件真正用起来之前不占解压副本的空间。
     *
     * onEntry(已解压条目, 总条目[-1 未知]) 供安装进度显示（1.7.87）
     */
    fun installZip(
        id: String,
        bytes: ByteArray,
        onEntry: ((Int, Int) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): Boolean {
        val dir = File(apyDir, id)
        val zipFile = File(apyZipDir, "$id.zip")
        synchronized(extractLock) {
            dir.deleteRecursively()
            zipFile.delete()
        }
        return try {
            if (hasWebView(bytes)) {
                val ok = extractZip(dir, bytes, onEntry, shouldCancel)
                if (ok) {
                    Logs.info("插件 $id 已解压（含 Web 视图，需真实文件）")
                    synchronized(extractLock) { zipFile.delete() }
                }
                ok
            } else {
                if (shouldCancel()) return false
                zipFile.parentFile?.mkdirs()
                zipFile.writeBytes(bytes)
                onEntry?.invoke(1, 1)
                Logs.info("插件 $id 已保存为压缩包（${bytes.size / 1024}KB），首次使用时解压省空间")
                true
            }
        } catch (ex: Exception) {
            Logs.err("Python 插件 $id 安装失败: ${ex.message}")
            false
        }
    }

    /** 1.7.479：懒解压——压缩包在、目录不在时解压一次，成功后删掉压缩包（不留双份） */
    fun ensureExtracted(id: String): Boolean {
        val dirName = try {
            aliasDir(id)
        } catch (_: Exception) {
            id
        }
        val dir = File(apyDir, dirName)
        if (dir.isDirectory) return true
        val zip = File(apyZipDir, "$dirName.zip")
        if (!zip.isFile) return false
        synchronized(extractLock) {
            if (dir.isDirectory) return true
            val bytes = try {
                zip.readBytes()
            } catch (_: Exception) {
                return false
            }
            val t0 = System.currentTimeMillis()
            val ok = extractZip(dir, bytes)
            if (ok) {
                zip.delete()
                Logs.info(
                    "插件 $dirName 首次使用，已解压（${bytes.size / 1024}KB，耗时 ${System.currentTimeMillis() - t0}ms）",
                )
            }
            return ok
        }
    }

    /** zip 内是否含 Web 视图目录（有则必须解压：WebView 只能读真实文件） */
    private fun hasWebView(bytes: ByteArray): Boolean = try {
        java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            var found = false
            var e = z.nextEntry
            while (e != null) {
                if (isWebViewPath(e.name)) {
                    found = true
                    break
                }
                e = z.nextEntry
            }
            found
        }
    } catch (_: Exception) {
        true // 解析异常按"含 Web 视图"处理，宁可多解压也别让 WebUI 白屏
    }

    /** 只看压缩包条目名判断有没有 Web 视图（不读数据，用于避免无谓解压） */
    private fun zipHasWebView(zip: File): Boolean = try {
        java.util.zip.ZipFile(zip).use { z ->
            val en = z.entries()
            var found = false
            while (en.hasMoreElements()) {
                if (isWebViewPath(en.nextElement().name)) {
                    found = true
                    break
                }
            }
            found
        }
    } catch (_: Exception) {
        true
    }

    private fun isWebViewPath(rawName: String): Boolean {
        val n = rawName.replace('\\', '/').lowercase()
        return n.startsWith("views/") || n.startsWith("pages/") || n.startsWith("webui/") ||
            n.startsWith("ui/") || n.startsWith("web/") ||
            n.contains("/views/") || n.contains("/pages/") || n.contains("/webui/")
    }

    /** 1.7.482：不再过滤 zip 内任何条目——完全保留插件包内容（含 pyc 缓存、README、LICENSE 等）。
     *  只保留 Zip Slip 越界防护（见 extractZip）与 zip 炸弹上限。 */

    /** 真正解压 zip 到 dir（含 zip 炸弹上限；完全保留包内条目），失败返回 false */
    private fun extractZip(
        dir: File,
        bytes: ByteArray,
        onEntry: ((Int, Int) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): Boolean {
        dir.deleteRecursively()
        dir.mkdirs()
        return try {
            // 先数条目总数（zip 目录可随机访问；失败则总进度用 -1 表示未知）
            val total = try {
                java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                    var c = 0
                    while (z.nextEntry != null) c++
                    c
                }
            } catch (_: Exception) {
                -1
            }
            val zis = java.util.zip.ZipInputStream(ByteArrayInputStream(bytes))
            var e = zis.nextEntry
            val base = dir.canonicalPath
            var count = 0
            var totalBytes = 0L

            // 逐级建目录；若旧版错误解压留下同名普通文件（如 views），先删掉
            fun ensureParents(relPath: String) {
                val parentRel = relPath.substringBeforeLast('/', "")
                if (parentRel.isBlank()) return
                var cur = dir
                for (part in parentRel.split('/')) {
                    if (part.isBlank()) continue
                    cur = File(cur, part)
                    if (cur.exists() && !cur.isDirectory) cur.delete()
                    cur.mkdirs()
                }
            }
            while (e != null) {
                if (shouldCancel()) {
                    try {
                        zis.close()
                    } catch (_: Exception) {}
                    return false
                }
                // 1.7.322：Windows 下 Compress-Archive 等工具会用反斜杠做 ZIP 分隔符，
                // ZipInputStream 不归一化 → 解压出名为 "插件目录\main.py" 的单文件，
                // 目录条目 "views\" 也会被当成文件（后续 views/probe/app.js 全部写失败）。
                // 必须在判断 isDirectory 之前统一按 / 处理。
                val entryName = e.name.replace('\\', '/')
                if (entryName.isEmpty()) {
                    // 根条目跳过
                } else if (e.isDirectory || entryName.endsWith("/")) {
                    File(dir, entryName).mkdirs()
                } else {
                    val f = File(dir, entryName)
                    val target = f.canonicalPath
                    if (target == base || target.startsWith(base + File.separator)) {
                        // 1.7.319：限制单文件与解压总量，防 zip 炸弹把磁盘/内存撑爆
                        val data = readEntryCapped(zis, MAX_ENTRY_BYTES)
                        totalBytes += data.size
                        if (totalBytes > MAX_TOTAL_BYTES) {
                            throw IllegalStateException("插件包解压后超过 ${MAX_TOTAL_BYTES / 1024 / 1024}MB 限制")
                        }
                        ensureParents(entryName)
                        f.writeBytes(data)
                    }
                }
                count++
                onEntry?.invoke(count, total)
                zis.closeEntry()
                e = zis.nextEntry
            }
            true
        } catch (ex: Exception) {
            Logs.err("Python 插件解压失败（${dir.name}）: ${ex.message}")
            false
        }
    }

    /** 1.7.319：单文件/解压总量上限（防恶意插件包 zip 炸弹） */
    private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024

    private fun readEntryCapped(zis: java.util.zip.ZipInputStream, cap: Long): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            total += n
            if (total > cap) throw IllegalStateException("插件包单文件超过 ${cap / 1024 / 1024}MB 限制")
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    fun uninstall(id: String) {
        val dirName = try {
            aliasDir(id)
        } catch (_: Exception) {
            id
        }
        File(apyDir, dirName).deleteRecursively()
        File(apyZipDir, "$dirName.zip").delete()
    }

    // ---------------- 插件 id → 安装目录别名 ----------------
    // 根因（1.7.81 实测日志）：转换器生成的 id（如 localimage_plugin 回退值）≠ installZip 的目录名
    // （entry.name，如 astrbot_plugin_get_px）→ webui 探测与垫片分发都在找不存在的目录。
    @Volatile
    private var aliases: Map<String, String>? = null

    private fun aliasMap(): Map<String, String> {
        aliases?.let { return it }
        synchronized(this) {
            aliases?.let { return it }
            val f = File(apyDir, "_aliases.json")
            val m = if (f.isFile) {
                try {
                    val o = JSONObject(f.readText())
                    val out = mutableMapOf<String, String>()
                    for (k in o.keys()) out[k] = o.optString(k)
                    out
                } catch (_: Exception) {
                    emptyMap()
                }
            } else {
                emptyMap()
            }
            aliases = m
            return m
        }
    }

    /** 登记 插件id → 安装目录名（安装时调用；同目录可被多个 id 引用） */
    fun putAlias(pluginId: String, dirName: String) {
        if (pluginId.isBlank() || dirName.isBlank() || pluginId == dirName) return
        val m = aliasMap().toMutableMap()
        if (m[pluginId] == dirName) return
        m[pluginId] = dirName
        try {
            File(apyDir, "_aliases.json").writeText(JSONObject(m as Map<*, *>).toString())
            aliases = m
            Logs.info("[WebUI] 登记插件目录别名：$pluginId → $dirName")
        } catch (e: Exception) {
            Logs.warn("[WebUI] 别名登记失败: ${e.message}")
        }
    }

    private fun aliasDir(id: String): String = aliasMap()[id] ?: id

    /** 插件 webui 资源目录（不启动 http 服务，App 内 WebView 直读）；无 webui 返回 null */
    fun pythonPluginWebRoot(id: String): File? {
        // 对齐 AstrBot 官方规范（docs/zh/dev/star/guides/plugin-pages.md）：
        // 只扫描 views/（兼容旧 pages/）下每个一级子目录的 index.html；webui/ui/web 为历史布局兼容
        val names = listOf("views", "pages", "webui", "ui", "web")
        fun resolve(base: File): File? {
            val dir = names.firstOrNull { File(base, it).isDirectory }?.let { File(base, it) } ?: return null
            if (File(dir, "index.html").isFile) return dir
            val subs = dir.listFiles()?.filter {
                it.isDirectory && File(it, "index.html").isFile && !it.name.startsWith(".")
            }.orEmpty()
            if (subs.size == 1) return subs[0]
            if (subs.size > 1) return dir // 多视图：返回根，由界面弹“选择视图”
            return null // 无可加载视图 → 不出按钮（诚实）
        }
        // 先按别名解析真实安装目录（id 可能是转换器回退值，与目录名不一致）
        // 1.7.479：懒解压的插件——压缩包里确实有 Web 视图才解压，纯命令插件不因打开菜单而占空间
        val dirName0 = aliasDir(id)
        if (!File(apyDir, dirName0).isDirectory) {
            val zip = File(apyZipDir, "$dirName0.zip")
            if (!zip.isFile || !zipHasWebView(zip)) return null
            ensureExtracted(id)
        }
        val d = File(apyDir, aliasDir(id))
        // ① 标准布局：apy/{id}/webui 等
        resolve(d)?.let { return it }
        // ② zip 带顶层目录（与垫片入口同样的回退）：apy/{id}/插件目录/webui 等
        val children = d.listFiles() ?: run {
            // 诊断（1.7.81）：目录整个不存在 → 多为“未装进 Python 环境 / id 与目录名不一致”
            if (!d.exists()) Logs.warn("[WebUI] $id 的 Python 目录不存在（apy/$id）：走③按 metadata 匹配，仍失败则需用「AstrBot 市场→安装到 Python 环境」重装")
            null
        }
        if (children != null) {
            for (c in children.sortedBy { it.name }) {
                if (!c.isDirectory || c.name.startsWith(".")) continue
                resolve(c)?.let { return it }
            }
        }
        // ③ 安装目录名与插件 id 不一致：扫 apy/* 按 metadata.yaml 的 name 匹配（含一层顶层目录）
        val all = apyDir.listFiles() ?: return null
        for (c in all) {
            if (!c.isDirectory || c.name.equals(id, true) || c.name.startsWith("_")) continue
            val metaFiles = listOf(File(c, "metadata.yaml")) +
                (c.listFiles()?.filter { it.isDirectory }?.map { File(it, "metadata.yaml") } ?: emptyList())
            val matched = metaFiles.firstOrNull { it.isFile && it.readText().contains(id) }
            if (matched != null) {
                Logs.info("[WebUI] $id 按 metadata 匹配到目录：${c.name}")
                resolve(c)?.let { return it }
                // resolve 从 c 出发；若 web 在更深层（metadata 所在层）再试 metadata 的父目录
                resolve(matched.parentFile)?.let { return it }
            }
        }
        Logs.info("[WebUI] $id 未找到 web 资源（已探测 webui/ui/web/pages，根目录与一层子目录、metadata 匹配均无）")
        return null
    }

    // ---------------- 消息分发 ----------------

    /** 插件在统一 Python 环境的根目录（按别名解析；不存在返回 null）。Web 转换/探测用 */
    fun pluginDir(id: String): File? = File(apyDir, aliasDir(id)).takeIf { it.isDirectory }

    /** AstrBot 数据根（<files>/astrbot_data）：data/skills、workspaces、plugin_data 都在这里 */
    fun astrBotDataRoot(): File? = ctxRef?.let { File(it.filesDir, "astrbot_data") }

    /** 判断某插件是否装进了 Python 环境（已解压目录，或待解压的压缩包） */
    fun hasPlugin(id: String): Boolean {
        val dirName = try {
            aliasDir(id)
        } catch (_: Exception) {
            id
        }
        return File(apyDir, dirName).exists() || File(apyZipDir, "$dirName.zip").isFile
    }

    /** 懒解压插件的压缩包文件（不存在返回 null）：安装备份/回滚用 */
    fun pluginZipFile(id: String): File? {
        val dirName = try {
            aliasDir(id)
        } catch (_: Exception) {
            id
        }
        return File(apyZipDir, "$dirName.zip").takeIf { it.isFile }
    }

    /** 压缩包存放目录（备份恢复时写回用） */
    fun zipHome(): File = apyZipDir

    /**
     * 1.7.482：懒解压插件（只有 zip、无真实目录）更新时，把旧的用户数据合并进新 zip 包内。
     * 逐条目原样复制新包内容（含 pyc/README 等，不做任何过滤），再从 dataDir 拷入"新包里不存在"的用户文件；
     * 目标为临时文件，成功后原子替换，失败保留原包。
     * @param id 插件 id（决定 apy_zip/{id}.zip）
     * @param dataDir 旧用户数据目录（backup/py 的整目录拷贝）
     * @return 是否实际写入了用户数据
     */
    fun mergeDataIntoZip(id: String, dataDir: File?): Boolean {
        val dirName = try {
            aliasDir(id)
        } catch (_: Exception) {
            id
        }
        val zip = File(apyZipDir, "$dirName.zip")
        if (!zip.isFile || dataDir == null || !dataDir.isDirectory) return false

        val existing = HashSet<String>()
        try {
            java.util.zip.ZipFile(zip).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) existing.add(en.nextElement().name.replace('\\', '/'))
            }
        } catch (_: Exception) {}
        val additions = ArrayList<Pair<String, File>>()
        fun walk(src: File, rel: String) {
            src.listFiles()?.forEach { f ->
                val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) walk(f, r)
                else if (f.isFile) {
                    val name = r.replace('\\', '/')
                    // 新包里已有的同名文件以新版本为准，不覆盖；也避免 ZipEntry 重复
                    if (!existing.contains(name)) additions.add(name to f)
                }
            }
        }
        walk(dataDir, "")
        if (additions.isEmpty()) return false

        val tmp = File(apyZipDir, ".$dirName.merge.${System.currentTimeMillis()}.zip")
        return try {
            java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { zis ->
                java.util.zip.ZipOutputStream(tmp.outputStream().buffered()).use { zos ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (!e.isDirectory) {
                            zos.putNextEntry(java.util.zip.ZipEntry(e.name))
                            zis.copyTo(zos)
                            zos.closeEntry()
                        }
                        e = zis.nextEntry
                    }
                    for ((name, f) in additions) {
                        zos.putNextEntry(java.util.zip.ZipEntry(name))
                        f.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                return false
            }
            zip.delete()
            if (!tmp.renameTo(zip)) {
                tmp.copyTo(zip, overwrite = true)
                tmp.delete()
            }
            Logs.info("[更新] 已把 $dirName 的 ${additions.size} 个用户数据文件合并回懒解压 zip")
            true
        } catch (ex: Exception) {
            Logs.warn("[更新] 合并 $dirName 用户数据进 zip 失败（新版本仍可用）: ${ex.message}")
            tmp.delete()
            false
        }
    }

    /** 已记过日志的导入失败（去重：同一 pid+原因只打一次，避免刷屏） */
    private val importErrorLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 把一条聊天文本交给 Python 垫片分发：
     * 1) 逐个 import 各已装插件 main.py（垫片内缓存，只导一次）注册其命令/hook；
     * 2) 垫片把文本按注册表分发到命中插件的 handler，返回 JSON {ok, reply|error}。
     * 1.7.55：把插件页保存的配置（key=value）随分发注入，插件内 context.get_plugin_config 可读；
     *         垫片报回的 import_errors 记入日志（市场插件触发失败时可据此定位，不再静默）。
     * @return 回复文本；null 表示无命中/未就绪（交给其他处理链）
     */
    /**
     * 1.7.322 富媒体 part：插件消息链/图片结果统一协议。
     * type = text/image/record/video/file；内容三选一 url/path/b64。
     */
    data class PyPart(
        val type: String,
        val text: String = "",
        val url: String = "",
        val path: String = "",
        val b64: String = "",
        val name: String = "",
    )

    /** 分发结果：文本回复 + 可选的按钮行 JSON（QQ keyboard rows）+ 富媒体 parts */
    data class PyDispatch(
        val reply: String?,
        val buttons: String?,
        val parts: List<PyPart> = emptyList(),
    )

    /** 解析垫片返回的 parts 数组（容错：字段缺失/类型不符直接跳过） */
    fun parseParts(arr: org.json.JSONArray?): List<PyPart> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<PyPart>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optString("type").lowercase()
            if (type !in listOf("text", "image", "record", "video", "file")) continue
            val part = PyPart(
                type = type,
                text = o.optString("text"),
                url = o.optString("url"),
                path = o.optString("path"),
                b64 = o.optString("b64"),
                name = o.optString("name"),
            )
            if (part.type == "text" && part.text.isEmpty()) continue
            if (part.type != "text" && part.url.isEmpty() && part.path.isEmpty() && part.b64.isEmpty()) continue
            out.add(part)
            if (out.size >= 20) break
        }
        return out
    }

    fun dispatch(
        pluginIds: List<String>,
        text: String,
        sessionKey: String,
        evJson: String = "",
    ): String? = dispatchEx(pluginIds, text, sessionKey, evJson)?.reply

    fun dispatchEx(pluginIds: List<String>, text: String, sessionKey: String, evJson: String = ""): PyDispatch? {
        if (!ready.get() || pluginIds.isEmpty()) return null
        return try {
            val py = Python.getInstance()
            val shimMod = py.getModule("astralite_shim") ?: throw IllegalStateException("垫片未加载")
            val dispatchFn = shimMod.get("dispatch") ?: throw IllegalStateException("垫片缺 dispatch")
            // 分发前把插件 id 映射为真实安装目录名（别名），垫片才能找到 main.py
            val mapped = pluginIds.map { aliasDir(it) }.distinct()
            // 1.7.479：懒解压——被触发的插件若只有压缩包，这里先解压一次
            mapped.forEach { ensureExtracted(it) }
            val idsJson = JSONArray().apply { mapped.forEach { put(it) } }.toString()
            // 各插件的配置（plugin.json config → {key: value}），注入垫片 context.config
            val cfgJson = JSONObject()
            for (pid in pluginIds) {
                val m = PluginManager.configMap(pid)
                if (m.isNotEmpty()) cfgJson.put(pid, JSONObject(m))
            }
            // 1.7.314：第 5 参传事件上下文（发送者/群/消息 id），插件 get_sender_id 等才有真实值
            val out = dispatchFn.call(idsJson, text, sessionKey, cfgJson.toString(), evJson)
            val outStr = consumeLogs(out.toString())
            if (outStr.isBlank()) return null
            val o = JSONObject(outStr)
            // 垫片报回的导入失败：记日志（每个 pid+原因只记一次），便于定位“市场插件无法触发”
            o.optJSONObject("import_errors")?.let { ie ->
                for (k in ie.keys()) {
                    val msg = ie.optString(k).take(160)
                    if (msg.isNotBlank() && importErrorLogged.add("$k|$msg")) {
                        Logs.warn("[Python] 插件 $k 导入失败: $msg")
                    }
                }
            }
            val buttons = o.optJSONArray("buttons")?.toString()
            val parts = parseParts(o.optJSONArray("parts"))
            if (o.optString("ok") == "true") {
                val reply = o.optString("reply").takeIf { it.isNotEmpty() }
                if (reply != null || buttons != null || parts.isNotEmpty()) {
                    PyDispatch(reply, buttons, parts)
                } else {
                    null
                }
            } else if (o.optString("error").isNotBlank()) {
                PyDispatch("插件执行失败：${o.optString("error").take(160)}", null)
            } else {
                null
            }
        } catch (e: Exception) {
            Logs.err("Python 插件分发异常: ${e.message}")
            PyDispatch("插件执行异常：${e.message?.take(120)}", null)
        }
    }

    /** 按钮点击回调分发：返回文本 + 新按钮，格式与 dispatchEx 一致 */
    fun handleButtonInteraction(pluginIds: List<String>, payloadJson: String): PyDispatch? {
        if (!ready.get() || pluginIds.isEmpty()) return null
        return try {
            val py = Python.getInstance()
            val shimMod = py.getModule("astralite_shim") ?: return null
            val fn = shimMod.get("handle_button_interaction") ?: return null
            val mapped = pluginIds.map { aliasDir(it) }.distinct()
            mapped.forEach { ensureExtracted(it) }
            val idsJson = JSONArray().apply { mapped.forEach { put(it) } }.toString()
            val out = fn.call(idsJson, payloadJson)
            val o = JSONObject(consumeLogs(out.toString()))
            o.optJSONObject("import_errors")?.let { ie ->
                for (k in ie.keys()) Logs.warn("[Python] 按钮回调插件 $k 导入失败: ${ie.optString(k).take(160)}")
            }
            val buttons = o.optJSONArray("buttons")?.toString()
            val parts = parseParts(o.optJSONArray("parts"))
            val reply = o.optString("reply").takeIf { it.isNotEmpty() }
            if (reply != null || buttons != null || parts.isNotEmpty()) {
                PyDispatch(reply, buttons, parts)
            } else {
                null
            }
        } catch (e: Exception) {
            Logs.warn("[按钮] 回调分发异常: ${e.message}")
            null
        }
    }

    /**
     * 插件 Web API 调用（1.7.87：PluginWebUiActivity 的 JS 桥入口）。
     * 同步返回桥接线格式 JSON：{ok:"true",payload,status} / {ok:"false",error}。
     * 在独立线程执行 + 15s 超时，避免 JavaBridge 线程被慢插件接口拖死。
     *
     * 1.7.207 修复「过久了网页打不开 + 闪退」：
     * 旧版每次调用 `Thread { ... }.start()` 新建一条**非守护**线程；Python 侧一旦卡住
     * （插件网络无超时 / GIL 被占），超时只会让调用方返回错误，那条线程永远不退出。
     * 页面每轮询一次就漏一个线程 → 线程数随时长线性增长（实测 40 次超时 = 40 条遗留）
     * → 最终 pthread_create 失败，所有新请求都建不出线程（网页彻底打不开），
     * 随后进程被 OOM 杀死（闪退）。现改为**固定守护池 + 卡死熔断**：
     * 池大小固定，超时只记账不新增线程；累计卡死达上限即整体熔断，后续调用秒回错误，
     * 不再堆积线程，也不再让页面无限等待。
     */
    fun callWebApi(
        pluginIds: List<String>,
        method: String,
        path: String,
        queryJson: String,
        bodyJson: String,
        configsJson: String = "{}",
    ): String {
        fun err(msg: String) = """{"ok":"false","error":${JSONObject.quote(msg)}}"""
        if (!ready.get()) return err("Python 环境未就绪")
        if (pluginIds.isEmpty()) return err("未指定插件")
        // 熔断：桥接已被证明卡死过多次，别再往里塞任务（否则页面每个请求都要等满 15s）
        if (bridgeStuck.get() >= BRIDGE_MAX_STUCK) {
            return err("Python 桥接卡死已达上限（插件接口无响应），请到设置页重启应用")
        }
        return submitBridge(BRIDGE_TIMEOUT_SEC) {
            try {
                val py = Python.getInstance()
                val fn = py.getModule("astralite_shim")?.get("call_web_api")
                    ?: return@submitBridge err("垫片缺 call_web_api")
                // 1.7.89 修复：与 dispatch 同款别名映射——转换插件 id 常为 converted_plugin
                // 等兜底值 ≠ 安装目录名；不映射则垫片查不到目录 → 注册表空 → 页面按钮全 404
                val ids = JSONArray().apply { pluginIds.distinct().forEach { put(aliasDir(it)) } }.toString()
                // 1.7.479：懒解压——WebUI 接口调用时先把压缩包解开
                pluginIds.distinct().forEach { ensureExtracted(it) }
                val out = fn.call(ids, method, path, queryJson, bodyJson, configsJson)
                val outStr = consumeLogs(out?.toString() ?: err("插件接口空响应"))
                // 可观测性（1.7.90）：垫片报回的 import 失败必须落日志——真机"页面点了没反应"
                // 的根因（缺第三方包等）此前只藏在 JS Promise 里，用户与排查都看不到
                try {
                    val o = JSONObject(outStr)
                    o.optJSONObject("import_errors")?.let { ie ->
                        // 1.7.296：不再 take(300)——旧版把异常类名/消息砍光只剩 importlib 内部帧，无法排障
                        for (k in ie.keys()) Logs.warn("[Web桥] 插件 $k 导入失败: ${ie.optString(k).take(1500)}")
                    }
                    if (o.optString("ok") != "true") {
                        Logs.warn("[Web桥] $method $path 失败: ${o.optString("error").take(200)}")
                    }
                } catch (_: Exception) {
                }
                outStr
            } catch (e: Exception) {
                err("插件接口异常：${e.message?.take(160) ?: "unknown"}")
            }
        } ?: err("插件接口超时（${BRIDGE_TIMEOUT_SEC} 秒）")
    }

    /**
     * 1.7.322：SSE 流拉取。LocalWebServer 在独立线程循环调用，每次最多阻塞 timeoutSec；
     * 返回 {"kind":"chunk","text":...}/{"kind":"keepalive"}/{"kind":"end"}/{"kind":"error"}。
     */
    fun pullWebStream(handleId: String, timeoutSec: Double = 8.0): String? {
        if (!ready.get() || handleId.isBlank()) return null
        return try {
            val fn = Python.getInstance().getModule("astralite_shim")?.get("pull_web_stream")
                ?: return null
            consumeLogs(fn.call(handleId, timeoutSec)?.toString() ?: "")
        } catch (e: Exception) {
            Logs.warn("[SSE] 拉取失败: ${e.message}")
            null
        }
    }

    /** 1.7.322：客户端断开/流结束，通知 Python 取消 async generator。 */
    fun closeWebStream(handleId: String) {
        if (!ready.get() || handleId.isBlank()) return
        try {
            Python.getInstance().getModule("astralite_shim")?.get("close_web_stream")?.call(handleId)
        } catch (_: Exception) {
        }
    }

    // ---------------- Python 桥接执行器（1.7.207） ----------------
    /** 桥接线程池大小：固定值，绝不随调用次数增长 */
    private const val BRIDGE_THREADS = 3

    /** 单次桥接超时（秒） */
    private const val BRIDGE_TIMEOUT_SEC = 15L

    /** LLM hook 超时（秒）：与旧版一致，失败静默保持原回复 */
    private const val HOOK_TIMEOUT_SEC = 10L

    /** 累计卡死次数上限：达到即熔断，避免页面每个请求都等满超时 */
    private const val BRIDGE_MAX_STUCK = 6

    private val bridgeStuck = java.util.concurrent.atomic.AtomicInteger(0)

    /** 固定守护线程池：卡住的任务只占住固定名额，不会越堆越多 */
    private val bridgePool: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newFixedThreadPool(BRIDGE_THREADS) { r ->
            Thread(r, "py-bridge").apply { isDaemon = true }
        }

    /** 提交一次桥接调用并等待；超时/拒绝返回 null（调用方补错误文案），成功则清零卡死计数 */
    private fun <T> submitBridge(timeoutSec: Long, body: () -> T): T? {
        val future = try {
            bridgePool.submit(java.util.concurrent.Callable { body() })
        } catch (e: Exception) {
            Logs.err("[Py桥] 提交失败（池已关闭）: ${e.message}")
            return null
        }
        return try {
            val v = future.get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            if (bridgeStuck.get() > 0) {
                bridgeStuck.set(0) // 一次成功即证明桥还活着，解除熔断
                Logs.info("[Py桥] 已恢复正常，卡死计数清零")
            }
            v
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            val n = bridgeStuck.incrementAndGet()
            Logs.err("[Py桥] 调用超时 ${timeoutSec}s（累计卡死 $n/$BRIDGE_MAX_STUCK，池=$BRIDGE_THREADS）")
            if (n >= BRIDGE_MAX_STUCK) {
                Logs.err("[Py桥] 已熔断：后续插件网页请求将立即返回错误，请重启应用恢复")
            }
            null
        } catch (e: Exception) {
            Logs.warn("[Py桥] 调用异常: ${e.message}")
            null
        }
    }

    /**
     * 1.7.105 日志桥：垫片/插件的 print 输出随响应回传的 "logs" 数组 → 落到 App 日志并从响应剥离。
     * 没有它，设备侧 [GetPx]/[lifecycle] 等插件日志只进 logcat，App 查看器全黑盒。
     */
    private fun consumeLogs(outStr: String): String {
        return try {
            val o = JSONObject(outStr)
            val logs = o.optJSONArray("logs") ?: return outStr
            for (i in 0 until logs.length()) {
                Logs.info("[Py] ${logs.optString(i)}")
            }
            o.remove("logs")
            o.toString()
        } catch (_: Exception) {
            outStr
        }
    }

    /**
     * 同步 Lite AI 池配置到垫片（1.7.88）：插件 context.llm_generate 据此直连
     * OpenAI 兼容接口。对话前调用一次，配置改动即时生效（幂等、轻量）。
     */
    fun syncAiBridge() {
        if (!ready.get()) return
        try {
            val cfg = AiPool.bridgeChatConfig().toString()
            Python.getInstance().getModule("astralite_shim")?.get("set_ai_bridge")?.call(cfg)
        } catch (e: Exception) {
            Logs.warn("[LLM桥] 注入 AI 配置失败: ${e.message}")
        }
    }

    /** 插件通过 @filter.llm_tool 注册的工具（1.7.323） */
    data class PyTool(val name: String, val description: String, val parametersJson: String)

    /** 读取插件注册的 LLM 工具 schema（先确保 ids 对应插件已导入，注册表才非空） */
    fun listPluginTools(pluginIds: List<String>): List<PyTool> {
        if (!ready.get() || pluginIds.isEmpty()) return emptyList()
        val ids = JSONArray().apply { pluginIds.forEach { put(it) } }.toString()
        return submitBridge(12L) {
            try {
                // 1.7.479：懒解压——读取工具列表会 import 插件，先把压缩包解开
                pluginIds.forEach { ensureExtracted(it) }
                val fn = Python.getInstance().getModule("astralite_shim")?.get("list_llm_tools_json")
                    ?: return@submitBridge null
                val arr = JSONArray(fn.call(ids)?.toString() ?: "[]")
                val out = mutableListOf<PyTool>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val n = o.optString("name").trim()
                    if (n.isBlank()) continue
                    out.add(
                        PyTool(
                            n,
                            o.optString("description"),
                            o.optJSONObject("parameters")?.toString()
                                ?: "{\"type\":\"object\",\"properties\":{}}",
                        ),
                    )
                }
                out
            } catch (e: Exception) {
                Logs.warn("[插件工具] 读取工具列表失败: ${e.message}")
                null
            }
        } ?: emptyList()
    }

    /** 执行插件注册的 LLM 工具；返回给模型看的文本（失败返回 ❌ 文案） */
    fun callPluginTool(name: String, argsJson: String): String? {
        if (!ready.get()) return null
        return submitBridge(30L) {
            try {
                val fn = Python.getInstance().getModule("astralite_shim")?.get("call_llm_tool")
                    ?: return@submitBridge null
                val text = consumeLogs(fn.call(name, argsJson)?.toString() ?: return@submitBridge null)
                val o = JSONObject(text)
                if (o.optString("ok") == "true") {
                    o.optString("result")
                } else {
                    "❌ 工具执行失败：${o.optString("error").take(300)}"
                }
            } catch (e: Exception) {
                Logs.warn("[插件工具] $name 执行失败: ${e.message}")
                null
            }
        }
    }

    /**
     * hook 通道（1.7.88）：对已装 Python 插件跑 kind（on_llm_request / on_llm_response）钩子。
     * payloadJson 形态见垫片 run_plugin_hooks；返回改写后的完整 JSON，失败/超时返回 null（调用方保持原样）。
     */
    fun runLlmHooks(kind: String, payloadJson: String): String? {
        if (!ready.get()) return null
        // 1.7.480：hook 执行依赖 shim 从真实目录 import 插件；懒解压插件首次触发 hook 时先落盘，
        //  静态展示（hooksOf/skillsOf）仍只读 zip，不因查看插件信息而解压。
        try {
            val ids = org.json.JSONObject(payloadJson).optJSONArray("ids")
            if (ids != null) for (i in 0 until ids.length()) ensureExtracted(ids.optString(i))
        } catch (_: Exception) {}
        // 1.7.207：同款有界池，避免旧版“每次 hook 新建非守护线程”在长会话里累积
        if (bridgeStuck.get() >= BRIDGE_MAX_STUCK) return null
        return submitBridge(HOOK_TIMEOUT_SEC) {
            try {
                val fn = Python.getInstance().getModule("astralite_shim")?.get("run_plugin_hooks")
                    ?: return@submitBridge null
                fn.call(kind, payloadJson)?.toString()
            } catch (e: Exception) {
                null
            }
        }
    }

    /** 环境自检（UI 展示：Python 版本 + 就绪状态） */
    fun envInfo(): String = if (ready.get()) {
        "Python 统一环境已就绪（AstrBot 市场插件共享 site-packages）"
    } else {
        "Python 环境初始化中或不可用，请重启 App 后再试"
    }
}
