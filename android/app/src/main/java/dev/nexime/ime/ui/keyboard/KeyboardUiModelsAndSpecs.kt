package dev.nexime.ime

import android.content.Context
import android.graphics.Rect as AndroidRect
import android.view.View
import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import java.util.Locale
import kotlin.math.roundToInt

enum class NeximeLayer { PRIME, T9, SYMBOL_1, SYMBOL_2, DIGIT }
enum class NeximeShiftState { OFF, ONCE, CAPS_LOCK }
enum class NeximeEditorAction { ENTER, SEARCH, SEND, GO, NEXT, PREVIOUS, DONE }
enum class NeximeInputMode { NORMAL, EMAIL, URI, PASSWORD }

internal fun isT9CapableInputMode(mode: NeximeInputMode): Boolean =
    mode == NeximeInputMode.NORMAL ||
        mode == NeximeInputMode.URI ||
        mode == NeximeInputMode.EMAIL
enum class NeximeOverlayPanel {
    NONE,
    TOOLBOX,
    RESIZE,
    CLIPBOARD,
    TEXT_EDIT,
    FULL_SYMBOLS,
    LANGUAGES,
    KEYBOARD_LAYOUT,
    EMOJI_KAOMOJI,
    VOICE,
    HANDWRITING,
    QUICK_PHRASES,
    THEME_PICKER,
    FANCY_TEXT,
    LATEX
}

enum class NeximeInputLanguage(val id: String, val shortLabel: String) {
    CHINESE("zh", "中"),
    ENGLISH("en", "En"),
    JAPANESE("ja", "日"),
    CHINESE_HANDWRITING("zh_hw", "手写"),
    JAPANESE_HANDWRITING("ja_hw", "手書");

    val isHandwriting: Boolean get() = handwritingScript() != null

    fun handwritingScript(): HandwritingScript? = when (this) {
        CHINESE_HANDWRITING -> HandwritingScript.CHINESE
        JAPANESE_HANDWRITING -> HandwritingScript.JAPANESE
        else -> null
    }

    fun next(): NeximeInputLanguage = when (this) {
        CHINESE -> ENGLISH
        ENGLISH -> CHINESE
        JAPANESE, CHINESE_HANDWRITING, JAPANESE_HANDWRITING -> CHINESE
    }
}

internal const val LANGUAGE_ROTATION_BURST_MS = 1_400L

internal val DEFAULT_RECENT_INPUT_LANGUAGES = listOf(
    NeximeInputLanguage.CHINESE,
    NeximeInputLanguage.ENGLISH,
    NeximeInputLanguage.JAPANESE
)

internal fun enabledInputLanguages(hideJapanese: Boolean): List<NeximeInputLanguage> =
    if (hideJapanese) {
        listOf(NeximeInputLanguage.CHINESE, NeximeInputLanguage.ENGLISH)
    } else {
        DEFAULT_RECENT_INPUT_LANGUAGES
    }

internal fun handwritingInputLanguages(hideJapanese: Boolean): List<NeximeInputLanguage> =
    if (hideJapanese) listOf(NeximeInputLanguage.CHINESE_HANDWRITING)
    else listOf(NeximeInputLanguage.CHINESE_HANDWRITING, NeximeInputLanguage.JAPANESE_HANDWRITING)

internal fun showsHandwritingCanvas(
    inputMode: NeximeInputMode,
    panel: NeximeOverlayPanel,
    language: NeximeInputLanguage
): Boolean = inputMode == NeximeInputMode.NORMAL &&
    (panel == NeximeOverlayPanel.HANDWRITING || (panel == NeximeOverlayPanel.NONE && language.isHandwriting))

internal val HANDWRITING_AUTO_COMMIT_RANGE = 500..2000
internal const val HANDWRITING_AUTO_COMMIT_DEFAULT_MS = 1000

@get:StringRes
internal val NeximeInputLanguage.menuLabelRes: Int get() = when (this) {
    NeximeInputLanguage.CHINESE -> R.string.keyboard_chinese
    NeximeInputLanguage.ENGLISH -> R.string.keyboard_english
    NeximeInputLanguage.JAPANESE -> R.string.keyboard_japanese
    NeximeInputLanguage.CHINESE_HANDWRITING -> R.string.keyboard_chinese_handwriting
    NeximeInputLanguage.JAPANESE_HANDWRITING -> R.string.keyboard_japanese_handwriting
}

internal fun parseInputLanguageId(id: String?): NeximeInputLanguage? =
    NeximeInputLanguage.entries.firstOrNull { it.id == id }

internal fun normalizeRecentInputLanguages(
    raw: List<NeximeInputLanguage>,
    hideJapanese: Boolean
): List<NeximeInputLanguage> {
    val enabled = enabledInputLanguages(hideJapanese)
    val ordered = LinkedHashSet<NeximeInputLanguage>()
    for (language in raw) {
        if (language in enabled) ordered += language
    }
    for (language in enabled) ordered += language
    return ordered.toList()
}

internal fun encodeRecentInputLanguages(recent: List<NeximeInputLanguage>): String =
    recent.joinToString(",") { it.id }

internal fun decodeRecentInputLanguages(raw: String?, hideJapanese: Boolean): List<NeximeInputLanguage> {
    val parsed = raw.orEmpty().split(',').mapNotNull { parseInputLanguageId(it.trim()) }
    return normalizeRecentInputLanguages(parsed, hideJapanese)
}

