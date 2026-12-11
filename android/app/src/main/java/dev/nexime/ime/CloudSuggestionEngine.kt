package dev.nexime.ime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

enum class CloudProvider(val id: String) {
    AUTO("auto"),
    BAIDU("baidu"),
    GOOGLE("google"),
    BING("bing");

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
 * - Thread-safe `256`-entry LRU cache. Stable phrases keep a `10`-minute TTL. Hotword-shaped
 *   keys use [HOTWORD_CACHE_TTL_MS]. Empty successes are not cached.
 * - `AUTO` merges Baidu, Bing, and Google (and Baidu olimenew for pinyin). A nonempty sugrec
 *   list does not hide the other hosts. Hot boards are a session snapshot, not a per-letter fetch.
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

    internal val adaptationMemory = CloudAdaptationMemory()

    /** Live lexicon readings for hot-board titles. Empty until the IME lexicon is open. */
    internal var boardSyllableOf: (String) -> Set<String> = { emptySet() }

    private val hotBoardLock = Any()
    private val hotBoardEntries = ArrayList<HotBoardEntry>(80)
    private val hotBoardFreshUntilMs = HashMap<String, Long>(4)

    @Volatile
    private var hotBoardRefreshRunning = false

    private data class HotBoardSpec(
        val id: String,
        val host: String,
        val url: String,
        val parse: (String) -> List<HotBoardEntry>
    )

    private val hotBoardSpecs = listOf(
        HotBoardSpec("baidu_realtime", "top.baidu.com", BAIDU_REALTIME_BOARD_URL, ::parseBaiduRealtimeBoard),
        HotBoardSpec("toutiao_hot", "www.toutiao.com", TOUTIAO_HOT_BOARD_URL, ::parseToutiaoHotBoard),
        HotBoardSpec("bilibili_hot", "s.search.bilibili.com", BILIBILI_HOTWORD_URL, ::parseBilibiliHotword)
    )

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

    private fun putCached(key: String, results: List<RichCandidate>, ttlMs: Long = CACHE_TTL_MS) {
        if (results.isEmpty()) return
        val expiresAt = nowMs() + ttlMs
        synchronized(cacheLock) {
            lruCache[key] = CacheEntry(results = results, expiresAtMs = expiresAt)
        }
    }

    fun recordAcceptedCloudCandidate(key: String, text: String, privacyHardened: Boolean) {
        adaptationMemory.record(key, text, privacyHardened)
    }

    fun recordAcceptedCloudReading(
        key: String,
        text: String,
        syllables: List<String>,
        privacyHardened: Boolean
    ) {
        for (memoryKey in acceptanceMemoryKeys(key, syllables)) {
            adaptationMemory.record(memoryKey, text, privacyHardened)
        }
    }

    /**
     * One snapshot per process for the three keyless boards. A miss retries until the host
     * circuit opens; a hit waits [HOT_BOARD_TTL_MS]. Not called from the per-keystroke fetch,
     * so unit tests that count HTTP on fetch stay single-request.
     */
    fun prefetchHotBoards(scope: CoroutineScope, context: Context, wifiOnly: Boolean) {
        if (!hotBoardsDue()) return
        scope.launch {
            refreshHotBoardSnapshotsIfStale(context, wifiOnly)
        }
    }

    suspend fun refreshHotBoardSnapshotsIfStale(context: Context? = null, wifiOnly: Boolean = false) {
        if (!beginHotBoardRefresh()) return
        try {
            withContext(Dispatchers.IO) {
                if (context != null && httpGetOverride == null && !isNetworkEligible(context, wifiOnly)) {
                    return@withContext
                }
                val now = nowMs()
                for (spec in hotBoardSpecs) {
                    val fresh = synchronized(hotBoardLock) { (hotBoardFreshUntilMs[spec.id] ?: 0L) > now }
                    if (fresh || isHostCircuitOpen(spec.host)) continue
                    currentCoroutineContext().ensureActive()
                    when (val outcome = fetchUrlBody(spec.url)) {
                        is HttpFetchOutcome.Success -> {
                            val parsed = spec.parse(outcome.body)
                            synchronized(hotBoardLock) {
                                hotBoardEntries.removeAll { it.boardId == spec.id }
                                hotBoardEntries.addAll(parsed)
                                hotBoardFreshUntilMs[spec.id] = nowMs() + HOT_BOARD_TTL_MS
                            }
                        }
                        HttpFetchOutcome.Failure -> Unit
                    }
                }
            }
        } finally {
            hotBoardRefreshRunning = false
        }
    }

    internal fun replaceHotBoardSnapshotForTest(entries: List<HotBoardEntry>) {
        synchronized(hotBoardLock) {
            hotBoardEntries.clear()
            hotBoardEntries.addAll(entries)
            val until = nowMs() + HOT_BOARD_TTL_MS
            for (spec in hotBoardSpecs) hotBoardFreshUntilMs[spec.id] = until
        }
    }

    private fun hotBoardsDue(): Boolean {
        val now = nowMs()
        return hotBoardSpecs.any { spec ->
            val fresh = synchronized(hotBoardLock) { (hotBoardFreshUntilMs[spec.id] ?: 0L) > now }
            !fresh && !isHostCircuitOpen(spec.host)
        }
    }

