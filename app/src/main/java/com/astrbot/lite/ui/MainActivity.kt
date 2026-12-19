package com.astrbot.lite.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.astrbot.lite.R
import com.astrbot.lite.core.AccountManager
import com.astrbot.lite.core.Config
import com.astrbot.lite.service.BotService
import com.astrbot.lite.ui.tabs.AccountTab
import com.astrbot.lite.ui.tabs.ModelTab
import com.astrbot.lite.ui.tabs.PersonaTab
import com.astrbot.lite.ui.tabs.PluginTab
import com.astrbot.lite.ui.tabs.SettingsTab
import java.util.HashMap

/**
 * 主控制台：底部 5 个标签（人设卡 / 账号 / 模型 / 插件 / 设置）
 */
class MainActivity : Activity() {

    companion object {
        const val TAB_ACCOUNT = 0
        const val TAB_PERSONA = 1
        const val TAB_MODEL = 2
        const val TAB_PLUGIN = 3
        const val TAB_SETTINGS = 4
    }

    private lateinit var content: FrameLayout
    private lateinit var accountTab: AccountTab
    private lateinit var personaTab: PersonaTab
    private lateinit var modelTab: ModelTab
    private lateinit var pluginTab: PluginTab
    private lateinit var settingsTab: SettingsTab

    private val tabs = HashMap<Int, Pair<TextView, View>>()
    private var currentTab = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        content = findViewById(R.id.content)
        showLastCrashIfAny()

        accountTab = AccountTab(this)
        personaTab = PersonaTab(this)
        modelTab = ModelTab(this)
        pluginTab = PluginTab(this)
        settingsTab = SettingsTab(this)

