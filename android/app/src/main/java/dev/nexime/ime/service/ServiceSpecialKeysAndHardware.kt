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

internal fun NeximeInputMethodService.commitRawBuffer(text: String = rawInput) {
    val raw = rawInput
    showingNextWordPredictions = false
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    if (raw.isNotEmpty()) {
        if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            appendToInlineTranslateSource(text)
            updateAutoShiftState()
            return
        }
        val outText = applyFancyTextIfEligible(text, isUtilityTool = isInActiveUtilityToolMode(raw))
        safeCommitText(outText)
        hadInlineComposingInEditor = false
        hadEnglishComposingInEditor = false
        lastCommitWasAutoSpace = false
        appendCommittedContext(outText)
        if (isEnglishAutocompleteActive) {
            recordEnglishLearningIfAllowed(raw, protectFromAutocorrect = false)
            lastEnglishWord = raw
        } else {
            lastCommittedChineseWord = ""
        }
    }
    clearComposeState(finishComposingInEditor = false)
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.flushComposeAndCommitPunctuation(punct: String) {
    if (armCommitBarrierAndEnqueue(PendingInputEvent.FlushPunctuation(punct))) {
        return
    }
    showingNextWordPredictions = false
    clearUndoChip()
    pendingSpaceUndo = null
    if (rawInput.isNotEmpty()) {
        if (englishMode) {
            val originalRaw = rawInput
            val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
            val chosen = currentCands.getOrNull(highlightedIndex)
            val shouldAutoCommitWord = isEnglishAutocompleteActive &&
                allowAutocorrectFlag &&
                EnglishAutocorrectSessionLogic.isAutoCommitPunctuation(punct) &&
                chosen != null &&
                (chosen.source == "en_autocorrect" || chosen.source == "en_contraction")
            val committedWord = if (shouldAutoCommitWord) chosen!!.text else originalRaw
            val wasRawAfterUndo = suppressAutocorrectForRaw != null &&
                committedWord.equals(suppressAutocorrectForRaw, ignoreCase = true)
            val smartPunctEdit = if (isEnglishAutocompleteActive && punct.length == 1) {
                val priorBefore = runCatching {
                    currentInputConnection?.getTextBeforeCursor(48, 0)?.toString().orEmpty()
                }.getOrDefault("")
                val contextBeforePunct = if (priorBefore.endsWith(originalRaw)) {
                    priorBefore.dropLast(originalRaw.length) + committedWord
                } else {
                    committedWord
                }
                resolveEnglishSmartPunctuation(
                    punct = punct[0],
                    textBeforeCursor = contextBeforePunct,
                    lastCommitWasAutoSpace = false
                )
            } else {
                null
            }
            val appendTrailingSpace = smartPunctEdit?.autoSpaceAfter == true
            val trailingStr = smartPunctEdit?.commitText ?: punct
            if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                appendToInlineTranslateSource(committedWord + trailingStr)
                updateAutoShiftState()
                return
            }
            val styledWord = applyFancyTextIfEligible(committedWord)
            val out = styledWord + trailingStr
            safeCommitText(out)
            hadEnglishComposingInEditor = false
            hadInlineComposingInEditor = false
            appendCommittedContext(out)
            if (' ' in committedWord) {
                for (tok in committedWord.split(' ').filter { it.isNotEmpty() }) {
                    recordEnglishLearningIfAllowed(tok, protectFromAutocorrect = false)
                    lastEnglishWord = tok
                }
            } else {
                recordEnglishLearningIfAllowed(committedWord, protectFromAutocorrect = wasRawAfterUndo)
            }
            lastEnglishWord = ""
            lastCommitWasAutoSpace = appendTrailingSpace
            lastSpaceTapTimeMs = if (appendTrailingSpace) SystemClock.elapsedRealtime() else 0L
            suppressAutocorrectForRaw = null
            clearComposeState(finishComposingInEditor = false)
            pendingEnglishUndo = if (shouldAutoCommitWord && styledWord == committedWord) {
                EnglishAutocorrectSessionLogic.createUndoRecord(
                    originalRaw = originalRaw,
                    chosenCandidate = chosen,
                    committedWord = committedWord,
                    trailing = trailingStr
                )
            } else {
                null
            }
            updateAutoShiftState()
            triggerClausePunctLlmContinuationIfEligible(punct)
            return
        }
        clearEnglishAutocorrectUndo()
        if (schemaId == "chiboard") {
            val inlinePunct = when (punct) {
                "，", "," -> ","
                "。", "." -> "."
                "？", "?" -> "?"
                "！", "!" -> "!"
                "；", ";" -> ";"
                "：", ":" -> ":"
                else -> null
            }
            if (inlinePunct != null) {
                rawInput += inlinePunct
                runTranslationPipeline()
                return
            }
        }
        val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
        val topCand = currentCands.getOrNull(highlightedIndex)
        val usableCand = if (
            topCand != null &&
            (topCand.action == null || topCand.action.type == CandidateActionType.COMMIT)
        ) {
            topCand
        } else {
            null
        }
        val topText = usableCand?.action?.commitText ?: usableCand?.text ?: rawInput
        val isUtilityOutput = isSmartVModeSource(usableCand?.source) ||
            usableCand?.source == "rime_tool" ||
            usableCand?.source?.startsWith("plugin") == true
        if (usableCand != null) {
            val activeExpanded = if (publishedExpanded.spans.isNotEmpty()) publishedExpanded else currentExpanded
            val consumed = usableCand.consumedSyllables
            if (consumed == null || consumed >= activeExpanded.spans.size) {
                recordPhoneticCommitIfEligible(usableCand, topText)
            }
        }
        val fullCommitted = if (partialPrefixText.isNotEmpty()) partialPrefixText + topText else topText
        if (
            !isPrivacyHardened &&
            containsCjkIdeograph(fullCommitted) &&
            isAutocorrectAndNextWordInitialized
        ) {
            if (lastCommittedChineseWord.isNotEmpty()) {
                autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, fullCommitted)
            }
        }
        lastCommittedChineseWord = ""
        lastCommitWasAutoSpace = false
        if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked() && !isUtilityOutput) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            appendToInlineTranslateSource(topText + punct)
            updateAutoShiftState()
            return
        }
        val priorPartialPrefix = partialPrefixText
        val ic = currentInputConnection
        val styledTop: String
        var replacedPriorPrefixInEditor = false
        if (priorPartialPrefix.isNotEmpty() && fancyTextStyle != FancyTextStyle.OFF && !isUtilityOutput) {
            val fullStyled = applyFancyTextIfEligible(fullCommitted, isUtilityTool = false)
            val beforeInEditor = runCatching {
                ic?.getTextBeforeCursor(priorPartialPrefix.length + 2, 0)?.toString()
            }.getOrNull()
            if (ic != null && beforeInEditor != null && beforeInEditor.endsWith(priorPartialPrefix)) {
                markOwnEditorMutation()
                runCatching {
                    ic.beginBatchEdit()
                    try {
                        if (hadInlineComposingInEditor) {
                            ic.setComposingText("", 1)
                            ic.finishComposingText()
                        }
                        ic.deleteSurroundingText(priorPartialPrefix.length, 0)
                        ic.commitText(fullStyled, 1)
                    } finally {
                        runCatching { ic.endBatchEdit() }
                    }
                }
                hadInlineComposingInEditor = false
                editorComposingSpanActive = false
                lastInlineComposingText = ""
                if (rollingCtx.endsWith(priorPartialPrefix)) {
                    rollingCtx = rollingCtx.dropLast(priorPartialPrefix.length)
                }
                styledTop = fullStyled
                replacedPriorPrefixInEditor = true
            } else {
                styledTop = applyFancyTextIfEligible(topText, isUtilityTool = isUtilityOutput)
            }
        } else {
            styledTop = applyFancyTextIfEligible(topText, isUtilityTool = isUtilityOutput)
        }
        val smartEdit = if (punct.length == 1) {
            val textAfter = runCatching {
                currentInputConnection?.getTextAfterCursor(1, 0)?.toString().orEmpty()
            }.getOrDefault("")
            resolveChineseSmartPunctuation(
                inputChar = punct[0],
                textBeforeCursor = styledTop.takeLast(2),
                textAfterCursor = textAfter,
                smartDigitPunctEnabled = smartDigitPunctEnabled,
                autoPairEnabled = chineseAutoPairEnabled
            )
        } else {
            null
        }
        if (smartEdit != null) {
            if (!replacedPriorPrefixInEditor) {
                safeCommitText(styledTop)
            }
            hadInlineComposingInEditor = false
            appendCommittedContext(styledTop)
            clearComposeState(finishComposingInEditor = false)
            commitSmartPunctuationEdit(smartEdit)
        } else {
            if (replacedPriorPrefixInEditor) {
                safeCommitText(punct)
            } else {
                safeCommitText(styledTop + punct)
            }
            hadInlineComposingInEditor = false
            appendCommittedContext(styledTop + punct)
            clearComposeState(finishComposingInEditor = false)
        }
        updateAutoShiftState()
        triggerClausePunctLlmContinuationIfEligible(punct)
    } else {
        clearEnglishAutocorrectUndo()
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
            lastCommitWasAutoSpace = false
            appendToInlineTranslateSource(punct)
            updateAutoShiftState()
        } else if (!commitTextWithAutoPairOrSmartPunct(punct)) {
            lastCommitWasAutoSpace = false
            safeCommitText(punct)
            appendCommittedContext(punct)
            updateAutoShiftState()
        }
        triggerClausePunctLlmContinuationIfEligible(punct)
    }
}

