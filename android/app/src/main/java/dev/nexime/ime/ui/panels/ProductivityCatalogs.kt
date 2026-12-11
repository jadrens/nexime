package dev.nexime.ime

import java.text.BreakIterator
import java.util.Locale
import androidx.annotation.StringRes

enum class KaomojiCategory(val id: String, @StringRes val labelRes: Int) {
    RECENT("recent", R.string.keyboard_recent),
    HAPPY("happy", R.string.keyboard_happy),
    CUTE("cute", R.string.keyboard_cute),
    HELPLESS("helpless", R.string.keyboard_helpless),
    ANGRY("angry", R.string.keyboard_angry),
    CRY("cry", R.string.keyboard_crying),
    LOVE("love", R.string.keyboard_love),
    SHOCK("shock", R.string.keyboard_surprised),
    COOL("cool", R.string.keyboard_cool),
    ANIMAL("animal", R.string.keyboard_animals);

    companion object {
        fun fromId(raw: String?): KaomojiCategory =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: HAPPY
    }
}

/**
 * Curated authentic Kaomoji catalog (180 distinct entries across 9 emotion categories + default
 * popular set for [KaomojiCategory.RECENT]).
 */
object KaomojiCatalog {

    private val HAPPY_LIST: List<String> = listOf(
        "(≧▽≦)", "(*^▽^*)", "(o^▽^o)", "(⌒▽⌒)", "ヽ(✿ﾟ▽ﾟ)ノ",
        "(ﾉ>ω<)ﾉ", "(๑•̀ㅂ•́)و✧", "✧*｡٩(ˊᗜˋ*)و✧*｡", "(^▽^)", "(●'◡'●)",
        "(＾▽＾)", "o(*￣▽￣*)ブ", "(☆▽☆)", "ヽ(^o^)丿", "(´▽`ʃ♡ƪ)",
        "(✧∀✧)/", "(✿◠‿◠)", "٩(◕‿◕｡)۶", "(≧◡≦)", "╰(*°▽°*)╯"
    )

    private val CUTE_LIST: List<String> = listOf(
        "(｡･ω･｡)", "(•̀ω•́)✧", "(๑´ㅂ`๑)", "(●´ω｀●)", "(づ｡◕‿‿◕｡)づ",
        "(*/ω＼*)", "(๑• . •๑)", "(｡・ω・｡)", "(｡♥‿♥｡)", "(◕ᴗ◕✿)",
        "(｡>﹏<｡)", "(っ˘ω˘ς )", "(・ω<)", "(´• ω •`)", "(๑˃̵ᴗ˂̵)و",
        "(つ≧▽≦)つ", "(｡•̀ᴗ-)✧", "( ˘ ³˘)♥", "(｡･ө･｡)", "(*ฅ́˘ฅ̀*)♡"
    )

    private val HELPLESS_LIST: List<String> = listOf(
        "¯\\_(ツ)_/¯", "(╯_╰)", "(；一_一)", "(¬_¬)", "(ー_ー)!!",
        "(-_-;)", "(￣▽￣\")", "(´-ω-`)", "(￣ω￣;)", "(；￣Д￣)",
        "(・_・;)", "(´ー`)", "(-_-#)", "(￣ヘ￣)", "(；´д｀)ゞ",
        "╮(╯▽╰)╭", "(・-・*)", "┐(￣ヘ￣)┌", "(´・ω・`)", "(;´∀｀)"
    )

    private val ANGRY_LIST: List<String> = listOf(
        "(╯°□°）╯︵ ┻━┻", "(╬ಠ益ಠ)", "(ノ｀Д´)ノ彡┻━┻", "(♯｀∧´)", "(#`Д´)ﾉ",
        "(¬_¬\")", "(눈_눈)", "(｀へ´)", "(ﾒ` ﾛ ´)", "o(>< )o",
        "(ノಠ益ಠ)ノ", "凸(｀0´)凸", "(ง •̀_•́)ง", "(╯°Д°)╯︵ /(.□ . \\)", "(ಠ_ಠ)",
        "(`皿´＃)", "(；`・д・´)", "(*｀へ´*)", "(ノ#-_-)ノ ミ┴┴", "(╬ Ò﹏Ó)"
    )

