package dev.nexime.ime

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.Rect as AndroidRect
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.text.InputType
import android.util.Size
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Production Android `InputMethodService` for Nexime, wired to the Material 3
 * Keyboard Architecture (`NeximeImeRoot` / `NeximeUiState` / `NeximeKeyboardCallbacks`).
 *
 * Parity highlights with Desktop Linux (`fcitx5-bridge` + `@nexime/core` + `panel-ui`):
 * 1. **96-character surrounding context**: `currentInputConnection?.getTextBeforeCursor(96, 0)`
 *    merged with progressive `partialPrefixText` and `rollingCtx` (strictly isolated in PASSWORD mode).
 * 2. **Composing Strip & Optional Inline Preedit**: Defaults to `inline_composing="false"`
 *    so spaced Shuangpin preedit (`ni hk`, `bz j;`) renders cleanly in the top composing strip
 *    without fighting target `EditText` underlines; optionally calls `setComposingText` when enabled.
 * 3. **Progressive partial selection & full-phrase self-learning**: Selecting any candidate with
 *    `consumedSyllables < spans.size` commits the prefix Hanzi immediately, slices `rawInput` at
 *    `spans[consumed].rawStart`, and records the full composed phrase into `AndroidUserDict`.
 * 4. **LLM-Free Typo Autocorrect & Post-Commit Next-Word / Classical Poetry Prediction**:
 *    `PhoneticAutocorrectAndNextWordEngine` provides `< 1ms` Quanpin/Shuangpin edit-distance &
 *    adjacent-key autocorrect plus chained Chinese bigram & poetry next-clause prediction.
 * 5. **Wubi 86 / Wubi-Pinyin Mixed & English Autocomplete**: Pure `< 1ms` Wubi table lookup with
 *    classic 5th-key push-commit (`顶字上屏`, zero LLM overhead) plus English prefix completion
 *    and next-word bigram association in normal text fields.
 * 6. **2-phase hybrid latency**: Phase 0 (`< 2ms` SQLite + `AndroidUserDict` + built-in commands)
 *    updates on every tap; Phase 1 (`NativeEngineBridge`, 220ms pause-debounce) merges Qwen3-0.6B
 *    neural candidates.
 * 7. **Ergonomics & Productivity**: Live bottom spacing (`0..96dp` + nav-bar inset toggle),
 *    keyboard height (`75%..130%`) & width (`72%..100%`) scaling, horizontal offset (`-80..+80dp`),
 *    one-handed mode, customizable toolbar (`toolbarOrder`), text-editing cursor/selection
 *    panel (`TEXT_EDIT`), categorized symbols (`FULL_SYMBOLS`), and active `onWindowShown()`
 *    clipboard sync via `AndroidClipboardStore`.
 * 8. **Zero idle RAM/battery**: Automatically calls `engineBridge.hibernate()` on
 *    `onFinishInputView()`, `onWindowHidden()`, and `onTrimMemory(TRIM_MEMORY_UI_HIDDEN)`.
 */
