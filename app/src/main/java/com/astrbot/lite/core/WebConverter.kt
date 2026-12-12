package com.astrbot.lite.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Web 离线转换（1.7.87）：AstrBot 插件安装进 Python 环境后，若检测到 web 视图，
 * 执行一次转换——把 HTML/CSS 里的 https 外链（CDN 脚本/样式/字体/图片）下载缓存到
 * `apy/{id}/_web_cache/`，生成 manifest.json 映射；WebView 加载时按 manifest 把外链
 * 重写为本地虚拟路径 → 页面完全离线、可交互（不依赖 https 网络）。
 *
 * 1.7.405：**Web 适配改为转换期产物**——转换时在 `_web_cache/adapted/` 下生成适配后的页面副本
 * （viewport 统一 device-width、注入窄屏防溢出样式、去触摸焦点环、外链改本地路径），
 * 插件原文件一律不动；WebView 优先读取适配副本。运行时 inject 只保留动态部分
 * （模块转译加载器、bridge 注入、DPad 导航）。
 *
 * 容量控制（用户要求"别太离谱"）：
 *  - 单文件 ≤ 2MB、累计总量 ≤ 12MB、外链候选 ≤ 40 个、HTML/CSS 扫描文件 ≤ 60 个；
 *  - 只存"映射清单 + 下载的资源 + 适配副本"，不复制页面原文件、不改原文件；
 *  - 下载失败静默跳过（页面对应功能降级，安装不失败）。
 */
object WebConverter {

    const val CACHE_DIR = "_web_cache"

    /** 转换期生成的适配页面副本目录（相对插件根） */
    const val ADAPT_DIR = "adapted"

    /** 适配代数：适配样式表内容变化时 +1，旧版适配副本会被判定过期并自动重建 */
    const val ADAPT_VERSION = "2"

    /** 适配标记：页面已由转换链路适配，运行时不再重复注入静态样式 */
    const val ADAPT_MARKER = "<!--astrlite-web-adapted:2-->"

    /**
     * 触屏基础 CSS（1.7.422，按 mobile-native 基线；转换期烘焙与运行时兜底共用同一份，避免两处漂移）：
     * ① 去浏览器接口痕迹：点按高亮、横屏字体膨胀、整页橡皮筋/下拉刷新；
     * ② 控件 touch-action 消除「等双击缩放」造成的点击延迟；
     * ③ 控件禁止选中/长按弹菜单——本 App 用长按持续滚动页面，选中按钮文字会打断滚动；
     * ④ 既然去掉了系统点按高亮，就必须补 :active 按压反馈，否则按下毫无反馈。
     * 刻意不做：input 16px（iOS 才自动放大输入框，Android WebView 无此行为，强改会破坏插件字号）；
     * 100dvh（WebView 内没有地址栏，视口高度就是可视区）；viewport-fit（需配套安全区布局才有意义）。
     */
    const val ADAPT_CSS = "html{-webkit-text-size-adjust:100%;-webkit-tap-highlight-color:transparent;overscroll-behavior:none;}" +
        "body{overscroll-behavior:none;}" +
        "*:focus{outline:none!important;}" +
        "button:focus,a:focus,[tabindex]:focus{outline:none!important;}" +
        "button,a,[role=button],[role=tab],[role=menuitem],input,select,textarea,label{touch-action:manipulation;}" +
        "button,[role=button],[role=tab],[role=menuitem],.btn{-webkit-user-select:none;user-select:none;-webkit-touch-callout:none;}" +
        "@media (pointer:coarse){button:active,[role=button]:active,a:active{filter:brightness(.9);}}" +
        "@media (max-width:600px){html,body{max-width:100%!important;overflow-x:hidden!important;}" +
        "img,video{max-width:100%!important;height:auto!important;}" +
        "table{max-width:100%!important;display:block;overflow-x:auto!important;}}"

    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 12L * 1024 * 1024
    private const val MAX_CANDIDATES = 40
    private const val MAX_SCAN_FILES = 60

