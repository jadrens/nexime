package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object ExapiVoiceSettings {
    const val HOST = "exapi.jadren.cn"
    const val CHANNEL = "voice_exapi_channel"
    private const val KEY = "voice_exapi_key"
    val fallbackChannels = listOf("baidu", "chatterfly", "doubao", "iflytek", "qwen", "sogou", "wetype")
    @androidx.annotation.StringRes
    fun channelLabelRes(id: String): Int? = when (id.trim().lowercase()) {
        "" -> R.string.settings_server_default
        "doubao" -> R.string.settings_doubao
        "baidu" -> R.string.settings_baidu
        "sogou" -> R.string.settings_sogou
        "iflytek" -> R.string.settings_iflytek_2
        "wetype" -> R.string.settings_wetype
        "qwen" -> R.string.settings_qwen_2
        "chatterfly" -> R.string.settings_chatterfly
        else -> null
    }
    private val client = OkHttpClient.Builder().followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).build()

    fun readKey(context: Context) =
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY, "").orEmpty()

    fun writeKey(context: Context, value: String) {
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY, value).apply()
    }

    fun channels(): List<String> = runCatching {
        val request = Request.Builder().url("https://$HOST/v1/channels").build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val items = JSONObject(response.body?.string().orEmpty()).getJSONArray("channels")
            List(items.length()) { items.getString(it) }.filter { it.isNotBlank() }.distinct()
        }
    }.getOrElse { fallbackChannels }
}

