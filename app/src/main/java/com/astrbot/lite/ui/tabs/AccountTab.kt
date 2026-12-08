package com.astrbot.lite.ui.tabs

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.astrbot.lite.R
import com.astrbot.lite.core.Account
import com.astrbot.lite.core.AccountManager
import com.astrbot.lite.core.AiPool
import com.astrbot.lite.core.PersonaManager
import com.astrbot.lite.service.BotService

/**
 * 账号标签页：账号卡网格 + 底部菜单（启动/停止、重启、设置账号、删除）。
 * 底层由 BotService 按 accountId 缓存独立 BotEngine，支持多账号同时在线。
 */
class AccountTab(private val act: Activity) : LinearLayout(act) {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var gridContainer: LinearLayout
    private lateinit var tvCount: TextView

    /** 上次渲染的账号卡内容签名：3 秒轮询内容没变就不重建，避免焦点被反复重置 */
    private var lastCardsSignature = ""
    private val refreshRunnable = object : Runnable {
        override fun run() {
            updateCards()
            handler.postDelayed(this, 3000L)
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))

        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addView(
            top,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        top.addView(
            TextView(context).apply {
                text = "账号"
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        tvCount = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.textSub))
        }
        top.addView(tvCount)

        val scroll = ScrollView(context)
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        gridContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        scroll.addView(gridContainer)

