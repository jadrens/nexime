package dev.nexime.ime

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ExapiVoiceEngineTest {
    @Test
    fun channelLabelsUseDisplayNamesAndKeepUnknownIds() {
        assertEquals(R.string.settings_doubao, ExapiVoiceSettings.channelLabelRes("doubao"))
        assertEquals(R.string.settings_baidu, ExapiVoiceSettings.channelLabelRes("baidu"))
        assertEquals(R.string.settings_sogou, ExapiVoiceSettings.channelLabelRes("sogou"))
        assertEquals(R.string.settings_iflytek_2, ExapiVoiceSettings.channelLabelRes("iflytek"))
        assertEquals(R.string.settings_wetype, ExapiVoiceSettings.channelLabelRes("wetype"))
        assertEquals(R.string.settings_qwen_2, ExapiVoiceSettings.channelLabelRes("qwen"))
        assertEquals(R.string.settings_chatterfly, ExapiVoiceSettings.channelLabelRes("chatterfly"))
        assertEquals(R.string.settings_server_default, ExapiVoiceSettings.channelLabelRes(""))
        assertEquals(null, ExapiVoiceSettings.channelLabelRes("custom-x"))
        assertTrue(ExapiVoiceSettings.fallbackChannels.all { ExapiVoiceSettings.channelLabelRes(it) != null })
    }

    @Test
    fun streamsPcmAndDeliversFinalAfterStop() {
        val fixture = Fixture(channel = "doubao", key = "test-key")
        val stream = fixture.stream
        assertEquals("Bearer test-key", fixture.socket.request().header("Authorization"))
        assertNull(fixture.socket.request().url.query)
        stream.audio(byteArrayOf(0, -1, 42, 7), 2)
        assertEquals("start", JSONObject(fixture.socket.sent[0] as String).getString("type"))
        assertEquals("doubao", JSONObject(fixture.socket.sent[0] as String).getString("channel"))
        assertEquals(ByteString.of(0, -1), fixture.socket.sent[1])
        fixture.message("""{"type":"partial","text":"你好"}""")
        assertEquals(listOf("你好"), fixture.partials)
        assertTrue(fixture.results.isEmpty())
        stream.stop()
        assertEquals("stop", JSONObject(fixture.socket.sent.last() as String).getString("type"))
        fixture.message("""{"type":"final","text":"你好世界"}""")
        assertEquals(listOf(VoiceAsrResult(true, "你好世界")), fixture.results)
        assertTrue(fixture.socket.closed)
    }

    @Test
    fun serverEndpointCanFinalizeBeforeClientStops() {
        val fixture = Fixture()
        fixture.stream.audio(byteArrayOf(1, 2), 2)
        fixture.message("""{"type":"partial","text":"你好"}""")
        fixture.message("""{"type":"final","text":"你好世界"}""")
        fixture.listener.onClosing(fixture.socket, 1000, "")
        fixture.stream.stop()

        assertEquals(listOf(VoiceAsrResult(true, "你好世界")), fixture.results)
        assertTrue(fixture.socket.closed)
    }

    @Test
    fun cancelSuppressesLateMessagesAndOmitsDefaultChannelAndKey() {
        val fixture = Fixture()
        assertNull(fixture.socket.request().header("Authorization"))
        fixture.stream.audio(byteArrayOf(1, 2), 2)
        assertFalse(JSONObject(fixture.socket.sent[0] as String).has("channel"))
        fixture.stream.cancel()
        assertEquals("cancel", JSONObject(fixture.socket.sent.last() as String).getString("type"))
        fixture.message("""{"type":"partial","text":"ignored"}""")
        fixture.message("""{"type":"final","text":"ignored"}""")
        assertTrue(fixture.partials.isEmpty())
        assertTrue(fixture.results.isEmpty())
    }

    @Test
    fun websocketErrorsKeepTheirHttpStatusForRetry() {
        for (code in listOf(401, 429, 504, 0)) {
            val fixture = Fixture()
            fixture.listener.onFailure(fixture.socket, IOException(), if (code == 0) null else fixture.response(code))
            val result = fixture.results.single()
            assertEquals(code, result.httpCode)
        }
        val limited = Fixture()
        limited.message("""{"type":"error","error":"rate limit exceeded, retry after 5s"}""")
        assertEquals(429, limited.results.single().httpCode)
    }

    @Test
    fun websocketCloseBeforeFinalIsAFailure() {
        val fixture = Fixture()
        fixture.stream.audio(byteArrayOf(1, 2), 2)
        fixture.stream.stop()
        fixture.listener.onClosing(fixture.socket, 1000, "closed before final")
        assertFalse(fixture.results.single().hasVoiceText())
    }

    private class Fixture(channel: String = "", key: String = "") {
        lateinit var socket: FakeSocket
        lateinit var listener: WebSocketListener
        val partials = mutableListOf<String>()
        val results = mutableListOf<VoiceAsrResult>()
        val stream = ExapiStream(key, channel, { partials.add(it) }, { results.add(it) }) { request, events ->
            listener = events
            FakeSocket(request).also { socket = it }
        }

        init {
            listener.onOpen(socket, response(101))
        }

        fun response(code: Int): Response = Response.Builder().request(socket.request())
            .protocol(Protocol.HTTP_1_1).code(code).message("test").build()

        fun message(text: String) = listener.onMessage(socket, text)
    }

    private class FakeSocket(private val request: Request) : WebSocket {
        val sent = mutableListOf<Any>()
        var closed = false
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = sent.add(text)
        override fun send(bytes: ByteString) = sent.add(bytes)
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() = Unit
    }
}
