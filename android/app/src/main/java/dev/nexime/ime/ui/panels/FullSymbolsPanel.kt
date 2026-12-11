package dev.nexime.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.UserManager
import android.text.Html
import android.util.LruCache
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalResources

internal data class SymbolCategorySpec(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val shortTabTitleRes: Int,
    val iconGlyph: String,
    val columns: Int,
    val symbols: List<String>
)

internal val NEXIME_SYMBOL_CATEGORIES: List<SymbolCategorySpec> = listOf(
    SymbolCategorySpec(
        id = "common",
        titleRes = R.string.keyboard_common,
        shortTabTitleRes = R.string.keyboard_common,
        iconGlyph = "★",
        columns = 5,
        symbols = listOf(
            "，", "。", "？", "！", "、",
            "：", "；", "“", "”", "‘",
            "’", "（", "）", "【", "】",
            "《", "》", "「", "」", "——",
            "……", "～", "·", "@", "#",
            "¥", "$", "%", "&", "*",
            "+", "-", "=", "/", "\\",
            "|", "_", "~", "^", "°"
        )
    ),
    SymbolCategorySpec(
        id = "zh_punc",
        titleRes = R.string.keyboard_chinese_punctuation,
        shortTabTitleRes = R.string.keyboard_chinese,
        iconGlyph = "。",
        columns = 5,
        symbols = listOf(
            "，", "。", "？", "！", "、",
            "：", "；", "“", "”", "‘",
            "’", "（", "）", "《", "》",
            "〈", "〉", "【", "】", "〔",
            "〕", "「", "」", "『", "』",
            "〖", "〗", "〘", "〙", "——",
            "……", "·", "～", "—", "―",
            "〃", "々", "‖", "︱", "﹏",
            "﹐", "﹑", "﹒", "﹔", "﹕",
            "﹖", "﹗", "︵", "︶", "︷",
            "︸", "︹", "︺", "︻", "︼",
            "︽", "︾", "﹁", "﹂", "﹃",
            "﹄", "〇", "〆", "︿", "﹀"
        )
    ),
    SymbolCategorySpec(
        id = "en_ascii",
        titleRes = R.string.keyboard_ascii_symbols,
        shortTabTitleRes = R.string.keyboard_english,
        iconGlyph = "#",
        columns = 5,
        symbols = listOf(
            ",", ".", "?", "!", ":",
            ";", "\"", "'", "`", "(",
            ")", "[", "]", "{", "}",
            "<", ">", "/", "\\", "|",
            "@", "#", "$", "%", "^",
            "&", "*", "-", "_", "+",
            "=", "~", "...", "--", "?!",
            "!?", "->", "=>", "::", "//"
        )
    ),
    SymbolCategorySpec(
        id = "math",
        titleRes = R.string.keyboard_math_and_science,
        shortTabTitleRes = R.string.keyboard_math_3,
        iconGlyph = "±",
        columns = 5,
        symbols = listOf(
            "+", "-", "×", "÷", "=",
            "≠", "≈", "≡", "≤", "≥",
            "<", ">", "±", "∓", "√",
            "∛", "∜", "∞", "∑", "∏",
            "∫", "∬", "∮", "∂", "∆",
            "∇", "∠", "∟", "⊥", "∥",
            "∵", "∴", "∷", "∈", "∉",
            "∋", "⊂", "⊃", "⊆", "⊇",
            "∪", "∩", "∅", "∀", "∃",
            "¬", "∧", "∨", "⇒", "⇔",
            "°", "′", "″", "‰", "‱",
            "π", "e", "φ", "∝", "∶",
            "≪", "≫", "⊕", "⊗", "∭"
        )
    ),
    SymbolCategorySpec(
        id = "num_frac",
        titleRes = R.string.keyboard_numbers_and_fractions,
        shortTabTitleRes = R.string.keyboard_numbers,
        iconGlyph = "①",
        columns = 5,
        symbols = listOf(
            "①", "②", "③", "④", "⑤",
            "⑥", "⑦", "⑧", "⑨", "⑩",
            "⑪", "⑫", "⑬", "⑭", "⑮",
            "⑯", "⑰", "⑱", "⑲", "⑳",
            "⒈", "⒉", "⒊", "⒋", "⒌",
            "⒍", "⒎", "⒏", "⒐", "⒑",
            "⑴", "⑵", "⑶", "⑷", "⑸",
            "⑹", "⑺", "⑻", "⑼", "⑽",
            "Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ", "Ⅴ",
            "Ⅵ", "Ⅶ", "Ⅷ", "Ⅸ", "Ⅹ",
            "Ⅺ", "Ⅻ", "ⅰ", "ⅱ", "ⅲ",
            "ⅳ", "ⅴ", "ⅵ", "ⅶ", "ⅷ",
            "⁰", "¹", "²", "³", "⁴",
            "⁵", "⁶", "⁷", "⁸", "⁹",
            "⁺", "⁻", "⁼", "ⁿ", "₀",
            "₁", "₂", "₃", "₄", "₅",
            "₆", "₇", "₈", "₉", "½",
            "⅓", "⅔", "¼", "¾", "⅕",
            "⅖", "⅗", "⅘", "⅙", "⅚",
            "⅛", "⅜", "⅝", "⅞", "㈠",
            "㈡", "㈢", "㈣", "㈤", "㈥"
        )
    ),
    SymbolCategorySpec(
        id = "arrow_geo",
        titleRes = R.string.keyboard_arrows_and_shapes,
        shortTabTitleRes = R.string.keyboard_arrows,
        iconGlyph = "→",
        columns = 5,
        symbols = listOf(
            "←", "↑", "→", "↓", "↔",
            "↕", "↖", "↗", "↘", "↙",
            "⇐", "⇑", "⇒", "⇓", "⇔",
            "⇕", "➜", "➤", "➔", "⟶",
            "⟵", "↺", "↻", "⇄", "⇅",
            "★", "☆", "♥", "♡", "♦",
            "♢", "♠", "♤", "♣", "♧",
            "♪", "♫", "♬", "☀", "☁",
            "☂", "☃", "⚡", "✓", "✔",
            "✕", "✖", "✗", "✚", "©",
            "®", "™", "§", "¶", "№",
            "※", "○", "●", "◎", "◇",
            "◆", "□", "■", "△", "▲",
            "▽", "▼", "◁", "▷", "✦"
        )
    ),
    SymbolCategorySpec(
        id = "unit_curr",
        titleRes = R.string.keyboard_units_and_currencies,
        shortTabTitleRes = R.string.keyboard_units,
        iconGlyph = "¥",
        columns = 5,
        symbols = listOf(
            "¥", "￥", "$", "€", "£",
            "¢", "₹", "₩", "₽", "฿",
            "₫", "₴", "₺", "₿", "℃",
            "℉", "°", "㎎", "㎏", "μg",
            "㎜", "㎝", "㎞", "㎡", "㎢",
            "㎤", "㎥", "㏄", "ml", "dl",
            "㏎", "㏑", "㏒", "㏕", "Hz",
            "kHz", "MHz", "GHz", "KB", "MB",
            "GB", "TB", "nm", "μm", "ms",
            "dB", "kW", "mAh", "V", "Ω"
        )
    ),
    SymbolCategorySpec(
        id = "greek_ru",
        titleRes = R.string.keyboard_greek_and_cyrillic,
        shortTabTitleRes = R.string.keyboard_greek,
        iconGlyph = "Ω",
        columns = 5,
        symbols = listOf(
            "α", "β", "γ", "δ", "ε",
            "ζ", "η", "θ", "ι", "κ",
            "λ", "μ", "ν", "ξ", "ο",
            "π", "ρ", "σ", "τ", "υ",
            "φ", "χ", "ψ", "ω", "Α",
            "Β", "Γ", "Δ", "Ε", "Ζ",
            "Η", "Θ", "Ι", "Κ", "Λ",
            "Μ", "Ν", "Ξ", "Ο", "Π",
            "Ρ", "Σ", "Τ", "Υ", "Φ",
            "Χ", "Ψ", "Ω", "А", "Б",
            "В", "Г", "Д", "Е", "Ж",
            "З", "И", "Й", "К", "Л",
            "М", "Н", "О", "П", "Р",
            "С", "Т", "У", "Ф", "Х",
            "Ц", "Ч", "Ш", "Щ", "Э",
            "Ю", "Я", "а", "б", "в",
            "г", "д", "е", "ж", "з",
            "и", "й", "к", "л", "м",
            "н", "о", "п", "р", "с",
            "т", "у", "ф", "х", "ц",
            "ч", "ш", "щ", "э", "ю",
            "я"
        )
    ),
    SymbolCategorySpec(
        id = "zhuyin_box",
        titleRes = R.string.keyboard_bopomofo_and_box_drawing,
        shortTabTitleRes = R.string.keyboard_bopomofo,
        iconGlyph = "ㄅ",
        columns = 5,
        symbols = listOf(
            "ā", "á", "ǎ", "à", "ē",
            "é", "ě", "è", "ī", "í",
            "ǐ", "ì", "ō", "ó", "ǒ",
            "ò", "ū", "ú", "ǔ", "ù",
            "ǖ", "ǘ", "ǚ", "ǜ", "ê",
            "ń", "ň", "ǹ", "ㄅ", "ㄆ",
            "ㄇ", "ㄈ", "ㄉ", "ㄊ", "ㄋ",
            "ㄌ", "ㄍ", "ㄎ", "ㄏ", "ㄐ",
            "ㄑ", "ㄒ", "ㄓ", "ㄔ", "ㄕ",
            "ㄖ", "ㄗ", "ㄘ", "ㄙ", "ㄚ",
            "ㄛ", "ㄜ", "ㄝ", "ㄞ", "ㄟ",
            "ㄠ", "ㄡ", "ㄢ", "ㄣ", "ㄤ",
            "ㄥ", "ㄦ", "ㄧ", "ㄨ", "ㄩ",
            "┌", "┬", "┐", "├", "┼",
            "┤", "└", "┴", "┘", "─",
            "│", "┏", "┳", "┓", "┣",
            "╋", "┫", "┗", "┻", "┛",
            "━", "┃", "╔", "╦", "╗",
            "╠", "╬", "╣", "╚", "╩",
            "╝", "═", "║", "╭", "╮",
            "╯", "╰", "█", "░", "▒"
        )
    ),
    SymbolCategorySpec(
        id = "kaomoji",
        titleRes = R.string.keyboard_kaomoji,
        shortTabTitleRes = R.string.keyboard_kaomoji,
        iconGlyph = "☺",
        columns = 2,
        symbols = listOf(
            "(≧▽≦)",
            "(｡･ω･｡)ﾉ♡",
            "(๑•̀ㅂ•́)و✧",
            "¯\\_(ツ)_/¯",
            "(╯°□°）╯︵ ┻━┻",
            "┬─┬ノ( º _ ºノ)",
            "(つ✧ω✧)つ",
            "(´；ω；｀)",
            "(¬_¬)",
            "(•_•)",
            "(づ｡◕‿‿◕｡)づ",
            "(=^･ω･^=)",
            "(˘▾˘)~",
            "QAQ",
            "Orz",
            "w(ﾟДﾟ)w",
            "(╬▔皿▔)╯",
            "(✿◡‿◡)",
            "(*^▽^*)",
            "ヾ(≧▽≦*)o",
            "(´｡• ᵕ •｡`)",
            "(╥﹏╥)",
            "(¬‿¬)",
            "(⊙_⊙)？",
            "(ง •_•)ง",
            "(=・ω・=)",
            "(｀・ω・´)",
            "_(┐「ε:)_",
            "( ´ ▽ ` )ﾉ",
            "(っ °Д °;)っ",
            "(〃'▽'〃)",
            "(°ー°〃)",
            "━━(￣ー￣*|||━━",
            "(￣▽￣)~*",
            "(｡•́︿•̀｡)",
            "(ﾉ◕ヮ◕)ﾉ*:･ﾟ✧",
            "(☞ﾟヮﾟ)☞",
            "☜(ﾟヮﾟ☜)",
            "(￣︶￣)↗",
            "(o゜▽゜)o☆",
            "∑( 口 ||",
            "(￣_,￣ )",
            "(❤ ω ❤)",
            "ヾ(•ω•`)o"
        )
    )
)


