package dev.nexime.ime

import android.view.View
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val MORE_PANEL_QUICK_SYMBOLS = listOf(
    "？", "！", "……", "～", "：", "；", "[", "@", "/", "%"
)

private val COMMON_EMOJIS = listOf(
    "😂", "🤣", "😊", "🥰", "😍", "🤔", "😭", "🥺",
    "😎", "🥳", "🤯", "🫡", "🫠", "🥹", "🤭", "😴",
    "👍", "👏", "🙏", "💪", "🤝", "✌️", "👌", "🙌",
    "❤️", "🔥", "✨", "🎉", "💯", "🌟", "⚡", "💡",
    "🚀", "🎯", "🎵", "☕", "🍵", "🍰", "🌸", "🍀",
    "🐱", "🐶", "🐼", "🦊", "🌈", "🌙", "☀️", "💤",
    "👀", "💢", "💦", "🤦", "🤷", "😈", "👻", "🤖",
    "🎮", "📚", "💻", "📱", "✅", "❌", "❓", "❗"
)

private val ACG_KAOMOJI_LIST = listOf(
    "(≧▽≦)",
    "(｡･ω･｡)ﾉ♡",
    "¯\\_(ツ)_/¯",
    "(╯°□°）╯︵ ┻━┻",
    "(つ✧ω✧)つ",
    "(๑•̀ㅂ•́)و✧",
    "(´｡• ᵕ •｡`)",
    "(╥﹏╥)",
    "ヾ(≧▽≦*)o",
    "(*^▽^*)",
    "(✿◡‿◡)",
    "(¬‿¬)",
    "(⊙_⊙)？",
    "┬─┬ノ( º _ ºノ)",
    "(ง •_•)ง",
    "(=・ω・=)",
    "(｀・ω・´)",
    "_(┐「ε:)_",
    "( ´ ▽ ` )ﾉ",
    "(っ °Д °;)っ",
    "(〃'▽'〃)",
    "(°ー°〃)",
    "(˘▾˘)~",
    "━━(￣ー￣*|||━━"
)

private val BOTTOM_SPACING_PRESETS = listOf(0, 12, 24, 36)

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

private fun candidateSourceBadgeColor(cand: RichCandidate, colors: GboardColorPalette): Color? {
    val src = cand.source.lowercase()
    return when {
        src.contains("user") -> {
            if (colors.isDark) Color(0xFF34D399) else Color(0xFF10B981)
        }
        src.contains("qwen") || src.contains("daemon") || src.contains("neural") -> {
            if (colors.isDark) Color(0xFF818CF8) else Color(0xFF6366F1)
        }
        else -> null
    }
}

