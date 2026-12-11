package dev.nexime.ime

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodSubtype
import android.widget.EditText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class LatexAndTwoRowModeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FeatureCallbacks : NeximeKeyboardCallbacks {
        val selectedInputLanguages = mutableListOf<NeximeInputLanguage>()
        var englishModeToggles = 0
        var numberModeTaps = 0
        var twoRowToggles = 0
        var chineseScriptToggles = 0
        var voiceToggles = 0
        var offerInputMethodSwitch by mutableStateOf(false)
        var inputMethodPickers = 0
        val asyncCandidateClicks = mutableListOf<Int>()
        val candidateTaps = mutableListOf<Pair<Int, RichCandidate>>()
        val latexCommits = mutableListOf<Triple<String, String, String>>()
        val overlayChanges = mutableListOf<NeximeOverlayPanel>()
        val cursorMoves = mutableListOf<Int>()
        val glidePaths = mutableListOf<List<GlideTypingEngine.GlidePoint>>()
        val typedChars = mutableListOf<Char>()
        val symbolCommits = mutableListOf<String>()
        var spaceTaps = 0
        var backspaceTaps = 0
        var enterTaps = 0

        fun reset() {
            englishModeToggles = 0
            numberModeTaps = 0
            twoRowToggles = 0
            chineseScriptToggles = 0
            asyncCandidateClicks.clear()
            candidateTaps.clear()
            latexCommits.clear()
            overlayChanges.clear()
            cursorMoves.clear()
            glidePaths.clear()
            typedChars.clear()
            symbolCommits.clear()
            spaceTaps = 0
            backspaceTaps = 0
            enterTaps = 0
        }

        override fun onKeyPressHaptic() {}
        override fun onKeyHaptic(kind: KeyHapticKind) {}
        override fun onPrimaryChar(ch: Char) { typedChars.add(ch) }
        override fun onSecondarySymbol(text: String) {}
        override fun onCommitSymbolText(text: String) { symbolCommits.add(text) }
        override fun onBackspaceTap() { backspaceTaps++ }
        override fun onClearComposing() {}
        override fun onSpaceTap() { spaceTaps++ }
        override fun onSpaceCursorMove(deltaSteps: Int) { cursorMoves.add(deltaSteps) }
        override fun onSpaceCursorMoveResult(deltaSteps: Int): Boolean {
            cursorMoves.add(deltaSteps)
            return true
        }
        override fun onEnterTap() { enterTaps++ }
        override fun onShiftTap() {}
        override fun onToggleLanguage() {}
        override fun onSelectInputLanguage(language: NeximeInputLanguage) {
            selectedInputLanguages.add(language)
        }
        override fun canSwitchInputMethod() = offerInputMethodSwitch
        override fun onShowInputMethodPicker() { inputMethodPickers++ }
        override fun onSwitchLayer(layer: NeximeLayer) {}
        override fun onNumberModeTap() { numberModeTaps++ }
        override fun onCandidateTap(index: Int, candidate: RichCandidate) {
            candidateTaps.add(index to candidate)
        }
        override fun onCandidateLongPress(index: Int, candidate: RichCandidate) {}
        override fun onToggleMoreCandidates() {}
        override fun onToggleSingleCharFilter() {}
        override fun onOpenSettings() {}
        override fun onToggleNumberRow() {}
        override fun onToggleShuangpinHints() {}
        override fun onCycleThemeMode() {}
        override fun onTriggerAuxOrSlash() {}
        override fun onHideKeyboard() {}
        override fun onSetOverlayPanel(panel: NeximeOverlayPanel) { overlayChanges.add(panel) }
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
        override fun onToggleSelectionLock() {}
        override fun onCursorDpad(keyCode: Int) {}
        override fun onTextContextAction(action: String) {}
        override fun onVoiceMicTap() {}
        override fun onVoiceToggleListening() { voiceToggles++ }
        override fun onVoiceToggleLanguage() {}
        override fun onVoiceSelectAlternative(text: String) {}
        override fun onVoiceClose() {}
        override fun onVoiceOpenSystemSettings() {}
        override fun onVoiceOpenAppPermissionSettings() {}
        override fun onVoiceSwitchSystemVoiceIme() {}
        override fun onGlideFinished(points: List<GlideTypingEngine.GlidePoint>) {
            glidePaths.add(points)
        }
        override fun onBackspaceSwipeUpdate(steps: Int) {}
        override fun onBackspaceSwipeCommit() {}
        override fun onBackspaceDeleteWord() {}
        override fun onT9DigitTap(digit: Char) {}
        override fun onT9SyllableSelect(option: T9PinyinEngine.T9SyllableOption) {}
        override fun onUndoChipTap() {}
        override fun onUndoChipDismiss() {}
        override fun onSmartClipEntityTap(entity: SmartClipEntity) {}
        override fun onForgetWordConfirm(word: String) {}
        override fun onForgetWordCancel() {}
        override fun onTextEditUndo() {}
        override fun onTextEditRedo() {}
        override fun onEmojiSearchCommit(query: String) {}
        override fun onToggleFloatingMode() {}
        override fun onFloatingDrag(dxDp: Int, dyDp: Int) {}
        override fun onToggleClipboardMultiSelect() {}
        override fun onToggleClipboardSelection(clipId: String) {}
        override fun onBatchDeleteClipboard() {}
        override fun onBatchPinClipboard(pin: Boolean) {}
        override fun onVoiceUndoLastUtterance() {}
        override fun onVoiceToggleContinuous() {}
        override fun onFloatingBoundsChanged(bounds: android.graphics.Rect?) {}
        override fun onSelectColorPreset(presetId: String) {}
        override fun onToggleShowKeyBorders() {}
        override fun onSetThemeMode(mode: String) {}
        override fun onCandidateSubCharCommit(ch: String) {}
        override fun onInsertSyllableSplitAt(rawIndex: Int) {}
        override fun onTruncateToSyllable(rawEndIndex: Int) {}
        override fun onSetSingleCharToneFilter(tone: Int) {}
        override fun onSetCandidateLengthFilter(lenFilter: Int) {}
        override fun onSelectFancyTextStyle(style: FancyTextStyle) {}
        override fun onCommitQuickPhrase(item: QuickPhraseItem) {}
        override fun onAddQuickPhrase(category: QuickPhraseCategory, title: String, content: String) {}
        override fun onDeleteQuickPhrase(id: String) {}
        override fun onTogglePinQuickPhrase(id: String) {}
        override fun onToggleInlineTranslate() {}
        override fun onCycleTranslateDirection() {}
        override fun onCommitInlineTranslation() {}
        override fun onClearInlineTranslation() {}
        override fun onHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) {}
        override fun onCommitKaomoji(kaomoji: String) {}
        override fun onCommitBigBangText(text: String) {}
        override fun onSetKeyboardThemeModeAndPreset(mode: String, preset: String) {}
        override fun onToggleEnglishInputMode() { englishModeToggles++ }
        override fun onToggleTwoRowCandidateMode() { twoRowToggles++ }
        override fun onToggleChineseScript() { chineseScriptToggles++ }
        override fun onAsyncCandidateClick(index: Int, candidate: RichCandidate) { asyncCandidateClicks.add(index) }
        override fun onCommitLatexSnippet(beforeCursor: String, afterCursor: String, snippetId: String) {
            latexCommits.add(Triple(beforeCursor, afterCursor, snippetId))
        }
    }

    private fun baseState(
        englishMode: Boolean = false,
        englishLetterMode: Boolean = false,
        twoRowCandidateMode: Boolean = false,
        overlayPanel: NeximeOverlayPanel = NeximeOverlayPanel.NONE
    ): NeximeUiState = NeximeUiState(
        schema = ShuangpinDecoder.getSchema("quanpin"),
        englishMode = englishMode,
        englishLetterMode = englishLetterMode,
        twoRowCandidateMode = twoRowCandidateMode,
        overlayPanel = overlayPanel,
        themeMode = "light",
        colorPreset = NeximeColorPreset.DEFAULT_BLUE.id,
        respectNavBarInset = false,
        bottomPaddingDp = 0,
        flickUpEnabled = true,
        glideTypingEnabled = true,
        keyPreviewPopupEnabled = true
    )

    @Test
    fun latexCatalog_hasRichCategoriesAndValidCursorSplits() {
        val all = LatexCatalog.allSnippets
        assertTrue("Expected >= 100 LaTeX snippets, got ${all.size}", all.size >= 100)
        assertEquals("Expected all snippet IDs to be unique", all.size, all.map { it.id }.toSet().size)

        val coreCategories = listOf(
            LatexCategory.COMMON,
            LatexCategory.GREEK,
            LatexCategory.OPERATORS,
            LatexCategory.STRUCTURES,
            LatexCategory.CALCULUS
        )
        for (cat in coreCategories) {
            val items = LatexCatalog.snippetsForCategory(cat, emptyList())
            assertTrue("Category $cat should have >= 20 snippets, got ${items.size}", items.size >= 20)
        }

        val cursorSplitExpectations = listOf(
            "common_frac" to ("\\frac{" to "}{}"),
            "common_sqrt" to ("\\sqrt{" to "}"),
            "common_sup" to ("^{" to "}"),
            "common_sub" to ("_{" to "}"),
            "common_sum" to ("\\sum_{" to "}^{}"),
            "common_display_math" to ("\$\$\n" to "\n\$\$"),
            "struct_align" to ("\\begin{align}\n" to "\n\\end{align}")
        )
        for ((id, expectedPair) in cursorSplitExpectations) {
            val snippet = LatexCatalog.findById(id)
            assertNotNull("Missing LaTeX snippet '$id'", snippet)
            assertEquals("Unexpected beforeCursor for '$id'", expectedPair.first, snippet!!.beforeCursor)
            assertEquals("Unexpected afterCursor for '$id'", expectedPair.second, snippet.afterCursor)
            assertTrue("beforeCursor must be non-empty for '$id'", snippet.beforeCursor.isNotEmpty())
            assertTrue("afterCursor must be non-empty for '$id'", snippet.afterCursor.isNotEmpty())
        }

        // Verify RECENT category preserves LRU order, deduplicates, and ignores unknown IDs
        val recent = LatexCatalog.snippetsForCategory(
            LatexCategory.RECENT,
            listOf("greek_alpha", "common_frac", "unknown_id", "greek_alpha", "calc_expect")
        )
        assertEquals(
            listOf("greek_alpha", "common_frac", "calc_expect"),
            recent.map { it.id }
        )
    }

    @Test
    fun latexPanel_rendersUnclippedInPortraitAndCompactLandscapeAndDispatchesSnippets() {
        val callbacks = FeatureCallbacks()
        var panelHeightDp by mutableStateOf(248)
        var panelWidthDp by mutableStateOf(360)
        var useFullRoot by mutableStateOf(true)
        var uiState by mutableStateOf(baseState(overlayPanel = NeximeOverlayPanel.LATEX))

        composeRule.setContent {
            val colors = rememberNeximePalette(
                themeMode = uiState.themeMode,
                colorPreset = uiState.colorPreset,
                showKeyBorders = uiState.showKeyBorders,
                isIncognito = false
            )
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                if (useFullRoot) {
                    NeximeImeRoot(state = uiState, callbacks = callbacks)
                } else {
                    CompositionLocalProvider(LocalNeximeColors provides colors) {
                        NeximeLatexPanel(
                            state = uiState,
                            callbacks = callbacks,
                            bodyHeight = panelHeightDp.dp,
                            colors = colors,
                            modifier = Modifier.width(panelWidthDp.dp)
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Portrait 248dp full root audit: zero clipping + 100% TalkBack labels on clickable nodes
        fun auditPanelBoundsAndTalkBack(label: String) {
            val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            val nodes = composeRule.onAllNodes(SemanticsMatcher("any") { true }).fetchSemanticsNodes()
            assertTrue("$label: expected rendered semantics nodes", nodes.isNotEmpty())
            for (node in nodes) {
                val b = node.boundsInRoot
                if (b.width <= 0f || b.height <= 0f) continue
                val clipped = b.left < rootBounds.left - 2f ||
                    b.right > rootBounds.right + 2f ||
                    b.top < rootBounds.top - 2f ||
                    b.bottom > rootBounds.bottom + 2f
                assertFalse("$label: node clipped outside root: bounds=$b root=$rootBounds config=${node.config}", clipped)
                val hasClick = node.config.getOrNull(SemanticsActions.OnClick) != null
                if (hasClick) {
                    val cd = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("") ?: ""
                    assertTrue("$label: clickable node missing TalkBack contentDescription: ${node.config}", cd.isNotBlank())
                }
            }
        }

        auditPanelBoundsAndTalkBack("Portrait 248dp NeximeImeRoot(LATEX)")

        // Switch tabs: 希腊 -> verify α, 微积分 -> verify ∂/∂, back to 常用
        composeRule.onNodeWithContentDescription("希腊").performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected α visible in Greek tab",
            composeRule.onAllNodesWithText("α").fetchSemanticsNodes().isNotEmpty()
        )

        composeRule.onNodeWithContentDescription("微积分").performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected ∂/∂ visible in Calculus tab",
            composeRule.onAllNodesWithText("∂/∂").fetchSemanticsNodes().isNotEmpty()
        )

        composeRule.onNodeWithContentDescription("常用").performClick()
        composeRule.waitForIdle()

        // Tap \frac snippet cell -> verify smart cursor split callback
        composeRule.onNodeWithContentDescription("a/b \\frac").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf(Triple("\\frac{", "}{}", "common_frac")),
            callbacks.latexCommits
        )

        // Tap bottom ←, → repeatable cursor keys and ABC close key
        composeRule.onNodeWithContentDescription("光标左移").performTouchInput {
            down(center)
            advanceEventTime(30L)
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("光标右移").performTouchInput {
            down(center)
            advanceEventTime(30L)
            up()
        }
        composeRule.waitForIdle()
        assertTrue("Expected cursor left (-1) callback", callbacks.cursorMoves.contains(-1))
        assertTrue("Expected cursor right (+1) callback", callbacks.cursorMoves.contains(1))

        // Verify pinned quick math variable strip (`x`, `y`) commits directly WITHOUT closing LaTeX
        composeRule.onNodeWithContentDescription("公式字符 x").performClick()
        composeRule.onNodeWithContentDescription("公式字符 y").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("x", "y"), callbacks.symbolCommits)
        assertTrue("Quick x/y must not close LATEX panel", callbacks.overlayChanges.isEmpty())

        // Tap bottom `abc` -> toggles in-panel Math QWERTY (unclipped) and 1-tap `∑公式` returns to formulas!
        composeRule.onNodeWithContentDescription("返回字母键盘").performClick()
        composeRule.waitForIdle()
        auditPanelBoundsAndTalkBack("Portrait 248dp NeximeImeRoot(LATEX in-panel abc QWERTY)")
        assertTrue("In-panel abc toggle must keep LATEX open", callbacks.overlayChanges.isEmpty())

        composeRule.onNodeWithContentDescription("z").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("x", "y", "z"), callbacks.symbolCommits)

        composeRule.onNodeWithContentDescription("返回 LaTeX 公式面板").performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected formula snippet grid restored in 1 tap",
            composeRule.onAllNodesWithContentDescription("a/b \\frac").fetchSemanticsNodes().isNotEmpty()
        )

        // Top-left back arrow closes LATEX overlay to main keyboard
        composeRule.onNodeWithContentDescription("返回键盘").performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected top-left back arrow to close LATEX overlay",
            callbacks.overlayChanges.contains(NeximeOverlayPanel.NONE)
        )

        // 2. Compact landscape 156dp body height audit: zero clipping + 100% TalkBack labels
        callbacks.reset()
        panelHeightDp = 156
        panelWidthDp = 360
        useFullRoot = false
        composeRule.waitForIdle()
        auditPanelBoundsAndTalkBack("Compact Landscape 156dp NeximeLatexPanel")

        composeRule.onNodeWithContentDescription("a/b \\frac").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf(Triple("\\frac{", "}{}", "common_frac")),
            callbacks.latexCommits
        )
    }

    @Test
    fun englishWordAndLetterMode_holding123TogglesAndLetterModeDisablesGlide() {
        val callbacks = FeatureCallbacks()
        var uiState by mutableStateOf(
            baseState(englishMode = true, englishLetterMode = false)
        )
        var feedback by mutableStateOf<String?>(null)

        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks, englishModeFeedback = feedback)
            }
        }
        composeRule.waitForIdle()

        val context = ApplicationProvider.getApplicationContext<Context>()
        val toggleLabel = context.getString(R.string.cd_en_mode_toggle)
        val numberKey = composeRule.onNodeWithContentDescription(context.getString(R.string.cd_key_symbols))
        val oldToggle = composeRule.onNodeWithContentDescription(toggleLabel, substring = true)
        val letterModeMessage = context.getString(R.string.service_english_letter_mode)
        val feedbackLabel = composeRule.onNodeWithText(letterModeMessage)

        fun holdNumberKey() {
            numberKey.performTouchInput { down(center) }
            composeRule.mainClock.advanceTimeBy(700)
            numberKey.performTouchInput { up() }
        }

        composeRule.onNodeWithText("词汇").assertDoesNotExist()
        feedbackLabel.assertDoesNotExist()
        oldToggle.assertDoesNotExist()
        assertEquals(toggleLabel, numberKey.fetchSemanticsNode().config[SemanticsActions.OnLongClick].label)
        holdNumberKey()
        assertEquals(1, callbacks.englishModeToggles)
        assertEquals(0, callbacks.numberModeTaps)
        numberKey.performTouchInput { click() }
        assertEquals(1, callbacks.numberModeTaps)
        assertEquals(1, callbacks.englishModeToggles)

        // Helper to drag a multi-key swipe across h -> e -> l -> o on NeximePrimeLayer
        fun swipeAcrossHello() {
            val origin = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            val letters = listOf('h', 'e', 'l', 'o')
            val pts = letters.map { ch ->
                val r = composeRule.onNode(hasContentDescription(ch.toString()))
                    .fetchSemanticsNode("Missing key '$ch'")
                    .boundsInRoot
                Offset(r.center.x - origin.left, r.center.y - origin.top)
            }
            composeRule.onRoot().performTouchInput {
                down(0, pts.first())
                for (i in 1 until pts.size) {
                    val prev = pts[i - 1]
                    val next = pts[i]
                    for (step in 1..4) {
                        val t = step / 4f
                        val x = prev.x + (next.x - prev.x) * t
                        val y = prev.y + (next.y - prev.y) * t
                        moveTo(0, Offset(x, y), delayMillis = 16L)
                    }
                }
                advanceEventTime(20L)
                up(0)
            }
            composeRule.waitForIdle()
        }

        // Baseline: Word mode DOES fire onGlideFinished
        callbacks.reset()
        swipeAcrossHello()
        assertTrue(
            "Expected Glide typing to fire in English Word Mode",
            callbacks.glidePaths.isNotEmpty()
        )

        callbacks.reset()
        uiState = uiState.copy(englishLetterMode = true)
        feedback = letterModeMessage
        composeRule.waitForIdle()

        composeRule.onNodeWithText("字母").assertDoesNotExist()
        feedbackLabel.assertIsDisplayed()
        oldToggle.assertDoesNotExist()
        numberKey.assertIsDisplayed()
        swipeAcrossHello()
        assertTrue(
            "Expected Glide typing to be DISABLED in English Letter Mode, got ${callbacks.glidePaths.size} paths",
            callbacks.glidePaths.isEmpty()
        )

        feedback = null
        feedbackLabel.assertDoesNotExist()
        for (state in listOf(baseState(), baseState(englishMode = true).copy(inputMode = NeximeInputMode.EMAIL))) {
            uiState = state
            composeRule.waitForIdle()
            assertFalse(SemanticsActions.OnLongClick in numberKey.fetchSemanticsNode().config)
            holdNumberKey()
            assertEquals(0, callbacks.englishModeToggles)
        }
    }

    @Test
    fun twoRowCandidateMode_isolatesLocalRow1FromAsyncRow2WithZeroVerticalJump() {
        val callbacks = FeatureCallbacks()
        val localRow1 = listOf(
            RichCandidate(id = "loc1", text = "你好", score = 100.0, source = "lexicon"),
            RichCandidate(id = "loc2", text = "拟好", score = 80.0, source = "lexicon")
        )
        var uiState by mutableStateOf(
            baseState(englishMode = false, twoRowCandidateMode = true).copy(
                rawInput = "nihao",
                composingPreedit = "ni hao",
                candidates = localRow1,
                asyncCandidates = emptyList(),
                asyncCloudLoading = true,
                asyncLlmLoading = false
            )
        )

        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(modifier = Modifier.testTag("ime_two_row_root")) {
                    NeximeImeRoot(state = uiState, callbacks = callbacks)
                }
            }
        }
        composeRule.waitForIdle()

        // Verify loading placeholder & measure exact Row 1 "你好" bounds and header geometry before async arrives
        assertTrue(
            "Expected async loading placeholder in Row 2",
            composeRule.onAllNodesWithText("正在获取…").fetchSemanticsNodes().isNotEmpty()
        )
        val imeBefore = composeRule.onNodeWithTag("ime_two_row_root").fetchSemanticsNode().boundsInRoot
        val row1Before = composeRule.onNodeWithText("你好").fetchSemanticsNode().boundsInRoot
        val loadingNodeBounds = composeRule.onNodeWithText("正在获取…").fetchSemanticsNode().boundsInRoot
        // Verify Row 1 is strictly above Row 2 and both fit cleanly inside the fixed 67dp two-row header
        assertTrue("Row 1 should be strictly above Row 2", row1Before.bottom <= loadingNodeBounds.bottom)
        val expectedHeaderPx = with(composeRule.density) { 67.dp.toPx() }
        val twoRowVerticalSpan = loadingNodeBounds.bottom - row1Before.top
        assertTrue(
            "Expected two-row header content span to fit within fixed 67dp (~$expectedHeaderPx px), got $twoRowVerticalSpan",
            twoRowVerticalSpan in (expectedHeaderPx * 0.5f)..(expectedHeaderPx + 4f)
        )

        composeRule.runOnIdle { uiState = uiState.copy(asyncCloudLoading = false) }
        assertTrue(composeRule.onAllNodesWithText("暂无云端或 AI 候选").fetchSemanticsNodes().isNotEmpty())
        assertEquals(imeBefore, composeRule.onNodeWithTag("ime_two_row_root").fetchSemanticsNode().boundsInRoot)

        // Now populate asyncCandidates with Qwen3 LLM + Cloud Pinyin (simulating delayed arrival)
        uiState = uiState.copy(
            asyncCandidates = listOf(
                RichCandidate(id = "llm1", text = "你好世界", score = 120.0, source = "neural"),
                RichCandidate(id = "cloud1", text = "你好啊", score = 110.0, source = "cloud_pinyin")
            ),
            asyncCloudLoading = false,
            asyncLlmLoading = false
        )
        composeRule.waitForIdle()

        val imeAfter = composeRule.onNodeWithTag("ime_two_row_root").fetchSemanticsNode().boundsInRoot
        val row1After = composeRule.onNodeWithText("你好").fetchSemanticsNode().boundsInRoot

        // ZERO-JUMP ASSERTION: Row 1 "你好" AND keyboard container moved by EXACTLY 0.0 px!
        assertEquals("IME height must not change when async candidates arrive", imeBefore.height, imeAfter.height, 0.0f)
        assertEquals("IME top must not change when async candidates arrive", imeBefore.top, imeAfter.top, 0.0f)
        assertEquals("Row 1 '你好' left must move by 0.0 px", row1Before.left, row1After.left, 0.0f)
        assertEquals("Row 1 '你好' top must move by 0.0 px", row1Before.top, row1After.top, 0.0f)
        assertEquals("Row 1 '你好' right must move by 0.0 px", row1Before.right, row1After.right, 0.0f)
        assertEquals("Row 1 '你好' bottom must move by 0.0 px", row1Before.bottom, row1After.bottom, 0.0f)

        // Verify Row 2 displays both AI & 云 async candidates and dispatches onAsyncCandidateClick(0) ONLY
        assertTrue(
            "Expected AI async candidate '你好世界'",
            composeRule.onAllNodesWithContentDescription("AI 你好世界").fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            "Expected Cloud async candidate '你好啊'",
            composeRule.onAllNodesWithContentDescription("云 你好啊").fetchSemanticsNodes().isNotEmpty()
        )

        composeRule.onNodeWithContentDescription("AI 你好世界").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(0), callbacks.asyncCandidateClicks)
        assertTrue(
            "Tapping Row 2 async candidate must NOT fire Row 1 onCandidateTap",
            callbacks.candidateTaps.isEmpty()
        )
    }

    @Test
    fun twoRowCandidateMode_interleavesCloudAndAiInRow2AndKeepsBothTopPredictionsVisible() {
        val cloud = listOf(
            RichCandidate(id = "c1", text = "左炔诺孕酮雌醚片", score = 150.0, source = "cloud_pinyin"),
            RichCandidate(id = "c2", text = "左炔诺孕酮", score = 140.0, source = "cloud_pinyin"),
            RichCandidate(id = "c3", text = "左炔诺孕酮炔雌醚片", score = 130.0, source = "cloud_pinyin"),
            RichCandidate(id = "c4", text = "雌醚片", score = 120.0, source = "cloud_pinyin")
        )
        val llm = listOf(
            RichCandidate(id = "a1", text = "左炔诺孕酮炔雌醚", score = 148.0, source = "neural"),
            RichCandidate(id = "a2", text = "左炔诺孕酮片", score = 142.0, source = "neural"),
            RichCandidate(id = "a3", text = "戊酸雌二醇", score = 136.0, source = "neural"),
            RichCandidate(id = "a4", text = "醋酸环丙孕酮", score = 128.0, source = "neural")
        )

        // Interleaving contract: [云 #1, AI #1, AI #2, 云 #2, AI #3, 云 #3, AI #4, 云 #4]
        val interleaved = interleaveAsyncCandidates(cloudList = cloud, llmList = llm, maxItems = 12)
        assertEquals(
            listOf("c1", "a1", "a2", "c2", "a3", "c3", "a4", "c4"),
            interleaved.map { it.id }
        )

        // Deduplication by text + maxItems cap (12)
        val dupCloud = listOf(
            RichCandidate(id = "dc1", text = "左炔诺孕酮雌醚片", source = "cloud_pinyin"),
            RichCandidate(id = "dc2", text = "云独有", source = "cloud_pinyin")
        )
        val dupLlm = listOf(
            RichCandidate(id = "da1", text = "左炔诺孕酮雌醚片", source = "neural"),
            RichCandidate(id = "da2", text = "AI独有1", source = "neural"),
            RichCandidate(id = "da3", text = "AI独有2", source = "neural")
        )
        val deduped = interleaveAsyncCandidates(dupCloud, dupLlm, maxItems = 12)
        assertEquals(
            listOf("dc1", "da2", "da3", "dc2"),
            deduped.map { it.id }
        )

        // Offline fallback (cloud empty): AI starts naturally at index 0
        val offlineOnly = interleaveAsyncCandidates(emptyList(), llm, maxItems = 12)
        assertEquals(listOf("a1", "a2", "a3", "a4"), offlineOnly.map { it.id })

        // Cap at 12 when combined sources exceed 12
        val manyCloud = (1..10).map { RichCandidate("mc$it", "云词$it", source = "cloud_pinyin") }
        val manyLlm = (1..10).map { RichCandidate("ma$it", "AI词$it", source = "neural") }
        val capped = interleaveAsyncCandidates(manyCloud, manyLlm, maxItems = 12)
        assertEquals(12, capped.size)
        assertEquals(listOf("mc1", "ma1", "ma2", "mc2", "ma3", "mc3"), capped.take(6).map { it.id })

        // Render interleaved Row 2 on 360dp phone: BOTH 云 #1 and AI #1 are visible side-by-side at index 0 & 1
        val callbacks = FeatureCallbacks()
        val uiState = baseState(englishMode = false, twoRowCandidateMode = true).copy(
            rawInput = "zuoquenuoyuntongcimipian",
            composingPreedit = "zuo que nuo yun tong ci mi pian",
            candidates = listOf(
                RichCandidate(id = "loc1", text = "左炔诺孕酮雌醚片", score = 200.0, source = "lexicon_exact")
            ),
            asyncCandidates = interleaved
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

        val cloud1Node = composeRule.onNodeWithContentDescription("云 左炔诺孕酮雌醚片").fetchSemanticsNode()
        val ai1Node = composeRule.onNodeWithContentDescription("AI 左炔诺孕酮炔雌醚").fetchSemanticsNode()
        assertTrue(
            "Expected 云 #1 (${cloud1Node.boundsInRoot.left}) strictly left of AI #1 (${ai1Node.boundsInRoot.left})",
            cloud1Node.boundsInRoot.left < ai1Node.boundsInRoot.left
        )
        composeRule.onNodeWithContentDescription("云 左炔诺孕酮雌醚片").performClick()
        composeRule.onNodeWithContentDescription("AI 左炔诺孕酮炔雌醚").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(0, 1), callbacks.asyncCandidateClicks)
    }

    @Test
    fun idleToolbarHidesSchemeChipInBothCandidateModes() {
        var twoRows by mutableStateOf(true)
        val callbacks = FeatureCallbacks()
        composeRule.setContent {
            val state = baseState(twoRowCandidateMode = twoRows).copy(
                schema = ShuangpinDecoder.getSchema("microsoft")
            )
            NeximeImeRoot(state = state, callbacks = callbacks)
        }

        for (showTwoRows in listOf(true, false)) {
            composeRule.runOnIdle { twoRows = showTwoRows }
            composeRule.onNodeWithText("微拼 ▾", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText("微拼", useUnmergedTree = true).assertExists()
        }
    }

    @Test
    fun globeLongPressOpensLanguagePopupAndSelectsJapanese() {
        val callbacks = FeatureCallbacks()
        var hideJapanese by mutableStateOf(false)
        composeRule.setContent { NeximeGlobeKey(callbacks = callbacks, hideJapaneseInput = hideJapanese) }
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onAllNodesWithContentDescription(context.getString(R.string.cd_key_globe)).onFirst()
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        composeRule.onNodeWithText("中文").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.keyboard_english)).assertIsDisplayed()
        composeRule.onNodeWithText("日本語").performClick()
        composeRule.onNodeWithText("日本語").assertDoesNotExist()
        assertEquals(listOf(NeximeInputLanguage.JAPANESE), callbacks.selectedInputLanguages)
        assertTrue(callbacks.overlayChanges.isEmpty())
        composeRule.onAllNodesWithContentDescription(context.getString(R.string.cd_key_globe)).onFirst()
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        composeRule.onNodeWithText("日本語手書き").performClick()
        composeRule.runOnIdle { hideJapanese = true }
        composeRule.onAllNodesWithContentDescription(context.getString(R.string.cd_key_globe)).onFirst()
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        composeRule.onNodeWithText("日本語手書き").assertDoesNotExist()
        composeRule.onNodeWithText("中文手写").performClick()
        assertEquals(
            listOf(
                NeximeInputLanguage.JAPANESE,
                NeximeInputLanguage.JAPANESE_HANDWRITING,
                NeximeInputLanguage.CHINESE_HANDWRITING
            ),
            callbacks.selectedInputLanguages
        )
        assertEquals(listOf(NeximeOverlayPanel.NONE, NeximeOverlayPanel.NONE), callbacks.overlayChanges)
    }

    @Test
    fun globeLongPressOnlyOffersSystemPickerWhenAvailable() {
        val callbacks = FeatureCallbacks()
        composeRule.setContent { NeximeGlobeKey(callbacks = callbacks) }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onAllNodesWithContentDescription(context.getString(R.string.cd_key_globe)).onFirst()
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        composeRule.onNodeWithText("中文").assertIsDisplayed()
        composeRule.onNodeWithText("切换输入法").assertDoesNotExist()
        composeRule.runOnIdle { callbacks.offerInputMethodSwitch = true }
        composeRule.onNodeWithText("切换输入法").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, callbacks.inputMethodPickers) }
        composeRule.onNodeWithText("切换输入法").performClick()
        composeRule.onNodeWithText("中文").assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, callbacks.inputMethodPickers)
            assertTrue(callbacks.selectedInputLanguages.isEmpty())
        }
    }

    @Test
    fun keyboardLayoutSelectsHandwritingAndHidesJapaneseOptionWhenDisabled() {
        var state by mutableStateOf(baseState())
        val callbacks = FeatureCallbacks()
        composeRule.setContent {
            NeximeKeyboardLayoutPanel(state, bodyHeight = 230.dp, callbacks = callbacks)
        }

        composeRule.onNodeWithText("中文手写").assertDoesNotExist()
        composeRule.onNodeWithText("手写").performClick()
        composeRule.onNodeWithText("中文手写").performClick()
        composeRule.onNodeWithText("日本語手書き").performClick()
        assertEquals(
            listOf(NeximeInputLanguage.CHINESE_HANDWRITING, NeximeInputLanguage.JAPANESE_HANDWRITING),
            callbacks.selectedInputLanguages
        )
        assertEquals(listOf(NeximeOverlayPanel.NONE, NeximeOverlayPanel.NONE), callbacks.overlayChanges)

        composeRule.runOnIdle {
            state = state.copy(inputLanguage = NeximeInputLanguage.CHINESE_HANDWRITING, hideJapaneseInput = true)
        }
        assertTrue(composeRule.onNodeWithText("手写").fetchSemanticsNode().config[SemanticsProperties.Selected])
        composeRule.onNodeWithText("中文手写").assertIsDisplayed()
        composeRule.onNodeWithText("日本語手書き").assertDoesNotExist()
    }

    @Test
    fun japaneseToolbarHandwritingTogglesFullScreenAndRestoresThePreferredMode() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        try {
            service.assetInitJob?.cancel()
            val callbacks = service.keyboardCallbacks
            callbacks.onSelectInputLanguage(NeximeInputLanguage.JAPANESE)
            val toolbarState = baseState().copy(inputLanguage = service.inputLanguage)
            executeToolbarToolClick("handwriting", toolbarState, callbacks)
            assertEquals(NeximeOverlayPanel.HANDWRITING, service.overlayPanel)
            composeRule.setContent {
                NeximeImeRoot(
                    state = baseState().copy(
                        inputLanguage = service.inputLanguage,
                        overlayPanel = service.overlayPanel,
                        handwritingFullScreen = service.isFullScreenHandwriting,
                        handwritingClearEpoch = service.handwritingClearEpoch
                    ),
                    callbacks = callbacks
                )
            }
            val canvas = composeRule.onNodeWithTag("handwriting_canvas")
            composeRule.onNodeWithText("五笔画").assertDoesNotExist()
            val halfHeight = canvas.fetchSemanticsNode().boundsInRoot.height
            composeRule.onNodeWithText("全屏").performClick()
            composeRule.onNodeWithText("半屏").assertIsDisplayed()
            assertTrue(canvas.fetchSemanticsNode().boundsInRoot.height > halfHeight)
            composeRule.onNodeWithText("键盘").performClick()
            canvas.assertDoesNotExist()
            assertEquals(NeximeInputLanguage.JAPANESE, service.inputLanguage)
            assertTrue(service.prefs.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, false))

            composeRule.runOnIdle { callbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE_HANDWRITING) }
            composeRule.onNodeWithText("半屏").assertIsDisplayed().performClick()
            composeRule.onNodeWithText("全屏").assertIsDisplayed()
            assertFalse(service.prefs.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, true))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun handwritingCanvasPublishesAndCommitsInNormalCandidateRow() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        try {
            service.assetInitJob?.cancel()
            val editor = EditText(ApplicationProvider.getApplicationContext())
            val connection = checkNotNull(editor.onCreateInputConnection(EditorInfo()))
            InputMethodService::class.java.getDeclaredField("mStartedInputConnection").apply {
                isAccessible = true
                set(service, connection)
            }
            val callbacks = service.keyboardCallbacks
            var dispatchedStrokeCount = 0
            val recordingCallbacks = object : NeximeKeyboardCallbacks by callbacks {
                override fun onHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) {
                    dispatchedStrokeCount = strokes.size
                    callbacks.onHandwritingStrokesUpdated(strokes)
                }
            }
            callbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE_HANDWRITING)
            composeRule.setContent {
                NeximeImeRoot(
                    state = baseState().copy(
                        inputLanguage = service.inputLanguage,
                        rawInput = service.rawInput,
                        candidates = service.candidates,
                        handwritingClearEpoch = service.handwritingClearEpoch
                    ),
                    callbacks = recordingCallbacks
                )
            }
            val canvas = composeRule.onNodeWithTag("handwriting_canvas")
            canvas.assertIsDisplayed()
            composeRule.onNodeWithText("手写区").assertIsDisplayed()
            composeRule.onNodeWithText("清空").assertIsDisplayed()
            composeRule.onNodeWithText("撤销").assertIsDisplayed()

            fun draw(vararg coordinates: Int) {
                canvas.performTouchInput {
                    val scale = minOf(width, height) / 100f
                    val origin = center - Offset(50f * scale, 50f * scale)
                    val points = coordinates.toList().chunked(2).map { (x, y) ->
                        origin + Offset(x * scale, y * scale)
                    }
                    down(points.first())
                    for (point in points.drop(1)) moveTo(point)
                    up()
                }
            }
            fun awaitCandidate(expected: String, strokeCount: Int) {
                composeRule.runOnIdle { assertEquals(strokeCount, dispatchedStrokeCount) }
                composeRule.waitUntil(timeoutMillis = 10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    service.handwritingQueryJob?.isCompleted == true
                }
                assertTrue(
                    "Expected $expected in the first three handwriting candidates, got ${service.candidates.map { it.text }}",
                    service.candidates.take(3).any { it.text == expected && it.source == "handwriting" }
                )
            }
            draw(19, 32, 23, 46, 26, 65)
            draw(23, 33, 51, 32, 78, 30, 78, 42, 73, 59)
            draw(27, 61, 50, 60, 76, 58)
            draw(48, 9, 50, 30, 50, 60, 49, 89)
            awaitCandidate("中", 4)
            val epoch = service.handwritingClearEpoch
            assertEquals("", service.rawInput)
            composeRule.onNodeWithText("手写区").assertDoesNotExist()
            composeRule.onNodeWithText("中").assertIsDisplayed().performClick()
            composeRule.runOnIdle {
                assertEquals("中", editor.text.toString())
                assertTrue(service.candidates.none { it.source == "handwriting" })
                assertEquals(epoch + 1, service.handwritingClearEpoch)
            }
            composeRule.onNodeWithText("手写区").assertIsDisplayed()

            composeRule.runOnIdle { callbacks.onSelectInputLanguage(NeximeInputLanguage.JAPANESE_HANDWRITING) }
            composeRule.onNodeWithText("、").assertIsDisplayed()
            composeRule.onNodeWithText(service.getString(R.string.keyboard_handwriting_area)).assertIsDisplayed()
            composeRule.runOnIdle { assertEquals(NeximeInputLanguage.JAPANESE_HANDWRITING, service.inputLanguage) }
            draw(30, 32, 45, 34, 62, 31, 74, 28)
            draw(50, 17, 48, 41, 45, 67, 48, 91)
            draw(66, 43, 59, 66, 48, 78, 31, 88, 27, 75, 40, 56, 64, 49, 80, 56, 88, 73, 79, 87, 64, 95)
            awaitCandidate("あ", 3)
            composeRule.onNodeWithText("あ").assertIsDisplayed().performClick()
            composeRule.onNodeWithText(service.getString(R.string.keyboard_handwriting_area)).assertIsDisplayed()
            assertEquals("中あ", editor.text.toString())

            composeRule.runOnIdle { service.handwritingAutoCommitMs = HANDWRITING_AUTO_COMMIT_RANGE.first }
            draw(24, 49, 50, 48, 77, 47)
            composeRule.waitUntil(timeoutMillis = 10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                service.candidates.firstOrNull()?.source == "handwriting"
            }
            val top = service.candidates.first().text
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(service.handwritingAutoCommitMs.toLong()))
            assertEquals("中あ$top", editor.text.toString())
            assertTrue(service.candidates.isEmpty())

            composeRule.onNodeWithText("键盘").performClick()
            canvas.assertDoesNotExist()
            assertEquals(NeximeInputLanguage.CHINESE, service.inputLanguage)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun candidateBlockUndoRestoresLearnedEnglishWordAndBigram() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        try {
            service.assetInitJob?.cancel()
            service.userDict = AndroidUserDict(java.io.File(service.cacheDir, "candidate-undo.sqlite"))
            service.userDict.recordEnglishCommit("Nexime", protectFromAutocorrect = true)
            service.userDict.recordEnglishBigram("hello", "Nexime")
            service.candidates = listOf(RichCandidate(id = "test", text = "Nexime", score = 1.0))
            service.keyboardCallbacks.onForgetWordConfirm("Nexime")
            assertTrue(service.userDict.isBlocked("nexime"))
            assertTrue(service.candidates.isEmpty())
            assertTrue(service.userDict.queryEnglishNextWords("hello").isEmpty())
            assertEquals(service.getString(R.string.candidate_blocked_undo), service.undoChipLabel)

            service.keyboardCallbacks.onUndoChipTap()
            assertFalse(service.userDict.isBlocked("Nexime"))
            assertEquals("Nexime" to 1, service.userDict.getLearnedEnglishWords()["nexime"])
            assertEquals(listOf("Nexime" to 1), service.userDict.queryEnglishNextWords("hello"))
            assertEquals(null, service.undoChipLabel)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun savedStrokeLayoutMigratesToDefaultPinyin() {
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(NeximeInputMethodService.PREF_SCHEMA_ID, "stroke")
            .putString(NeximeInputMethodService.PREF_LAST_26KEY_SCHEMA_ID, "stroke")
            .putString(NeximeInputMethodService.PREF_INPUT_LANGUAGE, "stroke")
            .commit()

        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        try {
            val service = controller.get()
            service.assetInitJob?.cancel()
            assertEquals("microsoft", service.schemaId)
            assertEquals(NeximeInputLanguage.CHINESE, service.inputLanguage)
            assertEquals(NeximeLayer.PRIME, service.currentLayer)
            assertEquals("microsoft", prefs.getString(NeximeInputMethodService.PREF_SCHEMA_ID, null))
            assertEquals("microsoft", prefs.getString(NeximeInputMethodService.PREF_LAST_26KEY_SCHEMA_ID, null))
            assertEquals("zh", prefs.getString(NeximeInputMethodService.PREF_INPUT_LANGUAGE, null))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun languageModeAndLayoutSurviveServiceRecreationAndTemporaryEditorOverrides() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        val subtype = InputMethodSubtype.InputMethodSubtypeBuilder()
            .setLanguageTag("en-US").setSubtypeMode("keyboard").build()
        val subtypeChanged = NeximeInputMethodService::class.java
            .getDeclaredMethod("onCurrentInputMethodSubtypeChanged", InputMethodSubtype::class.java)
            .apply { isAccessible = true }
        try {
            service.assetInitJob?.cancel()
            subtypeChanged.invoke(service, subtype)
            service.keyboardCallbacks.onToggleEnglishInputMode()
            assertEquals(service.getString(R.string.service_english_letter_mode), ShadowToast.getTextOfLatestToast())
            service.keyboardCallbacks.onSelectSchemaId("t9")
            service.keyboardCallbacks.onSelectInputLanguage(NeximeInputLanguage.JAPANESE)
            subtypeChanged.invoke(service, subtype)
            assertEquals(NeximeInputLanguage.JAPANESE, service.inputLanguage)
        } finally {
            controller.destroy()
        }

        val restarted = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val restored = restarted.get()
        try {
            restored.assetInitJob?.cancel()
            val text = android.text.InputType.TYPE_CLASS_TEXT
            fun startEditor(type: Int) = restored.onStartInput(EditorInfo().apply { inputType = type }, false)
            startEditor(text)
            assertEquals(NeximeInputLanguage.JAPANESE, restored.inputLanguage)
            assertTrue(restored.englishLetterMode)
            for (variation in listOf(
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            )) {
                startEditor(text or variation)
                assertEquals(NeximeInputLanguage.ENGLISH, restored.inputLanguage)
                assertEquals(NeximeLayer.PRIME, restored.currentLayer)
                restored.keyboardCallbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE)
                startEditor(text)
                assertEquals(NeximeInputLanguage.JAPANESE, restored.inputLanguage)
            }
            restored.keyboardCallbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE)
            assertEquals("t9", restored.schemaId)
            assertEquals(NeximeLayer.T9, restored.currentLayer)
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun switchingFromJapaneseToChineseCommitsVisibleKana() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        try {
            service.assetInitJob?.cancel()
            val editor = EditText(ApplicationProvider.getApplicationContext())
            val connection = checkNotNull(editor.onCreateInputConnection(EditorInfo()))
            InputMethodService::class.java.getDeclaredField("mStartedInputConnection").apply {
                isAccessible = true
                set(service, connection)
            }
            service.inputLanguage = NeximeInputLanguage.JAPANESE
            service.inlineComposing = true
            service.rawInput = "konnichiha"
            service.runTranslationPipeline()
            assertEquals("こんにちは", editor.text.toString())

            service.keyboardCallbacks.onToggleLanguage()
            assertEquals(NeximeInputLanguage.CHINESE, service.inputLanguage)
            assertEquals("", service.rawInput)
            assertEquals("こんにちは", editor.text.toString())
            assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun numberModeKeyUsesPreferenceAfterImeRestart() {
        val key = NeximeInputMethodService.PREF_NUMBER_PAD_FOR_123
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        val prefs = service.prefs
        try {
            service.assetInitJob?.cancel()
            prefs.edit().remove(key).apply()
            service.keyboardCallbacks.onNumberModeTap()
            assertEquals(NeximeLayer.SYMBOL_1, service.currentLayer)
            prefs.edit().putBoolean(key, true).apply()
            service.keyboardCallbacks.onNumberModeTap()
            assertEquals(NeximeLayer.DIGIT, service.currentLayer)
        } finally {
            controller.destroy()
        }

        val restarted = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        try {
            val restored = restarted.get()
            restored.assetInitJob?.cancel()
            restored.keyboardCallbacks.onNumberModeTap()
            assertEquals(NeximeLayer.DIGIT, restored.currentLayer)
        } finally {
            prefs.edit().remove(key).apply()
            restarted.destroy()
        }
    }

    @Test
    fun keyboardLayoutDismissAndReselectPreserveInlineShuangpinDraft() {
        val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = controller.get()
        try {
            service.assetInitJob?.cancel()
            val editor = EditText(ApplicationProvider.getApplicationContext())
            val connection = checkNotNull(editor.onCreateInputConnection(EditorInfo()))
            InputMethodService::class.java.getDeclaredField("mStartedInputConnection").apply {
                isAccessible = true
                set(service, connection)
            }
            val draft = "nihk"
            val expanded = ShuangpinDecoder.expandInputBySchema(draft, "microsoft")
            val preedit = expanded.inlinePreedit
            val candidates = listOf(RichCandidate(id = "nihao", text = "你好"))
            service.schemaId = "microsoft"
            service.inputLanguage = NeximeInputLanguage.CHINESE
            service.rawInput = draft
            service.currentExpanded = expanded
            service.candidates = candidates
            connection.setComposingText(preedit, 1)
            service.hadInlineComposingInEditor = true
            service.editorComposingSpanActive = true
            val callbacks = service.keyboardCallbacks

            fun assertDraft() {
                assertEquals("ni hk", preedit)
                assertEquals(preedit, editor.text.toString())
                assertEquals(draft, service.rawInput)
                assertEquals(expanded, service.currentExpanded)
                assertEquals(candidates, service.candidates)
            }

            composeRule.setContent {
                if (service.overlayPanel == NeximeOverlayPanel.KEYBOARD_LAYOUT) {
                    NeximeKeyboardLayoutPanel(
                        state = baseState().copy(schema = ShuangpinDecoder.getSchema(service.schemaId)),
                        bodyHeight = 230.dp,
                        callbacks = callbacks
                    )
                } else {
                    val state = baseState()
                    NeximeToolbarToolButton(checkNotNull(resolveToolbarToolVisual("layout", state)), state, callbacks)
                }
            }
            fun openKeyboardLayout() {
                composeRule.onAllNodesWithContentDescription("键盘布局").onFirst().performClick()
                composeRule.runOnIdle {
                    assertEquals(NeximeOverlayPanel.KEYBOARD_LAYOUT, service.overlayPanel)
                    assertDraft()
                }
                composeRule.onNodeWithText("拼音").assertIsDisplayed()
                composeRule.onNodeWithText("微软双拼").assertDoesNotExist()
            }

            for (dismiss in listOf<() -> Unit>(
                { composeRule.onNodeWithContentDescription(service.getString(R.string.cd_close)).performClick() },
                {
                    composeRule.onNodeWithText("拼音").performClick()
                    composeRule.onNodeWithText("微软双拼").performClick()
                }
            )) {
                openKeyboardLayout()
                dismiss()
                composeRule.runOnIdle {
                    assertEquals(NeximeOverlayPanel.NONE, service.overlayPanel)
                    assertDraft()
                }
            }

            openKeyboardLayout()
            composeRule.onNodeWithText("拼音").performClick()
            composeRule.onNodeWithText("小鹤双拼").performClick()
            composeRule.runOnIdle {
                assertEquals("xiaohe", service.schemaId)
                assertEquals(NeximeOverlayPanel.NONE, service.overlayPanel)
                assertEquals("", service.rawInput)
                assertEquals(draft, editor.text.toString())
            }

            composeRule.onAllNodesWithContentDescription("键盘布局").onFirst().performClick()
            composeRule.onNodeWithText("五笔").performClick()
            composeRule.onNodeWithText(service.getString(R.string.service_schema_wubi86_name)).performClick()
            composeRule.runOnIdle { assertEquals("wubi86", service.schemaId) }

            composeRule.onAllNodesWithContentDescription("键盘布局").onFirst().performClick()
            composeRule.onNodeWithText("九键").performClick()
            composeRule.runOnIdle {
                assertEquals("t9", service.schemaId)
                assertEquals(NeximeLayer.T9, service.currentLayer)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun voiceRetryHeaderShowsProgressAndAnExplicitRetryAction() {
        val callbacks = FeatureCallbacks()
        var voice by mutableStateOf(VoiceUiState(
            status = VoiceStatus.PROCESSING, statusDetail = "重试中…", bufferedVoiceRetry = true
        ))
        composeRule.setContent {
            NeximeImeRoot(state = baseState().copy(voiceState = voice), callbacks = callbacks)
        }
        composeRule.onNodeWithText("重试中…").assertIsDisplayed()
        composeRule.runOnIdle {
            voice = voice.copy(status = VoiceStatus.ERROR, statusDetail = "", errorHint = "识别失败")
        }
        composeRule.onNodeWithText("识别失败，点此重试").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, callbacks.voiceToggles) }
    }

    @Test
    fun completeChineseCandidatesPrecedeMarkedFallbacksInStripAndGrid() {
        val expanded = ShuangpinDecoder.expandInputBySchema("wofihk", "microsoft")
        val prefix = RichCandidate("prefix", "我", score = 210.0, consumedSyllables = 1)
        val segmented = RichCandidate("segmented", "我fi好", score = 200.0, source = "sentence_segmented", consumedSyllables = 3)
        val full = RichCandidate("full", "我很好", score = 188.0, source = "sentence_dag", consumedSyllables = 3)
        val raw = RichCandidate("raw", "wofihao", score = 10.0, source = "raw_fallback", consumedSyllables = 3)
        val ranked = prioritizeCompleteChineseCandidates(listOf(prefix, segmented, full, raw), expanded.spans.size)
        assertEquals(listOf(full, prefix, segmented, raw), ranked)
        assertEquals(listOf(segmented, prefix, raw), prioritizeCompleteChineseCandidates(listOf(segmented, prefix, raw), 3))
        var showGrid by mutableStateOf(false)
        composeRule.setContent {
            NeximeImeRoot(
                state = baseState().copy(
                    rawInput = "wofihk",
                    composingSpans = expanded.spans,
                    candidates = ranked,
                    moreCandidatesExpanded = showGrid
                ),
                callbacks = FeatureCallbacks()
            )
        }
        fun assertHints() {
            composeRule.onAllNodesWithText("分段 · fi hao", useUnmergedTree = true).onFirst().assertIsDisplayed()
            composeRule.onAllNodesWithText("含原码", useUnmergedTree = true).onFirst().assertIsDisplayed()
        }
        assertHints()
        composeRule.runOnIdle { showGrid = true }
        assertHints()
    }

    @Test
    fun toolbarMenuStaysPinnedAndIncludesToolsHiddenFromTheStrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val menu = composeRule.onNodeWithContentDescription(context.getString(R.string.cd_keyboard_tools_menu))
        val clipboard = context.getString(R.string.keyboard_clipboard)
        val languages = context.getString(R.string.keyboard_languages)
        val script = context.getString(R.string.keyboard_switch_chinese_script_current_simplified_chinese)
        var panel by mutableStateOf(NeximeOverlayPanel.NONE)
        val callbacks = FeatureCallbacks()
        val state = baseState().copy(toolbarOrder = listOf("settings"), hiddenToolbarTools = setOf("clipboard", "languages", "chinese_script"))
        composeRule.setContent {
            NeximeImeRoot(state = state.copy(overlayPanel = panel), callbacks = callbacks)
        }

        val pinned = menu.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val settings = composeRule.onNodeWithContentDescription(context.getString(R.string.keyboard_settings))
        assertTrue(pinned.left < settings.fetchSemanticsNode().boundsInRoot.left)
        composeRule.onNodeWithContentDescription(context.getString(R.string.keyboard_one_hand)).performScrollTo()
        assertEquals(pinned, menu.fetchSemanticsNode().boundsInRoot)
        composeRule.onNodeWithContentDescription(clipboard).assertDoesNotExist()
        menu.performClick()
        assertEquals(NeximeOverlayPanel.TOOLBOX, callbacks.overlayChanges.last())

        composeRule.runOnIdle { panel = NeximeOverlayPanel.TOOLBOX }
        composeRule.onNodeWithText(clipboard).assertIsDisplayed().performClick()
        assertEquals(NeximeOverlayPanel.CLIPBOARD, callbacks.overlayChanges.last())

        val grid = composeRule.onNode(hasScrollToIndexAction())
        val order = resolveFullToolbarOrder(DEFAULT_NEXIME_TOOLBAR_ORDER)
        grid.performScrollToIndex(order.indexOf("languages"))
        composeRule.onNodeWithText(languages).assertIsDisplayed().performClick()
        assertEquals(NeximeOverlayPanel.LANGUAGES, callbacks.overlayChanges.last())
        composeRule.onNodeWithText(script).assertIsDisplayed().performClick()
        assertEquals(1, callbacks.chineseScriptToggles)
    }

    @Test
    fun toolbar_scrollsToToolsWithoutOverflowOrEditingPopup() {
        val callbacks = FeatureCallbacks()
        val uiState = baseState().copy(hiddenToolbarTools = setOf("clipboard"))

        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("更多").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("更多工具").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("剪贴板").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("收起键盘").assertIsDisplayed()

        val expectedLabels = listOf(
            "键盘布局", "中文手写", "语音", "常用语", "翻译", "花漾字", "主题", "编辑",
            "尺寸", "表情", "符号", "LaTeX公式", "双行", "简繁切换，当前简体中文", "悬浮", "语言", "单手", "设置"
        )
        for (label in expectedLabels) {
            composeRule.onAllNodesWithContentDescription(label).onFirst().performScrollTo().assertIsDisplayed()
        }

        // Trigger LaTeX tool
        composeRule.onAllNodesWithContentDescription("LaTeX公式").onFirst().performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected LaTeX tool to open NeximeOverlayPanel.LATEX",
            callbacks.overlayChanges.contains(NeximeOverlayPanel.LATEX)
        )

        // Trigger Two-Row Candidate tool
        composeRule.onAllNodesWithContentDescription("双行").onFirst().performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, callbacks.twoRowToggles)

        composeRule.onAllNodesWithContentDescription("简繁切换，当前简体中文").onFirst().performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, callbacks.chineseScriptToggles)
        composeRule.onAllNodesWithContentDescription("语言").onFirst().performScrollTo().performClick()
        assertTrue(callbacks.overlayChanges.contains(NeximeOverlayPanel.LANGUAGES))
        composeRule.onNodeWithContentDescription("收起键盘").assertIsDisplayed()
    }
}
