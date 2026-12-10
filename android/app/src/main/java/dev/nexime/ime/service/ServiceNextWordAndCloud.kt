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
import dev.nexime.ime.NeximeInputMethodService.Companion.partitionAndInjectUserShortcuts

internal fun NeximeInputMethodService.clearAsyncCandidatesState() {
    llmLoadingTimeoutJob?.cancel()
    llmLoadingTimeoutJob = null
    latestAsyncCloudCandidates = emptyList()
    latestAsyncLlmCandidates = emptyList()
    asyncCandidates = emptyList()
    asyncCloudLoading = false
    asyncLlmLoading = false
}

internal fun NeximeInputMethodService.updateAsyncCandidatesForSource(
    incoming: List<RichCandidate>,
    isLlm: Boolean
) {
    if (isLlm) {
        latestAsyncLlmCandidates = incoming
    } else {
        latestAsyncCloudCandidates = incoming
    }
    val row1Top = if (rawInput.isNotEmpty()) {
        candidates.take(1).filter { it.source != "raw_fallback" }.mapTo(HashSet()) { it.text }
    } else {
        emptySet()
    }
    asyncCandidates = stabilizeAsyncCandidates(
        existingVisible = asyncCandidates,
        cloudList = latestAsyncCloudCandidates,
        llmList = latestAsyncLlmCandidates,
        maxItems = 12,
        primaryTopTexts = row1Top
    )
}

internal fun NeximeInputMethodService.publishComposingAsyncCandidates(
    gen: Long,
    rawSnapshot: String,
    incoming: List<RichCandidate>,
    isLlm: Boolean
) {
    val publish: (List<RichCandidate>?, Int?) -> Unit = { result, _ ->
        if (composeGenCounter.get() == gen && twoRowCandidateMode) {
            updateAsyncCandidatesForSource(result ?: incoming, isLlm)
        }
    }
    if (!interceptCandidateResultForTest(CandidateStage.ASYNC_ROW, rawSnapshot, publish)) {
        publish(null, null)
    }
}

internal fun NeximeInputMethodService.applyFocusedSyllableOrdering(
    cands: List<RichCandidate>,
    spans: List<SyllableSpan>,
    focusedRawEnd: Int = focusedSyllableRawEnd
): List<RichCandidate> {
    if (isT9Active) {
        return rankT9Suggestions(cands) { typed -> orderFocusedTypedCandidates(typed, spans, focusedRawEnd) }
    }
    return orderFocusedTypedCandidates(cands, spans, focusedRawEnd)
}

private fun orderFocusedTypedCandidates(
    cands: List<RichCandidate>,
    spans: List<SyllableSpan>,
    focusedRawEnd: Int
): List<RichCandidate> {
    val focusedOrder = if (focusedRawEnd > 0 && spans.size > 1) {
        val targetSpanCount = spans.count { it.rawEnd <= focusedRawEnd }.coerceAtLeast(1)
        val (focused, rest) = cands.partition { it.prefixSyllableCount(spans.size) == targetSpanCount }
        if (focused.isNotEmpty()) focused + rest else cands
    } else cands
    return prioritizeCompleteChineseCandidates(focusedOrder, spans.size)
}

internal fun NeximeInputMethodService.triggerClausePunctLlmContinuationIfEligible(punct: String) {
    if (overlayPanel != NeximeOverlayPanel.NONE || rawInput.isNotEmpty() || !canUseLlmNextWord()) return
    if (
        punct == "，" ||
        punct == "," ||
        punct == "：" ||
        punct == ":" ||
        punct == "、" ||
        punct == "；" ||
        punct == ";"
    ) {
        val ctx = resolveEffectiveContext()
        if (ctx.trim().length >= 2) {
            val nwGen = nextWordGenCounter.incrementAndGet()
            scheduleLlmNextWordSuggestions(nwGen = nwGen, surroundingContext = ctx, isEnglish = englishMode)
        }
    }
}

internal fun NeximeInputMethodService.dismissNextWordPredictions() {
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    nextWordGenCounter.incrementAndGet()
    if (rawInput.isEmpty()) {
        clearAsyncCandidatesState()
    }
    if (showingNextWordPredictions || (rawInput.isEmpty() && candidates.isNotEmpty())) {
        showingNextWordPredictions = false
        if (rawInput.isEmpty()) {
            candidates = emptyList()
            highlightedIndex = 0
            moreCandidatesExpanded = false
            singleCharFilter = false
            singleCharToneFilter = 0
            candidateLengthFilter = 0
        }
    }
}

