package dev.nexime.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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

internal data class SymbolCategorySpec(
    val id: String,
    val title: String,
    val shortTabTitle: String,
    val columns: Int,
    val symbols: List<String>
)

internal val GBOARD_SYMBOL_CATEGORIES: List<SymbolCategorySpec> = listOf(
    SymbolCategorySpec(
        id = "common",
        title = "常用",
        shortTabTitle = "常用",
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
        title = "中文标点",
        shortTabTitle = "中文",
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
        title = "英文半角",
        shortTabTitle = "英文",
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
        title = "数学科学",
        shortTabTitle = "数学",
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
        title = "序号分数",
        shortTabTitle = "序号",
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
        title = "箭头几何",
        shortTabTitle = "箭头",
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
        title = "单位货币",
        shortTabTitle = "单位",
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
        title = "希腊俄文",
        shortTabTitle = "希腊",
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
        title = "注音制表",
        shortTabTitle = "注音",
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
        title = "颜文字",
        shortTabTitle = "颜文字",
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

internal val DEFAULT_GBOARD_TOOLBAR_ORDER: List<String> = listOf(
    "clipboard",
    "full_symbols",
    "text_edit",
    "resize",
    "settings"
)

internal val ALL_GBOARD_TOOLBAR_TOOLS: List<String> = listOf(
    "clipboard",
    "full_symbols",
    "text_edit",
    "resize",
    "emoji",
    "one_handed",
    "theme",
    "settings"
)

private val PRESET_QUICK_PHRASES: List<String> = listOf(
    "收到，谢谢！",
    "好的，没问题",
    "稍等，马上处理",
    "方便发一下吗？",
    "@gmail.com",
    "@qq.com",
    "@163.com",
    "https://"
)

internal data class ToolbarToolVisual(
    val id: String,
    val title: String,
    val icon: ImageVector,
    val isActive: Boolean,
    val showDotBadge: Boolean = false
)

internal fun resolveToolbarToolVisual(
    toolId: String,
    state: GboardUiState
): ToolbarToolVisual? {
    return when (toolId) {
        "clipboard" -> ToolbarToolVisual(
            id = "clipboard",
            title = "剪贴板",
            icon = GboardIcons.Clipboard,
            isActive = state.overlayPanel == GboardOverlayPanel.CLIPBOARD,
            showDotBadge = state.clipboardItems.isNotEmpty()
        )
        "full_symbols" -> ToolbarToolVisual(
            id = "full_symbols",
            title = "符号大全",
            icon = GboardIcons.SymbolsOmega,
            isActive = state.overlayPanel == GboardOverlayPanel.FULL_SYMBOLS
        )
        "text_edit" -> ToolbarToolVisual(
            id = "text_edit",
            title = "光标编辑",
            icon = GboardIcons.CursorEdit,
            isActive = state.overlayPanel == GboardOverlayPanel.TEXT_EDIT
        )
        "resize" -> ToolbarToolVisual(
            id = "resize",
            title = "位置尺寸",
            icon = GboardIcons.MoveFourWay,
            isActive = state.overlayPanel == GboardOverlayPanel.RESIZE
        )
        "emoji" -> ToolbarToolVisual(
            id = "emoji",
            title = "Emoji颜字",
            icon = GboardIcons.EmojiSmile,
            isActive = state.overlayPanel == GboardOverlayPanel.EMOJI_KAOMOJI
        )
        "one_handed" -> ToolbarToolVisual(
            id = "one_handed",
            title = "单手模式",
            icon = GboardIcons.OneHanded,
            isActive = state.oneHandedMode != "off"
        )
        "theme" -> ToolbarToolVisual(
            id = "theme",
            title = "主题外观",
            icon = GboardIcons.ThemePalette,
            isActive = false
        )
        "settings" -> ToolbarToolVisual(
            id = "settings",
            title = "设置",
            icon = GboardIcons.SettingsGear,
            isActive = false
        )
        "quick_schemas" -> ToolbarToolVisual(
            id = "quick_schemas",
            title = "输入方案",
            icon = GboardIcons.Globe,
            isActive = state.overlayPanel == GboardOverlayPanel.QUICK_SCHEMAS
        )
        else -> null
    }
}

internal fun executeToolbarToolClick(
    toolId: String,
    state: GboardUiState,
    callbacks: GboardKeyboardCallbacks
) {
    callbacks.onKeyPressHaptic()
    when (toolId) {
        "clipboard" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.CLIPBOARD) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.CLIPBOARD
            }
        )
        "full_symbols" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.FULL_SYMBOLS) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.FULL_SYMBOLS
            }
        )
        "text_edit" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.TEXT_EDIT) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.TEXT_EDIT
            }
        )
        "resize" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.RESIZE) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.RESIZE
            }
        )
        "emoji" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.EMOJI_KAOMOJI) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.EMOJI_KAOMOJI
            }
        )
        "one_handed" -> {
            val nextMode = when (state.oneHandedMode) {
                "off" -> "right"
                "right" -> "left"
                else -> "off"
            }
            callbacks.onSetOneHandedMode(nextMode)
        }
        "theme" -> callbacks.onCycleThemeMode()
        "settings" -> callbacks.onOpenSettings()
        "quick_schemas" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == GboardOverlayPanel.QUICK_SCHEMAS) {
                GboardOverlayPanel.NONE
            } else {
                GboardOverlayPanel.QUICK_SCHEMAS
            }
        )
    }
}