internal fun promoteRecentInputLanguage(
    recent: List<NeximeInputLanguage>,
    selected: NeximeInputLanguage,
    hideJapanese: Boolean
): List<NeximeInputLanguage> =
    normalizeRecentInputLanguages(listOf(selected) + recent, hideJapanese)

internal fun coerceVisibleInputLanguage(
    language: NeximeInputLanguage,
    recent: List<NeximeInputLanguage>,
    hideJapanese: Boolean
): NeximeInputLanguage {
    if (language == NeximeInputLanguage.JAPANESE_HANDWRITING && hideJapanese) {
        return NeximeInputLanguage.CHINESE_HANDWRITING
    }
    if (language.isHandwriting) return language
    val enabled = normalizeRecentInputLanguages(recent, hideJapanese)
    return if (language in enabled) language else enabled.first()
}

internal data class LanguageToggleStep(
    val next: NeximeInputLanguage,
    val recent: List<NeximeInputLanguage>,
    val burstOrder: List<NeximeInputLanguage>,
    val lastToggleElapsedMs: Long
)

/**
 * One tap leaves the current language for the most recently used other language.
 * Further taps inside [burstWindowMs] keep walking that same order, so a third
 * language stays reachable. After the window, the next tap again jumps to the
 * language used just before the one on screen.
 */
internal fun toggleInputLanguage(
    current: NeximeInputLanguage,
    recent: List<NeximeInputLanguage>,
    hideJapanese: Boolean,
    burstOrder: List<NeximeInputLanguage>?,
    lastToggleElapsedMs: Long,
    nowMs: Long,
    burstWindowMs: Long = LANGUAGE_ROTATION_BURST_MS
): LanguageToggleStep {
    val normalized = normalizeRecentInputLanguages(recent, hideJapanese)
    if (current.isHandwriting) {
        return LanguageToggleStep(normalized.first(), normalized, normalized, nowMs)
    }
    if (normalized.size <= 1) {
        val only = normalized.first()
        return LanguageToggleStep(only, normalized, normalized, nowMs)
    }
    val burstStillValid = burstOrder != null &&
        burstOrder.size == normalized.size &&
        burstOrder.containsAll(normalized) &&
        nowMs - lastToggleElapsedMs in 0..burstWindowMs
    val order = if (burstStillValid) {
        burstOrder
    } else {
        val start = if (current in normalized) current else normalized.first()
        listOf(start) + normalized.filter { it != start }
    }
    val index = order.indexOf(current).let { if (it < 0) 0 else it }
    val next = order[(index + 1) % order.size]
    return LanguageToggleStep(
        next = next,
        recent = promoteRecentInputLanguage(normalized, next, hideJapanese),
        burstOrder = order,
        lastToggleElapsedMs = nowMs
    )
}

internal fun globeLanguageCaption(
    current: NeximeInputLanguage,
    recent: List<NeximeInputLanguage>,
    hideJapanese: Boolean
): Pair<String, String> {
    val normalized = normalizeRecentInputLanguages(recent, hideJapanese)
    val start = if (current in normalized) current else normalized.first()
    val upcoming = (listOf(start) + normalized.filter { it != start }).drop(1)
    return start.shortLabel to upcoming.joinToString("·") { it.shortLabel }
}

internal fun resolveEditorInputLanguage(inputMode: NeximeInputMode, preferred: NeximeInputLanguage): NeximeInputLanguage =
    when (inputMode) {
        NeximeInputMode.PASSWORD, NeximeInputMode.EMAIL, NeximeInputMode.URI -> NeximeInputLanguage.ENGLISH
        NeximeInputMode.NORMAL -> preferred
    }

internal fun usesChineseT9(language: NeximeInputLanguage, mode: NeximeInputMode, layer: NeximeLayer, schema: SchemaType): Boolean =
    language == NeximeInputLanguage.CHINESE && isT9CapableInputMode(mode) &&
        (layer == NeximeLayer.T9 || (layer == NeximeLayer.PRIME && schema == SchemaType.T9))

internal val DEFAULT_T9_IDLE_PUNCTUATIONS = listOf("，", "。", "？", "！", "、", "：", "…", "～", "（", "“")

