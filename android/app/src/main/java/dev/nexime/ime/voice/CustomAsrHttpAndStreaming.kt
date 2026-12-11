package dev.nexime.ime

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

fun CustomAsrVoiceEngine.transcribeWavBytes(
    config: VoiceAsrConfig,
    wavBytes: ByteArray,
    languageTag: String = "auto",
    prompt: String = ""
): VoiceAsrResult = transcribeWavBlocking(
    config = config,
    wavBytes = wavBytes,
    languageTag = languageTag,
    prompt = prompt
)

/**
 * Uploads a WAV clip synchronously to the configured public or custom ASR API endpoint.
 */
fun CustomAsrVoiceEngine.transcribeWavBlocking(
    config: VoiceAsrConfig,
    wavBytes: ByteArray,
    languageTag: String,
    prompt: String = ""
): VoiceAsrResult {
    return transcribeWavInternal(
        config = config,
        wavBytes = wavBytes,
        languageTag = languageTag,
        prompt = prompt,
        retainOnFailure = true
    )
}

internal fun CustomAsrVoiceEngine.transcribeWavInternal(
    config: VoiceAsrConfig,
    wavBytes: ByteArray,
    languageTag: String,
    prompt: String,
    retainOnFailure: Boolean
): VoiceAsrResult {
    fun finalizeResult(res: VoiceAsrResult): VoiceAsrResult {
        if (res.ok) {
            if (retainOnFailure) {
                clearRetryableAudio()
            }
        } else if (retainOnFailure && wavBytes.size > CustomAsrVoiceEngine.MIN_RETRYABLE_WAV_BYTES) {
            lastFailedWavBytes = wavBytes.copyOf()
            lastFailedWavAtMs = System.currentTimeMillis()
        }
        return res
    }

    val format = config.normalizedApiFormat()
    val endpointUrl = CustomAsrVoiceEngine.normalizeAsrEndpointUrl(config.effectiveBaseUrl(), format)
        ?: return finalizeResult(
            VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_voice_api_invalid_url)
            )
        )
    val model = config.model.trim()
    if (model.isEmpty()) {
        return finalizeResult(
            VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_voice_api_missing_model))
        )
    }

    val effectiveLanguage = config.language.trim().ifEmpty { languageTag.trim() }
    val startMs = System.currentTimeMillis()
    if (format == VoiceAsrConfig.FORMAT_GRADIO_SENSEVOICE) {
        return finalizeResult(
            transcribeGradioSenseVoiceInternal(
                endpointBase = endpointUrl,
                wavBytes = wavBytes,
                languageTag = effectiveLanguage,
                startMs = startMs
            )
        )
    }
    var conn: HttpURLConnection? = null
    val outcome = try {
        conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CustomAsrVoiceEngine.CONNECT_TIMEOUT_MS
            readTimeout = CustomAsrVoiceEngine.READ_TIMEOUT_MS
            doOutput = true
            doInput = true
            useCaches = false
            setRequestProperty("Accept", "application/json, text/plain")
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $key")
            }
        }
        activeConnection = conn

        if (format == VoiceAsrConfig.FORMAT_CHAT_AUDIO) {
            val payload = CustomAsrVoiceEngine.buildChatAudioRequestBody(
                wavBytes = wavBytes,
                model = model,
                languageTag = effectiveLanguage,
                prompt = prompt
            )
            val bytes = payload.toByteArray(StandardCharsets.UTF_8)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Content-Length", bytes.size.toString())
            conn.outputStream.use { it.write(bytes) }
        } else {
            val boundary = "----NeximeAsr${UUID.randomUUID().toString().replace("-", "")}"
            val langCode = CustomAsrVoiceEngine.toShortLanguageCode(effectiveLanguage, model)
            val body = CustomAsrVoiceEngine.buildWhisperMultipartBody(
                boundary = boundary,
                wavBytes = wavBytes,
                model = model,
                languageCode = langCode,
                prompt = prompt
            )
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Content-Length", body.size.toString())
            conn.outputStream.use { it.write(body) }
        }

        val code = conn.responseCode
        val latencyMs = System.currentTimeMillis() - startMs
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respBody = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()

        if (code !in 200..299) {
            VoiceAsrResult(
                ok = false,
                error = CustomAsrVoiceEngine.httpError(code),
                errorHint = CustomAsrVoiceEngine.httpErrorDetail(respBody),
                latencyMs = latencyMs,
                httpCode = code
            )
        } else {
            CustomAsrVoiceEngine.parseAsrResponseResult(
                rawBody = respBody,
                latencyMs = latencyMs,
                httpCode = code
            )
        }
    } catch (e: Exception) {
        VoiceAsrResult(
            ok = false,
            error = VoiceAsrError(R.string.service_voice_api_connection, listOf(e.message?.take(42) ?: e.javaClass.simpleName)),
            latencyMs = System.currentTimeMillis() - startMs
        )
    } finally {
        if (activeConnection === conn) activeConnection = null
        runCatching { conn?.disconnect() }
    }
    return finalizeResult(outcome)
}

