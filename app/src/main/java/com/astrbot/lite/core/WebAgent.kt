package com.astrbot.lite.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 联网 Agent（ReAct / tool-loop，参考 OpenAI Agents SDK、LangGraph 的 agent 循环）。
 *
 * 规则由模型遵守，而不是由关键词强迫：
 * 1. **原生工具调用**：把 web_search / web_fetch 的 schema 交给模型（tools + tool_choice=auto），
 *    由模型自己决定搜不搜、搜几次、什么时候结束；接口不支持时回退文本 JSON 协议；
 * 2. **一轮多工具**：同一轮可以返回多个 tool_calls，多领域/嵌套问题可以并行检索；
 * 3. **多轮嵌套**：工具结果作为 tool 消息回灌，模型据此继续调用或给出最终回答；
 * 4. **上下文压缩**：单条观测截断 + 超预算时丢弃最早的一轮；
 * 5. **预算制收口**：步数预算 + 字符预算 + 重复调用检测，任一触发就强制收尾；
 * 6. **不做时长限制**：多久由模型决定，只按用量收口。
 */
object WebAgent {
    /** 运行参数（来自插件配置） */
    data class Options(
        val maxChars: Int = 2000, // 单页正文读取上限
        val pages: Int = 2, // 每次搜索读取几条正文
        val maxSteps: Int = DEFAULT_MAX_STEPS, // 工具调用步数上限
        val showTrace: Boolean = false,
        /** 账号级模型：空=全局默认（测试台/无账号场景） */
        val accountId: String = "",
    )

    data class Outcome(val answer: String, val trace: String)

    /** 安全上限：只用于防死循环，正常由模型自己决定搜索次数与深度 */
    const val DEFAULT_MAX_STEPS = 20

    /** 整轮对话字符预算（中文约 1 字≈1 token，留足余量） */
    private const val CHAR_BUDGET = 120_000

    /** 单条工具观测截断长度（上下文压缩的第一层） */
    private const val OBS_MAX_CHARS = 2_500

    /** 只保留最近 N 条观测（第二层压缩：更早的一轮从上下文移除） */
    private const val KEEP_OBSERVATIONS = 8

    /** 同一工具调用允许重复的次数，超过即判定原地打转 */
    private const val MAX_REPEAT = 2

    /** LLM 技能调用指令行（口吻重写时需原样保留，见 polishPersonaTone） */
    private val SKILL_CALL_LINE = Regex("""(?m)调用技能\s*[:：]\s*/\S+[^\n]*""")

    /** 支持的联网工具名（原生与文本回退共用） */
    private val TOOL_NAMES = setOf("web_search", "web_fetch", "web_open", "web_click", "web_type", "web_back")

    /**
     * 口吻守则（1.7.394，防 OOC）：工具循环里模型会连续消费大段搜索结果，
     * 注意力容易被「资料播报腔」带偏（根据搜索结果/为您找到/来源清单…），
     * 最终回答脱离人设卡。开场注入一次守则 + 收尾（finalize）再提醒一次，
     * 前后夹住，确保用联网插件回答时语气口吻仍按人设卡来。
     */
    const val PERSONA_GUARD =
        "【口吻守则（联网时同样生效）】" +
            "工具返回的内容（网页、搜索结果、插件执行结果等）只是给你的参考资料，绝对不要把它们当成你的口吻样板。" +
            "你始终是上下文里人设卡（第一条 system）定义的那个角色；最终回答的语气、措辞、句式、称呼和表达习惯" +
            "都必须服从人设卡，不要变成「根据搜索结果」「为您找到」「资料显示」式的通用播报腔" +
            "（除非人设卡本身就是这种风格）。" +
            "查到的事实、数字、名称、结论和必要的来源标注要准确保留，但要用符合人设的方式自然表达。"