@Immutable
data class NeximeUiState(
    val schema: SchemaDefinition,
    val layer: NeximeLayer = NeximeLayer.PRIME,
    val overlayPanel: NeximeOverlayPanel = NeximeOverlayPanel.NONE,
    val englishMode: Boolean = false,
    val inputLanguage: NeximeInputLanguage = if (englishMode) NeximeInputLanguage.ENGLISH else NeximeInputLanguage.CHINESE,
    val shiftState: NeximeShiftState = NeximeShiftState.OFF,
    val editorAction: NeximeEditorAction = NeximeEditorAction.ENTER,
    val inputMode: NeximeInputMode = NeximeInputMode.NORMAL,
    val themeMode: String = "system",
    val bottomPaddingDp: Int = 8, // 0..96
    val respectNavBarInset: Boolean = true,
    val keyboardHeightPercent: Int = 100, // 75..130
    val keyboardWidthPercent: Int = 100, // 72..100
    val keyboardOffsetXDp: Int = 0, // -80..80 horizontal reposition
    val oneHandedMode: String = "off",
    val selectionLockActive: Boolean = false,
    val toolbarOrder: List<String> = DEFAULT_NEXIME_TOOLBAR_ORDER,
    val hiddenToolbarTools: Set<String> = emptySet(),
    val showNumberRow: Boolean = false,
    val showShuangpinHints: Boolean = false,
    val inlineComposing: Boolean = false,
    val moreCandidatesExpanded: Boolean = false,
    val singleCharFilter: Boolean = false,
    val rawInput: String = "",
    val composingPreedit: String = "",
    val candidates: List<RichCandidate> = emptyList(),
    val highlightedIndex: Int = 0,
    val neuralLatencyMs: Int? = null,
    val clipboardItems: List<ClipboardClipItem> = emptyList(),
    val clipboardSuggestion: ClipboardClipItem? = null,
    val hasMediaPermission: Boolean = false,
    val voiceState: VoiceUiState = VoiceUiState(),
    val colorPreset: String = NeximeColorPreset.DYNAMIC.id,
    val showKeyBorders: Boolean = true,
    val isIncognito: Boolean = false,
    val digitSubMode: NeximeDigitSubMode = NeximeDigitSubMode.NUMBER_PLAIN,
    val floatingMode: Boolean = false,
    val floatingOffsetXDp: Int = 0,
    val floatingOffsetYDp: Int = 0,
    val keyPreviewPopupEnabled: Boolean = true,
    val longPressDelayMs: Int = 280,
    val glideTypingEnabled: Boolean = true,
    val t9SidebarSyllables: List<T9PinyinEngine.T9SyllableOption> = emptyList(),
    val t9LockedSyllables: List<String> = emptyList(),
    val smartClipEntities: List<SmartClipEntity> = emptyList(),
    val undoChipLabel: String? = null,
    val undoChipPreview: String? = null,
    val forgetConfirmWord: String? = null,
    val recentEmojis: List<String> = emptyList(),
    val clipboardMultiSelectMode: Boolean = false,
    val selectedClipIds: Set<String> = emptySet(),
    // Extended gesture & utility state fields with safe defaults
    val flickUpEnabled: Boolean = true,
    val flickDownUppercaseEnabled: Boolean = false,
    val composingSpans: List<SyllableSpan> = emptyList(),
    val t9IdlePunctuations: List<String> = DEFAULT_T9_IDLE_PUNCTUATIONS,
    val singleCharToneFilter: Int = 0, // 0 = 全部, 1..4 = 一声..四声
    val candidateLengthFilter: Int = 0, // 0 = 全部, 1 = 单字, 2 = 两字, 3 = 多字
    val fancyTextStyle: FancyTextStyle = FancyTextStyle.OFF,
    val quickPhrases: List<QuickPhraseItem> = emptyList(),
    val inlineTranslateActive: Boolean = false,
    val inlineTranslateDirection: TranslateDirection = TranslateDirection.AUTO_ZH_EN,
    val inlineTranslateSourceText: String = "",
    val inlineTranslateResultText: String = "",
    val inlineTranslateLoading: Boolean = false,
    val inlineTranslateOfflineFallback: Boolean = false,
    val inlineTranslateErrorMessage: String? = null,
    val handwritingClearEpoch: Int = 0,
    val handwritingFullScreen: Boolean = false,
    val recentKaomoji: List<String> = emptyList(),
    // Wave 2: English Letter Mode, Two-Row Async Candidate Strip (enabled by default) & LaTeX Keyboard
    val englishLetterMode: Boolean = false,
    val twoRowCandidateMode: Boolean = true,
    val showingNextWordPredictions: Boolean = false,
    val asyncCandidates: List<RichCandidate> = emptyList(),
    val asyncCloudLoading: Boolean = false,
    val asyncLlmLoading: Boolean = false,
    val recentLatexIds: List<String> = emptyList(),
    val latexReturnChipVisible: Boolean = false,
    val hasPartialMediaPermissionOnly: Boolean = false,
    val activeLatexCategory: LatexCategory = LatexCategory.COMMON,
    val activeLatexMathQwerty: Boolean = false,
    val focusedSyllableRawEnd: Int = 0,
    val traditionalChinese: Boolean = false,
    val hideJapaneseInput: Boolean = false,
    val recentInputLanguages: List<NeximeInputLanguage> = DEFAULT_RECENT_INPUT_LANGUAGES
)

@Immutable
data class NeximeKeyGridSlice(
    val schema: SchemaDefinition,
    val englishMode: Boolean,
    val inputLanguage: NeximeInputLanguage = if (englishMode) NeximeInputLanguage.ENGLISH else NeximeInputLanguage.CHINESE,
    val englishLetterMode: Boolean = false,
    val shiftState: NeximeShiftState,
    val activeLayer: NeximeLayer,
    val inputMode: NeximeInputMode,
    val digitSubMode: NeximeDigitSubMode,
    val showNumberRow: Boolean,
    val showShuangpinHints: Boolean,
    val showKeyBorders: Boolean,
    val isIncognito: Boolean,
    val rawInputEmpty: Boolean,
    val keyPreviewPopupEnabled: Boolean,
    val longPressDelayMs: Int,
    val glideTypingEnabled: Boolean,
    val editorAction: NeximeEditorAction,
    val oneHandedMode: String,
    val t9SidebarSyllables: List<T9PinyinEngine.T9SyllableOption>,
    val t9LockedSyllables: List<String>,
    val floatingMode: Boolean,
    val isLandscape: Boolean,
    val flickUpEnabled: Boolean = true,
    val flickDownUppercaseEnabled: Boolean = false,
    val t9IdlePunctuations: List<String> = DEFAULT_T9_IDLE_PUNCTUATIONS,
    val hideJapaneseInput: Boolean = false,
    val recentInputLanguages: List<NeximeInputLanguage> = DEFAULT_RECENT_INPUT_LANGUAGES
)

