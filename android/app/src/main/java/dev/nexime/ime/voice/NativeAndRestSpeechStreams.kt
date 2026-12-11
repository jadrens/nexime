package dev.nexime.ime

import com.microsoft.cognitiveservices.speech.ResultReason
import com.microsoft.cognitiveservices.speech.SpeechConfig
import com.microsoft.cognitiveservices.speech.SpeechRecognizer
import com.microsoft.cognitiveservices.speech.audio.AudioConfig
import com.microsoft.cognitiveservices.speech.audio.PushAudioInputStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun openProviderSpeechStream(
    config: SpeechProviderConfig,
    languageTag: String,
    onPartial: (String) -> Unit,
    onComplete: (VoiceAsrResult) -> Unit
): SpeechStream {
    val language = config[SpeechField.LANGUAGE].ifBlank { languageTag }
    return when (config.provider) {
        SpeechProvider.AZURE -> AzureSpeechStream(config[SpeechField.API_KEY], config[SpeechField.REGION], language, onPartial, onComplete)
        SpeechProvider.GOOGLE -> GoogleSpeechStream(config[SpeechField.API_KEY], language, onComplete)
        else -> ProviderWebSocketStream(speechSocketProtocol(config, languageTag), onPartial, onComplete)
    }
}

internal fun googleSpeechRequest(key: String, language: String, pcm: String): Request {
    val data = JSONObject()
        .put("config", JSONObject().put("encoding", "LINEAR16").put("sampleRateHertz", 16000)
            .put("languageCode", language).put("enableAutomaticPunctuation", true))
        .put("audio", JSONObject().put("content", pcm))
    return Request.Builder().url("https://speech.googleapis.com/v1/speech:recognize")
        .header("x-goog-api-key", key).post(data.toString().toRequestBody("application/json".toMediaType())).build()
}

internal fun parseGoogleSpeech(body: JSONObject): String = body.optJSONArray("results")?.let { results ->
    (0 until results.length()).mapNotNull { index ->
        results.optJSONObject(index)?.optJSONArray("alternatives")?.optJSONObject(0)?.optString("transcript")
    }.joinToString(" ")
}.orEmpty()

private class GoogleSpeechStream(
    private val key: String,
    private val language: String,
    private val onComplete: (VoiceAsrResult) -> Unit
) : SpeechStream {
    private val pending = Buffer()
    private var call: Call? = null
    private var terminal = false

    @Synchronized
    override fun audio(bytes: ByteArray, size: Int) {
        if (terminal || call != null) return
        if (pending.size + size > 16000 * 2 * 59) {
            finish(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_google_recording_limit)))
            return
        }
        pending.write(bytes, 0, size)
    }

    @Synchronized
    override fun stop() {
        if (terminal || call != null) return
        if (pending.size == 0L) {
            finish(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_speech_too_short)))
            return
        }
        call = client.newCall(googleSpeechRequest(key, language, pending.readByteString().base64())).also {
            it.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = finish(VoiceAsrResult(false))
                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        if (!it.isSuccessful) VoiceAsrResult(false, httpCode = it.code)
                        else runCatching {
                            VoiceAsrResult(true, parseGoogleSpeech(JSONObject(it.body?.string().orEmpty())))
                        }.getOrElse { VoiceAsrResult(false) }
                    }
                    finish(result)
                }
            })
        }
    }

    @Synchronized
    override fun cancel() {
        terminal = true
        pending.clear()
        call?.cancel()
    }

    @Synchronized
    private fun finish(result: VoiceAsrResult) {
        if (terminal) return
        terminal = true
        pending.clear()
        onComplete(result)
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()
    }
}

private class AzureSpeechStream(
    key: String,
    region: String,
    language: String,
    private val onPartial: (String) -> Unit,
    private val onComplete: (VoiceAsrResult) -> Unit
) : SpeechStream {
    private val config = SpeechConfig.fromSubscription(key, region).apply { speechRecognitionLanguage = language }
    private val input = PushAudioInputStream.create()
    private val audio = AudioConfig.fromStreamInput(input)
    private val recognizer = SpeechRecognizer(config, audio)
    private val text = mutableListOf<String>()
    private var terminal = false
    @Volatile private var stopping = false
    private var timeout: java.util.concurrent.ScheduledFuture<*>? = null

    init {
        recognizer.recognizing.addEventListener { _, event ->
            synchronized(this) {
                if (!terminal) onPartial((text + event.result.text).joinToString(" "))
            }
        }
        recognizer.recognized.addEventListener { _, event ->
            synchronized(this) {
                if (!terminal && event.result.reason == ResultReason.RecognizedSpeech) {
                    text.add(event.result.text)
                    onPartial(text.joinToString(" "))
                }
            }
        }
        recognizer.canceled.addEventListener { _, event ->
            if (event.reason == com.microsoft.cognitiveservices.speech.CancellationReason.Error) {
                finish(false, if (event.errorCode.name == "TooManyRequests") 429 else 0)
            }
        }
        recognizer.sessionStopped.addEventListener { _, _ -> finish(stopping) }
        try {
            recognizer.startContinuousRecognitionAsync().get(6, TimeUnit.SECONDS)
        } catch (_: Exception) {
            finish(false)
        }
    }

    @Synchronized
    override fun audio(bytes: ByteArray, size: Int) {
        if (!terminal && !stopping) input.write(bytes.copyOf(size))
    }

    @Synchronized
    override fun stop() {
        if (terminal || stopping) return
        stopping = true
        timeout = worker.schedule({ finish(false) }, 10, TimeUnit.SECONDS)
        worker.execute { runCatching { input.close() }.onFailure { finish(false) } }
    }

    @Synchronized
    override fun cancel() {
        if (terminal) return
        terminal = true
        timeout?.cancel(false)
        worker.execute {
            runCatching { recognizer.stopContinuousRecognitionAsync().get(2, TimeUnit.SECONDS) }
            runCatching { recognizer.close() }
            runCatching { audio.close() }
            runCatching { input.close() }
            runCatching { config.close() }
        }
    }

    @Synchronized
    private fun finish(ok: Boolean, code: Int = 0) {
        if (terminal) return
        cancel()
        onComplete(VoiceAsrResult(ok, text.joinToString(" "), httpCode = code))
    }

    companion object {
        private val worker = Executors.newScheduledThreadPool(2) { task ->
            Thread(task, "NeximeAzureSpeech").apply { isDaemon = true }
        }
    }
}