private const val PREF_SYMBOLS_STAY_OPEN_LOCKED = "symbols_stay_open_locked"

@Volatile
private var cachedSymbolsStayOpenLocked: Boolean = true

private fun readSymbolsStayOpenLocked(context: Context): Boolean {
    val persisted = runCatching {
        val um = context.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return@runCatching null
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_SYMBOLS_STAY_OPEN_LOCKED, cachedSymbolsStayOpenLocked)
    }.getOrNull()
    if (persisted != null) {
        cachedSymbolsStayOpenLocked = persisted
        return persisted
    }
    return cachedSymbolsStayOpenLocked
}

private fun writeSymbolsStayOpenLocked(context: Context, locked: Boolean) {
    cachedSymbolsStayOpenLocked = locked
    runCatching {
        val um = context.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return@runCatching
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_SYMBOLS_STAY_OPEN_LOCKED, locked)
            .apply()
    }
}


/**
 * Icon-First 10-Category 500+ Symbol Browser (`NeximeOverlayPanel.FULL_SYMBOLS`):
 * - Left scrollable `14%` iconic/symbolic category rail (`★`, `。`, `#`, `±`, `①`, `→`, `¥`, `Ω`, `ㄅ`, `☺`)
 * - Center `72%` 5-column (or 2-column for Kaomoji) scrollable grid
 * - Right `14%` pure-icon action rail: Lock toggle, repeatable Backspace, Space, Back arrow pill
 */
