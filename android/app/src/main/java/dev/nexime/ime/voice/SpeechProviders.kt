package dev.nexime.ime

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.ByteString
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

internal enum class SpeechField(val label: String, val secret: Boolean = false, val required: Boolean = true) {
    API_KEY("API Key / Token", true), API_SECRET("API Secret", true),
    APP_ID("App ID"), SECRET_ID("Secret ID"), SECRET_KEY("Secret Key", true),
    ACCOUNT_ID("Account ID"), GATEWAY("AI Gateway"), REGION("区域"),
    MODEL("模型（可选）", required = false), LANGUAGE("语种代码（可选）", required = false)
}

internal enum class SpeechProvider(val label: String, val host: String, vararg val fields: SpeechField) {
    IFLYTEK("科大讯飞", "iat-api.xfyun.cn", SpeechField.APP_ID, SpeechField.API_KEY, SpeechField.API_SECRET, SpeechField.LANGUAGE),
    CLOUDFLARE("Cloudflare Workers AI", "gateway.ai.cloudflare.com", SpeechField.ACCOUNT_ID, SpeechField.GATEWAY, SpeechField.API_KEY, SpeechField.LANGUAGE),
    TENCENT("腾讯云 ASR", "asr.cloud.tencent.com", SpeechField.APP_ID, SpeechField.SECRET_ID, SpeechField.SECRET_KEY, SpeechField.MODEL),
    AZURE("Azure Speech", "Azure Speech", SpeechField.REGION, SpeechField.API_KEY, SpeechField.LANGUAGE),
    CARTESIA("Cartesia", "api.cartesia.ai", SpeechField.API_KEY, SpeechField.MODEL, SpeechField.LANGUAGE),
    GOOGLE("Google Cloud STT (V1)", "speech.googleapis.com", SpeechField.API_KEY, SpeechField.LANGUAGE),
    DEEPGRAM("Deepgram", "api.deepgram.com", SpeechField.API_KEY, SpeechField.MODEL, SpeechField.LANGUAGE),
    ASSEMBLY("AssemblyAI", "streaming.assemblyai.com", SpeechField.API_KEY, SpeechField.MODEL, SpeechField.LANGUAGE),
    SPEECHMATICS("Speechmatics", "global.rt.speechmatics.com", SpeechField.API_KEY, SpeechField.LANGUAGE)
}

internal class SpeechProviderConfig(val provider: SpeechProvider, private val values: Map<SpeechField, String>) {
    operator fun get(field: SpeechField): String = values[field]?.trim().orEmpty()
    fun isConfigured(): Boolean = provider.fields.all { !it.required || get(it).isNotBlank() }
}

internal interface SpeechStream {
    fun audio(bytes: ByteArray, size: Int)
    fun stop()
    fun cancel()
}

internal data class SpeechUpdate(
    val text: String? = null,
    val segment: Int? = null,
    val stable: Boolean = false,
    val ready: Boolean = false,
    val done: Boolean = false,
    val error: Int? = null
)

internal abstract class SpeechSocketProtocol(val request: Request, val frameBytes: Int = 640) {
    open val waitForReady = false
    open fun start(): String? = null
    open fun audio(pcm: ByteString, sequence: Int): Any = pcm
    abstract fun stop(sequence: Int): String
    abstract fun parse(message: JSONObject): SpeechUpdate
}