        updateCards()
    }

    fun attach() {
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    fun detach() {
        handler.removeCallbacks(refreshRunnable)
    }

    /** 兼容 MainActivity.onActivityResult 调用（AccountTab 暂无该需求，直接返回 false） */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?): Boolean = false

    fun refresh() {
        updateCards()
    }

    /** 横竖屏切换后按新宽度重排卡片（1.7.385）：窄屏单列，宽屏保持双列 */
    fun relayout() {
        lastCardsSignature = ""
        updateCards()
        focusFirstCard()
    }

    /** 进入账号页时焦点落在第一张账号卡，而不是卡内的「模型」行；按下键再进入模型行 */
    fun focusFirstCard() {
        post {
            val first = AccountManager.loadAll().firstOrNull()
            val target = if (first != null) {
                gridContainer.findViewWithTag<View>("acc:" + first.id)
            } else {
                gridContainer.findViewWithTag<View>("add")
            }
            target?.requestFocus()
        }
    }

    private fun updateCards() {
        if (!::gridContainer.isInitialized) return
        val accounts = AccountManager.loadAll()
        // 内容签名：在线状态/模型选择/人设/激活账号都没变时不重建，焦点自然保持稳定
        val personaName = try {
            PersonaManager.active().name
        } catch (_: Throwable) {
            ""
        }
        val sig = buildString {
            append("active=").append(AccountManager.activeId()).append("|persona=").append(personaName)
            val def = AiPool.effectiveChatEntry()
            append("|pool=").append(AiPool.list().size).append(',').append(def?.id.orEmpty())
                .append(',').append(def?.name.orEmpty()).append(',').append(def?.let { AiPool.defaultModelOf(it) }.orEmpty())
            for (a in accounts) {
                val e = BotService.engines()[a.id]
                append("|").append(a.id).append(',').append(a.name).append(',').append(a.appId)
                    .append(',').append(a.env).append(',').append(a.chatEntryId).append(',').append(a.chatModel)
                    .append(',').append(e?.isOnline).append(',').append(e?.isRunning)
                    .append(',').append(e?.lastErrorDetail.orEmpty().take(40))
            }
        }
        if (sig == lastCardsSignature) return
        lastCardsSignature = sig
        // 重建前记下当前焦点（账号卡/模型行）的稳定标记，重建后恢复，
        // 否则遥控器焦点会被踢走（用户实测「焦点很不对劲」）
        val focused = gridContainer.findFocus()
        val focusTag = focused?.tag as? String
        tvCount.text = accounts.size.toString() + " 个账号"
        gridContainer.removeAllViews()

        val cols = if (com.astrbot.lite.ui.ScreenUtil.isNarrow(context)) 1 else 2
        var i = 0
        while (i < accounts.size) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                setPadding(0, 0, 0, dp(12))
            }
            gridContainer.addView(row)

            for (j in 0 until cols) {
                if (i + j < accounts.size) {
                    val acc = accounts[i + j]
                    val card = buildAccountCard(acc)
                    row.addView(
                        card,
                        LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f,
                        ).apply {
                            if (j > 0) marginStart = dp(6)
                            if (j < cols - 1) marginEnd = dp(6)
                        },
                    )
                } else {
                    row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                }
            }
            i += cols
        }

        val addRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        gridContainer.addView(addRow)
        addRow.addView(
            buildAddCard(),
            LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { if (cols > 1) marginEnd = dp(6) },
        )
        if (cols > 1) {
            addRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(6) })
        }
        post {
            com.astrbot.lite.ui.DpadFocus.apply(gridContainer)
            if (focusTag != null) {
                gridContainer.findViewWithTag<View>(focusTag)?.requestFocus()
                    ?: com.astrbot.lite.ui.DpadFocus.firstFocusable(gridContainer)?.requestFocus()
            }
        }
    }

    private fun buildAccountCard(acc: Account): View {
        // 1.7.299：在线 = 网关鉴权成功（READY），连接中 = 引擎在跑但还没 READY。
        // 旧版直接用 isRunning，AppID/Secret 无效时也显示“在线”。
        val eng = BotService.engines()[acc.id]
        val online = eng?.isOnline == true
        // 已出现连接错误（如凭证无效）→ 直接显示离线；只有“还没报过错”时才显示连接中
        val connecting = !online && eng?.isRunning == true && eng.lastErrorDetail.isBlank()

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            tag = "acc:" + acc.id
            // 1.7.404：不再用蓝框标记"激活账号"——用户未主动选择时容易被误认为选中态；
            // 所有账号卡统一细边框，激活与否不影响卡片外观
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(color(R.color.card))
                cornerRadius = 12 * resources.displayMetrics.density
                setStroke(dp(1), color(R.color.divider))
            }
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            clickOnTouch(this)
            setOnClickListener { openAccountMenu(acc) }
            com.astrbot.lite.ui.DpadFocus.highlightGroup(this)
        }

        card.addView(
            TextView(context).apply {
                text = acc.name
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
                setPadding(0, 0, 0, dp(6))
            },
        )

        card.addView(kvRow("环境", if (acc.env == "sandbox") "沙箱" else "正式"))
        card.addView(kvRowStatus("在线状态", online, connecting))
        card.addView(kvRow("AppID", maskAppId(acc.appId)))
        val persona = try {
            PersonaManager.active().name
        } catch (_: Throwable) {
            "—"
        }
        card.addView(kvRow("人设卡", persona))
        val (modelRow, modelValue) = buildModelRow(acc)
        card.addView(modelRow)
        // 方向键：卡片上按下 → 进入模型行；模型行上按上 → 回到卡片
        card.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN && card.isFocused()) {
                modelValue.requestFocus()
                true
            } else {
                false
            }
        }
        modelValue.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                card.requestFocus()
                true
            } else {
                false
            }
        }

        return card
    }

    private fun buildModelRow(acc: Account): Pair<View, TextView> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        row.addView(
            TextView(context).apply {
                text = "模型"
                textSize = 11f
                setTextColor(color(R.color.textSub))
                width = dp(60)
            },
        )
        val explicit = acc.chatEntryId.isNotBlank()
        val value = TextView(context).apply {
            text = modelLabel(acc) + "  ›"
            textSize = 12f
            setTextColor(if (explicit) color(R.color.colorPrimary) else color(R.color.textMain))
            setPadding(dp(6), dp(4), dp(6), dp(4))
            tag = "model:" + acc.id
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            com.astrbot.lite.ui.DpadFocus.highlight(this)
            clickOnTouch(this)
            setOnClickListener { showModelChooser(acc) }
        }
        row.addView(
            value,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row to value
    }

    private fun modelLabel(acc: Account): String {
        if (acc.chatEntryId.isBlank()) {
            val def = AiPool.effectiveChatEntry()
            return if (def == null) {
                "跟随默认（未配置）"
            } else {
                "跟随默认 · ${def.name} · " + AiPool.defaultModelOf(def).ifBlank { "未配置模型" }
            }
        }
        val entry = AiPool.get(acc.chatEntryId)
            ?: return "供应商已删除，回退默认"
        return entry.name + " · " + acc.chatModel.ifBlank { AiPool.defaultModelOf(entry) }.ifBlank { "未配置模型" }
    }

    /** 账号级模型选择：顶部供应商横向排列，各自列出全部模型，点一下即选用 */
    private fun showModelChooser(acc: Account) {
        val entries = AiPool.list().filter {
            it.baseUrl.isNotBlank() && it.apiKey.isNotBlank() && AiPool.modelsOf(it).isNotEmpty()
        }
        if (entries.isEmpty()) {
            AlertDialog.Builder(act)
                .setTitle("选择模型")
                .setMessage("还没有可用的供应商。请先到「模型」页添加供应商和模型。")
                .setPositiveButton("去模型页") { _, _ ->
                    (act as? com.astrbot.lite.ui.MainActivity)?.switchTab(com.astrbot.lite.ui.MainActivity.TAB_MODEL)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val def = AiPool.effectiveChatEntry()
        val followRow = TextView(context).apply {
            text = (if (acc.chatEntryId.isBlank()) "✓ " else "") +
                "跟随默认" + (if (def == null) "（未配置）" else " · ${def.name} · " + AiPool.defaultModelOf(def).ifBlank { "未配置模型" })
            textSize = 13f
            setTextColor(if (acc.chatEntryId.isBlank()) color(R.color.colorPrimary) else color(R.color.textMain))
            setPadding(dp(6), dp(8), dp(6), dp(8))
            isFocusable = true
            isFocusableInTouchMode = true
            com.astrbot.lite.ui.DpadFocus.highlight(this)
            clickOnTouch(this)
            setOnClickListener {
                AccountManager.setChat(acc.id, "", "")
                updateCards()
                dismissDialog()
                focusModelRow(acc.id)
            }
        }
        col.addView(followRow)
        col.addView(
            TextView(context).apply {
                text = "选择供应商与模型："
                textSize = 11f
                setTextColor(color(R.color.textSub))
                setPadding(0, dp(4), 0, dp(2))
            },
        )
        val h = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val providerRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (e in entries) {
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            val usingProvider = acc.chatEntryId == e.id
            column.addView(
                TextView(context).apply {
                    text = (if (usingProvider) "✓ " else "") + e.name
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (usingProvider) color(R.color.colorPrimary) else color(R.color.textMain))
                    setPadding(0, dp(2), 0, dp(4))
                },
            )
            val current = if (usingProvider) acc.chatModel.ifBlank { AiPool.defaultModelOf(e) } else ""
            for (m in AiPool.modelsOf(e)) {
                val selected = usingProvider && m == current
                column.addView(
                    TextView(context).apply {
                        text = (if (selected) "✓ " else "") + m
                        textSize = 12f
                        setTextColor(if (selected) color(R.color.colorPrimary) else color(R.color.textMain))
                        setPadding(dp(4), dp(6), dp(4), dp(6))
                        isFocusable = true
                        isFocusableInTouchMode = true
                        com.astrbot.lite.ui.DpadFocus.highlight(this)
                        clickOnTouch(this)
                        setOnClickListener {
                            AccountManager.setChat(acc.id, e.id, m)
                            updateCards()
                            dismissDialog()
                            focusModelRow(acc.id)
                        }
                    },
                    LinearLayout.LayoutParams(dp(160), LinearLayout.LayoutParams.WRAP_CONTENT),
                )
            }
            providerRow.addView(column)
        }
        h.addView(
            providerRow,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        col.addView(h)
        // 供应商列横向排列、每列纵向多行：用网格顺序导航，左右在同列相邻、上下按视觉顺序，
        // 避免默认几何搜索把「跟随默认」（横跨全宽、中心居中）的下键算到中间列的 gpt-4o-mini
        com.astrbot.lite.ui.DpadFocus.chainGrid(col)
        val scroll = com.astrbot.lite.ui.DpadFocus.DragScrollView(context).apply {
            // 滚轮 + 按住拖动（onInterceptTouchEvent）都能滚动弹窗内容
            com.astrbot.lite.ui.DpadFocus.enableInnerScroll(this)
        }
        scroll.addView(col)
        val dlg = AlertDialog.Builder(act)
            .setTitle("选择模型 · " + acc.name)
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        modelChooserDialog = dlg
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                com.astrbot.lite.ui.DpadFocus.highlight(this)
                clickOnTouch(this)
            }
            followRow.requestFocus()
        }
        dlg.show()
    }

    private var modelChooserDialog: AlertDialog? = null

    private fun dismissDialog() {
        modelChooserDialog?.dismiss()
        modelChooserDialog = null
    }

    /** 选完模型后把遥控器焦点放回该账号的模型行 */
    private fun focusModelRow(accountId: String) {
        post {
            gridContainer.findViewWithTag<View>("model:" + accountId)?.requestFocus()
        }
    }

    private fun buildAddCard(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(20), dp(12), dp(20))
        tag = "add"
        // 1.7.403：卡片内只留一个加号，不再带文字/圆环
        background = resources.getDrawable(R.drawable.add_card_bg, null)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        addView(
            TextView(context).apply {
                text = "+"
                textSize = 34f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.colorPrimary))
            },
        )
        setOnClickListener { showAddAccountDialog() }
        com.astrbot.lite.ui.DpadFocus.highlightGroup(this)
    }

    private fun kvRow(k: String, v: String): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(3), 0, dp(3))
        }
        row.addView(
            TextView(context).apply {
                text = k
                textSize = 11f
                setTextColor(color(R.color.textSub))
                width = dp(60)
            },
        )
        row.addView(
            TextView(context).apply {
                text = v
                textSize = 13f
                setTextColor(color(R.color.textMain))
            },
        )
        return row
    }

    private fun kvRowStatus(k: String, online: Boolean, connecting: Boolean = false): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        row.addView(
            TextView(context).apply {
                text = k
                textSize = 11f
                setTextColor(color(R.color.textSub))
                width = dp(60)
            },
        )
        row.addView(
            TextView(context).apply {
                text = "\u25CF"
                textSize = 11f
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
                textSize = 13f
                setTextColor(color(R.color.textMain))
            },
        )
        return row
    }

    private fun maskAppId(id: String): String {
        if (id.length <= 6) return id
        return id.substring(0, 3) + "..." + id.substring(id.length - 3)
    }

    private fun openAccountMenu(acc: Account) {
        val online = BotService.engines()[acc.id]?.isRunning == true
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items.add(
            (if (online) "停止" else "启动") to {
                BotService.startAccount(act, acc.id, !online)
                Toast.makeText(act, acc.name + (if (online) " 已停止" else " 已启动"), Toast.LENGTH_SHORT).show()
                handler.postDelayed({ updateCards() }, 500)
            },
        )
        items.add(
            "重启" to {
                val eng = BotService.engines()[acc.id]
                if (eng != null) {
                    Toast.makeText(act, acc.name + " 正在重启…", Toast.LENGTH_SHORT).show()
                    eng.restart()
                    handler.postDelayed({ updateCards() }, 1000)
                } else {
                    Toast.makeText(act, acc.name + " 未在运行", Toast.LENGTH_SHORT).show()
                }
            },
        )
        items.add(
            "选择模型" to { showModelChooser(acc) },
        )
        items.add(
            "设置账号（QQ 接入）" to {
                val i = android.content.Intent(act, com.astrbot.lite.ui.WizardActivity::class.java)
                i.putExtra("account_id", acc.id)
                act.startActivity(i)
            },
        )
        if (AccountManager.loadAll().size > 1) {
            items.add(
                "删除此账号" to {
                    AlertDialog.Builder(act)
                        .setTitle("删除账号")
                        .setMessage("确定删除「" + acc.name + "」吗？此操作不可撤销。")
                        .setPositiveButton("删除") { _, _ ->
                            // 修复：先停服务（失败不阻断删除），再检查 remove 返回值
                            try {
                                BotService.startAccount(act, acc.id, false)
                            } catch (_: Throwable) {}
                            val ok = AccountManager.remove(acc.id)
                            if (ok) {
                                updateCards()
                                Toast.makeText(act, "已删除「" + acc.name + "」", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(act, "删除失败：账号不存在或为唯一账号", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                },
            )
        }
        showActionSheet(acc.name, items)
    }

    private fun showActionSheet(title: String, actions: List<Pair<String, () -> Unit>>) {
        val v = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val dlg = AlertDialog.Builder(act)
            .setTitle(title)
            .setView(v)
            .create()
        val buttons = mutableListOf<Button>()
        for ((label, action) in actions) {
            val b = Button(context).apply {
                text = label
                isFocusable = true
                isFocusableInTouchMode = true
                com.astrbot.lite.ui.DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            buttons.add(b)
            v.addView(
                b,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) },
            )
        }
        val cancel = Button(context).apply {
            text = "取消"
            isFocusable = true
            isFocusableInTouchMode = true
            com.astrbot.lite.ui.DpadFocus.highlight(this)
            clickOnTouch(this)
            setOnClickListener { dlg.dismiss() }
        }
        buttons.add(cancel)
        v.addView(
            cancel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            buttons.firstOrNull()?.requestFocus()
        }
        dlg.show()
    }

    private fun showAddAccountDialog() {
        val etName = EditText(context).apply {
            hint = "账号名称（如：主力号）"
            setTextSize(13f)
        }
        val etAppId = EditText(context).apply {
            hint = "AppID"
            setTextSize(13f)
        }
        val etSecret = EditText(context).apply {
            hint = "AppSecret"
            setTextSize(13f)
        }
        val spEnv = Spinner(context).apply {
            adapter = android.widget.ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                arrayOf("正式环境（prod）", "沙箱环境（sandbox）"),
            )
        }
        try {
            com.astrbot.lite.ui.DpadFocus.escapeSpinner(spEnv)
        } catch (_: Throwable) {}
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        col.addView(etName)
        col.addView(etAppId)
        col.addView(etSecret)
        col.addView(spEnv)

        val dlg = AlertDialog.Builder(act)
            .setTitle("新增账号")
            .setView(col)
            .setPositiveButton("添加") { _, _ ->
                val name = etName.text.toString().trim().ifEmpty {
                    "机器人" + (AccountManager.loadAll().size + 1)
                }
                val appId = etAppId.text.toString().trim()
                val secret = etSecret.text.toString().trim()
                if (appId.isEmpty()) {
                    Toast.makeText(act, "AppID 不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val env = if (spEnv.selectedItemPosition == 1) "sandbox" else "prod"
                AccountManager.add(name, appId, secret, "https://api.sgroup.qq.com", env)
                updateCards()
                Toast.makeText(act, "已添加「" + name + "」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            com.astrbot.lite.ui.ScreenUtil.fitDialogWindow(dlg, act)
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                com.astrbot.lite.ui.DpadFocus.highlight(this)
                clickOnTouch(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                com.astrbot.lite.ui.DpadFocus.highlight(this)
                clickOnTouch(this)
            }
            etName.requestFocus()
        }
        dlg.show()
    }

    /** 对话框/列表项「第一次点只获得焦点、不触发点击」的兼容：ACTION_UP 直接 performClick */
    private fun clickOnTouch(v: View) {
        val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var moved = false
        v.setOnTouchListener { view, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    moved = false
                    false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    // 超过阈值视为滑动：返回 false 让外层 ScrollView 接管，避免按住拖动滑不动列表
                    if (kotlin.math.abs(event.x - downX) > slop || kotlin.math.abs(event.y - downY) > slop) {
                        moved = true
                    }
                    false
                }
                android.view.MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (moved) {
                        // 拖动：不点击，也不消费事件（让 ScrollView 正常结束这次拖动）
                        false
                    } else if (
                        kotlin.math.abs(event.x - downX) <= slop &&
                        kotlin.math.abs(event.y - downY) <= slop
                    ) {
                        view.performClick()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int): Int = resources.getColor(id, null)
}
