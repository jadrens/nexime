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
import dev.nexime.ime.NeximeInputMethodService.Companion.MAX_CTX_CHARS

internal fun NeximeInputMethodService.isInActiveUtilityToolMode(raw: String = rawInput): Boolean {
    if (raw.isEmpty() || englishMode) return false
    if (raw.startsWith("R") || raw.startsWith("U") || raw.startsWith("=") || raw.startsWith("/")) {
        return true
    }
    val effectiveSchema = ShuangpinDecoder.getSchema(if (activeGlideUsesQuanpin) "quanpin" else schemaId)
    return effectiveSchema.type == SchemaType.QUANPIN && (raw.startsWith("v") || raw.startsWith("u"))
}

internal fun NeximeInputMethodService.normalizeUtilityToolChar(raw: String, ch: Char): Char {
    if (raw.startsWith("R")) {
        return if (ch == '。') '.' else ch
    }
    if (raw.startsWith("=") || raw.startsWith("v")) {
        return when (ch) {
            '。' -> '.'
            '×' -> '*'
            '÷' -> '/'
            '（' -> '('
            '）' -> ')'
            else -> ch
        }
    }
    return ch
}

internal fun NeximeInputMethodService.isActiveUtilityToolChar(raw: String, ch: Char): Boolean {
    if (raw.isEmpty() || englishMode) return false
    val effectiveSchema = ShuangpinDecoder.getSchema(if (activeGlideUsesQuanpin) "quanpin" else schemaId)
    return when {
        raw.startsWith("R") -> ch in '0'..'9' || ((ch == '.' || ch == '。') && !raw.contains('.'))
        raw.startsWith("U") -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
        raw.startsWith("=") -> ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' ||
            ch in setOf('+', '-', '*', '/', '×', '÷', '(', ')', '（', '）', '.', '。', '%', '^', ' ')
        raw.startsWith("/") -> ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' ||
            ch in setOf('_', '-', '.', '/', ':', '#', '+', '*', '(', ')')
        effectiveSchema.type == SchemaType.QUANPIN && raw.startsWith("v") ->
            ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' ||
            ch in setOf('.', '。', '-', '/', '+', '*', '×', '÷', '(', ')', '（', '）', '%', '^')
        effectiveSchema.type == SchemaType.QUANPIN && raw.startsWith("u") ->
            ch in 'a'..'z' || ch in 'A'..'Z'
        else -> false
    }
}

internal fun NeximeInputMethodService.isMixedAlphanumericPrefix(raw: String): Boolean {
    if (raw.isEmpty()) return false
    val lower = raw.lowercase(Locale.ROOT)
    return lower == "vwo" ||
        lower == "vwo5" ||
        lower.startsWith("3d") ||
        lower.startsWith("5g") ||
        lower.startsWith("4s") ||
        lower.startsWith("4k") ||
        lower.startsWith("4g") ||
        lower.startsWith("2d") ||
        lower.startsWith("8k")
}

internal fun NeximeInputMethodService.recordEnglishLearningIfAllowed(
    word: String,
    protectFromAutocorrect: Boolean = false,
    startedWithAutoShift: Boolean = currentWordStartedWithAutoShift
) {
    if (isPrivacyHardened || !isUserDictInitialized || word.isBlank()) return
    val lower = word.lowercase(Locale.ROOT)
    val isSimpleTitleOrSingleUpperNotI = (word.length == 1 && word[0] in 'A'..'Z' && word != "I") ||
        (word.length >= 2 && word[0].isUpperCase() && word.drop(1).all { !it.isUpperCase() })
    val wordToRecord = if (
        startedWithAutoShift &&
        !protectFromAutocorrect &&
        isSimpleTitleOrSingleUpperNotI &&
        isWubiAndEnglishInitialized &&
        wubiAndEnglish.isStandardLowercaseEnglishWord(lower)
    ) {
        lower
    } else {
        word
    }
    userDict.recordEnglishCommit(wordToRecord, protectFromAutocorrect = protectFromAutocorrect)
    if (lastEnglishWord.isNotEmpty()) {
        userDict.recordEnglishBigram(lastEnglishWord, wordToRecord)
    }
}

/**
 * Strips unpaired UTF-16 surrogates (e.g. when `getTextBeforeCursor(96, 0)` splits a
 * leading supplementary emoji or CJK Extension B–I character in half).
 */
