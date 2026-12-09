package dev.nexime.ime

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SpeechProvidersTest {
    @Test
    fun iflytekSignsAndSendsStatusFrames() {
        val f = Fixture(SpeechProvider.IFLYTEK)
        val query = f.request.url
        val auth = String(Base64.getDecoder().decode(query.queryParameter("authorization")))
        assertTrue(auth.contains("signature=\"Olf2UYop9D8NjuZhMPph0WKsXPLUP5ZhSTnvQFqVCgQ=\""))
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", query.queryParameter("date"))
        f.audio()
        val frame = JSONObject(f.socket.frames.single() as String)
        assertEquals("123", frame.getJSONObject("common").getString("app_id"))
        assertEquals(0, frame.getJSONObject("data").getInt("status"))
        assertEquals(1280, Base64.getDecoder().decode(frame.getJSONObject("data").getString("audio")).size)
        f.event("""{"code":0,"data":{"status":1,"result":{"sn":1,"ws":[{"cw":[{"w":"你"}]}]}}}""")
        f.stream.stop()
        assertEquals(2, JSONObject(f.socket.frames.last() as String).getJSONObject("data").getInt("status"))
        f.event("""{"code":0,"data":{"status":2,"result":{"sn":2,"ws":[{"cw":[{"w":"好"}]}]}}}""")
        f.expect("你好")
    }

    @Test
    fun tencentSignsAndWaitsForSessionReadiness() {
        val f = Fixture(SpeechProvider.TENCENT)
        assertEquals("/asr/v2/123", f.request.url.encodedPath)
        assertEquals("z5iUnz7h4+IHgTbmMSpdhYOoXnU=", f.request.url.queryParameter("signature"))
        assertTrue(f.request.url.encodedQuery!!.contains("%2B"))
        f.audio()
        assertTrue(f.socket.frames.isEmpty())
        f.event("""{"code":0,"voice_id":"voice"}""")
        assertEquals(6400, (f.socket.frames.single() as ByteString).size)
        f.event("""{"code":0,"result":{"index":0,"slice_type":1,"voice_text_str":"你"}}""")
        f.stream.stop()
        assertEquals("""{"type":"end"}""", f.socket.frames.last())
        f.event("""{"code":0,"result":{"index":0,"slice_type":2,"voice_text_str":"你好"}}""")
        f.event("""{"code":0,"final":1}""")
        f.expect("你好")
    }

    @Test
    fun deepgramAndCloudflareUseTheirOwnCredentialHeaders() {
        for (provider in listOf(SpeechProvider.DEEPGRAM, SpeechProvider.CLOUDFLARE)) {
            val f = Fixture(provider)
            if (provider == SpeechProvider.DEEPGRAM) {
                assertEquals("Token test-key", f.request.header("Authorization"))
                assertEquals("nova-3", f.request.url.queryParameter("model"))
            } else {
                assertEquals("Bearer test-key", f.request.header("cf-aig-authorization"))
                assertEquals("/v1/account/gateway/workers-ai", f.request.url.encodedPath)
                assertEquals("@cf/deepgram/nova-3", f.request.url.queryParameter("model"))
            }
            f.audio()
            f.event("""{"type":"Results","is_final":false,"channel":{"alternatives":[{"transcript":"你"}]}}""")
            f.stream.stop()
            assertEquals("""{"type":"CloseStream"}""", f.socket.frames.last())
            f.event("""{"type":"Results","is_final":true,"channel":{"alternatives":[{"transcript":"你好"}]}}""")
            f.event("""{"type":"Metadata"}""")
            f.expect("你好")
        }
    }

    @Test
    fun cartesiaUsesMandarinCapableModelAndWaitsForDone() {
        val f = Fixture(SpeechProvider.CARTESIA)
        assertEquals("test-key", f.request.header("X-Api-Key"))
        assertEquals("ink-preview", f.request.url.queryParameter("model"))
        assertEquals("zh", f.request.url.queryParameter("language_hint"))
        f.audio()
        f.event("""{"type":"transcript","text":"你","is_final":false}""")
        f.stream.stop()
        assertEquals("close", f.socket.frames.last())
        f.event("""{"type":"transcript","text":"你好","is_final":true}""")
        f.event("""{"type":"done"}""")
        f.expect("你好")
    }

    @Test
    fun assemblyUpdatesTheSameTurnAndWaitsForTermination() {
        val f = Fixture(SpeechProvider.ASSEMBLY)
        assertEquals("test-key", f.request.header("Authorization"))
        assertEquals("/v3/ws", f.request.url.encodedPath)
        f.event("""{"type":"Begin"}""")
        f.audio()
        f.event("""{"type":"Turn","turn_order":0,"transcript":"你","end_of_turn":false}""")
        f.stream.stop()
        assertEquals("""{"type":"Terminate"}""", f.socket.frames.last())
        f.event("""{"type":"Turn","turn_order":0,"transcript":"你好","end_of_turn":true}""")
        f.event("""{"type":"Turn","turn_order":0,"transcript":"你好！","end_of_turn":true}""")
        f.event("""{"type":"Termination"}""")
        f.expect("你好！")
    }

    @Test
    fun speechmaticsStartsWithRawPcmAndEndsWithTheSequenceNumber() {
        val f = Fixture(SpeechProvider.SPEECHMATICS)
        assertEquals("Bearer test-key", f.request.header("Authorization"))
        val start = JSONObject(f.socket.frames.single() as String)
        assertEquals("cmn", start.getJSONObject("transcription_config").getString("language"))
        assertEquals("pcm_s16le", start.getJSONObject("audio_format").getString("encoding"))
        f.event("""{"message":"RecognitionStarted"}""")
        f.audio()
        f.event("""{"message":"AddPartialTranscript","metadata":{"transcript":"你"}}""")
        f.stream.stop()
        val stop = JSONObject(f.socket.frames.last() as String)
        assertEquals("EndOfStream", stop.getString("message"))
        assertEquals(1, stop.getInt("last_seq_no"))
        f.event("""{"message":"AddTranscript","metadata":{"transcript":"你好"}}""")
        f.event("""{"message":"EndOfTranscript"}""")
        f.expect("你好")
    }

    @Test
    fun googleRestUsesHeaderAuthAndParsesSequentialResults() {
        val request = googleSpeechRequest("test-key", "zh-CN", "AAE=")
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("test-key", request.header("x-goog-api-key"))
        assertEquals("/v1/speech:recognize", request.url.encodedPath)
        assertEquals("zh-CN", JSONObject(body).getJSONObject("config").getString("languageCode"))
        assertEquals("AAE=", JSONObject(body).getJSONObject("audio").getString("content"))
        assertEquals("one two", parseGoogleSpeech(JSONObject(
            """{"results":[{"alternatives":[{"transcript":"one"}]},{"alternatives":[{"transcript":"two"}]}]}"""
        )))
    }

    @Test
    fun azureRequiresRegionAndKeyButNotOptionalLanguage() {
        assertFalse(SpeechProviderConfig(SpeechProvider.AZURE, mapOf(SpeechField.API_KEY to "test-key")).isConfigured())
        assertTrue(SpeechProviderConfig(SpeechProvider.AZURE, mapOf(
            SpeechField.API_KEY to "test-key", SpeechField.REGION to "eastasia"
        )).isConfigured())
    }

    @Test
    fun cancelSilencesCallbacksAndUpgradeErrorsPreserveStatusCode() {
        val f = Fixture(SpeechProvider.DEEPGRAM)
        f.stream.cancel()
        f.event("""{"type":"Metadata"}""")
        assertTrue(f.results.isEmpty())
        assertTrue(f.socket.cancelled)
        val rejected = Fixture(SpeechProvider.DEEPGRAM)
        rejected.listener.onFailure(rejected.socket, IllegalStateException(), rejected.response(429))
        assertEquals(429, rejected.results.single().httpCode)
    }

    private class Fixture(provider: SpeechProvider) {
        val protocol = speechSocketProtocol(SpeechProviderConfig(provider, mapOf(
            SpeechField.API_KEY to "test-key", SpeechField.API_SECRET to "test-secret", SpeechField.APP_ID to "123",
            SpeechField.SECRET_ID to "test-id", SpeechField.SECRET_KEY to "test-secret",
            SpeechField.ACCOUNT_ID to "account", SpeechField.GATEWAY to "gateway"
        )), "zh-CN", now = 0, nonce = 42, voiceId = "voice")
        val request = protocol.request
        val socket = MockSocket(request)
        lateinit var listener: WebSocketListener
        val partials = mutableListOf<String>()
        val results = mutableListOf<VoiceAsrResult>()
        val stream = ProviderWebSocketStream(protocol, { partials.add(it) }, { results.add(it) }) { _, events ->
            listener = events
            socket
        }
        init { listener.onOpen(socket, response(101)) }
        fun response(code: Int): Response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("test").build()
        fun audio() = stream.audio(ByteArray(protocol.frameBytes), protocol.frameBytes)
        fun event(text: String) = listener.onMessage(socket, text)
        fun expect(expected: String) {
            assertEquals("你", partials.first())
            assertEquals(VoiceAsrResult(true, expected), results.single())
        }
    }

    private class MockSocket(private val request: Request) : WebSocket {
        val frames = mutableListOf<Any>()
        var cancelled = false
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = frames.add(text)
        override fun send(bytes: ByteString) = frames.add(bytes)
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
    }
}