class NeximeInputMethodService :
    InputMethodService(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    companion object {
        internal var activeInstanceForTest: NeximeInputMethodService? = null
        const val PREFS_NAME = "nexime_ime_prefs"
        internal const val DEFAULT_INLINE_COMPOSING = true
        internal const val DEFAULT_BOTTOM_PADDING_DP = 28

        const val PREF_SCHEMA_ID = "schema_id"
        const val PREF_INPUT_LANGUAGE = "input_language"
        const val PREF_RECENT_INPUT_LANGUAGES = "recent_input_languages"
        const val PREF_HIDE_JAPANESE = "hide_japanese_input"
        internal const val PREF_HANDWRITING_FULL_SCREEN = "handwriting_full_screen"
        internal const val PREF_HANDWRITING_AUTO_COMMIT_MS = "handwriting_auto_commit_ms"
        const val PREF_TYPO_TOLERANT = "typo_tolerant"
        const val PREF_TRADITIONAL_CHINESE = "traditional_chinese"
        const val PREF_HAPTIC_ENABLED = "haptic_enabled"
        const val PREF_SHOW_NUMBER_ROW = "show_number_row"
        const val PREF_NUMBER_PAD_FOR_123 = "number_pad_for_123"
        const val PREF_SHOW_SHUANGPIN_HINTS = "show_shuangpin_hints"
        const val PREF_INLINE_COMPOSING = "inline_composing"
        const val PREF_THEME_MODE = "theme_mode"
        const val PREF_MODEL_EPOCH = "model_epoch"
        const val PREF_SELECTED_GGUF_FILE = "selected_gguf_file"
        const val PREF_SELECTED_CHIBOARD_GGUF_FILE = "selected_chiboard_gguf_file"
        const val PREF_BOTTOM_PADDING_DP = "bottom_padding_dp"
        const val PREF_RESPECT_NAV_BAR_INSET = "respect_nav_bar_inset"
        const val PREF_KEYBOARD_HEIGHT_PERCENT = "keyboard_height_percent"
        const val PREF_KEYBOARD_WIDTH_PERCENT = "keyboard_width_percent"
        const val PREF_KEYBOARD_OFFSET_X_DP = "keyboard_offset_x_dp"
        const val PREF_ONE_HANDED_MODE = "one_handed_mode"
        const val PREF_TOOLBAR_ORDER = "toolbar_order"
        const val PREF_HIDDEN_TOOLBAR_TOOLS = "hidden_toolbar_tools"
        const val PREF_USER_DICT_EPOCH = "user_dict_epoch"
        const val PREF_EXTERNAL_DICT_EPOCH = "external_dict_epoch"
        const val PREF_VOICE_LANGUAGE_MODE = "voice_language_mode"
        const val PREF_VOICE_PREFER_ON_DEVICE = "voice_prefer_on_device"
        const val PREF_FLOATING_OFFSET_X_DP = "floating_offset_x_dp"
        const val PREF_FLOATING_OFFSET_Y_DP = "floating_offset_y_dp"
        const val PREF_LAST_26KEY_SCHEMA_ID = "last_26key_schema_id"
        const val PREF_RECENT_LATEX_IDS = "recent_latex_ids"
        const val PREF_LAST_LATEX_CATEGORY = "last_latex_category"
        const val PREF_PLUGIN_EPOCH = "plugin_epoch"

        val DEFAULT_TOOLBAR_ORDER = DEFAULT_NEXIME_TOOLBAR_ORDER

        fun parseToolbarOrder(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return DEFAULT_TOOLBAR_ORDER
            val parsed = raw
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            return when {
                parsed.isEmpty() -> DEFAULT_TOOLBAR_ORDER
                "layout" !in parsed -> listOf("layout", "handwriting") + parsed.filterNot { it == "handwriting" }
                else -> parsed
            }
        }

        fun parseRecentEmojis(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_RECENT_EMOJIS)
        }

        fun parseRecentKaomoji(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val delim = if (raw.contains(KAOMOJI_PREF_DELIM)) KAOMOJI_PREF_DELIM else "\n"
            return raw
                .split(delim)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_RECENT_KAOMOJI)
        }

        fun partitionAndInjectUserShortcuts(
            raw: String,
            shortcuts: List<UserShortcut>,
            existing: List<RichCandidate>,
            totalSpans: Int,
            isEnglish: Boolean,
            t9Mode: Boolean = false,
            exactOnly: Boolean = false
        ): List<RichCandidate> {
            val norm = raw.trim().lowercase(Locale.ROOT)
            if (norm.isEmpty() || shortcuts.isEmpty()) return existing
            val filtered = shortcuts.filter { s ->
                when (s.lang) {
                    "en" -> isEnglish
                    "zh" -> !isEnglish
                    else -> true
                }
            }
            if (filtered.isEmpty()) return existing

            val exactShortcuts = ArrayList<UserShortcut>(2)
            val prefixShortcuts = ArrayList<UserShortcut>(4)
            for (s in filtered) {
                val isExact = s.shortcut.equals(norm, ignoreCase = true) ||
                    (t9Mode && T9PinyinEngine.wordToT9Digits(s.shortcut) == norm)
                if (isExact) {
                    exactShortcuts.add(s)
                } else if (!exactOnly && norm.length >= 2) {
                    prefixShortcuts.add(s)
                }
            }
            if (exactShortcuts.isEmpty() && prefixShortcuts.isEmpty()) return existing

            val spanCount = totalSpans.coerceAtLeast(1)
            val exactCands = exactShortcuts.mapIndexed { idx, s ->
                RichCandidate(
                    id = "shortcut_${idx}_${s.shortcut}",
                    text = s.expansion,
                    comment = s.shortcut,
                    score = 260.0 - idx * 0.5,
                    source = "user_shortcut",
                    consumedSyllables = spanCount
                )
            }
            val prefixCands = if (prefixShortcuts.isNotEmpty() && existing.isNotEmpty()) {
                val prefixBaseScore = (existing[0].score - 0.5).coerceAtMost(220.0)
                prefixShortcuts.mapIndexed { idx, s ->
                    RichCandidate(
                        id = "shortcut_prefix_${idx}_${s.shortcut}",
                        text = s.expansion,
                        comment = s.shortcut,
                        score = prefixBaseScore - idx * 0.5,
                        source = "user_shortcut_prefix",
                        consumedSyllables = spanCount
                    )
                }
            } else {
                emptyList()
            }
            if (exactCands.isEmpty() && prefixCands.isEmpty()) return existing

            val seen = HashSet<String>(exactCands.size + prefixCands.size + existing.size)
            val merged = ArrayList<RichCandidate>(exactCands.size + prefixCands.size + existing.size)
            for (sc in exactCands) {
                if (seen.add(sc.text)) merged.add(sc)
            }
            if (existing.isNotEmpty()) {
                val firstBase = existing[0]
                if (seen.add(firstBase.text)) merged.add(firstBase)
                for (pc in prefixCands) {
                    if (seen.add(pc.text)) merged.add(pc)
                }
                for (i in 1 until existing.size) {
                    val ex = existing[i]
                    if (seen.add(ex.text)) merged.add(ex)
                }
            }
            return merged
        }

        internal const val MAX_CTX_CHARS = 140
        internal const val SHIFT_DOUBLE_TAP_MS = 350L
        internal const val MAX_RECENT_EMOJIS = 32
        internal const val MAX_RECENT_KAOMOJI = 24
        internal const val KAOMOJI_PREF_DELIM = "\u001F"
        internal const val OWN_EDITOR_MUTATION_GRACE_MS = 260L
        internal val SMART_EN_PUNCT_CHARS = setOf('.', ',', '!', '?', ':', ';')
        internal val IDLE_ZH_SMART_PUNCT_CHARS = setOf(
            ',', '.', '?', '!', '"', '\'', ':', '(', ')', '[', ']', '{', '}',
            '。', '：', '（', '）', '“', '”', '‘', '’', '《', '》', '【', '】', '「', '」', '『', '』'
        )
    }

    internal data class PendingSpaceUndo(val committedText: String)

    internal data class PartialSelectionFrame(
        val consumedRawPrefix: String,
        val committedEditorChunk: String,
        val takenSyllablesCount: Int,
        val prevIneligibleForUserDict: Boolean,
        val prevT9LockedOptions: List<T9PinyinEngine.T9SyllableOption>
    )

    internal sealed interface PendingInputEvent {
        data object CommitSpace : PendingInputEvent
        data class SelectCandidate(val index: Int) : PendingInputEvent
        data class TapCandidate(
            val candidate: RichCandidate,
            val generation: Long,
            val isAsync: Boolean
        ) : PendingInputEvent
        data class FlushPunctuation(val punct: String) : PendingInputEvent
        data class WubiPushCommitAndAppend(val nextChar: Char) : PendingInputEvent
        data class GlideFlushAndDecode(val points: List<GlideTypingEngine.GlidePoint>) : PendingInputEvent
        data class SoftKeyChar(val ch: Char) : PendingInputEvent
        data class T9Digit(val digit: Char) : PendingInputEvent
        data object EnterKey : PendingInputEvent
        data object BackspaceKey : PendingInputEvent
        data class SecondarySymbol(val symbol: String) : PendingInputEvent
        data class CommitSymbolText(val text: String) : PendingInputEvent
        data object TriggerAuxOrSlash : PendingInputEvent
    }

    internal enum class UndoChipMode {
        NONE,
        SWIPE_DELETE_RESTORE,
        GLIDE_UNDO,
        COMPOSING_RESTORE,
        CANDIDATE_RESTORE
    }

    // Compose hosting owners for InputMethodService window
    internal val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    internal val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store

    internal val savedStateController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    internal val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val lexiconQueryDispatcher = Dispatchers.Default.limitedParallelism(1)
    internal val composeGenCounter = AtomicLong(0L)
    internal val nextWordGenCounter = AtomicLong(0L)
    internal val inlineAutofillGenCounter = AtomicLong(0L)
    internal val inlineTranslateGenCounter = AtomicLong(0L)
    internal val handwritingGenCounter = AtomicLong(0L)
    internal var publishedComposeGen: Long = 0L
    internal val prefixCandidateRanking = PrefixCandidateRanking()
    internal var awaitingCommitGen: Long = 0L
    internal val pendingInputQueue: ArrayDeque<PendingInputEvent> = ArrayDeque(16)
    internal var isReplayingPendingQueue: Boolean = false
    internal var publishedExpanded: ExpandedInput = ExpandedInput.EMPTY

    internal var activeComposeView: ComposeView? = null
    internal var lexiconQueryJob: Job? = null
    internal var nextWordQueryJob: Job? = null
    internal var cloudPinyinJob: Job? = null
    internal var cloudAssocJob: Job? = null
    internal var llmNextWordJob: Job? = null
    internal var inlineTranslateJob: Job? = null
    internal var handwritingQueryJob: Job? = null
    internal var pluginQueryJob: Job? = null
    internal var clipboardSyncJob: Job? = null
    internal var assetInitJob: Job? = null
    internal var nativeInitJob: Job? = null
    internal val cloudSuggestionEngine = CloudSuggestionEngine().also { engine ->
        engine.boardSyllableOf = { ch ->
            if (!isPhaseZeroLexiconInitialized) emptySet()
            else phaseZeroLexicon.charToSyllables[ch].orEmpty()
        }
    }
    internal val llmNextWordEngine = LlmNextWordEngine()
    internal val inlineTranslationEngine = InlineTranslationEngine()
    internal var cloudSuggestionsEnabled: Boolean = true
    internal var cloudProvider: CloudProvider = CloudProvider.AUTO
    internal var cloudWifiOnly: Boolean = false
    internal var llmSuggestEnabled: Boolean = false
    internal var llmSuggestBaseUrl: String = LlmNextWordEngine.DEFAULT_BASE_URL
    internal var llmSuggestApiKey: String = ""
    internal var llmSuggestModel: String = LlmNextWordEngine.DEFAULT_MODEL
    internal var userUnlockedReceiver: BroadcastReceiver? = null

    internal lateinit var prefs: SharedPreferences
    internal lateinit var engineBridge: NativeEngineBridge
    internal lateinit var phaseZeroLexicon: AndroidPhaseZeroLexicon
    internal lateinit var pluginBridge: QuickJsPluginBridge
    internal lateinit var userDict: AndroidUserDict
    internal lateinit var wubiAndEnglish: WubiAndEnglishEngine
    internal lateinit var autocorrectAndNextWord: PhoneticAutocorrectAndNextWordEngine
    internal lateinit var clipboardStore: AndroidClipboardStore
    internal lateinit var quickPhraseStore: QuickPhraseStore
    internal lateinit var voiceController: AndroidVoiceInputController

    // Observable Material 3 UI & preference state
    internal var schemaId by mutableStateOf("microsoft")
    internal var lastNonT9SchemaId: String = "microsoft"
    internal var typoTolerant by mutableStateOf(true)
    internal var traditionalChinese by mutableStateOf(false)
    internal var hapticEnabled by mutableStateOf(true)
    internal var showNumberRow by mutableStateOf(false)
    internal var showShuangpinHints by mutableStateOf(false)
    internal var inlineComposing by mutableStateOf(DEFAULT_INLINE_COMPOSING)
    internal var themeMode by mutableStateOf("system")
    internal var colorPreset by mutableStateOf(NeximeColorPreset.DYNAMIC.id)
    internal var showKeyBorders by mutableStateOf(true)
    internal var keyPreviewPopupEnabled by mutableStateOf(true)
    internal var longPressDelayMs by mutableIntStateOf(280)
    internal var keySoundEnabled by mutableStateOf(false)
    internal var keySoundVolume by mutableIntStateOf(50)
    internal var keyFeedbackStyle = KeyFeedbackStyle.LIGHT
    internal var hapticIntensity = 65
    internal var autoCapEnabled by mutableStateOf(true)
    internal var doubleSpacePeriodEnabled by mutableStateOf(true)
    internal var glideTypingEnabled by mutableStateOf(true)
    internal var chineseAutoPairEnabled by mutableStateOf(true)
    internal var floatingMode by mutableStateOf(false)
    internal var floatingOffsetXDp by mutableIntStateOf(0)
    internal var floatingOffsetYDp by mutableIntStateOf(0)
    internal var fuzzyPinyinConfig by mutableStateOf(FuzzyPinyinConfig.DEFAULT)
    internal var voiceContinuousMode by mutableStateOf(true)
    internal var recentEmojis by mutableStateOf<List<String>>(emptyList())

    // Productivity & Smart Modes observable preferences & live states
    internal var flickUpEnabled by mutableStateOf(true)
    internal var flickDownUppercaseEnabled by mutableStateOf(true)
    internal var smartDigitPunctEnabled by mutableStateOf(true)
    internal var t9IdlePunctuations by mutableStateOf(DEFAULT_T9_IDLE_PUNCTUATIONS)
    internal var singleCharToneFilter by mutableIntStateOf(0)
    internal var candidateLengthFilter by mutableIntStateOf(0)
    internal var fancyTextStyle by mutableStateOf(FancyTextStyle.OFF)
    internal var quickPhrases by mutableStateOf<List<QuickPhraseItem>>(emptyList())
    internal var inlineTranslateActive by mutableStateOf(false)
    internal var inlineTranslateDirection by mutableStateOf(TranslateDirection.AUTO_ZH_EN)
    internal var inlineTranslateSourceText by mutableStateOf("")
    internal var inlineTranslateResultText by mutableStateOf("")
    internal var inlineTranslateLoading by mutableStateOf(false)
    internal var inlineTranslateOfflineFallback by mutableStateOf(false)
    internal var inlineTranslateErrorMessage by mutableStateOf<String?>(null)
    internal var handwritingClearEpoch by mutableIntStateOf(0)
    internal var handwritingFullScreen by mutableStateOf(false)
    internal var handwritingAutoCommitMs = 0
    internal var fullScreenHandwritingControlsTop: Int? = null
    internal val isFullScreenHandwriting: Boolean
        get() = handwritingFullScreen && showsHandwritingCanvas(inputMode, overlayPanel, inputLanguage)
    internal var hasHandwritingStrokes = false
    internal val handwritingRecognizer by lazy { GeometricHandwritingRecognizer.fromAssets(applicationContext) }
    internal var recentKaomoji by mutableStateOf<List<String>>(emptyList())

    internal var bottomPaddingDp by mutableIntStateOf(DEFAULT_BOTTOM_PADDING_DP)
    internal var respectNavBarInset by mutableStateOf(true)
    internal var keyboardHeightPercent by mutableIntStateOf(100)
    internal var keyboardWidthPercent by mutableIntStateOf(100)
    internal var keyboardOffsetXDp by mutableIntStateOf(0)
    internal var oneHandedMode by mutableStateOf("off")
    internal var selectionLockActive by mutableStateOf(false)
    internal var toolbarOrder by mutableStateOf(DEFAULT_TOOLBAR_ORDER)
    internal var hiddenToolbarTools by mutableStateOf(emptySet<String>())
    internal var voiceLanguageMode by mutableStateOf(VoiceInputLogic.VOICE_LANG_MODE_AUTO)
    internal var voicePreferOnDevice by mutableStateOf(false)
    internal var voiceAsrConfig: VoiceAsrConfig = VoiceAsrConfig()
    internal var voiceFallbackAsrConfig: VoiceAsrConfig? = null
    internal var voiceState by mutableStateOf(VoiceUiState())
    internal var spaceVoiceSession = SpaceVoiceSession.NONE
    internal var pendingHoldTranscript: Pair<String, String>? = null
    internal var voiceEditorComposing: Pair<InputConnection, String>? = null
    internal var pendingVoiceResumeUntilMs: Long = 0L
    internal var voiceAutoResumedProtectedUntilMs: Long = 0L
    internal var voiceSystemPromptProtectedUntilMs: Long = 0L
    internal var pendingDeferredVoiceTranscript: Pair<String, String>? = null
    internal var pendingDeferredVoiceAtMs: Long = 0L
    internal var lastVoiceCommittedExact: String = ""

    internal var currentLayer by mutableStateOf(NeximeLayer.PRIME)
    internal var overlayPanel by mutableStateOf(NeximeOverlayPanel.NONE)
    internal val englishMode: Boolean get() = inputLanguage == NeximeInputLanguage.ENGLISH
    internal var inputLanguage by mutableStateOf(NeximeInputLanguage.CHINESE)
    internal val japaneseMode: Boolean
        get() = inputLanguage == NeximeInputLanguage.JAPANESE
    internal var userPreferredInputLanguage = NeximeInputLanguage.CHINESE
    internal var lastSystemInputSubtype: InputMethodSubtype? = null
    internal var hideJapaneseInput by mutableStateOf(false)
    internal var recentInputLanguages by mutableStateOf(DEFAULT_RECENT_INPUT_LANGUAGES)
    internal var languageBurstOrder: List<NeximeInputLanguage>? = null
    internal var lastLanguageToggleElapsedMs: Long = 0L
    internal var shiftState by mutableStateOf(NeximeShiftState.OFF)
    internal var shiftTriggeredByAutoCap: Boolean = false
    internal var currentWordStartedWithAutoShift: Boolean = false
    internal var lastShiftTapElapsedMs: Long = 0L
    internal var editorAction by mutableStateOf(NeximeEditorAction.ENTER)
    internal var inputMode by mutableStateOf(NeximeInputMode.NORMAL)
    internal var digitSubMode by mutableStateOf(NeximeDigitSubMode.NUMBER_PLAIN)
    internal var incognitoNoPersonalizedLearning: Boolean = false
    internal var isIncognito by mutableStateOf(false)
    internal var noSuggestionsFlag: Boolean = false
    internal var allowAutoCapFlag: Boolean = true
    internal var allowAutocorrectFlag: Boolean = true
    internal var currentEditorInputType: Int = InputType.TYPE_CLASS_TEXT
    internal var moreCandidatesExpanded by mutableStateOf(false)
    internal var singleCharFilter by mutableStateOf(false)
    internal var gestureResetEpoch by mutableIntStateOf(0)

    internal var rawInput by mutableStateOf("")
    internal var currentExpanded by mutableStateOf(
        ShuangpinDecoder.expandInputBySchema("", "microsoft")
    )
    internal var candidates by mutableStateOf<List<RichCandidate>>(emptyList())
    internal var highlightedIndex by mutableIntStateOf(0)
    internal var lastNeuralLatencyMs by mutableStateOf<Int?>(null)
    internal var englishLetterMode by mutableStateOf(false)
    internal var englishModeFeedback by mutableStateOf<String?>(null)
    internal var englishModeFeedbackJob: Job? = null
    internal var twoRowCandidateMode by mutableStateOf(true)
    internal var asyncCandidates by mutableStateOf<List<RichCandidate>>(emptyList())
    internal var latestAsyncCloudCandidates: List<RichCandidate> = emptyList()
    internal var latestAsyncLlmCandidates: List<RichCandidate> = emptyList()
    internal var asyncCloudLoading by mutableStateOf(false)
    internal var asyncLlmLoading by mutableStateOf(false)
    internal var recentLatexIds by mutableStateOf<List<String>>(emptyList())
    internal var latexReturnChipVisible by mutableStateOf(false)
    internal var activeLatexCategory by mutableStateOf(LatexCategory.COMMON)
    internal var activeLatexMathQwerty by mutableStateOf(false)
    internal var focusedSyllableRawEnd by mutableIntStateOf(0)
    internal var lastSelfShortcutsEpoch: Long = -1L
    internal var lastSelfQuickPhrasesEpoch: Long = -1L
    internal var lastIdleT9Key1TapMs: Long = 0L
    internal var lastIdleT9Key1CycleStage: Int = 0
    internal var llmLoadingTimeoutJob: Job? = null
    internal var clipboardItems by mutableStateOf<List<ClipboardClipItem>>(emptyList())
    internal var clipboardSuggestion by mutableStateOf<ClipboardClipItem?>(null)
    internal var smartClipEntities by mutableStateOf<List<SmartClipEntity>>(emptyList())
    internal var hasMediaPermission by mutableStateOf(false)
    internal var hasPartialMediaPermissionOnly by mutableStateOf(false)
    internal var clipboardMultiSelectMode by mutableStateOf(false)
    internal var selectedClipIds by mutableStateOf<Set<String>>(emptySet())

    // Wave 1B-3 extended UI states (T9, Autofill, Undo chip, Forget confirm, Floating bounds)
    internal var t9SidebarSyllables by mutableStateOf<List<T9PinyinEngine.T9SyllableOption>>(emptyList())
    @set:JvmName("assignT9LockedOptionsField")
    internal var t9LockedOptions: List<T9PinyinEngine.T9SyllableOption> = emptyList()
    internal var t9LockedSyllables by mutableStateOf<List<String>>(emptyList())
    internal var inlineAutofillViews by mutableStateOf<List<View>>(emptyList())
    internal var undoChipLabel by mutableStateOf<String?>(null)
    internal var undoChipPreview by mutableStateOf<String?>(null)
    internal var forgetConfirmWord by mutableStateOf<String?>(null)
    internal var forgetConfirmCandidate: RichCandidate? = null
    internal var activeFloatingBoundsRect: AndroidRect? = null
    internal var activeGlideUsesQuanpin: Boolean = false

    // Progressive partial commit, inline composing tracking, bigram next-word & 96-char context state
    internal var rollingCtx: String = ""
    internal var partialPrefixText: String = ""
    internal val partialSyllables = ArrayList<String>()
    internal var partialIneligibleForUserDict: Boolean = false
    internal val partialSelectionStack = ArrayDeque<PartialSelectionFrame>(8)
    internal var quoteDoubleOpen = true
    internal var hadInlineComposingInEditor = false
    internal var editorComposingSpanActive = false
    internal var lastInlineComposingText: String = ""
    internal var hadEnglishComposingInEditor = false
    internal var lastEnglishWord: String = ""
    internal var pendingEnglishUndo: EnglishAutocorrectUndo? = null
    internal var suppressAutocorrectForRaw: String? = null
    internal var lastCommittedChineseWord: String = ""
    internal var showingNextWordPredictions by mutableStateOf(false)

    // Typing ergonomics, swipe-delete, glide undo, selection & hardware key state
    internal var lastSpaceTapTimeMs: Long = 0L
    internal var lastCommitWasAutoSpace: Boolean = false
    internal var pendingSpaceUndo: PendingSpaceUndo? = null
    internal var isBackspaceSwipeActive: Boolean = false
    internal var swipeClearedComposingOnly: Boolean = false
    internal var swipeDeleteBaseCursor: Int = -1
    internal var swipeDeleteBaseTextBefore: String = ""
    internal var swipeDeleteCurrentLength: Int = 0
    internal var lastSwipeDeletedText: String = ""
    internal var lastGlideCommittedText: String = ""
    internal var lastClearedComposingRaw: String = ""
    internal var lastBlockedCandidate: String? = null
    internal var lastClearedComposingT9Locks: List<T9PinyinEngine.T9SyllableOption> = emptyList()
    internal var undoChipMode: UndoChipMode = UndoChipMode.NONE
    internal var lastKnownSelStart: Int = -1
    internal var lastKnownSelEnd: Int = -1
    internal var ownEditorMutationGraceUntilMs: Long = 0L
    internal val consumedHardwareKeyCodes = HashSet<Int>()

    internal val isPrivacyHardened: Boolean
        get() = inputMode == NeximeInputMode.PASSWORD || incognitoNoPersonalizedLearning

    internal fun canUseCloudSuggestions(): Boolean =
        cloudSuggestionsEnabled &&
            !isPrivacyHardened &&
            !noSuggestionsFlag &&
            inputMode == NeximeInputMode.NORMAL &&
            isUserUnlocked()

    internal fun canUseLlmNextWord(): Boolean =
        llmSuggestEnabled &&
            !isPrivacyHardened &&
            !noSuggestionsFlag &&
            inputMode == NeximeInputMode.NORMAL &&
            isUserUnlocked() &&
            LlmSuggestConfig(
                enabled = llmSuggestEnabled,
                baseUrl = llmSuggestBaseUrl,
                apiKey = llmSuggestApiKey,
                model = llmSuggestModel
            ).isConfigured

    internal val isEnglishAutocompleteActive: Boolean
        get() = englishMode && !englishLetterMode && !noSuggestionsFlag && inputMode == NeximeInputMode.NORMAL

    internal fun setT9LockedOptions(next: List<T9PinyinEngine.T9SyllableOption>) {
        t9LockedOptions = next
        t9LockedSyllables = next.map { it.syllable }
    }

    internal val isT9Active: Boolean
        get() = usesChineseT9(inputLanguage, inputMode, currentLayer, ShuangpinDecoder.getSchema(schemaId).type)

    internal fun markOwnEditorMutation() {
        ownEditorMutationGraceUntilMs = SystemClock.elapsedRealtime() + OWN_EDITOR_MUTATION_GRACE_MS
    }

    internal fun clearUndoChip() {
        undoChipMode = UndoChipMode.NONE
        undoChipLabel = null
        undoChipPreview = null
        lastSwipeDeletedText = ""
        lastGlideCommittedText = ""
        lastClearedComposingRaw = ""
        lastBlockedCandidate = null
        lastClearedComposingT9Locks = emptyList()
    }

    internal fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    }

    internal fun clearEnglishAutocorrectUndo() {
        pendingEnglishUndo = null
        suppressAutocorrectForRaw = null
    }

    internal fun isUserUnlocked(): Boolean {
        return runCatching {
            getSystemService(UserManager::class.java)?.isUserUnlocked != false
        }.getOrDefault(true)
    }

    internal fun activeStorageContext(): Context {
        return if (isUserUnlocked()) this else createDeviceProtectedStorageContext()
    }

    internal fun moveLifecycleTo(target: Lifecycle.State) {
        val current = lifecycleRegistry.currentState
        if (current == Lifecycle.State.DESTROYED || current == target) return
        if (current == Lifecycle.State.INITIALIZED && target != Lifecycle.State.CREATED) return
        lifecycleRegistry.currentState = target
    }

    @Volatile
    internal var activeNativeModelPath: String = ""

    internal val selfService: NeximeInputMethodService get() = this
    internal val isPrefsInitialized: Boolean get() = ::prefs.isInitialized
    internal val isEngineBridgeInitialized: Boolean get() = ::engineBridge.isInitialized
    internal val isPhaseZeroLexiconInitialized: Boolean get() = ::phaseZeroLexicon.isInitialized
    internal val isPluginBridgeInitialized: Boolean get() = ::pluginBridge.isInitialized
    internal val isUserDictInitialized: Boolean get() = ::userDict.isInitialized
    internal val isWubiAndEnglishInitialized: Boolean get() = ::wubiAndEnglish.isInitialized
    internal val isAutocorrectAndNextWordInitialized: Boolean get() = ::autocorrectAndNextWord.isInitialized
    internal val isClipboardStoreInitialized: Boolean get() = ::clipboardStore.isInitialized
    internal val isQuickPhraseStoreInitialized: Boolean get() = ::quickPhraseStore.isInitialized
    internal val isVoiceControllerInitialized: Boolean get() = ::voiceController.isInitialized

    internal val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        handleSharedPreferenceChanged(sp, key)
    }

    internal val keyboardCallbacks: NeximeKeyboardCallbacks = createKeyboardCallbacks()

    internal enum class CandidateStage { LOCAL, CLOUD_PINYIN, QWEN, ASYNC_ROW }

    internal fun interface CandidateRaceHook {
        fun intercept(stage: CandidateStage, rawInput: String, deliver: (List<RichCandidate>?, Int?) -> Unit): Boolean
    }

    internal var candidateRaceHook: CandidateRaceHook? = null

    internal fun interceptCandidateResultForTest(
        stage: CandidateStage,
        rawInput: String,
        deliver: (List<RichCandidate>?, Int?) -> Unit
    ): Boolean = BuildConfig.DEBUG && candidateRaceHook?.intercept(stage, rawInput, deliver) == true

    private var uiLocaleContext: Context? = null
    private var uiLanguage = UiLanguage.SYSTEM
    private var legacyLocalePrefs: SharedPreferences? = null
    private val localeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == UiLocale.LANGUAGE_KEY || key == null) {
            refreshUiLocale()
        }
    }
    private val appLocaleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUiLocale()
        }
    }

    private fun refreshUiLocale(rebuildView: Boolean = true) {
        val base = baseContext
        val selected = UiLocale.selected(base)
        if (selected == uiLanguage) return
        uiLanguage = selected
        uiLocaleContext = UiLocale.localizedContext(base, selected).takeUnless { it === base }
        if (rebuildView && activeComposeView != null) setInputView(createComposeInputView())
    }

    override fun getResources(): Resources = uiLocaleContext?.resources ?: super.getResources()

    override fun onCreate() {
        refreshUiLocale(rebuildView = false)
        if (Build.VERSION.SDK_INT < 33) {
            legacyLocalePrefs = UiLocale.legacyPreferences(this).also {
                it.registerOnSharedPreferenceChangeListener(localeListener)
            }
        } else {
            registerReceiver(appLocaleReceiver, IntentFilter(Intent.ACTION_LOCALE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        }
        super.onCreate()
        performServiceOnCreate()
        if (BuildConfig.DEBUG) activeInstanceForTest = this
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? =
        buildInlineSuggestionsRequest(uiExtras)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean =
        handleInlineSuggestionsResponse(response)

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val decorH = window?.window?.decorView?.height?.takeIf { it > 0 }
        if (isFullScreenHandwriting && isInputViewShown) {
            val fullH = decorH ?: outInsets.visibleTopInsets
            val controlsTop = fullScreenHandwritingControlsTop?.coerceIn(0, fullH) ?: fullH
            outInsets.contentTopInsets = controlsTop
            outInsets.visibleTopInsets = controlsTop
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_FRAME
        } else if (floatingMode) {
            val fullH = decorH ?: outInsets.visibleTopInsets
            outInsets.contentTopInsets = fullH
            outInsets.visibleTopInsets = fullH
            val bounds = activeFloatingBoundsRect
            if (bounds != null && !bounds.isEmpty) {
                outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                outInsets.touchableRegion.set(bounds)
            }
        } else {
            if (!inlineComposing && rawInput.isNotEmpty() && !englishMode) {
                outInsets.contentTopInsets = (outInsets.visibleTopInsets + dpToPx(28))
                    .coerceAtMost(decorH ?: Int.MAX_VALUE)
            } else {
                outInsets.contentTopInsets = outInsets.visibleTopInsets
            }
            if (keyboardWidthPercent < 100) {
                val bounds = activeFloatingBoundsRect
                if (bounds != null && !bounds.isEmpty) {
                    outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                    outInsets.touchableRegion.set(bounds)
                }
            }
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean {
        val base = super.onEvaluateInputViewShown()
        val cfg = resources.configuration
        val hasHardKeyboard = cfg.keyboard != Configuration.KEYBOARD_NOKEYS &&
            cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        return if (hasHardKeyboard) base else true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshUiLocale()
        gestureResetEpoch++
        moreCandidatesExpanded = false
        singleCharFilter = false
        singleCharToneFilter = 0
        candidateLengthFilter = 0
        forgetConfirmWord = null
        activeFloatingBoundsRect = null
        applyWindowNavigationBarStyle()
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        if (newSubtype == null || lastSystemInputSubtype == newSubtype) return
        lastSystemInputSubtype = newSubtype
        val nextEn = isSubtypeEnglish(newSubtype)
        val nextLanguage = if (nextEn) NeximeInputLanguage.ENGLISH else NeximeInputLanguage.CHINESE
        userPreferredInputLanguage = nextLanguage
        recentInputLanguages = promoteRecentInputLanguage(recentInputLanguages, nextLanguage, hideJapaneseInput)
        languageBurstOrder = null
        if (inputMode == NeximeInputMode.NORMAL) {
            if (inputLanguage != nextLanguage) {
                if (rawInput.isNotEmpty()) {
                    commitRawBuffer()
                } else {
                    clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
                }
                inputLanguage = nextLanguage
                if (currentLayer != NeximeLayer.DIGIT) {
                    currentLayer = if (!nextEn && ShuangpinDecoder.getSchema(schemaId).type == SchemaType.T9) {
                        NeximeLayer.T9
                    } else {
                        NeximeLayer.PRIME
                    }
                }
                if (::voiceController.isInitialized) {
                    voiceController.updateConfiguration(
                        voiceLangMode = voiceLanguageMode,
                        preferOnDevice = voicePreferOnDevice,
                        englishMode = nextEn
                    )
                }
                updateAutoShiftState()
            }
        }
        persistPreferredInputLanguage(includeLanguage = true)
    }


    override fun onCreateInputView(): View = createComposeInputView()

    override fun onWindowShown() {
        super.onWindowShown()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            moveLifecycleTo(Lifecycle.State.RESUMED)
        }
        applyWindowNavigationBarStyle()
        // Android 10–16 grants IME window focus to read ClipboardManager.primaryClip here
        if (::clipboardStore.isInitialized) {
            clipboardStore.setRecordingPaused(isPrivacyHardened)
            if (!isPrivacyHardened) {
                clipboardStore.startScreenshotObserver()
                scheduleClipboardSync(delayMs = 60L)
            } else {
                clipboardStore.stopScreenshotObserver()
                clipboardSuggestion = null
                smartClipEntities = emptyList()
            }
        }
        if (::voiceController.isInitialized) {
            if (::prefs.isInitialized) {
                reloadPreferences(prefs)
            }
            voiceController.setContinuousMode(voiceContinuousMode)
            voiceController.updateAsrConfig(voiceAsrConfig)
            voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
            voiceController.updateConfiguration(
                voiceLangMode = voiceLanguageMode,
                preferOnDevice = voicePreferOnDevice,
                englishMode = englishMode
            )
            voiceController.refreshCapabilities()
            tryResumePendingVoiceSession()
        }
        flushPendingDeferredVoiceTranscriptIfReady()
    }

    override fun onWindowHidden() {
        gestureResetEpoch++
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        cloudPinyinJob?.cancel()
        cloudPinyinJob = null
        cloudAssocJob?.cancel()
        cloudAssocJob = null
        llmNextWordJob?.cancel()
        llmNextWordJob = null
        clearAsyncCandidatesState()
        if (::clipboardStore.isInitialized) {
            clipboardStore.stopScreenshotObserver()
        }
        val awaitingVoicePerm = ::voiceController.isInitialized && voiceController.isAwaitingPermission()
        val awaitingSystemPrompt = ::voiceController.isInitialized &&
            (voiceController.isAwaitingSystemPrompt() || voiceSystemPromptProtectedUntilMs > SystemClock.elapsedRealtime())
        if (awaitingVoicePerm) {
            pendingVoiceResumeUntilMs = SystemClock.elapsedRealtime() + 15_000L
        } else if (awaitingSystemPrompt) {
            // Preserve voice callback while system recognizer dialog is active
        } else {
            voiceAutoResumedProtectedUntilMs = 0L
            spaceVoiceSession = SpaceVoiceSession.NONE
            if (::voiceController.isInitialized) {
                voiceController.cancelAndReset(resetLanguageOverride = true)
            }
            overlayPanel = NeximeOverlayPanel.NONE
        }
        selectionLockActive = false
        clipboardMultiSelectMode = false
        selectedClipIds = emptySet()
        clearHandwritingState()
        closeInlineTranslate()
        forgetConfirmWord = null
        isBackspaceSwipeActive = false
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            moveLifecycleTo(Lifecycle.State.CREATED)
        }
        if (::engineBridge.isInitialized) {
            engineBridge.hibernate(reason = "onWindowHidden")
        }
        super.onWindowHidden()
    }


    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        gestureResetEpoch++
        inlineAutofillGenCounter.incrementAndGet()
        inlineAutofillViews = emptyList()
        applyEditorInfoState(info, restarting)
        flushPendingDeferredVoiceTranscriptIfReady()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        refreshUiLocale()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            moveLifecycleTo(Lifecycle.State.RESUMED)
        }
        applyEditorInfoState(info, restarting)
        updateAutoShiftState()
        tryResumePendingVoiceSession()
        flushPendingDeferredVoiceTranscriptIfReady()
        if (!isPrivacyHardened) {
            scheduleClipboardSync(delayMs = 80L)
        } else {
            refreshClipboardState(syncSystem = false)
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd
        )
        val withinOwnEditGrace = SystemClock.elapsedRealtime() <= ownEditorMutationGraceUntilMs
        val selectionIsRange = newSelStart != newSelEnd
        editorComposingSpanActive = candidatesStart >= 0 && candidatesEnd > candidatesStart

        if (!isBackspaceSwipeActive) {
            val hadEditorComposing = (hadInlineComposingInEditor || hadEnglishComposingInEditor) && !withinOwnEditGrace
            val shouldResetComposing = shouldResetComposingOnSelectionUpdate(
                rawInputEmpty = rawInput.isEmpty(),
                candidatesStart = candidatesStart,
                candidatesEnd = candidatesEnd,
                newSelStart = newSelStart,
                newSelEnd = newSelEnd,
                hadEditorComposing = hadEditorComposing
            )
            val unexpectedNonInlineJump = rawInput.isNotEmpty() &&
                !inlineComposing &&
                !hadEnglishComposingInEditor &&
                !withinOwnEditGrace &&
                oldSelStart >= 0 &&
                (newSelStart != oldSelStart || selectionIsRange)

            if (shouldResetComposing || unexpectedNonInlineJump) {
                clearPendingInputBarrier()
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
                setT9LockedOptions(emptyList())
                t9SidebarSyllables = emptyList()
                clearEnglishAutocorrectUndo()
                pendingSpaceUndo = null
                clearUndoChip()
                rollingCtx = ""
                lastCommittedChineseWord = ""
                lastEnglishWord = ""
                lastCommitWasAutoSpace = false
                dismissNextWordPredictions()
            }

            val unexpectedCursorJump = !withinOwnEditGrace && (
                selectionIsRange ||
                    (oldSelStart >= 0 && (newSelStart != oldSelStart || newSelEnd != oldSelEnd))
                )
            if (unexpectedCursorJump) {
                clearEnglishAutocorrectUndo()
                pendingSpaceUndo = null
                clearUndoChip()
                dismissNextWordPredictions()
                lastCommittedChineseWord = ""
                lastEnglishWord = ""
                rollingCtx = ""
                lastCommitWasAutoSpace = false
                lastVoiceCommittedExact = ""
                if (::voiceController.isInitialized) {
                    voiceController.clearLastCommittedUtterance()
                }
            }
        }

        lastKnownSelStart = newSelStart
        lastKnownSelEnd = newSelEnd
        updateAutoShiftState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        cloudPinyinJob?.cancel()
        cloudPinyinJob = null
        cloudAssocJob?.cancel()
        cloudAssocJob = null
        llmNextWordJob?.cancel()
        llmNextWordJob = null
        clearAsyncCandidatesState()
        closeInlineTranslate()
        clearHandwritingState()
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        inlineAutofillGenCounter.incrementAndGet()
        inlineAutofillViews = emptyList()
        consumedHardwareKeyCodes.clear()
        val awaitingVoicePerm = ::voiceController.isInitialized && voiceController.isAwaitingPermission()
        val awaitingSystemPrompt = ::voiceController.isInitialized &&
            (voiceController.isAwaitingSystemPrompt() || voiceSystemPromptProtectedUntilMs > SystemClock.elapsedRealtime())
        if (awaitingVoicePerm) {
            pendingVoiceResumeUntilMs = SystemClock.elapsedRealtime() + 15_000L
        } else if (awaitingSystemPrompt) {
            // Preserve voice callback while system recognizer dialog is active
        } else {
            voiceAutoResumedProtectedUntilMs = 0L
            spaceVoiceSession = SpaceVoiceSession.NONE
            if (::voiceController.isInitialized) {
                voiceController.cancelAndReset(resetLanguageOverride = true)
            }
            overlayPanel = NeximeOverlayPanel.NONE
        }
        lastVoiceCommittedExact = ""
        selectionLockActive = false
        clipboardMultiSelectMode = false
        selectedClipIds = emptySet()
        forgetConfirmWord = null
        clearUndoChip()
        isBackspaceSwipeActive = false
        swipeClearedComposingOnly = false
        pendingSpaceUndo = null
        lastCommitWasAutoSpace = false
        smartClipEntities = emptyList()
        lastEnglishWord = ""
        clearEnglishAutocorrectUndo()
        lastCommittedChineseWord = ""
        dismissNextWordPredictions()
        clearPendingInputBarrier()
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
        rollingCtx = ""
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            moveLifecycleTo(Lifecycle.State.CREATED)
        }
        // Mobile battery & RAM guardrail: immediately hibernate Qwen3 GGUF when keyboard hides
        if (::engineBridge.isInitialized) {
            engineBridge.hibernate(reason = "onFinishInputView")
        }
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        llmNextWordJob?.cancel()
        llmNextWordJob = null
        clearAsyncCandidatesState()
        inlineAutofillGenCounter.incrementAndGet()
        inlineAutofillViews = emptyList()
        consumedHardwareKeyCodes.clear()
        closeInlineTranslate()
        clearHandwritingState()
        rollingCtx = ""
        lastEnglishWord = ""
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        clearUndoChip()
        forgetConfirmWord = null
        isBackspaceSwipeActive = false
        swipeClearedComposingOnly = false
        lastCommitWasAutoSpace = false
        lastCommittedChineseWord = ""
        dismissNextWordPredictions()
        clearPendingInputBarrier()
        clearComposeState(finishComposingInEditor = false)
        super.onFinishInput()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            evictClipboardThumbCache()
            cloudSuggestionEngine.clearCache()
            llmNextWordEngine.clearCache()
            inlineTranslationEngine.clearCache()
        }
        if (::engineBridge.isInitialized) {
            engineBridge.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        legacyLocalePrefs?.unregisterOnSharedPreferenceChangeListener(localeListener)
        if (Build.VERSION.SDK_INT >= 33) unregisterReceiver(appLocaleReceiver)
        if (BuildConfig.DEBUG && activeInstanceForTest === this) activeInstanceForTest = null
        unregisterUserUnlockedReceiver()
        MediaPermissionActivity.clearPendingCallback()
        if (::prefs.isInitialized) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        }
        lexiconQueryJob?.cancel()
        lexiconQueryJob = null
        cloudPinyinJob?.cancel()
        cloudPinyinJob = null
        cloudAssocJob?.cancel()
        cloudAssocJob = null
        cloudSuggestionEngine.clearCache()
        llmNextWordJob?.cancel()
        llmNextWordJob = null
        llmNextWordEngine.clearCache()
        closeInlineTranslate()
        inlineTranslationEngine.clearCache()
        clearHandwritingState()
        clearPendingInputBarrier()
        publishedExpanded = ExpandedInput.EMPTY
        currentWordStartedWithAutoShift = false
        nextWordQueryJob?.cancel()
        nextWordQueryJob = null
        nextWordGenCounter.incrementAndGet()
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        pluginQueryJob?.cancel()
        pluginQueryJob = null
        assetInitJob?.cancel()
        assetInitJob = null
        nativeInitJob?.cancel()
        nativeInitJob = null

        activeComposeView?.disposeComposition()
        activeComposeView = null

        if (
            lifecycleRegistry.currentState != Lifecycle.State.INITIALIZED &&
            lifecycleRegistry.currentState != Lifecycle.State.DESTROYED
        ) {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
        store.clear()
        mainScope.cancel()
        if (::quickPhraseStore.isInitialized) runCatching { quickPhraseStore.close() }
        if (::clipboardStore.isInitialized) {
            runCatching { clipboardStore.stopScreenshotObserver() }
            runCatching { clipboardStore.close() }
        }
        if (::voiceController.isInitialized) runCatching { voiceController.destroy() }
        if (::autocorrectAndNextWord.isInitialized) runCatching { autocorrectAndNextWord.close() }
        if (::wubiAndEnglish.isInitialized) runCatching { wubiAndEnglish.close() }
        if (::userDict.isInitialized) runCatching { userDict.close() }
        if (::pluginBridge.isInitialized) runCatching { pluginBridge.close() }
        if (::phaseZeroLexicon.isInitialized) runCatching { phaseZeroLexicon.close() }
        if (::engineBridge.isInitialized) {
            val bridgeToClose = engineBridge
            Thread({ runCatching { bridgeToClose.close() } }, "nexime-native-close").apply {
                isDaemon = true
                start()
            }
        }
        super.onDestroy()
    }


    // Physical / Bluetooth Keyboard Interception (Tablet & Emulator Parity)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && (overlayPanel == NeximeOverlayPanel.HANDWRITING || isFullScreenHandwriting) && event != null) {
            if (event.repeatCount == 0) event.startTracking()
            return true
        }
        if (interceptHardwareKeyDown(keyCode, event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && (overlayPanel == NeximeOverlayPanel.HANDWRITING || isFullScreenHandwriting) && event != null) {
            if (event.isTracking && !event.isCanceled) {
                keyboardCallbacks.onExitHandwriting()
            }
            return true
        }
        if (consumedHardwareKeyCodes.remove(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }
}
