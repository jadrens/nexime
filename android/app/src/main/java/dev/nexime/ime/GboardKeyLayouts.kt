package dev.nexime.ime

import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class GboardLayer { PRIME, SYMBOL_1, SYMBOL_2, DIGIT }
enum class GboardShiftState { OFF, ONCE, CAPS_LOCK }
enum class GboardEditorAction { ENTER, SEARCH, SEND, NEXT, GO, DONE }
enum class GboardInputMode { NORMAL, EMAIL, URI, PASSWORD }
enum class GboardOverlayPanel {
    NONE,
    TOOLBOX,
    RESIZE,
    CLIPBOARD,
    TEXT_EDIT,
    FULL_SYMBOLS,
    QUICK_SCHEMAS,
    EMOJI_KAOMOJI
}

data class GboardUiState(
    val schema: SchemaDefinition,
    val layer: GboardLayer = GboardLayer.PRIME,
    val overlayPanel: GboardOverlayPanel = GboardOverlayPanel.NONE,
    val englishMode: Boolean = false,
    val shiftState: GboardShiftState = GboardShiftState.OFF,
    val editorAction: GboardEditorAction = GboardEditorAction.ENTER,
    val inputMode: GboardInputMode = GboardInputMode.NORMAL,
    val themeMode: String = "system",
    val bottomPaddingDp: Int = 8, // 0..96
    val respectNavBarInset: Boolean = true,
    val keyboardHeightPercent: Int = 100, // 75..130
    val keyboardWidthPercent: Int = 100, // 72..100
    val keyboardOffsetXDp: Int = 0, // -80..80 horizontal reposition
    val oneHandedMode: String = "off",
    val selectionLockActive: Boolean = false,
    val toolbarOrder: List<String> = listOf("clipboard", "full_symbols", "text_edit", "resize", "settings"),
    val showNumberRow: Boolean = false,
    val showShuangpinHints: Boolean = false,
    val inlineComposing: Boolean = false,
    val moreCandidatesExpanded: Boolean = false,
    val singleCharFilter: Boolean = false,
    val rawInput: String = "",
    val composingPreedit: String = "",
    val candidates: List<RichCandidate> = emptyList(),
    val highlightedIndex: Int = 0,
    val neuralLatencyMs: Int? = null,
    val clipboardItems: List<ClipboardClipItem> = emptyList(),
    val clipboardSuggestion: ClipboardClipItem? = null
)

interface GboardKeyboardCallbacks {
    fun onKeyPressHaptic()
    fun onPrimaryChar(ch: Char)
    fun onSecondarySymbol(text: String)
    fun onCommitSymbolText(text: String)
    fun onBackspaceTap()
    fun onClearComposing()
    fun onSpaceTap()
    fun onSpaceCursorMove(deltaSteps: Int)
    fun onEnterTap()
    fun onShiftTap()
    fun onToggleLanguage()
    fun onLongPressLanguagePicker()
    fun onSwitchLayer(layer: GboardLayer)
    fun onCandidateTap(index: Int, candidate: RichCandidate)
    fun onCandidateLongPress(index: Int, candidate: RichCandidate)
    fun onToggleMoreCandidates()
    fun onToggleSingleCharFilter()
    fun onOpenSettings()
    fun onToggleNumberRow()
    fun onToggleShuangpinHints()
    fun onCycleThemeMode()
    fun onTriggerAuxOrSlash()
    fun onHideKeyboard()
    fun onSetOverlayPanel(panel: GboardOverlayPanel)
    fun onUpdateBottomPaddingDp(dp: Int)
    fun onToggleRespectNavBarInset()
    fun onUpdateKeyboardHeightPercent(percent: Int)
    fun onUpdateKeyboardWidthPercent(percent: Int)
    fun onUpdateKeyboardOffsetXDp(offsetDp: Int)
    fun onResetKeyboardDimensions()
    fun onSetOneHandedMode(mode: String)
    fun onSelectSchemaId(schemaId: String)
    fun onCommitClipboardClip(clip: ClipboardClipItem)
    fun onAddPinnedClip(text: String)
    fun onDismissClipboardSuggestion(clipId: String)
    fun onTogglePinClipboardClip(clipId: String)
    fun onDeleteClipboardClip(clipId: String)
    fun onClearUnpinnedClips()
    fun onUpdateToolbarOrder(order: List<String>)
    fun onToggleSelectionLock()
    fun onCursorDpad(keyCode: Int)
    fun onTextContextAction(action: String)
}

private enum class KeyVisualStyle {
    LETTER,
    MODIFIER,
    MODIFIER_ACTIVE,
    PILL,
    ACTION
}

private data class SymbolKeySpec(
    val label: String,
    val secondary: String? = null
)

private val PRIME_ROW_DIGITS = listOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '0')
private val NUM_ROW_SEC_ZH = listOf("！", "@", "#", "¥", "%", "…", "&", "*", "（", "）")
private val NUM_ROW_SEC_EN = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")

private val PRIME_ROW_1 = listOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p')
private val PRIME_ROW_1_SEC = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

private val PRIME_ROW_2 = listOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l')
private val PRIME_ROW_2_SEC_ZH = listOf("@", "#", "$", "_", "&", "-", "+", "（", "）")
private val PRIME_ROW_2_SEC_EN = listOf("@", "#", "$", "_", "&", "-", "+", "(", ")")

private val PRIME_ROW_3 = listOf('z', 'x', 'c', 'v', 'b', 'n', 'm')
private val PRIME_ROW_3_SEC_ZH = listOf("、", "\"", ".", "：", "；", "！", "？")
private val PRIME_ROW_3_SEC_EN = listOf("*", "\"", "'", ":", ";", "!", "?")

private val PERIOD_POPUP_ZH = listOf("？", "！", "、", "…", "：")
private val PERIOD_POPUP_EN = listOf("?", "!", ",", ":", "/")

private val SYMBOL_1_ROW_1 = listOf(
    SymbolKeySpec("1", "¹"),
    SymbolKeySpec("2", "²"),
    SymbolKeySpec("3", "³"),
    SymbolKeySpec("4", "⁴"),
    SymbolKeySpec("5", "½"),
    SymbolKeySpec("6"),
    SymbolKeySpec("7"),
    SymbolKeySpec("8"),
    SymbolKeySpec("9"),
    SymbolKeySpec("0", "∅")
)

private val SYMBOL_1_ROW_2 = listOf(
    SymbolKeySpec("@"),
    SymbolKeySpec("#"),
    SymbolKeySpec("$", "¥"),
    SymbolKeySpec("_"),
    SymbolKeySpec("&"),
    SymbolKeySpec("-", "—"),
    SymbolKeySpec("+", "±"),
    SymbolKeySpec("（", "("),
    SymbolKeySpec("）", ")"),
    SymbolKeySpec("/", "／")
)

