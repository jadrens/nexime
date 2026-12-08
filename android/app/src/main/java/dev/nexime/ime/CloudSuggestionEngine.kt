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

enum class CloudProvider(val id: String, val label: String) {
    AUTO("auto", "自动"),
    BAIDU("baidu", "百度直连"),
    GOOGLE("google", "Google"),
    BING("bing", "必应");

    companion object {
        fun fromId(raw: String?): CloudProvider =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: AUTO
    }
}

/**
 * Lightweight, resilient, zero-dependency HTTPS cloud suggestion & cloud pinyin engine.
 *
 * Design guarantees:
 * - Zero Main-thread I/O: every network/connectivity call executes on [Dispatchers.IO].
 * - Strict timeouts (`900ms` connect / `1100ms` read), redirects disabled, `32 KB` response cap.
 * - Thread-safe `256`-entry LRU cache with `10`-minute TTL.
 * - Per-host circuit breaker: after `2` consecutive errors/timeouts, skips that host for `5` minutes
 *   so mainland China devices automatically fail over from Google to Baidu (~140ms direct).
 * - Pure-JVM response parsers with SEO spam filtering, clean prefix stripping, and deduplication.
 */
class CloudSuggestionEngine(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    internal val httpGetOverride: ((String) -> HttpFetchOutcome)? = null
) {

    sealed class HttpFetchOutcome {
        data class Success(val body: String) : HttpFetchOutcome()
        data object Failure : HttpFetchOutcome()
    }

    private data class CacheEntry(
        val results: List<RichCandidate>,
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
    private val hostHealthMap = HashMap<String, HostHealth>(8)

    fun clearCache() {
        synchronized(cacheLock) {
            lruCache.clear()
        }
    }

    internal fun getCachedForTest(key: String): List<RichCandidate>? = getCached(key)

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

    internal fun isEligibleCloudInitialism(raw: String): Boolean =
        Companion.isEligibleCloudInitialism(raw)

    fun isNetworkEligible(context: Context, wifiOnly: Boolean): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
            val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasWifiOrEth =
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !hasVpn
            ) {
                return false
            }
            if (wifiOnly) {
                hasWifiOrEth || (hasVpn && hasUnderlyingWifiOrEthernet(cm))
            } else {
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                    hasWifiOrEth ||
                    hasVpn ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
        }.getOrDefault(false)
    }

    private fun hasUnderlyingWifiOrEthernet(cm: ConnectivityManager): Boolean {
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

    suspend fun queryJapaneseTransliterate(
        context: Context,
        hiragana: String,
        wifiOnly: Boolean,
        limit: Int = 6
    ): List<RichCandidate> {
        val clean = hiragana.trim()
        if (clean.length < 2 || limit <= 0) return emptyList()
        val cacheKey = "ja_trans:$clean"
        getCached(cacheKey)?.let { return it.take(limit) }
        if (!isNetworkEligible(context, wifiOnly)) return emptyList()

        return withContext(Dispatchers.IO) {
            val encoded = runCatching { URLEncoder.encode(clean, "UTF-8") }.getOrNull() ?: return@withContext emptyList()
            val url = "https://www.google.com/transliterate?langpair=ja-Hira%7Cja&text=$encoded"
            when (val outcome = fetchUrlBody(url)) {
                is HttpFetchOutcome.Success -> {
                    val parsed = parseGoogleJapaneseTransliterate(outcome.body, limit)
                    if (parsed.isNotEmpty()) {
                        putCached(cacheKey, parsed)
                    }
                    parsed
                }
                HttpFetchOutcome.Failure -> emptyList()
            }
        }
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

    private suspend fun queryBaiduAssociations(prefix: String, isEnglish: Boolean, limit: Int): Pair<Boolean, List<RichCandidate>> {
        val url = "https://www.baidu.com/sugrec?prod=pc&wd=${urlEncode(prefix)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBaiduSugrecAssociations(out.body, prefix, isEnglish, limit)
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryGoogleAssociations(prefix: String, isEnglish: Boolean, limit: Int): Pair<Boolean, List<RichCandidate>> {
        val hl = if (isEnglish) "en" else "zh-CN"
        val url = "https://suggestqueries.google.com/complete/search?client=firefox&hl=$hl&q=${urlEncode(prefix)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseGoogleSuggestAssociations(out.body, prefix, isEnglish, limit)
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBingAssociations(prefix: String, isEnglish: Boolean, limit: Int): Pair<Boolean, List<RichCandidate>> {
        val url = buildBingSuggestUrl(prefix, isEnglish)
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBingSuggestAssociations(out.body, prefix, isEnglish, limit)
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryGoogleCloudPinyin(
        queryPinyin: String,
        syllableCount: Int,
        limit: Int,
        expectedSyllables: List<String> = emptyList(),
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val num = limit.coerceIn(1, 10)
        val url = "https://inputtools.google.com/request?text=${urlEncode(queryPinyin)}&itc=zh-t-i0-pinyin&num=$num&cp=0&cs=1&ie=utf-8&oe=utf-8&app=nexime"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseGoogleInputToolsPinyin(
                jsonBody = out.body,
                cleanPinyin = queryPinyin,
                totalSpans = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier
            )
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBaiduCloudPinyin(
        cleanPinyin: String,
        syllableCount: Int,
        limit: Int,
        expectedSyllables: List<String> = emptyList(),
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "https://www.baidu.com/sugrec?prod=pc&wd=${urlEncode(cleanPinyin)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBaiduSugrecPinyin(
                jsonBody = out.body,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBingCloudPinyin(
        cleanPinyin: String,
        syllableCount: Int,
        limit: Int,
        expectedSyllables: List<String> = emptyList(),
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val url = buildBingSuggestUrl(cleanPinyin, isEnglish = false)
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBingSuggestPinyin(
                jsonBody = out.body,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    suspend fun fetchOnlineNextWordAssociations(
        context: Context,
        prevWord: String,
        isEnglish: Boolean,
        provider: CloudProvider,
        wifiOnly: Boolean,
        limit: Int = 8
    ): List<RichCandidate> {
        val cleanPrev = prevWord.trim()
        if (cleanPrev.isEmpty() || limit <= 0) return emptyList()
        val langTag = if (isEnglish) "en" else "zh"
        val cacheKey = "assoc:${provider.id}:$langTag:${if (isEnglish) cleanPrev.lowercase(Locale.ROOT) else cleanPrev}"
        getCached(cacheKey)?.let { return it.take(limit) }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (httpGetOverride == null && !isNetworkEligible(context, wifiOnly)) {
                return@withContext emptyList()
            }
            val (anySuccess, results) = when (provider) {
                CloudProvider.AUTO -> {
                    if (!isEnglish) {
                        val (bOk, bRes) = queryBaiduAssociations(cleanPrev, false, limit)
                        if (bRes.isNotEmpty()) {
                            true to bRes
                        } else {
                            currentCoroutineContext().ensureActive()
                            val (bingOk, bingRes) = queryBingAssociations(cleanPrev, false, limit)
                            if (bingRes.isNotEmpty()) {
                                true to bingRes
                            } else {
                                currentCoroutineContext().ensureActive()
                                val (gOk, gRes) = queryGoogleAssociations(cleanPrev, false, limit)
                                (bOk || bingOk || gOk) to gRes
                            }
                        }
                    } else {
                        val (gOk, gRes) = queryGoogleAssociations(cleanPrev, true, limit)
                        if (gRes.isNotEmpty()) {
                            true to gRes
                        } else {
                            currentCoroutineContext().ensureActive()
                            val (bingOk, bingRes) = queryBingAssociations(cleanPrev, true, limit)
                            if (bingRes.isNotEmpty()) {
                                true to bingRes
                            } else {
                                currentCoroutineContext().ensureActive()
                                val (bOk, bRes) = queryBaiduAssociations(cleanPrev, true, limit)
                                (gOk || bingOk || bOk) to bRes
                            }
                        }
                    }
                }
                CloudProvider.BAIDU -> queryBaiduAssociations(cleanPrev, isEnglish, limit)
                CloudProvider.GOOGLE -> queryGoogleAssociations(cleanPrev, isEnglish, limit)
                CloudProvider.BING -> queryBingAssociations(cleanPrev, isEnglish, limit)
            }
            if (anySuccess) {
                putCached(cacheKey, results)
            }
            results.take(limit)
        }
    }

    suspend fun fetchCloudPinyinCandidates(
        context: Context,
        cleanPinyin: String,
        syllableCount: Int,
        provider: CloudProvider,
        wifiOnly: Boolean,
        limit: Int = 5,
        expectedSyllables: List<String> = emptyList(),
        queryPinyinWithDelimiter: String = cleanPinyin,
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null
    ): List<RichCandidate> {
        val normalizedPy = cleanPinyin.trim().lowercase(Locale.ROOT)
        val eligibleByLength = normalizedPy.length >= 4 && syllableCount >= 2
        val eligibleInitialism = Companion.isEligibleCloudInitialism(normalizedPy) && syllableCount >= 1
        if ((!eligibleByLength && !eligibleInitialism) || limit <= 0) return emptyList()
        val normalizedQuery = queryPinyinWithDelimiter.trim().lowercase(Locale.ROOT).ifEmpty { normalizedPy }
        val verifyTag = if (phoneticVerifier != null && expectedSyllables.isNotEmpty()) "v" else "u"
        val cacheKey = "py:${provider.id}:$normalizedQuery:$syllableCount:$verifyTag"
        getCached(cacheKey)?.let { return it.take(limit) }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (httpGetOverride == null && !isNetworkEligible(context, wifiOnly)) {
                return@withContext emptyList()
            }
            val (anySuccess, results) = when (provider) {
                CloudProvider.AUTO -> {
                    val (bOk, bRes) = queryBaiduCloudPinyin(
                        cleanPinyin = normalizedPy,
                        syllableCount = syllableCount,
                        limit = limit,
                        expectedSyllables = expectedSyllables,
                        phoneticVerifier = phoneticVerifier
                    )
                    if (bRes.isNotEmpty()) {
                        true to bRes
                    } else {
                        currentCoroutineContext().ensureActive()
                        val (bingOk, bingRes) = queryBingCloudPinyin(
                            cleanPinyin = normalizedPy,
                            syllableCount = syllableCount,
                            limit = limit,
                            expectedSyllables = expectedSyllables,
                            phoneticVerifier = phoneticVerifier
                        )
                        if (bingRes.isNotEmpty()) {
                            true to bingRes
                        } else {
                            currentCoroutineContext().ensureActive()
                            val (gOk, gRes) = queryGoogleCloudPinyin(
                                queryPinyin = normalizedQuery,
                                syllableCount = syllableCount,
                                limit = limit,
                                expectedSyllables = expectedSyllables,
                                phoneticVerifier = phoneticVerifier
                            )
                            (bOk || bingOk || gOk) to gRes
                        }
                    }
                }
                CloudProvider.BAIDU -> queryBaiduCloudPinyin(
                    cleanPinyin = normalizedPy,
                    syllableCount = syllableCount,
                    limit = limit,
                    expectedSyllables = expectedSyllables,
                    phoneticVerifier = phoneticVerifier
                )
                CloudProvider.GOOGLE -> queryGoogleCloudPinyin(
                    queryPinyin = normalizedQuery,
                    syllableCount = syllableCount,
                    limit = limit,
                    expectedSyllables = expectedSyllables,
                    phoneticVerifier = phoneticVerifier
                )
                CloudProvider.BING -> queryBingCloudPinyin(
                    cleanPinyin = normalizedPy,
                    syllableCount = syllableCount,
                    limit = limit,
                    expectedSyllables = expectedSyllables,
                    phoneticVerifier = phoneticVerifier
                )
            }
            if (anySuccess) {
                putCached(cacheKey, results)
            }
            results.take(limit)
        }
    }

    companion object {
        internal const val CACHE_MAX_ENTRIES = 256
        internal const val CACHE_TTL_MS = 600_000L // 10 minutes
        internal const val CIRCUIT_BREAKER_THRESHOLD = 2
        internal const val CIRCUIT_BREAKER_TTL_MS = 300_000L // 5 minutes
        private const val CONNECT_TIMEOUT_MS = 900
        private const val READ_TIMEOUT_MS = 1100
        private const val MAX_RESPONSE_BYTES = 32 * 1024

        internal fun isEligibleCloudInitialism(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.length !in 3..6) return false
            return trimmed.all { it in 'a'..'z' }
        }

        private fun urlEncode(raw: String): String =
            URLEncoder.encode(raw, Charsets.UTF_8.name())

        fun buildBingSuggestUrl(query: String, isEnglish: Boolean): String {
            val mkt = if (isEnglish) "en-US" else "zh-CN"
            return "https://api.bing.com/qsonhs.aspx?type=cb&mkt=$mkt&q=${urlEncode(query)}"
        }

        private val WHITESPACE_REGEX = Regex("\\s+")

        private val LEADING_TRIM_CHARS = setOf(
            ' ', '\t', '　', '·', '・', '•', '-', '_', '—', '–',
            ':', '：', '/', '\\', '、', ',', '，', '.', '。', '|', '｜'
        )

        private val SEO_SPAM_EXACT = setOf(
            "图片", "官网", "下载", "免费观看", "百度百科", "是什么意思",
            "怎么读", "招聘", "股票", "股价", "最新消息", "在线观看",
            "视频", "壁纸", "高清", "破解版", "修改器", "app", "wiki",
            "百科", "百度贴吧", "贴吧", "登录", "官方下载", "免费下载",
            "安装包", "完整版", "无删减", "在线播放"
        )

        private val SEO_SPAM_SUFFIXES = listOf(
            "百度百科", "免费观看", "在线观看", "破解版", "修改器", "官方下载", "免费下载"
        )

        private val URL_MARKERS = listOf(
            "http://", "https://", "www.", ".com", ".cn", ".net", ".org", ".gov", ".edu", ".html", ".php"
        )

        private fun Char.isAsciiLetter(): Boolean =
            this in 'a'..'z' || this in 'A'..'Z'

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

        private fun isSpamTail(tail: String): Boolean {
            val lower = tail.lowercase(Locale.ROOT)
            if (lower in SEO_SPAM_EXACT) return true
            if (SEO_SPAM_SUFFIXES.any { lower.endsWith(it) }) return true
            return false
        }

        private fun trimLeadingDecorators(raw: String): String {
            var start = 0
            while (start < raw.length && raw[start] in LEADING_TRIM_CHARS) {
                start++
            }
            return if (start == 0) raw.trim() else raw.substring(start).trim()
        }

        private fun buildAssociationCandidates(
            rawQueries: List<String>,
            prefix: String,
            isEnglish: Boolean,
            limit: Int
        ): List<RichCandidate> {
            val cleanPrefix = prefix.trim()
            if (cleanPrefix.isEmpty() || limit <= 0 || rawQueries.isEmpty()) return emptyList()
            val prefixEndsAscii = cleanPrefix.last().isAsciiLetter()
            val seen = HashSet<String>(limit * 2)
            val results = ArrayList<RichCandidate>(limit)

            for (rawQ in rawQueries) {
                val q = rawQ.trim()
                if (q.length <= cleanPrefix.length) continue
                if (!q.startsWith(cleanPrefix, ignoreCase = isEnglish)) continue
                if (isEnglish && prefixEndsAscii && q[cleanPrefix.length].isAsciiLetter()) {
                    // Avoid mid-word fragment splits like "go" -> "ogle"
                    continue
                }
                val tail = trimLeadingDecorators(q.substring(cleanPrefix.length))
                if (tail.isEmpty()) continue
                if (hasControlOrBrokenChars(tail) || looksLikeUrl(tail)) continue
                if (isSpamTail(tail)) continue

                val hasCjk = containsCjk(tail)
                val validLength = if (!isEnglish || hasCjk) {
                    val cpCount = tail.codePointCount(0, tail.length)
                    val wordCount = tail.split(WHITESPACE_REGEX).size
                    cpCount in 1..8 && wordCount <= 2
                } else {
                    val words = tail.split(WHITESPACE_REGEX)
                    tail.length in 1..20 && words.size in 1..2
                }
                if (!validLength) continue

                val dedupeKey = if (isEnglish) tail.lowercase(Locale.ROOT) else tail
                if (!seen.add(dedupeKey)) continue

                val idx = results.size
                results.add(
                    RichCandidate(
                        id = "cloud_assoc_${idx}_$tail",
                        text = tail,
                        score = 155.0 - idx * 3.0,
                        source = "cloud_assoc",
                        comment = "云",
                        consumedSyllables = 0
                    )
                )
                if (results.size >= limit) break
            }
            return results
        }

        fun parseBaiduSugrecAssociations(
            jsonBody: String,
            prefix: String,
            isEnglish: Boolean,
            limit: Int = 8
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || prefix.isBlank() || limit <= 0) return emptyList()
            val queries = runCatching {
                val obj = JSONObject(jsonBody)
                val g = obj.optJSONArray("g") ?: return@runCatching emptyList()
                val list = ArrayList<String>(g.length())
                for (i in 0 until g.length()) {
                    val q = g.optJSONObject(i)?.optString("q").orEmpty()
                    if (q.isNotEmpty()) list.add(q)
                }
                list
            }.getOrDefault(emptyList())
            return buildAssociationCandidates(queries, prefix, isEnglish, limit)
        }

        fun parseGoogleSuggestAssociations(
            jsonBody: String,
            prefix: String,
            isEnglish: Boolean,
            limit: Int = 8
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || prefix.isBlank() || limit <= 0) return emptyList()
            val queries = runCatching {
                val root = JSONArray(jsonBody)
                val arr = root.optJSONArray(1) ?: return@runCatching emptyList()
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val q = arr.optString(i).orEmpty()
                    if (q.isNotEmpty()) list.add(q)
                }
                list
            }.getOrDefault(emptyList())
            return buildAssociationCandidates(queries, prefix, isEnglish, limit)
        }

        private fun unwrapOptionalJsonpObject(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) return trimmed
            val firstBrace = trimmed.indexOf('{')
            val lastBrace = trimmed.lastIndexOf('}')
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                return trimmed.substring(firstBrace, lastBrace + 1)
            }
            return trimmed
        }

        private fun extractBingSuggestStrings(jsonBody: String): List<String> {
            if (jsonBody.isBlank()) return emptyList()
            return runCatching {
                val obj = JSONObject(unwrapOptionalJsonpObject(jsonBody))
                val asObj = obj.optJSONObject("AS") ?: return@runCatching emptyList()
                val resultsArr = asObj.optJSONArray("Results") ?: return@runCatching emptyList()
                val list = ArrayList<String>(12)
                for (rIdx in 0 until resultsArr.length()) {
                    val suggests = resultsArr.optJSONObject(rIdx)?.optJSONArray("Suggests") ?: continue
                    for (sIdx in 0 until suggests.length()) {
                        val txt = suggests.optJSONObject(sIdx)?.optString("Txt").orEmpty()
                        if (txt.isNotEmpty()) list.add(txt)
                    }
                }
                list
            }.getOrDefault(emptyList())
        }

        fun parseBingSuggestAssociations(
            jsonBody: String,
            prefix: String,
            isEnglish: Boolean,
            limit: Int = 8
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || prefix.isBlank() || limit <= 0) return emptyList()
            val queries = extractBingSuggestStrings(jsonBody)
            return buildAssociationCandidates(queries, prefix, isEnglish, limit)
        }

        private fun Char.isAsciiAlnum(): Boolean =
            isAsciiLetter() || this in '0'..'9'

        private fun verifyCandidatePhonetics(
            phrase: String,
            expectedSyllables: List<String>,
            phoneticVerifier: ((String, List<String>) -> Boolean)?
        ): Boolean {
            if (phoneticVerifier == null || expectedSyllables.isEmpty()) return true
            val cjkPrefixSb = StringBuilder(phrase.length)
            var cjkCount = 0
            var idx = 0
            while (idx < phrase.length) {
                val cp = phrase.codePointAt(idx)
                if (isCjkCodePoint(cp)) {
                    cjkPrefixSb.appendCodePoint(cp)
                    cjkCount++
                    idx += Character.charCount(cp)
                } else {
                    break
                }
            }
            val totalCodePoints = phrase.codePointCount(0, phrase.length)
            if (cjkCount == totalCodePoints && cjkCount > 0) {
                return phoneticVerifier(phrase, expectedSyllables.take(cjkCount))
            }
            if (cjkCount > 0) {
                val cjkPart = cjkPrefixSb.toString()
                if (!phoneticVerifier(cjkPart, expectedSyllables.take(cjkCount))) return false
                if (expectedSyllables.size > cjkCount) {
                    val remExpected = expectedSyllables.drop(cjkCount).joinToString("").lowercase(Locale.ROOT)
                    val alnumTail = phrase.substring(idx)
                    val tailLetters = alnumTail.takeWhile { it.isAsciiLetter() }.lowercase(Locale.ROOT)
                    if (tailLetters.isNotEmpty() && !remExpected.startsWith(tailLetters) && !tailLetters.startsWith(remExpected)) {
                        return false
                    }
                }
                return true
            }
            val joinedExpected = expectedSyllables.joinToString("").lowercase(Locale.ROOT)
            return phrase.lowercase(Locale.ROOT).startsWith(joinedExpected)
        }

        fun parseGoogleInputToolsPinyin(
            jsonBody: String,
            cleanPinyin: String,
            totalSpans: Int,
            limit: Int = 5,
            expectedSyllables: List<String> = emptyList(),
            phoneticVerifier: ((String, List<String>) -> Boolean)? = null
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || cleanPinyin.isBlank() || totalSpans <= 0 || limit <= 0) {
                return emptyList()
            }
            return runCatching {
                val root = JSONArray(jsonBody)
                if (root.length() < 2 || !root.optString(0).equals("SUCCESS", ignoreCase = true)) {
                    return@runCatching emptyList()
                }
                val outer = root.optJSONArray(1)?.optJSONArray(0) ?: return@runCatching emptyList()
                val candsArr = outer.optJSONArray(1) ?: return@runCatching emptyList()
                val metaObj = outer.optJSONObject(3)
                val matchedLengths = metaObj?.optJSONArray("matched_length")

                val seen = HashSet<String>(limit * 2)
                val out = ArrayList<RichCandidate>(limit)
                for (i in 0 until candsArr.length()) {
                    val word = candsArr.optString(i).trim()
                    if (word.isEmpty()) continue
                    if (hasControlOrBrokenChars(word) || looksLikeUrl(word)) continue
                    if (word.equals(cleanPinyin, ignoreCase = true)) continue
                    val cjkLen = countCjkCodePoints(word)
                    val isMixedAlnumHotword =
                        cjkLen == 0 &&
                            word.length in 3..12 &&
                            word[0].isAsciiLetter() &&
                            word.any { it in '0'..'9' } &&
                            word.all { it.isAsciiAlnum() || it == '+' }
                    if (cjkLen <= 0 && !isMixedAlnumHotword) continue

                    val matchedLen = matchedLengths?.optInt(i, cleanPinyin.length) ?: cleanPinyin.length
                    val hasTrailingAlnumModel = cjkLen > 0 && word.any { it.isAsciiAlnum() }
                    val consumed = when {
                        matchedLen >= cleanPinyin.length -> {
                            when {
                                hasTrailingAlnumModel || isMixedAlnumHotword -> {
                                    if (!verifyCandidatePhonetics(word, expectedSyllables, phoneticVerifier)) {
                                        continue
                                    }
                                    totalSpans
                                }
                                cjkLen == totalSpans -> {
                                    if (phoneticVerifier != null && expectedSyllables.isNotEmpty() && !phoneticVerifier(word, expectedSyllables)) {
                                        continue
                                    }
                                    totalSpans
                                }
                                cjkLen in 1 until totalSpans -> {
                                    if (phoneticVerifier != null && expectedSyllables.size >= cjkLen && !phoneticVerifier(word, expectedSyllables.take(cjkLen))) {
                                        continue
                                    }
                                    cjkLen
                                }
                                else -> {
                                    if (phoneticVerifier != null && expectedSyllables.isNotEmpty() && !phoneticVerifier(word, expectedSyllables)) {
                                        continue
                                    }
                                    totalSpans
                                }
                            }
                        }
                        matchedLen > 0 -> {
                            if (cjkLen in 1 until totalSpans) {
                                if (phoneticVerifier != null && expectedSyllables.size >= cjkLen && !phoneticVerifier(word, expectedSyllables.take(cjkLen))) {
                                    continue
                                }
                                cjkLen
                            } else if (totalSpans <= 1 && cjkLen == 1) {
                                if (phoneticVerifier != null && expectedSyllables.isNotEmpty() && !phoneticVerifier(word, expectedSyllables)) {
                                    continue
                                }
                                1
                            } else {
                                continue
                            }
                        }
                        else -> continue
                    }

                    if (!seen.add(word)) continue
                    val idx = out.size
                    out.add(
                        RichCandidate(
                            id = "cloud_py_${idx}_$word",
                            text = word,
                            score = 205.0 - idx * 3.5,
                            source = "cloud_pinyin",
                            comment = "云",
                            consumedSyllables = consumed
                        )
                    )
                    if (out.size >= limit) break
                }
                out
            }.getOrDefault(emptyList())
        }

        internal fun extractLeadingCjkPhraseOfLength(
            rawQuery: String,
            syllableCount: Int,
            cleanPinyin: String = ""
        ): String? {
            if (syllableCount <= 0) return null
            var q = rawQuery.trim()
            if (q.isEmpty() || hasControlOrBrokenChars(q) || looksLikeUrl(q)) return null

            // Strip echo initialism prefix like "yyds 永远的神" -> "永远的神"
            if (cleanPinyin.isNotEmpty() && isEligibleCloudInitialism(cleanPinyin)) {
                if (q.length > cleanPinyin.length && q.startsWith(cleanPinyin, ignoreCase = true)) {
                    val sep = q[cleanPinyin.length]
                    if (sep == ' ' || sep == '：' || sep == ':' || sep == '-') {
                        val stripped = trimLeadingDecorators(q.substring(cleanPinyin.length))
                        if (stripped.isNotEmpty() && containsCjk(stripped) && !isSpamTail(stripped)) {
                            q = stripped
                        }
                    }
                }
            }

            // Leading ASCII brand + digit model hotword (e.g. "iPhone16", "iPhone16价格")
            if (q[0].isAsciiLetter()) {
                var endAlnum = 0
                while (endAlnum < q.length && endAlnum < 12 && (q[endAlnum].isAsciiAlnum() || q[endAlnum] == '+')) {
                    endAlnum++
                }
                if (endAlnum >= 3) {
                    val token = q.substring(0, endAlnum)
                    val hasDigit = token.any { it in '0'..'9' }
                    val cleanAlpha = cleanPinyin.filter { it in 'a'..'z' }
                    val prefixMatches = if (cleanAlpha.isNotEmpty()) {
                        token.lowercase(Locale.ROOT).startsWith(cleanAlpha)
                    } else {
                        token.length >= syllableCount
                    }
                    if (hasDigit && prefixMatches && !isSpamTail(token)) {
                        return token
                    }
                }
                return null
            }

            val sb = StringBuilder(syllableCount * 2 + 8)
            var cjkCount = 0
            var i = 0
            while (i < q.length && cjkCount < syllableCount) {
                val cp = q.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (isCjkCodePoint(cp)) {
                    sb.appendCodePoint(cp)
                    cjkCount++
                } else if (cjkCount > 0 && (cp == '·'.code || cp == '・'.code || cp == '：'.code || cp == ':'.code || cp == ' '.code)) {
                    // Allow soft title separator inside phrase like "黑神话：悟空"
                    val nextIdx = i + charCount
                    if (nextIdx < q.length && isCjkCodePoint(q.codePointAt(nextIdx))) {
                        // skip separator
                    } else {
                        break
                    }
                } else {
                    break
                }
                i += charCount
            }

            // Check for mixed CJK + alphanumeric model suffix (e.g. "小米SU7", "华为Mate70", "红米K80")
            if (cjkCount in 1..syllableCount && i < q.length) {
                var alnumStart = i
                if (q[alnumStart] == ' ' && alnumStart + 1 < q.length && q[alnumStart + 1].isAsciiAlnum()) {
                    alnumStart++
                }
                var alnumEnd = alnumStart
                while (alnumEnd < q.length && (alnumEnd - alnumStart) < 10 && (q[alnumEnd].isAsciiAlnum() || q[alnumEnd] == '+')) {
                    alnumEnd++
                }
                if (alnumEnd > alnumStart) {
                    val modelSuffix = q.substring(alnumStart, alnumEnd)
                    val hasDigit = modelSuffix.any { it in '0'..'9' }
                    val coversRemaining = cjkCount == syllableCount || (cjkCount + modelSuffix.length >= syllableCount)
                    if (hasDigit && coversRemaining && !isSpamTail(modelSuffix)) {
                        val mixed = sb.toString() + modelSuffix
                        return if (isSpamTail(mixed)) null else mixed
                    }
                }
            }

            if (cjkCount != syllableCount) return null
            val phrase = sb.toString()
            return if (isSpamTail(phrase)) null else phrase
        }

        private fun buildPinyinCandidatesFromQueries(
            queries: List<String>,
            syllableCount: Int,
            limit: Int,
            expectedSyllables: List<String> = emptyList(),
            phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
            cleanPinyin: String = ""
        ): List<RichCandidate> {
            if (queries.isEmpty() || syllableCount <= 0 || limit <= 0) return emptyList()
            val seen = HashSet<String>(limit * 2)
            val out = ArrayList<RichCandidate>(limit)
            for (q in queries) {
                val phrase = extractLeadingCjkPhraseOfLength(q, syllableCount, cleanPinyin) ?: continue
                if (!verifyCandidatePhonetics(phrase, expectedSyllables, phoneticVerifier)) {
                    continue
                }
                if (!seen.add(phrase)) continue
                val idx = out.size
                out.add(
                    RichCandidate(
                        id = "cloud_py_${idx}_$phrase",
                        text = phrase,
                        score = 200.0 - idx * 3.5,
                        source = "cloud_pinyin",
                        comment = "云",
                        consumedSyllables = syllableCount
                    )
                )
                if (out.size >= limit) break
            }
            return out
        }

        fun parseBaiduSugrecPinyin(
            jsonBody: String,
            syllableCount: Int,
            limit: Int = 4,
            expectedSyllables: List<String> = emptyList(),
            phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
            cleanPinyin: String = ""
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || syllableCount <= 0 || limit <= 0) return emptyList()
            val queries = runCatching {
                val obj = JSONObject(jsonBody)
                val g = obj.optJSONArray("g") ?: return@runCatching emptyList()
                val list = ArrayList<String>(g.length())
                for (i in 0 until g.length()) {
                    val q = g.optJSONObject(i)?.optString("q").orEmpty()
                    if (q.isNotEmpty()) list.add(q)
                }
                list
            }.getOrDefault(emptyList())
            return buildPinyinCandidatesFromQueries(
                queries = queries,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
        }

        fun parseGoogleJapaneseTransliterate(
            jsonBody: String,
            limit: Int = 6
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || limit <= 0) return emptyList()
            val segments = runCatching {
                val root = JSONArray(jsonBody)
                val out = ArrayList<List<String>>(root.length())
                for (i in 0 until root.length()) {
                    val pair = root.optJSONArray(i) ?: continue
                    val candArr = pair.optJSONArray(1) ?: continue
                    val cands = ArrayList<String>(candArr.length())
                    for (j in 0 until candArr.length()) {
                        val s = candArr.optString(j).trim()
                        if (s.isNotEmpty()) cands.add(s)
                    }
                    if (cands.isNotEmpty()) out.add(cands)
                }
                out
            }.getOrDefault(emptyList())
            if (segments.isEmpty()) return emptyList()

            val seen = HashSet<String>(limit * 2)
            val results = ArrayList<RichCandidate>(limit)
            fun addCand(text: String) {
                if (text.isEmpty() || results.size >= limit || !seen.add(text)) return
                val idx = results.size
                results.add(
                    RichCandidate(
                        id = "cloud_ja_${idx}_$text",
                        text = text,
                        score = 210.0 - idx * 4.0,
                        source = "cloud_ja",
                        comment = "云漢字",
                        consumedSyllables = 1
                    )
                )
            }

            if (segments.size == 1) {
                for (c in segments[0]) addCand(c)
            } else {
                // Full joined top-1 sentence conversion
                addCand(segments.joinToString("") { it[0] })
                // Alternative variations on the first or last segment
                val lastSeg = segments.last()
                val prefix = segments.dropLast(1).joinToString("") { it[0] }
                for (k in 1 until minOf(lastSeg.size, 4)) {
                    addCand(prefix + lastSeg[k])
                }
                val firstSeg = segments.first()
                val suffix = segments.drop(1).joinToString("") { it[0] }
                for (k in 1 until minOf(firstSeg.size, 3)) {
                    addCand(firstSeg[k] + suffix)
                }
            }
            return results
        }

        fun parseBingSuggestPinyin(
            jsonBody: String,
            syllableCount: Int,
            limit: Int = 4,
            expectedSyllables: List<String> = emptyList(),
            phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
            cleanPinyin: String = ""
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || syllableCount <= 0 || limit <= 0) return emptyList()
            return buildPinyinCandidatesFromQueries(
                queries = extractBingSuggestStrings(jsonBody),
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
        }
    }
}