    private fun beginHotBoardRefresh(): Boolean {
        if (hotBoardRefreshRunning || !hotBoardsDue()) return false
        hotBoardRefreshRunning = true
        return true
    }

    private fun snapshotHotBoards(): List<HotBoardEntry> =
        synchronized(hotBoardLock) { hotBoardEntries.toList() }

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
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
        queryText: String = cleanPinyin,
        suggestionOut: MutableList<String>? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "https://www.baidu.com/sugrec?prod=pc&wd=${urlEncode(queryText)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> {
                suggestionOut?.addAll(sugrecQueryTexts(out.body))
                true to parseBaiduSugrecPinyin(
                jsonBody = out.body,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            }
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBingCloudPinyin(
        cleanPinyin: String,
        syllableCount: Int,
        limit: Int,
        expectedSyllables: List<String> = emptyList(),
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
        queryText: String = cleanPinyin,
        suggestionOut: MutableList<String>? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val url = buildBingSuggestUrl(queryText, isEnglish = false)
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> {
                suggestionOut?.addAll(bingSuggestTexts(out.body))
                true to parseBingSuggestPinyin(
                jsonBody = out.body,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            }
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBaiduOlimePinyin(
        cleanPinyin: String,
        syllableCount: Int,
        limit: Int,
        expectedSyllables: List<String> = emptyList(),
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
        queryText: String = cleanPinyin
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "$BAIDU_OLIME_PREFIX${urlEncode(queryText)}&inputtype=py&resultcoding=utf-8"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBaiduOlimePinyin(
                jsonBody = out.body,
                cleanPinyin = cleanPinyin,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier
            )
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryToutiaoAssociations(
        prefix: String,
        isEnglish: Boolean,
        limit: Int
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "$TOUTIAO_SEARCH_SUG_PREFIX${urlEncode(prefix)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseToutiaoSearchSugAssociations(out.body, prefix, isEnglish, limit)
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBilibiliAssociations(
        prefix: String,
        isEnglish: Boolean,
        limit: Int
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "$BILIBILI_SUGGEST_PREFIX${urlEncode(prefix)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> true to parseBilibiliSuggestAssociations(out.body, prefix, isEnglish, limit)
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    private suspend fun queryBilibiliInitialismPinyin(
        cleanPinyin: String,
        limit: Int,
        suggestionOut: MutableList<String>? = null
    ): Pair<Boolean, List<RichCandidate>> {
        val url = "$BILIBILI_SUGGEST_PREFIX${urlEncode(cleanPinyin)}"
        return when (val out = fetchUrlBody(url)) {
            is HttpFetchOutcome.Success -> {
                suggestionOut?.addAll(parseBilibiliSuggestValues(out.body))
                true to parseBilibiliInitialismPhrases(out.body, cleanPinyin, limit)
            }
            HttpFetchOutcome.Failure -> false to emptyList()
        }
    }

    suspend fun fetchOnlineNextWordAssociations(
        context: Context,
        prevWord: String,
        isEnglish: Boolean,
        provider: CloudProvider,
        wifiOnly: Boolean,
        limit: Int = 8,
        localContinuations: List<String> = emptyList()
    ): List<RichCandidate> {
        val cleanPrev = prevWord.trim()
        if (cleanPrev.isEmpty() || limit <= 0) return emptyList()
        val langTag = if (isEnglish) "en" else "zh"
        val memoryKey = normalizeCloudMemoryKey(cleanPrev)
        val contextKey = if (localContinuations.isEmpty()) "" else ":${localContinuations.joinToString("/")}"
        val cacheKey = "assoc:${provider.id}:$langTag:$memoryKey$contextKey"
        getCached(cacheKey)?.let { cached ->
            return finishCloudList(cached, memoryKey, isEnglish, limit, source = "cloud_assoc", consumed = 0)
        }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (httpGetOverride == null && !isNetworkEligible(context, wifiOnly)) {
                return@withContext finishCloudList(emptyList(), memoryKey, isEnglish, limit, "cloud_assoc", 0)
            }
            val buckets = ArrayList<Pair<CloudFusionOrigin, List<RichCandidate>>>(6)
            var anySuccess = false
            suspend fun pull(origin: CloudFusionOrigin, block: suspend () -> Pair<Boolean, List<RichCandidate>>) {
                val (ok, list) = block()
                anySuccess = anySuccess || ok
                if (list.isNotEmpty()) buckets.add(origin to list)
            }
            when (provider) {
                CloudProvider.AUTO -> {
                    if (!isEnglish) {
                        pull(CloudFusionOrigin.BAIDU_SUGREC) { queryBaiduAssociations(cleanPrev, false, limit) }
                        currentCoroutineContext().ensureActive()
                        pull(CloudFusionOrigin.BING) { queryBingAssociations(cleanPrev, false, limit) }
                        currentCoroutineContext().ensureActive()
                        pull(CloudFusionOrigin.GOOGLE) { queryGoogleAssociations(cleanPrev, false, limit) }
                    } else {
                        pull(CloudFusionOrigin.GOOGLE) { queryGoogleAssociations(cleanPrev, true, limit) }
                        currentCoroutineContext().ensureActive()
                        pull(CloudFusionOrigin.BING) { queryBingAssociations(cleanPrev, true, limit) }
                        currentCoroutineContext().ensureActive()
                        pull(CloudFusionOrigin.BAIDU_SUGREC) { queryBaiduAssociations(cleanPrev, true, limit) }
                    }
                    currentCoroutineContext().ensureActive()
                    pull(CloudFusionOrigin.TOUTIAO_SUG) { queryToutiaoAssociations(cleanPrev, isEnglish, limit) }
                    currentCoroutineContext().ensureActive()
                    pull(CloudFusionOrigin.BILIBILI_SUG) { queryBilibiliAssociations(cleanPrev, isEnglish, limit) }
                }
                CloudProvider.BAIDU -> pull(CloudFusionOrigin.BAIDU_SUGREC) {
                    queryBaiduAssociations(cleanPrev, isEnglish, limit)
                }
                CloudProvider.GOOGLE -> pull(CloudFusionOrigin.GOOGLE) {
                    queryGoogleAssociations(cleanPrev, isEnglish, limit)
                }
                CloudProvider.BING -> pull(CloudFusionOrigin.BING) {
                    queryBingAssociations(cleanPrev, isEnglish, limit)
                }
            }
            appendBoardBuckets(buckets, cleanPrev, pinyinMode = false, isEnglish = isEnglish, limit = limit, consumed = 0)
            val fused = fuseCloudCandidates(
                buckets, isEnglish, limit, associationPrefix = cleanPrev, localContinuations = localContinuations
            )
            if (anySuccess && fused.isNotEmpty()) {
                putCached(cacheKey, fused, cacheTtlMsForQuery(cleanPrev))
            }
            finishCloudList(fused, memoryKey, isEnglish, limit, "cloud_assoc", 0)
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
        phoneticVerifier: ((String, List<String>) -> Boolean)? = null,
        homophoneWeightOf: (String) -> Int = { 0 }
    ): List<RichCandidate> {
        val normalizedPy = cleanPinyin.trim().lowercase(Locale.ROOT)
        val letters = normalizedPy.filter { it in 'a'..'z' }
        val digitHot = isDigitHotwordKey(normalizedPy)
        val segmented = ShuangpinDecoder.fullySegmentedQuanpin(letters)
        val eligibleInitialism = Companion.isEligibleCloudInitialism(letters) && segmented == null
        val unsegmentedLatin = letters.length in 7..16 && segmented == null &&
            normalizedPy.all { it in 'a'..'z' } &&
            letters !in ShuangpinDecoder.validSyllables && letters != "lue" && letters != "nue"
        val eligibleByLength = letters.length >= 4 && syllableCount >= 2 &&
            normalizedPy.all { it in 'a'..'z' || it == '\'' }
        if (limit <= 0 || (!digitHot && !eligibleInitialism && !unsegmentedLatin && !eligibleByLength)) return emptyList()
        val effectiveCount = if (digitHot || eligibleInitialism || unsegmentedLatin) syllableCount.coerceAtLeast(1) else syllableCount
        val relaxPhonetics = digitHot || eligibleInitialism || unsegmentedLatin
        val normalizedQuery = queryPinyinWithDelimiter.trim().lowercase(Locale.ROOT).ifEmpty { normalizedPy }
        val memoryKey = normalizeCloudMemoryKey(normalizedPy)
        val verifyTag = if (!relaxPhonetics && phoneticVerifier != null && expectedSyllables.isNotEmpty()) "v" else "u"
        val querySyllables = if (relaxPhonetics) emptyList() else expectedSyllables
        val queryVerifier = if (relaxPhonetics) null else phoneticVerifier
        val cacheKey = "py:${provider.id}:$normalizedQuery:$syllableCount:$verifyTag"
        getCached(cacheKey)?.let { cached ->
            return finishCloudList(cached, memoryKey, isEnglish = false, limit, "cloud_pinyin", effectiveCount)
        }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (httpGetOverride == null && !isNetworkEligible(context, wifiOnly)) {
                return@withContext finishCloudList(emptyList(), memoryKey, false, limit, "cloud_pinyin", effectiveCount)
            }
            val buckets = ArrayList<Pair<CloudFusionOrigin, List<RichCandidate>>>(5)
            var anySuccess = false
            suspend fun pull(origin: CloudFusionOrigin, block: suspend () -> Pair<Boolean, List<RichCandidate>>) {
                val (ok, list) = block()
                anySuccess = anySuccess || ok
                if (list.isNotEmpty()) buckets.add(origin to list)
            }
            val suggestionSink = if (eligibleInitialism) ArrayList<String>() else null
            when (provider) {
                CloudProvider.AUTO -> {
                    pull(CloudFusionOrigin.BAIDU_SUGREC) {
                        queryBaiduCloudPinyin(
                            cleanPinyin = normalizedPy,
                            syllableCount = effectiveCount,
                            limit = limit,
                            expectedSyllables = querySyllables,
                            phoneticVerifier = queryVerifier,
                            queryText = normalizedQuery,
                            suggestionOut = suggestionSink
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    pull(CloudFusionOrigin.BAIDU_OLIME) {
                        queryBaiduOlimePinyin(
                            cleanPinyin = normalizedPy,
                            syllableCount = effectiveCount,
                            limit = limit,
                            expectedSyllables = querySyllables,
                            phoneticVerifier = queryVerifier,
                            queryText = normalizedQuery
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    pull(CloudFusionOrigin.BING) {
                        queryBingCloudPinyin(
                            cleanPinyin = normalizedPy,
                            syllableCount = effectiveCount,
                            limit = limit,
                            expectedSyllables = querySyllables,
                            phoneticVerifier = queryVerifier,
                            queryText = normalizedQuery,
                            suggestionOut = suggestionSink
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    pull(CloudFusionOrigin.GOOGLE) {
                        queryGoogleCloudPinyin(
                            queryPinyin = normalizedQuery,
                            syllableCount = effectiveCount,
                            limit = limit,
                            expectedSyllables = querySyllables,
                            phoneticVerifier = queryVerifier
                        )
                    }
                    if (eligibleInitialism) {
                        currentCoroutineContext().ensureActive()
                        pull(CloudFusionOrigin.BILIBILI_SUG) {
                            queryBilibiliInitialismPinyin(normalizedPy, limit, suggestionSink)
                        }
                        val longer = agreedLongerInitialism(suggestionSink.orEmpty(), normalizedPy)
                        if (longer != null) {
                            currentCoroutineContext().ensureActive()
                            val (ok, expanded) = queryBaiduOlimePinyin(
                                cleanPinyin = longer,
                                syllableCount = 1,
                                limit = limit,
                                queryText = longer
                            )
                            anySuccess = anySuccess || ok
                            val han = expanded.firstOrNull { cand ->
                                cand.text.any { it.code in 0x4E00..0x9FFF }
                            }
                            if (han != null) {
                                buckets.add(
                                    CloudFusionOrigin.BAIDU_OLIME to listOf(han.copy(searchAttested = true))
                                )
                            }
                        }
                    }
                }
                CloudProvider.BAIDU -> pull(CloudFusionOrigin.BAIDU_SUGREC) {
                    queryBaiduCloudPinyin(
                        cleanPinyin = normalizedPy,
                        syllableCount = effectiveCount,
                        limit = limit,
                        expectedSyllables = querySyllables,
                        phoneticVerifier = queryVerifier,
                        queryText = normalizedQuery
                    )
                }
                CloudProvider.GOOGLE -> pull(CloudFusionOrigin.GOOGLE) {
                    queryGoogleCloudPinyin(
                        queryPinyin = normalizedQuery,
                        syllableCount = effectiveCount,
                        limit = limit,
                        expectedSyllables = querySyllables,
                        phoneticVerifier = queryVerifier
                    )
                }
                CloudProvider.BING -> pull(CloudFusionOrigin.BING) {
                    queryBingCloudPinyin(
                        cleanPinyin = normalizedPy,
                        syllableCount = effectiveCount,
                        limit = limit,
                        expectedSyllables = querySyllables,
                        phoneticVerifier = queryVerifier,
                        queryText = normalizedQuery
                    )
                }
            }
            appendBoardBuckets(
                buckets,
                key = normalizedPy,
                pinyinMode = true,
                isEnglish = false,
                limit = limit,
                consumed = effectiveCount
            )
            val boardSnapshot = snapshotHotBoards()
            val exactTitles = exactBoardTitles(boardSnapshot, normalizedPy, boardSyllableOf)
            val halfTitle = dominantPrefixBoardTitle(boardSnapshot, normalizedPy, boardSyllableOf)
            val initialismTitle = if (eligibleInitialism) {
                uniqueBoardInitialism(boardSnapshot, normalizedPy, boardSyllableOf)
            } else {
                null
            }
            val pinTitles = buildList {
                addAll(exactTitles)
                if (halfTitle != null && halfTitle !in this) add(halfTitle)
                if (initialismTitle != null && initialismTitle !in this) add(initialismTitle)
            }
            val fused = preferFrequentHomophone(
                fused = pinExactBoardTitles(
                    fuseCloudCandidates(buckets, isEnglish = false, limit = limit),
                    pinTitles
                ),
                olime = buckets.firstOrNull { it.first == CloudFusionOrigin.BAIDU_OLIME }?.second.orEmpty(),
                google = buckets.firstOrNull { it.first == CloudFusionOrigin.GOOGLE }?.second.orEmpty(),
                weightOf = homophoneWeightOf
            )
            if (anySuccess && fused.isNotEmpty()) {
                putCached(cacheKey, fused, cacheTtlMsForQuery(normalizedPy))
            }
            finishCloudList(fused, memoryKey, false, limit, "cloud_pinyin", effectiveCount)
        }
    }

    private fun finishCloudList(
        network: List<RichCandidate>,
        memoryKey: String,
        isEnglish: Boolean,
        limit: Int,
        source: String,
        consumed: Int?
    ): List<RichCandidate> {
        return promoteAcceptedToTop(
            ranked = network,
            acceptedRecentFirst = adaptationMemory.acceptedTexts(memoryKey),
            isEnglish = isEnglish,
            limit = limit,
            source = source,
            consumedSyllables = consumed
        )
    }

    private fun appendBoardBuckets(
        buckets: MutableList<Pair<CloudFusionOrigin, List<RichCandidate>>>,
        key: String,
        pinyinMode: Boolean,
        isEnglish: Boolean,
        limit: Int,
        consumed: Int
    ) {
        val matches = matchingBoardQueries(snapshotHotBoards(), key, pinyinMode, boardSyllableOf)
        if (matches.isEmpty()) return
        for ((origin, pairs) in matches.groupBy { it.first }) {
            val titles = pairs.map { it.second }
            val cands = if (pinyinMode) {
                titles.mapIndexed { idx, title ->
                    RichCandidate(
                        id = "cloud_py_board_${idx}_$title",
                        text = title,
                        score = 200.0 - idx,
                        source = "cloud_pinyin",
                        caption = CandidateCaption(R.string.service_cloud),
                        consumedSyllables = consumed
                    )
                }
            } else {
                buildAssociationCandidates(titles, key, isEnglish, limit.coerceAtMost(3))
            }
            if (cands.isNotEmpty()) buckets.add(origin to cands)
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
            "图片", "官网", "下载", "免费观看", "百度百科", "是什么意思", "是什么",
            "怎么读", "招聘", "股票", "股价", "最新消息", "在线观看",
            "壁纸", "高清", "破解版", "修改器", "百度贴吧", "贴吧",
            "官方下载", "免费下载", "安装包", "完整版", "无删减", "在线播放"
        )

        private val CLOSURE_SUFFIXES = listOf(
            "是什么意思", "什么意思", "是什么", "多少钱", "攻略", "预告", "发售日", "天气", "官网", "下载", "视频", "直播"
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

        /** First letter of each syllable in an olimenew reading such as `yong'yuan'de shen`. */
        private fun syllableInitials(reading: String): String {
            val sb = StringBuilder(8)
            var start = true
            for (ch in reading) {
                if (ch == '\'' || ch == ' ' || ch == '’') {
                    start = true
                } else if (start && ch in 'a'..'z') {
                    sb.append(ch)
                    start = false
                }
            }
            return sb.toString()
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

        private val ASSOC_CLOSURES = listOf(
            "这个梗咋来的", "怎么理解", "梗的含义", "的含义", "网络用语",
            "是什么意思", "什么意思", "啥意思"
        )

        private val ASSOC_EXAMPLE_SUFFIXES = listOf("怎么造句", "是什么关联词", "是什么关系", "造句")

        private fun clipAssocClosure(tail: String): String {
            for (suffix in ASSOC_CLOSURES) {
                if (tail.endsWith(suffix) && tail.length > suffix.length) {
                    return tail.substring(0, tail.length - suffix.length).trim()
                }
            }
            return tail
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
                if (!q.startsWith(cleanPrefix, ignoreCase = true)) continue
                if (isEnglish && prefixEndsAscii && q[cleanPrefix.length].isAsciiLetter()) {
                    val tokenEnd = run {
                        var i = cleanPrefix.length
                        while (i < q.length && (q[i].isAsciiLetter() || q[i] in '0'..'9')) i++
                        i
                    }
                    val boundaryAfter = tokenEnd == q.length || q[tokenEnd] == ' ' || q[tokenEnd] == '-'
                    val completedWord = q.substring(0, tokenEnd)
                    // Short stem + one finished token: "ski" -> "skibidi". Emit the whole word.
                    // A long stem glued on without a boundary ("deepseekchat") stays a mid-token fragment.
                    if (cleanPrefix.length <= 3 && boundaryAfter && completedWord.length > cleanPrefix.length &&
                        completedWord.length in 2..20 &&
                        !hasControlOrBrokenChars(completedWord) &&
                        !looksLikeUrl(completedWord) &&
                        !isSpamTail(completedWord)
                    ) {
                        val dedupeKey = completedWord.lowercase(Locale.ROOT)
                        if (seen.add(dedupeKey)) {
                            val idx = results.size
                            results.add(
                                RichCandidate(
                                    id = "cloud_assoc_${idx}_$completedWord",
                                    text = completedWord,
                                    score = 155.0 - idx * 3.0,
                                    source = "cloud_assoc",
                                    caption = CandidateCaption(R.string.service_cloud),
                                    consumedSyllables = 0
                                )
                            )
                        }
                        if (results.size >= limit) break
                        continue
                    }
                    continue
                }
                val rawTail = trimLeadingDecorators(q.substring(cleanPrefix.length))
                val exampleTail = if (!isEnglish) {
                    ASSOC_EXAMPLE_SUFFIXES.firstOrNull { rawTail.endsWith(it) }?.let { suffix ->
                        rawTail.removeSuffix(suffix).trim()
                            .takeIf { it.length in 2..4 && it.all { ch -> isCjkCodePoint(ch.code) } }
                    }
                } else {
                    null
                }
                val tail = exampleTail ?: clipAssocClosure(rawTail)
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

                val text = if (!isEnglish && tail.none { isCjkCodePoint(it.code) } &&
                    (tail.any { it.isDigit() } || tail.any { it == ' ' })
                ) {
                    stylizeAsciiHotword(tail)
                } else {
                    tail
                }
                val dedupeKey = if (isEnglish) text.lowercase(Locale.ROOT) else text
                if (!seen.add(dedupeKey)) {
                    if (exampleTail != null) {
                        val index = results.indexOfFirst { it.text == text }
                        if (index >= 0) results[index] = results[index].copy(searchAttested = true)
                    }
                    continue
                }

                val idx = results.size
                results.add(
                    RichCandidate(
                        id = "cloud_assoc_${idx}_$text",
                        text = text,
                        score = 155.0 - idx * 3.0,
                        source = "cloud_assoc",
                        caption = CandidateCaption(R.string.service_cloud),
                        consumedSyllables = 0,
                        searchAttested = exampleTail != null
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

        internal fun sugrecQueryTexts(jsonBody: String): List<String> {
            if (jsonBody.isBlank()) return emptyList()
            return runCatching {
                val g = JSONObject(jsonBody).optJSONArray("g") ?: return@runCatching emptyList()
                val list = ArrayList<String>(g.length())
                for (i in 0 until g.length()) {
                    val q = g.optJSONObject(i)?.optString("q").orEmpty()
                    if (q.isNotEmpty()) list.add(q)
                }
                list
            }.getOrDefault(emptyList())
        }

        internal fun bingSuggestTexts(jsonBody: String): List<String> = extractBingSuggestStrings(jsonBody)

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
                val annotations = metaObj?.optJSONArray("annotation")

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
                    val reading = annotations?.optString(i).orEmpty()
                    val syllables = reading.lowercase(Locale.ROOT)
                        .split(' ', '\'', '’')
                        .filter { part -> part.isNotEmpty() && part.all { it in 'a'..'z' } }
                    out.add(
                        RichCandidate(
                            id = "cloud_py_${idx}_$word",
                            text = word,
                            score = 205.0 - idx * 3.5,
                            source = "cloud_pinyin",
                            caption = CandidateCaption(R.string.service_cloud),
                            consumedSyllables = consumed,
                            matchedSyllables = syllables.ifEmpty { null }
                        )
                    )
                    if (out.size >= limit) break
                }
                out
            }.getOrDefault(emptyList())
        }

        private fun looseHotwordPhrase(raw: String): String? {
            val sb = StringBuilder()
            var i = 0
            var cjk = 0
            while (i < raw.length && cjk < 8) {
                val cp = raw.codePointAt(i)
                if (!isCjkCodePoint(cp)) break
                sb.appendCodePoint(cp)
                cjk++
                i += Character.charCount(cp)
            }
            if (cjk == 0) return null
            if (i < raw.length && raw[i].isAsciiLetter() && !raw[i].isDigit()) {
                var j = i
                while (j < raw.length && j - i < 2 && raw[j].isAsciiLetter()) j++
                val suffix = raw.substring(i, j)
                val fold = suffix.lowercase(Locale.ROOT)
                if (fold.length in 1..2 && fold.all { it in "bcdfghjklmnpqrstvwxyz" }) {
                    sb.append(suffix.uppercase(Locale.ROOT))
                    i = j
                }
            }
            if (i < raw.length && (raw[i].isAsciiLetter() || raw[i].isDigit())) {
                val start = i
                var j = i
                while (j < raw.length && j - start < 10 && (raw[j].isAsciiAlnum() || raw[j] == '+')) j++
                val suffix = raw.substring(start, j)
                if (suffix.any { it in '0'..'9' } && !isSpamTail(suffix)) sb.append(suffix)
            }
            val phrase = sb.toString()
            if (phrase.codePointCount(0, phrase.length) !in 1..16 || isSpamTail(phrase)) return null
            return phrase
        }

        private fun leadingPhraseForEcho(raw: String): String? {
            val sb = StringBuilder()
            var i = 0
            var cjk = 0
            while (i < raw.length && sb.length < 16) {
                val cp = raw.codePointAt(i)
                if (isCjkCodePoint(cp)) {
                    sb.appendCodePoint(cp)
                    cjk++
                    i += Character.charCount(cp)
                } else if (cjk > 0 && (raw[i].isAsciiLetter() || raw[i].isDigit() || raw[i] == '+')) {
                    var j = i
                    while (j < raw.length && j - i < 8 && (raw[j].isAsciiAlnum() || raw[j] == '+')) {
                        sb.append(raw[j])
                        j++
                    }
                    break
                } else {
                    break
                }
            }
            val phrase = sb.toString()
            if (cjk <= 0 || phrase.codePointCount(0, phrase.length) !in 1..12) return null
            return if (isSpamTail(phrase)) null else phrase
        }

        internal fun extractLeadingCjkPhraseOfLength(
            rawQuery: String,
            syllableCount: Int,
            cleanPinyin: String = ""
        ): String? {
            if (syllableCount <= 0) return null
            var q = rawQuery.trim()
            if (q.isEmpty() || hasControlOrBrokenChars(q) || looksLikeUrl(q)) return null

            // Echo prefix: "yyds 永远的神", "dbq 对不起", "u1s1 有一说一".
            val echoKey = cleanPinyin.lowercase(Locale.ROOT)
            val echoAbbrev = echoKey.isNotEmpty() && (
                isEligibleCloudInitialism(echoKey.filter { it in 'a'..'z' }) || echoKey.any { it.isDigit() }
                )
            if (echoAbbrev && q.length > cleanPinyin.length && q.startsWith(cleanPinyin, ignoreCase = true)) {
                val sep = q[cleanPinyin.length]
                val sepIsCjk = isCjkCodePoint(sep.code)
                val digitKeyFollowedByHan = echoKey.any { it.isDigit() } && sepIsCjk
                if (!digitKeyFollowedByHan &&
                    (sep == ' ' || sep == '：' || sep == ':' || sep == '-' || sepIsCjk)
                ) {
                    val stripped = if (sepIsCjk) {
                        q.substring(cleanPinyin.length).trim()
                    } else {
                        trimLeadingDecorators(q.substring(cleanPinyin.length))
                    }
                    if (stripped.isNotEmpty() && containsCjk(stripped) && !isSpamTail(stripped)) {
                        val phrase = leadingPhraseForEcho(stripped)
                        if (phrase != null) return phrase
                    }
                }
            }

            // Leading ASCII or digit+letter brand token (e.g. "iPhone16", "5G", "RTX5090")
            if (q[0].isAsciiLetter() || q[0].isDigit()) {
                var endAlnum = 0
                while (endAlnum < q.length && endAlnum < 16 && (q[endAlnum].isAsciiAlnum() || q[endAlnum] == '+')) {
                    endAlnum++
                }
                val minLen = if (q[0].isDigit()) 2 else 3
                if (endAlnum >= minLen) {
                    val token = q.substring(0, endAlnum)
                    val hasDigit = token.any { it in '0'..'9' }
                    val hasLetter = token.any { it.isAsciiLetter() }
                    val cleanKey = cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
                    val tokenFold = token.lowercase(Locale.ROOT)
                    val prefixMatches = if (cleanKey.isNotEmpty()) {
                        tokenFold.startsWith(cleanKey) || cleanKey.startsWith(tokenFold)
                    } else {
                        token.length >= syllableCount
                    }
                    if (hasDigit && hasLetter && prefixMatches && !isSpamTail(token)) {
                        return fitHotwordSurface(token, cleanPinyin)
                    }
                    val keyFold = cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
                    if (!hasDigit && hasLetter && keyFold.isNotEmpty() &&
                        token.lowercase(Locale.ROOT) == keyFold && !isSpamTail(token)
                    ) {
                        if (endAlnum < q.length) {
                            val rest = q.substring(endAlnum).trim()
                            if (rest.isNotEmpty() && isCjkCodePoint(rest.codePointAt(0))) {
                                val phrase = looseHotwordPhrase(rest) ?: leadingPhraseForEcho(rest)
                                if (phrase != null) return phrase
                            }
                        }
                        return fitHotwordSurface(token, cleanPinyin)
                    }
                }
                return null
            }

            val keyHasDigit = cleanPinyin.any { it.isDigit() }
            val abbrevLetters = cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            val abbrev = !keyHasDigit && isEligibleCloudInitialism(abbrevLetters) &&
                abbrevLetters !in ShuangpinDecoder.validSyllables &&
                abbrevLetters != "lue" && abbrevLetters != "nue"
            if (keyHasDigit || abbrev) {
                val loose = looseHotwordPhrase(q)
                if (loose != null) return fitHotwordSurface(loose, cleanPinyin)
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
                        val mixed = fitHotwordSurface(sb.toString() + modelSuffix, cleanPinyin)
                        return if (isSpamTail(mixed)) null else mixed
                    }
                }
            }

            if (cjkCount != syllableCount) return null
            if (i < q.length && isCjkCodePoint(q.codePointAt(i))) {
                val rest = q.substring(i)
                if (CLOSURE_SUFFIXES.none { rest.startsWith(it) }) return null
            }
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
                        caption = CandidateCaption(R.string.service_cloud),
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
            val built = buildPinyinCandidatesFromQueries(
                queries = queries,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            val hits = ArrayList<SearchAttestation>()
            for (q in queries) {
                val hit = searchAttestation(q, syllableCount, cleanPinyin) ?: continue
                if (phoneticVerifier != null && expectedSyllables.isNotEmpty() &&
                    !verifyCandidatePhonetics(hit.surface, expectedSyllables, phoneticVerifier)
                ) {
                    continue
                }
                hits.add(hit)
            }
            val erSurfaces = hits.filter { it.viaEr }.map { it.surface }.distinct()
            val sole = if (erSurfaces.size == 1) {
                erSurfaces.single()
            } else {
                val counts = HashMap<String, Int>()
                for (hit in hits) counts[hit.surface] = (counts[hit.surface] ?: 0) + 1
                val topCount = counts.values.maxOrNull() ?: 0
                val winners = counts.filterValues { it == topCount }.keys
                if (winners.size == 1) winners.single() else null
            }
            if (sole == null) return built
            val bareKey = cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
            val soleIsBareKey = sole.equals(bareKey, ignoreCase = true) &&
                sole.none { isCjkCodePoint(it.code) }
            if (soleIsBareKey && built.any { cand -> cand.text.any { isCjkCodePoint(it.code) } }) {
                return built
            }
            val surface = if (soleIsBareKey) fitHotwordSurface(sole, cleanPinyin) else sole
            val merged = ArrayList<RichCandidate>(limit)
            val seen = HashSet<String>()
            seen.add(surface.lowercase(Locale.ROOT))
            val existing = built.find { it.text.equals(surface, ignoreCase = true) }
            val crossSource = hits.any { it.surface == sole && it.definitionTail }
            merged.add((existing?.copy(text = surface) ?: RichCandidate(
                id = "cloud_py_hot_$surface",
                text = surface,
                score = 210.0,
                source = "cloud_pinyin",
                caption = CandidateCaption(R.string.service_cloud),
                consumedSyllables = syllableCount
            )).copy(searchAttested = crossSource))
            for (cand in built) {
                if (merged.size >= limit) break
                if (seen.add(cand.text.lowercase(Locale.ROOT))) merged.add(cand)
            }
            return merged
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
                        caption = CandidateCaption(R.string.service_cloud_kanji),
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

        internal fun parseBaiduOlimePinyin(
            jsonBody: String,
            cleanPinyin: String,
            syllableCount: Int,
            limit: Int = 5,
            expectedSyllables: List<String> = emptyList(),
            phoneticVerifier: ((String, List<String>) -> Boolean)? = null
        ): List<RichCandidate> {
            if (jsonBody.isBlank() || syllableCount <= 0 || limit <= 0) return emptyList()
            val hits = parseBaiduOlimeHits(jsonBody)
            if (hits.isEmpty()) return emptyList()
            val queryLetters = cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            // Quanpin drops a hit whose reading is unrelated (啊 / a must not answer xi'an).
            // An initialism keeps a hit when the reading's syllable initials are the key
            // (yyds ← yong'yuan'de shen) and still drops a pinyin guess (iphone ↛ pi'jin'e).
            val initialism = syllableCount == 1 &&
                isEligibleCloudInitialism(queryLetters) &&
                queryLetters !in ShuangpinDecoder.validSyllables &&
                queryLetters != "lue" && queryLetters != "nue"
            val queries = ArrayList<String>(hits.size)
            if (initialism) {
                fun matches(hit: OlimeHit): Boolean {
                    val reading = hit.pinyin.lowercase(Locale.ROOT)
                    if (reading.none { it in 'a'..'z' }) return true
                    val letters = reading.filter { it in 'a'..'z' }
                    return letters == queryLetters || syllableInitials(reading) == queryLetters
                }
                if (hits.any { matches(it) }) {
                    var passedMatch = false
                    for (hit in hits) {
                        val match = matches(hit)
                        if (match) passedMatch = true
                        if (match || !passedMatch) queries.add(hit.word)
                    }
                }
            } else {
                for (hit in hits) {
                    val letters = hit.pinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                    val keep = letters.isEmpty() || queryLetters.isEmpty() ||
                        letters == queryLetters || queryLetters.startsWith(letters) || letters.startsWith(queryLetters)
                    if (keep) queries.add(hit.word)
                }
            }
            val built = buildPinyinCandidatesFromQueries(
                queries = queries,
                syllableCount = syllableCount,
                limit = limit,
                expectedSyllables = expectedSyllables,
                phoneticVerifier = phoneticVerifier,
                cleanPinyin = cleanPinyin
            )
            if (built.isEmpty()) return built
            val syllablesByWord = HashMap<String, List<String>>(hits.size)
            for (hit in hits) {
                if (hit.word in syllablesByWord) continue
                val syllables = hit.pinyin.lowercase(Locale.ROOT)
                    .split('\'', ' ', '’')
                    .filter { part -> part.isNotEmpty() && part.all { it in 'a'..'z' } }
                if (syllables.isNotEmpty()) syllablesByWord[hit.word] = syllables
            }
            return built.map { cand ->
                val syllables = syllablesByWord[cand.text] ?: return@map cand
                cand.copy(matchedSyllables = syllables)
            }
        }

        internal fun parseToutiaoSearchSugAssociations(
            jsonBody: String,
            prefix: String,
            isEnglish: Boolean,
            limit: Int = 8
        ): List<RichCandidate> = buildAssociationCandidates(
            rawQueries = parseToutiaoSugKeywords(jsonBody),
            prefix = prefix,
            isEnglish = isEnglish,
            limit = limit
        )

        internal fun parseBilibiliSuggestAssociations(
            jsonBody: String,
            prefix: String,
            isEnglish: Boolean,
            limit: Int = 8
        ): List<RichCandidate> = buildAssociationCandidates(
            rawQueries = parseBilibiliSuggestValues(jsonBody),
            prefix = prefix,
            isEnglish = isEnglish,
            limit = limit
        )
    }
}
