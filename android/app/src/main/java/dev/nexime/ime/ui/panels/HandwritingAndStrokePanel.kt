package dev.nexime.ime

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import kotlin.math.roundToInt

private data class StrokeKeySpec(
    val glyph: String,
    val label: String,
    val strokeChar: Char
)

private val FIVE_STROKE_ROW_1 = listOf(
    StrokeKeySpec("一", "横", 'h'),
    StrokeKeySpec("丨", "竖", 's'),
    StrokeKeySpec("丿", "撇", 'p')
)

private val FIVE_STROKE_ROW_2 = listOf(
    StrokeKeySpec("丶", "捺", 'n'),
    StrokeKeySpec("乙", "折", 'z'),
    StrokeKeySpec("*", "通配", '*')
)

private fun formatStrokeSequenceVisual(rawCode: String): String {
    if (rawCode.isEmpty()) return ""
    return buildString(rawCode.length) {
        for (ch in rawCode) {
            append(
                when (ch.lowercaseChar()) {
                    'h' -> '一'
                    's' -> '丨'
                    'p' -> '丿'
                    'n' -> '丶'
                    'z' -> '乙'
                    '*' -> '*'
                    else -> ch
                }
            )
        }
    }
}

/**
 * Dual-mode Handwriting Canvas (`手写`) & Offline 5-Stroke Keypad (`五笔画`) panel.
 * Adapts cleanly to both 75% portrait (`171dp`) and landscape (`156dp`) body heights with zero clipping.
 */