    /** 常见前端 CDN（jsDelivr/unpkg/cdnjs/BootCDN/静态文件/Google Fonts/npmmirror） */
    private val CDN_HOSTS = listOf(
        "cdn.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net",
        "unpkg.com", "cdnjs.cloudflare.com", "cdn.bootcdn.net", "cdn.bootcss.com",
        "staticfile.org", "fonts.googleapis.com", "fonts.gstatic.com",
        "registry.npmmirror.com", "lf-cdn.com", "lf6-cdn.com", "lf3-cdn.com",
        "lf24-cdn.com", "npm.elemecdn.com", "cdn.staticfile.org", "ajax.googleapis.com",
    )

    private val RES_EXT = Regex(
        """\.(js|mjs|css|woff2?|ttf|eot|otf|svg|png|jpe?g|gif|webp|ico|mp3|mp4)(\?|#|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_SRC = Regex("""(?:src|href|data-src|poster)\s*=\s*["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val CSS_URL = Regex("""url\(\s*["']?(https?://[^"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)

    private val http by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** web 视图根探测：优先带 index.html 的目录（与 PythonRuntime.pythonPluginWebRoot 对齐），
     *  避免插件同时存在 views/ 与 pages/ 时选错目录、导致适配产物与 WebView 实际打开的页面不一致。
     *  适配副本统一键控为「插件根相对路径」（_web_cache/adapted/{webRoot相对段}/{页面相对webRoot路径}），
     *  与 LocalWebServer.serveStatic 的 readAdapted(root, relFinal) 完全同基准。 */
    private fun findWebRoot(apyDir: File): File? {
        // 必须与 PythonRuntime.pythonPluginWebRoot 的 resolve() 逐行一致：
        // ① 只取第一个存在的命名目录；② index.html 直在则返回该目录；
        // ③ 恰有一个子目录含 index.html → 返回**子目录**（如 pages/陪伴小屋）；
        // ④ 多个子目录 → 返回父目录（由 UI 弹"选择视图"）。
        // 1.7.407 修复：旧版 hasIndexDeep 返回的是父目录（pages），与 WebView 实际打开的
        // pages/陪伴小屋 不一致，导致适配副本写错层级、安装期产物读不到。
        val names = listOf("views", "pages", "webui", "ui", "web")
        fun resolve(base: File): File? {
            val dir = names.firstOrNull { File(base, it).isDirectory }?.let { File(base, it) } ?: return null
            if (File(dir, "index.html").isFile) return dir
            val subs = dir.listFiles()?.filter {
                it.isDirectory && File(it, "index.html").isFile && !it.name.startsWith(".")
            }.orEmpty()
            if (subs.size == 1) return subs[0]
            if (subs.size > 1) return dir
            return null
        }
        resolve(apyDir)?.let { return it }
        // zip 带顶层目录的回退：一层子目录内（与 pythonPluginWebRoot ② 一致）
        apyDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name }
            ?.forEach { c -> resolve(c)?.let { return it } }
        return null
    }

    private fun shortSha1(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }.take(12)
    }

    private fun extOf(url: String): String {
        val path = url.substringBefore('#').substringBefore('?')
        val e = path.substringAfterLast('.', "")
        return if (e.length in 1..5 && e.all { it.isLetterOrDigit() }) ".$e" else ".bin"
    }

    private fun isCandidate(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (RES_EXT.containsMatchIn(url)) return true
        val host = try {
            java.net.URI(url).host?.lowercase() ?: return false
        } catch (_: Exception) {
            return false
        }
        return CDN_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * 安装链路调用：探测 web + 离线化外链。
     * @param apyDir 插件在 Python 环境的根目录（filesDir/apy/{id}）
     * @param onProgress (阶段文案, 已完成, 总数) —— 驱动安装进度条
     * @return null = 无 web 视图；否则返回转换元数据（写入 _web_cache/manifest.json）
     */
    fun convert(apyDir: File, onProgress: (String, Int, Int) -> Unit): JSONObject? {
        val webRoot = findWebRoot(apyDir) ?: return null
        if (!webRoot.isDirectory) return null

        // ① 页面清单（容量极小，几十字节）
        val pages = mutableListOf<String>()
        if (File(webRoot, "index.html").isFile) pages.add(".")
        webRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?.forEach { if (File(it, "index.html").isFile) pages.add(it.name) }

        // ② 扫描 HTML/CSS 提取 https 外链（文件数与候选数都封顶）
        val candidates = LinkedHashSet<String>()
        val scan = mutableListOf<File>()
        fun collectHtml(dir: File) {
            if (scan.size >= MAX_SCAN_FILES) return
            dir.listFiles()?.forEach { f ->
                if (scan.size >= MAX_SCAN_FILES) return@forEach
                when {
                    f.isDirectory && !f.name.startsWith(".") -> collectHtml(f)
                    f.isFile && (f.name.endsWith(".html", true) || f.name.endsWith(".htm", true)) -> scan.add(f)
                }
            }
        }
        collectHtml(webRoot)
        webRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".css", true) }
            .take(MAX_SCAN_FILES).forEach { scan.add(it) }
        for (f in scan.take(MAX_SCAN_FILES)) {
            try {
                val text = f.readText(Charsets.UTF_8)
                if (f.name.endsWith(".css", true)) {
                    CSS_URL.findAll(text).forEach { m -> if (isCandidate(m.groupValues[1])) candidates.add(m.groupValues[1]) }
                } else {
                    HTML_SRC.findAll(text).forEach { m -> if (isCandidate(m.groupValues[1])) candidates.add(m.groupValues[1]) }
                }
            } catch (_: Exception) {
            }
            if (candidates.size >= MAX_CANDIDATES) break
        }
        val urls = candidates.take(MAX_CANDIDATES).toList()
        if (urls.isEmpty()) {
            // 无外链：仍写空 manifest（标记"已转换完成"），并返回页面清单
            val adapted = adaptPages(apyDir, webRoot, emptyMap())
            Logs.info("[Web转换] ${apyDir.name}：检测到 Web 视图，适配 $adapted 个页面（无外链，无需离线化）")
            val meta = JSONObject()
                .put("pages", JSONArray(pages))
                .put("adapted", adapted)
                .put("offline", JSONObject().put("ok", 0).put("total", 0))
            writeManifest(apyDir, emptyMap(), meta)
            onProgress("Web 转换完成（适配 $adapted 个页面，无需下载离线资源）", 1, 1)
            return meta
        }

        // ③ 逐个下载到 _web_cache（单文件/总量封顶，失败跳过）
        val cacheDir = File(apyDir, CACHE_DIR).apply { mkdirs() }
        val map = HashMap<String, String>()
        var totalBytes = 0L
        var done = 0
        var skipped = 0
        for (u in urls) {
            onProgress("Web 离线转换：下载资源 ${done + 1}/${urls.size}", done, urls.size)
            val name = shortSha1(u) + extOf(u)
            val target = File(cacheDir, name)
            if (target.isFile && target.length() in 1..MAX_FILE_BYTES) {
                map[u] = name
                totalBytes += target.length()
                done++
                continue
            }
            try {
                val resp = http.newCall(
                    okhttp3.Request.Builder().url(u)
                        .header("User-Agent", "AstrBotLite/1.0 (Android)")
                        .build(),
                ).execute()
                val body = resp.body
                if (!resp.isSuccessful || body == null) {
                    skipped++
                    done++
                    continue
                }
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES || totalBytes + bytes.size > MAX_TOTAL_BYTES) {
                    skipped++
                    done++
                    continue
                }
                target.writeBytes(bytes)
                map[u] = name
                totalBytes += bytes.size
                done++
            } catch (_: Exception) {
                skipped++
                done++
            }
        }

