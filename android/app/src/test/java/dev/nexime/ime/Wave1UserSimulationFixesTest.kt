package dev.nexime.ime

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
class Wave1UserSimulationFixesTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun cleanBuildBundlesOpenCcAndNormalizesCandidateAndCommit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.assets.list("dict").orEmpty().any { it == "opencc_compact.tsv" || it == "opencc_compact.tsv.gz" })
        ChineseScriptConverter.ensureInitialized(context)
        for ((input, expected) in listOf("测试" to "測試", "天气" to "天氣", "头发" to "頭髮")) {
            val candidate = RichCandidate(id = input, text = input, score = 188.0, source = "lexicon_exact",
                action = CandidateAction(commitText = input))
            val converted = ChineseScriptConverter.normalizeCandidate(candidate, traditionalMode = true)
            assertEquals(expected, converted.text)
            assertEquals(expected, converted.action?.commitText)
        }
    }

    @Test
    fun bootstrapDictionaryComposesAcrossNeutralToneParticles() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            for ((input, schema, expected) in listOf(
                Triple("jntmdetmqivfhk", "microsoft", "今天的天气真好"),
                Triple("mingtiandetianqi", "quanpin", "明天的天气"),
                Triple("tianqihenhao", "quanpin", "天气很好")
            )) {
                val expanded = ShuangpinDecoder.expandInputBySchema(input, schema)
                val candidate = lexicon.querySync(expanded, rawInput = input, schemaId = schema).first()
                assertEquals(expected, candidate.text)
                assertEquals(expanded.syllables.size, candidate.consumedSyllables)
            }
            val incompleteRaw = "jntmdezz"
            val incomplete = ShuangpinDecoder.expandInputBySchema(incompleteRaw, "microsoft")
            val prefix = lexicon.querySync(incomplete, rawInput = incompleteRaw, schemaId = "microsoft").first()
            assertEquals("今天", prefix.text)
            assertEquals(2, prefix.consumedSyllables)
        } finally {
            lexicon.close()
        }
    }

    companion object {
        internal val everydayMicrosoftShuangpinExamples = listOf(
            "wo jn tm hf mh" to "我今天很忙",
            "ta zo tm mz uh bj" to "他昨天没上班",
            "ta m; tm qy yi yr" to "她明天去医院",
            "wo mf yi qi ii fj ba" to "我们一起吃饭吧",
            "ni xm zl fh bm ma" to "你现在方便吗",
            "ta mf yi j; hv jw le" to "他们已经回家了",
            "q; dg wo yi xw" to "请等我一下",
            "wo gh cl zl kl hv" to "我刚才在开会",
            "wl mm xw yu le" to "外面下雨了",
            "ni xm xq xi yi hv or" to "你先休息一会儿",
            "wo yb dm lz" to "我有点累",
            "jn tm hk lg oa" to "今天好冷啊",
            "ni ba id hu gr uh" to "你把窗户关上",
            "m; tm ke ng hv xw xt" to "明天可能会下雪",
            "wo te bx xi hr ve ge" to "我特别喜欢这个",
            "wo mz tm db yp ds" to "我每天都运动",
            "ta ma uh jq hv ll" to "他马上就回来",
            "wo qy ik ui ml uv go" to "我去超市买水果",
            "wo wh le dl yk ui" to "我忘了带钥匙",
            "q; ba di vi fa gz wo" to "请把地址发给我",
            "wo mf vb mo qy gs yr" to "我们周末去公园",
            "wo xd he dm nq nl" to "我想喝点牛奶",
            "ve ge tl gv le" to "这个太贵了",
            "jn tm de dm y; hf j; cl" to "今天的电影很精彩",
            "wo dg ni xw bj" to "我等你下班",
            "wo ma ma zl zo fj" to "我妈妈在做饭",
            "ve bm li ie vj hf jn" to "这边离车站很近",
            "zv jn de tm qi bu co" to "最近的天气不错",
            "wo xm zl jq iu fa" to "我现在就出发",
            "ni zf me hl mz uv jc" to "你怎么还没睡觉"
        )
    }

    @Test
    fun basicLexiconOffersEverydayMicrosoftShuangpinSentencesWithoutAssets() {
        val examples = everydayMicrosoftShuangpinExamples
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            val failures = examples.mapIndexedNotNull { index, (keys, expected) ->
                val raw = keys.replace(" ", "")
                val expanded = ShuangpinDecoder.expandInputBySchema(raw, "microsoft")
                val candidates = lexicon.querySync(expanded, rawInput = raw, schemaId = "microsoft")
                    .filter { it.consumedSyllables == expanded.syllables.size }
                    .take(if (index == 0) 1 else 6)
                    .map { it.text }
                if (expected in candidates) null else "$keys → $expected, got $candidates"
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())

            val incomplete = ShuangpinDecoder.expandInputBySchema("wozz", "microsoft")
            val prefix = lexicon.querySync(incomplete, rawInput = "wozz", schemaId = "microsoft").first()
            assertEquals("我", prefix.text)
            assertEquals(1, prefix.consumedSyllables)
        } finally {
            lexicon.close()
        }
    }

    @Test
    fun sentenceFallbackRecoversWordsAfterUnavailableSyllablesAndKeepsLatinLast() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            for ((raw, knownWord) in listOf(
                "bhwojcldiuzuie" to "我叫",
                "zzjntmzzhk" to "今天",
                ("zz" + "jntm".repeat(7) + "zzhk") to "今天"
            )) {
                val expanded = ShuangpinDecoder.expandInputBySchema(raw, "microsoft")
                val candidates = lexicon.querySync(expanded, rawInput = raw, schemaId = "microsoft")
                val segmented = candidates.first { it.source == "sentence_segmented" }
                assertTrue(segmented.text, knownWord in segmented.text)
                assertEquals(expanded.syllables.size, segmented.consumedSyllables)
                assertEquals("raw_fallback", candidates.last().source)
                assertEquals(expanded.cleanPinyin, candidates.last().text)
                if (raw.startsWith("zz")) assertTrue(segmented.text.startsWith("zz"))
            }

            val whollyUnknown = ShuangpinDecoder.expandInputBySchema("zzzz", "microsoft")
            assertTrue(lexicon.querySync(whollyUnknown, rawInput = "zzzz").isEmpty())
        } finally {
            lexicon.close()
        }
    }

    @Test
    fun voiceEnginePickerShowsUnabridgedNamesAndSelectsAnotherEngine() {
        var selected by mutableStateOf(VoiceAsrConfig.BACKEND_EXAPI)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testService = context.getString(R.string.settings_nexime_test_service)
        val customApi = context.getString(R.string.settings_custom_api)
        composeRule.setContent { VoiceEnginePicker(selected) { selected = it } }
        composeRule.onAllNodesWithText(testService).onLast().performClick()
        composeRule.onAllNodesWithText(customApi).onLast().performClick()
        composeRule.runOnIdle { assertEquals(VoiceAsrConfig.BACKEND_API, selected) }
        assertEquals(1, composeRule.onAllNodesWithText(customApi).fetchSemanticsNodes().size)
    }

    @Test
    fun microsoftAndSogouShuangpin_oSemicolonExpandsToYingWithoutPrematurePunctuation() {
        assertTrue(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("o", "microsoft"))
        assertTrue(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("o", "sogou"))
        assertTrue(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("dmo", "microsoft"))
        assertTrue(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("dmo", "sogou"))
        assertFalse(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("dm", "microsoft"))
        assertFalse(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("oo", "microsoft"))

        val msMovie = ShuangpinDecoder.expandInputBySchema("dmo;", "microsoft")
        assertEquals(listOf("dian", "ying"), msMovie.syllables)

        val sgShould = ShuangpinDecoder.expandInputBySchema("o;gl", "sogou")
        assertEquals(listOf("ying", "gai"), sgShould.syllables)
    }

    @Test
    fun t9SlotAwareSyllableRail_retainsOptionsWhenFullyLockedAndEliminatesReduplicatedFalseHighlight() {
        // 1. Fully locked single word ("9466" -> accidentally locked "xing") MUST retain alternative syllables ("zhong")!
        val parseLockedFull = T9PinyinEngine.parse("9466", listOf("xing"))
        assertTrue("Sidebar must NOT disappear when all digits are locked", parseLockedFull.sidebarSyllables.isNotEmpty())
        val lockedItem = parseLockedFull.sidebarSyllables.firstOrNull { it.syllable == "xing" }
        val altZhong = parseLockedFull.sidebarSyllables.firstOrNull { it.syllable == "zhong" }
        assertNotNull("Expected locked 'xing' visible for 1-tap unlock", lockedItem)
        assertTrue("Expected 'xing' marked isLocked=true", lockedItem!!.isLocked)
        assertEquals(0, lockedItem.lockSlotIndex)
        assertNotNull("Expected alternative 'zhong' visible to switch reading without retyping", altZhong)
        assertFalse("Alternative 'zhong' must have isLocked=false", altZhong!!.isLocked)
        assertEquals(0, altZhong.lockSlotIndex)

        // 2. Reduplicated word ("6262" = "mama") after locking slot 0 ("ma") must NOT mark slot 1's "ma" as locked!
        val parseMama = T9PinyinEngine.parse("6262", listOf("ma"))
        val maEntries = parseMama.sidebarSyllables.filter { it.syllable == "ma" }
        assertTrue("Expected both locked slot-0 'ma' and unlocked slot-1 'ma'", maEntries.size >= 2)
        assertEquals(1, maEntries.count { it.isLocked && it.lockSlotIndex == 0 })
        assertTrue("Second 'ma' for remaining digits must be unlocked", maEntries.any { !it.isLocked && it.lockSlotIndex == -1 })
    }

    @Test
    fun emojiCatalog_supportsChinesePinyinAndInitialismSearch() {
        val queries = listOf("kaixin", "kx", "xiao", "ku", "mao", "gou", "zan", "aixin")
        for (q in queries) {
            val hits = EmojiCatalog.search(q)
            assertTrue("Expected non-empty emoji search results for Pinyin '$q'", hits.isNotEmpty())
        }
    }

    @Test
    fun latexSmartTabJump_emptyDollarPair_andSmartPunctuationCodeAndDigitRevert() {
        // 1. LaTeX Smart Tab Jump offsets
        assertEquals(11, computeLatexSmartTabJumpOffset("}{\\partial }"))
        assertEquals(2, computeLatexSmartTabJumpOffset("}{x+y}"))
        assertEquals(3, computeLatexSmartTabJumpOffset("}^{n}"))
        assertEquals(7, computeLatexSmartTabJumpOffset("\\right) + 1"))
        assertEquals(2, computeLatexSmartTabJumpOffset(", \\rangle"))
        assertEquals(1, computeLatexSmartTabJumpOffset("}$"))

        // 2. Empty $|$ pair backspace deletion (safe on \$|$ and $$|$)
        assertTrue(shouldDeleteEmptyPairOnBackspace('$', '$', "$"))
        assertTrue(shouldDeleteEmptyPairOnBackspace('$', '$', "x $"))
        assertFalse(shouldDeleteEmptyPairOnBackspace('$', '$', "\\$"))
        assertFalse(shouldDeleteEmptyPairOnBackspace('$', '$', "$$"))

        // 3. C++ `std::vector` and Python `arr[start:end]` smart punctuation
        val firstColon = resolveEnglishSmartPunctuation(':', "std", false)
        assertEquals(": ", firstColon.commitText)
        val secondColon = resolveEnglishSmartPunctuation(':', "std: ", true)
        assertEquals(1, secondColon.deleteBefore)
        assertEquals(":", secondColon.commitText)
        assertFalse("C++ '::' must NOT insert trailing space", secondColon.autoSpaceAfter)

        val pySliceColon = resolveEnglishSmartPunctuation(':', "arr[start", false)
        assertEquals(0, pySliceColon.deleteBefore)
        assertEquals(":", pySliceColon.commitText)
        assertFalse("Python slice 'arr[start:end]' must NOT insert space after ':'", pySliceColon.autoSpaceAfter)

        // 4. Chinese smart digit punctuation 2nd-tap revert (`302.` + `。` -> `302。`, `1:` + `：` -> `1：`)
        val firstPeriod = resolveChineseSmartPunctuation('。', "302", "", smartDigitPunctEnabled = true, autoPairEnabled = true)
        assertNotNull(firstPeriod)
        assertEquals(".", firstPeriod!!.commitText)

        val secondPeriodRevert = resolveChineseSmartPunctuation('。', "2.", "", smartDigitPunctEnabled = true, autoPairEnabled = true)
        assertNotNull(secondPeriodRevert)
        assertEquals(1, secondPeriodRevert!!.deleteBefore)
        assertEquals("。", secondPeriodRevert.commitText)

        val secondColonRevert = resolveChineseSmartPunctuation('：', "1:", "", smartDigitPunctEnabled = true, autoPairEnabled = true)
        assertNotNull(secondColonRevert)
        assertEquals(1, secondColonRevert!!.deleteBefore)
        assertEquals("：", secondColonRevert.commitText)
    }

    @Test
    fun adaptiveVad_stopsCleanlyInNoisyOfficeAndAsrRejectsHtmlAndProcessesSpokenPunct() {
        // 1. Simulate AC/office room at -36 dBFS (`rmsNorm = 0.40f`) -> speech at `0.80f` -> pause back to `0.40f`
        val vad = AdaptiveVadTracker(startTimeMs = 0L)
        var t = 0L
        // 280ms ambient AC noise calibration
        repeat(7) {
            t += 40L
            val d = vad.processFrame(rmsNorm = 0.40f, chunkMs = 40L, elapsedMs = t, nowMs = t)
            assertFalse("Ambient AC noise must not false-trigger speech", d.speechDetected)
        }
        assertTrue("Onset threshold (${vad.onsetThreshold}) must sit above 0.40f noise floor", vad.onsetThreshold > 0.45f)

        // 600ms user speaking (`0.82f`)
        repeat(15) {
            t += 40L
            vad.processFrame(rmsNorm = 0.82f, chunkMs = 40L, elapsedMs = t, nowMs = t)
        }
        assertTrue("Speech at 0.82f must trigger speechDetected", vad.speechDetected)

        // User stops speaking; room returns to `0.40f` AC hum -> must auto-stop around 1.4s!
        var stoppedAtMs = -1L
        repeat(45) {
            t += 40L
            val d = vad.processFrame(rmsNorm = 0.40f, chunkMs = 40L, elapsedMs = t, nowMs = t)
            if (d.shouldStop && stoppedAtMs < 0L) {
                stoppedAtMs = t
            }
        }
        assertTrue("Expected VAD auto-stop in noisy room instead of 60s deadlock, stoppedAt=$stoppedAtMs", stoppedAtMs in 2000L..2600L)

        // 2. HTML portal & JSON business-code error rejection
        val htmlRes = CustomAsrVoiceEngine.parseAsrResponseResult("<!DOCTYPE html><html><body>Login</body></html>")
        assertFalse(htmlRes.ok)
        assertEquals("", htmlRes.text)

        val bizErr = CustomAsrVoiceEngine.parseAsrResponseResult("""{"code":40001,"message":"Invalid token"}""")
        assertFalse(bizErr.ok)
        assertTrue(bizErr.errorHint.orEmpty().contains("Invalid token"))

        // 3. Spoken punctuation order & semantic modifier guards
        val dictated = VoiceInputLogic.prepareCommitText(
            transcript = "明天九点开会 逗号 记得带方案 句号 换行 第一点",
            textBeforeCursor = "",
            languageTag = "zh-CN"
        )
        assertEquals("明天九点开会，记得带方案。\n第一点", dictated)

        val standaloneNewline = VoiceInputLogic.prepareCommitText("换行。", "第一行", "zh-CN")
        assertEquals("\n", standaloneNewline)

        val semanticGuard = VoiceInputLogic.prepareCommitText("这里不需要逗号和这个句号", "", "zh-CN")
        assertEquals("这里不需要逗号和这个句号", semanticGuard)
    }

    @Test
    fun llmNextWord_disablesQwen3Thinking_retries400_andResolvesRootAndTailscaleUrls() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            "https://api.siliconflow.cn/v1/chat/completions",
            LlmNextWordEngine.resolveChatCompletionsUrl("https://api.siliconflow.cn")
        )
        assertEquals(
            "http://100.88.1.2:11434/v1/chat/completions",
            LlmNextWordEngine.resolveChatCompletionsUrl("http://100.88.1.2:11434")
        )
        assertEquals(
            "http://macmini.local:11434/v1/chat/completions",
            LlmNextWordEngine.resolveChatCompletionsUrl("http://macmini.local:11434/v1")
        )

        val calls = AtomicInteger(0)
        val bodies = mutableListOf<JSONObject>()
        val engine = LlmNextWordEngine(
            httpPostOverride = { req ->
                val n = calls.incrementAndGet()
                bodies.add(JSONObject(req.body))
                if (n == 1) {
                    // Simulate strict gateway rejecting `enable_thinking` with HTTP 400 -> automatic fallback!
                    LlmNextWordEngine.HttpPostOutcome.Failure(400, "Unknown parameter enable_thinking")
                } else {
                    LlmNextWordEngine.HttpPostOutcome.Success(
                        200,
                        """{"choices":[{"message":{"content":"[\"算法\", \"模型\"]"}}]}"""
                    )
                }
            }
        )
        val res = engine.fetchNextWordSuggestions(
            context = ctx,
            config = LlmSuggestConfig(
                enabled = true,
                baseUrl = "https://api.siliconflow.cn",
                apiKey = "sk-test",
                model = "Qwen/Qwen3-8B"
            ),
            surroundingContext = "深度学习",
            isEnglish = false,
            wifiOnly = false
        )
        assertEquals(2, calls.get())
        assertFalse(bodies[0].optBoolean("enable_thinking", true))
        assertFalse(bodies[1].has("enable_thinking"))
        assertEquals(listOf("算法", "模型"), res.map { it.text })
    }

    @Test
    fun twoRowMode_keepsConstantHeightAcrossIdleComposingAndExpandedGridWithAccurateIndices() {
        val localTapped = mutableListOf<Pair<Int, String>>()
        val asyncTapped = mutableListOf<Int>()
        val callbacks = object : NeximeKeyboardCallbacks by NoOpCallbacks {
            override fun onCandidateTap(index: Int, candidate: RichCandidate) {
                localTapped.add(index to candidate.text)
            }
            override fun onAsyncCandidateClick(index: Int, candidate: RichCandidate) {
                asyncTapped.add(index)
            }
        }

        var uiState by mutableStateOf(
            NeximeUiState(
                schema = ShuangpinDecoder.getSchema("microsoft"),
                twoRowCandidateMode = true,
                inlineComposing = true,
                respectNavBarInset = false,
                bottomPaddingDp = 0
            )
        )

        composeRule.setContent {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Box(modifier = Modifier.testTag("root_ime")) {
                    NeximeImeRoot(state = uiState, callbacks = callbacks)
                }
            }
        }
        composeRule.waitForIdle()
        val idleHeight = composeRule.onNodeWithTag("root_ime").fetchSemanticsNode().boundsInRoot.height

        // Enter composing state -> height MUST remain identical (0.0px window jump!)
        uiState = uiState.copy(
            rawInput = "nihao",
            composingPreedit = "ni hao",
            candidates = listOf(
                RichCandidate("l0", "你好", score = 100.0, source = "lexicon"),
                RichCandidate("l1", "拟好", score = 90.0, source = "lexicon")
            ),
            asyncCandidates = listOf(
                RichCandidate("a0", "你好呀", score = 110.0, source = "cloud_pinyin"),
                RichCandidate("a1", "你好世界", score = 108.0, source = "neural")
            )
        )
        composeRule.waitForIdle()
        val composingHeight = composeRule.onNodeWithTag("root_ime").fetchSemanticsNode().boundsInRoot.height
        assertEquals("Two-Row IME height must be 100% constant from idle to composing", idleHeight, composingHeight, 0.5f)

        // Expand more_candidates -> height MUST remain identical AND tapping local/async routes exact source index!
        uiState = uiState.copy(moreCandidatesExpanded = true)
        composeRule.waitForIdle()
        val expandedHeight = composeRule.onNodeWithTag("root_ime").fetchSemanticsNode().boundsInRoot.height
        assertEquals("Two-Row IME height must stay constant when expanding more_candidates", composingHeight, expandedHeight, 0.5f)

        // Tap local candidate "拟好" in expanded grid (local index 1, NOT shifted to 3!) and async candidate "你好世界" (async index 1)
        composeRule.onAllNodesWithText("拟好").onLast().performClick()
        composeRule.onAllNodesWithText("你好世界").onLast().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(1 to "拟好"), localTapped)
        assertEquals(listOf(1), asyncTapped)
    }

    @Test
    fun wave2Fixes_epochTypeCompat_llmConfiguredGuard_andAsyncRowAnchorStability() {
        assertTrue(
            "AI & Cloud Pinyin independent track (twoRowCandidateMode) must be ON by default",
            NeximeUiState(schema = ShuangpinDecoder.getSchema("microsoft")).twoRowCandidateMode
        )
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("test_wave2_epoch_compat", Context.MODE_PRIVATE)
        prefs.edit().clear().putInt("shortcuts_epoch", 7).commit()
        assertEquals("Legacy Int epoch must read cleanly as Long without ClassCastException", 7L, prefs.getLongCompat("shortcuts_epoch", 0L))
        prefs.edit().putLong("shortcuts_epoch", 8L).commit()
        assertEquals(8L, prefs.getLongCompat("shortcuts_epoch", 0L))

        // LlmSuggestConfig.isConfigured must respect `enabled = false` and reject blank API key on public hosts
        assertFalse(
            LlmSuggestConfig(
                enabled = false,
                baseUrl = "https://api.siliconflow.cn/v1",
                apiKey = "sk-valid",
                model = "Qwen/Qwen3-8B"
            ).isConfigured
        )
        assertFalse(
            LlmSuggestConfig(
                enabled = true,
                baseUrl = "https://api.siliconflow.cn/v1",
                apiKey = "   ",
                model = "Qwen/Qwen3-8B"
            ).isConfigured
        )
        assertTrue(
            LlmSuggestConfig(
                enabled = true,
                baseUrl = "http://127.0.0.1:11434/v1",
                apiKey = "",
                model = "qwen3:0.6b"
            ).isConfigured
        )

        // Row 2 anchor stability: when Cloud arrives first (`[c0, c1]`) and LLM arrives later (`[l0, l1]`),
        // `[c0, c1]` MUST stay anchored at indices 0 and 1 instead of shifting horizontally under the user's finger!
        val cloudFirst = listOf(
            RichCandidate("c0", "左炔诺孕酮雌醚片", score = 120.0, source = "cloud_pinyin"),
            RichCandidate("c1", "左炔诺孕酮", score = 110.0, source = "cloud_pinyin")
        )
        val initialRow2 = stabilizeAsyncCandidates(
            existingVisible = emptyList(),
            cloudList = cloudFirst,
            llmList = emptyList(),
            maxItems = 12
        )
        assertEquals(listOf("左炔诺孕酮雌醚片", "左炔诺孕酮"), initialRow2.map { it.text })

        val lateLlm = listOf(
            RichCandidate("l0", "AI候选甲", score = 130.0, source = "qwen_daemon"),
            RichCandidate("l1", "左炔诺孕酮", score = 125.0, source = "qwen_daemon"),
            RichCandidate("l2", "AI候选乙", score = 115.0, source = "qwen_daemon")
        )
        val afterLateLlm = stabilizeAsyncCandidates(
            existingVisible = initialRow2,
            cloudList = cloudFirst,
            llmList = lateLlm,
            maxItems = 12
        )
        assertEquals(
            "Existing Row-2 items must stay anchored at [0, 1] with newly arrived unique AI items appended after",
            listOf("左炔诺孕酮雌醚片", "左炔诺孕酮", "AI候选甲", "AI候选乙"),
            afterLateLlm.map { it.text }
        )

        // Post-commit contextual punctuation suggestions (0ms local Chinese/English + General LLM sanitizer)
        val tmpDir = java.nio.file.Files.createTempDirectory("nexime_punct_suggest_test").toFile()
        val autoEngine = PhoneticAutocorrectAndNextWordEngine(
            java.io.File(tmpDir, "missing_base.sqlite"),
            java.io.File(tmpDir, "user.sqlite")
        )
        val wubiEn = WubiAndEnglishEngine(
            java.io.File(tmpDir, "missing_base.sqlite"),
            java.io.File(tmpDir, "user.sqlite")
        )
        try {
            val q1 = autoEngine.predictNextWords(recentContext = "你在干嘛", lastCommittedWord = "干嘛", limit = 8)
            assertEquals("Interrogative clause '你在干嘛' must suggest '？' at #1", "？", q1.firstOrNull()?.text)

            val q2 = autoEngine.predictNextWords(recentContext = "真的吗", lastCommittedWord = "吗", limit = 8)
            assertEquals("Question particle '真的吗' must suggest '？' at #1", "？", q2.firstOrNull()?.text)

            val q3 = autoEngine.predictNextWords(recentContext = "今天冷不冷", lastCommittedWord = "冷不冷", limit = 8)
            assertEquals("A-not-A question '今天冷不冷' must suggest '？' at #1", "？", q3.firstOrNull()?.text)

            val alreadyPunct = autoEngine.predictNextWords(recentContext = "你在干嘛？", lastCommittedWord = "", limit = 8)
            assertFalse("Must NOT re-suggest '？' when context already ends with '？'", alreadyPunct.any { it.text == "？" })

            val ex1 = autoEngine.predictNextWords(recentContext = "太棒了", lastCommittedWord = "棒了", limit = 8)
            assertEquals("Exclamatory clause '太棒了' must suggest '！' at #1", "！", ex1.firstOrNull()?.text)
            assertTrue("Exclamatory clause '太棒了' should also offer '～'", ex1.any { it.text == "～" })

            val col1 = autoEngine.predictNextWords(recentContext = "具体原因如下", lastCommittedWord = "如下", limit = 8)
            assertEquals("Introductory clause '具体原因如下' must suggest '：' at #1", "：", col1.firstOrNull()?.text)

            val enQ = wubiEn.predictNextEnglishWords(
                prevWord = "doing",
                limit = 8,
                recentContext = "What are you doing "
            )
            assertEquals("English question 'What are you doing' must suggest '?' at #1", "?", enQ.firstOrNull()?.text)
        } finally {
            autoEngine.close()
            wubiEn.close()
            tmpDir.deleteRecursively()
        }

        // LLM parser must preserve standalone punctuation ("？", "！", "，", "。", "～", "……") while rejecting echoes
        val llmParsed = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = """{"choices":[{"message":{"content":"[\"？\", \"呢？\", \"，\", \"。\", \"～\"]"}}]}""",
            trailingContext = "你在干嘛",
            isEnglish = false,
            limit = 6
        )
        assertEquals(listOf("？", "呢？", "，", "。", "～"), llmParsed)

        val llmNoEchoAfterPunct = LlmNextWordEngine.parseSuggestionsFromCompletion(
            rawJson = """{"choices":[{"message":{"content":"[\"？\", \"怎么了\"]"}}]}""",
            trailingContext = "你在干嘛？",
            isEnglish = false,
            limit = 6
        )
        assertEquals("Must filter duplicate '？' when context already ends with '？'", listOf("怎么了"), llmNoEchoAfterPunct)
    }

    private object NoOpCallbacks : NeximeKeyboardCallbacks {
        override fun onKeyPressHaptic() {}
        override fun onPrimaryChar(ch: Char) {}
        override fun onSecondarySymbol(text: String) {}
        override fun onCommitSymbolText(text: String) {}
        override fun onBackspaceTap() {}
        override fun onClearComposing() {}
        override fun onSpaceTap() {}
        override fun onSpaceCursorMove(deltaSteps: Int) {}
        override fun onEnterTap() {}
        override fun onShiftTap() {}
        override fun onToggleLanguage() {}
        override fun onShowInputMethodPicker() {}
        override fun onSwitchLayer(layer: NeximeLayer) {}
        override fun onCandidateTap(index: Int, candidate: RichCandidate) {}
        override fun onCandidateLongPress(index: Int, candidate: RichCandidate) {}
        override fun onToggleMoreCandidates() {}
        override fun onToggleSingleCharFilter() {}
        override fun onOpenSettings() {}
        override fun onToggleNumberRow() {}
        override fun onToggleShuangpinHints() {}
        override fun onCycleThemeMode() {}
        override fun onTriggerAuxOrSlash() {}
        override fun onHideKeyboard() {}
        override fun onSetOverlayPanel(panel: NeximeOverlayPanel) {}
        override fun onUpdateBottomPaddingDp(dp: Int) {}
        override fun onToggleRespectNavBarInset() {}
        override fun onUpdateKeyboardHeightPercent(percent: Int) {}
        override fun onUpdateKeyboardWidthPercent(percent: Int) {}
        override fun onUpdateKeyboardOffsetXDp(offsetDp: Int) {}
        override fun onResetKeyboardDimensions() {}
        override fun onSetOneHandedMode(mode: String) {}
        override fun onSelectSchemaId(schemaId: String) {}
        override fun onCommitClipboardClip(clip: ClipboardClipItem) {}
        override fun onAddPinnedClip(text: String) {}
        override fun onDismissClipboardSuggestion(clipId: String) {}
        override fun onTogglePinClipboardClip(clipId: String) {}
        override fun onDeleteClipboardClip(clipId: String) {}
        override fun onClearUnpinnedClips() {}
        override fun onRequestMediaPermission() {}
        override fun onUpdateToolbarOrder(order: List<String>) {}
        override fun onToggleSelectionLock() {}
        override fun onCursorDpad(keyCode: Int) {}
        override fun onTextContextAction(action: String) {}
        override fun onVoiceMicTap() {}
        override fun onVoiceToggleListening() {}
        override fun onVoiceToggleLanguage() {}
        override fun onVoiceSelectAlternative(text: String) {}
        override fun onVoiceClose() {}
        override fun onVoiceOpenSystemSettings() {}
        override fun onVoiceOpenAppPermissionSettings() {}
        override fun onVoiceSwitchSystemVoiceIme() {}
    }
}
