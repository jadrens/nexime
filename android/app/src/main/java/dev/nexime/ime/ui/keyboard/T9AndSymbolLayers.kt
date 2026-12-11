package dev.nexime.ime

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.Dp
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
import androidx.compose.ui.res.stringResource

// =================================================================================================
// NexIME 9-Key Chinese T9 Layout (`NeximeT9Layer`)
// =================================================================================================

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NeximeT9Layer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val isCompactBody = bodyHeight < 156.dp
    val modIconSize = if (isCompactBody) 17.5.dp else 21.dp
    val railItemHeight = (((bodyHeight - 4.dp) * 0.762f - 7.dp) / 4f).coerceAtLeast(if (isCompactBody) 24.dp else 28.dp)

    // 5-column layout: Left+Center (0.95f + 3*1.35f = 5.00f) + Right Action Rail (1.05f)
    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(5.00f)
                .fillMaxHeight()
        ) {
            // Rows 1-3: Left Syllable/Punctuation Rail (0.95f) + 3x3 T9 Pad (4.05f)
            Row(
                modifier = Modifier
                    .weight(0.762f)
                    .fillMaxWidth()
            ) {
                // Left Scrollable Rail (0.95f)
                Box(
                    modifier = Modifier
                        .weight(0.95f)
                        .fillMaxHeight()
                        .padding(horizontal = 3.dp, vertical = if (isCompactBody) 2.2.dp else 3.5.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            if (colors.showKeyBorders) colors.modifierKeyBg
                            else colors.modifierKeyBg.copy(alpha = 0.55f)
                        )
                ) {
                    if (slice.t9SidebarSyllables.isNotEmpty()) {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(slice.t9SidebarSyllables) { opt ->
                                val isLocked = opt.isLocked
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(railItemHeight)
                                        .background(
                                            if (isLocked) colors.modifierActiveBg.copy(alpha = 0.24f)
                                            else Color.Transparent
                                        )
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = opt.syllable
                                            onClick(label = opt.syllable) {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                callbacks.onT9SyllableSelect(opt)
                                                true
                                            }
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onT9SyllableSelect(opt)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (isLocked) "✓${opt.syllable}" else opt.syllable,
                                        color = if (isLocked) colors.candidateHighlightText else colors.keyLabel,
                                        fontSize = if (isCompactBody) 12.5.sp else 13.5.sp,
                                        fontWeight = if (isLocked) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth(0.72f)
                                            .height(0.5.dp)
                                            .background(colors.divider.copy(alpha = 0.5f))
                                    )
                                }
                            }
                        }
                    } else {
                        val idlePunctuations = slice.t9IdlePunctuations.ifEmpty { DEFAULT_T9_IDLE_PUNCTUATIONS }
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(idlePunctuations) { punc ->
                                val editPunctuationLabel = stringResource(R.string.keyboard_edit_9_key_punctuation)
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(railItemHeight)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = punc
                                            onClick(label = punc) {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                callbacks.onCommitSymbolText(punc)
                                                true
                                            }
                                            onLongClick(label = editPunctuationLabel) {
                                                callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                                callbacks.onOpenSettingsSection("t9_punct")
                                                true
                                            }
                                        }
                                        .combinedClickable(
                                            onClick = {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                callbacks.onCommitSymbolText(punc)
                                            },
                                            onLongClick = {
                                                callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                                callbacks.onOpenSettingsSection("t9_punct")
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = punc,
                                        color = colors.keyLabel,
                                        fontSize = if (isCompactBody) 15.sp else 17.sp,
                                        fontWeight = FontWeight.Normal,
                                        maxLines = 1
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth(0.72f)
                                            .height(0.5.dp)
                                            .background(colors.divider.copy(alpha = 0.5f))
                                    )
                                }
                            }
                        }
                    }
                }

                // Center 3x3 T9 Pad (3 x 1.35f = 4.05f)
                Column(
                    modifier = Modifier
                        .weight(4.05f)
                        .fillMaxHeight()
                ) {
                    T9_GRID_ROWS.forEach { rowSpecs ->
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            rowSpecs.forEach { spec ->
                                val isIdleKeyOne = spec.digit == '1' && slice.rawInputEmpty
                                val effectiveSpec = if (isIdleKeyOne) {
                                    spec.copy(letters = "，/.", subHint = stringResource(R.string.keyboard_punctuation), lettersRes = null)
                                } else {
                                    spec
                                }
                                NeximeT9DigitKey(
                                    spec = effectiveSpec,
                                    isCompact = isCompactBody,
                                    longPressDelayMs = longPressDelayMs,
                                    flickUpEnabled = slice.flickUpEnabled,
                                    popupAlternates = if (isIdleKeyOne) {
                                        listOf(".", "。", "？", "！", "1", "@", "、")
                                    } else {
                                        emptyList()
                                    },
                                    onSelectAlternate = { sym -> callbacks.onCommitSymbolText(sym) },
                                    callbacks = callbacks,
                                    onTap = { callbacks.onT9DigitTap(spec.digit) },
                                    onLongPressDigit = { callbacks.onSecondarySymbol(spec.digit.toString()) },
                                    modifier = Modifier.weight(1.35f)
                                )
                            }
                        }
                    }
                }
            }

            // Bottom Row: !?# (Symbol) | 123 (Digit) | 中/En | Spacebar
            Row(
                modifier = Modifier
                    .weight(0.238f)
                    .fillMaxWidth()
            ) {
                NeximeActionTextKey(
                    slotId = "t9_sym",
                    label = "!?#",
                    contentDescription = context.getString(R.string.cd_key_symbols),
                    style = KeyVisualStyle.PILL,
                    fontSizeSp = 13f,
                    callbacks = callbacks,
                    onTap = { callbacks.onSwitchLayer(NeximeLayer.SYMBOL_1) },
                    modifier = Modifier.weight(0.95f)
                )

                NeximeActionTextKey(
                    slotId = "t9_digit",
                    label = "123",
                    contentDescription = stringResource(R.string.keyboard_number_pad),
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = 13f,
                    callbacks = callbacks,
                    onTap = { callbacks.onSwitchLayer(NeximeLayer.DIGIT) },
                    modifier = Modifier.weight(0.90f)
                )

                NeximeGlobeKey(
                    inputLanguage = slice.inputLanguage,
                    recentInputLanguages = slice.recentInputLanguages,
                    hideJapaneseInput = slice.hideJapaneseInput,
                    languageSelectionEnabled = slice.inputMode == NeximeInputMode.NORMAL,
                    compactPadding = true,
                    callbacks = callbacks,
                    modifier = Modifier.weight(0.90f)
                )

                NeximeSpacebarKey(
                    label = if (!slice.rawInputEmpty) "" else stringResource(R.string.keyboard_9_key),
                    isIncognito = slice.isIncognito,
                    allowVoiceHold = !slice.isIncognito && slice.inputMode != NeximeInputMode.PASSWORD,
                    callbacks = callbacks,
                    modifier = Modifier.weight(1.45f)
                )
            }
        }

        // Right Action Rail (1.05f): Backspace | 重输/, | Enter (spanning cleanly)
        Column(
            modifier = Modifier
                .weight(1.05f)
                .fillMaxHeight()
        ) {
            NeximeBackspaceKey(
                rawInputEmpty = slice.rawInputEmpty,
                iconSize = modIconSize,
                compactPadding = isCompactBody,
                callbacks = callbacks,
                modifier = Modifier.weight(0.254f)
            )

            if (!slice.rawInputEmpty) {
                NeximeActionTextKey(
                    slotId = "t9_clear",
                    label = stringResource(R.string.keyboard_retype),
                    contentDescription = stringResource(R.string.keyboard_retype),
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = if (isCompactBody) 12f else 13.5f,
                    compactPadding = isCompactBody,
                    callbacks = callbacks,
                    onTap = { callbacks.onClearComposing() },
                    modifier = Modifier.weight(0.254f)
                )
            } else {
                NeximePeriodPopupKey(
                    primaryText = "，",
                    popupSymbols = listOf("。", "？", "！", "、", "…"),
                    showTapPreviewPopup = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD,
                    longPressDelayMs = longPressDelayMs,
                    flickUpSymbol = if (slice.flickUpEnabled) "。" else null,
                    compactPadding = isCompactBody,
                    onPrimaryTap = { callbacks.onCommitSymbolText("，") },
                    callbacks = callbacks,
                    modifier = Modifier.weight(0.254f)
                )
            }

            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompactBody,
                callbacks = callbacks,
                modifier = Modifier.weight(0.492f)
            )
        }
    }
}