/**
 * Tests the configured ASR API using a tiny synthetic 0.35s WAV probe so users get immediate,
 * reliable verification right inside SettingsActivity.
 */
fun CustomAsrVoiceEngine.testConnection(
    config: VoiceAsrConfig,
    resolve: (Int, Array<Any>) -> String
): Pair<Boolean, String> {
    val wav = CustomAsrVoiceEngine.buildTestToneWav()
    val result = transcribeWavInternal(
        config = config,
        wavBytes = wav,
        languageTag = "auto",
        prompt = "",
        retainOnFailure = false
    )
    return if (result.ok) {
        val message = if (result.text.isNotBlank()) {
            resolve(R.string.service_voice_test_preview, arrayOf(result.latencyMs, result.httpCode, result.text.take(24)))
        } else {
            resolve(R.string.service_voice_test_success, arrayOf(result.latencyMs, result.httpCode))
        }
        true to message
    } else {
        false to (result.localizedError(resolve) ?: resolve(R.string.service_voice_test_failed, emptyArray()))
    }
}

/**
 * Normalizes a user-supplied base URL or full custom endpoint URL for ASR.
 *
 * Security policy:
 * - Public hosts MUST use `https://`.
 * - Localhost (`127.0.0.0/8`, `localhost`, `::1`), RFC1918 LAN (`192.168.0.0/16`,
 *   `10.0.0.0/8`, `172.16.0.0/12`), Tailscale CGNAT (`100.64.0.0/10`), `.local`/`.lan`/
 *   `.internal`/`.home`, and IPv6 ULA/link-local (`fc00::/7`, `fe80::/10`) may use `http://` or `https://`.
 */
