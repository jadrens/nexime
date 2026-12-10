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
 * Simulated Human UI Operation & Touch Ergonomics Benchmark Suite.
 *
 * Drives REAL rendered Compose keyboard trees (`NeximeImeRoot`, `NeximeClipboardPanel`,
 * `NeximeQuickPhrasesPanel`, `NeximeMoreCandidatesPanel`, `NeximeHandwritingAndStrokePanel`,
 * `NeximeToolboxPanel`) under Robolectric + `createComposeRule()`, querying exact rendered
 * `boundsInRoot` coordinates and injecting realistic human multi-touch, flick, glide, trackpad,
 * T9, candidate, productivity, and layout/accessibility audits.
 */
@RunWith(RobolectricTestRunner::class)
abstract class HumanUiTestHarness {

    internal data class TaskScorecard(
        val taskId: Int,
        val title: String,
        val summaryMetrics: String,
        val score: Double,
        val details: List<String>
    )

    internal var portraitAuditSummary: LayoutAuditSummary?
        get() = HumanUiBenchmarkStore.portraitAuditSummary
        set(value) { HumanUiBenchmarkStore.portraitAuditSummary = value }

    internal var landscapeAuditSummary: LayoutAuditSummary?
        get() = HumanUiBenchmarkStore.landscapeAuditSummary
        set(value) { HumanUiBenchmarkStore.landscapeAuditSummary = value }

    internal fun fmtPct(v: Double): String = HumanUiBenchmarkStore.fmtPct(v)

    internal fun recordTaskResult(result: TaskScorecard) {
        HumanUiBenchmarkStore.recordTaskResult(
            HumanUiBenchmarkStore.TaskScorecard(
                taskId = result.taskId,
                title = result.title,
                summaryMetrics = result.summaryMetrics,
                score = result.score,
                details = result.details
            )
        )
    }

    internal fun maybePublishCombinedTask8() = HumanUiBenchmarkStore.maybePublishCombinedTask8()

    internal fun ensureGlideEnglishVocabularyLoaded() = HumanUiBenchmarkStore.ensureGlideEnglishVocabularyLoaded()

    @get:Rule
    val composeRule = createComposeRule()

    // =========================================================================
    // Reusable RecordingKeyboardCallbacks capturing every UI callback event
    // =========================================================================

