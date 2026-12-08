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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.Rect as AndroidRect
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Size
import android.view.HapticFeedbackConstants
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
import dev.nexime.ime.NeximeInputMethodService.*
import dev.nexime.ime.NeximeInputMethodService.Companion.IDLE_ZH_SMART_PUNCT_CHARS
import dev.nexime.ime.NeximeInputMethodService.Companion.SHIFT_DOUBLE_TAP_MS

// =========================================================================
// 96-Char Context, Shift/CapsLock & Composing Pipeline (Desktop + Android Parity)
// =========================================================================

internal fun NeximeInputMethodService.isLexiconQueryInFlight(): Boolean =
    rawInput.isNotEmpty() && publishedComposeGen != composeGenCounter.get() && lexiconQueryJob?.isActive == true

internal fun NeximeInputMethodService.enqueueBehindCommitBarrier(event: PendingInputEvent): Boolean {
    if (awaitingCommitGen != 0L) {
        if (pendingInputQueue.size < 32) {
            pendingInputQueue.addLast(event)
        }
        return true
    }
    return false
}

internal fun NeximeInputMethodService.armCommitBarrierAndEnqueue(event: PendingInputEvent): Boolean {
    if (awaitingCommitGen != 0L) {
        if (pendingInputQueue.size < 32) {
            pendingInputQueue.addLast(event)
        }
        return true
    }
    if (isLexiconQueryInFlight()) {
        awaitingCommitGen = composeGenCounter.get()
        if (isReplayingPendingQueue) {
            pendingInputQueue.addFirst(event)
        } else if (pendingInputQueue.size < 32) {
            pendingInputQueue.addLast(event)
        }
        return true
    }
    return false
}

internal fun NeximeInputMethodService.clearPendingInputBarrier() {
    awaitingCommitGen = 0L
    pendingInputQueue.clear()
}

internal fun NeximeInputMethodService.drainPendingInputQueue(completedGen: Long) {
    if (awaitingCommitGen != completedGen || isReplayingPendingQueue) return
    awaitingCommitGen = 0L
    isReplayingPendingQueue = true
    try {
        while (pendingInputQueue.isNotEmpty()) {
            val ev = pendingInputQueue.removeFirst()
            when (ev) {
                PendingInputEvent.CommitSpace -> handleSpaceKey()
                is PendingInputEvent.SelectCandidate -> selectCandidateAt(ev.index, ev.expectedText)
                is PendingInputEvent.SelectAsyncCandidate -> {
                    val match = asyncCandidates.getOrNull(ev.index)
                        ?.takeIf { ev.expectedText == null || it.text == ev.expectedText }
                        ?: ev.expectedText?.let { exp -> asyncCandidates.firstOrNull { it.text == exp } }
                        ?: ev.candidateSnapshot
                    if (match != null) {
                        commitCandidate(match)
                    }
                }
                is PendingInputEvent.FlushPunctuation -> flushComposeAndCommitPunctuation(ev.punct)
                is PendingInputEvent.WubiPushCommitAndAppend -> executeWubiPushCommitAndAppend(ev.nextChar)
                is PendingInputEvent.GlideFlushAndDecode -> handleGlideFinished(ev.points)
                is PendingInputEvent.SoftKeyChar -> handleSoftKeyChar(ev.ch)
                is PendingInputEvent.T9Digit -> handleT9DigitTap(ev.digit)
                PendingInputEvent.EnterKey -> handleEnterKey()
                PendingInputEvent.BackspaceKey -> handleBackspace()
                is PendingInputEvent.SecondarySymbol -> handleSecondarySymbol(ev.symbol)
                is PendingInputEvent.CommitSymbolText -> handleCommitSymbolText(ev.text)
                PendingInputEvent.TriggerAuxOrSlash -> handleTriggerAuxOrSlash()
            }
            if (awaitingCommitGen != 0L) {
                break
            }
        }
    } finally {
        isReplayingPendingQueue = false
    }
}

