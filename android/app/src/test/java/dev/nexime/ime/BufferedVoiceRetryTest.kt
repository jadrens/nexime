package dev.nexime.ime

import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

class BufferedVoiceRetryTest {
    private val failure = VoiceAsrResult(false)
    private val recovered = VoiceAsrResult(true, "你好")
    private val limited = VoiceAsrResult(false, httpCode = 429)

    @Test
    fun retriesNetworkServerTimeoutAndEmptyFinalThenUsesAlternate() {
        for (initial in listOf(failure, VoiceAsrResult(false, httpCode = 502),
            awaitVoiceResult(CompletableFuture(), timeoutMs = 1), VoiceAsrResult(true, "  "))) {
            for (provider in listOf(false, true)) {
                val attempts = mutableListOf<String>()
                val result = retryBufferedVoice(initial, true, provider, { true },
                    { attempts += "retry" },
                    { attempts += if (provider) "same-provider" else "same-channel"; failure },
                    { attempts += if (provider) "exapi" else "alternate-channel"; recovered }, null)
                assertEquals(recovered, result)
                assertEquals(if (provider) listOf("retry", "same-provider", "exapi")
                    else listOf("retry", "same-channel", "alternate-channel"), attempts)
            }
        }
    }

    @Test
    fun successNoAudioAndPrivacyOrCancelDoNotUpload() {
        fun unexpected(): Nothing = error("no upload expected")
        assertEquals(recovered, retryBufferedVoice(recovered, true, false, { true }, ::unexpected,
            ::unexpected, ::unexpected, ::unexpected))
        assertEquals(failure, retryBufferedVoice(failure, false, false, { true }, ::unexpected,
            ::unexpected, ::unexpected, ::unexpected))
        assertEquals(failure, retryBufferedVoice(failure, true, false, { false }, ::unexpected,
            ::unexpected, ::unexpected, ::unexpected))
        var allowed = true
        assertEquals(failure, retryBufferedVoice(failure, true, false, { allowed }, {},
            { allowed = false; failure }, ::unexpected, ::unexpected))
        assertEquals(recovered, retryBufferedVoice(failure, true, false, { true }, {},
            { recovered }, ::unexpected, ::unexpected))
    }

    @Test
    fun rateLimitNeverRetriesTheLimitedService() {
        fun unexpected(): Nothing = error("no upload expected")
        assertEquals(limited, retryBufferedVoice(limited, true, false, { true }, ::unexpected,
            ::unexpected, ::unexpected, null))
        assertEquals(limited, retryBufferedVoice(limited, true, true, { true }, ::unexpected,
            ::unexpected, ::unexpected, ::unexpected))
        assertEquals(recovered, retryBufferedVoice(limited, true, false, { true }, {},
            ::unexpected, ::unexpected, { recovered }))
        assertEquals(recovered, retryBufferedVoice(failure, true, false, { true }, {},
            { limited }, ::unexpected, { recovered }))
    }

    @Test
    fun exapiPostsExactPcmWithOptionalKeyAndChannel() {
        val pcm = byteArrayOf(0, 4, -1, 0)
        val request = exapiPcmRequest(pcm, "test-key", "my channel")
        assertEquals("POST", request.method)
        assertEquals("exapi.jadren.cn", request.url.host)
        assertEquals("/v1/recognize", request.url.encodedPath)
        assertEquals("my channel", request.url.queryParameter("channel"))
        assertEquals("Bearer test-key", request.header("Authorization"))
        val body = Buffer()
        request.body!!.writeTo(body)
        assertArrayEquals(pcm, body.readByteArray())
        assertNull(exapiPcmRequest(pcm, "", "").url.query)
        assertFalse(alternateExapiChannel("baidu") == "baidu")
    }

    @Test
    fun providerReplayFeedsOriginalPcmAndDoesNotOpenAfterCancel() {
        val pcm = ByteArray(680) { it.toByte() }
        val frames = Buffer()
        val transport = BufferedVoiceTransport()
        var cancelled = false
        val result = transport.replayProvider({ _, complete ->
            object : SpeechStream {
                override fun audio(bytes: ByteArray, size: Int) { frames.write(bytes, 0, size) }
                override fun stop() { complete(recovered) }
                override fun cancel() { cancelled = true }
            }
        }, pcm, { true })
        assertArrayEquals(pcm, frames.readByteArray())
        assertEquals(recovered, result)
        assertTrue(cancelled)
        transport.cancel()
        assertEquals(failure, transport.replayProvider({ _, _ -> error("cancelled") }, pcm, { true }))
    }
}
