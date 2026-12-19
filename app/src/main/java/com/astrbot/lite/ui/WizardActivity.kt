package com.astrbot.lite.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.astrbot.lite.R
import com.astrbot.lite.core.Config
import com.astrbot.lite.core.Logs
import com.astrbot.lite.core.Persona
import com.astrbot.lite.core.PersonaManager
import com.astrbot.lite.core.QqBotClient
import com.astrbot.lite.service.BotService

/**
 * 配置向导：QQ 机器人 → 人设卡（AI 模型在「模型」页管理）
 */
class WizardActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var etAppId: EditText
    private lateinit var etSecret: EditText
    private lateinit var etApiBase: EditText
    private lateinit var spPersona: Spinner
    private lateinit var spEnv: Spinner
    private lateinit var tvQqResult: TextView

    private var envInit = false
    private var personas: List<Persona> = emptyList()

    /** E6：非空表示编辑指定账号（账号页「设置账号」传入 account_id）；空=首次配置/新建 */
    private var editAccountId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wizard)
        // 向导只要被打开过（自动或手动）就记为“已完成”，之后启动不再自动弹出；
        // 用户随时可从「设置/账号页」手动打开向导补配置
        Config.wizardDone = true

        etAppId = findViewById(R.id.etAppId)
        etSecret = findViewById(R.id.etSecret)
        etApiBase = findViewById(R.id.etApiBase)
        spPersona = findViewById(R.id.spPersona)
        spEnv = findViewById(R.id.spEnv)
        tvQqResult = findViewById(R.id.tvQqResult)

        // E6：编辑模式识别——账号页「设置账号」传入 account_id
        editAccountId = intent.getStringExtra("account_id") ?: ""
        val editing = editAccountId.isNotBlank()
        val editingAcc = if (editing) com.astrbot.lite.core.AccountManager.get(editAccountId) else null
        if (editing && editingAcc == null) {
            Toast.makeText(this, "账号不存在或已删除", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 回填已有配置：编辑模式回填该账号字段，否则回填全局配置
        if (editingAcc != null) {
            etAppId.setText(editingAcc.appId)
            etSecret.setText(editingAcc.secret)
            etApiBase.setText(editingAcc.apiBase)
            // 环境下拉：prod=0 / sandbox=1
            spEnv.setSelection(if (editingAcc.env == "sandbox") 1 else 0)
            // 按钮文案改为「保存」（布局无独立标题 id，跳过标题修改）
            try {
                findViewById<Button>(R.id.btnSave)?.text = "保存"
            } catch (_: Throwable) {}
            Logs.info("[向导] 编辑账号模式：${editingAcc.name}（$editAccountId）")
        } else {
            etAppId.setText(Config.qqAppId)
            etSecret.setText(Config.qqSecret)
            etApiBase.setText(Config.qqApiBase)
        }

        setupEnvSpinner()
        refreshPersonaSpinner()

        findViewById<Button>(R.id.btnTestQq).setOnClickListener { testQq() }
        findViewById<Button>(R.id.btnNewPersona).setOnClickListener { newPersonaDialog() }
        findViewById<Button>(R.id.btnSave).setOnClickListener { saveAndStart() }
        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            // 已经配过东西的话，取消后也不再自动弹向导（可随时从设置/账号页手动打开）
            if (Config.isQqConfigured() || Config.isAiConfigured()) Config.wizardDone = true
            finish()
        }

        // 机顶盒 DPad：全页控件加焦点高亮 + 上下键沿焦点链移动并自动滚动
        val sv = findViewById<android.widget.ScrollView>(R.id.wizardScroll)
        DpadFocus.apply(sv)
        DpadFocus.chainScrollView(sv)
    }

    private fun setupEnvSpinner() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, arrayOf("正式环境（默认）", "沙箱环境"))
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spEnv.adapter = adapter
        // E6：编辑模式回填该账号的 env；新建/首次配置用全局 Config.qqEnv
        val envValue = if (editAccountId.isNotBlank()) {
            (com.astrbot.lite.core.AccountManager.get(editAccountId)?.env) ?: Config.qqEnv
        } else {
            Config.qqEnv
        }
        spEnv.setSelection(if (envValue == "sandbox") 1 else 0)
        spEnv.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!envInit) return
                Config.qqEnv = if (position == 1) "sandbox" else "prod"
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        envInit = true
    }

    private fun refreshPersonaSpinner() {
        personas = PersonaManager.list()
        val names = personas.map { it.name }.toTypedArray()
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spPersona.adapter = adapter
        val idx = personas.indexOfFirst { it.id == Config.activePersonaId }.coerceAtLeast(0)
        spPersona.setSelection(idx)
    }

    private fun currentPersona(): Persona = personas.getOrNull(spPersona.selectedItemPosition) ?: PersonaManager.active()

    private fun saveFields() {
        // E6：编辑模式下不写全局 QQ 字段（只更新账号记录本身）
        if (editAccountId.isBlank()) {
            Config.qqAppId = etAppId.text.toString().trim()
            Config.qqSecret = etSecret.text.toString().trim()
            val base = etApiBase.text.toString().trim()
            if (base.isNotBlank()) Config.qqApiBase = base
            Config.qqEnv = if (spEnv.selectedItemPosition == 1) "sandbox" else "prod"
        }
    }

    /**
     * 向导保存后同步创建/更新账号。
     * 新版连接与插件作用域只认「账号列表」，只写旧版全局字段会出现“有配置但没有账号载体”。
     * 已有激活账号则更新它，否则新建一条默认账号。
     */
    private fun ensureAccountFromForm() {
        val appId = etAppId.text.toString().trim()
        val secret = etSecret.text.toString().trim()
        if (appId.isBlank() || secret.isBlank()) return
        val base = etApiBase.text.toString().trim().ifBlank { Config.qqApiBase }
        val env = if (spEnv.selectedItemPosition == 1) "sandbox" else "prod"
        val active = com.astrbot.lite.core.AccountManager.active()
        if (active != null) {
            com.astrbot.lite.core.AccountManager.update(
                id = active.id,
                name = active.name,
                appId = appId,
                secret = secret,
                apiBase = base,
                env = env,
            )
        } else {
            com.astrbot.lite.core.AccountManager.add(
                com.astrbot.lite.core.AccountManager.AUTO_ACCOUNT_NAME,
                appId,
                secret,
                base,
                env,
            )
        }
    }

    /** E6：把当前表单的 QQ 字段写入指定账号（编辑模式） */
    private fun saveToAccount(id: String): Boolean {
        val old = com.astrbot.lite.core.AccountManager.get(id) ?: return false
        val newAppId = etAppId.text.toString().trim()
        val newSecret = etSecret.text.toString().trim()
        val newBase = etApiBase.text.toString().trim().ifBlank { old.apiBase }
        val newEnv = if (spEnv.selectedItemPosition == 1) "sandbox" else "prod"
        return com.astrbot.lite.core.AccountManager.update(
            id = id,
            name = old.name,
            appId = newAppId,
            secret = newSecret,
            apiBase = newBase,
            env = newEnv,
        )
    }

    private fun testQq() {
        val appId = etAppId.text.toString().trim()
        val secret = etSecret.text.toString().trim()
        val base = etApiBase.text.toString().trim().ifEmpty { Config.qqApiBase }
        tvQqResult.text = "正在获取..."
        Thread {
            try {
                val r = QqBotClient.testToken(appId, secret, base)
                handler.post { tvQqResult.text = r }
                Logs.info(r)
            } catch (e: Exception) {
                handler.post {
                    tvQqResult.setTextColor(resources.getColor(R.color.err, null))
                    tvQqResult.text = "❌ ${e.message}"
                }
                Logs.err("测试连接失败: ${e.message}")
            }
        }.start()
    }

    private fun newPersonaDialog() {
        val name = EditText(this).apply { hint = "人设名称（如：学姐）" }
        val prompt = EditText(this).apply {
            hint = "人设描述 / 系统提示词"
            minLines = 3
            maxLines = 6
            isSingleLine = false
        }
        val v = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(name)
            addView(
                prompt,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = 16 },
            )
        }
        AlertDialog.Builder(this)
            .setTitle("新建人设卡")
            .setView(v)
            .setPositiveButton("保存") { _, _ ->
                val n = name.text.toString().trim()
                val p = prompt.text.toString().trim()
                if (n.isEmpty()) {
                    Toast.makeText(this, "请填写人设名称", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val persona = Persona(
                    id = PersonaManager.newPersonaId(),
                    name = n,
                    avatar = "🎭",
                    description = "",
                    prompt = p.ifEmpty { "你是$n。请用中文自然、友好地聊天。" },
                    greeting = "",
                    createdAt = System.currentTimeMillis(),
                )
                PersonaManager.save(persona)
                PersonaManager.setActive(persona.id)
                refreshPersonaSpinner()
                Toast.makeText(this, "已创建并启用“$n”", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .showFitted(this, fitHeight = true)
    }

    private fun saveAndStart() {
        if (editAccountId.isNotBlank()) {
            // E6：编辑模式——只更新该账号，不启动服务/不跳主页
            saveFields()
            val ok = saveToAccount(editAccountId)
            if (ok) {
                Toast.makeText(this, "账号已更新", Toast.LENGTH_SHORT).show()
                Logs.info("[向导] 账号已更新：$editAccountId")
            } else {
                Toast.makeText(this, "保存失败：账号不存在", Toast.LENGTH_LONG).show()
            }
            finish()
            return
        }
        saveFields()
        ensureAccountFromForm()
        // 新配置好的账号默认启用：下次打开应用自动启动
        com.astrbot.lite.core.AccountManager.setEnabled(com.astrbot.lite.core.AccountManager.activeId(), true)
        currentPersona().let { PersonaManager.setActive(it.id) }
        Config.initialized = true
        Config.botEnabled = true
        Config.wizardDone = true
        BotService.start(this)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
