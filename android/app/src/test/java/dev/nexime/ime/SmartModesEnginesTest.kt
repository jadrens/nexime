package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

class SmartModesEnginesTest {

    // ==================== 1. Universal v Mode (Arithmetic, RMB/Numerals, Dates) ====================

    @Test
    fun `NeximeVModeEngine evaluates arithmetic expressions and full-width operators`() {
        val help = NeximeVModeEngine.queryVMode("v")
        assertTrue(help.isNotEmpty())
        assertTrue(help.first().text.contains("v+"))

        val mult = NeximeVModeEngine.queryVMode("v123*456")
        assertEquals("56088", mult.first().text)
        assertEquals("计算结果", mult.first().comment)
        assertTrue("Expected equation candidate, got $mult", mult.any { it.text == "123*456=56088" && it.comment == "含算式" })
        assertTrue("Expected Chinese numeral of integer result, got $mult", mult.any { it.text == "五万六千零八十八" })

        val paren = NeximeVModeEngine.queryVMode("v(12+8)/4")
        assertEquals("5", paren.first().text)
        assertTrue(paren.any { it.text == "(12+8)/4=5" })

        val fullWidth = NeximeVModeEngine.queryVMode("v（12+8）÷4")
        assertEquals("5", fullWidth.first().text)
    }

    @Test
    fun `NeximeVModeEngine formats RMB uppercase, lowercase numerals, uppercase numerals, and digits`() {
        val cands = NeximeVModeEngine.queryVMode("v1234.56")
        val texts = cands.map { it.text }
        assertEquals("壹仟贰佰叁拾肆元伍角陆分", cands[0].text)
        assertEquals("人民币大写", cands[0].comment)
        assertTrue("Expected lowercase Chinese numeral, got $texts", "一千二百三十四点五六" in texts)
        assertTrue("Expected uppercase Chinese numeral, got $texts", "壹仟贰佰叁拾肆点伍陆" in texts)
        assertTrue("Expected digit-by-digit reading, got $texts", "一二三四点五六" in texts)

        assertEquals("壹佰元整", NeximeVModeEngine.formatChineseRmb("100"))
        assertEquals("壹拾元零伍分", NeximeVModeEngine.formatChineseRmb("10.05"))
        assertEquals("伍角陆分", NeximeVModeEngine.formatChineseRmb("0.56"))
        assertEquals("零元整", NeximeVModeEngine.formatChineseRmb("0"))
        assertEquals("十五", NeximeVModeEngine.formatChineseLowerNumeral("15"))
    }

    @Test
    fun `NeximeVModeEngine formats Gregorian, Chinese numeral, ISO, weekday, and Lunar dates`() {
        val cands = NeximeVModeEngine.queryVMode("v2026.11.29")
        val texts = cands.map { it.text }
        assertTrue("Expected 2026年11月29日, got $texts", "2026年11月29日" in texts)
        assertTrue("Expected 二〇二六年十一月二十九日, got $texts", "二〇二六年十一月二十九日" in texts)
        assertTrue("Expected 2026-11-29, got $texts", "2026-11-29" in texts)
        assertTrue("Expected 星期日, got $texts", "星期日" in texts)
        assertTrue("Expected Lunar date with 丙午年, got $texts", texts.any { it.startsWith("农历十月") && it.contains("丙午年") })

        val cny = NeximeVModeEngine.queryVMode("v2026-02-17")
        assertTrue("Expected 农历正月初一 (丙午年), got ${cny.map { it.text }}", cny.any { it.text == "农历正月初一 (丙午年)" })
    }

    // ==================== 2. Chinese Lunar Calendar, 24 Solar Terms & Tone Marks ====================

    @Test
    fun `ChineseCalendarLogic computes accurate Lunar dates, leap months, 24 Solar Terms, and tone marks`() {
        // 2026-02-17 = 春节 (丙午年正月初一, 马年)
        val cny2026 = ChineseCalendarLogic.solarToLunar(2026, 2, 17)
        assertNotNull(cny2026)
        assertEquals(2026, cny2026!!.lunarYear)
        assertEquals(1, cny2026.lunarMonth)
        assertEquals(1, cny2026.lunarDay)
        assertFalse(cny2026.isLeapMonth)
        assertEquals("丙午年", cny2026.ganZhiYear)
        assertEquals("马", cny2026.zodiac)
        assertEquals("丙午年正月初一", cny2026.fullLunarText)
        assertEquals("农历正月初一", cny2026.shortLunarText)

        // 2026-09-25 = 中秋 (丙午年八月十五)
        val midAutumn2026 = ChineseCalendarLogic.solarToLunar(2026, 9, 25)
        assertNotNull(midAutumn2026)
        assertEquals("丙午年八月十五", midAutumn2026!!.fullLunarText)

        // 2026-11-28 = 丙午年十月二十, 2026-11-29 = 丙午年十月廿一 (astronomical Month 10 New Moon = 2026-11-09 15:03 CST)
        val nov28 = ChineseCalendarLogic.solarToLunar(2026, 11, 28)
        assertEquals("丙午年十月二十", nov28!!.fullLunarText)
        val nov29 = ChineseCalendarLogic.solarToLunar(2026, 11, 29)
        assertEquals("丙午年十月廿一", nov29!!.fullLunarText)

        // 2023-03-22 = 癸卯年闰二月初一 (leap month check)
        val leap2023 = ChineseCalendarLogic.solarToLunar(2023, 3, 22)
        assertNotNull(leap2023)
        assertTrue(leap2023!!.isLeapMonth)
        assertEquals("癸卯年闰二月初一", leap2023.fullLunarText)

        // 24 Solar Terms
        assertEquals("立春", ChineseCalendarLogic.getSolarTerm(2026, 2, 4))
        assertEquals("夏至", ChineseCalendarLogic.getSolarTerm(2026, 6, 21))
        assertEquals("冬至", ChineseCalendarLogic.getSolarTerm(2026, 12, 22))
        val termInfo = ChineseCalendarLogic.getSolarTermInfo(2026, 11, 29)
        assertNotNull(termInfo)
        assertNull(termInfo!!.todayTerm)
        assertEquals("大雪", termInfo.nextTermName)
        assertTrue(termInfo.nextSolarTermHint.contains("大雪"))

        // Chinese numeral date
        assertEquals("二〇二六年十一月二十九日", ChineseCalendarLogic.formatChineseNumeralDate(2026, 11, 29))

        // Tone-marked Pinyin conversion
        assertEquals("yàn", ChineseCalendarLogic.formatToneMarkPinyin("yan4"))
        assertEquals("dá", ChineseCalendarLogic.formatToneMarkPinyin("da2"))
        assertEquals("miǎo", ChineseCalendarLogic.formatToneMarkPinyin("miao3"))
        assertEquals("lǜ", ChineseCalendarLogic.formatToneMarkPinyin("lv4"))
        assertEquals("yī / yí / yì", ChineseCalendarLogic.formatToneMarkPinyin("yi1,yi2,yi4"))
        assertEquals("de / dí / dì", ChineseCalendarLogic.formatToneMarkPinyin("de5,di2,di4"))
    }