        listOf(accountTab, personaTab, modelTab, pluginTab, settingsTab).forEach {
            content.addView(
                it,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        tabs[TAB_ACCOUNT] = findViewById<TextView>(R.id.tabAccount) to accountTab
        tabs[TAB_PERSONA] = findViewById<TextView>(R.id.tabPersona) to personaTab
        tabs[TAB_MODEL] = findViewById<TextView>(R.id.tabModel) to modelTab
        tabs[TAB_PLUGIN] = findViewById<TextView>(R.id.tabPlugin) to pluginTab
        tabs[TAB_SETTINGS] = findViewById<TextView>(R.id.tabSettings) to settingsTab

        for ((idx, pair) in tabs) {
            pair.first.setOnClickListener { switchTab(idx) }
            // 机顶盒 DPad：底部页签设为可聚焦，方向键可左右移动到页签、确定键切页
            pair.first.isFocusable = true
            pair.first.isClickable = true
            DpadFocus.highlight(pair.first)
        }
        // 机顶盒 DPad 焦点增强：给所有可交互控件套醒目的焦点高亮，方向键移动时能看清光标在哪
        DpadFocus.apply(findViewById<android.view.View>(R.id.content))
        DpadFocus.apply(findViewById<android.view.View>(R.id.bottomBar))
        switchTab(TAB_ACCOUNT)

        requestNotifPermissionIfNeeded()
        requestStoragePermissionIfNeeded()
        autoStartBotIfEnabled()
    }

    /** 1.7.125 排障：上次崩溃栈（若有）启动时先弹出来，内容可长按复制反馈。
     *  1.7.161：保留 crash_last.txt 并同步一份到下载目录，方便 adb/文件管理器直接拉取堆栈，
     *  不再"读完即删"导致崩溃栈丢失（闪退发生在启动之后，读删时机太早）。 */
    private fun showLastCrashIfAny() {
        try {
            val f = java.io.File(getExternalFilesDir(null) ?: filesDir, "crash_last.txt")
            if (!f.isFile) return
            val text = f.readText()
            // 不再删除源文件；另存一份到公共下载目录便于外拉
            try {
                @Suppress("DEPRECATION")
                val dl = java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                    "AstrBotLite-crash-" + java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.getDefault())
                        .format(java.util.Date()) + ".txt",
                )
                dl.writeText(text)
            } catch (_: Throwable) {
            }
            // 修复（1.7.179）：启动页已弹过同一份崩溃栈时不再重复弹（拷贝仍保留，便于外拉）
            if (InitActivity.crashDialogShown) return
            // 1.7.397：同一份崩溃栈最多提示 3 次，避免每次启动都被弹窗打扰；
            // 新崩溃会覆盖 crash_last.txt，内容指纹变化后计数自动归零，可再次提示。
            val sp = getSharedPreferences("crash_prompt", MODE_PRIVATE)
            val sig = text.length.toString() + "-" + text.hashCode()
            var shown = sp.getInt("shown_count", 0)
            if (sp.getString("sig", "") != sig) {
                shown = 0
                sp.edit().putString("sig", sig).apply()
            }
            if (shown >= 3) return
            sp.edit().putInt("shown_count", shown + 1).apply()
            android.app.AlertDialog.Builder(this)
                .setTitle("上次运行崩溃了（内容可长按选择复制）")
                .setMessage(text.take(4000))
                .setPositiveButton("知道了", null)
                .showFitted(this, fitHeight = true)
        } catch (_: Throwable) {
        }
    }

    /** 之前启用过机器人：打开应用就自动启动，实现“点开即用” */
    private fun autoStartBotIfEnabled() {
        // 以账号自身的启用状态为准：关闭应用前在运行的账号，重新打开后要自动恢复运行；
        // 主动停过的账号保持停止（旧版只看全局 botEnabled，停止操作不会被记住）
        val accounts = AccountManager.loadAll()
        val shouldStart = if (accounts.isEmpty()) Config.botEnabled else accounts.any { it.enabled }
        if (!shouldStart) return
        val e = BotService.engine()
        if (e == null || !e.isRunning) {
            BotService.start(this)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 不重建 Activity：让各页签按新的窗口尺寸原地调整布局，保留当前页签、滚动位置和焦点状态。
        // 用 post 等配置变更后的窗口尺寸稳定再排，避免拿到旧 bounds。
        content.post {
            accountTab.relayout()
            personaTab.relayout()
            modelTab.relayout()
            pluginTab.relayout()
            settingsTab.relayout()
            DpadFocus.apply(content)
            DpadFocus.apply(findViewById<View>(R.id.bottomBar))
        }
    }

    override fun onResume() {
        super.onResume()
        accountTab.attach()
        // 修复（1.7.183）：从后台回到前台时，若停留在设置页，日志监听已在 onPause 注销，
        // 这里按当前页签补挂，否则设置页日志从此不再实时追加
        when (currentTab) {
            TAB_SETTINGS -> settingsTab.onAttachForLog()
        }
    }

    override fun onPause() {
        super.onPause()
        accountTab.detach()
        settingsTab.onDetach()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val kc = event.keyCode
        val action = event.action
        val isDpad = kc == KeyEvent.KEYCODE_DPAD_UP ||
            kc == KeyEvent.KEYCODE_DPAD_DOWN ||
            kc == KeyEvent.KEYCODE_DPAD_LEFT ||
            kc == KeyEvent.KEYCODE_DPAD_RIGHT ||
            kc == KeyEvent.KEYCODE_DPAD_CENTER ||
            kc == KeyEvent.KEYCODE_ENTER ||
            kc == KeyEvent.KEYCODE_BACK
        if (isDpad && currentTab == TAB_PLUGIN) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (pluginTab.handleDpadKey(kc, event)) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (personaTab.onActivityResult(requestCode, resultCode, data)) return
        if (pluginTab.onActivityResult(requestCode, resultCode, data)) return
        if (requestCode == SettingsTab.REQ_IMPORT_CONFIG) {
            SettingsTab.handleImportConfigResult(this, resultCode, data)
            return
        }
    }

    /** 公开供子 Tab（如插件页账号卡、账号页模型选择）跨页跳转使用；0=账号 */
    fun switchTab(idx: Int) {
        if (idx == currentTab) return
        // 离开设置页：注销日志监听（否则监听器随切页累积，日志重复显示且泄漏旧页面）
        if (currentTab == TAB_SETTINGS) settingsTab.onDetach()
        currentTab = idx
        for ((i, pair) in tabs) {
            val tv = pair.first
            val on = i == idx
            pair.second.visibility = if (on) View.VISIBLE else View.GONE
            // 1.7.400：图标 + 文字页签；选中态 = 浅主色胶囊底 + 主色图标文字（1.7.402 回归蓝色）
            val tint = resources.getColor(if (on) R.color.colorPrimary else R.color.textSub, null)
            tv.setTextColor(tint)
            tv.setTypeface(tv.typeface, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            tv.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(tint)
            tv.background = if (on) resources.getDrawable(R.drawable.tab_pill, null) else null
            com.astrbot.lite.ui.DpadFocus.syncBase(tv)
        }
        when (idx) {
            TAB_ACCOUNT -> accountTab.attach()
            TAB_PERSONA -> personaTab.refresh()
            TAB_MODEL -> modelTab.refresh()
            TAB_PLUGIN -> pluginTab.refresh()
            TAB_SETTINGS -> settingsTab.refresh()
        }
        // 机顶盒 DPad：切页后把焦点放到新页第一个可操作控件，方向键即可开始操作
        val shown = tabs[idx]?.second
        shown?.post {
            if (shown.isShown) {
                // 账号页优先落账号卡；模型页优先落第一张供应商卡的模型行，而不是右上角按钮
                when (idx) {
                    TAB_ACCOUNT -> accountTab.focusFirstCard()
                    TAB_MODEL -> modelTab.focusFirst()
                    else -> DpadFocus.firstFocusable(shown)?.requestFocus()
                }
            }
        }
    }

    /** 页签选中指示已改为胶囊底色（1.7.400），保留空实现兼容旧调用点 */
    private fun updateTabIndicator(tv: TextView, on: Boolean) {
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    /** Android 9 及以下申请存储权限（聊天记录/导出文件） */
    private fun requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT <= 28) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                    ),
                    200,
                )
            }
        }
    }
}
