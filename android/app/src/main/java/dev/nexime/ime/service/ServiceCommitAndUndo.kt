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
import dev.nexime.ime.NeximeInputMethodService.Companion.SMART_EN_PUNCT_CHARS

internal fun NeximeInputMethodService.commitTextWithAutoPairOrSmartPunct(text: String): Boolean {
    if (text.isEmpty()) return false
    if (rawInput.isNotEmpty()) return false
    if (overlayPanel == NeximeOverlayPanel.LATEX) return false
    if (text.length == 1) {
        val ch = text[0]
        if (!englishMode) {
            val textBefore = runCatching {
                currentInputConnection?.getTextBeforeCursor(4, 0)?.toString().orEmpty()
            }.getOrDefault("")
            val textAfter = runCatching {
                currentInputConnection?.getTextAfterCursor(1, 0)?.toString().orEmpty()
            }.getOrDefault("")
            val zhEdit = resolveChineseSmartPunctuation(
                inputChar = ch,
                textBeforeCursor = textBefore,
                textAfterCursor = textAfter,
                smartDigitPunctEnabled = smartDigitPunctEnabled,
                autoPairEnabled = chineseAutoPairEnabled
            )
            if (zhEdit != null) {
                commitSmartPunctuationEdit(zhEdit)
                return true
            }
        }
        if (englishMode && !englishLetterMode && inputMode == NeximeInputMode.NORMAL && ch in SMART_EN_PUNCT_CHARS) {
            val textBefore = runCatching {
                currentInputConnection?.getTextBeforeCursor(32, 0)?.toString().orEmpty()
            }.getOrDefault("")
            val edit = resolveEnglishSmartPunctuation(ch, textBefore, lastCommitWasAutoSpace)
            commitSmartPunctuationEdit(edit)
            lastCommitWasAutoSpace = edit.autoSpaceAfter
            lastSpaceTapTimeMs = if (edit.autoSpaceAfter) SystemClock.elapsedRealtime() else 0L
            updateAutoShiftState()
            return true
        }
    }
    return false
}

internal fun NeximeInputMethodService.commitSmartPunctuationEdit(edit: SmartPunctuationEdit) {
    val ic = currentInputConnection ?: return
    markOwnEditorMutation()
    val needsCursorMove = edit.cursorBackOffset > 0 || edit.cursorForwardOffset > 0
    val extBefore = if (needsCursorMove) {
        runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
    } else {
        null
    }
    var movedCursorWithSelection = false
    runCatching {
        ic.beginBatchEdit()
        try {
            if (edit.deleteBefore > 0) {
                ic.deleteSurroundingText(edit.deleteBefore, 0)
            }
            if (edit.commitText.isNotEmpty()) {
                ic.commitText(edit.commitText, 1)
            }
            if (needsCursorMove && extBefore != null && extBefore.selectionStart >= 0 && extBefore.selectionEnd >= 0) {
                val startOffset = extBefore.startOffset.coerceAtLeast(0)
                val base = startOffset + min(extBefore.selectionStart, extBefore.selectionEnd)
                val maxLen = startOffset + (extBefore.text?.length ?: 0) - edit.deleteBefore + edit.commitText.length
                val target = (base - edit.deleteBefore + edit.commitText.length - edit.cursorBackOffset + edit.cursorForwardOffset)
                    .coerceIn(0, maxLen.coerceAtLeast(0))
                movedCursorWithSelection = ic.setSelection(target, target)
            }
        } finally {
            runCatching { ic.endBatchEdit() }
        }
    }
    if (!movedCursorWithSelection) {
        if (edit.cursorBackOffset > 0) {
            repeat(edit.cursorBackOffset) {
                runCatching { sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT) }
            }
        }
        if (edit.cursorForwardOffset > 0) {
            repeat(edit.cursorForwardOffset) {
                runCatching { sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT) }
            }
        }
    }
    if (edit.deleteBefore > 0 && rollingCtx.length >= edit.deleteBefore) {
        rollingCtx = rollingCtx.dropLast(edit.deleteBefore)
    }
    if (edit.commitText.isNotEmpty()) {
        appendCommittedContext(edit.commitText)
    }
}