internal fun speechSocketProtocol(
    config: SpeechProviderConfig,
    languageTag: String,
    now: Long = System.currentTimeMillis(),
    nonce: Long = Random.nextLong(1, Int.MAX_VALUE.toLong()),
    voiceId: String = UUID.randomUUID().toString()
): SpeechSocketProtocol {
    val key = config[SpeechField.API_KEY]
    val language = config[SpeechField.LANGUAGE]
    val model = config[SpeechField.MODEL]
    val english = languageTag.startsWith("en", true)
    val baseLanguage = languageTag.substringBefore('-').lowercase(Locale.ROOT)
    return when (config.provider) {
        SpeechProvider.IFLYTEK -> {
            val host = config.provider.host
            val path = "/v2/iat"
            val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }.format(Date(now))
            val signature = hmac("HmacSHA256", config[SpeechField.API_SECRET], "host: $host\ndate: $date\nGET $path HTTP/1.1")
            val auth = base64("api_key=\"$key\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$signature\"".toByteArray())
            val request = socketRequest("https://$host$path", "authorization" to auth, "date" to date, "host" to host)
            object : SpeechSocketProtocol(request, 1280) {
                private fun frame(status: Int, data: String): JSONObject = JSONObject().put(
                    "data", JSONObject().put("status", status).put("format", "audio/L16;rate=16000")
                        .put("encoding", "raw").put("audio", data)
                )
                override fun audio(pcm: ByteString, sequence: Int): String {
                    val message = frame(if (sequence == 1) 0 else 1, pcm.base64())
                    if (sequence == 1) {
                        message.put("common", JSONObject().put("app_id", config[SpeechField.APP_ID]))
                        message.put("business", JSONObject().put("domain", "iat")
                            .put("language", language.ifBlank { if (english) "en_us" else "zh_cn" })
                            .put("accent", "mandarin"))
                    }
                    return message.toString()
                }
                override fun stop(sequence: Int) = frame(2, "").toString()
                override fun parse(message: JSONObject): SpeechUpdate {
                    if (message.optInt("code") != 0) return SpeechUpdate(error = 0)
                    val data = message.optJSONObject("data") ?: return SpeechUpdate()
                    val result = data.optJSONObject("result")
                    val words = result?.optJSONArray("ws")
                    val text = words?.let { parts ->
                        buildString {
                            for (i in 0 until parts.length()) {
                                append(parts.optJSONObject(i)?.optJSONArray("cw")?.optJSONObject(0)?.optString("w").orEmpty())
                            }
                        }
                    }
                    return SpeechUpdate(text, result?.optInt("sn"), stable = true, done = data.optInt("status") == 2)
                }
            }
        }
        SpeechProvider.TENCENT -> {
            val path = "/asr/v2/${config[SpeechField.APP_ID]}"
            val nowSeconds = now / 1000
            val params = sortedMapOf(
                "engine_model_type" to model.ifBlank { if (english) "16k_en" else "16k_zh" },
                "expired" to (nowSeconds + 3600).toString(), "needvad" to "1", "nonce" to nonce.toString(),
                "secretid" to config[SpeechField.SECRET_ID], "timestamp" to nowSeconds.toString(),
                "voice_format" to "1", "voice_id" to voiceId
            )
            val host = config.provider.host
            val signed = "$host$path?" + params.entries.joinToString("&") { (k, v) -> "$k=$v" }
            val signature = hmac("HmacSHA1", config[SpeechField.SECRET_KEY], signed)
            val request = socketRequest("https://$host$path", *params.toList().toTypedArray(), "signature" to signature)
            object : SpeechSocketProtocol(request, 6400) {
                override val waitForReady = true
                override fun stop(sequence: Int) = """{"type":"end"}"""
                override fun parse(message: JSONObject): SpeechUpdate {
                    if (message.optInt("code") != 0) return SpeechUpdate(error = 0)
                    val result = message.optJSONObject("result")
                    return SpeechUpdate(
                        result?.optString("voice_text_str"), result?.optInt("index"),
                        stable = result?.optInt("slice_type") == 2,
                        ready = true, done = message.optInt("final") == 1
                    )
                }
            }
        }
        SpeechProvider.CLOUDFLARE, SpeechProvider.DEEPGRAM -> {
            val cloudflare = config.provider == SpeechProvider.CLOUDFLARE
            val endpoint = if (cloudflare) {
                "https://${config.provider.host}".toHttpUrl().newBuilder().addPathSegment("v1")
                    .addPathSegment(config[SpeechField.ACCOUNT_ID]).addPathSegment(config[SpeechField.GATEWAY])
                    .addPathSegment("workers-ai").build().toString()
            } else "https://${config.provider.host}/v1/listen"
            val request = socketRequest(
                endpoint, "model" to if (cloudflare) "@cf/deepgram/nova-3" else model.ifBlank { "nova-3" },
                "encoding" to "linear16", "sample_rate" to "16000", "channels" to "1",
                "interim_results" to "true", "language" to language.ifBlank { baseLanguage }, "smart_format" to "true"
            ).newBuilder().header(if (cloudflare) "cf-aig-authorization" else "Authorization",
                if (cloudflare) "Bearer $key" else "Token $key").build()
            object : SpeechSocketProtocol(request) {
                override fun stop(sequence: Int) = """{"type":"CloseStream"}"""
                override fun parse(message: JSONObject) = when (message.optString("type")) {
                    "Results" -> SpeechUpdate(
                        message.optJSONObject("channel")?.optJSONArray("alternatives")?.optJSONObject(0)?.optString("transcript"),
                        stable = message.optBoolean("is_final")
                    )
                    "Metadata" -> SpeechUpdate(done = true)
                    "Error" -> SpeechUpdate(error = 0)
                    else -> if (message.has("err_code") || message.has("error")) SpeechUpdate(error = 0) else SpeechUpdate()
                }
            }
        }
        SpeechProvider.CARTESIA -> {
            val selectedModel = model.ifBlank { "ink-preview" }
            val languageParams = when (selectedModel) {
                "ink-preview" -> arrayOf("language_hint" to language.ifBlank { baseLanguage })
                "ink-whisper" -> arrayOf("language" to language.ifBlank { baseLanguage })
                else -> emptyArray()
            }
            val request = socketRequest(
                "https://${config.provider.host}/stt/websocket", "model" to selectedModel,
                "encoding" to "pcm_s16le", "sample_rate" to "16000",
                "cartesia_version" to "2026-08-14", *languageParams
            ).newBuilder().header("X-Api-Key", key).build()
            object : SpeechSocketProtocol(request, 3200) {
                override fun stop(sequence: Int) = "close"
                override fun parse(message: JSONObject) = when (message.optString("type")) {
                    "transcript" -> SpeechUpdate(message.optString("text"), stable = message.optBoolean("is_final"))
                    "done" -> SpeechUpdate(done = true)
                    "error" -> SpeechUpdate(error = 0)
                    else -> SpeechUpdate()
                }
            }
        }
        SpeechProvider.ASSEMBLY -> {
            val params = mutableListOf("sample_rate" to "16000", "encoding" to "pcm_s16le",
                "speech_model" to model.ifBlank { "assemblyai-stt-3-7-realtime" })
            if (language.isNotBlank()) params.add("language_codes" to language)
            val request = socketRequest("https://${config.provider.host}/v3/ws", *params.toTypedArray())
                .newBuilder().header("Authorization", key).build()
            object : SpeechSocketProtocol(request, 1920) {
                override val waitForReady = true
                override fun stop(sequence: Int) = """{"type":"Terminate"}"""
                override fun parse(message: JSONObject) = when (message.optString("type")) {
                    "Begin" -> SpeechUpdate(ready = true)
                    "Turn" -> SpeechUpdate(message.optString("transcript"), message.optInt("turn_order"), message.optBoolean("end_of_turn"))
                    "Termination" -> SpeechUpdate(done = true)
                    "Error" -> SpeechUpdate(error = 0)
                    else -> if (message.has("error")) SpeechUpdate(error = 0) else SpeechUpdate()
                }
            }
        }
        SpeechProvider.SPEECHMATICS -> {
            val request = socketRequest("https://${config.provider.host}/v2/")
                .newBuilder().header("Authorization", "Bearer $key").build()
            object : SpeechSocketProtocol(request, 3200) {
                override val waitForReady = true
                override fun start() = JSONObject().put("message", "StartRecognition")
                    .put("audio_format", JSONObject().put("type", "raw").put("encoding", "pcm_s16le").put("sample_rate", 16000))
                    .put("transcription_config", JSONObject().put("language", language.ifBlank { if (baseLanguage == "zh") "cmn" else baseLanguage })
                        .put("enable_partials", true)).toString()
                override fun stop(sequence: Int) = JSONObject().put("message", "EndOfStream").put("last_seq_no", sequence).toString()
                override fun parse(message: JSONObject) = when (message.optString("message")) {
                    "RecognitionStarted" -> SpeechUpdate(ready = true)
                    "AddPartialTranscript", "AddTranscript" -> SpeechUpdate(
                        message.optJSONObject("metadata")?.optString("transcript"),
                        stable = message.optString("message") == "AddTranscript"
                    )
                    "EndOfTranscript" -> SpeechUpdate(done = true)
                    "Error" -> SpeechUpdate(error = 0)
                    else -> SpeechUpdate()
                }
            }
        }
        SpeechProvider.AZURE, SpeechProvider.GOOGLE -> error("Not a WebSocket provider")
    }
}

private fun socketRequest(endpoint: String, vararg params: Pair<String, String>): Request {
    val url = endpoint.toHttpUrl().newBuilder()
    for ((name, value) in params) url.addQueryParameter(name, value)
    return Request.Builder().url(url.build()).build()
}

private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun hmac(algorithm: String, key: String, payload: String): String = base64(
    Mac.getInstance(algorithm).apply { init(SecretKeySpec(key.toByteArray(), algorithm)) }.doFinal(payload.toByteArray())
)