private fun fingerScreenY(localY: Float, view: View, coords: LayoutCoordinates?): Float {
    val loc = IntArray(2)
    view.getLocationOnScreen(loc)
    val inRootY = coords?.takeIf { it.isAttached }?.positionInRoot()?.y ?: 0f
    return loc[1] + inRootY + localY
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
 * Gboard `res/oTq.xml` (`id/composing_text`) compact top-left composing preedit strip
 * with smooth blinking/dimming cursor (`0.88f <-> 0.15f`, `750ms` `Reverse`).
 */
@Composable
fun GboardComposingPreeditStrip(
    state: GboardUiState,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val cursorTransition = rememberInfiniteTransition(label = "preeditCursorBlink")
    val cursorAlpha by cursorTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 0.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 750, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "preeditCursorAlpha"
    )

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
            Spacer(modifier = Modifier.width(2.5.dp))
            Box(
                modifier = Modifier
                    .width(1.6.dp)
                    .height(13.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(colors.candidateHighlightText.copy(alpha = cursorAlpha))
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
 * - Displays `GboardCandidateStrip` whenever `state.candidates.isNotEmpty()` (including English autocomplete!)
 *   or when Chinese composing `state.rawInput.isNotEmpty()`.
 * - Otherwise displays `GboardIdleToolbar` (Quick-Schemas pill + Proactive Clipboard Pill OR 6-icon `AccessPointsBar` + Hide Chevron).
 */
@Composable
fun GboardHeaderBar(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val showCandidateStrip = state.candidates.isNotEmpty() ||
        (!state.englishMode && state.rawInput.isNotEmpty())

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.headerBg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showCandidateStrip) {
            GboardCandidateStrip(state = state, callbacks = callbacks)
        } else {
            GboardIdleToolbar(state = state, callbacks = callbacks)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GboardIdleToolbar(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val colors = LocalGboardColors.current
    val chipLabel = if (state.englishMode) "En" else state.schema.shortName
    val isSchemaPanelOpen = state.overlayPanel == GboardOverlayPanel.QUICK_SCHEMAS
    val suggestion = state.clipboardSuggestion

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left schema pill: 1-tap toggles QUICK_SCHEMAS panel, long-press toggles Zh/En
        Box(
            modifier = Modifier
                .padding(start = 6.dp, end = 3.dp)
                .height(32.dp)
                .widthIn(min = 34.dp)
                .clip(RoundedCornerShape(50))
                .background(if (isSchemaPanelOpen) colors.modifierActiveBg else colors.pillKeyBg)
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(
                            if (isSchemaPanelOpen) GboardOverlayPanel.NONE else GboardOverlayPanel.QUICK_SCHEMAS
                        )
                    },
                    onLongClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onToggleLanguage()
                    }
                )
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = chipLabel,
                color = if (isSchemaPanelOpen) colors.modifierActiveContent else colors.pillKeyContent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        // Center area: Proactive Clipboard Paste Pill OR Gboard 6-icon AccessPointsBar
        if (suggestion != null && state.overlayPanel == GboardOverlayPanel.NONE) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                val normalized = remember(suggestion.text) {
                    val singleLine = suggestion.text.replace(Regex("\\s+"), " ").trim()
                    if (singleLine.length > 18) "${singleLine.take(18)}..." else singleLine
                }
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .border(
                            width = 0.8.dp,
                            color = colors.candidateHighlightText.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(50)
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxHeight()
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCommitClipboardClip(suggestion)
                            }
                            .padding(start = 10.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "📋 $normalized",
                            color = colors.pillKeyContent,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onDismissClipboardSuggestion(suggestion.id)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "×",
                            color = colors.headerIcon,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                HeaderAccessPointIconButton(
                    icon = GboardIcons.Clipboard,
                    contentDescription = "Clipboard",
                    active = state.overlayPanel == GboardOverlayPanel.CLIPBOARD,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(
                            if (state.overlayPanel == GboardOverlayPanel.CLIPBOARD) {
                                GboardOverlayPanel.NONE
                            } else {
                                GboardOverlayPanel.CLIPBOARD
                            }
                        )
                    }
                )
                HeaderAccessPointIconButton(
                    icon = GboardIcons.EmojiSmile,
                    contentDescription = "Emoji & Kaomoji",
                    active = state.overlayPanel == GboardOverlayPanel.EMOJI_KAOMOJI,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(
                            if (state.overlayPanel == GboardOverlayPanel.EMOJI_KAOMOJI) {
                                GboardOverlayPanel.NONE
                            } else {
                                GboardOverlayPanel.EMOJI_KAOMOJI
                            }
                        )
                    }
                )
                HeaderAccessPointIconButton(
                    icon = GboardIcons.ResizeHeight,
                    contentDescription = "Resize keyboard & bottom spacing",
                    active = state.overlayPanel == GboardOverlayPanel.RESIZE,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(
                            if (state.overlayPanel == GboardOverlayPanel.RESIZE) {
                                GboardOverlayPanel.NONE
                            } else {
                                GboardOverlayPanel.RESIZE
                            }
                        )
                    }
                )
                HeaderAccessPointIconButton(
                    icon = GboardIcons.OneHanded,
                    contentDescription = "One-handed mode",
                    active = state.oneHandedMode != "off",
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        val nextMode = when (state.oneHandedMode) {
                            "off" -> "right"
                            "right" -> "left"
                            else -> "off"
                        }
                        callbacks.onSetOneHandedMode(nextMode)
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
                HeaderAccessPointIconButton(
                    icon = GboardIcons.SettingsGear,
                    contentDescription = "Settings",
                    active = false,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onOpenSettings()
                    }
                )
            }
        }

        // Far-right 44.dp collapse keyboard chevron
        Box(
            modifier = Modifier
                .width(44.dp)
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
            .size(32.dp)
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
            modifier = Modifier.size(19.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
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
                    val badgeColor = candidateSourceBadgeColor(cand, colors)

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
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
                                fontSize = if (state.englishMode) 17.5.sp else 20.sp,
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

                        if (badgeColor != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 4.dp)
                                    .width(12.dp)
                                    .height(2.dp)
                                    .clip(RoundedCornerShape(1.dp))
                                    .background(badgeColor.copy(alpha = 0.88f))
                            )
                        }
                    }
                }
            }
        }

        // 1.dp x 18.dp vertical separator + 44.dp chevron button
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(colors.divider)
        )

        val hasCandidates = state.candidates.isNotEmpty() || state.moreCandidatesExpanded
        Box(
            modifier = Modifier
                .width(44.dp)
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
@OptIn(ExperimentalFoundationApi::class)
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

        // 2. Center 70% 4-Row Paged Candidate Grid (tap commits, long-press deletes user word)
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
                            val badgeColor = candidateSourceBadgeColor(entry.candidate, colors)

                            Box(
                                modifier = Modifier
                                    .weight(entry.colSpan.toFloat())
                                    .fillMaxHeight()
                                    .combinedClickable(
                                        onClick = {
                                            callbacks.onKeyPressHaptic()
                                            callbacks.onCandidateTap(entry.originalIndex, entry.candidate)
                                        },
                                        onLongClick = {
                                            callbacks.onKeyPressHaptic()
                                            callbacks.onCandidateLongPress(entry.originalIndex, entry.candidate)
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

/**
 * Interactive In-Keyboard Gboard Material 3 Resize & Bottom-Spacing Overlay (`GboardOverlayPanel.RESIZE`).
 * Rendered translucently right over the live keyboard body so users see real-time height & chin changes.
 */
@Composable
fun GboardResizeOverlayPanel(
    state: GboardUiState,
    baseBodyDp: Float,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val density = LocalDensity.current
    val hostView = LocalView.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentHeightPct = rememberUpdatedState(state.keyboardHeightPercent)
    val currentBottomDp = rememberUpdatedState(state.bottomPaddingDp)

    val pxPerPercent = remember(density, baseBodyDp) {
        with(density) { (baseBodyDp / 100f).dp.toPx().coerceAtLeast(1f) }
    }
    val oneDpPx = remember(density) {
        with(density) { 1.dp.toPx().coerceAtLeast(1f) }
    }

    var topHandleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var bottomHandleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.keyboardBg.copy(alpha = 0.86f))
            .border(
                width = 1.5.dp,
                color = colors.actionKeyBg.copy(alpha = 0.9f),
                shape = RoundedCornerShape(12.dp)
            )
            .pointerInput("resize_backdrop_blocker") {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    waitForUpOrCancellation()?.consume()
                }
            }
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. Top Drag Handle + -5% / +5% Keyboard Height Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ResizeStepPillButton(
                    label = "-5%",
                    enabled = state.keyboardHeightPercent > 75,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateKeyboardHeightPercent(
                            (state.keyboardHeightPercent - 5).coerceIn(75, 130)
                        )
                    }
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.composingPopupBg.copy(alpha = 0.92f))
                        .border(0.8.dp, colors.divider, RoundedCornerShape(8.dp))
                        .onGloballyPositioned { topHandleCoords = it }
                        .pointerInput(pxPerPercent) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                val startScreenY = fingerScreenY(down.position.y, hostView, topHandleCoords)
                                val startPct = currentHeightPct.value
                                var lastPct = startPct
                                currentCallbacks.value.onKeyPressHaptic()

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    val nowScreenY = fingerScreenY(change.position.y, hostView, topHandleCoords)
                                    val upDeltaPx = startScreenY - nowScreenY
                                    val nextPct = (startPct + (upDeltaPx / pxPerPercent).roundToInt())
                                        .coerceIn(75, 130)
                                    if (nextPct != lastPct) {
                                        lastPct = nextPct
                                        currentCallbacks.value.onUpdateKeyboardHeightPercent(nextPct)
                                    }
                                    change.consume()
                                }
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .width(32.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "键盘高度 ${state.keyboardHeightPercent}%",
                        color = colors.keyLabel,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                ResizeStepPillButton(
                    label = "+5%",
                    enabled = state.keyboardHeightPercent < 130,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateKeyboardHeightPercent(
                            (state.keyboardHeightPercent + 5).coerceIn(75, 130)
                        )
                    }
                )
            }

            // 2. Bottom Chin Spacing Drag Bar + -4dp / +4dp Step Buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ResizeStepPillButton(
                    label = "-4dp",
                    enabled = state.bottomPaddingDp > 0,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateBottomPaddingDp(
                            (state.bottomPaddingDp - 4).coerceIn(0, 64)
                        )
                    }
                )

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.composingPopupBg.copy(alpha = 0.92f))
                        .border(0.8.dp, colors.divider, RoundedCornerShape(8.dp))
                        .onGloballyPositioned { bottomHandleCoords = it }
                        .pointerInput(oneDpPx) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                val startScreenY = fingerScreenY(down.position.y, hostView, bottomHandleCoords)
                                val startDp = currentBottomDp.value
                                var lastDp = startDp
                                currentCallbacks.value.onKeyPressHaptic()

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    val nowScreenY = fingerScreenY(change.position.y, hostView, bottomHandleCoords)
                                    val upDeltaPx = startScreenY - nowScreenY
                                    val nextDp = (startDp + (upDeltaPx / oneDpPx).roundToInt())
                                        .coerceIn(0, 64)
                                    if (nextDp != lastDp) {
                                        lastDp = nextDp
                                        currentCallbacks.value.onUpdateBottomPaddingDp(nextDp)
                                    }
                                    change.consume()
                                }
                            }
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = GboardIcons.ResizeHeight,
                        contentDescription = null,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "底部间距 ${state.bottomPaddingDp}dp · 上下拖动",
                        color = colors.keyLabel,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                ResizeStepPillButton(
                    label = "+4dp",
                    enabled = state.bottomPaddingDp < 64,
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateBottomPaddingDp(
                            (state.bottomPaddingDp + 4).coerceIn(0, 64)
                        )
                    }
                )
            }

            // 3. Preset Pills (0dp, 12dp, 24dp, 36dp) + NavBar Inset Avoidance Toggle Chip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                BOTTOM_SPACING_PRESETS.forEach { presetDp ->
                    val selected = state.bottomPaddingDp == presetDp
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (selected) colors.modifierActiveBg else colors.modifierKeyBg)
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onUpdateBottomPaddingDp(presetDp)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${presetDp}dp",
                            color = if (selected) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }
            }

            // 4. System Gesture NavBar Avoidance Toggle Chip
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (state.respectNavBarInset) {
                            colors.modifierActiveBg.copy(alpha = 0.22f)
                        } else {
                            colors.modifierKeyBg
                        }
                    )
                    .border(
                        width = 0.8.dp,
                        color = if (state.respectNavBarInset) colors.actionKeyBg else colors.divider,
                        shape = RoundedCornerShape(50)
                    )
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onToggleRespectNavBarInset()
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "系统手势栏避让: ${if (state.respectNavBarInset) "开" else "关"}",
                    color = if (state.respectNavBarInset) colors.candidateHighlightText else colors.keyLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

            // 5. Bottom Action Row: 重置默认 + ✓ 完成
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(30.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onResetKeyboardDimensions()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "重置默认",
                        color = colors.pillKeyContent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1.25f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.actionKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "✓ 完成",
                        color = colors.actionKeyContent,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun ResizeStepPillButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = Modifier
            .width(46.dp)
            .height(28.dp)
            .clip(RoundedCornerShape(50))
            .background(colors.pillKeyBg)
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = colors.pillKeyContent,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

/**
 * Gboard Clipboard History & Pinned Clips Panel (`GboardOverlayPanel.CLIPBOARD`).
 */
@Composable
fun GboardClipboardPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val hasUnpinned = remember(state.clipboardItems) {
        state.clipboardItems.any { !it.pinned }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = GboardIcons.Clipboard,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "剪贴板 (${state.clipboardItems.size})",
                color = colors.keyLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )

            if (hasUnpinned) {
                Box(
                    modifier = Modifier
                        .height(26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onClearUnpinnedClips()
                        }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "清空未置顶",
                        color = colors.keyHintLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "返回键盘",
                    color = colors.pillKeyContent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (state.clipboardItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = GboardIcons.Clipboard,
                        contentDescription = null,
                        tint = colors.keyHintLabel.copy(alpha = 0.55f),
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "暂无剪贴板记录 · 复制文本后自动收录",
                        color = colors.keyHintLabel,
                        fontSize = 12.5.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(state.clipboardItems, key = { it.id }) { clip ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.letterKeyBg)
                            .border(
                                width = if (clip.pinned) 1.dp else 0.5.dp,
                                color = if (clip.pinned) {
                                    colors.candidateHighlightText.copy(alpha = 0.65f)
                                } else {
                                    colors.divider.copy(alpha = 0.6f)
                                },
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCommitClipboardClip(clip)
                            }
                            .padding(start = 10.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = clip.text.replace(Regex("\\s+"), " ").trim(),
                            color = colors.keyLabel,
                            fontSize = 13.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(
                                    if (clip.pinned) {
                                        colors.modifierActiveBg.copy(alpha = 0.22f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    callbacks.onTogglePinClipboardClip(clip.id)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = GboardIcons.Pin,
                                contentDescription = "Pin clip",
                                tint = if (clip.pinned) colors.candidateHighlightText else colors.headerIcon,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    callbacks.onDeleteClipboardClip(clip.id)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = GboardIcons.DeleteTrash,
                                contentDescription = "Delete clip",
                                tint = colors.headerIcon,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 1-Tap Quick-Schema Switcher & Keyboard Toggles Panel (`GboardOverlayPanel.QUICK_SCHEMAS`).
 */
@Composable
fun GboardQuickSchemasPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val schemaRows = remember { ShuangpinDecoder.SCHEMAS.values.toList().chunked(3) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "输入方案切换",
                color = colors.keyLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .height(25.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "收起",
                    color = colors.pillKeyContent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            schemaRows.forEach { rowSchemas ->
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    rowSchemas.forEach { schema ->
                        val isSelected = !state.englishMode && state.schema.id == schema.id
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) colors.modifierActiveBg else colors.letterKeyBg
                                )
                                .border(
                                    width = if (isSelected) 1.2.dp else 0.6.dp,
                                    color = if (isSelected) colors.actionKeyBg else colors.divider,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    if (state.englishMode) {
                                        callbacks.onToggleLanguage()
                                    }
                                    callbacks.onSelectSchemaId(schema.id)
                                    callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = schema.name,
                                color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (schema.type == SchemaType.QUANPIN) "标准全拼" else "双拼 · ${schema.shortName}",
                                color = if (isSelected) {
                                    colors.modifierActiveContent.copy(alpha = 0.82f)
                                } else {
                                    colors.keyHintLabel
                                },
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Quick-access toggles row (English, Number Row, Shuangpin Hints, Aux `[`)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuickSchemaToggleChip(
                label = if (state.englishMode) "English ✓" else "中 / En",
                active = state.englishMode,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleLanguage()
                }
            )
            QuickSchemaToggleChip(
                label = "数字行",
                active = state.showNumberRow,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleNumberRow()
                }
            )
            QuickSchemaToggleChip(
                label = "双拼提示",
                active = state.showShuangpinHints,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleShuangpinHints()
                }
            )
            QuickSchemaToggleChip(
                label = "辅助码 [",
                active = false,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    callbacks.onTriggerAuxOrSlash()
                }
            )
        }
    }
}

@Composable
private fun QuickSchemaToggleChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(50))
            .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) colors.modifierActiveContent else colors.keyLabel,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

/**
 * 2-Tab Common Emoji Grid + ACG Kaomoji Panel (`GboardOverlayPanel.EMOJI_KAOMOJI`).
 */
@Composable
fun GboardEmojiKaomojiPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Emoji, 1 = Kaomoji
    val emojiRows = remember { COMMON_EMOJIS.chunked(8) }
    val kaomojiRows = remember { ACG_KAOMOJI_LIST.chunked(3) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            EmojiPanelTabChip(
                label = "常用 Emoji",
                selected = selectedTab == 0,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    selectedTab = 0
                }
            )
            EmojiPanelTabChip(
                label = "颜文字 ACG",
                selected = selectedTab == 1,
                onClick = {
                    callbacks.onKeyPressHaptic()
                    selectedTab = 1
                }
            )

            Spacer(modifier = Modifier.weight(1f))

            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(28.dp)
            ) {
                MoreRailRepeatableBackspaceButton(
                    callbacks = callbacks,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Box(
                modifier = Modifier
                    .height(28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (state.englishMode) "ABC" else "返回",
                    color = colors.pillKeyContent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (selectedTab == 0) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(emojiRows) { rowEmojis ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                    ) {
                        rowEmojis.forEach { emoji ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        callbacks.onKeyPressHaptic()
                                        callbacks.onCommitSymbolText(emoji)
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = emoji,
                                    fontSize = 22.sp,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1
                                )
                            }
                        }
                        if (rowEmojis.size < 8) {
                            Spacer(modifier = Modifier.weight((8 - rowEmojis.size).toFloat()))
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(kaomojiRows) { rowKaomoji ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        rowKaomoji.forEach { kao ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.letterKeyBg)
                                    .border(0.5.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                                    .clickable {
                                        callbacks.onKeyPressHaptic()
                                        callbacks.onCommitSymbolText(kao)
                                    }
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = kao,
                                    color = colors.keyLabel,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                        if (rowKaomoji.size < 3) {
                            Spacer(modifier = Modifier.weight((3 - rowKaomoji.size).toFloat()))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiPanelTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(50))
            .background(if (selected) colors.modifierActiveBg else colors.modifierKeyBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) colors.modifierActiveContent else colors.keyLabel,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1
        )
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
            .padding(horizontal = 2.dp, vertical = 2.dp)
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
            modifier = Modifier.size(19.dp)
        )
    }
}