internal fun NeximeUiState.toKeyGridSlice(isLandscape: Boolean): NeximeKeyGridSlice = NeximeKeyGridSlice(
    schema = schema,
    englishMode = englishMode,
    inputLanguage = inputLanguage,
    englishLetterMode = englishLetterMode,
    shiftState = shiftState,
    activeLayer = layer,
    inputMode = inputMode,
    digitSubMode = digitSubMode,
    showNumberRow = showNumberRow,
    showShuangpinHints = showShuangpinHints,
    showKeyBorders = showKeyBorders,
    isIncognito = isIncognito,
    rawInputEmpty = rawInput.isEmpty(),
    keyPreviewPopupEnabled = keyPreviewPopupEnabled,
    longPressDelayMs = longPressDelayMs,
    glideTypingEnabled = glideTypingEnabled,
    editorAction = editorAction,
    oneHandedMode = oneHandedMode,
    t9SidebarSyllables = t9SidebarSyllables,
    t9LockedSyllables = t9LockedSyllables,
    floatingMode = floatingMode,
    isLandscape = isLandscape,
    flickUpEnabled = flickUpEnabled,
    flickDownUppercaseEnabled = flickDownUppercaseEnabled,
    t9IdlePunctuations = t9IdlePunctuations,
    hideJapaneseInput = hideJapaneseInput,
    recentInputLanguages = recentInputLanguages
)

@Stable
interface NeximeKeyboardCallbacks {
    fun onKeyPressHaptic()
    fun onPrimaryChar(ch: Char)
    fun onSecondarySymbol(text: String)
    fun onCommitSymbolText(text: String)
    fun onBackspaceTap()
    fun onClearComposing()
    fun onSpaceTap()
    fun onSpaceCursorMove(deltaSteps: Int)
    fun onSpaceVoiceHoldStart(): Boolean = false
    fun onSpaceVoiceHoldStop(cancelled: Boolean) {}
    fun onEnterTap()
    fun onShiftTap()
    fun onToggleLanguage()
    fun onSelectInputLanguage(language: NeximeInputLanguage) {}
    fun onSetHideJapaneseInput(hide: Boolean) {}
    fun canSwitchInputMethod(): Boolean = false
    fun onShowInputMethodPicker()
    fun onSwitchLayer(layer: NeximeLayer)
    fun onNumberModeTap() = onSwitchLayer(NeximeLayer.SYMBOL_1)
    fun onCandidateTap(index: Int, candidate: RichCandidate)
    fun onCandidateLongPress(index: Int, candidate: RichCandidate)
    fun onToggleMoreCandidates()
    fun onToggleSingleCharFilter()
    fun onOpenSettings()
    fun onToggleNumberRow()
    fun onToggleShuangpinHints()
    fun onCycleThemeMode()
    fun onTriggerAuxOrSlash()
    fun onHideKeyboard()
    fun onSetOverlayPanel(panel: NeximeOverlayPanel)
    fun onUpdateBottomPaddingDp(dp: Int)
    fun onToggleRespectNavBarInset()
    fun onUpdateKeyboardHeightPercent(percent: Int)
    fun onUpdateKeyboardWidthPercent(percent: Int)
    fun onUpdateKeyboardOffsetXDp(offsetDp: Int)
    fun onResetKeyboardDimensions()
    fun onSetOneHandedMode(mode: String)
    fun onSelectSchemaId(schemaId: String)
    fun onCommitClipboardClip(clip: ClipboardClipItem)
    fun onAddPinnedClip(text: String)
    fun onDismissClipboardSuggestion(clipId: String)
    fun onTogglePinClipboardClip(clipId: String)
    fun onDeleteClipboardClip(clipId: String)
    fun onClearUnpinnedClips()
    fun onRequestMediaPermission()
    fun onUpdateToolbarOrder(order: List<String>)
    fun onToggleSelectionLock()
    fun onCursorDpad(keyCode: Int)
    fun onTextContextAction(action: String)
    fun onVoiceMicTap()
    fun onVoiceToggleListening()
    fun onVoiceToggleLanguage()
    fun onVoiceSelectAlternative(text: String)
    fun onVoiceClose()
    fun onVoiceOpenSystemSettings()
    fun onVoiceOpenAppPermissionSettings()
    fun onVoiceSwitchSystemVoiceIme()
    fun onVoiceLaunchSystemRecognizer() {}

