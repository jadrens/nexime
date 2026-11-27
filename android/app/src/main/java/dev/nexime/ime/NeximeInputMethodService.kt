package dev.nexime.ime

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min

/**
 * Production Android `InputMethodService` for Nexime, wired to the Gboard 18.6 Material 3
 * Keyboard Architecture (`GboardImeRoot` / `GboardUiState` / `GboardKeyboardCallbacks`).
 *
 * Parity highlights with Desktop Linux (`fcitx5-bridge` + `@nexime/core` + `panel-ui`):
 * 1. **96-character surrounding context**: `currentInputConnection?.getTextBeforeCursor(96, 0)`
 *    merged with progressive `partialPrefixText` and `rollingCtx` (strictly isolated in PASSWORD mode).
 * 2. **Gboard Composing Strip & Optional Inline Preedit**: Defaults to Gboard `inline_composing="false"`
 *    so spaced Shuangpin preedit (`ni hk`, `bz j;`) renders cleanly in Gboard's top composing strip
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
 *    one-handed mode, customizable toolbar (`toolbarOrder`), Gboard text-editing cursor/selection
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
        const val PREFS_NAME = "nexime_ime_prefs"
        const val PREF_SCHEMA_ID = "schema_id"
        const val PREF_TYPO_TOLERANT = "typo_tolerant"
        const val PREF_HAPTIC_ENABLED = "haptic_enabled"
        const val PREF_SHOW_NUMBER_ROW = "show_number_row"
        const val PREF_SHOW_SHUANGPIN_HINTS = "show_shuangpin_hints"
        const val PREF_INLINE_COMPOSING = "inline_composing"
        const val PREF_THEME_MODE = "theme_mode"
        const val PREF_MODEL_EPOCH = "model_epoch"
        const val PREF_BOTTOM_PADDING_DP = "bottom_padding_dp"
        const val PREF_RESPECT_NAV_BAR_INSET = "respect_nav_bar_inset"
        const val PREF_KEYBOARD_HEIGHT_PERCENT = "keyboard_height_percent"
        const val PREF_KEYBOARD_WIDTH_PERCENT = "keyboard_width_percent"
        const val PREF_KEYBOARD_OFFSET_X_DP = "keyboard_offset_x_dp"
        const val PREF_ONE_HANDED_MODE = "one_handed_mode"
        const val PREF_TOOLBAR_ORDER = "toolbar_order"
        const val PREF_USER_DICT_EPOCH = "user_dict_epoch"
        const val PREF_EXTERNAL_DICT_EPOCH = "external_dict_epoch"

        val DEFAULT_TOOLBAR_ORDER = listOf(
            "clipboard",
            "full_symbols",
            "text_edit",
            "resize",
            "settings"
        )

        fun parseToolbarOrder(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return DEFAULT_TOOLBAR_ORDER
            val parsed = raw
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            return parsed.ifEmpty { DEFAULT_TOOLBAR_ORDER }
        }

        private const val MAX_CTX_CHARS = 96
        private const val SHIFT_DOUBLE_TAP_MS = 350L
    }

    // Compose hosting owners for InputMethodService window
    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store

    private val savedStateController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val composeGenCounter = AtomicLong(0L)

    private var activeComposeView: ComposeView? = null
    private var pluginQueryJob: Job? = null
    private var clipboardSyncJob: Job? = null
    private var assetInitJob: Job? = null
    private var userUnlockedReceiver: BroadcastReceiver? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var engineBridge: NativeEngineBridge
    private lateinit var phaseZeroLexicon: AndroidPhaseZeroLexicon
    private lateinit var pluginBridge: QuickJsPluginBridge
    private lateinit var userDict: AndroidUserDict
    private lateinit var wubiAndEnglish: WubiAndEnglishEngine
    private lateinit var autocorrectAndNextWord: PhoneticAutocorrectAndNextWordEngine
    private lateinit var clipboardStore: AndroidClipboardStore

    // Observable Gboard Material 3 UI & preference state
    private var schemaId by mutableStateOf("microsoft")
    private var typoTolerant by mutableStateOf(true)
    private var hapticEnabled by mutableStateOf(true)
    private var showNumberRow by mutableStateOf(false)
    private var showShuangpinHints by mutableStateOf(false)
    private var inlineComposing by mutableStateOf(false)
    private var themeMode by mutableStateOf("system")
    private var bottomPaddingDp by mutableIntStateOf(8)
    private var respectNavBarInset by mutableStateOf(true)
    private var keyboardHeightPercent by mutableIntStateOf(100)
    private var keyboardWidthPercent by mutableIntStateOf(100)
    private var keyboardOffsetXDp by mutableIntStateOf(0)
    private var oneHandedMode by mutableStateOf("off")
    private var selectionLockActive by mutableStateOf(false)
    private var toolbarOrder by mutableStateOf(DEFAULT_TOOLBAR_ORDER)

    private var currentLayer by mutableStateOf(GboardLayer.PRIME)
    private var overlayPanel by mutableStateOf(GboardOverlayPanel.NONE)
    private var englishMode by mutableStateOf(false)
    private var userPreferredEnglishMode: Boolean = false
    private var shiftState by mutableStateOf(GboardShiftState.OFF)
    private var lastShiftTapElapsedMs: Long = 0L
    private var editorAction by mutableStateOf(GboardEditorAction.ENTER)
    private var inputMode by mutableStateOf(GboardInputMode.NORMAL)
    private var incognitoNoPersonalizedLearning: Boolean = false
    private var moreCandidatesExpanded by mutableStateOf(false)
    private var singleCharFilter by mutableStateOf(false)

    private var rawInput by mutableStateOf("")
    private var currentExpanded by mutableStateOf(
        ShuangpinDecoder.expandInputBySchema("", "microsoft")
    )
    private var candidates by mutableStateOf<List<RichCandidate>>(emptyList())
    private var highlightedIndex by mutableIntStateOf(0)
    private var lastNeuralLatencyMs by mutableStateOf<Int?>(null)
    private var clipboardItems by mutableStateOf<List<ClipboardClipItem>>(emptyList())
    private var clipboardSuggestion by mutableStateOf<ClipboardClipItem?>(null)

    // Progressive partial commit, inline composing tracking, bigram next-word & 96-char context state
    private var rollingCtx: String = ""
    private var partialPrefixText: String = ""
    private val partialSyllables = ArrayList<String>()
    private var partialIneligibleForUserDict: Boolean = false
    private var quoteDoubleOpen = true
    private var hadInlineComposingInEditor = false
    private var hadEnglishComposingInEditor = false
    private var lastEnglishWord: String = ""
    private var lastCommittedChineseWord: String = ""
    private var showingNextWordPredictions: Boolean = false

    private val isEnglishAutocompleteActive: Boolean
        get() = englishMode && inputMode == GboardInputMode.NORMAL

    private fun isUserUnlocked(): Boolean {
        return runCatching {
            getSystemService(UserManager::class.java)?.isUserUnlocked != false
        }.getOrDefault(true)
    }

    private fun activeStorageContext(): Context {
        return if (isUserUnlocked()) this else createDeviceProtectedStorageContext()
    }

    private fun moveLifecycleTo(target: Lifecycle.State) {
        val current = lifecycleRegistry.currentState
        if (current == Lifecycle.State.DESTROYED || current == target) return
        if (current == Lifecycle.State.INITIALIZED && target != Lifecycle.State.CREATED) return
        lifecycleRegistry.currentState = target
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        reloadPreferences(sp)
        if (key == PREF_MODEL_EPOCH && ::engineBridge.isInitialized) {
            initNativeEngine(activeStorageContext())
        }
        if (key == PREF_USER_DICT_EPOCH && ::userDict.isInitialized) {
            runCatching { userDict.clearAll() }
            reopenUserAndLexiconHelpers(activeStorageContext())
        }
        if (key == PREF_EXTERNAL_DICT_EPOCH) {
            reopenUserAndLexiconHelpers(activeStorageContext())
        }
    }

    private fun reopenUserAndLexiconHelpers(storageCtx: Context = activeStorageContext()) {
        val modelsDir = File(storageCtx.filesDir, "models")
        val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
        val userDictFile = File(modelsDir, "user_dict.sqlite")
        if (::autocorrectAndNextWord.isInitialized) {
            runCatching { autocorrectAndNextWord.close() }
        }
        if (::wubiAndEnglish.isInitialized) {
            runCatching { wubiAndEnglish.close() }
        }
        if (::userDict.isInitialized) {
            runCatching { userDict.close() }
        }
        userDict = AndroidUserDict(userDictFile)
        wubiAndEnglish = WubiAndEnglishEngine(sqliteFile, userDictFile)
        autocorrectAndNextWord = PhoneticAutocorrectAndNextWordEngine(sqliteFile, userDictFile)
        if (rawInput.isNotEmpty()) {
            if (isEnglishAutocompleteActive) {
                updateEnglishComposing()
            } else if (::phaseZeroLexicon.isInitialized) {
                runTranslationPipeline()
            }
        }
    }

    private fun dismissNextWordPredictions() {
        if (showingNextWordPredictions || (rawInput.isEmpty() && candidates.isNotEmpty())) {
            showingNextWordPredictions = false
            if (rawInput.isEmpty()) {
                candidates = emptyList()
                highlightedIndex = 0
                moreCandidatesExpanded = false
                singleCharFilter = false
            }
        }
    }

    private fun refreshClipboardState(syncSystem: Boolean = true) {
        if (!::clipboardStore.isInitialized) return
        val shouldSync = syncSystem && inputMode != GboardInputMode.PASSWORD
        clipboardItems = if (shouldSync) {
            clipboardStore.syncSystemClipboardNow()
        } else {
            clipboardStore.getClips()
        }
        clipboardSuggestion = if (inputMode == GboardInputMode.PASSWORD) {
            null
        } else {
            clipboardStore.getRecentSuggestion()
        }
    }

    private fun applySelectedSchemaId(requestedSchemaId: String) {
        val nextSchema = if (ShuangpinDecoder.SCHEMAS.containsKey(requestedSchemaId)) {
            requestedSchemaId
        } else {
            "microsoft"
        }
        if (::prefs.isInitialized) {
            prefs.edit().putString(PREF_SCHEMA_ID, nextSchema).apply()
        }
        schemaId = nextSchema
        if (englishMode && inputMode == GboardInputMode.NORMAL) {
            englishMode = false
            userPreferredEnglishMode = false
        }
        shiftState = GboardShiftState.OFF
        lastShiftTapElapsedMs = 0L
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        overlayPanel = GboardOverlayPanel.NONE
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }

    private val keyboardCallbacks = object : GboardKeyboardCallbacks {
        override fun onKeyPressHaptic() {
            performKeyPressHaptic()
        }

        override fun onPrimaryChar(ch: Char) {
            handleSoftKeyChar(ch)
        }

        override fun onSecondarySymbol(text: String) {
            if (text.isEmpty()) return
            if (text == "[" && rawInput.isNotEmpty() && !englishMode) {
                val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
                if (!isWubi && !rawInput.contains("[")) {
                    rawInput += "["
                    runTranslationPipeline()
                }
                return
            }
            val resolved = if (!englishMode && text == "\"") {
                nextChineseDoubleQuote()
            } else {
                text
            }
            if (rawInput.isNotEmpty()) {
                flushComposeAndCommitPunctuation(resolved)
            } else {
                dismissNextWordPredictions()
                lastCommittedChineseWord = ""
                lastEnglishWord = ""
                safeCommitText(resolved)
                appendCommittedContext(resolved)
            }
        }

        override fun onCommitSymbolText(text: String) {
            if (text.isEmpty()) return
            if (rawInput.isNotEmpty()) {
                flushComposeAndCommitPunctuation(text)
            } else {
                dismissNextWordPredictions()
                lastCommittedChineseWord = ""
                lastEnglishWord = ""
                safeCommitText(text)
                appendCommittedContext(text)
                if (moreCandidatesExpanded) {
                    moreCandidatesExpanded = false
                    singleCharFilter = false
                }
            }
        }

        override fun onBackspaceTap() {
            handleBackspace()
        }

        override fun onClearComposing() {
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        }

        override fun onSpaceTap() {
            handleSpaceKey()
        }

        override fun onSpaceCursorMove(deltaSteps: Int) {
            if (deltaSteps == 0) return
            // When actively composing with candidates, horizontal scrub highlights candidates left/right
            if (rawInput.isNotEmpty() && candidates.isNotEmpty()) {
                highlightedIndex = (highlightedIndex + deltaSteps).coerceIn(0, candidates.lastIndex)
                return
            }
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            val keyCode = if (deltaSteps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            repeat(min(abs(deltaSteps), 6)) {
                onCursorDpad(keyCode)
            }
        }

        override fun onEnterTap() {
            handleEnterKey()
        }

        override fun onShiftTap() {
            handleShiftTap()
        }

        override fun onToggleLanguage() {
            dismissNextWordPredictions()
            if (rawInput.isNotEmpty()) {
                commitRawBuffer()
            } else {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            }
            lastEnglishWord = ""
            lastCommittedChineseWord = ""
            val nextEnglish = !englishMode
            englishMode = nextEnglish
            if (inputMode == GboardInputMode.NORMAL) {
                userPreferredEnglishMode = nextEnglish
            }
            shiftState = GboardShiftState.OFF
            lastShiftTapElapsedMs = 0L
            moreCandidatesExpanded = false
            singleCharFilter = false
            overlayPanel = GboardOverlayPanel.NONE
            if (currentLayer != GboardLayer.PRIME) {
                currentLayer = GboardLayer.PRIME
            }
        }

        override fun onLongPressLanguagePicker() {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showInputMethodPicker()
        }

        override fun onSwitchLayer(layer: GboardLayer) {
            if (rawInput.isEmpty()) {
                dismissNextWordPredictions()
            }
            currentLayer = layer
            overlayPanel = GboardOverlayPanel.NONE
            moreCandidatesExpanded = false
            singleCharFilter = false
            if (layer != GboardLayer.PRIME && shiftState == GboardShiftState.ONCE) {
                shiftState = GboardShiftState.OFF
                lastShiftTapElapsedMs = 0L
            }
        }

        override fun onCandidateTap(index: Int, candidate: RichCandidate) {
            commitCandidate(candidate)
        }

        override fun onCandidateLongPress(index: Int, candidate: RichCandidate) {
            if (englishMode || showingNextWordPredictions || !::userDict.isInitialized) return
            var removed = userDict.deleteWord(currentExpanded.cleanPinyin, candidate.text)
            if (!removed) {
                val consumed = candidate.consumedSyllables
                if (consumed != null && consumed in 1 until currentExpanded.syllables.size) {
                    val prefixPy = currentExpanded.syllables.take(consumed).joinToString("")
                    removed = userDict.deleteWord(prefixPy, candidate.text)
                }
            }
            if (removed) {
                Toast.makeText(
                    this@NeximeInputMethodService,
                    "已从个人词典移除：${candidate.text}",
                    Toast.LENGTH_SHORT
                ).show()
                runTranslationPipeline()
            }
        }

        override fun onToggleMoreCandidates() {
            if (candidates.isEmpty() && !moreCandidatesExpanded) return
            moreCandidatesExpanded = !moreCandidatesExpanded
            if (moreCandidatesExpanded) {
                overlayPanel = GboardOverlayPanel.NONE
            } else {
                singleCharFilter = false
            }
        }

        override fun onToggleSingleCharFilter() {
            singleCharFilter = !singleCharFilter
        }

        override fun onOpenSettings() {
            overlayPanel = GboardOverlayPanel.NONE
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            val intent = Intent(this@NeximeInputMethodService, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(intent) }
        }

        override fun onToggleNumberRow() {
            val next = !showNumberRow
            showNumberRow = next
            if (::prefs.isInitialized) {
                prefs.edit().putBoolean(PREF_SHOW_NUMBER_ROW, next).apply()
            }
        }

        override fun onToggleShuangpinHints() {
            val next = !showShuangpinHints
            showShuangpinHints = next
            if (::prefs.isInitialized) {
                prefs.edit().putBoolean(PREF_SHOW_SHUANGPIN_HINTS, next).apply()
            }
        }

        override fun onCycleThemeMode() {
            val next = when (themeMode) {
                "system" -> "dark"
                "dark" -> "light"
                else -> "system"
            }
            themeMode = next
            if (::prefs.isInitialized) {
                prefs.edit().putString(PREF_THEME_MODE, next).apply()
            }
        }

        override fun onTriggerAuxOrSlash() {
            if (englishMode) {
                if (rawInput.isNotEmpty()) {
                    flushComposeAndCommitPunctuation("/")
                } else {
                    dismissNextWordPredictions()
                    lastEnglishWord = ""
                    safeCommitText("/")
                    appendCommittedContext("/")
                }
                return
            }
            val schema = ShuangpinDecoder.getSchema(schemaId)
            if (rawInput.isNotEmpty() && schema.type != SchemaType.WUBI && !rawInput.contains("[")) {
                rawInput += "["
                runTranslationPipeline()
            } else if (rawInput.isEmpty()) {
                dismissNextWordPredictions()
                rawInput = "/"
                runTranslationPipeline()
            }
        }

        override fun onHideKeyboard() {
            dismissNextWordPredictions()
            overlayPanel = GboardOverlayPanel.NONE
            moreCandidatesExpanded = false
            singleCharFilter = false
            requestHideSelf(0)
        }

        override fun onSetOverlayPanel(panel: GboardOverlayPanel) {
            if (panel == GboardOverlayPanel.NONE) {
                selectionLockActive = false
                overlayPanel = GboardOverlayPanel.NONE
                return
            }
            val next = if (overlayPanel == panel) GboardOverlayPanel.NONE else panel
            if (overlayPanel == GboardOverlayPanel.TEXT_EDIT && next != GboardOverlayPanel.TEXT_EDIT) {
                selectionLockActive = false
            }
            if (next != GboardOverlayPanel.NONE) {
                if (rawInput.isEmpty()) {
                    dismissNextWordPredictions()
                }
                moreCandidatesExpanded = false
                singleCharFilter = false
                if (next == GboardOverlayPanel.CLIPBOARD && ::clipboardStore.isInitialized) {
                    clipboardItems = clipboardStore.syncSystemClipboardNow()
                    clipboardSuggestion = if (inputMode == GboardInputMode.PASSWORD) {
                        null
                    } else {
                        clipboardStore.getRecentSuggestion()
                    }
                }
            }
            overlayPanel = next
        }

        override fun onUpdateBottomPaddingDp(dp: Int) {
            val clamped = dp.coerceIn(0, 96)
            if (clamped != bottomPaddingDp) {
                bottomPaddingDp = clamped
                if (::prefs.isInitialized) {
                    prefs.edit().putInt(PREF_BOTTOM_PADDING_DP, clamped).apply()
                }
            }
        }

        override fun onToggleRespectNavBarInset() {
            val next = !respectNavBarInset
            respectNavBarInset = next
            if (::prefs.isInitialized) {
                prefs.edit().putBoolean(PREF_RESPECT_NAV_BAR_INSET, next).apply()
            }
        }

        override fun onUpdateKeyboardHeightPercent(percent: Int) {
            val clamped = percent.coerceIn(75, 130)
            if (clamped != keyboardHeightPercent) {
                keyboardHeightPercent = clamped
                if (::prefs.isInitialized) {
                    prefs.edit().putInt(PREF_KEYBOARD_HEIGHT_PERCENT, clamped).apply()
                }
            }
        }

        override fun onUpdateKeyboardWidthPercent(percent: Int) {
            val clamped = percent.coerceIn(72, 100)
            if (clamped != keyboardWidthPercent) {
                keyboardWidthPercent = clamped
                if (::prefs.isInitialized) {
                    prefs.edit().putInt(PREF_KEYBOARD_WIDTH_PERCENT, clamped).apply()
                }
            }
        }

        override fun onUpdateKeyboardOffsetXDp(offsetDp: Int) {
            val clamped = offsetDp.coerceIn(-80, 80)
            if (clamped != keyboardOffsetXDp) {
                keyboardOffsetXDp = clamped
                if (::prefs.isInitialized) {
                    prefs.edit().putInt(PREF_KEYBOARD_OFFSET_X_DP, clamped).apply()
                }
            }
        }

        override fun onResetKeyboardDimensions() {
            bottomPaddingDp = 8
            respectNavBarInset = true
            keyboardHeightPercent = 100
            keyboardWidthPercent = 100
            keyboardOffsetXDp = 0
            if (::prefs.isInitialized) {
                prefs.edit()
                    .putInt(PREF_BOTTOM_PADDING_DP, 8)
                    .putBoolean(PREF_RESPECT_NAV_BAR_INSET, true)
                    .putInt(PREF_KEYBOARD_HEIGHT_PERCENT, 100)
                    .putInt(PREF_KEYBOARD_WIDTH_PERCENT, 100)
                    .putInt(PREF_KEYBOARD_OFFSET_X_DP, 0)
                    .apply()
            }
        }

        override fun onSetOneHandedMode(mode: String) {
            val normalized = if (mode == "left" || mode == "right") mode else "off"
            if (normalized != oneHandedMode) {
                oneHandedMode = normalized
                if (::prefs.isInitialized) {
                    prefs.edit().putString(PREF_ONE_HANDED_MODE, normalized).apply()
                }
            }
        }

        override fun onUpdateToolbarOrder(order: List<String>) {
            val normalized = parseToolbarOrder(order.joinToString(","))
            if (normalized != toolbarOrder) {
                toolbarOrder = normalized
                if (::prefs.isInitialized) {
                    prefs.edit().putString(PREF_TOOLBAR_ORDER, normalized.joinToString(",")).apply()
                }
            }
        }

        override fun onToggleSelectionLock() {
            selectionLockActive = !selectionLockActive
        }

        override fun onCursorDpad(keyCode: Int) {
            dismissNextWordPredictions()
            if (rawInput.isNotEmpty()) {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            }
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            if (selectionLockActive) {
                val ic = currentInputConnection ?: return
                val now = SystemClock.uptimeMillis()
                runCatching {
                    ic.sendKeyEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_SHIFT_ON)
                    )
                    ic.sendKeyEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_SHIFT_ON)
                    )
                }
            } else {
                runCatching { sendDownUpKeyEvents(keyCode) }
            }
        }

        override fun onTextContextAction(action: String) {
            dismissNextWordPredictions()
            if (rawInput.isNotEmpty()) {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            }
            when (action) {
                "select_all" -> {
                    runCatching {
                        currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
                    }
                }
                "copy" -> {
                    runCatching {
                        currentInputConnection?.performContextMenuAction(android.R.id.copy)
                    }
                    selectionLockActive = false
                    clipboardSyncJob?.cancel()
                    clipboardSyncJob = mainScope.launch {
                        delay(120L)
                        if (isInputViewShown) {
                            refreshClipboardState(syncSystem = inputMode != GboardInputMode.PASSWORD)
                        }
                    }
                }
                "cut" -> {
                    runCatching {
                        currentInputConnection?.performContextMenuAction(android.R.id.cut)
                    }
                    selectionLockActive = false
                    lastCommittedChineseWord = ""
                    lastEnglishWord = ""
                    rollingCtx = ""
                    clipboardSyncJob?.cancel()
                    clipboardSyncJob = mainScope.launch {
                        delay(120L)
                        if (isInputViewShown) {
                            refreshClipboardState(syncSystem = inputMode != GboardInputMode.PASSWORD)
                        }
                    }
                }
                "paste" -> {
                    val ic = currentInputConnection ?: return
                    selectionLockActive = false
                    lastCommittedChineseWord = ""
                    lastEnglishWord = ""

                    // IMPORTANT: If the system clipboard currently holds an image/screenshot URI clip,
                    // NEVER blindly call EditText.performContextMenuAction(android.R.id.paste) first,
                    // because plain TextViews coerce URI clips into ugly literal "content://..." text!
                    // Instead, route directly through Gboard-compatible InputConnectionCompat.commitContent.
                    if (::clipboardStore.isInitialized && clipboardStore.isSystemPrimaryClipImage()) {
                        clipboardSyncJob?.cancel()
                        clipboardSyncJob = mainScope.launch {
                            clipboardItems = clipboardStore.syncSystemClipboardNow()
                            var imgClip = clipboardItems.firstOrNull { it.isImage }
                            if (imgClip == null) {
                                // Wait briefly if async PFD copy just started
                                repeat(4) {
                                    delay(45L)
                                    clipboardItems = clipboardStore.getClips()
                                    imgClip = clipboardItems.firstOrNull { it.isImage }
                                    if (imgClip != null) return@repeat
                                }
                            }
                            val targetImg = imgClip
                            if (targetImg != null && !targetImg.imagePath.isNullOrEmpty() && !targetImg.mimeType.isNullOrEmpty()) {
                                commitImageFileToEditor(
                                    rawFile = File(targetImg.imagePath),
                                    rawMime = targetImg.mimeType,
                                    label = targetImg.text.ifEmpty { "图片" }
                                )
                                clipboardStore.dismissSuggestion(targetImg.id)
                                refreshClipboardState(syncSystem = false)
                                overlayPanel = GboardOverlayPanel.NONE
                            } else {
                                runCatching { ic.performContextMenuAction(android.R.id.paste) }
                            }
                        }
                        return
                    }

                    val handled = runCatching {
                        ic.performContextMenuAction(android.R.id.paste)
                    }.getOrDefault(false)
                    if (!handled && ::clipboardStore.isInitialized) {
                        clipboardItems = clipboardStore.syncSystemClipboardNow()
                        val newest = clipboardItems.firstOrNull()
                        if (newest != null && newest.isImage && !newest.imagePath.isNullOrEmpty() && !newest.mimeType.isNullOrEmpty()) {
                            commitImageFileToEditor(
                                rawFile = File(newest.imagePath),
                                rawMime = newest.mimeType,
                                label = newest.text.ifEmpty { "图片" }
                            )
                        } else {
                            val fallbackText = newest?.takeIf { !it.isImage }?.text
                            if (!fallbackText.isNullOrEmpty()) {
                                runCatching { ic.commitText(fallbackText, 1) }
                                appendCommittedContext(fallbackText)
                            }
                        }
                    }
                }
            }
        }

        override fun onSelectSchemaId(schemaId: String) {
            applySelectedSchemaId(schemaId)
        }

        override fun onCommitClipboardClip(clip: ClipboardClipItem) {
            dismissNextWordPredictions()
            if (rawInput.isNotEmpty()) {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            }
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            if (clip.isImage && !clip.imagePath.isNullOrEmpty() && !clip.mimeType.isNullOrEmpty()) {
                commitImageFileToEditor(
                    rawFile = File(clip.imagePath),
                    rawMime = clip.mimeType,
                    label = clip.text.ifEmpty { "图片" }
                )
            } else if (clip.text.isNotEmpty()) {
                safeCommitText(clip.text)
                appendCommittedContext(clip.text)
            }
            if (::clipboardStore.isInitialized) {
                clipboardStore.dismissSuggestion(clip.id)
                refreshClipboardState(syncSystem = false)
            }
            overlayPanel = GboardOverlayPanel.NONE
        }

        override fun onAddPinnedClip(text: String) {
            if (!::clipboardStore.isInitialized) return
            if (text == "__PIN_SYSTEM_CLIP__") {
                val pinnedOk = clipboardStore.pinSystemClipboardNow()
                refreshClipboardState(syncSystem = false)
                Toast.makeText(
                    this@NeximeInputMethodService,
                    if (pinnedOk) "已收藏当前系统剪贴板内容" else "系统剪贴板暂无可收藏内容",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            val candidateText = if (text.isNotBlank()) {
                text
            } else {
                if (inputMode == GboardInputMode.PASSWORD) {
                    ""
                } else {
                    runCatching {
                        currentInputConnection?.getSelectedText(0)?.toString().orEmpty()
                    }.getOrDefault("")
                }
            }
            if (candidateText.isNotBlank()) {
                val added = clipboardStore.addPinnedClip(candidateText)
                refreshClipboardState(syncSystem = false)
                if (added) {
                    Toast.makeText(
                        this@NeximeInputMethodService,
                        "已固定到剪贴板",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                Toast.makeText(
                    this@NeximeInputMethodService,
                    "请先在输入框中选中文字以固定",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        override fun onDismissClipboardSuggestion(clipId: String) {
            if (!::clipboardStore.isInitialized) return
            clipboardStore.dismissSuggestion(clipId)
            refreshClipboardState(syncSystem = false)
        }

        override fun onTogglePinClipboardClip(clipId: String) {
            if (!::clipboardStore.isInitialized) return
            clipboardStore.togglePin(clipId)
            refreshClipboardState(syncSystem = false)
        }

        override fun onDeleteClipboardClip(clipId: String) {
            if (!::clipboardStore.isInitialized) return
            clipboardStore.deleteClip(clipId)
            refreshClipboardState(syncSystem = false)
        }

        override fun onClearUnpinnedClips() {
            if (!::clipboardStore.isInitialized) return
            clipboardStore.clearUnpinned()
            refreshClipboardState(syncSystem = false)
        }
    }

    private fun safeCommitText(text: String) {
        val ic = currentInputConnection ?: return
        runCatching { ic.commitText(text, 1) }
    }

    private fun initNativeEngine(storageCtx: Context = activeStorageContext()) {
        if (!::engineBridge.isInitialized || !isUserUnlocked()) return
        val modelsDir = File(storageCtx.filesDir, "models")
        val ggufFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
        val typoGraphFile = File(modelsDir, "typo_graph.json")
        val cpuThreads = if (Runtime.getRuntime().availableProcessors() >= 8) 4 else 3
        engineBridge.initialize(
            NativeEngineConfig(
                modelPath = ggufFile.absolutePath,
                lexiconPath = sqliteFile.absolutePath,
                typoGraphPath = typoGraphFile.absolutePath,
                nThreads = cpuThreads,
                nGpuLayers = 0,
                numBeams = 4,
                nCtx = 320,
                idleSleepSec = 90,
                lazyLoad = true,
                debounceMs = 220L
            )
        )
    }

    private fun initializeStorageBackedComponents(storageCtx: Context) {
        val modelsDir = File(storageCtx.filesDir, "models")
        val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
        val singleCharsFile = File(modelsDir, "single_chars.json")
        val customPhrasesFile = File(modelsDir, "custom_phrases.json")
        val userDictFile = File(modelsDir, "user_dict.sqlite")

        if (::clipboardStore.isInitialized) runCatching { clipboardStore.close() }
        if (::autocorrectAndNextWord.isInitialized) runCatching { autocorrectAndNextWord.close() }
        if (::wubiAndEnglish.isInitialized) runCatching { wubiAndEnglish.close() }
        if (::userDict.isInitialized) runCatching { userDict.close() }
        if (::phaseZeroLexicon.isInitialized) runCatching { phaseZeroLexicon.close() }

        phaseZeroLexicon = AndroidPhaseZeroLexicon(
            sqliteFile = sqliteFile,
            singleCharsFile = singleCharsFile,
            customPhrasesFile = customPhrasesFile
        )
        userDict = AndroidUserDict(userDictFile)
        wubiAndEnglish = WubiAndEnglishEngine(sqliteFile, userDictFile)
        autocorrectAndNextWord = PhoneticAutocorrectAndNextWordEngine(sqliteFile, userDictFile)
        clipboardStore = AndroidClipboardStore(
            context = this,
            storageFile = File(modelsDir, "clipboard_history.json")
        ) { clips, suggestion ->
            mainScope.launch {
                clipboardItems = clips
                clipboardSuggestion = if (inputMode == GboardInputMode.PASSWORD) null else suggestion
            }
        }
        refreshClipboardState(syncSystem = false)

        if (!isUserUnlocked()) return

        // Extract bundled assets asynchronously on Dispatchers.IO so Main/UI thread never blocks
        assetInitJob?.cancel()
        assetInitJob = mainScope.launch {
            val hadAssetsBefore = withContext(Dispatchers.IO) {
                val stamp = File(modelsDir, ".dict_bundle_v4")
                val preExisting = stamp.exists() &&
                    sqliteFile.exists() &&
                    sqliteFile.length() >= 1_000_000L &&
                    singleCharsFile.exists() &&
                    customPhrasesFile.exists()
                NeximeAssetInstaller.ensureBundledAssetsExtracted(storageCtx)
                preExisting
            }
            if (!hadAssetsBefore) {
                val prevLex = if (::phaseZeroLexicon.isInitialized) phaseZeroLexicon else null
                phaseZeroLexicon = AndroidPhaseZeroLexicon(
                    sqliteFile = sqliteFile,
                    singleCharsFile = singleCharsFile,
                    customPhrasesFile = customPhrasesFile
                )
                prevLex?.let { runCatching { it.close() } }
                reopenUserAndLexiconHelpers(storageCtx)
            }
            initNativeEngine(storageCtx)
            if (rawInput.isNotEmpty() && !englishMode) {
                runTranslationPipeline()
            }
            // If this APK bundles Qwen3-0.6B GGUF inside assets/models/, extract asynchronously on IO thread
            NeximeAssetInstaller.ensureBundledGgufExtractedAsync(applicationContext) { extracted ->
                if (extracted) {
                    mainScope.launch {
                        if (::engineBridge.isInitialized && !engineBridge.isInitialized) {
                            initNativeEngine(activeStorageContext())
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        moveLifecycleTo(Lifecycle.State.CREATED)

        val unlocked = isUserUnlocked()
        val initialCtx = if (unlocked) this else createDeviceProtectedStorageContext()
        prefs = initialCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        reloadPreferences(prefs)

        engineBridge = NativeEngineBridge()
        pluginBridge = QuickJsPluginBridge(
            context = this,
            onCommitText = { text ->
                mainScope.launch { commitFinalText(text) }
            },
            onReplaceInput = { next ->
                mainScope.launch { replaceRawInput(next) }
            },
            onSelectSchema = { nextSchema ->
                mainScope.launch { applySelectedSchemaId(nextSchema) }
            }
        )

        initializeStorageBackedComponents(initialCtx)

        if (!unlocked) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED && isUserUnlocked()) {
                        unregisterUserUnlockedReceiver()
                        if (::prefs.isInitialized) {
                            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
                        }
                        prefs = this@NeximeInputMethodService.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        prefs.registerOnSharedPreferenceChangeListener(prefListener)
                        reloadPreferences(prefs)
                        initializeStorageBackedComponents(this@NeximeInputMethodService)
                    }
                }
            }
            userUnlockedReceiver = receiver
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(receiver, filter)
                }
            }
        }
    }

    private fun unregisterUserUnlockedReceiver() {
        val receiver = userUnlockedReceiver ?: return
        userUnlockedReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private fun reloadPreferences(sp: SharedPreferences) {
        val prevSchema = schemaId
        val prevTypo = typoTolerant
        val nextSchema = sp.getString(PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
        schemaId = if (ShuangpinDecoder.SCHEMAS.containsKey(nextSchema)) nextSchema else "microsoft"
        typoTolerant = sp.getBoolean(PREF_TYPO_TOLERANT, true)
        hapticEnabled = sp.getBoolean(PREF_HAPTIC_ENABLED, true)
        showNumberRow = sp.getBoolean(PREF_SHOW_NUMBER_ROW, false)
        showShuangpinHints = sp.getBoolean(PREF_SHOW_SHUANGPIN_HINTS, false)
        bottomPaddingDp = sp.getInt(PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 96)
        respectNavBarInset = sp.getBoolean(PREF_RESPECT_NAV_BAR_INSET, true)
        keyboardHeightPercent = sp.getInt(PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
        keyboardWidthPercent = sp.getInt(PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
        keyboardOffsetXDp = sp.getInt(PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
        val rawOneHanded = sp.getString(PREF_ONE_HANDED_MODE, "off") ?: "off"
        oneHandedMode = if (rawOneHanded == "left" || rawOneHanded == "right") rawOneHanded else "off"
        toolbarOrder = parseToolbarOrder(sp.getString(PREF_TOOLBAR_ORDER, null))

        val nextInline = sp.getBoolean(PREF_INLINE_COMPOSING, false)
        if (!englishMode) {
            if (inlineComposing && !nextInline && hadInlineComposingInEditor) {
                runCatching {
                    currentInputConnection?.setComposingText("", 1)
                    currentInputConnection?.finishComposingText()
                }
                hadInlineComposingInEditor = false
            } else if (!inlineComposing && nextInline && rawInput.isNotEmpty()) {
                val preedit = currentExpanded.inlinePreedit.ifEmpty { rawInput }
                runCatching { currentInputConnection?.setComposingText(preedit, 1) }
                hadInlineComposingInEditor = true
            }
        }
        inlineComposing = nextInline

        val rawTheme = sp.getString(PREF_THEME_MODE, "system") ?: "system"
        themeMode = if (rawTheme == "dark" || rawTheme == "light") rawTheme else "system"

        if (
            !englishMode &&
            (prevSchema != schemaId || prevTypo != typoTolerant) &&
            rawInput.isNotEmpty() &&
            ::phaseZeroLexicon.isInitialized
        ) {
            runTranslationPipeline()
        }
    }

    override fun onCreateInputView(): View {
        activeComposeView?.disposeComposition()
        activeComposeView = null

        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeViewModelStoreOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }

        return ComposeView(this).apply {
            activeComposeView = this
            setViewTreeLifecycleOwner(this@NeximeInputMethodService)
            setViewTreeViewModelStoreOwner(this@NeximeInputMethodService)
            setViewTreeSavedStateRegistryOwner(this@NeximeInputMethodService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val schema = ShuangpinDecoder.getSchema(schemaId)
                val composingPreedit = if (rawInput.isNotEmpty() && !englishMode) {
                    currentExpanded.inlinePreedit.ifEmpty { rawInput }
                } else {
                    ""
                }
                val uiState = GboardUiState(
                    schema = schema,
                    layer = currentLayer,
                    overlayPanel = overlayPanel,
                    englishMode = englishMode,
                    shiftState = shiftState,
                    editorAction = editorAction,
                    inputMode = inputMode,
                    themeMode = themeMode,
                    bottomPaddingDp = bottomPaddingDp,
                    respectNavBarInset = respectNavBarInset,
                    keyboardHeightPercent = keyboardHeightPercent,
                    keyboardWidthPercent = keyboardWidthPercent,
                    keyboardOffsetXDp = keyboardOffsetXDp,
                    oneHandedMode = oneHandedMode,
                    selectionLockActive = selectionLockActive,
                    toolbarOrder = toolbarOrder,
                    showNumberRow = showNumberRow,
                    showShuangpinHints = showShuangpinHints,
                    inlineComposing = inlineComposing,
                    moreCandidatesExpanded = moreCandidatesExpanded,
                    singleCharFilter = singleCharFilter,
                    rawInput = rawInput,
                    composingPreedit = composingPreedit,
                    candidates = candidates,
                    highlightedIndex = highlightedIndex,
                    neuralLatencyMs = lastNeuralLatencyMs,
                    clipboardItems = clipboardItems,
                    clipboardSuggestion = clipboardSuggestion
                )
                GboardImeRoot(
                    state = uiState,
                    callbacks = keyboardCallbacks
                )
            }
        }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            moveLifecycleTo(Lifecycle.State.RESUMED)
        }
        // Android 10–16 grants IME window focus to read ClipboardManager.primaryClip here
        if (inputMode != GboardInputMode.PASSWORD) {
            refreshClipboardState(syncSystem = true)
            clipboardSyncJob?.cancel()
            clipboardSyncJob = mainScope.launch {
                delay(80L)
                if (isInputViewShown && inputMode != GboardInputMode.PASSWORD) {
                    refreshClipboardState(syncSystem = true)
                }
            }
        } else {
            clipboardSuggestion = null
        }
    }

    override fun onWindowHidden() {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        overlayPanel = GboardOverlayPanel.NONE
        selectionLockActive = false
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            moveLifecycleTo(Lifecycle.State.CREATED)
        }
        if (::engineBridge.isInitialized) {
            engineBridge.hibernate(reason = "onWindowHidden")
        }
        super.onWindowHidden()
    }

    private fun applyEditorInfoState(info: EditorInfo?, restarting: Boolean) {
        val inputType = info?.inputType ?: InputType.TYPE_CLASS_TEXT
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val imeOptions = info?.imeOptions ?: 0

        val isDigitField = inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME

        currentLayer = if (isDigitField) GboardLayer.DIGIT else GboardLayer.PRIME
        overlayPanel = GboardOverlayPanel.NONE
        selectionLockActive = false

        val detectedMode = when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> when (variation) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> GboardInputMode.PASSWORD
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> GboardInputMode.EMAIL
                InputType.TYPE_TEXT_VARIATION_URI -> GboardInputMode.URI
                else -> GboardInputMode.NORMAL
            }
            InputType.TYPE_CLASS_NUMBER -> {
                if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                    GboardInputMode.PASSWORD
                } else {
                    GboardInputMode.NORMAL
                }
            }
            else -> GboardInputMode.NORMAL
        }
        inputMode = detectedMode
        incognitoNoPersonalizedLearning =
            (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0

        if (!restarting || detectedMode == GboardInputMode.PASSWORD) {
            rollingCtx = ""
        }
        if (detectedMode == GboardInputMode.PASSWORD) {
            clipboardSuggestion = null
        }

        englishMode = when (detectedMode) {
            GboardInputMode.PASSWORD,
            GboardInputMode.EMAIL,
            GboardInputMode.URI -> true
            GboardInputMode.NORMAL -> userPreferredEnglishMode
        }

        editorAction = resolveEditorAction(info)
        shiftState = GboardShiftState.OFF
        lastShiftTapElapsedMs = 0L
        quoteDoubleOpen = true
        moreCandidatesExpanded = false
        singleCharFilter = false
        hadInlineComposingInEditor = false
        hadEnglishComposingInEditor = false
        lastEnglishWord = ""
        lastCommittedChineseWord = ""
        showingNextWordPredictions = false
        clearComposeState(finishComposingInEditor = false)
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        applyEditorInfoState(info, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            moveLifecycleTo(Lifecycle.State.RESUMED)
        }
        applyEditorInfoState(info, restarting)
        refreshClipboardState(syncSystem = isInputViewShown && inputMode != GboardInputMode.PASSWORD)
    }

    private fun resolveEditorAction(info: EditorInfo?): GboardEditorAction {
        val imeOptions = info?.imeOptions ?: return GboardEditorAction.ENTER
        if ((imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
            return GboardEditorAction.ENTER
        }
        return when (imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> GboardEditorAction.SEARCH
            EditorInfo.IME_ACTION_SEND -> GboardEditorAction.SEND
            EditorInfo.IME_ACTION_NEXT -> GboardEditorAction.NEXT
            EditorInfo.IME_ACTION_GO -> GboardEditorAction.GO
            EditorInfo.IME_ACTION_DONE -> GboardEditorAction.DONE
            else -> GboardEditorAction.ENTER
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        overlayPanel = GboardOverlayPanel.NONE
        selectionLockActive = false
        lastEnglishWord = ""
        lastCommittedChineseWord = ""
        showingNextWordPredictions = false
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
        rollingCtx = ""
        lastEnglishWord = ""
        lastCommittedChineseWord = ""
        showingNextWordPredictions = false
        clearComposeState(finishComposingInEditor = false)
        super.onFinishInput()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::engineBridge.isInitialized) {
            engineBridge.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        unregisterUserUnlockedReceiver()
        if (::prefs.isInitialized) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        }
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        pluginQueryJob?.cancel()
        pluginQueryJob = null
        assetInitJob?.cancel()
        assetInitJob = null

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
        if (::clipboardStore.isInitialized) runCatching { clipboardStore.close() }
        if (::autocorrectAndNextWord.isInitialized) runCatching { autocorrectAndNextWord.close() }
        if (::wubiAndEnglish.isInitialized) runCatching { wubiAndEnglish.close() }
        if (::userDict.isInitialized) runCatching { userDict.close() }
        if (::pluginBridge.isInitialized) runCatching { pluginBridge.close() }
        if (::phaseZeroLexicon.isInitialized) runCatching { phaseZeroLexicon.close() }
        if (::engineBridge.isInitialized) runCatching { engineBridge.close() }
        super.onDestroy()
    }

    // =========================================================================
    // 96-Char Context, Shift/CapsLock & Composing Pipeline (Desktop + Gboard Parity)
    // =========================================================================

    private fun handleShiftTap() {
        val now = SystemClock.elapsedRealtime()
        when (shiftState) {
            GboardShiftState.OFF -> {
                shiftState = GboardShiftState.ONCE
                lastShiftTapElapsedMs = now
            }
            GboardShiftState.ONCE -> {
                shiftState = if (now - lastShiftTapElapsedMs <= SHIFT_DOUBLE_TAP_MS) {
                    GboardShiftState.CAPS_LOCK
                } else {
                    GboardShiftState.OFF
                }
                lastShiftTapElapsedMs = 0L
            }
            GboardShiftState.CAPS_LOCK -> {
                shiftState = GboardShiftState.OFF
                lastShiftTapElapsedMs = 0L
            }
        }
    }

    private fun consumeOneShotShiftIfNeeded() {
        if (shiftState == GboardShiftState.ONCE) {
            shiftState = GboardShiftState.OFF
            lastShiftTapElapsedMs = 0L
        }
    }

    /**
     * Strips unpaired UTF-16 surrogates (e.g. when `getTextBeforeCursor(96, 0)` splits a
     * leading supplementary emoji or CJK Extension B–I character in half).
     */
    private fun sanitizeUtf16Surrogates(s: String): String {
        if (s.isEmpty()) return s
        var hasBrokenSurrogate = false
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                    i += 2
                    continue
                } else {
                    hasBrokenSurrogate = true
                    break
                }
            } else if (ch.isLowSurrogate()) {
                hasBrokenSurrogate = true
                break
            }
            i++
        }
        if (!hasBrokenSurrogate) return s

        val sb = StringBuilder(s.length)
        var idx = 0
        while (idx < s.length) {
            val ch = s[idx]
            if (ch.isHighSurrogate()) {
                if (idx + 1 < s.length && s[idx + 1].isLowSurrogate()) {
                    sb.append(ch)
                    sb.append(s[idx + 1])
                    idx += 2
                } else {
                    idx++
                }
            } else if (ch.isLowSurrogate()) {
                idx++
            } else {
                sb.append(ch)
                idx++
            }
        }
        return sb.toString()
    }

    /**
     * Reads up to 96 characters before the cursor from the target Android editor,
     * falling back to `rollingCtx` only when `getTextBeforeCursor` returns `null`,
     * and appending uncommitted `partialPrefixText`. Strictly returns `""` in PASSWORD mode.
     */
    private fun resolveEffectiveContext(): String {
        if (inputMode == GboardInputMode.PASSWORD) {
            rollingCtx = ""
            return ""
        }

        val rawBefore = runCatching {
            currentInputConnection?.getTextBeforeCursor(MAX_CTX_CHARS, 0)
        }.getOrNull()

        var base = if (rawBefore != null) {
            val cleanBefore = sanitizeUtf16Surrogates(rawBefore.toString())
            utf8Tail(cleanBefore, MAX_CTX_CHARS).also { rollingCtx = it }
        } else {
            rollingCtx
        }

        if (partialPrefixText.isNotEmpty()) {
            var toAppend = partialPrefixText
            for (len in partialPrefixText.length downTo 1) {
                if (len < partialPrefixText.length && partialPrefixText[len].isLowSurrogate()) continue
                val prefix = partialPrefixText.substring(0, len)
                if (base.endsWith(prefix)) {
                    toAppend = partialPrefixText.substring(len)
                    break
                }
            }
            base += toAppend
        }
        return utf8Tail(sanitizeUtf16Surrogates(base), MAX_CTX_CHARS)
    }

    private fun utf8Tail(text: String, maxChars: Int): String {
        if (text.isEmpty() || maxChars <= 0) return ""
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount <= maxChars) return text
        val startOffset = text.offsetByCodePoints(text.length, -maxChars)
        return text.substring(startOffset)
    }

    private fun appendCommittedContext(text: String) {
        if (text.isEmpty() || inputMode == GboardInputMode.PASSWORD) return
        rollingCtx = utf8Tail(sanitizeUtf16Surrogates(rollingCtx + text), MAX_CTX_CHARS)
    }

    private fun popCommittedContext() {
        if (rollingCtx.isEmpty() || inputMode == GboardInputMode.PASSWORD) return
        val cpCount = rollingCtx.codePointCount(0, rollingCtx.length)
        val endOffset = rollingCtx.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
        rollingCtx = rollingCtx.substring(0, endOffset)
    }

    private fun isCjkCodePoint(cp: Int): Boolean {
        return cp == 0x3007 ||
            cp in 0x3400..0x4DBF ||
            cp in 0x4E00..0x9FFF ||
            cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2EE5F ||
            cp in 0x2F800..0x2FA1F ||
            cp in 0x30000..0x323AF ||
            Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
    }

    private fun containsCjkIdeograph(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun updateEnglishComposing() {
        if (overlayPanel != GboardOverlayPanel.NONE) {
            overlayPanel = GboardOverlayPanel.NONE
        }
        if (rawInput.isEmpty()) {
            if (hadEnglishComposingInEditor) {
                runCatching {
                    currentInputConnection?.setComposingText("", 1)
                    currentInputConnection?.finishComposingText()
                }
                hadEnglishComposingInEditor = false
            }
            currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
            val nextEn = if (lastEnglishWord.isNotEmpty() && ::wubiAndEnglish.isInitialized) {
                wubiAndEnglish.queryEnglish("", lastEnglishWord)
            } else {
                emptyList()
            }
            candidates = nextEn
            showingNextWordPredictions = nextEn.isNotEmpty()
            highlightedIndex = 0
            lastNeuralLatencyMs = null
            return
        }

        showingNextWordPredictions = false
        runCatching { currentInputConnection?.setComposingText(rawInput, 1) }
        hadEnglishComposingInEditor = true
        currentExpanded = ExpandedInput(
            syllables = listOf(rawInput),
            spans = listOf(SyllableSpan(rawInput, 0, rawInput.length)),
            expandedPinyin = rawInput,
            cleanPinyin = rawInput,
            displayPreedit = rawInput,
            inlinePreedit = rawInput
        )
        candidates = if (::wubiAndEnglish.isInitialized) {
            wubiAndEnglish.queryEnglish(rawInput, lastEnglishWord)
        } else {
            emptyList()
        }
        highlightedIndex = 0
        lastNeuralLatencyMs = null
    }

    private fun handleSoftKeyChar(ch: Char) {
        if (overlayPanel != GboardOverlayPanel.NONE) {
            overlayPanel = GboardOverlayPanel.NONE
        }
        val isUpperActive = shiftState != GboardShiftState.OFF

        if (englishMode) {
            // Keep PASSWORD / URI / EMAIL as direct raw character commit (no composing buffer)
            if (!isEnglishAutocompleteActive) {
                val out = if (ch.isLetter()) {
                    val c = if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                    consumeOneShotShiftIfNeeded()
                    c.toString()
                } else {
                    ch.toString()
                }
                safeCommitText(out)
                appendCommittedContext(out)
                return
            }

            // English Autocomplete & Next-Word Association in NORMAL fields
            if (ch in 'a'..'z' || ch in 'A'..'Z' || (ch == '\'' && rawInput.isNotEmpty())) {
                val outChar = if (ch.isLetter()) {
                    val c = if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                    consumeOneShotShiftIfNeeded()
                    c
                } else {
                    ch
                }
                rawInput += outChar
                updateEnglishComposing()
                return
            }

            // Punctuation or symbol in English composing commits `rawInput + punct` cleanly
            if (rawInput.isNotEmpty()) {
                flushComposeAndCommitPunctuation(ch.toString())
            } else {
                dismissNextWordPredictions()
                lastEnglishWord = ""
                safeCommitText(ch.toString())
                appendCommittedContext(ch.toString())
            }
            return
        }

        val schema = ShuangpinDecoder.getSchema(schemaId)

        // Semicolon disambiguation: Microsoft & Sogou Shuangpin consume `;` as `ing` on valid odd initials
        if (ch == ';') {
            if (ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(rawInput, schemaId)) {
                showingNextWordPredictions = false
                rawInput += ";"
                runTranslationPipeline()
            } else {
                flushComposeAndCommitPunctuation("；")
            }
            return
        }

        // Chinese punctuation when idle
        if (rawInput.isEmpty() && (ch == ',' || ch == '.' || ch == '?' || ch == '!' || ch == '"')) {
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            val mapped = mapChinesePunctuation(ch)
            safeCommitText(mapped)
            appendCommittedContext(mapped)
            return
        }

        // Classic Wubi 5th-key push-commit (`顶字上屏`)
        val lowerCh = ch.lowercaseChar()
        if (
            shiftState != GboardShiftState.CAPS_LOCK &&
            schema.type == SchemaType.WUBI &&
            !rawInput.startsWith("z") &&
            !rawInput.startsWith("/") &&
            !rawInput.startsWith("=") &&
            rawInput.length >= 4 &&
            lowerCh in 'a'..'z'
        ) {
            consumeOneShotShiftIfNeeded()
            val chosen = candidates.getOrNull(highlightedIndex) ?: candidates.firstOrNull()
            if (chosen != null && chosen.source != "raw_fallback") {
                val topWord = chosen.text
                safeCommitText(topWord)
                hadInlineComposingInEditor = false
                appendCommittedContext(topWord)
                if (
                    !incognitoNoPersonalizedLearning &&
                    inputMode != GboardInputMode.PASSWORD &&
                    containsCjkIdeograph(topWord) &&
                    ::autocorrectAndNextWord.isInitialized
                ) {
                    if (lastCommittedChineseWord.isNotEmpty()) {
                        autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, topWord)
                    }
                    lastCommittedChineseWord = topWord
                }
            }
            showingNextWordPredictions = false
            rawInput = lowerCh.toString()
            runTranslationPipeline()
            return
        }

        // Auxiliary filter `[` / `` ` `` or slash `/` command or standard Shuangpin/Wubi letters
        val allowAuxChar = (ch == '[' || ch == '`') && schema.type != SchemaType.WUBI
        if (ch.isLetter() || ch == '\'' || allowAuxChar ||
            (rawInput.isEmpty() && (ch == '/' || ch == '=')) ||
            rawInput.startsWith("/") || rawInput.startsWith("=")
        ) {
            val normalized = if (isUpperActive && ch.isLetter() && !rawInput.startsWith("/") && !rawInput.startsWith("=")) {
                // Uppercase tap inside Chinese mode commits raw English letter if buffer is empty
                if (rawInput.isEmpty()) {
                    dismissNextWordPredictions()
                    lastCommittedChineseWord = ""
                    consumeOneShotShiftIfNeeded()
                    val upper = ch.uppercaseChar().toString()
                    safeCommitText(upper)
                    appendCommittedContext(upper)
                    return
                }
                consumeOneShotShiftIfNeeded()
                ch.lowercaseChar()
            } else {
                val c = if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
                    if (ch.isLetter()) {
                        if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                    } else {
                        ch
                    }
                } else {
                    ch.lowercaseChar()
                }
                if (ch.isLetter()) consumeOneShotShiftIfNeeded()
                c
            }
            showingNextWordPredictions = false
            rawInput += normalized
            runTranslationPipeline()
            return
        }

        flushComposeAndCommitPunctuation(mapChinesePunctuation(ch))
    }

    private fun replaceRawInput(nextInput: String) {
        showingNextWordPredictions = false
        rawInput = nextInput
        if (rawInput.isEmpty()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        } else if (isEnglishAutocompleteActive) {
            updateEnglishComposing()
        } else {
            runTranslationPipeline()
        }
    }

    private fun syncEditorComposing(preeditText: String) {
        val ic = currentInputConnection ?: return
        if (inlineComposing) {
            runCatching { ic.setComposingText(preeditText, 1) }
            hadInlineComposingInEditor = true
        } else if (hadInlineComposingInEditor) {
            runCatching {
                ic.setComposingText("", 1)
                ic.finishComposingText()
            }
            hadInlineComposingInEditor = false
        }
    }

    private fun runTranslationPipeline() {
        val gen = composeGenCounter.incrementAndGet()
        pluginQueryJob?.cancel()
        pluginQueryJob = null

        if (rawInput.isEmpty()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            return
        }

        showingNextWordPredictions = false
        if (overlayPanel != GboardOverlayPanel.NONE) {
            overlayPanel = GboardOverlayPanel.NONE
        }

        val schema = ShuangpinDecoder.getSchema(schemaId)

        // Command mode (`/schema`, `/time`, `/color`, `/calc`, `=`, etc.)
        if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
            if (::engineBridge.isInitialized) {
                engineBridge.cancelPendingPrediction()
            }
            val rawSnapshot = rawInput
            val schemaSnapshot = schemaId
            val cmdExpanded = ExpandedInput(
                syllables = emptyList(),
                spans = emptyList(),
                expandedPinyin = "",
                cleanPinyin = "",
                displayPreedit = rawSnapshot,
                inlinePreedit = rawSnapshot
            )
            currentExpanded = cmdExpanded
            syncEditorComposing(rawSnapshot)
            val syncCmds = if (::pluginBridge.isInitialized) {
                pluginBridge.evaluateBuiltinCommandsSync(rawSnapshot, schemaSnapshot)
            } else {
                emptyList()
            }
            candidates = syncCmds
            highlightedIndex = 0
            lastNeuralLatencyMs = null

            if (::pluginBridge.isInitialized) {
                val ctxSnapshot = resolveEffectiveContext()
                pluginQueryJob = mainScope.launch {
                    val jsCands = pluginBridge.queryJsTranslators(
                        rawInput = rawSnapshot,
                        surroundingCtx = ctxSnapshot,
                        expanded = cmdExpanded,
                        schemaId = schemaSnapshot
                    )
                    if (composeGenCounter.get() == gen && jsCands.isNotEmpty()) {
                        candidates = mergeAndRankCandidates(syncCmds, jsCands)
                    }
                }
            }
            return
        }

        // Wubi 86 & Wubi-Pinyin Mixed: pure < 1ms table lookup, NEVER invoke Qwen3 LLM prediction
        if (schema.type == SchemaType.WUBI) {
            if (::engineBridge.isInitialized) {
                engineBridge.cancelPendingPrediction()
            }
            val wubiExpanded = ShuangpinDecoder.expandInputBySchema(rawInput, schemaId)
            currentExpanded = wubiExpanded
            highlightedIndex = 0
            lastNeuralLatencyMs = null
            syncEditorComposing(wubiExpanded.inlinePreedit.ifEmpty { rawInput })

            val wubiCands = if (::wubiAndEnglish.isInitialized) {
                wubiAndEnglish.queryWubi(
                    rawCode = rawInput,
                    allowPinyinMix = (schema.id == "wubi_pinyin"),
                    limit = 24
                )
            } else {
                emptyList()
            }
            candidates = if (wubiCands.isNotEmpty()) {
                wubiCands
            } else {
                listOf(
                    RichCandidate(
                        id = "fallback_wubi_raw",
                        text = rawInput,
                        score = 10.0,
                        source = "raw_fallback",
                        consumedSyllables = 1
                    )
                )
            }
            return
        }

        // Phonetic Shuangpin / Quanpin decode
        val expanded = ShuangpinDecoder.expandInputBySchema(rawInput, schemaId)
        currentExpanded = expanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null

        // Render underlined inline preedit only when `inlineComposing` is enabled;
        // otherwise GboardImeRoot displays `composingPreedit` in the top composing strip.
        syncEditorComposing(expanded.inlinePreedit.ifEmpty { rawInput })

        val surroundingCtx = resolveEffectiveContext()

        // Phase 0 (< 2ms synchronous SQLite + AndroidUserDict + Personalized DAG + Wubi aux + Typo Autocorrect)
        val userCands = if (::userDict.isInitialized) userDict.querySync(expanded) else emptyList()
        val baseCands = if (::phaseZeroLexicon.isInitialized) {
            phaseZeroLexicon.querySync(
                expanded = expanded,
                rawInput = rawInput,
                schemaId = schemaId,
                limit = 18,
                typoTolerant = typoTolerant,
                userSpanLookup = if (::userDict.isInitialized) {
                    { py, chars -> userDict.querySpanWords(py, chars) }
                } else {
                    null
                }
            )
        } else {
            emptyList()
        }
        val autoCands = if (
            typoTolerant &&
            expanded.auxFilter == null &&
            ::autocorrectAndNextWord.isInitialized
        ) {
            val totalSylCount = expanded.syllables.size
            val existingTopRawWeight = when {
                userCands.any {
                    it.consumedSyllables == totalSylCount &&
                        (it.source == "user_dict" || it.source == "external_dict")
                } -> 8000L
                baseCands.any {
                    it.consumedSyllables == totalSylCount &&
                        (it.source == "lexicon_exact" || it.source == "custom_phrase")
                } -> 5000L
                baseCands.any {
                    it.consumedSyllables == totalSylCount && it.source == "sentence_dag"
                } -> 200L
                else -> 0L
            }
            autocorrectAndNextWord.queryAutocorrect(
                rawInput = rawInput,
                schemaId = schemaId,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = 5
            )
        } else {
            emptyList()
        }

        val ctxBoosts = if (
            expanded.auxFilter == null &&
            inputMode != GboardInputMode.PASSWORD &&
            ::autocorrectAndNextWord.isInitialized
        ) {
            autocorrectAndNextWord.queryContextualCandidateBoosts(
                lastWord = lastCommittedChineseWord,
                surroundingTail = surroundingCtx
            )
        } else {
            emptyMap()
        }

        val rawSyncCands = mergeAndRankCandidates(mergeAndRankCandidates(baseCands, userCands), autoCands)
        val syncCands = applyContextualBoosts(rawSyncCands, ctxBoosts)
        candidates = if (syncCands.isNotEmpty()) {
            syncCands
        } else {
            listOf(
                RichCandidate(
                    id = "fallback_raw",
                    text = expanded.cleanPinyin.ifEmpty { rawInput },
                    score = 10.0,
                    source = "raw_fallback",
                    consumedSyllables = expanded.spans.size.coerceAtLeast(expanded.syllables.size)
                )
            )
        }

        // Phase 1 (220ms pause-debounced Qwen3-0.6B neural beam + personalized hybrid rerank via JNI)
        if (::engineBridge.isInitialized) {
            engineBridge.schedulePrediction(
                composeGeneration = gen,
                surroundingCtx = surroundingCtx,
                expanded = expanded,
                schema = schema,
                typoTolerant = typoTolerant
            ) { resultGen, neuralCandidates, latencyMs ->
                if (composeGenCounter.get() != resultGen) return@schedulePrediction
                lastNeuralLatencyMs = latencyMs
                val boostedNeural = applyContextualBoosts(neuralCandidates, ctxBoosts)
                candidates = mergeAndRankCandidates(syncCands, boostedNeural)
            }
        }
    }

    private fun applyContextualBoosts(
        list: List<RichCandidate>,
        ctxBoosts: Map<String, Double>
    ): List<RichCandidate> {
        if (list.isEmpty() || ctxBoosts.isEmpty()) return list
        var anyBoosted = false
        val updated = list.map { cand ->
            if (cand.source == "raw_fallback" || cand.source.startsWith("plugin")) {
                cand
            } else {
                var delta = ctxBoosts[cand.text] ?: 0.0
                if (delta == 0.0 && cand.text.length >= 3) {
                    for ((boostWord, boostVal) in ctxBoosts) {
                        if (boostWord.length >= 2 && cand.text.startsWith(boostWord)) {
                            val partialDelta = boostVal * 0.65
                            if (partialDelta > delta) delta = partialDelta
                        }
                    }
                }
                if (delta > 0.0) {
                    anyBoosted = true
                    cand.copy(score = cand.score + delta)
                } else {
                    cand
                }
            }
        }
        return if (anyBoosted) updated.sortedByDescending { it.score } else list
    }

    private fun mergeAndRankCandidates(
        primary: List<RichCandidate>,
        secondary: List<RichCandidate>
    ): List<RichCandidate> {
        val totalSpans = currentExpanded.spans.size
        val byKey = LinkedHashMap<Pair<String, Boolean>, RichCandidate>()
        for (cand in (secondary + primary)) {
            val consumed = cand.consumedSyllables
            val isPartial = totalSpans > 1 && consumed != null && consumed in 1 until totalSpans
            val key = cand.text to isPartial
            val prev = byKey[key]
            if (prev == null) {
                byKey[key] = cand
            } else {
                val winner = if (cand.score >= prev.score) cand else prev
                val runnerUp = if (winner === cand) prev else cand
                val hasUserAndQwen = (
                    (winner.source == "qwen_daemon" && runnerUp.source.startsWith("user_dict")) ||
                        (runnerUp.source == "qwen_daemon" && winner.source.startsWith("user_dict"))
                )
                val mergedSource = when {
                    winner.source == "qwen_daemon" || runnerUp.source == "qwen_daemon" -> "qwen_daemon"
                    winner.source == "user_dict" || runnerUp.source == "user_dict" -> "user_dict"
                    winner.source == "lexicon_acg" || runnerUp.source == "lexicon_acg" -> "lexicon_acg"
                    else -> winner.source
                }
                val synergyBonus = if (hasUserAndQwen) 8.0 else 0.0
                byKey[key] = winner.copy(
                    score = maxOf(cand.score, prev.score) + synergyBonus,
                    source = mergedSource,
                    comment = winner.comment.ifEmpty { runnerUp.comment },
                    consumedSyllables = if (isPartial) {
                        winner.consumedSyllables ?: runnerUp.consumedSyllables
                    } else {
                        winner.consumedSyllables
                    }
                )
            }
        }
        return byKey.values.sortedByDescending { it.score }
    }

    private fun selectCandidateAt(index: Int) {
        val cand = candidates.getOrNull(index) ?: candidates.firstOrNull()
        if (cand == null) {
            commitRawBuffer()
        } else {
            commitCandidate(cand)
        }
    }

    private fun recordPhoneticCommitIfEligible(cand: RichCandidate, commitText: String) {
        if (!::userDict.isInitialized || englishMode || showingNextWordPredictions) return
        if (inputMode == GboardInputMode.PASSWORD || incognitoNoPersonalizedLearning) return
        if (partialIneligibleForUserDict) return
        val schema = ShuangpinDecoder.getSchema(schemaId)
        if (schema.type == SchemaType.WUBI) return
        if (
            rawInput.isEmpty() ||
            rawInput.startsWith("/") ||
            rawInput.startsWith("=") ||
            ((rawInput.startsWith("U") || rawInput.startsWith("R")) && rawInput.length >= 2) ||
            cand.source.startsWith("plugin") ||
            cand.source == "raw_fallback" ||
            cand.source == "rime_tool" ||
            cand.source.contains("autocorrect") ||
            cand.source.contains("typo") ||
            cand.source.contains("fuzzy")
        ) {
            return
        }

        val currentSpans = currentExpanded.spans
        if (schema.type == SchemaType.SHUANGPIN) {
            // Reject incomplete 1-key Shuangpin trailing initials or shorthand segments
            if (currentSpans.isEmpty() || currentSpans.any { (it.rawEnd - it.rawStart) < 2 }) {
                return
            }
        }

        val allSyls = partialSyllables + currentExpanded.syllables
        if (allSyls.isEmpty()) return

        val completeSyllables = (ShuangpinDecoder.validSyllables - setOf("m", "n")) + setOf("lue", "nue")
        val allComplete = if (allSyls.size == 1 && (allSyls[0] == "m" || allSyls[0] == "n")) {
            schema.type == SchemaType.QUANPIN || currentSpans.firstOrNull()?.let { it.rawEnd - it.rawStart >= 2 } == true
        } else {
            allSyls.all { it in completeSyllables }
        }
        if (!allComplete) return

        val fullLearnedWord = partialPrefixText + commitText
        if (fullLearnedWord.isEmpty() || !containsCjkIdeograph(fullLearnedWord)) return
        if (fullLearnedWord.codePointCount(0, fullLearnedWord.length) != allSyls.size) return

        val fullLearnedPy = allSyls.joinToString("")
        if (fullLearnedPy.isNotEmpty()) {
            userDict.recordCommit(fullLearnedPy, fullLearnedWord)
        }
    }

    /**
     * Resolves progressive partial selection slice (`remainingRaw` and consumed complete syllables)
     * with strict bounds checks and Shuangpin Jianpin character-count disambiguation.
     */
    private fun resolvePartialSelectionSlice(
        cand: RichCandidate,
        commitText: String
    ): Triple<String, List<String>, Boolean>? {
        val schema = ShuangpinDecoder.getSchema(schemaId)
        if (schema.type == SchemaType.WUBI || rawInput.isEmpty()) return null
        val spans = currentExpanded.spans
        val totalSpans = spans.size
        if (totalSpans <= 0) return null

        val validSyls = ShuangpinDecoder.validSyllables + setOf("lue", "nue")
        val isShuangpinJianpin = schema.type == SchemaType.SHUANGPIN &&
            cand.source == "qwen_daemon" &&
            spans.any { (it.rawEnd - it.rawStart) >= 2 && it.syllable !in validSyls }

        if (isShuangpinJianpin) {
            val cpCount = commitText.codePointCount(0, commitText.length)
            val rawAlphaCount = rawInput.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (cpCount !in 1 until rawAlphaCount) return null
            var seenLetters = 0
            var sliceIdx = -1
            for (idx in rawInput.indices) {
                val c = rawInput[idx]
                if (c in 'a'..'z' || c in 'A'..'Z') {
                    seenLetters++
                    if (seenLetters == cpCount) {
                        sliceIdx = idx + 1
                        break
                    }
                }
            }
            if (sliceIdx !in 1 until rawInput.length) return null
            if (rawInput[sliceIdx].isLowSurrogate()) return null
            val remainingRaw = rawInput.substring(sliceIdx).trimStart('\'')
            if (remainingRaw.isEmpty()) return null
            return Triple(remainingRaw, emptyList(), true)
        }

        val consumed = cand.consumedSyllables
        if (consumed == null || consumed !in 1 until totalSpans) return null
        val nextSpanStart = spans[consumed].rawStart
        if (nextSpanStart !in 1 until rawInput.length) return null
        if (rawInput[nextSpanStart].isLowSurrogate()) return null
        val remainingRaw = rawInput.substring(nextSpanStart).trimStart('\'')
        if (remainingRaw.isEmpty()) return null

        val safeSylTake = consumed.coerceIn(0, currentExpanded.syllables.size)
        val takenSyls = if (safeSylTake > 0) currentExpanded.syllables.take(safeSylTake) else emptyList()
        val ineligible = cand.source.contains("fuzzy") ||
            cand.source.contains("autocorrect") ||
            cand.source.contains("typo") ||
            takenSyls.size != commitText.codePointCount(0, commitText.length)
        return Triple(remainingRaw, takenSyls, ineligible)
    }

    /**
     * Commits the exact tapped `RichCandidate` directly (supporting English autocomplete &
     * next-word suggestions, chained Chinese next-word / classical poetry predictions, Wubi
     * commits, and filtered `singleCharFilter` selections in `more_candidates`), preserving
     * Rime/Desktop-identical progressive partial selection when `cand.consumedSyllables < spans.size`.
     */
    private fun commitCandidate(cand: RichCandidate) {
        val action = cand.action
        when (action?.type) {
            CandidateActionType.REPLACE_INPUT -> {
                replaceRawInput(action.newInput.orEmpty())
                return
            }
            CandidateActionType.COPY_IMAGE -> {
                var committedRichImage = false
                if (::pluginBridge.isInitialized) {
                    val imgPayload = action.imagePath
                    if (!imgPayload.isNullOrEmpty()) {
                        val prepared = pluginBridge.prepareStickerImageFile(imgPayload)
                        if (prepared != null) {
                            committedRichImage = commitImageFileToEditor(
                                rawFile = prepared.first,
                                rawMime = prepared.second,
                                label = cand.text.ifEmpty { "表情贴图" }
                            )
                        } else {
                            pluginBridge.copyImageToAndroidClipboard(imgPayload)
                        }
                    }
                }
                val fallback = action.commitText.orEmpty()
                if (!committedRichImage && fallback.isNotEmpty()) {
                    commitFinalText(fallback)
                } else {
                    clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                }
                return
            }
            CandidateActionType.PLUGIN_ACTION -> {
                if (::pluginBridge.isInitialized) {
                    pluginBridge.handlePluginAction(action)
                }
                return
            }
            CandidateActionType.NOOP -> return
            else -> Unit
        }

        val commitText = action?.commitText ?: cand.text

        // English Autocomplete & Next-Word Association commit (`cand.text + " "` -> next-word suggestions)
        if (isEnglishAutocompleteActive) {
            val outText = "$commitText "
            safeCommitText(outText)
            hadEnglishComposingInEditor = false
            hadInlineComposingInEditor = false
            appendCommittedContext(outText)
            lastEnglishWord = commitText
            rawInput = ""
            partialPrefixText = ""
            partialSyllables.clear()
            partialIneligibleForUserDict = false
            currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
            highlightedIndex = 0
            lastNeuralLatencyMs = null
            moreCandidatesExpanded = false
            singleCharFilter = false
            val nextEn = if (::wubiAndEnglish.isInitialized) {
                wubiAndEnglish.queryEnglish("", lastEnglishWord)
            } else {
                emptyList()
            }
            candidates = nextEn
            showingNextWordPredictions = nextEn.isNotEmpty()
            return
        }

        // Progressive partial selection (`consumedSyllables < spans.size`) for phonetic schemas
        val partialSlice = resolvePartialSelectionSlice(cand, commitText)
        if (partialSlice != null) {
            val (remainingRaw, takenSyls, ineligible) = partialSlice
            val isFirstChunk = partialPrefixText.isEmpty()
            safeCommitText(commitText)
            hadInlineComposingInEditor = false
            if (
                !ineligible &&
                !incognitoNoPersonalizedLearning &&
                inputMode != GboardInputMode.PASSWORD &&
                takenSyls.isNotEmpty() &&
                containsCjkIdeograph(commitText)
            ) {
                if (::userDict.isInitialized) {
                    userDict.recordCommit(takenSyls.joinToString(""), commitText)
                }
                if (isFirstChunk && lastCommittedChineseWord.isNotEmpty() && ::autocorrectAndNextWord.isInitialized) {
                    autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, commitText)
                }
            }
            partialPrefixText += commitText
            partialSyllables.addAll(takenSyls)
            if (ineligible) {
                partialIneligibleForUserDict = true
            }
            appendCommittedContext(commitText)
            rawInput = remainingRaw
            runTranslationPipeline()
            return
        }

        recordPhoneticCommitIfEligible(cand, commitText)
        commitFinalText(commitText)
    }

    private fun commitFinalText(text: String) {
        val fullWordForBigram = if (partialPrefixText.isNotEmpty()) {
            partialPrefixText + text
        } else {
            text
        }
        val ic = currentInputConnection
        if (ic != null) {
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.commitText(text, 1)
                } finally {
                    ic.endBatchEdit()
                }
            }
        }
        hadInlineComposingInEditor = false
        hadEnglishComposingInEditor = false
        appendCommittedContext(text)
        showingNextWordPredictions = false
        clearComposeState(finishComposingInEditor = false)

        if (
            !englishMode &&
            inputMode != GboardInputMode.PASSWORD &&
            containsCjkIdeograph(fullWordForBigram) &&
            ::autocorrectAndNextWord.isInitialized
        ) {
            if (!incognitoNoPersonalizedLearning && lastCommittedChineseWord.isNotEmpty()) {
                autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, fullWordForBigram)
            }
            lastCommittedChineseWord = fullWordForBigram
            val nextPreds = autocorrectAndNextWord.predictNextWords(
                recentContext = resolveEffectiveContext(),
                lastCommittedWord = lastCommittedChineseWord,
                limit = 10
            )
            if (nextPreds.isNotEmpty()) {
                candidates = nextPreds
                highlightedIndex = 0
                showingNextWordPredictions = true
            }
        }
    }

    /**
     * Gboard-compatible Rich Content Commit (`InputConnectionCompat.commitContent` + `FileProvider`
     * + `FLAG_GRANT_READ_URI_PERMISSION`) for screenshots, copied web/chat images, GIFs, and stickers.
     *
     * Automatically transcodes `.webp`/`.bmp` to `.png`/`.jpg` on `Dispatchers.IO` when a target
     * app's `EditorInfo.contentMimeTypes` only advertises `image/png` or `image/jpeg`, and safely
     * avoids `EditText.paste` URI-to-text coercion on plain-text-only inputs.
     */
    private fun commitImageFileToEditor(
        rawFile: File,
        rawMime: String,
        label: String
    ): Boolean {
        if (!runCatching { rawFile.exists() && rawFile.isFile && rawFile.length() > 0L }.getOrDefault(false)) {
            return false
        }
        val ic = currentInputConnection ?: return false
        val editorInfo = currentInputEditorInfo ?: EditorInfo()
        val supportedMimes = runCatching {
            EditorInfoCompat.getContentMimeTypes(editorInfo)
        }.getOrDefault(emptyArray())

        fun isMimeAccepted(candidateMime: String): Boolean {
            if (supportedMimes.isEmpty()) return false
            return supportedMimes.any { pattern ->
                runCatching {
                    ClipDescription.compareMimeTypes(candidateMime, pattern) ||
                        ClipDescription.compareMimeTypes(pattern, candidateMime)
                }.getOrDefault(false)
            }
        }

        val needsPngTranscode = supportedMimes.isNotEmpty() &&
            !isMimeAccepted(rawMime) &&
            rawMime != "image/gif" &&
            isMimeAccepted("image/png")
        val needsJpegTranscode = !needsPngTranscode &&
            supportedMimes.isNotEmpty() &&
            !isMimeAccepted(rawMime) &&
            rawMime != "image/gif" &&
            isMimeAccepted("image/jpeg")

        if (needsPngTranscode || needsJpegTranscode) {
            val targetMime = if (needsPngTranscode) "image/png" else "image/jpeg"
            mainScope.launch {
                val transcoded = withContext(Dispatchers.IO) {
                    transcodeImageForEditorOrNull(rawFile, targetMime)
                }
                val finalFile = transcoded ?: rawFile
                val finalMime = if (transcoded != null) targetMime else rawMime
                dispatchFileProviderCommitContent(finalFile, finalMime, label, supportedMimes)
            }
            return true
        }

        return dispatchFileProviderCommitContent(rawFile, rawMime, label, supportedMimes)
    }

    private fun transcodeImageForEditorOrNull(sourceFile: File, targetMime: String): File? = runCatching {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
        val w = boundsOpts.outWidth
        val h = boundsOpts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > 2560 || (h / sample) > 2560) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return null
        try {
            val outDir = File(cacheDir, "stickers").apply { mkdirs() }
            val ext = if (targetMime == "image/jpeg") "jpg" else "png"
            val outFile = File(outDir, "commit_transcoded.$ext")
            java.io.FileOutputStream(outFile).use { fos ->
                val fmt = if (targetMime == "image/jpeg") {
                    Bitmap.CompressFormat.JPEG
                } else {
                    Bitmap.CompressFormat.PNG
                }
                if (!bmp.compress(fmt, 92, fos)) return null
                fos.flush()
            }
            outFile
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    private fun dispatchFileProviderCommitContent(
        sendFile: File,
        sendMime: String,
        label: String,
        supportedMimes: Array<String>
    ): Boolean {
        val ic = currentInputConnection ?: return false
        val editorInfo = currentInputEditorInfo ?: EditorInfo()
        val contentUri = runCatching {
            FileProvider.getUriForFile(this, "${packageName}.fileprovider", sendFile)
        }.getOrNull() ?: return false

        val targetPkg = editorInfo.packageName
        if (!targetPkg.isNullOrBlank()) {
            runCatching {
                grantUriPermission(
                    targetPkg,
                    contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }

        val description = ClipDescription(label.ifEmpty { "图片" }, arrayOf(sendMime))
        val contentInfo = InputContentInfoCompat(contentUri, description, null)
        val committed = runCatching {
            InputConnectionCompat.commitContent(
                ic,
                editorInfo,
                contentInfo,
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
        }.getOrDefault(false)

        if (committed) {
            return true
        }

        // Fallback: copy FileProvider URI onto system ClipboardManager so apps handling rich paste via
        // OnReceiveContentListener or manual long-press Paste still receive the image cleanly.
        runCatching {
            if (::clipboardStore.isInitialized) {
                clipboardStore.markSelfPublishedClipUri(contentUri)
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newUri(contentResolver, label.ifEmpty { "图片" }, contentUri))
        }

        val editorAcceptsRichImage = supportedMimes.any { pattern ->
            runCatching {
                ClipDescription.compareMimeTypes(sendMime, pattern) ||
                    ClipDescription.compareMimeTypes("image/*", pattern) ||
                    pattern == "*/*"
            }.getOrDefault(false)
        }
        if (editorAcceptsRichImage) {
            val pasted = runCatching {
                ic.performContextMenuAction(android.R.id.paste)
            }.getOrDefault(false)
            if (pasted) return true
        }

        Toast.makeText(
            this,
            "当前输入框不支持直接插入图片，已复制到剪贴板",
            Toast.LENGTH_SHORT
        ).show()
        return false
    }

    private fun commitRawBuffer() {
        val raw = rawInput
        showingNextWordPredictions = false
        if (raw.isNotEmpty()) {
            safeCommitText(raw)
            hadInlineComposingInEditor = false
            hadEnglishComposingInEditor = false
            appendCommittedContext(raw)
            if (isEnglishAutocompleteActive) {
                lastEnglishWord = raw
            } else {
                lastCommittedChineseWord = ""
            }
        }
        clearComposeState(finishComposingInEditor = false)
    }

    private fun flushComposeAndCommitPunctuation(punct: String) {
        showingNextWordPredictions = false
        if (rawInput.isNotEmpty()) {
            if (englishMode) {
                val out = rawInput + punct
                safeCommitText(out)
                hadEnglishComposingInEditor = false
                hadInlineComposingInEditor = false
                appendCommittedContext(out)
                lastEnglishWord = ""
                clearComposeState(finishComposingInEditor = false)
                return
            }
            val topCand = candidates.getOrNull(highlightedIndex)
            val usableCand = if (
                topCand != null &&
                (topCand.action == null || topCand.action.type == CandidateActionType.COMMIT)
            ) {
                topCand
            } else {
                null
            }
            val topText = usableCand?.action?.commitText ?: usableCand?.text ?: rawInput
            if (usableCand != null) {
                val consumed = usableCand.consumedSyllables
                if (consumed == null || consumed >= currentExpanded.spans.size) {
                    recordPhoneticCommitIfEligible(usableCand, topText)
                }
            }
            val fullCommitted = if (partialPrefixText.isNotEmpty()) partialPrefixText + topText else topText
            if (
                !incognitoNoPersonalizedLearning &&
                inputMode != GboardInputMode.PASSWORD &&
                containsCjkIdeograph(fullCommitted) &&
                ::autocorrectAndNextWord.isInitialized
            ) {
                if (lastCommittedChineseWord.isNotEmpty()) {
                    autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, fullCommitted)
                }
            }
            lastCommittedChineseWord = ""
            safeCommitText(topText + punct)
            hadInlineComposingInEditor = false
            appendCommittedContext(topText + punct)
            clearComposeState(finishComposingInEditor = false)
        } else {
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            safeCommitText(punct)
            appendCommittedContext(punct)
        }
    }

    private fun handleBackspace() {
        if (rawInput.isNotEmpty()) {
            val cpCount = rawInput.codePointCount(0, rawInput.length)
            val prevEnd = rawInput.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
            rawInput = rawInput.substring(0, prevEnd)
            if (rawInput.isEmpty()) {
                lastEnglishWord = ""
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            } else if (isEnglishAutocompleteActive) {
                updateEnglishComposing()
            } else {
                runTranslationPipeline()
            }
            return
        }
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        if (candidates.isNotEmpty()) {
            candidates = emptyList()
        }
        val ic = currentInputConnection ?: return
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            runCatching { ic.commitText("", 1) }
            selectionLockActive = false
        } else {
            runCatching { ic.deleteSurroundingTextInCodePoints(1, 0) }
        }
        popCommittedContext()
    }

    private fun handleSpaceKey() {
        if (isEnglishAutocompleteActive && rawInput.isNotEmpty()) {
            val committedWord = candidates.getOrNull(highlightedIndex)?.text ?: rawInput
            val outText = "$committedWord "
            safeCommitText(outText)
            hadEnglishComposingInEditor = false
            hadInlineComposingInEditor = false
            appendCommittedContext(outText)
            lastEnglishWord = committedWord
            rawInput = ""
            partialPrefixText = ""
            partialSyllables.clear()
            partialIneligibleForUserDict = false
            currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
            highlightedIndex = 0
            lastNeuralLatencyMs = null
            moreCandidatesExpanded = false
            singleCharFilter = false
            val nextEn = if (::wubiAndEnglish.isInitialized) {
                wubiAndEnglish.queryEnglish("", lastEnglishWord)
            } else {
                emptyList()
            }
            candidates = nextEn
            showingNextWordPredictions = nextEn.isNotEmpty()
            return
        }

        if (rawInput.isNotEmpty()) {
            selectCandidateAt(highlightedIndex)
        } else {
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            safeCommitText(" ")
            appendCommittedContext(" ")
        }
    }

    private fun handleEnterKey() {
        if (rawInput.isNotEmpty()) {
            lastEnglishWord = ""
            lastCommittedChineseWord = ""
            commitRawBuffer()
            return
        }
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        val ic = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val actionId = (editorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = ((editorInfo?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!noEnterAction && actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
            runCatching { ic.performEditorAction(actionId) }
        } else {
            runCatching { sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
        }
    }

    private fun clearComposeState(
        finishComposingInEditor: Boolean,
        preserveEnglishComposingText: Boolean = false
    ) {
        composeGenCounter.incrementAndGet()
        pluginQueryJob?.cancel()
        pluginQueryJob = null
        if (::engineBridge.isInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        if (finishComposingInEditor) {
            if (hadEnglishComposingInEditor && preserveEnglishComposingText) {
                val preserved = rawInput
                runCatching { currentInputConnection?.finishComposingText() }
                if (preserved.isNotEmpty()) {
                    appendCommittedContext(preserved)
                }
            } else if (hadInlineComposingInEditor || hadEnglishComposingInEditor) {
                runCatching {
                    currentInputConnection?.setComposingText("", 1)
                    currentInputConnection?.finishComposingText()
                }
            }
        }
        hadInlineComposingInEditor = false
        hadEnglishComposingInEditor = false
        showingNextWordPredictions = false
        rawInput = ""
        partialPrefixText = ""
        partialSyllables.clear()
        partialIneligibleForUserDict = false
        currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
        candidates = emptyList()
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        moreCandidatesExpanded = false
        singleCharFilter = false
    }

    private fun nextChineseDoubleQuote(): String {
        val q = if (quoteDoubleOpen) "“" else "”"
        quoteDoubleOpen = !quoteDoubleOpen
        return q
    }

    private fun mapChinesePunctuation(ch: Char): String = when (ch) {
        ',' -> "，"
        '.' -> "。"
        '?' -> "？"
        '!' -> "！"
        ';' -> "；"
        ':' -> "："
        '(' -> "（"
        ')' -> "）"
        '"' -> nextChineseDoubleQuote()
        else -> ch.toString()
    }

    private fun performKeyPressHaptic() {
        if (!hapticEnabled) return
        val performed = runCatching {
            window?.window?.decorView?.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP
            ) ?: false
        }.getOrDefault(false)
        if (!performed) {
            runCatching {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                } else {
                    vibrator.vibrate(VibrationEffect.createOneShot(8L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            }
        }
    }

    // Physical / Bluetooth Keyboard Interception (Tablet & Emulator Parity)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event == null || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
            return super.onKeyDown(keyCode, event)
        }
        if (isEnglishAutocompleteActive) {
            when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                    val ch = ('a'.code + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                    val upper = event.isShiftPressed xor event.isCapsLockOn
                    if (upper && shiftState == GboardShiftState.OFF) {
                        shiftState = GboardShiftState.ONCE
                    }
                    handleSoftKeyChar(ch)
                    return true
                }
                KeyEvent.KEYCODE_APOSTROPHE -> {
                    if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                        handleSoftKeyChar('\'')
                        return true
                    }
                }
                KeyEvent.KEYCODE_DEL -> {
                    if (rawInput.isNotEmpty()) {
                        handleBackspace()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastEnglishWord = ""
                        popCommittedContext()
                    }
                }
                KeyEvent.KEYCODE_SPACE -> {
                    if (rawInput.isNotEmpty()) {
                        handleSpaceKey()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastEnglishWord = ""
                    }
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (rawInput.isNotEmpty()) {
                        handleEnterKey()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastEnglishWord = ""
                    }
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (rawInput.isNotEmpty() || showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastEnglishWord = ""
                        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                        return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }
        if (!englishMode) {
            when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                    val ch = ('a'.code + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                    if ((event.isShiftPressed || event.isCapsLockOn) && shiftState == GboardShiftState.OFF) {
                        shiftState = GboardShiftState.ONCE
                    }
                    handleSoftKeyChar(ch)
                    return true
                }
                KeyEvent.KEYCODE_SEMICOLON -> {
                    handleSoftKeyChar(if (event.isShiftPressed) ':' else ';')
                    return true
                }
                KeyEvent.KEYCODE_LEFT_BRACKET -> {
                    val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
                    if (rawInput.isNotEmpty() && !isWubi && !event.isShiftPressed) {
                        handleSoftKeyChar('[')
                        return true
                    }
                }
                KeyEvent.KEYCODE_GRAVE -> {
                    val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
                    if (rawInput.isNotEmpty() && !isWubi && !event.isShiftPressed) {
                        handleSoftKeyChar('`')
                        return true
                    }
                }
                KeyEvent.KEYCODE_APOSTROPHE -> {
                    if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                        handleSoftKeyChar('\'')
                        return true
                    }
                }
                KeyEvent.KEYCODE_DEL -> {
                    if (rawInput.isNotEmpty()) {
                        handleBackspace()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastCommittedChineseWord = ""
                        popCommittedContext()
                    }
                }
                KeyEvent.KEYCODE_SPACE -> {
                    if (rawInput.isNotEmpty()) {
                        handleSpaceKey()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastCommittedChineseWord = ""
                    }
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (rawInput.isNotEmpty()) {
                        commitRawBuffer()
                        return true
                    } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastCommittedChineseWord = ""
                    }
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (rawInput.isNotEmpty() || showingNextWordPredictions || candidates.isNotEmpty()) {
                        dismissNextWordPredictions()
                        lastCommittedChineseWord = ""
                        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                        return true
                    }
                }
                in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_6 -> {
                    if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                        selectCandidateAt(keyCode - KeyEvent.KEYCODE_1)
                        return true
                    }
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