fun CustomAsrVoiceEngine.Companion.normalizeAsrEndpointUrl(
    rawBaseUrl: String?,
    apiFormat: String = VoiceAsrConfig.FORMAT_WHISPER
): String? {
    val rawTrimmed = rawBaseUrl?.trim()?.trimEnd('/') ?: return null
    if (rawTrimmed.isEmpty() || rawTrimmed.any { it.isWhitespace() }) return null

    // Auto-prepend scheme when user pastes bare host/path (e.g. "api.siliconflow.cn/v1" or "192.168.1.50:8000/v1")
    // while preserving strict rejection of explicit unsupported/insecure schemes ("ftp://...", "http://api.openai.com").
    val trimmed = if (!rawTrimmed.contains("://")) {
        val bareAuthority = rawTrimmed.substringBefore('/').substringBefore('?').substringBefore('#')
        val bareHost = if (bareAuthority.startsWith("[")) {
            bareAuthority.substringBefore(']').trimStart('[')
        } else {
            bareAuthority.substringBefore(':')
        }
        if (bareHost.isEmpty() || (!bareHost.contains('.') && !isPrivateOrLocalHost(bareHost))) {
            return null
        }
        val defaultScheme = if (isPrivateOrLocalHost(bareHost)) "http" else "https"
        "$defaultScheme://$rawTrimmed"
    } else {
        rawTrimmed
    }

    if (VoiceAsrConfig.normalizeApiFormat(apiFormat) == VoiceAsrConfig.FORMAT_CHAT_AUDIO) {
        return LlmNextWordEngine.resolveChatCompletionsUrl(trimmed)
    }

    val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return null
    if (parsed.userInfo != null) return null
    val scheme = parsed.protocol?.lowercase(Locale.ROOT) ?: return null
    val host = parsed.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return null
    if (host.isEmpty()) return null

    if (scheme == "http") {
        if (!isPrivateOrLocalHost(host)) return null
    } else if (scheme != "https") {
        return null
    }

    val authority = parsed.authority ?: return null
    val cleanPath = parsed.path.orEmpty().replace(Regex("/+"), "/").trimEnd('/')
    val lowerPath = cleanPath.lowercase(Locale.ROOT)
    if (VoiceAsrConfig.normalizeApiFormat(apiFormat) == VoiceAsrConfig.FORMAT_GRADIO_SENSEVOICE) {
        val gradioPath = when {
            lowerPath.endsWith("/gradio_api") -> cleanPath
            lowerPath.isEmpty() -> "/gradio_api"
            else -> "$cleanPath/gradio_api"
        }
        return "$scheme://$authority$gradioPath"
    }
    val resolvedPath = when {
        lowerPath.endsWith("/audio/transcriptions") ||
            lowerPath.endsWith("/transcriptions") ||
            lowerPath.endsWith("/inference") ||
            lowerPath.endsWith("/asr") ||
            lowerPath.contains("/audio/transcriptions") -> cleanPath
        lowerPath.isEmpty() -> "/v1/audio/transcriptions"
        lowerPath.endsWith("/v1") ||
            lowerPath.endsWith("/v1beta") ||
            lowerPath.endsWith("/openai") ||
            lowerPath.endsWith("/openai/v1") -> "$cleanPath/audio/transcriptions"
        else -> "$cleanPath/audio/transcriptions"
    }
    val querySuffix = parsed.query?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
    return "$scheme://$authority$resolvedPath$querySuffix"
}