private val SYMBOL_1_ROW_3 = listOf(
    SymbolKeySpec("、", "*"),
    SymbolKeySpec("“", "\""),
    SymbolKeySpec("”", "《"),
    SymbolKeySpec("：", ":"),
    SymbolKeySpec("；", ";"),
    SymbolKeySpec("！", "!"),
    SymbolKeySpec("？", "?")
)

private val SYMBOL_2_ROW_1 = listOf(
    SymbolKeySpec("~", "～"),
    SymbolKeySpec("`"),
    SymbolKeySpec("|"),
    SymbolKeySpec("•", "·"),
    SymbolKeySpec("√"),
    SymbolKeySpec("π"),
    SymbolKeySpec("÷"),
    SymbolKeySpec("×"),
    SymbolKeySpec("*", "★"),
    SymbolKeySpec("§", "¶")
)

private val SYMBOL_2_ROW_2 = listOf(
    SymbolKeySpec("£"),
    SymbolKeySpec("¢"),
    SymbolKeySpec("€"),
    SymbolKeySpec("¥"),
    SymbolKeySpec("^"),
    SymbolKeySpec("°"),
    SymbolKeySpec("=", "≈"),
    SymbolKeySpec("「", "{"),
    SymbolKeySpec("」", "}"),
    SymbolKeySpec("\\")
)

private val SYMBOL_2_ROW_3 = listOf(
    SymbolKeySpec("%", "‰"),
    SymbolKeySpec("‘", "'"),
    SymbolKeySpec("’", "‚"),
    SymbolKeySpec("™"),
    SymbolKeySpec("✓"),
    SymbolKeySpec("［", "["),
    SymbolKeySpec("］", "]")
)

private val SYMBOL_1_EN_ROW_1 = SYMBOL_1_ROW_1

private val SYMBOL_1_EN_ROW_2 = listOf(
    SymbolKeySpec("@"),
    SymbolKeySpec("#"),
    SymbolKeySpec("$", "¢"),
    SymbolKeySpec("_"),
    SymbolKeySpec("&"),
    SymbolKeySpec("-", "—"),
    SymbolKeySpec("+", "±"),
    SymbolKeySpec("(", "["),
    SymbolKeySpec(")", "]"),
    SymbolKeySpec("/", "\\")
)

private val SYMBOL_1_EN_ROW_3 = listOf(
    SymbolKeySpec("*"),
    SymbolKeySpec("\"", "“"),
    SymbolKeySpec("'", "’"),
    SymbolKeySpec(":"),
    SymbolKeySpec(";"),
    SymbolKeySpec("!", "¡"),
    SymbolKeySpec("?", "¿")
)

private val SYMBOL_2_EN_ROW_1 = listOf(
    SymbolKeySpec("~"),
    SymbolKeySpec("`"),
    SymbolKeySpec("|"),
    SymbolKeySpec("•", "·"),
    SymbolKeySpec("√"),
    SymbolKeySpec("π"),
    SymbolKeySpec("÷"),
    SymbolKeySpec("×"),
    SymbolKeySpec("§", "¶"),
    SymbolKeySpec("Δ")
)

private val SYMBOL_2_EN_ROW_2 = listOf(
    SymbolKeySpec("£"),
    SymbolKeySpec("¢"),
    SymbolKeySpec("€"),
    SymbolKeySpec("¥"),
    SymbolKeySpec("^"),
    SymbolKeySpec("°"),
    SymbolKeySpec("=", "≈"),
    SymbolKeySpec("{"),
    SymbolKeySpec("}"),
    SymbolKeySpec("\\")
)

private val SYMBOL_2_EN_ROW_3 = listOf(
    SymbolKeySpec("%", "‰"),
    SymbolKeySpec("©"),
    SymbolKeySpec("®"),
    SymbolKeySpec("™"),
    SymbolKeySpec("✓"),
    SymbolKeySpec("["),
    SymbolKeySpec("]")
)

private val LocalGestureResetEpoch = compositionLocalOf { 0 }

private val NonTouchableKeyPreviewPopupProperties = PopupProperties(
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
    dismissOnBackPress = false,
    dismissOnClickOutside = false
)

private fun canShowKeyPreviewPopup(hostView: View): Boolean {
    return hostView.isAttachedToWindow &&
        hostView.windowVisibility == View.VISIBLE &&
        hostView.windowToken != null
}

private val DIGIT_OPERATORS = listOf("+", "-", "*", "/", "(", ")")
private val DIGIT_GRID_ROWS = listOf(
    listOf("1", "2", "3"),
    listOf("4", "5", "6"),
    listOf("7", "8", "9")
)

private fun editorActionIcon(action: GboardEditorAction): ImageVector = when (action) {
    GboardEditorAction.SEARCH -> GboardIcons.Search
    GboardEditorAction.SEND -> GboardIcons.Send
    GboardEditorAction.NEXT, GboardEditorAction.GO -> GboardIcons.ArrowForward
    GboardEditorAction.DONE -> GboardIcons.CheckDone
    GboardEditorAction.ENTER -> GboardIcons.EnterReturn
}

private fun Modifier.drawGboardKeySurface(
    bgColor: Color,
    shadowColor: Color,
    isPill: Boolean,
    hasElevation: Boolean
): Modifier = this.drawBehind {
    val r = if (isPill) size.height / 2f else 6.dp.toPx()
    val corner = CornerRadius(r, r)
    if (hasElevation) {
        val rim = 1.dp.toPx()
        drawRoundRect(
            color = shadowColor,
            topLeft = Offset(0f, rim),
            size = Size(size.width, (size.height - rim).coerceAtLeast(0f)),
            cornerRadius = corner
        )
        drawRoundRect(
            color = bgColor,
            topLeft = Offset.Zero,
            size = Size(size.width, (size.height - rim * 0.75f).coerceAtLeast(0f)),
            cornerRadius = corner
        )
    } else {
        drawRoundRect(
            color = bgColor,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = corner
        )
    }
}

/**
 * Root Gboard 18.6 Material 3 IME composable:
 * - Scaled keyboard body (`keyboardHeightPercent` `75..130%`, `keyboardWidthPercent` `72..100%`)
 * - Free horizontal reposition (`keyboardOffsetXDp` `-80..80dp`) when `oneHandedMode == "off"`
 * - One-Handed Mode (`"off"` | `"left"` | `"right"` at `82%` width + `18%` side action gutter)
 * - Overlay panels (`TOOLBOX`, `RESIZE`, `CLIPBOARD`, `TEXT_EDIT`, `FULL_SYMBOLS`, `QUICK_SCHEMAS`, `EMOJI_KAOMOJI`)
 * - Configurable Bottom Chin Spacing (`bottomPaddingDp` `0..96` + `respectNavBarInset`) with
 *   14.dp horizontal swipe trackpad (`左右划词 / 划选候选词`) and quick hide/reposition buttons (`>= 22dp`).
 */
