package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.window.Popup
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource

// =================================================================================================
// Specialized `NeximeDigitSubMode` Layouts (`PHONE`, `DATETIME`, `NUMBER_PIN`, `SIGNED_DECIMAL`, `PLAIN`)
// =================================================================================================

@Composable
internal fun NeximeDigitLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    when (slice.digitSubMode) {
        NeximeDigitSubMode.PHONE -> NeximePhoneDialpadLayer(
            slice = slice,
            bodyHeight = bodyHeight,
            callbacks = callbacks
        )
        NeximeDigitSubMode.DATETIME -> NeximeDateTimePadLayer(
            slice = slice,
            bodyHeight = bodyHeight,
            callbacks = callbacks
        )
        NeximeDigitSubMode.NUMBER_PIN -> NeximePinPadLayer(
            slice = slice,
            bodyHeight = bodyHeight,
            callbacks = callbacks
        )
        NeximeDigitSubMode.NUMBER_SIGNED_DECIMAL -> NeximeSignedDecimalPadLayer(
            slice = slice,
            bodyHeight = bodyHeight,
            callbacks = callbacks
        )
        NeximeDigitSubMode.NUMBER_PLAIN -> NeximePlainNumericLayer(
            slice = slice,
            bodyHeight = bodyHeight,
            callbacks = callbacks
        )
    }
}

