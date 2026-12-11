package dev.nexime.ime

import android.content.res.Configuration
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import java.util.Locale
import kotlin.math.abs

/**
 * Root NexIME Material 3 IME composable:
 * - Clamped `LocalDensity.fontScale` (`0.85..1.15f`) to prevent keycap clipping at large system font sizes
 * - Responsive Portrait & Landscape height via [computeResponsiveKeyboardBodyDp]
 * - True Floating / Undocked keyboard mode with transparent pass-through backdrop, 2D drag handle,
 *   and live `onFloatingBoundsChanged` touchable-region reporting
 * - Narrowed / One-Handed modes with clean pass-through gutters
 * - Borderless Material You keycaps, color presets, and dark-slate Incognito palette
 */
@Composable
fun NeximeImeRoot(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    inlineAutofillViews: List<View> = emptyList(),
    englishModeFeedback: String? = null,
    rmsLevelProvider: () -> Float = { state.voiceState.rmsLevel }
) {
    val palette = rememberNeximeColorPalette(
        themeMode = state.themeMode,
        colorPreset = state.colorPreset,
        showKeyBorders = state.showKeyBorders,
        isIncognito = state.isIncognito
    )
    val hostView = LocalView.current
    val lifecycleOwner = hostView.findViewTreeLifecycleOwner()
    val configuration = LocalConfiguration.current
    val rawDensity = LocalDensity.current
    val clampedDensity = remember(rawDensity) {
        Density(
            density = rawDensity.density,
            fontScale = rawDensity.fontScale.coerceIn(0.85f, 1.15f)
        )
    }
    var gestureResetEpoch by remember { mutableIntStateOf(0) }
    val currentCallbacks = rememberUpdatedState(callbacks)

    LaunchedEffect(configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        gestureResetEpoch++
    }

    DisposableEffect(hostView, lifecycleOwner) {
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                gestureResetEpoch++
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                gestureResetEpoch++
            }
        }
        hostView.addOnAttachStateChangeListener(attachListener)
        lifecycleOwner?.lifecycle?.addObserver(lifecycleObserver)
        onDispose {
            hostView.removeOnAttachStateChangeListener(attachListener)
            lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
            currentCallbacks.value.onFloatingBoundsChanged(null)
        }
    }

    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val screenHeightDp = configuration.screenHeightDp
    val screenWidthDp = configuration.screenWidthDp
    val headerHeight = if (isLandscape) 38.dp else 44.dp
    val gutterHeaderHeight = computeEffectiveHeaderHeight(
        state = state,
        baseHeaderHeight = headerHeight,
        hasActiveInlineAutofill = state.rawInput.isEmpty() &&
            inlineAutofillViews.isNotEmpty() &&
            state.overlayPanel == NeximeOverlayPanel.NONE &&
            state.undoChipLabel == null
    )
    val showT9Active = usesChineseT9(state.inputLanguage, state.inputMode, state.layer, state.schema.type)
    val effectiveShowNumberRow = state.showNumberRow && state.layer == NeximeLayer.PRIME && !showT9Active
    val baseBodyDp = if (effectiveShowNumberRow) 262f else 228f
    val responsiveBodyDp = computeResponsiveKeyboardBodyDp(
        basePortraitDp = 228f,
        heightPercent = state.keyboardHeightPercent,
        screenHeightDp = screenHeightDp,
        isLandscape = isLandscape,
        showNumberRow = effectiveShowNumberRow
    )
    val bodyHeight = responsiveBodyDp.dp
    val preeditExtraHeight = if (!state.inlineComposing && state.composingPreedit.isNotEmpty()) 28.dp else 0.dp
    val clampedBottomDp = state.bottomPaddingDp.coerceIn(0, 96)
    val chinHeight = if (clampedBottomDp > 0) clampedBottomDp.coerceAtLeast(24).dp else 0.dp
    val oneHanded = state.oneHandedMode.trim().lowercase(Locale.ROOT)
    val widthFraction = state.keyboardWidthPercent.coerceIn(72, 100) / 100f
    val isNarrowedDocked = !state.floatingMode && oneHanded == "off" && widthFraction < 0.999f

    LaunchedEffect(state.floatingMode, isNarrowedDocked) {
        if (!state.floatingMode && !isNarrowedDocked) {
            currentCallbacks.value.onFloatingBoundsChanged(null)
        }
    }

    val latestVoiceState = rememberUpdatedState(state.voiceState)
    val latestRmsProvider = rememberUpdatedState(rmsLevelProvider)
    val voiceHoldMeter = remember {
        VoiceHoldMeter(level = { latestRmsProvider.value() }, status = { latestVoiceState.value.status })
    }

    CompositionLocalProvider(
        LocalDensity provides clampedDensity,
        LocalNeximeColors provides palette,
        LocalGestureResetEpoch provides gestureResetEpoch,
        LocalVoiceHoldMeter provides voiceHoldMeter
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .neximeImeEnterMotion()
        ) {
        if (state.handwritingFullScreen) {
            NeximeHandwritingPanel(
                state = state,
                callbacks = callbacks,
                colors = palette,
                bodyHeight = bodyHeight,
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                canvasOnly = true
            )
        } else if (state.floatingMode) {
            NeximeFloatingKeyboardHost(
                state = state,
                isLandscape = isLandscape,
                baseBodyDp = baseBodyDp,
                bodyHeight = bodyHeight,
                headerHeight = headerHeight,
                screenWidthDp = screenWidthDp,
                inlineAutofillViews = inlineAutofillViews,
                rmsLevelProvider = rmsLevelProvider,
                callbacks = callbacks
            )
        } else {
            val rootBg = if (isNarrowedDocked) Color.Transparent else palette.keyboardBg
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(rootBg)
                    .then(if (state.respectNavBarInset) Modifier.navigationBarsPadding() else Modifier)
            ) {
                when (oneHanded) {
                    "left" -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Bottom
                        ) {
                            NeximeDockedKeyboardColumn(
                                state = state,
                                isLandscape = isLandscape,
                                baseBodyDp = baseBodyDp,
                                bodyHeight = bodyHeight,
                                headerHeight = headerHeight,
                                inlineAutofillViews = inlineAutofillViews,
                                rmsLevelProvider = rmsLevelProvider,
                                callbacks = callbacks,
                                modifier = Modifier.weight(0.82f)
                            )
                            NeximeOneHandedSideGutter(
                                isDockedLeft = true,
                                gutterHeight = bodyHeight + gutterHeaderHeight + preeditExtraHeight,
                                callbacks = callbacks,
                                modifier = Modifier.weight(0.18f)
                            )
                        }
                        if (clampedBottomDp > 0) {
                            NeximeBottomChinTrackpad(
                                clampedBottomDp = clampedBottomDp,
                                chinHeight = chinHeight,
                                isResizeActive = state.overlayPanel == NeximeOverlayPanel.RESIZE,
                                callbacks = callbacks
                            )
                        }
                    }
                    "right" -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Bottom
                        ) {
                            NeximeOneHandedSideGutter(
                                isDockedLeft = false,
                                gutterHeight = bodyHeight + gutterHeaderHeight + preeditExtraHeight,
                                callbacks = callbacks,
                                modifier = Modifier.weight(0.18f)
                            )
                            NeximeDockedKeyboardColumn(
                                state = state,
                                isLandscape = isLandscape,
                                baseBodyDp = baseBodyDp,
                                bodyHeight = bodyHeight,
                                headerHeight = headerHeight,
                                inlineAutofillViews = inlineAutofillViews,
                                rmsLevelProvider = rmsLevelProvider,
                                callbacks = callbacks,
                                modifier = Modifier.weight(0.82f)
                            )
                        }
                        if (clampedBottomDp > 0) {
                            NeximeBottomChinTrackpad(
                                clampedBottomDp = clampedBottomDp,
                                chinHeight = chinHeight,
                                isResizeActive = state.overlayPanel == NeximeOverlayPanel.RESIZE,
                                callbacks = callbacks
                            )
                        }
                    }
                    else -> {
                        val clampedOffsetXDp = state.keyboardOffsetXDp.coerceIn(-80, 80)

                        BoxWithConstraints(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            val safeOffsetX = if (maxWidth != Dp.Infinity && maxWidth > 0.dp) {
                                val maxAbsOffset = ((maxWidth * (1f - widthFraction)) / 2f).coerceAtLeast(0.dp)
                                clampedOffsetXDp.dp.coerceIn(-maxAbsOffset, maxAbsOffset)
                            } else {
                                0.dp
                            }
                            val isNarrowedOrShifted = widthFraction < 0.999f || abs(safeOffsetX.value) > 0.5f

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth(widthFraction)
                                    .offset(x = safeOffsetX)
                                    .then(
                                        if (isNarrowedDocked) {
                                            Modifier.onGloballyPositioned { coords ->
                                                currentCallbacks.value.onFloatingBoundsChanged(
                                                    coords.boundsInWindow().toAndroidRect()
                                                )
                                            }
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .then(
                                        if (isNarrowedOrShifted) {
                                            Modifier
                                                .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                                                .background(palette.keyboardBg)
                                                .border(
                                                    width = 0.7.dp,
                                                    color = palette.divider.copy(alpha = 0.7f),
                                                    shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
                                                )
                                        } else {
                                            Modifier.background(palette.keyboardBg)
                                        }
                                    )
                            ) {
                                NeximeDockedKeyboardColumn(
                                    state = state,
                                    isLandscape = isLandscape,
                                    baseBodyDp = baseBodyDp,
                                    bodyHeight = bodyHeight,
                                    headerHeight = headerHeight,
                                    inlineAutofillViews = inlineAutofillViews,
                                    rmsLevelProvider = rmsLevelProvider,
                                    callbacks = callbacks,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                if (clampedBottomDp > 0) {
                                    NeximeBottomChinTrackpad(
                                        clampedBottomDp = clampedBottomDp,
                                        chinHeight = chinHeight,
                                        isResizeActive = state.overlayPanel == NeximeOverlayPanel.RESIZE,
                                        callbacks = callbacks
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
            if (englishModeFeedback != null) {
                Text(
                    text = englishModeFeedback,
                    color = palette.popupText,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                        .shadow(3.dp, RoundedCornerShape(20.dp))
                        .background(palette.popupBg, RoundedCornerShape(20.dp))
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Immutable
private data class ImeBodyToken(
    val panel: NeximeOverlayPanel,
    val moreCandidates: Boolean
)

private fun imeBodyToken(state: NeximeUiState): ImeBodyToken {
    val panel = when (state.overlayPanel) {
        NeximeOverlayPanel.NONE, NeximeOverlayPanel.RESIZE -> NeximeOverlayPanel.NONE
        else -> state.overlayPanel
    }
    val moreCandidates = panel == NeximeOverlayPanel.NONE && !state.inputLanguage.isHandwriting &&
        state.moreCandidatesExpanded &&
        (state.candidates.isNotEmpty() || state.asyncCandidates.isNotEmpty())
    return ImeBodyToken(panel = panel, moreCandidates = moreCandidates)
}

@Immutable
private data class KeyLayerToken(
    val t9: Boolean,
    val layer: NeximeLayer
)

private fun KeyLayerToken.motionRank(): Int = when {
    t9 -> 0
    layer == NeximeLayer.SYMBOL_1 -> 2
    layer == NeximeLayer.SYMBOL_2 -> 3
    layer == NeximeLayer.DIGIT -> 4
    else -> 1
}

@Composable
private fun NeximeFloatingKeyboardHost(
    state: NeximeUiState,
    isLandscape: Boolean,
    baseBodyDp: Float,
    bodyHeight: Dp,
    headerHeight: Dp,
    screenWidthDp: Int,
    inlineAutofillViews: List<View>,
    rmsLevelProvider: () -> Float,
    callbacks: NeximeKeyboardCallbacks
) {
    val palette = LocalNeximeColors.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val dockCd = stringResource(R.string.cd_toolbar_floating)
    val floatWidthDp = remember(screenWidthDp) {
        if (screenWidthDp > 0) (screenWidthDp * 0.84f).coerceIn(280f, 360f) else 320f
    }
    val floatingShape = remember { RoundedCornerShape(20.dp) }
    val liftBottomDp = (-state.floatingOffsetYDp).coerceIn(0, 260).dp
    var dragHandleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    fun toStableScreenPos(coords: LayoutCoordinates, localPos: Offset): Offset {
        val inWin = coords.localToWindow(localPos)
        val winLoc = IntArray(2)
        runCatching { hostView.rootView.getLocationOnScreen(winLoc) }
        return Offset(winLoc[0] + inWin.x, winLoc[1] + inWin.y)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Transparent)
            .navigationBarsPadding(),
        contentAlignment = Alignment.BottomCenter
    ) {
        val availWidthDp = if (maxWidth != Dp.Infinity && maxWidth > 0.dp) maxWidth.value else floatWidthDp
        val clampedCardWidthDp = floatWidthDp.coerceAtMost(availWidthDp)
        val maxAbsOffsetX = ((availWidthDp - clampedCardWidthDp) / 2f).coerceAtLeast(0f)
        val safeOffsetX = state.floatingOffsetXDp.toFloat().coerceIn(-maxAbsOffsetX, maxAbsOffsetX).dp

        // Apply bottom lift padding (never negative offsetY) so WRAP_CONTENT IME window always encloses elevated card
        Column(
            modifier = Modifier
                .padding(bottom = 8.dp + liftBottomDp)
                .width(clampedCardWidthDp.dp)
                .offset(x = safeOffsetX)
                .onGloballyPositioned { coords ->
                    currentCallbacks.value.onFloatingBoundsChanged(
                        coords.boundsInWindow().toAndroidRect()
                    )
                }
                .shadow(elevation = 12.dp, shape = floatingShape, clip = false)
                .clip(floatingShape)
                .background(palette.keyboardBg)
                .border(1.dp, palette.divider.copy(alpha = 0.75f), floatingShape)
        ) {
            NeximeDockedKeyboardColumn(
                state = state,
                isLandscape = isLandscape,
                baseBodyDp = baseBodyDp,
                bodyHeight = bodyHeight,
                headerHeight = headerHeight,
                inlineAutofillViews = inlineAutofillViews,
                rmsLevelProvider = rmsLevelProvider,
                callbacks = callbacks,
                modifier = Modifier.fillMaxWidth()
            )

            // Sleek 22.dp 2D drag handle + dock-back button (window/screen-space tracking eliminates drag oscillation)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .background(palette.headerBg)
                    .onGloballyPositioned { dragHandleCoords = it }
                    .pointerInput(density) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            down.consume()
                            val pointerId = down.id
                            val pxPerDp = density.density.coerceAtLeast(1f)
                            var prevWindowPos = dragHandleCoords?.takeIf { it.isAttached }?.let {
                                toStableScreenPos(it, down.position)
                            }
                            var remX = 0f
                            var remY = 0f

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val coords = dragHandleCoords?.takeIf { it.isAttached }
                                val curWindowPos = coords?.let { toStableScreenPos(it, change.position) }
                                if (curWindowPos != null && prevWindowPos != null) {
                                    val deltaWindowPos = curWindowPos - prevWindowPos
                                    prevWindowPos = curWindowPos
                                    remX += deltaWindowPos.x / pxPerDp
                                    remY += deltaWindowPos.y / pxPerDp
                                    val dx = remX.toInt()
                                    val dy = remY.toInt()
                                    if (dx != 0 || dy != 0) {
                                        remX -= dx
                                        remY -= dy
                                        currentCallbacks.value.onFloatingDrag(dx, dy)
                                    }
                                } else if (curWindowPos != null) {
                                    prevWindowPos = curWindowPos
                                }
                                change.consume()
                            }
                        }
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                // Center drag pill indicator
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(palette.headerIcon.copy(alpha = 0.45f))
                )

                // Dock-back button on far left (kept away from bottom-right Enter key)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(28.dp, 20.dp)
                        .clip(CircleShape)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = dockCd
                            onClick(label = dockCd) {
                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                                currentCallbacks.value.onToggleFloatingMode()
                                true
                            }
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            currentCallbacks.value.onToggleFloatingMode()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.ExpandFull,
                        contentDescription = null,
                        tint = palette.headerIcon.copy(alpha = 0.78f),
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun NeximeBottomChinTrackpad(
    clampedBottomDp: Int,
    chinHeight: Dp,
    isResizeActive: Boolean,
    callbacks: NeximeKeyboardCallbacks
) {
    val palette = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 12.dp.toPx().coerceAtLeast(1f) } }
    val maxThumbTravelPx = remember(density) { with(density) { 52.dp.toPx().coerceAtLeast(1f) } }
    val currentCallbacks = rememberUpdatedState(callbacks)
    val hideCd = stringResource(R.string.cd_key_hide_keyboard)
    val resizeCd = stringResource(R.string.cd_toolbar_resize)
    var isScrubbing by remember(resetEpoch) { mutableStateOf(false) }
    var thumbOffsetPx by remember(resetEpoch) { mutableFloatStateOf(0f) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(chinHeight)
            .background(palette.keyboardBg)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (chinHeight >= 22.dp) {
            val chinBtnHeight = chinHeight.coerceAtMost(36.dp)
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = chinBtnHeight)
                    .clip(CircleShape)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = hideCd
                        onClick(label = hideCd) {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            currentCallbacks.value.onHideKeyboard()
                            true
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                        currentCallbacks.value.onHideKeyboard()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.KeyboardHide,
                    contentDescription = null,
                    tint = palette.headerIcon,
                    modifier = Modifier
                        .size(18.dp)
                        .alpha(0.65f)
                )
            }
        }

        // Center Visible Horizontal Cursor Slider: dragging the pill scrubs cursor / candidate left & right
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(stepPx, maxThumbTravelPx, resetEpoch) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val startX = down.position.x
                        var anchorX = startX
                        var pointerId = down.id
                        isScrubbing = true
                        thumbOffsetPx = 0f

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (change.id != pointerId) {
                                    pointerId = change.id
                                    anchorX = change.position.x
                                }
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                thumbOffsetPx = (change.position.x - startX)
                                    .coerceIn(-maxThumbTravelPx, maxThumbTravelPx)
                                val delta = change.position.x - anchorX
                                val steps = (delta / stepPx).toInt()
                                if (steps != 0) {
                                    anchorX += steps * stepPx
                                    val moved = currentCallbacks.value.onSpaceCursorMoveResult(steps)
                                    if (moved) {
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                    }
                                }
                                change.consume()
                            }
                        } finally {
                            isScrubbing = false
                            thumbOffsetPx = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.ChevronLeft,
                    contentDescription = null,
                    tint = if (isScrubbing) palette.candidateHighlightText else palette.headerIcon.copy(alpha = 0.42f),
                    modifier = Modifier.size(13.dp)
                )
                Box(
                    modifier = Modifier
                        .width(136.dp)
                        .height(14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    // Track rail
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(
                                if (isScrubbing) {
                                    palette.actionKeyBg.copy(alpha = 0.28f)
                                } else {
                                    palette.divider.copy(alpha = 0.72f)
                                }
                            )
                    )
                    // Draggable slider thumb pill
                    val thumbDp = with(density) { thumbOffsetPx.toDp() }
                    Box(
                        modifier = Modifier
                            .offset(x = thumbDp)
                            .width(if (isScrubbing) 42.dp else 36.dp)
                            .height(if (isScrubbing) 10.dp else 8.dp)
                            .clip(CircleShape)
                            .background(
                                if (isScrubbing) {
                                    palette.actionKeyBg
                                } else {
                                    palette.headerIcon.copy(alpha = 0.58f)
                                }
                            )
                    )
                }
                Icon(
                    imageVector = NeximeIcons.ChevronRight,
                    contentDescription = null,
                    tint = if (isScrubbing) palette.candidateHighlightText else palette.headerIcon.copy(alpha = 0.42f),
                    modifier = Modifier.size(13.dp)
                )
            }
        }

        if (chinHeight >= 22.dp) {
            val chinBtnHeight = chinHeight.coerceAtMost(36.dp)
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = chinBtnHeight)
                    .clip(CircleShape)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = resizeCd
                        onClick(label = resizeCd) {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            currentCallbacks.value.onSetOverlayPanel(
                                if (isResizeActive) NeximeOverlayPanel.NONE else NeximeOverlayPanel.RESIZE
                            )
                            true
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                        currentCallbacks.value.onSetOverlayPanel(
                            if (isResizeActive) {
                                NeximeOverlayPanel.NONE
                            } else {
                                NeximeOverlayPanel.RESIZE
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.MoveFourWay,
                    contentDescription = null,
                    tint = if (isResizeActive) {
                        palette.candidateHighlightText
                    } else {
                        palette.headerIcon
                    },
                    modifier = Modifier
                        .size(17.dp)
                        .alpha(if (isResizeActive) 0.9f else 0.65f)
                )
            }
        }
    }
}