    // ==================== 3. Universal u Mode (Component-Split & 5-Stroke Lookup) ====================

    @Test
    fun `NeximeUModeEngine supports component-split chaizi, radical aliases, 5-stroke lookup, and tone comments`() {
        val toneMap = mapOf(
            "焱" to "yan4",
            "森" to "sen1",
            "龘" to "da2",
            "江" to "jiang1",
            "一" to "yi1,yi2,yi4",
            "的" to "de5,di2,di4"
        )
        val mockStrokes = mapOf(
            "hspnz" to listOf("的"),
            "h" to listOf("一")
        )

        val help = NeximeUModeEngine.queryUMode("u", { _, _ -> emptyList() }, { _, _ -> emptyList() }, { null })
        assertTrue(help.isNotEmpty())
        assertTrue(help.first().text.contains("u+拆字"))

        val yan = NeximeUModeEngine.queryUMode(
            rawInput = "uhuohuohuo",
            chaiziLookup = { _, _ -> emptyList() },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { toneMap[it] }
        )
        assertEquals("焱", yan.first().text)
        assertEquals("yàn", yan.first().comment)

        val sen = NeximeUModeEngine.queryUMode(
            rawInput = "umumumu",
            chaiziLookup = { _, _ -> emptyList() },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { toneMap[it] }
        )
        assertEquals("森", sen.first().text)
        assertEquals("sēn", sen.first().comment)

        val da = NeximeUModeEngine.queryUMode(
            rawInput = "ulonglonglong",
            chaiziLookup = { _, _ -> emptyList() },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { toneMap[it] }
        )
        assertEquals("龘", da.first().text)
        assertEquals("dá", da.first().comment)

        // Radical alias: `sandian` -> `shui` (`sandiangong` -> `shuigong` -> `江`)
        val jiang = NeximeUModeEngine.queryUMode(
            rawInput = "usandiangong",
            chaiziLookup = { _, _ -> emptyList() },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { toneMap[it] }
        )
        assertTrue("Expected 江 via radical alias, got ${jiang.map { it.text }}", jiang.any { it.text == "江" && it.comment == "jiāng" })

        // 5-stroke lookup mode (`uhspnz`)
        val strokeCands = NeximeUModeEngine.queryUMode(
            rawInput = "uhspnz",
            chaiziLookup = { _, _ -> emptyList() },
            strokeLookup = { pat, _ -> mockStrokes[pat].orEmpty() },
            toneLookup = { toneMap[it] }
        )
        assertEquals("的", strokeCands.first().text)
        assertEquals("de / dí / dì", strokeCands.first().comment)
    }

    // ==================== 4. Offline Handwriting Stroke Recognizer ====================

    @Test
    fun `HandwritingStrokeRecognizer classifies all 5 canonical strokes and recognizes multi-stroke characters`() {
        val horiz = listOf(
            HandwritingStrokeRecognizer.InkPoint(10f, 50f),
            HandwritingStrokeRecognizer.InkPoint(60f, 51f),
            HandwritingStrokeRecognizer.InkPoint(120f, 49f)
        )
        val vert = listOf(
            HandwritingStrokeRecognizer.InkPoint(60f, 10f),
            HandwritingStrokeRecognizer.InkPoint(61f, 60f),
            HandwritingStrokeRecognizer.InkPoint(59f, 120f)
        )
        val pie = listOf(
            HandwritingStrokeRecognizer.InkPoint(100f, 10f),
            HandwritingStrokeRecognizer.InkPoint(65f, 55f),
            HandwritingStrokeRecognizer.InkPoint(30f, 105f)
        )
        val na = listOf(
            HandwritingStrokeRecognizer.InkPoint(20f, 10f),
            HandwritingStrokeRecognizer.InkPoint(60f, 55f),
            HandwritingStrokeRecognizer.InkPoint(105f, 100f)
        )
        val zhe = listOf(
            HandwritingStrokeRecognizer.InkPoint(15f, 20f),
            HandwritingStrokeRecognizer.InkPoint(95f, 20f),
            HandwritingStrokeRecognizer.InkPoint(95f, 105f)
        )

        assertEquals('h', HandwritingStrokeRecognizer.classifyStroke(horiz))
        assertEquals('s', HandwritingStrokeRecognizer.classifyStroke(vert))
        assertEquals('p', HandwritingStrokeRecognizer.classifyStroke(pie))
        assertEquals('n', HandwritingStrokeRecognizer.classifyStroke(na))
        assertEquals('z', HandwritingStrokeRecognizer.classifyStroke(zhe))

        // `口` = 竖 + 横折 + 横 (`szh`)
        val kouStrokes = listOf(vert, zhe, horiz)
        assertEquals("szh", HandwritingStrokeRecognizer.strokesToCode(kouStrokes))

        val strokeDb = mapOf("szh" to listOf("口"), "hs" to listOf("十"))
        val recognized = HandwritingStrokeRecognizer.recognize(
            strokes = kouStrokes,
            strokeLookup = { code, _ -> strokeDb[code].orEmpty() },
            exactStrokeCountLookup = { _, code, _ -> strokeDb[code].orEmpty() },
            toneLookup = { if (it == "口") "kou3" else null }
        )
        assertEquals("口", recognized.first().text)
        assertEquals("kǒu", recognized.first().comment)
        assertEquals("handwriting", recognized.first().source)
    }

