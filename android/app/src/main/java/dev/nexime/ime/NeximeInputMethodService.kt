package dev.nexime.ime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
 *    merged with progressive `partialPrefixText` and `rollingCtx`.
 * 2. **Gboard Composing Strip & Optional Inline Preedit**: Defaults to Gboard `inline_composing="false"`
 *    so spaced Shuangpin preedit (`ni hk`, `bz j;`) renders cleanly in Gboard's top composing strip
 *    without fighting target `EditText` underlines; optionally calls `setComposingText` when enabled.
 * 3. **Progressive partial selection**: Selecting any candidate with `consumedSyllables < spans.size`
 *    (including from `more_candidates` / `singleCharFilter` grid) commits the prefix Hanzi immediately
 *    and slices `rawInput` at `spans[consumed].rawStart`.
 * 4. **2-phase hybrid latency**: Phase 0 (`< 2ms` SQLite + built-in commands) updates on every tap;
 *    Phase 1 (`NativeEngineBridge`, 220ms pause-debounce) merges Qwen3-0.6B neural candidates.
 * 5. **Zero idle RAM/battery**: Automatically calls `engineBridge.hibernate()` on
 *    `onFinishInputView()` and `onTrimMemory(TRIM_MEMORY_UI_HIDDEN)`.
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

    private lateinit var prefs: SharedPreferences
    private lateinit var engineBridge: NativeEngineBridge
    private lateinit var phaseZeroLexicon: AndroidPhaseZeroLexicon
    private lateinit var pluginBridge: QuickJsPluginBridge

    // Observable Gboard Material 3 UI & preference state
    private var schemaId by mutableStateOf("microsoft")
    private var typoTolerant by mutableStateOf(true)
    private var hapticEnabled by mutableStateOf(true)
    private var showNumberRow by mutableStateOf(false)
    private var showShuangpinHints by mutableStateOf(false)
    private var inlineComposing by mutableStateOf(false)
    private var themeMode by mutableStateOf("system")

    private var currentLayer by mutableStateOf(GboardLayer.PRIME)
    private var englishMode by mutableStateOf(false)
    private var userPreferredEnglishMode: Boolean = false
    private var shiftState by mutableStateOf(GboardShiftState.OFF)
    private var lastShiftTapElapsedMs: Long = 0L
    private var editorAction by mutableStateOf(GboardEditorAction.ENTER)
    private var inputMode by mutableStateOf(GboardInputMode.NORMAL)
    private var moreCandidatesExpanded by mutableStateOf(false)
    private var singleCharFilter by mutableStateOf(false)

    private var rawInput by mutableStateOf("")
    private var currentExpanded by mutableStateOf(
        ShuangpinDecoder.expandInputBySchema("", "microsoft")
    )
    private var candidates by mutableStateOf<List<RichCandidate>>(emptyList())
    private var highlightedIndex by mutableIntStateOf(0)
    private var lastNeuralLatencyMs by mutableStateOf<Int?>(null)

    // Progressive partial commit, inline composing tracking & 96-char context state
    private var rollingCtx: String = ""
    private var partialPrefixText: String = ""
    private val partialSyllables = ArrayList<String>()
    private var quoteDoubleOpen = true
    private var hadInlineComposingInEditor = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        reloadPreferences(sp)
        if (key == PREF_MODEL_EPOCH && ::engineBridge.isInitialized) {
            initNativeEngine()
        }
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
                if (!rawInput.contains("[")) {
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
                currentInputConnection?.commitText(resolved, 1)
                appendCommittedContext(resolved)
            }
        }

        override fun onCommitSymbolText(text: String) {
            if (text.isEmpty()) return
            if (rawInput.isNotEmpty()) {
                flushComposeAndCommitPunctuation(text)
            } else {
                currentInputConnection?.commitText(text, 1)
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
            clearComposeState(finishComposingInEditor = true)
        }

        override fun onSpaceTap() {
            handleSpaceKey()
        }

        override fun onSpaceCursorMove(deltaSteps: Int) {
            if (deltaSteps < 0) {
                repeat(min(abs(deltaSteps), 6)) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
                }
            } else if (deltaSteps > 0) {
                repeat(min(abs(deltaSteps), 6)) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
                }
            }
        }

        override fun onEnterTap() {
            handleEnterKey()
        }

        override fun onShiftTap() {
            handleShiftTap()
        }

        override fun onToggleLanguage() {
            if (rawInput.isNotEmpty()) {
                commitRawBuffer()
            }
            val nextEnglish = !englishMode
            englishMode = nextEnglish
            if (inputMode == GboardInputMode.NORMAL) {
                userPreferredEnglishMode = nextEnglish
            }
            shiftState = GboardShiftState.OFF
            lastShiftTapElapsedMs = 0L
            moreCandidatesExpanded = false
            singleCharFilter = false
            if (currentLayer != GboardLayer.PRIME) {
                currentLayer = GboardLayer.PRIME
            }
        }

        override fun onLongPressLanguagePicker() {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showInputMethodPicker()
        }

        override fun onSwitchLayer(layer: GboardLayer) {
            currentLayer = layer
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

        override fun onToggleMoreCandidates() {
            if (candidates.isEmpty() && !moreCandidatesExpanded) return
            moreCandidatesExpanded = !moreCandidatesExpanded
            if (!moreCandidatesExpanded) {
                singleCharFilter = false
            }
        }

        override fun onToggleSingleCharFilter() {
            singleCharFilter = !singleCharFilter
        }

        override fun onOpenSettings() {
            clearComposeState(finishComposingInEditor = true)
            val intent = Intent(this@NeximeInputMethodService, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(intent) }
        }

        override fun onToggleNumberRow() {
            val next = !showNumberRow
            showNumberRow = next
            prefs.edit().putBoolean(PREF_SHOW_NUMBER_ROW, next).apply()
        }

        override fun onToggleShuangpinHints() {
            val next = !showShuangpinHints
            showShuangpinHints = next
            prefs.edit().putBoolean(PREF_SHOW_SHUANGPIN_HINTS, next).apply()
        }

        override fun onCycleThemeMode() {
            val next = when (themeMode) {
                "system" -> "dark"
                "dark" -> "light"
                else -> "system"
            }
            themeMode = next
            prefs.edit().putString(PREF_THEME_MODE, next).apply()
        }

        override fun onTriggerAuxOrSlash() {
            if (rawInput.isNotEmpty() && !englishMode && !rawInput.contains("[")) {
                rawInput += "["
                runTranslationPipeline()
            } else if (rawInput.isEmpty()) {
                rawInput = "/"
                runTranslationPipeline()
            }
        }

        override fun onHideKeyboard() {
            moreCandidatesExpanded = false
            singleCharFilter = false
            requestHideSelf(0)
        }
    }

    private fun initNativeEngine() {
        val modelsDir = File(filesDir, "models")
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

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        reloadPreferences(prefs)

        val modelsDir = NeximeAssetInstaller.ensureBundledAssetsExtracted(this)
        val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
        val singleCharsFile = File(modelsDir, "single_chars.json")
        val customPhrasesFile = File(modelsDir, "custom_phrases.json")

        phaseZeroLexicon = AndroidPhaseZeroLexicon(
            sqliteFile = sqliteFile,
            singleCharsFile = singleCharsFile,
            customPhrasesFile = customPhrasesFile
        )
        engineBridge = NativeEngineBridge()
        initNativeEngine()

        // If this APK bundles Qwen3-0.6B GGUF inside assets/models/, extract asynchronously on IO thread
        NeximeAssetInstaller.ensureBundledGgufExtractedAsync(applicationContext) { extracted ->
            if (extracted && !engineBridge.isInitialized) {
                mainScope.launch { initNativeEngine() }
            }
        }

        pluginBridge = QuickJsPluginBridge(
            context = this,
            onCommitText = { text -> commitFinalText(text) },
            onReplaceInput = { next -> replaceRawInput(next) },
            onSelectSchema = { nextSchema ->
                prefs.edit().putString(PREF_SCHEMA_ID, nextSchema).apply()
                schemaId = nextSchema
                clearComposeState(finishComposingInEditor = true)
            }
        )
    }

    private fun reloadPreferences(sp: SharedPreferences) {
        val prevSchema = schemaId
        val nextSchema = sp.getString(PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
        schemaId = if (ShuangpinDecoder.SCHEMAS.containsKey(nextSchema)) nextSchema else "microsoft"
        typoTolerant = sp.getBoolean(PREF_TYPO_TOLERANT, true)
        hapticEnabled = sp.getBoolean(PREF_HAPTIC_ENABLED, true)
        showNumberRow = sp.getBoolean(PREF_SHOW_NUMBER_ROW, false)
        showShuangpinHints = sp.getBoolean(PREF_SHOW_SHUANGPIN_HINTS, false)

        val nextInline = sp.getBoolean(PREF_INLINE_COMPOSING, false)
        if (inlineComposing && !nextInline && hadInlineComposingInEditor) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
            hadInlineComposingInEditor = false
        } else if (!inlineComposing && nextInline && rawInput.isNotEmpty()) {
            val preedit = currentExpanded.inlinePreedit.ifEmpty { rawInput }
            currentInputConnection?.setComposingText(preedit, 1)
            hadInlineComposingInEditor = true
        }
        inlineComposing = nextInline

        val rawTheme = sp.getString(PREF_THEME_MODE, "system") ?: "system"
        themeMode = if (rawTheme == "dark" || rawTheme == "light") rawTheme else "system"

        if (prevSchema != schemaId && rawInput.isNotEmpty() && ::phaseZeroLexicon.isInitialized) {
            runTranslationPipeline()
        }
    }

    override fun onCreateInputView(): View {
        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeViewModelStoreOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }

        return ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@NeximeInputMethodService)
            setViewTreeViewModelStoreOwner(this@NeximeInputMethodService)
            setViewTreeSavedStateRegistryOwner(this@NeximeInputMethodService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val schema = ShuangpinDecoder.getSchema(schemaId)
                val composingPreedit = if (rawInput.isNotEmpty()) {
                    currentExpanded.inlinePreedit.ifEmpty { rawInput }
                } else {
                    ""
                }
                val uiState = GboardUiState(
                    schema = schema,
                    layer = currentLayer,
                    englishMode = englishMode,
                    shiftState = shiftState,
                    editorAction = editorAction,
                    inputMode = inputMode,
                    themeMode = themeMode,
                    showNumberRow = showNumberRow,
                    showShuangpinHints = showShuangpinHints,
                    inlineComposing = inlineComposing,
                    moreCandidatesExpanded = moreCandidatesExpanded,
                    singleCharFilter = singleCharFilter,
                    rawInput = rawInput,
                    composingPreedit = composingPreedit,
                    candidates = candidates,
                    highlightedIndex = highlightedIndex,
                    neuralLatencyMs = lastNeuralLatencyMs
                )
                GboardImeRoot(
                    state = uiState,
                    callbacks = keyboardCallbacks
                )
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        val inputType = info?.inputType ?: InputType.TYPE_CLASS_TEXT
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION

        val isDigitField = inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME

        currentLayer = if (isDigitField) GboardLayer.DIGIT else GboardLayer.PRIME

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

        englishMode = when (detectedMode) {
            GboardInputMode.PASSWORD,
            GboardInputMode.EMAIL,
            GboardInputMode.URI -> true
            GboardInputMode.NORMAL -> userPreferredEnglishMode
        }

        editorAction = resolveEditorAction(info)
        shiftState = GboardShiftState.OFF
        lastShiftTapElapsedMs = 0L
        moreCandidatesExpanded = false
        singleCharFilter = false
        hadInlineComposingInEditor = false
        clearComposeState(finishComposingInEditor = false)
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
        clearComposeState(finishComposingInEditor = true)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        // Mobile battery & RAM guardrail: immediately hibernate Qwen3 GGUF when keyboard hides
        engineBridge.hibernate(reason = "onFinishInputView")
        super.onFinishInputView(finishingInput)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        engineBridge.onTrimMemory(level)
    }

    override fun onDestroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        mainScope.cancel()
        pluginBridge.close()
        phaseZeroLexicon.close()
        engineBridge.close()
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
     * Reads up to 96 characters before the cursor from the target Android editor,
     * falling back to `rollingCtx` and appending uncommitted `partialPrefixText`.
     */
    private fun resolveEffectiveContext(): String {
        val editorBefore = currentInputConnection
            ?.getTextBeforeCursor(MAX_CTX_CHARS, 0)
            ?.toString()
            .orEmpty()

        var base = if (editorBefore.isNotEmpty()) {
            utf8Tail(editorBefore, MAX_CTX_CHARS).also { rollingCtx = it }
        } else {
            rollingCtx
        }

        if (partialPrefixText.isNotEmpty()) {
            var toAppend = partialPrefixText
            for (len in partialPrefixText.length downTo 1) {
                val prefix = partialPrefixText.substring(0, len)
                if (base.endsWith(prefix)) {
                    toAppend = partialPrefixText.substring(len)
                    break
                }
            }
            base += toAppend
        }
        return utf8Tail(base, MAX_CTX_CHARS)
    }

    private fun utf8Tail(text: String, maxChars: Int): String {
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount <= maxChars) return text
        val startOffset = text.offsetByCodePoints(text.length, -maxChars)
        return text.substring(startOffset)
    }

    private fun appendCommittedContext(text: String) {
        if (text.isEmpty()) return
        rollingCtx = utf8Tail(rollingCtx + text, MAX_CTX_CHARS)
    }

    private fun popCommittedContext() {
        if (rollingCtx.isEmpty()) return
        val cpCount = rollingCtx.codePointCount(0, rollingCtx.length)
        val endOffset = rollingCtx.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
        rollingCtx = rollingCtx.substring(0, endOffset)
    }

    private fun handleSoftKeyChar(ch: Char) {
        val isUpperActive = shiftState != GboardShiftState.OFF

        if (englishMode) {
            val out = if (ch.isLetter()) {
                val c = if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                consumeOneShotShiftIfNeeded()
                c.toString()
            } else {
                ch.toString()
            }
            currentInputConnection?.commitText(out, 1)
            appendCommittedContext(out)
            return
        }

        // Semicolon disambiguation: Microsoft & Sogou Shuangpin consume `;` as `ing` on valid odd initials
        if (ch == ';') {
            if (ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(rawInput, schemaId)) {
                rawInput += ";"
                runTranslationPipeline()
            } else {
                flushComposeAndCommitPunctuation("；")
            }
            return
        }

        // Chinese punctuation when idle
        if (rawInput.isEmpty() && (ch == ',' || ch == '.' || ch == '?' || ch == '!' || ch == '"')) {
            val mapped = mapChinesePunctuation(ch)
            currentInputConnection?.commitText(mapped, 1)
            appendCommittedContext(mapped)
            return
        }

        // Auxiliary filter `[` / `` ` `` or slash `/` command or standard Shuangpin letters
        if (ch.isLetter() || ch == '\'' || ch == '[' || ch == '`' ||
            (rawInput.isEmpty() && (ch == '/' || ch == '=')) ||
            rawInput.startsWith("/") || rawInput.startsWith("=")
        ) {
            val normalized = if (isUpperActive && ch.isLetter() && !rawInput.startsWith("/")) {
                // Uppercase tap inside Chinese mode commits raw English letter if buffer is empty
                if (rawInput.isEmpty()) {
                    consumeOneShotShiftIfNeeded()
                    val upper = ch.uppercaseChar().toString()
                    currentInputConnection?.commitText(upper, 1)
                    appendCommittedContext(upper)
                    return
                }
                consumeOneShotShiftIfNeeded()
                ch.lowercaseChar()
            } else {
                val c = if (rawInput.startsWith("/")) {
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
            rawInput += normalized
            runTranslationPipeline()
            return
        }

        flushComposeAndCommitPunctuation(mapChinesePunctuation(ch))
    }

    private fun replaceRawInput(nextInput: String) {
        rawInput = nextInput
        if (rawInput.isEmpty()) {
            clearComposeState(finishComposingInEditor = true)
        } else {
            runTranslationPipeline()
        }
    }

    private fun syncEditorComposing(preeditText: String) {
        val ic = currentInputConnection ?: return
        if (inlineComposing) {
            ic.setComposingText(preeditText, 1)
            hadInlineComposingInEditor = true
        } else if (hadInlineComposingInEditor) {
            ic.setComposingText("", 1)
            ic.finishComposingText()
            hadInlineComposingInEditor = false
        }
    }

    private fun runTranslationPipeline() {
        val gen = composeGenCounter.incrementAndGet()

        if (rawInput.isEmpty()) {
            clearComposeState(finishComposingInEditor = true)
            return
        }

        val schema = ShuangpinDecoder.getSchema(schemaId)

        // Command mode (`/schema`, `/time`, `/color`, etc.)
        if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
            val cmdExpanded = ExpandedInput(
                syllables = emptyList(),
                spans = emptyList(),
                expandedPinyin = "",
                cleanPinyin = "",
                displayPreedit = rawInput,
                inlinePreedit = rawInput
            )
            currentExpanded = cmdExpanded
            syncEditorComposing(rawInput)
            val syncCmds = pluginBridge.evaluateBuiltinCommandsSync(rawInput, schemaId)
            candidates = syncCmds
            highlightedIndex = 0
            lastNeuralLatencyMs = null

            val ctxSnapshot = resolveEffectiveContext()
            mainScope.launch {
                val jsCands = pluginBridge.queryJsTranslators(rawInput, ctxSnapshot, cmdExpanded, schemaId)
                if (composeGenCounter.get() == gen && jsCands.isNotEmpty()) {
                    candidates = mergeAndRankCandidates(candidates, jsCands)
                }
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

        // Phase 0 (< 2ms synchronous SQLite + DAG sentence composer + Wubi aux recall)
        val syncCands = phaseZeroLexicon.querySync(expanded, rawInput, schemaId, limit = 32)
        candidates = if (syncCands.isNotEmpty()) {
            syncCands
        } else {
            listOf(
                RichCandidate(
                    id = "fallback_raw",
                    text = expanded.cleanPinyin.ifEmpty { rawInput },
                    score = 10.0,
                    source = "raw_fallback",
                    consumedSyllables = expanded.syllables.size
                )
            )
        }

        // Phase 1 (220ms pause-debounced Qwen3-0.6B neural beam + hybrid rerank via JNI)
        val surroundingCtx = resolveEffectiveContext()
        engineBridge.schedulePrediction(
            composeGeneration = gen,
            surroundingCtx = surroundingCtx,
            expanded = expanded,
            schema = schema,
            typoTolerant = typoTolerant
        ) { resultGen, neuralCandidates, latencyMs ->
            if (composeGenCounter.get() != resultGen) return@schedulePrediction
            lastNeuralLatencyMs = latencyMs
            candidates = mergeAndRankCandidates(syncCands, neuralCandidates)
        }
    }

    private fun mergeAndRankCandidates(
        primary: List<RichCandidate>,
        secondary: List<RichCandidate>
    ): List<RichCandidate> {
        val byText = LinkedHashMap<String, RichCandidate>()
        for (cand in (secondary + primary)) {
            val prev = byText[cand.text]
            if (prev == null) {
                byText[cand.text] = cand
            } else {
                val winner = if (cand.score >= prev.score) cand else prev
                val runnerUp = if (winner === cand) prev else cand
                val mergedSource = when {
                    winner.source == "qwen_daemon" || runnerUp.source == "qwen_daemon" -> "qwen_daemon"
                    winner.source == "user_dict" || runnerUp.source == "user_dict" -> "user_dict"
                    winner.source == "lexicon_acg" || runnerUp.source == "lexicon_acg" -> "lexicon_acg"
                    else -> winner.source
                }
                byText[cand.text] = winner.copy(
                    score = maxOf(cand.score, prev.score),
                    source = mergedSource,
                    comment = winner.comment.ifEmpty { runnerUp.comment },
                    consumedSyllables = winner.consumedSyllables ?: runnerUp.consumedSyllables
                )
            }
        }
        return byText.values.sortedByDescending { it.score }
    }

    private fun selectCandidateAt(index: Int) {
        val cand = candidates.getOrNull(index) ?: candidates.firstOrNull()
        if (cand == null) {
            commitRawBuffer()
        } else {
            commitCandidate(cand)
        }
    }

    /**
     * Commits the exact tapped `RichCandidate` directly (supporting filtered `singleCharFilter`
     * selections in `more_candidates`), preserving Rime/Desktop-identical progressive partial
     * selection when `cand.consumedSyllables < currentExpanded.spans.size`, and auto-closing
     * `moreCandidatesExpanded` when composition finishes.
     */
    private fun commitCandidate(cand: RichCandidate) {
        val action = cand.action
        when (action?.type) {
            CandidateActionType.REPLACE_INPUT -> {
                replaceRawInput(action.newInput.orEmpty())
                return
            }
            CandidateActionType.COPY_IMAGE -> {
                action.imagePath?.let { pluginBridge.copyImageToAndroidClipboard(it) }
                val fallback = action.commitText.orEmpty()
                if (fallback.isNotEmpty()) commitFinalText(fallback) else clearComposeState(true)
                return
            }
            CandidateActionType.PLUGIN_ACTION -> {
                pluginBridge.handlePluginAction(action)
                return
            }
            CandidateActionType.NOOP -> return
            else -> Unit
        }

        val commitText = action?.commitText ?: cand.text
        val spans = currentExpanded.spans
        val totalSyls = spans.size
        val consumed = cand.consumedSyllables

        // Progressive partial selection (`consumedSyllables < spans.size`)
        if (consumed != null && consumed in 1 until totalSyls) {
            val nextSpanStart = spans[consumed].rawStart
            val remainingRaw = rawInput.substring(nextSpanStart).trimStart('\'')
            if (remainingRaw.isNotEmpty()) {
                currentInputConnection?.commitText(commitText, 1)
                hadInlineComposingInEditor = false
                partialPrefixText += commitText
                partialSyllables.addAll(currentExpanded.syllables.take(consumed))
                appendCommittedContext(commitText)
                rawInput = remainingRaw
                runTranslationPipeline()
                return
            }
        }

        commitFinalText(commitText)
    }

    private fun commitFinalText(text: String) {
        val ic = currentInputConnection
        ic?.beginBatchEdit()
        ic?.commitText(text, 1)
        ic?.endBatchEdit()
        hadInlineComposingInEditor = false
        appendCommittedContext(text)
        clearComposeState(finishComposingInEditor = false)
    }

    private fun commitRawBuffer() {
        val raw = rawInput
        if (raw.isNotEmpty()) {
            currentInputConnection?.commitText(raw, 1)
            hadInlineComposingInEditor = false
            appendCommittedContext(raw)
        }
        clearComposeState(finishComposingInEditor = false)
    }

    private fun flushComposeAndCommitPunctuation(punct: String) {
        if (rawInput.isNotEmpty()) {
            val topCand = candidates.getOrNull(highlightedIndex)?.text ?: rawInput
            currentInputConnection?.commitText(topCand + punct, 1)
            hadInlineComposingInEditor = false
            appendCommittedContext(topCand + punct)
            clearComposeState(finishComposingInEditor = false)
        } else {
            currentInputConnection?.commitText(punct, 1)
            appendCommittedContext(punct)
        }
    }

    private fun handleBackspace() {
        if (rawInput.isNotEmpty()) {
            rawInput = rawInput.dropLast(1)
            if (rawInput.isEmpty()) {
                clearComposeState(finishComposingInEditor = true)
            } else {
                runTranslationPipeline()
            }
            return
        }
        currentInputConnection?.deleteSurroundingText(1, 0)
        popCommittedContext()
    }

    private fun handleSpaceKey() {
        if (rawInput.isNotEmpty()) {
            selectCandidateAt(highlightedIndex)
        } else {
            currentInputConnection?.commitText(" ", 1)
            appendCommittedContext(" ")
        }
    }

    private fun handleEnterKey() {
        if (rawInput.isNotEmpty()) {
            commitRawBuffer()
            return
        }
        val ic = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val actionId = (editorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = ((editorInfo?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!noEnterAction && actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(actionId)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    private fun clearComposeState(finishComposingInEditor: Boolean) {
        composeGenCounter.incrementAndGet()
        if (::engineBridge.isInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        if (finishComposingInEditor && hadInlineComposingInEditor) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        hadInlineComposingInEditor = false
        rawInput = ""
        partialPrefixText = ""
        partialSyllables.clear()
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
        if (!englishMode) {
            when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                    val ch = ('a'.code + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                    if (event.isShiftPressed && shiftState == GboardShiftState.OFF) {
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
                    if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                        handleSoftKeyChar('[')
                        return true
                    }
                }
                KeyEvent.KEYCODE_GRAVE -> {
                    if (rawInput.isNotEmpty() && !event.isShiftPressed) {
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
                    }
                }
                KeyEvent.KEYCODE_SPACE -> {
                    if (rawInput.isNotEmpty()) {
                        handleSpaceKey()
                        return true
                    }
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (rawInput.isNotEmpty()) {
                        commitRawBuffer()
                        return true
                    }
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (rawInput.isNotEmpty()) {
                        clearComposeState(finishComposingInEditor = true)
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