internal fun NeximeInputMethodService.injectUserShortcuts(
    raw: String,
    existing: List<RichCandidate>,
    totalSpans: Int,
    privacyHardened: Boolean = isPrivacyHardened,
    isEnglish: Boolean = englishMode,
    userDictRef: AndroidUserDict? = if (isUserDictInitialized) userDict else null,
    t9Mode: Boolean = false,
    exactOnly: Boolean = false
): List<RichCandidate> {
    if (privacyHardened || userDictRef == null || raw.isEmpty()) return existing
    val rawShortcuts = if (t9Mode) {
        userDictRef.queryShortcutsForT9(raw)
    } else {
        userDictRef.queryShortcuts(raw)
    }
    if (rawShortcuts.isEmpty()) return existing
    return partitionAndInjectUserShortcuts(
        raw = raw,
        shortcuts = rawShortcuts,
        existing = existing,
        totalSpans = totalSpans,
        isEnglish = isEnglish,
        t9Mode = t9Mode,
        exactOnly = exactOnly
    )
}

internal fun NeximeInputMethodService.filterBlockedCandidates(
    list: List<RichCandidate>,
    userDictRef: AndroidUserDict? = if (isUserDictInitialized) userDict else null
): List<RichCandidate> {
    if (list.isEmpty()) return list
    val tradMode = traditionalChinese
    val out = ArrayList<RichCandidate>(list.size)
    val seenNormKey = HashSet<String>(list.size * 2)
    for (rawCand in list) {
        val cand = ChineseScriptConverter.normalizeCandidate(rawCand, tradMode)
        val allowed = userDictRef == null ||
            cand.source == "raw_fallback" ||
            cand.source == "en_raw" ||
            cand.source == "user_shortcut" ||
            cand.source == "user_shortcut_prefix" ||
            cand.source.startsWith("plugin") ||
            !userDictRef.isBlocked(cand.text)
        if (!allowed) continue
        val dedupKey = if (cand.action != null) {
            "${cand.text}\u0000${cand.consumedSyllables ?: -1}\u0000${cand.action.commitText}"
        } else {
            "${cand.text}\u0000${cand.consumedSyllables ?: -1}"
        }
        if (seenNormKey.add(dedupKey)) {
            out.add(cand)
        }
    }
    return out
}

internal fun NeximeInputMethodService.scheduleEnglishNextWordPredictions(prevWord: String, limit: Int = 16) {
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    clearAsyncCandidatesState()
    val nwGen = nextWordGenCounter.incrementAndGet()
    if (prevWord.isEmpty() || englishLetterMode || isPrivacyHardened || noSuggestionsFlag || !isWubiAndEnglishInitialized) {
        if (rawInput.isEmpty()) {
            candidates = emptyList()
            showingNextWordPredictions = false
            highlightedIndex = 0
        }
        return
    }
    val wubiEnRef = wubiAndEnglish
    val userDictRef = if (isUserDictInitialized) userDict else null
    val surroundingCtx = resolveEffectiveContext().ifBlank { prevWord }
    nextWordQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        val bigramLookup: ((String) -> List<Pair<String, Int>>)? = if (userDictRef != null) {
            { prev -> userDictRef.queryEnglishNextWords(prev) }
        } else {
            null
        }
        val raw = runCatching {
            wubiEnRef.predictNextEnglishWords(
                prevWord = prevWord,
                limit = limit,
                userBigramLookup = bigramLookup,
                recentContext = surroundingCtx
            )
        }.getOrDefault(emptyList())
        val nextEn = filterBlockedCandidates(raw, userDictRef)
        withContext(Dispatchers.Main.immediate) {
            if (nextWordGenCounter.get() != nwGen || rawInput.isNotEmpty() || !englishMode) return@withContext
            val existingLlm = if (showingNextWordPredictions) {
                candidates.filter { it.source == "llm_next" }
            } else {
                emptyList()
            }
            val existingCloud = if (showingNextWordPredictions) {
                candidates.filter { it.source == "cloud_assoc" }
            } else {
                emptyList()
            }
            val merged = if (existingLlm.isEmpty() && existingCloud.isEmpty()) {
                nextEn
            } else {
                val seen = HashSet<String>(nextEn.size + existingLlm.size + existingCloud.size)
                val out = ArrayList<RichCandidate>(nextEn.size + existingLlm.size + existingCloud.size)
                val topLocalCount = nextEn.size.coerceAtMost(3)
                for (i in 0 until topLocalCount) {
                    if (seen.add(nextEn[i].text.lowercase(Locale.ROOT))) {
                        out.add(nextEn[i])
                    }
                }
                existingLlm.forEach { if (seen.add(it.text.lowercase(Locale.ROOT))) out.add(it) }
                for (i in topLocalCount until nextEn.size) {
                    if (seen.add(nextEn[i].text.lowercase(Locale.ROOT))) out.add(nextEn[i])
                }
                existingCloud.forEach { if (seen.add(it.text.lowercase(Locale.ROOT))) out.add(it) }
                out
            }
            candidates = merged
            showingNextWordPredictions = merged.isNotEmpty()
            highlightedIndex = 0
        }
    }
    if (prevWord.length in 2..20) {
        scheduleCloudNextWordAssociations(nwGen = nwGen, prevWord = prevWord, isEnglish = true)
    }
    if (canUseLlmNextWord() && surroundingCtx.trim().length >= 2) {
        scheduleLlmNextWordSuggestions(nwGen = nwGen, surroundingContext = surroundingCtx, isEnglish = true)
    }
}

