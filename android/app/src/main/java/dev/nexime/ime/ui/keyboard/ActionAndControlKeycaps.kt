package dev.nexime.ime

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.PI
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.annotation.StringRes

@Composable
internal fun NeximeActionTextKey(
    slotId: String,
    label: String,
    contentDescription: String = label,
    style: KeyVisualStyle,
    fontSizeSp: Float,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    longClickLabel: String? = null,
    longPressDelayMs: Long = 350L,
    cornerHintIcon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPress)
    val currentLongPressDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)
    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }

    DisposableEffect(slotId) {
        onDispose { pressed = false }
    }

    val bgColor = when (style) {
        KeyVisualStyle.PILL -> if (pressed) colors.pillKeyPressedBg else colors.pillKeyBg
        KeyVisualStyle.ACTION -> if (pressed) colors.actionKeyPressedBg else colors.actionKeyBg
        else -> if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg
    }
    val contentColor = when (style) {
        KeyVisualStyle.PILL -> colors.pillKeyContent
        KeyVisualStyle.ACTION -> colors.actionKeyContent
        else -> colors.keyLabel
    }
    val isPill = style == KeyVisualStyle.PILL || style == KeyVisualStyle.ACTION
    val isActionOrActive = style == KeyVisualStyle.ACTION || style == KeyVisualStyle.PILL

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
                onClick(label = contentDescription) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                    currentOnTap.value()
                    true
                }
                if (onLongPress != null) {
                    onLongClick(label = longClickLabel) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        currentOnLongPress.value?.invoke()
                        true
                    }
                }
            }
            .pointerInput(slotId, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var up: PointerInputChange? = null
                        var firedLongPress = false
                        var lpJob: Job? = null
                        pressed = true
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            val lp = currentOnLongPress.value
                            if (lp != null) {
                                lpJob = launch {
                                    delay(currentLongPressDelayMs.value)
                                    if (isActive && pressed) {
                                        firedLongPress = true
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        lp()
                                    }
                                }
                            }
                            up = waitForUpOrCancellation()
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                        }
                        val releasedChange = up
                        if (releasedChange != null) {
                            releasedChange.consume()
                            if (!firedLongPress) {
                                currentOnTap.value()
                            }
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = style != KeyVisualStyle.ACTION,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed,
                    isActionOrActive = isActionOrActive
                ),
            contentAlignment = Alignment.Center
        ) {
            if (cornerHintIcon != null) {
                Icon(
                    imageVector = cornerHintIcon,
                    contentDescription = null,
                    tint = (if (isPill) contentColor else colors.keyHintLabel).copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = if (isPill) 6.dp else 3.dp, end = if (isPill) 9.dp else 3.5.dp)
                        .size(9.dp)
                )
            }
            Text(
                text = label,
                color = contentColor,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp + 1f).sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun NeximeIconTapKey(
    slotId: String,
    icon: ImageVector,
    contentDescription: String,
    style: KeyVisualStyle,
    iconSize: Dp = 21.dp,
    compactPadding: Boolean = false,
    hapticKind: KeyHapticKind = KeyHapticKind.FUNCTION,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentHapticKind = rememberUpdatedState(hapticKind)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)
    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }

    DisposableEffect(slotId) {
        onDispose { pressed = false }
    }

    val bgColor = when (style) {
        KeyVisualStyle.LETTER -> if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveBg
        KeyVisualStyle.PILL -> if (pressed) colors.pillKeyPressedBg else colors.pillKeyBg
        KeyVisualStyle.ACTION -> if (pressed) colors.actionKeyPressedBg else colors.actionKeyBg
        else -> if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg
    }
    val tint = when (style) {
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveContent
        KeyVisualStyle.PILL -> colors.pillKeyContent
        KeyVisualStyle.ACTION -> colors.actionKeyContent
        else -> colors.keyLabel
    }
    val isPill = style == KeyVisualStyle.PILL || style == KeyVisualStyle.ACTION
    val isActionOrActive = style == KeyVisualStyle.ACTION ||
        style == KeyVisualStyle.MODIFIER_ACTIVE ||
        style == KeyVisualStyle.PILL

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
                onClick(label = contentDescription) {
                    currentCallbacks.value.onKeyHaptic(currentHapticKind.value)
                    currentOnTap.value()
                    true
                }
            }
            .pointerInput(slotId, resetEpoch) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    currentFlush.value()
                    var up: PointerInputChange? = null
                    pressed = true
                    try {
                        currentCallbacks.value.onKeyHaptic(currentHapticKind.value)
                        up = waitForUpOrCancellation()
                    } finally {
                        pressed = false
                    }
                    val releasedChange = up
                    if (releasedChange != null) {
                        releasedChange.consume()
                        currentOnTap.value()
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = style != KeyVisualStyle.ACTION && style != KeyVisualStyle.MODIFIER_ACTIVE,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed,
                    isActionOrActive = isActionOrActive
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

@Composable
internal fun NeximeGlobeKey(
    inputLanguage: NeximeInputLanguage = NeximeInputLanguage.CHINESE,
    recentInputLanguages: List<NeximeInputLanguage> = DEFAULT_RECENT_INPUT_LANGUAGES,
    hideJapaneseInput: Boolean = false,
    languageSelectionEnabled: Boolean = true,
    iconSize: Dp = 20.dp,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val globeCd = stringResource(R.string.cd_key_globe)
    val languagePickerCd = stringResource(R.string.keyboard_languages)
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)
    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var showLanguageMenu by remember(resetEpoch, languageSelectionEnabled) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = globeCd
                if (languageSelectionEnabled) {
                    onClick(label = globeCd) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                        currentCallbacks.value.onToggleLanguage()
                        true
                    }
                    onLongClick(label = languagePickerCd) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        showLanguageMenu = true
                        true
                    }
                }
            }
            .pointerInput(resetEpoch, languageSelectionEnabled) {
                if (!languageSelectionEnabled) return@pointerInput
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var up: PointerInputChange? = null
                        var longPressed = false
                        var lpJob: Job? = null

                        pressed = true
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)

                            lpJob = launch {
                                delay(320L)
                                if (isActive && pressed) {
                                    longPressed = true
                                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                    showLanguageMenu = true
                                }
                            }

                            up = waitForUpOrCancellation()
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                        }

                        val releasedChange = up
                        if (releasedChange != null) {
                            releasedChange.consume()
                            if (!longPressed) {
                                currentCallbacks.value.onToggleLanguage()
                            }
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed
                ),
            contentAlignment = Alignment.Center
        ) {
            val (primaryText, secondaryText) = globeLanguageCaption(
                current = inputLanguage,
                recent = recentInputLanguages,
                hideJapanese = hideJapaneseInput
            )
            val primaryColor = if (inputLanguage == NeximeInputLanguage.CHINESE) {
                colors.keyLabel
            } else {
                colors.candidateHighlightText
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = primaryText,
                    color = primaryColor,
                    fontSize = if (compactPadding) 12.sp else 13.5.sp,
                    lineHeight = if (compactPadding) 13.sp else 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Text(
                    text = secondaryText,
                    color = colors.keyHintLabel,
                    fontSize = if (compactPadding) 7.5.sp else 8.sp,
                    lineHeight = if (compactPadding) 8.5.sp else 9.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
        if (showLanguageMenu) {
            NeximeLanguageKeyMenu(
                inputLanguage = inputLanguage,
                hideJapaneseInput = hideJapaneseInput,
                callbacks = callbacks,
                onDismiss = { showLanguageMenu = false }
            )
        }
    }
}

/**
 * NexIME Backspace key with:
 * - Deferred tap-on-UP (so leftward swipe never deletes an extra char first!)
 * - Leftward swipe-to-delete-word (`leftDx >= 28.dp` with `leftDx > abs(dy) * 1.5f` angle guard, step `24.dp`,
 *   supports right-drag shrink back to `0` cancel!)
 * - Ramped hold-repeat acceleration: after `360ms`, char-by-char every `55ms` for 14 ticks, then whole-word
 *   deletion (`onBackspaceDeleteWord()`) every `140ms`!
 */
@Composable
internal fun NeximeBackspaceKey(
    rawInputEmpty: Boolean,
    iconSize: Dp = 21.dp,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val swipeActivationPx = remember(density) { with(density) { 28.dp.toPx().coerceAtLeast(1f) } }
    val swipeStepPx = remember(density) { with(density) { 24.dp.toPx().coerceAtLeast(1f) } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentRawInputEmpty = rememberUpdatedState(rawInputEmpty)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)
    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var activeSwipeSteps by remember(resetEpoch) { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            pressed = false
            activeSwipeSteps = 0
        }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = backspaceCd
                onClick(label = backspaceCd) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                    currentCallbacks.value.onBackspaceTap()
                    true
                }
                onLongClick(label = backspaceCd) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                    if (!currentRawInputEmpty.value) {
                        currentCallbacks.value.onClearComposing()
                    } else {
                        currentCallbacks.value.onBackspaceDeleteWord()
                    }
                    true
                }
            }
            .pointerInput(swipeActivationPx, swipeStepPx, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var startX = down.position.x
                        var startY = down.position.y
                        var pointerId = down.id
                        var isSwipeDeleting = false
                        var didHoldRepeat = false
                        var lastSteps = 0
                        var releasedCleanly = false
                        var repeatJob: Job? = null

                        pressed = true
                        activeSwipeSteps = 0
                        try {
                            repeatJob = launch {
                                delay(360L)
                                if (!isActive || !pressed || isSwipeDeleting) return@launch
                                didHoldRepeat = true
                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                                currentCallbacks.value.onBackspaceTap()

                                var ticks = 1
                                while (isActive && pressed && !isSwipeDeleting) {
                                    if (ticks < 14) {
                                        delay(55L)
                                        if (!isActive || !pressed || isSwipeDeleting) break
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                                        currentCallbacks.value.onBackspaceTap()
                                        ticks++
                                    } else {
                                        delay(140L)
                                        if (!isActive || !pressed || isSwipeDeleting) break
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                                        currentCallbacks.value.onBackspaceDeleteWord()
                                    }
                                }
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (change.id != pointerId) {
                                    pointerId = change.id
                                    startX = change.position.x
                                    startY = change.position.y
                                }
                                if (!change.pressed) {
                                    releasedCleanly = !change.isConsumed
                                    change.consume()
                                    break
                                }

                                val leftDx = startX - change.position.x
                                val dy = change.position.y - startY
                                if (!didHoldRepeat) {
                                    if (!isSwipeDeleting &&
                                        leftDx >= swipeActivationPx &&
                                        leftDx > abs(dy) * 1.5f
                                    ) {
                                        isSwipeDeleting = true
                                        repeatJob?.cancel()
                                        repeatJob = null
                                    }
                                    if (isSwipeDeleting) {
                                        val steps = if (leftDx >= swipeActivationPx) {
                                            ((leftDx - swipeActivationPx) / swipeStepPx).toInt() + 1
                                        } else {
                                            0
                                        }
                                        if (steps != lastSteps) {
                                            lastSteps = steps
                                            activeSwipeSteps = steps
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                            currentCallbacks.value.onBackspaceSwipeUpdate(steps)
                                        }
                                    }
                                }
                                change.consume()
                            }
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                            activeSwipeSteps = 0
                        }

                        when {
                            isSwipeDeleting -> {
                                if (releasedCleanly && lastSteps > 0) {
                                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                                    currentCallbacks.value.onBackspaceSwipeCommit()
                                } else {
                                    currentCallbacks.value.onBackspaceSwipeUpdate(0)
                                }
                            }
                            !didHoldRepeat && releasedCleanly -> {
                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                                currentCallbacks.value.onBackspaceTap()
                            }
                        }
                    }
                }
            }
    ) {
        val bgColor = when {
            activeSwipeSteps > 0 -> colors.modifierActiveBg.copy(alpha = 0.35f)
            pressed -> colors.modifierKeyPressedBg
            else -> colors.modifierKeyBg
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed || activeSwipeSteps > 0
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.Backspace,
                contentDescription = null,
                tint = colors.keyLabel,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * NexIME Spacebar with:
 * - Separate `activationSlopPx = 20.dp` and `cursorStepPx = 10.dp`
 * - Boundary-aware cursor haptic via `onSpaceCursorMoveResult(delta)` (zero vibration at text ends!)
 * - Subtle `◀` / `▶` trackpad arrows while scrubbing & `NeximeIcons.Incognito` watermark in Incognito mode
 * - `320ms` hold to dictate; release to recognize or slide up to cancel without committing a space
 */
@Composable
internal fun NeximeSpacebarKey(
    label: String,
    isIncognito: Boolean = false,
    allowVoiceHold: Boolean = !isIncognito,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val voiceHoldEnabled = !BuildConfig.OFFLINE && allowVoiceHold
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val spaceCd = stringResource(R.string.cd_key_space)
    val voiceCd = stringResource(R.string.cd_key_voice)
    val activationSlopPx = remember(density) { with(density) { 20.dp.toPx().coerceAtLeast(1f) } }
    val cursorStepPx = remember(density) { with(density) { 10.dp.toPx().coerceAtLeast(1f) } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)
    val voiceCancelSlopPx = remember(density) { with(density) { 44.dp.toPx().coerceAtLeast(1f) } }
    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var trackpadVisualActive by remember(resetEpoch) { mutableStateOf(false) }
    var voiceHoldVisualActive by remember(resetEpoch) { mutableStateOf(false) }
    var voiceCancelArmed by remember(resetEpoch) { mutableStateOf(false) }
    var holdRecognizing by remember(resetEpoch) { mutableStateOf(false) }
    var anchorTopInWindowPx by remember { mutableIntStateOf(0) }
    val voiceStatus = LocalVoiceHoldMeter.current.status()
    val showVoiceFeedback = voiceHoldVisualActive || (holdRecognizing && voiceStatus == VoiceStatus.PROCESSING)

    LaunchedEffect(voiceStatus) {
        if (
            voiceStatus == VoiceStatus.IDLE ||
            voiceStatus == VoiceStatus.ERROR ||
            voiceStatus == VoiceStatus.UNAVAILABLE
        ) {
            holdRecognizing = false
        }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = spaceCd
                onClick(label = spaceCd) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.SPACE)
                    currentCallbacks.value.onSpaceTap()
                    true
                }
                if (voiceHoldEnabled) {
                    onLongClick(label = voiceCd) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        currentCallbacks.value.onVoiceMicTap()
                        true
                    }
                }
            }
            .onGloballyPositioned { coords ->
                anchorTopInWindowPx = coords.positionInWindow().y.roundToInt()
            }
            .pointerInput(activationSlopPx, cursorStepPx, voiceCancelSlopPx, resetEpoch, voiceHoldEnabled) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var startX = down.position.x
                        var startY = down.position.y
                        var anchorX = startX
                        var pointerId = down.id
                        var isTrackpadMode = false
                        var isVoiceHold = false
                        var cancelVoice = false
                        var releasedCleanly = false
                        var lpJob: Job? = null

                        pressed = true
                        trackpadVisualActive = false
                        voiceHoldVisualActive = false
                        voiceCancelArmed = false
                        try {
                            if (voiceHoldEnabled) {
                                lpJob = launch {
                                    delay(320L)
                                    if (isActive && pressed && !isTrackpadMode) {
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        val started = currentCallbacks.value.onSpaceVoiceHoldStart()
                                        if (isActive && pressed && !isTrackpadMode && started) {
                                            isVoiceHold = true
                                            voiceHoldVisualActive = true
                                            holdRecognizing = true
                                        }
                                    }
                                }
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (change.id != pointerId) {
                                    pointerId = change.id
                                    startX = change.position.x
                                    startY = change.position.y
                                    anchorX = change.position.x
                                }
                                if (!change.pressed) {
                                    releasedCleanly = !change.isConsumed
                                    if (isVoiceHold) cancelVoice = (startY - change.position.y) >= voiceCancelSlopPx
                                    change.consume()
                                    break
                                }

                                if (isVoiceHold) {
                                    val draggedUp = (startY - change.position.y) >= voiceCancelSlopPx
                                    if (draggedUp != cancelVoice) {
                                        cancelVoice = draggedUp
                                        voiceCancelArmed = draggedUp
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                    }
                                } else {
                                    if (!isTrackpadMode) {
                                        val totalDx = change.position.x - startX
                                        if (abs(totalDx) >= activationSlopPx) {
                                            isTrackpadMode = true
                                            trackpadVisualActive = true
                                            lpJob?.cancel()
                                            lpJob = null
                                            anchorX = change.position.x
                                            val dir = if (totalDx > 0f) 1 else -1
                                            val moved = currentCallbacks.value.onSpaceCursorMoveResult(dir)
                                            if (moved) {
                                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                            }
                                        }
                                    } else {
                                        val delta = change.position.x - anchorX
                                        val steps = (delta / cursorStepPx).toInt()
                                        if (steps != 0) {
                                            anchorX += steps * cursorStepPx
                                            val moved = currentCallbacks.value.onSpaceCursorMoveResult(steps)
                                            if (moved) {
                                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                            }
                                        }
                                    }
                                }
                                change.consume()
                            }
                        } finally {
                            lpJob?.cancel()
                            val keepRecognizing = isVoiceHold && releasedCleanly && !cancelVoice
                            if (isVoiceHold) {
                                currentCallbacks.value.onSpaceVoiceHoldStop(cancelled = cancelVoice || !releasedCleanly)
                            }
                            if (!keepRecognizing) holdRecognizing = false
                            pressed = false
                            trackpadVisualActive = false
                            voiceHoldVisualActive = false
                            voiceCancelArmed = false
                        }

                        if (releasedCleanly && !isTrackpadMode && !isVoiceHold) {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.SPACE)
                            currentCallbacks.value.onSpaceTap()
                        }
                    }
                }
            }
    ) {
        val restingSpaceBg = if (colors.showKeyBorders) {
            colors.letterKeyBg
        } else {
            colors.letterKeyBg.copy(alpha = if (colors.isDark) 0.55f else 0.72f)
        }
        val activeSpaceBg = when {
            voiceHoldVisualActive && voiceCancelArmed -> colors.modifierKeyPressedBg
            showVoiceFeedback -> colors.actionKeyBg
            pressed -> colors.letterKeyPressedBg
            else -> restingSpaceBg
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = activeSpaceBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = true, // Keep subtle anchor surface on spacebar in borderless mode
                    pressed = pressed,
                    isActionOrActive = showVoiceFeedback || !colors.showKeyBorders
                ),
            contentAlignment = Alignment.Center
        ) {
            if (showVoiceFeedback) {
                SpaceVoiceHoldIndicator(status = voiceStatus, cancelArmed = voiceCancelArmed)
            } else {
                if (trackpadVisualActive) {
                    Text(
                        text = "◀",
                        color = colors.candidateHighlightText.copy(alpha = 0.75f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 10.dp)
                    )
                    Text(
                        text = "▶",
                        color = colors.candidateHighlightText.copy(alpha = 0.75f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 10.dp)
                    )
                } else if (voiceHoldEnabled) {
                    Icon(
                        imageVector = NeximeIcons.Mic,
                        contentDescription = null,
                        tint = colors.keyHintLabel.copy(alpha = 0.75f),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 8.dp)
                            .size(12.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (isIncognito) {
                        Icon(
                            imageVector = NeximeIcons.Incognito,
                            contentDescription = null,
                            tint = colors.keyHintLabel.copy(alpha = 0.58f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    if (label.isNotEmpty()) {
                        Text(
                            text = label,
                            color = colors.readableKeyHint,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    } else if (!isIncognito) {
                        Icon(
                            imageVector = NeximeIcons.SpaceBar,
                            contentDescription = null,
                            tint = colors.keyHintLabel.copy(alpha = 0.42f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
        if (showVoiceFeedback && canShowKeyPreviewPopup(LocalView.current)) {
            val popupHeightPx = with(density) { SPACE_VOICE_POPUP_HEIGHT_DP.dp.roundToPx() }
            val gapPx = with(density) { 8.dp.roundToPx() }
            val marginPx = with(density) { 6.dp.roundToPx() }
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(
                    0,
                    -spaceVoicePopupLiftPx(anchorTopInWindowPx, popupHeightPx, gapPx, marginPx)
                ),
                properties = NonTouchableKeyPreviewPopupProperties
            ) {
                SpaceVoiceHoldPopup(status = voiceStatus, cancelArmed = voiceCancelArmed)
            }
        }
    }
}

@Composable
internal fun NeximeEnterKey(
    rawInputEmpty: Boolean,
    englishMode: Boolean,
    editorAction: NeximeEditorAction,
    iconSize: Dp = 21.dp,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val effectiveAction = if (!rawInputEmpty && !englishMode) {
        NeximeEditorAction.ENTER
    } else {
        editorAction
    }
    val icon = editorActionIcon(effectiveAction)
    val cd = editorActionContentDescription(effectiveAction, context)

    NeximeIconTapKey(
        slotId = "nexime_enter",
        icon = icon,
        contentDescription = cd,
        style = KeyVisualStyle.ACTION,
        iconSize = iconSize,
        compactPadding = compactPadding,
        hapticKind = KeyHapticKind.RETURN,
        onDownFlushOthers = onDownFlushOthers,
        callbacks = callbacks,
        onTap = { callbacks.onEnterTap() },
        modifier = modifier
    )
}

internal const val SPACE_VOICE_HISTORY_SIZE = 24
internal const val SPACE_VOICE_POPUP_HEIGHT_DP = 128

internal fun spaceVoicePopupLiftPx(
    anchorTopInWindowPx: Int,
    popupHeightPx: Int,
    gapPx: Int,
    marginPx: Int
): Int {
    val desired = popupHeightPx + gapPx
    if (anchorTopInWindowPx <= 0) return desired
    val maxLift = (anchorTopInWindowPx - marginPx).coerceAtLeast(0)
    return desired.coerceAtMost(maxLift)
}

internal fun spaceVoiceHoldPopupCopyRes(status: VoiceStatus, cancelArmed: Boolean): Pair<Int, Int> = when {
    cancelArmed -> R.string.keyboard_release_to_cancel to R.string.keyboard_swipe_down_to_keep_recording
    status == VoiceStatus.PROCESSING -> R.string.keyboard_recognizing to R.string.keyboard_text_will_appear_when_recognition_finishes
    status == VoiceStatus.REQUESTING_PERMISSION -> R.string.keyboard_microphone_permission_required to R.string.keyboard_release_to_grant_access
    status == VoiceStatus.ERROR || status == VoiceStatus.UNAVAILABLE -> R.string.keyboard_voice_input_unavailable to R.string.keyboard_release_for_details
    status == VoiceStatus.LISTENING -> R.string.keyboard_recording to R.string.keyboard_release_to_send_swipe_up_to_cancel
    else -> R.string.keyboard_getting_ready_to_record to R.string.keyboard_release_to_send_swipe_up_to_cancel
}

/** Exponential smoothing for the hold-to-talk meter: quick attack, slower release. */
internal fun smoothVoiceLevel(previous: Float, target: Float): Float {
    val clamped = if (target.isNaN()) 0f else target.coerceIn(0f, 1f)
    val factor = if (clamped > previous) 0.55f else 0.18f
    return previous + (clamped - previous) * factor
}

@StringRes
internal fun spaceVoiceHoldLabelRes(status: VoiceStatus, cancelArmed: Boolean, compact: Boolean = false): Int = when {
    cancelArmed -> R.string.keyboard_release_to_cancel
    compact && status == VoiceStatus.LISTENING -> R.string.keyboard_recording_2
    compact && (status == VoiceStatus.ERROR || status == VoiceStatus.UNAVAILABLE) -> R.string.keyboard_voice_input_failed
    compact && status != VoiceStatus.PROCESSING -> R.string.keyboard_getting_ready
    status == VoiceStatus.LISTENING -> R.string.keyboard_listening_swipe_up_to_cancel
    status == VoiceStatus.PROCESSING -> R.string.keyboard_recognizing_2
    status == VoiceStatus.ERROR || status == VoiceStatus.UNAVAILABLE -> R.string.keyboard_voice_input_unavailable_release_for_details
    else -> R.string.keyboard_getting_ready_swipe_up_to_cancel
}

/**
 * Hold-to-talk feedback drawn inside the spacebar: mic level history scrolls outward
 * from the centered label on both sides; bars breathe softly while the recognizer is
 * still starting and flatten once slide-up cancel is armed.
 */
@Composable
private fun SpaceVoiceHoldIndicator(status: VoiceStatus, cancelArmed: Boolean) {
    val colors = LocalNeximeColors.current
    val meter = LocalVoiceHoldMeter.current
    val latestCancel = rememberUpdatedState(cancelArmed)
    val listening = status == VoiceStatus.LISTENING
    val history = remember { FloatArray(SPACE_VOICE_HISTORY_SIZE) }
    var phase by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(meter) {
        var level = 0f
        var lastShiftMs = 0L
        while (isActive) {
            withFrameMillis { now ->
                val target = if (meter.status() == VoiceStatus.LISTENING && !latestCancel.value) meter.level() else 0f
                level = smoothVoiceLevel(level, target)
                phase = (now % 1600L) / 1600f
                if (now - lastShiftMs >= 55L) {
                    lastShiftMs = now
                    System.arraycopy(history, 0, history, 1, history.size - 1)
                }
                history[0] = level
            }
        }
    }

    val content = if (cancelArmed) colors.keyLabel else colors.actionKeyContent
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val compact = maxWidth < 145.dp
        val drawBars: DrawScope.(Boolean) -> Unit = { leftSide ->
            val barWidth = 2.5.dp.toPx()
            val gap = 2.5.dp.toPx()
            val minH = 2.5.dp.toPx()
            val maxH = size.height * 0.82f
            val count = ((size.width + gap) / (barWidth + gap)).toInt().coerceAtMost(history.size)
            for (i in 0 until count) {
                val fade = 1f - i / (count + 2f)
                val idle = if (listening) 0f else {
                    0.10f + 0.08f * sin((phase * 2f * PI.toFloat()) - i * 0.45f)
                }
                val level = if (cancelArmed) 0f else maxOf(history[i], idle)
                val h = (minH + (maxH - minH) * level * fade).coerceAtLeast(minH)
                val x = if (leftSide) size.width - barWidth - i * (barWidth + gap) else i * (barWidth + gap)
                drawRoundRect(
                    color = content.copy(alpha = if (cancelArmed) 0.35f else 0.35f + 0.65f * fade),
                    topLeft = Offset(x, (size.height - h) / 2f),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = if (compact) 3.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (!compact) Canvas(modifier = Modifier.weight(1f).fillMaxHeight()) { drawBars(true) }
            Row(
                modifier = Modifier.padding(horizontal = if (compact) 0.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Mic,
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(if (compact) 11.dp else 14.dp)
                )
                Text(
                    text = stringResource(spaceVoiceHoldLabelRes(status, cancelArmed, compact)),
                    color = content,
                    fontSize = if (compact) 10.sp else 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            if (!compact) Canvas(modifier = Modifier.weight(1f).fillMaxHeight()) { drawBars(false) }
        }
    }
}

@Composable
private fun SpaceVoiceHoldPopup(status: VoiceStatus, cancelArmed: Boolean) {
    val colors = LocalNeximeColors.current
    val meter = LocalVoiceHoldMeter.current
    val latestCancel = rememberUpdatedState(cancelArmed)
    val listening = status == VoiceStatus.LISTENING && !cancelArmed
    val history = remember { FloatArray(SPACE_VOICE_HISTORY_SIZE) }
    var phase by remember { mutableFloatStateOf(0f) }
    var pulse by remember { mutableFloatStateOf(0f) }
    val (titleRes, hintRes) = spaceVoiceHoldPopupCopyRes(status, cancelArmed)
    val title = stringResource(titleRes)
    val hint = stringResource(hintRes)
    val cardBg = if (cancelArmed) {
        if (colors.isDark) Color(0xFF8C1D18) else Color(0xFFFFDAD6)
    } else {
        colors.popupBg
    }
    val cardFg = if (cancelArmed) {
        if (colors.isDark) Color(0xFFFFDAD6) else Color(0xFF410E0B)
    } else {
        colors.popupText
    }
    val accent = if (cancelArmed) cardFg else colors.candidateHighlightText

    LaunchedEffect(meter) {
        var level = 0f
        var lastShiftMs = 0L
        while (isActive) {
            withFrameMillis { now ->
                val target = if (meter.status() == VoiceStatus.LISTENING && !latestCancel.value) meter.level() else 0f
                level = smoothVoiceLevel(level, target)
                pulse = level
                phase = (now % 1400L) / 1400f
                if (now - lastShiftMs >= 50L) {
                    lastShiftMs = now
                    System.arraycopy(history, 0, history, 1, history.size - 1)
                }
                history[0] = level
            }
        }
    }

    val cardWidth = (LocalConfiguration.current.screenWidthDp - 32).coerceIn(220, 276).dp
    Column(
        modifier = Modifier
            .neximePreviewPopIn()
            .width(cardWidth)
            .shadow(14.dp, RoundedCornerShape(22.dp))
            .clip(RoundedCornerShape(22.dp))
            .background(cardBg)
            .border(1.dp, if (cancelArmed) cardFg.copy(alpha = 0.45f) else colors.divider, RoundedCornerShape(22.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(if (cancelArmed) cardFg.copy(alpha = 0.16f) else colors.actionKeyBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (cancelArmed) NeximeIcons.CloseX else NeximeIcons.Mic,
                    contentDescription = null,
                    tint = if (cancelArmed) cardFg else colors.actionKeyContent,
                    modifier = Modifier.size(if (listening) (22f + pulse * 4f).dp else 22.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = cardFg,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = hint,
                    color = cardFg.copy(alpha = 0.78f),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
        ) {
            val barWidth = 3.dp.toPx()
            val gap = 3.dp.toPx()
            val minH = 3.dp.toPx()
            val maxH = size.height
            val count = ((size.width + gap) / (barWidth + gap)).toInt().coerceAtMost(history.size)
            val used = count * barWidth + (count - 1).coerceAtLeast(0) * gap
            var x = (size.width - used) / 2f
            for (i in 0 until count) {
                val sample = history.getOrElse(count - 1 - i) { 0f }
                val idle = if (listening) {
                    0.12f + 0.10f * sin((phase * 2f * PI.toFloat()) + i * 0.55f)
                } else {
                    0.08f
                }
                val level = if (cancelArmed) 0.08f else maxOf(sample, idle)
                val h = minH + (maxH - minH) * level
                drawRoundRect(
                    color = accent.copy(alpha = if (cancelArmed) 0.45f else 0.55f + 0.45f * level),
                    topLeft = Offset(x, (size.height - h) / 2f),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                )
                x += barWidth + gap
            }
        }
    }
}
