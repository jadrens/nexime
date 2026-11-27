package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val MORE_PANEL_QUICK_SYMBOLS = listOf(
    "？", "！", "……", "～", "：", "；", "[", "@", "/", "%"
)

private data class IndexedGridCandidate(
    val originalIndex: Int,
    val candidate: RichCandidate,
    val colSpan: Int
)

private fun parseColorHexOrNull(hex: String?): Color? {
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

private fun isNeuralCandidate(cand: RichCandidate): Boolean {
    val src = cand.source.lowercase()
    return src.contains("qwen") || src.contains("daemon") || src.contains("neural")
}

private fun packCandidatePages(
    candidates: List<RichCandidate>,
    singleCharOnly: Boolean,
    colsPerRow: Int = 5,
    rowsPerPage: Int = 4
): List<List<List<IndexedGridCandidate>>> {
    val filtered = ArrayList<IndexedGridCandidate>(candidates.size)
    candidates.forEachIndexed { idx, cand ->
        val label = cand.displayText ?: cand.text
        val cpCount = label.codePointCount(0, label.length)
        if (singleCharOnly && cpCount != 1) return@forEachIndexed
        val span = when {
            cpCount <= 1 && cand.comment.length <= 3 -> 1
            cpCount in 2..3 -> 2
            cpCount in 4..5 -> 3
            else -> colsPerRow
        }
        filtered.add(IndexedGridCandidate(idx, cand, span))
    }

    if (filtered.isEmpty()) return listOf(emptyList())

    val rows = ArrayList<List<IndexedGridCandidate>>()
    var currentRow = ArrayList<IndexedGridCandidate>(colsPerRow)
    var usedCols = 0

    for (item in filtered) {
        if (usedCols + item.colSpan > colsPerRow && currentRow.isNotEmpty()) {
            rows.add(currentRow)
            currentRow = ArrayList(colsPerRow)
            usedCols = 0
        }
        currentRow.add(item)
        usedCols += item.colSpan
        if (usedCols >= colsPerRow) {
            rows.add(currentRow)
            currentRow = ArrayList(colsPerRow)
            usedCols = 0
        }
    }
    if (currentRow.isNotEmpty()) {
        rows.add(currentRow)
    }

    return rows.chunked(rowsPerPage)
}

/**
 * Gboard `res/oTq.xml` (`id/composing_text`) compact top-left composing preedit strip.
 * Displayed when `!state.inlineComposing && state.composingPreedit.isNotEmpty()`.
 */
@Composable
fun GboardComposingPreeditStrip(
    state: GboardUiState,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.headerBg)
            .padding(start = 6.dp, end = 6.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .height(26.dp)
                .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                .background(colors.composingPopupBg)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = state.composingPreedit,
                color = colors.keyLabel,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(13.dp)
                    .background(colors.candidateHighlightText)
            )
            if (state.neuralLatencyMs != null) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "· ${state.neuralLatencyMs}ms",
                    color = colors.keyHintLabel,
                    fontSize = 10.5.sp,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Gboard `44.dp` header bar (`res/_5v.xml`):
 * - Idle Toolbar (`AccessPointsBar` + schema pill + collapse chevron)
 * - Composing Candidate Strip (flat horizontal candidates without desktop `1..9` indices + expand/collapse chevron)
 */
@Composable
fun GboardHeaderBar(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val isIdle = state.candidates.isEmpty() && state.rawInput.isEmpty()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.headerBg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isIdle) {
            GboardIdleToolbar(state = state, callbacks = callbacks)
        } else {
            GboardCandidateStrip(state = state, callbacks = callbacks)
        }
    }
}