internal fun NeximeInputMethodService.scheduleChineseNextWordPredictions(lastWord: String, recentContext: String, limit: Int = 18) {
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    clearAsyncCandidatesState()
    val nwGen = nextWordGenCounter.incrementAndGet()
    if (lastWord.isEmpty() || englishMode || isPrivacyHardened || noSuggestionsFlag || !isAutocorrectAndNextWordInitialized) {
        return
    }
    val autoRef = autocorrectAndNextWord
    val userDictRef = if (isUserDictInitialized) userDict else null
    nextWordQueryJob = mainScope.launch(lexiconQueryDispatcher) {
        val raw = runCatching {
            autoRef.predictNextWords(
                recentContext = recentContext,
                lastCommittedWord = lastWord,
                limit = limit
            )
        }.getOrDefault(emptyList())
        val nextPreds = filterBlockedCandidates(raw, userDictRef)
        withContext(Dispatchers.Main.immediate) {
            if (nextWordGenCounter.get() != nwGen || rawInput.isNotEmpty() || englishMode) return@withContext
            val existingLlm = if (!twoRowCandidateMode && showingNextWordPredictions) {
                candidates.filter { it.source == "llm_next" }
            } else {
                emptyList()
            }
            val existingCloud = if (!twoRowCandidateMode && showingNextWordPredictions) {
                candidates.filter { it.source == "cloud_assoc" }
            } else {
                emptyList()
            }
            val merged = if (existingLlm.isEmpty() && existingCloud.isEmpty()) {
                nextPreds
            } else {
                val seen = HashSet<String>(nextPreds.size + existingLlm.size + existingCloud.size)
                val out = ArrayList<RichCandidate>(nextPreds.size + existingLlm.size + existingCloud.size)
                val topLocalCount = nextPreds.size.coerceAtMost(3)
                for (i in 0 until topLocalCount) {
                    if (seen.add(nextPreds[i].text)) {
                        out.add(nextPreds[i])
                    }
                }
                existingLlm.forEach { if (seen.add(it.text)) out.add(it) }
                for (i in topLocalCount until nextPreds.size) {
                    if (seen.add(nextPreds[i].text)) out.add(nextPreds[i])
                }
                existingCloud.forEach { if (seen.add(it.text)) out.add(it) }
                out
            }
            if (merged.isNotEmpty()) {
                candidates = merged
                highlightedIndex = 0
                showingNextWordPredictions = true
            }
        }
    }
    if (lastWord.length in 1..10 || isDigitHotwordKey(lastWord)) {
        scheduleCloudNextWordAssociations(nwGen = nwGen, prevWord = lastWord, isEnglish = false)
    }
    val surroundingCtx = recentContext.ifBlank { resolveEffectiveContext() }.ifBlank { lastWord }
    if (canUseLlmNextWord() && surroundingCtx.trim().length >= 2) {
        scheduleLlmNextWordSuggestions(nwGen = nwGen, surroundingContext = surroundingCtx, isEnglish = false)
    }
}