internal fun NeximeInputMethodService.handleBackspace() {
    if (enqueueBehindCommitBarrier(PendingInputEvent.BackspaceKey)) return
    if (rawInput.isNotEmpty()) {
        pendingEnglishUndo = null
        pendingSpaceUndo = null
        clearUndoChip()
        focusedSyllableRawEnd = 0

        // Undo last progressive partial selection step (`jbtmwjuh` -> select `今天` -> Backspace restores `jbtmwjuh`!)
        if (!englishMode && partialSelectionStack.isNotEmpty()) {
            val frame = partialSelectionStack.removeLast()
            val ic = currentInputConnection
            if (isInlineTranslateCapturing()) {
                if (inlineTranslateSourceText.endsWith(frame.committedEditorChunk)) {
                    inlineTranslateSourceText = inlineTranslateSourceText.dropLast(frame.committedEditorChunk.length)
                }
            } else if (ic != null && frame.committedEditorChunk.isNotEmpty()) {
                val before = runCatching {
                    ic.getTextBeforeCursor(frame.committedEditorChunk.length + 2, 0)?.toString()
                }.getOrNull()
                if (before == null || before.endsWith(frame.committedEditorChunk)) {
                    markOwnEditorMutation()
                    runCatching {
                        ic.beginBatchEdit()
                        try {
                            if (hadInlineComposingInEditor) {
                                ic.setComposingText("", 1)
                                ic.finishComposingText()
                            }
                            ic.deleteSurroundingText(frame.committedEditorChunk.length, 0)
                        } finally {
                            runCatching { ic.endBatchEdit() }
                        }
                    }
                    hadInlineComposingInEditor = false
                    if (rollingCtx.endsWith(frame.committedEditorChunk)) {
                        rollingCtx = rollingCtx.dropLast(frame.committedEditorChunk.length)
                    }
                }
            }
            if (partialPrefixText.endsWith(frame.committedEditorChunk)) {
                partialPrefixText = partialPrefixText.dropLast(frame.committedEditorChunk.length)
            } else {
                partialPrefixText = ""
            }
            repeat(frame.takenSyllablesCount.coerceAtMost(partialSyllables.size)) {
                partialSyllables.removeAt(partialSyllables.lastIndex)
            }
            partialIneligibleForUserDict = frame.prevIneligibleForUserDict
            rawInput = frame.consumedRawPrefix + rawInput
            if (isT9Active) {
                setT9LockedOptions(frame.prevT9LockedOptions)
                runT9TranslationPipeline()
            } else {
                runTranslationPipeline()
            }
            return
        }

        val cpCount = rawInput.codePointCount(0, rawInput.length)
        val prevEnd = rawInput.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
        rawInput = rawInput.substring(0, prevEnd)
        if (rawInput.isEmpty()) {
            suppressAutocorrectForRaw = null
            lastEnglishWord = ""
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            if (inlineTranslateActive) {
                scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 120L)
            }
            updateAutoShiftState()
        } else if (isEnglishAutocompleteActive) {
            updateEnglishComposing()
        } else if (isT9Active) {
            val cleanDigitLen = rawInput.count { it in '2'..'9' }
            if (t9LockedOptions.isNotEmpty()) {
                val kept = ArrayList<T9PinyinEngine.T9SyllableOption>(t9LockedOptions.size)
                var acc = 0
                for (opt in t9LockedOptions) {
                    val sLen = opt.digitLength.coerceAtLeast(1)
                    if (acc + sLen <= cleanDigitLen) {
                        kept.add(opt)
                        acc += sLen
                    } else {
                        break
                    }
                }
                setT9LockedOptions(kept)
            }
            runT9TranslationPipeline()
        } else {
            runTranslationPipeline()
        }
        return
    }

    // Inline translator source buffer backspace when composing buffer is empty
    if (inlineTranslateActive && inlineTranslateSourceText.isNotEmpty()) {
        val cpCount = inlineTranslateSourceText.codePointCount(0, inlineTranslateSourceText.length)
        val prevEnd = inlineTranslateSourceText.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
        inlineTranslateSourceText = inlineTranslateSourceText.substring(0, prevEnd)
        scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 180L)
        return
    }

    // 1-tap Backspace Undo for Double-Space Period (reverts `. ` / `。` back to `" "`)
    val spaceUndo = pendingSpaceUndo
    if (spaceUndo != null) {
        pendingSpaceUndo = null
        val ic = currentInputConnection
        val before = runCatching {
            ic?.getTextBeforeCursor(spaceUndo.committedText.length, 0)?.toString()
        }.getOrNull()
        if (ic != null && before != null && before.endsWith(spaceUndo.committedText)) {
            markOwnEditorMutation()
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(spaceUndo.committedText.length, 0)
                    ic.commitText(" ", 1)
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
            if (rollingCtx.endsWith(spaceUndo.committedText)) {
                rollingCtx = rollingCtx.dropLast(spaceUndo.committedText.length)
            }
            appendCommittedContext(" ")
            lastCommitWasAutoSpace = false
            updateAutoShiftState()
            return
        }
    }

    // 1-tap Backspace Undo for just-committed Glide word
    if (undoChipMode == UndoChipMode.GLIDE_UNDO && lastGlideCommittedText.isNotEmpty()) {
        if (undoLastGlideCommit()) {
            return
        }
    }

    // 1-tap Backspace Undo for English autocorrect / auto-contraction
    val undo = pendingEnglishUndo
    if (undo != null) {
        pendingEnglishUndo = null
        val ic = currentInputConnection
        val before = if (ic != null && isEnglishAutocompleteActive) {
            runCatching { ic.getTextBeforeCursor(undo.committedFull.length, 0)?.toString() }.getOrNull()
        } else {
            null
        }
        if (ic != null && isEnglishAutocompleteActive && EnglishAutocorrectSessionLogic.canApplyUndo(rawInput, undo, before)) {
            // Permanently protect the user's original raw slang/name from future autocorrect!
            if (!isPrivacyHardened && isUserDictInitialized) {
                userDict.recordEnglishCommit(undo.originalRaw, protectFromAutocorrect = true)
            }
            markOwnEditorMutation()
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(undo.committedFull.length, 0)
                    ic.setComposingText(undo.originalRaw, 1)
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
            if (rollingCtx.endsWith(undo.committedFull)) {
                rollingCtx = rollingCtx.dropLast(undo.committedFull.length)
            }
            hadEnglishComposingInEditor = true
            suppressAutocorrectForRaw = undo.originalRaw
            rawInput = undo.originalRaw
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            showingNextWordPredictions = false
            updateEnglishComposing()
            return
        }
    }

    clearUndoChip()
    suppressAutocorrectForRaw = null
    dismissNextWordPredictions()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    if (candidates.isNotEmpty()) {
        candidates = emptyList()
    }
    val ic = currentInputConnection ?: return
    markOwnEditorMutation()
    val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
    if (!selected.isNullOrEmpty()) {
        runCatching { ic.commitText("", 1) }
        selectionLockActive = false
    } else {
        // Auto-delete empty paired brackets/quotes/math-dollars in one atomic batch edit (`（|）`, `“|”`, `$|$`)
        val beforeCtx = runCatching { ic.getTextBeforeCursor(2, 0)?.toString().orEmpty() }.getOrDefault("")
        val beforeCh = beforeCtx.lastOrNull()
        val afterCh = runCatching { ic.getTextAfterCursor(1, 0)?.firstOrNull() }.getOrNull()
        if (shouldDeleteEmptyPairOnBackspace(beforeCh, afterCh, beforeCtx)) {
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(1, 1)
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
        } else {
            runCatching { ic.deleteSurroundingTextInCodePoints(1, 0) }
        }
    }
    popCommittedContext()
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleSpaceKey() {
    if (armCommitBarrierAndEnqueue(PendingInputEvent.CommitSpace)) {
        return
    }
    if (isEnglishAutocompleteActive && rawInput.isNotEmpty()) {
        val originalRaw = rawInput
        val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
        val chosen = currentCands.getOrNull(highlightedIndex)
            ?: if (publishedComposeGen != composeGenCounter.get()) {
                injectUserShortcuts(
                    raw = originalRaw,
                    existing = emptyList(),
                    totalSpans = 1,
                    exactOnly = true
                ).firstOrNull()
            } else {
                null
            }
        val isShortcut = chosen?.source == "user_shortcut" || chosen?.source == "user_shortcut_prefix"
        val committedWord = chosen?.text ?: originalRaw
        val wasRawAfterUndo = suppressAutocorrectForRaw != null &&
            committedWord.equals(suppressAutocorrectForRaw, ignoreCase = true)
        if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
            val srcChunk = if (isShortcut) committedWord else "$committedWord "
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            appendToInlineTranslateSource(srcChunk)
            updateAutoShiftState()
            return
        }
        val styledWord = if (isShortcut) committedWord else applyFancyTextIfEligible(committedWord)
        val outText = if (isShortcut) styledWord else "$styledWord "
        safeCommitText(outText)
        hadEnglishComposingInEditor = false
        hadInlineComposingInEditor = false
        appendCommittedContext(outText)
        if (!isShortcut) {
            if (' ' in committedWord) {
                for (tok in committedWord.split(' ').filter { it.isNotEmpty() }) {
                    recordEnglishLearningIfAllowed(tok, protectFromAutocorrect = false)
                    lastEnglishWord = tok
                }
            } else {
                recordEnglishLearningIfAllowed(committedWord, protectFromAutocorrect = wasRawAfterUndo)
                lastEnglishWord = committedWord
            }
            lastCommitWasAutoSpace = true
            lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
        } else {
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            lastSpaceTapTimeMs = 0L
        }
        suppressAutocorrectForRaw = null
        pendingSpaceUndo = null
        pendingEnglishUndo = if (!isShortcut && styledWord == committedWord) {
            EnglishAutocorrectSessionLogic.createUndoRecord(
                originalRaw = originalRaw,
                chosenCandidate = chosen,
                committedWord = committedWord,
                trailing = " "
            )
        } else {
            null
        }
        lexiconQueryJob?.cancel()
        lexiconQueryJob = null
        publishedExpanded = ExpandedInput.EMPTY
        currentWordStartedWithAutoShift = false
        composeGenCounter.incrementAndGet()
        rawInput = ""
        partialPrefixText = ""
        partialSyllables.clear()
        partialIneligibleForUserDict = false
        currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
        candidates = emptyList()
        showingNextWordPredictions = false
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        moreCandidatesExpanded = false
        singleCharFilter = false
        singleCharToneFilter = 0
        candidateLengthFilter = 0
        if (!isShortcut) {
            scheduleEnglishNextWordPredictions(lastEnglishWord, limit = 16)
        } else {
            dismissNextWordPredictions()
        }
        updateAutoShiftState()
        return
    }

    clearEnglishAutocorrectUndo()
    if (rawInput.isNotEmpty()) {
        pendingSpaceUndo = null
        selectCandidateAt(highlightedIndex)
        return
    }

    if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
        appendToInlineTranslateSource(" ")
        updateAutoShiftState()
        return
    }

    // Idle Spacebar: check double-space-to-period (`. ` in EN / `。` in ZH) in NORMAL fields only
    val now = SystemClock.elapsedRealtime()
    val elapsedSinceLastSpace = if (lastSpaceTapTimeMs > 0L) now - lastSpaceTapTimeMs else Long.MAX_VALUE
    val textBefore = runCatching {
        currentInputConnection?.getTextBeforeCursor(8, 0)?.toString().orEmpty()
    }.getOrDefault("")
    val doubleSpaceEdit = resolveDoubleSpacePeriod(
        textBeforeCursor = textBefore,
        elapsedMs = elapsedSinceLastSpace,
        englishMode = englishMode,
        doubleSpaceEnabled = doubleSpacePeriodEnabled &&
            inputMode == NeximeInputMode.NORMAL &&
            !(englishMode && englishLetterMode) &&
            overlayPanel != NeximeOverlayPanel.LATEX
    )
    if (doubleSpaceEdit != null) {
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        commitSmartPunctuationEdit(doubleSpaceEdit)
        pendingSpaceUndo = PendingSpaceUndo(doubleSpaceEdit.commitText)
        lastCommitWasAutoSpace = doubleSpaceEdit.autoSpaceAfter
        lastSpaceTapTimeMs = 0L
        updateAutoShiftState()
        return
    }

    pendingSpaceUndo = null
    dismissNextWordPredictions()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    lastSpaceTapTimeMs = now
    safeCommitText(" ")
    appendCommittedContext(" ")
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleEnterKey() {
    if (enqueueBehindCommitBarrier(PendingInputEvent.EnterKey)) return
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    if (isInlineTranslateCapturing()) {
        if (rawInput.isNotEmpty()) {
            lastEnglishWord = ""
            lastCommittedChineseWord = ""
            if (inlineTranslateResultText.isNotEmpty() && !inlineTranslateLoading) {
                keyboardCallbacks.onCommitInlineTranslation()
            } else {
                val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
                val chosen = currentCands.getOrNull(highlightedIndex) ?: currentCands.firstOrNull()
                val usable = chosen?.takeIf {
                    it.source != "raw_fallback" &&
                        (it.action == null || it.action.type == CandidateActionType.COMMIT)
                }
                val chunk = usable?.action?.commitText ?: usable?.text ?: rawInput
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                if (chunk.isNotEmpty()) {
                    inlineTranslateSourceText = (inlineTranslateSourceText + chunk).takeLast(500)
                    scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 0L)
                }
                updateAutoShiftState()
            }
            return
        }
        if (inlineTranslateResultText.isNotEmpty()) {
            keyboardCallbacks.onCommitInlineTranslation()
            return
        }
    }
    if (rawInput.isNotEmpty()) {
        lastEnglishWord = ""
        lastCommittedChineseWord = ""
        if (!englishMode && schemaId == "chiboard") {
            val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
            val aiCand = currentCands.getOrNull(highlightedIndex)?.takeIf { it.source == "qwen_daemon" }
                ?: currentCands.firstOrNull { it.source == "qwen_daemon" }
            if (aiCand != null) {
                commitCandidate(aiCand)
                return
            }
        }
        commitRawBuffer()
        return
    }
    if (inlineTranslateActive && inlineTranslateResultText.isNotEmpty()) {
        keyboardCallbacks.onCommitInlineTranslation()
        return
    }
    dismissNextWordPredictions()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    val ic = currentInputConnection ?: return
    val editorInfo = currentInputEditorInfo
    val actionId = (editorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
    val noEnterAction = ((editorInfo?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
    markOwnEditorMutation()
    if (!noEnterAction && actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
        runCatching { ic.performEditorAction(actionId) }
    } else {
        runCatching { sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
    }
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.clearComposeState(
    finishComposingInEditor: Boolean,
    preserveEnglishComposingText: Boolean = false
) {
    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    cloudPinyinJob?.cancel()
    cloudPinyinJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    if (!isReplayingPendingQueue) {
        clearPendingInputBarrier()
    }
    publishedExpanded = ExpandedInput.EMPTY
    currentWordStartedWithAutoShift = false
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    nextWordGenCounter.incrementAndGet()
    composeGenCounter.incrementAndGet()
    pluginQueryJob?.cancel()
    pluginQueryJob = null
    if (isEngineBridgeInitialized) {
        engineBridge.cancelPendingPrediction()
    }
    clearAsyncCandidatesState()
    if (finishComposingInEditor) {
        if (hadEnglishComposingInEditor && preserveEnglishComposingText) {
            val preserved = rawInput
            markOwnEditorMutation()
            runCatching { currentInputConnection?.finishComposingText() }
            if (preserved.isNotEmpty()) {
                appendCommittedContext(preserved)
            }
        } else if (hadInlineComposingInEditor) {
            clearEditorInlineComposing(currentInputConnection)
        } else if (hadEnglishComposingInEditor) {
            markOwnEditorMutation()
            runCatching {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
        }
    }
    hadInlineComposingInEditor = false
    editorComposingSpanActive = false
    lastInlineComposingText = ""
    hadEnglishComposingInEditor = false
    showingNextWordPredictions = false
    activeGlideUsesQuanpin = false
    rawInput = ""
    setT9LockedOptions(emptyList())
    t9SidebarSyllables = emptyList()
    partialPrefixText = ""
    partialSyllables.clear()
    partialIneligibleForUserDict = false
    partialSelectionStack.clear()
    focusedSyllableRawEnd = 0
    currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
    candidates = emptyList()
    highlightedIndex = 0
    lastNeuralLatencyMs = null
    moreCandidatesExpanded = false
    singleCharFilter = false
    singleCharToneFilter = 0
    candidateLengthFilter = 0
}

internal fun NeximeInputMethodService.nextChineseDoubleQuote(): String {
    val q = if (quoteDoubleOpen) "“" else "”"
    quoteDoubleOpen = !quoteDoubleOpen
    return q
}

internal fun NeximeInputMethodService.mapChinesePunctuation(ch: Char): String = when (ch) {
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

internal fun NeximeInputMethodService.resolveCachedVibrator(): Vibrator? {
    if (!vibratorResolved) {
        vibratorResolved = true
        cachedVibrator = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && cachedTouchVibrationAttributes == null) {
            cachedTouchVibrationAttributes = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_TOUCH)
                .build()
        }
    }
    return cachedVibrator
}

internal fun NeximeInputMethodService.performKeyFeedback(kind: KeyHapticKind) {
    // 1. Differentiated Haptics respecting Android system haptic setting & custom ms override (zero per-tap Binder IPC)
    if (hapticEnabled) {
        if (hapticStrengthMs > 0) {
            val baseMs = hapticStrengthMs.coerceIn(1, 50)
            val durMs = when (kind) {
                KeyHapticKind.CURSOR_MOVE -> (baseMs * 0.6f).roundToInt().coerceAtLeast(4).toLong()
                KeyHapticKind.LONG_PRESS -> (baseMs * 1.4f).roundToInt().coerceAtMost(60).toLong()
                else -> baseMs.toLong()
            }
            runCatching {
                val v = resolveCachedVibrator() ?: return@runCatching
                val effect = VibrationEffect.createOneShot(durMs, VibrationEffect.DEFAULT_AMPLITUDE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val attrs = cachedTouchVibrationAttributes ?: VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build()
                        .also { cachedTouchVibrationAttributes = it }
                    v.vibrate(effect, attrs)
                } else {
                    v.vibrate(effect)
                }
            }
        } else {
            val constant = when (kind) {
                KeyHapticKind.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
                KeyHapticKind.CURSOR_MOVE -> HapticFeedbackConstants.TEXT_HANDLE_MOVE
                else -> HapticFeedbackConstants.KEYBOARD_TAP
            }
            runCatching {
                window?.window?.decorView?.performHapticFeedback(constant)
            }
        }
    }

    // 2. Differentiated Keypress Sound Effects (AudioManager)
    if (keySoundEnabled && keySoundVolume > 0 && kind != KeyHapticKind.CURSOR_MOVE && kind != KeyHapticKind.LONG_PRESS) {
        val audioMgr = cachedAudioManager ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also {
            cachedAudioManager = it
        }
        val effect = when (kind) {
            KeyHapticKind.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
            KeyHapticKind.DELETE -> AudioManager.FX_KEYPRESS_DELETE
            KeyHapticKind.RETURN -> AudioManager.FX_KEYPRESS_RETURN
            else -> AudioManager.FX_KEYPRESS_STANDARD
        }
        val vol = (keySoundVolume.coerceIn(0, 100) / 100f)
        runCatching { audioMgr?.playSoundEffect(effect, vol) }
    }
}

internal fun NeximeInputMethodService.consumeHardwareKey(keyCode: Int): Boolean {
    consumedHardwareKeyCodes.add(keyCode)
    return true
}

// Physical / Bluetooth Keyboard Interception (Tablet & Emulator Parity)
internal fun NeximeInputMethodService.interceptHardwareKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    if (event == null || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
        return false
    }
    if (isEnglishAutocompleteActive) {
        when (keyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                val upper = event.isShiftPressed xor event.isCapsLockOn
                val baseCode = if (upper) 'A'.code else 'a'.code
                val ch = (baseCode + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                if (upper) {
                    shiftTriggeredByAutoCap = false
                }
                handleSoftKeyChar(ch)
                return consumeHardwareKey(keyCode)
            }
            KeyEvent.KEYCODE_APOSTROPHE -> {
                if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                    handleSoftKeyChar('\'')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_DEL -> {
                if (rawInput.isNotEmpty() || pendingEnglishUndo != null || pendingSpaceUndo != null || (inlineTranslateActive && inlineTranslateSourceText.isNotEmpty())) {
                    handleBackspace()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastEnglishWord = ""
                    popCommittedContext()
                }
            }
            KeyEvent.KEYCODE_PERIOD -> {
                if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                    handleSoftKeyChar('.')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_COMMA -> {
                if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                    handleSoftKeyChar(',')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_SPACE -> {
                if (rawInput.isNotEmpty()) {
                    handleSpaceKey()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastEnglishWord = ""
                }
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (rawInput.isNotEmpty() || awaitingCommitGen != 0L || (inlineTranslateActive && inlineTranslateResultText.isNotEmpty())) {
                    handleEnterKey()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastEnglishWord = ""
                }
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (rawInput.isNotEmpty() || awaitingCommitGen != 0L || showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastEnglishWord = ""
                    clearPendingInputBarrier()
                    clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                    return consumeHardwareKey(keyCode)
                }
            }
        }
        return false
    }
    if (!englishMode) {
        when (keyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                val upper = event.isShiftPressed xor event.isCapsLockOn
                val baseCode = if (upper) 'A'.code else 'a'.code
                val ch = (baseCode + (keyCode - KeyEvent.KEYCODE_A)).toChar()
                if (upper) {
                    shiftTriggeredByAutoCap = false
                }
                handleSoftKeyChar(ch)
                return consumeHardwareKey(keyCode)
            }
            KeyEvent.KEYCODE_SEMICOLON -> {
                handleSoftKeyChar(if (event.isShiftPressed) ':' else ';')
                return consumeHardwareKey(keyCode)
            }
            KeyEvent.KEYCODE_COMMA -> {
                if (!event.isShiftPressed) {
                    handleSoftKeyChar(',')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_PERIOD -> {
                if (!event.isShiftPressed) {
                    handleSoftKeyChar('.')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_SLASH -> {
                if (event.isShiftPressed) {
                    handleSoftKeyChar('?')
                    return consumeHardwareKey(keyCode)
                } else if (isActiveUtilityToolChar(rawInput, '/')) {
                    handleSoftKeyChar('/')
                    return consumeHardwareKey(keyCode)
                } else if (rawInput.isNotEmpty()) {
                    flushComposeAndCommitPunctuation("/")
                    return consumeHardwareKey(keyCode)
                } else {
                    handleSoftKeyChar('/')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_MINUS -> {
                if (!event.isShiftPressed && isActiveUtilityToolChar(rawInput, '-')) {
                    handleSoftKeyChar('-')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_EQUALS -> {
                if (event.isShiftPressed) {
                    if (isActiveUtilityToolChar(rawInput, '+')) {
                        handleSoftKeyChar('+')
                        return consumeHardwareKey(keyCode)
                    }
                } else if (rawInput.isEmpty() && inputMode == NeximeInputMode.NORMAL) {
                    handleSoftKeyChar('=')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
                if (isActiveUtilityToolChar(rawInput, '+')) {
                    handleSoftKeyChar('+')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> {
                if (isActiveUtilityToolChar(rawInput, '*')) {
                    handleSoftKeyChar('*')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> {
                if (isActiveUtilityToolChar(rawInput, '/')) {
                    handleSoftKeyChar('/')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                if (isActiveUtilityToolChar(rawInput, '-')) {
                    handleSoftKeyChar('-')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_NUMPAD_DOT -> {
                if (isActiveUtilityToolChar(rawInput, '.')) {
                    handleSoftKeyChar('.')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_1 -> {
                if (event.isShiftPressed) {
                    handleSoftKeyChar('!')
                    return consumeHardwareKey(keyCode)
                } else if (isInActiveUtilityToolMode() && isActiveUtilityToolChar(rawInput, '1')) {
                    handleSoftKeyChar('1')
                    return consumeHardwareKey(keyCode)
                } else if (inputMode == NeximeInputMode.NORMAL && isMixedAlphanumericPrefix(rawInput)) {
                    handleSoftKeyChar('1')
                    return consumeHardwareKey(keyCode)
                } else if (rawInput.isNotEmpty()) {
                    selectCandidateAt(0)
                    return consumeHardwareKey(keyCode)
                }
            }
            in KeyEvent.KEYCODE_2..KeyEvent.KEYCODE_9 -> {
                if (event.isShiftPressed) {
                    val shiftedChar = when (keyCode) {
                        KeyEvent.KEYCODE_5 -> '%'
                        KeyEvent.KEYCODE_6 -> '^'
                        KeyEvent.KEYCODE_8 -> '*'
                        KeyEvent.KEYCODE_9 -> '('
                        else -> null
                    }
                    if (shiftedChar != null && isActiveUtilityToolChar(rawInput, shiftedChar)) {
                        handleSoftKeyChar(shiftedChar)
                        return consumeHardwareKey(keyCode)
                    }
                } else {
                    val digitChar = ('0'.code + (keyCode - KeyEvent.KEYCODE_0)).toChar()
                    if (isInActiveUtilityToolMode() && isActiveUtilityToolChar(rawInput, digitChar)) {
                        handleSoftKeyChar(digitChar)
                        return consumeHardwareKey(keyCode)
                    } else if (inputMode == NeximeInputMode.NORMAL && isMixedAlphanumericPrefix(rawInput)) {
                        handleSoftKeyChar(digitChar)
                        return consumeHardwareKey(keyCode)
                    } else if (isT9Active) {
                        handleT9DigitTap(digitChar)
                        return consumeHardwareKey(keyCode)
                    } else if (rawInput.isNotEmpty()) {
                        selectCandidateAt(keyCode - KeyEvent.KEYCODE_1)
                        return consumeHardwareKey(keyCode)
                    }
                }
            }
            KeyEvent.KEYCODE_0 -> {
                if (event.isShiftPressed) {
                    if (isActiveUtilityToolChar(rawInput, ')')) {
                        handleSoftKeyChar(')')
                        return consumeHardwareKey(keyCode)
                    }
                } else if (rawInput.isNotEmpty() &&
                    ((isInActiveUtilityToolMode() && isActiveUtilityToolChar(rawInput, '0')) ||
                        (inputMode == NeximeInputMode.NORMAL && isMixedAlphanumericPrefix(rawInput)))
                ) {
                    handleSoftKeyChar('0')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_TAB -> {
                if (rawInput.isNotEmpty() && candidates.isNotEmpty()) {
                    highlightedIndex = (highlightedIndex + 1) % candidates.size
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (rawInput.isNotEmpty() && candidates.isNotEmpty()) {
                    highlightedIndex = (highlightedIndex - 1).coerceAtLeast(0)
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (rawInput.isNotEmpty() && candidates.isNotEmpty()) {
                    highlightedIndex = (highlightedIndex + 1).coerceAtMost(candidates.lastIndex)
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_LEFT_BRACKET -> {
                val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
                if (rawInput.isNotEmpty() && !isWubi && !event.isShiftPressed) {
                    handleSoftKeyChar('[')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_GRAVE -> {
                val isWubi = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.WUBI
                if (rawInput.isNotEmpty() && !isWubi && !event.isShiftPressed) {
                    handleSoftKeyChar('`')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_APOSTROPHE -> {
                if (rawInput.isNotEmpty() && !event.isShiftPressed) {
                    handleSoftKeyChar('\'')
                    return consumeHardwareKey(keyCode)
                }
            }
            KeyEvent.KEYCODE_DEL -> {
                if (rawInput.isNotEmpty() || pendingSpaceUndo != null || (inlineTranslateActive && inlineTranslateSourceText.isNotEmpty())) {
                    handleBackspace()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastCommittedChineseWord = ""
                    popCommittedContext()
                }
            }
            KeyEvent.KEYCODE_SPACE -> {
                if (rawInput.isNotEmpty()) {
                    handleSpaceKey()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastCommittedChineseWord = ""
                }
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (rawInput.isNotEmpty() || awaitingCommitGen != 0L || (inlineTranslateActive && inlineTranslateResultText.isNotEmpty())) {
                    handleEnterKey()
                    return consumeHardwareKey(keyCode)
                } else if (showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastCommittedChineseWord = ""
                }
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (rawInput.isNotEmpty() || awaitingCommitGen != 0L || showingNextWordPredictions || candidates.isNotEmpty()) {
                    dismissNextWordPredictions()
                    lastCommittedChineseWord = ""
                    clearPendingInputBarrier()
                    clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                    return consumeHardwareKey(keyCode)
                }
            }
        }
    }
    return false
}