@Composable
private fun NeximeDockedKeyboardColumn(
    state: NeximeUiState,
    isLandscape: Boolean,
    baseBodyDp: Float,
    bodyHeight: Dp,
    headerHeight: Dp,
    inlineAutofillViews: List<View>,
    rmsLevelProvider: () -> Float,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    var selectedSymbolCategory by remember { mutableIntStateOf(0) }
    val keyGridSlice = state.toKeyGridSlice(isLandscape = isLandscape)

    Column(modifier = modifier) {
        if (!state.inlineComposing && state.composingPreedit.isNotEmpty()) {
            NeximeComposingPreeditStrip(
                state = state,
                callbacks = callbacks,
                colors = colors
            )
        }

        NeximeHeaderBar(
            state = state,
            callbacks = callbacks,
            headerHeight = headerHeight,
            inlineAutofillViews = inlineAutofillViews,
            selectedSymbolCategory = selectedSymbolCategory,
            onOpenSymbolCategory = { idx ->
                selectedSymbolCategory = idx
            }
        )

        val bodyToken = imeBodyToken(state)
        AnimatedContent(
            targetState = bodyToken,
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
            transitionSpec = {
                fadeIn(tween(durationMillis = 160, easing = FastOutSlowInEasing)) togetherWith
                    fadeOut(tween(durationMillis = 110, easing = FastOutSlowInEasing)) using
                    SizeTransform(clip = false) { _, _ -> snap() }
            },
            label = "imeBody"
        ) { token ->
            when {
                token.moreCandidates -> {
                    NeximeMoreCandidatesPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks
                    )
                }
                token.panel == NeximeOverlayPanel.TOOLBOX -> {
                    NeximeToolbarToolsPanel(state = state, bodyHeight = bodyHeight, callbacks = callbacks)
                }
                token.panel == NeximeOverlayPanel.TEXT_EDIT -> {
                    NeximeTextEditPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks
                    )
                }
                token.panel == NeximeOverlayPanel.CLIPBOARD -> {
                    NeximeClipboardPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks,
                        onOpenClipboardSettings = { callbacks.onOpenSettingsSection("clipboard") }
                    )
                }
                token.panel == NeximeOverlayPanel.FULL_SYMBOLS -> {
                    NeximeFullSymbolsPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks,
                        selectedCategoryIndex = selectedSymbolCategory,
                        onSelectCategoryIndex = { selectedSymbolCategory = it }
                    )
                }
                token.panel == NeximeOverlayPanel.LANGUAGES -> {
                    NeximeLanguagesPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks
                    )
                }
                token.panel == NeximeOverlayPanel.KEYBOARD_LAYOUT -> {
                    NeximeKeyboardLayoutPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks
                    )
                }
                token.panel == NeximeOverlayPanel.EMOJI_KAOMOJI -> {
                    NeximeEmojiKaomojiPanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks
                    )
                }
                token.panel == NeximeOverlayPanel.VOICE -> {
                    NeximeVoicePanel(
                        state = state,
                        bodyHeight = bodyHeight,
                        callbacks = callbacks,
                        rmsLevelProvider = rmsLevelProvider,
                        onOpenVoiceSettings = { callbacks.onOpenSettingsSection("voice_api") },
                        onRetryLastUpload = { callbacks.onVoiceRetryLastUpload() }
                    )
                }
                token.panel == NeximeOverlayPanel.HANDWRITING -> {
                    NeximeHandwritingPanel(state, callbacks, colors, bodyHeight)
                }
                token.panel == NeximeOverlayPanel.NONE && state.inputLanguage.isHandwriting -> {
                    NeximeHandwritingPanel(state, callbacks, colors, bodyHeight, canvasOnly = true)
                }
                token.panel == NeximeOverlayPanel.QUICK_PHRASES -> {
                    NeximeQuickPhrasesPanel(
                        state = state,
                        callbacks = callbacks,
                        colors = colors,
                        bodyHeight = bodyHeight,
                        onOpenQuickPhrasesSettings = { callbacks.onOpenSettingsSection("quick_phrases") }
                    )
                }
                token.panel == NeximeOverlayPanel.THEME_PICKER -> {
                    NeximeQuickThemePanel(state, callbacks, colors, bodyHeight)
                }
                token.panel == NeximeOverlayPanel.FANCY_TEXT -> {
                    NeximeFancyTextPanel(state, callbacks, colors, bodyHeight)
                }
                token.panel == NeximeOverlayPanel.LATEX -> {
                    NeximeLatexPanel(
                        state = state,
                        callbacks = callbacks,
                        bodyHeight = bodyHeight,
                        colors = colors,
                        initialCategory = state.activeLatexCategory,
                        onCategorySelected = { callbacks.onLatexCategoryChanged(it) },
                        initialShowMathQwerty = state.activeLatexMathQwerty,
                        onShowMathQwertyChanged = { callbacks.onLatexMathQwertyChanged(it) },
                        onCommitLatexLiteral = { callbacks.onCommitLatexLiteral(it) },
                        onLatexSmartTabJump = { callbacks.onLatexSmartTabJump() }
                    )
                }
                else -> {
                    // Edge padding removed from outer container so edge keys own full touch reach to screen edges
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(bodyHeight)
                            .padding(bottom = 4.dp)
                    ) {
                        NeximeKeyGridContainer(
                            slice = keyGridSlice,
                            bodyHeight = bodyHeight,
                            callbacks = callbacks
                        )

                        val resizeVisible = state.overlayPanel == NeximeOverlayPanel.RESIZE
                        val resizeAlpha by animateFloatAsState(
                            targetValue = if (resizeVisible) 1f else 0f,
                            animationSpec = tween(
                                durationMillis = if (resizeVisible) 120 else 90,
                                easing = FastOutSlowInEasing
                            ),
                            label = "resizeOverlay"
                        )
                        if (resizeVisible || resizeAlpha > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer { alpha = resizeAlpha }
                            ) {
                                NeximeResizeOverlayPanel(
                                    state = state,
                                    baseBodyDp = baseBodyDp,
                                    callbacks = callbacks
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NeximeKeyGridContainer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val token = KeyLayerToken(
        t9 = usesChineseT9(slice.inputLanguage, slice.inputMode, slice.activeLayer, slice.schema.type),
        layer = slice.activeLayer
    )
    AnimatedContent(
        targetState = token,
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
        transitionSpec = {
            val dir = if (targetState.motionRank() >= initialState.motionRank()) 1 else -1
            (
                fadeIn(tween(durationMillis = 120, easing = FastOutSlowInEasing)) +
                    slideInHorizontally(tween(durationMillis = 160, easing = FastOutSlowInEasing)) { full ->
                        dir * full / 6
                    }
                ).togetherWith(
                fadeOut(tween(durationMillis = 90, easing = FastOutSlowInEasing)) +
                    slideOutHorizontally(tween(durationMillis = 130, easing = FastOutSlowInEasing)) { full ->
                        -dir * full / 8
                    }
            ).using(SizeTransform(clip = false) { _, _ -> snap() })
        },
        label = "keyLayer"
    ) { frame ->
        val frameSlice = slice.copy(activeLayer = frame.layer)
        when {
            frame.t9 -> NeximeT9Layer(
                slice = frameSlice,
                bodyHeight = bodyHeight,
                callbacks = callbacks
            )
            frame.layer == NeximeLayer.PRIME || frame.layer == NeximeLayer.T9 -> NeximePrimeLayer(
                slice = frameSlice,
                bodyHeight = bodyHeight,
                callbacks = callbacks
            )
            frame.layer == NeximeLayer.SYMBOL_1 -> NeximeSymbolLayer(
                slice = frameSlice,
                isPageTwo = false,
                bodyHeight = bodyHeight,
                callbacks = callbacks
            )
            frame.layer == NeximeLayer.SYMBOL_2 -> NeximeSymbolLayer(
                slice = frameSlice,
                isPageTwo = true,
                bodyHeight = bodyHeight,
                callbacks = callbacks
            )
            frame.layer == NeximeLayer.DIGIT -> NeximeDigitLayer(
                slice = frameSlice,
                bodyHeight = bodyHeight,
                callbacks = callbacks
            )
        }
    }
}

@Composable
private fun NeximeOneHandedSideGutter(
    isDockedLeft: Boolean,
    gutterHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val oneHandedCd = stringResource(R.string.cd_toolbar_one_handed)
    val swapLabel = if (isDockedLeft) stringResource(R.string.keyboard_right_handed_mode) else stringResource(R.string.keyboard_left_handed_mode)

    Column(
        modifier = modifier
            .height(gutterHeight)
            .background(colors.keyboardBg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // 1. Expand Full Width circular Material 3 button
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg)
                .border(0.6.dp, colors.divider, CircleShape)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = oneHandedCd
                    onClick(label = oneHandedCd) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOneHandedMode("off")
                        true
                    }
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onSetOneHandedMode("off")
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.ExpandFull,
                contentDescription = null,
                tint = colors.keyLabel,
                modifier = Modifier.size(19.dp)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 2. Swap Hand (◀ or ▶) circular Material 3 button
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg)
                .border(0.6.dp, colors.divider, CircleShape)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = swapLabel
                    onClick(label = swapLabel) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOneHandedMode(if (isDockedLeft) "right" else "left")
                        true
                    }
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onSetOneHandedMode(if (isDockedLeft) "right" else "left")
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isDockedLeft) NeximeIcons.ChevronRight else NeximeIcons.ChevronLeft,
                contentDescription = null,
                tint = colors.keyLabel,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