@Composable
fun NeximeFullSymbolsPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    selectedCategoryIndex: Int = 0,
    onSelectCategoryIndex: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val lockCd = stringResource(R.string.cd_symbol_lock)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val spaceCd = stringResource(R.string.cd_key_space)
    val backCd = stringResource(R.string.cd_panel_back)
    var internalCatIdx by remember { mutableIntStateOf(0) }
    val activeCatIdx = if (onSelectCategoryIndex != null) {
        selectedCategoryIndex.coerceIn(0, NEXIME_SYMBOL_CATEGORIES.lastIndex)
    } else {
        internalCatIdx.coerceIn(0, NEXIME_SYMBOL_CATEGORIES.lastIndex)
    }

    var stayOpenLocked by remember {
        mutableStateOf(readSymbolsStayOpenLocked(context))
    }

    val activeCategory = NEXIME_SYMBOL_CATEGORIES[activeCatIdx]
    val symbolRows = remember(activeCategory) {
        activeCategory.symbols.chunked(activeCategory.columns)
    }

    val categoryListState = rememberLazyListState()
    val symbolGridState = rememberLazyListState()

    LaunchedEffect(activeCatIdx) {
        symbolGridState.scrollToItem(0)
        runCatching {
            categoryListState.animateScrollToItem((activeCatIdx - 2).coerceAtLeast(0))
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        val isNarrow = maxWidth < 310.dp
        val leftWeight = if (isNarrow) 0.17f else 0.16f
        val centerWeight = if (isNarrow) 0.69f else 0.70f

        Row(
            modifier = Modifier.fillMaxSize()
        ) {
            // 1. Left Readable Chinese Category Rail (`常用`, `中文`, `英文`, `数学`, `序号`, `箭头`, `单位`, `希腊`, `注音`, `颜文字`)
            LazyColumn(
                state = categoryListState,
                modifier = Modifier
                    .weight(leftWeight)
                    .fillMaxHeight()
                    .padding(horizontal = if (isNarrow) 2.dp else 3.dp, vertical = 3.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                itemsIndexed(NEXIME_SYMBOL_CATEGORIES) { idx, cat ->
                    val isSelected = idx == activeCatIdx
                    val tabTitle = stringResource(cat.shortTabTitleRes)
                    val categoryTitle = stringResource(cat.titleRes)
                    val contentTint = if (isSelected) colors.modifierActiveContent else colors.keyLabel
                    val tabFontSize = when {
                        isNarrow && tabTitle.length >= 3 -> 9.5.sp
                        isNarrow -> 10.5.sp
                        tabTitle.length >= 3 -> 10.5.sp
                        else -> 11.5.sp
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                contentDescription = categoryTitle
                                selected = isSelected
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                if (onSelectCategoryIndex != null) {
                                    onSelectCategoryIndex(idx)
                                } else {
                                    internalCatIdx = idx
                                }
                            }
                            .padding(horizontal = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tabTitle,
                            color = contentTint,
                            fontSize = tabFontSize,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                item(key = "latex_quick_jump") {
                    val latexLabel = stringResource(R.string.kb_tool_latex)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.pillKeyBg)
                            .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = latexLabel
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                            }
                            .padding(horizontal = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_math_2),
                            color = colors.candidateHighlightText,
                            fontSize = if (isNarrow) 10.5.sp else 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(colors.divider)
            )

            // 2. Center 5-Column (or 2-Column Kaomoji) Scrollable Symbol Grid
            val isKaomoji = activeCategory.columns <= 2
            val isKaomojiCategory = activeCategory.id == "kaomoji"
            val cellHeight = (bodyHeight / 4.25f).coerceIn(36.dp, 50.dp)

            LazyColumn(
                state = symbolGridState,
                modifier = Modifier
                    .weight(centerWeight)
                    .fillMaxHeight()
                    .padding(horizontal = 3.dp, vertical = 2.dp)
            ) {
                items(symbolRows) { rowSyms ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(cellHeight)
                    ) {
                        rowSyms.forEach { sym ->
                            val symCpCount = sym.codePointCount(0, sym.length)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(2.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(colors.letterKeyBg)
                                    .border(0.5.dp, colors.divider.copy(alpha = 0.5f), RoundedCornerShape(7.dp))
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        if (isKaomojiCategory) {
                                            callbacks.onCommitKaomoji(sym)
                                        } else {
                                            callbacks.onCommitSymbolText(sym)
                                        }
                                        if (!stayOpenLocked) {
                                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                                            if (
                                                state.layer == NeximeLayer.SYMBOL_1 ||
                                                state.layer == NeximeLayer.SYMBOL_2
                                            ) {
                                                callbacks.onSwitchLayer(NeximeLayer.PRIME)
                                            }
                                        }
                                    }
                                    .padding(horizontal = 2.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val fontSp = when {
                                    isKaomoji -> 12.5f
                                    symCpCount >= 3 -> 12.5f
                                    symCpCount == 2 -> 15f
                                    else -> 19f
                                }
                                Text(
                                    text = sym,
                                    color = colors.keyLabel,
                                    fontSize = fontSp.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                        if (rowSyms.size < activeCategory.columns) {
                            Spacer(
                                modifier = Modifier
                                    .weight((activeCategory.columns - rowSyms.size).toFloat())
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }

        Box(
            modifier = Modifier
                .width(0.5.dp)
                .fillMaxHeight()
                .background(colors.divider)
        )

        // 3. Right 14% Pure Icon Rail: Lock + Repeatable Backspace + Space + Back
        Column(
            modifier = Modifier
                .weight(0.14f)
                .fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Pure-icon Stay-open Lock toggle
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (stayOpenLocked) colors.modifierActiveBg.copy(alpha = 0.25f) else colors.modifierKeyBg
                    )
                    .border(
                        width = if (stayOpenLocked) 1.dp else 0.5.dp,
                        color = if (stayOpenLocked) colors.actionKeyBg else colors.divider,
                        shape = RoundedCornerShape(8.dp)
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = lockCd
                        selected = stayOpenLocked
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        val nextLocked = !stayOpenLocked
                        stayOpenLocked = nextLocked
                        writeSymbolsStayOpenLocked(context, nextLocked)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (stayOpenLocked) NeximeIcons.LockClosed else NeximeIcons.LockOpen,
                    contentDescription = null,
                    tint = if (stayOpenLocked) colors.candidateHighlightText else colors.keyLabel,
                    modifier = Modifier.size(18.dp)
                )
            }

            // Repeatable Backspace
            NeximeRepeatableActionSurface(
                slotKey = "full_symbols_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(8.dp),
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
                    tint = colors.keyLabel,
                    modifier = Modifier.size(19.dp)
                )
            }

            // Space key
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = spaceCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.SPACE)
                        callbacks.onSpaceTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.SpaceBar,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(19.dp)
                )
            }

            // Pure-icon Return Pill
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = backCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.ArrowBack,
                    contentDescription = null,
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.ClipboardBigBangOverlay(
    activeBigBang: ClipboardClipItem,
    bigBangClipState: MutableState<ClipboardClipItem?>,
    callbacks: NeximeKeyboardCallbacks
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    var bigBangClip by bigBangClipState
    val closeCd = stringResource(R.string.cd_panel_close)
    val bigBangPasteCd = stringResource(R.string.cd_big_bang_paste)
    val bigBangSelectAllCd = stringResource(R.string.cd_big_bang_select_all)
    val bigBangInvertCd = stringResource(R.string.cd_big_bang_invert)
            val tokens = remember(activeBigBang.id, activeBigBang.text) {
                ClipboardBigBangSegmenter.segment(activeBigBang.text)
            }
            var selectedIds by remember(activeBigBang.id) { mutableStateOf<List<Int>>(emptyList()) }
            var useSpaceSep by remember(activeBigBang.id) { mutableStateOf(false) }
            val joinedText = remember(tokens, selectedIds, useSpaceSep) {
                ClipboardBigBangSegmenter.joinSelected(
                    tokens = tokens,
                    selectedIds = selectedIds,
                    separator = if (useSpaceSep) " " else ""
                )
            }
            val selectedIdSet = remember(selectedIds) { selectedIds.toSet() }
            val hasSelection = joinedText.isNotEmpty()

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.composingPopupBg)
                    .border(0.8.dp, colors.actionKeyBg.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 7.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                // Live joined preview + action pills
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(7.dp))
                            .background(colors.letterKeyBg)
                            .border(0.5.dp, colors.divider, RoundedCornerShape(7.dp))
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = joinedText.ifEmpty { stringResource(R.string.keyboard_select_text_segments_below_to_paste_together) },
                            color = if (hasSelection) colors.keyLabel else colors.keyHintLabel,
                            fontSize = 11.5.sp,
                            fontWeight = if (hasSelection) FontWeight.Medium else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg.copy(alpha = if (hasSelection) 1f else 0.35f))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = bigBangPasteCd
                            }
                            .clickable(enabled = hasSelection) {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onCommitBigBangText(joinedText)
                                bigBangClip = null
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_paste_selection),
                            color = colors.actionKeyContent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = closeCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                bigBangClip = null
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.CloseX,
                            contentDescription = null,
                            tint = colors.pillKeyContent,
                            modifier = Modifier.size(13.5.dp)
                        )
                    }
                }

                // Controls strip: 全选 / 反选 / 空格 separator
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = bigBangSelectAllCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                selectedIds = if (selectedIds.size == tokens.size) {
                                    emptyList()
                                } else {
                                    tokens.map { it.id }
                                }
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (selectedIds.size == tokens.size && tokens.isNotEmpty()) stringResource(R.string.keyboard_clear) else stringResource(R.string.keyboard_select_all),
                            color = colors.keyLabel,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = bigBangInvertCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                selectedIds = tokens.filter { it.id !in selectedIdSet }.map { it.id }
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_invert_selection),
                            color = colors.keyLabel,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (useSpaceSep) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_insert_spaces_between_words)
                                selected = useSpaceSep
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                useSpaceSep = !useSpaceSep
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (useSpaceSep) stringResource(R.string.keyboard_spaces_on) else stringResource(R.string.keyboard_space),
                            color = if (useSpaceSep) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }

                // Wrapped selectable FlowRow of exploded tokens inside verticalScroll
                if (tokens.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_no_text_segments_to_select),
                            color = colors.keyHintLabel,
                            fontSize = 11.5.sp
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            tokens.forEach { token ->
                                val isChosen = token.id in selectedIdSet
                                val isEntity = token.kind != BigBangTokenKind.WORD
                                val chipBg = when {
                                    isChosen -> colors.actionKeyBg
                                    isEntity -> colors.modifierActiveBg.copy(alpha = 0.2f)
                                    else -> colors.letterKeyBg
                                }
                                val chipFg = when {
                                    isChosen -> colors.actionKeyContent
                                    isEntity -> colors.candidateHighlightText
                                    else -> colors.keyLabel
                                }
                                val chipBorder = when {
                                    isChosen -> colors.actionKeyBg
                                    isEntity -> colors.candidateHighlightText.copy(alpha = 0.65f)
                                    else -> colors.divider.copy(alpha = 0.7f)
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(chipBg)
                                        .border(if (isEntity || isChosen) 1.dp else 0.5.dp, chipBorder, RoundedCornerShape(8.dp))
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = token.text
                                            selected = isChosen
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            selectedIds = if (isChosen) {
                                                selectedIds.filterNot { it == token.id }
                                            } else {
                                                selectedIds + token.id
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = token.text,
                                        color = chipFg,
                                        fontSize = 12.sp,
                                        fontWeight = if (isChosen || isEntity) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
}

@Composable
internal fun ColumnScope.ClipboardExpandedPreviewCard(
    previewClip: ClipboardClipItem,
    bigBangClipState: MutableState<ClipboardClipItem?>,
    expandedPreviewClipState: MutableState<ClipboardClipItem?>,
    callbacks: NeximeKeyboardCallbacks
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    var bigBangClip by bigBangClipState
    var expandedPreviewClip by expandedPreviewClipState
    val closeCd = stringResource(R.string.cd_panel_close)
    val clipBigBangCd = stringResource(R.string.cd_clip_big_bang)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.composingPopupBg)
                    .border(0.8.dp, colors.divider, RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = pluralStringResource(R.plurals.keyboard_full_text_characters, previewClip.text.length, previewClip.text.length),
                        color = colors.keyHintLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.weight(1f)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = clipBigBangCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                bigBangClip = previewClip
                                expandedPreviewClip = null
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.BigBang,
                            contentDescription = null,
                            tint = colors.candidateHighlightText,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(R.string.keyboard_split_text),
                            color = colors.pillKeyContent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_paste_full_text)
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onCommitClipboardClip(previewClip)
                                expandedPreviewClip = null
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_paste_full_text),
                            color = colors.actionKeyContent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = closeCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                expandedPreviewClip = null
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.CloseX,
                            contentDescription = null,
                            tint = colors.headerIcon,
                            modifier = Modifier.size(13.5.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.letterKeyBg)
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp)
                ) {
                    Text(
                        text = previewClip.text,
                        color = colors.keyLabel,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                }
            }
}