internal fun CustomAsrVoiceEngine.transcribeGradioSenseVoiceInternal(
    endpointBase: String,
    wavBytes: ByteArray,
    languageTag: String,
    startMs: Long
): VoiceAsrResult {
    var uploadConn: HttpURLConnection? = null
    var callConn: HttpURLConnection? = null
    var sseConn: HttpURLConnection? = null
    return try {
        // 1. Upload WAV file to Gradio 5 /upload endpoint
        val boundary = "----NeximeGradio${UUID.randomUUID().toString().replace("-", "")}"
        val headerPart = (
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"files\"; filename=\"voice.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val footerPart = "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)
        val multipart = ByteArrayOutputStream(headerPart.size + wavBytes.size + footerPart.size).apply {
            write(headerPart)
            write(wavBytes)
            write(footerPart)
        }.toByteArray()

        uploadConn = (URL("$endpointBase/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CustomAsrVoiceEngine.CONNECT_TIMEOUT_MS
            readTimeout = CustomAsrVoiceEngine.READ_TIMEOUT_MS
            doOutput = true
            doInput = true
            useCaches = false
            setRequestProperty("User-Agent", "NexIME-Android/1.0")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Content-Length", multipart.size.toString())
        }
        activeConnection = uploadConn
        uploadConn.outputStream.use { it.write(multipart) }
        val uploadCode = uploadConn.responseCode
        val uploadBody = (if (uploadCode in 200..299) uploadConn.inputStream else uploadConn.errorStream)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (uploadCode !in 200..299) {
            return VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_free_voice_upload, listOf(uploadCode)),
                latencyMs = System.currentTimeMillis() - startMs,
                httpCode = uploadCode
            )
        }
        val uploadedPath = runCatching { JSONArray(uploadBody).optString(0) }.getOrDefault("")
        if (uploadedPath.isBlank()) {
            return VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_free_voice_upload_response),
                latencyMs = System.currentTimeMillis() - startMs,
                httpCode = uploadCode
            )
        }

        // 2. Submit Gradio 5 /call/model_inference
        val langCode = when {
            languageTag.startsWith("zh", ignoreCase = true) -> "zh"
            languageTag.startsWith("en", ignoreCase = true) -> "en"
            languageTag.startsWith("ja", ignoreCase = true) -> "ja"
            languageTag.startsWith("ko", ignoreCase = true) -> "ko"
            else -> "auto"
        }
        val fileObj = JSONObject().apply {
            put("path", uploadedPath)
            put("meta", JSONObject().put("_type", "gradio.FileData"))
        }
        val callPayload = JSONObject().apply {
            put("data", JSONArray().put(fileObj).put(langCode))
        }.toString().toByteArray(StandardCharsets.UTF_8)

        callConn = (URL("$endpointBase/call/model_inference").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CustomAsrVoiceEngine.CONNECT_TIMEOUT_MS
            readTimeout = CustomAsrVoiceEngine.READ_TIMEOUT_MS
            doOutput = true
            doInput = true
            useCaches = false
            setRequestProperty("User-Agent", "NexIME-Android/1.0")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Content-Length", callPayload.size.toString())
        }
        activeConnection = callConn
        callConn.outputStream.use { it.write(callPayload) }
        val callCode = callConn.responseCode
        val callBody = (if (callCode in 200..299) callConn.inputStream else callConn.errorStream)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (callCode !in 200..299) {
            return VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_free_voice_queue, listOf(callCode)),
                latencyMs = System.currentTimeMillis() - startMs,
                httpCode = callCode
            )
        }
        val eventId = runCatching { JSONObject(callBody).optString("event_id") }.getOrDefault("")
        if (eventId.isBlank()) {
            return VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_free_voice_no_job),
                latencyMs = System.currentTimeMillis() - startMs,
                httpCode = callCode
            )
        }

        // 3. Stream SSE result from /call/model_inference/{eventId}
        sseConn = (URL("$endpointBase/call/model_inference/$eventId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CustomAsrVoiceEngine.CONNECT_TIMEOUT_MS
            readTimeout = CustomAsrVoiceEngine.READ_TIMEOUT_MS.coerceAtLeast(25_000)
            doInput = true
            useCaches = false
            setRequestProperty("User-Agent", "NexIME-Android/1.0")
            setRequestProperty("Accept", "text/event-stream")
        }
        activeConnection = sseConn
        val sseCode = sseConn.responseCode
        val sseBody = (if (sseCode in 200..299) sseConn.inputStream else sseConn.errorStream)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        val latency = System.currentTimeMillis() - startMs
        if (sseCode !in 200..299) {
            return VoiceAsrResult(
                ok = false,
                error = VoiceAsrError(R.string.service_free_voice_busy, listOf(sseCode)),
                latencyMs = latency,
                httpCode = sseCode
            )
        }

        val text = CustomAsrVoiceEngine.parseGradioSenseVoiceSse(sseBody)
        VoiceAsrResult(
            ok = true,
            text = text,
            latencyMs = latency,
            httpCode = sseCode
        )
    } catch (t: Throwable) {
        VoiceAsrResult(
            ok = false,
            error = VoiceAsrError(R.string.service_free_voice_connection, listOf(t.message?.take(60) ?: t.javaClass.simpleName)),
            latencyMs = System.currentTimeMillis() - startMs
        )
    } finally {
        activeConnection = null
        runCatching { uploadConn?.disconnect() }
        runCatching { callConn?.disconnect() }
        runCatching { sseConn?.disconnect() }
    }
}

fun CustomAsrVoiceEngine.Companion.parseGradioSenseVoiceSse(sseBody: String): String {
    if (sseBody.isBlank()) return ""
    var inComplete = false
    for (rawLine in sseBody.lineSequence()) {
        val line = rawLine.trim()
        if (line.startsWith("event:")) {
            inComplete = line.substringAfter("event:").trim().equals("complete", ignoreCase = true)
        } else if (inComplete && line.startsWith("data:")) {
            val payload = line.substringAfter("data:").trim()
            val rawText = runCatching { JSONArray(payload).optString(0) }.getOrDefault("")
            // Strip any SenseVoice metadata tags like <|zh|><|NEUTRAL|><|Speech|><|woitn|>
            return rawText.replace(Regex("<\\|[^|>]+\\|>"), "").trim()
        }
    }
    return ""
}