    // Wave 1B-2A extended callbacks with safe defaults
    fun onKeyHaptic(kind: KeyHapticKind) {
        onKeyPressHaptic()
    }
    fun onGlideFinished(points: List<GlideTypingEngine.GlidePoint>) {}
    fun onSpaceCursorMoveResult(deltaSteps: Int): Boolean {
        onSpaceCursorMove(deltaSteps)
        return true
    }
    fun onBackspaceSwipeUpdate(steps: Int) {}
    fun onBackspaceSwipeCommit() {}
    fun onBackspaceDeleteWord() {}
    fun onT9DigitTap(digit: Char) {}
    fun onT9SyllableSelect(option: T9PinyinEngine.T9SyllableOption) {}
    fun onUndoChipTap() {}
    fun onUndoChipDismiss() {}
    fun onSmartClipEntityTap(entity: SmartClipEntity) {}
    fun onForgetWordConfirm(word: String) {}
    fun onForgetWordCancel() {}
    fun onTextEditUndo() {}
    fun onTextEditRedo() {}
    fun onEmojiSearchCommit(query: String) {}
    fun onToggleFloatingMode() {}
    fun onFloatingDrag(dxDp: Int, dyDp: Int) {}
    fun onToggleClipboardMultiSelect() {}
    fun onToggleClipboardSelection(clipId: String) {}
    fun onBatchDeleteClipboard() {}
    fun onBatchPinClipboard(pin: Boolean) {}
    fun onVoiceUndoLastUtterance() {}
    fun onVoiceToggleContinuous() {}
    fun onFloatingBoundsChanged(bounds: AndroidRect?) {}

    // Extended gesture & utility callbacks with safe defaults
    fun onSelectColorPreset(presetId: String) {}
    fun onToggleShowKeyBorders() {}
    fun onSetThemeMode(mode: String) {}
    fun onCandidateSubCharCommit(ch: String) {}
    fun onInsertSyllableSplitAt(rawIndex: Int) {}
    fun onTruncateToSyllable(rawEndIndex: Int) {}
    fun onSetSingleCharToneFilter(tone: Int) {}
    fun onSetCandidateLengthFilter(lenFilter: Int) {}
    fun onSelectFancyTextStyle(style: FancyTextStyle) {}
    fun onCommitQuickPhrase(item: QuickPhraseItem) {}
    fun onAddQuickPhrase(category: QuickPhraseCategory, title: String, content: String) {}
    fun onDeleteQuickPhrase(id: String) {}
    fun onTogglePinQuickPhrase(id: String) {}
    fun onToggleInlineTranslate() {}
    fun onCycleTranslateDirection() {}
    fun onCommitInlineTranslation() {}
    fun onClearInlineTranslation() {}
    fun onHandwritingStrokeStarted() {}
    fun onHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) {}
    fun onToggleHandwritingFullScreen() {}
    fun onFullScreenHandwritingControlsPosition(top: Int?) {}
    fun onExitHandwriting() {}
    fun onDismissLatexReturnChip() {}
    fun onCommitKaomoji(kaomoji: String) {}
    fun onCommitBigBangText(text: String) {}
    fun onSetKeyboardThemeModeAndPreset(mode: String, preset: String) {}

    // Wave 2: English Letter Mode, Two-Row Async Candidate Strip & LaTeX Keyboard
    fun onToggleEnglishInputMode() {}
    fun onToggleTwoRowCandidateMode() {}
    fun onToggleChineseScript() {}
    fun onAsyncCandidateClick(index: Int, candidate: RichCandidate) {}
    fun onCommitLatexSnippet(beforeCursor: String, afterCursor: String, snippetId: String = "") {}
    fun onCommitLatexLiteral(text: String) {
        onCommitSymbolText(text)
    }
    fun onLatexSmartTabJump() {
        onSpaceCursorMove(1)
    }
    fun onLatexCategoryChanged(category: LatexCategory) {}
    fun onLatexMathQwertyChanged(showQwerty: Boolean) {}
    fun onAsyncCandidateLongPress(index: Int, candidate: RichCandidate) {
        onCandidateLongPress(index, candidate)
    }
    fun onOpenSettingsSection(section: String) {
        onOpenSettings()
    }
    fun onVoiceRetryLastUpload() {}
    fun onRetryInlineTranslation() {}
}

internal enum class KeyVisualStyle {
    LETTER,
    MODIFIER,
    MODIFIER_ACTIVE,
    PILL,
    ACTION
}

internal data class SymbolKeySpec(
    val label: String,
    val secondary: String? = null
)

internal val PRIME_ROW_DIGITS = listOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '0')
internal val NUM_ROW_SEC_ZH = listOf("！", "@", "#", "¥", "%", "…", "&", "*", "（", "）")
internal val NUM_ROW_SEC_EN = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")

internal val PRIME_ROW_1 = listOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p')
internal val PRIME_ROW_1_SEC = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

internal val PRIME_ROW_2 = listOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l')
internal val PRIME_ROW_2_SEC_ZH = listOf("@", "#", "$", "_", "&", "-", "+", "（", "）")
internal val PRIME_ROW_2_SEC_EN = listOf("@", "#", "$", "_", "&", "-", "+", "(", ")")

internal val PRIME_ROW_3 = listOf('z', 'x', 'c', 'v', 'b', 'n', 'm')
internal val PRIME_ROW_3_SEC_ZH = listOf("、", "\"", ".", "：", "；", "！", "？")
internal val PRIME_ROW_3_SEC_EN = listOf("*", "\"", "'", ":", ";", "!", "?")

internal val PERIOD_POPUP_ZH = listOf("？", "！", "、", "…", "：")
internal val PERIOD_POPUP_EN = listOf("?", "!", ",", ":", "/")
internal val DOMAIN_POPUP_ITEMS = listOf(".com", ".cn", ".org", ".net", ".edu", ".io")

internal data class T9PadKeySpec(
    val digit: Char,
    val letters: String,
    val subHint: String = digit.toString(),
    @StringRes val lettersRes: Int? = null
)