    private val CRY_LIST: List<String> = listOf(
        "(T_T)", "(ಥ_ಥ)", "(╥_╥)", "(；へ：)", "(ToT)",
        "(っ˘̩╭╮˘̩)っ", "(´；ω；`)", "(｡•́︿•̀｡)", "(っ- ‸ – ς)", "(ノД`)・゜・。",
        "(ಥ﹏ಥ)", "(；ω；)", "(´;︵;`)", "(T▽T)", "o(╥﹏╥)o",
        "(╯︵╰,)", "( ; _ ; )", "(´°̥̥̥̥̥̥̥̥ω°̥̥̥̥̥̥̥̥｀)", "(｡•́-ก̀｡)", "｡ﾟ(ﾟ´Д｀ﾟ)ﾟ｡"
    )

    private val LOVE_LIST: List<String> = listOf(
        "(♥ω♥*)", "(♡˙︶˙♡)", "(´,,•ω•,,)♡", "(*˘︶˘*).｡.:*♡", "(っ˘з(˘⌣˘ )",
        "(●♡∀♡)", "(✿ ♥‿♥)", "(♥_♥)", "(♡°▽°♡)", "(*≧∀≦*)♡",
        "(｡･ω･｡)ﾉ♡", "(๑′ᴗ‵๑)Ｉ Lᵒᵛᵉᵧₒᵤ❤", "( ˘ ³˘)❤", "(◍•ᴗ•◍)❤", "(づ￣ ³￣)づ",
        "♡(ŐωŐ人)", "(´ε｀ )♡", "(*˘︶˘*).。.:*♡", "(♡μ_μ)", "(*♥д♥*)"
    )

    private val SHOCK_LIST: List<String> = listOf(
        "(°o°)", "(⊙_⊙)", "(O_O)", "Σ(°△°|||)", "(゜ロ゜)",
        "∑(ﾟДﾟ)", "(ﾟдﾟ)！", "Σ(っ °Д °;)っ", "(・o・)", "(⊙o⊙)！",
        "(°Д°)", "(◎_◎;)", "w(ﾟДﾟ)w", "(;° ロ°)", "Σ(O_O；)",
        "(ﾟДﾟ≡ﾟДﾟ)", "(o_O)", "(ﾉﾟ0ﾟ)ﾉ~", "(⊙_⊙;)", "∑(O_O;)"
    )

    private val COOL_LIST: List<String> = listOf(
        "(▀̿Ĺ̯▀̿ ̿)", "(⌐■_■)", "(•_•) ( •_•)>⌐■-■ (⌐■_■)", "(￣ー￣)ゞ", "(•̀ᴗ•́)و",
        "(｀・ω・´)", "(￣^￣)ゞ", "(¬‿¬)", "(☞ﾟヮﾟ)☞", "☜(ﾟヮﾟ☜)",
        "(̿▀̿ ̿Ĺ̯̿̿▀̿ ̿)̄", "(￣ω￣)", "( •̀ .̫ •́ )✧", "( ͡° ͜ʖ ͡°)", "✧(≖ ◡ ≖✿)",
        "(￣▽￣)b", "(´-ω-`)✧", "(☆_☆)", "(-■_■)", "(ゝω・)☆"
    )

    private val ANIMAL_LIST: List<String> = listOf(
        "(=^･ω･^=)", "(=^･ｪ･^=)", "ฅ^•ﻌ•^ฅ", "(^・ω・^ )", "(=・ω・=)",
        "ʕ•ᴥ•ʔ", "ʕ •ᴥ•ʔ", "U・ᴥ・U", "▽･ｪ･▽", "▼・ᴥ・▼",
        "／(•ㅅ•)＼", "(^・x・^)", "(=①ω①=)", "(=ＴェＴ=)", "(*ΦωΦ*)",
        "(•ө•)♡", "くコ:彡", "°)))彡", "((≡ﾟ♀ﾟ≡))", "₍˄·͈༝·͈˄₎◞ ̑̑"
    )

