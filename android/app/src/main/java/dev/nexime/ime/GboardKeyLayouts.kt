package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class GboardLayer { PRIME, SYMBOL_1, SYMBOL_2, DIGIT }
enum class GboardShiftState { OFF, ONCE, CAPS_LOCK }
enum class GboardEditorAction { ENTER, SEARCH, SEND, NEXT, GO, DONE }
enum class GboardInputMode { NORMAL, EMAIL, URI, PASSWORD }

data class GboardUiState(
    val schema: SchemaDefinition,
    val layer: GboardLayer = GboardLayer.PRIME,
    val englishMode: Boolean = false,
    val shiftState: GboardShiftState = GboardShiftState.OFF,
    val editorAction: GboardEditorAction = GboardEditorAction.ENTER,
    val inputMode: GboardInputMode = GboardInputMode.NORMAL,
    val themeMode: String = "system", // "system" | "dark" | "light"
    val showNumberRow: Boolean = false,
    val showShuangpinHints: Boolean = false,
    val inlineComposing: Boolean = false,
    val moreCandidatesExpanded: Boolean = false,
    val singleCharFilter: Boolean = false,
    val rawInput: String = "",
    val composingPreedit: String = "",
    val candidates: List<RichCandidate> = emptyList(),
    val highlightedIndex: Int = 0,
    val neuralLatencyMs: Int? = null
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
    fun onToggleMoreCandidates()
    fun onToggleSingleCharFilter()
    fun onOpenSettings()
    fun onToggleNumberRow()
    fun onToggleShuangpinHints()
    fun onCycleThemeMode()
    fun onTriggerAuxOrSlash()
    fun onHideKeyboard()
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
    SymbolKeySpec("「", "『"),
    SymbolKeySpec("」", "』"),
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
 * Root Gboard 18.6 Material 3 IME composable (`GboardComposingPreeditStrip` + `GboardHeaderBar`
 * + `GboardMoreCandidatesPanel` or 4-Layer QWERTY/Symbol/Digit Body).
 */
@Composable
fun GboardImeRoot(
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    val palette = rememberGboardColorPalette(state.themeMode)
    val bodyHeight = if (state.showNumberRow && state.layer == GboardLayer.PRIME) 262.dp else 228.dp

    CompositionLocalProvider(LocalGboardColors provides palette) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.keyboardBg)
                .navigationBarsPadding()
        ) {
            if (!state.inlineComposing && state.composingPreedit.isNotEmpty()) {
                GboardComposingPreeditStrip(state = state)
            }

            GboardHeaderBar(
                state = state,
                callbacks = callbacks
            )

            if (state.moreCandidatesExpanded && state.candidates.isNotEmpty()) {
                GboardMoreCandidatesPanel(
                    state = state,
                    bodyHeight = bodyHeight,
                    callbacks = callbacks,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            } else {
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
                }
            }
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
                        val sec = if (state.englishMode) NUM_ROW_SEC_EN[idx] else NUM_ROW_SEC_ZH[idx]
                        GboardTypingKey(
                            slotId = "prime_num_$digit",
                            label = digit.toString(),
                            hint = sec,
                            secondarySymbol = sec,
                            style = KeyVisualStyle.LETTER,
                            fontSizeSp = 20f,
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
                    val hint = if (state.showShuangpinHints && !state.englishMode) {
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
                    val sec = if (state.englishMode) PRIME_ROW_2_SEC_EN[idx] else PRIME_ROW_2_SEC_ZH[idx]
                    val hint = if (state.showShuangpinHints && !state.englishMode) {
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
                val isChineseComposing = !state.englishMode && state.rawInput.isNotEmpty()
                if (isChineseComposing && state.schema.usesSemicolon) {
                    GboardTypingKey(
                        slotId = "prime_r3_semicolon",
                        label = ";",
                        hint = "[",
                        secondarySymbol = "[",
                        style = KeyVisualStyle.MODIFIER,
                        fontSizeSp = 20f,
                        callbacks = callbacks,
                        onTap = { callbacks.onPrimaryChar(';') },
                        onLongPress = { callbacks.onSecondarySymbol(it) },
                        modifier = Modifier.weight(1.5f)
                    )
                } else if (isChineseComposing) {
                    GboardTypingKey(
                        slotId = "prime_r3_apostrophe",
                        label = "'",
                        hint = "[",
                        secondarySymbol = "[",
                        style = KeyVisualStyle.MODIFIER,
                        fontSizeSp = 22f,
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
                    val sec = if (state.englishMode) PRIME_ROW_3_SEC_EN[idx] else PRIME_ROW_3_SEC_ZH[idx]
                    val hint = if (state.showShuangpinHints && !state.englishMode) {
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
                state.englishMode -> ','
                else -> '，'
            }
            val leftPuncSec = if (!state.englishMode && state.inputMode == GboardInputMode.NORMAL) "[" else null

            GboardTypingKey(
                slotId = "prime_r4_left_punc",
                label = leftPuncChar.toString(),
                hint = leftPuncSec,
                secondarySymbol = leftPuncSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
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
                rawInput = state.rawInput,
                callbacks = callbacks,
                modifier = Modifier.weight(4.0f)
            )

            val useHalfPeriod = state.englishMode ||
                state.inputMode == GboardInputMode.EMAIL ||
                state.inputMode == GboardInputMode.URI
            val rightPeriodChar = if (useHalfPeriod) '.' else '。'
            val rightPeriodSec = if (useHalfPeriod) "?" else "？"

            GboardTypingKey(
                slotId = "prime_r4_right_punc",
                label = rightPeriodChar.toString(),
                hint = rightPeriodSec,
                secondarySymbol = rightPeriodSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
                callbacks = callbacks,
                onTap = { callbacks.onPrimaryChar(rightPeriodChar) },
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
private fun GboardSymbolLayer(
    state: GboardUiState,
    isPageTwo: Boolean,
    callbacks: GboardKeyboardCallbacks
) {
    val row1 = if (isPageTwo) SYMBOL_2_ROW_1 else SYMBOL_1_ROW_1
    val row2 = if (isPageTwo) SYMBOL_2_ROW_2 else SYMBOL_1_ROW_2
    val row3 = if (isPageTwo) SYMBOL_2_ROW_3 else SYMBOL_1_ROW_3
    val backLabel = if (state.englishMode) "ABC" else "拼音"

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

        // Row 4: 1.5f 拼音/ABC pill | 1.0f ,/《 | 1.0f NumpadGrid | 4.0f Space | 1.0f ./》 | 1.5f Enter pill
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

            val leftBottomSym = if (isPageTwo) "《" else ","
            val leftBottomSec = if (isPageTwo) "<" else null
            GboardTypingKey(
                slotId = "sym_${isPageTwo}_left_punc",
                label = leftBottomSym,
                hint = leftBottomSec,
                secondarySymbol = leftBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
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

            GboardSpacebarKey(
                label = "",
                rawInput = state.rawInput,
                callbacks = callbacks,
                modifier = Modifier.weight(4.0f)
            )

            val rightBottomSym = if (isPageTwo) "》" else "."
            val rightBottomSec = if (isPageTwo) ">" else null
            GboardTypingKey(
                slotId = "sym_${isPageTwo}_right_punc",
                label = rightBottomSym,
                hint = rightBottomSec,
                secondarySymbol = rightBottomSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = 18f,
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
    val backLabel = if (state.englishMode) "ABC" else "拼音"
    val operatorItemHeight = ((bodyHeight - 4.dp) * 0.762f - 7.dp) / 4f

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
    val density = LocalDensity.current
    val hostView = LocalView.current

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentSecondary = rememberUpdatedState(secondarySymbol)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnLongPress = rememberUpdatedState(onLongPress)

    var pressed by remember { mutableStateOf(false) }
    var longPressTriggered by remember { mutableStateOf(false) }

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
            .pointerInput(slotId) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        longPressTriggered = false
                        currentCallbacks.value.onKeyPressHaptic()

                        val sec = currentSecondary.value
                        val lpHandler = currentOnLongPress.value
                        val lpJob: Job? = if (sec != null && lpHandler != null) {
                            launch {
                                delay(280L)
                                if (pressed) {
                                    longPressTriggered = true
                                    currentCallbacks.value.onKeyPressHaptic()
                                }
                            }
                        } else {
                            null
                        }

                        val up = waitForUpOrCancellation()
                        lpJob?.cancel()
                        val firedLongPress = longPressTriggered
                        pressed = false
                        longPressTriggered = false

                        if (up != null) {
                            up.consume()
                            val activeSec = currentSecondary.value
                            val activeLp = currentOnLongPress.value
                            if (firedLongPress && activeSec != null && activeLp != null) {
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

            if (pressed && showPreviewPopup && hostView.isAttachedToWindow) {
                val activePreview = if (longPressTriggered && secondarySymbol != null) {
                    secondarySymbol
                } else {
                    label
                }
                val previewBg = if (longPressTriggered) colors.popupSelectedBg else colors.popupBg
                val previewFg = if (longPressTriggered) colors.popupSelectedText else colors.popupText

                Popup(
                    alignment = Alignment.TopCenter,
                    offset = IntOffset(0, -popupOffsetY),
                    properties = PopupProperties(
                        focusable = false,
                        dismissOnBackPress = false,
                        dismissOnClickOutside = false,
                        clippingEnabled = false
                    )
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
                            fontSize = if (activePreview.length > 1) 20.sp else 26.sp,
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
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    var pressed by remember { mutableStateOf(false) }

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
            .pointerInput(slotId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    currentCallbacks.value.onKeyPressHaptic()
                    val up = waitForUpOrCancellation()
                    pressed = false
                    if (up != null) {
                        up.consume()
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
    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentOnTap = rememberUpdatedState(onTap)
    var pressed by remember { mutableStateOf(false) }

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
            .pointerInput(slotId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    currentCallbacks.value.onKeyPressHaptic()
                    val up = waitForUpOrCancellation()
                    pressed = false
                    if (up != null) {
                        up.consume()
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
    val currentCallbacks = rememberUpdatedState(callbacks)
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput("prime_globe") {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        var longPressed = false
                        currentCallbacks.value.onKeyPressHaptic()

                        val lpJob = launch {
                            delay(320L)
                            if (pressed) {
                                longPressed = true
                                currentCallbacks.value.onKeyPressHaptic()
                                currentCallbacks.value.onLongPressLanguagePicker()
                            }
                        }

                        val up = waitForUpOrCancellation()
                        lpJob.cancel()
                        pressed = false
                        if (up != null) {
                            up.consume()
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
    val density = LocalDensity.current
    val slideThresholdPx = remember(density) { with(density) { 36.dp.toPx() } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentRawInput = rememberUpdatedState(rawInput)
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput("gboard_backspace") {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val startX = down.position.x
                        var pointerId = down.id
                        var slideCleared = false
                        pressed = true

                        currentCallbacks.value.onKeyPressHaptic()
                        currentCallbacks.value.onBackspaceTap()

                        val repeatJob = launch {
                            delay(380L)
                            while (pressed && !slideCleared) {
                                currentCallbacks.value.onBackspaceTap()
                                delay(50L)
                            }
                        }

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                                ?: event.changes.firstOrNull()
                                ?: break
                            pointerId = change.id
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val dx = change.position.x - startX
                            if (!slideCleared && dx < -slideThresholdPx && currentRawInput.value.isNotEmpty()) {
                                slideCleared = true
                                currentCallbacks.value.onKeyPressHaptic()
                                currentCallbacks.value.onClearComposing()
                            }
                            change.consume()
                        }

                        repeatJob.cancel()
                        pressed = false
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
 * - Horizontal drag (`14.dp` step) when idle enters free cursor-trackpad mode without committing space
 */
@Composable
private fun GboardSpacebarKey(
    label: String,
    rawInput: String,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 14.dp.toPx() } }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentRawInput = rememberUpdatedState(rawInput)
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .pointerInput("gboard_spacebar") {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startX = down.position.x
                    var anchorX = startX
                    var pointerId = down.id
                    var isTrackpadMode = false
                    var releasedCleanly = false
                    val allowTrackpad = currentRawInput.value.isEmpty()

                    pressed = true
                    currentCallbacks.value.onKeyPressHaptic()

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                            ?: event.changes.firstOrNull()
                            ?: break
                        pointerId = change.id
                        if (!change.pressed) {
                            releasedCleanly = !change.isConsumed
                            change.consume()
                            break
                        }

                        if (allowTrackpad) {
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
                                    currentCallbacks.value.onSpaceCursorMove(steps)
                                }
                            }
                        }
                        change.consume()
                    }

                    pressed = false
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
