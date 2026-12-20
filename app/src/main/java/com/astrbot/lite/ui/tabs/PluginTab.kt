package com.astrbot.lite.ui.tabs

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.astrbot.lite.R
import com.astrbot.lite.core.AccountManager
import com.astrbot.lite.core.AstrBotMarketEntry
import com.astrbot.lite.core.BotEngine
import com.astrbot.lite.core.Config
import com.astrbot.lite.core.InstallProgress
import com.astrbot.lite.core.KnowledgeBase
import com.astrbot.lite.core.LlmSkill
import com.astrbot.lite.core.Logs
import com.astrbot.lite.core.Netdisk
import com.astrbot.lite.core.PersonaManager
import com.astrbot.lite.core.PluginConfigField
import com.astrbot.lite.core.PluginConverter
import com.astrbot.lite.core.PluginInfo
import com.astrbot.lite.core.PluginManager
import com.astrbot.lite.core.PythonRuntime
import com.astrbot.lite.service.BotService
import com.astrbot.lite.ui.DpadFocus
import com.astrbot.lite.ui.FileBrowserActivity
import com.astrbot.lite.ui.InstallPanel
import com.astrbot.lite.ui.NetdiskLoginActivity
import com.astrbot.lite.ui.PluginWebUiActivity
import com.astrbot.lite.ui.TestConsoleActivity
import com.astrbot.lite.ui.WizardActivity
import org.json.JSONArray
import java.util.Locale

/**
 * 插件标签页（按 1.7.222 反编译源码还原）：
 * 顶部标题 + 账号标签；左侧「已安装插件」卡片 + 批量栏；右侧账号卡（180dp）；
 * 下方三个子 Tab（Lite 市场 / Astrbot 市场 / 插件工具）各自独立面板。
 */
class PluginTab(private val act: Activity) : LinearLayout(act) {

    private val handler = Handler(Looper.getMainLooper())
    private val reqImportPick = 3002

    /** 配置页路径/文件选择：requestCode → 目标输入框 */
    private data class PathPick(val et: EditText, val fileList: Boolean, val dirOnly: Boolean)
    private val pathPicks = HashMap<Int, PathPick>()
    private var nextPathPick = 3100

    var onAccountChanged: (() -> Unit)? = null

    @Volatile
    var currentScreen: Int = 0

    // ---------- Lite 市场 ----------
    private var liteAll: List<PluginInfo> = emptyList()
    private var litePage: List<PluginInfo> = emptyList()
    private lateinit var lvLite: ListView
    private lateinit var liteAdapter: LiteMarketAdapter
    private var liteQuery: String = ""
    private var litePageNum: Int = 1
    private val litePageSize: Int = 10
    private var liteTotal: Int = 0
    private var loadingMoreLite: Boolean = false
    private var loadingLite: Boolean = false

    // ---------- AstrBot 市场 ----------
    private var abAll: List<AstrBotMarketEntry> = emptyList()
    private var abPage: List<AstrBotMarketEntry> = emptyList()
    private lateinit var lvAstr: ListView
    private lateinit var abAdapter: AstrMarketAdapter
    private lateinit var etAbUrl: EditText
    private var abQuery: String = ""
    private var abPageNum: Int = 1
    private val abPageSize: Int = 10
    private var abTotal: Int = 0
    private var loadingMoreAstr: Boolean = false
    private var loadingAstr: Boolean = false

    // ---------- 已安装 ----------
    private var installed: List<PluginInfo> = emptyList()
    private lateinit var lvInstalled: ListView
    private lateinit var installedAdapter: InstalledAdapter

    // ---------- 多选（批量操作） ----------
    @Volatile private var selecting: Boolean = false
    private val selectedIds = linkedSetOf<String>()
    private var tvSelInfo: TextView? = null
    private var btnMulti: Button? = null
    private var btnAll: Button? = null
    private var btnDel: Button? = null
    private var btnMove: Button? = null
    private var btnCopy: Button? = null
    private var btnCancelSel: Button? = null

    // ---------- 账号卡 ----------
    private var tvAccountTag: TextView? = null
    private var accountCardHost: LinearLayout? = null
    private var mainRow: LinearLayout? = null
    private var leftCol: LinearLayout? = null

    // ---------- 三个面板 ----------
    private var paneLite: LinearLayout? = null
    private var paneAstr: LinearLayout? = null
    private var paneTools: LinearLayout? = null
    var tabLite: TextView? = null
    var tabAstr: TextView? = null
    var tabTools: TextView? = null

    /** 网盘插件：内置平台列表 + 自定义添加的平台 */
    private val netdiskPlatforms: MutableList<NetdiskPlatform> = mutableListOf(
        NetdiskPlatform("123网盘", "123"),
        NetdiskPlatform("夸克网盘", "quark"),
        NetdiskPlatform("UC网盘", "uc"),
    )

