package dev.nexime.ime

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val MORE_PANEL_QUICK_SYMBOLS = listOf(
    "？", "！", "……", "～", "：", "；", "[", "@", "/", "%"
)

internal val EMOJI_SEARCH_QUICK_TAGS = listOf(
    "笑", "心", "赞", "哭", "火", "猫", "狗", "吃", "手", "ok", "love"
)

internal val EMOJI_MINI_KB_ROW_1 = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
internal val EMOJI_MINI_KB_ROW_2 = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
internal val EMOJI_MINI_KB_ROW_3 = listOf("z", "x", "c", "v", "b", "n", "m")

internal fun renderEmojiCompatText(emoji: String): String = emoji

internal val BOTTOM_SPACING_PRESETS = listOf(0, 16, 32, 48)

internal val MORE_PANEL_TONE_FILTERS = listOf(
    0 to R.string.keyboard_all,
    1 to R.string.keyboard_first_tone,
    2 to R.string.keyboard_second_tone,
    3 to R.string.keyboard_third_tone,
    4 to R.string.keyboard_fourth_tone
)

internal val MORE_PANEL_LENGTH_FILTERS = listOf(
    0 to R.string.keyboard_all,
    1 to R.string.keyboard_one_character,
    2 to R.string.keyboard_two_characters,
    3 to R.string.keyboard_3_characters
)

internal data class IndexedGridCandidate(
    val originalIndex: Int,
    val candidate: RichCandidate,
    val colSpan: Int,
    val isAsync: Boolean = false,
    val sourceIndex: Int = originalIndex
)

internal data class CandidateWithOrigin(
    val candidate: RichCandidate,
    val isAsync: Boolean = false,
    val sourceIndex: Int
)

internal fun isPillBadgeCandidateSource(source: String): Boolean {
    val src = source.lowercase()
    return src == "cloud_pinyin" ||
        src == "cloud_assoc" ||
        src.startsWith("llm") ||
        src == "neural"
}

internal fun parseColorHexOrNull(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    val cleaned = hex.trim().removePrefix("#")
    return runCatching {
        when (cleaned.length) {
            6 -> Color((0xFF000000L or cleaned.toLong(16)).toInt())
            8 -> Color(cleaned.toLong(16).toInt())
            else -> null
        }
    }.getOrNull()
}

