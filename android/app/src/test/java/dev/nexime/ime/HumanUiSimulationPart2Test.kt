package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect as AndroidRect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Simulated Human UI Operation & Touch Ergonomics Benchmark Suite — Part 2 (Tasks 6–8).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class HumanUiSimulationPart2Test : HumanUiTestHarness() {

    // =========================================================================
    // Task 6 — Interactive Preedit, 以词定字 Long-Press & Expanded Tone/Length Filters
    // =========================================================================

    @Test
    fun task06_interactivePreeditSubCharLongPressAndToneLengthFilters() {
        val sampleCandidates = listOf(
            RichCandidate("c0", "你好", score = 980.0, toneMask = 1 shl 2, strokeCount = 13),
            RichCandidate("c1", "你", score = 950.0, toneMask = 1 shl 2, strokeCount = 7),
            RichCandidate("c2", "拟", score = 900.0, toneMask = 1 shl 2, strokeCount = 7),
            RichCandidate("c3", "泥", score = 880.0, toneMask = 1 shl 1, strokeCount = 8),
            RichCandidate("c4", "尼", score = 860.0, toneMask = 1 shl 1, strokeCount = 5),
            RichCandidate("c5", "妮", score = 840.0, toneMask = 1 shl 0, strokeCount = 8),
            RichCandidate("c6", "逆", score = 820.0, toneMask = 1 shl 3, strokeCount = 9),
            RichCandidate("c7", "你好吗", score = 810.0, toneMask = 0, strokeCount = 19)
        )

        var uiState by mutableStateOf(
            baseUiState(schemaId = "quanpin", englishMode = false).copy(
                rawInput = "nihao",
                composingPreedit = "ni'hao",
                composingSpans = listOf(
                    SyllableSpan("ni", 0, 2),
                    SyllableSpan("hao", 2, 5)
                ),
                candidates = sampleCandidates,
                moreCandidatesExpanded = true,
                singleCharFilter = false
            )
        )

        val callbacks = RecordingKeyboardCallbacks(
            onCandidateLongPressHook = { _, cand ->
                uiState = uiState.copy(forgetConfirmWord = cand.text)
            },
            onToggleSingleCharHook = {
                uiState = uiState.copy(singleCharFilter = !uiState.singleCharFilter)
            },
            onToneFilterHook = { tone ->
                uiState = uiState.copy(singleCharToneFilter = tone)
            },
            onLengthFilterHook = { len ->
                uiState = uiState.copy(candidateLengthFilter = len)
            },
            onSubCharCommitHook = {
                uiState = uiState.copy(forgetConfirmWord = null)
            }
        )

        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val checks = mutableListOf<Pair<String, Boolean>>()

        // 6A. Interactive preedit strip: tap syllable chip "ni" -> truncation, tap split pill "'" -> split
        runCatching { composeRule.onNodeWithContentDescription("ni").performClick() }
        composeRule.waitForIdle()
        checks.add("Preedit syllable chip 'ni' triggers truncation (got=${callbacks.truncations})" to (2 in callbacks.truncations))

        runCatching { composeRule.onAllNodesWithContentDescription("插入音节分词符").onFirst().performClick() }
        composeRule.waitForIdle()
        checks.add("Preedit split pill triggers syllable split (got=${callbacks.syllableSplits})" to callbacks.syllableSplits.isNotEmpty())

        // 6B. Length filter chips visible when multi-syllable & singleCharFilter=false
        val lengthLabels = listOf("单字", "2字", "3字+")
        val allLengthVisible = lengthLabels.all { label ->
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
        checks.add("Length filter pills visible in multi-syllable Chinese composing" to allLengthVisible)
        runCatching { composeRule.onNodeWithContentDescription("2字").performClick() }
        composeRule.waitForIdle()
        checks.add("Clicking '2字' length chip fires onSetCandidateLengthFilter(2) (got=${callbacks.lengthFilterChanges})" to (2 in callbacks.lengthFilterChanges))

        // 6C. Single-char pill ("单" / cd="仅看单字") toggles to Tone filters (ˉ, ˊ, ˇ, ˋ)
        val singleCharPillPresent = composeRule.onAllNodesWithContentDescription("仅看单字")
            .fetchSemanticsNodes().isNotEmpty()
        checks.add("Single-char filter '单' pill visible" to singleCharPillPresent)
        runCatching { composeRule.onNodeWithContentDescription("仅看单字").performClick() }
        composeRule.waitForIdle()
        checks.add("Clicking '单' fires onToggleSingleCharFilter (count=${callbacks.singleCharToggles})" to (callbacks.singleCharToggles >= 1))

        val toneChips = listOf(
            1 to "ˉ 一声",
            2 to "ˊ 二声",
            3 to "ˇ 三声",
            4 to "ˋ 四声"
        )
        val allTonesVisible = toneChips.all { (_, label) ->
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
        checks.add("Tone filter chips (ˉ, ˊ, ˇ, ˋ) visible after toggling '单'" to allTonesVisible)

        for ((_, label) in toneChips) {
            runCatching {
                composeRule.onNodeWithContentDescription(label).performScrollTo().performClick()
            }.onFailure {
                runCatching { composeRule.onNodeWithContentDescription(label).performClick() }
            }
            composeRule.waitForIdle()
        }
        val tonesClicked = listOf(1, 2, 3, 4).all { it in callbacks.toneFilterChanges }
        checks.add("All 4 tone chips fire onSetSingleCharToneFilter (got=${callbacks.toneFilterChanges})" to tonesClicked)

        // Reset singleCharFilter to false so "你好" is in the grid & strip, then long-press "你好"
        uiState = uiState.copy(singleCharFilter = false, singleCharToneFilter = 0, candidateLengthFilter = 0)
        composeRule.waitForIdle()

        runCatching {
            composeRule.onAllNodesWithText("你好").onFirst().performTouchInput { longClick() }
        }
        composeRule.waitForIdle()

        val longPressFired = callbacks.candidateLongPresses.any { it.second.text == "你好" }
        val firstSubVisible = composeRule.onAllNodesWithText("首:你").fetchSemanticsNodes().isNotEmpty()
        val lastSubVisible = composeRule.onAllNodesWithText("尾:好").fetchSemanticsNodes().isNotEmpty()
        checks.add("Long-pressing '你好' fires onCandidateLongPress & opens 以词定字 bar (首:你=$firstSubVisible, 尾:好=$lastSubVisible)" to (longPressFired && firstSubVisible && lastSubVisible))

        runCatching { composeRule.onNodeWithText("首:你").performClick() }
        composeRule.waitForIdle()
        // Re-open to also verify 尾:好
        uiState = uiState.copy(forgetConfirmWord = "你好")
        composeRule.waitForIdle()
        runCatching { composeRule.onNodeWithText("尾:好").performClick() }
        composeRule.waitForIdle()
        checks.add("Clicking '首:你' & '尾:好' commits sub-chars (got=${callbacks.subCharCommits})" to ("你" in callbacks.subCharCommits && "好" in callbacks.subCharCommits))

        // 6D. Switch to englishMode=true -> verify tone & length filters completely hidden
        val allFilterLabels = listOf("ˉ 一声", "ˊ 二声", "ˇ 三声", "ˋ 四声", "单字", "2字", "3字+")
        uiState = uiState.copy(englishMode = true, singleCharFilter = false, forgetConfirmWord = null)
        composeRule.waitForIdle()
        val hiddenInEnglish = allFilterLabels.none { label ->
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
        checks.add("Tone & length filter pills completely hidden in englishMode=true" to hiddenInEnglish)

        // 6E. Switch to Wubi schema -> verify tone & length filters completely hidden
        uiState = uiState.copy(
            englishMode = false,
            schema = ShuangpinDecoder.getSchema("wubi86"),
            singleCharFilter = true
        )
        composeRule.waitForIdle()
        val hiddenInWubi = allFilterLabels.none { label ->
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
        checks.add("Tone & length filter pills completely hidden in Wubi schema" to hiddenInWubi)

        val passed = checks.count { it.second }
        val pct = (passed * 100.0) / checks.size
        val score = (pct / 10.0).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 6,
                title = "Interactive Preedit, 以词定字 Long-Press & Tone/Length Filters",
                summaryMetrics = String.format(
                    Locale.US,
                    "Interaction=%.1f%% (%d/%d), SubChars=%s, HiddenEn/Wubi=%s/%s",
                    pct, passed, checks.size, callbacks.subCharCommits.joinToString(""),
                    hiddenInEnglish, hiddenInWubi
                ),
                score = score,
                details = checks.map { (d, ok) -> "${if (ok) "[PASS]" else "[FAIL]"} $d" }
            )
        )
        assertTrue("Expected Task 6 interaction checks to complete", checks.isNotEmpty())
    }

    // =========================================================================
    // Task 7 — Productivity Suite (Translate Bar, Toolbar, Quick Phrases Privacy)
    // =========================================================================

    @Test
    fun task07_productivitySuiteTranslateToolbarAndPrivacy() {
        val sampleQuickPhrases = listOf(
            QuickPhraseItem("qp1", QuickPhraseCategory.REPLY, "收到", "收到，谢谢！", pinned = true),
            QuickPhraseItem("qp2", QuickPhraseCategory.WORK, "开会", "正在开会，稍后回复 {clipboard}", pinned = false),
            QuickPhraseItem("qp3", QuickPhraseCategory.CONTACT, "邮箱", "dev@nexime.dev", pinned = false)
        )

        var mode by mutableStateOf("ROOT")
        var uiState by mutableStateOf(
            baseUiState(schemaId = "quanpin", englishMode = false).copy(
                rawInput = "",
                inlineTranslateActive = true,
                inlineTranslateDirection = TranslateDirection.AUTO_ZH_EN,
                inlineTranslateSourceText = "今天天气不错",
                inlineTranslateResultText = "The weather is nice today",
                inlineTranslateErrorMessage = null,
                quickPhrases = sampleQuickPhrases
            )
        )
        val callbacks = RecordingKeyboardCallbacks()
        val staticPalette = resolveStaticThemePalette(useDark = false, colorPreset = NeximeColorPreset.DEFAULT_BLUE.id)

        composeRule.setContent {
            CompositionLocalProvider(LocalNeximeColors provides staticPalette) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    if (mode == "ROOT") {
                        Box(modifier = Modifier.fillMaxWidth().testTag("ime_root_box")) {
                            NeximeImeRoot(state = uiState, callbacks = callbacks)
                        }
                    } else {
                        Box(modifier = Modifier.fillMaxWidth().testTag("qp_privacy_box")) {
                            NeximeQuickPhrasesPanel(
                                state = uiState,
                                callbacks = callbacks,
                                colors = staticPalette,
                                bodyHeight = 228.dp
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val flowChecks = mutableListOf<Pair<String, Boolean>>()
        val privacyChecks = mutableListOf<Pair<String, Boolean>>()

        // 7A. Inline Translate Bar: both source & result visible with positive non-clipped bounds
        val rootBounds = composeRule.onNodeWithTag("ime_root_box").fetchSemanticsNode().boundsInRoot
        val srcNodes = composeRule.onAllNodesWithText("今天天气不错").fetchSemanticsNodes()
        val resNodes = composeRule.onAllNodesWithText("The weather is nice today", substring = true)
            .fetchSemanticsNodes()
        val srcOk = srcNodes.firstOrNull()?.boundsInRoot?.let { b ->
            b.width > 0f && b.height > 0f && b.top >= rootBounds.top - 1f && b.bottom <= rootBounds.bottom + 1f
        } == true
        val resOk = resNodes.firstOrNull()?.boundsInRoot?.let { b ->
            b.width > 0f && b.height > 0f && b.top >= rootBounds.top - 1f && b.bottom <= rootBounds.bottom + 1f
        } == true
        flowChecks.add("Inline Translate source text renders unclipped with positive bounds" to srcOk)
        flowChecks.add("Inline Translate result text renders unclipped with positive bounds" to resOk)

        runCatching { composeRule.onNodeWithContentDescription("发送翻译结果").performClick() }
        composeRule.waitForIdle()
        flowChecks.add("Inline Translate Commit ('上屏') fires onCommitInlineTranslation" to (callbacks.translateCommits == 1))

        runCatching { composeRule.onNodeWithContentDescription("清空翻译内容").performClick() }
        composeRule.waitForIdle()
        flowChecks.add("Inline Translate Clear ('×') fires onClearInlineTranslation" to (callbacks.translateClears == 1))

        runCatching { composeRule.onNodeWithContentDescription("关闭快捷翻译").performClick() }
        composeRule.waitForIdle()
        flowChecks.add("Inline Translate Exit fires onToggleInlineTranslate" to (callbacks.translateToggles == 1))

        // Error state visibility
        uiState = uiState.copy(
            inlineTranslateResultText = "",
            inlineTranslateErrorMessage = "翻译服务暂不可用，请检查网络"
        )
        composeRule.waitForIdle()
        val errVisible = composeRule.onAllNodesWithText("翻译服务暂不可用，请检查网络")
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.boundsInRoot
            ?.let { it.width > 0f && it.height > 0f } == true
        flowChecks.add("Inline Translate error message renders visibly with positive bounds" to errVisible)

        // 7B. Scrollable keyboard toolbar
        callbacks.reset()
        uiState = uiState.copy(
            inlineTranslateActive = false,
            inlineTranslateErrorMessage = null,
            overlayPanel = NeximeOverlayPanel.NONE
        )
        composeRule.waitForIdle()

        val expectedToolbarLabels = listOf(
            "键盘布局", "中文手写", "语音", "剪贴板", "常用语", "翻译", "花漾字", "主题", "编辑",
            "尺寸", "表情", "符号", "LaTeX公式", "双行", "简繁切换，当前简体中文", "悬浮", "语言", "单手", "设置"
        )
        val renderedToolCount = expectedToolbarLabels.count { label ->
            runCatching { composeRule.onAllNodesWithContentDescription(label).onFirst().performScrollTo() }
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().any { node ->
                node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
            }
        }
        flowChecks.add("All toolbar tools render when scrolled ($renderedToolCount/${expectedToolbarLabels.size})" to
            (renderedToolCount == expectedToolbarLabels.size))

        val toolbarClickableCds = listOf(
            "常用语",
            "中文手写",
            "翻译",
            "花漾字",
            "主题",
            "悬浮",
            "单手"
        )
        var toolClicksSucceeded = 0
        for (cd in toolbarClickableCds) {
            val beforeTaps = callbacks.toolTaps.size
            runCatching {
                composeRule.onAllNodesWithContentDescription(cd).onFirst().performScrollTo().performClick()
            }.onFailure {
                runCatching { composeRule.onAllNodesWithContentDescription(cd).onFirst().performClick() }
            }
            composeRule.waitForIdle()
            if (callbacks.toolTaps.size > beforeTaps) toolClicksSucceeded++
        }
        flowChecks.add(
            "Clicking toolbar tools dispatches callbacks ($toolClicksSucceeded/${toolbarClickableCds.size}, taps=${callbacks.toolTaps})" to
                (toolClicksSucceeded == toolbarClickableCds.size)
        )

        // 7C. Quick Phrases Privacy (`isIncognito = true` & `PASSWORD` mode -> zero add/pin/delete controls)
        mode = "QP_PRIVACY"
        callbacks.reset()

        // Populated list in Incognito mode
        uiState = uiState.copy(
            isIncognito = true,
            inputMode = NeximeInputMode.NORMAL,
            quickPhrases = sampleQuickPhrases,
            clipboardItems = listOf(ClipboardClipItem("secret", "TOP_SECRET_OTP_999999", 1_700_000_000_000L))
        )
        composeRule.waitForIdle()

        val noAddBtnPopulated = composeRule.onAllNodesWithContentDescription("新建常用语").fetchSemanticsNodes().isEmpty()
        val noPinBtns = composeRule.onAllNodesWithContentDescription("固定剪贴板条目").fetchSemanticsNodes().isEmpty()
        val noDeleteBtns = composeRule.onAllNodesWithContentDescription("删除剪贴板条目").fetchSemanticsNodes().isEmpty()
        val noSecretClipLeak = composeRule.onAllNodesWithText("TOP_SECRET_OTP_999999", substring = true)
            .fetchSemanticsNodes().isEmpty()
        privacyChecks.add("Privacy (Incognito, populated): '+' add button absent" to noAddBtnPopulated)
        privacyChecks.add("Privacy (Incognito, populated): pin buttons absent" to noPinBtns)
        privacyChecks.add("Privacy (Incognito, populated): delete buttons absent" to noDeleteBtns)
        privacyChecks.add("Privacy (Incognito, populated): {clipboard} secret never leaked" to noSecretClipLeak)

        // Empty list in Password mode (verifies '+ 新建常用语' empty-state CTA is also hidden)
        uiState = uiState.copy(
            isIncognito = false,
            inputMode = NeximeInputMode.PASSWORD,
            quickPhrases = emptyList()
        )
        composeRule.waitForIdle()
        val noEmptyAddCta = composeRule.onAllNodesWithText("+ 新建常用语").fetchSemanticsNodes().isEmpty() &&
            composeRule.onAllNodesWithContentDescription("新建常用语").fetchSemanticsNodes().isEmpty()
        privacyChecks.add("Privacy (Password, empty): '+ 新建常用语' & '+' controls absent" to noEmptyAddCta)

        val flowPassed = flowChecks.count { it.second }
        val privacyPassed = privacyChecks.count { it.second }
        val flowPct = (flowPassed * 100.0) / flowChecks.size
        val privacyPct = (privacyPassed * 100.0) / privacyChecks.size
        val score = ((flowPct * 0.6 + privacyPct * 0.4) / 10.0).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 7,
                title = "Productivity Suite (Translate Bar, Toolbar, Quick Phrases Privacy)",
                summaryMetrics = String.format(
                    Locale.US,
                    "Flow=%.1f%% (%d/%d), Privacy=%.1f%% (%d/%d), Tools=%d/%d",
                    flowPct, flowPassed, flowChecks.size,
                    privacyPct, privacyPassed, privacyChecks.size,
                    renderedToolCount, expectedToolbarLabels.size
                ),
                score = score,
                details = flowChecks.map { (d, ok) -> "${if (ok) "[PASS]" else "[FAIL]"} $d" } +
                    privacyChecks.map { (d, ok) -> "${if (ok) "[PASS]" else "[FAIL]"} $d" }
            )
        )
        assertTrue("Expected Task 7 checks to complete", flowChecks.isNotEmpty() && privacyChecks.isNotEmpty())
    }

    // =========================================================================
    // Task 8A (Portrait 360dp, 248dp body) & Task 8B (Compact Landscape 780dp, 156dp body)
    // =========================================================================

    @Test
    fun task08a_portraitLayoutBoundsAndTalkBackAudit() {
        val summary = runLayoutAndTalkBackAudit(
            profileName = "Portrait (360dp, 248dp body)",
            bodyHeightDp = 248.dp,
            heightPercent = 109 // 228 * 1.09 = 248.5dp inside NeximeImeRoot
        )
        portraitAuditSummary = summary
        maybePublishCombinedTask8()
        assertTrue("Expected Portrait audit to inspect interactive nodes", summary.totalClickable > 0)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w780dp-h360dp-land-xhdpi")
    fun task08b_compactLandscapeLayoutBoundsAndTalkBackAudit() {
        val summary = runLayoutAndTalkBackAudit(
            profileName = "Compact Landscape (780dp, 156dp body)",
            bodyHeightDp = 156.dp,
            heightPercent = 95 // compactBase 164.16 * 0.95 = 155.95dp inside NeximeImeRoot
        )
        landscapeAuditSummary = summary
        maybePublishCombinedTask8()
        assertTrue("Expected Landscape audit to inspect interactive nodes", summary.totalClickable > 0)
    }


    companion object {
        @JvmStatic
        @AfterClass
        fun writeBenchmarkReportAfterPart2() {
            HumanUiBenchmarkStore.writeBenchmarkReport()
        }
    }
}
