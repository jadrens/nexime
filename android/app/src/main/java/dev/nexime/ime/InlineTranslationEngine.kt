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
import java.net.URLEncoder
import java.util.Locale

enum class TranslateDirection(
    val id: String,
    @androidx.annotation.StringRes val labelRes: Int,
    val srcLang: String,
    val dstLang: String
) {
    ZH_TO_EN("zh_en", R.string.settings_chinese_english, "zh-CN", "en"),
    EN_TO_ZH("en_zh", R.string.settings_english_chinese, "en", "zh-CN"),
    ZH_TO_JA("zh_ja", R.string.settings_chinese_japanese, "zh-CN", "ja"),
    ZH_TO_KO("zh_ko", R.string.settings_chinese_korean, "zh-CN", "ko"),
    AUTO_ZH_EN("auto", R.string.settings_chinese_english_auto, "auto", "auto");

    companion object {
        fun fromId(raw: String?): TranslateDirection =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: AUTO_ZH_EN
    }
}

data class TranslateResult(
    val translated: String,
    val fromOfflineFallback: Boolean,
    @androidx.annotation.StringRes val errorRes: Int? = null,
    val provider: String = ""
)

/**
 * Zero-dependency inline translator running strictly on [Dispatchers.IO] with cancellable
 * [HttpURLConnection], optional OpenAI-compatible LLM primary translator + MyMemory / Google
 * failover, `128`-entry `15-minute` LRU cache, fast-recovery `20s` per-host circuit breaker,
 * and an offline everyday bilingual fallback phrasebook.
 */
