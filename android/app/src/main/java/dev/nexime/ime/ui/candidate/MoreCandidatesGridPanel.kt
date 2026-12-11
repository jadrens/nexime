package dev.nexime.ime

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalConfiguration

/**
 * High-performance smooth-scrolling Expanded Candidate Grid (`more_candidates`):
 * - Slim icon-only header bar: Back/Collapse icon, compact candidate count pill, Single-Char icon filter, quick symbols
 * - Recycled `LazyColumn` grid supporting 500–800+ rare Hanzi smoothly at 60–120fps without lag/OOM
 * - Generous pill/cell spacing and 22.sp CJK typography so complex characters (`龘`, `靐`, `𰻞`) stay crisp
 * - Right 14% quick action rail: Page-Up scroll, Page-Down scroll, Repeatable Backspace, Action Enter
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NeximeMoreCandidatesPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val collapseCd = stringResource(R.string.cd_toolbar_collapse_candidates)
    val singleCharCd = stringResource(R.string.cd_toolbar_single_char_filter)
    val noCandidatesCd = stringResource(R.string.cd_no_candidates)
    val scrollUpCd = stringResource(R.string.cd_scroll_up)
    val scrollDownCd = stringResource(R.string.cd_scroll_down)
    val actionCd = remember(state.editorAction, context) {
        editorActionContentDescription(state.editorAction, context)
    }
    val showT9SyllableRail = state.schema.type == SchemaType.T9 &&
        !state.englishMode &&
        state.t9SidebarSyllables.isNotEmpty()
    val colsPerRow = if (showT9SyllableRail) 4 else 5
    val mergedOrigins = remember(state.candidates, state.asyncCandidates, state.twoRowCandidateMode) {
        if (!state.twoRowCandidateMode || state.asyncCandidates.isEmpty()) {
            state.candidates.mapIndexed { localIdx, c ->
                CandidateWithOrigin(candidate = c, isAsync = false, sourceIndex = localIdx)
            }
        } else {
            val seen = HashSet<String>(state.candidates.size + state.asyncCandidates.size)
            val out = ArrayList<CandidateWithOrigin>(state.candidates.size + state.asyncCandidates.size)
            state.asyncCandidates.forEachIndexed { asyncIdx, c ->
                if (seen.add(c.text)) {
                    out.add(CandidateWithOrigin(candidate = c, isAsync = true, sourceIndex = asyncIdx))
                }
            }
            state.candidates.forEachIndexed { localIdx, c ->
                if (seen.add(c.text)) {
                    out.add(CandidateWithOrigin(candidate = c, isAsync = false, sourceIndex = localIdx))
                }
            }
            out
        }
    }
    val hasMultiCharCandidates = remember(mergedOrigins) {
        mergedOrigins.any { item ->
            val lbl = item.candidate.displayText ?: item.candidate.text
            lbl.codePointCount(0, lbl.length) >= 2
        }
    }
    val showFilterRow = !state.englishMode &&
        state.rawInput.isNotEmpty() &&
        state.schema.type != SchemaType.WUBI &&
        (state.composingSpans.isNotEmpty() || state.schema.type == SchemaType.T9 || hasMultiCharCandidates)
    val showToneFilters = showFilterRow && (state.singleCharFilter || !hasMultiCharCandidates)
    val mergedExpandedCandidates = remember(mergedOrigins) {
        mergedOrigins.map { it.candidate }
    }
    val configuration = LocalConfiguration.current
    val packed = remember(
        uiResources,
        configuration,
        mergedOrigins,
        mergedExpandedCandidates,
        state.composingSpans,
        colsPerRow,
        state.singleCharFilter,
        state.singleCharToneFilter,
        state.candidateLengthFilter,
        showFilterRow,
        showToneFilters
    ) {
        packCandidateRows(
            candidates = mergedExpandedCandidates,
            singleCharOnly = state.singleCharFilter,
            singleCharToneFilter = if (showFilterRow) state.singleCharToneFilter else 0,
            candidateLengthFilter = if (showFilterRow) state.candidateLengthFilter else 0,
            useToneFilter = showToneFilters,
            colsPerRow = colsPerRow,
            origins = mergedOrigins,
            composingSpans = state.composingSpans,
            commentFor = { candidate -> candidate.resolveComment { id, args -> uiResources.getString(id, *args) } }
        )
    }
    val gridRows = packed.rows
    val listState = rememberLazyListState()

    LaunchedEffect(
        state.rawInput,
        state.singleCharFilter,
        state.singleCharToneFilter,
        state.candidateLengthFilter
    ) {
        listState.scrollToItem(0)
    }

    LaunchedEffect(state.highlightedIndex, gridRows, state.rawInput) {
        if (state.rawInput.isEmpty() || gridRows.isEmpty()) return@LaunchedEffect
        val targetRow = gridRows.indexOfFirst { row ->
            row.any { !it.isAsync && it.sourceIndex == state.highlightedIndex }
        }
        if (targetRow >= 0) {
            val isVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == targetRow }
            if (!isVisible) {
                listState.animateScrollToItem(targetRow)
            }
        }
    }

    val isCompact = bodyHeight < 176.dp
    val isUltraCompactRail = bodyHeight < 155.dp
    val headerHeight = if (isCompact) 28.dp else 30.dp
    val filterRowHeight = if (!showFilterRow) 0.dp else if (isCompact) 24.dp else 26.dp
    val cellHeight = ((bodyHeight - headerHeight - filterRowHeight - 8.dp) / 4f)
        .coerceIn(if (isUltraCompactRail) 32.dp else 38.dp, 50.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        // 1. Minimal Icon-Only Top Bar (Count pill + Single-char icon filter + quick punctuation + Top-Right Collapse Chevron)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(headerHeight)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Compact numeric count pill
            Box(
                modifier = Modifier
                    .height(24.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.modifierKeyBg)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = packed.filteredCount.toString(),
                    color = colors.keyHintLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            // Single-character filter toggle pill (icon + 1-char "单")
            Row(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (state.singleCharFilter) colors.modifierActiveBg else colors.modifierKeyBg
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = singleCharCd
                        selected = state.singleCharFilter
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleSingleCharFilter()
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.SingleCharFilter,
                    contentDescription = null,
                    tint = if (state.singleCharFilter) colors.modifierActiveContent else colors.keyLabel,
                    modifier = Modifier.size(13.5.dp)
                )
                Text(
                    text = stringResource(R.string.keyboard_1_char),
                    color = if (state.singleCharFilter) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            // Scrollable quick punctuation strip in remaining header space
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                MORE_PANEL_QUICK_SYMBOLS.forEach { sym ->
                    Box(
                        modifier = Modifier
                            .height(24.dp)
                            .widthIn(min = 26.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.modifierKeyBg.copy(alpha = 0.7f))
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                if (
                                    sym == "[" &&
                                    state.rawInput.isNotEmpty() &&
                                    !state.englishMode &&
                                    state.schema.type != SchemaType.WUBI
                                ) {
                                    callbacks.onPrimaryChar('[')
                                    if (state.moreCandidatesExpanded) {
                                        callbacks.onToggleMoreCandidates()
                                    }
                                } else {
                                    callbacks.onCommitSymbolText(sym)
                                }
                            }
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = sym,
                            color = colors.keyLabel,
                            fontSize = 12.5.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            // Top-Right Collapse `∧` icon pill (aligned directly below right-hand `⌄` expand target)
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = collapseCd
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleMoreCandidates()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.ChevronUp,
                    contentDescription = null,
                    tint = colors.pillKeyContent,
                    modifier = Modifier.size(17.dp)
                )
            }
        }

        // 1b. Phonetic Tone (`ˉ ˊ ˇ ˋ`) or Word-Length (`单字 / 2字 / 3字+`) Filter Strip
        // Restricted to Chinese phonetic composing only (hidden in English, Wubi, and Next-Word prediction)
        if (showFilterRow) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(filterRowHeight)
                    .padding(horizontal = 6.dp, vertical = 1.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (showToneFilters) {
                    MORE_PANEL_TONE_FILTERS.forEach { (toneVal, toneLabelRes) ->
                        val toneLabel = stringResource(toneLabelRes)
                        val active = state.singleCharToneFilter == toneVal
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = toneLabel
                                    selected = active
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSetSingleCharToneFilter(toneVal)
                                }
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = toneLabel,
                                color = if (active) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                } else {
                    MORE_PANEL_LENGTH_FILTERS.forEach { (lenVal, lenLabelRes) ->
                        val lenLabel = stringResource(lenLabelRes)
                        val active = state.candidateLengthFilter == lenVal
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = lenLabel
                                    selected = active
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSetCandidateLengthFilter(lenVal)
                                }
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = lenLabel,
                                color = if (active) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(colors.divider.copy(alpha = 0.65f))
        )

        // 2. Main Body: Optional 16% T9 Syllable Rail + Recycled LazyColumn Grid + 14% Right Action Rail
        val gridWeight = if (showT9SyllableRail) 0.70f else 0.86f
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (showT9SyllableRail) {
                val railItemH = if (isCompact) 30.dp else 36.dp
                LazyColumn(
                    modifier = Modifier
                        .weight(0.16f)
                        .fillMaxHeight()
                        .background(colors.modifierKeyBg.copy(alpha = 0.48f))
                        .padding(horizontal = 2.dp, vertical = 2.dp)
                ) {
                    items(state.t9SidebarSyllables) { opt ->
                        val isLocked = opt.isLocked
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(railItemH)
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (isLocked) colors.modifierActiveBg.copy(alpha = 0.24f) else Color.Transparent
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = opt.syllable
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onT9SyllableSelect(opt)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (isLocked) "✓${opt.syllable}" else opt.syllable,
                                color = if (isLocked) colors.candidateHighlightText else colors.keyLabel,
                                fontSize = if (isCompact) 12.sp else 13.sp,
                                fontWeight = if (isLocked) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth(0.72f)
                                    .height(0.5.dp)
                                    .background(colors.divider.copy(alpha = 0.45f))
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .fillMaxHeight()
                        .background(colors.divider.copy(alpha = 0.65f))
                )
            }

            if (gridRows.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(gridWeight)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.SingleCharFilter,
                        contentDescription = noCandidatesCd,
                        tint = colors.keyHintLabel.copy(alpha = 0.4f),
                        modifier = Modifier.size(30.dp)
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(gridWeight)
                        .fillMaxHeight()
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(
                        items = gridRows,
                        key = { rowIdx, rowItems ->
                            val first = rowItems.firstOrNull()
                            val firstKey = if (first != null) "${first.isAsync}_${first.sourceIndex}" else "$rowIdx"
                            "r_${rowIdx}_$firstKey"
                        }
                    ) { _, rowItems ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(cellHeight),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            var totalSpan = 0
                            rowItems.forEach { entry ->
                                val itemSpan = entry.colSpan.coerceIn(1, colsPerRow)
                                totalSpan += itemSpan
                                val isHighlighted = !entry.isAsync &&
                                    entry.sourceIndex == state.highlightedIndex &&
                                    state.rawInput.isNotEmpty()
                                val label = candidateDisplayLabel(entry.candidate)
                                val labelCpCount = label.codePointCount(0, label.length)
                                val swatch = parseColorHexOrNull(entry.candidate.rich?.colorHex)
                                val badgeColor = candidateSourceBadgeColor(entry.candidate, colors)

                                val fontSp = when {
                                    isUltraCompactRail && labelCpCount <= 1 -> 18.sp
                                    isUltraCompactRail -> 15.5.sp
                                    labelCpCount <= 1 -> 22.sp
                                    labelCpCount in 2..3 -> 18.5.sp
                                    labelCpCount == 4 -> 17.sp
                                    else -> 15.5.sp
                                }

                                Box(
                                    modifier = Modifier
                                        .weight(itemSpan.toFloat())
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(
                                            if (isHighlighted) {
                                                colors.candidateHighlightText.copy(alpha = 0.16f)
                                            } else {
                                                colors.letterKeyBg.copy(alpha = 0.78f)
                                            }
                                        )
                                        .border(
                                            width = if (isHighlighted) 1.dp else 0.5.dp,
                                            color = if (isHighlighted) {
                                                colors.candidateHighlightText.copy(alpha = 0.65f)
                                            } else {
                                                colors.divider.copy(alpha = 0.45f)
                                            },
                                            shape = RoundedCornerShape(9.dp)
                                        )
                                        .combinedClickable(
                                            onClick = {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                if (entry.isAsync) {
                                                    callbacks.onAsyncCandidateClick(entry.sourceIndex, entry.candidate)
                                                } else {
                                                    callbacks.onCandidateTap(entry.sourceIndex, entry.candidate)
                                                }
                                            },
                                            onLongClick = {
                                                callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                                if (entry.isAsync) {
                                                    callbacks.onAsyncCandidateLongPress(entry.sourceIndex, entry.candidate)
                                                } else {
                                                    callbacks.onCandidateLongPress(entry.sourceIndex, entry.candidate)
                                                }
                                            }
                                        )
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        if (swatch != null) {
                                            Box(
                                                modifier = Modifier
                                                    .size(10.dp)
                                                    .clip(RoundedCornerShape(2.dp))
                                                    .background(swatch)
                                                    .border(0.5.dp, colors.divider, RoundedCornerShape(2.dp))
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = label,
                                            color = if (isHighlighted) {
                                                colors.candidateHighlightText
                                            } else {
                                                colors.candidateText
                                            },
                                            fontSize = fontSp,
                                            fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        val compositionHint = if (entry.isAsync) null else
                                            candidateCompositionHint(entry.candidate, state.composingSpans)
                                        val isPillBadgeTag = compositionHint == null && isPillBadgeCandidateSource(entry.candidate.source) &&
                                            badgeColor != null
                                        val badgeTagText = compositionHint ?: candidateComment(entry.candidate).ifEmpty {
                                            if (entry.isAsync && isPillBadgeTag) {
                                                stringResource(if (entry.candidate.source.lowercase().startsWith("cloud")) R.string.keyboard_cloud else R.string.keyboard_ai_badge)
                                            } else {
                                                ""
                                            }
                                        }
                                        if (badgeTagText.isNotEmpty()) {
                                            Spacer(modifier = Modifier.width(2.dp))
                                            if (isPillBadgeTag && badgeColor != null) {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(3.5.dp))
                                                        .background(badgeColor.copy(alpha = 0.14f))
                                                        .padding(horizontal = 3.dp, vertical = 0.5.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(
                                                        text = badgeTagText,
                                                        color = badgeColor,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1
                                                    )
                                                }
                                            } else {
                                                Text(
                                                    text = badgeTagText,
                                                    color = colors.keyHintLabel,
                                                    fontSize = 9.5.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.widthIn(max = 48.dp)
                                                )
                                            }
                                        }
                                    }

                                    if (badgeColor != null) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomCenter)
                                                .padding(bottom = 3.dp)
                                                .width(12.dp)
                                                .height(2.dp)
                                                .clip(RoundedCornerShape(1.dp))
                                                .background(badgeColor.copy(alpha = 0.88f))
                                        )
                                    }
                                }
                            }

                            if (totalSpan in 1 until colsPerRow) {
                                Spacer(
                                    modifier = Modifier
                                        .weight((colsPerRow - totalSpan).toFloat())
                                        .fillMaxHeight()
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(colors.divider.copy(alpha = 0.65f))
            )

            // Right 14% Action Rail: Scroll-Up / Scroll-Down (hidden < 155.dp) / Repeatable Backspace / 重输 or Enter Pill
            val isT9ComposingReset = state.rawInput.isNotEmpty() &&
                state.schema.type == SchemaType.T9 &&
                !state.englishMode
            Column(
                modifier = Modifier
                    .weight(0.14f)
                    .fillMaxHeight()
                    .padding(vertical = 2.dp)
            ) {
                if (!isUltraCompactRail) {
                    val canScrollUp = listState.canScrollBackward
                    val canScrollDown = listState.canScrollForward

                    MoreRailIconButton(
                        icon = NeximeIcons.CaretUp,
                        contentDescription = scrollUpCd,
                        enabled = canScrollUp,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (canScrollUp) {
                                callbacks.onKeyPressHaptic()
                                val target = (listState.firstVisibleItemIndex - 4).coerceAtLeast(0)
                                scope.launch { listState.animateScrollToItem(target) }
                            }
                        }
                    )
                    MoreRailIconButton(
                        icon = NeximeIcons.CaretDown,
                        contentDescription = scrollDownCd,
                        enabled = canScrollDown,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (canScrollDown && gridRows.isNotEmpty()) {
                                callbacks.onKeyPressHaptic()
                                val target = (listState.firstVisibleItemIndex + 4).coerceAtMost(gridRows.lastIndex)
                                scope.launch { listState.animateScrollToItem(target) }
                            }
                        }
                    )
                }

                MoreRailRepeatableBackspaceButton(
                    callbacks = callbacks,
                    modifier = Modifier.weight(1f)
                )

                if (isT9ComposingReset) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 3.dp, vertical = 2.5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_retype)
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                                callbacks.onClearComposing()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_retype),
                            color = colors.pillKeyContent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 3.dp, vertical = 2.5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = actionCd
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                callbacks.onKeyHaptic(KeyHapticKind.RETURN)
                                callbacks.onEnterTap()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = editorActionIcon(state.editorAction),
                            contentDescription = null,
                            tint = colors.actionKeyContent,
                            modifier = Modifier.size(if (isUltraCompactRail) 17.dp else 19.dp)
                        )
                    }
                }
            }
        }
    }
}