    private val RECENT_DEFAULT: List<String> = listOf(
        "(≧▽≦)", "(*^▽^*)", "¯\\_(ツ)_/¯", "(๑•̀ㅂ•́)و✧",
        "(｡･ω･｡)", "(╯°□°）╯︵ ┻━┻", "(ಥ_ಥ)", "(♥ω♥*)",
        "Σ(°△°|||)", "(⌐■_■)", "(=^･ω･^=)", "ʕ•ᴥ•ʔ",
        "(づ｡◕‿‿◕｡)づ", "╮(╯▽╰)╭", "(´；ω；`)", "(*/ω＼*)"
    )

    private val EMOTION_CATEGORIES: List<KaomojiCategory> = listOf(
        KaomojiCategory.HAPPY,
        KaomojiCategory.CUTE,
        KaomojiCategory.HELPLESS,
        KaomojiCategory.ANGRY,
        KaomojiCategory.CRY,
        KaomojiCategory.LOVE,
        KaomojiCategory.SHOCK,
        KaomojiCategory.COOL,
        KaomojiCategory.ANIMAL
    )

    private val ALL_UNIQUE: List<String> by lazy {
        val seen = LinkedHashSet<String>(192)
        for (cat in EMOTION_CATEGORIES) {
            seen.addAll(byCategory(cat))
        }
        seen.toList()
    }

    fun emotionCategories(): List<KaomojiCategory> = EMOTION_CATEGORIES

    fun byCategory(cat: KaomojiCategory): List<String> = when (cat) {
        KaomojiCategory.RECENT -> RECENT_DEFAULT
        KaomojiCategory.HAPPY -> HAPPY_LIST
        KaomojiCategory.CUTE -> CUTE_LIST
        KaomojiCategory.HELPLESS -> HELPLESS_LIST
        KaomojiCategory.ANGRY -> ANGRY_LIST
        KaomojiCategory.CRY -> CRY_LIST
        KaomojiCategory.LOVE -> LOVE_LIST
        KaomojiCategory.SHOCK -> SHOCK_LIST
        KaomojiCategory.COOL -> COOL_LIST
        KaomojiCategory.ANIMAL -> ANIMAL_LIST
    }

    fun all(): List<String> = ALL_UNIQUE
}

enum class FancyTextStyle(val id: String, @StringRes val labelRes: Int, val preview: String) {
    OFF("off", R.string.settings_off_2, "正常"),
    BUBBLE("bubble", R.string.settings_circled, "ⓐⓑⓒ"),
    BOLD_SERIF("bold_serif", R.string.settings_bold, "𝐀𝐁𝐂"),
    SCRIPT("script", R.string.settings_script, "𝒜ℬ𝒞"),
    MONO("mono", R.string.settings_monospace, "𝙰𝙱𝙲"),
    STRIKETHROUGH("strikethrough", R.string.settings_strikethrough, "删\u0336除\u0336线\u0336"),
    BRACKETS("brackets", R.string.settings_brackets, "【文】"),
    SPARKLE("sparkle", R.string.settings_stars, "✦文✦"),
    FLORAL("floral", R.string.settings_flowers, "✿文✿"),
    KAOMOJI_TAIL("kaomoji_tail", R.string.settings_kaomoji_suffix, "文 (≧▽≦)");

    companion object {
        fun fromId(raw: String?): FancyTextStyle =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: OFF
    }
}

/**
 * Pure-JVM Unicode fancy text / flower-font decorator supporting Mathematical/Enclosed
 * Latin & digit alphabets, code-point-safe combining strikethrough, and CJK-friendly wrappers.
 */
object FancyTextTransformer {