@Composable
fun GboardImeRoot(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val palette = rememberGboardColorPalette(state.themeMode)
    val hostView = LocalView.current
    val lifecycleOwner = hostView.findViewTreeLifecycleOwner()
    var gestureResetEpoch by remember { mutableIntStateOf(0) }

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
        }
    }

    val baseBodyDp = if (state.showNumberRow && state.layer == GboardLayer.PRIME) 262f else 228f
    val bodyHeight = (baseBodyDp * (state.keyboardHeightPercent.coerceIn(75, 130) / 100f)).dp
    val preeditExtraHeight = if (!state.inlineComposing && state.composingPreedit.isNotEmpty()) 28.dp else 0.dp
    val clampedBottomDp = state.bottomPaddingDp.coerceIn(0, 96)
    val chinHeight = clampedBottomDp.dp
    val oneHanded = state.oneHandedMode.trim().lowercase(Locale.ROOT)

    CompositionLocalProvider(
        LocalGboardColors provides palette,
        LocalGestureResetEpoch provides gestureResetEpoch
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.keyboardBg)
                .then(if (state.respectNavBarInset) Modifier.navigationBarsPadding() else Modifier)
        ) {
            when (oneHanded) {
                "left" -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GboardDockedKeyboardColumn(
                            state = state,
                            baseBodyDp = baseBodyDp,
                            bodyHeight = bodyHeight,
                            callbacks = callbacks,
                            modifier = Modifier.weight(0.82f)
                        )
                        GboardOneHandedSideGutter(
                            isDockedLeft = true,
                            gutterHeight = bodyHeight + 44.dp + preeditExtraHeight,
                            callbacks = callbacks,
                            modifier = Modifier.weight(0.18f)
                        )
                    }
                }
                "right" -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GboardOneHandedSideGutter(
                            isDockedLeft = false,
                            gutterHeight = bodyHeight + 44.dp + preeditExtraHeight,
                            callbacks = callbacks,
                            modifier = Modifier.weight(0.18f)
                        )
                        GboardDockedKeyboardColumn(
                            state = state,
                            baseBodyDp = baseBodyDp,
                            bodyHeight = bodyHeight,
                            callbacks = callbacks,
                            modifier = Modifier.weight(0.82f)
                        )
                    }
                }
                else -> {
                    val widthFraction = state.keyboardWidthPercent.coerceIn(72, 100) / 100f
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

                        GboardDockedKeyboardColumn(
                            state = state,
                            baseBodyDp = baseBodyDp,
                            bodyHeight = bodyHeight,
                            callbacks = callbacks,
                            modifier = Modifier
                                .fillMaxWidth(widthFraction)
                                .offset(x = safeOffsetX)
                                .then(
                                    if (isNarrowedOrShifted) {
                                        Modifier
                                            .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                                            .border(
                                                width = 0.7.dp,
                                                color = palette.divider.copy(alpha = 0.7f),
                                                shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
                                            )
                                    } else {
                                        Modifier
                                    }
                                )
                        )
                    }
                }
            }

            // Configurable Bottom Chin Area (0..96dp): clean horizontal swipe trackpad (no duplicate capsule bar)
            if (clampedBottomDp > 0) {
                GboardBottomChinTrackpad(
                    clampedBottomDp = clampedBottomDp,
                    chinHeight = chinHeight,
                    isResizeActive = state.overlayPanel == GboardOverlayPanel.RESIZE,
                    callbacks = callbacks
                )
            }
        }
    }
}

