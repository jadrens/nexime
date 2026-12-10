package dev.nexime.ime

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fixture coverage for the scored hotword gaps. No live HTTP.
 */
class HotwordFusionAndBoardsTest {

    private val dummyContext = ContextWrapper(null)

    private fun quanpinPlan(
        raw: String,
        syllables: List<String> = listOf(raw),
        privacy: Boolean = false,
        english: Boolean = false,
        utility: Boolean = false,
        schemaId: String = "quanpin"
    ): CloudPinyinQueryPlan? = planCloudPinyinQuery(
        rawInput = raw,
        expandedCleanPinyin = raw.lowercase().filter { it in 'a'..'z' },
        expandedSyllables = syllables,
        schemaId = schemaId,
        privacyHardened = privacy,
        englishMode = english,
        utilityMode = utility,
        auxFilter = null,
        rawContainsApostrophe = raw.contains('\''),
        isShuangpinSchema = false
    )

    @Test
    fun `digit and mixed keys are scheduled and reach cloud pinyin`() = runBlocking {
        assertTrue(quanpinPlan("iphone16") != null)
        assertTrue(quanpinPlan("xiaomisu7") != null)
        assertTrue(quanpinPlan("vwo50") != null)
        assertTrue(quanpinPlan("5g") != null)
        assertTrue(quanpinPlan("u1s1") != null)
        assertTrue(quanpinPlan("huaweimate70") != null)
        assertTrue(quanpinPlan("rtx5090") != null)

        val calls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            calls.incrementAndGet()
            val key = when {
                url.contains("5g") -> "5G"
                url.contains("xiaomisu7") -> "小米SU7"
                url.contains("u1s1") -> "u1s1 有一说一"
                else -> "iPhone16"
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success("""{"g":[{"q":"$key"}]}""")
        })
        val fiveG = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "5g",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        val su7 = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "xiaomisu7",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        val echo = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "u1s1",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals(listOf("5G"), fiveG.map { it.text })
        assertEquals(listOf("小米SU7"), su7.map { it.text })
        assertEquals(listOf("有一说一"), echo.map { it.text })
        assertEquals(3, calls.get())
    }

    @Test
    fun `length-3 initialisms that are not a syllable query and hao shi huan stay silent`() = runBlocking {
        for (key in listOf("dbq", "pyq", "xdm", "gkd", "kdl", "yyd", "cxk", "fgo")) {
            val plan = quanpinPlan(key, syllables = listOf(key))
            assertTrue("$key should query", plan != null)
        }
        assertNull(quanpinPlan("hao", listOf("hao")))
        assertNull(quanpinPlan("shi", listOf("shi")))
        assertNull(quanpinPlan("huan", listOf("huan")))

        val calls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(httpGetOverride = {
            calls.incrementAndGet()
            CloudSuggestionEngine.HttpFetchOutcome.Success("""{"g":[{"q":"对不起"}]}""")
        })
        val dbq = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "dbq",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        val hao = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "hao",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals(listOf("对不起"), dbq.map { it.text })
        assertTrue(hao.isEmpty())
        assertEquals(1, calls.get())
    }

    @Test
    fun `short english stem keeps the whole word and a glued long stem stays dropped`() {
        val slang = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"skibidi"}]}""",
            prefix = "ski",
            isEnglish = true,
            limit = 8
        )
        assertEquals(listOf("skibidi"), slang.map { it.text })
        val delulu = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"delulu"}]}""",
            prefix = "de",
            isEnglish = true,
            limit = 8
        )
        assertEquals(listOf("delulu"), delulu.map { it.text })

        val deepseek = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"deepseekchat"},{"q":"deepseek app"}]}""",
            prefix = "deepseek",
            isEnglish = true,
            limit = 8
        )
        assertEquals(listOf("app"), deepseek.map { it.text })
    }

    @Test
    fun `five gold tails stay and the other junk tokens still drop`() {
        val json = """
            {"g":[
              {"q":"测app"},{"q":"测wiki"},{"q":"测视频"},{"q":"测百科"},{"q":"测登录"},
              {"q":"测下载"},{"q":"测官网"},{"q":"测破解版"},{"q":"测百度百科"},{"q":"测图片"},
              {"q":"测这是一个超过八个字的非常长的联想句子"}
            ]}
        """.trimIndent()
        val cands = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = json,
            prefix = "测",
            isEnglish = false,
            limit = 8
        )
        assertEquals(listOf("app", "wiki", "视频", "百科", "登录"), cands.map { it.text })
    }

    @Test
    fun `hotword keys expire before nine minutes and a long pinyin key does not`() = runBlocking {
        var now = 1_000_000L
        val calls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(
            nowMs = { now },
            httpGetOverride = {
                calls.incrementAndGet()
                CloudSuggestionEngine.HttpFetchOutcome.Success(
                    """["SUCCESS",[["py",["词"],[],{"matched_length":[16]}]]]"""
                )
            }
        )
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "kemusan",
            syllableCount = 3,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false
        )
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false
        )
        assertEquals(2, calls.get())

        now += 90_000L
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false
        )
        assertEquals(2, calls.get())

        now += 360_000L
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false
        )
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "kemusan",
            syllableCount = 3,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false
        )
        assertEquals(3, calls.get())
        assertTrue(cacheTtlMsForQuery("shuilingling") < 9 * 60_000L)
        assertTrue(cacheTtlMsForQuery("banwei") == HOTWORD_CACHE_TTL_MS)
        assertEquals(CloudSuggestionEngine.CACHE_TTL_MS, cacheTtlMsForQuery("heishenhuawukong"))
    }

    @Test
    fun `empty success on a hotword key is not cached`() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(httpGetOverride = {
            calls.incrementAndGet()
            CloudSuggestionEngine.HttpFetchOutcome.Success("""{"g":[]}""")
        })
        val first = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "banwei",
            syllableCount = 2,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        val second = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "banwei",
            syllableCount = 2,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertTrue(first.isEmpty())
        assertTrue(second.isEmpty())
        assertEquals(2, calls.get())
        assertNull(engine.getCachedForTest("py:baidu:banwei:2:u"))
    }

    @Test
    fun `accepted cloud candidate becomes top-1 and privacy does not record`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = {
            CloudSuggestionEngine.HttpFetchOutcome.Success(
                """{"g":[{"q":"悟空"},{"q":"钟馗"}]}"""
            )
        })
        val before = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "wukong",
            syllableCount = 2,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals("悟空", before.first().text)
        engine.recordAcceptedCloudCandidate("wukong", "钟馗", privacyHardened = false)
        val after = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "wukong",
            syllableCount = 2,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals("钟馗", after.first().text)

        val privateEngine = CloudSuggestionEngine(httpGetOverride = {
            CloudSuggestionEngine.HttpFetchOutcome.Success("""{"g":[{"q":"悟空"},{"q":"钟馗"}]}""")
        })
        privateEngine.recordAcceptedCloudCandidate("wukong", "钟馗", privacyHardened = true)
        val kept = privateEngine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "wukong",
            syllableCount = 2,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals("悟空", kept.first().text)
    }

    @Test
    fun `a full reading accept is remembered under its syllable initials`() = runBlocking {
        assertEquals(
            listOf("kedaole", "kdl"),
            acceptanceMemoryKeys("kedaole", listOf("ke", "dao", "le"))
        )
        assertEquals(listOf("jiyu"), acceptanceMemoryKeys("jiyu", listOf("ji", "yu")))
        assertEquals(
            listOf("yongyuandeshen", "yyds"),
            acceptanceMemoryKeys("yong'yuan'de'shen", listOf("yong", "yuan", "de", "shen"))
        )
        val body = """{"g":[{"q":"看到了"}]}"""
        val engine = CloudSuggestionEngine(httpGetOverride = {
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        engine.recordAcceptedCloudReading(
            key = "kedaole",
            text = "磕到了",
            syllables = listOf("ke", "dao", "le"),
            privacyHardened = false
        )
        val fetched = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "kdl",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals("磕到了", fetched.first().text)

        val privateEngine = CloudSuggestionEngine(httpGetOverride = {
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        privateEngine.recordAcceptedCloudReading(
            key = "kedaole",
            text = "磕到了",
            syllables = listOf("ke", "dao", "le"),
            privacyHardened = true
        )
        val kept = privateEngine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "kdl",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertTrue(kept.none { it.text == "磕到了" })
    }

    @Test
    fun `accepted text outranks a two-source agreement`() {
        val agreed = RichCandidate(
            id = "a",
            text = "悟空",
            comment = "云",
            score = 10.0,
            source = "cloud_pinyin",
            consumedSyllables = 2
        )
        val single = RichCandidate(
            id = "b",
            text = "钟馗",
            comment = "云",
            score = 9.0,
            source = "cloud_pinyin",
            consumedSyllables = 2
        )
        val fused = fuseCloudCandidates(
            buckets = listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(agreed, single),
                CloudFusionOrigin.BING to listOf(agreed)
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("悟空", fused.first().text)
        val promoted = promoteAcceptedToTop(
            ranked = fused,
            acceptedRecentFirst = listOf("钟馗"),
            isEnglish = false,
            limit = 4,
            source = "cloud_pinyin",
            consumedSyllables = 2
        )
        assertEquals("钟馗", promoted.first().text)
    }

    @Test
    fun `AUTO pinyin asks every host and forwards the syllable delimiter`() = runBlocking {
        val urls = ArrayList<String>()
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            urls.add(url)
            CloudSuggestionEngine.HttpFetchOutcome.Success(
                """["SUCCESS",[["py",["甲"],[],{"matched_length":[4]}]]]"""
            )
        })
        engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "xian",
            syllableCount = 2,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            queryPinyinWithDelimiter = "xi'an"
        )
        assertEquals(4, urls.size)
        assertTrue(urls.any { it.contains("www.baidu.com/sugrec") })
        assertTrue(urls.any { it.contains("olimenew.baidu.com") })
        assertTrue(urls.any { it.contains("api.bing.com") })
        assertTrue(urls.any { it.contains("inputtools.google.com") })
        assertTrue(urls.all { it.contains("xi%27an") || it.contains("xi'an") })
    }

    @Test
    fun `nonempty sugrec does not drop olime bing or google`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = when {
                url.contains("olimenew.baidu.com") ->
                    """{"status":"T","errno":"0","result":[[["一二三四五",5,{"pinyin":"heishenhuawukong","type":"IMEDICT"}]]]}"""
                url.contains("api.bing.com") ->
                    """{"AS":{"Results":[{"Suggests":[{"Txt":"六七八九十"}]}]}}"""
                url.contains("inputtools.google.com") ->
                    """["SUCCESS",[["py",["甲乙丙丁戊"],[],{"matched_length":[16]}]]]"""
                else -> """{"g":[{"q":"黑神话悟空"}]}"""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            limit = 5
        )
        val texts = fused.map { it.text }.toSet()
        assertTrue(texts.contains("黑神话悟空"))
        assertTrue(texts.contains("一二三四五"))
        assertTrue(texts.contains("六七八九十"))
        assertTrue(texts.contains("甲乙丙丁戊"))
    }

    @Test
    fun `wubi and chiboard schedule real pinyin and a short code stays local`() {
        val wubi = planCloudPinyinQuery(
            rawInput = "heishenhuawukong",
            expandedCleanPinyin = "heishenhuawukong",
            expandedSyllables = listOf("heishenhuawukong"),
            schemaId = "wubi86",
            privacyHardened = false,
            englishMode = false,
            utilityMode = false,
            auxFilter = null,
            rawContainsApostrophe = false,
            isShuangpinSchema = false
        )
        assertEquals(5, wubi?.syllables?.size)
        val mixed = planCloudPinyinQuery(
            rawInput = "yuanshen",
            expandedCleanPinyin = "yuanshen",
            expandedSyllables = listOf("yuanshen"),
            schemaId = "wubi_pinyin",
            privacyHardened = false,
            englishMode = false,
            utilityMode = false,
            auxFilter = null,
            rawContainsApostrophe = false,
            isShuangpinSchema = false
        )
        assertEquals(listOf("yuan", "shen"), mixed?.syllables)
        val chiboard = planCloudPinyinQuery(
            rawInput = "heishenhuawukong",
            expandedCleanPinyin = "heishenhuawukong",
            expandedSyllables = listOf("heishenhuawukong"),
            schemaId = "chiboard",
            privacyHardened = false,
            englishMode = false,
            utilityMode = false,
            auxFilter = null,
            rawContainsApostrophe = false,
            isShuangpinSchema = false
        )
        assertEquals(5, chiboard?.syllables?.size)
        assertNull(
            planCloudPinyinQuery(
                rawInput = "gggg",
                expandedCleanPinyin = "gggg",
                expandedSyllables = listOf("gggg"),
                schemaId = "wubi86",
                privacyHardened = false,
                englishMode = false,
                utilityMode = false,
                auxFilter = null,
                rawContainsApostrophe = false,
                isShuangpinSchema = false
            )
        )
        assertNull(quanpinPlan("heishenhuawukong", privacy = true))
        assertNull(quanpinPlan("heishenhuawukong", english = true))
    }

    @Test
    fun `board and suggest fixtures parse without a live call`() {
        val baidu = parseBaiduRealtimeBoard(
            """{"success":true,"data":{"cards":[{"content":[{"word":"黑神话悟空"},{"word":"置顶","isTop":true}]}]}}"""
        )
        assertEquals(listOf("黑神话悟空", "置顶"), baidu.map { it.title })
        assertTrue(parseBaiduRealtimeBoard("""{"success":false,"data":{"word":"丢弃"}}""").isEmpty())

        val toutiao = parseToutiaoHotBoard(
            """{"data":[{"Title":"原神","QueryWord":"yuanshen","HotValue":9}],"fixed_top_data":[{"Title":"置顶新闻","QueryWord":"zhiding"}]}"""
        )
        assertEquals("原神", toutiao.first().title)
        assertEquals("yuanshen", toutiao.first().query)

        val bili = parseBilibiliHotword(
            """{"code":0,"list":[{"keyword":"rechi","show_name":"热词"}]}"""
        )
        assertEquals("热词", bili.single().title)
        assertTrue(parseBilibiliHotword("""{"code":-1,"list":[{"keyword":"x"}]}""").isEmpty())

        val olime = parseBaiduOlimeHits(
            """{"status":"T","errno":"0","result":[[["热词",4,{"pinyin":"re'ci","type":"IMEDICT"}]],"re'ci"]}"""
        )
        assertEquals("热词", olime.single().word)
        assertTrue(parseBaiduOlimeHits("""{"status":"F","errno":"1","result":[]}""").isEmpty())

        assertEquals(
            listOf("黑神话悟空"),
            parseToutiaoSugKeywords("""{"data":[{"keyword":"黑神话悟空"}]}""")
        )
        val biliPinyin = CloudSuggestionEngine.parseBilibiliSuggestAssociations(
            jsonBody = """{"code":0,"result":{"tag":[{"value":"热词攻略"}]}}""",
            prefix = "rechi",
            isEnglish = false,
            limit = 4
        )
        assertTrue(biliPinyin.isEmpty())
        val biliZh = CloudSuggestionEngine.parseBilibiliSuggestAssociations(
            jsonBody = """{"code":0,"result":{"tag":[{"value":"热词攻略"}]}}""",
            prefix = "热词",
            isEnglish = false,
            limit = 4
        )
        assertEquals(listOf("攻略"), biliZh.map { it.text })
    }

    @Test
    fun `hot boards refresh once per session window`() = runBlocking {
        var now = 10_000L
        val calls = AtomicInteger(0)
        val engine = CloudSuggestionEngine(
            nowMs = { now },
            httpGetOverride = {
                calls.incrementAndGet()
                CloudSuggestionEngine.HttpFetchOutcome.Success("{}")
            }
        )
        engine.refreshHotBoardSnapshotsIfStale(dummyContext, wifiOnly = false)
        assertEquals(3, calls.get())
        engine.refreshHotBoardSnapshotsIfStale(dummyContext, wifiOnly = false)
        assertEquals(3, calls.get())
        now += HOT_BOARD_TTL_MS + 1L
        engine.refreshHotBoardSnapshotsIfStale(dummyContext, wifiOnly = false)
        assertEquals(6, calls.get())
    }

    @Test
    fun `exact board reading outranks a missegmented decoder`() = runBlocking {
        val title = "航展来了“空中老头乐”"
        val key = "hangzhanlailekongzhonglaotoule"
        val readings = mapOf(
            "航" to setOf("hang"),
            "展" to setOf("zhan"),
            "来" to setOf("lai"),
            "了" to setOf("le"),
            "空" to setOf("kong"),
            "中" to setOf("zhong"),
            "老" to setOf("lao"),
            "头" to setOf("tou"),
            "乐" to setOf("le", "yue")
        )
        val entry = HotBoardEntry(
            boardId = "baidu_realtime",
            title = title,
            query = "",
            origin = CloudFusionOrigin.BAIDU_BOARD
        )
        val syllables = { ch: String -> readings[ch].orEmpty() }
        assertEquals(listOf(title), exactBoardTitles(listOf(entry), key, syllables))
        assertTrue(exactBoardTitles(listOf(entry), "hangzhanla", syllables).isEmpty())
        assertEquals(
            listOf(title),
            matchingBoardQueries(listOf(entry), "hangzhanlaile", true, syllables).map { it.second }
        )

        val benz = "奔驰大G二手车行情如何"
        val benzReadings = mapOf(
            "奔" to setOf("ben"),
            "驰" to setOf("chi"),
            "大" to setOf("da"),
            "二" to setOf("er"),
            "手" to setOf("shou"),
            "车" to setOf("che"),
            "行" to setOf("hang", "xing"),
            "情" to setOf("qing"),
            "如" to setOf("ru"),
            "何" to setOf("he")
        )
        val benzEntry = HotBoardEntry("baidu_realtime", benz, origin = CloudFusionOrigin.BAIDU_BOARD)
        val benzSyllables = { ch: String -> benzReadings[ch].orEmpty() }
        assertEquals(
            listOf(benz),
            exactBoardTitles(listOf(benzEntry), "benchidagershouchehangqingruhe", benzSyllables)
        )
        assertTrue(
            exactBoardTitles(listOf(benzEntry), "benchidaershouchehangqingruhe", benzSyllables).isEmpty()
        )

        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = if (url.contains("olimenew.baidu.com")) {
                """{"status":"T","errno":"0","result":[[["航展来了空中老头了",9,{"pinyin":"$key","type":"IMEDICT"}]]]}"""
            } else {
                """{"g":[]}"""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        engine.boardSyllableOf = syllables
        engine.replaceHotBoardSnapshotForTest(listOf(entry))
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = key,
            syllableCount = 9,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            limit = 5
        )
        assertEquals(title, fused.first().text)
        assertTrue(fused.any { it.text == "航展来了空中老头了" })
    }

    @Test
    fun `half a unique board title pins and a shared or short prefix does not`() {
        val title = "航展来了空中老头乐"
        val other = "航展来了空中飞人"
        val readings = mapOf(
            "航" to setOf("hang"),
            "展" to setOf("zhan"),
            "来" to setOf("lai"),
            "了" to setOf("le"),
            "空" to setOf("kong"),
            "中" to setOf("zhong"),
            "老" to setOf("lao"),
            "头" to setOf("tou"),
            "乐" to setOf("le"),
            "飞" to setOf("fei"),
            "人" to setOf("ren")
        )
        val syllables = { ch: String -> readings[ch].orEmpty() }
        val entry = HotBoardEntry("baidu_realtime", title, origin = CloudFusionOrigin.BAIDU_BOARD)
        assertEquals(title, dominantPrefixBoardTitle(listOf(entry), "hangzhanlailekong", syllables))
        assertNull(dominantPrefixBoardTitle(listOf(entry), "hangzhanlai", syllables))
        val second = HotBoardEntry("toutiao_hot", other, origin = CloudFusionOrigin.TOUTIAO_BOARD)
        assertNull(
            dominantPrefixBoardTitle(listOf(entry, second), "hangzhanlailekong", syllables)
        )
    }

    @Test
    fun `a unique hot-board title is typed by its syllable initials`() = runBlocking {
        val readings = mapOf(
            "磕" to setOf("ke"),
            "到" to setOf("dao"),
            "了" to setOf("le"),
            "看" to setOf("kan"),
            "吗" to setOf("ma")
        )
        val syllables = { ch: String -> readings[ch].orEmpty() }
        val title = "磕到了"
        val entry = HotBoardEntry("baidu_realtime", title, origin = CloudFusionOrigin.BAIDU_BOARD)
        assertEquals(title, uniqueBoardInitialism(listOf(entry), "kdl", syllables))
        assertNull(uniqueBoardInitialism(listOf(entry), "kedaole", syllables))
        val longer = HotBoardEntry("baidu_realtime", "磕到了吗", origin = CloudFusionOrigin.BAIDU_BOARD)
        assertNull(uniqueBoardInitialism(listOf(longer), "kdl", syllables))
        val twin = HotBoardEntry(
            "toutiao_hot",
            "看到了",
            origin = CloudFusionOrigin.TOUTIAO_BOARD
        )
        assertNull(uniqueBoardInitialism(listOf(entry, twin), "kdl", syllables))

        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = if (url.contains("olimenew.baidu.com")) {
                """{"status":"T","errno":"0","result":[[["看到了",9,{"pinyin":"kdl","type":"IMEDICT"}]]]}"""
            } else {
                """{"g":[]}"""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        engine.boardSyllableOf = syllables
        engine.replaceHotBoardSnapshotForTest(listOf(entry))
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "kdl",
            syllableCount = 1,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            limit = 5
        )
        assertEquals(title, fused.first().text)
        assertTrue(fused.first().boardExact)
    }

    @Test
    fun `search attested spelling outranks the decoder homophone`() {
        assertEquals("鸡你太美", attestedSurface("鸡你太美是什么意思", 4, "jinitaimei"))
        assertEquals("泰裤辣", attestedSurface("泰裤辣", 3, "taikula"))
        assertEquals("班味", attestedSurface("班味儿是什么意思", 2, "banwei"))
        assertEquals(true, searchAttestation("班味儿是什么意思", 2, "banwei")?.viaEr)
        assertEquals("女儿", attestedSurface("女儿是什么意思", 2, "nver"))
        assertNull(attestedSurface("斑尾塍鹬", 2, "banwei"))
        assertEquals("emo", attestedSurface("emo什么意思", 1, "emo"))
        assertNull(attestedSurface("emotion", 1, "emo"))
        assertNull(attestedSurface("emoji", 1, "emo"))

        val parsed = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = """{"g":[{"q":"泰酷啦影视"},{"q":"泰裤辣"},{"q":"泰酷辣梗什么意思"},{"q":"泰裤辣是什么意思"}]}""",
            syllableCount = 3,
            limit = 4,
            cleanPinyin = "taikula"
        )
        assertEquals("泰裤辣", parsed.first().text)
        assertTrue(parsed.first().searchAttested)
        val banwei = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = """{"g":[{"q":"斑尾塍鹬"},{"q":"班味儿是什么意思"},{"q":"班委是什么意思"},{"q":"班委"}]}""",
            syllableCount = 2,
            limit = 4,
            cleanPinyin = "banwei"
        )
        assertEquals("班味", banwei.first().text)
        assertTrue(banwei.first().searchAttested)

        val fused = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_OLIME to listOf(
                    RichCandidate(id = "o", text = "机你太美", source = "cloud_pinyin")
                ),
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "鸡你太美", source = "cloud_pinyin", searchAttested = true)
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("鸡你太美", fused.first().text)

        val sameReading = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_OLIME to listOf(
                    RichCandidate(id = "o1", text = "班委", matchedSyllables = listOf("ban", "wei")),
                    RichCandidate(id = "o2", text = "班味", matchedSyllables = listOf("ban", "wei"))
                ),
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "班味", searchAttested = true)
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("班味", sameReading.first().text)
        val otherReading = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_OLIME to listOf(
                    RichCandidate(id = "o1", text = "方案", matchedSyllables = listOf("fang", "an")),
                    RichCandidate(id = "o2", text = "反感", matchedSyllables = listOf("fan", "gan"))
                ),
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "反感", searchAttested = true)
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("方案", otherReading.first().text)

        val doubledInitialism = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_OLIME to listOf(
                    RichCandidate(
                        id = "o1",
                        text = "刚看到",
                        matchedSyllables = listOf("gang", "kan", "dao")
                    ),
                    RichCandidate(
                        id = "o2",
                        text = "搞快点",
                        matchedSyllables = listOf("gao", "kuai", "dian")
                    )
                ),
                CloudFusionOrigin.BILIBILI_SUG to listOf(
                    RichCandidate(id = "b", text = "搞快点", searchAttested = true)
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("搞快点", doubledInitialism.first().text)

        val zhang = preferFrequentHomophone(
            fused = listOf(RichCandidate(id = "o", text = "张威", source = "cloud_pinyin", matchedSyllables = listOf("zhang", "wei"))),
            olime = listOf(RichCandidate(id = "o", text = "张威", source = "cloud_pinyin", matchedSyllables = listOf("zhang", "wei"))),
            google = listOf(RichCandidate(id = "g", text = "张伟", source = "cloud_pinyin", matchedSyllables = listOf("zhang", "wei"))),
            weightOf = { word -> mapOf("张伟" to 584, "张威" to 0)[word] ?: 0 }
        )
        assertEquals("张伟", zhang.first().text)
        val differentReading = preferFrequentHomophone(
            fused = listOf(RichCandidate(id = "o", text = "一样的", source = "cloud_pinyin", matchedSyllables = listOf("yi", "yang", "de"))),
            olime = listOf(RichCandidate(id = "o", text = "一样的", source = "cloud_pinyin", matchedSyllables = listOf("yi", "yang", "de"))),
            google = listOf(RichCandidate(id = "g", text = "有一段", source = "cloud_pinyin", matchedSyllables = listOf("you", "yi", "duan"))),
            weightOf = { word -> if (word == "有一段") 1930 else 0 }
        )
        assertEquals("一样的", differentReading.first().text)
        val yuanshen = preferFrequentHomophone(
            fused = listOf(RichCandidate(id = "o", text = "原神", source = "cloud_pinyin")),
            olime = listOf(RichCandidate(id = "o", text = "原神", source = "cloud_pinyin")),
            google = listOf(RichCandidate(id = "g", text = "元神", source = "cloud_pinyin")),
            weightOf = { word -> mapOf("原神" to 20000, "元神" to 377)[word] ?: 0 }
        )
        assertEquals("原神", yuanshen.first().text)

        val agreedHomophone = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_OLIME to listOf(
                    RichCandidate(id = "o1", text = "兄弟们", source = "cloud_pinyin"),
                    RichCandidate(id = "o2", text = "想得美", source = "cloud_pinyin")
                ),
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g1", text = "想得美", source = "cloud_pinyin")
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("兄弟们", agreedHomophone.first().text)

        val su7 = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"小米手机"},{"q":"小米su7"},{"q":"小米汽车"}]}""",
            prefix = "小米",
            isEnglish = false,
            limit = 8
        )
        assertEquals("SU7", su7.first { it.text.any { ch -> ch.isDigit() } }.text)
        val modelY = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"特斯拉model y"}]}""",
            prefix = "特斯拉",
            isEnglish = false,
            limit = 4
        )
        assertEquals("Model Y", modelY.first().text)
        val modelFirst = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to su7,
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b", text = "汽车", source = "cloud_assoc")
                ),
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g", text = "汽车", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 8
        )
        assertEquals("SU7", modelFirst.first().text)

        val agreedPrice = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "二手", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b", text = "价格", source = "cloud_assoc")
                ),
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g", text = "价格", source = "cloud_assoc")
                ),
                CloudFusionOrigin.TOUTIAO_SUG to listOf(
                    RichCandidate(id = "t", text = "价格", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("价格", agreedPrice.first().text)
        val modelStays = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "SU7", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b", text = "汽车", source = "cloud_assoc")
                ),
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g", text = "汽车", source = "cloud_assoc")
                ),
                CloudFusionOrigin.TOUTIAO_SUG to listOf(
                    RichCandidate(id = "t", text = "汽车", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("SU7", modelStays.first().text)
        val erqie = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "的拼音", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b1", text = "而且", source = "cloud_assoc"),
                    RichCandidate(id = "b2", text = "而且造句", source = "cloud_assoc"),
                    RichCandidate(id = "b3", text = "而且英语", source = "cloud_assoc"),
                    RichCandidate(id = "b4", text = "而且是什么关联词", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("而且", erqie.first().text)
        val weather = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s", text = "天气", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b1", text = "是太阳雨", source = "cloud_assoc"),
                    RichCandidate(id = "b2", text = "是太阳雨吗", source = "cloud_assoc"),
                    RichCandidate(id = "b3", text = "是太阳雨歌词", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 4
        )
        assertEquals("天气", weather.first().text)

        val agreedModelName = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "s1", text = "model y", source = "cloud_assoc"),
                    RichCandidate(id = "s2", text = "MD3", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "b1", text = "model y", source = "cloud_assoc")
                ),
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g1", text = "汽车", source = "cloud_assoc")
                )
            ),
            isEnglish = false,
            limit = 5
        )
        assertEquals("model y", agreedModelName.first().text)

        val lol = fuseCloudCandidates(
            listOf(
                CloudFusionOrigin.GOOGLE to listOf(
                    RichCandidate(id = "g1", text = "longchamp", source = "cloud_assoc"),
                    RichCandidate(id = "g2", text = "lol", source = "cloud_assoc"),
                    RichCandidate(id = "g3", text = "love", source = "cloud_assoc")
                ),
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "b1", text = "love", source = "cloud_assoc"),
                    RichCandidate(id = "b2", text = "log", source = "cloud_assoc"),
                    RichCandidate(id = "b3", text = "lol", source = "cloud_assoc")
                )
            ),
            isEnglish = true,
            limit = 5
        )
        assertEquals("lol", lol.first().text)
    }

    @Test
    fun `last polyphone reading of a long title still matches`() {
        val title = "了".repeat(8)
        val readings = mapOf("了" to setOf("le", "liao"))
        val entry = HotBoardEntry("baidu_realtime", title, origin = CloudFusionOrigin.BAIDU_BOARD)
        assertEquals(
            listOf(title),
            exactBoardTitles(listOf(entry), "liao".repeat(8), { readings[it].orEmpty() })
        )
    }

    @Test
    fun `doubled bilibili slang outranks the olime homophone for an initialism`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = when {
                url.contains("s.search.bilibili.com/main/suggest") ->
                    """{"code":0,"result":{"tag":[{"value":"gkd订阅规则"},{"value":"搞快点搞快点"}]}}"""
                url.contains("olimenew.baidu.com") ->
                    """{"status":"T","errno":"0","result":[[["刚看到",3,{"pinyin":"gkd","type":"IMEDICT"}]]]}"""
                else -> ""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "gkd",
            syllableCount = 1,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            limit = 4
        )
        assertEquals("搞快点", fused.first().text)
        assertTrue(fused.first().searchAttested)
        val plain = parseBilibiliInitialismPhrases(
            """{"code":0,"result":{"tag":[{"value":"国科大"}]}}""",
            cleanPinyin = "gkd",
            limit = 2
        )
        assertEquals("国科大", plain.first().text)
        assertTrue(!plain.first().searchAttested)
        val repeated = parseBilibiliInitialismPhrases(
            """{"code":0,"result":{"tag":[{"value":"噔噔噔噔噔噔噔噔噔噔噔"}]}}""",
            cleanPinyin = "dddd",
            limit = 2
        )
        assertEquals("噔噔噔噔", repeated.first().text)
        assertTrue(!repeated.first().searchAttested)
    }

    @Test
    fun `brand tails keep the typed span and a latin title keeps the chinese name`() = runBlocking {
        val expanded = ShuangpinDecoder.expandInputBySchema("spyfamily", "quanpin")
        val plan = planCloudPinyinQuery(
            rawInput = "spyfamily",
            expandedCleanPinyin = expanded.cleanPinyin,
            expandedSyllables = expanded.syllables,
            schemaId = "quanpin",
            privacyHardened = false,
            englishMode = false,
            utilityMode = false,
            auxFilter = null,
            rawContainsApostrophe = false,
            isShuangpinSchema = false
        )
        assertEquals("spyfamily", plan?.cleanPinyin)

        fun first(body: String, key: String): String = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = body,
            syllableCount = 1,
            limit = 3,
            cleanPinyin = key
        ).first().text

        assertEquals("iPhone16", first("""{"g":[{"q":"iphone16pro max"}]}""", "iphone16"))
        assertEquals("华为Mate70", first("""{"g":[{"q":"华为mate70pro"}]}""", "huaweimate70"))
        assertEquals("红米K80", first("""{"g":[{"q":"红米k80"}]}""", "hongmik80"))
        assertEquals("RTX5090", first("""{"g":[{"q":"rtx5090显卡多少钱"}]}""", "rtx5090"))
        assertEquals("WiFi6", first("""{"g":[{"q":"wifi6和wifi7的区别"}]}""", "wifi6"))
        assertEquals("iPhone", first("""{"g":[{"q":"iphone官网"}]}""", "iphone"))
        assertEquals("间谍过家家", first("""{"g":[{"q":"spyfamily间谍过家家"}]}""", "spyfamily"))
        assertEquals("小米SU7", first("""{"g":[{"q":"小米SU7"}]}""", "xiaomisu7"))

        val engine = CloudSuggestionEngine(httpGetOverride = {
            CloudSuggestionEngine.HttpFetchOutcome.Success(
                """{"g":[{"q":"spyfamily间谍过家家"}]}"""
            )
        })
        val fetched = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "spyfamily",
            syllableCount = 1,
            provider = CloudProvider.BAIDU,
            wifiOnly = false
        )
        assertEquals("间谍过家家", fetched.first().text)
    }

    @Test
    fun `apostrophe xi an keeps Xian when olime returns a one syllable word`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = when {
                url.contains("olimenew.baidu.com") ->
                    """{"status":"T","errno":"0","result":[[["啊",1,{"pinyin":"a","type":"IMEDICT"}]]]}"""
                url.contains("www.baidu.com/sugrec") ->
                    """{"g":[{"q":"西安天气"},{"q":"西安"},{"q":"西安事变"}]}"""
                else -> ""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "xian",
            syllableCount = 2,
            provider = CloudProvider.AUTO,
            wifiOnly = false,
            queryPinyinWithDelimiter = "xi'an"
        )
        assertEquals("西安", fused.first().text)
    }

    @Test
    fun `live heishenhuawukong bodies put the title ahead of the lookalike`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = when {
                url.contains("olimenew.baidu.com") ->
                    """{"status":"T","errno":"0","result":[[["黑神话悟空",5,{"pinyin":"heishenhuawukong","type":"IMEDICT"}]]]}"""
                url.contains("www.baidu.com/sugrec") ->
                    """{"g":[{"q":"黑神化悟空"},{"q":"黑神话悟空攻略"}]}"""
                else -> ""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        val fused = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "heishenhuawukong",
            syllableCount = 5,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals("黑神话悟空", fused.first().text)

        val assoc = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"黑神话:悟空"},{"q":"黑神话悟空攻略"}]}""",
            prefix = "黑神话",
            isEnglish = false,
            limit = 4
        )
        assertEquals("悟空", assoc.first().text)
    }

    @Test
    fun `a question fragment tail yields to the other host continuation`() = runBlocking {
        val engine = CloudSuggestionEngine(httpGetOverride = { url ->
            val body = when {
                url.contains("www.baidu.com/sugrec") ->
                    """{"g":[{"q":"黑神话是什么"}]}"""
                url.contains("api.bing.com") ->
                    """{"AS":{"Results":[{"Suggests":[{"Txt":"黑神话悟空"}]}]}}"""
                else -> ""
            }
            CloudSuggestionEngine.HttpFetchOutcome.Success(body)
        })
        val fused = engine.fetchOnlineNextWordAssociations(
            context = dummyContext,
            prevWord = "黑神话",
            isEnglish = false,
            provider = CloudProvider.AUTO,
            wifiOnly = false
        )
        assertEquals("悟空", fused.first().text)
        assertTrue(fused.none { it.text == "是什么" })
    }

    @Test
    fun `a longer name is not clipped and a place plus weather suffix still is`() {
        assertNull(CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("张卫健", 2, "zhangwei"))
        assertNull(CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("张伟丽", 2, "zhangwei"))
        assertEquals("张伟", CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("张伟", 2, "zhangwei"))
        assertEquals("西安", CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("西安天气", 2, "xian"))
        assertEquals(
            "黑神话悟空",
            CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("黑神话悟空攻略", 5, "heishenhuawukong")
        )
    }

    @Test
    fun `an exact board title becomes the committed candidate and an ordinary cloud word does not`() {
        val local = listOf(
            RichCandidate(id = "l", text = "老头了", source = "lexicon"),
            RichCandidate(id = "l2", text = "航展", source = "lexicon")
        )
        val pinned = pinExactBoardTitles(
            listOf(RichCandidate(id = "o", text = "老头了", source = "cloud_pinyin")),
            listOf("老头乐")
        )
        assertTrue(pinned.first().boardExact)
        val primary = preemptHotwordOnPrimary(local, pinned)
        assertEquals("老头乐", primary.first().text)
        assertEquals(listOf("老头乐", "老头了", "航展"), primary.map { it.text })

        val ordinary = listOf(RichCandidate(id = "c", text = "基于", source = "cloud_pinyin"))
        assertEquals(
            "机遇",
            preemptHotwordOnPrimary(
                listOf(RichCandidate(id = "l", text = "机遇", source = "lexicon")),
                ordinary
            ).first().text
        )
        assertEquals(
            "永远的神",
            preemptHotwordOnPrimary(
                listOf(RichCandidate(id = "r", text = "yyds", source = "raw_fallback")),
                listOf(RichCandidate(id = "c", text = "永远的神", source = "cloud_pinyin"))
            ).first().text
        )
        val remembered = promoteAcceptedToTop(
            ranked = listOf(RichCandidate(id = "c", text = "看到了", source = "cloud_pinyin")),
            acceptedRecentFirst = listOf("磕到了"),
            isEnglish = false,
            limit = 4,
            source = "cloud_pinyin",
            consumedSyllables = 1
        )
        assertTrue(remembered.first().acceptedMemory)
        assertEquals(
            "磕到了",
            preemptHotwordOnPrimary(
                listOf(RichCandidate(id = "l", text = "看到了", source = "lexicon")),
                remembered
            ).first().text
        )
    }

    @Test
    fun `a spaced English continuation can beat a prefix completion when another source corroborates it`() {
        val google = CloudSuggestionEngine.parseGoogleSuggestAssociations(
            """["off",["office", "offline"]]""", "off", true
        )
        val baidu = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            """{"g":[{"q":"off line"}]}""", "off", true
        )
        val buckets = listOf(CloudFusionOrigin.GOOGLE to google, CloudFusionOrigin.BAIDU_SUGREC to baidu)
        val fused = fuseCloudCandidates(buckets, isEnglish = true, limit = 5, associationPrefix = "off")
        assertEquals(listOf("line", "office"), fused.map { it.text })
        assertEquals(
            "office",
            fuseCloudCandidates(
                listOf(CloudFusionOrigin.GOOGLE to (google + baidu)),
                isEnglish = true,
                limit = 5,
                associationPrefix = "off"
            ).first().text
        )
    }

    @Test
    fun `two providers querying the same Chinese construction support its short continuation`() {
        val baidu = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            """{"g":[{"q":"除非是个梦"},{"q":"除非那么造句"},{"q":"除非否则怎么造句"}]}""", "除非", false
        )
        val google = CloudSuggestionEngine.parseGoogleSuggestAssociations(
            """["除非",["除非那么造句","除非否则是什么关系"]]""", "除非", false
        )
        val bing = CloudSuggestionEngine.parseBingSuggestAssociations(
            """{"AS":{"Results":[{"Suggests":[{"Txt":"除非否则是什么关联词"}]}]}}""", "除非", false
        )
        val buckets = listOf(
            CloudFusionOrigin.BAIDU_SUGREC to baidu, CloudFusionOrigin.GOOGLE to google, CloudFusionOrigin.BING to bing
        )
        assertEquals("否则", fuseCloudCandidates(buckets, isEnglish = false, limit = 5).first().text)
        assertEquals("是个梦", fuseCloudCandidates(buckets.take(1), isEnglish = false, limit = 5).first().text)
    }

    @Test
    fun `Chinese boundary needs a local continuation plus independent search evidence`() {
        val baidu = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            """{"g":[{"q":"祝你歌曲"},{"q":"祝你开心每一天"},{"q":"祝你开心每一刻"}]}""", "祝你", false
        )
        val google = CloudSuggestionEngine.parseGoogleSuggestAssociations(
            """["祝你",["祝你开心顺遂"]]""", "祝你", false
        )
        val buckets = listOf(CloudFusionOrigin.BAIDU_SUGREC to baidu, CloudFusionOrigin.GOOGLE to google)
        assertEquals("歌曲", fuseCloudCandidates(buckets, isEnglish = false, limit = 8).first().text)
        val words = listOf("顺利", "开心")
        assertEquals("歌曲", fuseCloudCandidates(buckets.take(1), false, 8, localContinuations = words).first().text)
        val fused = fuseCloudCandidates(buckets, false, 8, localContinuations = words)
        assertEquals("开心", fused.first().text)
        assertTrue(fused.none { it.text == "顺利" })
        val product = RichCandidate(id = "model", text = "X20", score = 220.0, source = "cloud_assoc")
        val productBuckets = listOf(CloudFusionOrigin.BAIDU_SUGREC to (listOf(product) + baidu), buckets.last())
        assertEquals("X20", fuseCloudCandidates(productBuckets, false, 8, localContinuations = words).first().text)
    }

    @Test
    fun `saved unscored payloads replay through the current fusion`() {
        val dir = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, ".ai-data/hotword-live/payloads-unscored") }
            .firstOrNull { File(it, "summary.json").isFile }
        assumeTrue(dir != null)
        checkNotNull(dir)
        val summary = JSONArray(File(dir, "summary.json").readText())
        val weightFile = File(
            System.getenv("NEXIME_REPLAY_LEXICON")
                ?: File(System.getProperty("user.home"), ".local/share/nexime/rime_base_words.sqlite").path
        )
        val weightCache = HashMap<String, Int>()
        val includeContext = System.getenv("NEXIME_REPLAY_CONTEXT") == "1"
        fun localContinuations(prefix: String): List<String> {
            if (!includeContext) return emptyList()
            require(weightFile.isFile) { "NEXIME_REPLAY_CONTEXT requires a lexicon SQLite file" }
            val proc = ProcessBuilder(
                "python3", "-c",
                "import sqlite3, sys; print(*[r[0] for r in sqlite3.connect(sys.argv[1]).execute(" +
                    "'SELECT word FROM next_words WHERE prev = ? ORDER BY rank LIMIT 8', (sys.argv[2],))], sep='\\n')",
                weightFile.path, prefix
            ).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText().trim()
            check(proc.waitFor() == 0) { text }
            return text.lines().filter { it.isNotBlank() }
        }
        fun weightOf(word: String): Int {
            weightCache[word]?.let { return it }
            val weight = if (!weightFile.isFile) {
                0
            } else {
                val proc = ProcessBuilder(
                    "python3", "-c",
                    "import sqlite3, sys; print(sqlite3.connect(sys.argv[1]).execute(" +
                        "'SELECT IFNULL(MAX(weight),0) FROM base_words WHERE word = ?', (sys.argv[2],)" +
                        ").fetchone()[0])",
                    weightFile.path,
                    word
                ).redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().readText().trim()
                check(proc.waitFor() == 0) { text }
                text.toInt()
            }
            weightCache[word] = weight
            return weight
        }
        val lines = ArrayList<String>()
        var pinyin = 0
        var pinyinPass = 0
        var assoc = 0
        var assocPass = 0
        var noPlan = 0
        val pinyinHostPass = linkedMapOf<String, Int>()
        val pinyinHostRows = linkedMapOf<String, Int>()
        val assocHostPass = linkedMapOf<String, Int>()
        val assocHostRows = linkedMapOf<String, Int>()
        var pinyinOracle = 0
        var pinyinRegret = 0
        var assocOracle = 0
        var assocRegret = 0
        fun noteHost(
            pass: MutableMap<String, Int>,
            rows: MutableMap<String, Int>,
            name: String,
            first: String?,
            goldText: String
        ) {
            if (first.isNullOrEmpty()) return
            rows[name] = (rows[name] ?: 0) + 1
            if (first == goldText) pass[name] = (pass[name] ?: 0) + 1
        }
        for (i in 0 until summary.length()) {
            val row = summary.getJSONObject(i)
            val id = row.getString("id")
            val input = row.getString("input")
            val gold = row.optString("gold")
            val channel = row.getString("channel")
            if (channel == "cloud_pinyin") {
                pinyin++
                val expanded = ShuangpinDecoder.expandInputBySchema(input, "quanpin")
                val plan = planCloudPinyinQuery(
                    rawInput = input,
                    expandedCleanPinyin = expanded.cleanPinyin,
                    expandedSyllables = expanded.syllables,
                    schemaId = "quanpin",
                    privacyHardened = false,
                    englishMode = false,
                    utilityMode = false,
                    auxFilter = null,
                    rawContainsApostrophe = input.contains('\''),
                    isShuangpinSchema = false
                )
                if (plan == null) {
                    noPlan++
                    lines.add("$id\tNO_PLAN\t$input\t$gold")
                    continue
                }
                val n = plan.syllables.size
                val clean = plan.cleanPinyin
                fun body(host: String) = File(dir, "$id-$host.txt").takeIf { it.isFile }?.readText().orEmpty()
                val buckets = listOf(
                    CloudFusionOrigin.BAIDU_OLIME to CloudSuggestionEngine.parseBaiduOlimePinyin(
                        body("olime"), clean, n, 8
                    ),
                    CloudFusionOrigin.BAIDU_SUGREC to CloudSuggestionEngine.parseBaiduSugrecPinyin(
                        jsonBody = body("sugrec"),
                        syllableCount = n,
                        limit = 8,
                        cleanPinyin = clean
                    ),
                    CloudFusionOrigin.BING to CloudSuggestionEngine.parseBingSuggestPinyin(
                        jsonBody = body("bing"),
                        syllableCount = n,
                        limit = 8,
                        cleanPinyin = clean
                    ),
                    CloudFusionOrigin.GOOGLE to CloudSuggestionEngine.parseGoogleInputToolsPinyin(
                        jsonBody = body("gtools"),
                        cleanPinyin = clean,
                        totalSpans = n,
                        limit = 8
                    ),
                    CloudFusionOrigin.BILIBILI_SUG to parseBilibiliInitialismPhrases(
                        body("bili"), clean, 8
                    )
                ).filter { it.second.isNotEmpty() }
                val suggestions = CloudSuggestionEngine.sugrecQueryTexts(body("sugrec")) +
                    CloudSuggestionEngine.bingSuggestTexts(body("bing")) +
                    parseBilibiliSuggestValues(body("bili"))
                val longer = if (n == 1) agreedLongerInitialism(suggestions, clean) else null
                val hop = if (longer == null) {
                    null
                } else {
                    var olimeBody = ""
                    for (j in 0 until summary.length()) {
                        val other = summary.getJSONObject(j)
                        if (other.optString("input").equals(longer, ignoreCase = true)) {
                            olimeBody = File(dir, "${other.getString("id")}-olime.txt")
                                .takeIf { it.isFile }?.readText().orEmpty()
                            break
                        }
                    }
                    val han = CloudSuggestionEngine.parseBaiduOlimePinyin(olimeBody, longer, 1, 8)
                        .firstOrNull { cand -> cand.text.any { it.code in 0x4E00..0x9FFF } }
                    if (han == null) null else CloudFusionOrigin.BAIDU_OLIME to listOf(han.copy(searchAttested = true))
                }
                val fusedBuckets = if (hop == null) buckets else buckets + hop
                val fused = preferFrequentHomophone(
                    fused = fuseCloudCandidates(fusedBuckets, isEnglish = false, limit = 5),
                    olime = buckets.firstOrNull { it.first == CloudFusionOrigin.BAIDU_OLIME }?.second.orEmpty(),
                    google = buckets.firstOrNull { it.first == CloudFusionOrigin.GOOGLE }?.second.orEmpty(),
                    weightOf = ::weightOf
                )
                val top = fused.firstOrNull()?.text.orEmpty()
                val ok = top == gold
                if (ok) pinyinPass++
                var hostHit = false
                for ((origin, cands) in buckets) {
                    val first = cands.firstOrNull()?.text
                    noteHost(pinyinHostPass, pinyinHostRows, origin.name, first, gold)
                    if (first == gold) hostHit = true
                }
                if (hostHit) pinyinOracle++
                if (hostHit && !ok) pinyinRegret++
                if (!ok) lines.add("$id\tPINYIN\t$input\tgot=$top\tgold=$gold\tolime=${buckets.firstOrNull { it.first == CloudFusionOrigin.BAIDU_OLIME }?.second?.firstOrNull()?.text}")
            } else {
                assoc++
                val english = input.all { it.code < 128 } && gold.all { it.code < 128 }
                fun body(host: String) = File(dir, "$id-$host.txt").takeIf { it.isFile }?.readText().orEmpty()
                val buckets = listOf(
                    CloudFusionOrigin.BAIDU_SUGREC to CloudSuggestionEngine.parseBaiduSugrecAssociations(
                        body("sugrec"), input, english, 8
                    ),
                    CloudFusionOrigin.BING to CloudSuggestionEngine.parseBingSuggestAssociations(
                        body("bing"), input, english, 8
                    ),
                    CloudFusionOrigin.GOOGLE to CloudSuggestionEngine.parseGoogleSuggestAssociations(
                        body("gsug"), input, english, 8
                    ),
                    CloudFusionOrigin.TOUTIAO_SUG to CloudSuggestionEngine.parseToutiaoSearchSugAssociations(
                        body("toutiao"), input, english, 8
                    ),
                    CloudFusionOrigin.BILIBILI_SUG to CloudSuggestionEngine.parseBilibiliSuggestAssociations(
                        body("bili"), input, english, 8
                    )
                ).filter { it.second.isNotEmpty() }
                val fused = fuseCloudCandidates(
                    buckets, isEnglish = english, limit = 8, associationPrefix = input,
                    localContinuations = if (english) emptyList() else localContinuations(input)
                )
                val top = fused.firstOrNull()?.text.orEmpty()
                val ok = top == gold || fused.any { it.text == gold }
                if (ok && top == gold) assocPass++
                val inFive = fused.any { it.text == gold }
                var hostHit = false
                for ((origin, cands) in buckets) {
                    val first = cands.firstOrNull()?.text
                    noteHost(assocHostPass, assocHostRows, origin.name, first, gold)
                    if (first == gold) hostHit = true
                }
                if (hostHit) assocOracle++
                if (hostHit && top != gold) assocRegret++
                if (top != gold) {
                    lines.add("$id\tASSOC\t$input\tgot=$top\tgold=$gold\tinList=$inFive")
                }
            }
        }
        val report = File(dir, if (includeContext) "REPLAY-context.md" else "REPLAY.md")
        report.writeText(
            buildString {
                appendLine("Replay of saved bodies through parse + fuseCloudCandidates.")
                appendLine("Pinyin hosts: olimenew, sugrec, Bing, Google Input Tools, and Bilibili when a body was saved.")
                appendLine("Association hosts: sugrec, Bing, Google suggest, Toutiao, Bilibili.")
                appendLine("Boards were not applied.")
                if (includeContext) appendLine("Chinese association uses bundled bigrams as local boundary evidence.")
                appendLine("pinyin $pinyinPass/$pinyin rank-1, noPlan $noPlan")
                appendLine("assoc rank-1 $assocPass/$assoc")
                appendLine("pinyin host rank-1 hits, rows where that host returned a candidate: $pinyinHostPass / $pinyinHostRows")
                appendLine("pinyin any-host rank-1 equals gold: $pinyinOracle, fusion regret: $pinyinRegret")
                appendLine("assoc host rank-1 hits: $assocHostPass / $assocHostRows")
                appendLine("assoc any-host rank-1 equals gold: $assocOracle, fusion regret: $assocRegret")
                appendLine()
                lines.forEach { appendLine(it) }
            }
        )
        assertTrue(report.isFile)
        assertTrue(pinyin >= 100)
    }

    @Test
    fun `an initialism keeps the expansion whose syllable initials match the key`() {
        val yyds = CloudSuggestionEngine.parseBaiduOlimePinyin(
            jsonBody = """{"status":"T","errno":"0","result":[[["永远的神",7,{"pinyin":"yong'yuan'de'shen","type":"IMEDICT"}],["一样的",7,{"pinyin":"yi'yang'de","type":"IMEDICT"}]]]}""",
            cleanPinyin = "yyds",
            syllableCount = 1,
            limit = 4
        )
        assertEquals("永远的神", yyds.first().text)
        assertEquals(
            "yyds",
            agreedLongerInitialism(listOf("yyds", "yyds什么意思", "yyds源码", "yydas是什么意思"), "yyd")
        )
        assertEquals(
            null,
            agreedLongerInitialism(listOf("pyqt5", "pyqt6", "pyqt5 教程", "pyqtgraph"), "pyq")
        )
        val iphone = CloudSuggestionEngine.parseBaiduOlimePinyin(
            jsonBody = """{"status":"T","errno":"0","result":[[["皮筋饿",7,{"pinyin":"pi'jin'e","type":"IMEDICT"}]]]}""",
            cleanPinyin = "iphone",
            syllableCount = 1,
            limit = 4
        )
        assertTrue(iphone.isEmpty())
        val babiq = CloudSuggestionEngine.parseBaiduOlimePinyin(
            jsonBody = """{"status":"T","errno":"0","result":[[["芭比Q",5,{"pinyin":"ba'bi'Q","type":"IMEDICT"}],["那笔钱",8,{"pinyin":"na'bi'qian","type":"IMEDICT"}]]]}""",
            cleanPinyin = "babiq",
            syllableCount = 1,
            limit = 4
        )
        assertEquals("芭比Q", babiq.first().text)
        assertEquals(
            "哔哩哔哩",
            CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("哔哩哔哩2333娘", 1, "bilibili233")
        )
        val nameOverEcho = fuseCloudCandidates(
            buckets = listOf(
                CloudFusionOrigin.BAIDU_SUGREC to listOf(
                    RichCandidate(id = "han", text = "哔哩哔哩", source = "cloud_pinyin"),
                    RichCandidate(id = "echo", text = "Bilibili233", source = "cloud_pinyin")
                ),
                CloudFusionOrigin.BING to listOf(
                    RichCandidate(id = "bing", text = "Bilibili233", source = "cloud_pinyin")
                )
            ),
            isEnglish = false,
            limit = 5
        )
        assertEquals("哔哩哔哩", nameOverEcho.first().text)
        assertEquals(
            "红米K80",
            CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("红米k80", 1, "hongmik80")
        )
        val v50 = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"v我50啥意思"},{"q":"v我50文案"}]}""",
            prefix = "v我",
            isEnglish = false,
            limit = 4
        )
        assertEquals("50", v50.first().text)
        val city = CloudSuggestionEngine.parseBaiduSugrecAssociations(
            jsonBody = """{"g":[{"q":"city不city怎么理解"}]}""",
            prefix = "city不",
            isEnglish = false,
            limit = 4
        )
        assertEquals("city", city.first().text)
        assertEquals("栓Q", CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("栓Q是什么意思", 1, "shuanq"))
        assertEquals("芭比Q", CloudSuggestionEngine.extractLeadingCjkPhraseOfLength("芭比Q了", 1, "babiq"))
        assertEquals(
            "WiFi6",
            CloudSuggestionEngine.parseBaiduSugrecPinyin(
                jsonBody = """{"g":[{"q":"wifi6是什么"},{"q":"wifi6路由器"}]}""",
                syllableCount = 1,
                limit = 4,
                cleanPinyin = "wifi6"
            ).first().text
        )
    }
}
