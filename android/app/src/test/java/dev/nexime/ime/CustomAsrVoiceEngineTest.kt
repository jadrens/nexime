package dev.nexime.ime

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class CustomAsrVoiceEngineTest {

    @Test
    fun normalizeAsrEndpointUrl_handlesPublicPresetsCustomPathsAndSecurity() {
        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("https://api.siliconflow.cn/v1")
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("https://api.groq.com/openai/v1/")
        )
        assertEquals(
            "https://my-proxy.example.com/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("https://my-proxy.example.com")
        )
        // Custom self-hosted path ending with /asr or /inference is preserved verbatim
        assertEquals(
            "http://192.168.1.50:8080/inference",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("http://192.168.1.50:8080/inference")
        )
        assertEquals(
            "http://127.0.0.1:8000/asr",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("http://127.0.0.1:8000/asr")
        )
        assertEquals(
            "http://100.64.1.2:8000/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("http://100.64.1.2:8000/v1")
        )
        // Chat audio format resolves to /chat/completions
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                VoiceAsrConfig.FORMAT_CHAT_AUDIO
            )
        )
        // Public plaintext HTTP must be rejected
        assertNull(CustomAsrVoiceEngine.normalizeAsrEndpointUrl("http://api.openai.com/v1"))
        assertNull(CustomAsrVoiceEngine.normalizeAsrEndpointUrl("ftp://127.0.0.1/v1"))
        assertNull(CustomAsrVoiceEngine.normalizeAsrEndpointUrl("   "))

        // Bare hostnames without scheme auto-prepend https:// for public domains and http:// for LAN/localhost
        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("api.siliconflow.cn/v1")
        )
        assertEquals(
            "http://192.168.1.50:8080/inference",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("192.168.1.50:8080/inference")
        )
        assertEquals(
            "http://localhost:8000/v1/audio/transcriptions",
            CustomAsrVoiceEngine.normalizeAsrEndpointUrl("localhost:8000/v1")
        )
    }

    @Test
    fun encodePcm16ToWav_producesValidRiffHeaderAndPayload() {
        val pcm = ByteArray(320) { (it and 0xFF).toByte() }
        val wav = CustomAsrVoiceEngine.encodePcm16ToWav(pcm, sampleRate = 16000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, StandardCharsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, StandardCharsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, StandardCharsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, StandardCharsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals(1, bb.getShort(20).toInt()) // PCM
        assertEquals(1, bb.getShort(22).toInt()) // mono
        assertEquals(16000, bb.getInt(24)) // sample rate
        assertEquals(32000, bb.getInt(28)) // byte rate
        assertEquals(16, bb.getShort(34).toInt()) // bits per sample
        assertEquals(pcm.size, bb.getInt(40)) // data chunk size
    }

    @Test
    fun buildWhisperMultipartBody_containsExpectedFieldsAndWavFile() {
        val wav = CustomAsrVoiceEngine.encodePcm16ToWav(ByteArray(32))
        val body = CustomAsrVoiceEngine.buildWhisperMultipartBody(
            boundary = "TESTBOUNDARY",
            wavBytes = wav,
            model = "FunAudioLLM/SenseVoiceSmall",
            languageCode = "zh",
            prompt = "左炔诺孕酮雌醚片"
        )
        val text = String(body, StandardCharsets.UTF_8)
        assertTrue(text.contains("name=\"model\"\r\n\r\nFunAudioLLM/SenseVoiceSmall"))
        assertTrue(text.contains("name=\"language\"\r\n\r\nzh"))
        assertTrue(text.contains("name=\"prompt\"\r\n\r\n左炔诺孕酮雌醚片"))
        assertTrue(text.contains("filename=\"voice.wav\""))
        assertTrue(text.contains("Content-Type: audio/wav"))
        assertTrue(text.contains("--TESTBOUNDARY--"))
    }

    @Test
    fun parseAsrResponse_handlesWhisperSenseVoiceFunAsrAndChatAudio() {
        assertEquals(
            "左炔诺孕酮雌醚片",
            CustomAsrVoiceEngine.parseAsrResponse("""{"text":"左炔诺孕酮雌醚片"}""")
        )
        // SenseVoice control tags stripped cleanly
        assertEquals(
            "戊酸雌二醇片，每天一次。",
            CustomAsrVoiceEngine.parseAsrResponse(
                """{"text":"<|zh|><|NEUTRAL|><|Speech|><|withitn|>戊酸雌二醇片，每天一次。"}"""
            )
        )
        // Custom FunASR / generic JSON schemas
        assertEquals(
            "醋酸环丙孕酮",
            CustomAsrVoiceEngine.parseAsrResponse("""{"result":"醋酸环丙孕酮"}""")
        )
        assertEquals(
            "司美格鲁肽",
            CustomAsrVoiceEngine.parseAsrResponse("""{"data":{"transcript":"司美格鲁肽"}}""")
        )
        // OpenAI multimodal chat completions
        assertEquals(
            "Hello NexIME voice API!",
            CustomAsrVoiceEngine.parseAsrResponse(
                """{"choices":[{"message":{"content":"Hello NexIME voice API!"}}]}"""
            )
        )
        // Plain text response
        assertEquals(
            "纯文本返回测试",
            CustomAsrVoiceEngine.parseAsrResponse("  纯文本返回测试 \n")
        )
    }

    @Test
    fun voiceAsrConfig_backendRoutingLogic() {
        val unconfiguredAuto = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "",
            model = "whisper-1"
        )
        assertFalse(unconfiguredAuto.isConfigured())
        assertFalse(unconfiguredAuto.shouldUseApi(systemRecognizerAvailable = true))
        assertFalse(unconfiguredAuto.shouldUseApi(systemRecognizerAvailable = false))

        val configuredAuto = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "FunAudioLLM/SenseVoiceSmall"
        )
        assertTrue(configuredAuto.isConfigured())
        assertTrue(configuredAuto.shouldUseApi(systemRecognizerAvailable = true))
        assertTrue(configuredAuto.shouldUseApi(systemRecognizerAvailable = false))

        val forcedSystem = configuredAuto.copy(backendMode = VoiceAsrConfig.BACKEND_SYSTEM)
        assertFalse(forcedSystem.shouldUseApi(systemRecognizerAvailable = true))

        val forcedApi = unconfiguredAuto.copy(backendMode = VoiceAsrConfig.BACKEND_API)
        assertTrue(forcedApi.shouldUseApi(systemRecognizerAvailable = true))
    }

    @Test
    fun transcribeWavBlocking_roundTripsAgainstLocalMockWhisperServer() {
        var capturedAuth: String? = null
        var capturedContentType: String? = null
        var capturedBytes = 0

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/audio/transcriptions") { exchange ->
            capturedAuth = exchange.requestHeaders.getFirst("Authorization")
            capturedContentType = exchange.requestHeaders.getFirst("Content-Type")
            capturedBytes = exchange.requestBody.readBytes().size
            val resp = """{"text":"<|zh|><|Speech|>自定义语音接口测试成功"}""".toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.createContext("/v1/auth-fail/audio/transcriptions") { exchange ->
            exchange.requestBody.readBytes()
            val resp = """{"error":{"message":"invalid api key"}}""".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(401, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()

        try {
            val port = server.address.port
            val engine = CustomAsrVoiceEngine()

            val cfgOk = VoiceAsrConfig(
                backendMode = VoiceAsrConfig.BACKEND_API,
                apiFormat = VoiceAsrConfig.FORMAT_WHISPER,
                baseUrl = "http://127.0.0.1:$port/v1",
                apiKey = "sk-test-voice",
                model = "whisper-local"
            )
            val resolve = { id: Int, args: Array<Any> -> "$id: ${args.joinToString()}" }
            val (ok, msg) = engine.testConnection(cfgOk, resolve)
            assertTrue("Expected testConnection ok, got: $msg", ok)
            assertTrue(msg.startsWith("${R.string.service_voice_test_preview}:"))
            assertEquals("Bearer sk-test-voice", capturedAuth)
            assertNotNull(capturedContentType)
            assertTrue(capturedContentType!!.startsWith("multipart/form-data; boundary="))
            assertTrue(capturedBytes > 1000)

            val cfgFail = cfgOk.copy(baseUrl = "http://127.0.0.1:$port/v1/auth-fail")
            val (failOk, failMsg) = engine.testConnection(cfgFail, resolve)
            assertFalse(failOk)
            assertTrue(failMsg.contains("401"))
            assertTrue(failMsg.contains("invalid api key"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun gradioSenseVoice_normalizesUrlAndParsesSseStrippingTags() {
        val url = CustomAsrVoiceEngine.normalizeAsrEndpointUrl(
            VoiceAsrConfig.FREE_SENSEVOICE_BASE_URL,
            VoiceAsrConfig.FORMAT_GRADIO_SENSEVOICE
        )
        assertEquals("https://funaudiollm-sensevoice.hf.space/gradio_api", url)
        assertTrue(VoiceAsrConfig.freeSenseVoiceFallback().isConfigured())

        val sse = """
            event: generating
            data: ["..."]

            event: complete
            data: ["<|zh|><|NEUTRAL|><|Speech|><|woitn|>今天天气真不错"]
        """.trimIndent()
        assertEquals("今天天气真不错", CustomAsrVoiceEngine.parseGradioSenseVoiceSse(sse))
    }
}