    private data class NetdiskPlatform(val name: String, val id: String)

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))

        // 顶部标题 + 账号标签
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        addView(
            topRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        topRow.addView(
            TextView(context).apply {
                text = "插件"
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        tvAccountTag = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.colorPrimary))
        }
        topRow.addView(tvAccountTag)
        updateTopTag()

        // 已安装（左：卡片 + 批量栏；右：账号卡）；窄屏改为上下排列
        val row = LinearLayout(context).apply {
            setPadding(0, dp(12), 0, 0)
        }
        mainRow = row
        addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        val left = LinearLayout(context).apply { orientation = VERTICAL }
        leftCol = left
        row.addView(
            left,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f,
            ),
        )
        buildInstalledSection(left)

        accountCardHost = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        row.addView(accountCardHost!!)
        applyMainRowLayout()

        // 子 Tab
        val subTabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        addView(subTabs)
        tabLite = makeSubTab("Lite 市场", 0)
        tabAstr = makeSubTab("Astrbot 市场", 1)
        tabTools = makeSubTab("插件工具", 2)
        for (t in listOf(tabLite!!, tabAstr!!, tabTools!!)) {
            subTabs.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        paneLite = buildLitePane()
        paneAstr = buildAstrPane()
        paneTools = buildToolsPane()
        val paneWrap = LinearLayout(context).apply { orientation = VERTICAL }
        addView(
            paneWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1.5f,
            ),
        )
        paneWrap.addView(
            paneLite!!,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        paneWrap.addView(
            paneAstr!!,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        paneWrap.addView(
            paneTools!!,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        refreshLite()
        refreshAstr()
        refresh()
        switchScreen(0)
        post { DpadFocus.apply(this) }
    }

    // ---------------- 已安装区 ----------------

    private fun buildInstalledSection(parent: LinearLayout) {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(color(R.color.card))
                cornerRadius = 12 * resources.displayMetrics.density
            }
        }
        parent.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        card.addView(
            TextView(context).apply {
                text = "已安装插件"
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
                setPadding(0, 0, 0, dp(6))
            },
        )

        installedAdapter = InstalledAdapter()
        lvInstalled = ListView(context).apply {
            adapter = installedAdapter
            isFocusable = true
            isFocusableInTouchMode = true
            setItemsCanFocus(false)
            setOnItemClickListener { _, _, position, _ ->
                val p = installed.getOrNull(position) ?: return@setOnItemClickListener
                if (selecting) {
                    if (p.id == "help") {
                        Toast.makeText(context, "help 是内置插件，不可卸载", Toast.LENGTH_SHORT).show()
                        return@setOnItemClickListener
                    }
                    if (selectedIds.contains(p.id)) selectedIds.remove(p.id) else selectedIds.add(p.id)
                    updateBatchBar()
                    installedAdapter.notifyDataSetChanged()
                } else {
                    openInstalledActions(position)
                }
            }
        }
        card.addView(
            lvInstalled,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        val batch = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(6), 0, 0)
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        parent.addView(
            batch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        tvSelInfo = TextView(context).apply {
            text = "已选 0 项"
            textSize = 12f
            setTextColor(color(R.color.textSub))
        }
        batch.addView(tvSelInfo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        btnAll = mkBtn("全选") { toggleSelectAll() }
        btnDel = mkBtn("卸载") { batchUninstall() }
        btnMove = mkBtn("移动") { batchMove() }
        btnCopy = mkBtn("复制") { batchCopy() }
        btnCancelSel = mkBtn("取消") { exitSelectMode() }
        btnMulti = mkBtn("多选") { enterSelectMode() }
        for (b in listOf(btnAll!!, btnDel!!, btnMove!!, btnCopy!!, btnCancelSel!!, btnMulti!!)) {
            batch.addView(
                b,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(4) },
            )
        }
        updateBatchBar()
    }

    private fun mkBtn(label: String, onclick: () -> Unit): Button = Button(context).apply {
        text = label
        textSize = 11f
        setOnClickListener { onclick() }
    }

    /** 配置项是否按路径选择器渲染（兼容已安装插件里旧的 string 类型目录字段） */
    private fun isPathField(f: PluginConfigField): Boolean {
        if (f.type == "path") return true
        if (f.type != "string" && f.type != "text") return false
        val h = (f.key + " " + f.label).lowercase()
        return listOf("目录", "文件夹", "路径", "dir", "folder", "path").any { h.contains(it) }
    }

    /** 配置页选择文件/目录：结果回填到对应输入框 */
    private fun startPathPick(et: EditText, fileList: Boolean, dirOnly: Boolean, fileTypes: List<String>) {
        val code = nextPathPick++
        if (nextPathPick > 3299) nextPathPick = 3100
        pathPicks[code] = PathPick(et, fileList, dirOnly)
        val ext = fileTypes.joinToString(",") { "." + it.trim().removePrefix(".").lowercase() }
        val i = Intent(act, FileBrowserActivity::class.java).apply {
            putExtra("pick_dir", dirOnly)
            if (ext.isNotBlank()) putExtra("ext", ext)
        }
        act.startActivityForResult(i, code)
    }

    /** file 字段值统一成 JSON 数组字符串（兼容旧的纯路径/单文件值） */
    private fun normalizeFileList(v: String): String {
        val t = v.trim()
        if (t.startsWith("[")) {
            return try {
                JSONArray(t).toString()
            } catch (_: Exception) {
                "[]"
            }
        }
        if (t.isBlank() || t == "null") return "[]"
        return JSONArray().put(t).toString()
    }

    private fun appendFileList(et: EditText, paths: List<String>) {
        if (paths.isEmpty()) return
        val arr = try {
            JSONArray(normalizeFileList(et.text.toString()))
        } catch (_: Exception) {
            JSONArray()
        }
        val merged = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val p = arr.optString(i).trim()
            if (p.isNotBlank()) merged.add(p)
        }
        for (p in paths) if (p.isNotBlank()) merged.add(p)
        et.setText(JSONArray(merged.toList()).toString())
    }

    private fun enterSelectMode() {
        selecting = true
        selectedIds.clear()
        updateBatchBar()
        installedAdapter.notifyDataSetChanged()
    }

    private fun exitSelectMode() {
        selecting = false
        selectedIds.clear()
        updateBatchBar()
        installedAdapter.notifyDataSetChanged()
    }

    private fun toggleSelectAll() {
        val selectable = installed.filter { it.id != "help" }
        if (selectable.isNotEmpty() && selectedIds.size == selectable.size) {
            selectedIds.clear()
        } else {
            selectedIds.clear()
            selectable.forEach { selectedIds.add(it.id) }
        }
        updateBatchBar()
        installedAdapter.notifyDataSetChanged()
    }

    private fun updateBatchBar() {
        tvSelInfo?.text = "已选 ${selectedIds.size} 项"
        btnMulti?.visibility = if (selecting) View.GONE else View.VISIBLE
        val showWhenSel = if (selecting) View.VISIBLE else View.GONE
        btnAll?.visibility = showWhenSel
        btnDel?.visibility = showWhenSel
        btnMove?.visibility = showWhenSel
        btnCopy?.visibility = showWhenSel
        btnCancelSel?.visibility = showWhenSel
        val none = selectedIds.isEmpty()
        btnDel?.isEnabled = !none
        btnMove?.isEnabled = !none
        btnCopy?.isEnabled = !none
        btnAll?.text =
            if (installed.isEmpty() || selectedIds.size != installed.size) "全选" else "取消全选"
    }

    private fun batchUninstall() {
        val targets = installed.filter { selectedIds.contains(it.id) && it.id != "help" }
        if (targets.isEmpty()) return
        AlertDialog.Builder(context)
            .setTitle("卸载插件")
            .setMessage("确定卸载这 ${targets.size} 个插件吗？\n\n" + targets.joinToString("、") { it.name })
            .setPositiveButton("确定", { _, _ ->
                val ids = targets.map { it.id }
                exitSelectMode()
                Thread({
                    var ok = 0
                    for (id in ids) {
                        try {
                            PluginManager.uninstall(id)
                            ok++
                        } catch (e: Exception) {
                            Logs.err("[批量卸载] $id 失败: ${e.message}")
                        }
                    }
                    handler.post {
                        refresh()
                        Toast.makeText(context, "卸载完成 $ok/${ids.size}", Toast.LENGTH_SHORT).show()
                    }
                }, "batch-uninstall").apply { isDaemon = true }.start()
            })
            .setNegativeButton("取消", null)
            .show()
    }

    private fun batchMove() {
        Toast.makeText(context, "移动：功能待接入（先占位）", Toast.LENGTH_SHORT).show()
    }

    private fun batchCopy() {
        Toast.makeText(context, "复制：功能待接入（先占位）", Toast.LENGTH_SHORT).show()
    }

    private fun openInstalledActions(position: Int) {
        if (position < 0 || position >= installed.size) return
        val p = installed[position]
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add(
            (if (p.enabled) "停用" else "启用") to {
                PluginManager.setEnabled(p.id, !p.enabled)
                refresh()
            },
        )
        actions.add("配置" to { showConfigDialog(p) })
        if (PythonRuntime.pythonPluginWebRoot(p.id) != null) {
            actions.add("Web 界面" to { PluginWebUiActivity.openWebUi(act, p.id, p.name) })
        }
        // AstrBot 插件：有 hook / skill 时与「Web 界面」同地位展示
        if (p.type == "python" || PythonRuntime.hasPlugin(p.id)) {
            val hooks = PluginManager.hooksOf(p.id)
            if (hooks.isNotEmpty()) {
                actions.add("Hook" to { showHooksDialog(p, hooks) })
            }
            val skills = PluginManager.skillsOf(p.id)
            if (skills.isNotEmpty()) {
                actions.add("Skill" to { showSkillsDialog(p, skills) })
            }
        }
        if (p.id != "help" && p.type != "python" && !PythonRuntime.hasPlugin(p.id)) {
            // 1.7.414：移除「触发方式」菜单入口（用户反馈不需要在 Lite 市场设置触发方式）
            // actions.add("触发方式" to { showTriggerDialog(p) })
        }
        actions.add("文档" to { showPluginDoc(p) })
        if (p.id == "netdisk") {
            actions.add("登录网盘" to { showNetdiskLogin() })
            actions.add("添加网盘平台" to { showAddNetdiskDialog() })
            actions.add("查看cookie" to { showNetdiskCookiesDialog() })
        }
        if (p.id != "help") {
            actions.add("卸载" to { confirmUninstall(p) })
        }
        showActionsDialog("${p.name} v${p.version}", actions)
    }

    private fun confirmUninstall(p: PluginInfo) {
        AlertDialog.Builder(context)
            .setTitle("卸载插件")
            .setMessage("确定要卸载「${p.name}」吗？\n卸载后该插件将从本地移除（不会自动装回）。")
            .setPositiveButton("确定") { _, _ -> startUninstallWithProgress(p) }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun startUninstallWithProgress(p: PluginInfo) {
        val layout = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(48, 32, 48, 24)
        }
        val tvPct = TextView(context).apply {
            textSize = 16f
            setPadding(0, 0, 0, 12)
            text = "正在卸载「${p.name}」…"
        }
        val bar = ProgressBar(context, null, 0).apply {
            isIndeterminate = false
            max = 100
        }
        layout.addView(tvPct)
        layout.addView(
            bar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        val dlg = AlertDialog.Builder(context)
            .setTitle("正在卸载")
            .setView(layout)
            .setCancelable(false)
            .create()
        com.astrbot.lite.ui.ScreenUtil.fitDialog(dlg, context)
        dlg.show()
        Thread({
            try {
                PluginManager.uninstall(p.id, { pct, _stage, _done, _total ->
                    handler.post {
                        tvPct.text = "正在卸载「${p.name}」… $pct%"
                        bar.progress = pct
                    }
                })
            } catch (e: Exception) {
                Logs.err("[卸载] ${p.id} 失败: ${e.message}")
            }
            handler.post {
                tvPct.text = "已卸载「${p.name}」"
                bar.progress = 100
                dlg.dismiss()
                refresh()
            }
        }, "uninstall-${p.id}").apply { isDaemon = true }.start()
    }

    // ---------------- 账号卡 ----------------

    private fun refreshAccountCard() {
        val host = accountCardHost ?: return
        host.removeAllViews()
        val acc = AccountManager.active()
        val narrow = com.astrbot.lite.ui.ScreenUtil.isNarrow(context)
        val card = LinearLayout(context).apply {
            orientation = if (narrow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (narrow) android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.NO_GRAVITY
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(color(R.color.card))
                cornerRadius = 12 * resources.displayMetrics.density
                setStroke(dp(1), color(R.color.colorPrimary))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { openAccountMenuForPlugin() }
            DpadFocus.highlightGroup(this)
            stateListAnimator = null
        }
        host.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val nameTv = TextView(context).apply {
            text = acc?.name ?: "未配置账号"
            textSize = if (narrow) 13f else 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.textMain))
            setPadding(0, 0, dp(6), 0)
        }
        if (narrow) {
            card.addView(
                nameTv,
                LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                ),
            )
            if (acc != null) {
                card.addView(
                    TextView(context).apply {
                        text = "插件数 ${installed.size}"
                        textSize = 11f
                        setTextColor(color(R.color.textSub))
                        setPadding(0, 0, dp(6), 0)
                    },
                )
            }
            card.addView(
                TextView(context).apply {
                    text = "点击管理"
                    textSize = 10f
                    setTextColor(color(R.color.textSub))
                },
            )
        } else {
            card.addView(
                nameTv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            if (acc != null) {
                val eng = try {
                    BotService.engines()[acc.id]
                } catch (_: Throwable) {
                    null
                }
                val online = eng?.isOnline == true
                val connecting = !online && eng?.isRunning == true && eng.lastErrorDetail.isBlank()
                card.addView(kvRow("环境", if (acc.env == "sandbox") "沙箱" else "正式"))
                card.addView(kvRowStatus("在线", online, connecting))
                val persona = try {
                    PersonaManager.active().name
                } catch (_: Throwable) {
                    "—"
                }
                card.addView(kvRow("人设卡", persona))
                card.addView(kvRow("插件数", installed.size.toString()))
            }
            card.addView(
                TextView(context).apply {
                    text = "点击管理账号"
                    textSize = 10f
                    setTextColor(color(R.color.textSub))
                    setPadding(0, dp(6), 0, 0)
                },
            )
        }
        post { DpadFocus.apply(card) }
    }

    private fun kvRow(k: String, v: String): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(
            TextView(context).apply {
                text = k
                textSize = 10f
                setTextColor(color(R.color.textSub))
                width = dp(50)
            },
        )
        row.addView(
            TextView(context).apply {
                text = v
                textSize = 12f
                setTextColor(color(R.color.textMain))
            },
        )
        return row
    }

    private fun kvRowStatus(k: String, online: Boolean, connecting: Boolean = false): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(
            TextView(context).apply {
                text = k
                textSize = 10f
                setTextColor(color(R.color.textSub))
                width = dp(50)
            },
        )
        row.addView(
            TextView(context).apply {
                text = "\u25CF"
                textSize = 10f
                setTextColor(
                    when {
                        online -> color(R.color.ok)
                        connecting -> color(R.color.colorPrimary)
                        else -> color(R.color.err)
                    },
                )
            },
        )
        row.addView(
            TextView(context).apply {
                text = when {
                    online -> " 在线"
                    connecting -> " 连接中…"
                    else -> " 离线"
                }
                textSize = 12f
                setTextColor(color(R.color.textMain))
            },
        )
        return row
    }

    private fun openAccountMenuForPlugin() {
        val acc = AccountManager.active() ?: run {
            Toast.makeText(context, "请先在账号页添加账号", Toast.LENGTH_SHORT).show()
            return
        }
        val online = try {
            BotService.engines()[acc.id]?.isRunning == true
        } catch (_: Throwable) {
            false
        }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items.add(
            (if (online) "停止" else "启动") to {
                try {
                    BotService.startAccount(act, acc.id, !online)
                } catch (_: Throwable) {
                }
                Toast.makeText(context, acc.name + (if (online) " 已停止" else " 已启动"), Toast.LENGTH_SHORT).show()
                handler.postDelayed({ refreshAccountCard() }, 500)
            },
        )
        items.add(
            "重启" to {
                val eng: BotEngine? = try {
                    BotService.engines()[acc.id]
                } catch (_: Throwable) {
                    null
                }
                if (eng != null) {
                    Toast.makeText(context, acc.name + " 正在重启…", Toast.LENGTH_SHORT).show()
                    eng.restart()
                    handler.postDelayed({ refreshAccountCard() }, 1000)
                } else {
                    Toast.makeText(context, acc.name + " 未在运行", Toast.LENGTH_SHORT).show()
                }
            },
        )
        items.add(
            "设置账号（QQ 接入 + AI 配置）" to {
                val i = Intent(act, WizardActivity::class.java)
                i.putExtra("account_id", acc.id)
                act.startActivity(i)
            },
        )
        showActionSheetSimple(acc.name, items)
    }

    private fun showActionSheetSimple(title: String, actions: List<Pair<String, () -> Unit>>) {
        val v = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val dlg = AlertDialog.Builder(act).setTitle(title).setView(v).create()
        val buttons = mutableListOf<Button>()
        for ((label, action) in actions) {
            val b = Button(context).apply {
                text = label
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            buttons.add(b)
            v.addView(
                b,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) },
            )
        }
        val cancel = Button(context).apply {
            text = "取消"
            isFocusable = true
            isFocusableInTouchMode = true
            stateListAnimator = null
            DpadFocus.highlight(this)
            setOnClickListener { dlg.dismiss() }
        }
        buttons.add(cancel)
        v.addView(
            cancel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            buttons.firstOrNull()?.requestFocus()
        }
        dlg.show()
    }

    private fun updateTopTag() {
        tvAccountTag?.text = AccountManager.active()?.let {
            it.name + " · " + (if (it.env == "sandbox") "沙箱" else "正式")
        } ?: "未配置账号"
    }

    // ---------------- 子 Tab ----------------

    private fun makeSubTab(label: String, idx: Int): TextView = TextView(context).apply {
        text = label
        textSize = 13f
        gravity = android.view.Gravity.CENTER
        setPadding(0, dp(8), 0, dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { switchScreen(idx) }
    }

    fun switchScreen(idx: Int) {
        currentScreen = idx
        paneLite?.visibility = if (idx == 0) View.VISIBLE else View.GONE
        paneAstr?.visibility = if (idx == 1) View.VISIBLE else View.GONE
        paneTools?.visibility = if (idx == 2) View.VISIBLE else View.GONE
        val on = color(R.color.colorPrimary)
        val off = color(R.color.textSub)
        tabLite?.apply {
            setTextColor(if (idx == 0) on else off)
            setTypeface(typeface, if (idx == 0) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        tabAstr?.apply {
            setTextColor(if (idx == 1) on else off)
            setTypeface(typeface, if (idx == 1) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        tabTools?.apply {
            setTextColor(if (idx == 2) on else off)
            setTypeface(typeface, if (idx == 2) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        when (idx) {
            0 -> refreshLite()
            1 -> refreshAstr()
            2 -> refresh()
        }
        post {
            val pane = when (idx) {
                0 -> paneLite
                1 -> paneAstr
                2 -> paneTools
                else -> null
            }
            if (pane != null) DpadFocus.apply(pane)
        }
    }

    // ---------------- 三个面板 ----------------

    private fun buildLitePane(): LinearLayout {
        val p = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        p.addView(
            EditText(context).apply {
                hint = "搜索 Lite 插件"
                inputType = 1
                maxLines = 1
                setTextSize(12f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        liteQuery = s?.toString()?.trim().orEmpty()
                        litePageNum = 1
                        showLitePage()
                    }
                })
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        p.addView(
            Button(context).apply {
                text = "刷新"
                textSize = 12f
                setOnClickListener { refreshLite() }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) },
        )

        liteAdapter = LiteMarketAdapter()
        lvLite = ListView(context).apply {
            adapter = liteAdapter
            isFocusable = true
            isFocusableInTouchMode = true
            setItemsCanFocus(false)
            setOnItemClickListener { _, _, i, _ -> openMarketActions(i, 0) }
            setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {}
                override fun onScroll(
                    view: android.widget.AbsListView?,
                    firstVisible: Int,
                    visibleCount: Int,
                    totalCount: Int,
                ) {
                    if (totalCount > 0 &&
                        firstVisible + visibleCount >= totalCount - 3 &&
                        !loadingMoreLite &&
                        litePage.size < liteTotal
                    ) {
                        loadingMoreLite = true
                        litePageNum++
                        view?.post { showLitePage() }
                    }
                }
            })
        }
        p.addView(
            lvLite,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        return p
    }

    private fun buildAstrPane(): LinearLayout {
        val p = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        p.addView(
            EditText(context).apply {
                hint = "搜索 AstrBot 插件"
                inputType = 1
                maxLines = 1
                setTextSize(12f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        abQuery = s?.toString()?.trim().orEmpty()
                        abPageNum = 1
                        showAstrPage()
                    }
                })
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val abUrlRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        p.addView(
            abUrlRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) },
        )
        etAbUrl = EditText(context).apply {
            hint = "AstrBot 市场地址"
            setText(PluginConverter.DEFAULT_MARKET_URL)
            inputType = 16
            maxLines = 1
            setTextSize(11f)
        }
        abUrlRow.addView(
            etAbUrl,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ),
        )
        abUrlRow.addView(
            Button(context).apply {
                text = "加载"
                textSize = 11f
                setOnClickListener { refreshAstr() }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        abAdapter = AstrMarketAdapter()
        lvAstr = ListView(context).apply {
            adapter = abAdapter
            isFocusable = true
            isFocusableInTouchMode = true
            setItemsCanFocus(false)
            setOnItemClickListener { _, _, i, _ -> openMarketActions(i, 1) }
            setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {}
                override fun onScroll(
                    view: android.widget.AbsListView?,
                    firstVisible: Int,
                    visibleCount: Int,
                    totalCount: Int,
                ) {
                    if (totalCount > 0 &&
                        firstVisible + visibleCount >= totalCount - 3 &&
                        !loadingMoreAstr &&
                        abPage.size < abTotal
                    ) {
                        loadingMoreAstr = true
                        abPageNum++
                        view?.post { showAstrPage() }
                    }
                }
            })
        }
        p.addView(
            lvAstr,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        return p
    }

    private fun buildToolsPane(): LinearLayout {
        val p = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val grid = LinearLayout(context).apply { orientation = HORIZONTAL }
        p.addView(
            grid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        toolBtn(grid, "ZIP安装") { importLocal() }
        toolBtn(grid, "GitHub") { githubInstallDialog() }
        toolBtn(grid, "知识库") { openKnowledgeBase() }
        toolBtn(grid, "测试") { act.startActivity(Intent(act, TestConsoleActivity::class.java)) }
        toolBtn(grid, "名单") { openWhitelistDialog() }
        return p
    }

    private fun toolBtn(grid: LinearLayout, label: String, onclick: () -> Unit) {
        val b = Button(context).apply {
            text = label
            textSize = 12f
            setOnClickListener { onclick() }
            DpadFocus.highlight(this)
            stateListAnimator = null
        }
        grid.addView(
            b,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            },
        )
    }

    private fun openKnowledgeBase() {
        val list = KnowledgeBase.list()
        val content = if (list.isEmpty()) {
            "知识库为空（未启用或尚未入库）。"
        } else {
            list.take(50).joinToString("\n") { "· ${it.title}" }
        }
        AlertDialog.Builder(act)
            .setTitle("知识库（${list.size} 条）")
            .setMessage(content)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun openWhitelistDialog() {
        val etW = EditText(context).apply {
            hint = "白名单（逗号分隔）"
            setText(Config.whitelist)
            maxLines = 2
            setTextSize(12f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val etB = EditText(context).apply {
            hint = "黑名单（逗号分隔）"
            setText(Config.blacklist)
            maxLines = 2
            setTextSize(12f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        col.addView(etW)
        col.addView(etB)
        val dlg = AlertDialog.Builder(act)
            .setTitle("名单管理")
            .setView(col)
            .setPositiveButton("保存") { _, _ ->
                Config.whitelist = etW.text.toString().trim()
                Config.blacklist = etB.text.toString().trim()
                Toast.makeText(act, "名单已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            etW.requestFocus()
        }
        dlg.show()
    }

    // ---------------- 市场数据 ----------------

    private fun refreshLite() {
        if (loadingLite) return
        loadingLite = true
        Thread {
            val m = PluginManager.loadCatalog()
            handler.post {
                liteAll = m
                showLitePage()
                loadingLite = false
            }
        }.start()
    }

    private fun refreshAstr() {
        if (loadingAstr) return
        loadingAstr = true
        Thread {
            val url = etAbUrl.text.toString().trim().ifEmpty { PluginConverter.DEFAULT_MARKET_URL }
            val text = PluginConverter.tryDownloadMarket(url)
            handler.post {
                abAll = text?.let { PluginConverter.parseAstrBotMarket(it) } ?: emptyList()
                showAstrPage()
                loadingAstr = false
            }
        }.start()
    }

    private fun showLitePage() {
        val list = if (liteQuery.isEmpty()) {
            liteAll
        } else {
            liteAll.filter {
                it.name.contains(liteQuery, ignoreCase = true) ||
                    it.author.contains(liteQuery, ignoreCase = true) ||
                    it.description.contains(liteQuery, ignoreCase = true)
            }
        }
        liteTotal = list.size
        litePage = list.take(minOf(litePageNum * litePageSize, list.size))
        liteAdapter.notifyDataSetChanged()
        loadingMoreLite = false
    }

    private fun showAstrPage() {
        val list = if (abQuery.isEmpty()) {
            abAll
        } else {
            abAll.filter {
                it.name.contains(abQuery, ignoreCase = true) ||
                    it.shownName.contains(abQuery, ignoreCase = true) ||
                    it.author.contains(abQuery, ignoreCase = true) ||
                    it.desc.contains(abQuery, ignoreCase = true)
            }
        }
        abTotal = list.size
        abPage = list.take(minOf(abPageNum * abPageSize, list.size))
        abAdapter.notifyDataSetChanged()
        loadingMoreAstr = false
    }

    /** 横竖屏切换后原地调整「已安装 / 账号卡」两栏的排列和权重，不重建页面 */
    fun relayout() {
        applyMainRowLayout()
        refreshAccountCard()
        post { DpadFocus.apply(this) }
    }

    private fun applyMainRowLayout() {
        val row = mainRow ?: return
        val left = leftCol ?: return
        val host = accountCardHost ?: return
        val narrow = com.astrbot.lite.ui.ScreenUtil.isNarrow(context)
        row.orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (narrow) {
            // 窄屏：账号卡压成单行横条（约 50dp），仍保留可见；下方整块高度
            // 留给「已安装插件」列表。两者同屏，互不挤压。
            host.visibility = View.VISIBLE
            host.setPadding(0, 0, 0, 0)
            host.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(300),
            )
            left.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            lvInstalled?.minimumHeight = dp(120)
        } else {
            host.visibility = View.VISIBLE
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            left.layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f,
            ).apply { marginEnd = dp(8) }
            host.setPadding(dp(8), 0, 0, 0)
            host.layoutParams = LinearLayout.LayoutParams(
                dp(180),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    fun refresh() {
        installed = PluginManager.installed()
        try {
            installedAdapter.notifyDataSetChanged()
        } catch (_: Throwable) {
        }
        try {
            refreshAccountCard()
        } catch (_: Throwable) {
        }
        try {
            updateTopTag()
        } catch (_: Throwable) {
        }
        refreshLite()
        refreshAstr()
    }

    private fun openMarketActions(position: Int, screen: Int) {
        if (screen == 0) {
            if (position < 0 || position >= litePage.size) return
            val p = litePage[position]
            val installed = PluginManager.installed(p.id)
            // 1.7.481：市场版本高于已安装版本时显示"更新"，否则已装显示"重新安装"
            val isUpdate = installed != null && PluginManager.isNewerVersion(p.version, installed.version)
            val label = when {
                isUpdate -> "更新"
                installed != null -> "重新安装"
                else -> "安装"
            }
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            actions.add(label to { installLite(p) })
            if (p.doc.isNotBlank()) actions.add("文档" to { showPluginDoc(p) })
            showActionsDialog("${p.name} v${p.version}", actions)
            return
        }
        if (position < 0 || position >= abPage.size) return
        val e = abPage[position]
        // 1.7.481：AstrBot 市场同样对比版本，市场更新时显示"更新"
        val installedAstr = PluginManager.installed(e.name)
        val astrUpdate = installedAstr != null && PluginManager.isNewerVersion(e.version, installedAstr.version)
        val astrLabel = when {
            astrUpdate -> "更新"
            installedAstr != null -> "重新安装"
            else -> "安装到 Python 环境"
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add(astrLabel to { installAstrBot(e) })
        showActionsDialog(e.shownName, actions)
    }

    private fun startInstallTask(taskId: String, title: String, block: () -> Boolean, onDone: (Boolean) -> Unit) {
        if (!InstallProgress.prepare(taskId, title)) {
            Toast.makeText(context, "该插件正在安装中，已显示其进度", Toast.LENGTH_SHORT).show()
            InstallPanel.show(act, title, taskId)
        } else {
            InstallPanel.show(act, title, taskId)
            Thread {
                InstallProgress.attach(taskId, title)
                val ok = try {
                    block()
                } catch (e: Exception) {
                    // 1.7.299：异常必须终结任务——旧版直接吞掉，任务一直 active，
                    // 之后每次点安装都提示“正在安装中”（表现为按钮点一次就失效）。
                    Logs.err("[安装] $title 异常: ${e.message}")
                    InstallProgress.finishFor(taskId, false, "安装异常：${e.message?.take(80)}（残留已清理）")
                    false
                } finally {
                    // 1.7.468：线程池会复用线程，绑定必须解除，否则后续别的安装的
                    // 进度回调会顺着残留绑定写到这个已结束的任务上（进度串台）
                    InstallProgress.detach()
                }
                handler.post {
                    refresh()
                    onDone(ok)
                }
            }.start()
        }
    }

    private fun installLite(p: PluginInfo) {
        startInstallTask(p.id, "安装 ${p.name}", { PluginManager.installFromCatalog(p) }) { ok ->
            Toast.makeText(context, if (ok) "安装成功" else "安装失败，请查看日志", Toast.LENGTH_SHORT).show()
        }
    }

    private fun installAstrBot(e: AstrBotMarketEntry) {
        startInstallTask(e.name, "安装 ${e.shownName}", { PluginManager.installFromAstrBot(e) }) { ok ->
            Toast.makeText(
                context,
                if (ok) "安装成功（已装入 Python 统一环境）" else "${e.shownName} 安装失败，详见日志",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showActionsDialog(title: String, actions: List<Pair<String, () -> Unit>>) {
        val v = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
        }
        val scroll = ScrollView(context).apply { addView(v) }
        val dlg = AlertDialog.Builder(context).setTitle(title).setView(scroll).create()
        val buttons = mutableListOf<Button>()
        for ((label, action) in actions) {
            val b = Button(context).apply {
                text = label
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            buttons.add(b)
            v.addView(
                b,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) },
            )
        }
        val close = Button(context).apply {
            text = "关闭"
            setOnClickListener { dlg.dismiss() }
        }
        buttons.add(close)
        v.addView(
            close,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) },
        )
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, context, fitHeight = true)
            buttons.forEach {
                it.isFocusable = true
                it.isFocusableInTouchMode = true
                DpadFocus.highlight(it)
            }
            buttons.firstOrNull()?.requestFocus()
        }
        dlg.show()
    }

    /** 插件注册的 AstrBot hook 清单 */
    private fun showHooksDialog(p: PluginInfo, hooks: List<String>) {
        val msg = hooks.joinToString("\n") { "• ${PluginManager.hookLabel(it)}\n  $it" }
        AlertDialog.Builder(context)
            .setTitle("Hook · ${p.name}（${hooks.size} 个）")
            .setMessage("该插件会接收以下 AstrBot 生命周期事件：\n\n$msg")
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 插件自带 skills/ 清单（点击看完整执行说明） */
    private fun showSkillsDialog(p: PluginInfo, skills: List<LlmSkill>) {
        val items = skills.map { "${it.name}\n${it.desc}" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("Skill · ${p.name}（${skills.size} 个）")
            .setItems(items) { _, i -> showSkillDetail(skills[i]) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showSkillDetail(skill: LlmSkill) {
        val body = buildString {
            if (skill.desc.isNotBlank()) append(skill.desc).append("\n\n")
            append(skill.prompt.take(6000))
        }
        AlertDialog.Builder(context)
            .setTitle(skill.name)
            .setMessage(body)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun addAccountDialog() {
        val etName = EditText(context).apply {
            hint = "账号名称"
            setTextSize(13f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val etAppId = EditText(context).apply {
            hint = "AppID"
            setTextSize(13f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val etSecret = EditText(context).apply {
            hint = "AppSecret"
            setTextSize(13f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        col.addView(etName)
        col.addView(etAppId)
        col.addView(etSecret)
        val envSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                arrayOf("正式 (prod)", "沙箱 (sandbox)"),
            )
            isFocusable = true
        }
        try {
            DpadFocus.escapeSpinner(envSpinner)
        } catch (_: Throwable) {
        }
        col.addView(envSpinner)
        val dlg = AlertDialog.Builder(act)
            .setTitle("新增账号")
            .setView(col)
            .setPositiveButton("添加") { _, _ ->
                val envLabel = envSpinner.selectedItem?.toString() ?: "正式 (prod)"
                val env = if (envLabel.startsWith("沙箱")) "sandbox" else "prod"
                val appId = etAppId.text.toString().trim()
                if (appId.isEmpty()) {
                    Toast.makeText(act, "AppID 不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val secret = etSecret.text.toString().trim()
                val name = etName.text.toString().trim().ifEmpty {
                    "机器人" + (AccountManager.loadAll().size + 1)
                }
                AccountManager.add(name, appId, secret, Config.qqApiBase, env)
                refresh()
                onAccountChanged?.invoke()
                Toast.makeText(act, "已添加账号 $name", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            etName.requestFocus()
        }
        dlg.show()
    }

    private fun showConfigDialog(p: PluginInfo) {
        // key → 取值器：bool 用开关（真正可点的按钮），其余用输入框
        val readers = mutableListOf<Pair<String, () -> String>>()
        val inner = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        for (f in p.config) {
            inner.addView(
                TextView(context).apply {
                    text = f.label + "（" + f.key + "）"
                    textSize = 13f
                    setTextColor(color(R.color.textMain))
                    setPadding(0, dp(6), 0, dp(2))
                },
            )
            if (f.type == "bool") {
                val on = f.value.trim().lowercase() in setOf("1", "true", "on", "yes")
                val sw = Switch(context).apply {
                    isChecked = on
                    text = if (on) "已开启" else "已关闭"
                    textSize = 13f
                    isFocusable = true
                    isFocusableInTouchMode = true
                    stateListAnimator = null
                    setOnCheckedChangeListener { _, checked -> text = if (checked) "已开启" else "已关闭" }
                }
                DpadFocus.highlight(sw)
                readers.add(f.key to { if (sw.isChecked) "1" else "0" })
                inner.addView(sw)
            } else if (isPathField(f)) {
                val row = LinearLayout(context).apply { orientation = HORIZONTAL }
                val et = EditText(context).apply {
                    setText(f.value)
                    hint = "目录或文件的绝对路径"
                    maxLines = 1
                    setTextSize(12f)
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                row.addView(et, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(mkBtn("选目录") { startPathPick(et, fileList = false, dirOnly = true, f.fileTypes) })
                row.addView(mkBtn("选文件") { startPathPick(et, fileList = false, dirOnly = false, f.fileTypes) })
                readers.add(f.key to { et.text.toString().trim() })
                inner.addView(row)
            } else if (f.type == "file") {
                val et = EditText(context).apply {
                    setText(normalizeFileList(f.value))
                    hint = "[\"文件绝对路径\", ...]"
                    maxLines = 4
                    setTextSize(11f)
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                readers.add(f.key to { et.text.toString().trim() })
                inner.addView(et)
                val row = LinearLayout(context).apply { orientation = HORIZONTAL }
                row.addView(mkBtn("添加文件") { startPathPick(et, fileList = true, dirOnly = false, f.fileTypes) })
                row.addView(mkBtn("添加目录") { startPathPick(et, fileList = true, dirOnly = true, f.fileTypes) })
                row.addView(mkBtn("清空") { et.setText("[]") })
                inner.addView(row)
            } else {
                val et = EditText(context).apply {
                    setText(f.value)
                    hint = "默认：" + f.value
                    maxLines = if (f.multiLine) 4 else 1
                    setTextSize(12f)
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                readers.add(f.key to { et.text.toString().trim() })
                inner.addView(et)
            }
        }
        val scroll = ScrollView(context)
        scroll.addView(inner)
        val dlg = AlertDialog.Builder(context)
            .setTitle("配置 ${p.name}")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val values = readers.associate { (k, get) -> k to get() }
                PluginManager.setConfigValues(p.id, values)
                refresh()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            try {
                DpadFocus.chainScrollView(scroll)
            } catch (_: Throwable) {
            }
            inner.getChildAt(1)?.requestFocus()
        }
        dlg.show()
    }

    private fun showPluginDoc(p: PluginInfo) {
        val doc = p.doc.ifBlank { "暂无文档" }
        val dlg = AlertDialog.Builder(context)
            .setTitle("${p.name} 文档")
            .setMessage(doc)
            .setPositiveButton("关闭", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
                requestFocus()
            }
        }
        dlg.show()
    }

    private fun showNetdiskLogin() {
        val ids = NetdiskLoginActivity.PLATFORMS.keys.toList()
        val names = ids.map { NetdiskLoginActivity.PLATFORMS[it]?.first ?: it }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("选择要登录的网盘")
            .setItems(names) { _, which ->
                val id = ids[which]
                act.startActivity(
                    Intent(act, NetdiskLoginActivity::class.java)
                        .putExtra(NetdiskLoginActivity.EXTRA_PLATFORM, id)
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 1.7.483：查看各网盘当前 cookie（完整显示，逐条一键复制） */
    private fun showNetdiskCookiesDialog() {
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val scroll = ScrollView(context)
        scroll.addView(root)

        var any = false
        for (plat in netdiskPlatforms) {
            val logged = Netdisk.hasLoginTicket(plat.id)
            val cookie = Netdisk.cookieOf(plat.id)
            if (!logged && cookie.isBlank()) continue
            any = true

            val stateText = if (logged) "（已登录）" else "（未登录）"
            val title = TextView(context).apply {
                text = plat.name + stateText + ":"
                textSize = 13f
                setTextColor(color(R.color.textMain))
            }
            root.addView(title)

            val value = TextView(context).apply {
                text = if (cookie.isNotBlank()) cookie else "（无 cookie）"
                textSize = 11f
                setTextColor(color(R.color.textSub))
                setTextIsSelectable(true)
            }
            root.addView(value)

            if (cookie.isNotBlank()) {
                root.addView(Button(context).apply {
                    text = "复制 ${plat.name} cookie"
                    isAllCaps = false
                    setOnClickListener {
                        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("${plat.name} cookie", cookie))
                        Toast.makeText(context, "已复制 ${plat.name} cookie", Toast.LENGTH_SHORT).show()
                    }
                })
            }
        }
        if (!any) {
            root.addView(TextView(context).apply {
                text = "未登录任何网盘，暂无 cookie"
                textSize = 12f
                setTextColor(color(R.color.textSub))
            })
        }

        val dlg = AlertDialog.Builder(context)
            .setTitle("网盘 Cookie")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, context, fitHeight = true)
        }
        dlg.show()
    }

    private fun showAddNetdiskDialog() {
        val et = EditText(context).apply {
            hint = "平台 ID（小写英文）"
            maxLines = 1
            setTextSize(13f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val dlg = AlertDialog.Builder(context)
            .setTitle("添加网盘平台")
            .setView(et)
            .setPositiveButton("添加") { _, _ ->
                val id = et.text.toString().trim().lowercase(Locale.ROOT)
                if (id.isNotEmpty() && netdiskPlatforms.none { it.id == id }) {
                    netdiskPlatforms.add(NetdiskPlatform(id, id))
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            et.requestFocus()
        }
        dlg.show()
    }

    private fun importLocal() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        act.startActivityForResult(i, reqImportPick)
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val pp = pathPicks.remove(requestCode)
        if (pp != null) {
            if (resultCode != Activity.RESULT_OK) return true
            val path = data?.getStringExtra("path") ?: data?.data?.path
            val files = data?.getStringArrayListExtra("files") ?: arrayListOf()
            if (pp.fileList && pp.dirOnly) {
                if (files.isNotEmpty()) {
                    appendFileList(pp.et, files)
                } else {
                    Toast.makeText(context, "该目录下没有找到匹配的文本文档", Toast.LENGTH_SHORT).show()
                }
            } else if (pp.fileList) {
                if (!path.isNullOrBlank()) appendFileList(pp.et, listOf(path))
            } else if (!path.isNullOrBlank()) {
                pp.et.setText(path)
            }
            return true
        }
        if (requestCode != reqImportPick || resultCode != Activity.RESULT_OK) return false
        val uri: Uri = data?.data ?: return false
        startInstallTask("import:local", "导入插件", {
            act.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?.let { PluginManager.importLocal("import", it) } ?: false
        }) { ok ->
            Toast.makeText(context, if (ok) "插件导入成功" else "导入失败，请查看日志", Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun githubInstallDialog() {
        val et = EditText(context).apply {
            hint = "GitHub 仓库或 zip 链接"
            isSingleLine = true
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val dlg = AlertDialog.Builder(context)
            .setTitle("GitHub 安装")
            .setView(et)
            .setPositiveButton("安装") { _, _ ->
                val url = et.text.toString().trim()
                if (url.isEmpty()) {
                    Toast.makeText(context, "请输入 GitHub 仓库或 zip 链接", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "正在从 GitHub 下载并安装…", Toast.LENGTH_SHORT).show()
                    startInstallTask("import:github", "GitHub 安装", {
                        val taskId = InstallProgress.currentId()
                        val bytes = PluginConverter.downloadGithub(
                            url,
                            { done, total ->
                                if (total > 0) {
                                    InstallProgress.updateFor(
                                        taskId,
                                        "下载插件包 ${done / 1024}/${total / 1024} KB",
                                        ((45L * done) / total).toInt().coerceIn(0, 45),
                                    )
                                }
                            },
                            { InstallProgress.isCancelled() },
                            { stage -> InstallProgress.stageFor(taskId, stage) },
                        )
                        bytes != null && PluginManager.importLocal("github.zip", bytes)
                    }) { ok ->
                        Toast.makeText(
                            context,
                            if (ok) "安装成功" else "安装失败：仓库/链接不可用",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                stateListAnimator = null
                DpadFocus.highlight(this)
            }
            et.requestFocus()
        }
        dlg.show()
    }

    fun handleDpadKey(keyCode: Int, event: KeyEvent): Boolean = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int): Int = resources.getColor(id, null)

    // ---------------- 适配器 ----------------

    inner class LiteMarketAdapter : BaseAdapter() {
        override fun getCount(): Int = litePage.size
        override fun getItem(p: Int): Any = litePage[p]
        override fun getItemId(p: Int): Long = p.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v: View
            val name: TextView
            val desc: TextView
            if (convertView == null) {
                val row = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                name = TextView(context).apply {
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(color(R.color.textMain))
                }
                desc = TextView(context).apply {
                    textSize = 11f
                    setTextColor(color(R.color.textSub))
                }
                row.addView(name)
                row.addView(desc)
                row.tag = LiteHolder(name, desc)
                v = row
            } else {
                val h = convertView.tag as LiteHolder
                name = h.name
                desc = h.desc
                v = convertView
            }
            val p = litePage[position]
            name.text = "${p.name} v${p.version}"
            desc.text = p.description
            return v
        }
    }

    private class LiteHolder(val name: TextView, val desc: TextView)

    inner class AstrMarketAdapter : BaseAdapter() {
        override fun getCount(): Int = abPage.size
        override fun getItem(p: Int): Any = abPage[p]
        override fun getItemId(p: Int): Long = p.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v: View
            val name: TextView
            val desc: TextView
            if (convertView == null) {
                val row = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                name = TextView(context).apply {
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(color(R.color.textMain))
                }
                desc = TextView(context).apply {
                    textSize = 11f
                    setTextColor(color(R.color.textSub))
                }
                row.addView(name)
                row.addView(desc)
                row.tag = AstrHolder(name, desc)
                v = row
            } else {
                val h = convertView.tag as AstrHolder
                name = h.name
                desc = h.desc
                v = convertView
            }
            val e = abPage[position]
            name.text = e.shownName
            desc.text = e.desc
            return v
        }
    }

    private class AstrHolder(val name: TextView, val desc: TextView)

    inner class InstalledAdapter : BaseAdapter() {
        override fun getCount(): Int = installed.size
        override fun getItem(p: Int): Any = installed[p]
        override fun getItemId(p: Int): Long = p.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val p = installed[position]
            val isSel = selectedIds.contains(p.id)
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (selecting && isSel) setBackgroundColor(Color.parseColor("#2280C1FF"))
            }
            if (selecting) {
                val isHelp = p.id == "help"
                row.addView(
                    TextView(context).apply {
                        text = if (isHelp) {
                            "\uD83D\uDD12"
                        } else if (isSel) {
                            "\u2611"
                        } else {
                            "\u2610"
                        }
                        textSize = 18f
                        setPadding(0, 0, dp(8), 0)
                        setTextColor(color(if (isHelp) R.color.textSub else R.color.colorPrimary))
                    },
                )
            }
            val col = LinearLayout(context).apply { orientation = VERTICAL }
            col.addView(
                TextView(context).apply {
                    text = "${p.name} v${p.version}  ${if (p.enabled) "\uD83D\uDFE2" else "\u26AA"}"
                    textSize = 12f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(color(R.color.textMain))
                },
            )
            if (p.id == "netdisk") {
                val tagRow = LinearLayout(context).apply { orientation = HORIZONTAL }
                col.addView(tagRow)
                for (plat in netdiskPlatforms) {
                    val logged = Netdisk.hasLoginTicket(plat.id)
                    tagRow.addView(
                        TextView(context).apply {
                            text = plat.name + if (logged) " \u2713" else ""
                            textSize = 10f
                            setTextColor(Color.parseColor(if (logged) "#2E7D32" else "#C62828"))
                        },
                    )
                }
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return row
        }
    }
}