internal fun NeximeInputMethodService.handleSecondarySymbol(text: String) {
    if (text.isEmpty()) return
    if (enqueueBehindCommitBarrier(PendingInputEvent.SecondarySymbol(text))) return
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    if (text.length == 1 && isActiveUtilityToolChar(rawInput, text[0])) {
        val normalizedCh = normalizeUtilityToolChar(rawInput, text[0])
        handleSoftKeyChar(normalizedCh)
        return
    }
    if (text.length == 1 && text[0] in 'A'..'Z' && !englishMode) {
        if (rawInput.isNotEmpty() && rawInput.all { it in 'a'..'z' || it in 'A'..'Z' }) {
            showingNextWordPredictions = false
            rawInput += text[0]
            runTranslationPipeline()
            return
        }
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(text)
        } else {
            safeCommitText(text)
            appendCommittedContext(text)
        }
        updateAutoShiftState()
        return
    }
    if (
        !englishMode &&
        inputMode == NeximeInputMode.NORMAL &&
        rawInput.isEmpty() &&
        text == "=" &&
        overlayPanel == NeximeOverlayPanel.NONE &&
        currentLayer == NeximeLayer.PRIME
    ) {
        dismissNextWordPredictions()
        rawInput = "="
        runTranslationPipeline()
        return
    }
    if (text.length == 1 &&
        !englishMode &&
        inputMode == NeximeInputMode.NORMAL &&
        text[0] in '0'..'9' &&
        isMixedAlphanumericPrefix(rawInput)
    ) {
        showingNextWordPredictions = false
        rawInput += text[0]
        runTranslationPipeline()
        return
    }
    if (text == "[" && rawInput.isNotEmpty() && !englishMode && !isT9Active) {
        val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
        if (!isWubi && !rawInput.contains("[")) {
            rawInput += "["
            runTranslationPipeline()
        }
        return
    }
    if (text == "'" && rawInput.isNotEmpty() && !englishMode) {
        keyboardCallbacks.onInsertSyllableSplitAt(rawInput.length)
        return
    }
    val resolved = if (!englishMode && text == "\"") {
        if (chineseAutoPairEnabled) "“" else nextChineseDoubleQuote()
    } else {
        text
    }
    if (rawInput.isNotEmpty()) {
        flushComposeAndCommitPunctuation(resolved)
    } else {
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
            lastCommitWasAutoSpace = false
            appendToInlineTranslateSource(resolved)
            updateAutoShiftState()
        } else if (!commitTextWithAutoPairOrSmartPunct(resolved)) {
            lastCommitWasAutoSpace = false
            safeCommitText(resolved)
            appendCommittedContext(resolved)
            updateAutoShiftState()
        }
        triggerClausePunctLlmContinuationIfEligible(resolved)
    }
}

internal fun NeximeInputMethodService.handleCommitSymbolText(text: String) {
    if (text.isEmpty()) return
    if (enqueueBehindCommitBarrier(PendingInputEvent.CommitSymbolText(text))) return
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    if (overlayPanel == NeximeOverlayPanel.LATEX) {
        keyboardCallbacks.onCommitLatexLiteral(text)
        return
    }
    if (text.length == 1 && isActiveUtilityToolChar(rawInput, text[0])) {
        val normalizedCh = normalizeUtilityToolChar(rawInput, text[0])
        handleSoftKeyChar(normalizedCh)
        return
    }
    if (
        !englishMode &&
        inputMode == NeximeInputMode.NORMAL &&
        rawInput.isEmpty() &&
        text == "=" &&
        overlayPanel == NeximeOverlayPanel.NONE &&
        currentLayer == NeximeLayer.PRIME
    ) {
        dismissNextWordPredictions()
        rawInput = "="
        runTranslationPipeline()
        return
    }
    if (text.length == 1 &&
        !englishMode &&
        inputMode == NeximeInputMode.NORMAL &&
        text[0] in '0'..'9' &&
        isMixedAlphanumericPrefix(rawInput)
    ) {
        showingNextWordPredictions = false
        rawInput += text[0]
        runTranslationPipeline()
        return
    }
    if (rawInput.isNotEmpty()) {
        flushComposeAndCommitPunctuation(text)
    } else {
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
            lastCommitWasAutoSpace = false
            appendToInlineTranslateSource(text)
            updateAutoShiftState()
        } else if (!commitTextWithAutoPairOrSmartPunct(text)) {
            lastCommitWasAutoSpace = false
            safeCommitText(text)
            appendCommittedContext(text)
            updateAutoShiftState()
        }
        triggerClausePunctLlmContinuationIfEligible(text)
        if (moreCandidatesExpanded) {
            moreCandidatesExpanded = false
            singleCharFilter = false
            singleCharToneFilter = 0
            candidateLengthFilter = 0
        }
    }
}

