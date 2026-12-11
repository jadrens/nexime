package dev.nexime.ime

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LlmNextWordEngineTest {

    private val dummyContext = ContextWrapper(null)

    private fun wrapOpenAiCompletion(content: String): String {
        val message = JSONObject().put("role", "assistant").put("content", content)
        val choice = JSONObject().put("index", 0).put("message", message)
        return JSONObject()
            .put("id", "chatcmpl-test")
            .put("choices", org.json.JSONArray().put(choice))
            .toString()
    }

    // ==================== 1. URL Normalization & Security Guardrails ====================

    @Test
    fun `normalizeChatCompletionsUrl appends endpoint and preserves existing path`() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("https://api.deepseek.com/v1")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("  https://api.openai.com/v1///  ")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("https://api.openai.com/v1/chat/completions")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai")
        )
    }

    @Test
    fun `normalizeChatCompletionsUrl allows http for loopback and RFC1918 LAN only`() {
        assertEquals(
            "http://127.0.0.1:11434/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://127.0.0.1:11434/v1")
        )
        assertEquals(
            "http://localhost:8000/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://localhost:8000/v1/")
        )
        assertEquals(
            "http://10.0.0.12:11434/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://10.0.0.12:11434/v1")
        )
        assertEquals(
            "http://192.168.1.88:11434/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://192.168.1.88:11434/v1")
        )
        assertEquals(
            "http://172.16.0.5:8000/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://172.16.0.5:8000/v1")
        )
        assertEquals(
            "http://172.31.255.10:8000/v1/chat/completions",
            LlmNextWordEngine.normalizeChatCompletionsUrl("http://172.31.255.10:8000/v1")
        )
    }

    @Test
    fun `normalizeChatCompletionsUrl rejects public cleartext http and invalid schemes`() {
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://example.com/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://api.openai.com/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://8.8.8.8/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://172.15.0.1/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://172.32.0.1/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("http://192.169.1.1/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("ftp://127.0.0.1/v1"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("file:///etc/hosts"))
        assertNull(LlmNextWordEngine.normalizeChatCompletionsUrl("   "))
    }

    // ==================== 2. Robust Response Parsing ====================

    @Test
    fun `parseSuggestionsFromCompletion parses JSON array and filters echoes, duplicates, and overlong items`() {
        val content = """
            ["不错", "很好", "天气", "今天天气", "不错", "", "这是一段超过十六个汉字的非常长的续写内容肯定要被过滤掉才行", "适合出门", "https://example.com", "真舒服"]
        """.trimIndent()

        val parsed = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = wrapOpenAiCompletion(content),
            trailingContext = "今天天气",
            isEnglish = false,
            limit = 6
        )

        assertEquals(listOf("不错", "很好", "适合出门", "真舒服"), parsed)
    }

    @Test
    fun `parseSuggestionsFromCompletion strips think tags and markdown code fences`() {
        val deepSeekR1Content = """
            <think>
            用户刚输入“晚上一起”，常见续写有“吃饭”、“看电影”、“去散步”。
            需要返回纯 JSON 数组。
            </think>
            ```json
            ["吃饭", "看电影", "去散步", "吃火锅"]
            ```
        """.trimIndent()

        val parsed = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = wrapOpenAiCompletion(deepSeekR1Content),
            trailingContext = "晚上一起",
            isEnglish = false,
            limit = 6
        )

        assertEquals(listOf("吃饭", "看电影", "去散步", "吃火锅"), parsed)
    }

    @Test
    fun `parseSuggestionsFromCompletion handles plain numbered list and English filtering`() {
        val numberedList = """
            1. to the park
            2. home
            3. Go
            4. HOME
            5. this suggestion is way longer than thirty two ascii characters so it must be dropped
            6. out for dinner
        """.trimIndent()

        val parsed = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = wrapOpenAiCompletion(numberedList),
            trailingContext = "I want to go",
            isEnglish = true,
            limit = 6
        )

        // "Go" echoes trailing word "go"; "HOME" duplicates "home"; >32 ASCII chars dropped
        assertEquals(listOf("to the park", "home", "out for dinner"), parsed)
    }

    @Test
    fun `parseSuggestionsFromCompletion handles null content gracefully`() {
        val nullContentJson = """{"choices":[{"message":{"role":"assistant","content":null}}]}"""
        val parsed = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = nullContentJson,
            trailingContext = "今天",
            isEnglish = false,
            limit = 5
        )
        assertTrue(parsed.isEmpty())
    }

    // ==================== 3. End-to-End Request Payload, LRU Cache & Circuit Breaker ====================

    @Test
    fun `fetchNextWordSuggestions verifies OpenAI payload headers and serves LRU cache hits`() = runBlocking {
        var fakeNow = 1_000_000L
        val httpCalls = AtomicInteger(0)
        var capturedRequest: LlmNextWordEngine.HttpPostRequest? = null

        val engine = LlmNextWordEngine(
            nowMs = { fakeNow },
            httpPostOverride = { req ->
                httpCalls.incrementAndGet()
                capturedRequest = req
                LlmNextWordEngine.HttpPostOutcome.Success(
                    statusCode = 200,
                    body = wrapOpenAiCompletion("""["不错", "很好", "真舒服"]""")
                )
            }
        )

        val config = LlmSuggestConfig(
            enabled = true,
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-secret-test-key",
            model = "deepseek-chat",
            timeoutMs = 2200
        )

        val first = engine.fetchNextWordSuggestions(
            context = dummyContext,
            config = config,
            surroundingContext = "今天北京的天气真",
            isEnglish = false,
            wifiOnly = false,
            limit = 6
        )

        assertEquals(1, httpCalls.get())
        assertEquals(listOf("不错", "很好", "真舒服"), first.map { it.text })
        assertTrue(first.all { it.source == "llm_next" && it.caption?.resourceId == R.string.keyboard_ai_badge && it.consumedSyllables == 0 })

        // Verify HTTP request URL, Authorization header, and JSON payload fields
        val req = capturedRequest
        assertNotNull(req)
        assertEquals("https://api.deepseek.com/v1/chat/completions", req!!.url)
        assertEquals("Bearer sk-secret-test-key", req.headers["Authorization"])
        assertEquals("application/json; charset=UTF-8", req.headers["Content-Type"])

        val payload = JSONObject(req.body)
        assertEquals("deepseek-chat", payload.getString("model"))
        assertEquals(0.2, payload.getDouble("temperature"), 0.001)
        assertEquals(160, payload.getInt("max_tokens"))
        val messages = payload.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertTrue(messages.getJSONObject(1).getString("content").contains("lang=zh"))
        assertTrue(messages.getJSONObject(1).getString("content").contains("今天北京的天气真"))

        // Second identical call must hit 10-min LRU cache with 0 extra HTTP requests
        val second = engine.fetchNextWordSuggestions(
            context = dummyContext,
            config = config,
            surroundingContext = "今天北京的天气真",
            isEnglish = false,
            wifiOnly = false,
            limit = 6
        )
        assertEquals(1, httpCalls.get())
        assertEquals(first.map { it.text }, second.map { it.text })

        // Advance clock past 10-minute TTL -> cache expires and fetches again
        fakeNow += LlmNextWordEngine.CACHE_TTL_MS + 1L
        engine.fetchNextWordSuggestions(
            context = dummyContext,
            config = config,
            surroundingContext = "今天北京的天气真",
            isEnglish = false,
            wifiOnly = false,
            limit = 6
        )
        assertEquals(2, httpCalls.get())
    }

    @Test
    fun `fetchNextWordSuggestions omits Authorization header when apiKey is blank for local Ollama`() = runBlocking {
        var capturedHeaders: Map<String, String>? = null
        val engine = LlmNextWordEngine(
            httpPostOverride = { req ->
                capturedHeaders = req.headers
                LlmNextWordEngine.HttpPostOutcome.Success(
                    statusCode = 200,
                    body = wrapOpenAiCompletion("""["继续", "开始"]""")
                )
            }
        )
        val config = LlmSuggestConfig(
            enabled = true,
            baseUrl = "http://127.0.0.1:11434/v1",
            apiKey = "",
            model = "qwen2.5:1.5b"
        )

        val cands = engine.fetchNextWordSuggestions(
            context = dummyContext,
            config = config,
            surroundingContext = "我们准备",
            isEnglish = false,
            wifiOnly = true,
            limit = 4
        )

        assertEquals(listOf("继续", "开始"), cands.map { it.text })
        assertNotNull(capturedHeaders)
        assertFalse(capturedHeaders!!.containsKey("Authorization"))
    }

    @Test
    fun `3-strike 25s circuit breaker skips failing endpoint until cooldown or resetCircuitBreaker`() = runBlocking {
        var fakeNow = 2_000_000L
        val httpCalls = AtomicInteger(0)
        var shouldFail = true

        val engine = LlmNextWordEngine(
            nowMs = { fakeNow },
            httpPostOverride = {
                httpCalls.incrementAndGet()
                if (shouldFail) {
                    LlmNextWordEngine.HttpPostOutcome.Failure(500, "Server error")
                } else {
                    LlmNextWordEngine.HttpPostOutcome.Success(
                        statusCode = 200,
                        body = wrapOpenAiCompletion("""["恢复了", "正常"]""")
                    )
                }
            }
        )

        val config = LlmSuggestConfig(
            enabled = true,
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-test",
            model = "gpt-4o-mini"
        )

        // Strike 1 & Strike 2 -> still closed (tolerant of brief 5G blips)
        assertTrue(engine.fetchNextWordSuggestions(dummyContext, config, "测试上下文一", false, false).isEmpty())
        assertEquals(1, httpCalls.get())
        assertFalse(engine.isEndpointCircuitOpen("https://api.openai.com/v1/chat/completions"))

        assertTrue(engine.fetchNextWordSuggestions(dummyContext, config, "测试上下文二", false, false).isEmpty())
        assertEquals(2, httpCalls.get())
        assertFalse(engine.isEndpointCircuitOpen("https://api.openai.com/v1/chat/completions"))

        // Strike 3 -> opens circuit breaker for 25s
        assertTrue(engine.fetchNextWordSuggestions(dummyContext, config, "测试上下文二半", false, false).isEmpty())
        assertEquals(3, httpCalls.get())
        assertTrue(engine.isEndpointCircuitOpen("https://api.openai.com/v1/chat/completions"))

        // Call while open -> 0 HTTP calls
        assertTrue(engine.fetchNextWordSuggestions(dummyContext, config, "测试上下文三", false, false).isEmpty())
        assertEquals(3, httpCalls.get())

        // Advance past cooldown -> retries and succeeds
        fakeNow += LlmNextWordEngine.CIRCUIT_BREAKER_TTL_MS + 1L
        shouldFail = false
        val recovered = engine.fetchNextWordSuggestions(dummyContext, config, "测试上下文四", false, false)
        assertEquals(4, httpCalls.get())
        assertEquals(listOf("恢复了", "正常"), recovered.map { it.text })
        assertFalse(engine.isEndpointCircuitOpen("https://api.openai.com/v1/chat/completions"))
    }

    @Test
    fun `testConnection returns latency and sample suggestions on success and friendly errors on failure`() = runBlocking {
        val resolve = { id: Int, args: Array<Any> -> "$id: ${args.joinToString()}" }
        var fakeNow = 5_000L
        val okEngine = LlmNextWordEngine(
            nowMs = {
                val cur = fakeNow
                fakeNow += 135L
                cur
            },
            httpPostOverride = {
                LlmNextWordEngine.HttpPostOutcome.Success(
                    statusCode = 200,
                    body = wrapOpenAiCompletion("""["好", "不错", "晴朗"]""")
                )
            }
        )

        val (ok, okMsg) = okEngine.testConnection(
            context = dummyContext,
            resolve = resolve,
            config = LlmSuggestConfig(
                enabled = true,
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-valid",
                model = "gpt-4o-mini"
            )
        )
        assertTrue(ok)
        assertTrue(okMsg.startsWith("${R.string.service_llm_test_success}: 135, "))
        assertTrue(okMsg.contains("好"))

        val authFailEngine = LlmNextWordEngine(
            httpPostOverride = {
                LlmNextWordEngine.HttpPostOutcome.Failure(401, "Invalid API key")
            }
        )
        val (fail401, msg401) = authFailEngine.testConnection(
            context = dummyContext,
            resolve = resolve,
            config = LlmSuggestConfig(
                enabled = true,
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-bad",
                model = "gpt-4o-mini"
            )
        )
        assertFalse(fail401)
        assertTrue(msg401.contains("401"))

        val (badUrlOk, _) = okEngine.testConnection(
            context = dummyContext,
            resolve = resolve,
            config = LlmSuggestConfig(
                enabled = true,
                baseUrl = "http://public-insecure.example.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o-mini"
            )
        )
        assertFalse(badUrlOk)
    }
}