internal fun NeximeInputMethodService.scheduleCloudNextWordAssociations(
    nwGen: Long,
    prevWord: String,
    isEnglish: Boolean
) {
    cloudAssocJob?.cancel()
    cloudAssocJob = null
    val cleanPrev = prevWord.trim()
    val digitHot = isDigitHotwordKey(cleanPrev)
    val validLen = if (isEnglish) {
        cleanPrev.length in 2..20
    } else if (digitHot) {
        cleanPrev.length in 2..16
    } else {
        cleanPrev.length in 1..10
    }
    if (!validLen || !canUseCloudSuggestions()) return
    cloudSuggestionEngine.prefetchHotBoards(mainScope, applicationContext, cloudWifiOnly)

    val providerSnapshot = cloudProvider
    val wifiOnlySnapshot = cloudWifiOnly
    val userDictRef = if (isUserDictInitialized) userDict else null
    val appCtx = applicationContext
    val twoRowSnapshot = twoRowCandidateMode
    if (twoRowSnapshot) {
        asyncCloudLoading = true
    }

    cloudAssocJob = mainScope.launch {
        try {
            delay(90L)
            if (nextWordGenCounter.get() != nwGen ||
                rawInput.isNotEmpty() ||
                englishMode != isEnglish ||
                !canUseCloudSuggestions()
            ) {
                return@launch
            }
            val fetched = runCatching {
                val continuations = if (!isEnglish && isAutocorrectAndNextWordInitialized) {
                    withContext(lexiconQueryDispatcher) {
                        autocorrectAndNextWord.bundledAssociationContinuations(cleanPrev)
                    }
                } else {
                    emptyList()
                }
                cloudSuggestionEngine.fetchOnlineNextWordAssociations(
                    context = appCtx,
                    prevWord = cleanPrev,
                    isEnglish = isEnglish,
                    provider = providerSnapshot,
                    wifiOnly = wifiOnlySnapshot,
                    limit = 8,
                    localContinuations = continuations
                )
            }.getOrDefault(emptyList())
            if (fetched.isEmpty()) return@launch
            val filtered = withContext(lexiconQueryDispatcher) {
                filterBlockedCandidates(fetched, userDictRef)
            }
            if (filtered.isEmpty()) return@launch
            withContext(Dispatchers.Main.immediate) {
                if (nextWordGenCounter.get() != nwGen ||
                    rawInput.isNotEmpty() ||
                    englishMode != isEnglish ||
                    !canUseCloudSuggestions()
                ) {
                    return@withContext
                }
                if (twoRowCandidateMode) {
                    updateAsyncCandidatesForSource(filtered, isLlm = false)
                    if (!showingNextWordPredictions && filtered.isNotEmpty()) {
                        showingNextWordPredictions = true
                    }
                    return@withContext
                }
                val base = if (showingNextWordPredictions) candidates else emptyList()
                val seen = HashSet<String>(base.size + filtered.size)
                base.forEach {
                    seen.add(if (isEnglish) it.text.lowercase(Locale.ROOT) else it.text)
                }
                val uniqueCloud = filtered.filter {
                    val key = if (isEnglish) it.text.lowercase(Locale.ROOT) else it.text
                    seen.add(key)
                }
                if (uniqueCloud.isEmpty()) return@withContext
                candidates = base + uniqueCloud
                if (!showingNextWordPredictions) {
                    highlightedIndex = 0
                    showingNextWordPredictions = true
                }
            }
        } finally {
            if (twoRowSnapshot && nextWordGenCounter.get() == nwGen) {
                asyncCloudLoading = false
            }
        }
    }
}

