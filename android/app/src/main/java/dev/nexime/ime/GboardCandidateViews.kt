package dev.nexime.ime

import android.view.View
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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

private val BOTTOM_SPACING_PRESETS = listOf(0, 16, 32, 48)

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

private fun fingerScreenX(localX: Float, view: View, coords: LayoutCoordinates?): Float {
    val loc = IntArray(2)
    view.getLocationOnScreen(loc)
    val inRootX = coords?.takeIf { it.isAttached }?.positionInRoot()?.x ?: 0f
    return loc[0] + inRootX + localX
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
    val safeCols = colsPerRow.coerceAtLeast(1)
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val filtered = ArrayList<IndexedGridCandidate>(candidates.size)
    candidates.forEachIndexed { idx, cand ->
        val label = cand.displayText ?: cand.text
        val cpCount = label.codePointCount(0, label.length)
        if (singleCharOnly && cpCount != 1) return@forEachIndexed
        val commentLen = cand.comment.codePointCount(0, cand.comment.length)
        val hasSwatch = !cand.rich?.colorHex.isNullOrBlank()
        val extraSpan = when {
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
        filtered.add(IndexedGridCandidate(idx, cand, span))
    }

    if (filtered.isEmpty()) return listOf(emptyList())

    val rows = ArrayList<List<IndexedGridCandidate>>()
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

    return rows.chunked(safeRows)
}

/**
 * Gboard `res/oTq.xml` (`id/composing_text`) compact top-left composing preedit strip
 * (calm static text without blinking cursor distraction).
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
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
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
 * - ALWAYS renders the far-left `⊞` Gboard Toolbox circle button (`GboardIcons.AppsGrid`, `36.dp`)
 *   whenever `state.rawInput.isEmpty()` — even during post-commit next-word predictions,
 *   clipboard suggestion pills, or `?123` / `= \ <` symbol layers.
 * - On `SYMBOL_1` / `SYMBOL_2` / `FULL_SYMBOLS` (when idle): shows direct category tabs
 *   (`常用` | `中文` | `英文` | `数学` | `序号` | `箭头` | `单位` | `希腊` | `注音` | `颜文字` + `更多符号 ⊞`).
 * - When idle: shows `⊞` Toolbox + schema pill + 5 customizable `state.toolbarOrder` slots + Hide Chevron.
 */
@Composable
fun GboardHeaderBar(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier,
    selectedSymbolCategory: Int = 0,
    onOpenSymbolCategory: ((Int) -> Unit)? = null
) {
    val colors = LocalGboardColors.current
    var predictionsDismissed by remember(state.candidates, state.rawInput) { mutableStateOf(false) }

    val isComposingStrip = state.rawInput.isNotEmpty()
    val isNextWordPredictionStrip = state.rawInput.isEmpty() &&
        state.candidates.isNotEmpty() &&
        !predictionsDismissed &&
        state.overlayPanel == GboardOverlayPanel.NONE
    val isSymbolCategoryStrip = state.rawInput.isEmpty() &&
        (
            state.overlayPanel == GboardOverlayPanel.FULL_SYMBOLS ||
                (
                    state.overlayPanel == GboardOverlayPanel.NONE &&
                        (state.layer == GboardLayer.SYMBOL_1 || state.layer == GboardLayer.SYMBOL_2)
                    )
            )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.headerBg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when {
            isComposingStrip -> {
                GboardCandidateStrip(
                    state = state,
                    callbacks = callbacks,
                    showLeadingToolbox = false,
                    onDismissPredictions = null
                )
            }
            isSymbolCategoryStrip -> {
                GboardSymbolHeaderCategoryBar(
                    state = state,
                    selectedCategory = selectedSymbolCategory,
                    callbacks = callbacks,
                    onOpenSymbolCategory = onOpenSymbolCategory
                )
            }
            isNextWordPredictionStrip -> {
                GboardCandidateStrip(
                    state = state,
                    callbacks = callbacks,
                    showLeadingToolbox = true,
                    onDismissPredictions = {
                        predictionsDismissed = true
                        callbacks.onClearComposing()
                    }
                )
            }
            else -> {
                GboardIdleToolbar(state = state, callbacks = callbacks)
            }
        }
    }
}