    // ==================== 5. Mixed Alphanumeric Chinese Terms Engine ====================

    @Test
    fun `NeximeMixedTermsEngine resolves curated terms, digit-context terms, and dynamic prefix splits`() {
        assertEquals("B站", NeximeMixedTermsEngine.queryMixedTerms("bzhan").firstOrNull()?.text)
        assertEquals("K歌", NeximeMixedTermsEngine.queryMixedTerms("kge").firstOrNull()?.text)
        assertEquals("T恤", NeximeMixedTermsEngine.queryMixedTerms("txu").firstOrNull()?.text)
        assertEquals("U盘", NeximeMixedTermsEngine.queryMixedTerms("upan").firstOrNull()?.text)
        assertEquals("WiFi密码", NeximeMixedTermsEngine.queryMixedTerms("wifimima").firstOrNull()?.text)
        assertEquals("DeepSeek", NeximeMixedTermsEngine.queryMixedTerms("deepseek").firstOrNull()?.text)
        assertEquals("V我50", NeximeMixedTermsEngine.queryMixedTerms("vwo").firstOrNull()?.text)

        // Digit-context mixed completions (`"3"` + `"ddayin"` -> `"D打印"`, `"5"` + `"gwangluo"` -> `"G网络"`)
        assertEquals("D打印", NeximeMixedTermsEngine.queryMixedTerms("ddayin", prevChar = '3').firstOrNull()?.text)
        assertEquals("G网络", NeximeMixedTermsEngine.queryMixedTerms("gwangluo", prevChar = '5').firstOrNull()?.text)
        assertEquals("S店", NeximeMixedTermsEngine.queryMixedTerms("sdian", prevChar = '4').firstOrNull()?.text)

        // Dynamic prefix-split combinator (`wifi` + `lianjie` -> `WiFi连接`)
        val dyn = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "wifilianjie",
            prevChar = null,
            tailLookup = { tail ->
                if (tail == "lianjie") listOf(RichCandidate("t1", "连接", score = 190.0)) else emptyList()
            }
        )
        assertTrue("Expected WiFi连接, got ${dyn.map { it.text }}", dyn.any { it.text == "WiFi连接" })