internal fun NeximeInputMethodService.clearEditorInlineComposing(ic: InputConnection?) {
    val prevPreedit = lastInlineComposingText
    val wasInline = hadInlineComposingInEditor
    val spanActive = editorComposingSpanActive
    hadInlineComposingInEditor = false
    editorComposingSpanActive = false
    lastInlineComposingText = ""
    if (ic == null || !wasInline) return
    markOwnEditorMutation()
    runCatching {
        ic.beginBatchEdit()
        try {
            if (!spanActive && prevPreedit.isNotEmpty()) {
                val before = runCatching {
                    ic.getTextBeforeCursor(prevPreedit.length, 0)?.toString()
                }.getOrNull()
                if (before == prevPreedit) {
                    ic.deleteSurroundingText(prevPreedit.length, 0)
                }
            }
            ic.setComposingText("", 1)
            ic.finishComposingText()
        } finally {
            runCatching { ic.endBatchEdit() }
        }
    }
}

internal fun NeximeInputMethodService.commitTextReplacingInlineComposing(ic: InputConnection, outText: String) {
    val prevPreedit = lastInlineComposingText
    val wasInline = hadInlineComposingInEditor
    val spanActive = editorComposingSpanActive
    markOwnEditorMutation()
    runCatching {
        ic.beginBatchEdit()
        try {
            if (wasInline && !spanActive && prevPreedit.isNotEmpty()) {
                val before = runCatching {
                    ic.getTextBeforeCursor(prevPreedit.length, 0)?.toString()
                }.getOrNull()
                if (before == prevPreedit) {
                    ic.deleteSurroundingText(prevPreedit.length, 0)
                }
            }
            ic.commitText(outText, 1)
            if (wasInline) {
                ic.finishComposingText()
            }
        } finally {
            runCatching { ic.endBatchEdit() }
        }
    }
    // Defensive post-commit check for quirky editors (WebView/WeChat/Flutter/custom EditText)
    // that ignore composing-span replacement and append `outText` after `prevPreedit`.
    if (wasInline &&
        prevPreedit.isNotEmpty() &&
        outText.isNotEmpty() &&
        outText != prevPreedit &&
        !outText.startsWith(prevPreedit)
    ) {
        val expectedResidual = prevPreedit + outText
        val after = runCatching {
            ic.getTextBeforeCursor(expectedResidual.length, 0)?.toString()
        }.getOrNull()
        if (after == expectedResidual) {
            markOwnEditorMutation()
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(expectedResidual.length, 0)
                    ic.commitText(outText, 1)
                    ic.finishComposingText()
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
        }
    }
    hadInlineComposingInEditor = false
    editorComposingSpanActive = false
    lastInlineComposingText = ""
}

internal fun NeximeInputMethodService.safeCommitText(text: String, preserveVoiceUndo: Boolean = false) {
    if (!preserveVoiceUndo && lastVoiceCommittedExact.isNotEmpty()) {
        lastVoiceCommittedExact = ""
        if (isVoiceControllerInitialized) {
            voiceController.clearLastCommittedUtterance()
        }
    }
    val ic = currentInputConnection ?: return
    if (hadInlineComposingInEditor) {
        commitTextReplacingInlineComposing(ic, text)
    } else {
        markOwnEditorMutation()
        runCatching { ic.commitText(text, 1) }
    }
}

