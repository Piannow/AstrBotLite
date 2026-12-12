package com.astrbot.lite.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.7.322：Python 插件 → Kotlin 主动发送通道。
 *
 * 背景：市场 Top1000 中 `context.send_message` 被 256 个插件使用（主动消息、定时提醒、
 * 异步任务回推），旧版 Python 侧恒返回 False，导致这些插件“能加载但永远不发消息”。
 *
 * Chaquopy 的 Python 可直接 `jclass("com.astrbot.lite.core.PyBridge")` 调用 @JvmStatic 方法。
 * 真正的发送实现由 BotEngine 在启动时注入（需要 client / 会话解析 / 测试模式等上下文）。
 */
object PyBridge {

    /** (sessionKey("group:openid"/"c2c:openid"), partsJson) -> 是否至少发送成功一项 */
    @Volatile
    var chainSender: ((String, String) -> Boolean)? = null

    /** 1.7.434：流式文本回调（插件 async generator 的中间进度），(sessionKey, text) -> 是否送达 */
    @Volatile
    var textNotifier: ((String, String) -> Boolean)? = null

    @JvmStatic
    fun notifyText(sessionKey: String, text: String): Boolean = try {
        val fn = textNotifier
        if (fn != null) {
            fn(sessionKey, text)
        } else {
            // 1.7.440：textNotifier 只在 BotEngine.start() 里注入，而测试台只 new 了引擎、
            // 没走 start()（也没有真实 client），于是插件每 10s 发来的进度全被退回，
            // 攒到命令结束才一次性出现。测试台有 testNotify 时直接投给它。
            val t = PluginManager.testNotify
            if (t != null) {
                t(sessionKey, text)
                true
            } else {
                false
            }
        }
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] 进度文本推送异常: ${t.javaClass.simpleName} ${t.message}")
        false
    }

    @JvmStatic
    fun sendChain(sessionKey: String, partsJson: String): Boolean = try {
        chainSender?.invoke(sessionKey, partsJson) ?: false
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] 主动发送异常: ${t.javaClass.simpleName} ${t.message}")
        false
    }

    // ---------------- 人设卡桥（AstrBot persona_manager 兼容，1.7.337） ----------------

    private fun personaObj(p: Persona): JSONObject = JSONObject()
        .put("persona_id", p.name)
        .put("name", p.name)
        .put("system_prompt", p.prompt)
        .put("prompt", p.prompt)
        .put("begin_dialogs", JSONArray().put(p.greeting))
        .put("description", p.description)
        .put("avatar", p.avatar)
        .put("created_at", p.createdAt)

    private fun findPersona(personaId: String): Persona? {
        val id = personaId.trim()
        return if (id == "default") PersonaManager.get("default") else PersonaManager.findByName(id)
    }

    /** 预设对话列表 → 单条问候语（AstrBot 的 begin_dialogs 通常是 [用户, 角色] 交替） */
    private fun greetingOf(beginDialogsJson: String): String = try {
        val arr = JSONArray(beginDialogsJson)
        val list = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotBlank() }
        if (list.size >= 2) list[1] else list.firstOrNull().orEmpty()
    } catch (_: Exception) {
        ""
    }

    @JvmStatic
    fun personaListJson(): String = try {
        val arr = JSONArray()
        for (p in PersonaManager.list()) arr.put(personaObj(p))
        arr.toString()
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] personaList 失败: ${t.message}")
        "[]"
    }

    @JvmStatic
    fun personaGetJson(personaId: String): String = try {
        findPersona(personaId)?.let { personaObj(it).toString() } ?: ""
    } catch (_: Throwable) {
        ""
    }

    @JvmStatic
    fun personaActiveJson(): String = try {
        personaObj(PersonaManager.active()).toString()
    } catch (_: Throwable) {
        ""
    }

    /** create_persona：同名已存在返回空串（对应官方“已存在”异常） */
    @JvmStatic
    fun personaCreate(personaId: String, systemPrompt: String, beginDialogsJson: String): String = try {
        val p = PersonaManager.createByName(personaId, systemPrompt, greetingOf(beginDialogsJson))
        p?.let { personaObj(it).toString() } ?: ""
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] personaCreate 失败: ${t.message}")
        ""
    }

    /** update_persona：按名字更新；不存在返回 false */
    @JvmStatic
    fun personaUpdate(personaId: String, systemPrompt: String, beginDialogsJson: String): Boolean = try {
        val greeting = greetingOf(beginDialogsJson)
        PersonaManager.updateByName(
            personaId,
            systemPrompt.ifBlank { null },
            greeting.ifBlank { null },
        ) != null
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] personaUpdate 失败: ${t.message}")
        false
    }

    @JvmStatic
    fun personaDelete(personaId: String): Boolean = try {
        PersonaManager.deleteByName(personaId)
    } catch (t: Throwable) {
        Logs.warn("[PyBridge] personaDelete 失败: ${t.message}")
        false
    }
}