@Composable
private fun GboardBottomChinTrackpad(
    clampedBottomDp: Int,
    chinHeight: Dp,
    isResizeActive: Boolean,
    callbacks: GboardKeyboardCallbacks
) {
    val palette = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 14.dp.toPx().coerceAtLeast(1f) } }
    val currentCallbacks = rememberUpdatedState(callbacks)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(chinHeight)
            .background(palette.keyboardBg)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (clampedBottomDp >= 22) {
            val chinBtnHeight = chinHeight.coerceAtMost(36.dp)
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = chinBtnHeight)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        currentCallbacks.value.onKeyPressHaptic()
                        currentCallbacks.value.onHideKeyboard()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.ChevronDown,
                    contentDescription = "Hide keyboard",
                    tint = palette.headerIcon,
                    modifier = Modifier
                        .size(18.dp)
                        .alpha(0.65f)
                )
            }
        }

        // Center Horizontal Swipe Trackpad: every 14.dp scrubs cursor or highlighted candidate
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(stepPx, resetEpoch) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var anchorX = down.position.x
                        var pointerId = down.id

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
                            val delta = change.position.x - anchorX
                            val steps = (delta / stepPx).toInt()
                            if (steps != 0) {
                                anchorX += steps * stepPx
                                currentCallbacks.value.onKeyPressHaptic()
                                currentCallbacks.value.onSpaceCursorMove(steps)
                            }
                            change.consume()
                        }
                    }
                }
        )

        if (clampedBottomDp >= 22) {
            val chinBtnHeight = chinHeight.coerceAtMost(36.dp)
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = chinBtnHeight)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        currentCallbacks.value.onKeyPressHaptic()
                        currentCallbacks.value.onSetOverlayPanel(
                            if (isResizeActive) {
                                GboardOverlayPanel.NONE
                            } else {
                                GboardOverlayPanel.RESIZE
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.MoveFourWay,
                    contentDescription = "Move & resize keyboard",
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
private fun GboardDockedKeyboardColumn(
    state: GboardUiState,
    baseBodyDp: Float,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    var selectedSymbolCategory by remember { mutableIntStateOf(0) }

    Column(modifier = modifier) {
        if (!state.inlineComposing && state.composingPreedit.isNotEmpty()) {
            GboardComposingPreeditStrip(state = state)
        }

        GboardHeaderBar(
            state = state,
            callbacks = callbacks,
            selectedSymbolCategory = selectedSymbolCategory,
            onOpenSymbolCategory = { idx ->
                selectedSymbolCategory = idx
            }
        )

        when {
            state.overlayPanel == GboardOverlayPanel.TOOLBOX -> {
                GboardToolboxPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.overlayPanel == GboardOverlayPanel.TEXT_EDIT -> {
                GboardTextEditPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.overlayPanel == GboardOverlayPanel.CLIPBOARD -> {
                GboardClipboardPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.overlayPanel == GboardOverlayPanel.FULL_SYMBOLS -> {
                GboardFullSymbolsPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    selectedCategoryIndex = selectedSymbolCategory,
                    onSelectCategoryIndex = { selectedSymbolCategory = it },
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.overlayPanel == GboardOverlayPanel.QUICK_SCHEMAS -> {
                GboardQuickSchemasPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.overlayPanel == GboardOverlayPanel.EMOJI_KAOMOJI -> {
                GboardEmojiKaomojiPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            state.moreCandidatesExpanded &&
                state.candidates.isNotEmpty() &&
                state.overlayPanel != GboardOverlayPanel.RESIZE -> {
                GboardMoreCandidatesPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(bodyHeight)
                        .padding(start = 3.dp, end = 3.dp, bottom = 4.dp)
                ) {
                    when (state.layer) {
                        GboardLayer.PRIME -> GboardPrimeLayer(
                            state = state,
                            callbacks = callbacks
                        )
                        GboardLayer.SYMBOL_1 -> GboardSymbolLayer(
                            state = state,
                            isPageTwo = false,
                            callbacks = callbacks
                        )
                        GboardLayer.SYMBOL_2 -> GboardSymbolLayer(
                            state = state,
                            isPageTwo = true,
                            callbacks = callbacks
                        )
                        GboardLayer.DIGIT -> GboardDigitLayer(
                            state = state,
                            bodyHeight = bodyHeight,
                            callbacks = callbacks
                        )
                    }

                    if (state.overlayPanel == GboardOverlayPanel.RESIZE) {
                        GboardResizeOverlayPanel(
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

@Composable
private fun GboardOneHandedSideGutter(
    isDockedLeft: Boolean,
    gutterHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    Column(
        modifier = modifier
            .height(gutterHeight)
            .background(colors.keyboardBg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // 1. Expand Full Width circular Gboard button
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg)
                .border(0.6.dp, colors.divider, CircleShape)
                .clickable {
                    callbacks.onKeyPressHaptic()
                    callbacks.onSetOneHandedMode("off")
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = GboardIcons.ExpandFull,
                contentDescription = "Expand full width",
                tint = colors.keyLabel,
                modifier = Modifier.size(19.dp)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 2. Swap Hand (◀ or ▶) circular Gboard button
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg)
                .border(0.6.dp, colors.divider, CircleShape)
                .clickable {
                    callbacks.onKeyPressHaptic()
                    callbacks.onSetOneHandedMode(if (isDockedLeft) "right" else "left")
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isDockedLeft) GboardIcons.ChevronRight else GboardIcons.ChevronLeft,
                contentDescription = if (isDockedLeft) "Dock right" else "Dock left",
                tint = colors.keyLabel,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun GboardPrimeLayer(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val upperWeight = if (state.showNumberRow) 0.805f else 0.762f
    val bottomWeight = if (state.showNumberRow) 0.195f else 0.238f
    val allowKeyPreview = state.inputMode != GboardInputMode.PASSWORD
    val useAsciiSec = state.englishMode || state.inputMode != GboardInputMode.NORMAL
    val showChineseHints = state.showShuangpinHints && !state.englishMode && state.inputMode == GboardInputMode.NORMAL
    val isShifted = state.shiftState != GboardShiftState.OFF &&
        (state.englishMode || state.rawInput.isEmpty() || state.shiftState == GboardShiftState.CAPS_LOCK)

    Column(modifier = Modifier.fillMaxSize()) {
        // Upper typing rows (3 rows standard, or 4 rows with optional number row)
        Column(
            modifier = Modifier
                .weight(upperWeight)
                .fillMaxWidth()
        ) {
            // Optional Number Row (1..0, 10 x 10%)
            if (state.showNumberRow) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    PRIME_ROW_DIGITS.forEachIndexed { idx, digit ->
                        val sec = if (useAsciiSec) NUM_ROW_SEC_EN[idx] else NUM_ROW_SEC_ZH[idx]
                        GboardTypingKey(
                            slotId = "prime_num_$digit",
                            label = digit.toString(),
                            hint = sec,
                            secondarySymbol = sec,
                            style = KeyVisualStyle.LETTER,
                            fontSizeSp = 20f,
                            showPreviewPopup = allowKeyPreview,
                            callbacks = callbacks,
                            onTap = { callbacks.onPrimaryChar(digit) },
                            onLongPress = { callbacks.onSecondarySymbol(it) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Row 1: q w e r t y u i o p (10 x 10%)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                PRIME_ROW_1.forEachIndexed { idx, baseCh ->
                    val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
                    val sec = PRIME_ROW_1_SEC[idx]
                    val hint = if (showChineseHints) {
                        ShuangpinDecoder.keycapHint(baseCh, state.schema.id)
                    } else {
                        sec
                    }
                    GboardTypingKey(
                        slotId = "prime_r1_$baseCh",
                        label = activeCh.toString(),
                        hint = hint,
                        secondarySymbol = sec,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = if (isShifted) 20f else 22f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar(activeCh) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Row 2: 5% left inset + 9 x 10% (a..l) + 5% right inset (a & l use 1.5f touch box + 2/3 visual keycap)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                PRIME_ROW_2.forEachIndexed { idx, baseCh ->
                    val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
                    val sec = if (useAsciiSec) PRIME_ROW_2_SEC_EN[idx] else PRIME_ROW_2_SEC_ZH[idx]
                    val hint = if (showChineseHints) {
                        ShuangpinDecoder.keycapHint(baseCh, state.schema.id)
                    } else {
                        sec
                    }
                    val isFirst = idx == 0
                    val isLast = idx == PRIME_ROW_2.lastIndex
                    val cellWeight = if (isFirst || isLast) 1.5f else 1.0f
                    val keyWidthFrac = if (isFirst || isLast) (2f / 3f) else 1.0f
                    val keyAlignment = when {
                        isFirst -> Alignment.CenterEnd
                        isLast -> Alignment.CenterStart
                        else -> Alignment.Center
                    }

                    GboardTypingKey(
                        slotId = "prime_r2_$baseCh",
                        label = activeCh.toString(),
                        hint = hint,
                        secondarySymbol = sec,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = if (isShifted) 20f else 22f,
                        showPreviewPopup = allowKeyPreview,
                        outerAlignment = keyAlignment,
                        keycapWidthFraction = keyWidthFrac,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar(activeCh) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(cellWeight)
                    )
                }
            }

            // Row 3: 1.5f Shift / ';' / '\'' + 7 x 1.0f (z..m) + 1.5f Backspace
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val isChineseComposing = !state.englishMode &&
                    state.inputMode == GboardInputMode.NORMAL &&
                    state.rawInput.isNotEmpty()
                val auxSec = if (state.schema.type != SchemaType.WUBI) "[" else null
                if (isChineseComposing && state.schema.usesSemicolon) {
                    GboardTypingKey(
                        slotId = "prime_r3_semicolon",
                        label = ";",
                        hint = auxSec,
                        secondarySymbol = auxSec,
                        style = KeyVisualStyle.MODIFIER,
                        fontSizeSp = 20f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar(';') },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1.5f)
                    )
                } else if (isChineseComposing) {
                    GboardTypingKey(
                        slotId = "prime_r3_apostrophe",
                        label = "'",
                        hint = auxSec,
                        secondarySymbol = auxSec,
                        style = KeyVisualStyle.MODIFIER,
                        fontSizeSp = 22f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar('\'') },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1.5f)
                    )
                } else {
                    GboardShiftKey(
                        shiftState = state.shiftState,
                        callbacks = callbacks,
                        modifier = Modifier.weight(1.5f)
                    )
                }

                PRIME_ROW_3.forEachIndexed { idx, baseCh ->
                    val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
                    val sec = if (useAsciiSec) PRIME_ROW_3_SEC_EN[idx] else PRIME_ROW_3_SEC_ZH[idx]
                    val hint = if (showChineseHints) {
                        ShuangpinDecoder.keycapHint(baseCh, state.schema.id)
                    } else {
                        sec
                    }
                    GboardTypingKey(
                        slotId = "prime_r3_$baseCh",
                        label = activeCh.toString(),
                        hint = hint,
                        secondarySymbol = sec,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = if (isShifted) 20f else 22f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar(activeCh) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }

                GboardBackspaceKey(
                    rawInput = state.rawInput,
                    callbacks = callbacks,
                    modifier = Modifier.weight(1.5f)
                )
            }
        }

        // Row 4: 1.5f ?123 pill | 1.0f comma | 1.0f Globe | 4.0f Space | 1.0f period | 1.5f Enter pill
        Row(
            modifier = Modifier
                .weight(bottomWeight)
                .fillMaxWidth()
        ) {
            GboardActionTextKey(
                slotId = "prime_r4_sym",
                label = "?123",
                style = KeyVisualStyle.PILL,
                fontSizeSp = 13.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(GboardLayer.SYMBOL_1) },
                modifier = Modifier.weight(1.5f)
            )

            val leftPuncChar = when {
                state.inputMode == GboardInputMode.EMAIL -> '@'
                state.inputMode == GboardInputMode.URI -> '/'
                state.englishMode || state.inputMode == GboardInputMode.PASSWORD -> ','
                else -> '，'
            }
            val leftPuncSec = if (
                !state.englishMode &&
                state.inputMode == GboardInputMode.NORMAL &&
                state.schema.type != SchemaType.WUBI
            ) {
                "["
            } else {
                null
            }

            GboardTypingKey(
                slotId = "prime_r4_left_punc",
                label = leftPuncChar.toString(),
                hint = leftPuncSec,
                secondarySymbol = leftPuncSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
                showPreviewPopup = allowKeyPreview,
                callbacks = callbacks,
                onTap = { callbacks.onPrimaryChar(leftPuncChar) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            GboardGlobeKey(
                callbacks = callbacks,
                modifier = Modifier.weight(1.0f)
            )

            val spaceLabel = when {
                state.englishMode -> "English"
                state.rawInput.isEmpty() -> state.schema.name
                else -> ""
            }
            GboardSpacebarKey(
                label = spaceLabel,
                callbacks = callbacks,
                modifier = Modifier.weight(4.0f)
            )

            val useHalfPeriod = state.englishMode || state.inputMode != GboardInputMode.NORMAL
            val rightPeriodChar = if (useHalfPeriod) '.' else '。'
            val rightPeriodPopupItems = if (useHalfPeriod) PERIOD_POPUP_EN else PERIOD_POPUP_ZH

            GboardPeriodPopupKey(
                primaryChar = rightPeriodChar,
                popupSymbols = rightPeriodPopupItems,
                showTapPreviewPopup = allowKeyPreview,
                callbacks = callbacks,
                modifier = Modifier.weight(1.0f)
            )

            GboardEnterKey(
                state = state,
                callbacks = callbacks,
                modifier = Modifier.weight(1.5f)
            )
        }
    }
}

@Composable
private fun GboardSymbolLayer(
    state: GboardUiState,
    isPageTwo: Boolean,
    callbacks: GboardKeyboardCallbacks
) {
    val allowKeyPreview = state.inputMode != GboardInputMode.PASSWORD
    val useAsciiSymbols = state.englishMode || state.inputMode != GboardInputMode.NORMAL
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
    val backLabel = if (useAsciiSymbols) "ABC" else "拼音"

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
                    GboardTypingKey(
                        slotId = "sym_${isPageTwo}_r1_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = 20f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onCommitSymbolText(spec.label) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Row 2: 10 x 10% (ZERO side inset per Gboard KqG.xml!)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                row2.forEachIndexed { idx, spec ->
                    GboardTypingKey(
                        slotId = "sym_${isPageTwo}_r2_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = 20f,
                        showPreviewPopup = allowKeyPreview,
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
                GboardActionTextKey(
                    slotId = "sym_${isPageTwo}_toggle",
                    label = if (isPageTwo) "?123" else "= \\ <",
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = 13f,
                    callbacks = callbacks,
                    onTap = {
                        callbacks.onSwitchLayer(
                            if (isPageTwo) GboardLayer.SYMBOL_1 else GboardLayer.SYMBOL_2
                        )
                    },
                    modifier = Modifier.weight(1.5f)
                )

                row3.forEachIndexed { idx, spec ->
                    GboardTypingKey(
                        slotId = "sym_${isPageTwo}_r3_$idx",
                        label = spec.label,
                        hint = spec.secondary,
                        secondarySymbol = spec.secondary,
                        style = KeyVisualStyle.LETTER,
                        fontSizeSp = 20f,
                        showPreviewPopup = allowKeyPreview,
                        callbacks = callbacks,
                        onTap = { callbacks.onCommitSymbolText(spec.label) },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1f)
                    )
                }

                GboardBackspaceKey(
                    rawInput = state.rawInput,
                    callbacks = callbacks,
                    modifier = Modifier.weight(1.5f)
                )
            }
        }

        // Row 4: 1.5f 拼音/ABC pill | 1.0f ,/《/< | 1.0f NumpadGrid | 1.4f 更多符号 | 2.6f Space | 1.0f ./》/> | 1.5f Enter pill
        Row(
            modifier = Modifier
                .weight(0.238f)
                .fillMaxWidth()
        ) {
            GboardActionTextKey(
                slotId = "sym_${isPageTwo}_back_prime",
                label = backLabel,
                style = KeyVisualStyle.PILL,
                fontSizeSp = 13.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(GboardLayer.PRIME) },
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
            GboardTypingKey(
                slotId = "sym_${isPageTwo}_left_punc",
                label = leftBottomSym,
                hint = leftBottomSec,
                secondarySymbol = leftBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
                showPreviewPopup = allowKeyPreview,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(leftBottomSym) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            GboardIconTapKey(
                slotId = "sym_${isPageTwo}_to_digit",
                icon = GboardIcons.NumpadGrid,
                contentDescription = "Numeric keypad",
                style = KeyVisualStyle.MODIFIER,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(GboardLayer.DIGIT) },
                modifier = Modifier.weight(1.0f)
            )

            GboardActionTextKey(
                slotId = "sym_${isPageTwo}_full_symbols",
                label = "更多符号",
                style = KeyVisualStyle.PILL,
                fontSizeSp = 11.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSetOverlayPanel(GboardOverlayPanel.FULL_SYMBOLS) },
                modifier = Modifier.weight(1.4f)
            )

            GboardSpacebarKey(
                label = "",
                callbacks = callbacks,
                modifier = Modifier.weight(2.6f)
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
            GboardTypingKey(
                slotId = "sym_${isPageTwo}_right_punc",
                label = rightBottomSym,
                hint = rightBottomSec,
                secondarySymbol = rightBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
                showPreviewPopup = allowKeyPreview,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(rightBottomSym) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )

            GboardEnterKey(
                state = state,
                callbacks = callbacks,
                modifier = Modifier.weight(1.5f)
            )
        }
    }
}

@Composable
private fun GboardDigitLayer(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks
) {
    val colors = LocalGboardColors.current
    val allowKeyPreview = state.inputMode != GboardInputMode.PASSWORD
    val backLabel = if (state.englishMode || state.inputMode != GboardInputMode.NORMAL) "ABC" else "拼音"
    val operatorItemHeight = (((bodyHeight - 4.dp) * 0.762f - 7.dp) / 4f).coerceAtLeast(24.dp)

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
                    .padding(horizontal = 3.dp, vertical = 3.5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.modifierKeyBg)
            ) {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(DIGIT_OPERATORS) { op ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(operatorItemHeight)
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    callbacks.onCommitSymbolText(op)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = op,
                                color = colors.keyLabel,
                                fontSize = 19.sp,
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
                        rowDigits.forEach { d ->
                            GboardTypingKey(
                                slotId = "digit_${rIdx}_$d",
                                label = d,
                                style = KeyVisualStyle.LETTER,
                                fontSizeSp = 24f,
                                showPreviewPopup = allowKeyPreview,
                                callbacks = callbacks,
                                onTap = { callbacks.onCommitSymbolText(d) },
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
                GboardTypingKey(
                    slotId = "digit_percent",
                    label = "%",
                    style = KeyVisualStyle.MODIFIER,
                    fontSizeSp = 19f,
                    showPreviewPopup = false,
                    callbacks = callbacks,
                    onTap = { callbacks.onCommitSymbolText("%") },
                    modifier = Modifier.weight(1f)
                )

                GboardIconTapKey(
                    slotId = "digit_space",
                    icon = GboardIcons.SpaceBar,
                    contentDescription = "Space",
                    style = KeyVisualStyle.MODIFIER,
                    callbacks = callbacks,
                    onTap = { callbacks.onSpaceTap() },
                    modifier = Modifier.weight(1f)
                )

                GboardBackspaceKey(
                    rawInput = state.rawInput,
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
            GboardActionTextKey(
                slotId = "digit_back_prime",
                label = backLabel,
                style = KeyVisualStyle.PILL,
                fontSizeSp = 13.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(GboardLayer.PRIME) },
                modifier = Modifier.weight(1.5f)
            )

            GboardTypingKey(
                slotId = "digit_comma",
                label = ",",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 19f,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(",") },
                modifier = Modifier.weight(1.0f)
            )

            GboardActionTextKey(
                slotId = "digit_to_symbol",
                label = "!?#",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 13.5f,
                callbacks = callbacks,
                onTap = { callbacks.onSwitchLayer(GboardLayer.SYMBOL_1) },
                modifier = Modifier.weight(1.33f)
            )

            GboardTypingKey(
                slotId = "digit_zero",
                label = "0",
                style = KeyVisualStyle.LETTER,
                fontSizeSp = 24f,
                showPreviewPopup = allowKeyPreview,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("0") },
                modifier = Modifier.weight(2.34f)
            )

            GboardTypingKey(
                slotId = "digit_equals",
                label = "=",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 19f,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText("=") },
                modifier = Modifier.weight(1.33f)
            )

            GboardTypingKey(
                slotId = "digit_period",
                label = ".",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 19f,
                showPreviewPopup = false,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(".") },
                modifier = Modifier.weight(1.0f)
            )

            GboardEnterKey(
                state = state,
                callbacks = callbacks,
                modifier = Modifier.weight(1.5f)
            )
        }
    }
}

/**
 * Period `。` / `.` key with fast tap `。`, instant long-press `？` (default index 0),
 * and horizontal slide multi-punctuation strip (`？ ！ 、 … ：`).
 */
@Composable
private fun GboardPeriodPopupKey(
    primaryChar: Char,
    popupSymbols: List<String>,
    showTapPreviewPopup: Boolean = true,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentPrimary = rememberUpdatedState(primaryChar)
    val currentSymbols = rememberUpdatedState(popupSymbols)

    var pressed by remember(resetEpoch) { mutableStateOf(false) }
    var longPressActive by remember(resetEpoch) { mutableStateOf(false) }
    var selectedIdx by remember(resetEpoch) { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            pressed = false
            longPressActive = false
            selectedIdx = 0
        }
    }

    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }
    val slideStepPx = remember(density) { with(density) { 26.dp.toPx().coerceAtLeast(1f) } }
    val defaultHint = popupSymbols.firstOrNull()

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(slideStepPx, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var startX = down.position.x
                        var latestX = startX
                        var pointerId = down.id
                        var released = false
                        var wasLongPress = false
                        var chosenIdx = 0
                        var lpJob: Job? = null

                        pressed = true
                        longPressActive = false
                        selectedIdx = 0
                        try {
                            currentCallbacks.value.onKeyPressHaptic()

                            lpJob = launch {
                                delay(280L)
                                if (isActive && pressed) {
                                    val symbols = currentSymbols.value
                                    val rawStep = ((startX - latestX) / slideStepPx).toInt()
                                    selectedIdx = rawStep.coerceIn(0, maxOf(0, symbols.lastIndex))
                                    longPressActive = true
                                    currentCallbacks.value.onKeyPressHaptic()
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
                                    // Sliding left/right picks adjacent punctuation; straight hold stays on index 0 (`？`)
                                    val rawStep = ((startX - latestX) / slideStepPx).toInt()
                                    val nextIdx = rawStep.coerceIn(0, maxOf(0, symbols.lastIndex))
                                    if (nextIdx != selectedIdx) {
                                        selectedIdx = nextIdx
                                        currentCallbacks.value.onKeyPressHaptic()
                                    }
                                }
                                change.consume()
                            }

                            wasLongPress = longPressActive
                            chosenIdx = selectedIdx
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            longPressActive = false
                            selectedIdx = 0
                        }

                        if (released) {
                            val symbols = currentSymbols.value
                            if (wasLongPress && symbols.isNotEmpty()) {
                                val sym = symbols.getOrElse(chosenIdx) { symbols.first() }
                                currentCallbacks.value.onSecondarySymbol(sym)
                            } else {
                                currentCallbacks.value.onPrimaryChar(currentPrimary.value)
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
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true
                )
        ) {
            if (!defaultHint.isNullOrEmpty()) {
                Text(
                    text = defaultHint,
                    color = colors.keyHintLabel,
                    fontSize = 9.5.sp,
                    lineHeight = 10.sp,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 2.dp, end = 3.5.dp)
                )
            }

            Text(
                text = primaryChar.toString(),
                color = colors.keyLabel,
                fontSize = 18.sp,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Center)
            )

            if (pressed && (longPressActive || showTapPreviewPopup) && canShowKeyPreviewPopup(hostView)) {
                Popup(
                    alignment = if (longPressActive) Alignment.TopEnd else Alignment.TopCenter,
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    if (longPressActive) {
                        // Reverse visual order so rightmost cell aligns right above the period key (`？` at index 0)
                        Row(
                            modifier = Modifier
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            for (i in popupSymbols.indices.reversed()) {
                                val sym = popupSymbols[i]
                                val isSel = i == selectedIdx
                                Box(
                                    modifier = Modifier
                                        .width(34.dp)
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
                                .widthIn(min = 46.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.popupBg)
                                .border(0.8.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = primaryChar.toString(),
                                color = colors.popupText,
                                fontSize = 26.sp,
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

/**
 * Zero-latency `pointerInput` typing key with floating `46.dp x 54.dp` Gboard preview popup
 * and `280ms` long-press secondary symbol morphing.
 */
@Composable
private fun GboardTypingKey(
    slotId: String,
    label: String,
    hint: String? = null,
    secondarySymbol: String? = null,
    style: KeyVisualStyle = KeyVisualStyle.LETTER,
    fontSizeSp: Float = 22f,
    showPreviewPopup: Boolean = true,
    outerAlignment: Alignment = Alignment.Center,
    keycapWidthFraction: Float = 1f,
    callbacks: GboardKeyboardCallbacks,
    onTap: () -> Unit,
    onLongPress: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val hostView = LocalView.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentSecondary = rememberUpdatedState(secondarySymbol)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPress)

    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }
    var longPressTriggered by remember(slotId, resetEpoch) { mutableStateOf(false) }

    DisposableEffect(slotId) {
        onDispose {
            pressed = false
            longPressTriggered = false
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
    val hasElevation = style != KeyVisualStyle.ACTION && style != KeyVisualStyle.MODIFIER_ACTIVE

    val popupOffsetY = remember(density) { with(density) { 58.dp.roundToPx() } }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(slotId, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var up: PointerInputChange? = null
                        var firedLongPress = false
                        var lpJob: Job? = null

                        pressed = true
                        longPressTriggered = false
                        try {
                            currentCallbacks.value.onKeyPressHaptic()

                            val sec = currentSecondary.value
                            val lpHandler = currentOnLongPress.value
                            if (!sec.isNullOrEmpty() && lpHandler != null) {
                                lpJob = launch {
                                    delay(280L)
                                    if (isActive && pressed) {
                                        longPressTriggered = true
                                        currentCallbacks.value.onKeyPressHaptic()
                                    }
                                }
                            }

                            up = waitForUpOrCancellation()
                            firedLongPress = longPressTriggered
                        } finally {
                            lpJob?.cancel()
                            pressed = false
                            longPressTriggered = false
                        }

                        val releasedChange = up
                        if (releasedChange != null) {
                            releasedChange.consume()
                            val activeSec = currentSecondary.value
                            val activeLp = currentOnLongPress.value
                            if (firedLongPress && !activeSec.isNullOrEmpty() && activeLp != null) {
                                activeLp(activeSec)
                            } else {
                                currentOnTap.value()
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
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = hasElevation
                )
        ) {
            if (!hint.isNullOrEmpty()) {
                Text(
                    text = hint,
                    color = colors.keyHintLabel,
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
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = if (!hint.isNullOrEmpty() && isLowerSingle) 1.dp else 0.dp)
            )

            if (pressed && showPreviewPopup && canShowKeyPreviewPopup(hostView)) {
                val activePreview = if (longPressTriggered && !secondarySymbol.isNullOrEmpty()) {
                    secondarySymbol
                } else {
                    label
                }
                val previewBg = if (longPressTriggered) colors.popupSelectedBg else colors.popupBg
                val previewFg = if (longPressTriggered) colors.popupSelectedText else colors.popupText
                val isMultiCodePoint = activePreview.codePointCount(0, activePreview.length) > 1

                Popup(
                    alignment = Alignment.TopCenter,
                    offset = IntOffset(0, -popupOffsetY),
                    properties = NonTouchableKeyPreviewPopupProperties
                ) {
                    Box(
                        modifier = Modifier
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

@Composable
private fun GboardActionTextKey(
    slotId: String,
    label: String,
    style: KeyVisualStyle,
    fontSizeSp: Float,
    callbacks: GboardKeyboardCallbacks,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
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

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(slotId, resetEpoch) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var up: PointerInputChange? = null
                    pressed = true
                    try {
                        currentCallbacks.value.onKeyPressHaptic()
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
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = style != KeyVisualStyle.ACTION
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                color = contentColor,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun GboardIconTapKey(
    slotId: String,
    icon: ImageVector,
    contentDescription: String,
    style: KeyVisualStyle,
    callbacks: GboardKeyboardCallbacks,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    var pressed by remember(slotId, resetEpoch) { mutableStateOf(false) }

    DisposableEffect(slotId) {
        onDispose { pressed = false }
    }

    val bgColor = when (style) {
        KeyVisualStyle.LETTER -> if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveBg
        KeyVisualStyle.ACTION -> if (pressed) colors.actionKeyPressedBg else colors.actionKeyBg
        else -> if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg
    }
    val tint = when (style) {
        KeyVisualStyle.MODIFIER_ACTIVE -> colors.modifierActiveContent
        KeyVisualStyle.ACTION -> colors.actionKeyContent
        else -> colors.keyLabel
    }
    val isPill = style == KeyVisualStyle.PILL || style == KeyVisualStyle.ACTION

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(slotId, resetEpoch) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var up: PointerInputChange? = null
                    pressed = true
                    try {
                        currentCallbacks.value.onKeyPressHaptic()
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
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = isPill,
                    hasElevation = style != KeyVisualStyle.ACTION && style != KeyVisualStyle.MODIFIER_ACTIVE
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun GboardShiftKey(
    shiftState: GboardShiftState,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val icon = when (shiftState) {
        GboardShiftState.OFF -> GboardIcons.ShiftOutline
        GboardShiftState.ONCE -> GboardIcons.ShiftFilled
        GboardShiftState.CAPS_LOCK -> GboardIcons.CapsLock
    }
    val style = if (shiftState == GboardShiftState.OFF) {
        KeyVisualStyle.MODIFIER
    } else {
        KeyVisualStyle.MODIFIER_ACTIVE
    }

    GboardIconTapKey(
        slotId = "prime_shift",
        icon = icon,
        contentDescription = "Shift",
        style = style,
        callbacks = callbacks,
        onTap = { callbacks.onShiftTap() },
        modifier = modifier
    )
}

@Composable
private fun GboardGlobeKey(
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    var pressed by remember(resetEpoch) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var up: PointerInputChange? = null
                        var longPressed = false
                        var lpJob: Job? = null

                        pressed = true
                        try {
                            currentCallbacks.value.onKeyPressHaptic()

                            lpJob = launch {
                                delay(320L)
                                if (isActive && pressed) {
                                    longPressed = true
                                    currentCallbacks.value.onKeyPressHaptic()
                                    currentCallbacks.value.onLongPressLanguagePicker()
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
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = GboardIcons.Globe,
                contentDescription = "Switch language",
                tint = colors.keyLabel,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * Gboard Backspace key (`0x7f0b0df3` / `0x7f0b0df4`):
 * - Fires immediately on finger down
 * - Repeats after `380ms` every `50ms` while held
 * - Slides left `> 36.dp` while composing to trigger `onClearComposing()` once
 */
@Composable
private fun GboardBackspaceKey(
    rawInput: String,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val slideThresholdPx = remember(density) { with(density) { 36.dp.toPx().coerceAtLeast(1f) } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentRawInput = rememberUpdatedState(rawInput)
    var pressed by remember(resetEpoch) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(slideThresholdPx, resetEpoch) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var startX = down.position.x
                        var pointerId = down.id
                        var slideCleared = false
                        val hadComposingOnDown = currentRawInput.value.isNotEmpty()
                        var repeatJob: Job? = null

                        pressed = true
                        try {
                            currentCallbacks.value.onKeyPressHaptic()
                            currentCallbacks.value.onBackspaceTap()

                            repeatJob = launch {
                                delay(380L)
                                while (isActive && pressed && !slideCleared) {
                                    currentCallbacks.value.onBackspaceTap()
                                    delay(50L)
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
                                }
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val dx = change.position.x - startX
                                if (
                                    !slideCleared &&
                                    dx < -slideThresholdPx &&
                                    (hadComposingOnDown || currentRawInput.value.isNotEmpty())
                                ) {
                                    slideCleared = true
                                    currentCallbacks.value.onKeyPressHaptic()
                                    currentCallbacks.value.onClearComposing()
                                }
                                change.consume()
                            }
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = GboardIcons.Backspace,
                contentDescription = "Backspace",
                tint = colors.keyLabel,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

/**
 * Gboard Spacebar (`0x7f0b23f9`):
 * - Commits 1st candidate or space on tap release
 * - Horizontal drag (`14.dp` step) scrubs highlighted candidates when composing or moves cursor when idle
 * - Clean solid rounded Gboard surface (zero inner capsule line distraction)
 */
@Composable
private fun GboardSpacebarKey(
    label: String,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val resetEpoch = LocalGestureResetEpoch.current
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 14.dp.toPx().coerceAtLeast(1f) } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    var pressed by remember(resetEpoch) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(stepPx, resetEpoch) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var startX = down.position.x
                    var anchorX = startX
                    var pointerId = down.id
                    var isTrackpadMode = false
                    var releasedCleanly = false

                    pressed = true
                    try {
                        currentCallbacks.value.onKeyPressHaptic()

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (change.id != pointerId) {
                                pointerId = change.id
                                startX = change.position.x
                                anchorX = change.position.x
                            }
                            if (!change.pressed) {
                                releasedCleanly = !change.isConsumed
                                change.consume()
                                break
                            }

                            if (!isTrackpadMode) {
                                val totalDx = change.position.x - startX
                                if (abs(totalDx) >= stepPx) {
                                    isTrackpadMode = true
                                    val steps = (totalDx / stepPx).toInt()
                                    if (steps != 0) {
                                        anchorX += steps * stepPx
                                        currentCallbacks.value.onKeyPressHaptic()
                                        currentCallbacks.value.onSpaceCursorMove(steps)
                                    }
                                }
                            } else {
                                val delta = change.position.x - anchorX
                                val steps = (delta / stepPx).toInt()
                                if (steps != 0) {
                                    anchorX += steps * stepPx
                                    currentCallbacks.value.onKeyPressHaptic()
                                    currentCallbacks.value.onSpaceCursorMove(steps)
                                }
                            }
                            change.consume()
                        }
                    } finally {
                        pressed = false
                    }

                    if (releasedCleanly && !isTrackpadMode) {
                        currentCallbacks.value.onSpaceTap()
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = 3.5.dp)
                .drawGboardKeySurface(
                    bgColor = if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true
                ),
            contentAlignment = Alignment.Center
        ) {
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    color = colors.keyHintLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun GboardEnterKey(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val icon = if (state.rawInput.isNotEmpty() && !state.englishMode) {
        GboardIcons.EnterReturn
    } else {
        editorActionIcon(state.editorAction)
    }

    GboardIconTapKey(
        slotId = "gboard_enter",
        icon = icon,
        contentDescription = "Enter",
        style = KeyVisualStyle.ACTION,
        callbacks = callbacks,
        onTap = { callbacks.onEnterTap() },
        modifier = modifier
    )
}
