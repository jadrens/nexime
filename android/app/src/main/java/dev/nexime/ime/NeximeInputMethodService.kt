package dev.nexime.ime

import android.content.Context
import android.content.SharedPreferences
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/**
 * Production Android `InputMethodService` for Nexime.
 *
 * Parity highlights with Desktop Linux (`fcitx5-bridge` + `@nexime/core` + `panel-ui`):
 * 1. **96-character surrounding context**: `currentInputConnection?.getTextBeforeCursor(96, 0)`
 *    merged with progressive `partialPrefixText` and `rollingCtx`.
 * 2. **Inline underlined preedit**: `setComposingText(expanded.inlinePreedit, 1)` renders
 *    spaced Shuangpin pairs (`ni hk`, `bz j;`) directly inside the target app's editor.
 * 3. **Progressive partial selection**: Selecting a candidate with `consumedSyllables < spans.size`
 *    commits the prefix Hanzi immediately and slices `rawInput` at `spans[consumed].rawStart`.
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
        const val PREF_FORCE_SEMICOLON_KEY = "force_semicolon_key"
        const val PREF_HAPTIC_ENABLED = "haptic_enabled"
        const val PREF_MODEL_EPOCH = "model_epoch"

        private const val MAX_CTX_CHARS = 96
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

    // Observable Compose UI state
    private var schemaId by mutableStateOf("microsoft")
    private var typoTolerant by mutableStateOf(true)
    private var forceSemicolonKey by mutableStateOf(false)
    private var hapticEnabled by mutableStateOf(true)
    private var englishMode by mutableStateOf(false)
    private var shiftUppercase by mutableStateOf(false)

    private var rawInput by mutableStateOf("")
    private var currentExpanded by mutableStateOf(
        ShuangpinDecoder.expandInputBySchema("", "microsoft")
    )
    private var candidates by mutableStateOf<List<RichCandidate>>(emptyList())
    private var highlightedIndex by mutableIntStateOf(0)
    private var lastNeuralLatencyMs by mutableStateOf<Int?>(null)

    // Progressive partial commit & 96-char context state
    private var rollingCtx: String = ""
    private var partialPrefixText: String = ""
    private val partialSyllables = ArrayList<String>()
    private var quoteDoubleOpen = true

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        reloadPreferences(sp)
        if (key == PREF_MODEL_EPOCH && ::engineBridge.isInitialized) {
            initNativeEngine()
        }
    }

    private fun initNativeEngine() {
        val modelsDir = File(filesDir, "models")
        val ggufFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
        val typoGraphFile = File(modelsDir, "typo_graph.json")
        engineBridge.initialize(
            NativeEngineConfig(
                modelPath = ggufFile.absolutePath,
                lexiconPath = sqliteFile.absolutePath,
                typoGraphPath = typoGraphFile.absolutePath,
                nThreads = 3,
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
        val nextSchema = sp.getString(PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
        schemaId = if (ShuangpinDecoder.SCHEMAS.containsKey(nextSchema)) nextSchema else "microsoft"
        typoTolerant = sp.getBoolean(PREF_TYPO_TOLERANT, true)
        forceSemicolonKey = sp.getBoolean(PREF_FORCE_SEMICOLON_KEY, false)
        hapticEnabled = sp.getBoolean(PREF_HAPTIC_ENABLED, true)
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
                NeximeKeyboardPanel(
                    schema = schema,
                    englishMode = englishMode,
                    shiftUppercase = shiftUppercase,
                    showSemicolonKey = schema.usesSemicolon || forceSemicolonKey,
                    rawInput = rawInput,
                    displayPreedit = currentExpanded.displayPreedit,
                    candidates = candidates,
                    highlightedIndex = highlightedIndex,
                    latencyMs = lastNeuralLatencyMs,
                    onCandidateTap = { idx -> selectCandidateAt(idx) },
                    onCharacterKey = { ch -> handleSoftKeyChar(ch) },
                    onBackspace = { handleBackspace() },
                    onSpace = { handleSpaceKey() },
                    onEnter = { handleEnterKey() },
                    onToggleLanguage = {
                        if (rawInput.isNotEmpty()) {
                            commitRawBuffer()
                        }
                        englishMode = !englishMode
                        shiftUppercase = false
                    },
                    onToggleShift = {
                        shiftUppercase = !shiftUppercase
                    }
                )
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        // Automatically switch to English passthrough on password / URI / email fields
        val variation = (info?.inputType ?: 0) and InputType.TYPE_MASK_VARIATION
        val isPasswordOrUri = variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_URI ||
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        if (isPasswordOrUri) {
            englishMode = true
        }
        clearComposeState(finishComposingInEditor = false)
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
    // 96-Char Context & Inline Composing Pipeline (Desktop Parity)
    // =========================================================================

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
        performLightHaptic()

        if (englishMode) {
            val out = if (shiftUppercase && ch.isLetter()) ch.uppercaseChar().toString() else ch.toString()
            shiftUppercase = false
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
            val normalized = if (shiftUppercase && ch.isLetter() && !rawInput.startsWith("/")) {
                // Uppercase tap inside Chinese mode commits raw English letter if buffer is empty
                if (rawInput.isEmpty()) {
                    shiftUppercase = false
                    val upper = ch.uppercaseChar().toString()
                    currentInputConnection?.commitText(upper, 1)
                    appendCommittedContext(upper)
                    return
                }
                ch.lowercaseChar()
            } else {
                if (rawInput.startsWith("/")) ch else ch.lowercaseChar()
            }
            shiftUppercase = false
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

    private fun runTranslationPipeline() {
        val gen = composeGenCounter.incrementAndGet()
        val ic = currentInputConnection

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
            ic?.setComposingText(rawInput, 1)
            val syncCmds = pluginBridge.evaluateBuiltinCommandsSync(rawInput, schemaId)
            candidates = syncCmds
            highlightedIndex = 0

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

        // Render underlined inline preedit (`ni hk` / `bz j;`) directly inside the target EditText
        ic?.setComposingText(expanded.inlinePreedit, 1)

        // Phase 0 (< 2ms synchronous SQLite + DAG sentence composer + Wubi aux recall)
        val syncCands = phaseZeroLexicon.querySync(expanded, rawInput, schemaId)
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

    /**
     * Commits the selected candidate, supporting Rime/Desktop-identical progressive partial
     * selection when `cand.consumedSyllables < currentExpanded.spans.size`.
     */
    private fun selectCandidateAt(index: Int) {
        performLightHaptic()
        val cand = candidates.getOrNull(index) ?: candidates.firstOrNull()
        if (cand == null) {
            commitRawBuffer()
            return
        }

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
        appendCommittedContext(text)
        clearComposeState(finishComposingInEditor = false)
    }

    private fun commitRawBuffer() {
        val raw = rawInput
        if (raw.isNotEmpty()) {
            currentInputConnection?.commitText(raw, 1)
            appendCommittedContext(raw)
        }
        clearComposeState(finishComposingInEditor = false)
    }

    private fun flushComposeAndCommitPunctuation(punct: String) {
        if (rawInput.isNotEmpty()) {
            val topCand = candidates.getOrNull(highlightedIndex)?.text ?: rawInput
            currentInputConnection?.commitText(topCand + punct, 1)
            appendCommittedContext(topCand + punct)
            clearComposeState(finishComposingInEditor = false)
        } else {
            currentInputConnection?.commitText(punct, 1)
            appendCommittedContext(punct)
        }
    }

    private fun handleBackspace() {
        performLightHaptic()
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
        performLightHaptic()
        if (rawInput.isNotEmpty()) {
            selectCandidateAt(highlightedIndex)
        } else {
            currentInputConnection?.commitText(" ", 1)
            appendCommittedContext(" ")
        }
    }

    private fun handleEnterKey() {
        performLightHaptic()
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
        engineBridge.cancelPendingPrediction()
        if (finishComposingInEditor && rawInput.isNotEmpty()) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        rawInput = ""
        partialPrefixText = ""
        partialSyllables.clear()
        currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
        candidates = emptyList()
        highlightedIndex = 0
        lastNeuralLatencyMs = null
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
        '"' -> {
            val q = if (quoteDoubleOpen) "“" else "”"
            quoteDoubleOpen = !quoteDoubleOpen
            q
        }
        else -> ch.toString()
    }

    private fun performLightHaptic() {
        if (!hapticEnabled) return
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

    // Physical / Bluetooth Keyboard Interception (Tablet & Emulator Parity)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event == null || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
            return super.onKeyDown(keyCode, event)
        }
        if (!englishMode) {
            when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                    val ch = ('a'.code + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                    shiftUppercase = event.isShiftPressed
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

// =============================================================================
// Jetpack Compose Candidate Bar & 26-Key Shuangpin QWERTY Touch Keyboard
// =============================================================================

private val NxPanelBg = Color(0xFF16181C)
private val NxPillBarBg = Color(0xFF202226)
private val NxActiveBlue = Color(0xFF2F65F5)
private val NxKeyBg = Color(0xFF2A2D34)
private val NxKeyFuncBg = Color(0xFF202329)
private val NxTextPrimary = Color(0xFFF2F4F8)
private val NxTextSecondary = Color(0xFF868E9C)
private val NxBorderSubtle = Color(0x24FFFFFF)

/**
 * Source background tinting matching Desktop `panel-ui/src/styles/panel.css` (Zero Text-Tag Clutter).
 */
private fun candidateTintForSource(source: String, isActive: Boolean): Color {
    if (isActive) return NxActiveBlue
    return when (source) {
        "qwen_daemon" -> Color(0x246366F1)      // Indigo neural tint
        "user_dict" -> Color(0x2610B981)        // Emerald user dict tint
        "user_dict_prefix" -> Color(0x26F59E0B) // Amber prefix tint
        "lexicon_acg" -> Color(0x26EC4899)      // Pink Moegirl/ACG tint
        "lexicon_fuzzy" -> Color(0x2138BDF8)    // Sky fuzzy tint
        else -> Color.Transparent
    }
}

private fun parseColorHexOrNull(hex: String?): Color? {
    if (hex == null || !hex.startsWith("#") || hex.length != 7) return null
    return runCatching {
        Color(android.graphics.Color.parseColor(hex))
    }.getOrNull()
}

@Composable
fun NeximeKeyboardPanel(
    schema: SchemaDefinition,
    englishMode: Boolean,
    shiftUppercase: Boolean,
    showSemicolonKey: Boolean,
    rawInput: String,
    displayPreedit: String,
    candidates: List<RichCandidate>,
    highlightedIndex: Int,
    latencyMs: Int?,
    onCandidateTap: (Int) -> Unit,
    onCharacterKey: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit,
    onToggleLanguage: () -> Unit,
    onToggleShift: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(NxPanelBg)
            .navigationBarsPadding()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // 1. Compact Single-Row Pill Candidate Bar (#202226 dark pill + #2f65f5 active pill)
        NeximeCandidateBar(
            schema = schema,
            englishMode = englishMode,
            rawInput = rawInput,
            displayPreedit = displayPreedit,
            candidates = candidates,
            highlightedIndex = highlightedIndex,
            latencyMs = latencyMs,
            onCandidateTap = onCandidateTap
        )

        // 2. Row 1: Q W E R T Y U I O P
        KeyRow {
            for (ch in "qwertyuiop") {
                ShuangpinLetterKey(
                    letter = ch,
                    schemaId = schema.id,
                    englishMode = englishMode,
                    uppercase = shiftUppercase,
                    onClick = { onCharacterKey(ch) }
                )
            }
        }

        // 3. Row 2: A S D F G H J K L (+ optional `;` for Microsoft / Sogou `ing`)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (showSemicolonKey && !englishMode) 0.dp else 14.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for (ch in "asdfghjkl") {
                ShuangpinLetterKey(
                    letter = ch,
                    schemaId = schema.id,
                    englishMode = englishMode,
                    uppercase = shiftUppercase,
                    onClick = { onCharacterKey(ch) }
                )
            }
            if (showSemicolonKey && !englishMode) {
                ShuangpinLetterKey(
                    letter = ';',
                    schemaId = schema.id,
                    englishMode = false,
                    uppercase = false,
                    onClick = { onCharacterKey(';') }
                )
            }
        }

        // 4. Row 3: Shift + Z X C V B N M + Backspace
        KeyRow {
            FunctionKey(
                label = if (shiftUppercase) "⬆" else "⇧",
                weight = 1.35f,
                highlighted = shiftUppercase,
                onClick = onToggleShift
            )
            for (ch in "zxcvbnm") {
                ShuangpinLetterKey(
                    letter = ch,
                    schemaId = schema.id,
                    englishMode = englishMode,
                    uppercase = shiftUppercase,
                    onClick = { onCharacterKey(ch) }
                )
            }
            FunctionKey(
                label = "⌫",
                weight = 1.35f,
                onClick = onBackspace
            )
        }

        // 5. Row 4: Language Toggle + `/` Cmd + `[` Aux + Spacebar + Punctuation + Enter
        KeyRow {
            FunctionKey(
                label = if (englishMode) "En/中" else "中/En",
                weight = 1.3f,
                highlighted = !englishMode,
                onClick = onToggleLanguage
            )
            FunctionKey(
                label = if (rawInput.isNotEmpty() && !englishMode) "[" else "/",
                weight = 0.95f,
                onClick = {
                    onCharacterKey(if (rawInput.isNotEmpty() && !englishMode) '[' else '/')
                }
            )
            FunctionKey(
                label = if (englishMode) "," else "，",
                weight = 0.95f,
                onClick = { onCharacterKey(',') }
            )
            SpacebarKey(
                label = if (englishMode) {
                    "English"
                } else if (displayPreedit.isNotEmpty()) {
                    displayPreedit
                } else {
                    "${schema.shortName} · Nexime"
                },
                weight = 3.8f,
                onClick = onSpace
            )
            FunctionKey(
                label = if (englishMode) "." else "。",
                weight = 0.95f,
                onClick = { onCharacterKey('.') }
            )
            FunctionKey(
                label = "↵",
                weight = 1.4f,
                highlighted = rawInput.isNotEmpty(),
                onClick = onEnter
            )
        }
    }
}

