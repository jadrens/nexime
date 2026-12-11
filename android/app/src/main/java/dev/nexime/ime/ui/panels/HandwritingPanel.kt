package dev.nexime.ime

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
fun NeximeHandwritingPanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    bodyHeight: Dp,
    modifier: Modifier = Modifier,
    canvasOnly: Boolean = false
) {
    val isCompact = bodyHeight < 176.dp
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

    val handwritingCd = stringResource(R.string.cd_tool_handwriting)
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

    fun clearInk() {
        completedStrokes = emptyList()
        activeStroke = emptyList()
        callbacks.onHandwritingStrokesUpdated(emptyList())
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
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 4.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = handwritingCd
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Handwriting,
                    contentDescription = null,
                    tint = colors.headerIcon,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = toolbarHandwritingLanguage(state.inputLanguage).menuLabel,
                    color = colors.keyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            HandwritingModeButton(state, callbacks, colors, Modifier.height(topBarHeight), isCompact)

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
                                callbacks.onHandwritingStrokesUpdated(emptyList())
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
