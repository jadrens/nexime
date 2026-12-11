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
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_X_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_Y_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_HANDWRITING_FULL_SCREEN
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SHOW_NUMBER_ROW
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SHOW_SHUANGPIN_HINTS
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_THEME_MODE

internal fun NeximeInputMethodService.createComposeInputView(): View {
    activeComposeView?.disposeComposition()
    activeComposeView = null

    window?.window?.decorView?.let { decor ->
        decor.setViewTreeLifecycleOwner(this)
        decor.setViewTreeViewModelStoreOwner(this)
        decor.setViewTreeSavedStateRegistryOwner(this)
    }
    applyWindowNavigationBarStyle()

    return ComposeView(this).apply {
        activeComposeView = this
        setViewTreeLifecycleOwner(selfService)
        setViewTreeViewModelStoreOwner(selfService)
        setViewTreeSavedStateRegistryOwner(selfService)
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            // Observe gestureResetEpoch so configuration changes immediately trigger clean recomposition
            @Suppress("UNUSED_VARIABLE")
            val cfgEpoch = gestureResetEpoch
            val schema = ShuangpinDecoder.getSchema(schemaId)
            val composingPreedit = if (rawInput.isNotEmpty() && !englishMode) {
                currentExpanded.displayPreedit.ifEmpty {
                    currentExpanded.inlinePreedit.ifEmpty { rawInput }
                }
            } else {
                ""
            }
            val uiState = NeximeUiState(
                schema = schema,
                layer = currentLayer,
                overlayPanel = overlayPanel,
                englishMode = englishMode,
                inputLanguage = inputLanguage,
                traditionalChinese = traditionalChinese,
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
                hiddenToolbarTools = hiddenToolbarTools,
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
                clipboardSuggestion = clipboardSuggestion,
                hasMediaPermission = hasMediaPermission,
                voiceState = voiceState,
                colorPreset = colorPreset,
                showKeyBorders = showKeyBorders,
                isIncognito = isIncognito,
                digitSubMode = digitSubMode,
                floatingMode = floatingMode,
                floatingOffsetXDp = floatingOffsetXDp,
                floatingOffsetYDp = floatingOffsetYDp,
                keyPreviewPopupEnabled = keyPreviewPopupEnabled,
                longPressDelayMs = longPressDelayMs,
                glideTypingEnabled = glideTypingEnabled,
                t9SidebarSyllables = t9SidebarSyllables,
                t9LockedSyllables = t9LockedSyllables,
                smartClipEntities = smartClipEntities,
                undoChipLabel = undoChipLabel,
                undoChipPreview = undoChipPreview,
                forgetConfirmWord = forgetConfirmWord,
                recentEmojis = recentEmojis,
                clipboardMultiSelectMode = clipboardMultiSelectMode,
                selectedClipIds = selectedClipIds,
                flickUpEnabled = flickUpEnabled,
                flickDownUppercaseEnabled = flickDownUppercaseEnabled,
                composingSpans = if (rawInput.isNotEmpty() && !englishMode) currentExpanded.spans else emptyList(),
                t9IdlePunctuations = t9IdlePunctuations,
                singleCharToneFilter = singleCharToneFilter,
                candidateLengthFilter = candidateLengthFilter,
                fancyTextStyle = fancyTextStyle,
                quickPhrases = quickPhrases,
                inlineTranslateActive = inlineTranslateActive,
                inlineTranslateDirection = inlineTranslateDirection,
                inlineTranslateSourceText = inlineTranslateSourceText,
                inlineTranslateResultText = inlineTranslateResultText,
                inlineTranslateLoading = inlineTranslateLoading,
                inlineTranslateOfflineFallback = inlineTranslateOfflineFallback,
                inlineTranslateErrorMessage = inlineTranslateErrorMessage,
                handwritingCandidates = handwritingCandidates,
                handwritingClearEpoch = handwritingClearEpoch,
                handwritingFullScreen = isFullScreenHandwriting,
                strokeInputCode = strokeInputCode,
                recentKaomoji = recentKaomoji,
                englishLetterMode = englishLetterMode,
                twoRowCandidateMode = twoRowCandidateMode,
                showingNextWordPredictions = showingNextWordPredictions,
                asyncCandidates = asyncCandidates,
                asyncCloudLoading = asyncCloudLoading,
                asyncLlmLoading = asyncLlmLoading,
                recentLatexIds = recentLatexIds,
                hideJapaneseInput = hideJapaneseInput,
                recentInputLanguages = recentInputLanguages,
                latexReturnChipVisible = latexReturnChipVisible,
                hasPartialMediaPermissionOnly = hasPartialMediaPermissionOnly,
                activeLatexCategory = activeLatexCategory,
                activeLatexMathQwerty = activeLatexMathQwerty,
                focusedSyllableRawEnd = focusedSyllableRawEnd
            )
            NeximeImeRoot(
                state = uiState,
                callbacks = keyboardCallbacks,
                inlineAutofillViews = inlineAutofillViews,
                rmsLevelProvider = {
                    if (isVoiceControllerInitialized) voiceController.liveRmsState.floatValue else 0f
                }
            )
        }
    }
}