internal fun NeximeInputMethodService.sanitizeUtf16Surrogates(s: String): String {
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
 * and appending uncommitted `partialPrefixText`. Strictly returns `""` in PASSWORD/Incognito mode.
 */
internal fun NeximeInputMethodService.resolveEffectiveContext(): String {
    if (isPrivacyHardened) {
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

internal fun NeximeInputMethodService.utf8Tail(text: String, maxChars: Int): String {
    if (text.isEmpty() || maxChars <= 0) return ""
    val cpCount = text.codePointCount(0, text.length)
    if (cpCount <= maxChars) return text
    val startOffset = text.offsetByCodePoints(text.length, -maxChars)
    return text.substring(startOffset)
}

internal fun NeximeInputMethodService.appendCommittedContext(text: String) {
    if (text.isEmpty() || isPrivacyHardened) return
    rollingCtx = utf8Tail(sanitizeUtf16Surrogates(rollingCtx + text), MAX_CTX_CHARS)
}

internal fun NeximeInputMethodService.popCommittedContext() {
    if (rollingCtx.isEmpty() || isPrivacyHardened) return
    val cpCount = rollingCtx.codePointCount(0, rollingCtx.length)
    val endOffset = rollingCtx.offsetByCodePoints(0, (cpCount - 1).coerceAtLeast(0))
    rollingCtx = rollingCtx.substring(0, endOffset)
}

internal fun NeximeInputMethodService.isCjkCodePoint(cp: Int): Boolean {
    return cp == 0x3007 ||
        cp in 0x3400..0x4DBF ||
        cp in 0x4E00..0x9FFF ||
        cp in 0xF900..0xFAFF ||
        cp in 0x20000..0x2EE5F ||
        cp in 0x2F800..0x2FA1F ||
        cp in 0x30000..0x323AF ||
        Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
}

internal fun NeximeInputMethodService.containsCjkIdeograph(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (isCjkCodePoint(cp)) return true
        i += Character.charCount(cp)
    }
    return false
}

internal fun NeximeInputMethodService.updateEnglishComposing() {
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }
    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    nextWordGenCounter.incrementAndGet()
    pluginQueryJob?.cancel()
    pluginQueryJob = null
    clearAsyncCandidatesState()

    if (rawInput.isEmpty()) {
        suppressAutocorrectForRaw = null
        if (hadEnglishComposingInEditor) {
            markOwnEditorMutation()
            runCatching {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            hadEnglishComposingInEditor = false
        }
        currentExpanded = ShuangpinDecoder.expandInputBySchema("", schemaId)
        publishedExpanded = ExpandedInput.EMPTY
        candidates = emptyList()
        showingNextWordPredictions = false
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        if (!isReplayingPendingQueue) {
            clearPendingInputBarrier()
        }
        scheduleEnglishNextWordPredictions(lastEnglishWord, limit = 16)
        return
    }

    val gen = composeGenCounter.incrementAndGet()
    if (awaitingCommitGen != 0L) {
        awaitingCommitGen = gen
    }
    val rawSnapshot = rawInput
    if (suppressAutocorrectForRaw != null && suppressAutocorrectForRaw != rawSnapshot) {
        suppressAutocorrectForRaw = null
    }
    val suppressNow = suppressAutocorrectForRaw == rawSnapshot || !allowAutocorrectFlag
    showingNextWordPredictions = false
    if (!inlineTranslateActive) {
        markOwnEditorMutation()
        runCatching { currentInputConnection?.setComposingText(rawSnapshot, 1) }
        hadEnglishComposingInEditor = true
    } else if (hadEnglishComposingInEditor) {
        markOwnEditorMutation()
        runCatching {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        hadEnglishComposingInEditor = false
    }
    val enExpanded = ExpandedInput(
        syllables = listOf(rawSnapshot),
        spans = listOf(SyllableSpan(rawSnapshot, 0, rawSnapshot.length)),
        expandedPinyin = rawSnapshot,
        cleanPinyin = rawSnapshot,
        displayPreedit = rawSnapshot,
        inlinePreedit = rawSnapshot
    )
    currentExpanded = enExpanded
    lastNeuralLatencyMs = null

    val prevWordSnapshot = lastEnglishWord
    val typoTolSnapshot = typoTolerant && allowAutocorrectFlag
    val privacyHardenedSnapshot = isPrivacyHardened
    val isEnglishSnapshot = englishMode
    val userDictRef = if (isUserDictInitialized) userDict else null
    val wubiEnRef = if (isWubiAndEnglishInitialized) wubiAndEnglish else null

    lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        try {
            if (composeGenCounter.get() != gen) return@launch
            val protectedWords = if (privacyHardenedSnapshot || userDictRef == null) {
                emptySet()
            } else {
                userDictRef.getProtectedEnglishWords()
            }
            val learnedEnWords = if (privacyHardenedSnapshot || userDictRef == null) {
                emptyMap()
            } else {
                userDictRef.getLearnedEnglishWords()
            }
            val enBigramLookup: ((String) -> List<Pair<String, Int>>)? =
                if (privacyHardenedSnapshot || userDictRef == null) {
                    null
                } else {
                    { prev -> userDictRef.queryEnglishNextWords(prev) }
                }
            if (composeGenCounter.get() != gen) return@launch
            val rawEnCands = if (wubiEnRef != null) {
                runCatching {
                    wubiEnRef.queryEnglish(
                        rawPrefix = rawSnapshot,
                        prevWord = prevWordSnapshot,
                        limit = 48,
                        typoTolerant = typoTolSnapshot,
                        suppressAutocorrect = suppressNow,
                        userWords = protectedWords,
                        userBigramLookup = enBigramLookup,
                        learnedEnglishWords = learnedEnWords
                    )
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (composeGenCounter.get() != gen) return@launch
            val withShortcuts = injectUserShortcuts(
                raw = rawSnapshot,
                existing = rawEnCands,
                totalSpans = 1,
                privacyHardened = privacyHardenedSnapshot,
                isEnglish = isEnglishSnapshot,
                userDictRef = userDictRef
            )
            val filtered = filterBlockedCandidates(withShortcuts, userDictRef)
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() != gen) return@withContext
                candidates = filtered
                highlightedIndex = 0
                publishedComposeGen = gen
                publishedExpanded = enExpanded
                lastNeuralLatencyMs = null
                val hadPendingInput = awaitingCommitGen == gen
                drainPendingInputQueue(gen)
                if (!hadPendingInput && composeGenCounter.get() == gen && inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
                    val previewWord = filtered.firstOrNull()?.text ?: rawSnapshot
                    scheduleInlineTranslation(inlineTranslateSourceText + previewWord, debounceMs = 220L)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() == gen) {
                    candidates = emptyList()
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = enExpanded
                    drainPendingInputQueue(gen)
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.applyShiftCasingToGlideWord(word: String): String {
    if (word.isEmpty()) return word
    return when (shiftState) {
        NeximeShiftState.CAPS_LOCK -> word.uppercase(Locale.ROOT)
        NeximeShiftState.ONCE -> {
            consumeOneShotShiftIfNeeded()
            word.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }
        NeximeShiftState.OFF -> word
    }
}

internal fun NeximeInputMethodService.undoLastGlideCommit(): Boolean {
    val committed = lastGlideCommittedText
    if (committed.isEmpty()) {
        clearUndoChip()
        return false
    }
    val ic = currentInputConnection ?: run {
        clearUndoChip()
        return false
    }
    val before = runCatching {
        ic.getTextBeforeCursor(committed.length + 2, 0)?.toString()
    }.getOrNull()
    clearUndoChip()
    if (before != null && before.endsWith(committed)) {
        markOwnEditorMutation()
        runCatching {
            ic.beginBatchEdit()
            try {
                ic.deleteSurroundingText(committed.length, 0)
            } finally {
                runCatching { ic.endBatchEdit() }
            }
        }
        if (rollingCtx.endsWith(committed)) {
            rollingCtx = rollingCtx.dropLast(committed.length)
        }
        lastEnglishWord = ""
        lastCommitWasAutoSpace = false
        dismissNextWordPredictions()
        updateAutoShiftState()
        return true
    }
    return false
}

internal fun NeximeInputMethodService.commitBestOrRawBeforeGlide() {
    if (rawInput.isEmpty()) return
    val currentCands = if (publishedComposeGen == composeGenCounter.get()) candidates else emptyList()
    val chosen = currentCands.getOrNull(highlightedIndex) ?: currentCands.firstOrNull()
    val usable = chosen?.takeIf {
        (it.action == null || it.action.type == CandidateActionType.COMMIT) &&
            it.source != "raw_fallback"
    }
    if (usable != null) {
        val text = usable.action?.commitText ?: usable.text
        recordPhoneticCommitIfEligible(usable, text)
        commitFinalText(text)
    } else {
        commitRawBuffer()
    }
}

internal fun NeximeInputMethodService.handleGlideFinished(points: List<GlideTypingEngine.GlidePoint>) {
    if (!glideTypingEnabled || points.size < 2) return
    if (englishMode && englishLetterMode) return
    if (enqueueBehindCommitBarrier(PendingInputEvent.GlideFlushAndDecode(points.toList()))) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }

    if (englishMode) {
        if (rawInput.isNotEmpty()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
        }
        val decoded = GlideTypingEngine.decodeEnglish(points, limit = 8)
        val filtered = if (!isPrivacyHardened && isUserDictInitialized) {
            decoded.filterNot { userDict.isBlocked(it.word) }
        } else {
            decoded
        }
        val top = filtered.firstOrNull() ?: return
        val startedByAutoShift = shiftState == NeximeShiftState.ONCE && shiftTriggeredByAutoCap
        val casedTop = applyShiftCasingToGlideWord(top.word)

        if (isInlineTranslateCapturing()) {
            val chunk = if (inlineTranslateSourceText.isNotEmpty() && !inlineTranslateSourceText.last().isWhitespace()) {
                " $casedTop"
            } else {
                casedTop
            }
            appendToInlineTranslateSource(chunk)
            hadEnglishComposingInEditor = false
            hadInlineComposingInEditor = false
            lastEnglishWord = casedTop
            lastCommitWasAutoSpace = false
            updateAutoShiftState()
            return
        }

        val textBefore = runCatching {
            currentInputConnection?.getTextBeforeCursor(4, 0)?.toString().orEmpty()
        }.getOrDefault("")
        val needsLeadingSpace = textBefore.isNotEmpty() &&
            !textBefore.last().isWhitespace() &&
            textBefore.last() !in setOf('(', '[', '{', '"', '\'', '/', '-', '“', '（', '《', '【')
        val styledTop = applyFancyTextIfEligible(casedTop)
        val outText = if (needsLeadingSpace) " $styledTop " else "$styledTop "
        safeCommitText(outText)
        hadEnglishComposingInEditor = false
        hadInlineComposingInEditor = false
        appendCommittedContext(outText)

        recordEnglishLearningIfAllowed(
            word = casedTop,
            protectFromAutocorrect = false,
            startedWithAutoShift = startedByAutoShift
        )
        lastEnglishWord = casedTop
        lastCommitWasAutoSpace = true
        lastSpaceTapTimeMs = SystemClock.elapsedRealtime()

        lastGlideCommittedText = outText
        undoChipMode = UndoChipMode.GLIDE_UNDO
        undoChipLabel = getString(R.string.service_undo_glide)
        undoChipPreview = casedTop.take(12)

        val altCands = filtered.drop(1).mapIndexed { idx, gc ->
            val casedAlt = if (casedTop.firstOrNull()?.isUpperCase() == true) {
                if (casedTop.length >= 2 && casedTop.all { !it.isLetter() || it.isUpperCase() }) {
                    gc.word.uppercase(Locale.ROOT)
                } else {
                    gc.word.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase(Locale.ROOT) else c.toString() }
                }
            } else {
                gc.word
            }
            RichCandidate(
                id = "glide_alt_${idx}_$casedAlt",
                text = casedAlt,
                score = 220.0 - idx * 2.0,
                source = "glide_alt"
            )
        }
        if (altCands.isNotEmpty()) {
            nextWordQueryJob?.cancel()
            nextWordQueryJob = null
            nextWordGenCounter.incrementAndGet()
            candidates = altCands
            showingNextWordPredictions = true
            highlightedIndex = 0
        } else {
            scheduleEnglishNextWordPredictions(lastEnglishWord, limit = 12)
        }
        updateAutoShiftState()
        return
    }

    // Chinese Pinyin glide typing (flush any uncommitted Shuangpin/Pinyin buffer first)
    if (rawInput.isNotEmpty()) {
        if (armCommitBarrierAndEnqueue(PendingInputEvent.GlideFlushAndDecode(points.toList()))) {
            return
        }
        commitBestOrRawBeforeGlide()
    }
    val decoded = GlideTypingEngine.decodePinyin(points, limit = 8)
    if (decoded.isEmpty()) return
    val top = decoded.first()
    val topPinyin = top.pinyin.ifEmpty { top.word.filter { it in 'a'..'z' } }
    if (topPinyin.isEmpty()) return

    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    nextWordGenCounter.incrementAndGet()
    pluginQueryJob?.cancel()
    pluginQueryJob = null
    clearAsyncCandidatesState()
    if (isEngineBridgeInitialized) {
        engineBridge.cancelPendingPrediction()
    }
    val gen = composeGenCounter.incrementAndGet()
    if (awaitingCommitGen != 0L) {
        awaitingCommitGen = gen
    }

    showingNextWordPredictions = false
    activeGlideUsesQuanpin = true
    rawInput = topPinyin
    val expanded = ShuangpinDecoder.expandInputBySchema(topPinyin, "quanpin")
    currentExpanded = expanded
    highlightedIndex = 0
    lastNeuralLatencyMs = null
    syncEditorComposing(expanded.inlinePreedit.ifEmpty { topPinyin })

    val totalSpans = expanded.spans.size.coerceAtLeast(1)
    val userDictRef = if (isUserDictInitialized) userDict else null
    val glideHanziCands = filterBlockedCandidates(
        decoded
            .filter { containsCjkIdeograph(it.word) }
            .mapIndexed { idx, gc ->
                RichCandidate(
                    id = "glide_zh_${idx}_${gc.word}",
                    text = gc.word,
                    score = 248.0 - idx * 2.0,
                    source = "glide_pinyin",
                    consumedSyllables = totalSpans
                )
            },
        userDictRef
    )
    if (glideHanziCands.isNotEmpty()) {
        candidates = glideHanziCands
        publishedComposeGen = gen
        publishedExpanded = expanded
        drainPendingInputQueue(gen)
    } else {
        candidates = listOf(
            RichCandidate(
                id = "fallback_glide_raw",
                text = topPinyin,
                score = 10.0,
                source = "raw_fallback",
                consumedSyllables = totalSpans
            )
        )
    }

    val typoTolSnapshot = typoTolerant
    val fuzzyCfgSnapshot = fuzzyPinyinConfig
    val privacyHardenedSnapshot = isPrivacyHardened
    val isEnglishSnapshot = englishMode
    val expandedSpanCount = expanded.spans.size
    val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null

    lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        try {
            if (composeGenCounter.get() != gen) return@launch
            val lexCands = if (lexiconRef != null) {
                runCatching {
                    lexiconRef.querySync(
                        expanded = expanded,
                        rawInput = topPinyin,
                        schemaId = "quanpin",
                        limit = 48,
                        typoTolerant = typoTolSnapshot,
                        fuzzyConfig = fuzzyCfgSnapshot
                    )
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (composeGenCounter.get() != gen) return@launch
            val merged = mergeAndRankCandidates(lexCands, glideHanziCands, totalSpans = expandedSpanCount)
            val withShortcuts = injectUserShortcuts(
                raw = topPinyin,
                existing = merged,
                totalSpans = totalSpans,
                privacyHardened = privacyHardenedSnapshot,
                isEnglish = isEnglishSnapshot,
                userDictRef = userDictRef
            )
            val finalCands = filterBlockedCandidates(withShortcuts, userDictRef).ifEmpty {
                listOf(
                    RichCandidate(
                        id = "fallback_glide_raw",
                        text = topPinyin,
                        score = 10.0,
                        source = "raw_fallback",
                        consumedSyllables = totalSpans
                    )
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() != gen) return@withContext
                candidates = applyFocusedSyllableOrdering(finalCands, expanded.spans)
                highlightedIndex = 0
                publishedComposeGen = gen
                publishedExpanded = expanded
                drainPendingInputQueue(gen)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() == gen) {
                    candidates = glideHanziCands.ifEmpty {
                        listOf(
                            RichCandidate(
                                id = "fallback_glide_raw",
                                text = topPinyin,
                                score = 10.0,
                                source = "raw_fallback",
                                consumedSyllables = totalSpans
                            )
                        )
                    }
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = expanded
                    drainPendingInputQueue(gen)
                }
            }
        }
    }
}