@Composable
private fun GboardIdleToolbar(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val colors = LocalGboardColors.current
    val chipLabel = if (state.englishMode) "En" else state.schema.shortName

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Far-left circular/pill language & schema chip
        Box(
            modifier = Modifier
                .padding(start = 8.dp, end = 4.dp)
                .height(34.dp)
                .widthIn(min = 34.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleLanguage()
                }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = chipLabel,
                color = colors.pillKeyContent,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        // Center evenly-spaced AccessPointsBar
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            HeaderAccessPointIconButton(
                icon = GboardIcons.SettingsGear,
                contentDescription = "Settings",
                active = false,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onOpenSettings()
                }
            )
            HeaderAccessPointTextToggle(
                label = "123",
                active = state.showNumberRow,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleNumberRow()
                }
            )
            HeaderAccessPointTextToggle(
                label = "双",
                active = state.showShuangpinHints,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleShuangpinHints()
                }
            )
            HeaderAccessPointIconButton(
                icon = GboardIcons.ThemePalette,
                contentDescription = "Theme",
                active = false,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onCycleThemeMode()
                }
            )
            HeaderAccessPointTextToggle(
                label = "/",
                active = false,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onTriggerAuxOrSlash()
                }
            )
        }

        // Far-right 45.dp collapse keyboard chevron
        Box(
            modifier = Modifier
                .width(45.dp)
                .fillMaxHeight()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyPressHaptic()
                    callbacks.onHideKeyboard()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = GboardIcons.ChevronDown,
                contentDescription = "Hide keyboard",
                tint = colors.headerIcon,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun HeaderAccessPointIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    val bg = if (active) colors.modifierActiveBg else Color.Transparent
    val tint = if (active) colors.modifierActiveContent else colors.headerIcon
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun HeaderAccessPointTextToggle(
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    val bg = if (active) colors.modifierActiveBg else Color.Transparent
    val contentColor = if (active) colors.modifierActiveContent else colors.headerIcon
    Box(
        modifier = Modifier
            .height(28.dp)
            .widthIn(min = 34.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = contentColor,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun GboardCandidateStrip(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val colors = LocalGboardColors.current
    val scrollState = rememberScrollState()
    val firstCandidateText = state.candidates.firstOrNull()?.text

    LaunchedEffect(state.rawInput, firstCandidateText) {
        scrollState.scrollTo(0)
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(scrollState)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.candidates.isEmpty() && state.rawInput.isNotEmpty()) {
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
            } else {
                state.candidates.forEachIndexed { index, cand ->
                    val isHighlighted = index == state.highlightedIndex
                    val displayLabel = cand.displayText ?: cand.text
                    val swatchColor = parseColorHexOrNull(cand.rich?.colorHex)
                    val isNeural = isNeuralCandidate(cand)

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCandidateTap(index, cand)
                            }
                            .padding(horizontal = 11.dp),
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

                            Text(
                                text = displayLabel,
                                color = if (isHighlighted) colors.candidateHighlightText else colors.candidateText,
                                fontSize = 20.sp,
                                fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1
                            )

                            if (cand.comment.isNotEmpty()) {
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = cand.comment,
                                    color = colors.keyHintLabel,
                                    fontSize = 11.sp,
                                    maxLines = 1
                                )
                            }
                        }

                        if (isNeural) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 4.dp)
                                    .width(12.dp)
                                    .height(2.dp)
                                    .clip(RoundedCornerShape(1.dp))
                                    .background(colors.candidateHighlightText.copy(alpha = 0.85f))
                            )
                        }
                    }
                }
            }
        }

        // 1.dp x 18.dp vertical separator + 45.dp chevron button
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(colors.divider)
        )

        val hasCandidates = state.candidates.isNotEmpty() || state.moreCandidatesExpanded
        Box(
            modifier = Modifier
                .width(45.dp)
                .fillMaxHeight()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyPressHaptic()
                    if (hasCandidates) {
                        callbacks.onToggleMoreCandidates()
                    } else {
                        callbacks.onHideKeyboard()
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (state.moreCandidatesExpanded) {
                    GboardIcons.ChevronUp
                } else {
                    GboardIcons.ChevronDown
                },
                contentDescription = if (state.moreCandidatesExpanded) {
                    "Hide more candidates"
                } else {
                    "More candidates"
                },
                tint = colors.headerIcon,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/**
 * Gboard `res/DdH.xml` (`more_candidates`) full-body 3-pane overlay (`15% + 70% + 15%`).
 */
@Composable
fun GboardMoreCandidatesPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val pages = remember(state.candidates, state.singleCharFilter) {
        packCandidatePages(
            candidates = state.candidates,
            singleCharOnly = state.singleCharFilter,
            colsPerRow = 5,
            rowsPerPage = 4
        )
    }

    var currentPage by remember(state.candidates, state.singleCharFilter) {
        mutableIntStateOf(0)
    }
    val safePage = currentPage.coerceIn(0, maxOf(0, pages.lastIndex))
    if (safePage != currentPage) {
        currentPage = safePage
    }

    val activePageRows = pages.getOrElse(safePage) { emptyList() }
    val quickSymbolItemHeight = (bodyHeight * 0.75f) / 4f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        // 1. Left 15% Punctuation & 单字 Filter Rail
        Column(
            modifier = Modifier
                .weight(0.15f)
                .fillMaxHeight()
        ) {
            LazyColumn(
                modifier = Modifier
                    .weight(0.75f)
                    .fillMaxWidth()
            ) {
                items(MORE_PANEL_QUICK_SYMBOLS) { sym ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(quickSymbolItemHeight)
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                if (sym == "[" && state.rawInput.isNotEmpty()) {
                                    callbacks.onPrimaryChar('[')
                                } else {
                                    callbacks.onCommitSymbolText(sym)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = sym,
                            color = colors.keyLabel,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(0.5.dp)
                                .background(colors.divider.copy(alpha = 0.6f))
                        )
                    }
                }
            }

            // Bottom 25% 单字 toggle button
            Box(
                modifier = Modifier
                    .weight(0.25f)
                    .fillMaxWidth()
                    .padding(horizontal = 3.dp, vertical = 3.5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        if (state.singleCharFilter) colors.modifierActiveBg else colors.modifierKeyBg
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyPressHaptic()
                        callbacks.onToggleSingleCharFilter()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "单字",
                    color = if (state.singleCharFilter) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        Box(
            modifier = Modifier
                .width(0.5.dp)
                .fillMaxHeight()
                .background(colors.divider)
        )

        // 2. Center 70% 4-Row Paged Candidate Grid
        Column(
            modifier = Modifier
                .weight(0.70f)
                .fillMaxHeight()
        ) {
            for (rowIdx in 0 until 4) {
                val rowItems = activePageRows.getOrNull(rowIdx).orEmpty()
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (rowItems.isEmpty()) {
                        Spacer(modifier = Modifier.fillMaxSize())
                    } else {
                        var totalSpan = 0
                        rowItems.forEachIndexed { colIdx, entry ->
                            totalSpan += entry.colSpan
                            val isHighlighted = entry.originalIndex == state.highlightedIndex
                            val label = entry.candidate.displayText ?: entry.candidate.text
                            val swatch = parseColorHexOrNull(entry.candidate.rich?.colorHex)

                            Box(
                                modifier = Modifier
                                    .weight(entry.colSpan.toFloat())
                                    .fillMaxHeight()
                                    .clickable {
                                        callbacks.onKeyPressHaptic()
                                        callbacks.onCandidateTap(entry.originalIndex, entry.candidate)
                                    }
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
                                        fontSize = if (label.length >= 5) 16.sp else 19.sp,
                                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (entry.candidate.comment.isNotEmpty()) {
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Text(
                                            text = entry.candidate.comment,
                                            color = colors.keyHintLabel,
                                            fontSize = 10.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }

                            if (colIdx < rowItems.lastIndex || totalSpan < 5) {
                                Box(
                                    modifier = Modifier
                                        .width(0.5.dp)
                                        .fillMaxHeight()
                                        .background(colors.divider)
                                )
                            }
                        }

                        if (totalSpan < 5) {
                            Spacer(
                                modifier = Modifier
                                    .weight((5 - totalSpan).toFloat())
                                    .fillMaxHeight()
                            )
                        }
                    }
                }

                if (rowIdx < 3) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.5.dp)
                            .background(colors.divider)
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .width(0.5.dp)
                .fillMaxHeight()
                .background(colors.divider)
        )

        // 3. Right 15% Action Rail (76.2% PageUp / PageDown / Backspace + 23.8% Enter Pill)
        Column(
            modifier = Modifier
                .weight(0.15f)
                .fillMaxHeight()
        ) {
            Column(
                modifier = Modifier
                    .weight(0.762f)
                    .fillMaxWidth()
            ) {
                val canPrev = safePage > 0
                val canNext = safePage < pages.lastIndex

                MoreRailIconButton(
                    icon = GboardIcons.CaretUp,
                    contentDescription = "Previous page",
                    enabled = canPrev,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (canPrev) {
                            callbacks.onKeyPressHaptic()
                            currentPage = (safePage - 1).coerceAtLeast(0)
                        }
                    }
                )
                MoreRailIconButton(
                    icon = GboardIcons.CaretDown,
                    contentDescription = "Next page",
                    enabled = canNext,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (canNext) {
                            callbacks.onKeyPressHaptic()
                            currentPage = (safePage + 1).coerceAtMost(pages.lastIndex)
                        }
                    }
                )
                MoreRailRepeatableBackspaceButton(
                    callbacks = callbacks,
                    modifier = Modifier.weight(1f)
                )
            }

            // Bottom 23.8% Pill Enter Return
            Box(
                modifier = Modifier
                    .weight(0.238f)
                    .fillMaxWidth()
                    .padding(horizontal = 3.dp, vertical = 3.5.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyPressHaptic()
                        callbacks.onEnterTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.EnterReturn,
                    contentDescription = "Enter",
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun MoreRailIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 3.dp, vertical = 2.5.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.modifierKeyBg)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.keyLabel,
            modifier = Modifier
                .size(20.dp)
                .alpha(if (enabled) 1f else 0.35f)
        )
    }
}

@Composable
private fun MoreRailRepeatableBackspaceButton(
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 3.dp, vertical = 2.5.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg)
            .pointerInput(Unit) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        currentCallbacks.value.onKeyPressHaptic()
                        currentCallbacks.value.onBackspaceTap()
                        val repeatJob = launch {
                            delay(380L)
                            while (pressed) {
                                currentCallbacks.value.onBackspaceTap()
                                delay(50L)
                            }
                        }
                        waitForUpOrCancellation()
                        repeatJob.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = GboardIcons.Backspace,
            contentDescription = "Backspace",
            tint = colors.keyLabel,
            modifier = Modifier.size(20.dp)
        )
    }
}