    class RecordingKeyboardCallbacks(
        private val onCandidateLongPressHook: ((Int, RichCandidate) -> Unit)? = null,
        private val onToggleSingleCharHook: (() -> Unit)? = null,
        private val onToneFilterHook: ((Int) -> Unit)? = null,
        private val onLengthFilterHook: ((Int) -> Unit)? = null,
        private val onSubCharCommitHook: ((String) -> Unit)? = null
    ) : NeximeKeyboardCallbacks {

        val haptics = mutableListOf<KeyHapticKind>()
        val typedChars = mutableListOf<Char>()
        val secondarySymbols = mutableListOf<String>()
        val committedSymbols = mutableListOf<String>()
        val t9Digits = mutableListOf<Char>()
        val t9SyllableSelections = mutableListOf<T9PinyinEngine.T9SyllableOption>()
        val glidePaths = mutableListOf<List<GlideTypingEngine.GlidePoint>>()
        val cursorMoves = mutableListOf<Int>()
        var backspaceTaps = 0
        var clearComposingCount = 0
        var spaceTaps = 0
        var enterTaps = 0
        var shiftTaps = 0
        var languageToggles = 0
        var longPressLanguagePickers = 0
        val layerSwitches = mutableListOf<NeximeLayer>()
        val backspaceSwipeSteps = mutableListOf<Int>()
        var backspaceSwipeCommitted = 0
        var backspaceSwipeCancelled = 0
        var backspaceDeleteWordCount = 0
        val candidateSelections = mutableListOf<Pair<Int, RichCandidate>>()
        val candidateLongPresses = mutableListOf<Pair<Int, RichCandidate>>()
        val subCharCommits = mutableListOf<String>()
        val syllableSplits = mutableListOf<Int>()
        val truncations = mutableListOf<Int>()
        val toneFilterChanges = mutableListOf<Int>()
        val lengthFilterChanges = mutableListOf<Int>()
        var singleCharToggles = 0
        var moreCandidatesToggles = 0
        var translateClears = 0
        var translateToggles = 0
        var translateDirectionCycles = 0
        var translateCommits = 0
        val quickPhraseCommits = mutableListOf<QuickPhraseItem>()
        val quickPhraseAdds = mutableListOf<Triple<QuickPhraseCategory, String, String>>()
        val quickPhraseDeletes = mutableListOf<String>()
        val quickPhrasePinToggles = mutableListOf<String>()
        val overlayPanelChanges = mutableListOf<NeximeOverlayPanel>()
        val toolTaps = mutableListOf<String>()
        val clipboardCommits = mutableListOf<ClipboardClipItem>()
        val oneHandedModeChanges = mutableListOf<String>()
        val schemaSelections = mutableListOf<String>()
        val fancyTextSelections = mutableListOf<FancyTextStyle>()
        val colorPresetSelections = mutableListOf<String>()
        val textContextActions = mutableListOf<String>()
        val handwritingStrokeUpdates = mutableListOf<List<List<HandwritingStrokeRecognizer.InkPoint>>>()
        val strokeKeyTaps = mutableListOf<Char>()
        var floatingToggles = 0
        var t9LayoutToggles = 0
        var settingsOpens = 0
        var voiceMicTaps = 0
        var hideKeyboardCount = 0

        private var swipeHadNonZeroStep = false

        fun reset() {
            haptics.clear()
            typedChars.clear()
            secondarySymbols.clear()
            committedSymbols.clear()
            t9Digits.clear()
            t9SyllableSelections.clear()
            glidePaths.clear()
            cursorMoves.clear()
            backspaceTaps = 0
            clearComposingCount = 0
            spaceTaps = 0
            enterTaps = 0
            shiftTaps = 0
            languageToggles = 0
            longPressLanguagePickers = 0
            layerSwitches.clear()
            backspaceSwipeSteps.clear()
            backspaceSwipeCommitted = 0
            backspaceSwipeCancelled = 0
            backspaceDeleteWordCount = 0
            swipeHadNonZeroStep = false
            candidateSelections.clear()
            candidateLongPresses.clear()
            subCharCommits.clear()
            syllableSplits.clear()
            truncations.clear()
            toneFilterChanges.clear()
            lengthFilterChanges.clear()
            singleCharToggles = 0
            moreCandidatesToggles = 0
            translateClears = 0
            translateToggles = 0
            translateDirectionCycles = 0
            translateCommits = 0
            quickPhraseCommits.clear()
            quickPhraseAdds.clear()
            quickPhraseDeletes.clear()
            quickPhrasePinToggles.clear()
            overlayPanelChanges.clear()
            toolTaps.clear()
            clipboardCommits.clear()
            oneHandedModeChanges.clear()
            schemaSelections.clear()
            fancyTextSelections.clear()
            colorPresetSelections.clear()
            textContextActions.clear()
            handwritingStrokeUpdates.clear()
            strokeKeyTaps.clear()
            floatingToggles = 0
            t9LayoutToggles = 0
            settingsOpens = 0
            voiceMicTaps = 0
            hideKeyboardCount = 0
        }

        override fun onKeyPressHaptic() { haptics.add(KeyHapticKind.TAP) }
        override fun onKeyHaptic(kind: KeyHapticKind) { haptics.add(kind) }
        override fun onPrimaryChar(ch: Char) { typedChars.add(ch) }
        override fun onSecondarySymbol(text: String) { secondarySymbols.add(text) }
        override fun onCommitSymbolText(text: String) { committedSymbols.add(text) }
        override fun onBackspaceTap() { backspaceTaps++ }
        override fun onClearComposing() { clearComposingCount++ }
        override fun onSpaceTap() { spaceTaps++ }
        override fun onSpaceCursorMove(deltaSteps: Int) { cursorMoves.add(deltaSteps) }
        override fun onSpaceCursorMoveResult(deltaSteps: Int): Boolean {
            cursorMoves.add(deltaSteps)
            return true
        }
        override fun onEnterTap() { enterTaps++ }
        override fun onShiftTap() { shiftTaps++ }
        override fun onToggleLanguage() { languageToggles++ }
        override fun onLongPressLanguagePicker() { longPressLanguagePickers++ }
        override fun onSwitchLayer(layer: NeximeLayer) { layerSwitches.add(layer) }
        override fun onCandidateTap(index: Int, candidate: RichCandidate) {
            candidateSelections.add(index to candidate)
        }
        override fun onCandidateLongPress(index: Int, candidate: RichCandidate) {
            candidateLongPresses.add(index to candidate)
            onCandidateLongPressHook?.invoke(index, candidate)
        }
        override fun onToggleMoreCandidates() { moreCandidatesToggles++ }
        override fun onToggleSingleCharFilter() {
            singleCharToggles++
            onToggleSingleCharHook?.invoke()
        }
        override fun onOpenSettings() {
            settingsOpens++
            toolTaps.add("settings")
        }
        override fun onToggleNumberRow() { toolTaps.add("number_row") }
        override fun onToggleShuangpinHints() { toolTaps.add("shuangpin_hints") }
        override fun onCycleThemeMode() { toolTaps.add("cycle_theme") }
        override fun onTriggerAuxOrSlash() { toolTaps.add("aux_slash") }
        override fun onHideKeyboard() { hideKeyboardCount++ }
        override fun onSetOverlayPanel(panel: NeximeOverlayPanel) {
            overlayPanelChanges.add(panel)
            if (panel != NeximeOverlayPanel.NONE) {
                toolTaps.add("panel:${panel.name}")
            }
        }
        override fun onUpdateBottomPaddingDp(dp: Int) {}
        override fun onToggleRespectNavBarInset() {}
        override fun onUpdateKeyboardHeightPercent(percent: Int) {}
        override fun onUpdateKeyboardWidthPercent(percent: Int) {}
        override fun onUpdateKeyboardOffsetXDp(offsetDp: Int) {}
        override fun onResetKeyboardDimensions() {}
        override fun onSetOneHandedMode(mode: String) {
            oneHandedModeChanges.add(mode)
            toolTaps.add("one_handed:$mode")
        }
        override fun onSelectSchemaId(schemaId: String) { schemaSelections.add(schemaId) }
        override fun onCommitClipboardClip(clip: ClipboardClipItem) { clipboardCommits.add(clip) }
        override fun onAddPinnedClip(text: String) {}
        override fun onDismissClipboardSuggestion(clipId: String) {}
        override fun onTogglePinClipboardClip(clipId: String) {}
        override fun onDeleteClipboardClip(clipId: String) {}
        override fun onClearUnpinnedClips() {}
        override fun onRequestMediaPermission() {}
        override fun onUpdateToolbarOrder(order: List<String>) {}
        override fun onToggleSelectionLock() {}
        override fun onCursorDpad(keyCode: Int) {}
        override fun onTextContextAction(action: String) { textContextActions.add(action) }
        override fun onVoiceMicTap() {
            voiceMicTaps++
            toolTaps.add("voice")
        }
        override fun onVoiceToggleListening() {}
        override fun onVoiceToggleLanguage() {}
        override fun onVoiceSelectAlternative(text: String) {}
        override fun onVoiceClose() {}
        override fun onVoiceOpenSystemSettings() {}
        override fun onVoiceOpenAppPermissionSettings() {}
        override fun onVoiceSwitchSystemVoiceIme() {}
        override fun onGlideFinished(points: List<GlideTypingEngine.GlidePoint>) {
            glidePaths.add(points)
        }
        override fun onBackspaceSwipeUpdate(steps: Int) {
            backspaceSwipeSteps.add(steps)
            if (steps > 0) {
                swipeHadNonZeroStep = true
            } else if (steps == 0 && swipeHadNonZeroStep) {
                backspaceSwipeCancelled++
                swipeHadNonZeroStep = false
            }
        }
        override fun onBackspaceSwipeCommit() {
            backspaceSwipeCommitted++
            swipeHadNonZeroStep = false
        }
        override fun onBackspaceDeleteWord() { backspaceDeleteWordCount++ }
        override fun onT9DigitTap(digit: Char) { t9Digits.add(digit) }
        override fun onT9SyllableSelect(option: T9PinyinEngine.T9SyllableOption) {
            t9SyllableSelections.add(option)
        }
        override fun onUndoChipTap() {}
        override fun onUndoChipDismiss() {}
        override fun onSmartClipEntityTap(entity: SmartClipEntity) {}
        override fun onForgetWordConfirm(word: String) {}
        override fun onForgetWordCancel() {}
        override fun onTextEditUndo() {}
        override fun onTextEditRedo() {}
        override fun onEmojiSearchCommit(query: String) {}
        override fun onToggleFloatingMode() {
            floatingToggles++
            toolTaps.add("floating")
        }
        override fun onFloatingDrag(dxDp: Int, dyDp: Int) {}
        override fun onToggleClipboardMultiSelect() {}
        override fun onToggleClipboardSelection(clipId: String) {}
        override fun onBatchDeleteClipboard() {}
        override fun onBatchPinClipboard(pin: Boolean) {}
        override fun onVoiceUndoLastUtterance() {}
        override fun onVoiceToggleContinuous() {}
        override fun onToggleT9Layout() {
            t9LayoutToggles++
            toolTaps.add("t9_toggle")
        }
        override fun onFloatingBoundsChanged(bounds: AndroidRect?) {}
        override fun onSelectColorPreset(presetId: String) { colorPresetSelections.add(presetId) }
        override fun onToggleShowKeyBorders() {}
        override fun onSetThemeMode(mode: String) {}
        override fun onCandidateSubCharCommit(ch: String) {
            subCharCommits.add(ch)
            onSubCharCommitHook?.invoke(ch)
        }
        override fun onInsertSyllableSplitAt(rawIndex: Int) { syllableSplits.add(rawIndex) }
        override fun onTruncateToSyllable(rawEndIndex: Int) { truncations.add(rawEndIndex) }
        override fun onSetSingleCharToneFilter(tone: Int) {
            toneFilterChanges.add(tone)
            onToneFilterHook?.invoke(tone)
        }
        override fun onSetCandidateLengthFilter(lenFilter: Int) {
            lengthFilterChanges.add(lenFilter)
            onLengthFilterHook?.invoke(lenFilter)
        }
        override fun onSelectFancyTextStyle(style: FancyTextStyle) { fancyTextSelections.add(style) }
        override fun onCommitQuickPhrase(item: QuickPhraseItem) { quickPhraseCommits.add(item) }
        override fun onAddQuickPhrase(category: QuickPhraseCategory, title: String, content: String) {
            quickPhraseAdds.add(Triple(category, title, content))
        }
        override fun onDeleteQuickPhrase(id: String) { quickPhraseDeletes.add(id) }
        override fun onTogglePinQuickPhrase(id: String) { quickPhrasePinToggles.add(id) }
        override fun onToggleInlineTranslate() {
            translateToggles++
            toolTaps.add("translate")
        }
        override fun onCycleTranslateDirection() { translateDirectionCycles++ }
        override fun onCommitInlineTranslation() { translateCommits++ }
        override fun onClearInlineTranslation() { translateClears++ }
        override fun onHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) {
            handwritingStrokeUpdates.add(strokes)
        }
        override fun onStrokeKeyTap(strokeChar: Char) { strokeKeyTaps.add(strokeChar) }
        override fun onStrokeBackspace() {}
        override fun onStrokeClear() {}
        override fun onCommitHandwritingCandidate(candidate: RichCandidate) {}
        override fun onCommitKaomoji(kaomoji: String) {}
        override fun onCommitBigBangText(text: String) {}
        override fun onSetKeyboardThemeModeAndPreset(mode: String, preset: String) {}
        override fun onToggleEnglishInputMode() { toolTaps.add("en_input_mode") }
        override fun onToggleTwoRowCandidateMode() { toolTaps.add("two_row_candidates") }
        override fun onAsyncCandidateClick(index: Int, candidate: RichCandidate) {}
        override fun onCommitLatexSnippet(beforeCursor: String, afterCursor: String, snippetId: String) {}
    }

    // =========================================================================
    // Helper geometry & rendering utilities
    // =========================================================================

    internal fun dpPx(dpValue: Float): Float = with(composeRule.density) { dpValue.dp.toPx() }

    internal fun baseUiState(
        schemaId: String = "quanpin",
        englishMode: Boolean = false
    ): NeximeUiState = NeximeUiState(
        schema = ShuangpinDecoder.getSchema(schemaId),
        englishMode = englishMode,
        themeMode = "light",
        colorPreset = NeximeColorPreset.DEFAULT_BLUE.id,
        respectNavBarInset = false,
        bottomPaddingDp = 0,
        flickUpEnabled = true,
        glideTypingEnabled = true,
        keyPreviewPopupEnabled = true
    )

    internal fun rootOrigin(): Offset {
        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        return Offset(rootBounds.left, rootBounds.top)
    }

    /**
     * Reads the exact rendered Compose keycap bounds from semantics (`boundsInRoot`) and converts
     * to root-local touch coordinates, accounting for Row 2's 1.5f outer inset box on `a` & `l`.
     */
    internal fun renderedKeyCenters(letters: Iterable<Char>): Map<Char, Offset> {
        val origin = rootOrigin()
        val centers = LinkedHashMap<Char, Offset>()
        for (ch in letters) {
            val node = composeRule.onNode(hasContentDescription(ch.toString()))
                .fetchSemanticsNode("Missing rendered QWERTY key '$ch'")
            val r = node.boundsInRoot
            val cx = when (ch) {
                'a' -> r.right - (r.width / 3f) // visual keycap is right 2/3 of 1.5f inset cell
                'l' -> r.left + (r.width / 3f)  // visual keycap is left 2/3 of 1.5f inset cell
                else -> r.center.x
            }
            centers[ch] = Offset(cx - origin.x, r.center.y - origin.y)
        }
        return centers
    }

    internal fun nodeCenterInRootLocal(matcher: SemanticsMatcher, pickLeftmost: Boolean = false): Offset {
        val origin = rootOrigin()
        val nodes = composeRule.onAllNodes(matcher).fetchSemanticsNodes()
        check(nodes.isNotEmpty()) { "No rendered semantics node matched $matcher" }
        val chosen = if (pickLeftmost) nodes.minBy { it.boundsInRoot.left } else nodes.first()
        val r = chosen.boundsInRoot
        return Offset(r.center.x - origin.x, r.center.y - origin.y)
    }

    internal fun allRenderedNodes(): List<SemanticsNode> {
        return composeRule.onAllNodes(
            SemanticsMatcher("any_node") { true },
            useUnmergedTree = false
        ).fetchSemanticsNodes()
    }

    internal fun nextClampedGaussian(rng: Random, sigmaPx: Float, clampPx: Float): Float {
        return (rng.nextGaussian().toFloat() * sigmaPx).coerceIn(-clampPx, clampPx)
    }

    /**
     * Builds a realistic smooth human finger trajectory across actual rendered key centers using
     * quadratic Bezier corner-rounding plus realistic thumb Gaussian tremor (`sigma = 3.5dp`).
     */
    internal fun buildHumanGlideTrajectory(
        word: String,
        keyCenters: Map<Char, Offset>,
        rng: Random,
        jitterSigmaPx: Float
    ): List<Offset> {
        val skeleton = GlideTypingEngine.collapseConsecutiveLetters(word)
        val waypoints = skeleton.mapNotNull { keyCenters[it] }
        if (waypoints.size < 2) return waypoints

        val clampPx = jitterSigmaPx * 1.85f
        val endSigmaPx = jitterSigmaPx * 0.55f
        val endClampPx = jitterSigmaPx * 1.15f
        val samplesPerLeg = 8
        val points = ArrayList<Offset>(waypoints.size * samplesPerLeg + 4)

        // Start slightly perturbed around actual first key center
        val start = Offset(
            waypoints.first().x + nextClampedGaussian(rng, endSigmaPx, endClampPx),
            waypoints.first().y + nextClampedGaussian(rng, endSigmaPx, endClampPx)
        )
        points.add(start)

        if (waypoints.size == 2) {
            val end = Offset(
                waypoints[1].x + nextClampedGaussian(rng, endSigmaPx, endClampPx),
                waypoints[1].y + nextClampedGaussian(rng, endSigmaPx, endClampPx)
            )
            val ctrl = Offset(
                (start.x + end.x) * 0.5f + nextClampedGaussian(rng, jitterSigmaPx * 0.7f, clampPx),
                (start.y + end.y) * 0.5f + nextClampedGaussian(rng, jitterSigmaPx * 0.7f, clampPx)
            )
            for (s in 1..samplesPerLeg) {
                val t = s.toFloat() / samplesPerLeg.toFloat()
                val omt = 1f - t
                val bx = omt * omt * start.x + 2f * omt * t * ctrl.x + t * t * end.x
                val by = omt * omt * start.y + 2f * omt * t * ctrl.y + t * t * end.y
                val wobbleScale = if (s == samplesPerLeg) 0f else sin(t * PI).toFloat()
                points.add(
                    Offset(
                        bx + nextClampedGaussian(rng, jitterSigmaPx * 0.5f * wobbleScale, clampPx),
                        by + nextClampedGaussian(rng, jitterSigmaPx * 0.5f * wobbleScale, clampPx)
                    )
                )
            }
            return points
        }

        // Smooth piecewise quadratic Bezier through segment midpoints with human thumb jitter
        val jitteredWaypoints = waypoints.mapIndexed { idx, pt ->
            if (idx == 0) {
                start
            } else if (idx == waypoints.lastIndex) {
                Offset(
                    pt.x + nextClampedGaussian(rng, endSigmaPx, endClampPx),
                    pt.y + nextClampedGaussian(rng, endSigmaPx, endClampPx)
                )
            } else {
                Offset(
                    pt.x + nextClampedGaussian(rng, jitterSigmaPx, clampPx),
                    pt.y + nextClampedGaussian(rng, jitterSigmaPx, clampPx)
                )
            }
        }

        var prevAnchor = jitteredWaypoints[0]
        for (i in 1 until jitteredWaypoints.size) {
            val ctrl = jitteredWaypoints[i]
            val nextAnchor = if (i < jitteredWaypoints.lastIndex) {
                Offset(
                    (ctrl.x + jitteredWaypoints[i + 1].x) * 0.5f,
                    (ctrl.y + jitteredWaypoints[i + 1].y) * 0.5f
                )
            } else {
                ctrl
            }
            val segSamples = if (i == jitteredWaypoints.lastIndex) samplesPerLeg + 2 else samplesPerLeg
            for (s in 1..segSamples) {
                val t = s.toFloat() / segSamples.toFloat()
                val omt = 1f - t
                val bx = omt * omt * prevAnchor.x + 2f * omt * t * ctrl.x + t * t * nextAnchor.x
                val by = omt * omt * prevAnchor.y + 2f * omt * t * ctrl.y + t * t * nextAnchor.y
                val isFinalPt = (i == jitteredWaypoints.lastIndex && s == segSamples)
                val microNoise = if (isFinalPt) 0f else jitterSigmaPx * 0.32f
                points.add(
                    Offset(
                        bx + nextClampedGaussian(rng, microNoise, clampPx),
                        by + nextClampedGaussian(rng, microNoise, clampPx)
                    )
                )
            }
            prevAnchor = nextAnchor
        }
        return points
    }


    internal data class LayoutAuditSummary(
        val profileName: String,
        val surfacesAudited: Int,
        val clipChecksPassed: Int,
        val clipChecksTotal: Int,
        val totalClickable: Int,
        val collapsedClickable: Int,
        val labeledClickable: Int,
        val clipboardFirstRowPass: Boolean,
        val clipboardFirstRowDetail: String,
        val unlabeledSamples: List<String>,
        val surfaceNotes: List<String>
    )

    internal fun runLayoutAndTalkBackAudit(
        profileName: String,
        bodyHeightDp: Dp,
        heightPercent: Int
    ): LayoutAuditSummary {
        val sampleClips = (1..6).map { i ->
            ClipboardClipItem(
                id = "clip_$i",
                text = "Clip $i: Sample clipboard history item number $i for layout audit",
                timestampMs = 1_700_000_000_000L + i * 1000L,
                pinned = i <= 2
            )
        }
        val samplePhrases = (1..6).map { i ->
            QuickPhraseItem(
                id = "qp_$i",
                category = QuickPhraseCategory.entries[i % QuickPhraseCategory.entries.size],
                title = "短语$i",
                content = "这是常用语条目 $i 的演示文本内容",
                pinned = i == 1
            )
        }
        val sampleCandidates = listOf(
            "你好", "世界", "北京", "上海", "深圳", "杭州",
            "测试", "输入法", "双拼", "全拼", "键盘", "流畅"
        ).mapIndexed { idx, txt ->
            RichCandidate("mc_$idx", txt, score = 900.0 - idx * 10, toneMask = 1 shl (idx % 4))
        }

        val callbacks = RecordingKeyboardCallbacks()
        val staticPalette = resolveStaticThemePalette(useDark = false, colorPreset = NeximeColorPreset.DEFAULT_BLUE.id)

        var activeSurface by mutableStateOf("QWERTY")
        var uiState by mutableStateOf(
            baseUiState(schemaId = "quanpin", englishMode = false).copy(
                keyboardHeightPercent = heightPercent,
                clipboardItems = sampleClips,
                quickPhrases = samplePhrases
            )
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalNeximeColors provides staticPalette) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(modifier = Modifier.fillMaxWidth().testTag("audit_surface_root")) {
                        when (activeSurface) {
                            "CLIPBOARD_DIRECT" -> NeximeClipboardPanel(
                                state = uiState,
                                bodyHeight = bodyHeightDp,
                                callbacks = callbacks
                            )
                            else -> NeximeImeRoot(state = uiState, callbacks = callbacks)
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        var clipPassed = 0
        var clipTotal = 0
        var totalClickable = 0
        var collapsedClickable = 0
        var labeledClickable = 0
        val unlabeledSamples = mutableListOf<String>()
        val surfaceNotes = mutableListOf<String>()

        fun auditCurrentSurface(surfaceName: String) {
            composeRule.waitForIdle()
            val containerBounds = composeRule.onNodeWithTag("audit_surface_root")
                .fetchSemanticsNode().boundsInRoot
            val nodes = allRenderedNodes()
            val clickables = nodes.filter { n ->
                n.config.getOrNull(SemanticsActions.OnClick) != null
            }
            var sCollapsed = 0
            var sLabeled = 0
            var sClipped = 0

            for (node in clickables) {
                val b = node.boundsInRoot
                val isCollapsed = b.width <= 0f || b.height <= 0f
                if (isCollapsed) sCollapsed++

                val outOfBounds = !isCollapsed && (
                    b.left < containerBounds.left - 4f ||
                        b.right > containerBounds.right + 4f ||
                        b.top < containerBounds.top - 4f ||
                        b.bottom > containerBounds.bottom + 4f
                    )
                if (outOfBounds) sClipped++

                val cds = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                val hasLabel = cds.any { it.isNotBlank() } || texts.any { it.text.isNotBlank() }
                if (hasLabel) {
                    sLabeled++
                } else if (unlabeledSamples.size < 10) {
                    unlabeledSamples.add("$surfaceName@(${b.left.toInt()},${b.top.toInt()},${b.width.toInt()}x${b.height.toInt()})")
                }
            }

            totalClickable += clickables.size
            collapsedClickable += sCollapsed
            labeledClickable += sLabeled
            clipTotal += clickables.size
            clipPassed += (clickables.size - sClipped)

            surfaceNotes.add(
                "$surfaceName: container=${containerBounds.width.toInt()}x${containerBounds.height.toInt()}px, " +
                    "clickables=${clickables.size}, collapsed=$sCollapsed, clipped=$sClipped, " +
                    "labeled=$sLabeled/${clickables.size}"
            )
        }

        // 1. QWERTY
        activeSurface = "ROOT"
        uiState = baseUiState("quanpin", false).copy(keyboardHeightPercent = heightPercent)
        auditCurrentSurface("QWERTY")

        // 2. T9
        uiState = baseUiState("t9", false).copy(keyboardHeightPercent = heightPercent)
        auditCurrentSurface("T9")

        // 3. Clipboard (6 clips at exact bodyHeightDp)
        activeSurface = "CLIPBOARD_DIRECT"
        uiState = baseUiState("quanpin", false).copy(
            keyboardHeightPercent = heightPercent,
            overlayPanel = NeximeOverlayPanel.CLIPBOARD,
            clipboardItems = sampleClips
        )
        composeRule.waitForIdle()
        auditCurrentSurface("Clipboard(${bodyHeightDp.value.toInt()}dp)")

        val panelBounds = composeRule.onNodeWithTag("audit_surface_root").fetchSemanticsNode().boundsInRoot
        val card1Node = composeRule.onAllNodesWithText("Clip 1:", substring = true)
            .fetchSemanticsNodes().firstOrNull()
        val card2Node = composeRule.onAllNodesWithText("Clip 2:", substring = true)
            .fetchSemanticsNodes().firstOrNull()
        var firstRowPass = false
        val firstRowDetail: String
        if (card1Node != null && card2Node != null) {
            val b1 = card1Node.boundsInRoot
            val b2 = card2Node.boundsInRoot
            val inside1 = b1.top >= panelBounds.top - 1f && b1.bottom <= panelBounds.bottom + 1f && b1.height >= 40f
            val inside2 = b2.top >= panelBounds.top - 1f && b2.bottom <= panelBounds.bottom + 1f && b2.height >= 40f
            firstRowPass = inside1 && inside2
            firstRowDetail = "panel=[${panelBounds.top.toInt()}..${panelBounds.bottom.toInt()}], " +
                "card1=[${b1.top.toInt()}..${b1.bottom.toInt()}, h=${b1.height.toInt()}px], " +
                "card2=[${b2.top.toInt()}..${b2.bottom.toInt()}, h=${b2.height.toInt()}px]"
        } else {
            firstRowDetail = "MISSING first clip row nodes (card1=${card1Node != null}, card2=${card2Node != null})"
        }
        clipTotal += 1
        if (firstRowPass) clipPassed += 1

        // 4. More Candidates
        activeSurface = "ROOT"
        uiState = baseUiState("quanpin", false).copy(
            keyboardHeightPercent = heightPercent,
            rawInput = "nihao",
            composingPreedit = "ni'hao",
            composingSpans = listOf(SyllableSpan("ni", 0, 2), SyllableSpan("hao", 2, 5)),
            candidates = sampleCandidates,
            moreCandidatesExpanded = true
        )
        auditCurrentSurface("MoreCandidates")

        // 5. Quick Phrases
        uiState = baseUiState("quanpin", false).copy(
            keyboardHeightPercent = heightPercent,
            overlayPanel = NeximeOverlayPanel.QUICK_PHRASES,
            quickPhrases = samplePhrases
        )
        auditCurrentSurface("QuickPhrases")

        // 6. Handwriting
        uiState = baseUiState("quanpin", false).copy(
            keyboardHeightPercent = heightPercent,
            overlayPanel = NeximeOverlayPanel.HANDWRITING
        )
        auditCurrentSurface("Handwriting")

        return LayoutAuditSummary(
            profileName = profileName,
            surfacesAudited = 6,
            clipChecksPassed = clipPassed,
            clipChecksTotal = clipTotal,
            totalClickable = totalClickable,
            collapsedClickable = collapsedClickable,
            labeledClickable = labeledClickable,
            clipboardFirstRowPass = firstRowPass,
            clipboardFirstRowDetail = firstRowDetail,
            unlabeledSamples = unlabeledSamples,
            surfaceNotes = surfaceNotes
        )
    }

}

internal object HumanUiBenchmarkStore {
    internal data class TaskScorecard(
        val taskId: Int,
        val title: String,
        val summaryMetrics: String,
        val score: Double,
        val details: List<String>
    )

    internal val scorecards = LinkedHashMap<Int, TaskScorecard>()
    internal var portraitAuditSummary: HumanUiTestHarness.LayoutAuditSummary? = null
    internal var landscapeAuditSummary: HumanUiTestHarness.LayoutAuditSummary? = null
    private var glideVocabInitialized = false

    internal fun fmtPct(v: Double): String = String.format(Locale.US, "%.1f%%", v)

    internal fun recordTaskResult(result: TaskScorecard) {
        scorecards[result.taskId] = result
        println(
            String.format(
                Locale.US,
                "[Nexime Human UI Benchmark] Task %d (%s): %.2f/10 — %s",
                result.taskId, result.title, result.score, result.summaryMetrics
            )
        )
    }

    internal fun maybePublishCombinedTask8() {
        val summaries = listOfNotNull(portraitAuditSummary, landscapeAuditSummary)
        if (summaries.isEmpty()) return

        val totalClipPassed = summaries.sumOf { it.clipChecksPassed }
        val totalClipChecks = summaries.sumOf { it.clipChecksTotal }.coerceAtLeast(1)
        val totalClickable = summaries.sumOf { it.totalClickable }.coerceAtLeast(1)
        val totalCollapsed = summaries.sumOf { it.collapsedClickable }
        val totalLabeled = summaries.sumOf { it.labeledClickable }
        val allClipboardFirstRowsOk = summaries.all { it.clipboardFirstRowPass }

        val zeroClipPct = (totalClipPassed * 100.0) / totalClipChecks
        val targetHealthPct = ((totalClickable - totalCollapsed) * 100.0) / totalClickable
        val a11yPct = (totalLabeled * 100.0) / totalClickable
        val score = (
            (zeroClipPct / 100.0) * 4.0 +
                (targetHealthPct / 100.0) * 3.0 +
                (a11yPct / 100.0) * 3.0 -
                (if (allClipboardFirstRowsOk) 0.0 else 1.5)
            ).coerceIn(0.0, 10.0)

        val details = mutableListOf<String>()
        details.add(
            "Zero-Clip Rate: $totalClipPassed/$totalClipChecks (${fmtPct(zeroClipPct)}) | " +
                "Touch Target Health (non-collapsed): ${totalClickable - totalCollapsed}/$totalClickable (${fmtPct(targetHealthPct)}) | " +
                "TalkBack Coverage: $totalLabeled/$totalClickable (${fmtPct(a11yPct)})"
        )
        for (s in summaries) {
            details.add("**${s.profileName}** — Clipboard 1st row unclipped=${s.clipboardFirstRowPass} (${s.clipboardFirstRowDetail})")
            s.surfaceNotes.forEach { details.add("  - $it") }
            if (s.unlabeledSamples.isNotEmpty()) {
                details.add("  - Unlabeled clickable samples: ${s.unlabeledSamples.joinToString(", ")}")
            }
        }

        recordTaskResult(
            TaskScorecard(
                taskId = 8,
                title = "Portrait (248dp) vs Compact Landscape (156dp) Layout, Bounds & TalkBack Audit",
                summaryMetrics = String.format(
                    Locale.US,
                    "ZeroClip=%.1f%%, TargetHealth=%.1f%%, TalkBack=%.1f%%, ClipRow1=%s",
                    zeroClipPct, targetHealthPct, a11yPct,
                    if (allClipboardFirstRowsOk) "OK" else "CLIPPED"
                ),
                score = score,
                details = details
            )
        )
    }

    /**
     * Loads production English vocabulary from `rime_base_words.sqlite.gz` (`en_words`) into
     * `GlideTypingEngine` (matching `WubiAndEnglishEngine`), with a realistic ~180-word
     * confusable-rich fallback if SQLite extraction is unavailable.
     */
    internal fun ensureGlideEnglishVocabularyLoaded() {
        if (glideVocabInitialized) return
        glideVocabInitialized = true

        val loadedFromSqlite = runCatching {
            val gzCandidates = listOf(
                File("src/main/assets/dict/rime_base_words.sqlite.gz"),
                File("app/src/main/assets/dict/rime_base_words.sqlite.gz"),
                File("android/app/src/main/assets/dict/rime_base_words.sqlite.gz")
            )
            val gzFile = gzCandidates.firstOrNull { it.exists() && it.isFile } ?: return@runCatching false
            val tmpDb = File.createTempFile("nexime_glide_en_", ".sqlite")
            try {
                GZIPInputStream(FileInputStream(gzFile)).use { input ->
                    tmpDb.outputStream().use { output -> input.copyTo(output) }
                }
                val words = ArrayList<Pair<String, Long>>(15_000)
                SQLiteDatabase.openDatabase(tmpDb.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery(
                        "SELECT word, weight FROM en_words WHERE rank = 0 ORDER BY weight DESC LIMIT 15000",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            if (w.length >= 2) {
                                words.add(w to c.getLong(1).coerceAtLeast(1L))
                            }
                        }
                    }
                }
                if (words.size >= 500) {
                    GlideTypingEngine.loadEnglishVocabulary(words, maxWords = 15_000)
                    true
                } else {
                    false
                }
            } finally {
                tmpDb.delete()
            }
        }.getOrDefault(false)

        if (!loadedFromSqlite) {
            // Realistic fallback lexicon including vertical-start targets & geometric confusables
            val fallback = listOf(
                "free" to 520_000L, "feet" to 260_000L, "feed" to 210_000L, "feel" to 480_000L,
                "tree" to 310_000L, "fret" to 45_000L, "fresh" to 220_000L, "frame" to 190_000L,
                "sweet" to 380_000L, "sweat" to 150_000L, "sheet" to 190_000L, "street" to 350_000L,
                "swift" to 180_000L, "swing" to 160_000L, "swim" to 170_000L, "suit" to 210_000L,
                "hurt" to 340_000L, "hunt" to 190_000L, "hint" to 180_000L, "heart" to 420_000L,
                "hour" to 390_000L, "huge" to 290_000L, "hold" to 360_000L, "help" to 570_000L,
                "loop" to 290_000L, "look" to 525_000L, "loot" to 85_000L, "long" to 510_000L,
                "load" to 280_000L, "lock" to 260_000L, "lost" to 340_000L, "pool" to 250_000L,
                "kite" to 240_000L, "kind" to 410_000L, "king" to 330_000L, "kiss" to 220_000L,
                "kids" to 350_000L, "kill" to 270_000L, "keep" to 430_000L, "key" to 400_000L,
                "old" to 540_000L, "oil" to 310_000L, "one" to 720_000L, "out" to 680_000L,
                "own" to 490_000L, "odd" to 160_000L, "off" to 580_000L, "only" to 520_000L,
                "edge" to 295_000L, "else" to 420_000L, "edit" to 275_000L, "ever" to 460_000L,
                "each" to 510_000L, "easy" to 430_000L, "east" to 310_000L, "echo" to 140_000L,
                "hello" to 580_000L, "world" to 540_000L, "people" to 590_000L,
                "should" to 520_000L, "thanks" to 565_000L, "would" to 710_000L,
                "could" to 560_000L, "thing" to 480_000L, "think" to 500_000L,
                "thank" to 560_000L, "words" to 390_000L, "works" to 370_000L
            )
            GlideTypingEngine.loadEnglishVocabulary(fallback, maxWords = 4_000)
        }
    }

    fun writeBenchmarkReport() {
        val ordered = (1..8).mapNotNull { scorecards[it] }
        if (ordered.isEmpty()) return

        val avgScore = ordered.map { it.score }.average()
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        val md = StringBuilder(4096).apply {
            appendLine("# Nexime Human UI Operation & Touch Ergonomics Benchmark Report")
            appendLine()
            appendLine("- **Generated**: `$timestamp`")
            appendLine("- **Environment**: Robolectric SDK 34 (`Compose UI Test`), Portrait `w360dp-h780dp-xhdpi` & Compact Landscape `w780dp-h360dp-land-xhdpi`")
            appendLine("- **Composite Usability Score**: **${String.format(Locale.US, "%.2f / 10.00", avgScore)}** (${ordered.size}/8 tasks completed)")
            appendLine()
            appendLine("## Scorecard Summary")
            appendLine()
            appendLine("| # | Human UI Task | Key Metrics | Score (0–10) | Status |")
            appendLine("|---:|---|---|---:|---|")
            for (t in ordered) {
                val status = when {
                    t.score >= 9.0 -> "EXCELLENT"
                    t.score >= 7.5 -> "PASS"
                    else -> "NEEDS_ATTENTION"
                }
                appendLine(
                    String.format(
                        Locale.US,
                        "| %d | %s | %s | **%.2f** | %s |",
                        t.taskId, t.title, t.summaryMetrics, t.score, status
                    )
                )
            }
            appendLine()
            appendLine("## Detailed Per-Task Findings")
            appendLine()
            for (t in ordered) {
                appendLine("### Task ${t.taskId}: ${t.title} — ${String.format(Locale.US, "%.2f / 10", t.score)}")
                appendLine()
                for (line in t.details) {
                    appendLine("- $line")
                }
                appendLine()
            }
        }.toString()

        val reportFile = File("build/reports/nexime_human_ui_benchmark.md")
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(md, Charsets.UTF_8)

        println("\n================================================================================")
        println("Report written to: ${reportFile.absolutePath}")
        println("================================================================================")
        println(md)
    }
}