internal val T9_GRID_ROWS: List<List<T9PadKeySpec>> = listOf(
    listOf(
        T9PadKeySpec('1', "", "'", R.string.keyboard_split_syllables),
        T9PadKeySpec('2', "ABC"),
        T9PadKeySpec('3', "DEF")
    ),
    listOf(
        T9PadKeySpec('4', "GHI"),
        T9PadKeySpec('5', "JKL"),
        T9PadKeySpec('6', "MNO")
    ),
    listOf(
        T9PadKeySpec('7', "PQRS"),
        T9PadKeySpec('8', "TUV"),
        T9PadKeySpec('9', "WXYZ")
    )
)

/**
 * Rich NexIME alternate character map covering letters (vowels/accents + row symbols),
 * digits (superscripts & fractions), and common symbols (currencies, dashes, quotes, brackets).
 */
internal val KEY_ALTERNATES_MAP: Map<String, List<String>> = mapOf(
    // Row 1 letters
    "q" to listOf("1"),
    "w" to listOf("2"),
    "e" to listOf("3", "é", "è", "ê", "ë", "ē"),
    "r" to listOf("4"),
    "t" to listOf("5", "þ"),
    "y" to listOf("6", "ý", "ÿ"),
    "u" to listOf("7", "ú", "ù", "û", "ü", "ū"),
    "i" to listOf("8", "í", "ì", "î", "ï", "ī"),
    "o" to listOf("9", "ó", "ò", "ô", "ö", "õ", "ø", "ō"),
    "p" to listOf("0"),
    // Row 2 letters
    "a" to listOf("@", "á", "à", "â", "ä", "ã", "å", "ā"),
    "s" to listOf("#", "ß", "ś", "š", "$"),
    "d" to listOf("$", "ď", "đ"),
    "f" to listOf("_"),
    "g" to listOf("&", "ğ"),
    "h" to listOf("-"),
    "j" to listOf("+"),
    "k" to listOf("(", "（"),
    "l" to listOf(")", "）", "ł"),
    // Row 3 letters
    "z" to listOf("*", "ž", "ź", "ż"),
    "x" to listOf("\"", "“", "”"),
    "c" to listOf("'", "ç", "ć", "č", "©"),
    "v" to listOf(":", "："),
    "b" to listOf(";", "；"),
    "n" to listOf("!", "ñ", "ń"),
    "m" to listOf("?", "？"),
    // Digits (fractions & superscripts)
    "1" to listOf("¹", "½", "⅓", "¼", "⅛"),
    "2" to listOf("²", "⅔", "⅖"),
    "3" to listOf("³", "¾", "⅜"),
    "4" to listOf("⁴", "⅘"),
    "5" to listOf("⁵", "⅝"),
    "6" to listOf("⁶", "⅚"),
    "7" to listOf("⁷", "⅞"),
    "8" to listOf("⁸", "∞"),
    "9" to listOf("⁹"),
    "0" to listOf("⁰", "°", "∅", "ⁿ"),
    // Rich symbol alternates
    "$" to listOf("¥", "€", "£", "¢", "₩"),
    "¥" to listOf("$", "€", "£", "¢", "₩"),
    "-" to listOf("—", "–", "·", "_"),
    "+" to listOf("±", "×", "÷"),
    "=" to listOf("≈", "≠", "≤", "≥", "≡"),
    "%" to listOf("‰", "‱"),
    "*" to listOf("★", "☆", "†", "‡"),
    "\"" to listOf("“", "”", "「", "」", "《", "》"),
    "“" to listOf("\"", "”", "「", "」", "《", "》"),
    "”" to listOf("《", "》", "\"", "“"),
    "'" to listOf("‘", "’", "`", "‚"),
    "‘" to listOf("'", "’", "`", "‚"),
    "!" to listOf("¡", "！", "‼"),
    "！" to listOf("!", "¡", "‼"),
    "?" to listOf("¿", "？", "‽"),
    "？" to listOf("?", "¿", "‽"),
    "(" to listOf("[", "{", "（", "【", "《"),
    "（" to listOf("(", "[", "{", "【", "《"),
    ")" to listOf("]", "}", "）", "】", "》"),
    "）" to listOf(")", "]", "}", "】", "》"),
    "/" to listOf("\\", "／", "÷"),
    "•" to listOf("·", "°", "○", "●"),
    "~" to listOf("～", "≈", "∼")
)

internal fun resolveLetterAlternates(
    baseCh: Char,
    primarySec: String?,
    isShifted: Boolean,
    showNumberRow: Boolean,
    includeUppercaseAlt: Boolean = false
): List<String> {
    val key = baseCh.lowercaseChar().toString()
    val raw = KEY_ALTERNATES_MAP[key].orEmpty()
    val merged = ArrayList<String>(raw.size + 2)
    val isTopRow = baseCh in PRIME_ROW_1

    if (!primarySec.isNullOrEmpty() && !(isTopRow && showNumberRow)) {
        merged.add(primarySec)
    }
    for (item in raw) {
        val transformed = if (isShifted && item.length == 1 && item[0].isLetter() && item != "ß") {
            item.uppercase(Locale.ROOT)
        } else {
            item
        }
        if (transformed !in merged) {
            merged.add(transformed)
        }
    }
    if (isTopRow && showNumberRow && !primarySec.isNullOrEmpty() && primarySec !in merged) {
        merged.add(primarySec)
    }
    if (includeUppercaseAlt && !isShifted && baseCh.isLetter()) {
        val upper = baseCh.uppercaseChar().toString()
        if (upper !in merged) {
            merged.add(upper)
        }
    }
    return merged
}

