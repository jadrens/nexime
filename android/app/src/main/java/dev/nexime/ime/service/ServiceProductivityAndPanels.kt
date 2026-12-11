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
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import dev.nexime.ime.NeximeInputMethodService.*
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_LAST_LATEX_CATEGORY
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RECENT_LATEX_IDS
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_THEME_MODE

internal fun NeximeInputMethodService.clearHandwritingState() {
    handwritingQueryJob?.cancel()
    handwritingQueryJob = null
    handwritingGenCounter.incrementAndGet()
    hasHandwritingStrokes = false
    handwritingClearEpoch++
    strokeInputCode = ""
    handwritingCandidates = emptyList()
    if (candidates.any { it.source == "handwriting" }) {
        candidates = emptyList()
        highlightedIndex = 0
        moreCandidatesExpanded = false
    }
}

internal fun NeximeInputMethodService.runStrokeCodeLookup(code: String) {
    handwritingQueryJob?.cancel()
    handwritingQueryJob = null
    val hwGen = handwritingGenCounter.incrementAndGet()
    if (code.isEmpty()) {
        handwritingCandidates = emptyList()
        return
    }
    val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
    handwritingQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        try {
            if (handwritingGenCounter.get() != hwGen) return@launch
            val hits = runCatching {
                NeximeUModeEngine.queryUMode(
                    rawInput = "u$code",
                    chaiziLookup = { c, lim -> lexiconRef?.lookupRadicalChaizi(c, lim).orEmpty() },
                    strokeLookup = { pat, lim -> lexiconRef?.lookupCharStrokes(pat, lim).orEmpty() },
                    toneLookup = { ch -> lexiconRef?.lookupCharToneReadings(ch) },
                    exactChaiziLookup = { c, lim -> lexiconRef?.lookupRadicalChaiziExact(c, lim).orEmpty() }
                )
            }.getOrDefault(emptyList())
            withContext(Dispatchers.Main.immediate) {
                if (handwritingGenCounter.get() != hwGen) return@withContext
                handwritingCandidates = hits
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            withContext(Dispatchers.Main.immediate) {
                if (handwritingGenCounter.get() == hwGen) {
                    handwritingCandidates = emptyList()
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSelectColorPreset(presetId: String) {
    val normalized = NeximeColorPreset.fromId(presetId).id
    colorPreset = normalized
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_COLOR_PRESET, normalized).apply()
    }
    applyWindowNavigationBarStyle()
}

internal fun NeximeInputMethodService.handleCallbackOnToggleShowKeyBorders() {
    val next = !showKeyBorders
    showKeyBorders = next
    if (isPrefsInitialized) {
        prefs.edit().putBoolean(PREF_SHOW_KEY_BORDERS, next).apply()
    }
    applyWindowNavigationBarStyle()
}

internal fun NeximeInputMethodService.handleCallbackOnSetThemeMode(mode: String) {
    val normalized = if (mode == "dark" || mode == "light") mode else "system"
    themeMode = normalized
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_THEME_MODE, normalized).apply()
    }
    applyWindowNavigationBarStyle()
}

internal fun NeximeInputMethodService.handleCallbackOnSetKeyboardThemeModeAndPreset(mode: String, preset: String) {
    val normMode = if (mode == "dark" || mode == "light") mode else "system"
    val normPreset = NeximeColorPreset.fromId(preset).id
    themeMode = normMode
    colorPreset = normPreset
    if (isPrefsInitialized) {
        prefs.edit()
            .putString(PREF_THEME_MODE, normMode)
            .putString(PREF_COLOR_PRESET, normPreset)
            .apply()
    }
    applyWindowNavigationBarStyle()
}

internal fun NeximeInputMethodService.handleCallbackOnCandidateSubCharCommit(ch: String) {
    if (ch.isEmpty()) return
    val baseCand = forgetConfirmCandidate
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    if (baseCand != null && rawInput.isNotEmpty() && !englishMode) {
        val partialSlice = resolvePartialSelectionSlice(baseCand, baseCand.text)
        if (partialSlice != null) {
            val (remainingRaw, takenSyls, ineligible) = partialSlice
            val consumedPrefix = rawInput.substring(0, (rawInput.length - remainingRaw.length).coerceAtLeast(0))
            val prevT9 = t9LockedOptions
            val prevIneligible = partialIneligibleForUserDict
            if (isInlineTranslateCapturing()) {
                appendToInlineTranslateSource(ch)
            } else {
                safeCommitText(ch)
                hadInlineComposingInEditor = false
                appendCommittedContext(ch)
            }
            partialSelectionStack.addLast(
                PartialSelectionFrame(
                    consumedRawPrefix = consumedPrefix,
                    committedEditorChunk = ch,
                    takenSyllablesCount = takenSyls.size,
                    prevIneligibleForUserDict = prevIneligible,
                    prevT9LockedOptions = prevT9
                )
            )
            partialPrefixText += ch
            partialSyllables.addAll(takenSyls)
            partialIneligibleForUserDict = true
            focusedSyllableRawEnd = 0
            singleCharFilter = false
            singleCharToneFilter = 0
            candidateLengthFilter = 0
            rawInput = remainingRaw
            if (isT9Active) {
                val consumedCount = baseCand.matchedSyllables?.size ?: baseCand.consumedSyllables ?: 0
                setT9LockedOptions(
                    if (consumedCount in 1 until prevT9.size) prevT9.drop(consumedCount) else emptyList()
                )
                runT9TranslationPipeline()
            } else {
                runTranslationPipeline()
            }
            return
        }
    }
    commitFinalText(ch)
}

internal fun NeximeInputMethodService.handleCallbackOnInsertSyllableSplitAt(rawIndex: Int) {
    forgetConfirmWord = null
    clearUndoChip()
    if (rawInput.isEmpty() || englishMode) return
    val cur = rawInput
    val idx = if (isT9Active) {
        val totalDigits = cur.count { it in '2'..'9' }
        when {
            rawIndex <= 0 -> 0
            rawIndex >= totalDigits -> cur.length
            else -> {
                var seen = 0
                var mapped = cur.length
                for (i in cur.indices) {
                    if (cur[i] in '2'..'9') {
                        seen++
                        if (seen == rawIndex) {
                            mapped = i + 1
                            break
                        }
                    }
                }
                mapped
            }
        }
    } else {
        rawIndex.coerceIn(0, cur.length)
    }
    val next = when {
        idx < cur.length && cur[idx] == '\'' -> {
            cur.removeRange(idx, idx + 1)
        }
        idx > 0 && cur[idx - 1] == '\'' -> {
            if (idx < cur.length) cur.removeRange(idx - 1, idx) else cur
        }
        idx in 1..cur.length -> {
            cur.substring(0, idx) + "'" + cur.substring(idx)
        }
        else -> cur
    }
    if (next != cur) {
        focusedSyllableRawEnd = 0
        rawInput = next
        if (isT9Active) {
            setT9LockedOptions(emptyList())
            runT9TranslationPipeline()
        } else {
            runTranslationPipeline()
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnTruncateToSyllable(rawEndIndex: Int) {
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    if (rawInput.isEmpty() || englishMode) return
    val maxLen = if (isT9Active) rawInput.count { it in '2'..'9' } else rawInput.length
    if (rawEndIndex !in 1..maxLen) return
    val nextFocus = if (focusedSyllableRawEnd == rawEndIndex || rawEndIndex >= maxLen) {
        0
    } else {
        rawEndIndex
    }
    focusedSyllableRawEnd = nextFocus
    val activeSpans = currentExpanded.spans
    val targetSpanCount = if (nextFocus > 0) {
        activeSpans.count { it.rawEnd <= nextFocus }.coerceAtLeast(1)
    } else {
        0
    }
    if (targetSpanCount > 0 && candidates.isNotEmpty()) {
        if (candidates.any { it.prefixSyllableCount(activeSpans.size) == targetSpanCount }) {
            candidates = applyFocusedSyllableOrdering(candidates, activeSpans)
            highlightedIndex = 0
            return
        }
    }
    if (isT9Active) {
        runT9TranslationPipeline()
    } else {
        runTranslationPipeline()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSetSingleCharToneFilter(tone: Int) {
    val normalized = tone.coerceIn(0, 4)
    val prev = singleCharToneFilter
    singleCharToneFilter = normalized
    if (normalized in 1..4 && prev == 0 && !singleCharFilter && !englishMode && rawInput.isNotEmpty() && !showingNextWordPredictions) {
        if (isT9Active) {
            runT9TranslationPipeline()
        } else {
            val schema = ShuangpinDecoder.getSchema(schemaId)
            if (schema.type != SchemaType.WUBI && currentExpanded.syllables.size > 1) {
                runTranslationPipeline()
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSetCandidateLengthFilter(lenFilter: Int) {
    val normalized = lenFilter.coerceIn(0, 3)
    val prev = candidateLengthFilter
    candidateLengthFilter = normalized
    if (normalized == 1 && prev != 1 && !singleCharFilter && !englishMode && rawInput.isNotEmpty() && !showingNextWordPredictions) {
        if (isT9Active) {
            runT9TranslationPipeline()
        } else {
            val schema = ShuangpinDecoder.getSchema(schemaId)
            if (schema.type != SchemaType.WUBI && currentExpanded.syllables.size > 1) {
                runTranslationPipeline()
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSelectFancyTextStyle(style: FancyTextStyle) {
    fancyTextStyle = style
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_FANCY_TEXT_STYLE, style.id).apply()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnCommitQuickPhrase(item: QuickPhraseItem) {
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    val needsClipboard = !isPrivacyHardened &&
        isUserUnlocked() &&
        item.content.contains("{clipboard}", ignoreCase = true)
    val clipText = if (needsClipboard) {
        readSystemClipboardPlainText(selfService)
    } else {
        null
    }
    val expandedText = QuickPhraseTemplateExpander.expand(
        template = item.content,
        clipboardText = clipText,
        isPrivacyHardened = isPrivacyHardened
    )
    if (expandedText.isNotEmpty()) {
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(expandedText)
        } else {
            val out = applyFancyTextIfEligible(expandedText)
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            safeCommitText(out)
            appendCommittedContext(out)
            updateAutoShiftState()
        }
    }
    overlayPanel = NeximeOverlayPanel.NONE
}

internal fun NeximeInputMethodService.handleCallbackOnAddQuickPhrase(category: QuickPhraseCategory, title: String, content: String) {
    if (isPrivacyHardened || !isUserUnlocked() || !isQuickPhraseStoreInitialized) return
    val added = quickPhraseStore.addPhrase(
        category = category,
        title = title,
        content = content,
        onPersisted = { bumpQuickPhrasesEpochFromIme() }
    )
    if (added != null) {
        quickPhrases = quickPhraseStore.getAll()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnDeleteQuickPhrase(id: String) {
    if (isPrivacyHardened || !isUserUnlocked() || !isQuickPhraseStoreInitialized) return
    if (quickPhraseStore.removePhrase(id, onPersisted = { bumpQuickPhrasesEpochFromIme() })) {
        quickPhrases = quickPhraseStore.getAll()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnTogglePinQuickPhrase(id: String) {
    if (isPrivacyHardened || !isUserUnlocked() || !isQuickPhraseStoreInitialized) return
    if (quickPhraseStore.togglePin(id, onPersisted = { bumpQuickPhrasesEpochFromIme() })) {
        quickPhrases = quickPhraseStore.getAll()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnToggleInlineTranslate() {
    if (BuildConfig.OFFLINE || isPrivacyHardened || !isUserUnlocked()) {
        closeInlineTranslate()
        return
    }
    if (inlineTranslateActive) {
        closeInlineTranslate()
    } else {
        forgetConfirmWord = null
        clearUndoChip()
        if (overlayPanel == NeximeOverlayPanel.HANDWRITING) {
            clearHandwritingState()
        }
        overlayPanel = NeximeOverlayPanel.NONE
        inlineTranslateActive = true
        clearInlineTranslateBuffers()
        if (hadInlineComposingInEditor) {
            clearEditorInlineComposing(currentInputConnection)
        }
        if (hadEnglishComposingInEditor) {
            markOwnEditorMutation()
            runCatching {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            hadEnglishComposingInEditor = false
        }
        val topPreview = candidates.firstOrNull()?.takeIf { it.source != "raw_fallback" }?.text
        if (rawInput.isNotEmpty() && !topPreview.isNullOrEmpty()) {
            scheduleInlineTranslation(topPreview, debounceMs = 120L)
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnCycleTranslateDirection() {
    val next = when (inlineTranslateDirection) {
        TranslateDirection.AUTO_ZH_EN -> TranslateDirection.ZH_TO_EN
        TranslateDirection.ZH_TO_EN -> TranslateDirection.EN_TO_ZH
        TranslateDirection.EN_TO_ZH -> TranslateDirection.ZH_TO_JA
        TranslateDirection.ZH_TO_JA -> TranslateDirection.ZH_TO_KO
        TranslateDirection.ZH_TO_KO -> TranslateDirection.AUTO_ZH_EN
    }
    inlineTranslateDirection = next
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_TRANSLATE_DIRECTION, next.id).apply()
    }
    if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
        val activeSource = inlineTranslateSourceText.ifEmpty {
            if (rawInput.isNotEmpty()) {
                candidates.firstOrNull()?.takeIf { it.source != "raw_fallback" }?.text.orEmpty()
            } else {
                ""
            }
        }
        if (activeSource.isNotEmpty()) {
            scheduleInlineTranslation(activeSource, debounceMs = 80L)
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnCommitInlineTranslation() {
    val translated = inlineTranslateResultText.trim()
    if (translated.isEmpty()) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
    }
    clearInlineTranslateBuffers()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    safeCommitText(translated)
    appendCommittedContext(translated)
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleCallbackOnClearInlineTranslation() {
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
    }
    clearInlineTranslateBuffers()
}

internal fun NeximeInputMethodService.handleCallbackOnRetryInlineTranslation() {
    inlineTranslationEngine.resetCircuitBreaker()
    inlineTranslateErrorMessage = null
    val activeSource = inlineTranslateSourceText.ifEmpty {
        if (rawInput.isNotEmpty()) {
            candidates.firstOrNull()?.takeIf { it.source != "raw_fallback" }?.text.orEmpty()
        } else {
            ""
        }
    }
    if (activeSource.isNotEmpty()) {
        scheduleInlineTranslation(activeSource, debounceMs = 0L)
    }
}

internal fun NeximeInputMethodService.handleCallbackOnHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) {
    if (!showsHandwritingCanvas(inputMode, overlayPanel, inputLanguage)) return
    if (strokes.none { it.isNotEmpty() }) {
        clearHandwritingState()
        return
    }
    handwritingQueryJob?.cancel()
    val hwGen = handwritingGenCounter.incrementAndGet()
    if (!hasHandwritingStrokes) {
        dismissNextWordPredictions()
    }
    hasHandwritingStrokes = true
    val script = requireNotNull(toolbarHandwritingLanguage(inputLanguage).handwritingScript())
    val strokesCopy = strokes.map { it.toList() }
    handwritingQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        if (handwritingGenCounter.get() != hwGen) return@launch
        val hits = try {
            handwritingRecognizer.recognize(strokesCopy, script, limit = 16).map { match ->
                RichCandidate(
                    id = "handwriting_${match.character}",
                    text = match.character,
                    source = "handwriting",
                    score = 1.0 - match.score
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            emptyList()
        }
        withContext(Dispatchers.Main.immediate) {
            if (handwritingGenCounter.get() != hwGen) return@withContext
            handwritingCandidates = hits
            candidates = hits
            highlightedIndex = 0
            if (hits.isEmpty()) moreCandidatesExpanded = false
            val top = hits.firstOrNull()
            val pauseMs = handwritingAutoCommitMs
            if (top != null && pauseMs in HANDWRITING_AUTO_COMMIT_RANGE) {
                delay(pauseMs.toLong())
                if (handwritingGenCounter.get() == hwGen && handwritingAutoCommitMs == pauseMs &&
                    showsHandwritingCanvas(inputMode, overlayPanel, inputLanguage) &&
                    candidates.firstOrNull() === top && currentInputConnection != null
                ) {
                    handleCallbackOnCommitHandwritingCandidate(top)
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnStrokeKeyTap(strokeChar: Char) {
    val ch = strokeChar.lowercaseChar()
    if (ch !in setOf('h', 's', 'p', 'n', 'z', '*') || strokeInputCode.length >= 24) return
    val next = strokeInputCode + ch
    strokeInputCode = next
    runStrokeCodeLookup(next)
}

internal fun NeximeInputMethodService.handleCallbackOnStrokeBackspace() {
    if (strokeInputCode.isEmpty()) return
    val next = strokeInputCode.dropLast(1)
    strokeInputCode = next
    runStrokeCodeLookup(next)
}

internal fun NeximeInputMethodService.handleCallbackOnStrokeClear() {
    clearHandwritingState()
}

internal fun NeximeInputMethodService.handleCallbackOnCommitHandwritingCandidate(candidate: RichCandidate) {
    if (candidate.text.isEmpty()) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearHandwritingState()
    commitFinalText(candidate.text)
}

internal fun NeximeInputMethodService.handleCallbackOnCommitKaomoji(kaomoji: String) {
    if (kaomoji.isEmpty()) return
    forgetConfirmWord = null
    clearUndoChip()
    if (rawInput.isNotEmpty()) {
        flushComposeAndCommitPunctuation(kaomoji)
    } else {
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(kaomoji)
        } else {
            safeCommitText(kaomoji)
            appendCommittedContext(kaomoji)
        }
    }
    recordRecentKaomoji(kaomoji)
}

internal fun NeximeInputMethodService.handleCallbackOnCommitBigBangText(text: String) {
    if (isPrivacyHardened) return
    if (text.isEmpty()) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    if (isInlineTranslateCapturing()) {
        appendToInlineTranslateSource(text)
    } else {
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        safeCommitText(text)
        appendCommittedContext(text)
        updateAutoShiftState()
    }
    overlayPanel = NeximeOverlayPanel.NONE
}

internal fun NeximeInputMethodService.handleCallbackOnToggleEnglishInputMode() {
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    pendingSpaceUndo = null
    if (englishMode && !englishLetterMode && rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    val next = !englishLetterMode
    englishLetterMode = next
    if (isPrefsInitialized) {
        prefs.edit().putBoolean(PREF_ENGLISH_LETTER_MODE, next).apply()
    }
    if (next) {
        if (shiftTriggeredByAutoCap) {
            shiftState = NeximeShiftState.OFF
            shiftTriggeredByAutoCap = false
            lastShiftTapElapsedMs = 0L
        }
        dismissNextWordPredictions()
        clearEnglishAutocorrectUndo()
    } else {
        updateAutoShiftState()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnToggleTwoRowCandidateMode() {
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    val next = !twoRowCandidateMode
    twoRowCandidateMode = next
    if (isPrefsInitialized) {
        prefs.edit().putBoolean(PREF_TWO_ROW_CANDIDATES, next).apply()
    }
    clearAsyncCandidatesState()
    if (rawInput.isNotEmpty()) {
        if (isEnglishAutocompleteActive) {
            updateEnglishComposing()
        } else if (!englishMode && isPhaseZeroLexiconInitialized) {
            if (isT9Active) {
                runT9TranslationPipeline()
            } else {
                runTranslationPipeline()
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnAsyncCandidateClick(candidate: RichCandidate) {
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    handleCandidateTap(candidate, isAsync = true)
}

internal fun NeximeInputMethodService.handleCallbackOnDismissLatexReturnChip() {
    latexReturnChipVisible = false
}

internal fun NeximeInputMethodService.handleCallbackOnLatexCategoryChanged(category: LatexCategory) {
    activeLatexCategory = category
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_LAST_LATEX_CATEGORY, category.name).apply()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnLatexMathQwertyChanged(showQwerty: Boolean) {
    activeLatexMathQwerty = showQwerty
}

internal fun NeximeInputMethodService.handleCallbackOnCommitLatexLiteral(text: String) {
    if (text.isEmpty()) return
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    if (isInlineTranslateCapturing()) {
        appendToInlineTranslateSource(text)
        return
    }
    if (text.length == 1 && (text[0] == ')' || text[0] == ']' || text[0] == '}')) {
        val afterCh = runCatching {
            currentInputConnection?.getTextAfterCursor(1, 0)?.firstOrNull()
        }.getOrNull()
        if (afterCh == text[0]) {
            handleCallbackOnSpaceCursorMoveResult(1)
            return
        }
    }
    safeCommitText(text)
    appendCommittedContext(text)
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
}

internal fun NeximeInputMethodService.handleCallbackOnLatexSmartTabJump() {
    val ic = currentInputConnection ?: return
    val after = runCatching { ic.getTextAfterCursor(32, 0)?.toString().orEmpty() }.getOrDefault("")
    val jump = computeLatexSmartTabJumpOffset(after)
    if (jump > 0) {
        handleCallbackOnSpaceCursorMoveResult(jump)
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSpaceCursorMoveResult(deltaSteps: Int): Boolean {
    if (deltaSteps == 0) return false
    // When actively composing with candidates, horizontal scrub highlights candidates left/right
    if (rawInput.isNotEmpty() && candidates.isNotEmpty()) {
        val nextIdx = (highlightedIndex + deltaSteps).coerceIn(0, candidates.lastIndex)
        val moved = nextIdx != highlightedIndex
        highlightedIndex = nextIdx
        return moved
    }
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    dismissNextWordPredictions()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false

    val ic = currentInputConnection ?: return false
    val ext = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
    val extText = ext?.text
    if (ext != null && extText != null && ext.selectionEnd >= 0) {
        val textLen = extText.length
        val currentPos = ext.selectionEnd.coerceIn(0, textLen)
        val targetPos = (currentPos + deltaSteps).coerceIn(0, textLen)
        if (targetPos == currentPos) {
            return false
        }
        markOwnEditorMutation()
        val ok = runCatching { ic.setSelection(targetPos, targetPos) }.getOrDefault(false)
        if (ok) {
            updateAutoShiftState()
            return true
        }
    }

    // Fallback for custom editors/WebViews that return null for getExtractedText
    if (deltaSteps < 0) {
        val before = runCatching { ic.getTextBeforeCursor(1, 0) }.getOrNull()
        if (before != null && before.isEmpty()) return false
    } else {
        val after = runCatching { ic.getTextAfterCursor(1, 0) }.getOrNull()
        if (after != null && after.isEmpty()) return false
    }
    val keyCode = if (deltaSteps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
    repeat(min(abs(deltaSteps), 6)) {
        handleCallbackOnCursorDpad(keyCode)
    }
    return true
}

internal fun NeximeInputMethodService.handleCallbackOnCommitLatexSnippet(beforeCursor: String, afterCursor: String, snippetId: String) {
    if (beforeCursor.isEmpty() && afterCursor.isEmpty()) return
    forgetConfirmWord = null
    forgetConfirmCandidate = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    if (!isPrivacyHardened && snippetId.isNotEmpty() && LatexCatalog.findById(snippetId) != null) {
        val updated = buildList {
            add(snippetId)
            for (id in recentLatexIds) {
                if (id != snippetId && size < 24) {
                    add(id)
                }
            }
        }
        recentLatexIds = updated
        if (isPrefsInitialized && isUserUnlocked()) {
            prefs.edit().putString(PREF_RECENT_LATEX_IDS, updated.joinToString(",")).apply()
        }
    }
    if (isInlineTranslateCapturing()) {
        appendToInlineTranslateSource(beforeCursor + afterCursor)
        return
    }
    if (afterCursor.isEmpty()) {
        safeCommitText(beforeCursor)
        appendCommittedContext(beforeCursor)
    } else {
        commitSmartPunctuationEdit(
            SmartPunctuationEdit(
                deleteBefore = 0,
                commitText = beforeCursor + afterCursor,
                cursorBackOffset = afterCursor.length
            )
        )
    }
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    updateAutoShiftState()
}