internal fun CustomAsrVoiceEngine.Companion.isPrivateOrLocalHost(host: String): Boolean {
    val clean = host.trim()
        .lowercase(Locale.ROOT)
        .trim('[', ']')
        .substringBefore('%')
    if (clean.isEmpty()) return false
    if (clean == "localhost" || clean == "::1" || clean == "0:0:0:0:0:0:0:1" || clean == "0.0.0.0") {
        return true
    }
    if (
        clean.endsWith(".local") ||
        clean.endsWith(".lan") ||
        clean.endsWith(".internal") ||
        clean.endsWith(".home")
    ) {
        return true
    }
    if (clean.contains(':')) {
        // IPv6 ULA fc00::/7 (fc00..fdff) or Link-Local fe80::/10 (fe80..febf)
        val firstHextet = clean.substringBefore(':')
        if (firstHextet.length in 2..4 && firstHextet.all { it in '0'..'9' || it in 'a'..'f' }) {
            val value = firstHextet.padEnd(4, '0').toIntOrNull(16) ?: return false
            if ((value and 0xFE00) == 0xFC00) return true // fc00::/7
            if ((value and 0xFFC0) == 0xFE80) return true // fe80::/10
        }
        return false
    }
    val parts = clean.split('.')
    if (parts.size == 4) {
        val nums = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return false
            val v = p.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            nums[i] = v
        }
        val a = nums[0]
        val b = nums[1]
        if (a == 10 || a == 127) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
        if (a == 100 && b in 64..127) return true // Tailscale CGNAT 100.64.0.0/10
    }
    return false
}

fun CustomAsrVoiceEngine.Companion.toShortLanguageCode(languageTag: String): String =
    toShortLanguageCode(languageTag, model = "")

fun CustomAsrVoiceEngine.Companion.toShortLanguageCode(languageTag: String, model: String): String {
    val trimmed = languageTag.trim()
    if (trimmed.isEmpty() || trimmed.equals("auto", ignoreCase = true)) {
        return if (model.contains("sensevoice", ignoreCase = true)) "auto" else ""
    }
    val lower = trimmed.lowercase(Locale.ROOT)
    return when {
        lower.startsWith("en") -> "en"
        lower.startsWith("zh") -> "zh"
        lower.startsWith("yue") -> "yue"
        lower.startsWith("ja") -> "ja"
        lower.startsWith("ko") -> "ko"
        else -> lower.substringBefore('-').substringBefore('_')
    }
}

fun CustomAsrVoiceEngine.Companion.buildEffectivePrompt(userPrompt: String, contextHint: String): String {
    val p = userPrompt.trim()
    val ctx = contextHint.trim().takeLast(48)
    return when {
        p.isNotEmpty() && ctx.isNotEmpty() -> "$p；$ctx"
        p.isNotEmpty() -> p
        ctx.isNotEmpty() -> ctx
        else -> ""
    }
}

/**
 * Wraps raw 16-bit signed little-endian mono PCM bytes into a standard 44-byte RIFF/WAVE file.
 */