internal fun NeximeInputMethodService.handleTriggerAuxOrSlash() {
    if (enqueueBehindCommitBarrier(PendingInputEvent.TriggerAuxOrSlash)) return
    forgetConfirmWord = null
    clearUndoChip()
    if (englishMode) {
        if (rawInput.isNotEmpty()) {
            flushComposeAndCommitPunctuation("/")
        } else {
            dismissNextWordPredictions()
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            if (isInlineTranslateCapturing()) {
                appendToInlineTranslateSource("/")
            } else {
                safeCommitText("/")
                appendCommittedContext("/")
            }
        }
        return
    }
    val schema = ShuangpinDecoder.getSchema(schemaId)
    if (rawInput.isNotEmpty() && schema.type != SchemaType.WUBI && !isT9Active && !rawInput.contains("[")) {
        rawInput += "["
        runTranslationPipeline()
    } else if (rawInput.isEmpty()) {
        dismissNextWordPredictions()
        rawInput = "/"
        runTranslationPipeline()
    }
}

internal fun NeximeInputMethodService.executeWubiPushCommitAndAppend(nextChar: Char) {
    consumeOneShotShiftIfNeeded()
    val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
    val chosen = currentCands.getOrNull(highlightedIndex) ?: currentCands.firstOrNull()
    val topWord = chosen?.takeIf { it.source != "raw_fallback" }?.text ?: rawInput
    if (topWord.isNotEmpty()) {
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(topWord)
            hadInlineComposingInEditor = false
        } else {
            safeCommitText(topWord)
            hadInlineComposingInEditor = false
            appendCommittedContext(topWord)
            if (
                !isPrivacyHardened &&
                containsCjkIdeograph(topWord) &&
                isAutocorrectAndNextWordInitialized
            ) {
                if (lastCommittedChineseWord.isNotEmpty()) {
                    autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, topWord)
                }
                lastCommittedChineseWord = topWord
            }
        }
    }
    clearComposeState(finishComposingInEditor = false)
    handleSoftKeyChar(nextChar)
}

internal fun NeximeInputMethodService.handleShiftTap() {
    shiftTriggeredByAutoCap = false
    currentWordStartedWithAutoShift = false
    val now = SystemClock.elapsedRealtime()
    when (shiftState) {
        NeximeShiftState.OFF -> {
            shiftState = NeximeShiftState.ONCE
            lastShiftTapElapsedMs = now
        }
        NeximeShiftState.ONCE -> {
            shiftState = if (now - lastShiftTapElapsedMs <= SHIFT_DOUBLE_TAP_MS) {
                NeximeShiftState.CAPS_LOCK
            } else {
                NeximeShiftState.OFF
            }
            lastShiftTapElapsedMs = 0L
        }
        NeximeShiftState.CAPS_LOCK -> {
            shiftState = NeximeShiftState.OFF
            lastShiftTapElapsedMs = 0L
        }
    }
}

internal fun NeximeInputMethodService.consumeOneShotShiftIfNeeded() {
    if (shiftState == NeximeShiftState.ONCE) {
        shiftState = NeximeShiftState.OFF
        shiftTriggeredByAutoCap = false
        lastShiftTapElapsedMs = 0L
    }
}

