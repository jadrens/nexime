package dev.nexime.ime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class LlmSuggestConfig(
    val enabled: Boolean = false,
    val baseUrl: String = LlmNextWordEngine.DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = LlmNextWordEngine.DEFAULT_MODEL,
    val timeoutMs: Int = LlmNextWordEngine.DEFAULT_TIMEOUT_MS
) {
    val isConfigured: Boolean
        get() {
            if (!enabled) return false
            val resolved = LlmNextWordEngine.resolveChatCompletionsUrl(baseUrl) ?: return false
            if (model.trim().isEmpty()) return false
            val host = runCatching { URL(resolved).host.lowercase(Locale.ROOT) }.getOrDefault("")
            if (host.isNotEmpty() && LlmNextWordEngine.isPrivateOrLoopbackHost(host)) {
                return true
            }
            return apiKey.trim().isNotEmpty()
        }
}

/**
 * Zero-dependency OpenAI-compatible General LLM post-commit next-word / next-phrase suggestion engine.
 *
 * Design guarantees:
 * - Zero Main-thread I/O: all HTTP & connectivity operations execute on [Dispatchers.IO].
 * - Cooperative cancellation: hooks `coroutineContext[Job]?.invokeOnCompletion { conn.disconnect() }`
 *   so every new keystroke or IME dismissal aborts in-flight sockets immediately.
 * - Cleartext transport guardrail: allows `https://` for any host and `http://` ONLY for loopback
 *   or RFC-1918 LAN private addresses (`localhost`, `127.*`, `::1`, `10.*`, `192.168.*`, `172.16-31.*`)
 *   so local Ollama/vLLM works while preventing accidental cleartext API key leaks to public hosts.
 * - Thread-safe `128`-entry `10`-minute LRU cache and `2`-strike `2`-minute per-endpoint circuit breaker.
 * - Robust response parser handling `<think>...</think>` blocks (DeepSeek-R1 / Qwen3), markdown code
 *   fences, strict JSON arrays, and graceful newline / numbered-list fallbacks.
 */
