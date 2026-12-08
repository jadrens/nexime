package dev.nexime.ime

import android.content.ContextWrapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ProductivityToolsAndCloudTest {

    private val dummyContext = ContextWrapper(null)

    // ==================== 1. CloudSuggestionEngine Phonetic Verification, Delimiter & Bing mkt ====================

    @Test
    fun `parseBaiduSugrecPinyin and parseBingSuggestPinyin enforce phoneticVerifier to reject bogus candidates`() {
        val baiduJson = """
            {
              "q": "heishenhuazhongkui",
              "g": [
                {"q": "黑神话悟空销量"},
                {"q": "大兴机票价格"},
                {"q": "黑神话钟馗预告片"},
                {"q": "黑神话：钟馗实机"}
              ]
            }
        """.trimIndent()

        val expected = listOf("hei", "shen", "hua", "zhong", "kui")
        val verifier: (String, List<String>) -> Boolean = { word, syls ->
            word == "黑神话钟馗" && syls == expected
        }

        val baiduCands = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = baiduJson,
            syllableCount = 5,
            limit = 4,
            expectedSyllables = expected,
            phoneticVerifier = verifier
        )
        assertEquals(listOf("黑神话钟馗"), baiduCands.map { it.text })

        val bingJson = """
            {
              "AS": {
                "Results": [
                  {
                    "Suggests": [
                      {"Txt": "黑神话悟空攻略"},
                      {"Txt": "大兴机"},
                      {"Txt": "黑神话钟馗发售日"}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val bingCands = CloudSuggestionEngine.parseBingSuggestPinyin(
            jsonBody = bingJson,
            syllableCount = 5,
            limit = 4,
            expectedSyllables = expected,
            phoneticVerifier = verifier
        )
        assertEquals(listOf("黑神话钟馗"), bingCands.map { it.text })

        // Verify truncated 3-char "大兴机" is also rejected by phoneticVerifier on 3-syllable queries
        val daxingJson = """{"g":[{"q":"大兴机场"},{"q":"大兴区"}]}"""
        val daxingRejected = CloudSuggestionEngine.parseBaiduSugrecPinyin(
            jsonBody = daxingJson,
            syllableCount = 3,
            limit = 4,
            expectedSyllables = listOf("da", "xing", "qu"),
            phoneticVerifier = { word, _ -> word == "大兴区" }
        )
        assertEquals(listOf("大兴区"), daxingRejected.map { it.text })
    }

    @Test
    fun `parseGoogleInputToolsPinyin clamps 1-char candidate on xi'an to consumedSyllables 1`() {
        val json = """
            [
              "SUCCESS",
              [
                [
                  "xi'an",
                  ["西安", "先", "西岸"],
                  [],
                  {"matched_length": [5, 5, 5]}
                ]
              ]
            ]
        """.trimIndent()

        val cands = CloudSuggestionEngine.parseGoogleInputToolsPinyin(
            jsonBody = json,
            cleanPinyin = "xi'an",
            totalSpans = 2,
            limit = 5
        )

        assertEquals(listOf("西安", "先", "西岸"), cands.map { it.text })
        assertEquals(2, cands[0].consumedSyllables)
        assertEquals(1, cands[1].consumedSyllables) // 1-char "先" must NEVER consume 2 syllables!
        assertEquals(2, cands[2].consumedSyllables)
    }

    @Test
    fun `fetchCloudPinyinCandidates preserves apostrophe delimiter for Google Input Tools`() = runBlocking {
        val capturedUrl = AtomicReference<String>("")
        val engine = CloudSuggestionEngine(
            httpGetOverride = { url ->
                capturedUrl.set(url)
                CloudSuggestionEngine.HttpFetchOutcome.Success(
                    """["SUCCESS",[["xi'an",["西安","先"],[],{"matched_length":[5,5]}]]]"""
                )
            }
        )

        val cands = engine.fetchCloudPinyinCandidates(
            context = dummyContext,
            cleanPinyin = "xian",
            syllableCount = 2,
            provider = CloudProvider.GOOGLE,
            wifiOnly = false,
            limit = 5,
            expectedSyllables = listOf("xi", "an"),
            queryPinyinWithDelimiter = "xi'an"
        )

        assertTrue(
            "Expected apostrophe-delimited query in Google URL, got: ${capturedUrl.get()}",
            capturedUrl.get().contains("text=xi%27an") || capturedUrl.get().contains("text=xi'an")
        )
        assertEquals(listOf("西安", "先"), cands.map { it.text })
        assertEquals(2, cands[0].consumedSyllables)
        assertEquals(1, cands[1].consumedSyllables)
    }

    @Test
    fun `buildBingSuggestUrl appends locale-appropriate mkt parameter`() {
        val zhUrl = CloudSuggestionEngine.buildBingSuggestUrl("大兴机场", isEnglish = false)
        assertTrue(zhUrl.startsWith("https://api.bing.com/qsonhs.aspx?"))
        assertTrue(zhUrl.contains("mkt=zh-CN"))

        val enUrl = CloudSuggestionEngine.buildBingSuggestUrl("machine", isEnglish = true)
        assertTrue(enUrl.startsWith("https://api.bing.com/qsonhs.aspx?"))
        assertTrue(enUrl.contains("mkt=en-US"))
    }

    @Test
    fun `fetchCloudPinyinCandidates stops fallback immediately when coroutine is cancelled`() {
        val calls = AtomicInteger(0)
        var cancelledCaught = false
        try {
            runBlocking {
                val engine = CloudSuggestionEngine(
                    httpGetOverride = {
                        calls.incrementAndGet()
                        this@runBlocking.cancel()
                        CloudSuggestionEngine.HttpFetchOutcome.Failure
                    }
                )
                engine.fetchCloudPinyinCandidates(
                    context = dummyContext,
                    cleanPinyin = "heishenhuawukong",
                    syllableCount = 5,
                    provider = CloudProvider.AUTO,
                    wifiOnly = false
                )
            }
        } catch (_: CancellationException) {
            cancelledCaught = true
        }
        assertTrue(cancelledCaught)
        assertEquals(1, calls.get())
    }

    // ==================== 2. InlineTranslationEngine ====================

    @Test
    fun `InlineTranslationEngine parses Google and MyMemory responses cleanly`() {
        val googleJson = """
            [
              [
                ["Hello, ", "你好，", null, null, 10],
                ["how are you?", "你好吗？", null, null, 10]
              ],
              null,
              "zh-CN"
            ]
        """.trimIndent()
        assertEquals("Hello, how are you?", InlineTranslationEngine.parseGoogleTranslateResponse(googleJson))
        assertNull(InlineTranslationEngine.parseGoogleTranslateResponse(""))
        assertNull(InlineTranslationEngine.parseGoogleTranslateResponse("not-json"))

        val myMemoryOk = """
            {"responseData":{"translatedText":"Good morning","match":1.0},"responseStatus":200}
        """.trimIndent()
        assertEquals("Good morning", InlineTranslationEngine.parseMyMemoryTranslateResponse(myMemoryOk))

        val myMemoryRateLimit = """
            {"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS"},"responseStatus":200}
        """.trimIndent()
        assertNull(InlineTranslationEngine.parseMyMemoryTranslateResponse(myMemoryRateLimit))

        val myMemoryErr = """
            {"responseData":{"translatedText":"Error"},"responseStatus":429}
        """.trimIndent()
        assertNull(InlineTranslationEngine.parseMyMemoryTranslateResponse(myMemoryErr))
    }

    @Test
    fun `InlineTranslationEngine auto direction detection and offline fallback dictionary`() {
        assertEquals(
            "zh-CN" to "en",
            InlineTranslationEngine.resolveLanguagePair("周末愉快", TranslateDirection.AUTO_ZH_EN)
        )
        assertEquals(
            "en" to "zh-CN",
            InlineTranslationEngine.resolveLanguagePair("Thank you", TranslateDirection.AUTO_ZH_EN)
        )
        assertEquals(
            "zh-CN" to "ja",
            InlineTranslationEngine.resolveLanguagePair("你好", TranslateDirection.ZH_TO_JA)
        )

        assertEquals("Hello", InlineTranslationEngine.lookupOfflineFallback("你好", TranslateDirection.AUTO_ZH_EN))
        assertEquals("Hello", InlineTranslationEngine.lookupOfflineFallback("你好！", TranslateDirection.ZH_TO_EN))
        assertEquals("谢谢", InlineTranslationEngine.lookupOfflineFallback("thank you", TranslateDirection.AUTO_ZH_EN))
        assertEquals("谢谢", InlineTranslationEngine.lookupOfflineFallback("Thank You!", TranslateDirection.EN_TO_ZH))
        assertEquals("Have a nice weekend", InlineTranslationEngine.lookupOfflineFallback("周末愉快", TranslateDirection.ZH_TO_EN))
        assertEquals("收到", InlineTranslationEngine.lookupOfflineFallback("got it", TranslateDirection.EN_TO_ZH))
    }

    @Test
    fun `InlineTranslationEngine fails over primary provider to secondary caches result and falls back offline`() = runBlocking {
        var fakeNow = 10_000_000L
        val calls = AtomicInteger(0)
        val seenHosts = java.util.Collections.synchronizedList(ArrayList<String>())
        var allDown = false

        val engine = InlineTranslationEngine(
            nowMs = { fakeNow },
            httpGetOverride = { url ->
                val callNum = calls.incrementAndGet()
                val host = runCatching { java.net.URL(url).host }.getOrDefault("")
                seenHosts.add(host)
                if (allDown || callNum == 1) {
                    // Fail whichever provider is tried first (Google outside CN, MyMemory in CN)
                    InlineTranslationEngine.HttpFetchOutcome.Failure
                } else if (url.contains("translate.googleapis.com")) {
                    InlineTranslationEngine.HttpFetchOutcome.Success(
                        """[[["See you at the coffee shop","咖啡店见",null,null,1]],null,"zh-CN"]"""
                    )
                } else if (url.contains("api.mymemory.translated.net")) {
                    InlineTranslationEngine.HttpFetchOutcome.Success(
                        """{"responseData":{"translatedText":"See you at the coffee shop"},"responseStatus":200}"""
                    )
                } else {
                    InlineTranslationEngine.HttpFetchOutcome.Failure
                }
            }
        )

        // Primary fails -> fails over deterministically to secondary regardless of Locale.getDefault()
        val r1 = engine.translate(dummyContext, "咖啡店见", TranslateDirection.ZH_TO_EN)
        assertEquals("See you at the coffee shop", r1.translated)
        assertFalse(r1.fromOfflineFallback)
        assertNull(r1.errorMessage)
        assertEquals(2, calls.get())
        assertEquals(
            setOf("translate.googleapis.com", "api.mymemory.translated.net"),
            seenHosts.toSet()
        )

        // Second identical call hits 15-minute LRU cache (zero extra HTTP)
        fakeNow += 60_000L
        val r2 = engine.translate(dummyContext, "咖啡店见", TranslateDirection.ZH_TO_EN)
        assertEquals("See you at the coffee shop", r2.translated)
        assertEquals(2, calls.get())

        // Both online providers fail -> offline fallback phrasebook catches "你好"
        allDown = true
        val r3 = engine.translate(dummyContext, "你好", TranslateDirection.AUTO_ZH_EN)
        assertEquals("Hello", r3.translated)
        assertTrue(r3.fromOfflineFallback)
        assertNull(r3.errorMessage)
    }

    // ==================== 3. KaomojiCatalog ====================

    @Test
    fun `KaomojiCatalog contains at least 150 distinct entries across all 9 emotion categories`() {
        val emotions = KaomojiCatalog.emotionCategories()
        assertEquals(9, emotions.size)
        for (cat in emotions) {
            val list = KaomojiCatalog.byCategory(cat)
            assertTrue("Category ${cat.id} should have >= 15 entries", list.size >= 15)
            assertTrue(list.all { it.isNotBlank() })
        }
        assertTrue(KaomojiCatalog.byCategory(KaomojiCategory.RECENT).isNotEmpty())
        assertTrue("Total kaomoji should be >= 150", KaomojiCatalog.all().size >= 150)
    }

    // ==================== 4. FancyTextTransformer ====================

    @Test
    fun `FancyTextTransformer transforms Latin digits strikethrough and CJK wrappers accurately`() {
        assertEquals("Hello 世界", FancyTextTransformer.transform("Hello 世界", FancyTextStyle.OFF))
        assertEquals("Ⓐⓑ①⓪", FancyTextTransformer.transform("Ab10", FancyTextStyle.BUBBLE))
        assertEquals("Ⓗⓘ 世界", FancyTextTransformer.transform("Hi 世界", FancyTextStyle.BUBBLE))
        assertEquals("𝐀𝐛𝟏", FancyTextTransformer.transform("Ab1", FancyTextStyle.BOLD_SERIF))
        assertEquals("𝒜ℬ𝒞ℯℊℴ", FancyTextTransformer.transform("ABCego", FancyTextStyle.SCRIPT))
        assertEquals("𝙰𝚋𝟷", FancyTextTransformer.transform("Ab1", FancyTextStyle.MONO))
        assertEquals("a\u0336b\u0336 c\u0336", FancyTextTransformer.transform("ab c", FancyTextStyle.STRIKETHROUGH))
        assertEquals("【测试文本】", FancyTextTransformer.transform("测试文本", FancyTextStyle.BRACKETS))
        assertEquals("✦星光✦", FancyTextTransformer.transform("星光", FancyTextStyle.SPARKLE))
        assertEquals("✿花语✿", FancyTextTransformer.transform("花语", FancyTextStyle.FLORAL))
        assertEquals("开心 (≧▽≦)", FancyTextTransformer.transform("开心", FancyTextStyle.KAOMOJI_TAIL))
    }

    // ==================== 5. ClipboardBigBangSegmenter ====================

    @Test
    fun `ClipboardBigBangSegmenter explodes Chinese shipping SMS into intact entities and joins in selection order`() {
        val sms = "【顺丰速运】收件人张三，电话13812345678，地址：北京市海淀区中关村大街1号，运单号SF123456789012，取件码829104，详情https://sf-express.com/t/123。"
        val tokens = ClipboardBigBangSegmenter.segment(sms)

        assertTrue(tokens.isNotEmpty())
        assertTrue(tokens.size <= 80)

        val phoneToken = tokens.firstOrNull { it.text == "13812345678" }
        assertNotNull("Phone entity should be intact", phoneToken)
        assertEquals(BigBangTokenKind.ENTITY_PHONE, phoneToken!!.kind)

        val trackingToken = tokens.firstOrNull { it.text == "SF123456789012" }
        assertNotNull("Tracking number should be intact", trackingToken)
        assertEquals(BigBangTokenKind.NUMBER_CODE, trackingToken!!.kind)

        val otpToken = tokens.firstOrNull { it.text == "829104" }
        assertNotNull("OTP should be intact", otpToken)
        assertEquals(BigBangTokenKind.ENTITY_OTP, otpToken!!.kind)

        val urlToken = tokens.firstOrNull { it.text == "https://sf-express.com/t/123" }
        assertNotNull("URL should be intact", urlToken)
        assertEquals(BigBangTokenKind.ENTITY_URL, urlToken!!.kind)

        // Ensure pure punctuation was excluded
        assertFalse(tokens.any { it.text == "，" || it.text == "：" || it.text == "。" })

        // Re-join selected chips preserving user's selection order and ignoring duplicate IDs
        val joined = ClipboardBigBangSegmenter.joinSelected(
            tokens = tokens,
            selectedIds = listOf(trackingToken.id, phoneToken.id, otpToken.id, phoneToken.id),
            separator = " "
        )
        assertEquals("SF123456789012 13812345678 829104", joined)
    }

    // ==================== 6. Recency Time-Decay & Alphanumeric UserDict ====================

    @Test
    fun `computeDecayedRecencyWeight ranks recent 2-hit word above stale 10-hit word`() {
        val nowMs = 1_800_000_000_000L
        val fiveMinAgo = nowMs - 5L * 60_000L
        val days180Ago = nowMs - 180L * 86_400_000L

        val recentWeight = computeDecayedRecencyWeight(
            hits = 2L,
            updatedAtMs = fiveMinAgo,
            nowMs = nowMs
        )
        val staleWeight = computeDecayedRecencyWeight(
            hits = 10L,
            updatedAtMs = days180Ago,
            nowMs = nowMs
        )

        assertTrue(
            "Recent 2-hit ($recentWeight) must clearly outrank stale 10-hit ($staleWeight)",
            recentWeight > staleWeight * 10.0
        )

        // Ancient 1-hit typo decays well below 0.1
        val ancientTypo = computeDecayedRecencyWeight(
            hits = 1L,
            updatedAtMs = days180Ago,
            nowMs = nowMs
        )
        assertTrue("Ancient 1-hit typo should decay near zero, got $ancientTypo", ancientTypo < 0.05)

        // Future timestamp clamps ageMs >= 0 safely
        val futureWeight = computeDecayedRecencyWeight(
            hits = 3L,
            updatedAtMs = nowMs + 60_000L,
            nowMs = nowMs
        )
        assertEquals(5.5, futureWeight, 0.001)
    }

    @Test
    fun `AndroidUserDict preserves alphanumeric keys like 5gwangluo and vwo50`() {
        val tmpDir = Files.createTempDirectory("nexime_alnum_dict_test").toFile()
        try {
            val dict = AndroidUserDict(File(tmpDir, "user_dict.sqlite"))
            try {
                dict.recordCommit("5gwangluo", "5G网络")
                dict.recordCommit("vwo50", "V我50")
                val span5g = dict.querySpanWords("5gwangluo", expectedChars = 4)
                val spanV50 = dict.querySpanWords("vwo50", expectedChars = 4)
                assertEquals(listOf("5G网络"), span5g.map { it.first })
                assertEquals(listOf("V我50"), spanV50.map { it.first })
            } finally {
                dict.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // ==================== 7. QuickPhraseTemplateExpander & QuickPhraseStore ====================

    @Test
    fun `QuickPhraseTemplateExpander expands date time weekday clipboard and strips clipboard when privacy hardened`() {
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, 2026)
            set(Calendar.MONTH, Calendar.NOVEMBER)
            set(Calendar.DAY_OF_MONTH, 29)
            set(Calendar.HOUR_OF_DAY, 9)
            set(Calendar.MINUTE, 5)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val ts = cal.timeInMillis
        val template = "日报 {date} ({cn_date} {weekday}) {time} 剪贴板:{clipboard}"

        val normal = QuickPhraseTemplateExpander.expand(
            template = template,
            clipboardText = "SECRET_OTP_9988",
            isPrivacyHardened = false,
            nowMillis = ts
        )
        assertEquals("日报 2026-11-29 (2026年11月29日 星期日) 09:05 剪贴板:SECRET_OTP_9988", normal)

        val hardened = QuickPhraseTemplateExpander.expand(
            template = template,
            clipboardText = "SECRET_OTP_9988",
            isPrivacyHardened = true,
            nowMillis = ts
        )
        assertEquals("日报 2026-11-29 (2026年11月29日 星期日) 09:05 剪贴板:", hardened)
        assertFalse(hardened.contains("SECRET_OTP_9988"))
        assertFalse(hardened.contains("{clipboard}"))
    }

    @Test
    fun `QuickPhraseStore provides categorized defaults and persists add pin remove atomically`() {
        val tmpDir = Files.createTempDirectory("nexime_quickphrase_test").toFile()
        val storeFile = File(tmpDir, "quick_phrases.json")
        try {
            val store1 = QuickPhraseStore(storeFile)
            val addedId: String
            try {
                assertTrue(store1.getAll().isNotEmpty())
                assertTrue(store1.byCategory(QuickPhraseCategory.REPLY).isNotEmpty())
                assertTrue(store1.byCategory(QuickPhraseCategory.WORK).isNotEmpty())

                val added = store1.addPhrase(
                    category = QuickPhraseCategory.CONTACT,
                    title = "公司地址",
                    content = "北京市海淀区中关村南大街",
                    pinned = false
                )
                assertNotNull(added)
                addedId = added!!.id
                assertTrue(store1.togglePin(addedId))
                assertTrue(store1.byCategory(QuickPhraseCategory.CONTACT).first().pinned)
            } finally {
                store1.close()
            }

            // Re-open from persisted JSON and verify round-trip + removal
            val store2 = QuickPhraseStore(storeFile)
            try {
                val restored = store2.getAll().firstOrNull { it.id == addedId }
                assertNotNull(restored)
                assertEquals("公司地址", restored!!.title)
                assertEquals("北京市海淀区中关村南大街", restored.content)
                assertTrue(restored.pinned)

                assertTrue(store2.removePhrase(addedId))
                assertNull(store2.getAll().firstOrNull { it.id == addedId })
            } finally {
                store2.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