        // Normal Pinyin words must NOT be hijacked by single-letter prefix splits
        val normalPinyin = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "kaishi",
            prevChar = null,
            tailLookup = { listOf(RichCandidate("t1", "爱是", score = 180.0)) }
        )
        assertTrue("Expected empty mixed hits for normal Pinyin 'kaishi', got $normalPinyin", normalPinyin.isEmpty())
    }

    // ==================== 6. Chinese Smart Punctuation & Expanded Auto-Pair ====================

    @Test
    fun `resolveChineseSmartPunctuation handles digit decimals, closing skip-over, and expanded pairs`() {
        // Digit-context half-width conversion
        val dotAfterDigit = resolveChineseSmartPunctuation(
            inputChar = '。',
            textBeforeCursor = "3",
            textAfterCursor = "",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNotNull(dotAfterDigit)
        assertEquals(".", dotAfterDigit!!.commitText)

        val colonAfterDigit = resolveChineseSmartPunctuation(
            inputChar = '：',
            textBeforeCursor = "12",
            textAfterCursor = "",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNotNull(colonAfterDigit)
        assertEquals(":", colonAfterDigit!!.commitText)

        // Non-digit period is NOT altered
        val dotAfterHanzi = resolveChineseSmartPunctuation(
            inputChar = '。',
            textBeforeCursor = "你好",
            textAfterCursor = "",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNull(dotAfterHanzi)

        // Closing delimiter skip-over (`（测试` + `）` with after `）` -> cursorForwardOffset = 1)
        val skipParen = resolveChineseSmartPunctuation(
            inputChar = '）',
            textBeforeCursor = "（测试",
            textAfterCursor = "）",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNotNull(skipParen)
        assertEquals("", skipParen!!.commitText)
        assertEquals(1, skipParen.cursorForwardOffset)

        // Quote skip-over (`“测试` + `"` with after `”` -> cursorForwardOffset = 1, NO nested `“”`)
        val skipQuote = resolveChineseSmartPunctuation(
            inputChar = '"',
            textBeforeCursor = "“测试",
            textAfterCursor = "”",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNotNull(skipQuote)
        assertEquals("", skipQuote!!.commitText)
        assertEquals(1, skipQuote.cursorForwardOffset)

        // Single quote skip-over (`‘测试` + `'` with after `’` -> cursorForwardOffset = 1)
        val skipSingleQuote = resolveChineseSmartPunctuation(
            inputChar = '\'',
            textBeforeCursor = "‘测试",
            textAfterCursor = "’",
            smartDigitPunctEnabled = true,
            autoPairEnabled = true
        )
        assertNotNull(skipSingleQuote)
        assertEquals("", skipSingleQuote!!.commitText)
        assertEquals(1, skipSingleQuote.cursorForwardOffset)

        // Expanded auto-pairs & empty-pair Backspace (`「」`, `『』`, `‘’`, `{}`)
        for ((open, pair) in mapOf('「' to "「」", '『' to "『』", '‘' to "‘’", '{' to "{}")) {
            val edit = resolveChineseSmartPunctuation(open, "", "", smartDigitPunctEnabled = true, autoPairEnabled = true)
            assertNotNull("Expected auto-pair for $open", edit)
            assertEquals(pair, edit!!.commitText)
            assertEquals(1, edit.cursorBackOffset)
            assertTrue(shouldDeleteEmptyPairOnBackspace(pair[0], pair[1]))
        }
    }

    // ==================== 7. Recency-Decayed Bigrams, Idiom Completions & Lexicon Upgrades ====================

    @Test
    fun `PhoneticAutocorrectAndNextWordEngine applies recency decay and idiom or proverb completions`() {
        val now = 1_750_000_000_000L
        val recentWeight = PhoneticAutocorrectAndNextWordEngine.computeRecencyDecayedWeight(
            hits = 1,
            updatedAtMs = now - 60_000L, // 1 min ago
            nowMs = now
        )
        val staleWeight = PhoneticAutocorrectAndNextWordEngine.computeRecencyDecayedWeight(
            hits = 5,
            updatedAtMs = now - 63L * 86_400_000L, // 63 days ago (3 half-lives -> 5 * 0.125 = 0.625)
            nowMs = now
        )
        assertTrue(
            "Expected recent hit ($recentWeight) to outrank stale 63-day old bigram ($staleWeight)",
            recentWeight > staleWeight
        )

        val engine = PhoneticAutocorrectAndNextWordEngine(
            baseSqliteFile = File("/nonexistent/nexime_test_base.sqlite"),
            userSqliteFile = File("/nonexistent/nexime_test_user.sqlite")
        )
        try {
            assertEquals("风顺", engine.predictNextWords("一帆").firstOrNull()?.text)
            assertEquals("添足", engine.predictNextWords("画蛇").firstOrNull()?.text)
            assertEquals("焉知非福", engine.predictNextWords("塞翁失马").firstOrNull()?.text)
            assertEquals("各显神通", engine.predictNextWords("八仙过海").firstOrNull()?.text)
            assertEquals("始于足下", engine.predictNextWords("千里之行").firstOrNull()?.text)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `AndroidPhaseZeroLexicon supports upgraded R-mode, Lunar shortcuts, T9 span tagging, and phonetic verification`() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            // R1234.56 emits uppercase RMB + lowercase CN numerals + digit-by-digit
            val rmb = lexicon.queryRimeToolsOrNull("R1234.56")
            assertNotNull(rmb)
            assertEquals("壹仟贰佰叁拾肆元伍角陆分", rmb!![0].text)
            assertTrue(rmb.any { it.text == "一千二百三十四点五六" })
            assertTrue(rmb.any { it.text == "一二三四点五六" })

            // Phonetic shortcuts across Quanpin & Shuangpin (`nongli`, `jintian`, `uijm`, `jieqi`)
            val nlExp = ShuangpinDecoder.expandInputBySchema("nongli", "quanpin")
            val nlCands = lexicon.querySync(nlExp, rawInput = "nongli", schemaId = "quanpin", limit = 20)
            assertTrue("Expected 农历 candidate for 'nongli', got $nlCands", nlCands.any { it.text.startsWith("农历") })

            val uijmExp = ShuangpinDecoder.expandInputBySchema("uijm", "microsoft")
            val uijmCands = lexicon.querySync(uijmExp, rawInput = "uijm", schemaId = "microsoft", limit = 20)
            assertTrue("Expected HH:mm time candidate for Shuangpin 'uijm', got $uijmCands", uijmCands.any { it.text.matches(Regex("\\d{2}:\\d{2}")) })

            val jqExp = ShuangpinDecoder.expandInputBySchema("jieqi", "quanpin")
            val jqCands = lexicon.querySync(jqExp, rawInput = "jieqi", schemaId = "quanpin", limit = 20)
            assertTrue("Expected solar term candidate for 'jieqi', got $jqCands", jqCands.any { it.source == "plugin" })

            // T9 query tags matchedSyllables & consumedRawLength
            val (_, t9Cands) = lexicon.queryT9Sync(
                digits = "64426",
                userSpanLookup = { _, _ -> emptyList() }
            )
            val topT9 = t9Cands.firstOrNull()
            assertNotNull(topT9)
            assertEquals("你好", topT9!!.text)
            assertEquals(5, topT9.consumedRawLength)
            assertEquals(listOf("ni", "hao"), topT9.matchedSyllables)

            // 4-char idiom Jianpin fallback
            val xxsc = lexicon.lookupJianpin("xxsc")
            assertEquals("心想事成", xxsc.firstOrNull()?.first)

            // Phonetic verification (`verifyPhoneticMatch`)
            lexicon.mergeExtraCharPinyinForTest(
                listOf(
                    "黑" to "hei",
                    "神" to "shen",
                    "话" to "hua",
                    "悟" to "wu",
                    "空" to "kong",
                    "钟" to "zhong",
                    "馗" to "kui",
                    "知" to "zhi",
                    "识" to "shi"
                )
            )
            assertTrue(lexicon.verifyPhoneticMatch("黑神话悟空", listOf("hei", "shen", "hua", "wu", "kong")))
            assertFalse(lexicon.verifyPhoneticMatch("黑神话钟馗", listOf("hei", "shen", "hua", "wu", "kong")))
            assertTrue(lexicon.verifyPhoneticMatch("知识", listOf("zi", "shi"), FuzzyPinyinConfig(enabled = true, zZh = true)))
            assertFalse(lexicon.verifyPhoneticMatch("知识", listOf("zi", "shi"), FuzzyPinyinConfig.DISABLED))
        } finally {
            lexicon.close()
        }
    }

    // ==================== 8. .dict_bundle_v8 Zero-Regression Integrity Check ====================

    @Test
    fun `dict_bundle_v8 SQLite asset preserves all 37 Rank-0 words, medical and STEM domain terms, and chaizi stroke tables`() {
        val assetGz = listOf(
            File("src/main/assets/dict/rime_base_words.sqlite.gz"),
            File("app/src/main/assets/dict/rime_base_words.sqlite.gz")
        ).firstOrNull { it.exists() && it.isFile && it.length() > 1_000_000L } ?: return

        val pythonAvailable = runCatching {
            val p = ProcessBuilder("python3", "--version").redirectErrorStream(true).start()
            p.waitFor() == 0
        }.getOrDefault(false)
        if (!pythonAvailable) return

        val tmpDb = File.createTempFile("nexime_v8_verify_", ".sqlite")
        try {
            GZIPInputStream(BufferedInputStream(FileInputStream(assetGz), 64 * 1024)).use { gz ->
                FileOutputStream(tmpDb).use { out ->
                    gz.copyTo(out, 64 * 1024)
                }
            }

            val pyScript = """
                import sqlite3, sys
                con = sqlite3.connect(sys.argv[1])
                checks = [
                    ('bama', '爸妈'), ('haixing', '还行'), ('shule', '输了'), ('jidong', '激动'),
                    ('baojing', '报警'), ('lingshi', '零食'), ('baise', '白色'), ('meizhou', '每周'),
                    ('xingtai', '形态'), ('xiangxi', '详细'), ('jinhua', '进化'), ('xinyang', '信仰'),
                    ('beijing', '北京'), ('suzhou', '苏州'), ('xihu', '西湖'), ('taishan', '泰山'),
                    ('chengdu', '成都'), ('yuanshen', '原神'),
                    ('shanghai', '上海'), ('guangzhou', '广州'), ('shenzhen', '深圳'), ('hangzhou', '杭州'),
                    ('nanjing', '南京'), ('wuhan', '武汉'), ('chongqing', '重庆'), ('xian', '西安'),
                    ('tianjin', '天津')
                ]
                assert len(checks) == 27
                for py, expected in checks:
                    row = con.execute('SELECT word FROM base_words WHERE py=? AND rank=0', (py,)).fetchone()
                    assert row is not None and row[0] == expected, f'Rank-0 mismatch for {py}: expected {expected}, got {row}'

                r2_collisions = [
                    ('dazi', '打字'), ('gaode', '高的'), ('xiangjie', '详解'), ('dangzai', '挡在'),
                    ('wuyuan', '无缘'), ('xinyu', '信誉'), ('fuyang', '抚养'), ('ganzi', '杆子'),
                    ('guyuan', '雇员'), ('benxi', '本息')
                ]
                assert len(r2_collisions) == 10
                for py, expected in r2_collisions:
                    row = con.execute('SELECT word FROM base_words WHERE py=? AND rank=0', (py,)).fetchone()
                    assert row is not None and row[0] == expected, f'Round 2 collision mismatch for {py}: expected {expected}, got {row}'

                domain_med_stem = [
                    ('zuoquenuoyuntongcimipian', '左炔诺孕酮雌醚片'),
                    ('zuoquenuoyuntongquecimipian', '左炔诺孕酮炔雌醚片'),
                    ('cimipian', '雌醚片'),
                    ('quecimi', '炔雌醚'),
                    ('wusuancierchun', '戊酸雌二醇'),
                    ('cusuanhuanbingyuntong', '醋酸环丙孕酮'),
                    ('simeigelutai', '司美格鲁肽'),
                    ('duiyixiananjifen', '对乙酰氨基酚'),
                    ('tiduxiajiang', '梯度下降')
                ]
                for py, expected in domain_med_stem:
                    row = con.execute('SELECT word FROM base_words WHERE py=? AND rank=0', (py,)).fetchone()
                    assert row is not None and row[0] == expected, f'Domain medical/STEM Rank-0 mismatch for {py}: expected {expected}, got {row}'

                assert con.execute('SELECT count(*) FROM base_words').fetchone()[0] > 750000
                assert con.execute('SELECT count(*) FROM char_strokes').fetchone()[0] > 40000
                assert con.execute('SELECT strokes, stroke_count FROM char_strokes WHERE ch=?', ('一',)).fetchone() == ('h', 1)

                assert con.execute('SELECT count(*) FROM char_tones').fetchone()[0] > 40000
                assert con.execute('SELECT tone_readings FROM char_tones WHERE ch=?', ('焱',)).fetchone() == ('yan4',)
                assert con.execute('SELECT tone_readings FROM char_tones WHERE ch=?', ('龘',)).fetchone() == ('da2',)
                for neutral_ch in ('吗', '们', '呗'):
                    tone_row = con.execute('SELECT tone_readings FROM char_tones WHERE ch=?', (neutral_ch,)).fetchone()
                    assert tone_row is not None and tone_row[0], f'Missing char_tones entry for {neutral_ch}'

                assert con.execute('SELECT count(*) FROM radical_chaizi').fetchone()[0] > 60000
                assert con.execute('SELECT ch FROM radical_chaizi WHERE code=? AND rank=0', ('huohuohuo',)).fetchone() == ('焱',)
                assert con.execute('SELECT ch FROM radical_chaizi WHERE code=? AND rank=0', ('mumumu',)).fetchone() == ('森',)
                assert con.execute('SELECT ch FROM radical_chaizi WHERE code=? AND rank=0', ('longlonglong',)).fetchone() == ('龘',)
                print('DICT_V8_OK')
            """.trimIndent()

            val proc = ProcessBuilder("python3", "-c", pyScript, tmpDb.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val exitCode = proc.waitFor()
            assertEquals("dict_bundle_v8 verification failed: $output", 0, exitCode)
            assertTrue("Expected DICT_V8_OK in output, got: $output", output.contains("DICT_V8_OK"))
        } finally {
            runCatching { tmpDb.delete() }
        }
    }

    // ==================== 9. Smart Modes Round 2 Regression Tests ====================

    @Test
    fun `ChineseCalendarLogic solarToLunar verifies 2025 leap-6th-month and 2023 leap-2nd-month astronomical dates`() {
        val cases = listOf(
            Triple(2025, 1, 29) to ("乙巳年正月初一" to false),
            Triple(2025, 7, 25) to ("乙巳年闰六月初一" to true),
            Triple(2025, 10, 6) to ("乙巳年八月十五" to false),
            Triple(2025, 12, 31) to ("乙巳年冬月十二" to false),
            Triple(2023, 3, 22) to ("癸卯年闰二月初一" to true),
            Triple(2023, 4, 20) to ("癸卯年三月初一" to false)
        )
        for ((ymd, expected) in cases) {
            val (y, m, d) = ymd
            val (expectedText, expectedLeap) = expected
            val lunar = ChineseCalendarLogic.solarToLunar(y, m, d)
            assertNotNull("Expected non-null LunarDate for $y-$m-$d", lunar)
            assertEquals("Full lunar text mismatch for $y-$m-$d", expectedText, lunar!!.fullLunarText)
            assertEquals("Leap month flag mismatch for $y-$m-$d", expectedLeap, lunar.isLeapMonth)
        }
    }

    @Test
    fun `NeximeMixedTermsEngine gates Shuangpin single-letter prefixes, lowers bili priority, and prioritizes upan`() {
        val shuangpinCases = mapOf(
            "krui" to ("瑞" to "K瑞"),
            "xdiu" to ("丢" to "X丢"),
            "uzui" to ("最" to "U最"),
            "tsui" to ("岁" to "T岁")
        )
        for ((raw, pair) in shuangpinCases) {
            val (tailHanzi, forbidden) = pair
            val hits = NeximeMixedTermsEngine.queryMixedTerms(
                rawInput = raw,
                prevChar = null,
                isShuangpin = true,
                hasExactBaseWord = false,
                tailLookup = { listOf(RichCandidate("t_$raw", tailHanzi, score = 195.0)) }
            )
            assertTrue(
                "Shuangpin '$raw' must NOT emit synthetic '$forbidden', got $hits",
                hits.none { it.text == forbidden }
            )
        }

        // Exact base word gate in Quanpin also suppresses single-letter prefix splits
        val gatedQuanpin = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "krui",
            prevChar = null,
            isShuangpin = false,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_krui", "瑞", score = 195.0)) }
        )
        assertTrue("Expected empty mixed hits when hasExactBaseWord=true, got $gatedQuanpin", gatedQuanpin.isEmpty())

        // `bili` stays strictly below exact #1 Hanzi (`比例` ~199.55) while placing `B站` cleanly at #2 above `笔力` (~193.15)
        val biliHits = NeximeMixedTermsEngine.queryMixedTerms("bili")
        val bZhan = biliHits.firstOrNull { it.text == "B站" }
        assertNotNull("Expected B站 hit for bili, got $biliHits", bZhan)
        assertTrue("Expected B站 score (${bZhan!!.score}) >= 194.0", bZhan.score >= 194.0)
        for (hit in biliHits) {
            assertTrue("Expected bili hit '${hit.text}' score (${hit.score}) < 198.0", hit.score < 198.0)
        }

        // `upan` returns `U盘` with score >= 215.0 (beating prefix-only chaizi)
        val upanHits = NeximeMixedTermsEngine.queryMixedTerms("upan")
        val uPan = upanHits.firstOrNull { it.text == "U盘" }
        assertNotNull("Expected U盘 hit for upan, got $upanHits", uPan)
        assertTrue("Expected U盘 score (${uPan!!.score}) >= 215.0", uPan.score >= 215.0)
    }

    @Test
    fun `NeximeUModeEngine ranks exact chaizi above curated mixed terms and prefix-only chaizi below`() {
        // Prefix-only chaizi (`upan` -> prefix match `pandao` -> `蒯`) must score < 160.0 so `U盘` (220.0) wins #1
        val prefixHits = NeximeUModeEngine.queryUMode(
            rawInput = "upan",
            chaiziLookup = { _, _ -> listOf("蒯") },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { if (it == "蒯") "kuai3" else null },
            exactChaiziLookup = { _, _ -> emptyList() }
        )
        val kuai = prefixHits.firstOrNull { it.text == "蒯" }
        assertNotNull("Expected prefix chaizi candidate 蒯, got $prefixHits", kuai)
        assertTrue("Expected prefix-only chaizi score (${kuai!!.score}) < 160.0", kuai.score < 160.0)

        val upanMixed = NeximeMixedTermsEngine.queryMixedTerms("upan").first { it.text == "U盘" }
        assertTrue(
            "Expected U盘 (${upanMixed.score}) to outrank prefix-only chaizi 蒯 (${kuai.score})",
            upanMixed.score > kuai.score
        )

        // Exact chaizi (`uhuohuohuo` -> `焱`) must score >= 230.0 (staying #1 above mixed terms)
        val exactHits = NeximeUModeEngine.queryUMode(
            rawInput = "uhuohuohuo",
            chaiziLookup = { code, _ -> if (code == "huohuohuo") listOf("焱") else emptyList() },
            strokeLookup = { _, _ -> emptyList() },
            toneLookup = { if (it == "焱") "yan4" else null },
            exactChaiziLookup = { code, _ -> if (code == "huohuohuo") listOf("焱") else emptyList() }
        )
        val yan = exactHits.firstOrNull()
        assertNotNull("Expected exact chaizi candidate 焱, got $exactHits", yan)
        assertEquals("焱", yan!!.text)
        assertTrue("Expected exact chaizi 焱 score (${yan.score}) >= 230.0", yan.score >= 230.0)
    }

    // ==================== 10. Smart Modes Round 3 Final Closure Regression Tests ====================

    @Test
    fun `NeximeMixedTermsEngine Rule 2 and Rule 3 never hijack Shuangpin syllables or exact Quanpin words`() {
        // Shuangpin 2-letter prefixes (`qq`, `aa`, `ip`) must never trigger Rule 3
        val qqmi = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "qqmi",
            isShuangpin = true,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_mi", "米", score = 195.0)) }
        )
        assertTrue("Shuangpin 'qqmi' must emit ZERO QQ hits, got $qqmi", qqmi.none { it.text.startsWith("QQ") })

        val aayi = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "aayi",
            isShuangpin = true,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_yi", "一", score = 195.0)) }
        )
        assertTrue("Shuangpin 'aayi' must emit ZERO AA hits, got $aayi", aayi.none { it.text.startsWith("AA") })

        val ipji = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "ipji",
            isShuangpin = true,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_ji", "机", score = 195.0)) }
        )
        assertTrue("Shuangpin 'ipji' must emit ZERO IP hits, got $ipji", ipji.none { it.text.startsWith("IP") })

        // Quanpin ambiguous short prefix (`sim`) suppressed when exact base word (`四门`) exists
        val simen = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "simen",
            isShuangpin = false,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_en", "恩", score = 195.0)) }
        )
        assertTrue("Quanpin exact word 'simen' must emit ZERO SIM hits, got $simen", simen.none { it.text.startsWith("SIM") })

        // Rule 2: Shuangpin `upan` with exact base word (`顺安`) drops below exact base_words (< 190.0),
        // while Quanpin `upan` stays >= 215.0
        val shuangpinUpan = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "upan",
            isShuangpin = true,
            hasExactBaseWord = true
        ).firstOrNull { it.text == "U盘" }
        assertNotNull("Expected U盘 hit in Shuangpin upan", shuangpinUpan)
        assertTrue(
            "Expected Shuangpin exact-word U盘 score (${shuangpinUpan!!.score}) < 190.0",
            shuangpinUpan.score < 190.0
        )

        val quanpinUpan = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "upan",
            isShuangpin = false,
            hasExactBaseWord = false
        ).firstOrNull { it.text == "U盘" }
        assertNotNull("Expected U盘 hit in Quanpin upan", quanpinUpan)
        assertTrue(
            "Expected Quanpin U盘 score (${quanpinUpan!!.score}) >= 215.0",
            quanpinUpan.score >= 215.0
        )

        // Non-colliding Quanpin `wifimima` remains >= 200.0
        val wifiMima = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "wifimima",
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_mima", "密码", score = 198.0)) }
        ).firstOrNull { it.text == "WiFi密码" }
        assertNotNull("Expected WiFi密码 hit for wifimima", wifiMima)
        assertTrue(
            "Expected WiFi密码 score (${wifiMima!!.score}) >= 200.0",
            wifiMima.score >= 200.0
        )
    }

    @Test
    fun `NeximeMixedTermsEngine Rule 4 blocks post-digit Chinese hijacks and tags mix_ctx_s1 IDs`() {
        val shui = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "shui",
            prevChar = '3',
            isShuangpin = false,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_hui", "会", score = 195.0)) }
        )
        assertTrue("Post-digit '3'+'shui' must emit ZERO S会, got $shui", shui.none { it.text == "S会" })

        val geren = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "geren",
            prevChar = '3',
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_eren", "恶人", score = 195.0)) }
        )
        assertTrue("Post-digit '3'+'geren' must emit ZERO G恶人, got $geren", geren.none { it.text == "G恶人" })

        val dan = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "dan",
            prevChar = '5',
            isShuangpin = false,
            hasExactBaseWord = true,
            tailLookup = { listOf(RichCandidate("t_an", "安", score = 195.0)) }
        )
        assertTrue("Post-digit '5'+'dan' must emit ZERO D安, got $dan", dan.none { it.text == "D安" })

        // True digit-context single-letter mixed term (`3` + `dmo` -> `D模`) succeeds with `mix_ctx_` ID
        val dmo = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "dmo",
            prevChar = '3',
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_mo", "模", score = 195.0)) }
        ).firstOrNull { it.text == "D模" }
        assertNotNull("Expected D模 for '3'+'dmo'", dmo)
        assertTrue(
            "Expected digit-context single-letter ID to start with 'mix_ctx_', got '${dmo!!.id}'",
            dmo.id.startsWith("mix_ctx_")
        )

        // Round 4 P1-1 & P2-1: standalone 'a' syllable (`啊`/`阿`) and `sim` prefix must NEVER outrank sentence_dag (188.0)
        val aBushi = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "abushi",
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_bushi", "不是", score = 195.0)) }
        ).firstOrNull { it.text == "A不是" }
        assertTrue(
            "Expected 'abushi' A不是 to stay strictly below sentence_dag (188.0), got $aBushi",
            aBushi == null || aBushi.score < 188.0
        )

        val aHaoba = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "ahaoba",
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_haoba", "好吧", score = 195.0)) }
        ).firstOrNull { it.text == "A好吧" }
        assertTrue(
            "Expected 'ahaoba' A好吧 to stay strictly below sentence_dag (188.0), got $aHaoba",
            aHaoba == null || aHaoba.score < 188.0
        )

        val aDui = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "adui",
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_dui", "对", score = 195.0)) }
        ).firstOrNull { it.text == "A对" }
        assertTrue(
            "Expected 'adui' A对 to stay strictly below sentence_dag (188.0), got $aDui",
            aDui == null || aDui.score < 188.0
        )

        val simEnde = NeximeMixedTermsEngine.queryMixedTerms(
            rawInput = "simende",
            isShuangpin = false,
            hasExactBaseWord = false,
            tailLookup = { listOf(RichCandidate("t_ende", "恩的", score = 190.0)) }
        ).firstOrNull { it.text == "SIM恩的" }
        assertTrue(
            "Expected 'simende' SIM恩的 to stay strictly below sentence_dag (188.0), got $simEnde",
            simEnde == null || simEnde.score < 188.0
        )
    }

    @Test
    fun `AndroidPhaseZeroLexicon T9 preserves true matchedSyllables, pure-digit consumedRawLength, and singleCharPriority tones`() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            lexicon.awaitBackgroundLoadForTest()

            // 1. True per-entry matchedSyllables on homophone-digit T9 words
            lexicon.setT9WordIndexForTest(
                mapOf(
                    "466474" to listOf(
                        AndroidPhaseZeroLexicon.T9IndexEntry("公司", 950_000.0, listOf("gong", "si")),
                        AndroidPhaseZeroLexicon.T9IndexEntry("红旗", 720_000.0, listOf("hong", "qi"))
                    ),
                    "486542" to listOf(
                        AndroidPhaseZeroLexicon.T9IndexEntry("国家", 980_000.0, listOf("guo", "jia")),
                        AndroidPhaseZeroLexicon.T9IndexEntry("货架", 510_000.0, listOf("huo", "jia"))
                    )
                )
            )
            val (_, cands466474) = lexicon.queryT9Sync("466474")
            val gongSi = cands466474.firstOrNull { it.text == "公司" }
            val hongQi = cands466474.firstOrNull { it.text == "红旗" }
            assertNotNull("Expected 公司 in 466474 results", gongSi)
            assertNotNull("Expected 红旗 in 466474 results", hongQi)
            assertEquals(listOf("gong", "si"), gongSi!!.matchedSyllables)
            assertEquals(listOf("hong", "qi"), hongQi!!.matchedSyllables)

            val (_, cands486542) = lexicon.queryT9Sync("486542")
            val guoJia = cands486542.firstOrNull { it.text == "国家" }
            val huoJia = cands486542.firstOrNull { it.text == "货架" }
            assertNotNull("Expected 国家 in 486542 results", guoJia)
            assertNotNull("Expected 货架 in 486542 results", huoJia)
            assertEquals(listOf("guo", "jia"), guoJia!!.matchedSyllables)
            assertEquals(listOf("huo", "jia"), huoJia!!.matchedSyllables)

            // 2. Explicit `'` delimiter T9 input uses pure-digit consumedRawLength (never counts `'`)
            val (_, delimCands) = lexicon.queryT9Sync(
                digits = "94'26'426",
                userDictQuery = { exp ->
                    if (exp.syllables == listOf("xi", "an", "hao")) {
                        listOf(
                            RichCandidate("u_xianhao", "西安好", score = 210.0, source = "user_dict", consumedSyllables = 3),
                            RichCandidate("u_xian", "西安", score = 200.0, source = "user_dict", consumedSyllables = 2)
                        )
                    } else {
                        emptyList()
                    }
                }
            )
            val xiAn = delimCands.firstOrNull { it.text == "西安" }
            val xiAnHao = delimCands.firstOrNull { it.text == "西安好" }
            assertNotNull("Expected partial 西安 for 94'26'426", xiAn)
            assertNotNull("Expected full 西安好 for 94'26'426", xiAnHao)
            assertEquals("Pure-digit consumedRawLength for 西安 must be 4 (not 5)", 4, xiAn!!.consumedRawLength)
            assertEquals("Pure-digit consumedRawLength for 西安好 must be 7 (not 9)", 7, xiAnHao!!.consumedRawLength)

            // 3. Multi-syllable T9 singleCharPriority forwards toneMask & strokeCount to single-char candidates
            lexicon.mergeExtraCharPinyinForTest(
                listOf("你" to "ni", "泥" to "ni", "拟" to "ni", "尼" to "ni")
            )
            lexicon.putToneAndStrokeForTest("你", "ni3", 7)
            lexicon.putToneAndStrokeForTest("泥", "ni2", 8)
            lexicon.putToneAndStrokeForTest("拟", "ni3", 7)
            lexicon.putToneAndStrokeForTest("尼", "ni2", 5)

            val (_, singleCands) = lexicon.queryT9Sync(
                digits = "64426",
                maxResults = 240,
                singleCharPriority = true
            )
            val ni3 = singleCands.firstOrNull { it.text == "你" }
            val ni2 = singleCands.firstOrNull { it.text == "泥" }
            assertNotNull("Expected single char 你 in multi-syllable T9 singleCharPriority query", ni3)
            assertNotNull("Expected single char 泥 in multi-syllable T9 singleCharPriority query", ni2)
            assertTrue("Expected tone 3 bit set on 你 (toneMask=${ni3!!.toneMask})", (ni3.toneMask and (1 shl 2)) != 0)
            assertEquals(7, ni3.strokeCount)
            assertTrue("Expected tone 2 bit set on 泥 (toneMask=${ni2!!.toneMask})", (ni2.toneMask and (1 shl 1)) != 0)
            assertEquals(8, ni2.strokeCount)
        } finally {
            lexicon.close()
        }
    }
}