@Composable
private fun NeximePhoneDialpadLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val context = LocalContext.current
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val isCompact = bodyHeight < 156.dp
    val isUltraCompact = bodyHeight < 136.dp
    val digitFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 18.5f
        else -> 23f
    }
    val dashFontSp = when {
        isUltraCompact -> 16f
        isCompact -> 18f
        else -> 22f
    }
    val modIconSize = when {
        isUltraCompact -> 16.5.dp
        isCompact -> 18.5.dp
        else -> 22.dp
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Row 1: 1 | 2 ABC | 3 DEF | -
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeDialpadKey("phone_1", "1", "", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("1") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_2", "2", "ABC", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("2") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_3", "3", "DEF", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("3") }, null, Modifier.weight(1f))
            NeximeTypingKey(
                slotId = "phone_dash",
                label = "-",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = dashFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("-") },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 2: 4 GHI | 5 JKL | 6 MNO | Space
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeDialpadKey("phone_4", "4", "GHI", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("4") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_5", "5", "JKL", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("5") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_6", "6", "MNO", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("6") }, null, Modifier.weight(1f))
            NeximeIconTapKey(
                slotId = "phone_space",
                icon = NeximeIcons.SpaceBar,
                contentDescription = context.getString(R.string.cd_key_space),
                style = KeyVisualStyle.MODIFIER,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                onTap = { callbacks.onSpaceTap() },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 3: 7 PQRS | 8 TUV | 9 WXYZ | Backspace
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeDialpadKey("phone_7", "7", "PQRS", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("7") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_8", "8", "TUV", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("8") }, null, Modifier.weight(1f))
            NeximeDialpadKey("phone_9", "9", "WXYZ", null, digitFontSp, isCompact, isUltraCompact, longPressDelayMs, callbacks, { callbacks.onCommitSymbolText("9") }, null, Modifier.weight(1f))
            NeximeBackspaceKey(
                rawInputEmpty = slice.rawInputEmpty,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
        // Row 4: * (long-press , pause) | 0 + (long-press +) | # (long-press ; wait) | Action
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeDialpadKey(
                slotId = "phone_star",
                digit = "*",
                subLabel = ",",
                secondarySymbol = ",",
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                isUltraCompact = isUltraCompact,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("*") },
                onLongPress = { callbacks.onCommitSymbolText(",") },
                modifier = Modifier.weight(1f)
            )
            NeximeDialpadKey(
                slotId = "phone_0",
                digit = "0",
                subLabel = "+",
                secondarySymbol = "+",
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                isUltraCompact = isUltraCompact,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("0") },
                onLongPress = { callbacks.onCommitSymbolText("+") },
                modifier = Modifier.weight(1f)
            )
            NeximeDialpadKey(
                slotId = "phone_hash",
                digit = "#",
                subLabel = ";",
                secondarySymbol = ";",
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                isUltraCompact = isUltraCompact,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("#") },
                onLongPress = { callbacks.onCommitSymbolText(";") },
                modifier = Modifier.weight(1f)
            )
            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun NeximeDialpadKey(
    slotId: String,
    digit: String,
    subLabel: String,
    secondarySymbol: String?,
    fontSizeSp: Float = 23f,
    compactPadding: Boolean = false,
    isUltraCompact: Boolean = false,
    longPressDelayMs: Int,
    callbacks: NeximeKeyboardCallbacks,
    onTap: () -> Unit,
    onLongPress: ((String) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPress)
    val currentSecondary = rememberUpdatedState(secondarySymbol)
    val currentDelayMs = rememberUpdatedState(longPressDelayMs)
    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }

    DisposableEffect(slotId) {
        onDispose { pressed = false }
    }

    val cdText = if (subLabel.isNotEmpty()) "$digit $subLabel" else digit

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = cdText
                onClick(label = cdText) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                    currentOnTap.value()
                    true
                }
                if (!secondarySymbol.isNullOrEmpty() && onLongPress != null) {
                    onLongClick(label = secondarySymbol) {
                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                        currentOnLongPress.value?.invoke(secondarySymbol)
                        true
                    }
                }
            }
            .pointerInput(slotId, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var up: PointerInputChange? = null
                        var firedLongPress = false
                        var lpJob: Job? = null

                        pressed = true
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            val sec = currentSecondary.value
                            val lp = currentOnLongPress.value
                            if (!sec.isNullOrEmpty() && lp != null) {
                                lpJob = launch {
                                    delay(currentDelayMs.value.toLong())
                                    if (isActive && pressed) {
                                        firedLongPress = true
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        lp(sec)
                                    }
                                }
                            }
                            up = waitForUpOrCancellation()
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                        }

                        val released = up
                        if (released != null) {
                            released.consume()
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
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 1.8.dp else 3.5.dp)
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
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(if (compactPadding) 2.dp else 4.dp)
            ) {
                Text(
                    text = digit,
                    color = colors.keyLabel,
                    fontSize = fontSizeSp.sp,
                    lineHeight = (fontSizeSp + 1f).sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1
                )
                if (subLabel.isNotEmpty()) {
                    Text(
                        text = subLabel,
                        color = colors.keyHintLabel,
                        fontSize = when {
                            isUltraCompact -> 7.5.sp
                            compactPadding -> 9.sp
                            else -> 11.sp
                        },
                        lineHeight = when {
                            isUltraCompact -> 8.5.sp
                            compactPadding -> 10.sp
                            else -> 12.sp
                        },
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(bottom = if (compactPadding) 1.dp else 3.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun NeximeDateTimePadLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val context = LocalContext.current
    val allowPreview = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val isCompact = bodyHeight < 156.dp
    val isUltraCompact = bodyHeight < 136.dp
    val digitFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 18.5f
        else -> 23f
    }
    val symFontSp = when {
        isUltraCompact -> 15.5f
        isCompact -> 17.5f
        else -> 21f
    }
    val modIconSize = when {
        isUltraCompact -> 16.5.dp
        isCompact -> 18.5.dp
        else -> 22.dp
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Row 1: 1 2 3 -
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("1", "2", "3").forEach { d ->
                NeximeTypingKey(
                    slotId = "dt_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeTypingKey(
                slotId = "dt_dash",
                label = "-",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = symFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("-") },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 2: 4 5 6 /
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("4", "5", "6").forEach { d ->
                NeximeTypingKey(
                    slotId = "dt_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeTypingKey(
                slotId = "dt_slash",
                label = "/",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = symFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("/") },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 3: 7 8 9 Backspace
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("7", "8", "9").forEach { d ->
                NeximeTypingKey(
                    slotId = "dt_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeBackspaceKey(
                rawInputEmpty = slice.rawInputEmpty,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
        // Row 4: : | 0 | Space | Action
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeTypingKey(
                slotId = "dt_colon",
                label = ":",
                hint = ".",
                secondarySymbol = ".",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = symFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(":") },
                onLongPress = { callbacks.onCommitSymbolText(it) },
                modifier = Modifier.weight(1f)
            )
            NeximeTypingKey(
                slotId = "dt_0",
                label = "0",
                style = KeyVisualStyle.LETTER,
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                showPreviewPopup = allowPreview,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("0") },
                modifier = Modifier.weight(1f)
            )
            NeximeIconTapKey(
                slotId = "dt_space",
                icon = NeximeIcons.SpaceBar,
                contentDescription = context.getString(R.string.cd_key_space),
                style = KeyVisualStyle.MODIFIER,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                onTap = { callbacks.onSpaceTap() },
                modifier = Modifier.weight(1f)
            )
            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun NeximePinPadLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val isCompact = bodyHeight < 156.dp
    val isUltraCompact = bodyHeight < 136.dp
    val digitFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 19f
        else -> 24f
    }
    val clearFontSp = when {
        isUltraCompact -> 11.5f
        isCompact -> 12.5f
        else -> 14f
    }
    val modIconSize = when {
        isUltraCompact -> 16.5.dp
        isCompact -> 18.5.dp
        else -> 22.dp
    }

    // Focused clean 3x4 PIN pad (1..9, Clear, 0) + right Backspace & Action column (ZERO ABC/!?#/math clutter)
    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(3f)
                .fillMaxHeight()
        ) {
            DIGIT_GRID_ROWS.forEachIndexed { rIdx, rowDigits ->
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    rowDigits.forEach { d ->
                        NeximeTypingKey(
                            slotId = "pin_${rIdx}_$d",
                            label = d,
                            style = KeyVisualStyle.LETTER,
                            fontSizeSp = digitFontSp,
                            compactPadding = isCompact,
                            showPreviewPopup = false,
                            callbacks = callbacks,
                            onTap = { callbacks.onCommitSymbolText(d) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                NeximeActionTextKey(
                    slotId = "pin_clear",
                    label = stringResource(R.string.keyboard_clear),
                    contentDescription = stringResource(R.string.keyboard_clear),
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = clearFontSp,
                    compactPadding = isCompact,
                    callbacks = callbacks,
                    onTap = {
                        callbacks.onClearComposing()
                        callbacks.onBackspaceDeleteWord()
                    },
                    modifier = Modifier.weight(1f)
                )
                NeximeTypingKey(
                    slotId = "pin_0",
                    label = "0",
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = false,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText("0") },
                    modifier = Modifier.weight(2f)
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            NeximeBackspaceKey(
                rawInputEmpty = slice.rawInputEmpty,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun NeximeSignedDecimalPadLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val context = LocalContext.current
    val allowPreview = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val isCompact = bodyHeight < 156.dp
    val isUltraCompact = bodyHeight < 136.dp
    val digitFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 19f
        else -> 24f
    }
    val minusFontSp = when {
        isUltraCompact -> 16f
        isCompact -> 18f
        else -> 22f
    }
    val dotFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 18.5f
        else -> 23f
    }
    val commaFontSp = when {
        isUltraCompact -> 15.5f
        isCompact -> 17.5f
        else -> 21f
    }
    val modIconSize = when {
        isUltraCompact -> 16.5.dp
        isCompact -> 18.5.dp
        else -> 22.dp
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Row 1: 1 2 3 -
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("1", "2", "3").forEach { d ->
                NeximeTypingKey(
                    slotId = "sd_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeTypingKey(
                slotId = "sd_minus",
                label = "-",
                hint = "+",
                secondarySymbol = "+",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = minusFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("-") },
                onLongPress = { callbacks.onCommitSymbolText(it) },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 2: 4 5 6 Space
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("4", "5", "6").forEach { d ->
                NeximeTypingKey(
                    slotId = "sd_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeIconTapKey(
                slotId = "sd_space",
                icon = NeximeIcons.SpaceBar,
                contentDescription = context.getString(R.string.cd_key_space),
                style = KeyVisualStyle.MODIFIER,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                onTap = { callbacks.onSpaceTap() },
                modifier = Modifier.weight(1f)
            )
        }
        // Row 3: 7 8 9 Backspace
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            listOf("7", "8", "9").forEach { d ->
                NeximeTypingKey(
                    slotId = "sd_$d",
                    label = d,
                    style = KeyVisualStyle.LETTER,
                    fontSizeSp = digitFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = allowPreview,
                    longPressDelayMs = longPressDelayMs,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText(d) },
                    modifier = Modifier.weight(1f)
                )
            }
            NeximeBackspaceKey(
                rawInputEmpty = slice.rawInputEmpty,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
        // Row 4: . | 0 | , | Action
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            NeximeTypingKey(
                slotId = "sd_dot",
                label = ".",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = dotFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(".") },
                modifier = Modifier.weight(1f)
            )
            NeximeTypingKey(
                slotId = "sd_0",
                label = "0",
                style = KeyVisualStyle.LETTER,
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                showPreviewPopup = allowPreview,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("0") },
                modifier = Modifier.weight(1f)
            )
            NeximeTypingKey(
                slotId = "sd_comma",
                label = ",",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = commaFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(",") },
                modifier = Modifier.weight(1f)
            )
            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun NeximePlainNumericLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val isCompact = bodyHeight < 156.dp
    val isUltraCompact = bodyHeight < 136.dp
    val digitFontSp = when {
        isUltraCompact -> 16.5f
        isCompact -> 19f
        else -> 24f
    }
    val opFontSp = when {
        isUltraCompact -> 14.5f
        isCompact -> 16.5f
        else -> 19f
    }
    val actionTextSp = when {
        isUltraCompact -> 11.5f
        isCompact -> 12.5f
        else -> 13.5f
    }
    val modIconSize = when {
        isUltraCompact -> 16.5.dp
        isCompact -> 18.5.dp
        else -> 22.dp
    }
    val allowKeyPreview = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val backLabel = if (slice.englishMode || !isT9CapableInputMode(slice.inputMode)) "ABC" else "中"
    val railVertPad = if (isCompact) 3.6.dp else 7.dp
    val operatorItemHeight = (((bodyHeight - 4.dp) * 0.762f - railVertPad) / 4f)
        .coerceAtLeast(if (isUltraCompact) 18.dp else 24.dp)

    Column(modifier = Modifier.fillMaxSize()) {
        // Upper 76.2%: 15% scrollable operators + 70% 3x3 digits + 15% %/Space/Backspace
        Row(
            modifier = Modifier
                .weight(0.762f)
                .fillMaxWidth()
        ) {
            // Left 15% scrollable operator rail (+ - * / ( ))
            Box(
                modifier = Modifier
                    .weight(0.15f)
                    .fillMaxHeight()
                    .padding(horizontal = 3.dp, vertical = if (isCompact) 1.8.dp else 3.5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        if (colors.showKeyBorders) colors.modifierKeyBg
                        else colors.modifierKeyBg.copy(alpha = 0.55f)
                    )
            ) {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(DIGIT_OPERATORS) { op ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(operatorItemHeight)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = op
                                    onClick(label = op) {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onCommitSymbolText(op)
                                        true
                                    }
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onCommitSymbolText(op)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = op,
                                color = colors.keyLabel,
                                fontSize = opFontSp.sp,
                                lineHeight = (opFontSp + 1f).sp,
                                fontWeight = FontWeight.Normal,
                                maxLines = 1
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth(0.7f)
                                    .height(0.5.dp)
                                    .background(colors.divider.copy(alpha = 0.5f))
                            )
                        }
                    }
                }
            }

            // Center 70% 3x3 big digits (1..9)
            Column(
                modifier = Modifier
                    .weight(0.70f)
                    .fillMaxHeight()
            ) {
                DIGIT_GRID_ROWS.forEachIndexed { rIdx, rowDigits ->
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        rowDigits.forEachIndexed { colIdx, d ->
                            val alts = KEY_ALTERNATES_MAP[d].orEmpty()
                            NeximeTypingKey(
                                slotId = "digit_${rIdx}_$d",
                                label = d,
                                secondarySymbol = alts.firstOrNull(),
                                alternates = alts,
                                style = KeyVisualStyle.LETTER,
                                fontSizeSp = digitFontSp,
                                compactPadding = isCompact,
                                showPreviewPopup = allowKeyPreview,
                                longPressDelayMs = longPressDelayMs,
                                alignAlternatesEnd = colIdx >= 2,
                                callbacks = callbacks,
                                onTap = { callbacks.onCommitSymbolText(d) },
                                onLongPress = { callbacks.onSecondarySymbol(it) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // Right 15% action rail: %, SpaceBar, Backspace
            Column(
                modifier = Modifier
                    .weight(0.15f)
                    .fillMaxHeight()
            ) {
                NeximeTypingKey(
                    slotId = "digit_percent",
                    label = "%",
                    alternates = resolveSymbolAlternates("%", null),
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = opFontSp,
                    compactPadding = isCompact,
                    showPreviewPopup = false,
                    longPressDelayMs = longPressDelayMs,
                    alignAlternatesEnd = true,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText("%") },
                    onLongPress = { callbacks.onSecondarySymbol(it) },
                    modifier = Modifier.weight(1f)
                )

                NeximeIconTapKey(
                    slotId = "digit_space",
                    icon = NeximeIcons.SpaceBar,
                    contentDescription = context.getString(R.string.cd_key_space),
                    style = KeyVisualStyle.MODIFIER,
                    iconSize = modIconSize,
                    compactPadding = isCompact,
                    callbacks = callbacks,
                    onTap = { callbacks.onSpaceTap() },
                    modifier = Modifier.weight(1f)
                )

                NeximeBackspaceKey(
                    rawInputEmpty = slice.rawInputEmpty,
                    iconSize = modIconSize,
                    compactPadding = isCompact,
                    callbacks = callbacks,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Bottom 23.8% (res/Zta.xml: 1.5f | 1.0f | 1.33f | 2.34f | 1.33f | 1.0f | 1.5f)
        Row(
            modifier = Modifier
                .weight(0.238f)
                .fillMaxWidth()
        ) {
            NeximeActionTextKey(
                slotId = "digit_back_prime",
                label = backLabel,
                contentDescription = context.getString(R.string.cd_key_letters),
                style = KeyVisualStyle.PILL,
                fontSizeSp = actionTextSp,
                compactPadding = isCompact,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(NeximeLayer.PRIME) },
                modifier = Modifier.weight(1.5f)
            )

            NeximeTypingKey(
                slotId = "digit_comma",
                label = ",",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = opFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(",") },
                modifier = Modifier.weight(1.0f)
            )

            NeximeActionTextKey(
                slotId = "digit_to_symbol",
                label = "!?#",
                contentDescription = context.getString(R.string.cd_key_symbols),
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = actionTextSp,
                compactPadding = isCompact,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(NeximeLayer.SYMBOL_1) },
                modifier = Modifier.weight(1.33f)
            )

            val zeroAlts = KEY_ALTERNATES_MAP["0"].orEmpty()
            NeximeTypingKey(
                slotId = "digit_zero",
                label = "0",
                secondarySymbol = zeroAlts.firstOrNull(),
                alternates = zeroAlts,
                style = KeyVisualStyle.LETTER,
                fontSizeSp = digitFontSp,
                compactPadding = isCompact,
                showPreviewPopup = allowKeyPreview,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("0") },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(2.34f)
            )

            NeximeTypingKey(
                slotId = "digit_equals",
                label = "=",
                alternates = resolveSymbolAlternates("=", null),
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = opFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                longPressDelayMs = longPressDelayMs,
                alignAlternatesEnd = true,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("=") },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.33f)
            )

            NeximeTypingKey(
                slotId = "digit_period",
                label = ".",
                hint = ":",
                secondarySymbol = ":",
                alternates = listOf(":", "："),
                flickUpSymbol = if (slice.flickUpEnabled) ":" else null,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = opFontSp,
                compactPadding = isCompact,
                showPreviewPopup = false,
                longPressDelayMs = longPressDelayMs,
                alignAlternatesEnd = true,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(".") },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompact,
                callbacks = callbacks,
                modifier = Modifier.weight(1.5f)
            )
        }
    }
}

// =================================================================================================
// Core Reusable Keys (Comma Quick-Action, Period/.com Popup, Typing Key, Action, Globe, Backspace, Spacebar, Enter)
// =================================================================================================