internal class ExapiStream(
    key: String,
    private val channel: String,
    private val onPartial: (String) -> Unit,
    private val onComplete: (VoiceAsrResult) -> Unit,
    private val onChannel: (String) -> Unit = {},
    openSocket: (Request, WebSocketListener) -> WebSocket = client::newWebSocket
) : WebSocketListener(), SpeechStream {
    private var terminal = false
    private var stopping = false
    private var started = false
    private var socket: WebSocket? = null
    private val deadline = timer.schedule({ fail() }, 6, TimeUnit.SECONDS)
    private var finalDeadline: java.util.concurrent.ScheduledFuture<*>? = null

    init {
        val request = Request.Builder().url("wss://${ExapiVoiceSettings.HOST}/v1/recognize")
        if (key.isNotBlank()) request.header("Authorization", "Bearer ${key.trim()}")
        val opened = openSocket(request.build(), this)
        synchronized(this) {
            socket = opened
            if (terminal) opened.cancel()
        }
    }

    @Synchronized
    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (terminal) return
        deadline.cancel(false)
    }

    @Synchronized
    override fun audio(bytes: ByteArray, size: Int) {
        if (terminal || stopping) return
        val socket = socket ?: return fail()
        if (!start() || socket.queueSize() > 16 * 1024 ||
            !socket.send(bytes.toByteString(0, size))
        ) fail()
    }

    @Synchronized
    override fun stop() {
        if (terminal || stopping) return
        stopping = true
        if (!started) {
            finish(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_speech_too_short)), false)
        } else if (socket?.send("""{"type":"stop"}""") != true) {
            fail()
        } else {
            finalDeadline = timer.schedule({ fail() }, 8, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    override fun cancel() {
        if (terminal) return
        terminal = true
        deadline.cancel(false)
        finalDeadline?.cancel(false)
        if (started && socket?.send("""{"type":"cancel"}""") == true) socket?.close(1000, null)
        else socket?.cancel()
    }

    private fun start(): Boolean {
        if (started) return true
        val message = JSONObject().put("type", "start")
        if (channel.isNotBlank()) message.put("channel", channel)
        started = socket?.send(message.toString()) == true
        return started
    }

    @Synchronized
    override fun onMessage(webSocket: WebSocket, text: String) {
        if (terminal) return
        val message = runCatching { JSONObject(text) }.getOrNull() ?: return fail()
        message.optString("channel").takeIf(String::isNotBlank)?.let(onChannel)
        when (message.optString("type")) {
            "partial" -> onPartial(message.optString("text"))
            // The server can finalize on its own endpoint detection before the client sends stop.
            "final" -> finish(VoiceAsrResult(true, message.optString("text")), true)
            "error" -> {
                val detail = message.optString("error")
                fail(when {
                    message.optInt("code") == 429 || detail.contains("rate limit", ignoreCase = true) -> 429
                    message.optInt("code") == 401 || detail.contains("invalid api key", ignoreCase = true) -> 401
                    else -> 0
                })
            }
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail()
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail()
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(response?.code ?: 0)

    @Synchronized
    private fun fail(code: Int = 0) = finish(VoiceAsrResult(false, httpCode = code), false)

    private fun finish(result: VoiceAsrResult, graceful: Boolean) {
        if (terminal) return
        terminal = true
        deadline.cancel(false)
        finalDeadline?.cancel(false)
        if (graceful) socket?.close(1000, null) else socket?.cancel()
        onComplete(result)
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).build()
        private val timer = Executors.newSingleThreadScheduledExecutor { action ->
            Thread(action, "NeximeExapiTimeout").apply { isDaemon = true }
        }
    }
}

internal class PcmVoiceCapture(
    private val openStream: VoiceStreamFactory,
    private val retry: (VoiceAsrResult, ByteArray, BufferedVoiceTransport, () -> Boolean) -> VoiceAsrResult,
    private val allowed: () -> Boolean,
    private val finalTimeoutMs: Long,
    private val onPartial: (String) -> Unit,
    private val onRms: (Float) -> Unit,
    private val onComplete: (VoiceAsrResult) -> Unit
) {
    @Volatile private var stopped = false
    @Volatile private var cancelled = false
    private val transport = BufferedVoiceTransport()
    private val releaseSignal = CountDownLatch(1)
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        worker = Thread({
            var recorder: AudioRecord? = null
            val result = CompletableFuture<VoiceAsrResult>()
            val recording = ByteArray(60 * 32_000)
            var size = 0
            var stream: SpeechStream? = null
            try {
                if (cancelled || !allowed()) return@Thread
                if (stopped) {
                    onComplete(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_speech_too_short)))
                    return@Thread
                }
                val buffer = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
                val mic = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, buffer * 2)
                recorder = mic
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                if (!cancelled && allowed()) {
                    stream = runCatching {
                        transport.open(openStream, onPartial, { result.complete(it) })
                    }.getOrElse {
                        result.complete(VoiceAsrResult(false))
                        null
                    }
                }
                val samples = ShortArray(320)
                val pcm = ByteArray(samples.size * 2)
                while (!stopped && !cancelled && size < recording.size && allowed()) {
                    val count = mic.read(samples, 0, minOf(samples.size, (recording.size - size) / 2))
                    check(count >= 0)
                    if (count == 0 || cancelled || !allowed()) continue
                    var sum = 0.0
                    for (i in 0 until count) {
                        val sample = samples[i].toInt()
                        pcm[i * 2] = sample.toByte()
                        pcm[i * 2 + 1] = (sample ushr 8).toByte()
                        sum += sample.toDouble() * sample
                    }
                    pcm.copyInto(recording, size, endIndex = count * 2)
                    size += count * 2
                    if (!result.isDone) {
                        runCatching { stream?.audio(pcm, count * 2) }
                            .onFailure { result.complete(VoiceAsrResult(false)) }
                    }
                    onRms(CustomAsrVoiceEngine.computeNormalizedPcmRms(sum, count))
                }
            } catch (_: Exception) {
                result.complete(VoiceAsrResult(false, error = if (size == 0) VoiceAsrError(R.string.service_recording_failed) else null))
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
            }
            try {
                if (cancelled || !allowed()) return@Thread
                if (size == 0 && !result.isDone) {
                    result.complete(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_speech_too_short)))
                }
                if (!result.isDone) {
                    runCatching { stream?.stop() }.onFailure { result.complete(VoiceAsrResult(false)) }
                }
                val first = awaitVoiceResult(result, finalTimeoutMs)
                stream?.cancel()
                if (size > 0) releaseSignal.await()
                if (!cancelled && allowed()) {
                    val final = if (size == 0 || first.hasVoiceText()) first else
                        retry(first, recording.copyOf(size), transport) { !cancelled && allowed() }
                    if (!cancelled && allowed()) onComplete(final)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                transport.cancel()
            }
        }, "NeximeExapiCapture").apply { isDaemon = true; start() }
    }

    fun stop() {
        stopped = true
        releaseSignal.countDown()
    }

    fun cancel() {
        cancelled = true
        stopped = true
        worker?.interrupt()
        transport.cancel()
    }
}