    fun transform(text: String, style: FancyTextStyle): String {
        if (text.isEmpty() || style == FancyTextStyle.OFF) return text
        return when (style) {
            FancyTextStyle.OFF -> text
            FancyTextStyle.BUBBLE -> mapAscii(text) { ch ->
                when (ch) {
                    in 'A'..'Z' -> 0x24B6 + (ch - 'A')
                    in 'a'..'z' -> 0x24D0 + (ch - 'a')
                    '0' -> 0x24EA
                    in '1'..'9' -> 0x2460 + (ch - '1')
                    else -> -1
                }
            }
            FancyTextStyle.BOLD_SERIF -> mapAscii(text) { ch ->
                when (ch) {
                    in 'A'..'Z' -> 0x1D400 + (ch - 'A')
                    in 'a'..'z' -> 0x1D41A + (ch - 'a')
                    in '0'..'9' -> 0x1D7CE + (ch - '0')
                    else -> -1
                }
            }
            FancyTextStyle.SCRIPT -> mapAscii(text) { ch ->
                when (ch) {
                    'B' -> 0x212C
                    'E' -> 0x2130
                    'F' -> 0x2131
                    'H' -> 0x210B
                    'I' -> 0x2110
                    'L' -> 0x2112
                    'M' -> 0x2133
                    'R' -> 0x211B
                    'e' -> 0x212F
                    'g' -> 0x210A
                    'o' -> 0x2134
                    in 'A'..'Z' -> 0x1D49C + (ch - 'A')
                    in 'a'..'z' -> 0x1D4B6 + (ch - 'a')
                    else -> -1
                }
            }
            FancyTextStyle.MONO -> mapAscii(text) { ch ->
                when (ch) {
                    in 'A'..'Z' -> 0x1D670 + (ch - 'A')
                    in 'a'..'z' -> 0x1D68A + (ch - 'a')
                    in '0'..'9' -> 0x1D7F6 + (ch - '0')
                    else -> -1
                }
            }
            FancyTextStyle.STRIKETHROUGH -> applyStrikethrough(text)
            FancyTextStyle.BRACKETS -> "【$text】"
            FancyTextStyle.SPARKLE -> "✦$text✦"
            FancyTextStyle.FLORAL -> "✿$text✿"
            FancyTextStyle.KAOMOJI_TAIL -> "$text (≧▽≦)"
        }
    }

