package com.astrbot.lite.ui.tabs

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ListView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.astrbot.lite.R
import com.astrbot.lite.core.AccountManager
import com.astrbot.lite.core.AiPool
import com.astrbot.lite.core.AiPoolEntry
import com.astrbot.lite.core.ChatEngine
import com.astrbot.lite.core.ChatMsg
import com.astrbot.lite.core.Config
import com.astrbot.lite.core.Logs
import com.astrbot.lite.ui.DpadFocus

/**
 * 模型页：管理多个 OpenAI 兼容供应商。
 * 供应商卡横向排列，卡内列出该供应商的全部模型；点模型即设为全局默认对话模型。
 * 账号页可在此基础上为单个账号选择供应商/模型。
 */
class ModelTab(private val act: Activity) : LinearLayout(act) {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var body: LinearLayout
    private lateinit var tvCount: TextView
    private lateinit var btnAdd: Button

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
                text = "模型"
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        tvCount = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.textSub))
            setPadding(0, 0, dp(8), 0)
        }
        top.addView(tvCount)
        btnAdd = Button(context).apply {
            text = "添加供应商"
            textSize = 12f
            isFocusable = true
            isFocusableInTouchMode = true
            DpadFocus.highlight(this)
            clickOnTouch(this)
            setOnClickListener { showProviderDialog(null) }
        }
        top.addView(btnAdd)

        val scroll = ScrollView(context)
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        scroll.addView(
            body,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        refresh()
    }

    /** 横竖屏切换后按新宽度重排供应商卡片宽度，保留已加载的列表数据 */
    fun relayout() {
        refresh()
    }

    fun refresh() {
        if (!::body.isInitialized) return
        val entries = AiPool.list()
        tvCount.text = entries.size.toString() + " 个供应商"
        body.removeAllViews()
        if (entries.isEmpty()) {
            body.addView(buildEmpty())
        } else {
            val narrow = com.astrbot.lite.ui.ScreenUtil.isNarrow(context)
            val row = LinearLayout(context).apply { orientation = if (narrow) VERTICAL else HORIZONTAL }
            for (e in entries) {
                row.addView(
                    buildProviderCard(e),
                    LinearLayout.LayoutParams(
                        if (narrow) ViewGroup.LayoutParams.MATCH_PARENT else dp(250),
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (narrow) bottomMargin = dp(10) else marginEnd = dp(10)
                    },
                )
            }
            if (narrow) {
                // 窄屏：供应商卡片单列竖排，直接放进纵向 body，不用横向滚动容器
                body.addView(
                    row,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            } else {
                val h = HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    isFillViewport = true
                }
                h.addView(
                    row,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                body.addView(h)
            }
            body.addView(
                TextView(context).apply {
                    text = "提示：点供应商下的模型 → 设为全局默认；账号页可为单个账号单独选择。"
                    textSize = 11f
                    setTextColor(color(R.color.textSub))
                    setPadding(0, dp(10), 0, 0)
                },
            )
        }
        post { DpadFocus.apply(body) }
    }

    /** 刷新后把焦点放到第一张供应商卡的模型行；没有供应商则回到「添加供应商」 */
    fun focusFirst() {
        if (!::body.isInitialized) return
        post {
            // firstFocusable 在容器自身可聚焦时会退回容器（会得到"焦点在空白面板上、确定键无响应"），
            // 页面上有可操作控件时优先落到叶子控件，都没有才退回右上角按钮。
            val target = DpadFocus.firstFocusable(body)
                ?.takeIf { it !== body }
                ?: btnAdd
            target.requestFocus()
        }
    }

    private fun refreshAndFocus() {
        refresh()
        focusFirst()
    }

    private fun buildEmpty(): View {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(36), dp(16), dp(36))
        }
        box.addView(
            TextView(context).apply {
                text = "还没有供应商"
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
                gravity = Gravity.CENTER
            },
        )
        box.addView(
            TextView(context).apply {
                text = "添加 OpenAI 兼容供应商后，可在这里管理模型；账号页可直接选择。"
                textSize = 12f
                setTextColor(color(R.color.textSub))
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(14))
            },
        )
        box.addView(
            Button(context).apply {
                text = "添加供应商"
                textSize = 13f
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener { showProviderDialog(null) }
            },
        )
        if (Config.isAiConfigured()) {
            box.addView(
                Button(context).apply {
                    text = "从当前 AI 配置导入"
                    textSize = 13f
                    isFocusable = true
                    isFocusableInTouchMode = true
                    DpadFocus.highlight(this)
                    clickOnTouch(this)
                    setOnClickListener {
                        val e = AiPool.importFromConfig()
                        if (e == null) {
                            Toast.makeText(act, "当前 AI 配置不完整", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(act, "已导入「" + e.name + "」", Toast.LENGTH_SHORT).show()
                            refreshAndFocus()
                        }
                    }
                },
            )
        }
        return box
    }

    private fun buildProviderCard(e: AiPoolEntry): View {
        val isDefault = AiPool.assignedId("chat") == e.id
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(color(R.color.card))
                cornerRadius = 12 * resources.displayMetrics.density
                setStroke(
                    if (isDefault) dp(2) else dp(1),
                    if (isDefault) color(R.color.colorPrimary) else color(R.color.divider),
                )
            }
        }
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            TextView(context).apply {
                text = e.name
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.textMain))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (isDefault) {
            head.addView(
                TextView(context).apply {
                    text = "默认"
                    textSize = 10f
                    setTextColor(0xFFFFFFFF.toInt())
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(color(R.color.colorPrimary))
                        cornerRadius = 4 * resources.displayMetrics.density
                    }
                },
            )
        }
        card.addView(head)
        card.addView(
            TextView(context).apply {
                text = hostOf(e.baseUrl)
                textSize = 11f
                setTextColor(color(R.color.textSub))
                setPadding(0, dp(3), 0, dp(6))
            },
        )
        val models = AiPool.modelsOf(e)
        val effective = AiPool.defaultModelOf(e)
        card.addView(
            TextView(context).apply {
                text = if (models.isEmpty()) "模型（0）· 未添加模型" else "模型（${models.size}）· 点一下设为全局默认"
                textSize = 11f
                setTextColor(color(R.color.textSub))
                setPadding(0, 0, 0, dp(3))
            },
        )
        if (models.isEmpty()) {
            card.addView(
                TextView(context).apply {
                    text = "点「编辑」添加模型（可添加多个）"
                    textSize = 12f
                    setTextColor(color(R.color.textSub))
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                },
            )
        }
        for (m in models) {
            val active = isDefault && m == effective
            val row = TextView(context).apply {
                text = (if (active) "✓ " else "") + m
                textSize = 13f
                setTextColor(if (active) color(R.color.colorPrimary) else color(R.color.textMain))
                setPadding(dp(6), dp(6), dp(6), dp(6))
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    if (AiPool.setDefaultModel(e.id, m)) {
                        Toast.makeText(act, "默认模型：" + m, Toast.LENGTH_SHORT).show()
                        refreshAndFocus()
                    } else {
                        Toast.makeText(act, "供应商配置不完整，请先补全", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            if (active) {
                row.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x1480C1FF)
                    cornerRadius = 6 * resources.displayMetrics.density
                }
            }
            card.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(2) },
            )
        }
        val btnRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        if (!isDefault) {
            btnRow.addView(
                smallBtn("设为默认") {
                    if (AiPool.setChatDefault(e.id)) {
                        Toast.makeText(act, "已设为全局默认", Toast.LENGTH_SHORT).show()
                        refreshAndFocus()
                    } else {
                        val msg = if (AiPool.modelsOf(e).isEmpty()) "请先添加模型" else "供应商配置不完整，请先补全"
                        Toast.makeText(act, msg, Toast.LENGTH_SHORT).show()
                    }
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                },
            )
        }
        btnRow.addView(
            smallBtn("编辑") { showProviderDialog(e) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            },
        )
        btnRow.addView(
            smallBtn("删除") { confirmDelete(e) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(btnRow)
        return card
    }

    private fun smallBtn(text: String, onClick: () -> Unit): Button = Button(context).apply {
        this.text = text
        textSize = 11f
        minHeight = 0
        minWidth = 0
        setPadding(dp(4), dp(4), dp(4), dp(4))
        isFocusable = true
        isFocusableInTouchMode = true
        DpadFocus.highlight(this)
        clickOnTouch(this)
        setOnClickListener { onClick() }
    }

    private fun confirmDelete(e: AiPoolEntry) {
        val refs = AccountManager.loadAll().count { it.chatEntryId == e.id }
        val extra = if (refs > 0) "\n有 $refs 个账号正在使用，删除后将回退为跟随默认。" else ""
        val dlg = AlertDialog.Builder(act)
            .setTitle("删除供应商")
            .setMessage("确定删除「" + e.name + "」吗？此操作不可撤销。$extra")
            .setPositiveButton("删除") { _, _ ->
                AiPool.remove(e.id)
                AccountManager.clearChatRefs(e.id)
                Toast.makeText(act, "已删除「" + e.name + "」", Toast.LENGTH_SHORT).show()
                refreshAndFocus()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
            }
        }
        dlg.show()
    }

    /**
     * 1.7.453：输入框右侧带「粘贴」按钮（从剪贴板一键填入 Base URL / API Key）。
     * 手机/WSA 上手动敲长 URL 和密钥太慢，键盘也没有可靠的粘贴入口，这里直接读剪贴板。
     */
    private fun inputWithPaste(et: EditText): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            et,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            },
        )
        row.addView(
            Button(context).apply {
                text = "粘贴"
                textSize = 12f
                minWidth = 0
                minHeight = 0
                setPadding(dp(10), dp(4), dp(10), dp(4))
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    val text = clipboardText()
                    if (text.isNullOrBlank()) {
                        Toast.makeText(act, "剪贴板为空", Toast.LENGTH_SHORT).show()
                    } else {
                        et.setText(text.trim())
                        et.setSelection(et.text.length)
                        Toast.makeText(act, "已粘贴", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
        return row
    }

    /** 读剪贴板首项文本；无权限/空内容返回 null */
    private fun clipboardText(): String? {
        return try {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val clip = cm?.primaryClip
            if (clip == null || clip.itemCount <= 0) null
            else clip.getItemAt(0)?.coerceToText(act)?.toString()
        } catch (t: Throwable) {
            Logs.warn("[模型] 读取剪贴板失败：" + t.message)
            null
        }
    }

    private fun showProviderDialog(existing: AiPoolEntry?) {
        val etName = EditText(context).apply {
            hint = "供应商名称（如：我的 DeepSeek）"
            textSize = 13f
            setText(existing?.name.orEmpty())
        }
        val etBase = EditText(context).apply {
            hint = "Base URL（含 /v1，如 https://api.deepseek.com/v1）"
            textSize = 13f
            setText(existing?.baseUrl.orEmpty())
        }
        val etKey = EditText(context).apply {
            hint = "API Key"
            textSize = 13f
            setText(existing?.apiKey.orEmpty())
        }
        val tvResult = TextView(context).apply {
            textSize = 11f
            setTextColor(color(R.color.textSub))
            setPadding(0, dp(6), 0, 0)
        }
        val addedHint = TextView(context).apply {
            textSize = 11f
            setTextColor(color(R.color.textSub))
            setPadding(0, dp(4), 0, dp(2))
        }
        val etModelInput = EditText(context).apply {
            hint = "手动添加模型名，如 deepseek-chat"
            textSize = 13f
        }
        // 候选模型（保持顺序、去重）与勾选集合；勾选=保存时会添加
        val knownModels = LinkedHashSet<String>().also { s ->
            (existing?.let { AiPool.modelsOf(it) } ?: emptyList()).forEach { s.add(it) }
        }
        val checked = LinkedHashSet<String>().also { s -> knownModels.forEach { s.add(it) } }

        fun findKey(m: String): String? = knownModels.firstOrNull { it.equals(m, ignoreCase = true) }

        fun isChecked(m: String): Boolean = checked.any { it.equals(m, ignoreCase = true) }

        fun checkedModels(): List<String> = knownModels.filter { isChecked(it) }

        lateinit var renderList: () -> Unit
        lateinit var buildModelRow: (String, Boolean) -> View
        var modelRows: List<String> = emptyList()
        lateinit var modelAdapter: BaseAdapter
        lateinit var lvModels: ListView

        /** 点一行：切换勾选（不删除，避免「反选后模型消失」） */
        fun toggle(m: String) {
            val key = findKey(m) ?: return
            if (!checked.removeAll { it.equals(key, ignoreCase = true) }) checked.add(key)
            renderList()
        }

        fun addModel(raw: String) {
            val t = raw.trim()
            if (t.isBlank()) return
            val key = findKey(t) ?: t.also { knownModels.add(it) }
            checked.removeAll { it.equals(key, ignoreCase = true) }
            checked.add(key)
            renderList()
        }

        fun selectAll() {
            knownModels.forEach { checked.add(it) }
            renderList()
        }

        fun invertAll() {
            for (m in knownModels.toList()) {
                if (!checked.removeAll { it.equals(m, ignoreCase = true) }) checked.add(m)
            }
            renderList()
        }

        fun clearAll() {
            checked.clear()
            renderList()
        }

        // 底部「保存后当前使用」提示：ListView 外，只更新文字，不随勾选重建
        val selHint = TextView(context).apply {
            textSize = 10f
            setTextColor(color(R.color.textSub))
            setPadding(dp(2), dp(4), dp(2), 0)
        }

        fun renderList() {
            val rows = knownModels.toList()
            val checkedCount = checkedModels().size
            addedHint.text = when {
                rows.isEmpty() ->
                    "还没有模型（可手动添加，或先点「获取模型列表」，勾选的要保存才会生效）"
                else ->
                    "已勾选 $checkedCount / ${rows.size}（勾选后保存即添加）"
            }
            // 全选/反选/清空 行改为列表外的固定控件 headRow（只构建一次，见下方）
            // 模型行交给 ListView 的 adapter 渲染（见 modelAdapter），勾选态由 getView 反映
            val selNow = existing?.model?.takeIf { it.isNotBlank() && checked.any { x -> x == it } }
                ?: checkedModels().firstOrNull().orEmpty()
            selHint.text = "保存后当前使用：「" + selNow.ifBlank { "未选" } + "」，可在模型卡/账号页切换"
            selHint.visibility = if (checked.isNotEmpty()) View.VISIBLE else View.GONE
            // 只刷新 adapter：ListView 原生滚动位置/焦点不受影响，勾选态由 getView 反映
            modelRows = rows
            modelAdapter.notifyDataSetChanged()
        }

        buildModelRow = { m, isChecked ->
            // 行本身不接焦点：和插件页一致，由 ListView 统一持有焦点并高亮选中行，
            // 勾选交给我们装在 ListView 上的 setOnItemClickListener 处理。
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = false
                isFocusable = false
            }
            val box = TextView(context).apply {
                text = if (isChecked) "✓" else ""
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 4 * resources.displayMetrics.density
                    setColor(if (isChecked) color(R.color.colorPrimary) else Color.TRANSPARENT)
                    setStroke(dp(1), if (isChecked) color(R.color.colorPrimary) else color(R.color.divider))
                }
            }
            row.addView(box, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            row.addView(
                TextView(context).apply {
                    text = m
                    textSize = 13f
                    setTextColor(if (isChecked) color(R.color.textMain) else color(R.color.textSub))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            row
        }
        renderList = ::renderList

        // 模型列表用 ListView（和插件页一致）：AbsListView 原生支持鼠标滚轮/触摸滚动，
        // 不需要任何自定义兼容；之前用 ScrollView + 各种触摸 hack 反而滚不动。
        modelAdapter = object : BaseAdapter() {
            override fun getCount(): Int = modelRows.size
            override fun getItem(p: Int): Any = modelRows[p]
            override fun getItemId(p: Int): Long = p.toLong()
            override fun getView(p: Int, convertView: View?, parent: ViewGroup): View {
                val m = modelRows[p]
                // 每行重新构建（行不多，开销可忽略）：勾选态直接反映 checked 集合
                return buildModelRow(m, isChecked(m))
            }
        }
        // 关键：Android 的 ACTION_SCROLL 不会走 OnGenericMotionListener（源码里
        // View.dispatchGenericMotionEvent 对非 hover 事件直接调 onGenericMotionEvent），
        // 所以之前不管给 ListView 还是外层 ScrollView 设 listener 都毫无效果、日志也没有。
        // 必须子类化 ListView 重写 onGenericMotionEvent，才能真正接管滚轮并调低灵敏度。
        lvModels = object : ListView(context) {
            override fun onGenericMotionEvent(event: android.view.MotionEvent): Boolean {
                val vs = event.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL)
                val wheel = event.action == android.view.MotionEvent.ACTION_SCROLL ||
                    (event.action == android.view.MotionEvent.ACTION_HOVER_MOVE && vs != 0f)
                if (wheel && vs != 0f) {
                    // 一格滚轮约 16dp（半行），单次最多 32dp，接近桌面端的细腻手感
                    val d = resources.displayMetrics.density
                    val dy = (-vs * d * 16f).coerceIn(-32f * d, 32f * d).toInt()
                    android.util.Log.e("WHEEL", "list action=${event.action} vs=$vs dy=$dy")
                    if (dy != 0) {
                        scrollListBy(dy)
                        return true
                    }
                }
                return super.onGenericMotionEvent(event)
            }
        }.apply {
            adapter = modelAdapter
            isFocusable = true
            isFocusableInTouchMode = true
            choiceMode = ListView.CHOICE_MODE_NONE
        }

        // 模型列表：ListView 原生支持鼠标滚轮/触摸滚动（与插件页两处列表一致），
        // 不接子控件焦点，选中行高亮交给 selector，勾选在 onItemClick 里处理。
        lvModels.setItemsCanFocus(false)
        lvModels.selector = GradientDrawable().apply {
            setColor(Color.parseColor("#2280C1FF"))
            cornerRadius = 6 * resources.displayMetrics.density
        }
        lvModels.dividerHeight = dp(1)
        lvModels.setOnItemClickListener { _, _, position, _ ->
            val m = modelRows.getOrNull(position) ?: return@setOnItemClickListener
            toggle(m)
        }

        // 全选/反选/清空：列表外的固定一行，只构建一次（不再随勾选重建）
        val headRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        headRow.addView(
            TextView(context).apply {
                text = "选择要添加的模型"
                textSize = 11f
                setTextColor(color(R.color.textSub))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        for ((t, fn) in listOf(
            "全选" to { selectAll() },
            "反选" to { invertAll() },
            "清空" to { clearAll() },
        )) {
            headRow.addView(
                Button(context).apply {
                    text = t
                    textSize = 11f
                    minWidth = 0
                    minHeight = 0
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    isFocusable = true
                    isFocusableInTouchMode = true
                    DpadFocus.highlight(this)
                    clickOnTouch(this)
                    setOnClickListener { fn() }
                },
            )
        }

        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        col.addView(label("名称"))
        col.addView(etName)
        col.addView(label("Base URL"))
        col.addView(inputWithPaste(etBase))
        col.addView(label("API Key"))
        col.addView(inputWithPaste(etKey))
        col.addView(label("模型（多选，勾选后保存）"))
        col.addView(addedHint)
        col.addView(headRow)
        val addModelRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        addModelRow.addView(
            etModelInput,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            },
        )
        addModelRow.addView(
            Button(context).apply {
                text = "添加"
                textSize = 12f
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    // 取文本后清空输入框（取文本/清空都在 addModel 重建列表之前完成）
                    val raw = etModelInput.text.toString()
                    val keep = etModelInput.hasFocus()
                    etModelInput.setText("")
                    addModel(raw)
                    // 仅当焦点原本在输入框（遥控器路径）时恢复；鼠标点击按钮会拿走焦点，
                    // 此时强制抢回焦点会打断输入法，连续输入反而失效
                    if (keep) etModelInput.post { etModelInput.requestFocus() }
                }
            },
        )
        col.addView(addModelRow)
        col.addView(
            lvModels,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                // 0 + weight=1：弹窗高度固定后，列表弹性吃掉剩余空间，
                // 内容永远一屏装下、底部提示不会被弹窗边框裁掉（同插件页 ListView 布局方式）。
                0,
                1f,
            ),
        )
        col.addView(selHint)
        val fetchRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        fetchRow.addView(
            Button(context).apply {
                text = "获取模型列表"
                textSize = 12f
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    val base = etBase.text.toString().trim()
                    val key = etKey.text.toString().trim()
                    if (base.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先填写 Base URL"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (!isHttpUrl(base)) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "Base URL 无效：需以 http:// 或 https:// 开头"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (key.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先填写 API Key"
                        etKey.requestFocus()
                        return@setOnClickListener
                    }
                    tvResult.setTextColor(color(R.color.textSub))
                    tvResult.text = "正在获取模型列表..."
                    Thread {
                        val result = try {
                            ChatEngine.listModels(base, key)
                        } catch (e: Exception) {
                            "获取失败：" + (e.message ?: e.javaClass.simpleName)
                        }
                        handler.post {
                            // 1.7.461：模型行可能带「（文生图）」这类标注，只作提示，不能存进模型名
                            val names = result.split("\n").map { it.trim() }
                                .filter { it.isNotBlank() && !it.startsWith("无") && !it.startsWith("获取失败") && !it.startsWith("提示：") }
                            val shown = names.size
                            val real = names.map { it.replace(Regex("（[^）]*）$"), "").trim() }
                                .filter { it.isNotBlank() }
                            if (real.isEmpty()) {
                                tvResult.setTextColor(color(R.color.err))
                                tvResult.text = result.take(300)
                            } else {
                                for (n in real) knownModels.add(n)
                                tvResult.setTextColor(color(R.color.ok))
                                tvResult.text = "已获取 $shown 个模型，勾选后点「保存」"
                                renderList()
                            }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            },
        )
        fetchRow.addView(
            Button(context).apply {
                text = "全部勾选"
                textSize = 12f
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    if (knownModels.isEmpty()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先手动添加或「获取模型列表」"
                        return@setOnClickListener
                    }
                    selectAll()
                    tvResult.setTextColor(color(R.color.ok))
                    tvResult.text = "已全选 ${knownModels.size} 个模型"
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            },
        )
        fetchRow.addView(
            Button(context).apply {
                text = "测试"
                textSize = 12f
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    val base = etBase.text.toString().trim()
                    val key = etKey.text.toString().trim()
                    val model = existing?.model?.takeIf { it.isNotBlank() && checkedModels().contains(it) }
                        ?: checkedModels().firstOrNull().orEmpty()
                    if (base.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先填写 Base URL"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (!isHttpUrl(base)) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "Base URL 无效：需以 http:// 或 https:// 开头"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (key.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先填写 API Key"
                        etKey.requestFocus()
                        return@setOnClickListener
                    }
                    if (model.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请先添加模型"
                        etModelInput.requestFocus()
                        return@setOnClickListener
                    }
                    tvResult.setTextColor(color(R.color.textSub))
                    tvResult.text = "正在测试..."
                    Thread {
                        try {
                            val r = ChatEngine.chatWith(
                                base,
                                key,
                                model,
                                listOf(ChatMsg("user", "你好，请只回复四个字：连接成功")),
                            )
                            handler.post {
                                tvResult.setTextColor(color(R.color.ok))
                                tvResult.text = "✅ " + r.take(160)
                            }
                        } catch (e: Exception) {
                            handler.post {
                                tvResult.setTextColor(color(R.color.err))
                                tvResult.text = "❌ " + (e.message ?: "测试失败").take(200)
                            }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        col.addView(fetchRow)
        col.addView(tvResult)
        col.addView(
            TextView(context).apply {
                text = "Base URL 必须 http(s):// 开头并包含 /v1；搜索/工具调用会在此基础上拼 /chat/completions。"
                textSize = 10f
                setTextColor(color(R.color.textSub))
                setPadding(0, dp(8), 0, 0)
            },
        )
        // 注意：必须在 renderList() 之后调用 chainGrid——它按当前控件树建顺序表并装方向键监听，
        // 反过来（先 chainGrid 再 renderList）会导致顺序表里没有列表行、且部分控件重复装监听。
        renderList()

        // 左右键：让「获取模型列表 / 全部勾选 / 测试」等同一行按钮按视觉顺序移动，
        // 而不是被默认几何 focusSearch 跳到下一行（实测会从「全部勾选」跳到下方的「测试」）
        // 焦点链不在 col 上做：改用 chainScrollView(scroll)（见 setOnShowListener），
        // 与插件页弹窗一致——列表算一个节点、内部由它自己滚动，按钮从左到右逐个走。

        // 不套外层 ScrollView：整窗一屏显示，避免外层滚动条与 ListView 争抢鼠标滚轮。
        // 模型多时由 ListView 自己在固定高度内滚动（同插件页，无外层滚动条）。
        val dlg = AlertDialog.Builder(act)
            .setTitle(if (existing == null) "添加供应商" else "编辑供应商")
            .setView(col)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            // 固定弹窗尺寸（直接改 window attributes，比 setLayout 可靠）：
            // 高度确定后，ListView 的 weight 才能弹性分配剩余空间，
            // 模型再多也只在列表内部滚动，底部提示文字永远不会被弹窗边框裁掉。
            // 1.7.392：高度改用所属 Activity 窗口的真实高度——自由窗口缩小时
            // currentWindowMetrics 仍返回整屏，会把「取消/保存」顶出窗口外。
            dlg.window?.let { w ->
                val lp = w.attributes
                lp.width = com.astrbot.lite.ui.ScreenUtil.dialogWidth(
                    act,
                    com.astrbot.lite.ui.ScreenUtil.bounds(act),
                )
                lp.height = com.astrbot.lite.ui.ScreenUtil.realWindowHeight(act)
                w.attributes = lp
            }
            col.layoutParams = (col.layoutParams ?: android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )).apply {
                width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            }
            // AlertDialog 的内容区自带一层包裹 ScrollView（alert_dialog 布局里的 scrollView），
            // 鼠标滚轮一直被它先消费：表现为滚轮滚的是整个弹窗、里面的模型列表收不到事件，
            // 灵敏度怎么调都没变化。这里把它找出来：① 去掉它的滚动条；② 由它统一接管滚轮，
            // 鼠标在列表区域内就滚动列表（音量按 22dp/格，单次最多 44dp），否则吞掉不滚弹窗。
            val inner = findScrollView(dlg.window?.decorView)
            // 1.7.392：窗口拖大/缩小时弹窗宽高实时跟随（拉伸回大窗口要恢复）
            com.astrbot.lite.ui.ScreenUtil.followHostDialog(dlg, act) {
                dlg.window?.let { w ->
                    val lp = w.attributes
                    lp.width = com.astrbot.lite.ui.ScreenUtil.dialogWidth(
                        act,
                        com.astrbot.lite.ui.ScreenUtil.bounds(act),
                    )
                    lp.height = com.astrbot.lite.ui.ScreenUtil.realWindowHeight(act)
                    w.attributes = lp
                }
            }
            inner?.apply {
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                setOnGenericMotionListener { _, ev ->
                    // 兼容两种滚轮上报方式：标准 ACTION_SCROLL，以及部分桌面环境用
                    // ACTION_HOVER_MOVE 携带 AXIS_VSCROLL 上报滚轮
                    val vs = ev.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL)
                    val wheel = ev.action == android.view.MotionEvent.ACTION_SCROLL ||
                        (ev.action == android.view.MotionEvent.ACTION_HOVER_MOVE && vs != 0f)
                    if (wheel && vs != 0f) {
                        val d = resources.displayMetrics.density
                        val dy = (-vs * d * 22f).coerceIn(-44f * d, 44f * d).toInt()
                        android.util.Log.e("WHEEL", "action=${ev.action} vs=$vs dy=$dy")
                        if (dy != 0) lvModels.scrollListBy(dy)
                        true
                    } else {
                        false
                    }
                }
            }
            val negative = dlg.getButton(AlertDialog.BUTTON_NEGATIVE)
            negative?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
            }
            val positive = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            positive?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                DpadFocus.highlight(this)
                clickOnTouch(this)
                setOnClickListener {
                    val base = etBase.text.toString().trim()
                    val key = etKey.text.toString().trim()
                    // 不用 Toast（部分设备/桌面环境不显示），直接在弹窗里给出可见错误并聚焦缺失项；
                    // Base URL 格式优先校验，避免填了非法地址却只提示缺模型
                    if (base.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请填写 Base URL（需包含 /v1）"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (!isHttpUrl(base)) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "Base URL 无效：需以 http:// 或 https:// 开头"
                        etBase.requestFocus()
                        return@setOnClickListener
                    }
                    if (key.isBlank()) {
                        tvResult.setTextColor(color(R.color.err))
                        tvResult.text = "请填写 API Key"
                        etKey.requestFocus()
                        return@setOnClickListener
                    }
                    val name = etName.text.toString().trim().ifBlank { hostOf(base) }
                    // 供应商可保存多个模型：只保存勾选的；没勾就用第一个勾选模型作为当前模型
                    val models = checkedModels()
                    val selected = existing?.model?.takeIf { it.isNotBlank() && models.any { m -> m == it } }
                        ?: models.firstOrNull().orEmpty()
                    val entry = AiPoolEntry(
                        id = existing?.id ?: "provider_" + System.currentTimeMillis(),
                        name = name,
                        baseUrl = base,
                        apiKey = key,
                        model = selected,
                        fallbackModel = existing?.fallbackModel.orEmpty(),
                        idleModel = existing?.idleModel.orEmpty(),
                        models = models,
                    )
                    AiPool.add(entry)
                    Logs.info(
                        "[模型] 已保存供应商「${entry.name}」：${entry.baseUrl} / " +
                            selected.ifBlank { "未添加模型" } + "（共 ${models.size} 个模型）",
                    )
                    Toast.makeText(act, "已保存「" + entry.name + "」", Toast.LENGTH_SHORT).show()
                    refreshAndFocus()
                    dlg.dismiss()
                }
            }
            // 无外层 ScrollView，用 chainGrid 按视觉顺序逐组件建焦点链：
            // 上下逐组件走，左右在同行按钮间移动；ListView 内部的行导航交给它自己原生处理。
            DpadFocus.chainGrid(col)
            etBase.requestFocus()
        }
        dlg.show()
    }

    private fun label(t: String): TextView = TextView(context).apply {
        text = t
        textSize = 12f
        setPadding(0, dp(8), 0, dp(2))
    }

    /** 递归找第一个 ScrollView（AlertDialog 内部布局的兜底查找） */
    private fun findScrollView(v: View?): android.widget.ScrollView? {
        if (v == null) return null
        if (v is android.widget.ScrollView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findScrollView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /**
     * 对话框按钮「第一次点只获得焦点、不触发点击」的兼容：
     * 在 ACTION_UP 直接 performClick，保证鼠标/触摸一次点击就生效（方向键/确定键仍走原点击）。
     */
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
                    // 超过阈值视为滑动：本监听返回 false，松手不触发点击，事件继续冒泡让 ScrollView 滚动列表。
                    // 注意 ACTION_UP 必须返回 false 放行，否则外层 ScrollView 永远收不到抬手、列表滑不动。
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
                    } else {
                        view.performClick()
                        true
                    }
                }
                else -> false
            }
        }
    }

    private fun isHttpUrl(s: String): Boolean {
        val u = s.trim().lowercase()
        return u.startsWith("http://") || u.startsWith("https://")
    }

    private fun hostOf(url: String): String = try {
        java.net.URI(url.trim()).host ?: url.trim()
    } catch (_: Exception) {
        url.trim()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int): Int = resources.getColor(id, null)
}