internal fun resolveSymbolAlternates(label: String, primarySec: String?): List<String> {
    val raw = KEY_ALTERNATES_MAP[label].orEmpty()
    if (raw.isEmpty() && primarySec.isNullOrEmpty()) return emptyList()
    val merged = ArrayList<String>(raw.size + 1)
    if (!primarySec.isNullOrEmpty()) merged.add(primarySec)
    for (item in raw) {
        if (item != label && item !in merged) merged.add(item)
    }
    return merged
}

internal val SYMBOL_1_ROW_1 = listOf(
    SymbolKeySpec("1", "¹"),
    SymbolKeySpec("2", "²"),
    SymbolKeySpec("3", "³"),
    SymbolKeySpec("4", "⁴"),
    SymbolKeySpec("5", "½"),
    SymbolKeySpec("6"),
    SymbolKeySpec("7"),
    SymbolKeySpec("8"),
    SymbolKeySpec("9"),
    SymbolKeySpec("0", "∅")
)

internal val SYMBOL_1_ROW_2 = listOf(
    SymbolKeySpec("@"),
    SymbolKeySpec("#"),
    SymbolKeySpec("$", "¥"),
    SymbolKeySpec("_"),
    SymbolKeySpec("&"),
    SymbolKeySpec("-", "—"),
    SymbolKeySpec("+", "±"),
    SymbolKeySpec("（", "("),
    SymbolKeySpec("）", ")"),
    SymbolKeySpec("/", "／")
)

internal val SYMBOL_1_ROW_3 = listOf(
    SymbolKeySpec("、", "*"),
    SymbolKeySpec("“", "\""),
    SymbolKeySpec("”", "《"),
    SymbolKeySpec("：", ":"),
    SymbolKeySpec("；", ";"),
    SymbolKeySpec("！", "!"),
    SymbolKeySpec("？", "?")
)

internal val SYMBOL_2_ROW_1 = listOf(
    SymbolKeySpec("~", "～"),
    SymbolKeySpec("`"),
    SymbolKeySpec("|"),
    SymbolKeySpec("•", "·"),
    SymbolKeySpec("√"),
    SymbolKeySpec("π"),
    SymbolKeySpec("÷"),
    SymbolKeySpec("×"),
    SymbolKeySpec("*", "★"),
    SymbolKeySpec("§", "¶")
)

internal val SYMBOL_2_ROW_2 = listOf(
    SymbolKeySpec("£"),
    SymbolKeySpec("¢"),
    SymbolKeySpec("€"),
    SymbolKeySpec("¥"),
    SymbolKeySpec("^"),
    SymbolKeySpec("°"),
    SymbolKeySpec("=", "≈"),
    SymbolKeySpec("「", "{"),
    SymbolKeySpec("」", "}"),
    SymbolKeySpec("\\")
)

internal val SYMBOL_2_ROW_3 = listOf(
    SymbolKeySpec("%", "‰"),
    SymbolKeySpec("‘", "'"),
    SymbolKeySpec("’", "‚"),
    SymbolKeySpec("™"),
    SymbolKeySpec("✓"),
    SymbolKeySpec("［", "["),
    SymbolKeySpec("］", "]")
)

internal val SYMBOL_1_EN_ROW_1 = SYMBOL_1_ROW_1

internal val SYMBOL_1_EN_ROW_2 = listOf(
    SymbolKeySpec("@"),
    SymbolKeySpec("#"),
    SymbolKeySpec("$", "¢"),
    SymbolKeySpec("_"),
    SymbolKeySpec("&"),
    SymbolKeySpec("-", "—"),
    SymbolKeySpec("+", "±"),
    SymbolKeySpec("(", "["),
    SymbolKeySpec(")", "]"),
    SymbolKeySpec("/", "\\")
)

internal val SYMBOL_1_EN_ROW_3 = listOf(
    SymbolKeySpec("*"),
    SymbolKeySpec("\"", "“"),
    SymbolKeySpec("'", "’"),
    SymbolKeySpec(":"),
    SymbolKeySpec(";"),
    SymbolKeySpec("!", "¡"),
    SymbolKeySpec("?", "¿")
)

internal val SYMBOL_2_EN_ROW_1 = listOf(
    SymbolKeySpec("~"),
    SymbolKeySpec("`"),
    SymbolKeySpec("|"),
    SymbolKeySpec("•", "·"),
    SymbolKeySpec("√"),
    SymbolKeySpec("π"),
    SymbolKeySpec("÷"),
    SymbolKeySpec("×"),
    SymbolKeySpec("§", "¶"),
    SymbolKeySpec("Δ")
)

internal val SYMBOL_2_EN_ROW_2 = listOf(
    SymbolKeySpec("£"),
    SymbolKeySpec("¢"),
    SymbolKeySpec("€"),
    SymbolKeySpec("¥"),
    SymbolKeySpec("^"),
    SymbolKeySpec("°"),
    SymbolKeySpec("=", "≈"),
    SymbolKeySpec("{"),
    SymbolKeySpec("}"),
    SymbolKeySpec("\\")
)