@Composable
private fun GboardToolboxCircleButton(
    active: Boolean,
    callbacks: GboardKeyboardCallbacks
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = Modifier
            .padding(start = 5.dp, end = 2.dp)
            .size(36.dp)
            .clip(CircleShape)
            .background(
                if (active) {
                    colors.modifierActiveBg
                } else {
                    colors.modifierKeyBg.copy(alpha = 0.85f)
                }
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                callbacks.onKeyPressHaptic()
                callbacks.onSetOverlayPanel(
                    if (active) GboardOverlayPanel.NONE else GboardOverlayPanel.TOOLBOX
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = GboardIcons.AppsGrid,
            contentDescription = "Toolbox",
            tint = if (active) colors.modifierActiveContent else colors.headerIcon,
            modifier = Modifier.size(19.dp)
        )
    }
}

@Composable
private fun GboardSymbolHeaderCategoryBar(
    state: GboardUiState,
    selectedCategory: Int,
    callbacks: GboardKeyboardCallbacks,
    onOpenSymbolCategory: ((Int) -> Unit)?
) {
    val colors = LocalGboardColors.current
    val inFullSymbols = state.overlayPanel == GboardOverlayPanel.FULL_SYMBOLS
    val scrollState = rememberScrollState()
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    val tabBounds = remember { HashMap<Int, Pair<Int, Int>>() }

    LaunchedEffect(selectedCategory, inFullSymbols, viewportWidthPx) {
        if (!inFullSymbols || viewportWidthPx <= 0) return@LaunchedEffect
        val safeIdx = selectedCategory.coerceIn(0, GBOARD_SYMBOL_CATEGORIES.lastIndex)
        var bounds = tabBounds[safeIdx]
        if (bounds == null) {
            withFrameNanos { }
            bounds = tabBounds[safeIdx]
        }
        if (bounds != null) {
            val (itemLeft, itemWidth) = bounds
            val itemRight = itemLeft + itemWidth
            val curStart = scrollState.value
            val curEnd = curStart + viewportWidthPx
            val pad = (viewportWidthPx * 0.14f).toInt()
            when {
                safeIdx <= 0 -> scrollState.animateScrollTo(0, tween(durationMillis = 120))
                itemLeft < curStart + pad -> {
                    scrollState.animateScrollTo((itemLeft - pad).coerceAtLeast(0), tween(durationMillis = 120))
                }
                itemRight > curEnd - pad -> {
                    scrollState.animateScrollTo(
                        (itemRight - viewportWidthPx + pad).coerceAtLeast(0),
                        tween(durationMillis = 120)
                    )
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Far-left always-visible ⊞ Toolbox button
        GboardToolboxCircleButton(
            active = state.overlayPanel == GboardOverlayPanel.TOOLBOX,
            callbacks = callbacks
        )

        // Scrollable 10-category quick tabs right in the ?123 / = \ < header bar
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .onGloballyPositioned { viewportWidthPx = it.size.width }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState)
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                GBOARD_SYMBOL_CATEGORIES.forEachIndexed { idx, cat ->
                    val isSelected = inFullSymbols && idx == selectedCategory
                    Box(
                        modifier = Modifier
                            .height(29.dp)
                            .onGloballyPositioned { coords ->
                                tabBounds[idx] = Pair(
                                    coords.positionInParent().x.roundToInt(),
                                    coords.size.width
                                )
                            }
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg
                            )
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                onOpenSymbolCategory?.invoke(idx)
                                if (!inFullSymbols) {
                                    callbacks.onSetOverlayPanel(GboardOverlayPanel.FULL_SYMBOLS)
                                }
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = cat.shortTabTitle,
                            color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 11.5.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Right-side prominent 更多符号 ⊞ / 返回 button
        Box(
            modifier = Modifier
                .padding(start = 3.dp, end = 6.dp)
                .height(30.dp)
                .clip(RoundedCornerShape(50))
                .background(if (inFullSymbols) colors.pillKeyBg else colors.actionKeyBg)
                .clickable {
                    callbacks.onKeyPressHaptic()
                    if (inFullSymbols) {
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    } else {
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.FULL_SYMBOLS)
                    }
                }
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (inFullSymbols) "返回" else "更多符号 ⊞",
                color = if (inFullSymbols) colors.pillKeyContent else colors.actionKeyContent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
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
    val isToolboxOpen = state.overlayPanel == GboardOverlayPanel.TOOLBOX
    val suggestion = state.clipboardSuggestion
    val visibleSlots = remember(state.toolbarOrder) {
        resolveVisibleToolbarSlots(state.toolbarOrder, maxCount = 5)
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1. Far-left 36.dp ⊞ Gboard Toolbox circle button (always visible when idle!)
        GboardToolboxCircleButton(
            active = isToolboxOpen,
            callbacks = callbacks
        )

        // 2. Compact schema pill: 1-tap toggles QUICK_SCHEMAS panel, long-press toggles Zh/En
        Box(
            modifier = Modifier
                .padding(start = 2.dp, end = 3.dp)
                .height(30.dp)
                .widthIn(min = 32.dp)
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
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = chipLabel,
                color = if (isSchemaPanelOpen) colors.modifierActiveContent else colors.pillKeyContent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        // 3. Center area: 5 user-customizable toolbar slots (+ compact 📋/🖼 paste chip if suggestion != null)
        if (suggestion != null && state.overlayPanel == GboardOverlayPanel.NONE) {
            val suggestionThumb = if (suggestion.isImage) {
                rememberClipboardThumbnail(suggestion.imagePath, targetPx = 128)
            } else {
                null
            }
            val normalized = remember(suggestion.id, suggestion.text, suggestion.isImage) {
                if (suggestion.isImage) {
                    val label = suggestion.text.ifEmpty { "图片" }
                    if (label.startsWith("粘贴")) label else "粘贴$label"
                } else {
                    val singleLine = suggestion.text.replace(Regex("\\s+"), " ").trim()
                    val cpCount = singleLine.codePointCount(0, singleLine.length)
                    if (cpCount > 10) {
                        val endOffset = singleLine.offsetByCodePoints(0, 10)
                        "${singleLine.substring(0, endOffset)}…"
                    } else {
                        singleLine
                    }
                }
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // Compact proactive paste chip (with live screenshot/image thumbnail like Gboard!)
                Row(
                    modifier = Modifier
                        .height(30.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .border(
                            width = 0.8.dp,
                            color = colors.candidateHighlightText.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(50)
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCommitClipboardClip(suggestion)
                            }
                            .padding(start = if (suggestion.isImage) 4.dp else 8.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (suggestion.isImage) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(colors.modifierKeyBg),
                                contentAlignment = Alignment.Center
                            ) {
                                if (suggestionThumb != null) {
                                    Image(
                                        bitmap = suggestionThumb,
                                        contentDescription = suggestion.text,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text(
                                        text = "🖼",
                                        fontSize = 11.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                            Text(
                                text = normalized,
                                color = colors.pillKeyContent,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        } else {
                            Text(
                                text = "📋 $normalized",
                                color = colors.pillKeyContent,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(24.dp)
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
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                visibleSlots.forEach { slotId ->
                    val spec = resolveToolbarToolVisual(slotId, state) ?: return@forEach
                    HeaderAccessPointIconButton(
                        icon = spec.icon,
                        contentDescription = spec.title,
                        active = spec.isActive,
                        showDotBadge = spec.showDotBadge,
                        onClick = { executeToolbarToolClick(slotId, state, callbacks) }
                    )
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
                visibleSlots.forEach { slotId ->
                    val spec = resolveToolbarToolVisual(slotId, state) ?: return@forEach
                    HeaderAccessPointIconButton(
                        icon = spec.icon,
                        contentDescription = spec.title,
                        active = spec.isActive,
                        showDotBadge = spec.showDotBadge,
                        onClick = { executeToolbarToolClick(slotId, state, callbacks) }
                    )
                }
            }
        }

        // 4. Far-right collapse keyboard chevron
        Box(
            modifier = Modifier
                .width(38.dp)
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
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun HeaderAccessPointIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    showDotBadge: Boolean = false,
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
            modifier = Modifier.size(18.5.dp)
        )
        if (showDotBadge && !active) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 5.dp, end = 5.dp)
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(colors.candidateHighlightText)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GboardCandidateStrip(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks,
    showLeadingToolbox: Boolean = false,
    onDismissPredictions: (() -> Unit)? = null
) {
    val colors = LocalGboardColors.current
    val scrollState = rememberScrollState()
    val suggestion = state.clipboardSuggestion
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    val itemBounds = remember { HashMap<Int, Pair<Int, Int>>() }

    LaunchedEffect(state.rawInput) {
        itemBounds.keys.retainAll { it < state.candidates.size }
        scrollState.scrollTo(0)
    }

    LaunchedEffect(state.candidates) {
        itemBounds.keys.retainAll { it < state.candidates.size }
        if (state.rawInput.isEmpty() && scrollState.value != 0) {
            scrollState.scrollTo(0)
        }
    }

    LaunchedEffect(state.highlightedIndex, state.candidates, viewportWidthPx) {
        itemBounds.keys.retainAll { it < state.candidates.size }
        if (state.rawInput.isEmpty() || state.candidates.isEmpty() || viewportWidthPx <= 0) {
            return@LaunchedEffect
        }
        val targetIdx = state.highlightedIndex.coerceIn(0, state.candidates.lastIndex)
        if (targetIdx <= 0) {
            if (scrollState.value != 0) {
                scrollState.animateScrollTo(0, tween(durationMillis = 110))
            }
            return@LaunchedEffect
        }
        var bounds = itemBounds[targetIdx]
        if (bounds == null) {
            withFrameNanos { }
            bounds = itemBounds[targetIdx]
        }
        if (bounds != null) {
            val (itemLeft, itemWidth) = bounds
            val itemRight = itemLeft + itemWidth
            val curStart = scrollState.value
            val curEnd = curStart + viewportWidthPx
            val pad = (viewportWidthPx * 0.14f).toInt()
            when {
                itemLeft < curStart + pad -> {
                    scrollState.animateScrollTo(
                        (itemLeft - pad).coerceAtLeast(0),
                        tween(durationMillis = 110)
                    )
                }
                itemRight > curEnd - pad -> {
                    scrollState.animateScrollTo(
                        (itemRight - viewportWidthPx + pad).coerceAtLeast(0),
                        tween(durationMillis = 110)
                    )
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showLeadingToolbox) {
            GboardToolboxCircleButton(
                active = state.overlayPanel == GboardOverlayPanel.TOOLBOX,
                callbacks = callbacks
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .onGloballyPositioned { viewportWidthPx = it.size.width }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showLeadingToolbox && suggestion != null) {
                    val candStripThumb = if (suggestion.isImage) {
                        rememberClipboardThumbnail(suggestion.imagePath, targetPx = 112)
                    } else {
                        null
                    }
                    Row(
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.45f), RoundedCornerShape(50))
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                callbacks.onCommitClipboardClip(suggestion)
                            }
                            .padding(start = if (suggestion.isImage) 4.dp else 8.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (suggestion.isImage) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(colors.modifierKeyBg),
                                contentAlignment = Alignment.Center
                            ) {
                                if (candStripThumb != null) {
                                    Image(
                                        bitmap = candStripThumb,
                                        contentDescription = suggestion.text,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text(text = "🖼", fontSize = 10.sp, maxLines = 1)
                                }
                            }
                            Text(
                                text = "粘贴图片",
                                color = colors.pillKeyContent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        } else {
                            Text(
                                text = "📋 粘贴",
                                color = colors.pillKeyContent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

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
                        val isHighlighted = index == state.highlightedIndex && state.rawInput.isNotEmpty()
                        val displayLabel = cand.displayText ?: cand.text
                        val swatchColor = parseColorHexOrNull(cand.rich?.colorHex)
                        val badgeColor = candidateSourceBadgeColor(cand, colors)

                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .onGloballyPositioned { coords ->
                                    itemBounds[index] = Pair(
                                        coords.positionInParent().x.roundToInt(),
                                        coords.size.width
                                    )
                                }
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
                                .padding(horizontal = 10.dp),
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
                                    fontSize = if (state.englishMode || showLeadingToolbox) 17.sp else 20.sp,
                                    fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1
                                )

                                if (cand.comment.isNotEmpty()) {
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = cand.comment,
                                        color = colors.keyHintLabel,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 120.dp)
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
        }

        if (onDismissPredictions != null) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyPressHaptic()
                        onDismissPredictions()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "×",
                    color = colors.headerIcon,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        // 1.dp x 18.dp vertical separator + expand/collapse chevron button
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(colors.divider)
        )

        val hasCandidates = state.candidates.isNotEmpty() || state.moreCandidatesExpanded
        Box(
            modifier = Modifier
                .width(if (showLeadingToolbox) 38.dp else 44.dp)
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
                modifier = Modifier.size(21.dp)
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
    val colsPerRow = 5
    val pages = remember(state.candidates, state.singleCharFilter) {
        packCandidatePages(
            candidates = state.candidates,
            singleCharOnly = state.singleCharFilter,
            colsPerRow = colsPerRow,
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

    LaunchedEffect(state.highlightedIndex, pages, state.rawInput) {
        if (state.rawInput.isEmpty()) return@LaunchedEffect
        val targetPage = pages.indexOfFirst { pageRows ->
            pageRows.any { row -> row.any { it.originalIndex == state.highlightedIndex } }
        }
        if (targetPage >= 0 && targetPage != currentPage) {
            currentPage = targetPage
        }
    }

    val activePageRows = pages.getOrElse(safePage) { emptyList() }
    val quickSymbolItemHeight = ((bodyHeight * 0.75f) / 4f).coerceAtLeast(28.dp)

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
            if (activePageRows.isEmpty() && state.singleCharFilter) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "暂无单字候选",
                        color = colors.keyHintLabel,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }
            } else {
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
                                val itemSpan = entry.colSpan.coerceIn(1, colsPerRow)
                                totalSpan += itemSpan
                                val isHighlighted =
                                    entry.originalIndex == state.highlightedIndex && state.rawInput.isNotEmpty()
                                val label = entry.candidate.displayText ?: entry.candidate.text
                                val labelCpCount = label.codePointCount(0, label.length)
                                val swatch = parseColorHexOrNull(entry.candidate.rich?.colorHex)
                                val badgeColor = candidateSourceBadgeColor(entry.candidate, colors)

                                Box(
                                    modifier = Modifier
                                        .weight(itemSpan.toFloat())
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
                                            fontSize = if (labelCpCount >= 5) 16.sp else 19.sp,
                                            fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (entry.candidate.comment.isNotEmpty()) {
                                            Spacer(modifier = Modifier.width(2.dp))
                                            Text(
                                                text = entry.candidate.comment,
                                                color = colors.keyHintLabel,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 56.dp)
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

                                if (colIdx < rowItems.lastIndex || totalSpan < colsPerRow) {
                                    Box(
                                        modifier = Modifier
                                            .width(0.5.dp)
                                            .fillMaxHeight()
                                            .background(colors.divider)
                                    )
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
 * Interactive In-Keyboard Gboard Material 3 Reposition (换位), Width, Height & Bottom-Chin Overlay
 * (`GboardOverlayPanel.RESIZE`).
 * Rendered translucently over the live keyboard body so users see real-time 2D position & dimension changes:
 * - 2D Drag Pad (`✥ 按住任意方向拖动键盘位置`: X-offset `-80..+80dp`, Bottom Chin `0..96dp`)
 * - Width (`72%..100%`) & Height (`75%..130%`) step controls
 * - Horizontal Offset (`-80..+80dp`) & Bottom Chin (`0..96dp`) step controls + Presets (`0/16/32/48dp`) + NavBar chip
 * - `重置位置与尺寸` + `✓ 完成`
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
    val configuration = LocalConfiguration.current
    val hostView = LocalView.current

    val oneDpPx = remember(density) {
        with(density) { 1.dp.toPx().coerceAtLeast(0.1f) }
    }

    var hostWidthPx by remember { mutableIntStateOf(hostView.width) }
    val containerWidthDp = if (hostWidthPx > 0) {
        hostWidthPx / oneDpPx
    } else {
        configuration.screenWidthDp.toFloat().coerceAtLeast(320f)
    }

    fun maxOffsetForWidth(widthPct: Int): Int {
        val clampedW = widthPct.coerceIn(72, 100)
        return (((containerWidthDp * (100 - clampedW)) / 200f).toInt()).coerceIn(0, 80)
    }

    val oneHandedMode = state.oneHandedMode.lowercase()
    val effectiveWidthPct = if (oneHandedMode != "off" && state.keyboardWidthPercent == 100) {
        82
    } else {
        state.keyboardWidthPercent.coerceIn(72, 100)
    }
    val effectiveMaxOffsetX = maxOffsetForWidth(effectiveWidthPct)
    val effectiveOffsetX = when (oneHandedMode) {
        "left" -> -effectiveMaxOffsetX
        "right" -> effectiveMaxOffsetX
        else -> state.keyboardOffsetXDp.coerceIn(-effectiveMaxOffsetX, effectiveMaxOffsetX)
    }

    LaunchedEffect(effectiveMaxOffsetX, oneHandedMode, state.keyboardWidthPercent) {
        if (oneHandedMode == "off" && state.keyboardOffsetXDp != effectiveOffsetX) {
            callbacks.onUpdateKeyboardOffsetXDp(effectiveOffsetX)
        }
    }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOffsetXDp = rememberUpdatedState(state.keyboardOffsetXDp)
    val currentWidthPercent = rememberUpdatedState(state.keyboardWidthPercent)
    val currentBottomDp = rememberUpdatedState(state.bottomPaddingDp)
    val currentOneHanded = rememberUpdatedState(state.oneHandedMode)
    val currentContainerWidthDp = rememberUpdatedState(containerWidthDp)

    var dragPadCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    val signedOffsetLabel = when {
        effectiveOffsetX > 0 -> "+${effectiveOffsetX}dp"
        else -> "${effectiveOffsetX}dp"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned {
                val w = hostView.width
                if (w > 0 && w != hostWidthPx) {
                    hostWidthPx = w
                }
            }
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.keyboardBg.copy(alpha = 0.88f))
            .border(
                width = 1.5.dp,
                color = colors.actionKeyBg.copy(alpha = 0.92f),
                shape = RoundedCornerShape(12.dp)
            )
            .pointerInput("resize_backdrop_blocker") {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    waitForUpOrCancellation()?.consume()
                }
            }
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(3.5.dp)
        ) {
            // 1. 2D Free-Move Drag Pad (horizontal -> keyboardOffsetXDp clamped to in-screen slack, vertical -> bottomPaddingDp 0..96)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.composingPopupBg.copy(alpha = 0.94f))
                    .border(
                        width = 1.dp,
                        color = colors.candidateHighlightText.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(10.dp)
                    )
                    .onGloballyPositioned { dragPadCoords = it }
                    .pointerInput(oneDpPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val pointerId = down.id
                            val startScreenX = fingerScreenX(down.position.x, hostView, dragPadCoords)
                            val startScreenY = fingerScreenY(down.position.y, hostView, dragPadCoords)
                            val startOneHanded = currentOneHanded.value.lowercase()
                            val rawStartWidth = currentWidthPercent.value.coerceIn(72, 100)
                            val dragWidthPct = if (startOneHanded != "off" && rawStartWidth == 100) {
                                82
                            } else {
                                rawStartWidth
                            }
                            val dragMaxOffsetX =
                                (((currentContainerWidthDp.value * (100 - dragWidthPct)) / 200f).toInt())
                                    .coerceIn(0, 80)
                            val startX = when (startOneHanded) {
                                "left" -> -dragMaxOffsetX
                                "right" -> dragMaxOffsetX
                                else -> currentOffsetXDp.value.coerceIn(-dragMaxOffsetX, dragMaxOffsetX)
                            }
                            val startBottom = currentBottomDp.value.coerceIn(0, 96)
                            var lastX = startX
                            var lastBottom = startBottom
                            var disengagedOneHanded = false
                            currentCallbacks.value.onKeyPressHaptic()

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val nowScreenX = fingerScreenX(change.position.x, hostView, dragPadCoords)
                                val nowScreenY = fingerScreenY(change.position.y, hostView, dragPadCoords)
                                val dxPx = nowScreenX - startScreenX
                                val upDyPx = startScreenY - nowScreenY

                                val nextX = (startX + (dxPx / oneDpPx).roundToInt())
                                    .coerceIn(-dragMaxOffsetX, dragMaxOffsetX)
                                val nextBottom = (startBottom + (upDyPx / oneDpPx).roundToInt())
                                    .coerceIn(0, 96)

                                if (nextX != lastX) {
                                    if (!disengagedOneHanded && startOneHanded != "off") {
                                        disengagedOneHanded = true
                                        currentCallbacks.value.onSetOneHandedMode("off")
                                        if (rawStartWidth == 100) {
                                            currentCallbacks.value.onUpdateKeyboardWidthPercent(82)
                                        }
                                    }
                                    lastX = nextX
                                    currentCallbacks.value.onUpdateKeyboardOffsetXDp(nextX)
                                }
                                if (nextBottom != lastBottom) {
                                    lastBottom = nextBottom
                                    currentCallbacks.value.onUpdateBottomPaddingDp(nextBottom)
                                }
                                change.consume()
                            }
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = GboardIcons.MoveFourWay,
                        contentDescription = null,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "✥ 按住任意方向拖动键盘位置",
                        color = colors.keyLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "水平 $signedOffsetLabel · 距底 ${state.bottomPaddingDp}dp · 宽${effectiveWidthPct}% 高${state.keyboardHeightPercent}%",
                    color = colors.keyHintLabel,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 2. Width (72%..100%) & Height (75%..130%) Step Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(25.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                ResizeCompactStepperGroup(
                    minusLabel = "-4%",
                    minusEnabled = effectiveWidthPct > 72,
                    centerLabel = "宽度 ${effectiveWidthPct}%",
                    plusLabel = "+4%",
                    plusEnabled = effectiveWidthPct < 100,
                    onMinus = {
                        callbacks.onKeyPressHaptic()
                        val nextWidth = (effectiveWidthPct - 4).coerceIn(72, 100)
                        val nextMaxOffset = maxOffsetForWidth(nextWidth)
                        val clampedX = effectiveOffsetX.coerceIn(-nextMaxOffset, nextMaxOffset)
                        if (oneHandedMode != "off") {
                            callbacks.onSetOneHandedMode("off")
                        }
                        callbacks.onUpdateKeyboardWidthPercent(nextWidth)
                        if (clampedX != state.keyboardOffsetXDp || oneHandedMode != "off") {
                            callbacks.onUpdateKeyboardOffsetXDp(clampedX)
                        }
                    },
                    onPlus = {
                        callbacks.onKeyPressHaptic()
                        val nextWidth = (effectiveWidthPct + 4).coerceIn(72, 100)
                        val nextMaxOffset = maxOffsetForWidth(nextWidth)
                        val clampedX = effectiveOffsetX.coerceIn(-nextMaxOffset, nextMaxOffset)
                        if (oneHandedMode != "off") {
                            callbacks.onSetOneHandedMode("off")
                        }
                        callbacks.onUpdateKeyboardWidthPercent(nextWidth)
                        if (clampedX != state.keyboardOffsetXDp || oneHandedMode != "off") {
                            callbacks.onUpdateKeyboardOffsetXDp(clampedX)
                        }
                    },
                    modifier = Modifier.weight(1f)
                )

                ResizeCompactStepperGroup(
                    minusLabel = "-5%",
                    minusEnabled = state.keyboardHeightPercent > 75,
                    centerLabel = "高度 ${state.keyboardHeightPercent}%",
                    plusLabel = "+5%",
                    plusEnabled = state.keyboardHeightPercent < 130,
                    onMinus = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateKeyboardHeightPercent(
                            (state.keyboardHeightPercent - 5).coerceIn(75, 130)
                        )
                    },
                    onPlus = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateKeyboardHeightPercent(
                            (state.keyboardHeightPercent + 5).coerceIn(75, 130)
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            // 3. Horizontal Offset (-maxOffsetXDp..+maxOffsetXDp) & Bottom Chin (0..96 dp) Step Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(25.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                ResizeCompactStepperGroup(
                    minusLabel = "◀8",
                    minusEnabled = effectiveOffsetX > -effectiveMaxOffsetX,
                    centerLabel = "换位 $signedOffsetLabel",
                    plusLabel = "8▶",
                    plusEnabled = effectiveOffsetX < effectiveMaxOffsetX,
                    onMinus = {
                        callbacks.onKeyPressHaptic()
                        if (oneHandedMode != "off") {
                            callbacks.onSetOneHandedMode("off")
                            if (state.keyboardWidthPercent == 100) {
                                callbacks.onUpdateKeyboardWidthPercent(82)
                            }
                        }
                        callbacks.onUpdateKeyboardOffsetXDp(
                            (effectiveOffsetX - 8).coerceIn(-effectiveMaxOffsetX, effectiveMaxOffsetX)
                        )
                    },
                    onPlus = {
                        callbacks.onKeyPressHaptic()
                        if (oneHandedMode != "off") {
                            callbacks.onSetOneHandedMode("off")
                            if (state.keyboardWidthPercent == 100) {
                                callbacks.onUpdateKeyboardWidthPercent(82)
                            }
                        }
                        callbacks.onUpdateKeyboardOffsetXDp(
                            (effectiveOffsetX + 8).coerceIn(-effectiveMaxOffsetX, effectiveMaxOffsetX)
                        )
                    },
                    modifier = Modifier.weight(1f)
                )

                ResizeCompactStepperGroup(
                    minusLabel = "-4dp",
                    minusEnabled = state.bottomPaddingDp > 0,
                    centerLabel = "距底 ${state.bottomPaddingDp}dp",
                    plusLabel = "+4dp",
                    plusEnabled = state.bottomPaddingDp < 96,
                    onMinus = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateBottomPaddingDp(
                            (state.bottomPaddingDp - 4).coerceIn(0, 96)
                        )
                    },
                    onPlus = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onUpdateBottomPaddingDp(
                            (state.bottomPaddingDp + 4).coerceIn(0, 96)
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            // 4. Bottom Spacing Presets (0dp, 16dp, 32dp, 48dp) + Gesture NavBar Avoidance Chip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(23.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                BOTTOM_SPACING_PRESETS.forEach { presetDp ->
                    val selected = state.bottomPaddingDp == presetDp
                    Box(
                        modifier = Modifier
                            .weight(0.78f)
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
                            fontSize = 10.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1.35f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (state.respectNavBarInset) {
                                colors.modifierActiveBg.copy(alpha = 0.22f)
                            } else {
                                colors.modifierKeyBg
                            }
                        )
                        .border(
                            width = 0.7.dp,
                            color = if (state.respectNavBarInset) colors.actionKeyBg else colors.divider,
                            shape = RoundedCornerShape(50)
                        )
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onToggleRespectNavBarInset()
                        }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "手势栏避让:${if (state.respectNavBarInset) "开" else "关"}",
                        color = if (state.respectNavBarInset) colors.candidateHighlightText else colors.keyLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 5. Bottom Action Row: 重置位置与尺寸 + ✓ 完成
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            if (oneHandedMode != "off") {
                                callbacks.onSetOneHandedMode("off")
                            }
                            callbacks.onResetKeyboardDimensions()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "重置位置与尺寸",
                        color = colors.pillKeyContent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1.15f)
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
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun ResizeCompactStepperGroup(
    minusLabel: String,
    minusEnabled: Boolean,
    centerLabel: String,
    plusLabel: String,
    plusEnabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(50))
            .background(colors.composingPopupBg.copy(alpha = 0.92f))
            .border(0.6.dp, colors.divider, RoundedCornerShape(50))
            .padding(horizontal = 2.dp, vertical = 1.5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(34.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .alpha(if (minusEnabled) 1f else 0.35f)
                .clickable(enabled = minusEnabled, onClick = onMinus),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = minusLabel,
                color = colors.pillKeyContent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        Text(
            text = centerLabel,
            color = colors.keyLabel,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        Box(
            modifier = Modifier
                .width(34.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .alpha(if (plusEnabled) 1f else 0.35f)
                .clickable(enabled = plusEnabled, onClick = onPlus),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = plusLabel,
                color = colors.pillKeyContent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

/**
 * 1-Tap Quick-Schema Switcher & Keyboard Toggles Panel (`GboardOverlayPanel.QUICK_SCHEMAS`).
 * Displays all 8 input schemas (`microsoft`, `xiaohe`, `moqi`, `ziranma`, `sogou`, `quanpin`,
 * `wubi86`, `wubi_pinyin`) cleanly in a symmetric 2x4 grid (or scrollable 2-column grid when narrowed)
 * without vertical text clipping at any `keyboardHeightPercent` (`75%..130%`).
 */
@Composable
fun GboardQuickSchemasPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val allSchemas = remember { ShuangpinDecoder.SCHEMAS.values.toList() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(25.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "输入方案切换",
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .height(24.dp)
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
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 2.dp)
        ) {
            val cols = if (maxWidth < 310.dp) 2 else 4
            val schemaRows = remember(allSchemas, cols) { allSchemas.chunked(cols) }
            val rowSpacing = 4.dp
            val totalSpacing = rowSpacing * (schemaRows.size - 1).coerceAtLeast(0)
            val minRowHeight = if (cols == 4) 36.dp else 34.dp
            val rowHeight = ((maxHeight - totalSpacing) / schemaRows.size.coerceAtLeast(1))
                .coerceAtLeast(minRowHeight)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(rowSpacing)
            ) {
                schemaRows.forEach { rowSchemas ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(rowHeight),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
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
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = schema.name,
                                    color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                                    fontSize = if (cols == 4 && schema.name.length >= 6) 11.5.sp else 12.5.sp,
                                    lineHeight = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = when (schema.type) {
                                        SchemaType.QUANPIN -> "标准全拼"
                                        SchemaType.WUBI -> "形码 · ${schema.shortName}"
                                        SchemaType.SHUANGPIN -> "双拼 · ${schema.shortName}"
                                    },
                                    color = if (isSelected) {
                                        colors.modifierActiveContent.copy(alpha = 0.82f)
                                    } else {
                                        colors.keyHintLabel
                                    },
                                    fontSize = 9.5.sp,
                                    lineHeight = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                        if (rowSchemas.size < cols) {
                            Spacer(
                                modifier = Modifier
                                    .weight((cols - rowSchemas.size).toFloat())
                                    .fillMaxHeight()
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
                .height(27.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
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
            .clickable(onClick = onClick)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) colors.modifierActiveContent else colors.keyLabel,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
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
                .height(30.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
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
                    .width(38.dp)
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
                    .padding(horizontal = 9.dp),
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
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) colors.modifierActiveContent else colors.keyLabel,
            fontSize = 11.5.sp,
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

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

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
                        var repeatJob: Job? = null
                        try {
                            currentCallbacks.value.onKeyPressHaptic()
                            currentCallbacks.value.onBackspaceTap()
                            repeatJob = launch {
                                delay(380L)
                                while (isActive && pressed) {
                                    currentCallbacks.value.onBackspaceTap()
                                    delay(50L)
                                }
                            }
                            val up = waitForUpOrCancellation()
                            up?.consume()
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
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