internal fun NeximeInputMethodService.updateAutoShiftState() {
    if (
        !autoCapEnabled ||
        !allowAutoCapFlag ||
        !englishMode ||
        englishLetterMode ||
        overlayPanel == NeximeOverlayPanel.LATEX ||
        inputMode != NeximeInputMode.NORMAL
    ) {
        if (englishLetterMode && shiftTriggeredByAutoCap) {
            shiftState = NeximeShiftState.OFF
            shiftTriggeredByAutoCap = false
            lastShiftTapElapsedMs = 0L
        }
        return
    }
    if (shiftState == NeximeShiftState.CAPS_LOCK || rawInput.isNotEmpty()) {
        return
    }
    val caps = runCatching {
        currentInputConnection?.getCursorCapsMode(currentEditorInputType) ?: 0
    }.getOrDefault(0)
    if (caps != 0) {
        shiftState = NeximeShiftState.ONCE
        shiftTriggeredByAutoCap = true
    } else {
        shiftState = NeximeShiftState.OFF
        shiftTriggeredByAutoCap = false
    }
    lastShiftTapElapsedMs = 0L
}

internal fun NeximeInputMethodService.handleT9DigitTap(digit: Char) {
    if (enqueueBehindCommitBarrier(PendingInputEvent.T9Digit(digit))) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }
    if (digit == '1') {
        if (rawInput.isNotEmpty() && !rawInput.endsWith('\'')) {
            focusedSyllableRawEnd = 0
            rawInput += "'"
            runT9TranslationPipeline()
        } else if (rawInput.isEmpty()) {
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
                appendToInlineTranslateSource("，")
            } else {
                val now = SystemClock.uptimeMillis()
                val ic = currentInputConnection
                val before = runCatching { ic?.getTextBeforeCursor(2, 0)?.toString().orEmpty() }.getOrDefault("")
                val rapidRepeat = (now - lastIdleT9Key1TapMs) in 1L..450L
                if (smartDigitPunctEnabled && before.lastOrNull()?.let { it in '0'..'9' } == true) {
                    safeCommitText(".")
                    appendCommittedContext(".")
                    lastIdleT9Key1TapMs = now
                    lastIdleT9Key1CycleStage = 1
                } else if (rapidRepeat && lastIdleT9Key1CycleStage == 1 && ic != null && before.endsWith("，")) {
                    markOwnEditorMutation()
                    runCatching {
                        ic.beginBatchEdit()
                        try {
                            ic.deleteSurroundingText(1, 0)
                            ic.commitText(".", 1)
                        } finally {
                            runCatching { ic.endBatchEdit() }
                        }
                    }
                    if (rollingCtx.endsWith("，")) rollingCtx = rollingCtx.dropLast(1)
                    appendCommittedContext(".")
                    lastIdleT9Key1TapMs = now
                    lastIdleT9Key1CycleStage = 2
                } else if (rapidRepeat && lastIdleT9Key1CycleStage == 2 && ic != null && before.endsWith(".")) {
                    markOwnEditorMutation()
                    runCatching {
                        ic.beginBatchEdit()
                        try {
                            ic.deleteSurroundingText(1, 0)
                            ic.commitText("。", 1)
                        } finally {
                            runCatching { ic.endBatchEdit() }
                        }
                    }
                    if (rollingCtx.endsWith(".")) rollingCtx = rollingCtx.dropLast(1)
                    appendCommittedContext("。")
                    lastIdleT9Key1TapMs = 0L
                    lastIdleT9Key1CycleStage = 0
                } else {
                    if (!commitTextWithAutoPairOrSmartPunct("，")) {
                        safeCommitText("，")
                        appendCommittedContext("，")
                    }
                    lastIdleT9Key1TapMs = now
                    lastIdleT9Key1CycleStage = 1
                    triggerClausePunctLlmContinuationIfEligible("，")
                }
            }
        }
        return
    }
    if (digit in '2'..'9') {
        lastIdleT9Key1TapMs = 0L
        lastIdleT9Key1CycleStage = 0
        focusedSyllableRawEnd = 0
        showingNextWordPredictions = false
        rawInput += digit
        runT9TranslationPipeline()
    }
}