internal fun resolveFullToolbarOrder(rawOrder: List<String>): List<String> {
    val result = ArrayList<String>(ALL_GBOARD_TOOLBAR_TOOLS.size)
    val seen = HashSet<String>()
    for (id in rawOrder) {
        val clean = id.trim()
        if (clean in ALL_GBOARD_TOOLBAR_TOOLS && seen.add(clean)) {
            result.add(clean)
        }
    }
    for (fallback in ALL_GBOARD_TOOLBAR_TOOLS) {
        if (seen.add(fallback)) {
            result.add(fallback)
        }
    }
    return result
}

private const val MAX_CLIPBOARD_TEXT_LENGTH = 2000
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

private fun truncateSafeClipboardText(text: String, maxChars: Int = MAX_CLIPBOARD_TEXT_LENGTH): String {
    if (text.length <= maxChars) return text
    if (maxChars <= 0) return ""
    val cut = if (Character.isHighSurrogate(text[maxChars - 1])) maxChars - 1 else maxChars
    return if (cut <= 0) "" else text.substring(0, cut).trimEnd()
}

private val clipboardThumbCache = object : LruCache<String, ImageBitmap>(28) {}

@Composable
internal fun rememberClipboardThumbnail(imagePath: String?, targetPx: Int = 220): ImageBitmap? {
    if (imagePath.isNullOrEmpty()) return null
    val cacheKey = "$imagePath@$targetPx"
    var bitmap by remember(cacheKey) {
        mutableStateOf(synchronized(clipboardThumbCache) { clipboardThumbCache.get(cacheKey) })
    }
    LaunchedEffect(cacheKey) {
        if (bitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val f = java.io.File(imagePath)
                if (!f.exists() || !f.isFile || f.length() <= 0L) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(imagePath, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0) return@runCatching null
                var sample = 1
                while ((w / sample) > targetPx * 2 && (h / sample) > targetPx * 2) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(imagePath, opts)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            synchronized(clipboardThumbCache) {
                clipboardThumbCache.put(cacheKey, decoded)
            }
            bitmap = decoded
        }
    }
    return bitmap
}

internal fun resolveVisibleToolbarSlots(rawOrder: List<String>, maxCount: Int = 5): List<String> {
    return resolveFullToolbarOrder(rawOrder).take(maxCount.coerceAtLeast(0))
}

private fun readSystemClipboardPlainText(context: Context): String? {
    val cm = runCatching {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }.getOrNull() ?: return null
    if (!runCatching { cm.hasPrimaryClip() }.getOrDefault(false)) return null

    val preDesc = runCatching { cm.primaryClipDescription }.getOrNull()
    if (preDesc != null) {
        val preSensitive = runCatching {
            val ex = preDesc.extras
            if (ex == null) {
                false
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ex.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                ex.getBoolean("android.content.extra.IS_SENSITIVE", false)
            }
        }.getOrDefault(false)
        if (preSensitive) return null
    }

    val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
    if (clip.itemCount <= 0) return null

    val postSensitive = runCatching {
        val ex = clip.description?.extras
        if (ex == null) {
            false
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ex.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
        } else {
            ex.getBoolean("android.content.extra.IS_SENSITIVE", false)
        }
    }.getOrDefault(false)
    if (postSensitive) return null

    for (i in 0 until clip.itemCount) {
        val item = runCatching { clip.getItemAt(i) }.getOrNull() ?: continue
        val rawText = runCatching {
            item.text?.toString()
                ?: item.htmlText?.let { html ->
                    Html.fromHtml(html.take(16_384), Html.FROM_HTML_MODE_COMPACT).toString()
                }
                ?: if (item.uri == null) item.coerceToText(context)?.toString() else null
        }.getOrNull()
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            return truncateSafeClipboardText(trimmed, MAX_CLIPBOARD_TEXT_LENGTH)
                .takeIf { it.isNotEmpty() }
        }
    }
    return null
}

/**
 * Reusable zero-latency press-and-hold repeatable action surface (used for D-Pad arrows & Backspace).
 */