internal fun NeximeInputMethodService.selectCandidateAt(index: Int) {
    if (armCommitBarrierAndEnqueue(PendingInputEvent.SelectCandidate(index))) {
        return
    }
    val currentCands = if (rawInput.isEmpty() || publishedComposeGen == composeGenCounter.get()) {
        candidates
    } else {
        emptyList()
    }
    val activeExpanded = if (publishedExpanded.spans.isNotEmpty()) publishedExpanded else currentExpanded
    val cand = currentCands.getOrNull(index)
        ?: currentCands.firstOrNull()
        ?: if (rawInput.isNotEmpty()) {
            injectUserShortcuts(
                raw = rawInput,
                existing = emptyList(),
                totalSpans = activeExpanded.spans.size.coerceAtLeast(1),
                t9Mode = isT9Active,
                exactOnly = true
            ).firstOrNull()
        } else {
            null
        }
    if (cand == null) {
        commitRawBuffer()
    } else {
        commitCandidate(cand)
    }
}

internal fun NeximeInputMethodService.handleCandidateTap(candidate: RichCandidate, isAsync: Boolean) {
    val event = PendingInputEvent.TapCandidate(candidate, composeGenCounter.get(), isAsync)
    if (!enqueueBehindCommitBarrier(event)) commitTappedCandidate(event)
}

internal fun NeximeInputMethodService.commitTappedCandidate(event: PendingInputEvent.TapCandidate) {
    val generation = composeGenCounter.get()
    if (event.generation != generation || (rawInput.isNotEmpty() && publishedComposeGen != generation)) return
    val visible = if (event.isAsync) asyncCandidates else candidates
    if (visible.none { it === event.candidate }) return
    commitCandidate(event.candidate)
}