fun CustomAsrVoiceEngine.Companion.encodePcm16ToWav(
    pcmBytes: ByteArray,
    sampleRate: Int = SAMPLE_RATE_HZ,
    channels: Int = 1,
    bitsPerSample: Int = 16
): ByteArray {
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val blockAlign = channels * bitsPerSample / 8
    val dataSize = pcmBytes.size
    val chunkSize = 36 + dataSize

    val out = ByteArrayOutputStream(44 + dataSize)
    fun writeAscii(s: String) {
        out.write(s.toByteArray(StandardCharsets.US_ASCII))
    }
    fun writeIntLE(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }
    fun writeShortLE(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    writeAscii("RIFF")
    writeIntLE(chunkSize)
    writeAscii("WAVE")
    writeAscii("fmt ")
    writeIntLE(16) // PCM subchunk size
    writeShortLE(1) // PCM format
    writeShortLE(channels)
    writeIntLE(sampleRate)
    writeIntLE(byteRate)
    writeShortLE(blockAlign)
    writeShortLE(bitsPerSample)
    writeAscii("data")
    writeIntLE(dataSize)
    out.write(pcmBytes)
    return out.toByteArray()
}

fun CustomAsrVoiceEngine.Companion.buildWhisperMultipartBody(
    boundary: String,
    wavBytes: ByteArray,
    model: String,
    languageCode: String,
    prompt: String
): ByteArray {
    val out = ByteArrayOutputStream(wavBytes.size + 1024)
    val dos = DataOutputStream(out)
    val crlf = "\r\n"

    fun writeTextPart(name: String, value: String) {
        dos.writeBytes("--$boundary$crlf")
        dos.writeBytes("Content-Disposition: form-data; name=\"$name\"$crlf$crlf")
        dos.write(value.toByteArray(StandardCharsets.UTF_8))
        dos.writeBytes(crlf)
    }

    val resolvedLanguageField = when {
        languageCode.isBlank() -> {
            if (model.contains("sensevoice", ignoreCase = true)) "auto" else ""
        }
        languageCode.equals("auto", ignoreCase = true) -> {
            if (model.contains("sensevoice", ignoreCase = true)) "auto" else ""
        }
        else -> languageCode.trim()
    }

    writeTextPart("model", model)
    if (resolvedLanguageField.isNotBlank()) {
        writeTextPart("language", resolvedLanguageField)
    }
    writeTextPart("response_format", "json")
    if (prompt.isNotBlank()) {
        writeTextPart("prompt", prompt)
    }

    dos.writeBytes("--$boundary$crlf")
    dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"$crlf")
    dos.writeBytes("Content-Type: audio/wav$crlf$crlf")
    dos.write(wavBytes)
    dos.writeBytes(crlf)
    dos.writeBytes("--$boundary--$crlf")
    dos.flush()
    return out.toByteArray()
}

fun CustomAsrVoiceEngine.Companion.buildChatAudioRequestBody(
    wavBytes: ByteArray,
    model: String,
    languageTag: String,
    prompt: String
): String {
    val b64 = encodeBase64Compat(wavBytes)
    val trimmedLang = languageTag.trim()
    val langInstruction = when {
        trimmedLang.isEmpty() || trimmedLang.equals("auto", ignoreCase = true) ->
            "请按说话人的原始语言准确转写这段语音（支持中文、英文、粤语、日语等多语言自动检测与混排，保留自然标点）。只输出转写文本本身，不要任何解释。"
        trimmedLang.startsWith("en", ignoreCase = true) ->
            "Transcribe this audio accurately into English text. Output ONLY the transcript with proper punctuation, no explanations."
        else ->
            "请将这段语音准确转写为中文文本（保留中英混排和自然标点）。只输出转写文本本身，不要任何解释。"
    }
    val fullInstruction = if (prompt.isNotBlank()) {
        "$langInstruction\n参考上下文/专名：$prompt"
    } else {
        langInstruction
    }

    val contentArr = JSONArray().apply {
        put(JSONObject().put("type", "text").put("text", fullInstruction))
        put(
            JSONObject()
                .put("type", "input_audio")
                .put(
                    "input_audio",
                    JSONObject()
                        .put("data", b64)
                        .put("format", "wav")
                )
        )
    }
    val messages = JSONArray().apply {
        put(JSONObject().put("role", "user").put("content", contentArr))
    }
    return JSONObject()
        .put("model", model)
        .put("temperature", 0.0)
        .put("messages", messages)
        .toString()
}

/**
 * Parses ASR HTTP response body into a structured [VoiceAsrResult], rejecting HTML error
 * pages (`<!DOCTYPE`, `<html`, `<?xml`, etc.), JSON `error` payloads, and non-success
 * business status codes (`code` / `status` / `err_no`).
 */
