package dev.nexime.ime

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ProviderWebSocketStream(
    private val protocol: SpeechSocketProtocol,
    private val onPartial: (String) -> Unit,
    private val onComplete: (VoiceAsrResult) -> Unit,
    openSocket: (Request, WebSocketListener) -> WebSocket = client::newWebSocket
) : WebSocketListener(), SpeechStream {
    private var socket: WebSocket? = null
    private var ready = false
    private var stopRequested = false
    private var endSent = false
    private var terminal = false
    private var sequence = 0
    private val pending = Buffer()
    private val segments = sortedMapOf<Int, String>()
    private var nextSegment = 0
    private var tail = ""
    private var deadline = timer.schedule({ fail() }, 6, TimeUnit.SECONDS)

    init {
        val opened = openSocket(protocol.request, this)
        synchronized(this) {
            if (terminal) opened.cancel()
            else if (socket == null) socket = opened
        }
    }

    @Synchronized
    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (terminal) return
        socket = webSocket
        protocol.start()?.let { if (!send(it)) return fail() }
        if (!protocol.waitForReady) markReady()
    }

    @Synchronized
    override fun audio(bytes: ByteArray, size: Int) {
        if (terminal || stopRequested) return
        if (pending.size + size > MAX_BUFFER || (socket?.queueSize() ?: 0) > MAX_BUFFER) return fail()
        pending.write(bytes, 0, size)
        flush()
    }

    @Synchronized
    override fun stop() {
        if (terminal || stopRequested) return
        stopRequested = true
        flush()
    }

    @Synchronized
    override fun cancel() {
        if (terminal) return
        terminal = true
        pending.clear()
        deadline.cancel(false)
        socket?.cancel()
    }

    @Synchronized
    override fun onMessage(webSocket: WebSocket, text: String) {
        if (terminal) return
        val message = runCatching { JSONObject(text) }.getOrElse { return fail() }
        val event = runCatching { protocol.parse(message) }.getOrElse { return fail() }
        event.error?.let {
            val rateLimited = listOf("code", "err_code", "status", "status_code").any { field ->
                message.optInt(field) == 429
            }
            return fail(if (rateLimited) 429 else it)
        }
        if (event.ready && !ready) markReady()
        if (terminal) return
        event.text?.takeIf { it.isNotBlank() }?.let { transcript ->
            if (event.stable) {
                val index = event.segment ?: nextSegment
                segments[index] = transcript
                nextSegment = maxOf(nextSegment, index + 1)
                tail = ""
            } else {
                tail = transcript
            }
            onPartial(transcript())
        }
        if (event.done && endSent) complete()
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail()
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(response?.code ?: 0)

    @Synchronized
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (!terminal) fail()
    }

    private fun markReady() {
        deadline.cancel(false)
        ready = true
        flush()
    }

    private fun flush() {
        if (!ready || terminal || endSent) return
        while (pending.size >= protocol.frameBytes || (stopRequested && pending.size > 0)) {
            val pcm = pending.readByteString(minOf(protocol.frameBytes.toLong(), pending.size))
            if (!send(protocol.audio(pcm, ++sequence))) return fail()
        }
        if (stopRequested) {
            if (sequence == 0) {
                cancel()
                onComplete(VoiceAsrResult(false, error = VoiceAsrError(R.string.service_speech_too_short)))
                return
            }
            endSent = true
            if (!send(protocol.stop(sequence))) return fail()
            deadline = timer.schedule({ fail() }, 10, TimeUnit.SECONDS)
        }
    }

    private fun send(frame: Any): Boolean = when (frame) {
        is String -> socket?.send(frame) == true
        is ByteString -> socket?.send(frame) == true
        else -> false
    }

    private fun transcript(): String = (segments.values + tail).filter { it.isNotEmpty() }
        .reduceOrNull { left, right ->
            if (left.last().isWhitespace() || right.first().isWhitespace() ||
                left.last().code > 127 || right.first().code > 127
            ) left + right else "$left $right"
        }.orEmpty()

    private fun complete() {
        terminal = true
        deadline.cancel(false)
        socket?.close(1000, null)
        onComplete(VoiceAsrResult(true, transcript()))
    }

    @Synchronized
    private fun fail(code: Int = 0) {
        if (terminal) return
        cancel()
        onComplete(VoiceAsrResult(false, httpCode = code))
    }

    companion object {
        private const val MAX_BUFFER = 96 * 1024
        private val client = OkHttpClient.Builder().followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).build()
        private val timer = Executors.newSingleThreadScheduledExecutor { work ->
            Thread(work, "NeximeSpeechTimeout").apply { isDaemon = true }
        }
    }
}