        // ④ manifest + 元数据（含转换期生成的页面适配副本）
        onProgress("Web 适配：生成页面副本…", urls.size, maxOf(urls.size, 1))
        val adapted = adaptPages(apyDir, webRoot, map)
        val offline = JSONObject()
            .put("ok", map.size)
            .put("total", urls.size)
            .put("skipped", skipped)
            .put("bytes", totalBytes)
        val meta = JSONObject()
            .put("pages", JSONArray(pages))
            .put("adapted", adapted)
            .put("offline", offline)
        writeManifest(apyDir, map, meta)
        Logs.info("[Web转换] ${apyDir.name}：${map.size}/${urls.size} 外链已离线化（${totalBytes / 1024}KB，页面 ${pages.size} 个，适配 ${adapted} 个）")
        onProgress("Web 离线转换完成（${map.size}/${urls.size} 资源已缓存，适配 $adapted 个页面）", urls.size, urls.size)
        return meta
    }

    /**
     * 1.7.405：转换期生成 Web 适配副本（不改插件原文件）——
     * 对 web 根下每个 HTML 生成 `_web_cache/adapted/{相对插件根路径}`：
     * viewport 统一 device-width、注入窄屏防溢出/去焦点环静态样式、外链改写为本地缓存。
     * relPath 基准 = 插件根（与 [readAdapted] 的 relPath 参数、serveStatic 的 relFinal 同基准）。
     * 返回生成的页面数。
     */
    private fun adaptPages(apyDir: File, webRoot: File, manifest: Map<String, String>): Int {
        val outRoot = File(File(apyDir, CACHE_DIR), ADAPT_DIR)
        try {
            outRoot.deleteRecursively()
        } catch (_: Exception) {
        }
        var count = 0
        val relRoot = try {
            webRoot.relativeTo(apyDir).path
        } catch (_: Exception) {
            ""
        }
        val pages = try {
            webRoot.walkTopDown()
                .filter { it.isFile && (it.name.endsWith(".html", true) || it.name.endsWith(".htm", true)) }
                .take(MAX_SCAN_FILES)
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
        for (f in pages) {
            try {
                val html = f.readText(Charsets.UTF_8)
                val relInner = try {
                    f.relativeTo(webRoot).path
                } catch (_: Exception) {
                    f.name
                }
                val rel = if (relRoot.isBlank()) relInner else File(relRoot, relInner).path
                val target = File(outRoot, rel)
                target.parentFile?.mkdirs()
                target.writeText(adaptHtml(html, manifest), Charsets.UTF_8)
                count++
            } catch (e: Exception) {
                Logs.warn("[Web转换] 页面适配失败 ${f.name}: ${e.message}")
            }
        }
        try {
            outRoot.mkdirs()
            File(outRoot, ".adaptver").writeText(ADAPT_VERSION, Charsets.UTF_8)
        } catch (_: Exception) {
        }
        return count
    }

    /**
     * 单页静态适配（转换期执行；运行时 inject 检测到 [ADAPT_MARKER] 会跳过重复注入）：
     * ① viewport 统一 width=device-width（手机按屏宽重排；宽屏也按窗口宽度渲染）；
     * ② 注入触屏基础样式 [ADAPT_CSS]：按压反馈、点按零延迟、控件禁选中、窄屏防溢出；
     * ③ 外链按 manifest 改写为本地虚拟路径（离线）。
     */
    fun adaptHtml(html: String, manifest: Map<String, String> = emptyMap()): String {
        if (html.contains(ADAPT_MARKER)) return html
        var out = rewrite(html, manifest)
        val vp = "width=device-width, initial-scale=1"
        out = Regex(
            """(<meta[^>]*name=["']viewport["'][^>]*content=["'])[^"']*""",
            RegexOption.IGNORE_CASE,
        ).replace(out, "$1$vp")
        if (!Regex("""<meta[^>]*name=["']viewport["']""", RegexOption.IGNORE_CASE).containsMatchIn(out)) {
            out = Regex("""<head[^>]*>""", RegexOption.IGNORE_CASE).replaceFirst(
                out,
                "<head><meta name=\"viewport\" content=\"$vp\">",
            )
        }
        val style = "<style>$ADAPT_CSS</style>"
        val head = Regex("""<head[^>]*>""", RegexOption.IGNORE_CASE).find(out)
        out = if (head != null) {
            out.substring(0, head.range.last + 1) + ADAPT_MARKER + style + out.substring(head.range.last + 1)
        } else {
            ADAPT_MARKER + style + out
        }
        return out
    }

    /** WebView 侧读取转换期生成的适配副本；源文件比副本新（插件更新）或副本为旧代数时返回 null，回退原文+运行时适配 */
    fun readAdapted(pluginRoot: File, relPath: String): String? {
        return try {
            val adapted = File(File(File(pluginRoot, CACHE_DIR), ADAPT_DIR), relPath)
            if (!adapted.isFile) return null
            val src = File(pluginRoot, relPath)
            if (src.isFile && src.lastModified() > adapted.lastModified()) return null
            val text = adapted.readText(Charsets.UTF_8)
            // 代号不匹配（升级前生成的产物）按缺失处理，交由 ensureAdapted 用新样式重建
            if (!text.contains(ADAPT_MARKER)) return null
            text
        } catch (_: Exception) {
            null
        }
    }

    private val adaptLock = Any()

    /**
     * 补转换（1.7.405）：老版本安装的插件没有适配副本，或插件文件被更新时，
     * 在这里按转换规则重新生成 `_web_cache/adapted/`（同样不改插件原文件）。
     * 供 WebView 打开页面时惰性调用；已有最新副本时直接返回。
     */
    fun ensureAdapted(pluginRoot: File): Boolean = synchronized(adaptLock) {
        try {
            val webRoot = findWebRoot(pluginRoot) ?: return false
            val outRoot = File(File(pluginRoot, CACHE_DIR), ADAPT_DIR)
            val relRoot = try {
                webRoot.relativeTo(pluginRoot).path
            } catch (_: Exception) {
                ""
            }
            fun relOf(src: File): String {
                val inner = try {
                    src.relativeTo(webRoot).path
                } catch (_: Exception) {
                    src.name
                }
                return if (relRoot.isBlank()) inner else File(relRoot, inner).path
            }
            // 适配代数不一致（升级前生成的产物）→ 整体重建，保证新样式对所有插件生效
            val verOk = try {
                val ver = File(outRoot, ".adaptver")
                ver.isFile && ver.readText(Charsets.UTF_8).trim() == ADAPT_VERSION
            } catch (_: Exception) {
                false
            }
            val stale = !verOk || try {
                !outRoot.isDirectory || webRoot.walkTopDown()
                    .filter { it.isFile && (it.name.endsWith(".html", true) || it.name.endsWith(".htm", true)) }
                    .any { src ->
                        val copy = File(outRoot, relOf(src))
                        !copy.isFile || src.lastModified() > copy.lastModified()
                    }
            } catch (_: Exception) {
                true
            }
            if (!stale) return true
            val n = adaptPages(pluginRoot, webRoot, loadManifest(pluginRoot))
            if (n > 0) Logs.info("[Web转换] ${pluginRoot.name}：补生成 $n 个适配页面（转换期产物）")
            n > 0
        } catch (e: Exception) {
            Logs.warn("[Web转换] 补转换失败: ${e.message}")
            false
        }
    }

    private fun writeManifest(apyDir: File, map: Map<String, String>, meta: JSONObject) {
        try {
            val dir = File(apyDir, CACHE_DIR).apply { mkdirs() }
            val out = JSONObject()
            out.put("links", JSONObject(map as Map<*, *>))
            out.put("meta", meta)
            File(dir, "manifest.json").writeText(out.toString())
        } catch (e: Exception) {
            Logs.warn("[Web转换] manifest 写入失败: ${e.message}")
        }
    }

    /** WebView 侧读取：url → 本地文件名 映射（无 manifest 返回空表） */
    fun loadManifest(apyDir: File): Map<String, String> {
        return try {
            val f = File(File(apyDir, CACHE_DIR), "manifest.json")
            if (!f.isFile) return emptyMap()
            val links = JSONObject(f.readText()).optJSONObject("links") ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            for (k in links.keys()) out[k] = links.optString(k)
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** 文本中的 https 外链 → 本地虚拟路径（命中 manifest 才替换；未命中保持原样） */
    fun rewrite(text: String, manifest: Map<String, String>): String {
        if (manifest.isEmpty()) return text
        var out = text
        for ((url, file) in manifest) {
            if (out.contains(url)) out = out.replace(url, "http://app.local/$CACHE_DIR/$file")
        }
        return out
    }
}