fun CustomAsrVoiceEngine.Companion.parseAsrResponseResult(
    rawBody: String?,
    latencyMs: Long = 0L,
    httpCode: Int = 200
): VoiceAsrResult {
    val trimmed = rawBody?.trim() ?: return VoiceAsrResult(
        ok = true,
        text = "",
        error = VoiceAsrError(R.string.service_asr_empty_result),
        latencyMs = latencyMs,
        httpCode = httpCode
    )
    if (trimmed.isEmpty()) {
        return VoiceAsrResult(
            ok = true,
            text = "",
            error = VoiceAsrError(R.string.service_asr_empty_result),
            latencyMs = latencyMs,
            httpCode = httpCode
        )
    }

    if (HTML_RESPONSE_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }) {
        return VoiceAsrResult(
            ok = false,
            text = "",
            error = VoiceAsrError(R.string.service_asr_html_response),
            latencyMs = latencyMs,
            httpCode = httpCode
        )
    }

    if (trimmed.startsWith("{")) {
        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return VoiceAsrResult(
                ok = false,
                text = "",
                error = VoiceAsrError(R.string.service_asr_invalid_json),
                latencyMs = latencyMs,
                httpCode = httpCode
            )

        // 1. Check explicit JSON `error` field
        if (json.has("error") && !json.isNull("error")) {
            val errNode = json.opt("error")
            val errMsg = when (errNode) {
                is JSONObject -> errNode.optString("message", "").ifBlank {
                    errNode.optString("msg", "").ifBlank {
                        errNode.optString("code", "").ifBlank {
                            if (errNode.length() > 0) errNode.toString() else ""
                        }
                    }
                }
                is Boolean -> if (errNode) {
                    json.optString("message", "").ifBlank {
                        json.optString("msg", "").ifBlank { "语音接口返回错误" }
                    }
                } else ""
                is String -> {
                    val s = errNode.trim()
                    if (s.isNotEmpty() && !s.equals("none", ignoreCase = true) && s != "0") s else ""
                }
                is Number -> if (errNode.toInt() != 0) "语音接口错误 ($errNode)" else ""
                else -> ""
            }.trim()

            if (errMsg.isNotEmpty()) {
                return VoiceAsrResult(
                    ok = false,
                    text = "",
                    errorHint = errMsg.take(64),
                    latencyMs = latencyMs,
                    httpCode = httpCode
                )
            }
        }

        // 2. Extract transcript text across supported ASR schemas
        val direct = json.optString("text", "").ifBlank {
            json.optString("transcript", "").ifBlank {
                json.optString("result", "")
            }
        }
        val extracted = if (direct.isNotBlank()) {
            direct
        } else {
            val dataObj = json.optJSONObject("data")
            val fromData = dataObj?.optString("text", "")?.ifBlank {
                dataObj.optString("transcript", "")
            }.orEmpty()
            if (fromData.isNotBlank()) {
                fromData
            } else {
                val choices = json.optJSONArray("choices")
                val msg = choices?.optJSONObject(0)?.optJSONObject("message")
                val content = msg?.opt("content")
                when (content) {
                    is String -> content
                    is JSONArray -> buildString {
                        for (i in 0 until content.length()) {
                            val item = content.optJSONObject(i)
                            val t = item?.optString("text", "").orEmpty()
                            if (t.isNotEmpty()) append(t)
                        }
                    }
                    else -> ""
                }
            }
        }
        val cleaned = cleanTranscriptOutput(extracted)

        // 3. Check business status codes (`code` / `status` / `err_no`) when transcript is blank
        val rawCode = when {
            json.has("code") && !json.isNull("code") -> json.opt("code")
            json.has("status") && !json.isNull("status") -> json.opt("status")
            json.has("err_no") && !json.isNull("err_no") -> json.opt("err_no")
            else -> null
        }
        if (rawCode != null && cleaned.isBlank()) {
            val isSuccessStatus = when (rawCode) {
                is Number -> rawCode.toInt() in setOf(0, 200, 20000)
                is Boolean -> rawCode
                is String -> rawCode.trim().lowercase(Locale.ROOT) in setOf(
                    "0", "200", "20000", "ok", "success", ""
                )
                else -> true
            }
            if (!isSuccessStatus) {
                val bizMsg = json.optString("message", "").ifBlank {
                    json.optString("msg", "").ifBlank {
                        "接口返回错误码: $rawCode"
                    }
                }.trim().take(64)
                return VoiceAsrResult(
                    ok = false,
                    text = "",
                    errorHint = bizMsg,
                    latencyMs = latencyMs,
                    httpCode = httpCode
                )
            }
        }

        return VoiceAsrResult(
            ok = true,
            text = cleaned,
            error = if (cleaned.isEmpty()) VoiceAsrError(R.string.service_asr_empty_result) else null,
            latencyMs = latencyMs,
            httpCode = httpCode
        )
    }

    val cleanedPlain = cleanTranscriptOutput(trimmed)
    return VoiceAsrResult(
        ok = true,
        text = cleanedPlain,
        error = if (cleanedPlain.isEmpty()) VoiceAsrError(R.string.service_asr_empty_result) else null,
        latencyMs = latencyMs,
        httpCode = httpCode
    )
}

