package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Normal-mode comma key (`,` / `，`) with Material 3 quick-action long-press popup
 * (`Emoji`, `One-Handed`, `Settings`).
 */
@Composable
internal fun NeximeCommaQuickActionKey(
    primaryChar: Char,
    oneHandedMode: String,
    showTapPreviewPopup: Boolean,
    longPressDelayMs: Int,
    flickUpSymbol: String? = null,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    val context = LocalContext.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentPrimary = rememberUpdatedState(primaryChar)
    val currentOneHanded = rememberUpdatedState(oneHandedMode)
    val currentDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentFlickUp = rememberUpdatedState(flickUpSymbol)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)

    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var longPressActive by remember(resetEpoch) { mutableStateOf(false) }
    var flickUpActive by remember(resetEpoch) { mutableStateOf(false) }
    var selectedIdx by remember(resetEpoch) { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            pressed = false
            longPressActive = false
            flickUpActive = false
            selectedIdx = 0
        }
    }

    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }
    val flickUpEnterPx = remember(density) { with(density) { 22.dp.toPx() } }
    val flickUpCancelPx = remember(density) { with(density) { 12.dp.toPx() } }
    val cellWidthDp = 40.dp
    val cellGapDp = 2.dp
    val cellStridePx = remember(density) { with(density) { (cellWidthDp + cellGapDp).toPx().coerceAtLeast(1f) } }

    val quickIcons = remember {
        listOf(
            NeximeIcons.EmojiSmile,
            NeximeIcons.OneHanded,
            NeximeIcons.SettingsGear
        )
    }

    fun triggerQuickAction(idx: Int) {
        when (idx) {
            0 -> currentCallbacks.value.onSetOverlayPanel(NeximeOverlayPanel.EMOJI_KAOMOJI)
            1 -> currentCallbacks.value.onSetOneHandedMode(
                if (currentOneHanded.value.equals("off", ignoreCase = true)) "right" else "off"
            )
            2 -> currentCallbacks.value.onOpenSettings()
        }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = primaryChar.toString()
                onClick(label = primaryChar.toString()) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                    currentCallbacks.value.onPrimaryChar(currentPrimary.value)
                    true
                }
                onLongClick(label = context.getString(R.string.cd_key_emoji)) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                    triggerQuickAction(0)
                    true
                }
            }
            .pointerInput(cellStridePx, flickUpEnterPx, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var startX = down.position.x
                        var startY = down.position.y
                        var latestX = startX
                        var pointerId = down.id
                        var released = false
                        var wasLongPress = false
                        var wasFlickUp = false
                        var chosenIdx = 0
                        var lpJob: Job? = null

                        pressed = true
                        longPressActive = false
                        flickUpActive = false
                        selectedIdx = 0
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            lpJob = launch {
                                delay(currentDelayMs.value.toLong())
                                if (isActive && pressed && !flickUpActive) {
                                    val rawStep = ((latestX - startX) / cellStridePx).toInt()
                                    selectedIdx = rawStep.coerceIn(0, quickIcons.lastIndex)
                                    longPressActive = true
                                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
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
                                    latestX = change.position.x
                                }
                                if (!change.pressed) {
                                    released = !change.isConsumed
                                    change.consume()
                                    break
                                }
                                latestX = change.position.x
                                if (longPressActive) {
                                    val rawStep = ((latestX - startX) / cellStridePx).toInt()
                                    val nextIdx = rawStep.coerceIn(0, quickIcons.lastIndex)
                                    if (nextIdx != selectedIdx) {
                                        selectedIdx = nextIdx
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                    }
                                } else {
                                    val flickSym = currentFlickUp.value
                                    if (!flickSym.isNullOrEmpty()) {
                                        val dx = change.position.x - startX
                                        val dy = change.position.y - startY
                                        if (!flickUpActive && dy <= -flickUpEnterPx && abs(dy) >= abs(dx) * 1.45f) {
                                            flickUpActive = true
                                            lpJob?.cancel()
                                            lpJob = null
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                        } else if (flickUpActive && dy > -flickUpCancelPx) {
                                            flickUpActive = false
                                        }
                                    }
                                }
                                change.consume()
                            }

                            wasLongPress = longPressActive
                            wasFlickUp = flickUpActive
                            chosenIdx = selectedIdx
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            longPressActive = false
                            flickUpActive = false
                            selectedIdx = 0
                        }

                        if (released) {
                            val flickSym = currentFlickUp.value
                            when {
                                wasFlickUp && !flickSym.isNullOrEmpty() -> {
                                    currentCallbacks.value.onSecondarySymbol(flickSym)
                                }
                                wasLongPress -> {
                                    triggerQuickAction(chosenIdx)
                                }
                                else -> {
                                    currentCallbacks.value.onPrimaryChar(currentPrimary.value)
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed
                )
        ) {
            Icon(
                imageVector = NeximeIcons.EmojiSmile,
                contentDescription = null,
                tint = colors.keyHintLabel.copy(alpha = 0.72f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 3.dp, end = 3.5.dp)
                    .size(9.dp)
            )
            Text(
                text = primaryChar.toString(),
                color = colors.keyLabel,
                fontSize = 18.sp,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Center)
            )

            // Long-press popup always shows even if tap preview is disabled
            if (pressed && (longPressActive || flickUpActive || showTapPreviewPopup) && canShowKeyPreviewPopup(hostView)) {
                Popup(
                    alignment = if (longPressActive) Alignment.TopStart else Alignment.TopCenter,
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    if (longPressActive) {
                        Row(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(cellGapDp)
                        ) {
                            quickIcons.forEachIndexed { i, icon ->
                                val isSel = i == selectedIdx
                                Box(
                                    modifier = Modifier
                                        .width(cellWidthDp)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (isSel) colors.popupSelectedBg else Color.Transparent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = if (isSel) colors.popupSelectedText else colors.popupText,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    } else {
                        val isAccent = flickUpActive && !flickUpSymbol.isNullOrEmpty()
                        val bubbleText = if (isAccent) flickUpSymbol.orEmpty() else primaryChar.toString()
                        Box(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .widthIn(min = 46.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isAccent) colors.popupSelectedBg else colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = bubbleText,
                                color = if (isAccent) colors.popupSelectedText else colors.popupText,
                                fontSize = 26.sp,
                                fontWeight = if (isAccent) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Period `。` / `.` / `.com` key with accurate finger-to-cell mapping for long-press
 * multi-punctuation or domain suffix strip, plus optional vertical flick-up shortcut.
 */
@Composable
internal fun NeximePeriodPopupKey(
    primaryText: String,
    popupSymbols: List<String>,
    showTapPreviewPopup: Boolean = true,
    longPressDelayMs: Int = 280,
    flickUpSymbol: String? = null,
    compactPadding: Boolean = false,
    onDownFlushOthers: () -> Unit = {},
    onPrimaryTap: () -> Unit,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnPrimaryTap = rememberUpdatedState(onPrimaryTap)
    val currentSymbols = rememberUpdatedState(popupSymbols)
    val currentDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentFlickUp = rememberUpdatedState(flickUpSymbol)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)

    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var longPressActive by remember(resetEpoch) { mutableStateOf(false) }
    var flickUpActive by remember(resetEpoch) { mutableStateOf(false) }
    var selectedIdx by remember(resetEpoch) { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            pressed = false
            longPressActive = false
            flickUpActive = false
            selectedIdx = 0
        }
    }

    val isWideDomain = popupSymbols.any { it.length > 2 }
    val cellWidthDp = if (isWideDomain) 48.dp else 34.dp
    val cellGapDp = 2.dp
    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }
    val flickUpEnterPx = remember(density) { with(density) { 22.dp.toPx() } }
    val flickUpCancelPx = remember(density) { with(density) { 12.dp.toPx() } }
    // Exact cell stride matching actual rendered cell width + spacing (fixes 26.dp vs 36.dp desync!)
    val cellStridePx = remember(density, cellWidthDp) {
        with(density) { (cellWidthDp + cellGapDp).toPx().coerceAtLeast(1f) }
    }
    val defaultHint = if (primaryText.length > 1) null else popupSymbols.firstOrNull()

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = primaryText
                onClick(label = primaryText) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                    currentOnPrimaryTap.value()
                    true
                }
                val firstSym = popupSymbols.firstOrNull()
                if (!firstSym.isNullOrEmpty()) {
                    onLongClick(label = firstSym) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        currentCallbacks.value.onSecondarySymbol(firstSym)
                        true
                    }
                }
            }
            .pointerInput(cellStridePx, flickUpEnterPx, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var startX = down.position.x
                        var startY = down.position.y
                        var latestX = startX
                        var pointerId = down.id
                        var released = false
                        var wasLongPress = false
                        var wasFlickUp = false
                        var chosenIdx = 0
                        var lpJob: Job? = null

                        pressed = true
                        longPressActive = false
                        flickUpActive = false
                        selectedIdx = 0
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)

                            lpJob = launch {
                                delay(currentDelayMs.value.toLong())
                                if (isActive && pressed && !flickUpActive) {
                                    val symbols = currentSymbols.value
                                    val rawStep = ((startX - latestX + cellStridePx * 0.5f) / cellStridePx).toInt()
                                    selectedIdx = rawStep.coerceIn(0, maxOf(0, symbols.lastIndex))
                                    longPressActive = true
                                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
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
                                    latestX = change.position.x
                                }
                                if (!change.pressed) {
                                    released = !change.isConsumed
                                    change.consume()
                                    break
                                }
                                latestX = change.position.x
                                if (longPressActive) {
                                    val symbols = currentSymbols.value
                                    val rawStep = ((startX - latestX + cellStridePx * 0.5f) / cellStridePx).toInt()
                                    val nextIdx = rawStep.coerceIn(0, maxOf(0, symbols.lastIndex))
                                    if (nextIdx != selectedIdx) {
                                        selectedIdx = nextIdx
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                    }
                                } else {
                                    val flickSym = currentFlickUp.value
                                    if (!flickSym.isNullOrEmpty()) {
                                        val dx = change.position.x - startX
                                        val dy = change.position.y - startY
                                        if (!flickUpActive && dy <= -flickUpEnterPx && abs(dy) >= abs(dx) * 1.45f) {
                                            flickUpActive = true
                                            lpJob?.cancel()
                                            lpJob = null
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                        } else if (flickUpActive && dy > -flickUpCancelPx) {
                                            flickUpActive = false
                                        }
                                    }
                                }
                                change.consume()
                            }

                            wasLongPress = longPressActive
                            wasFlickUp = flickUpActive
                            chosenIdx = selectedIdx
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            longPressActive = false
                            flickUpActive = false
                            selectedIdx = 0
                        }

                        if (released) {
                            val flickSym = currentFlickUp.value
                            val symbols = currentSymbols.value
                            when {
                                wasFlickUp && !flickSym.isNullOrEmpty() -> {
                                    currentCallbacks.value.onSecondarySymbol(flickSym)
                                }
                                wasLongPress && symbols.isNotEmpty() -> {
                                    val sym = symbols.getOrElse(chosenIdx) { symbols.first() }
                                    currentCallbacks.value.onSecondarySymbol(sym)
                                }
                                else -> {
                                    currentOnPrimaryTap.value()
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed
                )
        ) {
            if (!defaultHint.isNullOrEmpty()) {
                Text(
                    text = defaultHint,
                    color = colors.readableKeyHint,
                    fontSize = 9.5.sp,
                    lineHeight = 10.sp,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 2.dp, end = 3.5.dp)
                )
            }

            Text(
                text = primaryText,
                color = colors.keyLabel,
                fontSize = if (primaryText.length > 2) 12.5.sp else 18.sp,
                fontWeight = if (primaryText.length > 2) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Center)
            )

            // Long-press popup ALWAYS displays even when tap preview is disabled (e.g. password mode)
            if (pressed && (longPressActive || flickUpActive || showTapPreviewPopup) && canShowKeyPreviewPopup(hostView)) {
                Popup(
                    alignment = if (longPressActive) Alignment.TopEnd else Alignment.TopCenter,
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    if (longPressActive) {
                        Row(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(cellGapDp)
                        ) {
                            for (i in popupSymbols.indices.reversed()) {
                                val sym = popupSymbols[i]
                                val isSel = i == selectedIdx
                                Box(
                                    modifier = Modifier
                                        .width(cellWidthDp)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (isSel) colors.popupSelectedBg else Color.Transparent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = sym,
                                        color = if (isSel) colors.popupSelectedText else colors.popupText,
                                        fontSize = if (sym.length > 2) 13.sp else 19.sp,
                                        fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    } else {
                        val isAccent = flickUpActive && !flickUpSymbol.isNullOrEmpty()
                        val bubbleText = if (isAccent) flickUpSymbol.orEmpty() else primaryText
                        Box(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .widthIn(min = 46.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isAccent) colors.popupSelectedBg else colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = bubbleText,
                                color = if (isAccent) colors.popupSelectedText else colors.popupText,
                                fontSize = if (bubbleText.length > 2) 17.sp else 26.sp,
                                fontWeight = if (isAccent) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Zero-latency `pointerInput` typing key with multi-character alternate strip support,
 * accurate cell-stride horizontal slide selection, borderless Material You support,
 * and password-safe popup visibility (tap bubble suppressed, long-press alternates always shown).
 */
@Composable
internal fun NeximeTypingKey(
    slotId: String,
    label: String,
    hint: String? = null,
    secondarySymbol: String? = null,
    alternates: List<String> = emptyList(),
    flickUpSymbol: String? = null,
    style: KeyVisualStyle = KeyVisualStyle.LETTER,
    fontSizeSp: Float = 22f,
    compactPadding: Boolean = false,
    showPreviewPopup: Boolean = true,
    longPressDelayMs: Int = 280,
    alignAlternatesEnd: Boolean = false,
    outerAlignment: Alignment = Alignment.Center,
    keycapWidthFraction: Float = 1f,
    onDownFlushOthers: () -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    onTap: () -> Unit,
    onLongPress: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current

    val effectiveAlternates = remember(alternates, secondarySymbol) {
        when {
            alternates.isNotEmpty() -> alternates
            !secondarySymbol.isNullOrEmpty() -> listOf(secondarySymbol)
            else -> emptyList()
        }
    }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentAlternates = rememberUpdatedState(effectiveAlternates)
    val currentFlickUp = rememberUpdatedState(flickUpSymbol)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPress)
    val currentDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentAlignAlternatesEnd = rememberUpdatedState(alignAlternatesEnd)
    val currentFlush = rememberUpdatedState(onDownFlushOthers)

    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }
    var longPressTriggered by remember(slotId, resetEpoch) { mutableStateOf(false) }
    var flickUpTriggered by remember(slotId, resetEpoch) { mutableStateOf(false) }
    var selectedAltIdx by remember(slotId, resetEpoch) { mutableIntStateOf(0) }

    DisposableEffect(slotId) {
        onDispose {
            pressed = false
            longPressTriggered = false
            flickUpTriggered = false
            selectedAltIdx = 0
        }
    }

    val bgColor = when (style) {
        KeyVisualStyle.LETTER -> if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg
        KeyVisualStyle.MODIFIER -> if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveBg
        KeyVisualStyle.PILL -> if (pressed) colors.pillKeyPressedBg else colors.pillKeyBg
        KeyVisualStyle.ACTION -> if (pressed) colors.actionKeyPressedBg else colors.actionKeyBg
    }
    val contentColor = when (style) {
        KeyVisualStyle.LETTER, KeyVisualStyle.MODIFIER -> colors.keyLabel
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveContent
        KeyVisualStyle.PILL -> colors.pillKeyContent
        KeyVisualStyle.ACTION -> colors.actionKeyContent
    }
    val isPill = style == KeyVisualStyle.PILL || style == KeyVisualStyle.ACTION
    val isActionOrActive = style == KeyVisualStyle.ACTION || style == KeyVisualStyle.MODIFIER_ACTIVE
    val hasElevation = !isActionOrActive

    val cellWidthDp = 34.dp
    val cellGapDp = 2.dp
    val cellStridePx = remember(density) { with(density) { (cellWidthDp + cellGapDp).toPx().coerceAtLeast(1f) } }
    val flickUpEnterPx = remember(density) { with(density) { 20.dp.toPx() } }
    val flickUpCancelPx = remember(density) { with(density) { 10.dp.toPx() } }
    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
                onClick(label = label) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                    currentOnTap.value()
                    true
                }
                val firstAlt = effectiveAlternates.firstOrNull()
                if (!firstAlt.isNullOrEmpty() && onLongPress != null) {
                    onLongClick(label = firstAlt) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        currentOnLongPress.value?.invoke(firstAlt)
                        true
                    }
                }
            }
            .pointerInput(slotId, resetEpoch, cellStridePx, flickUpEnterPx) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentFlush.value()
                        var startX = down.position.x
                        var startY = down.position.y
                        var altOpenX = startX
                        var latestX = startX
                        var pointerId = down.id
                        var released = false
                        var firedLongPress = false
                        var firedFlickUp = false
                        var chosenAltIdx = 0
                        var lpJob: Job? = null

                        pressed = true
                        longPressTriggered = false
                        flickUpTriggered = false
                        selectedAltIdx = 0
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)

                            val alts = currentAlternates.value
                            val lpHandler = currentOnLongPress.value
                            if (alts.isNotEmpty() && lpHandler != null) {
                                lpJob = launch {
                                    delay(currentDelayMs.value.toLong())
                                    if (isActive && pressed && !flickUpTriggered) {
                                        altOpenX = latestX
                                        longPressTriggered = true
                                        selectedAltIdx = 0
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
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
                                    altOpenX = change.position.x
                                    latestX = change.position.x
                                }
                                if (!change.pressed) {
                                    released = !change.isConsumed
                                    change.consume()
                                    break
                                }
                                latestX = change.position.x
                                if (longPressTriggered) {
                                    val liveAlts = currentAlternates.value
                                    if (liveAlts.size > 1) {
                                        val rawOffset = if (currentAlignAlternatesEnd.value) {
                                            ((altOpenX - latestX) / cellStridePx).roundToInt()
                                        } else {
                                            ((latestX - altOpenX) / cellStridePx).roundToInt()
                                        }
                                        val nextIdx = rawOffset.coerceIn(0, liveAlts.lastIndex)
                                        if (nextIdx != selectedAltIdx) {
                                            selectedAltIdx = nextIdx
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                        }
                                    }
                                } else {
                                    val flickSym = currentFlickUp.value
                                    if (!flickSym.isNullOrEmpty() && currentOnLongPress.value != null) {
                                        val dx = change.position.x - startX
                                        val dy = change.position.y - startY
                                        if (!flickUpTriggered && dy <= -flickUpEnterPx && abs(dy) >= abs(dx) * 1.4f) {
                                            flickUpTriggered = true
                                            lpJob?.cancel()
                                            lpJob = null
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                        } else if (flickUpTriggered && dy > -flickUpCancelPx) {
                                            flickUpTriggered = false
                                        }
                                    }
                                }
                                change.consume()
                            }

                            firedLongPress = longPressTriggered
                            firedFlickUp = flickUpTriggered
                            chosenAltIdx = selectedAltIdx
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            longPressTriggered = false
                            flickUpTriggered = false
                            selectedAltIdx = 0
                        }

                        if (released) {
                            val activeAlts = currentAlternates.value
                            val activeLp = currentOnLongPress.value
                            val flickSym = currentFlickUp.value
                            when {
                                firedFlickUp && !flickSym.isNullOrEmpty() && activeLp != null -> {
                                    activeLp(flickSym)
                                }
                                firedLongPress && activeAlts.isNotEmpty() && activeLp != null -> {
                                    val sym = activeAlts.getOrElse(chosenAltIdx) { activeAlts.first() }
                                    activeLp(sym)
                                }
                                else -> {
                                    currentOnTap.value()
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = outerAlignment
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(keycapWidthFraction)
                .fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = hasElevation,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed,
                    isActionOrActive = isActionOrActive
                )
        ) {
            if (!hint.isNullOrEmpty()) {
                Text(
                    text = hint,
                    color = colors.readableKeyHint,
                    fontSize = if (hint.length >= 4) 8.5.sp else 9.5.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 2.dp, end = 3.5.dp)
                )
            }

            val isLowerSingle = label.length == 1 && label[0].isLowerCase()
            Text(
                text = label,
                color = contentColor,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp + 1f).sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = if (!hint.isNullOrEmpty() && isLowerSingle) 1.dp else 0.dp)
            )

            // Password-safe rule: show long-press/flick-up popup ALWAYS; tap bubble only if showPreviewPopup
            val shouldShowPopup = pressed &&
                (longPressTriggered || flickUpTriggered || showPreviewPopup) &&
                canShowKeyPreviewPopup(hostView)
            if (shouldShowPopup) {
                Popup(
                    alignment = when {
                        longPressTriggered && effectiveAlternates.size > 1 && alignAlternatesEnd -> Alignment.TopEnd
                        longPressTriggered && effectiveAlternates.size > 1 -> Alignment.TopStart
                        else -> Alignment.TopCenter
                    },
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    if (longPressTriggered && effectiveAlternates.size > 1) {
                        val displayIndices = if (alignAlternatesEnd) {
                            effectiveAlternates.indices.reversed()
                        } else {
                            effectiveAlternates.indices
                        }
                        Row(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(cellGapDp)
                        ) {
                            for (idx in displayIndices) {
                                val sym = effectiveAlternates[idx]
                                val isSel = idx == selectedAltIdx
                                Box(
                                    modifier = Modifier
                                        .width(cellWidthDp)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (isSel) colors.popupSelectedBg else Color.Transparent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = sym,
                                        color = if (isSel) colors.popupSelectedText else colors.popupText,
                                        fontSize = 19.sp,
                                        fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    } else {
                        val activePreview = when {
                            flickUpTriggered && !flickUpSymbol.isNullOrEmpty() -> flickUpSymbol
                            longPressTriggered && effectiveAlternates.isNotEmpty() -> effectiveAlternates.first()
                            else -> label
                        }
                        val isAccentPopup = longPressTriggered || flickUpTriggered
                        val previewBg = if (isAccentPopup) colors.popupSelectedBg else colors.popupBg
                        val previewFg = if (isAccentPopup) colors.popupSelectedText else colors.popupText
                        val isMultiCodePoint = activePreview.codePointCount(0, activePreview.length) > 1
                        Box(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .widthIn(min = 46.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(previewBg)
                                .border(
                                    width = 0.8.dp,
                                    color = colors.divider.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = activePreview,
                                color = previewFg,
                                fontSize = if (isMultiCodePoint) 20.sp else 26.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}