internal fun NeximeInputMethodService.scheduleLlmNextWordSuggestions(
    nwGen: Long,
    surroundingContext: String,
    isEnglish: Boolean
) {
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    val cleanCtx = surroundingContext.trim()
    if (cleanCtx.length < 2 || !canUseLlmNextWord()) return

    val configSnapshot = LlmSuggestConfig(
        enabled = llmSuggestEnabled,
        baseUrl = llmSuggestBaseUrl,
        apiKey = llmSuggestApiKey,
        model = llmSuggestModel
    )
    val wifiOnlySnapshot = cloudWifiOnly
    val userDictRef = if (isUserDictInitialized) userDict else null
    val appCtx = applicationContext
    val twoRowSnapshot = twoRowCandidateMode
    if (twoRowSnapshot) {
        asyncLlmLoading = true
    }

    llmNextWordJob = mainScope.launch {
        try {
            delay(240L)
            if (nextWordGenCounter.get() != nwGen ||
                rawInput.isNotEmpty() ||
                englishMode != isEnglish ||
                !canUseLlmNextWord()
            ) {
                return@launch
            }
            val fetched = runCatching {
                llmNextWordEngine.fetchNextWordSuggestions(
                    context = appCtx,
                    config = configSnapshot,
                    surroundingContext = cleanCtx,
                    isEnglish = isEnglish,
                    wifiOnly = wifiOnlySnapshot,
                    limit = 6
                )
            }.getOrDefault(emptyList())
            if (fetched.isEmpty()) return@launch
            val filtered = withContext(lexiconQueryDispatcher) {
                filterBlockedCandidates(fetched, userDictRef)
            }
            if (filtered.isEmpty()) return@launch
            withContext(Dispatchers.Main.immediate) {
                if (nextWordGenCounter.get() != nwGen ||
                    rawInput.isNotEmpty() ||
                    englishMode != isEnglish ||
                    !canUseLlmNextWord()
                ) {
                    return@withContext
                }
                if (twoRowCandidateMode) {
                    updateAsyncCandidatesForSource(filtered, isLlm = true)
                    if (!showingNextWordPredictions && filtered.isNotEmpty()) {
                        showingNextWordPredictions = true
                    }
                    return@withContext
                }
                val current = if (showingNextWordPredictions) candidates else emptyList()
                val seen = HashSet<String>(current.size + filtered.size)
                current.forEach {
                    seen.add(if (isEnglish) it.text.lowercase(Locale.ROOT) else it.text)
                }
                val uniqueLlm = filtered.filter {
                    val key = if (isEnglish) it.text.lowercase(Locale.ROOT) else it.text
                    seen.add(key)
                }
                if (uniqueLlm.isEmpty()) return@withContext

                val insertIdx = current.size.coerceAtMost(3)
                val merged = ArrayList<RichCandidate>(current.size + uniqueLlm.size)
                merged.addAll(current.subList(0, insertIdx))
                merged.addAll(uniqueLlm)
                merged.addAll(current.subList(insertIdx, current.size))
                candidates = merged
                if (!showingNextWordPredictions) {
                    highlightedIndex = 0
                    showingNextWordPredictions = true
                }
            }
        } finally {
            if (twoRowSnapshot && nextWordGenCounter.get() == nwGen) {
                asyncLlmLoading = false
            }
        }
    }
}