class LlmNextWordEngine(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    internal val httpPostOverride: ((HttpPostRequest) -> HttpPostOutcome)? = null
) {

    data class HttpPostRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: String,
        val timeoutMs: Int
    )

    sealed class HttpPostOutcome {
        data class Success(val statusCode: Int, val body: String) : HttpPostOutcome()
        data class Failure(val statusCode: Int = 0, val errorMessage: String = "") : HttpPostOutcome()
    }

    private data class CacheEntry(
        val results: List<RichCandidate>,
        val expiresAtMs: Long
    )

    private data class EndpointHealth(
        var consecutiveFailures: Int = 0,
        var openUntilMs: Long = 0L
    )

    private val cacheLock = Any()
    private val lruCache = object : LinkedHashMap<String, CacheEntry>(CACHE_MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > CACHE_MAX_ENTRIES
        }
    }

    private val circuitLock = Any()
    private val endpointHealthMap = HashMap<String, EndpointHealth>(8)

    fun clearCache() {
        synchronized(cacheLock) {
            lruCache.clear()
        }
    }

    fun resetCircuitBreaker() {
        synchronized(circuitLock) {
            endpointHealthMap.clear()
        }
    }

    internal fun isEndpointCircuitOpen(urlOrKey: String): Boolean {
        val key = endpointCircuitKey(urlOrKey)
        if (key.isEmpty()) return false
        val now = nowMs()
        synchronized(circuitLock) {
            val health = endpointHealthMap[key] ?: return false
            if (health.openUntilMs > now) return true
            if (health.openUntilMs != 0L) {
                health.openUntilMs = 0L
                health.consecutiveFailures = 0
            }
            return false
        }
    }

    internal fun recordEndpointSuccess(urlOrKey: String) {
        val key = endpointCircuitKey(urlOrKey)
        if (key.isEmpty()) return
        synchronized(circuitLock) {
            val health = endpointHealthMap[key] ?: return
            health.consecutiveFailures = 0
            health.openUntilMs = 0L
        }
    }

    internal fun recordEndpointFailure(urlOrKey: String) {
        val key = endpointCircuitKey(urlOrKey)
        if (key.isEmpty()) return
        val now = nowMs()
        synchronized(circuitLock) {
            val health = endpointHealthMap.getOrPut(key) { EndpointHealth() }
            health.consecutiveFailures += 1
            if (health.consecutiveFailures >= CIRCUIT_BREAKER_THRESHOLD) {
                health.openUntilMs = now + CIRCUIT_BREAKER_TTL_MS
            }
        }
    }

    private fun getCached(key: String): List<RichCandidate>? {
        val now = nowMs()
        synchronized(cacheLock) {
            val entry = lruCache[key] ?: return null
            if (entry.expiresAtMs > now) {
                return entry.results
            }
            lruCache.remove(key)
            return null
        }
    }

    private fun putCached(key: String, results: List<RichCandidate>) {
        val expiresAt = nowMs() + CACHE_TTL_MS
        synchronized(cacheLock) {
            lruCache[key] = CacheEntry(results = results, expiresAtMs = expiresAt)
        }
    }

    fun isNetworkEligible(
        context: Context,
        wifiOnly: Boolean,
        targetUrl: String = DEFAULT_BASE_URL
    ): Boolean {
        val host = extractNormalizedHost(targetUrl)
        if (host.isNotEmpty() && isLoopbackHost(host)) {
            return true
        }
        val isPrivateOrTailscale = host.isNotEmpty() && isPrivateOrLoopbackHost(host)
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false

            val hasDirectWifiOrEthernet =
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val hasUnderlyingWifiOrEth = hasDirectWifiOrEthernet || (hasVpn && hasUnderlyingNonVpnWifiOrEthernet(cm))
            val hasOnlyCellularBeneathVpn = hasVpn && !hasUnderlyingWifiOrEth && hasUnderlyingNonVpnCellular(cm)

            if (isPrivateOrTailscale) {
                return if (wifiOnly) {
                    hasUnderlyingWifiOrEth || (hasVpn && !hasOnlyCellularBeneathVpn)
                } else {
                    hasDirectWifiOrEthernet || hasVpn || hasCellular
                }
            }

            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !hasVpn
            ) {
                return false
            }

            if (wifiOnly) {
                hasUnderlyingWifiOrEth
            } else {
                hasCellular ||
                    hasVpn ||
                    hasDirectWifiOrEthernet ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }.getOrDefault(false)
    }

    private fun hasUnderlyingNonVpnWifiOrEthernet(cm: ConnectivityManager): Boolean {
        return runCatching {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                val c = cm.getNetworkCapabilities(net)
                c != null &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        }.getOrDefault(false)
    }

    private fun hasUnderlyingNonVpnCellular(cm: ConnectivityManager): Boolean {
        return runCatching {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                val c = cm.getNetworkCapabilities(net)
                c != null &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
        }.getOrDefault(false)
    }

    private suspend fun executeHttpPost(request: HttpPostRequest): HttpPostOutcome {
        currentCoroutineContext().ensureActive()
        val override = httpPostOverride
        if (override != null) {
            return try {
                override(request)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                HttpPostOutcome.Failure(0, t.message ?: t.javaClass.simpleName)
            }
        }

        var conn: HttpURLConnection? = null
        var cancelHandle: DisposableHandle? = null
        return try {
            val url = URL(request.url)
            val protocol = url.protocol.lowercase(Locale.ROOT)
            val host = url.host.lowercase(Locale.ROOT)
            if (protocol != "https" && !(protocol == "http" && isPrivateOrLoopbackHost(host))) {
                return HttpPostOutcome.Failure(0, "Blocked insecure endpoint")
            }
            val connection = (url.openConnection() as? HttpURLConnection)
                ?: return HttpPostOutcome.Failure(0, "Unsupported URL connection")
            conn = connection
            cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                runCatching { connection.disconnect() }
            }
            currentCoroutineContext().ensureActive()

            val clampedReadTimeout = request.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
            val clampedConnectTimeout = minOf(clampedReadTimeout, CONNECT_TIMEOUT_CAP_MS)

            connection.requestMethod = "POST"
            connection.connectTimeout = clampedConnectTimeout
            connection.readTimeout = clampedReadTimeout
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            request.headers.forEach { (k, v) ->
                connection.setRequestProperty(k, v)
            }

            val payloadBytes = request.body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payloadBytes.size)
            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            currentCoroutineContext().ensureActive()
            val code = connection.responseCode
            currentCoroutineContext().ensureActive()

            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bodyText = if (stream != null) {
                val baos = ByteArrayOutputStream(1024)
                val buf = ByteArray(4096)
                var total = 0
                stream.use { input ->
                    while (total < MAX_RESPONSE_BYTES) {
                        currentCoroutineContext().ensureActive()
                        val toRead = minOf(buf.size, MAX_RESPONSE_BYTES - total)
                        val n = input.read(buf, 0, toRead)
                        if (n < 0) break
                        if (n == 0) continue
                        baos.write(buf, 0, n)
                        total += n
                    }
                }
                baos.toString(Charsets.UTF_8.name())
            } else {
                ""
            }
            currentCoroutineContext().ensureActive()

            if (code in 200..299) {
                HttpPostOutcome.Success(code, bodyText)
            } else {
                HttpPostOutcome.Failure(code, extractApiErrorMessage(bodyText).ifBlank { "HTTP $code" })
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.Failure(0, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { cancelHandle?.dispose() }
            runCatching { conn?.disconnect() }
        }
    }

    suspend fun fetchNextWordSuggestions(
        context: Context,
        config: LlmSuggestConfig,
        surroundingContext: String,
        isEnglish: Boolean,
        wifiOnly: Boolean,
        limit: Int = 6
    ): List<RichCandidate> {
        if (!config.isConfigured || limit <= 0) return emptyList()
        val endpointUrl = resolveChatCompletionsUrl(config.baseUrl) ?: return emptyList()
        val cleanModel = config.model.trim()
        if (cleanModel.isEmpty()) return emptyList()

        val tailCtx = safeContextTail(surroundingContext, MAX_CONTEXT_CHARS).trim()
        if (tailCtx.length < 2) return emptyList()

        val langTag = if (isEnglish) "en" else "zh"
        val cacheKey = buildCacheKey(endpointUrl, cleanModel, langTag, tailCtx, isEnglish)
        getCached(cacheKey)?.let { return it.take(limit) }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (isEndpointCircuitOpen(endpointUrl)) {
                return@withContext emptyList()
            }
            if (httpPostOverride == null && !isNetworkEligible(context, wifiOnly, endpointUrl)) {
                return@withContext emptyList()
            }

            val host = extractNormalizedHost(endpointUrl)
            val effectiveTimeoutMs = if (host.isNotEmpty() && isPrivateOrLoopbackHost(host)) {
                maxOf(config.timeoutMs, PRIVATE_HOST_MIN_TIMEOUT_MS)
            } else {
                config.timeoutMs
            }

            val qwen3ThinkingFlag = isQwen3Model(cleanModel)
            val req = buildChatCompletionsRequest(
                endpointUrl = endpointUrl,
                config = config.copy(model = cleanModel),
                surroundingContext = tailCtx,
                isEnglish = isEnglish,
                timeoutMs = effectiveTimeoutMs,
                includeEnableThinking = qwen3ThinkingFlag,
                appendNoThinkDirective = false
            )

            var outcome = executeHttpPost(req)
            if (outcome is HttpPostOutcome.Failure && outcome.statusCode == 400 && qwen3ThinkingFlag) {
                val fallbackReq = buildChatCompletionsRequest(
                    endpointUrl = endpointUrl,
                    config = config.copy(model = cleanModel),
                    surroundingContext = tailCtx,
                    isEnglish = isEnglish,
                    timeoutMs = effectiveTimeoutMs,
                    includeEnableThinking = false,
                    appendNoThinkDirective = true
                )
                outcome = executeHttpPost(fallbackReq)
            }

            when (val finalOutcome = outcome) {
                is HttpPostOutcome.Success -> {
                    recordEndpointSuccess(endpointUrl)
                    val suggestions = parseSuggestionsFromCompletion(
                        rawJson = finalOutcome.body,
                        trailingContext = tailCtx,
                        isEnglish = isEnglish,
                        limit = limit
                    )
                    val candidates = toRichCandidates(suggestions)
                    putCached(cacheKey, candidates)
                    candidates.take(limit)
                }
                is HttpPostOutcome.Failure -> {
                    recordEndpointFailure(endpointUrl)
                    emptyList()
                }
            }
        }
    }

    suspend fun testConnection(
        context: Context,
        config: LlmSuggestConfig,
        resolve: (Int, Array<Any>) -> String = { id, args -> context.getString(id, *args) }
    ): Pair<Boolean, String> {
        val endpointUrl = resolveChatCompletionsUrl(config.baseUrl)
            ?: return false to resolve(R.string.service_llm_invalid_url, emptyArray())
        val cleanModel = config.model.trim()
        if (cleanModel.isEmpty()) {
            return false to resolve(R.string.service_model_required, emptyArray())
        }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (httpPostOverride == null && !isNetworkEligible(context, wifiOnly = false, targetUrl = endpointUrl)) {
                return@withContext false to resolve(R.string.service_voice_network_error, emptyArray())
            }

            val sampleContext = "今天天气真"
            val effectiveTimeout = maxOf(config.timeoutMs, TEST_CONNECTION_MIN_TIMEOUT_MS)
            val qwen3ThinkingFlag = isQwen3Model(cleanModel)
            val req = buildChatCompletionsRequest(
                endpointUrl = endpointUrl,
                config = config.copy(model = cleanModel),
                surroundingContext = sampleContext,
                isEnglish = false,
                timeoutMs = effectiveTimeout,
                includeEnableThinking = qwen3ThinkingFlag,
                appendNoThinkDirective = false
            )
            val startMs = nowMs()
            var outcome = executeHttpPost(req)
            if (outcome is HttpPostOutcome.Failure && outcome.statusCode == 400 && qwen3ThinkingFlag) {
                val fallbackReq = buildChatCompletionsRequest(
                    endpointUrl = endpointUrl,
                    config = config.copy(model = cleanModel),
                    surroundingContext = sampleContext,
                    isEnglish = false,
                    timeoutMs = effectiveTimeout,
                    includeEnableThinking = false,
                    appendNoThinkDirective = true
                )
                outcome = executeHttpPost(fallbackReq)
            }
            when (val finalOutcome = outcome) {
                is HttpPostOutcome.Success -> {
                    val latencyMs = (nowMs() - startMs).coerceAtLeast(0L)
                    recordEndpointSuccess(endpointUrl)
                    val suggestions = parseSuggestionsFromCompletion(
                        rawJson = finalOutcome.body,
                        trailingContext = sampleContext,
                        isEnglish = false,
                        limit = 5
                    )
                    if (suggestions.isNotEmpty()) {
                        true to resolve(R.string.service_llm_test_success, arrayOf(latencyMs, suggestions.take(4).joinToString()))
                    } else {
                        false to resolve(R.string.service_llm_test_no_suggestions, arrayOf(latencyMs))
                    }
                }
                is HttpPostOutcome.Failure -> {
                    val statusCode = finalOutcome.statusCode
                    val detail = when (statusCode) {
                        401 -> resolve(R.string.service_http_invalid_key, arrayOf(statusCode))
                        403 -> resolve(R.string.service_http_forbidden, arrayOf(statusCode))
                        404 -> resolve(R.string.service_http_not_found, arrayOf(statusCode))
                        429 -> resolve(R.string.service_http_rate_limited, arrayOf(statusCode))
                        in 500..599 -> resolve(R.string.service_http_server_error, arrayOf(statusCode))
                        else -> finalOutcome.errorMessage.ifBlank { resolve(R.string.service_request_timeout, emptyArray()) }
                    }
                    false to resolve(R.string.service_llm_connection_failed, arrayOf(detail))
                }
            }
        }
    }

    companion object {
        internal const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        internal const val DEFAULT_MODEL = "gpt-4o-mini"
        internal const val DEFAULT_TIMEOUT_MS = 3500
        internal const val PRIVATE_HOST_MIN_TIMEOUT_MS = 5000
        internal const val CACHE_MAX_ENTRIES = 128
        internal const val CACHE_TTL_MS = 600_000L // 10 minutes
        internal const val CIRCUIT_BREAKER_THRESHOLD = 3
        internal const val CIRCUIT_BREAKER_TTL_MS = 25_000L // 25s transient cooldown
        internal const val MAX_CONTEXT_CHARS = 96
        internal const val TEMPERATURE = 0.2
        internal const val MAX_TOKENS = 160
        internal const val MAX_TOKENS_REASONING = 256

        private const val MIN_TIMEOUT_MS = 500
        private const val MAX_TIMEOUT_MS = 15_000
        private const val CONNECT_TIMEOUT_CAP_MS = 3000
        private const val TEST_CONNECTION_MIN_TIMEOUT_MS = 6000
        private const val MAX_RESPONSE_BYTES = 64 * 1024

        private const val SYSTEM_PROMPT =
            "You are an IME next-token prediction engine. Given the user's preceding text and language hint (zh or en), " +
                "return ONLY a JSON array of 4 to 6 concise, natural continuations: next words, short phrases, or matching punctuation marks " +
                "(\"？\", \"！\", \"，\", \"。\", \"～\", \"……\", \"?\", \"!\"). " +
                "When the preceding text is a question, exclamation, greeting, or complete clause without ending punctuation, " +
                "include the best punctuation mark (e.g. \"？\" or \"！\") or particle+punctuation (e.g. \"吗？\", \"呢？\", \"呀！\") in the top items. " +
                "Output no explanation, no markdown, and do not repeat the end of the context."

        internal val ALLOWED_STANDALONE_PUNCT = setOf(
            "？", "?", "？？", "？！", "?!", "！", "!", "！！",
            "，", ",", "。", ".", "～", "~", "……", "...", "…",
            "：", ":", "；", ";", "、", "——"
        )

        private val THINK_BLOCK_REGEX = Regex("(?is)<think>.*?(?:</think>|$)")
        private val CODE_FENCE_OPEN_REGEX = Regex("(?i)^```[a-z0-9_-]*\\s*")
        private val CODE_FENCE_CLOSE_REGEX = Regex("\\s*```$")
        private val LINE_SPLIT_REGEX = Regex("\\r?\\n")
        private val INLINE_ITEM_SPLIT_REGEX = Regex("[，,、;；]+")
        private val LEADING_BULLET_REGEX = Regex("^\\s*(?:\\d+[.)、:：]\\s*|[-*•·]+\\s*|[①②③④⑤⑥⑦⑧⑨⑩]\\s*)")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val URL_MARKERS = listOf(
            "http://", "https://", "www.", ".com", ".cn", ".net", ".org", ".io"
        )
        private val SURROUNDING_QUOTES = setOf('"', '\'', '`', '“', '”', '‘', '’', '「', '」', '『', '』')

        fun normalizeChatCompletionsUrl(baseUrl: String): String? =
            resolveChatCompletionsUrl(baseUrl)

        fun resolveChatCompletionsUrl(baseUrl: String): String? {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { it.isWhitespace() }) return null

            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return null
            val protocol = parsed.protocol?.lowercase(Locale.ROOT) ?: return null
            val host = parsed.host?.lowercase(Locale.ROOT) ?: return null
            if (host.isEmpty()) return null
            if (parsed.userInfo != null) return null

            val schemeAllowed = when (protocol) {
                "https" -> true
                "http" -> isPrivateOrLoopbackHost(host)
                else -> false
            }
            if (!schemeAllowed) return null

            val authority = parsed.authority ?: return null
            val cleanPath = parsed.path.orEmpty().replace(Regex("/+"), "/").trimEnd('/')
            val lowerPath = cleanPath.lowercase(Locale.ROOT)
            val resolvedPath = when {
                lowerPath.isEmpty() -> "/v1/chat/completions"
                lowerPath.endsWith("/chat/completions") -> cleanPath
                lowerPath.endsWith("/v1") -> "$cleanPath/chat/completions"
                else -> "$cleanPath/chat/completions"
            }
            val querySuffix = parsed.query?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            return "$protocol://$authority$resolvedPath$querySuffix"
        }

        internal fun isLoopbackHost(host: String): Boolean {
            val clean = host.trim()
                .lowercase(Locale.ROOT)
                .removePrefix("[")
                .removeSuffix("]")
                .substringBefore('%')
            if (clean == "localhost" || clean == "::1" || clean == "0:0:0:0:0:0:0:1") return true
            val octets = parseIpv4Octets(clean) ?: return false
            return octets[0] == 127
        }

        internal fun isPrivateLanHost(host: String): Boolean {
            return !isLoopbackHost(host) && CustomAsrVoiceEngine.isPrivateOrLocalHost(host)
        }

        internal fun isPrivateOrLoopbackHost(host: String): Boolean =
            CustomAsrVoiceEngine.isPrivateOrLocalHost(host)

        private fun parseIpv4Octets(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                octets[i] = v
            }
            return octets
        }

        private fun extractNormalizedHost(urlStr: String): String {
            return runCatching { URL(urlStr).host.lowercase(Locale.ROOT) }.getOrDefault("")
        }

        private fun endpointCircuitKey(urlOrKey: String): String {
            val trimmed = urlOrKey.trim()
            if (trimmed.isEmpty()) return ""
            return runCatching {
                val u = URL(trimmed)
                val h = u.host.lowercase(Locale.ROOT)
                if (h.isEmpty()) trimmed.lowercase(Locale.ROOT)
                else if (u.port > 0) "$h:${u.port}"
                else h
            }.getOrElse { trimmed.lowercase(Locale.ROOT) }
        }

        internal fun safeContextTail(text: String, maxCodePoints: Int = MAX_CONTEXT_CHARS): String {
            if (text.isEmpty() || maxCodePoints <= 0) return ""
            val sanitized = stripBrokenSurrogates(text)
            val cpCount = sanitized.codePointCount(0, sanitized.length)
            if (cpCount <= maxCodePoints) return sanitized
            val startOffset = sanitized.offsetByCodePoints(sanitized.length, -maxCodePoints)
            return sanitized.substring(startOffset)
        }

        private fun stripBrokenSurrogates(s: String): String {
            if (!AndroidPhaseZeroLexicon.hasBrokenSurrogate(s)) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch.isHighSurrogate()) {
                    if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                        sb.append(ch)
                        sb.append(s[i + 1])
                        i += 2
                    } else {
                        i++
                    }
                } else if (ch.isLowSurrogate()) {
                    i++
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }

        internal fun isQwen3Model(model: String): Boolean =
            model.trim().lowercase(Locale.ROOT).contains("qwen3")

        internal fun resolveMaxTokensForModel(model: String): Int {
            val lower = model.trim().lowercase(Locale.ROOT)
            return if (
                lower.contains("r1") ||
                lower.contains("reasoner") ||
                lower.contains("qwq") ||
                lower.contains("think")
            ) {
                MAX_TOKENS_REASONING
            } else {
                MAX_TOKENS
            }
        }

        internal fun buildRequestPayload(
            model: String,
            surroundingContext: String,
            isEnglish: Boolean,
            includeEnableThinking: Boolean = isQwen3Model(model),
            appendNoThinkDirective: Boolean = false
        ): String {
            val cleanModel = model.trim()
            val tailCtx = safeContextTail(surroundingContext, MAX_CONTEXT_CHARS)
            val langHint = if (isEnglish) "en" else "zh"
            val userContent = "lang=$langHint\ncontext=$tailCtx"
            val sysPrompt = if (appendNoThinkDirective) "$SYSTEM_PROMPT /no_think" else SYSTEM_PROMPT
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", sysPrompt))
                .put(JSONObject().put("role", "user").put("content", userContent))
            return JSONObject()
                .put("model", cleanModel)
                .put("temperature", TEMPERATURE)
                .put("max_tokens", resolveMaxTokensForModel(cleanModel))
                .apply {
                    if (includeEnableThinking) {
                        put("enable_thinking", false)
                    }
                }
                .put("messages", messages)
                .toString()
        }

        internal fun buildChatCompletionsRequest(
            endpointUrl: String,
            config: LlmSuggestConfig,
            surroundingContext: String,
            isEnglish: Boolean,
            timeoutMs: Int,
            includeEnableThinking: Boolean = isQwen3Model(config.model),
            appendNoThinkDirective: Boolean = false
        ): HttpPostRequest {
            val headers = LinkedHashMap<String, String>(4)
            headers["Content-Type"] = "application/json; charset=UTF-8"
            headers["Accept"] = "application/json"
            headers["User-Agent"] = "NexIME-Android/1.0"
            val cleanKey = config.apiKey.trim()
            if (cleanKey.isNotEmpty()) {
                headers["Authorization"] = "Bearer $cleanKey"
            }
            val body = buildRequestPayload(
                model = config.model,
                surroundingContext = surroundingContext,
                isEnglish = isEnglish,
                includeEnableThinking = includeEnableThinking,
                appendNoThinkDirective = appendNoThinkDirective
            )
            return HttpPostRequest(
                url = endpointUrl,
                headers = headers,
                body = body,
                timeoutMs = timeoutMs
            )
        }

        internal fun extractCleanCompletionText(rawJson: String): String {
            val content = extractMessageContent(rawJson)
            if (content.isBlank()) return ""
            return stripThinkAndCodeFences(content)
        }

        private fun buildCacheKey(
            endpointUrl: String,
            model: String,
            langTag: String,
            tailCtx: String,
            isEnglish: Boolean
        ): String {
            val normalizedCtx = if (isEnglish) tailCtx.lowercase(Locale.ROOT) else tailCtx
            return "$endpointUrl|$model|$langTag|$normalizedCtx"
        }

        private fun toRichCandidates(suggestions: List<String>): List<RichCandidate> {
            return suggestions.mapIndexed { idx, text ->
                RichCandidate(
                    id = "llm_next_${idx}_$text",
                    text = text,
                    score = 160.0 - idx * 3.0,
                    source = "llm_next",
                    caption = CandidateCaption(R.string.keyboard_ai_badge),
                    consumedSyllables = 0
                )
            }
        }

        private fun extractApiErrorMessage(rawErrorBody: String): String {
            if (rawErrorBody.isBlank()) return ""
            return runCatching {
                val obj = JSONObject(rawErrorBody)
                val errObj = obj.optJSONObject("error")
                val errMsg = if (errObj != null && !errObj.isNull("message")) errObj.optString("message", "") else ""
                val topMsg = if (!obj.isNull("message")) obj.optString("message", "") else ""
                errMsg.ifBlank { topMsg }.trim().take(120)
            }.getOrDefault("")
        }

        fun parseSuggestionsFromCompletion(
            rawJson: String,
            trailingContext: String,
            isEnglish: Boolean,
            limit: Int = 6
        ): List<String> {
            if (rawJson.isBlank() || limit <= 0) return emptyList()
            val messageContent = extractMessageContent(rawJson)
            if (messageContent.isBlank()) return emptyList()

            val stripped = stripThinkAndCodeFences(messageContent)
            if (stripped.isBlank()) return emptyList()

            val rawItems = tryParseJsonArrayItems(stripped)
                ?.takeIf { it.isNotEmpty() }
                ?: parseFallbackListItems(stripped)

            if (rawItems.isEmpty()) return emptyList()

            val cleanTrailing = trailingContext.trim()
            val seen = HashSet<String>(limit * 2)
            val result = ArrayList<String>(limit)

            for (raw in rawItems) {
                val item = sanitizeSuggestionItem(raw)
                if (item.isEmpty()) continue
                if (hasControlOrBrokenChars(item) || looksLikeUrl(item)) continue

                val hasCjk = containsCjk(item)
                if (hasCjk) {
                    if (countCjkCodePoints(item) > 16 || item.codePointCount(0, item.length) > 16) continue
                } else {
                    if (item.length > 32) continue
                }

                if (isEchoOfTrailingContext(item, cleanTrailing, isEnglish)) continue

                val dedupeKey = if (isEnglish || !hasCjk) item.lowercase(Locale.ROOT) else item
                if (!seen.add(dedupeKey)) continue

                result.add(item)
                if (result.size >= limit) break
            }
            return result
        }

        private fun extractMessageContent(rawJson: String): String {
            return runCatching {
                val root = JSONObject(rawJson)
                val choices = root.optJSONArray("choices") ?: return@runCatching ""
                val first = choices.optJSONObject(0) ?: return@runCatching ""
                val message = first.optJSONObject("message")
                val content = if (message != null && !message.isNull("content")) {
                    message.optString("content", "")
                } else {
                    ""
                }
                if (content.isNotBlank()) {
                    content
                } else if (!first.isNull("text")) {
                    first.optString("text", "")
                } else {
                    ""
                }
            }.getOrDefault("")
        }

        private fun stripThinkAndCodeFences(raw: String): String {
            var s = THINK_BLOCK_REGEX.replace(raw, "").trim()
            if (s.startsWith("```")) {
                s = CODE_FENCE_OPEN_REGEX.replace(s, "")
                s = CODE_FENCE_CLOSE_REGEX.replace(s, "").trim()
            } else {
                val fenceStart = s.indexOf("```")
                if (fenceStart >= 0) {
                    val afterOpen = s.indexOf('\n', fenceStart + 3)
                    val fenceEnd = s.indexOf("```", if (afterOpen >= 0) afterOpen + 1 else fenceStart + 3)
                    if (afterOpen >= 0 && fenceEnd > afterOpen) {
                        s = s.substring(afterOpen + 1, fenceEnd).trim()
                    }
                }
            }
            return s.trim()
        }

        private fun tryParseJsonArrayItems(cleaned: String): List<String>? {
            fun extractFromArray(arr: JSONArray): List<String> {
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.opt(i)
                    when (v) {
                        is String -> if (v.isNotBlank()) list.add(v)
                        is JSONObject -> {
                            val text = v.optString("text").ifBlank { v.optString("word") }
                            if (text.isNotBlank()) list.add(text)
                        }
                    }
                }
                return list
            }

            // Direct JSON array
            if (cleaned.startsWith("[")) {
                runCatching { JSONArray(cleaned) }.getOrNull()?.let { return extractFromArray(it) }
            }
            // JSON object wrapper e.g. {"suggestions": [...]}
            if (cleaned.startsWith("{")) {
                runCatching { JSONObject(cleaned) }.getOrNull()?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val arr = obj.optJSONArray(keys.next())
                        if (arr != null) return extractFromArray(arr)
                    }
                }
            }
            // Embedded JSON array surrounded by prose
            val firstBracket = cleaned.indexOf('[')
            val lastBracket = cleaned.lastIndexOf(']')
            if (firstBracket >= 0 && lastBracket > firstBracket) {
                val slice = cleaned.substring(firstBracket, lastBracket + 1)
                runCatching { JSONArray(slice) }.getOrNull()?.let { return extractFromArray(it) }
            }
            return null
        }

        private fun parseFallbackListItems(cleaned: String): List<String> {
            val lines = cleaned.split(LINE_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (lines.isEmpty()) return emptyList()

            val rawTokens = if (lines.size == 1) {
                val single = lines[0]
                if (INLINE_ITEM_SPLIT_REGEX.containsMatchIn(single)) {
                    single.split(INLINE_ITEM_SPLIT_REGEX)
                } else {
                    lines
                }
            } else {
                lines
            }

            val items = ArrayList<String>(rawTokens.size)
            for (token in rawTokens) {
                val withoutBullet = LEADING_BULLET_REGEX.replace(token, "").trim()
                if (withoutBullet.isNotEmpty()) {
                    items.add(withoutBullet)
                }
            }
            return items
        }

        private fun sanitizeSuggestionItem(raw: String): String {
            var s = WHITESPACE_REGEX.replace(raw.trim(), " ")
            while (s.length >= 2 && s.first() in SURROUNDING_QUOTES && s.last() in SURROUNDING_QUOTES) {
                s = s.substring(1, s.length - 1).trim()
            }
            if (s in ALLOWED_STANDALONE_PUNCT) {
                return s
            }
            s = s.trimEnd(',', '，', ';', '；')
            return s.trim()
        }

        private fun isEchoOfTrailingContext(
            item: String,
            cleanTrailing: String,
            isEnglish: Boolean
        ): Boolean {
            if (cleanTrailing.isEmpty()) return false
            if (item.equals(cleanTrailing, ignoreCase = isEnglish)) return true
            if (item in ALLOWED_STANDALONE_PUNCT) {
                return cleanTrailing.endsWith(item)
            }
            if (isEnglish && !containsCjk(item)) {
                val lowerTrail = cleanTrailing.lowercase(Locale.ROOT)
                val lowerItem = item.lowercase(Locale.ROOT)
                if (lowerTrail.endsWith(lowerItem)) {
                    val boundaryIdx = lowerTrail.length - lowerItem.length - 1
                    if (boundaryIdx < 0 || !lowerTrail[boundaryIdx].isLetterOrDigit()) {
                        return true
                    }
                }
                return false
            }
            if (cleanTrailing.endsWith(item, ignoreCase = true)) {
                if (item.codePointCount(0, item.length) >= 2 ||
                    cleanTrailing.codePointCount(0, cleanTrailing.length) <= 1
                ) {
                    return true
                }
            }
            return false
        }

        private fun isCjkCodePoint(cp: Int): Boolean {
            return (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2EBEF) ||
                (cp in 0x30000..0x323AF)
        }

        private fun containsCjk(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (isCjkCodePoint(cp)) return true
                i += Character.charCount(cp)
            }
            return false
        }

        private fun countCjkCodePoints(s: String): Int {
            var count = 0
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (isCjkCodePoint(cp)) count++
                i += Character.charCount(cp)
            }
            return count
        }

        private fun hasControlOrBrokenChars(s: String): Boolean {
            if (AndroidPhaseZeroLexicon.hasBrokenSurrogate(s)) return true
            for (ch in s) {
                if (ch.code < 0x20 || ch.code == 0x7F) return true
            }
            return false
        }

        private fun looksLikeUrl(s: String): Boolean {
            val lower = s.lowercase(Locale.ROOT)
            return URL_MARKERS.any { lower.contains(it) }
        }
    }
}