    private inline fun mapAscii(text: String, mapper: (Char) -> Int): String {
        val sb = StringBuilder(text.length * 2)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val mapped = if (ch.code < 128) mapper(ch) else -1
            if (mapped >= 0) {
                sb.appendCodePoint(mapped)
                i++
            } else {
                val cp = text.codePointAt(i)
                sb.appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
        return sb.toString()
    }

    private fun applyStrikethrough(text: String): String {
        val sb = StringBuilder(text.length * 2)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            sb.appendCodePoint(cp)
            if (!Character.isWhitespace(cp)) {
                sb.append('\u0336')
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}

enum class BigBangTokenKind {
    ENTITY_OTP,
    ENTITY_URL,
    ENTITY_EMAIL,
    ENTITY_PHONE,
    NUMBER_CODE,
    WORD
}

data class BigBangToken(
    val id: Int,
    val text: String,
    val kind: BigBangTokenKind
)

/**
 * Pure-JVM "Big-Bang" clipboard text exploder: preserves intact entities
 * (OTP, URL, email, phone, tracking/order codes) as atomic chips and splits remaining prose
 * into clean selectable word tokens via [BreakIterator.getWordInstance].
 */
object ClipboardBigBangSegmenter {

    private const val MAX_TOKENS = 80
    private val TRACKING_OR_ORDER_CODE_REGEX = Regex(
        "(?<![A-Za-z0-9])([A-Za-z]{0,4}\\d{6,20})(?![A-Za-z0-9])"
    )

    private data class IntactSpan(
        val start: Int,
        val endExclusive: Int,
        val text: String,
        val kind: BigBangTokenKind
    )

    fun segment(text: String): List<BigBangToken> {
        if (text.isBlank()) return emptyList()

        val intactSpans = collectIntactSpans(text)
        val out = ArrayList<BigBangToken>(minOf(MAX_TOKENS, 24))
        var cursor = 0

        for (span in intactSpans) {
            if (out.size >= MAX_TOKENS) break
            if (span.start > cursor) {
                appendWordTokens(text.substring(cursor, span.start), out)
            }
            if (out.size >= MAX_TOKENS) break
            out.add(BigBangToken(id = out.size, text = span.text, kind = span.kind))
            cursor = span.endExclusive
        }

        if (out.size < MAX_TOKENS && cursor < text.length) {
            appendWordTokens(text.substring(cursor), out)
        }
        return out
    }

    fun joinSelected(
        tokens: List<BigBangToken>,
        selectedIds: List<Int>,
        separator: String = ""
    ): String {
        if (tokens.isEmpty() || selectedIds.isEmpty()) return ""
        val byId = HashMap<Int, BigBangToken>(tokens.size * 2)
        for (token in tokens) {
            byId[token.id] = token
        }
        val seen = HashSet<Int>(selectedIds.size * 2)
        val parts = ArrayList<String>(selectedIds.size)
        for (id in selectedIds) {
            if (!seen.add(id)) continue
            val token = byId[id] ?: continue
            parts.add(token.text)
        }
        return parts.joinToString(separator)
    }

    private fun collectIntactSpans(text: String): List<IntactSpan> {
        val spans = ArrayList<IntactSpan>(8)
        val entities = SmartClipEntityExtractor.extract(text)

        // Prioritize longer/structured entities first (EMAIL/URL/PHONE before OTP)
        val orderedEntities = entities.sortedWith(
            compareBy<SmartClipEntity> { entityPriority(it.kind) }
                .thenByDescending { it.value.length }
        )

        for (entity in orderedEntities) {
            val tokenKind = when (entity.kind) {
                SmartClipEntityKind.OTP -> BigBangTokenKind.ENTITY_OTP
                SmartClipEntityKind.URL -> BigBangTokenKind.ENTITY_URL
                SmartClipEntityKind.EMAIL -> BigBangTokenKind.ENTITY_EMAIL
                SmartClipEntityKind.PHONE -> BigBangTokenKind.ENTITY_PHONE
            }
            var searchFrom = 0
            while (searchFrom < text.length) {
                val idx = text.indexOf(entity.value, startIndex = searchFrom)
                if (idx < 0) break
                val end = idx + entity.value.length
                val boundaryOk = when (entity.kind) {
                    SmartClipEntityKind.OTP -> {
                        val beforeOk = idx == 0 || !isAsciiAlphaNum(text[idx - 1])
                        val afterOk = end == text.length || !isAsciiAlphaNum(text[end])
                        beforeOk && afterOk
                    }
                    SmartClipEntityKind.PHONE -> {
                        val beforeOk = idx == 0 || !text[idx - 1].isDigit()
                        val afterOk = end == text.length || !text[end].isDigit()
                        beforeOk && afterOk
                    }
                    else -> true
                }
                if (boundaryOk && !overlapsAny(idx, end, spans)) {
                    spans.add(IntactSpan(idx, end, entity.value, tokenKind))
                }
                searchFrom = end
            }
        }

        // Preserve long tracking / order / numeric codes like SF123456789012
        for (m in TRACKING_OR_ORDER_CODE_REGEX.findAll(text)) {
            val group = m.groups[1] ?: continue
            val start = group.range.first
            val end = group.range.last + 1
            if (!overlapsAny(start, end, spans)) {
                spans.add(IntactSpan(start, end, group.value, BigBangTokenKind.NUMBER_CODE))
            }
        }

        spans.sortBy { it.start }
        return spans
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z'

    private fun entityPriority(kind: SmartClipEntityKind): Int = when (kind) {
        SmartClipEntityKind.EMAIL -> 0
        SmartClipEntityKind.URL -> 1
        SmartClipEntityKind.PHONE -> 2
        SmartClipEntityKind.OTP -> 3
    }

    private fun overlapsAny(start: Int, endExclusive: Int, existing: List<IntactSpan>): Boolean {
        for (s in existing) {
            if (start < s.endExclusive && s.start < endExclusive) return true
        }
        return false
    }

    private fun appendWordTokens(chunk: String, out: MutableList<BigBangToken>) {
        if (chunk.isBlank() || out.size >= MAX_TOKENS) return
        val iter = BreakIterator.getWordInstance(Locale.CHINA)
        iter.setText(chunk)
        var start = iter.first()
        var end = iter.next()
        while (end != BreakIterator.DONE && out.size < MAX_TOKENS) {
            val token = chunk.substring(start, end).trim()
            if (token.isNotEmpty() && hasMeaningfulContent(token)) {
                out.add(BigBangToken(id = out.size, text = token, kind = BigBangTokenKind.WORD))
            }
            start = end
            end = iter.next()
        }
    }

    private fun hasMeaningfulContent(token: String): Boolean {
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }
}