internal fun NeximeInputMethodService.applyInputLanguage(
    language: NeximeInputLanguage,
    recordRecent: Boolean
) {
    val visible = coerceVisibleInputLanguage(language, recentInputLanguages, hideJapaneseInput)
    if (recordRecent) {
        recentInputLanguages = promoteRecentInputLanguage(recentInputLanguages, visible, hideJapaneseInput)
    }
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    clearHandwritingState()
    clearPendingInputBarrier()
    if (rawInput.isNotEmpty()) {
        val visibleText = if (japaneseMode) JapaneseRomajiEngine.convertRomajiToKana(rawInput).preedit else rawInput
        commitRawBuffer(visibleText)
    } else {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    lastEnglishWord = ""
    lastCommittedChineseWord = ""
    lastCommitWasAutoSpace = false
    inputLanguage = visible
    if (visible == NeximeInputLanguage.JAPANESE) {
        val appCtx = applicationContext
        mainScope.launch(lexiconQueryDispatcher) {
            JapaneseRomajiEngine.ensureDictionaryLoaded(appCtx)
        }
    }
    if (inputMode == NeximeInputMode.NORMAL) {
        userPreferredInputLanguage = visible
        persistPreferredInputLanguage()
    }
    if (isVoiceControllerInitialized) {
        voiceController.updateConfiguration(
            voiceLangMode = voiceLanguageMode,
            preferOnDevice = voicePreferOnDevice,
            englishMode = visible == NeximeInputLanguage.ENGLISH
        )
    }
    shiftState = NeximeShiftState.OFF
    shiftTriggeredByAutoCap = false
    lastShiftTapElapsedMs = 0L
    moreCandidatesExpanded = false
    singleCharFilter = false
    singleCharToneFilter = 0
    candidateLengthFilter = 0
    overlayPanel = NeximeOverlayPanel.NONE
    currentLayer = if (usesChineseT9(visible, inputMode, NeximeLayer.PRIME, ShuangpinDecoder.getSchema(schemaId).type)) {
        NeximeLayer.T9
    } else {
        NeximeLayer.PRIME
    }
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.createKeyboardCallbacks(): NeximeKeyboardCallbacks = object : NeximeKeyboardCallbacks {
    override fun onKeyPressHaptic() {
        performKeyFeedback(KeyHapticKind.TAP)
    }

    override fun onKeyHaptic(kind: KeyHapticKind) {
        performKeyFeedback(kind)
    }

    override fun onPrimaryChar(ch: Char) {
        handleSoftKeyChar(ch)
    }

    override fun onSecondarySymbol(text: String) {
        handleSecondarySymbol(text)
    }

    override fun onCommitSymbolText(text: String) {
        handleCommitSymbolText(text)
    }

    override fun onBackspaceTap() {
        forgetConfirmWord = null
        if (overlayPanel == NeximeOverlayPanel.VOICE) {
            if (undoVoiceLastUtterance()) {
                return
            }
            lastVoiceCommittedExact = ""
            if (isVoiceControllerInitialized) {
                voiceController.clearCommittedHistory()
            }
        }
        handleBackspace()
    }

    override fun onClearComposing() {
        forgetConfirmWord = null
        clearUndoChip()
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        clearPendingInputBarrier()
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        if (inlineTranslateActive && rawInput.isEmpty()) {
            scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 120L)
        }
        updateAutoShiftState()
    }

    override fun onSpaceTap() {
        forgetConfirmWord = null
        clearUndoChip()
        handleSpaceKey()
    }

    override fun onSpaceCursorMove(deltaSteps: Int) {
        handleCallbackOnSpaceCursorMoveResult(deltaSteps)
    }

    override fun onSpaceCursorMoveResult(deltaSteps: Int): Boolean =
        handleCallbackOnSpaceCursorMoveResult(deltaSteps)

    override fun onBackspaceSwipeUpdate(steps: Int) {
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        if (rawInput.isNotEmpty()) {
            if (steps >= 1) {
                val savedRaw = rawInput
                val savedT9Locks = t9LockedOptions
                swipeClearedComposingOnly = true
                clearEnglishAutocorrectUndo()
                pendingSpaceUndo = null
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
                lastClearedComposingRaw = savedRaw
                lastClearedComposingT9Locks = savedT9Locks
                undoChipMode = UndoChipMode.COMPOSING_RESTORE
                undoChipLabel = "恢复拼音"
                undoChipPreview = savedRaw.take(14)
                if (inlineTranslateActive && rawInput.isEmpty()) {
                    scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 120L)
                }
            }
            return
        }
        if (swipeClearedComposingOnly) {
            if (steps <= 0) {
                swipeClearedComposingOnly = false
                val savedRaw = lastClearedComposingRaw
                val savedT9 = lastClearedComposingT9Locks
                clearUndoChip()
                if (savedRaw.isNotEmpty()) {
                    rawInput = savedRaw
                    if (isT9Active) {
                        setT9LockedOptions(savedT9)
                        runT9TranslationPipeline()
                    } else if (isEnglishAutocompleteActive) {
                        updateEnglishComposing()
                    } else {
                        runTranslationPipeline()
                    }
                }
            }
            return
        }
        val ic = currentInputConnection ?: return
        if (steps <= 0) {
            if (isBackspaceSwipeActive && swipeDeleteBaseCursor >= 0) {
                markOwnEditorMutation()
                runCatching { ic.setSelection(swipeDeleteBaseCursor, swipeDeleteBaseCursor) }
            }
            isBackspaceSwipeActive = false
            swipeDeleteBaseCursor = -1
            swipeDeleteBaseTextBefore = ""
            swipeDeleteCurrentLength = 0
            return
        }
        if (!isBackspaceSwipeActive) {
            val ext = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
            val basePos = if (ext != null && ext.selectionStart >= 0 && ext.selectionEnd >= 0) {
                ext.startOffset.coerceAtLeast(0) + min(ext.selectionStart, ext.selectionEnd)
            } else {
                -1
            }
            val before = runCatching {
                ic.getTextBeforeCursor(200, 0)?.toString().orEmpty()
            }.getOrDefault("")
            swipeDeleteBaseCursor = basePos
            swipeDeleteBaseTextBefore = before
            isBackspaceSwipeActive = true
        }
        val spanLen = computeSwipeDeleteWordSpanLength(swipeDeleteBaseTextBefore, steps)
        swipeDeleteCurrentLength = spanLen
        if (swipeDeleteBaseCursor >= 0) {
            val start = (swipeDeleteBaseCursor - spanLen).coerceAtLeast(0)
            markOwnEditorMutation()
            runCatching { ic.setSelection(start, swipeDeleteBaseCursor) }
        }
    }

    override fun onBackspaceSwipeCommit() {
        val ic = currentInputConnection
        val wasActive = isBackspaceSwipeActive
        val spanLen = swipeDeleteCurrentLength
        val cachedBefore = swipeDeleteBaseTextBefore
        swipeClearedComposingOnly = false
        isBackspaceSwipeActive = false
        swipeDeleteBaseCursor = -1
        swipeDeleteBaseTextBefore = ""
        swipeDeleteCurrentLength = 0
        if (!wasActive || ic == null || spanLen <= 0) return

        val selected = runCatching { ic.getSelectedText(0)?.toString() }.getOrNull()
        markOwnEditorMutation()
        val deletedText = if (!selected.isNullOrEmpty()) {
            runCatching { ic.commitText("", 1) }
            selected
        } else {
            val fallbackDeleted = cachedBefore.takeLast(min(spanLen, cachedBefore.length))
            runCatching { ic.deleteSurroundingText(spanLen, 0) }
            fallbackDeleted
        }
        if (deletedText.isNotEmpty()) {
            lastSwipeDeletedText = deletedText
            lastGlideCommittedText = ""
            undoChipMode = UndoChipMode.SWIPE_DELETE_RESTORE
            undoChipLabel = "撤销删除"
            undoChipPreview = deletedText.trim().replace("\n", " ").take(12).ifEmpty { deletedText.take(12) }
            dismissNextWordPredictions()
            clearEnglishAutocorrectUndo()
            pendingSpaceUndo = null
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            if (rollingCtx.endsWith(deletedText)) {
                rollingCtx = rollingCtx.dropLast(deletedText.length)
            }
        }
        updateAutoShiftState()
    }

    override fun onBackspaceDeleteWord() {
        forgetConfirmWord = null
        clearUndoChip()
        if (rawInput.isNotEmpty()) {
            clearEnglishAutocorrectUndo()
            pendingSpaceUndo = null
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            if (inlineTranslateActive && rawInput.isEmpty()) {
                scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 120L)
            }
            updateAutoShiftState()
            return
        }
        val ic = currentInputConnection ?: return
        dismissNextWordPredictions()
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        markOwnEditorMutation()
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            runCatching { ic.commitText("", 1) }
            selectionLockActive = false
        } else {
            val textBefore = runCatching {
                ic.getTextBeforeCursor(80, 0)?.toString().orEmpty()
            }.getOrDefault("")
            val spanLen = computeSwipeDeleteWordSpanLength(textBefore, 1)
            if (spanLen > 0) {
                runCatching { ic.deleteSurroundingText(spanLen, 0) }
                rollingCtx = if (rollingCtx.length >= spanLen) rollingCtx.dropLast(spanLen) else ""
            } else {
                runCatching { ic.deleteSurroundingTextInCodePoints(1, 0) }
                popCommittedContext()
            }
        }
        updateAutoShiftState()
    }

    override fun onGlideFinished(points: List<GlideTypingEngine.GlidePoint>) {
        handleGlideFinished(points)
    }

    override fun onT9DigitTap(digit: Char) {
        handleT9DigitTap(digit)
    }

    override fun onT9SyllableSelect(option: T9PinyinEngine.T9SyllableOption) {
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        clearUndoChip()
        if (rawInput.isEmpty()) return
        val slot = option.lockSlotIndex
        val nextLocks = if (slot in t9LockedOptions.indices) {
            if (option.isLocked || t9LockedOptions[slot].syllable == option.syllable) {
                t9LockedOptions.take(slot)
            } else {
                t9LockedOptions.take(slot) + option.copy(isLocked = true)
            }
        } else {
            t9LockedOptions + option.copy(isLocked = true)
        }
        setT9LockedOptions(nextLocks)
        runT9TranslationPipeline()
    }

    override fun onUndoChipTap() {
        val mode = undoChipMode
        when (mode) {
            UndoChipMode.SWIPE_DELETE_RESTORE -> {
                val restore = lastSwipeDeletedText
                clearUndoChip()
                if (restore.isNotEmpty()) {
                    markOwnEditorMutation()
                    safeCommitText(restore)
                    appendCommittedContext(restore)
                    updateAutoShiftState()
                }
            }
            UndoChipMode.GLIDE_UNDO -> {
                undoLastGlideCommit()
            }
            UndoChipMode.COMPOSING_RESTORE -> {
                val savedRaw = lastClearedComposingRaw
                val savedT9 = lastClearedComposingT9Locks
                clearUndoChip()
                if (savedRaw.isNotEmpty()) {
                    dismissNextWordPredictions()
                    rawInput = savedRaw
                    if (isT9Active) {
                        setT9LockedOptions(savedT9)
                        runT9TranslationPipeline()
                    } else if (isEnglishAutocompleteActive) {
                        updateEnglishComposing()
                    } else {
                        runTranslationPipeline()
                    }
                }
            }
            UndoChipMode.CANDIDATE_RESTORE -> {
                val word = lastBlockedCandidate
                clearUndoChip()
                if (word != null && isUserDictInitialized) {
                    userDict.unblockWord(word)
                    publishBlockedWordsChange(userDict)
                    refreshCandidatesAfterBlockChange()
                }
            }
            UndoChipMode.NONE -> {
                clearUndoChip()
            }
        }
    }

    override fun onUndoChipDismiss() {
        clearUndoChip()
    }

    override fun onSmartClipEntityTap(entity: SmartClipEntity) {
        forgetConfirmWord = null
        clearUndoChip()
        clearEnglishAutocorrectUndo()
        pendingSpaceUndo = null
        dismissNextWordPredictions()
        if (rawInput.isNotEmpty()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
        }
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(entity.value)
        } else {
            markOwnEditorMutation()
            safeCommitText(entity.value)
            appendCommittedContext(entity.value)
        }
        smartClipEntities = emptyList()
        clipboardSuggestion?.let { sugg ->
            val hasExtraContext = !sugg.isImage && sugg.text.trim().length > entity.value.length + 2
            if (!hasExtraContext) {
                if (isClipboardStoreInitialized) {
                    clipboardStore.dismissSuggestion(sugg.id)
                }
                clipboardSuggestion = null
            }
        }
        updateAutoShiftState()
    }

    override fun onEnterTap() {
        forgetConfirmWord = null
        clearUndoChip()
        handleEnterKey()
    }

    override fun onShiftTap() {
        handleShiftTap()
    }

    override fun onToggleLanguage() {
        if (inputMode != NeximeInputMode.NORMAL) return
        val step = toggleInputLanguage(
            current = inputLanguage,
            recent = recentInputLanguages,
            hideJapanese = hideJapaneseInput,
            burstOrder = languageBurstOrder,
            lastToggleElapsedMs = lastLanguageToggleElapsedMs,
            nowMs = SystemClock.elapsedRealtime()
        )
        languageBurstOrder = step.burstOrder
        lastLanguageToggleElapsedMs = step.lastToggleElapsedMs
        recentInputLanguages = step.recent
        applyInputLanguage(step.next, recordRecent = false)
    }

    override fun onSelectInputLanguage(language: NeximeInputLanguage) {
        if (inputMode != NeximeInputMode.NORMAL) return
        if (overlayPanel == NeximeOverlayPanel.LANGUAGES && inputLanguage == language) {
            onSetOverlayPanel(NeximeOverlayPanel.NONE)
            return
        }
        languageBurstOrder = null
        applyInputLanguage(language, recordRecent = true)
    }

    override fun onSetHideJapaneseInput(hide: Boolean) {
        if (hide == hideJapaneseInput) return
        hideJapaneseInput = hide
        recentInputLanguages = normalizeRecentInputLanguages(recentInputLanguages, hide)
        languageBurstOrder = null
        userPreferredInputLanguage = coerceVisibleInputLanguage(userPreferredInputLanguage, recentInputLanguages, hide)
        val visible = coerceVisibleInputLanguage(inputLanguage, recentInputLanguages, hide)
        if (visible != inputLanguage && inputMode == NeximeInputMode.NORMAL) {
            applyInputLanguage(visible, recordRecent = true)
            return
        }
        if (inputMode != NeximeInputMode.NORMAL) {
            inputLanguage = NeximeInputLanguage.ENGLISH
        }
        persistPreferredInputLanguage(includeLanguage = true)
    }

    override fun canSwitchInputMethod(): Boolean = shouldOfferSwitchingToNextInputMethod()

    override fun onShowInputMethodPicker() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showInputMethodPicker()
    }

    override fun onSwitchLayer(layer: NeximeLayer) {
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        if (rawInput.isEmpty()) {
            dismissNextWordPredictions()
        }
        val resolvedLayer = if (
            layer == NeximeLayer.PRIME &&
            usesChineseT9(inputLanguage, inputMode, layer, ShuangpinDecoder.getSchema(schemaId).type)
        ) {
            NeximeLayer.T9
        } else {
            layer
        }
        currentLayer = resolvedLayer
        overlayPanel = NeximeOverlayPanel.NONE
        moreCandidatesExpanded = false
        singleCharFilter = false
        singleCharToneFilter = 0
        candidateLengthFilter = 0
        if (resolvedLayer != NeximeLayer.PRIME && shiftState == NeximeShiftState.ONCE) {
            shiftState = NeximeShiftState.OFF
            lastShiftTapElapsedMs = 0L
        }
    }

    override fun onCandidateTap(index: Int, candidate: RichCandidate) {
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        handleCandidateTap(candidate, isAsync = false)
    }

    override fun onCandidateLongPress(index: Int, candidate: RichCandidate) {
        if (candidate.text.isBlank() || candidate.source.startsWith("plugin") || candidate.source == "handwriting") return
        forgetConfirmWord = candidate.text
        forgetConfirmCandidate = candidate
    }

    override fun onAsyncCandidateLongPress(index: Int, candidate: RichCandidate) {
        if (candidate.text.isBlank() || candidate.source.startsWith("plugin")) return
        forgetConfirmWord = candidate.text
        forgetConfirmCandidate = candidate
    }

    override fun onForgetWordConfirm(word: String) {
        val clean = word.trim()
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        if (clean.isEmpty() || !isUserDictInitialized || userDict.isBlocked(clean)) return
        userDict.blockWord(clean)
        publishBlockedWordsChange(userDict)
        clearUndoChip()
        lastBlockedCandidate = clean
        undoChipMode = UndoChipMode.CANDIDATE_RESTORE
        undoChipLabel = selfService.getString(R.string.candidate_blocked_undo)
        val keepNextWord = showingNextWordPredictions
        candidates = candidates.filterNot { it.text.equals(clean, ignoreCase = true) }
        latestAsyncCloudCandidates = latestAsyncCloudCandidates.filterNot { it.text.equals(clean, ignoreCase = true) }
        latestAsyncLlmCandidates = latestAsyncLlmCandidates.filterNot { it.text.equals(clean, ignoreCase = true) }
        asyncCandidates = asyncCandidates.filterNot { it.text.equals(clean, ignoreCase = true) }
        highlightedIndex = 0
        refreshCandidatesAfterBlockChange(keepNextWord)
    }

    private fun publishBlockedWordsChange(dict: AndroidUserDict) {
        if (!isPrefsInitialized) return
        mainScope.launch {
            withContext(Dispatchers.IO) { dict.awaitPendingWritesIo() }
            val nextEpoch = prefs.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L) + 1L
            lastSelfShortcutsEpoch = nextEpoch
            prefs.edit().putLong(PREF_SHORTCUTS_EPOCH, nextEpoch).apply()
        }
    }

    private fun refreshCandidatesAfterBlockChange(refreshNextWord: Boolean = true) {
        when {
            rawInput.isNotEmpty() && isEnglishAutocompleteActive -> updateEnglishComposing()
            rawInput.isNotEmpty() && isT9Active -> runT9TranslationPipeline()
            rawInput.isNotEmpty() -> runTranslationPipeline()
            refreshNextWord && englishMode && lastEnglishWord.isNotEmpty() ->
                scheduleEnglishNextWordPredictions(lastEnglishWord)
            refreshNextWord && !japaneseMode && lastCommittedChineseWord.isNotEmpty() -> {
                scheduleChineseNextWordPredictions(lastCommittedChineseWord, resolveEffectiveContext())
            }
        }
    }

    override fun onForgetWordCancel() {
        forgetConfirmWord = null
        forgetConfirmCandidate = null
    }

    override fun onToggleMoreCandidates() {
        if (candidates.isEmpty() && asyncCandidates.isEmpty() && !moreCandidatesExpanded) return
        moreCandidatesExpanded = !moreCandidatesExpanded
        if (moreCandidatesExpanded) {
            overlayPanel = NeximeOverlayPanel.NONE
        } else {
            singleCharFilter = false
            singleCharToneFilter = 0
            candidateLengthFilter = 0
        }
    }

    override fun onToggleSingleCharFilter() {
        singleCharFilter = !singleCharFilter
        if (!singleCharFilter) {
            singleCharToneFilter = 0
            if (candidateLengthFilter == 1) {
                candidateLengthFilter = 0
            }
        }
        if (!englishMode && rawInput.isNotEmpty() && !showingNextWordPredictions) {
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

    override fun onOpenSettings() {
        onOpenSettingsSection("")
    }

    override fun onOpenSettingsSection(section: String) {
        if (overlayPanel == NeximeOverlayPanel.VOICE && isVoiceControllerInitialized) {
            pendingVoiceResumeUntilMs = 0L
            voiceController.cancelAndReset(resetLanguageOverride = true)
            // Intentionally preserve `retryableAudio` across Settings round-trip so fixing API key can 1-tap retry!
        }
        overlayPanel = NeximeOverlayPanel.NONE
        forgetConfirmWord = null
        forgetConfirmCandidate = null
        dismissNextWordPredictions()
        lastCommittedChineseWord = ""
        lastEnglishWord = ""
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
        val intent = SettingsActivity.createDeepLinkIntent(
            context = selfService,
            section = section.takeIf { it.isNotBlank() }
        )
        runCatching { startActivity(intent) }
    }

    override fun onToggleNumberRow() {
        val next = !showNumberRow
        showNumberRow = next
        if (isPrefsInitialized) {
            prefs.edit().putBoolean(PREF_SHOW_NUMBER_ROW, next).apply()
        }
    }

    override fun onToggleShuangpinHints() {
        val next = !showShuangpinHints
        showShuangpinHints = next
        if (isPrefsInitialized) {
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
        if (isPrefsInitialized) {
            prefs.edit().putString(PREF_THEME_MODE, next).apply()
        }
        applyWindowNavigationBarStyle()
    }

    override fun onToggleFloatingMode() {
        val next = !floatingMode
        floatingMode = next
        if (!next) {
            activeFloatingBoundsRect = null
        }
        if (isPrefsInitialized) {
            prefs.edit().putBoolean(PREF_FLOATING_MODE, next).apply()
        }
        applyWindowNavigationBarStyle()
        runCatching { window?.window?.decorView?.requestLayout() }
        runCatching { activeComposeView?.requestLayout() }
    }

    override fun onFloatingDrag(dxDp: Int, dyDp: Int) {
        val nextX = (floatingOffsetXDp + dxDp).coerceIn(-160, 160)
        val nextY = (floatingOffsetYDp + dyDp).coerceIn(-240, 0)
        if (nextX != floatingOffsetXDp || nextY != floatingOffsetYDp) {
            floatingOffsetXDp = nextX
            floatingOffsetYDp = nextY
            if (isPrefsInitialized) {
                prefs.edit()
                    .putInt(PREF_FLOATING_OFFSET_X_DP, nextX)
                    .putInt(PREF_FLOATING_OFFSET_Y_DP, nextY)
                    .apply()
            }
        }
    }

    override fun onFloatingBoundsChanged(bounds: AndroidRect?) {
        if (activeFloatingBoundsRect != bounds) {
            activeFloatingBoundsRect = bounds
            runCatching { window?.window?.decorView?.requestLayout() }
            runCatching { activeComposeView?.requestLayout() }
        }
    }

    override fun onEmojiSearchCommit(query: String) {
        if (query.isEmpty()) return
        forgetConfirmWord = null
        clearUndoChip()
        if (rawInput.isNotEmpty()) {
            flushComposeAndCommitPunctuation(query)
        } else {
            clearEnglishAutocorrectUndo()
            pendingSpaceUndo = null
            dismissNextWordPredictions()
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            lastCommitWasAutoSpace = false
            if (isInlineTranslateCapturing()) {
                appendToInlineTranslateSource(query)
            } else {
                safeCommitText(query)
                appendCommittedContext(query)
            }
        }
        recordRecentEmoji(query)
    }

    override fun onTriggerAuxOrSlash() {
        handleTriggerAuxOrSlash()
    }

    override fun onHideKeyboard() {
        forgetConfirmWord = null
        dismissNextWordPredictions()
        pendingVoiceResumeUntilMs = 0L
        if (isVoiceControllerInitialized) {
            voiceController.cancelAndReset(resetLanguageOverride = true)
        }
        clipboardMultiSelectMode = false
        selectedClipIds = emptySet()
        clearHandwritingState()
        overlayPanel = NeximeOverlayPanel.NONE
        moreCandidatesExpanded = false
        singleCharFilter = false
        singleCharToneFilter = 0
        candidateLengthFilter = 0
        requestHideSelf(0)
    }

    override fun onSetOverlayPanel(panel: NeximeOverlayPanel) {
        if (BuildConfig.OFFLINE && panel == NeximeOverlayPanel.VOICE) return
        forgetConfirmWord = null
        if (panel == NeximeOverlayPanel.NONE) {
            if (overlayPanel == NeximeOverlayPanel.LATEX) {
                latexReturnChipVisible = true
            }
            val wasVoice = overlayPanel == NeximeOverlayPanel.VOICE
            if (wasVoice && isVoiceControllerInitialized) {
                voiceController.clearRetryableAudio()
                voiceController.cancelAndReset(resetLanguageOverride = true)
            }
            if (overlayPanel == NeximeOverlayPanel.HANDWRITING) {
                clearHandwritingState()
            }
            selectionLockActive = false
            clipboardMultiSelectMode = false
            selectedClipIds = emptySet()
            overlayPanel = NeximeOverlayPanel.NONE
            if (wasVoice) {
                triggerPostVoiceLlmContinuationIfEligible()
            }
            return
        }
        val next = if (overlayPanel == panel) NeximeOverlayPanel.NONE else panel
        val closingVoice = overlayPanel == NeximeOverlayPanel.VOICE && next != NeximeOverlayPanel.VOICE
        if (overlayPanel == NeximeOverlayPanel.LATEX && next == NeximeOverlayPanel.NONE) {
            latexReturnChipVisible = true
        }
        if (next == NeximeOverlayPanel.LATEX) {
            latexReturnChipVisible = true
        }
        if (closingVoice && isVoiceControllerInitialized) {
            voiceController.clearRetryableAudio()
            voiceController.cancelAndReset(resetLanguageOverride = true)
        }
        if ((overlayPanel == NeximeOverlayPanel.HANDWRITING && next != NeximeOverlayPanel.HANDWRITING) ||
            (inputLanguage.isHandwriting && overlayPanel == NeximeOverlayPanel.NONE && next != NeximeOverlayPanel.NONE)
        ) {
            clearHandwritingState()
        }
        if (overlayPanel == NeximeOverlayPanel.TEXT_EDIT && next != NeximeOverlayPanel.TEXT_EDIT) {
            selectionLockActive = false
        }
        if (overlayPanel == NeximeOverlayPanel.CLIPBOARD && next != NeximeOverlayPanel.CLIPBOARD) {
            clipboardMultiSelectMode = false
            selectedClipIds = emptySet()
        }
        if (next != NeximeOverlayPanel.NONE && next != NeximeOverlayPanel.LANGUAGES &&
            next != NeximeOverlayPanel.KEYBOARD_LAYOUT
        ) {
            if (rawInput.isNotEmpty() && next != NeximeOverlayPanel.RESIZE) {
                clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
            }
            if (rawInput.isEmpty()) {
                dismissNextWordPredictions()
            }
            moreCandidatesExpanded = false
            singleCharFilter = false
            singleCharToneFilter = 0
            candidateLengthFilter = 0
            if (next == NeximeOverlayPanel.CLIPBOARD && isClipboardStoreInitialized) {
                if (isPrivacyHardened) {
                    clipboardStore.setRecordingPaused(true)
                    clipboardSuggestion = null
                    smartClipEntities = emptyList()
                } else {
                    scheduleClipboardSync(delayMs = 0L)
                }
            } else if (next == NeximeOverlayPanel.QUICK_PHRASES && isQuickPhraseStoreInitialized) {
                quickPhrases = quickPhraseStore.getAll()
            }
        }
        overlayPanel = next
        if (closingVoice && next == NeximeOverlayPanel.NONE) {
            triggerPostVoiceLlmContinuationIfEligible()
        }
    }

    override fun onUpdateBottomPaddingDp(dp: Int) = handleCallbackOnUpdateBottomPaddingDp(dp)
    override fun onToggleRespectNavBarInset() = handleCallbackOnToggleRespectNavBarInset()
    override fun onUpdateKeyboardHeightPercent(percent: Int) = handleCallbackOnUpdateKeyboardHeightPercent(percent)
    override fun onUpdateKeyboardWidthPercent(percent: Int) = handleCallbackOnUpdateKeyboardWidthPercent(percent)
    override fun onUpdateKeyboardOffsetXDp(offsetDp: Int) = handleCallbackOnUpdateKeyboardOffsetXDp(offsetDp)
    override fun onResetKeyboardDimensions() = handleCallbackOnResetKeyboardDimensions()
    override fun onSetOneHandedMode(mode: String) = handleCallbackOnSetOneHandedMode(mode)
    override fun onUpdateToolbarOrder(order: List<String>) = handleCallbackOnUpdateToolbarOrder(order)
    override fun onToggleSelectionLock() = handleCallbackOnToggleSelectionLock()
    override fun onCursorDpad(keyCode: Int) = handleCallbackOnCursorDpad(keyCode)
    override fun onTextEditUndo() = handleCallbackOnTextEditUndo()
    override fun onTextEditRedo() = handleCallbackOnTextEditRedo()
    override fun onTextContextAction(action: String) = handleCallbackOnTextContextAction(action)
    override fun onSelectSchemaId(schemaId: String) {
        if (overlayPanel == NeximeOverlayPanel.KEYBOARD_LAYOUT) {
            if (inputLanguage == NeximeInputLanguage.CHINESE && this@createKeyboardCallbacks.schemaId == schemaId) {
                onSetOverlayPanel(NeximeOverlayPanel.NONE)
                return
            }
            if (rawInput.isNotEmpty()) commitRawBuffer()
        }
        handleCallbackOnSelectSchemaId(schemaId)
    }
    override fun onCommitClipboardClip(clip: ClipboardClipItem) = handleCallbackOnCommitClipboardClip(clip)
    override fun onAddPinnedClip(text: String) = handleCallbackOnAddPinnedClip(text)
    override fun onDismissClipboardSuggestion(clipId: String) = handleCallbackOnDismissClipboardSuggestion(clipId)
    override fun onTogglePinClipboardClip(clipId: String) = handleCallbackOnTogglePinClipboardClip(clipId)
    override fun onDeleteClipboardClip(clipId: String) = handleCallbackOnDeleteClipboardClip(clipId)
    override fun onToggleClipboardMultiSelect() = handleCallbackOnToggleClipboardMultiSelect()
    override fun onToggleClipboardSelection(clipId: String) = handleCallbackOnToggleClipboardSelection(clipId)
    override fun onBatchDeleteClipboard() = handleCallbackOnBatchDeleteClipboard()
    override fun onBatchPinClipboard(pin: Boolean) = handleCallbackOnBatchPinClipboard(pin)
    override fun onClearUnpinnedClips() = handleCallbackOnClearUnpinnedClips()
    override fun onRequestMediaPermission() = handleCallbackOnRequestMediaPermission()
    override fun onSpaceVoiceHoldStart(): Boolean = handleCallbackOnSpaceVoiceHoldStart()
    override fun onSpaceVoiceHoldStop(cancelled: Boolean) = handleCallbackOnSpaceVoiceHoldStop(cancelled)
    override fun onVoiceMicTap() = handleCallbackOnVoiceMicTap()
    override fun onVoiceToggleListening() = handleCallbackOnVoiceToggleListening()
    override fun onVoiceToggleLanguage() = handleCallbackOnVoiceToggleLanguage()
    override fun onVoiceSelectAlternative(text: String) = handleCallbackOnVoiceSelectAlternative(text)
    override fun onVoiceUndoLastUtterance() = handleCallbackOnVoiceUndoLastUtterance()
    override fun onVoiceToggleContinuous() = handleCallbackOnVoiceToggleContinuous()
    override fun onVoiceClose() = handleCallbackOnVoiceClose()
    override fun onVoiceOpenSystemSettings() = handleCallbackOnVoiceOpenSystemSettings()
    override fun onVoiceOpenAppPermissionSettings() = handleCallbackOnVoiceOpenAppPermissionSettings()
    override fun onVoiceSwitchSystemVoiceIme() = handleCallbackOnVoiceSwitchSystemVoiceIme()
    override fun onVoiceLaunchSystemRecognizer() = handleCallbackOnVoiceLaunchSystemRecognizer()
    override fun onSelectColorPreset(presetId: String) = handleCallbackOnSelectColorPreset(presetId)
    override fun onToggleShowKeyBorders() = handleCallbackOnToggleShowKeyBorders()
    override fun onSetThemeMode(mode: String) = handleCallbackOnSetThemeMode(mode)
    override fun onSetKeyboardThemeModeAndPreset(mode: String, preset: String) = handleCallbackOnSetKeyboardThemeModeAndPreset(mode, preset)
    override fun onCandidateSubCharCommit(ch: String) = handleCallbackOnCandidateSubCharCommit(ch)
    override fun onInsertSyllableSplitAt(rawIndex: Int) = handleCallbackOnInsertSyllableSplitAt(rawIndex)
    override fun onTruncateToSyllable(rawEndIndex: Int) = handleCallbackOnTruncateToSyllable(rawEndIndex)
    override fun onSetSingleCharToneFilter(tone: Int) = handleCallbackOnSetSingleCharToneFilter(tone)
    override fun onSetCandidateLengthFilter(lenFilter: Int) = handleCallbackOnSetCandidateLengthFilter(lenFilter)
    override fun onSelectFancyTextStyle(style: FancyTextStyle) = handleCallbackOnSelectFancyTextStyle(style)
    override fun onCommitQuickPhrase(item: QuickPhraseItem) = handleCallbackOnCommitQuickPhrase(item)
    override fun onAddQuickPhrase(category: QuickPhraseCategory, title: String, content: String) = handleCallbackOnAddQuickPhrase(category, title, content)
    override fun onDeleteQuickPhrase(id: String) = handleCallbackOnDeleteQuickPhrase(id)
    override fun onTogglePinQuickPhrase(id: String) = handleCallbackOnTogglePinQuickPhrase(id)
    override fun onToggleInlineTranslate() = handleCallbackOnToggleInlineTranslate()
    override fun onCycleTranslateDirection() = handleCallbackOnCycleTranslateDirection()
    override fun onCommitInlineTranslation() = handleCallbackOnCommitInlineTranslation()
    override fun onClearInlineTranslation() = handleCallbackOnClearInlineTranslation()
    override fun onRetryInlineTranslation() = handleCallbackOnRetryInlineTranslation()
    override fun onHandwritingStrokeStarted() {
        handwritingQueryJob?.cancel()
        handwritingGenCounter.incrementAndGet()
    }

    override fun onHandwritingStrokesUpdated(strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>) = handleCallbackOnHandwritingStrokesUpdated(strokes)
    override fun onToggleHandwritingFullScreen() {
        if (!showsHandwritingCanvas(inputMode, overlayPanel, inputLanguage)) return
        clearHandwritingState()
        handwritingFullScreen = !handwritingFullScreen
        if (isPrefsInitialized) prefs.edit().putBoolean(PREF_HANDWRITING_FULL_SCREEN, handwritingFullScreen).apply()
    }

    override fun onFullScreenHandwritingControlsPosition(top: Int?) {
        if (fullScreenHandwritingControlsTop == top) return
        fullScreenHandwritingControlsTop = top
        window?.window?.decorView?.requestLayout()
    }

    override fun onExitHandwriting() {
        if (overlayPanel == NeximeOverlayPanel.HANDWRITING) {
            onSetOverlayPanel(NeximeOverlayPanel.NONE)
        } else if (inputLanguage.isHandwriting) {
            onToggleLanguage()
        }
    }
    override fun onStrokeKeyTap(strokeChar: Char) = handleCallbackOnStrokeKeyTap(strokeChar)
    override fun onStrokeBackspace() = handleCallbackOnStrokeBackspace()
    override fun onStrokeClear() = handleCallbackOnStrokeClear()
    override fun onCommitHandwritingCandidate(candidate: RichCandidate) = handleCallbackOnCommitHandwritingCandidate(candidate)
    override fun onCommitKaomoji(kaomoji: String) = handleCallbackOnCommitKaomoji(kaomoji)
    override fun onCommitBigBangText(text: String) = handleCallbackOnCommitBigBangText(text)
    override fun onToggleEnglishInputMode() = handleCallbackOnToggleEnglishInputMode()
    override fun onToggleChineseScript() {
        prefs.edit().putBoolean(NeximeInputMethodService.PREF_TRADITIONAL_CHINESE, !traditionalChinese).apply()
    }

    override fun onToggleTwoRowCandidateMode() = handleCallbackOnToggleTwoRowCandidateMode()
    override fun onAsyncCandidateClick(index: Int, candidate: RichCandidate) =
        handleCallbackOnAsyncCandidateClick(candidate)
    override fun onDismissLatexReturnChip() = handleCallbackOnDismissLatexReturnChip()
    override fun onLatexCategoryChanged(category: LatexCategory) = handleCallbackOnLatexCategoryChanged(category)
    override fun onLatexMathQwertyChanged(showQwerty: Boolean) = handleCallbackOnLatexMathQwertyChanged(showQwerty)
    override fun onCommitLatexLiteral(text: String) = handleCallbackOnCommitLatexLiteral(text)
    override fun onLatexSmartTabJump() = handleCallbackOnLatexSmartTabJump()
    override fun onVoiceRetryLastUpload() = handleCallbackOnVoiceRetryLastUpload()
    override fun onCommitLatexSnippet(beforeCursor: String, afterCursor: String, snippetId: String) = handleCallbackOnCommitLatexSnippet(beforeCursor, afterCursor, snippetId)
}
