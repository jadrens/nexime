package dev.nexime.ime

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CloudSuggestionAndPlaceNamesTest {

    private val dummyContext = ContextWrapper(null)

    // ==================== 1. Baidu Sugrec Associations ====================

    @Test
    fun `parseBaiduSugrecAssociations extracts clean Chinese phrases and filters SEO spam`() {
        val json = """
            {
              "q": "黑神话",
              "p": false,
              "g": [
                {"type": "sug", "q": "黑神话悟空"},
                {"type": "sug", "q": "黑神话：悟空"},
                {"type": "sug", "q": "黑神话图片"},
                {"type": "sug", "q": "黑神话百度百科"},
                {"type": "sug", "q": "黑神话官网"},
                {"type": "sug", "q": "黑神话下载"},
                {"type": "sug", "q": "黑神话免费观看"},
                {"type": "sug", "q": "黑神话修改器"},
                {"type": "sug", "q": "黑神话钟馗"},
                {"type": "sug", "q": "黑神话https://example.com"},
                {"type": "sug", "q": "黑神话这是一个超过八个字的非常长的联想句子"},
                {"type": "sug", "q": "黑神话攻略"}
              ]
            }
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = json,
            prefix = "黑神话",
            isEnglish = false,
            limit = 8
        )

        assertEquals(listOf("悟空", "钟馗", "攻略"), cands.map { it.text })
        val first = cands.first()
        assertEquals("cloud_assoc", first.source)
        assertEquals(R.string.service_cloud, first.caption?.resourceId)
        assertEquals(0, first.consumedSyllables)
        assertEquals(155.0, first.score, 0.01)
        assertEquals(152.0, cands[1].score, 0.01)
    }

    @Test
    fun `parseBaiduSugrecAssociations handles place-name transit queries like Daxing Airport`() {
        val json = """
            {
              "q": "大兴机场",
              "g": [
                {"q": "大兴机场地铁时间表"},
                {"q": "大兴机场线"},
                {"q": "大兴机场图片"},
                {"q": "大兴机场值机时间"},
                {"q": "大兴机场百度百科"}
              ]
            }
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = json,
            prefix = "大兴机场",
            isEnglish = false,
            limit = 8
        )

        assertEquals(listOf("地铁时间表", "线", "值机时间"), cands.map { it.text })
        assertTrue(cands.all { it.source == "cloud_assoc" && it.caption?.resourceId == R.string.service_cloud })
    }

    @Test
    fun `parseBaiduSugrecAssociations supports English prefix with CJK or English tails`() {
        val json = """
            {
              "q": "deepseek",
              "g": [
                {"q": "deepseek网页版"},
                {"q": "DeepSeek R1"},
                {"q": "deepseek r1"},
                {"q": "deepseek官网"},
                {"q": "deepseek app"},
                {"q": "deepseek wiki"},
                {"q": "deepseekchat"},
                {"q": "deepseek api"}
              ]
            }
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = json,
            prefix = "deepseek",
            isEnglish = true,
            limit = 8
        )

        // "deepseekchat" stays dropped (glued mid-token on a long stem). "app" and "wiki" are gold tails.
        assertEquals(listOf("网页版", "R1", "app", "wiki", "api"), cands.map { it.text })
    }

    // ==================== 2. Google & Bing Suggest Associations ====================

    @Test
    fun `parseGoogleSuggestAssociations parses Chinese and English suggestions cleanly`() {
        val zhJson = """
            ["虹桥枢纽", ["虹桥枢纽交通中心", "虹桥枢纽图片", "虹桥枢纽停车场", "虹桥枢纽百度百科", "虹桥枢纽地铁"]]
        """.trimIndent()
        val zhCands = CloudSuggestionEngine.parseGoogleSuggestAssociations(
            jsonBody = zhJson,
            prefix = "虹桥枢纽",
            isEnglish = false,
            limit = 6
        )
        assertEquals(listOf("交通中心", "停车场", "地铁"), zhCands.map { it.text })
        assertTrue(zhCands.all { it.source == "cloud_assoc" && it.caption?.resourceId == R.string.service_cloud && it.consumedSyllables == 0 })

        val enJson = """
            ["artificial", ["artificial intelligence", "artificial neural network tutorial guide", "artificial wiki", "artificial flowers"]]
        """.trimIndent()
        val enCands = CloudSuggestionEngine.parseGoogleSuggestAssociations(
            jsonBody = enJson,
            prefix = "artificial",
            isEnglish = true,
            limit = 6
        )
        assertEquals(listOf("intelligence", "wiki", "flowers"), enCands.map { it.text })
    }

    @Test
    fun `parseBingSuggestAssociations handles raw JSON and optional JSONP wrapper`() {
        val bingJson = """
            {
              "AS": {
                "Query": "中关村",
                "FullResults": 1,
                "Results": [
                  {
                    "Type": "AS",
                    "Suggests": [
                      {"Txt": "中关村软件园"},
                      {"Txt": "中关村地铁站"},
                      {"Txt": "中关村图片"},
                      {"Txt": "中关村百度百科"},
                      {"Txt": "中关村在线"}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val zhCands = CloudSuggestionEngine.parseBingSuggestAssociations(
            jsonBody = bingJson,
            prefix = "中关村",
            isEnglish = false,
            limit = 6
        )
        assertEquals(listOf("软件园", "地铁站", "在线"), zhCands.map { it.text })

        val bingJsonp = """
            if(typeof cb==='function')cb({"AS":{"Results":[{"Suggests":[{"Txt":"machine learning"},{"Txt":"machine vision"},{"Txt":"machine wiki"}]}]}});
        """.trimIndent()
        val enCands = CloudSuggestionEngine.parseBingSuggestAssociations(
            jsonBody = bingJsonp,
            prefix = "machine",
            isEnglish = true,
            limit = 6
        )
        assertEquals(listOf("learning", "vision", "wiki"), enCands.map { it.text })
    }

    // ==================== 3. Cloud Pinyin Parsers ====================

    @Test
    fun `parseGoogleInputToolsPinyin parses full and partial matches with consumedSyllables`() {
        val json = """
            [
              "SUCCESS",
              [
                [
                  "heishenhuawukong",
                  ["黑神话悟空", "黑神话悟空的", "heishenhuawukong", "黑神话"],
                  [],
                  {"matched_length": [16, 16, 16, 10]}
                ]
              ]
            ]
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseGoogleInputToolsPinyin(
            jsonBody = json,
            cleanPinyin = "heishenhuawukong",
            totalSpans = 5,
            limit = 5
        )

        assertEquals(listOf("黑神话悟空", "黑神话悟空的", "黑神话"), cands.map { it.text })
        assertEquals(5, cands[0].consumedSyllables)
        assertEquals("cloud_pinyin", cands[0].source)
        assertEquals(R.string.service_cloud, cands[0].caption?.resourceId)
        assertEquals(205.0, cands[0].score, 0.01)
        assertEquals(3, cands[2].consumedSyllables)
    }

    @Test
    fun `parseBaiduSugrecPinyin extracts exact syllableCount CJK phrase prefixes`() {
        val json = """
            {
              "q": "heishenhuawukong",
              "g": [
                {"q": "黑神话悟空销量"},
                {"q": "黑神话：悟空攻略"},
                {"q": "黑神话悟空"},
                {"q": "heishenhuawukong"},
                {"q": "黑神话钟馗预告"}
              ]
            }
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = json,
            syllableCount = 5,
            limit = 4
        )

        assertEquals(listOf("黑神话悟空", "黑神话钟馗"), cands.map { it.text })
        assertTrue(cands.all { it.source == "cloud_pinyin" && it.caption?.resourceId == R.string.service_cloud && it.consumedSyllables == 5 })
    }

    // ==================== 4. LRU Cache & TTL Expiry ====================

    @Test
    fun `CloudSuggestionEngine caches results until 10-minute TTL expires and clears on clearCache`() = runBlocking {
        var fakeNow = 1_000_000L
        val httpCalls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(
            nowMs = { fakeNow },
            httpGetOverride = { _ ->
                httpCalls.incrementAndGet()
                CloudSuggestionEngine.HttpFetchOutcome.Success(
                    """{"q":"黑神话","g":[{"q":"黑神话悟空"},{"q":"黑神话攻略"}]}"""
                )
            }
        )

        // First call hits HTTP
        val r1 = engine.fetchOnlineNextWordAssociations(
            context = dummyContext,
            prevWord = "黑神话",
            isEnglish = false,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals(listOf("悟空", "攻略"), r1.map { it.text })
        assertEquals(1, httpCalls.get())
        assertNotNull(engine.getCachedForTest("assoc:baidu:zh:黑神话"))

        // Second call within TTL hits LRU cache (zero HTTP)
        fakeNow += 60_000L
        val r2 = engine.fetchOnlineNextWordAssociations(
            context = dummyContext,
            prevWord = "黑神话",
            isEnglish = false,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals(listOf("悟空", "攻略"), r2.map { it.text })
        assertEquals(1, httpCalls.get())

        // Advance past 10-minute TTL -> cache expires and re-fetches
        fakeNow += CloudSuggestionEngine.CACHE_TTL_MS + 1L
        val r3 = engine.fetchOnlineNextWordAssociations(
            context = dummyContext,
            prevWord = "黑神话",
            isEnglish = false,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals(listOf("悟空", "攻略"), r3.map { it.text })
        assertEquals(2, httpCalls.get())

        // clearCache() evicts cached entries immediately
        engine.clearCache()
        assertNull(engine.getCachedForTest("assoc:baidu:zh:黑神话"))
    }

    // ==================== 5. Per-Host Circuit Breaker & Auto Failover ====================

    @Test
    fun `CloudSuggestionEngine trips host circuit after 2 consecutive failures and fails over cleanly for 5 minutes`() = runBlocking {
        var fakeNow = 5_000_000L
        val baiduCalls = AtomicInteger(0)
        val googleCalls = AtomicInteger(0)
        var baiduHealthy = false

        val engine = CloudSuggestionEngine(
            nowMs = { fakeNow },
            httpGetOverride = { url ->
                when {
                    url.contains("www.baidu.com") -> {
                        baiduCalls.incrementAndGet()
                        if (baiduHealthy) {
                            CloudSuggestionEngine.HttpFetchOutcome.Success(
                                """{"g":[{"q":"黑神话悟空销量"}]}"""
                            )
                        } else {
                            CloudSuggestionEngine.HttpFetchOutcome.Failure
                        }
                    }
                    url.contains("inputtools.google.com") -> {
                        googleCalls.incrementAndGet()
                        val py = if (url.contains("daxingjichang")) "大兴机场" else "黑神话悟空"
                        val mLen = when {
                            url.contains("daxingjichang") -> 13
                            url.contains("heishenhuazhongkui") -> 18
                            else -> 16
                        }
                        CloudSuggestionEngine.HttpFetchOutcome.Success(
                            """["SUCCESS",[["py",["$py"],[],{"matched_length":[$mLen]}]]]"""
                        )
                    }
                    else -> CloudSuggestionEngine.HttpFetchOutcome.Failure
                }
            }
        )

        // Call 1: Baidu fails (1/2) -> circuit still closed -> AUTO falls back through Bing to Google
        val c1 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals(listOf("黑神话悟空"), c1.map { it.text })
        assertEquals(1, baiduCalls.get())
        assertEquals(1, googleCalls.get())
        assertFalse(engine.isHostCircuitOpen("www.baidu.com"))

        // Call 2 (different pinyin): Baidu fails (2/2) -> circuit OPENS for 5 minutes!
        val c2 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "daxingjichang",
            syllableCount = 4,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals(2, baiduCalls.get())
        assertEquals(2, googleCalls.get())
        assertTrue(engine.isHostCircuitOpen("www.baidu.com"))
        assertEquals(listOf("大兴机场"), c2.map { it.text })

        // Call 3 (within 5-minute TTL): Baidu is SKIPPED completely (baiduCalls stays 2)!
        fakeNow += 60_000L
        val c3 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuazhongkui",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals(2, baiduCalls.get()) // ZERO new Baidu attempts while circuit open!
        assertEquals(3, googleCalls.get())
        assertEquals(listOf("黑神话悟空"), c3.map { it.text })

        // Advance past 5-minute circuit TTL -> Baidu recovers and resets breaker!
        fakeNow += CloudSuggestionEngine.CIRCUIT_BREAKER_TTL_MS + 1L
        assertFalse(engine.isHostCircuitOpen("www.baidu.com"))
        baiduHealthy = true
        val c4 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        engine.clearCache()
        val c5 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals(listOf("黑神话悟空"), c4.map { it.text })
        assertEquals(listOf("黑神话悟空"), c5.map { it.text })
        assertEquals(3, baiduCalls.get())
        assertFalse(engine.isHostCircuitOpen("www.baidu.com"))
    }

    // ==================== 6. Provider Normalization & Pref Constants ====================

    @Test
    fun `CloudProvider fromId normalizes known and fallback ids`() {
        assertEquals(CloudProvider.AUTO, CloudProvider.fromId(null))
        assertEquals(CloudProvider.AUTO, CloudProvider.fromId("unknown"))
        assertEquals(CloudProvider.BAIDU, CloudProvider.fromId("baidu"))
        assertEquals(CloudProvider.GOOGLE, CloudProvider.fromId("GOOGLE"))
        assertEquals(CloudProvider.BING, CloudProvider.fromId("bing"))
        assertEquals("cloud_suggestions_enabled", PREF_CLOUD_SUGGESTIONS_ENABLED)
        assertEquals("cloud_provider", PREF_CLOUD_PROVIDER)
        assertEquals("cloud_wifi_only", PREF_CLOUD_WIFI_ONLY)
    }
}