@Composable
internal fun GboardRepeatableActionSurface(
    slotKey: String,
    normalBg: Color,
    pressedBg: Color,
    shape: RoundedCornerShape = RoundedCornerShape(8.dp),
    borderWidth: Dp = 0.dp,
    borderColor: Color = Color.Transparent,
    initialDelayMs: Long = 360L,
    repeatIntervalMs: Long = 52L,
    onFire: () -> Unit,
    onDownHaptic: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val currentOnFire = rememberUpdatedState(onFire)
    val currentOnHaptic = rememberUpdatedState(onDownHaptic)
    val currentInitialDelayMs = rememberUpdatedState(initialDelayMs)
    val currentRepeatIntervalMs = rememberUpdatedState(repeatIntervalMs)
    var pressed by remember(slotKey) { mutableStateOf(false) }

    DisposableEffect(slotKey) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(if (pressed) pressedBg else normalBg)
            .then(
                if (borderWidth > 0.dp) {
                    Modifier.border(borderWidth, borderColor, shape)
                } else {
                    Modifier
                }
            )
            .pointerInput(slotKey) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        var repeatJob: Job? = null
                        try {
                            currentOnHaptic.value()
                            currentOnFire.value()
                            repeatJob = launch {
                                delay(currentInitialDelayMs.value.coerceAtLeast(16L))
                                while (isActive && pressed) {
                                    currentOnFire.value()
                                    delay(currentRepeatIntervalMs.value.coerceAtLeast(16L))
                                }
                            }
                            val up = waitForUpOrCancellation()
                            up?.consume()
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

/**
 * Gboard `⊞` Feature Toolbox & Toolbar-Icon Reorder Panel (`GboardOverlayPanel.TOOLBOX`):
 * - 4x2 Gboard Material 3 tile grid (`剪贴板`, `光标编辑`, `位置与尺寸(换位)`, `符号大全`,
 *   `Emoji/颜文字`, `输入方案`, `单手模式`, `设置`).
 * - Top-right `⇄ 工具换位` toggle mode where tapping `◀` / `▶` or tapping any two tiles swaps
 *   positions in `state.toolbarOrder` via `callbacks.onUpdateToolbarOrder(...)`.
 */
@Composable
fun GboardToolboxPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    var reorderMode by remember { mutableStateOf(false) }
    var selectedSwapIndex by remember { mutableIntStateOf(-1) }

    val fullOrder = remember(state.toolbarOrder) {
        resolveFullToolbarOrder(state.toolbarOrder)
    }

    LaunchedEffect(fullOrder) {
        selectedSwapIndex = -1
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // Header Row: Title + [默认] + [⇄ 工具换位 / ✓ 完成] + [收起]
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(27.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (reorderMode) GboardIcons.SwapHoriz else GboardIcons.AppsGrid,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = if (reorderMode) {
                    "工具换位 · 前5项显示顶栏"
                } else {
                    "功能面板"
                },
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            if (reorderMode) {
                Box(
                    modifier = Modifier
                        .height(25.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            selectedSwapIndex = -1
                            callbacks.onUpdateToolbarOrder(
                                resolveFullToolbarOrder(DEFAULT_GBOARD_TOOLBAR_ORDER)
                            )
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "默认",
                        color = colors.keyHintLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            Row(
                modifier = Modifier
                    .height(25.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (reorderMode) colors.actionKeyBg else colors.modifierKeyBg)
                    .border(
                        width = 0.7.dp,
                        color = if (reorderMode) colors.actionKeyBg else colors.divider,
                        shape = RoundedCornerShape(50)
                    )
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        selectedSwapIndex = -1
                        reorderMode = !reorderMode
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = GboardIcons.SwapHoriz,
                    contentDescription = null,
                    tint = if (reorderMode) colors.actionKeyContent else colors.candidateHighlightText,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (reorderMode) "✓ 完成" else "工具换位",
                    color = if (reorderMode) colors.actionKeyContent else colors.keyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            Box(
                modifier = Modifier
                    .height(25.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    }
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "收起",
                    color = colors.pillKeyContent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        if (!reorderMode) {
            // Standard 4x2 Gboard Feature Grid
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ToolboxFeatureTile(
                        icon = GboardIcons.Clipboard,
                        title = "剪贴板",
                        subtitle = if (state.clipboardItems.isNotEmpty()) {
                            "${state.clipboardItems.size} 条记录"
                        } else {
                            "常用语/粘贴"
                        },
                        highlighted = false,
                        badgeDot = state.clipboardItems.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.CLIPBOARD)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.CursorEdit,
                        title = "光标编辑",
                        subtitle = "选词/复制粘贴",
                        highlighted = state.selectionLockActive,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.TEXT_EDIT)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.MoveFourWay,
                        title = "位置与尺寸",
                        subtitle = "换位/宽${state.keyboardWidthPercent}%",
                        highlighted = state.keyboardWidthPercent < 100 || state.keyboardOffsetXDp != 0,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.RESIZE)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.SymbolsOmega,
                        title = "符号大全",
                        subtitle = "10类 · 500+",
                        highlighted = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.FULL_SYMBOLS)
                        }
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ToolboxFeatureTile(
                        icon = GboardIcons.EmojiSmile,
                        title = "Emoji/颜文字",
                        subtitle = "表情与ACG",
                        highlighted = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.EMOJI_KAOMOJI)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.Globe,
                        title = "输入方案",
                        subtitle = if (state.englishMode) "English" else state.schema.shortName,
                        highlighted = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.QUICK_SCHEMAS)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.OneHanded,
                        title = "单手模式",
                        subtitle = when (state.oneHandedMode) {
                            "left" -> "已靠左"
                            "right" -> "已靠右"
                            else -> "全宽标准"
                        },
                        highlighted = state.oneHandedMode != "off",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            val next = when (state.oneHandedMode) {
                                "off" -> "right"
                                "right" -> "left"
                                else -> "off"
                            }
                            callbacks.onSetOneHandedMode(next)
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                        }
                    )
                    ToolboxFeatureTile(
                        icon = GboardIcons.SettingsGear,
                        title = "设置",
                        subtitle = "词库与模型",
                        highlighted = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                            callbacks.onOpenSettings()
                        }
                    )
                }
            }
        } else {
            // Reorder Mode: 4x2 grid of all 8 toolbar tools with ◀ / ▶ buttons + 2-tap swap
            val rows = remember(fullOrder) { fullOrder.chunked(4) }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                rows.forEachIndexed { rowIdx, rowTools ->
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowTools.forEachIndexed { colIdx, toolId ->
                            val globalIdx = rowIdx * 4 + colIdx
                            val inTopFive = globalIdx < 5
                            val isSelected = selectedSwapIndex == globalIdx
                            val visual = resolveToolbarToolVisual(toolId, state)

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        when {
                                            isSelected -> colors.modifierActiveBg.copy(alpha = 0.25f)
                                            inTopFive -> colors.letterKeyBg
                                            else -> colors.modifierKeyBg.copy(alpha = 0.72f)
                                        }
                                    )
                                    .border(
                                        width = when {
                                            isSelected -> 1.6.dp
                                            inTopFive -> 1.dp
                                            else -> 0.5.dp
                                        },
                                        color = when {
                                            isSelected -> colors.actionKeyBg
                                            inTopFive -> colors.candidateHighlightText.copy(alpha = 0.6f)
                                            else -> colors.divider
                                        },
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable {
                                        if (globalIdx !in fullOrder.indices) return@clickable
                                        callbacks.onKeyPressHaptic()
                                        if (selectedSwapIndex < 0) {
                                            selectedSwapIndex = globalIdx
                                        } else if (selectedSwapIndex == globalIdx) {
                                            selectedSwapIndex = -1
                                        } else {
                                            val mutable = fullOrder.toMutableList()
                                            if (selectedSwapIndex in mutable.indices && globalIdx in mutable.indices) {
                                                val tmp = mutable[selectedSwapIndex]
                                                mutable[selectedSwapIndex] = mutable[globalIdx]
                                                mutable[globalIdx] = tmp
                                                selectedSwapIndex = -1
                                                callbacks.onUpdateToolbarOrder(mutable)
                                            } else {
                                                selectedSwapIndex = globalIdx
                                            }
                                        }
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (inTopFive) "顶栏 #${globalIdx + 1}" else "备选",
                                    color = if (inTopFive) colors.candidateHighlightText else colors.keyHintLabel,
                                    fontSize = 9.5.sp,
                                    lineHeight = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )

                                if (visual != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = visual.icon,
                                            contentDescription = visual.title,
                                            tint = colors.keyLabel,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text(
                                            text = visual.title,
                                            color = colors.keyLabel,
                                            fontSize = 11.sp,
                                            lineHeight = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(20.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val canLeft = globalIdx > 0
                                    val canRight = globalIdx < fullOrder.lastIndex
                                    val indication = LocalIndication.current
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(colors.pillKeyBg.copy(alpha = if (canLeft) 0.85f else 0.3f))
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = if (canLeft) indication else null
                                            ) {
                                                if (canLeft && globalIdx in 1..fullOrder.lastIndex) {
                                                    callbacks.onKeyPressHaptic()
                                                    val mutable = fullOrder.toMutableList()
                                                    val tmp = mutable[globalIdx - 1]
                                                    mutable[globalIdx - 1] = mutable[globalIdx]
                                                    mutable[globalIdx] = tmp
                                                    selectedSwapIndex = -1
                                                    callbacks.onUpdateToolbarOrder(mutable)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "◀",
                                            color = colors.pillKeyContent.copy(alpha = if (canLeft) 1f else 0.35f),
                                            fontSize = 10.sp,
                                            lineHeight = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(colors.pillKeyBg.copy(alpha = if (canRight) 0.85f else 0.3f))
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = if (canRight) indication else null
                                            ) {
                                                if (canRight && globalIdx >= 0 && globalIdx + 1 <= fullOrder.lastIndex) {
                                                    callbacks.onKeyPressHaptic()
                                                    val mutable = fullOrder.toMutableList()
                                                    val tmp = mutable[globalIdx + 1]
                                                    mutable[globalIdx + 1] = mutable[globalIdx]
                                                    mutable[globalIdx] = tmp
                                                    selectedSwapIndex = -1
                                                    callbacks.onUpdateToolbarOrder(mutable)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "▶",
                                            color = colors.pillKeyContent.copy(alpha = if (canRight) 1f else 0.35f),
                                            fontSize = 10.sp,
                                            lineHeight = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                        if (rowTools.size < 4) {
                            Spacer(
                                modifier = Modifier
                                    .weight((4 - rowTools.size).toFloat())
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolboxFeatureTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    highlighted: Boolean,
    badgeDot: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    val bg = if (highlighted) colors.modifierActiveBg.copy(alpha = 0.22f) else colors.letterKeyBg
    val borderCol = if (highlighted) colors.actionKeyBg else colors.divider.copy(alpha = 0.65f)

    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(if (highlighted) 1.1.dp else 0.6.dp, borderCol, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(
                            if (highlighted) colors.actionKeyBg else colors.modifierKeyBg
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = if (highlighted) colors.actionKeyContent else colors.keyLabel,
                        modifier = Modifier.size(16.5.dp)
                    )
                }
                if (badgeDot) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(colors.actionKeyBg)
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = title,
                color = colors.keyLabel,
                fontSize = 11.5.sp,
                lineHeight = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                color = if (highlighted) colors.candidateHighlightText else colors.keyHintLabel,
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Gboard 3-Column Cursor Movement & Text Selection Panel (`GboardOverlayPanel.TEXT_EDIT`):
 * - Left Column (`24%`): `全选`, `复制`, `剪切`, `粘贴`
 * - Center D-Pad (`52%`): repeatable `↑`, `↓`, `←`, `→`, center `选择` (`selectionLockActive` toggle),
 *   `|< 行首` (`KEYCODE_MOVE_HOME`), `行尾 >|` (`KEYCODE_MOVE_END`), plus quick `剪贴板` & `空格`
 * - Right Column (`24%`): repeatable `⌫`, `↵`, and `返回键盘`
 */
@Composable
fun GboardTextEditPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val currentSelectionLockActive = rememberUpdatedState(state.selectionLockActive)
    var clearedSelectionInHold by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // 1. Left Column (24%): 全选 / 复制 / 剪切 / 粘贴
        Column(
            modifier = Modifier
                .weight(0.24f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            TextEditActionButton(
                label = "全选",
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onTextContextAction("select_all")
                }
            )
            TextEditActionButton(
                label = "复制",
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onTextContextAction("copy")
                }
            )
            TextEditActionButton(
                label = "剪切",
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onTextContextAction("cut")
                }
            )
            TextEditActionButton(
                label = "粘贴",
                accented = true,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyPressHaptic()
                    callbacks.onTextContextAction("paste")
                }
            )
        }

        // 2. Center D-Pad Column (52%): 3x3 Cross/Grid
        Column(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.modifierKeyBg.copy(alpha = 0.55f))
                .border(0.7.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Row 1: |< 行首 | ↑ | 行尾 >|
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                DpadCornerButton(
                    label = "|< 行首",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onCursorDpad(KeyEvent.KEYCODE_MOVE_HOME)
                    }
                )
                GboardRepeatableActionSurface(
                    slotKey = "dpad_up",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    onDownHaptic = { callbacks.onKeyPressHaptic() },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_UP) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = GboardIcons.DpadUp,
                        contentDescription = "Cursor up",
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
                DpadCornerButton(
                    label = "行尾 >|",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onCursorDpad(KeyEvent.KEYCODE_MOVE_END)
                    }
                )
            }

            // Row 2: ← | 选择 (selectionLockActive) | →
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                GboardRepeatableActionSurface(
                    slotKey = "dpad_left",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    onDownHaptic = { callbacks.onKeyPressHaptic() },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_LEFT) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = GboardIcons.DpadLeft,
                        contentDescription = "Cursor left",
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }

                // Center Selection Lock Toggle
                val selActive = state.selectionLockActive
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(if (selActive) colors.actionKeyBg else colors.pillKeyBg)
                        .border(
                            width = if (selActive) 1.2.dp else 0.7.dp,
                            color = if (selActive) colors.actionKeyBg else colors.divider,
                            shape = RoundedCornerShape(50)
                        )
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onToggleSelectionLock()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (selActive) "选择中" else "选择",
                        color = if (selActive) colors.actionKeyContent else colors.pillKeyContent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }

                GboardRepeatableActionSurface(
                    slotKey = "dpad_right",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    onDownHaptic = { callbacks.onKeyPressHaptic() },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_RIGHT) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = GboardIcons.DpadRight,
                        contentDescription = "Cursor right",
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }

            // Row 3: 剪贴板 | ↓ | ␣ 空格
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                DpadCornerButton(
                    label = "剪贴板",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.CLIPBOARD)
                    }
                )
                GboardRepeatableActionSurface(
                    slotKey = "dpad_down",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    onDownHaptic = { callbacks.onKeyPressHaptic() },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_DOWN) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = GboardIcons.DpadDown,
                        contentDescription = "Cursor down",
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
                DpadCornerButton(
                    label = "空格",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyPressHaptic()
                        if (currentSelectionLockActive.value) {
                            callbacks.onToggleSelectionLock()
                        }
                        callbacks.onSpaceTap()
                    }
                )
            }
        }

        // 3. Right Column (24%): Repeatable ⌫ / ↵ / 返回键盘
        Column(
            modifier = Modifier
                .weight(0.24f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            GboardRepeatableActionSurface(
                slotKey = "text_edit_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(10.dp),
                borderWidth = 0.6.dp,
                borderColor = colors.divider,
                onDownHaptic = {
                    clearedSelectionInHold = false
                    callbacks.onKeyPressHaptic()
                },
                onFire = {
                    if (currentSelectionLockActive.value && !clearedSelectionInHold) {
                        clearedSelectionInHold = true
                        callbacks.onToggleSelectionLock()
                    }
                    callbacks.onBackspaceTap()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Icon(
                    imageVector = GboardIcons.Backspace,
                    contentDescription = "Backspace",
                    tint = colors.keyLabel,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.modifierKeyBg)
                    .border(0.6.dp, colors.divider, RoundedCornerShape(10.dp))
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        if (currentSelectionLockActive.value) {
                            callbacks.onToggleSelectionLock()
                        }
                        callbacks.onEnterTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.EnterReturn,
                    contentDescription = "Enter",
                    tint = colors.keyLabel,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "返回键盘",
                    color = colors.actionKeyContent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun TextEditActionButton(
    label: String,
    accented: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (accented) colors.pillKeyBg else colors.letterKeyBg)
            .border(
                width = 0.6.dp,
                color = if (accented) colors.candidateHighlightText.copy(alpha = 0.5f) else colors.divider,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (accented) colors.candidateHighlightText else colors.keyLabel,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun DpadCornerButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalGboardColors.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.modifierKeyBg)
            .border(0.6.dp, colors.divider.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = colors.keyHintLabel,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Upgraded Always-Reachable Clipboard & Pinned Phrases Panel (`GboardOverlayPanel.CLIPBOARD`):
 * - Top bar: `剪贴板 (N)` + `粘贴` (`onTextContextAction("paste")`) + `清空` + `返回`
 * - Inline `+ 添加常用短语` drawer & 1-tap preset / system-clipboard phrase pinner (`onAddPinnedClip`)
 * - 2-column scrollable clip cards with 1-tap commit, `📌` pin toggle, and `🗑` delete
 */
@Composable
fun GboardClipboardPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val context = LocalContext.current
    var showInlineAdder by remember { mutableStateOf(false) }
    var phraseDraft by remember { mutableStateOf("") }

    val hasUnpinned = remember(state.clipboardItems) {
        state.clipboardItems.any { !it.pinned }
    }
    val clipRows = remember(state.clipboardItems) {
        state.clipboardItems.chunked(2)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 1. Top Bar (compact labels so `返回` never clips even at 72% keyboard width)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = GboardIcons.Clipboard,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = "剪贴板 (${state.clipboardItems.size})",
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            // Direct 1-tap System Paste via InputConnection.performContextMenuAction(paste)
            Row(
                modifier = Modifier
                    .height(25.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onTextContextAction("paste")
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = GboardIcons.PasteAction,
                    contentDescription = "粘贴系统剪贴板",
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "粘贴",
                    color = colors.actionKeyContent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            if (hasUnpinned) {
                Box(
                    modifier = Modifier
                        .height(25.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onClearUnpinnedClips()
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "清空",
                        color = colors.keyHintLabel,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            Box(
                modifier = Modifier
                    .height(25.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    }
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "返回",
                    color = colors.pillKeyContent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        // 2. Inline `+ 添加常用短语` Strip / Composer
        if (!showInlineAdder) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                        .border(0.8.dp, colors.actionKeyBg, RoundedCornerShape(50))
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            phraseDraft = readSystemClipboardPlainText(context).orEmpty()
                            showInlineAdder = true
                        }
                        .padding(horizontal = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+ 添加常用短语",
                        color = colors.candidateHighlightText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onAddPinnedClip("__PIN_SYSTEM_CLIP__")
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+ 收藏系统剪贴板",
                        color = colors.keyLabel,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }

                if (!AndroidClipboardStore.hasMediaReadPermission(context)) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierKeyBg)
                            .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                runCatching {
                                    val intent = Intent(context, SettingsActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        putExtra("request_screenshot_permission", true)
                                    }
                                    context.startActivity(intent)
                                }
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "📸 开启截屏自动感知",
                            color = colors.candidateHighlightText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }

                PRESET_QUICK_PHRASES.forEach { preset ->
                    val alreadyPinned = state.clipboardItems.any { it.text == preset && it.pinned }
                    if (!alreadyPinned) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.letterKeyBg)
                                .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    callbacks.onAddPinnedClip(preset)
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "+ $preset",
                                color = colors.keyHintLabel,
                                fontSize = 10.5.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        } else {
            // Expanded Inline Phrase Builder (IME-safe without stealing target EditText focus)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.composingPopupBg)
                    .border(0.8.dp, colors.actionKeyBg.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 7.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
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
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.letterKeyBg)
                            .border(0.5.dp, colors.divider, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = phraseDraft.ifEmpty { "点选下方模板或读取剪贴板存为置顶短语..." },
                            color = if (phraseDraft.isEmpty()) colors.keyHintLabel else colors.keyLabel,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierKeyBg)
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                val sysText = readSystemClipboardPlainText(context)
                                if (!sysText.isNullOrEmpty()) {
                                    phraseDraft = sysText
                                }
                            }
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "读剪贴板",
                            color = colors.keyLabel,
                            fontSize = 10.5.sp,
                            maxLines = 1
                        )
                    }

                    if (phraseDraft.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.modifierKeyBg)
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    phraseDraft = ""
                                }
                                .padding(horizontal = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "清空",
                                color = colors.keyHintLabel,
                                fontSize = 10.5.sp,
                                maxLines = 1
                            )
                        }
                    }

                    val trimmedDraft = phraseDraft.trim()
                    val canSave = trimmedDraft.isNotEmpty() && trimmedDraft.length <= MAX_CLIPBOARD_TEXT_LENGTH
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg.copy(alpha = if (canSave) 1f else 0.4f))
                            .clickable(enabled = canSave) {
                                callbacks.onKeyPressHaptic()
                                val safeClip = truncateSafeClipboardText(trimmedDraft, MAX_CLIPBOARD_TEXT_LENGTH)
                                if (safeClip.isNotEmpty()) {
                                    callbacks.onAddPinnedClip(safeClip)
                                }
                                phraseDraft = ""
                                showInlineAdder = false
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "保存置顶",
                            color = colors.actionKeyContent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                phraseDraft = ""
                                showInlineAdder = false
                            }
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "×",
                            color = colors.pillKeyContent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    PRESET_QUICK_PHRASES.forEach { snippet ->
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.modifierKeyBg)
                                .clickable {
                                    callbacks.onKeyPressHaptic()
                                    val combined = if (phraseDraft.isEmpty()) {
                                        snippet
                                    } else {
                                        "$phraseDraft$snippet"
                                    }
                                    phraseDraft = truncateSafeClipboardText(combined, MAX_CLIPBOARD_TEXT_LENGTH)
                                }
                                .padding(horizontal = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = snippet,
                                color = colors.keyLabel,
                                fontSize = 10.5.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // 3. Clip History Grid or Clear Empty-State Guide
        if (state.clipboardItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = GboardIcons.Clipboard,
                        contentDescription = null,
                        tint = colors.keyHintLabel.copy(alpha = 0.55f),
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "复制文字、图片或截屏后打开键盘即自动收录 · 点击上方「粘贴」可直接插入截图与文字",
                        color = colors.keyHintLabel,
                        fontSize = 11.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(clipRows) { rowPair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowPair.forEach { clip ->
                            ClipboardGridCard(
                                clip = clip,
                                callbacks = callbacks,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (rowPair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipboardGridCard(
    clip: ClipboardClipItem,
    callbacks: GboardKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val thumb = if (clip.isImage) rememberClipboardThumbnail(clip.imagePath, targetPx = 240) else null

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.letterKeyBg)
            .border(
                width = if (clip.pinned) 1.dp else 0.5.dp,
                color = if (clip.pinned) {
                    colors.candidateHighlightText.copy(alpha = 0.7f)
                } else {
                    colors.divider.copy(alpha = 0.65f)
                },
                shape = RoundedCornerShape(10.dp)
            )
            .clickable {
                callbacks.onKeyPressHaptic()
                callbacks.onCommitClipboardClip(clip)
            }
            .padding(start = if (clip.isImage) 5.dp else 8.dp, end = 3.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (clip.isImage) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(colors.modifierKeyBg),
                contentAlignment = Alignment.Center
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = clip.text,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = "🖼 ${clip.text.ifEmpty { "图片" }}",
                        color = colors.keyHintLabel,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val badgeText = when {
                    clip.mimeType == "image/gif" -> "GIF"
                    clip.text.contains("截图") || clip.text.contains("截屏") -> "截图"
                    else -> "图片"
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.58f))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = badgeText,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        } else {
            Text(
                text = clip.text.replace(Regex("\\s+"), " ").trim(),
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                lineHeight = 15.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.width(2.dp))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (clip.pinned) colors.modifierActiveBg.copy(alpha = 0.24f) else Color.Transparent
                    )
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onTogglePinClipboardClip(clip.id)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.Pin,
                    contentDescription = "Pin clip",
                    tint = if (clip.pinned) colors.candidateHighlightText else colors.headerIcon,
                    modifier = Modifier.size(13.5.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onDeleteClipboardClip(clip.id)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.DeleteTrash,
                    contentDescription = "Delete clip",
                    tint = colors.headerIcon,
                    modifier = Modifier.size(13.5.dp)
                )
            }
        }
    }
}

/**
 * Complete 10-Category 500+ Symbol Browser (`GboardOverlayPanel.FULL_SYMBOLS`):
 * - Left scrollable `18%` category rail (10 categories)
 * - Center `67%` 5-column (or 2-column for Kaomoji) scrollable grid
 * - Right `15%` action rail with `🔒 锁定` stay-open toggle, repeatable `⌫`, `␣`, and `返回` pill
 */
@Composable
fun GboardFullSymbolsPanel(
    state: GboardUiState,
    bodyHeight: Dp,
    callbacks: GboardKeyboardCallbacks,
    selectedCategoryIndex: Int = 0,
    onSelectCategoryIndex: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalGboardColors.current
    val context = LocalContext.current
    var internalCatIdx by remember { mutableIntStateOf(0) }
    val activeCatIdx = if (onSelectCategoryIndex != null) {
        selectedCategoryIndex.coerceIn(0, GBOARD_SYMBOL_CATEGORIES.lastIndex)
    } else {
        internalCatIdx.coerceIn(0, GBOARD_SYMBOL_CATEGORIES.lastIndex)
    }

    var stayOpenLocked by remember {
        mutableStateOf(readSymbolsStayOpenLocked(context))
    }

    val activeCategory = GBOARD_SYMBOL_CATEGORIES[activeCatIdx]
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        // 1. Left 18% Scrollable Category Rail
        LazyColumn(
            state = categoryListState,
            modifier = Modifier
                .weight(0.18f)
                .fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            itemsIndexed(GBOARD_SYMBOL_CATEGORIES) { idx, cat ->
                val selected = idx == activeCatIdx
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) colors.modifierActiveBg else colors.modifierKeyBg)
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            if (onSelectCategoryIndex != null) {
                                onSelectCategoryIndex(idx)
                            } else {
                                internalCatIdx = idx
                            }
                        }
                        .padding(horizontal = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = cat.title,
                        color = if (selected) colors.modifierActiveContent else colors.keyLabel,
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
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

        // 2. Center 67% 5-Column (or 2-Column Kaomoji) Scrollable Symbol Grid
        val isKaomoji = activeCategory.columns <= 2
        val cellHeight = (bodyHeight / 4.25f).coerceIn(36.dp, 50.dp)

        LazyColumn(
            state = symbolGridState,
            modifier = Modifier
                .weight(0.67f)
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
                                    callbacks.onKeyPressHaptic()
                                    callbacks.onCommitSymbolText(sym)
                                    if (!stayOpenLocked) {
                                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                                        if (
                                            state.layer == GboardLayer.SYMBOL_1 ||
                                            state.layer == GboardLayer.SYMBOL_2
                                        ) {
                                            callbacks.onSwitchLayer(GboardLayer.PRIME)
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

        // 3. Right 15% Rail: 🔒 锁定 stay-open toggle + repeatable ⌫ + ␣ + 返回 pill
        Column(
            modifier = Modifier
                .weight(0.15f)
                .fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Stay-open Lock toggle
            Column(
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
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyPressHaptic()
                        val nextLocked = !stayOpenLocked
                        stayOpenLocked = nextLocked
                        writeSymbolsStayOpenLocked(context, nextLocked)
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (stayOpenLocked) GboardIcons.LockClosed else GboardIcons.LockOpen,
                    contentDescription = "Lock symbol panel open",
                    tint = if (stayOpenLocked) colors.candidateHighlightText else colors.keyLabel,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (stayOpenLocked) "锁定" else "单次",
                    color = if (stayOpenLocked) colors.candidateHighlightText else colors.keyHintLabel,
                    fontSize = 9.5.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

            // Repeatable Backspace
            GboardRepeatableActionSurface(
                slotKey = "full_symbols_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(8.dp),
                onDownHaptic = { callbacks.onKeyPressHaptic() },
                onFire = { callbacks.onBackspaceTap() },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Icon(
                    imageVector = GboardIcons.Backspace,
                    contentDescription = "Backspace",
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
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSpaceTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GboardIcons.SpaceBar,
                    contentDescription = "Space",
                    tint = colors.keyLabel,
                    modifier = Modifier.size(19.dp)
                )
            }

            // Return Pill
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .clickable {
                        callbacks.onKeyPressHaptic()
                        callbacks.onSetOverlayPanel(GboardOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "返回",
                    color = colors.actionKeyContent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}