@Composable
private fun NeximeCandidateBar(
    schema: SchemaDefinition,
    englishMode: Boolean,
    rawInput: String,
    displayPreedit: String,
    candidates: List<RichCandidate>,
    highlightedIndex: Int,
    latencyMs: Int?,
    onCandidateTap: (Int) -> Unit
) {
    val scrollState = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(NxPillBarBg)
            .border(1.dp, NxBorderSubtle, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (candidates.isEmpty()) {
            // Idle status pill: active schema + quick slash hint
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0x246366F1))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = if (englishMode) "En 直通" else schema.name,
                    color = NxTextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (englishMode) "Tap En/中 for Shuangpin" else "输入 /schema 切换方案 · 支持 [ 五笔辅助码",
                color = NxTextSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(scrollState),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                candidates.forEachIndexed { idx, cand ->
                    val isActive = idx == highlightedIndex
                    val pillBg = candidateTintForSource(cand.source, isActive)
                    Row(
                        modifier = Modifier
                            .height(28.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(pillBg)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { onCandidateTap(idx) }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "${idx + 1}",
                            color = if (isActive) Color.White else Color(0xFFC2C8D4),
                            fontSize = 11.5.sp,
                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold
                        )
                        parseColorHexOrNull(cand.rich?.colorHex)?.let { swatch ->
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .border(1.dp, Color(0x66FFFFFF), CircleShape)
                            )
                        }
                        Text(
                            text = cand.displayText ?: cand.text,
                            color = if (isActive) Color.White else NxTextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                        if (cand.comment.isNotEmpty()) {
                            Text(
                                text = cand.comment,
                                color = if (isActive) Color(0xD9FFFFFF) else NxTextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            if (latencyMs != null) {
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "${latencyMs}ms",
                    color = NxTextSecondary,
                    fontSize = 10.sp
                )
            } else if (rawInput.isNotEmpty() && displayPreedit.isNotEmpty()) {
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = schema.shortName,
                    color = NxTextSecondary,
                    fontSize = 10.5.sp
                )
            }
        }
    }
}