/**
 * Parses Whisper JSON (`{"text": "..."}`), OpenAI Chat Audio JSON, custom FunASR/SenseVoice
 * JSON (`{"result": "..."}` / `{"transcript": "..."}` / `{"data":{"text":"..."}}`), or raw
 * plain-text responses, stripping SenseVoice control tags (`<|zh|><|NEUTRAL|>...`).
 * Returns `""` when the payload represents an HTML page or API error object.
 */
fun CustomAsrVoiceEngine.Companion.parseAsrResponse(rawBody: String?): String {
    val result = parseAsrResponseResult(rawBody)
    return if (result.ok) result.text else ""
}

fun CustomAsrVoiceEngine.Companion.cleanTranscriptOutput(raw: String): String {
    if (raw.isBlank()) return ""
    return ASR_META_TAG_REGEX.replace(raw, "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('"', '“', '”')
        .trim()
}

internal fun CustomAsrVoiceEngine.Companion.computeNormalizedPcmRms(sumSq: Double, sampleCount: Int): Float {
    if (sampleCount <= 0 || sumSq <= 0.0) return 0f
    val rms = sqrt(sumSq / sampleCount.toDouble())
    // Map PCM 16-bit RMS (~40..9000) logarithmically to [0f, 1f]
    val db = 20.0 * log10((rms / 32768.0).coerceAtLeast(1e-6))
    return ((db + 55.0) / 45.0).toFloat().coerceIn(0f, 1f)
}

internal fun CustomAsrVoiceEngine.Companion.httpErrorDetail(respBody: String): String? =
    runCatching {
        val obj = JSONObject(respBody)
        obj.optJSONObject("error")?.optString("message", "").orEmpty()
            .ifBlank { obj.optString("message", "") }
            .ifBlank { obj.optString("detail", "") }
    }.getOrDefault("").trim().take(48).ifBlank { null }

internal fun CustomAsrVoiceEngine.Companion.httpError(code: Int): VoiceAsrError {
    val resourceId = when (code) {
        401, 403 -> R.string.service_http_invalid_key
        404 -> R.string.service_http_not_found
        429 -> R.string.service_http_rate_limited
        in 500..599 -> R.string.service_http_server_error
        else -> R.string.service_voice_api_error
    }
    return VoiceAsrError(resourceId, listOf(code))
}

internal fun CustomAsrVoiceEngine.Companion.buildTestToneWav(): ByteArray {
    val numSamples = (SAMPLE_RATE_HZ * 0.35).toInt()
    val pcm = ByteArray(numSamples * 2)
    for (i in 0 until numSamples) {
        // Very low-amplitude soft sine wave so VAD/API accepts valid non-empty audio
        val sample = (sin(2.0 * PI * 440.0 * i / SAMPLE_RATE_HZ) * 180.0).toInt().toShort()
        pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
        pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
    }
    return encodePcm16ToWav(pcm)
}

private fun CustomAsrVoiceEngine.Companion.encodeBase64Compat(bytes: ByteArray): String {
    return runCatching {
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }.getOrElse {
        java.util.Base64.getEncoder().encodeToString(bytes)
    }
}