    /** 多个工具调用并行执行（多领域问题同一轮并行检索） */
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "web-agent-tool").apply { isDaemon = true }
    }

    /** 文本协议回退说明（接口不支持原生 tools 时注入一次） */
    private const val TEXT_PROTOCOL =
        "【联网工具】当前接口不支持原生工具调用，请用文本协议调用工具：需要资料时，在回复末尾另起一行输出一行 " +
            "JSON（不要用代码块）：{\"tool\":\"web_search\",\"query\":\"关键词\"}、" +
            "{\"tool\":\"web_open\",\"url\":\"https://...\"}、" +
            "{\"tool\":\"web_click\",\"index\":3}、" +
            "{\"tool\":\"web_type\",\"index\":2,\"text\":\"关键词\",\"submit\":true}、" +
            "{\"tool\":\"web_back\"}。" +
            "系统会把工具结果回传给你；资料足够或不需要联网时直接正常回答，不要输出 JSON。"

    /** 原生工具 schema：模型按描述自主决定是否调用、调用几个、几轮 */
    val TOOLS_JSON: String = JSONArray()
        .put(
            tool(
                "web_search",
                "联网搜索实时信息。当问题涉及新闻、价格、天气、赛事、政策、人物近况、产品发布、数据统计等" +
                    "你不确定或可能过时的内容时调用；也可以用来核实事实。问题包含多个领域时可以一次并行发起" +
                    "多个不同关键词的搜索。",
                "query",
                "搜索关键词，尽量具体（可含时间、地点、主体）",
            ),
        )
        .put(
            tool(
                "web_fetch",
                "首选。快速读取指定网页的纯文本（不走浏览器渲染，自带直连加速，能访问 GitHub/Steam 等直连慢的站点）。" +
                    "静态页面、只需文字/标题/链接信息时，优先用它，比 web_open 快且稳定。",
                "url",
                "完整网址，以 http:// 或 https:// 开头",
            ),
        )
        .put(
            tool(
                "web_open",
                "用无头浏览器打开网页：不加载图片/视频，保留文字、链接、按钮、输入框，返回可交互元素编号。" +
                    "仅在需要点击、翻页、站内搜索、进入详情页时用它；只读取页面文字/标题/链接时优先用 web_fetch（更快更稳）。",
                "url",
                "完整网址，以 http:// 或 https:// 开头",
            ),
        )
        .put(
            JSONObject().put("type", "function").put(
                "function",
                JSONObject()
                    .put("name", "web_click")
                    .put(
                        "description",
                        "点击 web_open 返回的元素编号（链接或按钮）。可用于进入详情页、翻页、触发下载；" +
                            "若触发下载，系统只记录直链，不会真正下载文件。",
                    )
                    .put(
                        "parameters",
                        JSONObject().put("type", "object").put(
                            "properties",
                            JSONObject().put("index", JSONObject().put("type", "integer").put("description", "元素编号")),
                        ).put("required", JSONArray().put("index")),
                    ),
            ),
        )
        .put(
            JSONObject().put("type", "function").put(
                "function",
                JSONObject()
                    .put("name", "web_type")
                    .put("description", "在 web_open 返回的输入框编号里填写文字；submit=true 时按回车或提交表单。")
                    .put(
                        "parameters",
                        JSONObject().put("type", "object").put(
                            "properties",
                            JSONObject()
                                .put("index", JSONObject().put("type", "integer").put("description", "输入框编号"))
                                .put("text", JSONObject().put("type", "string").put("description", "要填写的文字"))
                                .put("submit", JSONObject().put("type", "boolean").put("description", "是否提交")),
                        ).put("required", JSONArray().put("index").put("text")),
                    ),
            ),
        )
        .put(
            JSONObject().put("type", "function").put(
                "function",
                JSONObject()
                    .put("name", "web_back")
                    .put("description", "返回浏览器上一页。")
                    .put(
                        "parameters",
                        JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()),
                    ),
            ),
        )
        .toString()

    private fun tool(name: String, desc: String, param: String, paramDesc: String): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", desc)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                param,
                                JSONObject().put("type", "string").put("description", paramDesc),
                            ),
                        )
                        .put("required", JSONArray().put(param)),
                ),
        )

    /** Web 工具 schema + 插件工具 schema 合并（插件工具由 Kotlin 侧生成 JSON） */
    private fun buildToolsJson(includeWeb: Boolean, extraToolsJson: String?): String? {
        val arr = JSONArray()
        if (includeWeb) {
            val base = JSONArray(TOOLS_JSON)
            for (i in 0 until base.length()) arr.put(base.get(i))
        }
        if (!extraToolsJson.isNullOrBlank()) {
            try {
                val extra = JSONArray(extraToolsJson)
                for (i in 0 until extra.length()) arr.put(extra.get(i))
            } catch (_: Exception) {
            }
        }
        return if (arr.length() == 0) null else arr.toString()
    }

    /** 一次工具调用（原生带 id；文本协议 id 为空） */
    private data class Call(val id: String?, val name: String, val args: Map<String, String>)

    /**
     * 执行 agent 循环：从第一条消息起就带工具，模型自主决定调用与结束。
     * 首次模型调用失败会抛出（由上层展示友好错误）；运行中途失败则用已有资料收尾。
     */
    fun run(
        msgs: List<ChatMsg>,
        opt: Options,
        includeWeb: Boolean = true,
        extraToolsJson: String? = null,
        extraToolNames: Set<String> = emptySet(),
        extraToolCaller: ((String, Map<String, String>) -> String)? = null,
        onTool: ((String, String, Map<String, String>, String?) -> Unit)? = null,
    ): Outcome {
        // 每条消息用一个新的浏览器会话，避免上一个会话的页面/登录态残留
        WebBrowser.close()
        val convo = msgs.toMutableList()
        // 1.7.394 防 OOC：口吻守则插在 system 段末尾（人设卡之后、正文之前），
        // 开场就声明「联网只是查资料、口吻永远跟人设卡」
        val lastSys = convo.indexOfLast { it.role == "system" }
        convo.add((lastSys + 1).coerceAtMost(convo.size), ChatMsg("system", PERSONA_GUARD))
        val toolsJson = buildToolsJson(includeWeb, extraToolsJson)
        var base = convo.size
        val trace = StringBuilder()
        val cache = HashMap<String, String>()
        val repeats = HashMap<String, Int>()
        val seenUrls = HashSet<String>()
        var noNewRounds = 0
        var nativeTools = true
        var steps = 0
        var lastObservation = ""
        var reply: String

        while (true) {
            val result = try {
                AiPool.chatWithToolsForAccount(opt.accountId, convo, if (nativeTools) toolsJson else null)
            } catch (e: Exception) {
                if (steps > 0) {
                    Logs.warn("[Agent] 模型调用失败：${e.message}，改用已有资料收尾")
                    reply = finalize(convo, "模型调用出现异常（${e.message?.take(60)}）。", opt.accountId)
                    break
                }
                if (nativeTools && looksLikeToolsUnsupported(e)) {
                    Logs.warn("[Agent] 接口不支持原生工具调用（${e.message}），回退文本协议")
                    nativeTools = false
                    if (includeWeb) {
                        val at = if (convo.firstOrNull()?.role == "system") 1 else 0
                        convo.add(at, ChatMsg("system", TEXT_PROTOCOL))
                        base++
                    }
                    continue
                }
                throw e
            }
            reply = result.content
            val pending = when {
                result.calls.isNotEmpty() -> result.calls.map { toCall(it) }
                nativeTools -> emptyList()
                else -> parseToolCall(reply, extraToolNames)?.let { listOf(it) } ?: emptyList()
            }
            if (pending.isEmpty()) break

            // 步数预算：同一轮多个调用按个数计入
            if (steps + pending.size > opt.maxSteps) {
                reply = finalize(convo, "已达到工具调用步数上限（${opt.maxSteps} 步）。", opt.accountId)
                break
            }
            // 重复调用检测：原地打转不会产生新信息，直接收尾
            if (pending.any { (repeats[signature(it)] ?: 0) + 1 > MAX_REPEAT }) {
                reply = finalize(convo, "同一工具调用已重复多次，结果不会变化。", opt.accountId)
                break
            }

            val startStep = steps + 1
            steps += pending.size
            pending.forEach { repeats[signature(it)] = (repeats[signature(it)] ?: 0) + 1 }

            val observations = executeAll(pending, opt, cache, extraToolCaller, onTool)
            observations.forEach { if (it.isNotBlank()) lastObservation = it }

            // 只搜不读时检查「有没有新网页」：换关键词但结果一模一样 = 原地打转
            val searchOnly = pending.all { it.name == "web_search" }
            val newUrls = if (searchOnly) {
                observations.flatMap { urlsOf(it) }.filter { seenUrls.add(it) }
            } else {
                emptyList()
            }

            if (opt.showTrace) {
                pending.forEachIndexed { i, call ->
                    appendTrace(trace, startStep + i, call, actionName(call, reply), observations[i])
                }
                if (searchOnly && newUrls.isEmpty()) trace.append("  （本轮没有新网页）\n")
            }
            Logs.info(
                "[Agent] 第 $startStep 步：" + pending.joinToString("、") { it.name } +
                    if (searchOnly) "，新网页 ${newUrls.size} 个" else "",
            )

            if (result.calls.isNotEmpty()) {
                // 原生协议：assistant 带回 tool_calls 原文，随后每个调用一条 tool 消息
                convo.add(ChatMsg("assistant", reply, toolCalls = result.callsJson()))
                pending.forEachIndexed { i, call ->
                    convo.add(
                        ChatMsg(
                            "tool",
                            observations[i].take(OBS_MAX_CHARS),
                            toolCallId = call.id.orEmpty(),
                        ),
                    )
                }
            } else {
                // 文本协议回退：兼容旧的消息形态
                convo.add(ChatMsg("assistant", reply.ifBlank { "（调用工具）" }))
                pending.forEachIndexed { i, _ ->
                    convo.add(ChatMsg("user", "【工具结果】\n" + observations[i].take(OBS_MAX_CHARS)))
                }
            }
            if (searchOnly && newUrls.isEmpty()) {
                noNewRounds++
                if (noNewRounds >= 2) {
                    reply = finalize(convo, "连续两轮都没有检索到新的网页，继续搜索也不会得到新信息。", opt.accountId)
                    break
                }
                // 提醒模型换思路，而不是继续用相近关键词碰运气
                convo.add(
                    ChatMsg(
                        "user",
                        "（系统：本轮搜索没有返回任何新网页，不要再用相近关键词重复搜索；" +
                            "可以改用 web_fetch 读取已知的具体页面，或直接基于已有资料回答。" +
                            "回答时仍按【口吻守则】用人设卡的语气说话。）",
                    ),
                )
            } else if (searchOnly) {
                noNewRounds = 0
            }
            compact(convo, base)
            if (estimateChars(convo) > CHAR_BUDGET) {
                reply = finalize(convo, "本轮上下文预算（约 ${CHAR_BUDGET / 1000}k 字）已用尽。", opt.accountId)
                break
            }
        }

        // 文本协议下最后一条可能仍是工具调用：剥掉 JSON 只留正文；仍为空则退回最后一条观测
        var answer = reply
        if (!nativeTools && parseToolCall(answer, extraToolNames) != null) answer = visiblePart(answer)
        if (answer.isBlank()) answer = lastObservation.take(OBS_MAX_CHARS)
        if (answer.isBlank()) answer = "这次联网没有取到可用内容，换个问法或稍后再试试。"
        // 1.7.394 防 OOC 最后一道闸：只要本轮真的用过工具（查过资料），
        // 最终出口再按人设卡重写一次语气；只改表达方式，事实/数据/结论不动。
        if (steps > 0) answer = polishPersonaTone(convo, answer, opt.accountId)
        val traceText = if (opt.showTrace && trace.isNotEmpty()) {
            "🧠 联网思考过程\n\n" + trace.toString().trim().take(3000)
        } else {
            ""
        }
        Logs.info("[Agent] 结束：$steps 步，回答 ${answer.length} 字")
        return Outcome(answer, traceText)
    }

    // ---------------- 模型交互 ----------------

    /** 预算用尽/重复调用时：追加一条系统提醒，并强制不带工具地收尾 */
    private fun finalize(convo: MutableList<ChatMsg>, reason: String, accountId: String): String {
        convo.add(
            ChatMsg(
                "user",
                "（系统：$reason 请立刻基于已经获得的资料给出最终回答，不要再调用工具、不要输出 JSON。" +
                    "回答口吻必须遵守开头的【口吻守则】：用人设卡角色的语气说话，不要变成通用播报腔。）",
            ),
        )
        return try {
            AiPool.chatWithToolsForAccount(accountId, convo, null).content
        } catch (e: Exception) {
            Logs.warn("[Agent] 收尾调用失败：${e.message}")
            ""
        }
    }

    private fun estimateChars(convo: List<ChatMsg>): Int = convo.sumOf { it.content.length }

    /**
     * 最终口吻校对（1.7.394）：把人设 system 消息单独取出，与草稿一起发给模型，
     * 要求只改语气、保留事实。不带工具、不带检索历史，避免再次被网页文本带偏。
     * 失败/超时/空结果一律返回草稿原文，不影响正常回复。
     */
    private fun polishPersonaTone(
        convo: List<ChatMsg>,
        draft: String,
        accountId: String,
    ): String {
        if (draft.isBlank()) return draft
        // 技能调用指令是给系统看的，不是给用户看的：先原样摘出，重写后拼回，
        // 避免模型润色时删掉/改写导致 LLM 技能不触发。
        val skillLines = SKILL_CALL_LINE.findAll(draft).map { it.value.trim() }.toList()
        val body = if (skillLines.isEmpty()) draft else SKILL_CALL_LINE.replace(draft, "").trim()
        if (body.isBlank()) return draft
        // 第一条 system 即人设卡；缺失时不做无意义的二次调用
        val persona = convo.firstOrNull { it.role == "system" }?.content?.trim().orEmpty()
        if (persona.isBlank()) return draft
        val msgs = listOf(
            ChatMsg("system", persona),
            ChatMsg(
                "user",
                "下面是你刚查到资料后写出的回答草稿。它的内容是对的，但语气可能被搜索结果带偏了。\n" +
                    "请严格按照上面的人设重新说一遍：保留草稿里的全部事实、数字、名称、结论和必要的来源标注，" +
                    "不新增信息、不遗漏要点；只调整语气、措辞、句式和称呼，去掉被资料带偏的通用播报腔，" +
                    "让它听起来就是人设角色本人在自然说话。若草稿已经符合人设，则保持原样。" +
                    "直接输出改写后的回答正文，不要解释你改了什么。\n\n" +
                    "【回答草稿】\n$body",
            ),
        )
        return try {
            val out = AiPool.submitForAccount(accountId, msgs, 45_000)?.trim().orEmpty()
            if (out.isBlank()) {
                Logs.warn("[Agent] 口吻校对返回空，保留原回答")
                draft
            } else {
                Logs.info("[Agent] 已按人设校对口吻（${draft.length}→${out.length} 字）")
                if (skillLines.isEmpty()) out else out + "\n" + skillLines.joinToString("\n")
            }
        } catch (e: Exception) {
            Logs.warn("[Agent] 口吻校对失败（保留原回答）：${e.message}")
            draft
        }
    }

    /** 上下文压缩第二层：只保留最近的若干轮（assistant + 工具结果） */
    private fun compact(convo: MutableList<ChatMsg>, base: Int) {
        while (convo.size - base > KEEP_OBSERVATIONS * 2 && base < convo.size) {
            var end = base + 1
            val head = convo[base]
            if (head.role == "assistant" && !head.toolCalls.isNullOrBlank()) {
                while (end < convo.size && convo[end].role == "tool") end++
            }
            repeat((end - base).coerceAtLeast(1)) {
                if (base < convo.size) convo.removeAt(base)
            }
        }
    }

    /** 接口拒绝 tools 参数时的特征（4xx/5xx + tool/function 字样） */
    private fun looksLikeToolsUnsupported(e: Exception): Boolean {
        val m = (e.message ?: "").lowercase()
        val httpBad = listOf("http 400", "http 422", "http 404", "http 500", "http 501").any { m.contains(it) }
        if (!httpBad) return false
        return m.contains("tool") || m.contains("function") || m.contains("unsupported") || m.contains("not support")
    }

    // ---------------- 工具执行 ----------------

    private fun toCall(tc: ChatEngine.ToolCall): Call {
        val args = LinkedHashMap<String, String>()
        runCatching {
            val o = JSONObject(tc.arguments.ifBlank { "{}" })
            o.keys().forEach { k -> args[k] = o.optString(k) }
        }
        // 1.7.415：个别网关把 name 序列化成 "null" 或漏掉，按参数推断工具类型兜底
        var name = tc.name
        if (name.isNullOrBlank() || name == "null") {
            name = when {
                args.containsKey("query") -> "web_search"
                args.containsKey("url") -> "web_fetch"
                args.containsKey("index") && args.containsKey("link") -> "web_open"
                else -> name
            }
        }
        return Call(tc.id, name, args)
    }

    /** 同一轮里的多个调用并行执行；命中缓存的调用直接复用结果。
     *  1.7.323：支持插件工具（extraToolCaller）与工具 hook 回调（onTool）。 */
    private fun executeAll(
        calls: List<Call>,
        opt: Options,
        cache: MutableMap<String, String>,
        extraToolCaller: ((String, Map<String, String>) -> String)?,
        onTool: ((String, String, Map<String, String>, String?) -> Unit)?,
    ): List<String> {
        val need = calls.map { it to signature(it) }.filter { !cache.containsKey(it.second) }
        val fresh = HashMap<String, String>()
        // 浏览器操作有先后状态，同一轮里出现就串行；纯搜索/抓取才并行；插件工具可能有副作用，也串行
        val parallelOk = calls.all { it.name == "web_search" || it.name == "web_fetch" }
        if (need.size == 1 || !parallelOk) {
            for ((c, sig) in need) {
                fresh[sig] = executeWithHooks(c, opt, extraToolCaller, onTool)
            }
        } else if (need.size > 1) {
            val futures = need.map { (c, sig) ->
                pool.submit(Callable { sig to executeWithHooks(c, opt, extraToolCaller, onTool) })
            }
            for (f in futures) {
                try {
                    val (sig, obs) = f.get(150, TimeUnit.SECONDS)
                    fresh[sig] = obs
                } catch (e: Exception) {
                    Logs.warn("[Agent] 并行工具执行失败：${e.message}")
                }
            }
        }
        return calls.map { c ->
            val sig = signature(c)
            val obs = fresh[sig] ?: cache[sig] ?: "❌ 工具执行失败，请稍后重试或换个方式"
            cache[sig] = obs
            obs
        }
    }

    private fun executeWithHooks(
        call: Call,
        opt: Options,
        extraToolCaller: ((String, Map<String, String>) -> String)?,
        onTool: ((String, String, Map<String, String>, String?) -> Unit)?,
    ): String {
        onTool?.invoke("using", call.name, call.args, null)
        val obs = execute(call, opt, extraToolCaller)
        onTool?.invoke("respond", call.name, call.args, obs)
        return obs
    }

    private fun execute(
        call: Call,
        opt: Options,
        extraToolCaller: ((String, Map<String, String>) -> String)? = null,
    ): String = when (call.name) {
        "web_fetch" -> {
            val url = call.args["url"].orEmpty().trim()
            if (!url.startsWith("http")) {
                "❌ url 参数需以 http:// 或 https:// 开头"
            } else {
                val src = WebSearch.readSource(url, opt.maxChars)
                if (src == null) "❌ 网页读取失败（网络异常或被站点拒绝）：$url" else formatSources(listOf(src))
            }
        }
        "web_open" -> {
            val url = call.args["url"].orEmpty().trim()
            if (!url.startsWith("http")) "❌ url 参数需以 http:// 或 https:// 开头" else formatSnapshot(WebBrowser.open(url))
        }
        "web_click" -> {
            val idx = call.args["index"]?.trim()?.toIntOrNull() ?: -1
            if (idx < 0) "❌ 缺少 index 参数（web_open 返回的元素编号）" else formatSnapshot(WebBrowser.click(idx))
        }
        "web_type" -> {
            val idx = call.args["index"]?.trim()?.toIntOrNull() ?: -1
            val text = call.args["text"].orEmpty()
            val submit = call.args["submit"] == "true" || call.args["submit"] == "1"
            if (idx < 0) {
                "❌ 缺少 index 参数（web_open 返回的输入框编号）"
            } else {
                formatSnapshot(WebBrowser.type(idx, text, submit))
            }
        }
        "web_back" -> formatSnapshot(WebBrowser.back())
        "web_search" -> {
            val query = call.args["query"].orEmpty().trim()
            if (query.isBlank()) {
                "❌ 缺少 query 参数"
            } else {
                val sources = WebSearch.gather(listOf(query), opt.pages, opt.maxChars, maxSources = 4)
                if (sources.isEmpty()) "❌ 没搜到「$query」，换个关键词，或改用 web_fetch 读指定网址" else formatSources(sources)
            }
        }
        else -> extraToolCaller?.invoke(call.name, call.args)
            ?: "❌ 工具 ${call.name} 不可用（插件未注册或未启用）"
    }

    /** 浏览器快照 → 给模型看的文本（标题/URL/可点元素/正文/下载直链） */
    private fun formatSnapshot(s: WebBrowser.Snapshot): String = buildString {
        if (s.note.isNotBlank()) append(s.note).append('\n')
        if (s.title.isNotBlank()) append("【").append(s.title.take(80)).append("】\n")
        if (s.url.isNotBlank()) append(s.url).append('\n')
        if (s.elements.isNotEmpty()) {
            append("\n可交互元素（web_click 用序号）：\n")
            s.elements.forEach { e ->
                append('[').append(e.index).append("] ").append(e.kind).append(" 「").append(e.label.take(60)).append('」')
                if (e.target.isNotBlank()) append(" -> ").append(e.target.take(160))
                append('\n')
            }
        }
        append("\n正文：\n").append(s.text)
    }.trim()

    /** 观测文本里的网页链接（formatSources 里每行一个 URL） */
    private fun urlsOf(observation: String): List<String> = observation.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("http://") || it.startsWith("https://") }
        .toList()

    private fun formatSources(sources: List<WebSearch.Source>): String = buildString {
        append("共 ").append(sources.size).append(" 个网页：\n")
        sources.forEachIndexed { i, s ->
            append("\n[").append(i + 1).append("] ").append(s.title).append('\n')
            append(s.url).append('\n')
            append(s.text.take(1200)).append('\n')
        }
    }.trim()

    // ---------------- 文本协议解析（接口不支持原生 tools 时的回退） ----------------

    private fun parseToolCall(reply: String, extraToolNames: Set<String> = emptySet()): Call? = parseJsonCall(reply, extraToolNames) ?: parseSlashCall(reply)

    private fun parseJsonCall(reply: String, extraToolNames: Set<String>): Call? {
        for (line in reply.trimEnd().lines().asReversed()) {
            val l = line.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            if (!l.startsWith("{")) continue
            val o = runCatching { JSONObject(l) }.getOrNull() ?: continue
            val name = o.optString("tool").ifBlank { o.optString("action") }
            if (name !in TOOL_NAMES && name !in extraToolNames) continue
            val args = LinkedHashMap<String, String>()
            o.keys().forEach { k -> args[k] = o.optString(k) }
            return Call(null, name, args)
        }
        return null
    }

    private fun parseSlashCall(reply: String): Call? {
        val text = reply.trimEnd()
        val search = Regex("""/(网搜|联网搜索|网页搜索)[ \t\u3000]+([^\n]+?)[ \t]*$""").find(text)
        if (search != null) {
            val q = search.groupValues[2].trim().trimEnd('。', '！', '？', '.', '!', '?', '，', ',')
            if (q.isNotBlank()) return Call(null, "web_search", mapOf("query" to q))
        }
        val page = Regex("""/(网页|读网页)[ \t\u3000]+([^\n]+?)[ \t]*$""").find(text)
        if (page != null) {
            val u = page.groupValues[2].trim()
            if (u.isNotBlank()) return Call(null, "web_fetch", mapOf("url" to u))
        }
        return null
    }

    /** 去掉结尾的工具调用部分，只保留给用户看的正文 */
    private fun visiblePart(reply: String): String {
        val lines = reply.trimEnd().lines()
        val kept = lines.dropLastWhile { l ->
            val t = l.trim()
            t.startsWith("{") || t.matches(Regex("""/(网搜|联网搜索|网页搜索|网页|读网页)[ \t\u3000]+.+"""))
        }
        return kept.joinToString("\n").trim()
    }

    /** 调用签名只取工具+关键参数（不含 thought），否则换个说法就被当成新调用、重复检测失效 */
    private fun signature(call: Call): String {
        val key = when (call.name) {
            "web_fetch", "web_open" -> call.args["url"].orEmpty()
            "web_click" -> call.args["index"].orEmpty()
            "web_type" -> call.args["index"].orEmpty() + "|" + call.args["text"].orEmpty()
            "web_back" -> ""
            "web_search" -> call.args["query"].orEmpty()
            else -> call.args.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
        }
        return call.name + "|" + key.trim().lowercase()
    }

    /** 动作名：优先用模型在调用前写的正文首句，其次用工具+参数合成 */
    private fun actionName(call: Call, reply: String): String {
        val fromReply = visiblePart(reply).lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        if (!fromReply.isNullOrBlank()) return fromReply.take(60)
        return when (call.name) {
            "web_fetch", "web_open" -> "打开网页：" + call.args["url"].orEmpty().take(60)
            "web_click" -> "点击第 " + call.args["index"].orEmpty() + " 个元素"
            "web_type" -> "填写第 " + call.args["index"].orEmpty() + " 个输入框"
            "web_back" -> "返回上一页"
            "web_search" -> "搜索：" + call.args["query"].orEmpty().take(50)
            else -> "调用工具：" + call.name
        }
    }

    private fun appendTrace(trace: StringBuilder, step: Int, call: Call, action: String, observation: String) {
        trace.append("第 ").append(step).append(" 步")
        if (action.isNotBlank()) trace.append("：").append(action)
        trace.append('\n')
        trace.append("  工具：").append(call.name)
        when (call.name) {
            "web_search" -> trace.append("「").append(call.args["query"].orEmpty()).append("」")
            "web_fetch", "web_open" -> trace.append(" ").append(call.args["url"].orEmpty())
            "web_click" -> trace.append(" #").append(call.args["index"].orEmpty())
            "web_type" -> trace.append(" #").append(call.args["index"].orEmpty())
            "web_back" -> {}
            else -> trace.append(" ").append(call.args.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value}" }.take(120))
        }
        trace.append('\n')
        val links = observation.lines().filter { it.startsWith("http") }
        trace.append("  收到 ").append(links.size).append(" 个网页\n")
        links.take(4).forEach { trace.append("  ").append(it.take(90)).append('\n') }
    }
}