internal fun NeximeInputMethodService.recordPhoneticCommitIfEligible(cand: RichCandidate, commitText: String) {
    if (!isUserDictInitialized || englishMode || showingNextWordPredictions) return
    if (isPrivacyHardened) return
    if (partialIneligibleForUserDict) return
    val schema = ShuangpinDecoder.getSchema(if (activeGlideUsesQuanpin) "quanpin" else schemaId)
    if (schema.type == SchemaType.WUBI || japaneseMode) return
    if (
        rawInput.isEmpty() ||
        rawInput.startsWith("/") ||
        rawInput.startsWith("=") ||
        ((rawInput.startsWith("U") || rawInput.startsWith("R")) && rawInput.length >= 2) ||
        cand.source.startsWith("plugin") ||
        cand.source == "raw_fallback" ||
        cand.source == "rime_tool" ||
        cand.source == "lexicon_completion" ||
        isSmartVModeSource(cand.source) ||
        isSmartUModeSource(cand.source) ||
        cand.source == "handwriting" ||
        cand.source == "user_shortcut" ||
        cand.source == "user_shortcut_prefix" ||
        cand.source == "mixed_en" ||
        cand.id.startsWith("mix_ctx_") ||
        cand.source.contains("autocorrect") ||
        cand.source.contains("typo") ||
        cand.source.contains("fuzzy")
    ) {
        return
    }

    // Allow committed mixed CJK+ASCII terms (`B站`, `WiFi密码`, `5G网络`, `V我50`) to be learned cleanly
    if (isSmartMixedSource(cand.source)) {
        if (cand.id.startsWith("mix_ctx_")) return
        if (partialPrefixText.isEmpty() && containsCjkIdeograph(commitText)) {
            val mixedPy = rawInput.replace("'", "").lowercase(Locale.ROOT)
            if (mixedPy.isNotEmpty()) {
                userDict.recordCommit(mixedPy, commitText)
            }
        }
        return
    }

    val activeExpanded = if (publishedExpanded.spans.isNotEmpty()) publishedExpanded else currentExpanded
    val currentSpans = activeExpanded.spans
    if (schema.type == SchemaType.SHUANGPIN) {
        // Reject incomplete 1-key Shuangpin trailing initials or shorthand segments
        if (currentSpans.isEmpty() || currentSpans.any { (it.rawEnd - it.rawStart) < 2 }) {
            return
        }
    }

    val candSyls = if (isT9Active) {
        cand.matchedSyllables?.takeIf { it.isNotEmpty() } ?: activeExpanded.syllables
    } else {
        activeExpanded.syllables
    }
    val allSyls = partialSyllables + candSyls
    if (allSyls.isEmpty()) return

    val completeSyllables = (ShuangpinDecoder.validSyllables - setOf("m", "n")) + setOf("lue", "nue")
    val allComplete = if (allSyls.size == 1 && (allSyls[0] == "m" || allSyls[0] == "n")) {
        schema.type == SchemaType.QUANPIN ||
            schema.type == SchemaType.T9 ||
            currentSpans.firstOrNull()?.let { it.rawEnd - it.rawStart >= 2 } == true
    } else {
        allSyls.all { it in completeSyllables }
    }
    if (!allComplete) return

    val fullLearnedWord = partialPrefixText + commitText
    if (fullLearnedWord.isEmpty() || !containsCjkIdeograph(fullLearnedWord)) return
    val hasAsciiAlnum = fullLearnedWord.any { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
    if (!hasAsciiAlnum && fullLearnedWord.codePointCount(0, fullLearnedWord.length) != allSyls.size) return

    val fullLearnedPy = allSyls.joinToString("")
    if (fullLearnedPy.isNotEmpty()) {
        userDict.recordCommit(fullLearnedPy, fullLearnedWord)
    }
}

/**
 * Resolves progressive partial selection slice (`remainingRaw` and consumed complete syllables)
 * with strict bounds checks and Shuangpin Jianpin character-count disambiguation.
 */
internal fun NeximeInputMethodService.resolvePartialSelectionSlice(
    cand: RichCandidate,
    commitText: String
): Triple<String, List<String>, Boolean>? {
    val schema = ShuangpinDecoder.getSchema(if (activeGlideUsesQuanpin) "quanpin" else schemaId)
    if (schema.type == SchemaType.WUBI || rawInput.isEmpty()) return null
    if (
        cand.source == "user_shortcut" ||
        cand.source == "user_shortcut_prefix" ||
        cand.source == "mixed_en" ||
        isSmartMixedSource(cand.source) ||
        isSmartVModeSource(cand.source) ||
        isSmartUModeSource(cand.source) ||
        cand.source == "glide_pinyin" ||
        cand.source == "qwen_daemon" ||
        cand.source == "cloud_pinyin" ||
        cand.source == "cloud_assoc" ||
        cand.source == "llm_next"
    ) {
        return null
    }

    // Exact T9 partial selection slicing using candidate's `consumedRawLength` + `matchedSyllables`,
    // skipping only immediately following `'` while preserving subsequent `'` delimiters in remainder.
    if (isT9Active && cand.matchedSyllables != null && cand.consumedRawLength != null) {
        val totalDigits = rawInput.count { it in '2'..'9' }
        val consumedDigits = cand.consumedRawLength
        if (consumedDigits in 1 until totalDigits) {
            var seenDigits = 0
            var sliceIdx = -1
            for (idx in rawInput.indices) {
                if (rawInput[idx] in '2'..'9') {
                    seenDigits++
                    if (seenDigits == consumedDigits) {
                        sliceIdx = idx + 1
                        break
                    }
                }
            }
            if (sliceIdx in 1 until rawInput.length) {
                while (sliceIdx < rawInput.length && rawInput[sliceIdx] == '\'') {
                    sliceIdx++
                }
                if (sliceIdx < rawInput.length) {
                    val remainingRaw = rawInput.substring(sliceIdx)
                    if (remainingRaw.isNotEmpty()) {
                        val takenSyls = cand.matchedSyllables
                        val ineligible = cand.source.contains("fuzzy") ||
                            cand.source.contains("autocorrect") ||
                            cand.source.contains("typo") ||
                            takenSyls.size != commitText.codePointCount(0, commitText.length)
                        return Triple(remainingRaw, takenSyls, ineligible)
                    }
                }
            }
        }
        return null
    }

    val activeExpanded = if (publishedExpanded.spans.isNotEmpty()) publishedExpanded else currentExpanded
    val spans = activeExpanded.spans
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

    // In T9 mode, spans index into clean digits (`2..9`), so map digit offset cleanly over `'` while preserving subsequent `'`
    val remainingRaw = if (isT9Active) {
        val totalDigits = rawInput.count { it in '2'..'9' }
        if (nextSpanStart !in 1 until totalDigits) return null
        var seenDigits = 0
        var sliceIdx = -1
        for (idx in rawInput.indices) {
            if (rawInput[idx] in '2'..'9') {
                seenDigits++
                if (seenDigits == nextSpanStart) {
                    sliceIdx = idx + 1
                    break
                }
            }
        }
        if (sliceIdx !in 1 until rawInput.length) return null
        while (sliceIdx < rawInput.length && rawInput[sliceIdx] == '\'') {
            sliceIdx++
        }
        if (sliceIdx >= rawInput.length) return null
        rawInput.substring(sliceIdx)
    } else {
        if (nextSpanStart !in 1 until rawInput.length) return null
        if (rawInput[nextSpanStart].isLowSurrogate()) return null
        rawInput.substring(nextSpanStart).trimStart('\'')
    }
    if (remainingRaw.isEmpty()) return null

    val safeSylTake = consumed.coerceIn(0, activeExpanded.syllables.size)
    val takenSyls = if (safeSylTake > 0) activeExpanded.syllables.take(safeSylTake) else emptyList()
    val ineligible = cand.source.contains("fuzzy") ||
        cand.source.contains("autocorrect") ||
        cand.source.contains("typo") ||
        takenSyls.size != commitText.codePointCount(0, commitText.length)
    return Triple(remainingRaw, takenSyls, ineligible)
}

/**
 * Commits the exact tapped `RichCandidate` directly (supporting English autocomplete &
 * next-word suggestions, glide alternatives, chained Chinese next-word / classical poetry
 * predictions, T9 partial commits, Wubi commits, and filtered `singleCharFilter` selections
 * in `more_candidates`), preserving Rime/Desktop-identical progressive partial selection when
 * `cand.consumedSyllables < spans.size`.
 */
internal fun NeximeInputMethodService.commitCandidate(cand: RichCandidate) {
    if (cand.source == "handwriting" || hasHandwritingStrokes) {
        commitHandwritingCandidate(cand)
        return
    }
    val action = cand.action
    when (action?.type) {
        CandidateActionType.REPLACE_INPUT -> {
            replaceRawInput(action.newInput.orEmpty())
            return
        }
        CandidateActionType.COPY_IMAGE -> {
            var committedRichImage = false
            if (isPluginBridgeInitialized) {
                val imgPayload = action.imagePath
                if (!imgPayload.isNullOrEmpty()) {
                    val prepared = pluginBridge.prepareStickerImageFile(imgPayload)
                    if (prepared != null) {
                        committedRichImage = commitImageFileToEditor(
                            rawFile = prepared.first,
                            rawMime = prepared.second,
                            label = cand.text.ifEmpty { getString(R.string.service_emoji_sticker) }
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
            if (isPluginBridgeInitialized) {
                pluginBridge.handlePluginAction(action)
            }
            return
        }
        CandidateActionType.NOOP -> return
        else -> Unit
    }

    val commitText = action?.commitText ?: cand.text

    // Replacing the just-committed Glide word with an alternative candidate tapped in the strip
    if (cand.source == "glide_alt" && lastGlideCommittedText.isNotEmpty()) {
        val prevCommitted = lastGlideCommittedText
        val ic = currentInputConnection
        val leadingSpace = if (prevCommitted.startsWith(" ")) " " else ""
        val replacement = "$leadingSpace$commitText "
        val before = runCatching {
            ic?.getTextBeforeCursor(prevCommitted.length + 2, 0)?.toString()
        }.getOrNull()
        if (ic != null && before != null && before.endsWith(prevCommitted)) {
            markOwnEditorMutation()
            runCatching {
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(prevCommitted.length, 0)
                    ic.commitText(replacement, 1)
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
            if (rollingCtx.endsWith(prevCommitted)) {
                rollingCtx = rollingCtx.dropLast(prevCommitted.length)
            }
            appendCommittedContext(replacement)
            lastGlideCommittedText = replacement
            undoChipPreview = commitText.take(12)
            recordEnglishLearningIfAllowed(commitText, protectFromAutocorrect = false)
            lastEnglishWord = commitText
            lastCommitWasAutoSpace = true
            lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
            scheduleEnglishNextWordPredictions(lastEnglishWord, limit = 16)
            updateAutoShiftState()
            return
        }
    }

    clearUndoChip()
    pendingSpaceUndo = null

    // English Autocomplete & Next-Word Association commit (`cand.text + " "` -> next-word suggestions)
    if (isEnglishAutocompleteActive) {
        recordAcceptedCloudCandidateIfEligible(cand)
        val isStandalonePunct = cand.source == "smart_punct" || commitText in LlmNextWordEngine.ALLOWED_STANDALONE_PUNCT
        if (isStandalonePunct && rawInput.isEmpty()) {
            clearEnglishAutocorrectUndo()
            dismissNextWordPredictions()
            lastEnglishWord = ""
            if (isInlineTranslateCapturing() && inlineTranslateSourceText.isNotEmpty()) {
                lastCommitWasAutoSpace = false
                appendToInlineTranslateSource(commitText)
            } else if (commitText.length == 1 && commitTextWithAutoPairOrSmartPunct(commitText)) {
                // Handled smart space deletion before `?` / `!` / `,` / `.` and trailing auto-space
            } else {
                val ic = currentInputConnection
                val before = runCatching { ic?.getTextBeforeCursor(2, 0)?.toString().orEmpty() }.getOrDefault("")
                val deleteAutoSpace = lastCommitWasAutoSpace && before.endsWith(" ")
                val outPunct = "$commitText "
                if (ic != null && deleteAutoSpace) {
                    markOwnEditorMutation()
                    runCatching {
                        ic.beginBatchEdit()
                        try {
                            ic.deleteSurroundingText(1, 0)
                            ic.commitText(outPunct, 1)
                        } finally {
                            runCatching { ic.endBatchEdit() }
                        }
                    }
                    if (rollingCtx.endsWith(" ")) rollingCtx = rollingCtx.dropLast(1)
                } else {
                    safeCommitText(outPunct)
                }
                appendCommittedContext(outPunct)
                lastCommitWasAutoSpace = true
                lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
            }
            updateAutoShiftState()
            triggerClausePunctLlmContinuationIfEligible(commitText.trim())
            return
        }
        val wasRawAfterUndo = suppressAutocorrectForRaw != null &&
            commitText.equals(suppressAutocorrectForRaw, ignoreCase = true)
        val isShortcut = cand.source == "user_shortcut" || cand.source == "user_shortcut_prefix"
        val endsWithSentencePunct = commitText.lastOrNull()?.let { it in ".?!,:;" } == true
        if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
            val srcChunk = if (isShortcut) commitText else "$commitText "
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
            appendToInlineTranslateSource(srcChunk)
            updateAutoShiftState()
            return
        }
        val styledWord = if (isShortcut) commitText else applyFancyTextIfEligible(commitText)
        val outText = if (isShortcut) styledWord else "$styledWord "
        safeCommitText(outText)
        hadEnglishComposingInEditor = false
        hadInlineComposingInEditor = false
        clearEnglishAutocorrectUndo()
        appendCommittedContext(outText)
        if (!isShortcut && !endsWithSentencePunct) {
            recordEnglishLearningIfAllowed(commitText, protectFromAutocorrect = wasRawAfterUndo)
            lastEnglishWord = commitText
            lastCommitWasAutoSpace = true
            lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
        } else {
            lastEnglishWord = ""
            lastCommitWasAutoSpace = !isShortcut
            if (!isShortcut) {
                lastSpaceTapTimeMs = SystemClock.elapsedRealtime()
            }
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
        if (!isShortcut && !endsWithSentencePunct) {
            scheduleEnglishNextWordPredictions(lastEnglishWord, limit = 16)
        } else {
            dismissNextWordPredictions()
            if (commitText.endsWith(",") || commitText.endsWith(":") || commitText.endsWith(";")) {
                triggerClausePunctLlmContinuationIfEligible(commitText.takeLast(1))
            }
        }
        updateAutoShiftState()
        return
    }

    // Progressive partial selection (`consumedSyllables < spans.size`) for phonetic & T9 schemas
    val partialSlice = resolvePartialSelectionSlice(cand, commitText)
    if (partialSlice != null) {
        val (remainingRaw, takenSyls, ineligible) = partialSlice
        val isFirstChunk = partialPrefixText.isEmpty()
        val consumedPrefix = rawInput.substring(0, (rawInput.length - remainingRaw.length).coerceAtLeast(0))
        val prevT9Locks = t9LockedOptions
        val prevIneligible = partialIneligibleForUserDict
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(commitText)
        } else {
            // Commit un-wrapped chunk during progressive selection; FancyText wraps the full composed sentence at the end!
            safeCommitText(commitText)
            hadInlineComposingInEditor = false
        }
        if (
            !ineligible &&
            !isPrivacyHardened &&
            takenSyls.isNotEmpty() &&
            containsCjkIdeograph(commitText)
        ) {
            if (isUserDictInitialized) {
                userDict.recordCommit(takenSyls.joinToString(""), commitText)
            }
            if (isFirstChunk && lastCommittedChineseWord.isNotEmpty() && isAutocorrectAndNextWordInitialized) {
                autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, commitText)
            }
        }
        partialSelectionStack.addLast(
            PartialSelectionFrame(
                consumedRawPrefix = consumedPrefix,
                committedEditorChunk = commitText,
                takenSyllablesCount = takenSyls.size,
                prevIneligibleForUserDict = prevIneligible,
                prevT9LockedOptions = prevT9Locks
            )
        )
        partialPrefixText += commitText
        partialSyllables.addAll(takenSyls)
        if (ineligible) {
            partialIneligibleForUserDict = true
        }
        if (!inlineTranslateActive) {
            appendCommittedContext(commitText)
        }
        focusedSyllableRawEnd = 0
        singleCharFilter = false
        singleCharToneFilter = 0
        candidateLengthFilter = 0
        rawInput = remainingRaw
        if (isT9Active) {
            val consumedCount = cand.matchedSyllables?.size ?: cand.consumedSyllables ?: 0
            setT9LockedOptions(
                if (consumedCount in 1 until prevT9Locks.size) {
                    prevT9Locks.drop(consumedCount)
                } else {
                    emptyList()
                }
            )
            runT9TranslationPipeline()
        } else {
            runTranslationPipeline()
        }
        return
    }

    val isUtilityOutput = isSmartVModeSource(cand.source) || cand.source == "rime_tool" || cand.source.startsWith("plugin")
    recordPhoneticCommitIfEligible(cand, commitText)
    recordAcceptedCloudCandidateIfEligible(cand)
    commitFinalText(commitText, isUtilityTool = isUtilityOutput)
}

internal fun NeximeInputMethodService.recordAcceptedCloudCandidateIfEligible(cand: RichCandidate) {
    val previous = if (englishMode || isEnglishAutocompleteActive) lastEnglishWord else lastCommittedChineseWord
    val key = cloudAcceptanceMemoryKey(
        source = cand.source,
        cleanPinyin = publishedExpanded.cleanPinyin.ifBlank { currentExpanded.cleanPinyin },
        rawInput = rawInput,
        previousWord = previous
    ) ?: return
    if (cand.source == "cloud_pinyin") {
        val syllables = cand.matchedSyllables?.takeIf { it.isNotEmpty() }
            ?: (if (publishedExpanded.syllables.isNotEmpty()) publishedExpanded else currentExpanded).syllables
        cloudSuggestionEngine.recordAcceptedCloudReading(
            key = key,
            text = cand.text,
            syllables = syllables,
            privacyHardened = isPrivacyHardened
        )
    } else {
        cloudSuggestionEngine.recordAcceptedCloudCandidate(
            key = key,
            text = cand.text,
            privacyHardened = isPrivacyHardened
        )
    }
}

internal fun NeximeInputMethodService.commitFinalText(text: String, isUtilityTool: Boolean = false) {
    if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked() && !isUtilityTool) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        appendToInlineTranslateSource(text)
        updateAutoShiftState()
        return
    }
    val priorPartialPrefix = partialPrefixText
    val fullWordForBigram = if (priorPartialPrefix.isNotEmpty()) {
        priorPartialPrefix + text
    } else {
        text
    }
    val ic = currentInputConnection
    val outText: String
    if (priorPartialPrefix.isNotEmpty() && fancyTextStyle != FancyTextStyle.OFF && !isUtilityTool) {
        val fullStyled = applyFancyTextIfEligible(fullWordForBigram, isUtilityTool = false)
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
            outText = fullStyled
        } else {
            outText = applyFancyTextIfEligible(text, isUtilityTool = isUtilityTool)
            if (ic != null) {
                commitTextReplacingInlineComposing(ic, outText)
            }
        }
    } else {
        outText = applyFancyTextIfEligible(text, isUtilityTool = isUtilityTool)
        if (ic != null) {
            commitTextReplacingInlineComposing(ic, outText)
        } else {
            hadInlineComposingInEditor = false
            editorComposingSpanActive = false
            lastInlineComposingText = ""
        }
    }
    hadEnglishComposingInEditor = false
    lastCommitWasAutoSpace = false
    appendCommittedContext(outText)
    showingNextWordPredictions = false
    clearComposeState(finishComposingInEditor = false)

    if (!englishMode && !isPrivacyHardened && !noSuggestionsFlag) {
        val trimmedCommitted = fullWordForBigram.trim()
        val trailingChar = trimmedCommitted.lastOrNull()
        val endsWithClausePause = trailingChar != null &&
            (trailingChar == '，' || trailingChar == ',' || trailingChar == '：' || trailingChar == ':' || trailingChar == '、' || trailingChar == '；' || trailingChar == ';')
        val endsWithSentenceEnd = trailingChar != null &&
            (trailingChar == '？' || trailingChar == '?' || trailingChar == '！' || trailingChar == '!' || trailingChar == '。' || trailingChar == '.' || trailingChar == '～' || trailingChar == '~' || trailingChar == '…')
        if (
            containsCjkIdeograph(fullWordForBigram) &&
            !endsWithClausePause &&
            !endsWithSentenceEnd &&
            isAutocorrectAndNextWordInitialized
        ) {
            if (lastCommittedChineseWord.isNotEmpty()) {
                autocorrectAndNextWord.recordUserBigram(lastCommittedChineseWord, fullWordForBigram)
            }
            lastCommittedChineseWord = fullWordForBigram
            scheduleChineseNextWordPredictions(
                lastWord = lastCommittedChineseWord,
                recentContext = resolveEffectiveContext(),
                limit = 18
            )
        } else {
            lastCommittedChineseWord = ""
            if (endsWithClausePause) {
                triggerClausePunctLlmContinuationIfEligible(trailingChar.toString())
            } else if (!endsWithSentenceEnd && fullWordForBigram.isNotBlank() && canUseLlmNextWord()) {
                val ctx = resolveEffectiveContext()
                if (ctx.trim().length >= 2) {
                    val nwGen = nextWordGenCounter.incrementAndGet()
                    scheduleLlmNextWordSuggestions(
                        nwGen = nwGen,
                        surroundingContext = ctx,
                        isEnglish = false
                    )
                }
            }
        }
    }
    updateAutoShiftState()
}