@Composable
fun NeximeHandwritingAndStrokePanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    bodyHeight: Dp,
    modifier: Modifier = Modifier,
    canvasOnly: Boolean = false
) {
    val isCompact = bodyHeight < 176.dp
    var activeTab by remember { mutableIntStateOf(0) } // 0 = 手写, 1 = 五笔画
    var completedStrokes by remember {
        mutableStateOf<List<List<HandwritingStrokeRecognizer.InkPoint>>>(emptyList())
    }
    var activeStroke by remember {
        mutableStateOf<List<HandwritingStrokeRecognizer.InkPoint>>(emptyList())
    }
    LaunchedEffect(state.handwritingClearEpoch) {
        completedStrokes = emptyList()
        activeStroke = emptyList()
    }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentCompletedStrokes = rememberUpdatedState(completedStrokes)

    val handwritingTabCd = stringResource(R.string.cd_handwriting_tab)
    val strokeTabCd = stringResource(R.string.cd_stroke_tab)
    val clearCanvasCd = stringResource(R.string.cd_handwriting_clear)
    val undoCd = stringResource(R.string.cd_toolbar_undo)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val spaceCd = stringResource(R.string.cd_key_space)
    val closeCd = stringResource(R.string.cd_panel_close)

    val fullScreen = state.handwritingFullScreen
    val topBarHeight = if (fullScreen) 40.dp else if (isCompact) 28.dp else 32.dp
    if (fullScreen) {
        DisposableEffect(Unit) {
            onDispose { currentCallbacks.value.onFullScreenHandwritingControlsPosition(null) }
        }
    }
    val visualStrokeSeq = remember(state.strokeInputCode) {
        formatStrokeSequenceVisual(state.strokeInputCode)
    }

    fun clearInk() {
        completedStrokes = emptyList()
        activeStroke = emptyList()
        callbacks.onStrokeClear()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (fullScreen) Modifier else Modifier.height(bodyHeight).background(colors.keyboardBg))
            .padding(horizontal = 6.dp, vertical = if (isCompact) 3.dp else 4.dp),
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
    ) {
        if (!canvasOnly) Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(topBarHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Tab 1: 手写
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(if (activeTab == 0) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        contentDescription = handwritingTabCd
                        selected = activeTab == 0
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        if (activeTab != 0) {
                            activeTab = 0
                            completedStrokes = emptyList()
                            activeStroke = emptyList()
                            callbacks.onStrokeClear()
                        }
                    }
                    .padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Handwriting,
                    contentDescription = null,
                    tint = if (activeTab == 0) colors.modifierActiveContent else colors.headerIcon,
                    modifier = Modifier.size(13.5.dp)
                )
                Text(
                    text = toolbarHandwritingLanguage(state.inputLanguage).menuLabel,
                    color = if (activeTab == 0) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            // Tab 2: 五笔画
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(if (activeTab == 1) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        contentDescription = strokeTabCd
                        selected = activeTab == 1
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        if (activeTab != 1) {
                            activeTab = 1
                            completedStrokes = emptyList()
                            activeStroke = emptyList()
                            callbacks.onStrokeClear()
                        }
                    }
                    .padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.StrokePen,
                    contentDescription = null,
                    tint = if (activeTab == 1) colors.modifierActiveContent else colors.headerIcon,
                    modifier = Modifier.size(13.5.dp)
                )
                Text(
                    text = "五笔画",
                    color = if (activeTab == 1) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            if (activeTab == 0) {
                Spacer(Modifier.weight(1f))
                HandwritingModeButton(state, callbacks, colors, Modifier.height(topBarHeight), isCompact)
            } else if (state.handwritingCandidates.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = if (activeTab == 0) "在下方手写识别" else "点击笔画查字",
                        color = colors.keyHintLabel,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                LazyRow(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(
                        items = state.handwritingCandidates,
                        key = { it.id }
                    ) { cand ->
                        Row(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.letterKeyBg)
                                .border(0.6.dp, colors.divider.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = if (cand.comment.isNotEmpty()) {
                                        "${cand.text} ${cand.comment}"
                                    } else {
                                        cand.text
                                    }
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    completedStrokes = emptyList()
                                    activeStroke = emptyList()
                                    callbacks.onCommitHandwritingCandidate(cand)
                                }
                                .padding(horizontal = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = cand.text,
                                color = colors.candidateText,
                                fontSize = if (isCompact) 14.5.sp else 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                            if (cand.comment.isNotEmpty()) {
                                Text(
                                    text = cand.comment,
                                    color = colors.keyHintLabel,
                                    fontSize = 9.5.sp,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // Back to keyboard CloseX
            Box(
                modifier = Modifier
                    .size(width = 30.dp, height = topBarHeight)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = closeCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onExitHandwriting()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.CloseX,
                    contentDescription = null,
                    tint = colors.pillKeyContent,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        // 2. Main Body: Tab 0 Handwriting Ink Canvas OR Tab 1 Offline 5-Stroke Keypad
        if (canvasOnly || activeTab == 0) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val railWidth = if (isCompact) 58.dp else 64.dp
                // Smooth Multi-Stroke Ink Canvas
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (fullScreen) Modifier else Modifier.padding(end = railWidth + 6.dp))
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (fullScreen) colors.composingPopupBg.copy(alpha = 0.24f) else colors.composingPopupBg)
                        .border(0.8.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                ) {
                    val inkColor = colors.keyLabel
                    val guideColor = colors.divider.copy(alpha = 0.35f)
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("handwriting_canvas")
                            .pointerInput(state.handwritingClearEpoch) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    currentCallbacks.value.onHandwritingStrokeStarted()
                                    down.consume()
                                    val strokePoints = ArrayList<HandwritingStrokeRecognizer.InkPoint>(32)
                                    strokePoints.add(
                                        HandwritingStrokeRecognizer.InkPoint(down.position.x, down.position.y)
                                    )
                                    activeStroke = strokePoints.toList()

                                    var pointerDown = true
                                    while (pointerDown) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                            ?: event.changes.firstOrNull()
                                        if (change == null) {
                                            pointerDown = false
                                            break
                                        }
                                        if (!change.pressed) {
                                            val last = strokePoints.last()
                                            if (hypot(change.position.x - last.x, change.position.y - last.y) >= 1.5f) {
                                                strokePoints.add(
                                                    HandwritingStrokeRecognizer.InkPoint(
                                                        change.position.x,
                                                        change.position.y
                                                    )
                                                )
                                            }
                                            change.consume()
                                            pointerDown = false
                                        } else {
                                            val last = strokePoints.last()
                                            if (hypot(change.position.x - last.x, change.position.y - last.y) >= 2.0f) {
                                                strokePoints.add(
                                                    HandwritingStrokeRecognizer.InkPoint(
                                                        change.position.x,
                                                        change.position.y
                                                    )
                                                )
                                                activeStroke = strokePoints.toList()
                                            }
                                            change.consume()
                                        }
                                    }

                                    if (strokePoints.isNotEmpty()) {
                                        val updated = currentCompletedStrokes.value + listOf(strokePoints.toList())
                                        completedStrokes = updated
                                        activeStroke = emptyList()
                                        currentCallbacks.value.onHandwritingStrokesUpdated(updated)
                                    } else {
                                        activeStroke = emptyList()
                                    }
                                }
                            }
                    ) {
                        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        drawLine(
                            color = guideColor,
                            start = Offset(12.dp.toPx(), cy),
                            end = Offset(size.width - 12.dp.toPx(), cy),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dash
                        )
                        drawLine(
                            color = guideColor,
                            start = Offset(cx, 10.dp.toPx()),
                            end = Offset(cx, size.height - 10.dp.toPx()),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dash
                        )

                        val strokePx = 3.5.dp.toPx()
                        val inkStyle = Stroke(
                            width = strokePx,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )

                        fun drawSmoothStroke(pts: List<HandwritingStrokeRecognizer.InkPoint>) {
                            if (pts.isEmpty()) return
                            if (pts.size == 1) {
                                drawCircle(
                                    color = inkColor,
                                    radius = strokePx * 0.52f,
                                    center = Offset(pts[0].x, pts[0].y)
                                )
                                return
                            }
                            val path = Path().apply {
                                moveTo(pts[0].x, pts[0].y)
                                if (pts.size == 2) {
                                    lineTo(pts[1].x, pts[1].y)
                                } else {
                                    for (i in 1 until pts.lastIndex) {
                                        val midX = (pts[i].x + pts[i + 1].x) * 0.5f
                                        val midY = (pts[i].y + pts[i + 1].y) * 0.5f
                                        quadraticTo(pts[i].x, pts[i].y, midX, midY)
                                    }
                                    val last = pts.last()
                                    lineTo(last.x, last.y)
                                }
                            }
                            drawPath(path = path, color = inkColor, style = inkStyle)
                        }

                        completedStrokes.forEach { drawSmoothStroke(it) }
                        if (activeStroke.isNotEmpty()) {
                            drawSmoothStroke(activeStroke)
                        }
                    }

                    if (completedStrokes.isEmpty() && activeStroke.isEmpty()) {
                        Text(
                            text = if (state.inputLanguage.handwritingScript() == HandwritingScript.JAPANESE ||
                                state.inputLanguage == NeximeInputLanguage.JAPANESE
                            ) "手書き" else "手写区",
                            color = colors.keyHintLabel.copy(alpha = 0.45f),
                            fontSize = if (isCompact) 14.sp else 16.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .width(railWidth)
                        .then(if (fullScreen) Modifier.padding(4.dp).height(bodyHeight.coerceAtMost(192.dp))
                            else Modifier.fillMaxHeight()),
                    verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
                ) {
                    HandwritingRailButton(
                        label = stringResource(R.string.handwriting_clear),
                        contentDescription = clearCanvasCd,
                        bg = colors.modifierKeyBg,
                        fg = colors.keyLabel,
                        isCompact = isCompact,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            clearInk()
                        }
                    )
                    HandwritingRailButton(
                        label = stringResource(R.string.handwriting_undo),
                        contentDescription = undoCd,
                        bg = colors.modifierKeyBg,
                        fg = colors.keyLabel,
                        isCompact = isCompact,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            if (completedStrokes.isNotEmpty()) {
                                val trimmed = completedStrokes.dropLast(1)
                                completedStrokes = trimmed
                                activeStroke = emptyList()
                                if (trimmed.isEmpty()) {
                                    callbacks.onStrokeClear()
                                } else {
                                    callbacks.onHandwritingStrokesUpdated(trimmed)
                                }
                            }
                        }
                    )
                    NeximeRepeatableActionSurface(
                        slotKey = "hw_canvas_backspace",
                        normalBg = colors.modifierKeyBg,
                        pressedBg = colors.modifierKeyPressedBg,
                        shape = RoundedCornerShape(9.dp),
                        contentDescription = backspaceCd,
                        onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                        onFire = {
                            if (completedStrokes.isNotEmpty() || activeStroke.isNotEmpty()) clearInk()
                            callbacks.onBackspaceTap()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = NeximeIcons.Backspace,
                            contentDescription = null,
                            tint = colors.keyLabel,
                            modifier = Modifier.size(if (isCompact) 16.dp else 18.dp)
                        )
                    }
                    HandwritingRailButton(
                        label = stringResource(R.string.handwriting_space),
                        contentDescription = spaceCd,
                        bg = colors.pillKeyBg,
                        fg = colors.pillKeyContent,
                        isCompact = isCompact,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            if (completedStrokes.isNotEmpty() || activeStroke.isNotEmpty()) clearInk()
                            callbacks.onSpaceTap()
                        }
                    )
                }
            }
            if (canvasOnly) {
                if (fullScreen) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                            .onGloballyPositioned {
                                callbacks.onFullScreenHandwritingControlsPosition(it.positionInWindow().y.roundToInt())
                            }
                            .clip(RoundedCornerShape(9.dp)).background(colors.headerBg),
                        contentAlignment = Alignment.Center
                    ) {
                        if (state.candidates.firstOrNull()?.source == "handwriting") {
                            NeximeCandidateStrip(state, callbacks)
                        }
                    }
                }
                val comma = if (toolbarHandwritingLanguage(state.inputLanguage) == NeximeInputLanguage.JAPANESE_HANDWRITING) "、" else "，"
                Row(
                    modifier = Modifier.fillMaxWidth().height(topBarHeight),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val controls: List<Pair<String, () -> Unit>> = listOf(
                        comma to { callbacks.onCommitSymbolText(comma) },
                        "。" to { callbacks.onCommitSymbolText("。") },
                        stringResource(R.string.handwriting_enter) to { callbacks.onEnterTap() },
                        stringResource(R.string.handwriting_exit) to { callbacks.onExitHandwriting() }
                    )
                    for ((label, action) in controls) {
                        HandwritingRailButton(
                            label = label,
                            contentDescription = label,
                            bg = colors.modifierKeyBg,
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        ) {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            if (completedStrokes.isNotEmpty() || activeStroke.isNotEmpty()) clearInk()
                            action()
                        }
                    }
                    HandwritingModeButton(state, callbacks, colors, Modifier.weight(1.45f).fillMaxHeight(), isCompact)
                }
            }
        } else {
            // Tab 2: Offline Guaranteed 5-Stroke Keypad
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
            ) {
                // Current stroke sequence bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isCompact) 22.dp else 24.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.composingPopupBg)
                        .border(0.5.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (visualStrokeSeq.isNotEmpty()) {
                            "笔画：$visualStrokeSeq"
                        } else {
                            "按笔顺点击：横一 竖丨 撇丿 捺丶 折乙"
                        },
                        color = if (visualStrokeSeq.isNotEmpty()) colors.candidateHighlightText else colors.keyHintLabel,
                        fontSize = 11.sp,
                        fontWeight = if (visualStrokeSeq.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (state.strokeInputCode.isNotEmpty()) {
                        Text(
                            text = "${state.strokeInputCode.length}画",
                            color = colors.keyHintLabel,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }
                }

                // 3x2 Stroke Keys + Right Action Rail
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(if (isCompact) 4.dp else 5.dp)
                    ) {
                        listOf(FIVE_STROKE_ROW_1, FIVE_STROKE_ROW_2).forEach { rowSpecs ->
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                rowSpecs.forEach { spec ->
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.letterKeyBg)
                                            .border(
                                                width = 0.6.dp,
                                                color = colors.divider.copy(alpha = 0.65f),
                                                shape = RoundedCornerShape(10.dp)
                                            )
                                            .semantics(mergeDescendants = true) {
                                                role = Role.Button
                                                contentDescription = "${spec.label} ${spec.glyph}"
                                            }
                                            .clickable {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                callbacks.onStrokeKeyTap(spec.strokeChar)
                                            },
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = spec.glyph,
                                            color = colors.keyLabel,
                                            fontSize = if (isCompact) 16.sp else 19.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            lineHeight = if (isCompact) 18.sp else 21.sp,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = spec.label,
                                            color = colors.keyHintLabel,
                                            fontSize = 9.5.sp,
                                            lineHeight = 11.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Right action rail: 退笔 / 清空 / 退格
                    Column(
                        modifier = Modifier
                            .width(if (isCompact) 60.dp else 68.dp)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
                    ) {
                        HandwritingRailButton(
                            label = "退笔",
                            contentDescription = undoCd,
                            bg = colors.modifierKeyBg,
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            onClick = {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onStrokeBackspace()
                            }
                        )
                        HandwritingRailButton(
                            label = "清空",
                            contentDescription = clearCanvasCd,
                            bg = colors.modifierKeyBg,
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            onClick = {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onStrokeClear()
                            }
                        )
                        NeximeRepeatableActionSurface(
                            slotKey = "stroke_pad_backspace",
                            normalBg = colors.pillKeyBg,
                            pressedBg = colors.pillKeyPressedBg,
                            shape = RoundedCornerShape(9.dp),
                            contentDescription = backspaceCd,
                            onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                            onFire = { callbacks.onBackspaceTap() },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = NeximeIcons.Backspace,
                                contentDescription = null,
                                tint = colors.pillKeyContent,
                                modifier = Modifier.size(if (isCompact) 16.dp else 18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HandwritingModeButton(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    modifier: Modifier,
    isCompact: Boolean
) {
    val label = stringResource(if (state.handwritingFullScreen) R.string.handwriting_half_screen else R.string.handwriting_full_screen)
    HandwritingRailButton(
        label = label,
        contentDescription = label,
        bg = colors.pillKeyBg,
        fg = colors.pillKeyContent,
        isCompact = isCompact,
        modifier = modifier.widthIn(min = 76.dp)
    ) {
        callbacks.onKeyHaptic(KeyHapticKind.TAP)
        callbacks.onToggleHandwritingFullScreen()
    }
}

@Composable
private fun HandwritingRailButton(
    label: String,
    contentDescription: String,
    bg: Color,
    fg: Color,
    isCompact: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = if (isCompact) 11.sp else 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}