@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun RowScope.ShuangpinLetterKey(
    letter: Char,
    schemaId: String,
    englishMode: Boolean,
    uppercase: Boolean,
    onClick: () -> Unit
) {
    val hint = if (englishMode) null else ShuangpinDecoder.keycapHint(letter, schemaId)
    val mainLabel = when {
        letter == ';' -> ";"
        uppercase -> letter.uppercaseChar().toString()
        else -> letter.lowercaseChar().toString()
    }

    Box(
        modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(NxKeyBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 2.dp)
    ) {
        if (!hint.isNullOrEmpty()) {
            Text(
                text = hint,
                color = NxTextSecondary,
                fontSize = 8.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = Modifier.align(Alignment.TopEnd)
            )
        }
        Text(
            text = mainLabel,
            color = NxTextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.align(if (hint.isNullOrEmpty()) Alignment.Center else Alignment.BottomCenter)
        )
    }
}

@Composable
private fun RowScope.FunctionKey(
    label: String,
    weight: Float,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .weight(weight)
            .height(43.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (highlighted) NxActiveBlue else NxKeyFuncBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (highlighted) Color.White else NxTextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun RowScope.SpacebarKey(
    label: String,
    weight: Float,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .weight(weight)
            .height(43.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(NxKeyBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = NxTextSecondary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
