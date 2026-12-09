package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoreEnginesFeatureTest {

    private fun newOfflineWubiAndEnglish(): WubiAndEnglishEngine {
        return WubiAndEnglishEngine(
            baseSqliteFile = File("/nonexistent/nexime_parity_base.sqlite"),
            userSqliteFile = File("/nonexistent/nexime_parity_user.sqlite")
        )
    }

    private fun newOfflineLexicon(): AndroidPhaseZeroLexicon {
        return AndroidPhaseZeroLexicon(
            sqliteFile = null,
            singleCharsFile = null,
            customPhrasesFile = null
        )
    }

    // ==================== 1. T9 (九宫格) Pinyin Engine ====================

    @Test
    fun `t9 schema registration and digit conversion`() {
        val t9Schema = ShuangpinDecoder.getSchema("t9")
        assertEquals("t9", t9Schema.id)
        assertEquals("九宫格", t9Schema.name)
        assertEquals("九", t9Schema.shortName)
        assertEquals("九", t9Schema.shortLabel)
        assertEquals(SchemaType.T9, t9Schema.type)
        assertFalse(t9Schema.usesSemicolon)
        assertTrue(ShuangpinDecoder.AVAILABLE_SCHEMAS.any { it.id == "t9" && it.type == SchemaType.T9 })

        assertEquals("64426", T9PinyinEngine.wordToT9Digits("ni hao"))
        assertEquals("94664486", T9PinyinEngine.wordToT9Digits("zhong guo"))
        assertEquals("2345464", T9PinyinEngine.wordToT9Digits("bei'jing"))
    }

    @Test
    fun `t9 viterbi decoding partial tails sidebar and locked syllable prefixing`() {
        // 64426 -> ni hao
        val nihao = T9PinyinEngine.parse("64426")
        assertTrue("Expected candidate paths for 64426", nihao.candidatePinyinPaths.isNotEmpty())
        assertEquals(listOf("ni", "hao"), nihao.candidatePinyinPaths[0])
        assertEquals("ni'hao", nihao.bestDisplayPreedit)
        val nihaoSidebar = nihao.sidebarSyllables.map { it.syllable }
        assertTrue("Sidebar should offer 'ni', got $nihaoSidebar", "ni" in nihaoSidebar)
        assertTrue("Sidebar should offer 'mi', got $nihaoSidebar", "mi" in nihaoSidebar)

        // 94664486 -> zhong guo
        val zhongguo = T9PinyinEngine.parse("94664486")
        assertTrue(zhongguo.candidatePinyinPaths.isNotEmpty())
        assertEquals(listOf("zhong", "guo"), zhongguo.candidatePinyinPaths[0])
        assertEquals("zhong'guo", zhongguo.bestDisplayPreedit)

        // Partial trailing digits: 9466 -> zhong, 644 -> [ni, h] / [ni, g]
        val partialZhong = T9PinyinEngine.parse("9466")
        assertTrue(
            "Expected ['zhong'] in top paths for 9466, got ${partialZhong.candidatePinyinPaths}",
            partialZhong.candidatePinyinPaths.take(3).any { it == listOf("zhong") }
        )

        val partialNih = T9PinyinEngine.parse("644")
        assertTrue(
            "Expected ['ni','h'] in paths for 644, got ${partialNih.candidatePinyinPaths}",
            partialNih.candidatePinyinPaths.any { it == listOf("ni", "h") }
        )
        assertTrue(
            "Expected ['ni','g'] in paths for 644, got ${partialNih.candidatePinyinPaths}",
            partialNih.candidatePinyinPaths.any { it == listOf("ni", "g") }
        )

        // Locked syllable prefixing: lock 'mi' on 64426 -> remainingDigits = "426", path starts with 'mi'
        val lockedMi = T9PinyinEngine.parse("64426", lockedSyllables = listOf("mi"))
        assertEquals("426", lockedMi.remainingDigits)
        assertEquals(listOf("mi"), lockedMi.lockedSyllables)
        assertEquals(listOf("mi", "hao"), lockedMi.candidatePinyinPaths[0])
        val lockedSidebar = lockedMi.sidebarSyllables.map { it.syllable }
        assertTrue("Expected 'hao' in sidebar for 426, got $lockedSidebar", "hao" in lockedSidebar)
        assertTrue("Expected 'gao' in sidebar for 426, got $lockedSidebar", "gao" in lockedSidebar)

        // Offline lexicon queryT9Sync cold-start fallback
        val lexicon = newOfflineLexicon()
        try {
            val (_, nihaoCands) = lexicon.queryT9Sync("64426")
            assertEquals("你好", nihaoCands.firstOrNull()?.text)

            val (_, zgCands) = lexicon.queryT9Sync("94664486")
            assertEquals("中国", zgCands.firstOrNull()?.text)

            val (_, short94Cands) = lexicon.queryT9Sync("94")
            val shortTexts = short94Cands.map { it.text }
            assertTrue("Expected '中' in T9 '94' candidates, got $shortTexts", "中" in shortTexts)
            assertTrue("Expected '这' in T9 '94' candidates, got $shortTexts", "这" in shortTexts)
        } finally {
            lexicon.close()
        }
    }

    // ==================== 2. Glide / Swipe Typing Engine ====================

    @Test
    fun `glide typing decodes english and pinyin synthetic paths into top candidates`() {
        val samplePath = GlideTypingEngine.buildSyntheticPath("hello")
        val resampled = GlideTypingEngine.resamplePath(samplePath, 32)
        assertEquals(64, resampled.size)

        // English words must land in Top-1 / Top-3
        val englishTargets = listOf("hello", "world", "android", "keyboard", "thanks")
        for (word in englishTargets) {
            val path = GlideTypingEngine.buildSyntheticPath(word)
            val cands = GlideTypingEngine.decodeEnglish(path, limit = 8)
            val top3 = cands.take(3).map { it.word }
            assertTrue(
                "Expected '$word' in Top-3 glide results, got $top3",
                word in top3
            )
            assertEquals("Expected '$word' as Top-1 on clean glide path, got $top3", word, cands[0].word)
        }

        // Slightly noisy English path (small realistic finger offset) still lands in Top-3
        val noisyHello = GlideTypingEngine.buildSyntheticPath("hello").mapIndexed { idx, p ->
            val dx = if (idx % 2 == 0) 0.18f else -0.15f
            val dy = if (idx % 3 == 0) 0.14f else -0.12f
            p.copy(x = p.x + dx, y = p.y + dy)
        }
        val noisyTop3 = GlideTypingEngine.decodeEnglish(noisyHello, limit = 5).take(3).map { it.word }
        assertTrue("Expected 'hello' in noisy Top-3, got $noisyTop3", "hello" in noisyTop3)

        // Pinyin words must land in Top-1 / Top-3 with pinyin metadata
        val pinyinTargets = listOf(
            "nihao" to "你好",
            "zhongguo" to "中国",
            "xiexie" to "谢谢"
        )
        for ((py, expectedHanzi) in pinyinTargets) {
            val path = GlideTypingEngine.buildSyntheticPath(py)
            val cands = GlideTypingEngine.decodePinyin(path, limit = 8)
            val top3Words = cands.take(3).map { it.word }
            assertTrue(
                "Expected '$expectedHanzi' for pinyin glide '$py' in Top-3, got $cands",
                expectedHanzi in top3Words
            )
            val matched = cands.first { it.word == expectedHanzi }
            assertEquals(py, matched.pinyin)
        }

        // Single-point tap must NOT decode as a glide swipe
        val tapCenter = GlideTypingEngine.keyCenter('h')!!
        assertTrue(GlideTypingEngine.decodeEnglish(listOf(tapCenter, tapCenter)).isEmpty())
    }

    // ==================== 3. Rich Categorized Emoji Catalog ====================

    @Test
    fun `emoji catalog covers 600+ emojis 8 categories bilingual search and skin tones`() {
        assertTrue(
            "Expected >= 600 emojis in catalog, got ${EmojiCatalog.allEntries.size}",
            EmojiCatalog.allEntries.size >= 600
        )

        val nonRecentCategories = EmojiCategory.values().filter { it != EmojiCategory.RECENT }
        assertEquals(8, nonRecentCategories.size)
        for (cat in nonRecentCategories) {
            val items = EmojiCatalog.byCategory(cat)
            assertTrue("Category $cat should have >= 50 emojis, got ${items.size}", items.size >= 50)
        }

        // Chinese keyword searches
        val happyZh = EmojiCatalog.search("开心").map { it.emoji }
        assertTrue("Expected 😀/😄/😊 for '开心', got $happyZh", happyZh.any { it in setOf("😀", "😄", "😊") })

        val dogZh = EmojiCatalog.search("狗").map { it.emoji }
        assertTrue("Expected 🐶 in top 5 for '狗', got ${dogZh.take(5)}", "🐶" in dogZh.take(5))

        val heartZh = EmojiCatalog.search("心").map { it.emoji }
        assertTrue("Expected ❤️ in top 5 for '心', got ${heartZh.take(5)}", "❤️" in heartZh.take(5))

        // English keyword searches
        val smileEn = EmojiCatalog.search("smile").map { it.emoji }
        assertTrue("Expected 😊/😄/😀 for 'smile', got $smileEn", smileEn.any { it in setOf("😊", "😄", "😀") })

        val fireEn = EmojiCatalog.search("fire").map { it.emoji }
        assertTrue("Expected 🔥 in top 5 for 'fire', got ${fireEn.take(5)}", "🔥" in fireEn.take(5))

        val coffeeEn = EmojiCatalog.search("coffee").map { it.emoji }
        assertTrue("Expected ☕ in top 5 for 'coffee', got ${coffeeEn.take(5)}", "☕" in coffeeEn.take(5))

        // Skin-tone variants on human & gesture emojis
        for (gesture in listOf("👍", "👋", "🙏", "✌️", "🙋", "👩")) {
            val entry = EmojiCatalog.findEntry(gesture)
            assertTrue("Expected entry for $gesture", entry != null)
            assertEquals("Expected 5 skin tones for $gesture", 5, entry!!.skinTones.size)
            assertEquals(5, entry.skinTones.distinct().size)
        }
    }

    // ==================== 4. Fuzzy Pinyin, Jianpin & Utility Tools ====================

    @Test
    fun `fuzzy pinyin config supports all pairs and preference round-trip`() {
        val fullCfg = FuzzyPinyinConfig(
            enabled = true,
            zZh = true,
            cCh = true,
            sSh = true,
            lN = true,
            fH = true,
            rL = true,
            anAng = true,
            enEng = true,
            inIng = true,
            ianIang = true,
            uanUang = true
        )

        // Round-trip serialization
        val serialized = fullCfg.toPrefString()
        assertEquals(fullCfg, FuzzyPinyinConfig.fromPrefString(serialized))
        assertEquals(FuzzyPinyinConfig.DISABLED, FuzzyPinyinConfig.fromPrefString(FuzzyPinyinConfig.DISABLED.toPrefString()))

        // f↔h
        val fuAlts = FuzzyPinyinConfig.fuzzyAlternativesForSyllable("fu", fullCfg)
        assertTrue("Expected 'hu' for 'fu' with fH=true, got $fuAlts", "hu" in fuAlts)
        val fanAlts = FuzzyPinyinConfig.fuzzyAlternativesForSyllable("fan", fullCfg)
        assertTrue("Expected 'han' for 'fan' with fH=true, got $fanAlts", "han" in fanAlts)
        // fH=false disables f↔h
        assertFalse("hu" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("fu", FuzzyPinyinConfig.DEFAULT))

        // r↔l
        val ranAlts = FuzzyPinyinConfig.fuzzyAlternativesForSyllable("ran", fullCfg)
        assertTrue("Expected 'lan' for 'ran' with rL=true, got $ranAlts", "lan" in ranAlts)
        assertFalse("lan" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("ran", FuzzyPinyinConfig.DEFAULT))

        // z↔zh, s↔sh, in↔ing, ian↔iang, uan↔uang
        assertTrue("zhi" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("zi", fullCfg))
        assertTrue("shi" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("si", fullCfg))
        assertTrue("ling" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("lin", fullCfg))
        assertTrue("liang" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("lian", fullCfg))
        assertTrue("guang" in FuzzyPinyinConfig.fuzzyAlternativesForSyllable("guan", fullCfg))

        // Multi-syllable expansion: zishi -> zhishi
        val zishiVariants = FuzzyPinyinConfig.expandFuzzyPinyinVariants(listOf("zi", "shi"), fullCfg)
        assertTrue(
            "Expected ['zhi','shi'] in variants for ['zi','shi'], got $zishiVariants",
            listOf("zhi", "shi") in zishiVariants
        )

        // Disabled config produces zero variants
        assertTrue(FuzzyPinyinConfig.expandFuzzyPinyinVariants(listOf("zi", "shi"), FuzzyPinyinConfig.DISABLED).isEmpty())
    }

    @Test
    fun `jianpin cold-start and dynamic utility tools appear in top candidates`() {
        val lexicon = newOfflineLexicon()
        try {
            val jianpinChecks = mapOf(
                "zg" to "中国",
                "bj" to "北京",
                "nh" to "你好",
                "zgr" to "中国人",
                "xx" to "谢谢"
            )
            for ((abbr, expected) in jianpinChecks) {
                val exp = ShuangpinDecoder.expandInputBySchema(abbr, "quanpin")
                val cands = lexicon.querySync(exp, rawInput = abbr, schemaId = "quanpin", limit = 20)
                assertTrue(
                    "Expected '$expected' in Top-3 for jianpin '$abbr', got ${cands.take(5).map { it.text }}",
                    expected in cands.take(3).map { it.text }
                )
            }

            // Dynamic rq/sj/xq utility tools must appear in Top-4 (not buried at 145.0)
            for (code in listOf("rq", "sj", "xq")) {
                val exp = ShuangpinDecoder.expandInputBySchema(code, "quanpin")
                val cands = lexicon.querySync(exp, rawInput = code, schemaId = "quanpin", limit = 20)
                assertTrue(
                    "Expected live plugin utility in Top-4 for '$code', got ${cands.take(4)}",
                    cands.take(4).any { it.source == "plugin" }
                )
            }

            // English utility tools for date/time/week
            assertTrue(lexicon.queryEnglishUtilityTools("date").any { it.text.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) })
            assertTrue(lexicon.queryEnglishUtilityTools("time").any { it.text.matches(Regex("\\d{2}:\\d{2}")) })
            assertTrue(lexicon.queryEnglishUtilityTools("week").isNotEmpty())
        } finally {
            lexicon.close()
        }
    }

    // ==================== 5. English Autocorrect, Mixed CN+EN & Bigrams ====================

    @Test
    fun `english autocorrect preserves canonical casing and never false-replaces ill or id`() {
        // Canonical casing preservation in EnglishAutocorrectIndex
        val idx = EnglishAutocorrectIndex.build(
            listOf(
                "Monday" to 500_000L,
                "Tuesday" to 480_000L,
                "OK" to 650_000L,
                "iPhone" to 520_000L,
                "GitHub" to 510_000L,
                "accommodate" to 450_000L,
                "tomorrow" to 490_000L,
                "keyboard" to 530_000L
            )
        )

        val modnay = idx.suggest("modnay")
        assertTrue("Expected suggestion for 'modnay'", modnay.isNotEmpty())
        assertEquals("Monday", modnay[0].word)

        val iphnoe = idx.suggest("iphnoe")
        assertTrue("Expected suggestion for 'iphnoe'", iphnoe.isNotEmpty())
        assertEquals("iPhone", iphnoe[0].word)

        val githbu = idx.suggest("githbu")
        assertTrue("Expected suggestion for 'githbu'", githbu.isNotEmpty())
        assertEquals("GitHub", githbu[0].word)

        // Ambiguous contractions: `ill` and `id` MUST stay #1 (`en_raw`), with `I'll`/`I'd` at #2 (`en_contraction_alt`)
        val engine = newOfflineWubiAndEnglish()
        try {
            val illCands = engine.queryEnglish("ill", typoTolerant = true)
            assertEquals("ill", illCands[0].text)
            assertEquals("en_raw", illCands[0].source)
            assertEquals("I'll", illCands[1].text)
            assertEquals("en_contraction_alt", illCands[1].source)

            val idCands = engine.queryEnglish("id", typoTolerant = true)
            assertEquals("id", idCands[0].text)
            assertEquals("en_raw", idCands[0].source)
            assertEquals("I'd", idCands[1].text)
            assertEquals("en_contraction_alt", idCands[1].source)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `english autocorrect handles apostrophe typos edit-distance-2 and userWords protection`() {
        val idx = EnglishAutocorrectIndex.build(
            listOf(
                "accommodate" to 450_000L,
                "tomorrow" to 500_000L,
                "keyboard" to 530_000L,
                "world" to 600_000L
            )
        )

        // Apostrophe typos
        val donr = idx.suggest("don'r")
        assertTrue("Expected suggestion for don'r", donr.isNotEmpty())
        assertEquals("don't", donr[0].word)
        assertTrue(donr[0].shouldAutoReplace)

        val canr = idx.suggest("can'r")
        assertTrue("Expected suggestion for can'r", canr.isNotEmpty())
        assertEquals("can't", canr[0].word)

        val iN = idx.suggest("i'n")
        assertTrue("Expected suggestion for i'n", iN.isNotEmpty())
        assertEquals("I'm", iN[0].word)

        // Valid apostrophe contraction `it'd` must NOT be altered
        assertTrue("Valid contraction it'd should not be autocorrected", idx.suggest("it'd").isEmpty())

        // Edit-distance-2 (both curated and dynamic non-curated!)
        assertEquals("accommodate", idx.suggest("accomodate").firstOrNull()?.word)
        assertEquals("tomorrow", idx.suggest("tommorrow").firstOrNull()?.word)
        // Dynamic edit-distance-2 NOT in CURATED_TYPOS: `accomadate` (missing m + o->a) & `keybaorrd` (transpose + dup r)
        assertEquals("accommodate", idx.suggest("accomadate").firstOrNull()?.word)
        assertEquals("keyboard", idx.suggest("keybaorrd").firstOrNull()?.word)

        // userWords protection prevents false autocorrect even for known typo keys
        val protected = setOf("teh", "worls", "don'r")
        assertTrue(idx.suggest("teh", userWords = protected).isEmpty())
        assertTrue(idx.suggest("worls", userWords = protected).isEmpty())
        assertTrue(idx.suggest("don'r", userWords = protected).isEmpty())

        // Engine-level verification for apostrophe typos, userWords, mixed CN+EN, and bigrams
        val engine = newOfflineWubiAndEnglish()
        try {
            val engineDonr = engine.queryEnglish("don'r", typoTolerant = true)
            assertEquals("don't", engineDonr[0].text)
            assertEquals("en_autocorrect", engineDonr[0].source)

            val engineUserWord = engine.queryEnglish("teh", typoTolerant = true, userWords = setOf("teh"))
            assertEquals("teh", engineUserWord[0].text)
            assertEquals("en_raw", engineUserWord[0].source)

            // Mixed CN+EN inline lookup
            assertEquals("App", engine.queryMixedEnglishCandidates("app").firstOrNull()?.text)
            assertEquals("WiFi", engine.queryMixedEnglishCandidates("wifi").firstOrNull()?.text)
            assertEquals("iPhone", engine.queryMixedEnglishCandidates("iphone").firstOrNull()?.text)
            assertEquals("PDF", engine.queryMixedEnglishCandidates("pdf").firstOrNull()?.text)
            assertEquals("hello", engine.queryMixedEnglishCandidates("hello").firstOrNull()?.text)

            // Expanded static bigrams + learned userBigramLookup outranking static bigrams
            val staticBigrams = engine.predictNextEnglishWords("sounds").map { it.text }
            assertTrue("Expected 'good' after 'sounds', got $staticBigrams", "good" in staticBigrams)

            val mergedBigrams = engine.predictNextEnglishWords(
                prevWord = "sounds",
                userBigramLookup = { prev -> if (prev == "sounds") listOf("fantastic" to 12) else emptyList() }
            )
            assertEquals("fantastic", mergedBigrams[0].text)
            assertEquals("en_user_bigram", mergedBigrams[0].source)
            assertTrue(mergedBigrams.any { it.text == "good" && it.source == "en_bigram" })
        } finally {
            engine.close()
        }
    }

    @Test
    fun `T9 explicit delimiter preserves xi-an and parseWithLockedOptions consumes exact digitLength`() {
        val delimited = T9PinyinEngine.parse("94'26")
        assertTrue("Expected hasExplicitDelimiter=true for 94'26", delimited.hasExplicitDelimiter)
        assertTrue(
            "Expected ['xi', 'an'] in 94'26 paths, got ${delimited.candidatePinyinPaths}",
            delimited.candidatePinyinPaths.any { it == listOf("xi", "an") }
        )
        assertFalse(
            "94'26 must NOT collapse across explicit delimiter into ['zhan']",
            delimited.candidatePinyinPaths.any { it == listOf("zhan") }
        )

        val lockedPartial = T9PinyinEngine.parseWithLockedOptions(
            digits = "9466486",
            lockedOptions = listOf(T9PinyinEngine.T9SyllableOption("zhong", 4, "9466"))
        )
        assertEquals(listOf("zhong"), lockedPartial.lockedSyllables)
        assertEquals("486", lockedPartial.remainingDigits)
        assertTrue(
            "Expected ['zhong', 'guo'] after locking 4-digit partial zhong on 9466486, got ${lockedPartial.candidatePinyinPaths}",
            lockedPartial.candidatePinyinPaths.any { it == listOf("zhong", "guo") }
        )
    }

    @Test
    fun `EnglishAutocorrectEngine corrects seperated to separated beyond 120-entry length bucket`() {
        val fillerEntries = (1..150).map { i ->
            val tag = "z${'a' + (i / 26)}${'a' + (i % 26)}zzzzzz" // 9-char entries in same length bucket
            tag to (100_000L - i * 10L)
        }
        val idx = EnglishAutocorrectIndex.build(
            fillerEntries + listOf("separated" to 90_000L)
        )
        val suggestions = idx.suggest("seperated")
        assertTrue("Expected suggestion for 'seperated'", suggestions.isNotEmpty())
        assertEquals("separated", suggestions[0].word)
    }

    @Test
    fun `queryEnglish keeps lowercase standard dictionary words at #1 despite learned TitleCase while promoting NexIME`() {
        val dummyBase = File(System.getProperty("java.io.tmpdir"), "nexime_nonexistent_base_case_${System.nanoTime()}.sqlite")
        val dummyUser = File(System.getProperty("java.io.tmpdir"), "nexime_nonexistent_user_case_${System.nanoTime()}.sqlite")
        val engine = WubiAndEnglishEngine(dummyBase, dummyUser)
        try {
            val learned = mapOf(
                "the" to ("The" to 3),
                "nexime" to ("NexIME" to 1),
                "alexchen" to ("Alexchen" to 2),
                "onceword" to ("Onceword" to 1)
            )

            // Mid-sentence lowercase "the" must stay lowercase at #1 even though "The" was learned 3 times
            val lowerThe = engine.queryEnglish("the", learnedEnglishWords = learned)
            assertTrue(lowerThe.isNotEmpty())
            assertEquals("the", lowerThe[0].text)
            assertEquals("en_raw", lowerThe[0].source)

            // Explicit capitalized "The" stays "The" at #1
            val upperThe = engine.queryEnglish("The", learnedEnglishWords = learned)
            assertTrue(upperThe.isNotEmpty())
            assertEquals("The", upperThe[0].text)

            // Prefix "th" must not force learned "The" into TitleCase
            val prefixTh = engine.queryEnglish("th", learnedEnglishWords = learned)
            assertTrue(prefixTh.any { it.text == "the" })
            assertFalse(prefixTh.any { it.text == "The" })

            // Internal-uppercase brand/acronym ("NexIME") still promotes to #1
            val nexime = engine.queryEnglish("nexime", learnedEnglishWords = learned)
            assertTrue(nexime.isNotEmpty())
            assertEquals("NexIME", nexime[0].text)
            assertEquals("en_user_dict", nexime[0].source)

            // Non-dictionary proper noun learned >= 2 times promotes to #1
            val customProper = engine.queryEnglish("alexchen", learnedEnglishWords = learned)
            assertTrue(customProper.isNotEmpty())
            assertEquals("Alexchen", customProper[0].text)

            // Non-dictionary simple TitleCase seen only once stays lowercase when typed lowercase
            val onceWord = engine.queryEnglish("onceword", learnedEnglishWords = learned)
            assertTrue(onceWord.isNotEmpty())
            assertEquals("onceword", onceWord[0].text)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `queryEnglish protects lowercase article a and contractions against learned sentence-start casing`() {
        val dummyBase = File(System.getProperty("java.io.tmpdir"), "nexime_nonexistent_base_contr_${System.nanoTime()}.sqlite")
        val dummyUser = File(System.getProperty("java.io.tmpdir"), "nexime_nonexistent_user_contr_${System.nanoTime()}.sqlite")
        val engine = WubiAndEnglishEngine(dummyBase, dummyUser)
        try {
            val learned = mapOf(
                "a" to ("A" to 2),
                "don't" to ("Don't" to 3),
                "it's" to ("It's" to 3),
                "nexime" to ("NexIME" to 1)
            )

            // "a" must stay lowercase "a" at #1 (NOT "A")
            val lowerA = engine.queryEnglish("a", learnedEnglishWords = learned)
            assertTrue(lowerA.isNotEmpty())
            assertEquals("a", lowerA[0].text)

            // "don't" must stay lowercase "don't" at #1 (NOT "Don't")
            val lowerDont = engine.queryEnglish("don't", learnedEnglishWords = learned)
            assertTrue(lowerDont.isNotEmpty())
            assertEquals("don't", lowerDont[0].text)

            // "it's" must stay lowercase "it's" at #1 (NOT "It's")
            val lowerIts = engine.queryEnglish("it's", learnedEnglishWords = learned)
            assertTrue(lowerIts.isNotEmpty())
            assertEquals("it's", lowerIts[0].text)

            // "i" STILL capitalizes to "I" and "im" to "I'm"
            val capI = engine.queryEnglish("i", learnedEnglishWords = learned)
            assertTrue(capI.isNotEmpty())
            assertEquals("I", capI[0].text)

            val capIm = engine.queryEnglish("im", learnedEnglishWords = learned)
            assertTrue(capIm.isNotEmpty())
            assertEquals("I'm", capIm[0].text)

            // "nexime" STILL promotes "NexIME"
            val nexime = engine.queryEnglish("nexime", learnedEnglishWords = learned)
            assertTrue(nexime.isNotEmpty())
            assertEquals("NexIME", nexime[0].text)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `centralized ChineseScriptConverter normalizes mixed LLM output and OpenCC phrases`() {
        ChineseScriptConverter.withTablesForTest(openCcFixture().byteInputStream(), ::assertOpenCcConversion)
    }

    private fun assertOpenCcConversion() {
        assertEquals(
            "我们先把API的并发问题修复一下，然后部署到docker。",
            ChineseScriptConverter.toSimplified("我們先把API的並發問題修復一下，然後部署到docker。")
        )
        assertEquals(
            "乾隆皇帝觉得天气很干燥，头发很长",
            ChineseScriptConverter.toSimplified("乾隆皇帝覺得天氣很乾燥，頭髮很長")
        )
        assertEquals(
            "頭髮很長，理髮店促進經濟發展，皇后站在後面喝乾杯",
            ChineseScriptConverter.toTraditional("头发很长，理发店促进经济发展，皇后站在后面喝干杯")
        )

        // Single-glyph rare character lookup (`鬱`) stays untouched in Simplified mode
        val rareSingle = RichCandidate(id = "sc", text = "鬱", score = 40.0, source = "single_char")
        assertEquals("鬱", ChineseScriptConverter.normalizeCandidate(rareSingle, traditionalMode = false).text)

        // Neural LLM mixed/Traditional output (`開發環境`) normalizes to Simplified (`开发环境`) in Simplified mode,
        // and to Traditional (`開發環境`) in Traditional mode
        val aiMixed = RichCandidate(id = "ai", text = "開發環境", score = 220.0, source = "qwen_daemon")
        assertEquals("开发环境", ChineseScriptConverter.normalizeCandidate(aiMixed, traditionalMode = false).text)
        val lexSimp = RichCandidate(id = "lx", text = "头发很长", score = 190.0, source = "lexicon_exact")
        assertEquals("頭髮很長", ChineseScriptConverter.normalizeCandidate(lexSimp, traditionalMode = true).text)

        // English candidates are strictly untouched
        val enCand = RichCandidate(id = "en", text = "English", score = 230.0, source = "en_lexicon")
        assertEquals("English", ChineseScriptConverter.normalizeCandidate(enCand, traditionalMode = true).text)
    }

    private fun openCcFixture(): String = buildString {
        for (pair in "們们 並并 發发 問问 題题 復复 後后 覺觉 氣气 頭头 髮发 長长 開开 環环 鬱郁".split(" ")) {
            appendLine("TC\t${pair[0]}\t${pair[1]}")
        }
        for (pair in "头頭 发發 长長 进進 经經 济濟 开開 环環 后後".split(" ")) {
            appendLine("SC\t${pair[0]}\t${pair[1]}")
        }
        for ((from, to) in mapOf("乾燥" to "干燥", "乾隆" to "乾隆")) {
            appendLine("TP\t$from\t$to")
        }
        for ((from, to) in mapOf("头发" to "頭髮", "理发" to "理髮", "皇后" to "皇后", "干杯" to "乾杯")) {
            appendLine("SP\t$from\t$to")
        }
    }
}
