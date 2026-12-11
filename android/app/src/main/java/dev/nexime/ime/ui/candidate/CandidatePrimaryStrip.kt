package dev.nexime.ime

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalResources

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NeximeCandidateStrip(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    showLeadingToolbox: Boolean = false,
    onDismissPredictions: (() -> Unit)? = null,
    twoRowMode: Boolean = false,
    isCompact: Boolean = false
) {
    if (!twoRowMode) {
        NeximeCandidatePrimaryRow(
            state = state,
            callbacks = callbacks,
            showLeadingToolbox = showLeadingToolbox,
            onDismissPredictions = onDismissPredictions,
            isTwoRowPrimary = false,
            isCompact = isCompact,
            modifier = Modifier.fillMaxSize()
        )
        return
    }

    val colors = LocalNeximeColors.current
    val row1Height = if (isCompact) 31.dp else 37.dp
    val row2Height = if (isCompact) 29.dp else 34.dp

    Column(modifier = Modifier.fillMaxSize()) {
        // Row 1 (第一行 — 本来的拼读候选): reads ONLY state.candidates with fixed height -> zero horizontal/vertical jitter
        NeximeCandidatePrimaryRow(
            state = state,
            callbacks = callbacks,
            showLeadingToolbox = showLeadingToolbox,
            onDismissPredictions = onDismissPredictions,
            isTwoRowPrimary = true,
            isCompact = isCompact,
            modifier = Modifier
                .fillMaxWidth()
                .height(row1Height)
        )

        // 1.dp hairline divider between Row 1 (local) and Row 2 (async Cloud & LLM)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.divider.copy(alpha = 0.55f))
        )

        // Row 2 (第二行 — 异步云拼音 & LLM 候选): fixed height with zero layout jump
        NeximeAsyncCandidateRow(
            state = state,
            callbacks = callbacks,
            isCompact = isCompact,
            modifier = Modifier
                .fillMaxWidth()
                .height(row2Height)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NeximeCandidatePrimaryRow(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    showLeadingToolbox: Boolean,
    onDismissPredictions: (() -> Unit)?,
    isTwoRowPrimary: Boolean,
    isCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val listState = rememberLazyListState()
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val suggestion = if (isPrivacyBlocked) null else state.clipboardSuggestion
    val hasLeadingPasteChip = showLeadingToolbox && suggestion != null
    val leadingItemsOffset = if (hasLeadingPasteChip) 1 else 0
    val hideCd = stringResource(R.string.cd_key_hide_keyboard)
    val expandCd = stringResource(R.string.cd_toolbar_expand_candidates)
    val collapseCd = stringResource(R.string.cd_toolbar_collapse_candidates)
    val closeCd = stringResource(R.string.cd_panel_close)
    val restoreCd = stringResource(R.string.cd_toolbar_restore)
    val pasteImageCd = stringResource(R.string.cd_paste_image)
    val pasteTextCd = stringResource(R.string.cd_paste_text)
    val translateSwapCd = stringResource(R.string.cd_translate_swap)
    val translateCommitCd = stringResource(R.string.cd_translate_commit)
    val fancyClearCd = stringResource(R.string.cd_fancy_text_clear)
    val undoLabel = state.undoChipLabel
    val showComposingTranslatePill = state.inlineTranslateActive &&
        !isPrivacyBlocked &&
        state.rawInput.isNotEmpty()
    val leadChipHeight = when {
        isTwoRowPrimary && isCompact -> 21.dp
        isTwoRowPrimary -> 24.dp
        else -> 27.dp
    }
    val leadChipFontSp = if (isTwoRowPrimary) 10.sp else 11.sp

    LaunchedEffect(state.rawInput) {
        listState.scrollToItem(0)
    }

    LaunchedEffect(state.candidates) {
        if (state.rawInput.isEmpty() && listState.firstVisibleItemIndex != 0) {
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(state.highlightedIndex, state.candidates.size, state.rawInput) {
        if (state.rawInput.isEmpty() || state.candidates.isEmpty()) return@LaunchedEffect
        val targetIdx = state.highlightedIndex.coerceIn(0, state.candidates.lastIndex) + leadingItemsOffset
        val visible = listState.layoutInfo.visibleItemsInfo
        val isVisible = visible.any { it.index == targetIdx }
        if (targetIdx <= leadingItemsOffset) {
            if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                listState.animateScrollToItem(0)
            }
        } else if (!isVisible) {
            listState.animateScrollToItem((targetIdx - 1).coerceAtLeast(0))
        }
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!state.handwritingFullScreen &&
            (state.overlayPanel == NeximeOverlayPanel.NONE || state.overlayPanel == NeximeOverlayPanel.HANDWRITING)
        ) {
            resolveToolbarToolIds(state.toolbarOrder, state.hiddenToolbarTools).forEach { id ->
                if (id == "handwriting" || (id == "layout" && state.overlayPanel == NeximeOverlayPanel.NONE)) {
                    resolveToolbarToolVisual(id, state)?.let { spec ->
                        NeximeToolbarToolButton(spec, state, callbacks, buttonSize = leadChipHeight)
                    }
                }
            }
        }
        if (showLeadingToolbox) {
            NeximeToolboxCircleButton(
                active = state.overlayPanel == NeximeOverlayPanel.TOOLBOX,
                callbacks = callbacks,
                buttonSize = when {
                    isTwoRowPrimary && isCompact -> 24.dp
                    isTwoRowPrimary -> 28.dp
                    else -> 36.dp
                }
            )
            if (state.latexReturnChipVisible && state.inputMode == NeximeInputMode.NORMAL) {
                Box(
                    modifier = Modifier
                        .padding(end = 2.dp)
                        .height(leadChipHeight)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                        .border(0.75.dp, colors.candidateHighlightText.copy(alpha = 0.7f), RoundedCornerShape(50))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_return_to_latex_keyboard)
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                        }
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.keyboard_math),
                        color = colors.candidateHighlightText,
                        fontSize = leadChipFontSp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        if (state.fancyTextStyle != FancyTextStyle.OFF && state.rawInput.isNotEmpty()) {
            val fancyLabel = stringResource(state.fancyTextStyle.labelRes)
            Row(
                modifier = Modifier
                    .padding(start = 4.dp, end = 2.dp)
                    .height(leadChipHeight)
                    .clip(RoundedCornerShape(50))
                    .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                    .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.65f), RoundedCornerShape(50))
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = "$fancyClearCd $fancyLabel"
                    }
                    .combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onSelectFancyTextStyle(FancyTextStyle.OFF)
                        },
                        onLongClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.FANCY_TEXT)
                        }
                    )
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "✨$fancyLabel",
                    color = colors.candidateHighlightText,
                    fontSize = leadChipFontSp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        if (showComposingTranslatePill) {
            val hasTranslateError = !state.inlineTranslateErrorMessage.isNullOrBlank() &&
                !state.inlineTranslateLoading
            val hasTranslation = state.inlineTranslateResultText.isNotEmpty() &&
                !state.inlineTranslateLoading &&
                !hasTranslateError
            val errorTint = if (colors.isDark) Color(0xFFF2B8B5) else Color(0xFFB3261E)
            Row(
                modifier = Modifier
                    .padding(start = 5.dp, end = 2.dp)
                    .height(leadChipHeight)
                    .widthIn(max = 148.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        when {
                            hasTranslateError -> errorTint.copy(alpha = 0.14f)
                            hasTranslation -> colors.actionKeyBg.copy(alpha = 0.16f)
                            else -> colors.pillKeyBg
                        }
                    )
                    .border(
                        width = 0.75.dp,
                        color = when {
                            hasTranslateError -> errorTint.copy(alpha = 0.65f)
                            hasTranslation -> colors.candidateHighlightText.copy(alpha = 0.7f)
                            else -> colors.candidateHighlightText.copy(alpha = 0.45f)
                        },
                        shape = RoundedCornerShape(50)
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = when {
                            hasTranslateError -> uiResources.getString(R.string.keyboard_translation_failed_tap_to_retry)
                            hasTranslation -> "$translateCommitCd ${state.inlineTranslateResultText}"
                            else -> translateSwapCd
                        }
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        when {
                            hasTranslateError -> callbacks.onRetryInlineTranslation()
                            hasTranslation -> callbacks.onCommitInlineTranslation()
                            else -> callbacks.onCycleTranslateDirection()
                        }
                    }
                    .padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Translate,
                    contentDescription = null,
                    tint = if (hasTranslateError) errorTint else colors.candidateHighlightText,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = when {
                        state.inlineTranslateLoading -> stringResource(R.string.keyboard_translating)
                        hasTranslateError -> stringResource(R.string.keyboard_translation_failed_tap_to_retry)
                        state.inlineTranslateResultText.isNotEmpty() -> state.inlineTranslateResultText
                        else -> stringResource(state.inlineTranslateDirection.labelRes)
                    },
                    color = when {
                        hasTranslateError -> errorTint
                        hasTranslation -> colors.candidateHighlightText
                        else -> colors.pillKeyContent
                    },
                    fontSize = leadChipFontSp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (undoLabel != null) {
            Row(
                modifier = Modifier
                    .padding(start = if (showLeadingToolbox) 2.dp else 6.dp, end = 2.dp)
                    .height(28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .border(
                        width = 0.85.dp,
                        color = colors.candidateHighlightText.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(50)
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = "$restoreCd $undoLabel"
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onUndoChipTap()
                        }
                        .padding(start = 8.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.Restore,
                        contentDescription = null,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = undoLabel,
                        color = colors.pillKeyContent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = closeCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onUndoChipDismiss()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.headerIcon,
                        modifier = Modifier.size(11.5.dp)
                    )
                }
            }
        }

        LazyRow(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clipToBounds()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showLeadingToolbox && suggestion != null) {
                item(key = "cand_strip_clip_${suggestion.id}") {
                    val candStripThumb = if (suggestion.isImage) {
                        rememberClipboardThumbnail(suggestion.imagePath, targetPx = 112)
                    } else {
                        null
                    }
                    val smartOtp = state.smartClipEntities
                        .firstOrNull { it.kind == SmartClipEntityKind.OTP }
                        ?.value
                    val clipPreview = remember(suggestion.id, suggestion.text, suggestion.isImage, smartOtp) {
                        if (suggestion.isImage) {
                            ""
                        } else if (!smartOtp.isNullOrEmpty()) {
                            smartOtp
                        } else {
                            val clean = suggestion.text.replace(Regex("\\s+"), " ").trim()
                            val cpLen = clean.codePointCount(0, clean.length)
                            if (cpLen > 5) {
                                val endIdx = clean.offsetByCodePoints(0, 5)
                                "${clean.substring(0, endIdx)}…"
                            } else {
                                clean
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .height(leadChipHeight)
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.45f), RoundedCornerShape(50))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = if (suggestion.isImage) {
                                    suggestion.text.ifEmpty { pasteImageCd }
                                } else {
                                    "$pasteTextCd $clipPreview".trim()
                                }
                            }
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCommitClipboardClip(suggestion)
                            }
                            .padding(horizontal = if (suggestion.isImage) 4.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (suggestion.isImage) {
                            Box(
                                modifier = Modifier
                                    .size(if (isTwoRowPrimary) 18.dp else 20.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(colors.modifierKeyBg),
                                contentAlignment = Alignment.Center
                            ) {
                                if (candStripThumb != null) {
                                    Image(
                                        bitmap = candStripThumb,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        imageVector = NeximeIcons.ImagePhoto,
                                        contentDescription = null,
                                        tint = colors.pillKeyContent,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        } else {
                            Icon(
                                imageVector = NeximeIcons.PasteAction,
                                contentDescription = null,
                                tint = colors.candidateHighlightText,
                                modifier = Modifier.size(13.dp)
                            )
                            if (clipPreview.isNotEmpty()) {
                                Text(
                                    text = clipPreview,
                                    color = colors.pillKeyContent,
                                    fontSize = leadChipFontSp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            if (state.candidates.isEmpty() && state.rawInput.isNotEmpty()) {
                item(key = "raw_input_fallback") {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(horizontal = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = state.rawInput,
                            color = colors.candidateText,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            } else if (state.candidates.isEmpty() && state.asyncCandidates.isNotEmpty()) {
                if (isTwoRowPrimary) {
                    item(key = "async_row1_context_hint") {
                        Box(
                            modifier = Modifier
                                .height(leadChipHeight)
                                .clip(RoundedCornerShape(50))
                                .background(colors.modifierKeyBg.copy(alpha = 0.72f))
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.keyboard_ai_continuations),
                                color = colors.keyHintLabel,
                                fontSize = leadChipFontSp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                } else {
                    itemsIndexed(
                        items = state.asyncCandidates,
                        key = { idx, cand -> "mirror_async_${idx}_${cand.text}" }
                    ) { idx, cand ->
                        val displayLabel = candidateDisplayLabel(cand)
                        Box(
                            modifier = Modifier
                                .padding(vertical = 4.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .combinedClickable(
                                    onClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onAsyncCandidateClick(idx, cand)
                                    },
                                    onLongClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        callbacks.onAsyncCandidateLongPress(idx, cand)
                                    }
                                )
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = displayLabel,
                                color = colors.candidateText,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Normal,
                                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                                maxLines = 1
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = state.candidates,
                    key = { index, cand -> "${index}_${cand.text}" }
                ) { index, cand ->
                    val isHighlighted = index == state.highlightedIndex && state.rawInput.isNotEmpty()
                    val highlightBg by animateColorAsState(
                        targetValue = if (isHighlighted) {
                            colors.candidateHighlightText.copy(alpha = 0.13f)
                        } else {
                            Color.Transparent
                        },
                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                        label = "candidateHighlightBg"
                    )
                    val highlightFg by animateColorAsState(
                        targetValue = if (isHighlighted) colors.candidateHighlightText else colors.candidateText,
                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                        label = "candidateHighlightFg"
                    )
                    val displayLabel = candidateDisplayLabel(cand)
                    val labelCpCount = displayLabel.codePointCount(0, displayLabel.length)
                    val swatchColor = parseColorHexOrNull(cand.rich?.colorHex)
                    val badgeColor = candidateSourceBadgeColor(cand, colors)
                    val compositionHint = candidateCompositionHint(cand, state.composingSpans)
                    val candidateComment = compositionHint ?: candidateComment(cand)

                    Row(
                        modifier = Modifier.fillMaxHeight(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(
                                    vertical = when {
                                        isTwoRowPrimary && isCompact -> 1.dp
                                        isTwoRowPrimary -> 2.dp
                                        else -> 4.dp
                                    }
                                )
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(highlightBg)
                                .combinedClickable(
                                    onClick = {
                                        callbacks.onKeyPressHaptic()
                                        callbacks.onCandidateTap(index, cand)
                                    },
                                    onLongClick = {
                                        callbacks.onKeyPressHaptic()
                                        callbacks.onCandidateLongPress(index, cand)
                                    }
                                )
                                .padding(horizontal = if (isTwoRowPrimary) 9.dp else 11.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (swatchColor != null) {
                                    Box(
                                        modifier = Modifier
                                            .size(11.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(swatchColor)
                                            .border(0.5.dp, colors.divider, RoundedCornerShape(3.dp))
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                }

                                val candFontSp = when {
                                    isTwoRowPrimary && isCompact -> if (labelCpCount == 1) 15.5.sp else 14.5.sp
                                    isTwoRowPrimary -> if (labelCpCount == 1) 17.5.sp else 16.5.sp
                                    state.englishMode || showLeadingToolbox -> 17.sp
                                    labelCpCount == 1 -> 21.sp
                                    else -> 19.5.sp
                                }

                                Text(
                                    text = displayLabel,
                                    color = highlightFg,
                                    fontSize = candFontSp,
                                    fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                                    maxLines = 1
                                )

                                if (candidateComment.isNotEmpty()) {
                                    Spacer(modifier = Modifier.width(3.dp))
                                    val isPillBadgeTag = compositionHint == null && isPillBadgeCandidateSource(cand.source) &&
                                        badgeColor != null
                                    if (isPillBadgeTag) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(badgeColor.copy(alpha = 0.14f))
                                                .padding(horizontal = 3.5.dp, vertical = 0.5.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = candidateComment,
                                                color = badgeColor,
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1
                                            )
                                        }
                                    } else {
                                        Text(
                                            text = candidateComment,
                                            color = colors.keyHintLabel,
                                            fontSize = 10.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 96.dp)
                                        )
                                    }
                                }
                            }

                            if (badgeColor != null) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 2.dp)
                                        .width(12.dp)
                                        .height(2.dp)
                                        .clip(RoundedCornerShape(1.dp))
                                        .background(badgeColor.copy(alpha = 0.88f))
                                )
                            }
                        }

                        if (index < state.candidates.lastIndex) {
                            Box(
                                modifier = Modifier
                                    .width(0.5.dp)
                                    .height(14.dp)
                                    .background(colors.divider.copy(alpha = 0.45f))
                            )
                        }
                    }
                }
            }
        }

        if (onDismissPredictions != null) {
            Box(
                modifier = Modifier
                    .size(
                        when {
                            isTwoRowPrimary && isCompact -> 22.dp
                            isTwoRowPrimary -> 26.dp
                            else -> 28.dp
                        }
                    )
                    .clip(CircleShape)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = closeCd
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        onDismissPredictions()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.CloseX,
                    contentDescription = null,
                    tint = colors.headerIcon,
                    modifier = Modifier.size(if (isTwoRowPrimary && isCompact) 12.dp else 14.dp)
                )
            }
        }

        // 1.dp x 18.dp vertical separator + expand/collapse chevron button
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(if (isTwoRowPrimary && isCompact) 14.dp else 18.dp)
                .background(colors.divider)
        )

        val handwritingCandidates = state.candidates.firstOrNull()?.source == "handwriting"
        val hasCandidates = !handwritingCandidates && (state.candidates.isNotEmpty() ||
            state.asyncCandidates.isNotEmpty() ||
            state.moreCandidatesExpanded)
        val morePanelVisibleBelow = state.moreCandidatesExpanded &&
            (state.candidates.isNotEmpty() || state.asyncCandidates.isNotEmpty()) &&
            state.overlayPanel != NeximeOverlayPanel.RESIZE
        val trailingCd = when {
            !hasCandidates -> hideCd
            morePanelVisibleBelow -> stringResource(R.string.keyboard_collapse_suggestions)
            state.moreCandidatesExpanded -> collapseCd
            else -> expandCd
        }
        Box(
            modifier = Modifier
                .width(if (showLeadingToolbox) 38.dp else 44.dp)
                .fillMaxHeight()
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = trailingCd
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    if (hasCandidates) {
                        callbacks.onToggleMoreCandidates()
                    } else {
                        callbacks.onHideKeyboard()
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = when {
                    !hasCandidates -> NeximeIcons.KeyboardHide
                    state.moreCandidatesExpanded -> NeximeIcons.ChevronUp
                    else -> NeximeIcons.ChevronDown
                },
                contentDescription = null,
                tint = colors.headerIcon,
                modifier = Modifier.size(
                    when {
                        isTwoRowPrimary && isCompact -> 17.dp
                        isTwoRowPrimary -> 18.dp
                        else -> 20.dp
                    }
                )
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NeximeAsyncCandidateRow(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    isCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val asyncListState = rememberLazyListState()
    val loadingLabel = stringResource(R.string.keyboard_fetching_suggestions)
    val idleLabel = if (BuildConfig.OFFLINE) {
        stringResource(R.string.keyboard_no_local_ai_suggestions)
    } else {
        stringResource(R.string.keyboard_no_cloud_or_ai_suggestions)
    }

    LaunchedEffect(state.rawInput, state.showingNextWordPredictions) {
        asyncListState.scrollToItem(0)
    }

    Row(
        modifier = modifier.padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // Leading subtle pill badge identifying Row 2 as async Cloud / AI suggestions
        Box(
            modifier = Modifier
                .height(if (isCompact) 20.dp else 22.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                .border(0.6.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(50))
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(if (BuildConfig.OFFLINE) R.string.keyboard_ai_badge else R.string.keyboard_cloud_ai),
                color = colors.keyHintLabel,
                fontSize = if (isCompact) 9.5.sp else 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        if (state.asyncCandidates.isNotEmpty()) {
            LazyRow(
                state = asyncListState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clipToBounds(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                itemsIndexed(
                    items = state.asyncCandidates,
                    key = { idx, cand -> "async_${idx}_${cand.source}_${cand.text}" }
                ) { idx, cand ->
                    val src = cand.source.lowercase()
                    val isAi = src == "neural" ||
                        src.startsWith("llm") ||
                        src.contains("qwen") ||
                        src.contains("daemon")
                    val isCloud = src.startsWith("cloud")
                    val badgeText = when {
                        isAi -> "AI"
                        isCloud -> stringResource(R.string.keyboard_cloud)
                        else -> "AI"
                    }
                    val badgeTint = when {
                        isAi -> if (colors.isDark) Color(0xFF818CF8) else Color(0xFF6366F1)
                        isCloud -> if (colors.isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
                        else -> colors.candidateHighlightText
                    }
                    val displayLabel = candidateDisplayLabel(cand)

                    Row(
                        modifier = Modifier
                            .height(if (isCompact) 22.dp else 25.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(badgeTint.copy(alpha = 0.10f))
                            .border(0.6.dp, badgeTint.copy(alpha = 0.35f), RoundedCornerShape(7.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "$badgeText ${cand.text}"
                            }
                            .combinedClickable(
                                onClick = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onAsyncCandidateClick(idx, cand)
                                },
                                onLongClick = {
                                    callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                    callbacks.onAsyncCandidateLongPress(idx, cand)
                                }
                            )
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(badgeTint.copy(alpha = 0.18f))
                                .padding(horizontal = 3.5.dp, vertical = 0.5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = badgeText,
                                color = badgeTint,
                                fontSize = if (isCompact) 8.5.sp else 9.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                        Text(
                            text = displayLabel,
                            color = colors.candidateText,
                            fontSize = if (isCompact) 13.sp else 14.sp,
                            fontWeight = FontWeight.Medium,
                            style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                            maxLines = 1
                        )
                    }
                }
            }
        } else {
            val isLoading = state.asyncCloudLoading || state.asyncLlmLoading
            val statusText = if (isLoading) loadingLabel else idleLabel
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 2.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = statusText,
                    color = colors.candidateText,
                    fontSize = if (isCompact) 10.5.sp else 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
