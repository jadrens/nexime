package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Minimalist Icon-First In-Keyboard Material 3 Reposition, Width, Height & Bottom-Chin Overlay
 * (`NeximeOverlayPanel.RESIZE`).
 */
@Composable
fun NeximeResizeOverlayPanel(
    state: NeximeUiState,
    baseBodyDp: Float,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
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

    val dragKeyboardPosCd = stringResource(R.string.cd_drag_keyboard_pos)
    val navBarClearanceCd = stringResource(R.string.cd_nav_bar_clearance)
    val resetDimensionsCd = stringResource(R.string.cd_reset_dimensions)
    val doneCd = stringResource(R.string.cd_done)

    val signedOffsetLabel = when {
        effectiveOffsetX > 0 -> "+${effectiveOffsetX}dp"
        else -> "${effectiveOffsetX}dp"
    }

    BoxWithConstraints(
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
        val isFloating = state.floatingMode
        val dockedControlsAlpha = if (isFloating) 0.45f else 1f
        val isCompactLandscape = maxHeight < 185.dp
        val stepperRowHeight = if (isCompactLandscape) 22.dp else 26.dp
        val presetRowHeight = if (isCompactLandscape) 21.dp else 24.dp
        val actionRowHeight = if (isCompactLandscape) 24.dp else 27.dp
        val rowSpacing = if (isCompactLandscape) 2.5.dp else 3.5.dp
        val telemetryText = if (isFloating) {
            stringResource(R.string.keyboard_drag_the_bottom_handle_to_move_the_floating_keyboard)
        } else {
            "$signedOffsetLabel · ${state.bottomPaddingDp}dp · ${effectiveWidthPct}% × ${state.keyboardHeightPercent}%"
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isCompactLandscape) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            verticalArrangement = Arrangement.spacedBy(rowSpacing)
        ) {
            // 1. 2D Free-Move Drag Pad (horizontal -> keyboardOffsetXDp clamped to in-screen slack, vertical -> bottomPaddingDp 0..96)
            val dragPadBaseModifier = (
                if (isCompactLandscape) {
                    Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                } else {
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                }
                )
                .alpha(if (isFloating) 0.72f else 1f)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.composingPopupBg.copy(alpha = 0.94f))
                .border(
                    width = 1.dp,
                    color = colors.candidateHighlightText.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp)
                )
                .onGloballyPositioned { dragPadCoords = it }
                .then(
                    if (isFloating) {
                        Modifier
                    } else {
                        Modifier.pointerInput(oneDpPx) {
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
                    }
                )
                .padding(horizontal = 8.dp, vertical = 3.dp)

            if (isCompactLandscape) {
                Row(
                    modifier = dragPadBaseModifier,
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = NeximeIcons.MoveFourWay,
                        contentDescription = dragKeyboardPosCd,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = telemetryText,
                        color = colors.keyHintLabel,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Column(
                    modifier = dragPadBaseModifier,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.MoveFourWay,
                        contentDescription = dragKeyboardPosCd,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = telemetryText,
                        color = colors.keyHintLabel,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 2. Width (72%..100%) & Height (75%..130%) Icon-First Stepper Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(stepperRowHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                ResizeIconStepperGroup(
                    metricIcon = NeximeIcons.ResizeWidth,
                    minusIcon = NeximeIcons.MinusIcon,
                    minusEnabled = !isFloating && effectiveWidthPct > 72,
                    centerValue = "${effectiveWidthPct}%",
                    plusIcon = NeximeIcons.PlusAdd,
                    plusEnabled = !isFloating && effectiveWidthPct < 100,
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
                    modifier = Modifier
                        .weight(1f)
                        .alpha(dockedControlsAlpha)
                )

                ResizeIconStepperGroup(
                    metricIcon = NeximeIcons.ResizeHeight,
                    minusIcon = NeximeIcons.MinusIcon,
                    minusEnabled = state.keyboardHeightPercent > 75,
                    centerValue = "${state.keyboardHeightPercent}%",
                    plusIcon = NeximeIcons.PlusAdd,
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

            // 3. Horizontal Offset & Bottom Chin Icon-First Stepper Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(stepperRowHeight)
                    .alpha(dockedControlsAlpha),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                ResizeIconStepperGroup(
                    metricIcon = NeximeIcons.SwapHoriz,
                    minusIcon = NeximeIcons.ChevronLeft,
                    minusEnabled = !isFloating && effectiveOffsetX > -effectiveMaxOffsetX,
                    centerValue = signedOffsetLabel,
                    plusIcon = NeximeIcons.ChevronRight,
                    plusEnabled = !isFloating && effectiveOffsetX < effectiveMaxOffsetX,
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

                ResizeIconStepperGroup(
                    metricIcon = NeximeIcons.BottomPadding,
                    minusIcon = NeximeIcons.MinusIcon,
                    minusEnabled = !isFloating && state.bottomPaddingDp > 0,
                    centerValue = "${state.bottomPaddingDp}dp",
                    plusIcon = NeximeIcons.PlusAdd,
                    plusEnabled = !isFloating && state.bottomPaddingDp < 96,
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

            // 4. Bottom Spacing Presets (0, 16, 32, 48) + Pure-Icon NavBar Inset Toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(presetRowHeight)
                    .alpha(dockedControlsAlpha),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                BOTTOM_SPACING_PRESETS.forEach { presetDp ->
                    val selected = state.bottomPaddingDp == presetDp
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (selected) colors.modifierActiveBg else colors.modifierKeyBg)
                            .clickable(enabled = !isFloating) {
                                callbacks.onKeyPressHaptic()
                                callbacks.onUpdateBottomPaddingDp(presetDp)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = presetDp.toString(),
                            color = if (selected) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 10.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(0.9f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (state.respectNavBarInset) {
                                colors.modifierActiveBg.copy(alpha = 0.24f)
                            } else {
                                colors.modifierKeyBg
                            }
                        )
                        .border(
                            width = 0.7.dp,
                            color = if (state.respectNavBarInset) colors.actionKeyBg else colors.divider,
                            shape = RoundedCornerShape(50)
                        )
                        .clickable(enabled = !isFloating) {
                            callbacks.onKeyPressHaptic()
                            callbacks.onToggleRespectNavBarInset()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.NavBarInset,
                        contentDescription = navBarClearanceCd,
                        tint = if (state.respectNavBarInset) colors.candidateHighlightText else colors.keyHintLabel,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            // 5. Bottom Pure-Icon Action Row: ResetUndo + CheckDone
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(actionRowHeight),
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
                    Icon(
                        imageVector = NeximeIcons.ResetUndo,
                        contentDescription = resetDimensionsCd,
                        tint = colors.pillKeyContent,
                        modifier = Modifier.size(16.5.dp)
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
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CheckDone,
                        contentDescription = doneCd,
                        tint = colors.actionKeyContent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ResizeIconStepperGroup(
    metricIcon: ImageVector,
    minusIcon: ImageVector,
    minusEnabled: Boolean,
    centerValue: String,
    plusIcon: ImageVector,
    plusEnabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val decreaseCd = stringResource(R.string.cd_decrease)
    val increaseCd = stringResource(R.string.cd_increase)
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
                .width(30.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .alpha(if (minusEnabled) 1f else 0.3f)
                .clickable(enabled = minusEnabled, onClick = onMinus),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = minusIcon,
                contentDescription = decreaseCd,
                tint = colors.pillKeyContent,
                modifier = Modifier.size(14.dp)
            )
        }

        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = metricIcon,
                contentDescription = null,
                tint = colors.keyHintLabel,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(3.dp))
            Text(
                text = centerValue,
                color = colors.keyLabel,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Box(
            modifier = Modifier
                .width(30.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .alpha(if (plusEnabled) 1f else 0.3f)
                .clickable(enabled = plusEnabled, onClick = onPlus),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = plusIcon,
                contentDescription = increaseCd,
                tint = colors.pillKeyContent,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
internal fun NeximeLanguagesPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val closeCd = stringResource(R.string.cd_close)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = stringResource(R.string.keyboard_languages),
                color = colors.keyLabel,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Row(
                modifier = Modifier
                    .height(24.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .border(0.6.dp, colors.divider, RoundedCornerShape(50))
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        callbacks.onShowInputMethodPicker()
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Globe,
                    contentDescription = null,
                    tint = colors.candidateHighlightText,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = stringResource(R.string.keyboard_switch_input_method),
                    color = colors.pillKeyContent,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            Box(
                modifier = Modifier
                    .size(width = 30.dp, height = 24.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.CloseX,
                    contentDescription = closeCd,
                    tint = colors.pillKeyContent,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        // Compact 3-way Language Switcher (中 / En / 日) + Keyboard toggles row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(27.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LanguageToggleChip(
                label = stringResource(R.string.keyboard_chinese),
                active = state.inputLanguage == NeximeInputLanguage.CHINESE,
                modifier = Modifier.weight(0.75f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE)
                }
            )
            LanguageToggleChip(
                label = stringResource(R.string.keyboard_english),
                active = state.inputLanguage == NeximeInputLanguage.ENGLISH,
                modifier = Modifier.weight(0.75f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onSelectInputLanguage(NeximeInputLanguage.ENGLISH)
                }
            )
            if (state.hideJapaneseInput) {
                LanguageToggleChip(
                    label = stringResource(R.string.keyboard_show_japanese),
                    active = false,
                    modifier = Modifier.weight(0.95f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetHideJapaneseInput(false)
                    }
                )
            } else {
                LanguageToggleChip(
                    label = stringResource(R.string.keyboard_japanese),
                    active = state.inputLanguage == NeximeInputLanguage.JAPANESE,
                    modifier = Modifier.weight(0.75f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSelectInputLanguage(NeximeInputLanguage.JAPANESE)
                    },
                    onLongClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetHideJapaneseInput(true)
                    }
                )
            }
            LanguageToggleChip(
                label = "123",
                active = state.showNumberRow,
                modifier = Modifier.weight(0.8f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleNumberRow()
                }
            )
            LanguageToggleChip(
                label = if (state.traditionalChinese) stringResource(R.string.keyboard_traditional) else stringResource(R.string.keyboard_simplified),
                active = state.traditionalChinese,
                modifier = Modifier.weight(1.15f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleChineseScript()
                }
            )
            LanguageToggleChip(
                label = stringResource(R.string.keyboard_hints),
                active = state.showShuangpinHints,
                modifier = Modifier.weight(0.95f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onToggleShuangpinHints()
                }
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(27.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for (language in handwritingInputLanguages(state.hideJapaneseInput)) {
                LanguageToggleChip(
                    label = stringResource(language.menuLabelRes),
                    active = state.inputLanguage == language,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSelectInputLanguage(language)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                )
            }
        }
    }
}

@Composable
private fun LanguageToggleChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val colors = LocalNeximeColors.current
    val tint = if (active) colors.modifierActiveContent else colors.keyLabel
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(50))
            .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
            .then(clickModifier)
            .padding(horizontal = 5.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1
        )
    }
}