class InlineTranslationEngine(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    internal val httpGetOverride: ((String) -> HttpFetchOutcome)? = null,
    internal val httpPostOverride: ((LlmNextWordEngine.HttpPostRequest) -> LlmNextWordEngine.HttpPostOutcome)? = null
) {
    sealed class HttpFetchOutcome {
        data class Success(val body: String) : HttpFetchOutcome()
        data object Failure : HttpFetchOutcome()
    }

    private data class CacheEntry(
        val translated: String,
        val provider: String,
        val expiresAtMs: Long
    )

    private data class HostHealth(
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
    private val hostHealthMap = HashMap<String, HostHealth>(6)

    fun clearCache() {
        synchronized(cacheLock) {
            lruCache.clear()
        }
    }

    fun resetCircuitBreaker() {
        synchronized(circuitLock) {
            hostHealthMap.clear()
        }
    }

    internal fun isHostCircuitOpen(host: String): Boolean {
        val normalized = host.lowercase(Locale.ROOT)
        val now = nowMs()
        synchronized(circuitLock) {
            val health = hostHealthMap[normalized] ?: return false
            if (health.openUntilMs > now) return true
            if (health.openUntilMs != 0L) {
                health.openUntilMs = 0L
                health.consecutiveFailures = 0
            }
            return false
        }
    }

    internal fun recordHostSuccess(host: String) {
        val normalized = host.lowercase(Locale.ROOT)
        synchronized(circuitLock) {
            val health = hostHealthMap[normalized] ?: return
            health.consecutiveFailures = 0
            health.openUntilMs = 0L
        }
    }

    internal fun recordHostFailure(host: String) {
        val normalized = host.lowercase(Locale.ROOT)
        val now = nowMs()
        synchronized(circuitLock) {
            val health = hostHealthMap.getOrPut(normalized) { HostHealth() }
            health.consecutiveFailures += 1
            if (health.consecutiveFailures >= CIRCUIT_BREAKER_THRESHOLD) {
                health.openUntilMs = now + CIRCUIT_BREAKER_TTL_MS
            }
        }
    }

    private fun getCachedEntry(key: String): CacheEntry? {
        val now = nowMs()
        synchronized(cacheLock) {
            val entry = lruCache[key] ?: return null
            if (entry.expiresAtMs > now) {
                return entry
            }
            lruCache.remove(key)
            return null
        }
    }

    private fun putCached(key: String, translated: String, provider: String) {
        val expiresAt = nowMs() + CACHE_TTL_MS
        synchronized(cacheLock) {
            lruCache[key] = CacheEntry(
                translated = translated,
                provider = provider,
                expiresAtMs = expiresAt
            )
        }
    }

    fun isNetworkEligible(context: Context, wifiOnly: Boolean, targetUrl: String = ""): Boolean {
        val host = runCatching {
            if (targetUrl.isNotBlank()) URL(targetUrl).host.lowercase(Locale.ROOT) else ""
        }.getOrDefault("")
        if (host.isNotEmpty() && LlmNextWordEngine.isLoopbackHost(host)) {
            return true
        }
        val isPrivateTarget = host.isNotEmpty() && LlmNextWordEngine.isPrivateOrLoopbackHost(host)

        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false

            val hasWifiOrEth =
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val hasUnderlyingWifi = hasWifiOrEth || (hasVpn && hasNonVpnWifiOrEthernet(cm))

            if (isPrivateTarget) {
                return if (wifiOnly) hasUnderlyingWifi || hasVpn else (hasWifiOrEth || hasVpn || hasCellular)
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
                hasUnderlyingWifi
            } else {
                hasCellular ||
                    hasVpn ||
                    hasWifiOrEth ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }.getOrDefault(false)
    }

    private fun hasNonVpnWifiOrEthernet(cm: ConnectivityManager): Boolean {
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

    private suspend fun fetchUrlBody(urlStr: String): HttpFetchOutcome {
        currentCoroutineContext().ensureActive()
        val host = runCatching { URL(urlStr).host.lowercase(Locale.ROOT) }.getOrDefault("")
        if (host.isEmpty() || isHostCircuitOpen(host)) {
            return HttpFetchOutcome.Failure
        }

        val override = httpGetOverride
        val outcome = if (override != null) {
            try {
                override(urlStr)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                currentCoroutineContext().ensureActive()
                HttpFetchOutcome.Failure
            }
        } else {
            executeHttpGet(urlStr)
        }

        currentCoroutineContext().ensureActive()
        when (outcome) {
            is HttpFetchOutcome.Success -> recordHostSuccess(host)
            HttpFetchOutcome.Failure -> recordHostFailure(host)
        }
        return outcome
    }

    private suspend fun executeHttpGet(urlStr: String): HttpFetchOutcome {
        currentCoroutineContext().ensureActive()
        var conn: HttpURLConnection? = null
        var cancelHandle: DisposableHandle? = null
        return try {
            val url = URL(urlStr)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                return HttpFetchOutcome.Failure
            }
            val connection = (url.openConnection() as? HttpURLConnection) ?: return HttpFetchOutcome.Failure
            conn = connection
            cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                runCatching { connection.disconnect() }
            }
            currentCoroutineContext().ensureActive()

            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
            )
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            connection.setRequestProperty("Accept-Charset", "UTF-8")

            val code = connection.responseCode
            currentCoroutineContext().ensureActive()
            if (code !in 200..299) {
                return HttpFetchOutcome.Failure
            }

            val baos = ByteArrayOutputStream(2048)
            val buf = ByteArray(4096)
            var total = 0
            connection.inputStream.use { input ->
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
            currentCoroutineContext().ensureActive()
            HttpFetchOutcome.Success(baos.toString(Charsets.UTF_8.name()))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            HttpFetchOutcome.Failure
        } finally {
            runCatching { cancelHandle?.dispose() }
            runCatching { conn?.disconnect() }
        }
    }

    private suspend fun executeLlmPost(request: LlmNextWordEngine.HttpPostRequest): LlmNextWordEngine.HttpPostOutcome {
        currentCoroutineContext().ensureActive()
        val override = httpPostOverride
        if (override != null) {
            return try {
                override(request)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                LlmNextWordEngine.HttpPostOutcome.Failure(0, t.message ?: t.javaClass.simpleName)
            }
        }

        var conn: HttpURLConnection? = null
        var cancelHandle: DisposableHandle? = null
        return try {
            val url = URL(request.url)
            val protocol = url.protocol.lowercase(Locale.ROOT)
            val host = url.host.lowercase(Locale.ROOT)
            if (protocol != "https" && !(protocol == "http" && LlmNextWordEngine.isPrivateOrLoopbackHost(host))) {
                return LlmNextWordEngine.HttpPostOutcome.Failure(0, "Blocked insecure endpoint")
            }
            val connection = (url.openConnection() as? HttpURLConnection)
                ?: return LlmNextWordEngine.HttpPostOutcome.Failure(0, "Unsupported URL connection")
            conn = connection
            cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                runCatching { connection.disconnect() }
            }
            currentCoroutineContext().ensureActive()

            val readTimeout = request.timeoutMs.coerceIn(1500, 12_000)
            val connectTimeout = minOf(readTimeout, 3000)

            connection.requestMethod = "POST"
            connection.connectTimeout = connectTimeout
            connection.readTimeout = readTimeout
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
                LlmNextWordEngine.HttpPostOutcome.Success(code, bodyText)
            } else {
                LlmNextWordEngine.HttpPostOutcome.Failure(code, "HTTP $code")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            LlmNextWordEngine.HttpPostOutcome.Failure(0, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { cancelHandle?.dispose() }
            runCatching { conn?.disconnect() }
        }
    }

    private suspend fun translateViaLlm(
        context: Context?,
        text: String,
        sl: String,
        tl: String,
        wifiOnly: Boolean,
        llmConfig: LlmSuggestConfig
    ): String? {
        val endpointUrl = LlmNextWordEngine.resolveChatCompletionsUrl(llmConfig.baseUrl) ?: return null
        val cleanModel = llmConfig.model.trim()
        if (cleanModel.isEmpty()) return null

        val host = runCatching { URL(endpointUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
        val circuitKey = "llm:$host"
        if (host.isNotEmpty() && isHostCircuitOpen(circuitKey)) return null

        if (
            httpPostOverride == null &&
            context != null &&
            !isNetworkEligible(context, wifiOnly, targetUrl = endpointUrl)
        ) {
            return null
        }

        val timeoutMs = if (host.isNotEmpty() && LlmNextWordEngine.isPrivateOrLoopbackHost(host)) {
            maxOf(llmConfig.timeoutMs, LlmNextWordEngine.PRIVATE_HOST_MIN_TIMEOUT_MS)
        } else {
            maxOf(llmConfig.timeoutMs, LlmNextWordEngine.DEFAULT_TIMEOUT_MS)
        }

        val headers = LinkedHashMap<String, String>(4).apply {
            put("Content-Type", "application/json; charset=UTF-8")
            put("Accept", "application/json")
            put("User-Agent", "NexIME-Android/1.0")
            val key = llmConfig.apiKey.trim()
            if (key.isNotEmpty()) {
                put("Authorization", "Bearer $key")
            }
        }

        val isQwen3 = LlmNextWordEngine.isQwen3Model(cleanModel)
        val reqBody = buildLlmTranslatePayload(
            model = cleanModel,
            text = text,
            sl = sl,
            tl = tl,
            includeEnableThinking = isQwen3,
            appendNoThinkDirective = false
        )
        var outcome = executeLlmPost(
            LlmNextWordEngine.HttpPostRequest(
                url = endpointUrl,
                headers = headers,
                body = reqBody,
                timeoutMs = timeoutMs
            )
        )
        if (outcome is LlmNextWordEngine.HttpPostOutcome.Failure && outcome.statusCode == 400 && isQwen3) {
            val fallbackBody = buildLlmTranslatePayload(
                model = cleanModel,
                text = text,
                sl = sl,
                tl = tl,
                includeEnableThinking = false,
                appendNoThinkDirective = true
            )
            outcome = executeLlmPost(
                LlmNextWordEngine.HttpPostRequest(
                    url = endpointUrl,
                    headers = headers,
                    body = fallbackBody,
                    timeoutMs = timeoutMs
                )
            )
        }

        return when (val finalOutcome = outcome) {
            is LlmNextWordEngine.HttpPostOutcome.Success -> {
                if (host.isNotEmpty()) recordHostSuccess(circuitKey)
                parseLlmTranslateResponse(finalOutcome.body, originalInput = text)
            }
            is LlmNextWordEngine.HttpPostOutcome.Failure -> {
                if (host.isNotEmpty()) recordHostFailure(circuitKey)
                null
            }
        }
    }

    private suspend fun translateViaGoogle(text: String, sl: String, tl: String): String? {
        val url = buildGoogleTranslateUrl(text, sl, tl)
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> parseGoogleTranslateResponse(out.body)
            HttpFetchOutcome.Failure -> null
        }
    }

    private suspend fun translateViaMyMemory(text: String, sl: String, tl: String): String? {
        val url = buildMyMemoryTranslateUrl(text, sl, tl)
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> parseMyMemoryTranslateResponse(out.body)
            HttpFetchOutcome.Failure -> null
        }
    }

    suspend fun translate(
        text: String,
        direction: TranslateDirection,
        wifiOnly: Boolean = false,
        llmConfig: LlmSuggestConfig? = null
    ): TranslateResult = translate(
        context = null,
        text = text,
        direction = direction,
        wifiOnly = wifiOnly,
        llmConfig = llmConfig
    )

    suspend fun translate(
        context: Context?,
        text: String,
        direction: TranslateDirection,
        wifiOnly: Boolean = false,
        llmConfig: LlmSuggestConfig? = null
    ): TranslateResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return TranslateResult(
                translated = "",
                fromOfflineFallback = false,
                errorRes = R.string.service_translation_input_required
            )
        }
        val cappedText = if (trimmed.length > MAX_INPUT_CHARS) trimmed.take(MAX_INPUT_CHARS) else trimmed
        val (sl, tl) = resolveLanguagePair(cappedText, direction)
        val useLlm = llmConfig != null && llmConfig.isConfigured
        val webCacheKey = "$sl|$tl|$cappedText"
        val llmCacheKey = if (useLlm) "llm:${llmConfig!!.model.trim()}|$webCacheKey" else webCacheKey

        getCachedEntry(llmCacheKey)?.let { cached ->
            return TranslateResult(
                translated = cached.translated,
                fromOfflineFallback = false,
                provider = cached.provider
            )
        }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()

            // 1. Try configured OpenAI-compatible LLM endpoint first for high-quality contextual translation
            if (useLlm && llmConfig != null) {
                val llmTranslated = translateViaLlm(
                    context = context,
                    text = cappedText,
                    sl = sl,
                    tl = tl,
                    wifiOnly = wifiOnly,
                    llmConfig = llmConfig
                )
                if (!llmTranslated.isNullOrBlank()) {
                    putCached(llmCacheKey, llmTranslated, provider = "llm")
                    putCached(webCacheKey, llmTranslated, provider = "llm")
                    return@withContext TranslateResult(
                        translated = llmTranslated,
                        fromOfflineFallback = false,
                        provider = "llm"
                    )
                }
            }

            currentCoroutineContext().ensureActive()
            getCachedEntry(webCacheKey)?.let { cached ->
                return@withContext TranslateResult(
                    translated = cached.translated,
                    fromOfflineFallback = false,
                    provider = cached.provider
                )
            }

            // 2. Fallback cleanly to MyMemory -> Google
            val networkReady =
                httpGetOverride != null ||
                    context == null ||
                    isNetworkEligible(context, wifiOnly)
            if (networkReady) {
                val myMemoryTranslated = translateViaMyMemory(cappedText, sl, tl)
                if (!myMemoryTranslated.isNullOrBlank()) {
                    putCached(webCacheKey, myMemoryTranslated, provider = "mymemory")
                    return@withContext TranslateResult(
                        translated = myMemoryTranslated,
                        fromOfflineFallback = false,
                        provider = "mymemory"
                    )
                }

                currentCoroutineContext().ensureActive()
                val googleTranslated = translateViaGoogle(cappedText, sl, tl)
                if (!googleTranslated.isNullOrBlank()) {
                    putCached(webCacheKey, googleTranslated, provider = "google")
                    return@withContext TranslateResult(
                        translated = googleTranslated,
                        fromOfflineFallback = false,
                        provider = "google"
                    )
                }
            }

            // 3. Offline everyday phrasebook fallback
            val offline = lookupOfflineFallback(cappedText, direction)
            if (!offline.isNullOrBlank()) {
                return@withContext TranslateResult(
                    translated = offline,
                    fromOfflineFallback = true,
                    provider = "offline"
                )
            }

            TranslateResult(
                translated = "",
                fromOfflineFallback = false,
                errorRes = if (!networkReady) {
                    R.string.service_translation_offline_no_match
                } else {
                    R.string.service_translation_unavailable
                }
            )
        }
    }

    companion object {
        internal const val CACHE_MAX_ENTRIES = 128
        internal const val CACHE_TTL_MS = 15 * 60_000L // 15 minutes
        internal const val CIRCUIT_BREAKER_THRESHOLD = 2
        internal const val CIRCUIT_BREAKER_TTL_MS = 20_000L // 20s fast recovery
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val READ_TIMEOUT_MS = 2500
        private const val LLM_TRANSLATE_TEMPERATURE = 0.1
        private const val LLM_TRANSLATE_MAX_TOKENS = 200
        private const val MAX_RESPONSE_BYTES = 32 * 1024
        private const val MAX_INPUT_CHARS = 500

        private val TRAILING_PUNCT_REGEX = Regex("[\\s.。,，!！?？;；:：~～]+$")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val WRAPPING_QUOTE_CHARS = setOf('"', '\'', '“', '”', '「', '」')

        internal fun languagePromptLabel(langCode: String): String {
            val lower = langCode.trim().lowercase(Locale.ROOT)
            return when {
                lower.startsWith("zh") -> "Chinese (zh)"
                lower.startsWith("en") -> "English (en)"
                lower.startsWith("ja") -> "Japanese (ja)"
                lower.startsWith("ko") -> "Korean (ko)"
                else -> langCode
            }
        }

        internal fun buildLlmTranslatePayload(
            model: String,
            text: String,
            sl: String,
            tl: String,
            includeEnableThinking: Boolean = LlmNextWordEngine.isQwen3Model(model),
            appendNoThinkDirective: Boolean = false
        ): String {
            val srcName = languagePromptLabel(sl)
            val tgtName = languagePromptLabel(tl)
            val basePrompt =
                "You are a professional translator. Translate the user's text from $srcName to $tgtName naturally and accurately. Output ONLY the translated text without quotes or explanations."
            val sysPrompt = if (appendNoThinkDirective) "$basePrompt /no_think" else basePrompt
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", sysPrompt))
                .put(JSONObject().put("role", "user").put("content", text))
            return JSONObject()
                .put("model", model.trim())
                .put("temperature", LLM_TRANSLATE_TEMPERATURE)
                .put("max_tokens", LLM_TRANSLATE_MAX_TOKENS)
                .apply {
                    if (includeEnableThinking) {
                        put("enable_thinking", false)
                    }
                }
                .put("messages", messages)
                .toString()
        }

        internal fun parseLlmTranslateResponse(rawJson: String, originalInput: String = ""): String? {
            if (rawJson.isBlank()) return null
            var cleaned = LlmNextWordEngine.extractCleanCompletionText(rawJson).trim()
            if (cleaned.isEmpty()) return null
            val inputTrimmed = originalInput.trim()
            val inputWasQuoted =
                inputTrimmed.length >= 2 &&
                    inputTrimmed.first() in WRAPPING_QUOTE_CHARS &&
                    inputTrimmed.last() in WRAPPING_QUOTE_CHARS
            if (
                !inputWasQuoted &&
                cleaned.length >= 2 &&
                cleaned.first() in WRAPPING_QUOTE_CHARS &&
                cleaned.last() in WRAPPING_QUOTE_CHARS
            ) {
                cleaned = cleaned.substring(1, cleaned.length - 1).trim()
            }
            return cleaned.takeIf { it.isNotEmpty() }
        }

        private fun urlEncode(raw: String): String =
            URLEncoder.encode(raw, Charsets.UTF_8.name())

        fun buildGoogleTranslateUrl(text: String, sl: String, tl: String): String {
            val encoded = urlEncode(text)
            return "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encoded"
        }

        fun buildMyMemoryTranslateUrl(text: String, sl: String, tl: String): String {
            val encoded = urlEncode(text)
            val langPair = urlEncode("$sl|$tl")
            return "https://api.mymemory.translated.net/get?q=$encoded&langpair=$langPair"
        }

        private fun isCjkCodePoint(cp: Int): Boolean {
            return (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2EBEF) ||
                (cp in 0x30000..0x323AF)
        }

        private fun containsCjk(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (isCjkCodePoint(cp)) return true
                i += Character.charCount(cp)
            }
            return false
        }

        fun resolveLanguagePair(text: String, direction: TranslateDirection): Pair<String, String> {
            return if (direction == TranslateDirection.AUTO_ZH_EN) {
                if (containsCjk(text)) "zh-CN" to "en" else "en" to "zh-CN"
            } else {
                direction.srcLang to direction.dstLang
            }
        }

        fun parseGoogleTranslateResponse(jsonBody: String): String? {
            if (jsonBody.isBlank()) return null
            return runCatching {
                val root = JSONArray(jsonBody)
                val sentences = root.optJSONArray(0) ?: return@runCatching null
                val sb = StringBuilder(64)
                for (i in 0 until sentences.length()) {
                    val seg = sentences.optJSONArray(i) ?: continue
                    val part = seg.optString(0, "")
                    if (part.isNotEmpty() && part != "null") {
                        sb.append(part)
                    }
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        fun parseMyMemoryTranslateResponse(jsonBody: String): String? {
            if (jsonBody.isBlank()) return null
            return runCatching {
                val root = JSONObject(jsonBody)
                val statusVal = root.opt("responseStatus")
                val statusCode = when (statusVal) {
                    is Number -> statusVal.toInt()
                    is String -> statusVal.toIntOrNull() ?: 200
                    else -> 200
                }
                if (statusCode != 200) return@runCatching null
                val data = root.optJSONObject("responseData") ?: return@runCatching null
                val translated = data.optString("translatedText", "").trim()
                if (translated.isEmpty() || translated.equals("null", ignoreCase = true)) {
                    return@runCatching null
                }
                val upper = translated.uppercase(Locale.ROOT)
                if (upper.startsWith("MYMEMORY WARNING:") ||
                    upper.contains("PLEASE SELECT TWO DISTINCT LANGUAGES") ||
                    upper.contains("QUERY LENGTH LIMIT EXCEEDED")
                ) {
                    return@runCatching null
                }
                translated
            }.getOrNull()
        }

        private val OFFLINE_ZH_TO_EN: Map<String, String> = linkedMapOf(
            // Greetings & courtesy
            "你好" to "Hello",
            "您好" to "Hello",
            "嗨" to "Hi",
            "早上好" to "Good morning",
            "早安" to "Good morning",
            "上午好" to "Good morning",
            "中午好" to "Good afternoon",
            "下午好" to "Good afternoon",
            "晚上好" to "Good evening",
            "晚安" to "Good night",
            "再见" to "Goodbye",
            "拜拜" to "Bye-bye",
            "回头见" to "See you later",
            "明天见" to "See you tomorrow",
            "很高兴认识你" to "Nice to meet you",
            "好久不见" to "Long time no see",
            "最近怎么样" to "How have you been?",
            "你好吗" to "How are you?",
            "我很好" to "I'm doing well",
            "谢谢" to "Thank you",
            "非常感谢" to "Thank you very much",
            "多谢" to "Thanks a lot",
            "不客气" to "You're welcome",
            "不用谢" to "You're welcome",
            "对不起" to "I'm sorry",
            "抱歉" to "Sorry",
            "不好意思" to "Excuse me",
            "没关系" to "It's okay",
            "没事" to "No worries",
            "请问" to "Excuse me, may I ask",
            "麻烦你了" to "Sorry to trouble you",
            "辛苦了" to "Thank you for your hard work",
            "打扰了" to "Sorry to bother you",
            "请稍等" to "Please wait a moment",
            "稍等一下" to "Just a moment",
            "等一下" to "Wait a second",
            "马上就好" to "Almost done",
            "马上到" to "On my way",
            "我在路上" to "I'm on my way",

            // Quick replies & confirmations
            "好的" to "Okay",
            "好" to "OK",
            "行" to "Sure",
            "可以" to "Sure, that works",
            "没问题" to "No problem",
            "当然" to "Of course",
            "收到" to "Got it",
            "明白了" to "Understood",
            "知道了" to "I see",
            "同意" to "Agreed",
            "太好了" to "That's great!",
            "太棒了" to "Awesome!",
            "加油" to "Keep it up!",
            "祝你好运" to "Good luck",
            "祝贺你" to "Congratulations",
            "恭喜" to "Congratulations!",
            "生日快乐" to "Happy birthday!",
            "新年快乐" to "Happy New Year!",
            "周末愉快" to "Have a nice weekend",
            "旅途愉快" to "Have a nice trip",
            "一路顺风" to "Have a safe trip",
            "保重" to "Take care",
            "注意安全" to "Stay safe",
            "早日康复" to "Get well soon",

            // Work & office communication
            "正在开会" to "In a meeting right now",
            "稍后联系" to "I'll get back to you later",
            "稍后回复" to "I'll reply shortly",
            "已发送" to "Sent",
            "请查收" to "Please check your inbox",
            "请确认" to "Please confirm",
            "已完成" to "Completed",
            "正在处理" to "Working on it",
            "马上处理" to "I'll handle it right away",
            "需要帮忙吗" to "Do you need any help?",
            "请帮我一下" to "Could you please help me?",
            "什么时候方便" to "When works best for you?",
            "什么时候开会" to "When is the meeting?",
            "发我一下" to "Please send it to me",
            "我看一下" to "Let me take a look",
            "下班了" to "Off work now",
            "加班" to "Working overtime",
            "请假" to "Take leave",

            // Daily life, travel & delivery
            "吃了吗" to "Have you eaten yet?",
            "我饿了" to "I'm hungry",
            "很好吃" to "It's delicious",
            "多少钱" to "How much is it?",
            "在哪里" to "Where is it?",
            "放门口吧" to "Please leave it at the door",
            "放快递柜" to "Please put it in the parcel locker",
            "到了告诉我" to "Let me know when you arrive",
            "我到了" to "I've arrived",
            "今天天气不错" to "The weather is nice today",
            "下雨了" to "It's raining",
            "我爱你" to "I love you",
            "我想你" to "I miss you",
            "别担心" to "Don't worry",
            "没关系的" to "It doesn't matter",
            "真的吗" to "Really?",
            "不知道" to "I don't know",
            "无所谓" to "I don't mind",
            "随便" to "Up to you",
            "太贵了" to "It's too expensive",
            "便宜一点" to "A bit cheaper, please",
            "买单" to "Check, please",
            "洗手间在哪里" to "Where is the restroom?",
            "救命" to "Help!"
        )

        private val OFFLINE_EN_TO_ZH: Map<String, String> = LinkedHashMap<String, String>(128).apply {
            for ((zh, en) in OFFLINE_ZH_TO_EN) {
                val key = normalizeEnglishKey(en)
                if (!containsKey(key)) {
                    put(key, zh)
                }
            }
            // Common English colloquial aliases
            put("hi", "你好")
            put("hey", "嗨")
            put("thanks", "谢谢")
            put("thx", "谢谢")
            put("thank u", "谢谢")
            put("ok", "好的")
            put("okay", "好的")
            put("got it", "收到")
            put("copy that", "收到")
            put("noted", "收到")
            put("sounds good", "听起来不错")
            put("sure", "好的")
            put("sorry", "抱歉")
            put("my bad", "我的错")
            put("no problem", "没问题")
            put("np", "没问题")
            put("bye", "再见")
            put("see you", "回头见")
            put("good luck", "祝你好运")
            put("take care", "保重")
            put("wait a moment", "稍等一下")
            put("one moment", "稍等一下")
            put("on my way", "我在路上")
            put("omw", "我在路上")
            put("i love you", "我爱你")
            put("i miss you", "我想你")
            put("happy birthday", "生日快乐")
            put("happy new year", "新年快乐")
            put("have a nice weekend", "周末愉快")
            put("in a meeting", "正在开会")
            put("please confirm", "请确认")
            put("please check", "请查收")
            put("working on it", "正在处理")
        }

        private val OFFLINE_ZH_TO_JA: Map<String, String> = mapOf(
            "你好" to "こんにちは",
            "早上好" to "おはようございます",
            "晚上好" to "こんばんは",
            "晚安" to "おやすみなさい",
            "谢谢" to "ありがとうございます",
            "不客气" to "どういたしまして",
            "对不起" to "すみません",
            "不好意思" to "すみません",
            "再见" to "さようなら",
            "好的" to "はい、わかりました",
            "收到" to "承知しました",
            "没问题" to "大丈夫です",
            "稍等一下" to "少々お待ちください",
            "辛苦了" to "お疲れ様です",
            "加油" to "頑張ってください",
            "周末愉快" to "良い週末を"
        )

        private val OFFLINE_ZH_TO_KO: Map<String, String> = mapOf(
            "你好" to "안녕하세요",
            "早上好" to "좋은 아침이에요",
            "晚安" to "잘 자요",
            "谢谢" to "감사합니다",
            "不客气" to "천만에요",
            "对不起" to "죄송합니다",
            "不好意思" to "실례합니다",
            "再见" to "안녕히 가세요",
            "好的" to "네, 알겠습니다",
            "收到" to "확인했습니다",
            "没问题" to "문제없어요",
            "稍等一下" to "잠시만 기다려 주세요",
            "辛苦了" to "수고하셨습니다",
            "加油" to "파이팅",
            "周末愉快" to "즐거운 주말 보내세요"
        )

        private fun normalizeChineseKey(raw: String): String =
            raw.trim().replace(TRAILING_PUNCT_REGEX, "")

        private fun normalizeEnglishKey(raw: String): String =
            raw.trim()
                .replace(TRAILING_PUNCT_REGEX, "")
                .replace(MULTI_SPACE_REGEX, " ")
                .lowercase(Locale.ROOT)

        fun lookupOfflineFallback(text: String, direction: TranslateDirection): String? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val (sl, tl) = resolveLanguagePair(trimmed, direction)
            return when {
                sl.startsWith("zh", ignoreCase = true) && tl.equals("en", ignoreCase = true) -> {
                    val key = normalizeChineseKey(trimmed)
                    OFFLINE_ZH_TO_EN[key]
                }
                sl.equals("en", ignoreCase = true) && tl.startsWith("zh", ignoreCase = true) -> {
                    val key = normalizeEnglishKey(trimmed)
                    OFFLINE_EN_TO_ZH[key]
                }
                sl.startsWith("zh", ignoreCase = true) && tl.equals("ja", ignoreCase = true) -> {
                    OFFLINE_ZH_TO_JA[normalizeChineseKey(trimmed)]
                }
                sl.startsWith("zh", ignoreCase = true) && tl.equals("ko", ignoreCase = true) -> {
                    OFFLINE_ZH_TO_KO[normalizeChineseKey(trimmed)]
                }
                else -> null
            }
        }
    }
}