internal fun NeximeInputMethodService.scheduleCloudPinyinIfEligible(
    gen: Long,
    expanded: ExpandedInput,
    rawSnapshot: String
) {
    cloudPinyinJob?.cancel()
    cloudPinyinJob = null
    val plan = planCloudPinyinQuery(
        rawInput = rawSnapshot,
        expandedCleanPinyin = expanded.cleanPinyin,
        expandedSyllables = expanded.syllables,
        schemaId = schemaId,
        privacyHardened = isPrivacyHardened,
        englishMode = englishMode,
        utilityMode = isInActiveUtilityToolMode(rawSnapshot),
        auxFilter = expanded.auxFilter,
        rawContainsApostrophe = rawSnapshot.contains('\''),
        isShuangpinSchema = !activeGlideUsesQuanpin &&
            ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
    ) ?: return
    if (!canUseCloudSuggestions()) return
    val publishCloud: (List<RichCandidate>) -> Unit = publish@{ filtered ->
        if (filtered.isEmpty()) return@publish
        if (composeGenCounter.get() != gen ||
            publishedComposeGen != gen ||
            awaitingCommitGen != 0L ||
            rawInput.isEmpty() ||
            !canUseCloudSuggestions()
        ) {
            return@publish
        }
        if (twoRowCandidateMode) {
            if (highlightedIndex == 0) {
                candidates = preemptHotwordOnPrimary(candidates, filtered)
            }
            publishComposingAsyncCandidates(gen, rawSnapshot, filtered, isLlm = false)
            return@publish
        }
        val current = preemptHotwordOnPrimary(candidates, filtered)
        val existingTexts = HashSet<String>(current.size + filtered.size)
        current.forEach { existingTexts.add(it.text) }
        val uniqueCloud = filtered.filter { existingTexts.add(it.text) }
        if (uniqueCloud.isEmpty() && current === candidates) return@publish

        val oldTop = candidates.firstOrNull()
        val promoted = current.firstOrNull()?.text != oldTop?.text
        val insertIdx = when {
            !promoted && (oldTop == null || oldTop.source == "raw_fallback") -> 0
            promoted && (oldTop == null || oldTop.source == "raw_fallback") ->
                1.coerceAtMost(current.size)
            else -> current.size.coerceAtMost(3)
        }

        val prevHighlightedText = current.getOrNull(highlightedIndex)?.text
        val merged = ArrayList<RichCandidate>(current.size + uniqueCloud.size)
        merged.addAll(current.subList(0, insertIdx))
        merged.addAll(uniqueCloud)
        merged.addAll(current.subList(insertIdx, current.size))

        val orderedMerged = applyFocusedSyllableOrdering(merged, expanded.spans)
        val nextHighlight = if (highlightedIndex == 0) {
            0
        } else if (prevHighlightedText != null) {
            orderedMerged.indexOfFirst { it.text == prevHighlightedText }.takeIf { it >= 0 }
                ?: highlightedIndex.coerceIn(0, orderedMerged.lastIndex)
        } else {
            highlightedIndex.coerceIn(0, orderedMerged.lastIndex)
        }
        candidates = orderedMerged
        highlightedIndex = nextHighlight
    }
    if (interceptCandidateResultForTest(CandidateStage.CLOUD_PINYIN, rawSnapshot) { result, _ ->
            publishCloud(result.orEmpty())
        }
    ) return
    cloudSuggestionEngine.prefetchHotBoards(mainScope, applicationContext, cloudWifiOnly)
    val cleanPinyin = plan.cleanPinyin
    val expectedSyllables = plan.syllables
    val queryWithDelim = plan.queryWithDelimiter
    val syllableCount = expectedSyllables.size
    val providerSnapshot = cloudProvider
    val wifiOnlySnapshot = cloudWifiOnly
    val fuzzyCfgSnapshot = fuzzyPinyinConfig
    val userDictRef = if (isUserDictInitialized) userDict else null
    val lexiconRef = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
    val verifier: ((String, List<String>) -> Boolean)? = if (lexiconRef != null) {
        { word, syls -> lexiconRef.verifyPhoneticMatch(word, syls, fuzzyCfgSnapshot) }
    } else {
        null
    }
    val appCtx = applicationContext
    val twoRowSnapshot = twoRowCandidateMode
    if (twoRowSnapshot) {
        asyncCloudLoading = true
    }

    cloudPinyinJob = mainScope.launch {
        try {
            delay(180L)
            if (composeGenCounter.get() != gen ||
                publishedComposeGen != gen ||
                awaitingCommitGen != 0L ||
                rawInput.isEmpty() ||
                !canUseCloudSuggestions()
            ) {
                return@launch
            }
            val homophoneWeights = HashMap<String, Int>(candidates.size)
            for (cand in candidates) {
                val score = cand.score.toInt()
                val prev = homophoneWeights[cand.text]
                if (prev == null || score > prev) homophoneWeights[cand.text] = score
            }
            val fetched = runCatching {
                cloudSuggestionEngine.fetchCloudPinyinCandidates(
                    context = appCtx,
                    cleanPinyin = cleanPinyin,
                    syllableCount = syllableCount,
                    provider = providerSnapshot,
                    wifiOnly = wifiOnlySnapshot,
                    limit = 5,
                    expectedSyllables = expectedSyllables,
                    queryPinyinWithDelimiter = queryWithDelim,
                    phoneticVerifier = verifier,
                    homophoneWeightOf = { homophoneWeights[it] ?: 0 }
                )
            }.getOrDefault(emptyList())
            if (fetched.isEmpty()) return@launch
            val filtered = withContext(lexiconQueryDispatcher) {
                filterBlockedCandidates(fetched, userDictRef)
            }
            if (filtered.isEmpty()) return@launch
            withContext(Dispatchers.Main.immediate) {
                publishCloud(filtered)
            }
        } finally {
            if (twoRowSnapshot && composeGenCounter.get() == gen) {
                asyncCloudLoading = false
            }
        }
    }
}
