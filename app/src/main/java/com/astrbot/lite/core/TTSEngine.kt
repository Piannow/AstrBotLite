package com.astrbot.lite.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * TTS 引擎（1.7.489 起双引擎）：
 * - "openai"：OpenAI 兼容 /audio/speech（硅基流动、火山等），配置在 tts 插件里
 * - "irodori"：Irodori-TTS 云端（纯日语，支持自训音色），App 只调 HTTP：
 *   POST {base}/tts {"text","voice_id","style_caption"} → 直接返回 mp3 字节
 *   （服务端负责 Irodori 推理 + wav→mp3 转码，部署脚本见项目 docs）
 */
object TTSEngine {
    private val json = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(70, TimeUnit.SECONDS)
        .build()

    /** Irodori 推理较慢（首次加载 + 采样），用独立长超时 client */
    private val irodoriHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(330, TimeUnit.SECONDS)
        .build()

    data class TtsConfig(
        val baseUrl: String = "",
        val apiKey: String = "",
        val voice: String = "alloy",
        val model: String = "tts-1",
    ) {
        val valid: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()
    }

    /** 读取配置：AI 池优先（mediaEntry），否则读插件配置 */
    fun config(): TtsConfig {
        val pool = AiPool.mediaEntry("tts")
        if (pool != null) {
            val m = PluginManager.configMap("tts")
            return TtsConfig(
                baseUrl = pool.baseUrl,
                apiKey = pool.apiKey,
                voice = m["voice"]?.trim()?.takeIf { it.isNotBlank() } ?: "alloy",
                model = pool.model.ifBlank { m["model"]?.trim()?.takeIf { it.isNotBlank() } ?: "tts-1" },
            )
        }
        val m = PluginManager.configMap("tts")
        return TtsConfig(
            baseUrl = m["baseUrl"]?.trim().orEmpty(),
            apiKey = m["apiKey"]?.trim().orEmpty(),
            voice = m["voice"]?.trim()?.takeIf { it.isNotBlank() } ?: "alloy",
            model = m["model"]?.trim()?.takeIf { it.isNotBlank() } ?: "tts-1",
        )
    }

    /** 文本合成语音，返回 mp3 字节；失败返回 null。按 Config.ttsEngine 分发 */
    fun synth(text: String, cfg: TtsConfig = config()): ByteArray? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        return if (Config.ttsEngine == "irodori") irodoriSynth(clean) else openaiSynth(clean, cfg)
    }

    /** OpenAI 兼容在线合成（原 1.7.x 逻辑） */
    private fun openaiSynth(clean: String, cfg: TtsConfig): ByteArray? {
        if (!cfg.valid) {
            Logs.warn("[TTS] 未配置 TTS 服务（需在 tts 插件配置中填 baseUrl / apiKey）")
            return null
        }
        return try {
            val body = JSONObject()
                .put("model", cfg.model)
                .put("voice", cfg.voice)
                .put("input", clean)
                .put("response_format", "mp3")
            val req = Request.Builder()
                .url(cfg.baseUrl.trimEnd('/') + "/audio/speech")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Content-Type", "application/json")
                .post(RequestBody.create(json, body.toString()))
                .build()
            val resp = http.newCall(req).execute()
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty().take(120)
                Logs.warn("[TTS] HTTP ${resp.code}: $err")
                return null
            }
            resp.body?.bytes()
        } catch (e: Exception) {
            Logs.warn("[TTS] 合成异常: ${e.message}")
            null
        }
    }

    /** Irodori-TTS 云端合成：单请求同步返回 mp3（服务端内部做完推理+转码） */
    private fun irodoriSynth(clean: String): ByteArray? {
        val base = Config.ttsIrodoriUrl.trim().trimEnd('/')
        if (base.isBlank()) {
            Logs.warn("[TTS-Irodori] 未配置服务地址（设置 → TTS 引擎 → Irodori）")
            return null
        }
        return try {
            val body = JSONObject().put("text", clean)
            val voice = Config.ttsIrodoriVoice.trim()
            if (voice.isNotBlank()) body.put("voice_id", voice)
            val style = Config.ttsIrodoriStyle.trim()
            if (style.isNotBlank()) body.put("style_caption", style)
            val req = Request.Builder()
                .url("$base/tts")
                .header("Content-Type", "application/json")
                .post(RequestBody.create(json, body.toString()))
                .build()
            val resp = irodoriHttp.newCall(req).execute()
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty().take(160)
                Logs.warn("[TTS-Irodori] HTTP ${resp.code}: $err")
                return null
            }
            val bytes = resp.body?.bytes()
            if (bytes == null || bytes.size < 100) {
                Logs.warn("[TTS-Irodori] 响应过小（${bytes?.size ?: 0}B），疑似错误响应")
                return null
            }
            Logs.info("[TTS-Irodori] 合成成功 ${bytes.size}B")
            bytes
        } catch (e: Exception) {
            Logs.warn("[TTS-Irodori] 合成异常: ${e.message}")
            null
        }
    }
}