@Composable
private fun NeximeT9DigitKey(
    spec: T9PadKeySpec,
    isCompact: Boolean = false,
    longPressDelayMs: Int,
    flickUpEnabled: Boolean = true,
    popupAlternates: List<String> = emptyList(),
    onSelectAlternate: (String) -> Unit = {},
    callbacks: NeximeKeyboardCallbacks,
    onTap: () -> Unit,
    onLongPressDigit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPressDigit)
    val currentAlternates = rememberUpdatedState(popupAlternates)
    val currentOnSelectAlternate = rememberUpdatedState(onSelectAlternate)
    val currentDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentFlickUpEnabled = rememberUpdatedState(flickUpEnabled)
    var pressed by remember(spec.digit, resetEpoch) { mutableStateOf(false) }
    var flickUpActive by remember(spec.digit, resetEpoch) { mutableStateOf(false) }
    var longPressAltActive by remember(spec.digit, resetEpoch) { mutableStateOf(false) }
    var selectedAltIndex by remember(spec.digit, resetEpoch) { mutableIntStateOf(0) }

    val cellWidthDp = 34.dp
    val cellGapDp = 2.dp
    val stepPx = remember(density) { with(density) { (cellWidthDp + cellGapDp).toPx().coerceAtLeast(1f) } }
    val flickUpEnterPx = remember(density) { with(density) { 20.dp.toPx() } }
    val flickUpCancelPx = remember(density) { with(density) { 10.dp.toPx() } }
    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }

    DisposableEffect(spec.digit) {
        onDispose {
            pressed = false
            flickUpActive = false
            longPressAltActive = false
            selectedAltIndex = 0
        }
    }

    val letters = spec.lettersRes?.let { stringResource(it) } ?: spec.letters
    val cdText = "${spec.digit} $letters"
    val firstAlt = popupAlternates.firstOrNull()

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
                onLongClick(label = firstAlt ?: spec.digit.toString()) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                    val alts = currentAlternates.value
                    if (alts.isNotEmpty()) {
                        currentOnSelectAlternate.value(alts.first())
                    } else {
                        currentOnLongPress.value()
                    }
                    true
                }
            }
            .pointerInput(spec.digit, resetEpoch, flickUpEnterPx, stepPx) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var startPos = down.position
                        var altOpenX = down.position.x
                        var latestX = down.position.x
                        var pointerId = down.id
                        var released = false
                        var firedImmediateLongPress = false
                        var wasLongPressAlt = false
                        var chosenAltIdx = 0
                        var isFlickUp = false
                        var lpJob: Job? = null

                        pressed = true
                        flickUpActive = false
                        longPressAltActive = false
                        selectedAltIndex = 0
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                            lpJob = launch {
                                delay(currentDelayMs.value.toLong())
                                if (isActive && pressed && !isFlickUp) {
                                    val alts = currentAlternates.value
                                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                    if (alts.isNotEmpty()) {
                                        altOpenX = latestX
                                        selectedAltIndex = 0
                                        longPressAltActive = true
                                    } else {
                                        firedImmediateLongPress = true
                                        currentOnLongPress.value()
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
                                    startPos = change.position
                                    altOpenX = change.position.x
                                    latestX = change.position.x
                                }
                                if (!change.pressed) {
                                    released = !change.isConsumed
                                    change.consume()
                                    break
                                }
                                latestX = change.position.x
                                if (longPressAltActive) {
                                    val alts = currentAlternates.value
                                    if (alts.isNotEmpty()) {
                                        val dx = latestX - altOpenX
                                        val nextIdx = (dx / stepPx).roundToInt().coerceIn(0, alts.lastIndex)
                                        if (nextIdx != selectedAltIndex) {
                                            selectedAltIndex = nextIdx
                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                        }
                                    }
                                } else if (!firedImmediateLongPress && currentFlickUpEnabled.value) {
                                    val dx = change.position.x - startPos.x
                                    val dy = change.position.y - startPos.y
                                    if (!isFlickUp && dy <= -flickUpEnterPx && abs(dy) >= abs(dx) * 1.4f) {
                                        isFlickUp = true
                                        flickUpActive = true
                                        lpJob?.cancel()
                                        lpJob = null
                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                    } else if (isFlickUp && dy > -flickUpCancelPx) {
                                        isFlickUp = false
                                        flickUpActive = false
                                    }
                                }
                                change.consume()
                            }

                            wasLongPressAlt = longPressAltActive
                            chosenAltIdx = selectedAltIndex
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            flickUpActive = false
                            longPressAltActive = false
                            selectedAltIndex = 0
                        }

                        if (released) {
                            val alts = currentAlternates.value
                            when {
                                isFlickUp -> currentOnLongPress.value()
                                wasLongPressAlt && alts.isNotEmpty() -> {
                                    val sym = alts.getOrElse(chosenAltIdx) { alts.first() }
                                    currentOnSelectAlternate.value(sym)
                                }
                                !firedImmediateLongPress -> currentOnTap.value()
                            }
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (isCompact) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed
                )
        ) {
            Text(
                text = spec.digit.toString(),
                color = if (flickUpActive) colors.candidateHighlightText else colors.keyHintLabel,
                fontSize = if (isCompact) 9.sp else 10.sp,
                lineHeight = if (isCompact) 9.sp else 10.sp,
                fontWeight = if (flickUpActive) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = if (isCompact) 2.dp else 3.dp, end = 5.dp)
            )
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = letters,
                    color = colors.keyLabel,
                    fontSize = when {
                        spec.digit == '1' && isCompact -> 13.5.sp
                        spec.digit == '1' -> 15.5.sp
                        isCompact -> 16.sp
                        else -> 18.sp
                    },
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                if (spec.digit == '1' && !isCompact) {
                    Text(
                        text = spec.subHint,
                        color = colors.keyHintLabel,
                        fontSize = 9.5.sp,
                        lineHeight = 10.5.sp,
                        maxLines = 1
                    )
                }
            }

            if (pressed && (longPressAltActive || flickUpActive) && canShowKeyPreviewPopup(hostView)) {
                Popup(
                    alignment = if (longPressAltActive && popupAlternates.isNotEmpty()) {
                        Alignment.TopStart
                    } else {
                        Alignment.TopCenter
                    },
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    if (longPressAltActive && popupAlternates.isNotEmpty()) {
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
                            popupAlternates.forEachIndexed { idx, sym ->
                                val isSel = idx == selectedAltIndex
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
                        Box(
                            modifier = Modifier
                                .neximePreviewPopIn()
                                .widthIn(min = 46.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupSelectedBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = spec.digit.toString(),
                                color = colors.popupSelectedText,
                                fontSize = 26.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

// =================================================================================================
// Symbol Layers (`SYMBOL_1` & `SYMBOL_2`)
// =================================================================================================

@Composable
internal fun NeximeSymbolLayer(
    slice: NeximeKeyGridSlice,
    isPageTwo: Boolean,
    bodyHeight: Dp = 228.dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val context = LocalContext.current
    val isCompactBody = bodyHeight < 156.dp
    val symFontSp = if (isCompactBody) 17.5f else 20f
    val modIconSize = if (isCompactBody) 17.5.dp else 21.dp
    val allowKeyPreview = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)
    val useAsciiSymbols = slice.englishMode || !isT9CapableInputMode(slice.inputMode)
    val row1 = when {
        isPageTwo && useAsciiSymbols -> SYMBOL_2_EN_ROW_1
        isPageTwo -> SYMBOL_2_ROW_1
        useAsciiSymbols -> SYMBOL_1_EN_ROW_1
        else -> SYMBOL_1_ROW_1
    }
    val row2 = when {
        isPageTwo && useAsciiSymbols -> SYMBOL_2_EN_ROW_2
        isPageTwo -> SYMBOL_2_ROW_2
        useAsciiSymbols -> SYMBOL_1_EN_ROW_2
        else -> SYMBOL_1_ROW_2
    }
    val row3 = when {
        isPageTwo && useAsciiSymbols -> SYMBOL_2_EN_ROW_3
        isPageTwo -> SYMBOL_2_ROW_3
        useAsciiSymbols -> SYMBOL_1_EN_ROW_3
        else -> SYMBOL_1_ROW_3
    }
    val backLabel = if (!slice.englishMode && isT9CapableInputMode(slice.inputMode)) "中" else "ABC"

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(0.762f)
                .fillMaxWidth()
        ) {
            // Row 1: 10 x 10%
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                row1.forEachIndexed { idx, spec ->
                    val alts = resolveSymbolAlternates(spec.label, spec.secondary)
                    NeximeTypingKey(
                        slotId = "sym_${isPageTwo}_r1_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        alternates = alts,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = symFontSp,
                        compactPadding = isCompactBody,
                        showPreviewPopup = allowKeyPreview,
                        longPressDelayMs = longPressDelayMs,
                        alignAlternatesEnd = idx >= row1.size / 2,
                        callbacks = callbacks,
                        onTap = { callbacks.onCommitSymbolText(spec.label) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Row 2: 10 x 10% (ZERO side inset full-bleed row)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                row2.forEachIndexed { idx, spec ->
                    val alts = resolveSymbolAlternates(spec.label, spec.secondary)
                    NeximeTypingKey(
                        slotId = "sym_${isPageTwo}_r2_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        alternates = alts,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = symFontSp,
                        compactPadding = isCompactBody,
                        showPreviewPopup = allowKeyPreview,
                        longPressDelayMs = longPressDelayMs,
                        alignAlternatesEnd = idx >= row2.size / 2,
                        callbacks = callbacks,
                        onTap = { callbacks.onCommitSymbolText(spec.label) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Row 3: 1.5f sub-page toggle + 7 x 1.0f + 1.5f Backspace
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                NeximeActionTextKey(
                    slotId = "sym_${isPageTwo}_toggle",
                    label = if (isPageTwo) "?123" else "= \\ <",
                    contentDescription = if (isPageTwo) stringResource(R.string.keyboard_basic_symbols) else stringResource(R.string.keyboard_more_symbols),
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = if (isCompactBody) 12f else 13f,
                    callbacks = callbacks,
                    onTap = {
                        callbacks.onSwitchLayer(
                            if (isPageTwo) NeximeLayer.SYMBOL_1 else NeximeLayer.SYMBOL_2
                        )
                    },
                    modifier = Modifier.weight(1.5f)
                )

                row3.forEachIndexed { idx, spec ->
                    val alts = resolveSymbolAlternates(spec.label, spec.secondary)
                    NeximeTypingKey(
                        slotId = "sym_${isPageTwo}_r3_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        alternates = alts,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = symFontSp,
                        compactPadding = isCompactBody,
                        showPreviewPopup = allowKeyPreview,
                        longPressDelayMs = longPressDelayMs,
                        alignAlternatesEnd = idx >= row3.size / 2,
                        callbacks = callbacks,
                        onTap = { callbacks.onCommitSymbolText(spec.label) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }

                NeximeBackspaceKey(
                    rawInputEmpty = slice.rawInputEmpty,
                    iconSize = modIconSize,
                    compactPadding = isCompactBody,
                    callbacks = callbacks,
                    modifier = Modifier.weight(1.5f)
                )
            }
        }

        // Row 4: 1.5f 拼音/ABC pill | 1.0f ,/《/< | 1.0f NumpadGrid | 1.2f 更多符号 | 2.8f Space | 1.0f ./》/> | 1.5f Enter pill
        Row(
            modifier = Modifier
                .weight(0.238f)
                .fillMaxWidth()
        ) {
            NeximeActionTextKey(
                slotId = "sym_${isPageTwo}_back_prime",
                label = backLabel,
                contentDescription = context.getString(R.string.cd_key_letters),
                style = KeyVisualStyle.PILL,
                fontSizeSp = 13.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(NeximeLayer.PRIME) },
                modifier = Modifier.weight(1.5f)
            )

            val leftBottomSym = when {
                !isPageTwo -> ","
                useAsciiSymbols -> "<"
                else -> "《"
            }
            val leftBottomSec = when {
                !isPageTwo -> null
                useAsciiSymbols -> "«"
                else -> "<"
            }
            NeximeTypingKey(
                slotId = "sym_${isPageTwo}_left_punc",
                label = leftBottomSym,
                hint = leftBottomSec,
                secondarySymbol = leftBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
                showPreviewPopup = allowKeyPreview,
                longPressDelayMs = longPressDelayMs,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(leftBottomSym) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            NeximeIconTapKey(
                slotId = "sym_${isPageTwo}_to_digit",
                icon = NeximeIcons.NumpadGrid,
                contentDescription = stringResource(R.string.keyboard_number_pad),
                style = KeyVisualStyle.MODIFIER,
                iconSize = modIconSize,
                compactPadding = isCompactBody,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(NeximeLayer.DIGIT) },
                modifier = Modifier.weight(1.0f)
            )

            NeximeIconTapKey(
                slotId = "sym_${isPageTwo}_full_symbols",
                icon = NeximeIcons.SymbolsOmega,
                contentDescription = context.getString(R.string.cd_key_symbols),
                style = KeyVisualStyle.PILL,
                iconSize = modIconSize,
                compactPadding = isCompactBody,
                callbacks = callbacks,
                onTap = { callbacks.onSetOverlayPanel(NeximeOverlayPanel.FULL_SYMBOLS) },
                modifier = Modifier.weight(1.2f)
            )

            NeximeSpacebarKey(
                label = "",
                isIncognito = slice.isIncognito,
                allowVoiceHold = !slice.isIncognito && slice.inputMode != NeximeInputMode.PASSWORD,
                callbacks = callbacks,
                modifier = Modifier.weight(2.8f)
            )

            val rightBottomSym = when {
                !isPageTwo -> "."
                useAsciiSymbols -> ">"
                else -> "》"
            }
            val rightBottomSec = when {
                !isPageTwo -> null
                useAsciiSymbols -> "»"
                else -> ">"
            }
            NeximeTypingKey(
                slotId = "sym_${isPageTwo}_right_punc",
                label = rightBottomSym,
                hint = rightBottomSec,
                secondarySymbol = rightBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = if (isCompactBody) 16.5f else 18f,
                compactPadding = isCompactBody,
                showPreviewPopup = allowKeyPreview,
                longPressDelayMs = longPressDelayMs,
                alignAlternatesEnd = true,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(rightBottomSym) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            NeximeEnterKey(
                rawInputEmpty = slice.rawInputEmpty,
                englishMode = slice.englishMode,
                editorAction = slice.editorAction,
                iconSize = modIconSize,
                compactPadding = isCompactBody,
                callbacks = callbacks,
                modifier = Modifier.weight(1.5f)
            )
        }
    }
}