internal val SYMBOL_2_EN_ROW_3 = listOf(
    SymbolKeySpec("%", "‰"),
    SymbolKeySpec("©"),
    SymbolKeySpec("®"),
    SymbolKeySpec("™"),
    SymbolKeySpec("✓"),
    SymbolKeySpec("["),
    SymbolKeySpec("]")
)

internal val LocalGestureResetEpoch = compositionLocalOf { 0 }

@Stable
internal class VoiceHoldMeter(val level: () -> Float, val status: () -> VoiceStatus)

internal val LocalVoiceHoldMeter = compositionLocalOf { VoiceHoldMeter({ 0f }, { VoiceStatus.IDLE }) }

internal val NonTouchableKeyPreviewPopupProperties = PopupProperties(
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
    dismissOnBackPress = false,
    dismissOnClickOutside = false
)

internal fun canShowKeyPreviewPopup(hostView: View): Boolean {
    return hostView.isAttachedToWindow &&
        hostView.windowVisibility == View.VISIBLE &&
        hostView.windowToken != null
}

internal val DIGIT_OPERATORS = listOf("+", "-", ":", "*", "/", "(", ")")
internal val DIGIT_GRID_ROWS = listOf(
    listOf("1", "2", "3"),
    listOf("4", "5", "6"),
    listOf("7", "8", "9")
)

internal fun editorActionIcon(action: NeximeEditorAction): ImageVector = when (action) {
    NeximeEditorAction.PREVIOUS -> NeximeIcons.ActionPrevious
    NeximeEditorAction.NEXT -> NeximeIcons.ActionNext
    NeximeEditorAction.GO -> NeximeIcons.ArrowForward
    NeximeEditorAction.SEARCH -> NeximeIcons.Search
    NeximeEditorAction.SEND -> NeximeIcons.Send
    NeximeEditorAction.DONE -> NeximeIcons.CheckDone
    NeximeEditorAction.ENTER -> NeximeIcons.EnterReturn
}

internal fun editorActionContentDescription(
    action: NeximeEditorAction,
    context: Context
): String = when (action) {
    NeximeEditorAction.ENTER -> context.getString(R.string.cd_action_enter)
    NeximeEditorAction.SEARCH -> context.getString(R.string.cd_action_search)
    NeximeEditorAction.SEND -> context.getString(R.string.cd_action_send)
    NeximeEditorAction.GO -> context.getString(R.string.cd_action_go)
    NeximeEditorAction.NEXT -> context.getString(R.string.cd_action_next)
    NeximeEditorAction.PREVIOUS -> context.getString(R.string.cd_action_previous)
    NeximeEditorAction.DONE -> context.getString(R.string.cd_action_done)
}

@Composable
internal fun Modifier.neximeImeEnterMotion(): Modifier {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
        )
    }
    val travelPx = with(LocalDensity.current) { 18.dp.toPx() }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = travelPx * (1f - progress.value)
    }
}

@Composable
internal fun Modifier.neximePreviewPopIn(): Modifier {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing)
        )
    }
    return this.graphicsLayer {
        val scale = 0.92f + 0.08f * progress.value
        scaleX = scale
        scaleY = scale
        alpha = 0.72f + 0.28f * progress.value
        transformOrigin = TransformOrigin(0.5f, 1f)
    }
}

@Composable
internal fun Modifier.drawNeximeKeySurface(
    bgColor: Color,
    shadowColor: Color,
    isPill: Boolean,
    hasElevation: Boolean,
    showKeyBorders: Boolean = true,
    pressed: Boolean = false,
    isActionOrActive: Boolean = false
): Modifier {
    val press by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (pressed) 70 else 140,
            easing = FastOutSlowInEasing
        ),
        label = "keyPress"
    )
    val fill by animateColorAsState(
        targetValue = bgColor,
        animationSpec = tween(
            durationMillis = if (pressed) 70 else 140,
            easing = FastOutSlowInEasing
        ),
        label = "keyFill"
    )
    var pressedTint by remember { mutableStateOf(bgColor) }
    if (pressed) pressedTint = bgColor
    return this
        .graphicsLayer {
            val scale = 1f - 0.06f * press
            scaleX = scale
            scaleY = scale
        }
        .drawBehind {
            val borderless = !showKeyBorders && !isActionOrActive
            if (borderless && press <= 0.01f) return@drawBehind
            val color = if (borderless) {
                pressedTint.copy(alpha = pressedTint.alpha * press)
            } else {
                fill
            }
            val r = when {
                isPill -> size.height / 2f
                borderless && press > 0.35f -> 8.dp.toPx()
                else -> 6.dp.toPx()
            }
            val corner = CornerRadius(r, r)
            val shouldDrawShadow = hasElevation && showKeyBorders && shadowColor.alpha > 0f
            if (shouldDrawShadow) {
                val rim = 1.dp.toPx()
                drawRoundRect(
                    color = shadowColor,
                    topLeft = Offset(0f, rim),
                    size = Size(size.width, (size.height - rim).coerceAtLeast(0f)),
                    cornerRadius = corner
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset.Zero,
                    size = Size(size.width, (size.height - rim * 0.75f).coerceAtLeast(0f)),
                    cornerRadius = corner
                )
            } else {
                drawRoundRect(
                    color = color,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = corner
                )
            }
        }
}

internal fun Rect.toAndroidRect(): AndroidRect = AndroidRect(
    left.roundToInt(),
    top.roundToInt(),
    right.roundToInt(),
    bottom.roundToInt()
)