internal fun NeximeInputMethodService.handleSoftKeyChar(ch: Char) {
    if (enqueueBehindCommitBarrier(PendingInputEvent.SoftKeyChar(ch))) return
    forgetConfirmWord = null
    clearUndoChip()
    pendingEnglishUndo = null
    pendingSpaceUndo = null
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }
    val isUpperActive = shiftState != NeximeShiftState.OFF || ch.isUpperCase()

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
            lastCommitWasAutoSpace = false
            if (isInlineTranslateCapturing() && (ch.isLetter() || inlineTranslateSourceText.isNotEmpty())) {
                appendToInlineTranslateSource(out)
            } else {
                safeCommitText(out)
                appendCommittedContext(out)
            }
            if (!ch.isLetter()) {
                triggerClausePunctLlmContinuationIfEligible(out)
            }
            return
        }

        // English Autocomplete & Next-Word Association in NORMAL fields
        if (ch in 'a'..'z' || ch in 'A'..'Z' || (ch == '\'' && rawInput.isNotEmpty())) {
            val wasWordStart = rawInput.isEmpty()
            val startedByAutoShift = wasWordStart &&
                ch.isLetter() &&
                !ch.isUpperCase() &&
                shiftState == NeximeShiftState.ONCE &&
                shiftTriggeredByAutoCap
            val outChar = if (ch.isLetter()) {
                val c = if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                consumeOneShotShiftIfNeeded()
                c
            } else {
                ch
            }
            if (wasWordStart) {
                currentWordStartedWithAutoShift = startedByAutoShift
            }
            lastCommitWasAutoSpace = false
            focusedSyllableRawEnd = 0
            rawInput += outChar
            updateEnglishComposing()
            return
        }

        // Punctuation or symbol in English composing commits `rawInput + punct` cleanly
        if (rawInput.isNotEmpty()) {
            flushComposeAndCommitPunctuation(ch.toString())
        } else {
            val punctStr = ch.toString()
            dismissNextWordPredictions()
            lastEnglishWord = ""
            if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
                lastCommitWasAutoSpace = false
                appendToInlineTranslateSource(punctStr)
                updateAutoShiftState()
            } else if (!commitTextWithAutoPairOrSmartPunct(punctStr)) {
                lastCommitWasAutoSpace = false
                safeCommitText(punctStr)
                appendCommittedContext(punctStr)
                updateAutoShiftState()
            }
            triggerClausePunctLlmContinuationIfEligible(punctStr)
        }
        return
    }

    val schema = ShuangpinDecoder.getSchema(schemaId)

    // Utility tool continuation: Rime R/U, calculator `=`, slash `/`, and Quanpin `v`/`u` smart modes
    if (isActiveUtilityToolChar(rawInput, ch)) {
        val norm = normalizeUtilityToolChar(rawInput, ch)
        val finalCh = when {
            rawInput.startsWith("U") -> norm.lowercaseChar()
            (rawInput.startsWith("v") || rawInput.startsWith("u")) && norm.isLetter() -> norm.lowercaseChar()
            (rawInput.startsWith("/") || rawInput.startsWith("=")) && norm.isLetter() ->
                if (isUpperActive) norm.uppercaseChar() else norm.lowercaseChar()
            else -> norm
        }
        if (ch.isLetter()) consumeOneShotShiftIfNeeded()
        focusedSyllableRawEnd = 0
        showingNextWordPredictions = false
        rawInput += finalCh
        runTranslationPipeline()
        return
    }

    // Inline digits for mixed alphanumeric Chinese slang/terms (`vwo50` -> `V我50`, `3d`/`5g`/`4s`/`4k`)
    if (inputMode == NeximeInputMode.NORMAL && ch in '0'..'9' && isMixedAlphanumericPrefix(rawInput)) {
        focusedSyllableRawEnd = 0
        showingNextWordPredictions = false
        rawInput += ch
        runTranslationPipeline()
        return
    }

    // Semicolon disambiguation: semicolon-ing Shuangpin schemas consume `;` as `ing` on valid odd initials
    if (ch == ';') {
        if (ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(rawInput, schemaId)) {
            focusedSyllableRawEnd = 0
            showingNextWordPredictions = false
            rawInput += ";"
            runTranslationPipeline()
        } else {
            flushComposeAndCommitPunctuation("；")
        }
        return
    }

    // Chinese punctuation when idle (smart digit-context `.`/`:`, auto-pair, and closing skip-over)
    if (rawInput.isEmpty() && ch in IDLE_ZH_SMART_PUNCT_CHARS) {
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        val mapped = if (ch == '"' && chineseAutoPairEnabled) "“" else mapChinesePunctuation(ch)
        if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
            appendToInlineTranslateSource(mapped)
        } else if (!commitTextWithAutoPairOrSmartPunct(mapped)) {
            safeCommitText(mapped)
            appendCommittedContext(mapped)
        }
        triggerClausePunctLlmContinuationIfEligible(mapped)
        return
    }

    // Classic Wubi 5th-key push-commit (`顶字上屏`)
    val lowerCh = ch.lowercaseChar()
    if (
        shiftState != NeximeShiftState.CAPS_LOCK &&
        schema.type == SchemaType.WUBI &&
        !rawInput.startsWith("z") &&
        !rawInput.startsWith("/") &&
        !rawInput.startsWith("=") &&
        rawInput.length >= 4 &&
        lowerCh in 'a'..'z'
    ) {
        if (armCommitBarrierAndEnqueue(PendingInputEvent.WubiPushCommitAndAppend(lowerCh))) {
            return
        }
        executeWubiPushCommitAndAppend(lowerCh)
        return
    }

    // Auxiliary filter `[` / `` ` `` or slash `/` command or standard Shuangpin/Wubi/Japanese letters
    val allowAuxChar = (ch == '[' || ch == '`') && schema.type != SchemaType.WUBI && !japaneseMode
    val allowJaLongVowel = ch == '-' && japaneseMode && rawInput.isNotEmpty()
    if (ch.isLetter() || (ch == '\'' && rawInput.isNotEmpty()) || allowAuxChar || allowJaLongVowel ||
        (rawInput.isEmpty() && (ch == '/' || ch == '=')) ||
        rawInput.startsWith("/") || rawInput.startsWith("=")
    ) {
        val normalized = if (isUpperActive && ch.isLetter() && !rawInput.startsWith("/") && !rawInput.startsWith("=")) {
            val upperChar = ch.uppercaseChar()
            if (rawInput.isEmpty()) {
                val wasOneShotShift = shiftState == NeximeShiftState.ONCE
                consumeOneShotShiftIfNeeded()
                if (wasOneShotShift) {
                    // One-shot Shift + letter enters mixed-case composing (`GitHub`, `PyTorch`) or Rime `R`/`U` tool mode
                    focusedSyllableRawEnd = 0
                    showingNextWordPredictions = false
                    rawInput = upperChar.toString()
                    runTranslationPipeline()
                    return
                }
                // Flick-down uppercase (`shiftState == OFF`) or CAPS_LOCK commits ALL 26 `A..Z` (including `R`/`U`) directly!
                dismissNextWordPredictions()
                lastCommittedChineseWord = ""
                val upper = upperChar.toString()
                if (isInlineTranslateCapturing()) {
                    appendToInlineTranslateSource(upper)
                } else {
                    safeCommitText(upper)
                    appendCommittedContext(upper)
                }
                return
            }
            consumeOneShotShiftIfNeeded()
            // Mid-buffer Shift or flick-down preserves CamelCase (`useState`, `iPhone`, `GitHub`) for inline mixed CN+EN!
            if (rawInput.all { it in 'a'..'z' || it in 'A'..'Z' }) {
                upperChar
            } else {
                ch.lowercaseChar()
            }
        } else {
            val c = if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
                if (ch.isLetter()) {
                    if (isUpperActive) ch.uppercaseChar() else ch.lowercaseChar()
                } else if (rawInput.startsWith("=") && ch == '。') {
                    '.'
                } else {
                    ch
                }
            } else {
                ch.lowercaseChar()
            }
            if (ch.isLetter()) consumeOneShotShiftIfNeeded()
            c
        }
        focusedSyllableRawEnd = 0
        showingNextWordPredictions = false
        rawInput += normalized
        runTranslationPipeline()
        return
    }

    val mappedPunct = if (ch == '"' && chineseAutoPairEnabled) "“" else mapChinesePunctuation(ch)
    flushComposeAndCommitPunctuation(mappedPunct)
}
