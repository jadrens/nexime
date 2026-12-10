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
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import dev.nexime.ime.NeximeInputMethodService.*

internal fun isSmartVModeSource(src: String?): Boolean =
    src != null && (src.endsWith("_v") || src == "v_mode")

internal fun isSmartUModeSource(src: String?): Boolean =
    src != null && (src.endsWith("_u") || src == "u_mode")

internal fun isSmartMixedSource(src: String?): Boolean =
    src != null && (src.endsWith("_mixed") || src == "mixed_terms")

internal fun NeximeInputMethodService.runT9TranslationPipeline() {
    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    cloudPinyinJob?.cancel()
    cloudPinyinJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    nextWordGenCounter.incrementAndGet()
    pluginQueryJob?.cancel()
    pluginQueryJob = null
    clearAsyncCandidatesState()
    if (isEngineBridgeInitialized) {
        engineBridge.cancelPendingPrediction()
    }
    if (rawInput.isEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        return
    }
    val gen = composeGenCounter.incrementAndGet()
    if (awaitingCommitGen != 0L) {
        awaitingCommitGen = gen
    }
    showingNextWordPredictions = false
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }

    val rawSnapshot = rawInput
    val lockedOptsSnapshot = t9LockedOptions.toList()
    val lockedSylsSnapshot = t9LockedSyllables.toList()
    val fuzzyCfgSnapshot = fuzzyPinyinConfig
    val expandAllFirstSylChars = singleCharFilter || singleCharToneFilter in 1..4 || candidateLengthFilter == 1
    val privacyHardenedSnapshot = isPrivacyHardened
    val isEnglishSnapshot = englishMode
    val lastZhWordSnapshot = lastCommittedChineseWord
    val ctxSnapshot = resolveEffectiveContext()
    val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
    val userDictRef = if (isUserDictInitialized) userDict else null
    val autoRef = if (isAutocorrectAndNextWordInitialized) autocorrectAndNextWord else null

    // Pure in-memory <0.1ms parse on Main for instant sidebar & preedit update
    val parsed = T9PinyinEngine.parseWithLockedOptions(rawSnapshot, lockedOptsSnapshot)
    t9SidebarSyllables = parsed.sidebarSyllables
    val bestPath = parsed.candidatePinyinPaths.firstOrNull().orEmpty()
    val spans = ArrayList<SyllableSpan>(bestPath.size)
    val cleanDigitsOnly = parsed.digits.filter { it in '2'..'9' }
    var digitPos = 0
    bestPath.forEachIndexed { idx, syl ->
        val sylDigitLen = if (idx < lockedOptsSnapshot.size) {
            lockedOptsSnapshot[idx].digitLength.coerceAtLeast(1)
        } else {
            T9PinyinEngine.wordToT9Digits(syl).length.coerceAtLeast(1)
        }
        val endPos = min(digitPos + sylDigitLen, cleanDigitsOnly.length)
        spans.add(SyllableSpan(syl, digitPos, endPos))
        digitPos = endPos
    }
    val preedit = parsed.bestDisplayPreedit.ifEmpty { rawSnapshot }
    val t9Expanded = ExpandedInput(
        syllables = bestPath,
        spans = spans,
        expandedPinyin = preedit,
        cleanPinyin = bestPath.joinToString(""),
        displayPreedit = preedit,
        inlinePreedit = preedit
    )
    currentExpanded = t9Expanded
    highlightedIndex = 0
    lastNeuralLatencyMs = null
    syncEditorComposing(preedit)

    val totalSpans = spans.size.coerceAtLeast(1)
    val maxT9Results = if (expandAllFirstSylChars) 240 else 80
    lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        try {
            if (composeGenCounter.get() != gen) return@launch
            val t9Cands = if (lexiconRef != null) {
                runCatching {
                    lexiconRef.queryT9Sync(
                        digits = rawSnapshot,
                        lockedSyllables = lockedSylsSnapshot,
                        userDictQuery = if (privacyHardenedSnapshot || userDictRef == null) {
                            null
                        } else {
                            { exp -> userDictRef.querySync(exp, limit = 16) }
                        },
                        maxResults = maxT9Results,
                        fuzzyConfig = fuzzyCfgSnapshot,
                        lockedOptions = lockedOptsSnapshot,
                        userSpanLookup = if (privacyHardenedSnapshot || userDictRef == null) {
                            null
                        } else {
                            { py, chars -> userDictRef.querySpanWords(py, chars).map { (w, s) -> w to s.toDouble() } }
                        },
                        singleCharPriority = expandAllFirstSylChars,
                        deferSupplementRanking = true
                    ).second
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (composeGenCounter.get() != gen) return@launch
            val ctxBoosts = if (!privacyHardenedSnapshot && autoRef != null) {
                runCatching {
                    autoRef.queryContextualCandidateBoosts(
                        lastWord = lastZhWordSnapshot,
                        surroundingTail = ctxSnapshot
                    )
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            val supplements = t9Cands.filter { it.isT9Supplement() }
            val boosted = applyContextualBoosts(t9Cands.filterNot { it.isT9Supplement() }, ctxBoosts)
            if (composeGenCounter.get() != gen) return@launch
            val withShortcuts = injectUserShortcuts(
                raw = rawSnapshot,
                existing = boosted,
                totalSpans = totalSpans,
                privacyHardened = privacyHardenedSnapshot,
                isEnglish = isEnglishSnapshot,
                userDictRef = userDictRef,
                t9Mode = true
            )
            val filtered = filterBlockedCandidates(withShortcuts, userDictRef) +
                filterBlockedCandidates(supplements, userDictRef)
            val finalCands = filtered.ifEmpty {
                listOf(
                    RichCandidate(
                        id = "fallback_t9_raw",
                        text = rawSnapshot,
                        score = 10.0,
                        source = "raw_fallback",
                        consumedSyllables = totalSpans
                    )
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() != gen) return@withContext
                candidates = prefixCandidateRanking.rank(
                    applyFocusedSyllableOrdering(finalCands, t9Expanded.spans),
                    rawSnapshot, "t9", gen,
                    enabled = lockedOptsSnapshot.isEmpty() && lockedSylsSnapshot.isEmpty() &&
                        !expandAllFirstSylChars && candidateLengthFilter == 0 && focusedSyllableRawEnd == 0
                ).take(maxT9Results)
                highlightedIndex = 0
                publishedComposeGen = gen
                publishedExpanded = t9Expanded
                val hadPendingInput = awaitingCommitGen == gen
                drainPendingInputQueue(gen)
                if (!hadPendingInput && composeGenCounter.get() == gen) {
                    scheduleCloudPinyinIfEligible(gen, t9Expanded, rawSnapshot)
                    if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
                        val topPreview = candidates.firstOrNull()?.takeIf { it.source != "raw_fallback" }?.text
                        if (!topPreview.isNullOrEmpty()) {
                            scheduleInlineTranslation(inlineTranslateSourceText + topPreview, debounceMs = 220L)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() == gen) {
                    candidates = listOf(
                        RichCandidate(
                            id = "fallback_t9_raw",
                            text = rawSnapshot,
                            score = 10.0,
                            source = "raw_fallback",
                            consumedSyllables = totalSpans
                        )
                    )
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = t9Expanded
                    drainPendingInputQueue(gen)
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.replaceRawInput(nextInput: String) {
    focusedSyllableRawEnd = 0
    showingNextWordPredictions = false
    rawInput = nextInput
    if (rawInput.isEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
    } else if (isEnglishAutocompleteActive) {
        updateEnglishComposing()
    } else if (isT9Active) {
        runT9TranslationPipeline()
    } else {
        runTranslationPipeline()
    }
}

internal fun NeximeInputMethodService.syncEditorComposing(preeditText: String) {
    val ic = currentInputConnection ?: return
    if (inlineComposing && !inlineTranslateActive) {
        markOwnEditorMutation()
        runCatching { ic.setComposingText(preeditText, 1) }
        hadInlineComposingInEditor = true
        editorComposingSpanActive = true
        lastInlineComposingText = preeditText
    } else if (hadInlineComposingInEditor) {
        clearEditorInlineComposing(ic)
    }
}

internal fun NeximeInputMethodService.queryUserDictByRawKey(
    userDictRef: AndroidUserDict?,
    rawInput: String,
    privacyHardened: Boolean,
    consumedSyllables: Int = 1,
    limit: Int = 8,
    mixedOnly: Boolean = false
): List<RichCandidate> {
    if (privacyHardened || userDictRef == null) return emptyList()
    val rawKey = rawInput.replace("'", "").lowercase(Locale.ROOT).filter { it in 'a'..'z' }
    if (rawKey.length < 2) return emptyList()
    val synthetic = ExpandedInput(
        syllables = listOf(rawKey),
        spans = listOf(SyllableSpan(rawKey, 0, rawKey.length)),
        expandedPinyin = rawKey,
        cleanPinyin = rawKey,
        displayPreedit = rawKey,
        inlinePreedit = rawKey
    )
    val hits = runCatching { userDictRef.querySync(synthetic, limit = limit) }.getOrDefault(emptyList())
    return hits.mapNotNull { cand ->
        if (cand.source != "user_dict") return@mapNotNull null
        if (mixedOnly && cand.text.none { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }) {
            return@mapNotNull null
        }
        cand.copy(consumedSyllables = consumedSyllables)
    }
}

internal fun NeximeInputMethodService.runTranslationPipeline() {
    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    cloudPinyinJob?.cancel()
    cloudPinyinJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    nextWordGenCounter.incrementAndGet()
    pluginQueryJob?.cancel()
    pluginQueryJob = null
    clearAsyncCandidatesState()

    if (rawInput.isEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = false)
        return
    }

    if (isT9Active && rawInput.all { it in '2'..'9' || it == '\'' }) {
        runT9TranslationPipeline()
        return
    }

    val gen = composeGenCounter.incrementAndGet()
    if (awaitingCommitGen != 0L) {
        awaitingCommitGen = gen
    }

    showingNextWordPredictions = false
    if (overlayPanel != NeximeOverlayPanel.NONE) {
        overlayPanel = NeximeOverlayPanel.NONE
    }

    val effectiveSchemaId = if (activeGlideUsesQuanpin) "quanpin" else schemaId
    val schema = ShuangpinDecoder.getSchema(effectiveSchemaId)

    // Quanpin `v` smart mode (arithmetic calculator, RMB/Chinese numerals, date/lunar formatter) — pure in-memory <0.2ms
    if (schema.type == SchemaType.QUANPIN && rawInput.startsWith("v")) {
        if (isEngineBridgeInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        val rawSnapshot = rawInput
        val vExpanded = ExpandedInput(
            syllables = emptyList(),
            spans = emptyList(),
            expandedPinyin = "",
            cleanPinyin = "",
            displayPreedit = rawSnapshot,
            inlinePreedit = rawSnapshot
        )
        currentExpanded = vExpanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        syncEditorComposing(rawSnapshot)
        val vCands = NeximeVModeEngine.queryVMode(rawSnapshot)
        val combined = if (vCands.isNotEmpty()) {
            if (rawSnapshot == "v") {
                vCands
            } else {
                vCands + RichCandidate(
                    id = "v_mode_raw_$rawSnapshot",
                    text = rawSnapshot,
                    score = 40.0,
                    source = "raw_fallback",
                    consumedSyllables = 1
                )
            }
        } else {
            val mixedCands = NeximeMixedTermsEngine.queryMixedTerms(
                rawInput = rawSnapshot,
                isShuangpin = false,
                hasExactBaseWord = false
            )
            val userDictRef = if (isUserDictInitialized) userDict else null
            val userMixedCands = queryUserDictByRawKey(
                userDictRef = userDictRef,
                rawInput = rawSnapshot,
                privacyHardened = isPrivacyHardened,
                consumedSyllables = 1,
                limit = 6,
                mixedOnly = false
            )
            val deduped = LinkedHashMap<String, RichCandidate>(mixedCands.size + userMixedCands.size)
            for (c in mixedCands + userMixedCands) {
                val prev = deduped[c.text]
                if (prev == null || c.score > prev.score) {
                    deduped[c.text] = if (prev != null && c.comment.isEmpty()) c.copy(comment = prev.comment) else c
                }
            }
            val mergedMixed = deduped.values.sortedByDescending { it.score }
            if (mergedMixed.isNotEmpty()) {
                mergedMixed + RichCandidate(
                    id = "v_mode_raw_$rawSnapshot",
                    text = rawSnapshot,
                    score = 40.0,
                    source = "raw_fallback",
                    consumedSyllables = 1
                )
            } else {
                listOf(
                    RichCandidate(
                        id = "v_mode_raw_$rawSnapshot",
                        text = rawSnapshot,
                        comment = "v+算式/数字/日期",
                        score = 200.0,
                        source = "raw_fallback",
                        consumedSyllables = 1
                    )
                )
            }
        }
        candidates = combined
        publishedComposeGen = gen
        publishedExpanded = vExpanded
        drainPendingInputQueue(gen)
        return
    }

    // Quanpin `u` smart mode (component-split 拆字 & 5-stroke h/s/p/n/z lookup) — off-Main SQLite lookup
    if (schema.type == SchemaType.QUANPIN && rawInput.startsWith("u")) {
        if (isEngineBridgeInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        val rawSnapshot = rawInput
        val uExpanded = ExpandedInput(
            syllables = emptyList(),
            spans = emptyList(),
            expandedPinyin = "",
            cleanPinyin = "",
            displayPreedit = rawSnapshot,
            inlinePreedit = rawSnapshot
        )
        currentExpanded = uExpanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        syncEditorComposing(rawSnapshot)
        val ctxSnapshot = resolveEffectiveContext()
        val prevCharBeforeCursorSnapshot = if (isPrivacyHardened) null else ctxSnapshot.lastOrNull()
        val privacyHardenedSnapshot = isPrivacyHardened
        val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
        val userDictRef = if (isUserDictInitialized) userDict else null

        lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
            try {
                if (composeGenCounter.get() != gen) return@launch
                val uCands = runCatching {
                    NeximeUModeEngine.queryUMode(
                        rawInput = rawSnapshot,
                        chaiziLookup = { code, lim -> lexiconRef?.lookupRadicalChaizi(code, lim).orEmpty() },
                        strokeLookup = { pat, lim -> lexiconRef?.lookupCharStrokes(pat, lim).orEmpty() },
                        toneLookup = { ch -> lexiconRef?.lookupCharToneReadings(ch) },
                        exactChaiziLookup = { code, lim -> lexiconRef?.lookupRadicalChaiziExact(code, lim).orEmpty() }
                    )
                }.getOrDefault(emptyList())
                if (composeGenCounter.get() != gen) return@launch
                val mixedCands = if (rawSnapshot.length >= 2) {
                    runCatching {
                        NeximeMixedTermsEngine.queryMixedTerms(
                            rawInput = rawSnapshot,
                            prevChar = prevCharBeforeCursorSnapshot,
                            isShuangpin = false,
                            hasExactBaseWord = false
                        ) { tail ->
                            lexiconRef?.querySync(
                                expanded = ShuangpinDecoder.expandInputBySchema(tail, "quanpin"),
                                rawInput = tail,
                                schemaId = "quanpin",
                                limit = 4
                            ).orEmpty()
                        }
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                if (composeGenCounter.get() != gen) return@launch
                val userMixedCands = if (rawSnapshot.length >= 2) {
                    queryUserDictByRawKey(
                        userDictRef = userDictRef,
                        rawInput = rawSnapshot,
                        privacyHardened = privacyHardenedSnapshot,
                        consumedSyllables = 1,
                        limit = 6,
                        mixedOnly = false
                    )
                } else {
                    emptyList()
                }
                val mergedMap = LinkedHashMap<String, RichCandidate>(uCands.size + mixedCands.size + userMixedCands.size)
                for (cand in uCands + mixedCands + userMixedCands) {
                    val prev = mergedMap[cand.text]
                    if (prev == null || cand.score > prev.score) {
                        mergedMap[cand.text] = if (prev != null && cand.comment.isEmpty()) {
                            cand.copy(comment = prev.comment)
                        } else {
                            cand
                        }
                    }
                }
                val mergedAll = mergedMap.values.sortedByDescending { it.score }
                val combined = if (mergedAll.isNotEmpty()) {
                    if (rawSnapshot == "u" || mergedAll.any { it.text == rawSnapshot }) {
                        mergedAll
                    } else {
                        mergedAll + RichCandidate(
                            id = "u_mode_raw_$rawSnapshot",
                            text = rawSnapshot,
                            score = 40.0,
                            source = "raw_fallback",
                            consumedSyllables = 1
                        )
                    }
                } else {
                    listOf(
                        RichCandidate(
                            id = "u_mode_raw_$rawSnapshot",
                            text = rawSnapshot,
                            comment = "u+拆字/笔画(h横s竖p撇n捺z折)",
                            score = 200.0,
                            source = "raw_fallback",
                            consumedSyllables = 1
                        )
                    )
                }
                val finalCands = filterBlockedCandidates(combined, userDictRef)
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() != gen) return@withContext
                    candidates = finalCands
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = uExpanded
                    drainPendingInputQueue(gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() == gen) {
                        candidates = listOf(
                            RichCandidate(
                                id = "u_mode_raw_$rawSnapshot",
                                text = rawSnapshot,
                                score = 10.0,
                                source = "raw_fallback",
                                consumedSyllables = 1
                            )
                        )
                        highlightedIndex = 0
                        publishedComposeGen = gen
                        publishedExpanded = uExpanded
                        drainPendingInputQueue(gen)
                    }
                }
            }
        }
        return
    }

    // Rime RMB (`R` + digits) / Unicode (`U` + hex) utility tool mode (pure in-memory <0.1ms)
    if (rawInput.startsWith("R") || rawInput.startsWith("U")) {
        if (isEngineBridgeInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        val toolExpanded = ExpandedInput(
            syllables = emptyList(),
            spans = emptyList(),
            expandedPinyin = "",
            cleanPinyin = "",
            displayPreedit = rawInput,
            inlinePreedit = rawInput
        )
        currentExpanded = toolExpanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        syncEditorComposing(rawInput)
        val toolCands = if (isPhaseZeroLexiconInitialized) {
            phaseZeroLexicon.queryRimeToolsOrNull(rawInput).orEmpty()
        } else {
            emptyList()
        }
        val hint = if (rawInput == "R") "R+数字 金额大写" else if (rawInput == "U") "U+十六进制 Unicode" else ""
        val fallback = RichCandidate(
            id = "rime_tool_raw_$rawInput",
            text = rawInput,
            comment = hint,
            score = if (toolCands.isEmpty()) 200.0 else 50.0,
            source = "raw_fallback",
            consumedSyllables = 1
        )
        candidates = if (toolCands.isNotEmpty()) toolCands + fallback else listOf(fallback)
        publishedComposeGen = gen
        publishedExpanded = toolExpanded
        drainPendingInputQueue(gen)
        return
    }

    // Command mode (`/schema`, `/time`, `/color`, `/calc`, `=`, etc.)
    if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
        if (isEngineBridgeInitialized) {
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
        val syncCmds = if (isPluginBridgeInitialized) {
            pluginBridge.evaluateBuiltinCommandsSync(rawSnapshot, schemaSnapshot)
        } else {
            emptyList()
        }
        val withShortcuts = injectUserShortcuts(rawSnapshot, syncCmds, totalSpans = 1)
        candidates = withShortcuts
        highlightedIndex = 0
        publishedComposeGen = gen
        publishedExpanded = cmdExpanded
        lastNeuralLatencyMs = null
        drainPendingInputQueue(gen)

        if (isPluginBridgeInitialized) {
            val ctxSnapshot = resolveEffectiveContext()
            pluginQueryJob = mainScope.launch {
                val jsCands = pluginBridge.queryJsTranslators(
                    rawInput = rawSnapshot,
                    surroundingCtx = ctxSnapshot,
                    expanded = cmdExpanded,
                    schemaId = schemaSnapshot
                )
                if (composeGenCounter.get() == gen && jsCands.isNotEmpty()) {
                    candidates = injectUserShortcuts(
                        rawSnapshot,
                        mergeAndRankCandidates(syncCmds, jsCands, totalSpans = cmdExpanded.spans.size),
                        1
                    )
                    publishedComposeGen = gen
                    publishedExpanded = cmdExpanded
                }
            }
        }
        return
    }

    // Japanese Romaji -> Hiragana / Katakana / Kanji: 50,000-entry offline Mozc dict + optional async Google Transliterate
    if (japaneseMode) {
        if (isEngineBridgeInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        val rawSnapshot = rawInput
        val conv = JapaneseRomajiEngine.convertRomajiToKana(rawSnapshot)
        val jaExpanded = ExpandedInput(
            syllables = if (rawSnapshot.isEmpty()) emptyList() else listOf(conv.finalizedHiragana),
            spans = if (rawSnapshot.isEmpty()) emptyList() else listOf(SyllableSpan(conv.finalizedHiragana, 0, rawSnapshot.length)),
            expandedPinyin = conv.finalizedHiragana,
            cleanPinyin = conv.finalizedHiragana,
            displayPreedit = conv.preedit,
            inlinePreedit = conv.preedit
        )
        currentExpanded = jaExpanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        syncEditorComposing(jaExpanded.inlinePreedit.ifEmpty { rawSnapshot })

        val appCtx = applicationContext
        val userDictRef = if (isUserDictInitialized) userDict else null
        val cloudEnabledSnapshot = cloudSuggestionsEnabled && !isPrivacyHardened
        val wifiOnlySnapshot = cloudWifiOnly
        val twoRowSnapshot = twoRowCandidateMode
        val hiraganaSnapshot = conv.finalizedHiragana

        lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
            try {
                JapaneseRomajiEngine.ensureDictionaryLoaded(appCtx)
                if (composeGenCounter.get() != gen) return@launch
                val jaCands = JapaneseRomajiEngine.queryCandidates(rawSnapshot, limit = 40)
                    .filterNot { userDictRef?.isBlocked(it.text) == true }
                val finalCands = if (jaCands.isNotEmpty()) {
                    jaCands
                } else {
                    listOf(
                        RichCandidate(
                            id = "fallback_ja_raw",
                            text = rawSnapshot,
                            score = 10.0,
                            source = "japanese_raw",
                            consumedSyllables = 1
                        )
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() != gen) return@withContext
                    candidates = finalCands
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = jaExpanded
                    drainPendingInputQueue(gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() == gen) {
                        val fallback = JapaneseRomajiEngine.queryCandidates(rawSnapshot, limit = 40)
                            .filterNot { userDictRef?.isBlocked(it.text) == true }
                        candidates = fallback.ifEmpty {
                            listOf(
                                RichCandidate(
                                    id = "fallback_ja_raw",
                                    text = rawSnapshot,
                                    score = 10.0,
                                    source = "japanese_raw",
                                    consumedSyllables = 1
                                )
                            )
                        }
                        highlightedIndex = 0
                        publishedComposeGen = gen
                        publishedExpanded = jaExpanded
                        drainPendingInputQueue(gen)
                    }
                }
            }
        }

        if (cloudEnabledSnapshot && hiraganaSnapshot.length >= 2) {
            if (twoRowSnapshot) {
                asyncCloudLoading = true
            }
            cloudPinyinJob = mainScope.launch {
                delay(160L)
                if (composeGenCounter.get() != gen) return@launch
                val cloudJa = runCatching {
                    cloudSuggestionEngine.queryJapaneseTransliterate(
                        context = appCtx,
                        hiragana = hiraganaSnapshot,
                        wifiOnly = wifiOnlySnapshot,
                        limit = 6
                    )
                }.getOrDefault(emptyList()).filterNot { userDictRef?.isBlocked(it.text) == true }
                if (composeGenCounter.get() != gen) return@launch
                asyncCloudLoading = false
                if (cloudJa.isEmpty()) return@launch
                if (twoRowSnapshot) {
                    val existing = candidates.map { it.text }.toHashSet()
                    val filteredCloud = cloudJa.filter { it.text !in existing }.ifEmpty { cloudJa }
                    asyncCandidates = filteredCloud
                } else {
                    val current = candidates
                    val existing = current.map { it.text }.toHashSet()
                    val fresh = cloudJa.filter { it.text !in existing }
                    if (fresh.isNotEmpty()) {
                        candidates = fresh.take(2) + current
                    }
                }
            }
        }
        return
    }

    // Wubi 86 & Wubi-Pinyin Mixed: off-main <1ms table lookup, NEVER invoke Qwen3 LLM prediction
    if (schema.type == SchemaType.WUBI) {
        if (isEngineBridgeInitialized) {
            engineBridge.cancelPendingPrediction()
        }
        val rawSnapshot = rawInput
        val wubiExpanded = ShuangpinDecoder.expandInputBySchema(rawSnapshot, effectiveSchemaId)
        currentExpanded = wubiExpanded
        highlightedIndex = 0
        lastNeuralLatencyMs = null
        syncEditorComposing(wubiExpanded.inlinePreedit.ifEmpty { rawSnapshot })

        val privacyHardenedSnapshot = isPrivacyHardened
        val isEnglishSnapshot = englishMode
        val wubiEnRef = if (isWubiAndEnglishInitialized) wubiAndEnglish else null
        val userDictRef = if (isUserDictInitialized) userDict else null

        lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
            try {
                if (composeGenCounter.get() != gen) return@launch
                val wubiCands = if (wubiEnRef != null) {
                    val wubiLimit = if (rawSnapshot.startsWith("z", ignoreCase = true) || schema.id == "wubi_pinyin") {
                        120
                    } else {
                        96
                    }
                    runCatching {
                        wubiEnRef.queryWubi(
                            rawCode = rawSnapshot,
                            allowPinyinMix = (schema.id == "wubi_pinyin"),
                            limit = wubiLimit
                        )
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                if (composeGenCounter.get() != gen) return@launch
                val withShortcuts = injectUserShortcuts(
                    raw = rawSnapshot,
                    existing = wubiCands,
                    totalSpans = 1,
                    privacyHardened = privacyHardenedSnapshot,
                    isEnglish = isEnglishSnapshot,
                    userDictRef = userDictRef
                )
                val filtered = filterBlockedCandidates(withShortcuts, userDictRef)
                val finalCands = if (filtered.isNotEmpty()) {
                    filtered
                } else {
                    listOf(
                        RichCandidate(
                            id = "fallback_wubi_raw",
                            text = rawSnapshot,
                            score = 10.0,
                            source = "raw_fallback",
                            consumedSyllables = 1
                        )
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() != gen) return@withContext
                    candidates = finalCands
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = wubiExpanded
                    scheduleCloudPinyinIfEligible(gen, wubiExpanded, rawSnapshot)
                    drainPendingInputQueue(gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                withContext(Dispatchers.Main.immediate) {
                    if (composeGenCounter.get() == gen) {
                        candidates = listOf(
                            RichCandidate(
                                id = "fallback_wubi_raw",
                                text = rawSnapshot,
                                score = 10.0,
                                source = "raw_fallback",
                                consumedSyllables = 1
                            )
                        )
                        highlightedIndex = 0
                        publishedComposeGen = gen
                        publishedExpanded = wubiExpanded
                        scheduleCloudPinyinIfEligible(gen, wubiExpanded, rawSnapshot)
                        drainPendingInputQueue(gen)
                    }
                }
            }
        }
        return
    }

    // Phonetic Shuangpin / Quanpin decode: instant preedit on Main + off-main SQLite pipeline
    val rawSnapshot = rawInput
    val expanded = ShuangpinDecoder.expandInputBySchema(rawSnapshot, effectiveSchemaId)
    currentExpanded = expanded
    highlightedIndex = 0
    lastNeuralLatencyMs = null

    // Render underlined inline preedit only when `inlineComposing` is enabled;
    // otherwise NeximeImeRoot displays `composingPreedit` in the top composing strip.
    syncEditorComposing(expanded.inlinePreedit.ifEmpty { rawSnapshot })

    val ctxSnapshot = resolveEffectiveContext()
    val prevCharBeforeCursorSnapshot = if (isPrivacyHardened) null else ctxSnapshot.lastOrNull()
    val fuzzyCfgSnapshot = fuzzyPinyinConfig
    val typoTolSnapshot = typoTolerant
    val allowAutoSnapshot = allowAutocorrectFlag
    val singleCharSnapshot = singleCharFilter || singleCharToneFilter in 1..4 || candidateLengthFilter == 1
    val privacyHardenedSnapshot = isPrivacyHardened
    val isEnglishSnapshot = englishMode
    val lastZhWordSnapshot = lastCommittedChineseWord
    val expandedSpanCount = expanded.spans.size
    val totalSpans = expandedSpanCount.coerceAtLeast(1)
    val focusedRawEndSnapshot = focusedSyllableRawEnd
    val focusedSpanSnapshot = if (focusedRawEndSnapshot > 0 && expanded.spans.isNotEmpty()) {
        expanded.spans.count { it.rawEnd <= focusedRawEndSnapshot }.coerceAtLeast(1)
    } else {
        0
    }

    val userDictRef = if (isUserDictInitialized) userDict else null
    val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
    val autoRef = if (isAutocorrectAndNextWordInitialized) autocorrectAndNextWord else null
    val wubiEnRef = if (isWubiAndEnglishInitialized) wubiAndEnglish else null
    val bridgeRef = if (isEngineBridgeInitialized) engineBridge else null

    lexiconQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        try {
            if (composeGenCounter.get() != gen) return@launch
            val userCands = if (!privacyHardenedSnapshot && userDictRef != null) {
                runCatching { userDictRef.querySync(expanded, limit = 24) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (composeGenCounter.get() != gen) return@launch
            val isSingleSylQuery = expanded.syllables.size <= 1
            val expandAllFirstSylChars = singleCharSnapshot && !isSingleSylQuery
            val lexiconLimit = if (isSingleSylQuery || expandAllFirstSylChars) 1000 else 200
            val baseCands = if (lexiconRef != null) {
                runCatching {
                    lexiconRef.querySync(
                        expanded = expanded,
                        rawInput = rawSnapshot,
                        schemaId = effectiveSchemaId,
                        limit = lexiconLimit,
                        typoTolerant = typoTolSnapshot,
                        userSpanLookup = if (!privacyHardenedSnapshot && userDictRef != null) {
                            { py, chars -> userDictRef.querySpanWords(py, chars) }
                        } else {
                            null
                        },
                        singleCharPriority = expandAllFirstSylChars,
                        fuzzyConfig = fuzzyCfgSnapshot,
                        focusedPrefixSpan = focusedSpanSnapshot
                    )
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (composeGenCounter.get() != gen) return@launch
            val autoCands = if (
                typoTolSnapshot &&
                allowAutoSnapshot &&
                expanded.auxFilter == null &&
                autoRef != null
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
                runCatching {
                    autoRef.queryAutocorrect(
                        rawInput = rawSnapshot,
                        schemaId = effectiveSchemaId,
                        expanded = expanded,
                        existingTopRawWeight = existingTopRawWeight,
                        limit = 8
                    )
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            if (composeGenCounter.get() != gen) return@launch
            // Inline Mixed CN+EN candidates (preserves CamelCase like `iPhone`, `GitHub` + learned/protected English words)
            val mixedEnCands = if (
                rawSnapshot.length >= 2 &&
                rawSnapshot.all { it in 'a'..'z' || it in 'A'..'Z' } &&
                wubiEnRef != null
            ) {
                val protectedEn = if (privacyHardenedSnapshot || userDictRef == null) {
                    emptySet()
                } else {
                    userDictRef.getProtectedEnglishWords()
                }
                val learnedEn = if (privacyHardenedSnapshot || userDictRef == null) {
                    emptyMap()
                } else {
                    userDictRef.getLearnedEnglishWords()
                }
                runCatching {
                    wubiEnRef.queryMixedEnglishCandidates(
                        rawInput = rawSnapshot,
                        userWords = protectedEn,
                        limit = 3,
                        learnedEnglishWords = learnedEn
                    ).map { it.copy(consumedSyllables = totalSpans) }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            if (composeGenCounter.get() != gen) return@launch
            // Mixed Alphanumeric Chinese Slang & Terms (`B站`, `WiFi密码`, `V我50`, `3`+`ddayin`->`D打印`)
            val totalSylCount = expanded.syllables.size
            val hasExactBaseWord = totalSylCount > 0 && (
                baseCands.any {
                    (it.consumedSyllables == null || it.consumedSyllables == totalSylCount) &&
                        (it.source == "lexicon_exact" || it.source == "custom_phrase")
                } || userCands.any {
                    (it.consumedSyllables == null || it.consumedSyllables == totalSylCount) &&
                        (it.source == "user_dict" || it.source == "external_dict")
                }
            )
            val mixedTermCands = if (
                expanded.auxFilter == null &&
                rawSnapshot.length in 2..24 &&
                rawSnapshot.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '\'' }
            ) {
                runCatching {
                    NeximeMixedTermsEngine.queryMixedTerms(
                        rawInput = rawSnapshot,
                        prevChar = prevCharBeforeCursorSnapshot,
                        isShuangpin = schema.type == SchemaType.SHUANGPIN,
                        hasExactBaseWord = hasExactBaseWord
                    ) { tail ->
                        lexiconRef?.querySync(
                            expanded = ShuangpinDecoder.expandInputBySchema(tail, "quanpin"),
                            rawInput = tail,
                            schemaId = "quanpin",
                            limit = 4
                        ).orEmpty()
                    }.map { it.copy(consumedSyllables = totalSpans) }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val rawMixedUserCands = if (
                !privacyHardenedSnapshot &&
                userDictRef != null &&
                expanded.auxFilter == null &&
                rawSnapshot.length in 2..24 &&
                rawSnapshot.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '\'' }
            ) {
                val rawLowerKey = rawSnapshot.replace("'", "").lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                val cleanExpandedKey = expanded.cleanPinyin.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                if (rawLowerKey.length >= 2 && rawLowerKey != cleanExpandedKey) {
                    queryUserDictByRawKey(
                        userDictRef = userDictRef,
                        rawInput = rawLowerKey,
                        privacyHardened = false,
                        consumedSyllables = totalSpans,
                        limit = 6,
                        mixedOnly = true
                    )
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            if (composeGenCounter.get() != gen) return@launch
            val ctxBoosts = if (
                expanded.auxFilter == null &&
                !privacyHardenedSnapshot &&
                autoRef != null
            ) {
                runCatching {
                    autoRef.queryContextualCandidateBoosts(
                        lastWord = lastZhWordSnapshot,
                        surroundingTail = ctxSnapshot
                    )
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }

            if (composeGenCounter.get() != gen) return@launch
            val allUserCands = if (rawMixedUserCands.isEmpty()) userCands else (userCands + rawMixedUserCands)
            val rawSyncCands = mergeAndRankCandidates(
                mergeAndRankCandidates(
                    mergeAndRankCandidates(
                        mergeAndRankCandidates(baseCands, allUserCands, totalSpans = expandedSpanCount),
                        autoCands,
                        totalSpans = expandedSpanCount
                    ),
                    mixedEnCands,
                    totalSpans = expandedSpanCount
                ),
                mixedTermCands,
                totalSpans = expandedSpanCount
            )
            val boostedSync = applyContextualBoosts(rawSyncCands, ctxBoosts)
            val withShortcuts = injectUserShortcuts(
                raw = rawSnapshot,
                existing = boostedSync,
                totalSpans = totalSpans,
                privacyHardened = privacyHardenedSnapshot,
                isEnglish = isEnglishSnapshot,
                userDictRef = userDictRef
            )
            val syncCands = filterBlockedCandidates(withShortcuts, userDictRef)
            val publishedCands = if (syncCands.isNotEmpty()) {
                syncCands
            } else {
                listOf(
                    RichCandidate(
                        id = "fallback_raw",
                        text = if (rawSnapshot.any { it.isUpperCase() }) rawSnapshot else expanded.cleanPinyin.ifEmpty { rawSnapshot },
                        score = 10.0,
                        source = "raw_fallback",
                        consumedSyllables = expanded.spans.size.coerceAtLeast(expanded.syllables.size)
                    )
                )
            }

            withContext(Dispatchers.Main.immediate) {
                val readyCandidates = if (BuildConfig.DEBUG && candidateRaceHook != null) {
                    suspendCoroutine { continuation ->
                        if (!interceptCandidateResultForTest(CandidateStage.LOCAL, rawSnapshot) { result, _ ->
                                continuation.resume(result ?: publishedCands)
                            }
                        ) {
                            continuation.resume(publishedCands)
                        }
                    }
                } else {
                    publishedCands
                }
                if (composeGenCounter.get() != gen) return@withContext
                candidates = prefixCandidateRanking.rank(
                    applyFocusedSyllableOrdering(readyCandidates, expanded.spans),
                    rawSnapshot, effectiveSchemaId, gen,
                    enabled = expanded.auxFilter == null && !singleCharSnapshot &&
                        candidateLengthFilter == 0 && focusedSyllableRawEnd == 0
                )
                highlightedIndex = 0
                publishedComposeGen = gen
                publishedExpanded = expanded
                val hadPendingInput = awaitingCommitGen == gen
                drainPendingInputQueue(gen)
                if (hadPendingInput || composeGenCounter.get() != gen) return@withContext

                // Cloud Pinyin (180ms debounced, strict privacy gate, off-main HTTPS + LRU cache)
                scheduleCloudPinyinIfEligible(gen, expanded, rawSnapshot)

                // Live inline translation preview when translator bar is active
                if (inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()) {
                    val topPreview = candidates.firstOrNull()?.takeIf { it.source != "raw_fallback" }?.text
                    if (!topPreview.isNullOrEmpty()) {
                        scheduleInlineTranslation(inlineTranslateSourceText + topPreview, debounceMs = 220L)
                    }
                }

                // Phase 1 (220ms pause-debounced Qwen3-0.6B neural beam + personalized hybrid rerank via JNI)
                val llmEligible = bridgeRef != null &&
                    NativeEngineBridge.isNativeLibraryLoaded &&
                    expanded.auxFilter == null &&
                    expanded.syllables.isNotEmpty() &&
                    schema.type != SchemaType.WUBI
                val publishNeural: (Long, List<RichCandidate>, Int?) -> Unit =
                    publish@{ resultGen, neuralCandidates, latencyMs ->
                        if (composeGenCounter.get() != resultGen) return@publish
                        lastNeuralLatencyMs = latencyMs
                        if (twoRowCandidateMode) {
                            llmLoadingTimeoutJob?.cancel()
                            llmLoadingTimeoutJob = null
                            asyncLlmLoading = false
                            val filteredNeural = filterBlockedCandidates(
                                applyContextualBoosts(neuralCandidates, ctxBoosts),
                                userDictRef
                            )
                            publishComposingAsyncCandidates(resultGen, rawSnapshot, filteredNeural, isLlm = true)
                            publishedComposeGen = resultGen
                            publishedExpanded = expanded
                            return@publish
                        }
                        val boostedNeural = applyContextualBoosts(neuralCandidates, ctxBoosts)
                        val mergedNeural = filterBlockedCandidates(
                            mergeAndRankCandidates(syncCands, boostedNeural, totalSpans = expandedSpanCount),
                            userDictRef
                        )
                        val withNeuralShortcuts = injectUserShortcuts(
                            raw = rawSnapshot,
                            existing = mergedNeural,
                            totalSpans = totalSpans,
                            privacyHardened = privacyHardenedSnapshot,
                            isEnglish = isEnglishSnapshot,
                            userDictRef = userDictRef
                        )
                        val existingCloud = candidates.filter { it.source == "cloud_pinyin" }
                        val rawMergedNeural = if (existingCloud.isEmpty()) {
                            withNeuralShortcuts
                        } else {
                            val seen = HashSet<String>(withNeuralShortcuts.size + existingCloud.size)
                            withNeuralShortcuts.forEach { seen.add(it.text) }
                            val uniqueCloud = existingCloud.filter { seen.add(it.text) }
                            if (uniqueCloud.isEmpty()) {
                                withNeuralShortcuts
                            } else {
                                val insertAt = withNeuralShortcuts.size.coerceAtMost(3)
                                ArrayList<RichCandidate>(withNeuralShortcuts.size + uniqueCloud.size).apply {
                                    addAll(withNeuralShortcuts.subList(0, insertAt))
                                    addAll(uniqueCloud)
                                    addAll(withNeuralShortcuts.subList(insertAt, withNeuralShortcuts.size))
                                }
                            }
                        }
                        candidates = applyFocusedSyllableOrdering(rawMergedNeural, expanded.spans)
                        publishedComposeGen = resultGen
                        publishedExpanded = expanded
                    }
                val scheduledNeural = interceptCandidateResultForTest(CandidateStage.QWEN, rawSnapshot) { result, latency ->
                    publishNeural(gen, result.orEmpty(), latency)
                } || (llmEligible && bridgeRef?.schedulePrediction(
                    composeGeneration = gen,
                    surroundingCtx = ctxSnapshot,
                    expanded = expanded,
                    schema = schema,
                    typoTolerant = typoTolSnapshot,
                    onResult = publishNeural
                ) == true)
                if (scheduledNeural && twoRowCandidateMode) {
                    asyncLlmLoading = true
                    llmLoadingTimeoutJob?.cancel()
                    llmLoadingTimeoutJob = mainScope.launch {
                        delay(2500L)
                        if (composeGenCounter.get() == gen) {
                            asyncLlmLoading = false
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            withContext(Dispatchers.Main.immediate) {
                if (composeGenCounter.get() == gen) {
                    candidates = listOf(
                        RichCandidate(
                            id = "fallback_phonetic_raw",
                            text = rawSnapshot,
                            score = 10.0,
                            source = "raw_fallback",
                            consumedSyllables = totalSpans
                        )
                    )
                    highlightedIndex = 0
                    publishedComposeGen = gen
                    publishedExpanded = expanded
                    drainPendingInputQueue(gen)
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.applyContextualBoosts(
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
            if (delta == 0.0 && cand.source != "single_chars" && cand.text.codePointCount(0, cand.text.length) >= 3) {
                for ((boostWord, boostVal) in ctxBoosts) {
                    if (boostWord.codePointCount(0, boostWord.length) >= 2 && cand.text.startsWith(boostWord)) {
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

internal fun NeximeInputMethodService.mergeAndRankCandidates(
    primary: List<RichCandidate>,
    secondary: List<RichCandidate>,
    totalSpans: Int
): List<RichCandidate> {
    val tradMode = traditionalChinese
    val byKey = LinkedHashMap<Pair<String, Boolean>, RichCandidate>(primary.size + secondary.size + 8)
    for (rawCand in (secondary + primary)) {
        val cand = ChineseScriptConverter.normalizeCandidate(rawCand, tradMode)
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
                },
                toneMask = winner.toneMask or runnerUp.toneMask,
                strokeCount = if (winner.strokeCount > 0) winner.strokeCount else runnerUp.strokeCount
            )
        }
    }
    return byKey.values.sortedByDescending { it.score }
}