internal fun candidateSourceBadgeColor(cand: RichCandidate, colors: NeximeColorPalette): Color? {
    val src = cand.source.lowercase()
    return when {
        src.contains("user") -> {
            if (colors.isDark) Color(0xFF34D399) else Color(0xFF10B981)
        }
        src == "cloud_pinyin" || src == "cloud_assoc" -> {
            if (colors.isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        }
        src.startsWith("llm") || src.contains("qwen") || src.contains("daemon") || src.contains("neural") -> {
            if (colors.isDark) Color(0xFF818CF8) else Color(0xFF6366F1)
        }
        else -> null
    }
}

internal fun fingerScreenX(localX: Float, view: View, coords: LayoutCoordinates?): Float {
    val loc = IntArray(2)
    view.getLocationOnScreen(loc)
    val inRootX = coords?.takeIf { it.isAttached }?.positionInRoot()?.x ?: 0f
    return loc[0] + inRootX + localX
}

internal fun fingerScreenY(localY: Float, view: View, coords: LayoutCoordinates?): Float {
    val loc = IntArray(2)
    view.getLocationOnScreen(loc)
    val inRootY = coords?.takeIf { it.isAttached }?.positionInRoot()?.y ?: 0f
    return loc[1] + inRootY + localY
}

internal data class PackedCandidateGrid(
    val rows: List<List<IndexedGridCandidate>>,
    val filteredCount: Int
)

@Composable
internal fun candidateCompositionHint(candidate: RichCandidate, spans: List<SyllableSpan>): String? {
    if (candidate.source == "sentence_segmented") return stringResource(R.string.keyboard_includes_original_input)
    val consumed = candidate.prefixSyllableCount(spans.size) ?: return null
    val remaining = spans.drop(consumed).joinToString(" ") { it.syllable }
    return stringResource(R.string.keyboard_segmented_1_s, remaining)
}

@Composable
internal fun candidateComment(candidate: RichCandidate): String =
    candidate.caption?.let { stringResource(it.resourceId, *it.args.toTypedArray()) } ?: candidate.comment

@Composable
internal fun candidateDisplayLabel(candidate: RichCandidate): String =
    candidate.displayCaption?.let { stringResource(it.resourceId, *it.args.toTypedArray()) }
        ?: candidate.displayText ?: candidate.text

internal fun packCandidateRows(
    candidates: List<RichCandidate>,
    singleCharOnly: Boolean,
    singleCharToneFilter: Int = 0,
    candidateLengthFilter: Int = 0,
    useToneFilter: Boolean = singleCharOnly,
    colsPerRow: Int = 5,
    origins: List<CandidateWithOrigin>? = null,
    composingSpans: List<SyllableSpan> = emptyList(),
    commentFor: (RichCandidate) -> String = RichCandidate::comment
): PackedCandidateGrid {
    val safeCols = colsPerRow.coerceAtLeast(1)
    val count = origins?.size ?: candidates.size
    val filtered = ArrayList<IndexedGridCandidate>(count)
    for (idx in 0 until count) {
        val origin = origins?.get(idx)
        val cand = origin?.candidate ?: candidates[idx]
        val isAsync = origin?.isAsync ?: false
        val srcIdx = origin?.sourceIndex ?: idx
        val label = cand.displayText ?: cand.text
        val cpCount = label.codePointCount(0, label.length)
        if (singleCharOnly && cpCount != 1) continue
        if (useToneFilter) {
            if (singleCharToneFilter in 1..4) {
                val toneBit = 1 shl (singleCharToneFilter - 1)
                if ((cand.toneMask and toneBit) == 0) continue
            }
        } else {
            when (candidateLengthFilter) {
                1 -> if (cpCount != 1) continue
                2 -> if (cpCount != 2) continue
                3 -> if (cpCount < 3) continue
            }
        }
        val comment = commentFor(cand)
        val commentLen = comment.codePointCount(0, comment.length)
        val hasSwatch = !cand.rich?.colorHex.isNullOrBlank()
        val extraSpan = when {
            !isAsync && (cand.source == "sentence_segmented" || cand.prefixSyllableCount(composingSpans.size) != null) -> 1
            commentLen > 8 -> 2
            commentLen > 3 || (cpCount <= 1 && hasSwatch && commentLen > 0) -> 1
            else -> 0
        }
        val baseSpan = when {
            cpCount <= 1 -> 1
            cpCount in 2..3 -> 2
            cpCount in 4..5 -> 3
            cpCount in 6..7 -> 4
            else -> safeCols
        }
        val span = (baseSpan + extraSpan).coerceIn(1, safeCols)
        filtered.add(
            IndexedGridCandidate(
                originalIndex = idx,
                candidate = cand,
                colSpan = span,
                isAsync = isAsync,
                sourceIndex = srcIdx
            )
        )
    }

    if (filtered.isEmpty()) return PackedCandidateGrid(emptyList(), 0)

    val rows = ArrayList<List<IndexedGridCandidate>>((filtered.size / safeCols) + 2)
    var currentRow = ArrayList<IndexedGridCandidate>(safeCols)
    var usedCols = 0

    for (item in filtered) {
        if (usedCols + item.colSpan > safeCols && currentRow.isNotEmpty()) {
            rows.add(currentRow)
            currentRow = ArrayList(safeCols)
            usedCols = 0
        }
        currentRow.add(item)
        usedCols += item.colSpan
        if (usedCols >= safeCols) {
            rows.add(currentRow)
            currentRow = ArrayList(safeCols)
            usedCols = 0
        }
    }
    if (currentRow.isNotEmpty()) {
        rows.add(currentRow)
    }

    return PackedCandidateGrid(rows = rows, filteredCount = filtered.size)
}

/**
 * Interactive NexIME composing preedit strip:
 * - Tappable syllable chips (`span.syllable`) -> truncate/lock to that syllable via `onTruncateToSyllable(span.rawEnd)`
 * - Inter-syllable split tap & trailing `'` pill -> insert syllable split via `onInsertSyllableSplitAt(...)`
 * - Trailing `×` pill -> clear composing via `onClearComposing()`
 */
@Composable
fun NeximeComposingPreeditStrip(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks? = null,
    colors: NeximeColorPalette = LocalNeximeColors.current,
    modifier: Modifier = Modifier
) {
    val insertSplitCd = stringResource(R.string.cd_preedit_insert_split)
    val clearPreeditCd = stringResource(R.string.cd_preedit_clear)
    val preeditListState = rememberLazyListState()

    LaunchedEffect(state.composingSpans.size, state.rawInput) {
        if (state.composingSpans.isNotEmpty()) {
            preeditListState.scrollToItem(state.composingSpans.lastIndex)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(colors.headerBg)
            .padding(start = 6.dp, end = 6.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                .background(colors.composingPopupBg)
                .padding(start = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (state.composingSpans.isNotEmpty() && callbacks != null) {
                LazyRow(
                    state = preeditListState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clipToBounds(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    itemsIndexed(
                        items = state.composingSpans,
                        key = { idx, span -> "${idx}_${span.rawStart}_${span.rawEnd}_${span.syllable}" }
                    ) { idx, span ->
                        val isFocusedPrefix = state.focusedSyllableRawEnd > 0 &&
                            span.rawEnd <= state.focusedSyllableRawEnd
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .height(21.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(
                                        if (isFocusedPrefix) {
                                            colors.modifierActiveBg.copy(alpha = 0.28f)
                                        } else {
                                            colors.modifierKeyBg.copy(alpha = 0.65f)
                                        }
                                    )
                                    .then(
                                        if (isFocusedPrefix) {
                                            Modifier.border(
                                                0.75.dp,
                                                colors.candidateHighlightText.copy(alpha = 0.7f),
                                                RoundedCornerShape(5.dp)
                                            )
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = span.syllable
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onTruncateToSyllable(span.rawEnd)
                                    }
                                    .padding(horizontal = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = span.syllable,
                                    color = if (isFocusedPrefix) colors.candidateHighlightText else colors.keyLabel,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (isFocusedPrefix) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                            if (idx < state.composingSpans.lastIndex) {
                                Box(
                                    modifier = Modifier
                                        .size(width = 18.dp, height = 21.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = insertSplitCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onInsertSyllableSplitAt(span.rawEnd)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "'",
                                        color = colors.keyHintLabel,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = state.composingPreedit,
                    color = colors.keyLabel,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp)
                )
            }

            if (callbacks != null) {
                if (state.schema.type != SchemaType.WUBI) {
                    // Compact `'` syllable split pill
                    Box(
                        modifier = Modifier
                            .size(width = 22.dp, height = 20.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = insertSplitCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onInsertSyllableSplitAt(state.rawInput.length)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "'",
                            color = colors.pillKeyContent,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }

                // Compact `×` clear composing pill
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(colors.modifierKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = clearPreeditCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                            callbacks.onClearComposing()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.headerIcon,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

internal fun isTwoRowHeaderPersistent(state: NeximeUiState): Boolean =
    state.twoRowCandidateMode &&
        state.inputMode != NeximeInputMode.PASSWORD &&
        state.layer != NeximeLayer.DIGIT

internal fun computeEffectiveHeaderHeight(
    state: NeximeUiState,
    baseHeaderHeight: Dp,
    hasActiveInlineAutofill: Boolean = false
): Dp {
    val isCompactHeader = baseHeaderHeight < 42.dp
    return if (isTwoRowHeaderPersistent(state)) {
        if (isCompactHeader) 61.dp else 72.dp
    } else {
        baseHeaderHeight
    }
}

internal fun shouldUseTwoRowCandidateStrip(
    state: NeximeUiState,
    isComposingStrip: Boolean,
    isNextWordPredictionStrip: Boolean
): Boolean {
    if (!isTwoRowHeaderPersistent(state)) return false
    if (isComposingStrip || state.rawInput.isNotEmpty()) return true
    if (isNextWordPredictionStrip) {
        return state.showingNextWordPredictions ||
            state.candidates.isNotEmpty() ||
            state.asyncCandidates.isNotEmpty() ||
            state.asyncCloudLoading ||
            state.asyncLlmLoading
    }
    return false
}

/**
 * Minimalist icon-first `44.dp` header bar (stays at constant `72.dp` portrait / `61.dp` compact
 * landscape with zero vertical window jump whenever [isTwoRowHeaderPersistent] is active):
 * - Far-left Toolbox circle button (`NeximeIcons.AppsGrid`) whenever `state.rawInput.isEmpty()`
 * - Forget-word + `以词定字` inline bar on long-press candidate
 * - Inline Translator bar when active (strictly blocked in Incognito/Password)
 * - Android 11+ Inline Autofill suggestion strip (`state.inlineAutofillViews`)
 * - Undo / Restore suggestion chip & Smart Clipboard entity pills
 * - Incognito mode visual badge (`NeximeIcons.Incognito`)
 * - Dynamic toolbar slot count via [computeMaxVisibleToolbarSlots]
 */
@Composable
fun NeximeHeaderBar(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier,
    headerHeight: Dp = 44.dp,
    inlineAutofillViews: List<View> = emptyList(),
    selectedSymbolCategory: Int = 0,
    onOpenSymbolCategory: ((Int) -> Unit)? = null
) {
    val colors = LocalNeximeColors.current
    var predictionsDismissed by remember(
        state.candidates,
        state.asyncCandidates,
        state.rawInput,
        state.showingNextWordPredictions
    ) {
        mutableStateOf(false)
    }
    var autofillCollapsedToToolbar by remember(inlineAutofillViews) { mutableStateOf(false) }

    val persistentTwoRow = isTwoRowHeaderPersistent(state)
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val isComposingStrip = state.rawInput.isNotEmpty()
    val isHandwritingStrip = state.candidates.firstOrNull()?.source == "handwriting" &&
        (state.overlayPanel == NeximeOverlayPanel.NONE || state.overlayPanel == NeximeOverlayPanel.HANDWRITING)
    val showInlineTranslateBar = state.inlineTranslateActive &&
        !isPrivacyBlocked &&
        state.forgetConfirmWord == null &&
        !isComposingStrip
    val hasUndoChip = state.undoChipLabel != null
    val hasInlineAutofill = state.rawInput.isEmpty() &&
        inlineAutofillViews.isNotEmpty() &&
        state.overlayPanel == NeximeOverlayPanel.NONE
    val hasAsyncNextWord = persistentTwoRow &&
        (state.asyncCandidates.isNotEmpty() ||
            (state.showingNextWordPredictions && (state.asyncCloudLoading || state.asyncLlmLoading)))
    val isNextWordPredictionStrip = state.rawInput.isEmpty() &&
        (state.candidates.isNotEmpty() || hasAsyncNextWord) &&
        !predictionsDismissed &&
        (state.overlayPanel == NeximeOverlayPanel.NONE || state.moreCandidatesExpanded)
    val isSymbolCategoryStrip = state.rawInput.isEmpty() &&
        state.overlayPanel == NeximeOverlayPanel.NONE &&
        (state.layer == NeximeLayer.SYMBOL_1 || state.layer == NeximeLayer.SYMBOL_2)
    val isCompactHeader = headerHeight < 42.dp
    val showTwoRowComposing = isComposingStrip &&
        state.forgetConfirmWord == null &&
        shouldUseTwoRowCandidateStrip(state, isComposingStrip = true, isNextWordPredictionStrip = false)
    val showTwoRowNextWord = !isComposingStrip &&
        !showInlineTranslateBar &&
        !isSymbolCategoryStrip &&
        !(hasInlineAutofill && !autofillCollapsedToToolbar && !hasUndoChip) &&
        isNextWordPredictionStrip &&
        state.forgetConfirmWord == null &&
        shouldUseTwoRowCandidateStrip(state, isComposingStrip = false, isNextWordPredictionStrip = true)
    val effectiveHeaderHeight = computeEffectiveHeaderHeight(
        state = state,
        baseHeaderHeight = headerHeight,
        hasActiveInlineAutofill = hasInlineAutofill && !autofillCollapsedToToolbar && !hasUndoChip
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(effectiveHeaderHeight)
            .background(colors.headerBg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when {
            !isPrivacyBlocked && state.overlayPanel != NeximeOverlayPanel.VOICE &&
                state.voiceState.bufferedVoiceRetry -> {
                val failed = state.voiceState.status == VoiceStatus.ERROR
                Text(
                    text = if (failed) {
                        if (state.voiceState.rateLimited) stringResource(R.string.keyboard_too_many_voice_requests_tap_to_retry)
                        else stringResource(R.string.keyboard_1_s_tap_to_retry, state.voiceState.errorHint ?: stringResource(R.string.keyboard_recognition_failed))
                    } else state.voiceState.statusDetail,
                    color = colors.keyHintLabel,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                        .then(if (failed) Modifier.clickable(role = Role.Button) {
                            callbacks.onVoiceToggleListening()
                        } else Modifier)
                        .padding(vertical = 8.dp)
                )
            }
            state.overlayPanel == NeximeOverlayPanel.VOICE -> {
                NeximeVoiceHeaderBar(
                    state = state,
                    callbacks = callbacks,
                    onOpenVoiceSettings = {
                        callbacks.onOpenSettingsSection("voice_api")
                    }
                )
            }
            state.forgetConfirmWord != null -> {
                NeximeForgetConfirmBar(
                    word = state.forgetConfirmWord,
                    callbacks = callbacks
                )
            }
            isComposingStrip || isHandwritingStrip -> {
                NeximeCandidateStrip(
                    state = state,
                    callbacks = callbacks,
                    showLeadingToolbox = false,
                    onDismissPredictions = null,
                    twoRowMode = showTwoRowComposing,
                    isCompact = isCompactHeader
                )
            }
            showInlineTranslateBar -> {
                NeximeInlineTranslateBar(
                    state = state,
                    callbacks = callbacks
                )
            }
            isSymbolCategoryStrip -> {
                NeximeSymbolHeaderCategoryBar(
                    state = state,
                    selectedCategory = selectedSymbolCategory,
                    callbacks = callbacks,
                    onOpenSymbolCategory = onOpenSymbolCategory
                )
            }
            hasInlineAutofill && !autofillCollapsedToToolbar && !hasUndoChip -> {
                NeximeInlineAutofillStrip(
                    views = inlineAutofillViews,
                    isIncognito = state.isIncognito,
                    onShowToolbar = { autofillCollapsedToToolbar = true },
                    callbacks = callbacks
                )
            }
            isNextWordPredictionStrip -> {
                NeximeCandidateStrip(
                    state = state,
                    callbacks = callbacks,
                    showLeadingToolbox = true,
                    onDismissPredictions = {
                        predictionsDismissed = true
                        callbacks.onClearComposing()
                    },
                    twoRowMode = showTwoRowNextWord,
                    isCompact = isCompactHeader
                )
            }
            persistentTwoRow -> {
                NeximeTwoRowIdleHeader(
                    state = state,
                    callbacks = callbacks,
                    isCompact = isCompactHeader,
                    hasHiddenAutofill = hasInlineAutofill && (autofillCollapsedToToolbar || hasUndoChip),
                    onRestoreAutofill = { autofillCollapsedToToolbar = false }
                )
            }
            else -> {
                NeximeIdleToolbar(
                    state = state,
                    callbacks = callbacks,
                    hasHiddenAutofill = hasInlineAutofill && (autofillCollapsedToToolbar || hasUndoChip),
                    onRestoreAutofill = { autofillCollapsedToToolbar = false }
                )
            }
        }
    }
}
