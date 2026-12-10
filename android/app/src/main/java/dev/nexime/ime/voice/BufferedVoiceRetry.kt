package dev.nexime.ime

import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal typealias VoiceStreamFactory = ((String) -> Unit, (VoiceAsrResult) -> Unit) -> SpeechStream

internal fun VoiceAsrResult.hasVoiceText() = ok && text.isNotBlank()

internal fun retryBufferedVoice(
    initial: VoiceAsrResult,
    hasAudio: Boolean,
    usingProvider: Boolean,
    allowed: () -> Boolean,
    onRetry: () -> Unit,
    same: () -> VoiceAsrResult,
    alternate: () -> VoiceAsrResult,
    rateLimitProvider: (() -> VoiceAsrResult)?
): VoiceAsrResult {
    if (!hasAudio || initial.hasVoiceText() || !allowed()) return initial
    if (!usingProvider && initial.httpCode == 401) return initial
    if (initial.httpCode == 429 && (usingProvider || rateLimitProvider == null)) return initial
    onRetry()
    if (!allowed()) return initial
    if (initial.httpCode == 429) return checkNotNull(rateLimitProvider).invoke()
    val retried = same()
    if (retried.hasVoiceText() || !allowed()) return retried
    if (retried.httpCode == 429) {
        return if (usingProvider) retried else rateLimitProvider?.invoke() ?: retried
    }
    if (!usingProvider && retried.httpCode == 401) return retried
    return alternate()
}

internal fun exapiPcmRequest(pcm: ByteArray, key: String, channel: String): Request {
    val url = "https://${ExapiVoiceSettings.HOST}/v1/recognize".toHttpUrl().newBuilder()
    if (channel.isNotBlank()) url.addQueryParameter("channel", channel)
    return Request.Builder().url(url.build()).apply {
        if (key.isNotBlank()) header("Authorization", "Bearer ${key.trim()}")
    }.post(pcm.toRequestBody("application/octet-stream".toMediaType())).build()
}

internal fun alternateExapiChannel(previous: String): String =
    ExapiVoiceSettings.fallbackChannels.first { !it.equals(previous.ifBlank { "doubao" }, ignoreCase = true) }

internal class BufferedVoiceTransport {
    private val lock = Any()
    private var cancelled = false
    private var cancelActive: (() -> Unit)? = null

    fun cancel() {
        val action = synchronized(lock) {
            cancelled = true
            cancelActive.also { cancelActive = null }
        }
        action?.invoke()
    }

    fun open(factory: VoiceStreamFactory, partial: (String) -> Unit, final: (VoiceAsrResult) -> Unit): SpeechStream? {
        if (synchronized(lock) { cancelled }) return null
        val stream = factory(partial, final)
        return stream.takeIf { install(it::cancel) }
    }

    fun replayProvider(factory: VoiceStreamFactory, pcm: ByteArray, allowed: () -> Boolean): VoiceAsrResult {
        if (!allowed()) return VoiceAsrResult(false)
        val result = CompletableFuture<VoiceAsrResult>()
        val stream = open(factory, {}, { result.complete(it) }) ?: return VoiceAsrResult(false)
        try {
            val frame = ByteArray(640)
            for (offset in pcm.indices step frame.size) {
                if (!allowed() || result.isDone) break
                val size = minOf(frame.size, pcm.size - offset)
                pcm.copyInto(frame, 0, offset, offset + size)
                stream.audio(frame, size)
                if (offset + size < pcm.size) Thread.sleep(20)
            }
            if (!allowed()) return VoiceAsrResult(false)
            stream.stop()
            return awaitVoiceResult(result, 22_000)
        } finally {
            stream.cancel()
        }
    }

    fun replayExapi(
        pcm: ByteArray,
        key: String,
        channel: String,
        allowed: () -> Boolean,
        onChannel: (String) -> Unit
    ): VoiceAsrResult {
        if (!allowed()) return VoiceAsrResult(false)
        val request = try {
            exapiPcmRequest(pcm, key, channel)
        } catch (_: IllegalArgumentException) {
            return VoiceAsrResult(false, httpCode = 401)
        }
        val call = client.newCall(request)
        if (!install(call::cancel) || !allowed()) return VoiceAsrResult(false)
        call.timeout().timeout(pcm.size / 32L + 30_000, TimeUnit.MILLISECONDS)
        return executeExapi(call, onChannel)
    }

    private fun install(action: () -> Unit): Boolean {
        synchronized(lock) {
            if (!cancelled) {
                cancelActive = action
                return true
            }
        }
        action()
        return false
    }

    private fun executeExapi(call: Call, onChannel: (String) -> Unit) = try {
        call.execute().use {
            if (!it.isSuccessful) VoiceAsrResult(false, httpCode = it.code)
            else {
                val body = JSONObject(it.body?.string().orEmpty())
                body.optString("channel").takeIf(String::isNotBlank)?.let(onChannel)
                VoiceAsrResult(!body.has("error"), body.optString("text"))
            }
        }
    } catch (_: IOException) {
        VoiceAsrResult(false)
    } catch (_: org.json.JSONException) {
        VoiceAsrResult(false)
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS).build()
    }
}

internal fun awaitVoiceResult(result: CompletableFuture<VoiceAsrResult>, timeoutMs: Long = 16_000): VoiceAsrResult =
    try {
        result.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        VoiceAsrResult(false, httpCode = 504)
    }
