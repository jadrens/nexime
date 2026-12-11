package dev.nexime.ime

import androidx.annotation.StringRes
import java.util.Locale

enum class SchemaType {
    QUANPIN,
    SHUANGPIN,
    WUBI,
    T9,
    JAPANESE
}

data class SchemaDefinition(
    val id: String,
    val name: String,
    val shortName: String,
    val type: SchemaType,
    val usesSemicolon: Boolean,
    @StringRes val nameRes: Int,
    @StringRes val shortNameRes: Int,
    @StringRes val descriptionRes: Int
) {
    val shortLabel: String get() = shortName
}

data class SyllableSpan(
    val syllable: String,
    val rawStart: Int,
    val rawEnd: Int
)

data class ExpandedInput(
    val syllables: List<String>,
    val spans: List<SyllableSpan>,
    val expandedPinyin: String,
    val cleanPinyin: String,
    val displayPreedit: String,
    val inlinePreedit: String,
    val auxFilter: String? = null
) {
    companion object {
        val EMPTY = ExpandedInput(
            syllables = emptyList(),
            spans = emptyList(),
            expandedPinyin = "",
            cleanPinyin = "",
            displayPreedit = "",
            inlinePreedit = ""
        )
    }
}

/**
 * Zero-dependency Mandarin Shuangpin & Quanpin spelling algebra for Android.
 *
 * Maintains 100% mathematical parity with Desktop `@nexime/core` (`schemas.ts`)
 * and `package/sdk/test-vectors/shuangpin_vectors.json`.
 */
object ShuangpinDecoder {

    val SCHEMAS: Map<String, SchemaDefinition> = linkedMapOf(
        "microsoft" to SchemaDefinition(
            id = "microsoft",
            name = "微软双拼",
            shortName = "微拼",
            type = SchemaType.SHUANGPIN,
            usesSemicolon = true,
            nameRes = R.string.service_schema_microsoft_name,
            shortNameRes = R.string.service_schema_microsoft_short,
            descriptionRes = R.string.service_schema_microsoft_description
        ),
        "xiaohe" to SchemaDefinition(
            id = "xiaohe",
            name = "小鹤双拼",
            shortName = "小鹤",
            type = SchemaType.SHUANGPIN,
            usesSemicolon = false,
            nameRes = R.string.service_schema_xiaohe_name,
            shortNameRes = R.string.service_schema_xiaohe_short,
            descriptionRes = R.string.service_schema_xiaohe_description
        ),
        "moqi" to SchemaDefinition(
            id = "moqi",
            name = "墨奇双拼",
            shortName = "墨奇",
            type = SchemaType.SHUANGPIN,
            usesSemicolon = false,
            nameRes = R.string.service_schema_moqi_name,
            shortNameRes = R.string.service_schema_moqi_short,
            descriptionRes = R.string.service_schema_moqi_description
        ),
        "ziranma" to SchemaDefinition(
            id = "ziranma",
            name = "自然码双拼",
            shortName = "自然",
            type = SchemaType.SHUANGPIN,
            usesSemicolon = false,
            nameRes = R.string.service_schema_ziranma_name,
            shortNameRes = R.string.service_schema_ziranma_short,
            descriptionRes = R.string.service_schema_ziranma_description
        ),
        "sogou" to SchemaDefinition(
            id = "sogou",
            name = "搜狗双拼",
            shortName = "搜狗",
            type = SchemaType.SHUANGPIN,
            usesSemicolon = true,
            nameRes = R.string.service_schema_sogou_name,
            shortNameRes = R.string.service_schema_sogou_short,
            descriptionRes = R.string.service_schema_sogou_description
        ),
        "quanpin" to SchemaDefinition(
            id = "quanpin",
            name = "全拼",
            shortName = "全拼",
            type = SchemaType.QUANPIN,
            usesSemicolon = false,
            nameRes = R.string.service_schema_quanpin_name,
            shortNameRes = R.string.service_schema_quanpin_short,
            descriptionRes = R.string.service_schema_quanpin_description
        ),
        "chiboard" to SchemaDefinition(
            id = "chiboard",
            name = "全拼整句 (驰笔实验)",
            shortName = "整句",
            type = SchemaType.QUANPIN,
            usesSemicolon = false,
            nameRes = R.string.service_schema_chiboard_name,
            shortNameRes = R.string.service_schema_chiboard_short,
            descriptionRes = R.string.service_schema_chiboard_description
        ),
        "t9" to SchemaDefinition(
            id = "t9",
            name = "九宫格",
            shortName = "九",
            type = SchemaType.T9,
            usesSemicolon = false,
            nameRes = R.string.service_schema_t9_name,
            shortNameRes = R.string.service_schema_t9_short,
            descriptionRes = R.string.service_schema_t9_description
        ),
        "wubi86" to SchemaDefinition(
            id = "wubi86",
            name = "五笔86 (极点)",
            shortName = "五笔",
            type = SchemaType.WUBI,
            usesSemicolon = false,
            nameRes = R.string.service_schema_wubi86_name,
            shortNameRes = R.string.service_schema_wubi86_short,
            descriptionRes = R.string.service_schema_wubi86_description
        ),
        "wubi_pinyin" to SchemaDefinition(
            id = "wubi_pinyin",
            name = "五笔拼音混输",
            shortName = "五拼",
            type = SchemaType.WUBI,
            usesSemicolon = false,
            nameRes = R.string.service_schema_wubi_pinyin_name,
            shortNameRes = R.string.service_schema_wubi_pinyin_short,
            descriptionRes = R.string.service_schema_wubi_pinyin_description
        )
    )

    val AVAILABLE_SCHEMAS: List<SchemaDefinition>
        get() = SCHEMAS.values.toList()

    // Canonical 425 Mandarin syllables aligned with Qwen3 <py:...> vocab, 8105.dict.yaml & typo_graph.json
    private val BASE_SYLLABLES: Set<String> = setOf(
        "a", "ai", "an", "ang", "ao",
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biang", "biao", "bie", "bin", "bing", "bo", "bong", "bu",
        "ca", "cai", "can", "cang", "cao", "ce", "cei", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "din", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        "e", "ei", "en", "eng", "er",
        "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hm", "hng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        "la", "lai", "lan", "lang", "lao", "le", "lei", "len", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
        "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nia", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
        "o", "ou",
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
        "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wong", "wu",
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo"
    )

    private data class SyllableInventory(
        val exact: Set<String>,
        val completions: Map<String, List<String>> = exact.flatMap { syllable ->
            (1 until syllable.length).map { syllable.take(it) to syllable }
        }.groupBy({ it.first }, { it.second })
    )

    @Volatile
    private var inventory = SyllableInventory(BASE_SYLLABLES)

    val validSyllables: Set<String> get() = inventory.exact

    internal fun syllableCompletions(prefix: String): List<String> = inventory.completions[prefix].orEmpty()

    fun registerExtraSyllables(extra: Iterable<String>) {
        val merged = BASE_SYLLABLES.toMutableSet()
        for (raw in extra) {
            val s = normalizeQuanpinText(raw.trim())
            if (s.isNotEmpty() && s != "lue" && s != "nue") {
                merged.add(s)
            }
        }
        inventory = SyllableInventory(merged)
    }

    private val SHUANGPIN_INITIALS: Map<Char, String> = mapOf(
        'b' to "b", 'p' to "p", 'm' to "m", 'f' to "f",
        'd' to "d", 't' to "t", 'n' to "n", 'l' to "l",
        'g' to "g", 'k' to "k", 'h' to "h",
        'j' to "j", 'q' to "q", 'x' to "x",
        'r' to "r", 'z' to "z", 'c' to "c", 's' to "s",
        'y' to "y", 'w' to "w",
        'v' to "zh", 'i' to "ch", 'u' to "sh"
    )

    private val ING_VALID_INITIALS: Set<Char> = setOf(
        'b', 'p', 'm', 'd', 't', 'n', 'l', 'j', 'q', 'x', 'y'
    )

    private val MICROSOFT_FINALS: Map<Char, List<String>> = mapOf(
        'a' to listOf("a"),
        'b' to listOf("ou"),
        'c' to listOf("iao"),
        'd' to listOf("iang", "uang"),
        'e' to listOf("e"),
        'f' to listOf("en"),
        'g' to listOf("eng"),
        'h' to listOf("ang"),
        'i' to listOf("i"),
        'j' to listOf("an"),
        'k' to listOf("ao"),
        'l' to listOf("ai"),
        'm' to listOf("ian"),
        'n' to listOf("in"),
        'o' to listOf("uo", "o"),
        'p' to listOf("un"),
        'q' to listOf("iu"),
        'r' to listOf("uan", "er"),
        's' to listOf("iong", "ong"),
        't' to listOf("ve", "ue"),
        'u' to listOf("u"),
        'v' to listOf("ui", "ve", "ue"),
        'w' to listOf("ia", "ua"),
        'x' to listOf("ie"),
        'y' to listOf("v", "uai"),
        'z' to listOf("ei"),
        ';' to listOf("ing")
    )

    private val MICROSOFT_ZERO_INITIALS: Map<String, String> = mapOf(
        "oa" to "a", "aa" to "a",
        "ol" to "ai", "al" to "ai", "ai" to "ai",
        "oj" to "an", "aj" to "an", "an" to "an",
        "oh" to "ang", "ah" to "ang",
        "ok" to "ao", "ak" to "ao", "ao" to "ao",
        "oe" to "e", "ee" to "e",
        "oz" to "ei", "ez" to "ei", "ei" to "ei",
        "of" to "en", "ef" to "en", "en" to "en",
        "og" to "eng", "eg" to "eng",
        "or" to "er", "er" to "er",
        "oo" to "o",
        "ob" to "ou", "ou" to "ou",
        "o;" to "ying", "y;" to "ying"
    )

    private val SOGOU_FINALS: Map<Char, List<String>> = MICROSOFT_FINALS + ('v' to listOf("ui"))

    private val XIAOHE_FINALS: Map<Char, List<String>> = mapOf(
        'a' to listOf("a"),
        'b' to listOf("in"),
        'c' to listOf("ao"),
        'd' to listOf("ai"),
        'e' to listOf("e"),
        'f' to listOf("en"),
        'g' to listOf("eng"),
        'h' to listOf("ang"),
        'i' to listOf("i"),
        'j' to listOf("an"),
        'k' to listOf("ing", "uai"),
        'l' to listOf("iang", "uang"),
        'm' to listOf("ian"),
        'n' to listOf("iao"),
        'o' to listOf("uo", "o"),
        'p' to listOf("ie"),
        'q' to listOf("iu"),
        'r' to listOf("uan"),
        's' to listOf("iong", "ong"),
        't' to listOf("ve", "ue"),
        'u' to listOf("u"),
        'v' to listOf("v", "ui"),
        'w' to listOf("ei"),
        'x' to listOf("ia", "ua"),
        'y' to listOf("un"),
        'z' to listOf("ou")
    )

    private val XIAOHE_ZERO_INITIALS: Map<String, String> = mapOf(
        "aa" to "a", "oa" to "a",
        "ah" to "ang", "oh" to "ang",
        "ai" to "ai", "od" to "ai",
        "an" to "an", "oj" to "an",
        "ao" to "ao", "oc" to "ao",
        "ee" to "e", "oe" to "e",
        "eg" to "eng", "og" to "eng",
        "ei" to "ei", "ow" to "ei",
        "en" to "en", "of" to "en",
        "er" to "er", "or" to "er",
        "oo" to "o",
        "ou" to "ou", "oz" to "ou"
    )

    private val ZIRANMA_FINALS: Map<Char, List<String>> = mapOf(
        'a' to listOf("a"),
        'b' to listOf("ou"),
        'c' to listOf("iao"),
        'd' to listOf("iang", "uang"),
        'e' to listOf("e"),
        'f' to listOf("en"),
        'g' to listOf("eng"),
        'h' to listOf("ang"),
        'i' to listOf("i"),
        'j' to listOf("an"),
        'k' to listOf("ao"),
        'l' to listOf("ai"),
        'm' to listOf("ian"),
        'n' to listOf("in"),
        'o' to listOf("uo", "o"),
        'p' to listOf("un"),
        'q' to listOf("iu"),
        'r' to listOf("uan", "er"),
        's' to listOf("iong", "ong"),
        't' to listOf("ve", "ue"),
        'u' to listOf("u"),
        'v' to listOf("v", "ui"),
        'w' to listOf("ia", "ua"),
        'x' to listOf("ie"),
        'y' to listOf("ing", "uai"),
        'z' to listOf("ei")
    )

    private val ZIRANMA_ZERO_INITIALS: Map<String, String> = mapOf(
        "aa" to "a", "oa" to "a",
        "ah" to "ang", "oh" to "ang",
        "ai" to "ai", "ol" to "ai",
        "an" to "an", "oj" to "an",
        "ao" to "ao", "ok" to "ao",
        "ee" to "e", "oe" to "e",
        "eg" to "eng", "og" to "eng",
        "ei" to "ei", "oz" to "ei",
        "en" to "en", "of" to "en",
        "er" to "er", "or" to "er",
        "oo" to "o",
        "ou" to "ou", "ob" to "ou"
    )

    private val XIAOHE_UNUSED_PAIR_FALLBACK: Map<String, String> = mapOf(
        "jh" to "jiang",
        "qh" to "qiang",
        "xh" to "xiang"
    )

    private data class ShorthandSpan(val syllable: String, val start: Int, val end: Int)

    private val XIAOHE_SHORTHAND_CHUNKS: Map<String, List<ShorthandSpan>> = mapOf(
        "xhfzvn" to listOf(
            ShorthandSpan("xiang", 0, 2),
            ShorthandSpan("feng", 2, 4),
            ShorthandSpan("zhi", 4, 5),
            ShorthandSpan("nai", 5, 6)
        ),
        "jttqvhhc" to listOf(
            ShorthandSpan("jin", 0, 1),
            ShorthandSpan("tian", 1, 2),
            ShorthandSpan("tian", 2, 3),
            ShorthandSpan("qi", 3, 4),
            ShorthandSpan("zhen", 4, 6),
            ShorthandSpan("hao", 6, 8)
        )
    )

    private val VALID_PART_WITH_SEMICOLON = Regex("^[a-zA-Z;]+$")
    private val VALID_PART_ALPHA_ONLY = Regex("^[a-zA-Z]+$")
    private val NON_LOWER_ALPHA = Regex("[^a-z]")
    private val JQXY_UMLAUT_REGEX = Regex("([jqxy])v")
    private val RIME_UNICODE_TOOL_REGEX = Regex("^U[0-9a-fA-F]+$")
    private val RIME_RMB_TOOL_REGEX = Regex("^R[0-9.]")

    /**
     * Strictly 1:1 UTF-16 length-preserving lowercase + umlaut replacement so `SyllableSpan`
     * `rawStart`/`rawEnd` indices never drift from `rawInput` (even on characters like `'İ'`).
     */
    private fun lowercasePreservingLength(text: String, umlautReplacement: Char = 'v'): String {
        if (text.isEmpty()) return text
        val out = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            out[i] = when {
                ch in 'A'..'Z' -> (ch.code + 32).toChar()
                ch == 'ü' || ch == 'Ü' -> umlautReplacement
                else -> ch.lowercaseChar()
            }
        }
        return String(out)
    }

    private fun replaceUmlautPreservingLength(text: String, umlautReplacement: Char): String {
        if (text.isEmpty() || (text.indexOf('ü') < 0 && text.indexOf('Ü') < 0)) return text
        val out = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            out[i] = if (ch == 'ü' || ch == 'Ü') umlautReplacement else ch
        }
        return String(out)
    }

    /**
     * Length-preserving Quanpin normalization: `ü`/`Ü` -> `v`, `([jqxy])v` -> `$1u`,
     * `lue` -> `lve`, `nue` -> `nve`. Preserves 1:1 UTF-16 `Char` offsets with input.
     */
    private fun normalizeQuanpinText(text: String): String {
        if (text.isEmpty()) return text
        return lowercasePreservingLength(text, 'v')
            .replace(JQXY_UMLAUT_REGEX, "$1u")
            .replace("lue", "lve")
            .replace("nue", "nve")
    }

    fun getSchema(schemaId: String): SchemaDefinition {
        return SCHEMAS[schemaId] ?: SCHEMAS.getValue("microsoft")
    }

    /**
     * Returns true if `;` should be appended as the `ing` final in Microsoft / Sogou Shuangpin
     * rather than committed as Chinese punctuation `；`.
     */
    fun shouldConsumeSemicolonAsShuangpin(rawInput: String, schemaId: String): Boolean {
        val schema = SCHEMAS[schemaId] ?: return false
        if (!schema.usesSemicolon) return false
        if (
            rawInput.isEmpty() ||
            rawInput.startsWith("/") ||
            rawInput.startsWith("=") ||
            rawInput.contains("[") ||
            rawInput.contains("`") ||
            RIME_UNICODE_TOOL_REGEX.matches(rawInput) ||
            RIME_RMB_TOOL_REGEX.containsMatchIn(rawInput)
        ) {
            return false
        }
        val lastApos = rawInput.lastIndexOf('\'')
        val tailChunk = if (lastApos == -1) rawInput else rawInput.substring(lastApos + 1)
        if (tailChunk.length % 2 != 1) return false
        if (!VALID_PART_WITH_SEMICOLON.matches(tailChunk)) return false
        val lastChar = tailChunk.last().lowercaseChar()
        return ING_VALID_INITIALS.contains(lastChar) ||
            ((schema.id == "microsoft" || schema.id == "sogou") && lastChar == 'o')
    }

    fun segmentQuanpinChunk(chunk: String): List<String> {
        return segmentQuanpinChunkWithSpans(chunk, 0).map { it.syllable }
    }

    /**
     * Quanpin segmentation that accepts only real syllables covering the whole key.
     * Fallback 1-letter scraps and bare initials are not pinyin, so a short Wubi code stays null.
     */
    fun fullySegmentedQuanpin(rawLetters: String): List<String>? {
        val letters = rawLetters.trim().lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (letters.isEmpty()) return null
        val parts = segmentQuanpinChunk(letters)
        if (parts.isEmpty() || parts.joinToString("") != letters) return null
        if (parts.any { it !in validSyllables && it != "lue" && it != "nue" }) return null
        return parts
    }

    private fun segmentQuanpinChunkWithSpans(
        chunk: String,
        baseOffset: Int,
        allowTrailingCompletion: Boolean = false
    ): List<SyllableSpan> {
        val s = normalizeQuanpinText(chunk)
        val n = s.length
        if (n == 0) return emptyList()

        val (syllables, completions) = inventory
        val bestCost = IntArray(n + 1) { 1_000_000_000 }
        val nextLen = IntArray(n + 1) { 1 }
        bestCost[n] = 0

        for (i in n - 1 downTo 0) {
            val maxW = minOf(6, n - i)
            for (w in maxW downTo 1) {
                val sub = s.substring(i, i + w)
                if (syllables.contains(sub)) {
                    val tokenCost = if (w == 1) 14 else 10
                    val candidateCost = tokenCost + bestCost[i + w]
                    if (candidateCost < bestCost[i]) {
                        bestCost[i] = candidateCost
                        nextLen[i] = w
                    }
                } else if (allowTrailingCompletion && i + w == n && w >= 2 && completions.containsKey(sub)) {
                    if (22 < bestCost[i]) {
                        bestCost[i] = 22
                        nextLen[i] = w
                    }
                }
            }
            if (i + 2 <= n) {
                val sub2 = s.substring(i, i + 2)
                if (sub2 == "zh" || sub2 == "ch" || sub2 == "sh") {
                    val candidateCost = 22 + bestCost[i + 2]
                    if (candidateCost < bestCost[i]) {
                        bestCost[i] = candidateCost
                        nextLen[i] = 2
                    }
                }
            }
            val fallbackCost = 25 + bestCost[i + 1]
            if (fallbackCost < bestCost[i]) {
                bestCost[i] = fallbackCost
                nextLen[i] = 1
            }
        }

        val out = ArrayList<SyllableSpan>()
        var pos = 0
        while (pos < n) {
            val w = nextLen[pos]
            out.add(
                SyllableSpan(
                    syllable = s.substring(pos, pos + w),
                    rawStart = baseOffset + pos,
                    rawEnd = baseOffset + pos + w
                )
            )
            pos += w
        }
        return out
    }

    private fun getShuangpinTables(schemaId: String): Pair<Map<String, String>, Map<Char, List<String>>> {
        return when (schemaId) {
            "microsoft" -> MICROSOFT_ZERO_INITIALS to MICROSOFT_FINALS
            "sogou" -> MICROSOFT_ZERO_INITIALS to SOGOU_FINALS
            "ziranma" -> ZIRANMA_ZERO_INITIALS to ZIRANMA_FINALS
            else -> XIAOHE_ZERO_INITIALS to XIAOHE_FINALS
        }
    }

    private data class DecodedPair(val syllable: String, val valid: Boolean)

    private fun decodeShuangpinPair(pair: String, schemaId: String): DecodedPair {
        val (zeroMap, finalsMap) = getShuangpinTables(schemaId)

        zeroMap[pair]?.let { zeroSyl ->
            return DecodedPair(zeroSyl, true)
        }

        val c1 = pair[0]
        val c2 = pair[1]
        val initial = SHUANGPIN_INITIALS[c1]
        val isJqxy = c1 == 'j' || c1 == 'q' || c1 == 'x' || c1 == 'y'

        // Microsoft & Sogou assign `ü` to `y`: jy/qy/xy/yy -> ju/qu/xu/yu
        if (isJqxy && c2 == 'y' && (schemaId == "microsoft" || schemaId == "sogou")) {
            return DecodedPair("${c1}u", true)
        }

        // Xiaohe / Moqi / Ziranma / Sogou: jv/qv/xv/yv -> ju/qu/xu/yu
        if (isJqxy && c2 == 'v' && schemaId != "microsoft") {
            return DecodedPair("${c1}u", true)
        }

        val finals = finalsMap[c2]
        val syllables = validSyllables
        if (initial != null && finals != null) {
            for (fin in finals) {
                val candidate = initial + fin
                if (syllables.contains(candidate)) {
                    return DecodedPair(candidate, true)
                }
            }
        }

        if (schemaId == "xiaohe" || schemaId == "moqi") {
            XIAOHE_UNUSED_PAIR_FALLBACK[pair]?.let { fb ->
                return DecodedPair(fb, true)
            }
        }

        return DecodedPair(pair.replace(";", "ing"), false)
    }

    private fun expandShuangpinChunkWithSpans(
        chunk: String,
        schemaId: String,
        baseOffset: Int
    ): List<SyllableSpan> {
        val umlautChar = if (schemaId == "microsoft" || schemaId == "sogou") 'y' else 'v'
        val s = lowercasePreservingLength(chunk, umlautChar)
        if (s.isEmpty()) return emptyList()

        val spans = ArrayList<SyllableSpan>()
        var hasInvalidPair = false
        var i = 0
        while (i + 1 < s.length) {
            val pair = s.substring(i, i + 2)
            val decoded = decodeShuangpinPair(pair, schemaId)
            if (!decoded.valid) {
                hasInvalidPair = true
            }
            spans.add(
                SyllableSpan(
                    syllable = decoded.syllable,
                    rawStart = baseOffset + i,
                    rawEnd = baseOffset + i + 2
                )
            )
            i += 2
        }

        if (hasInvalidPair && (schemaId == "xiaohe" || schemaId == "moqi")) {
            XIAOHE_SHORTHAND_CHUNKS[s]?.let { shorthands ->
                return shorthands.map { sp ->
                    SyllableSpan(
                        syllable = sp.syllable,
                        rawStart = baseOffset + sp.start,
                        rawEnd = baseOffset + sp.end
                    )
                }
            }
        }

        // Trailing odd single initial letter ('v'->'zh', 'i'->'ch', 'u'->'sh', others as-is)
        if (i < s.length) {
            val tail = s[i]
            if (tail != ';') {
                spans.add(
                    SyllableSpan(
                        syllable = SHUANGPIN_INITIALS[tail] ?: tail.toString(),
                        rawStart = baseOffset + i,
                        rawEnd = baseOffset + i + 1
                    )
                )
            } else if (spans.isNotEmpty()) {
                val lastIdx = spans.lastIndex
                spans[lastIdx] = spans[lastIdx].copy(rawEnd = baseOffset + i + 1)
            }
        }

        return spans
    }

    fun expandInputBySchema(rawInput: String, schemaId: String): ExpandedInput {
        val schema = getSchema(schemaId)
        val umlautReplacement = if (schema.id == "microsoft" || schema.id == "sogou") 'y' else 'v'
        val normalizedFull = replaceUmlautPreservingLength(rawInput, umlautReplacement)

        if (schema.id == "chiboard") {
            if (rawInput.isEmpty()) return ExpandedInput.EMPTY
            return ExpandedInput(
                syllables = listOf(normalizedFull),
                spans = listOf(SyllableSpan(rawInput, 0, rawInput.length)),
                expandedPinyin = normalizedFull,
                cleanPinyin = normalizedFull.lowercase(Locale.ROOT).filter { !it.isWhitespace() },
                displayPreedit = rawInput,
                inlinePreedit = rawInput
            )
        }

        if (schema.type == SchemaType.T9) {
            val digits = rawInput.filter { it in '2'..'9' }
            if (digits.isNotEmpty()) {
                val parsed = T9PinyinEngine.parse(digits)
                val bestPath = parsed.candidatePinyinPaths.firstOrNull().orEmpty()
                val spans = ArrayList<SyllableSpan>(bestPath.size)
                var pos = 0
                for (syl in bestPath) {
                    val sylLen = T9PinyinEngine.wordToT9Digits(syl).length.coerceAtLeast(1)
                    val endPos = minOf(pos + sylLen, digits.length)
                    spans.add(SyllableSpan(syl, pos, endPos))
                    pos = endPos
                }
                val cleanPy = bestPath.joinToString("")
                return ExpandedInput(
                    syllables = bestPath,
                    spans = spans,
                    expandedPinyin = parsed.bestDisplayPreedit,
                    cleanPinyin = cleanPy,
                    displayPreedit = parsed.bestDisplayPreedit,
                    inlinePreedit = digits
                )
            }
            if (rawInput.isEmpty()) {
                return ExpandedInput(
                    syllables = emptyList(),
                    spans = emptyList(),
                    expandedPinyin = "",
                    cleanPinyin = "",
                    displayPreedit = "",
                    inlinePreedit = ""
                )
            }
        }

        if (schema.type == SchemaType.JAPANESE) {
            val conv = JapaneseRomajiEngine.convertRomajiToKana(rawInput)
            val spans = if (rawInput.isEmpty()) {
                emptyList()
            } else {
                listOf(SyllableSpan(conv.finalizedHiragana, 0, rawInput.length))
            }
            return ExpandedInput(
                syllables = if (rawInput.isEmpty()) emptyList() else listOf(conv.finalizedHiragana),
                spans = spans,
                expandedPinyin = conv.finalizedHiragana,
                cleanPinyin = conv.finalizedHiragana,
                displayPreedit = conv.preedit,
                inlinePreedit = conv.preedit
            )
        }

        if (schema.type == SchemaType.WUBI) {
            val lowerWubi = lowercasePreservingLength(normalizedFull, 'v')
            val raw = lowerWubi.filter { it in 'a'..'z' }
            val preedit = lowerWubi.filter { it in 'a'..'z' || it == '\'' }
            val spans = if (raw.isEmpty()) {
                emptyList()
            } else {
                val firstAlpha = lowerWubi.indexOfFirst { it in 'a'..'z' }.coerceAtLeast(0)
                val lastRelevant = lowerWubi.indexOfLast { it in 'a'..'z' || it == '\'' }
                val endIdx = if (lastRelevant >= firstAlpha) lastRelevant + 1 else rawInput.length
                listOf(SyllableSpan(raw, firstAlpha, endIdx))
            }
            return ExpandedInput(
                syllables = if (raw.isEmpty()) emptyList() else listOf(raw),
                spans = spans,
                expandedPinyin = raw,
                cleanPinyin = raw,
                displayPreedit = preedit,
                inlinePreedit = preedit
            )
        }

        var mainInput = normalizedFull
        var auxFilter: String? = null
        val startsWithAuxDelim = normalizedFull.startsWith("[") || normalizedFull.startsWith("`")
        var auxIdx = -1
        var auxDelim = '['

        if (!startsWithAuxDelim) {
            val bracketIdx = normalizedFull.indexOf('[')
            val graveIdx = normalizedFull.indexOf('`')
            val candidateIdx: Int
            val candidateDelim: Char
            if (bracketIdx > 0 && graveIdx > 0) {
                candidateIdx = minOf(bracketIdx, graveIdx)
                candidateDelim = if (bracketIdx <= graveIdx) '[' else '`'
            } else if (bracketIdx > 0) {
                candidateIdx = bracketIdx
                candidateDelim = '['
            } else if (graveIdx > 0) {
                candidateIdx = graveIdx
                candidateDelim = '`'
            } else {
                candidateIdx = -1
                candidateDelim = '['
            }
            if (candidateIdx > 0 && normalizedFull.substring(0, candidateIdx).any { it != '\'' }) {
                auxIdx = candidateIdx
                auxDelim = candidateDelim
            }
        }

        if (auxIdx > 0) {
            mainInput = normalizedFull.substring(0, auxIdx)
            auxFilter = normalizedFull
                .substring(auxIdx + 1)
                .lowercase(Locale.ROOT)
                .replace(NON_LOWER_ALPHA, "")
        }

        val hasTrailingApos = mainInput.endsWith('\'') && mainInput.length > 1
        data class PartRange(val text: String, val start: Int, val end: Int)
        val partRanges = ArrayList<PartRange>()
        var cursor = 0
        while (cursor < mainInput.length) {
            while (cursor < mainInput.length && mainInput[cursor] == '\'') {
                cursor++
            }
            if (cursor >= mainInput.length) break
            val start = cursor
            while (cursor < mainInput.length && mainInput[cursor] != '\'') {
                cursor++
            }
            partRanges.add(PartRange(mainInput.substring(start, cursor), start, cursor))
        }

        if (partRanges.isEmpty()) {
            return ExpandedInput(
                syllables = emptyList(),
                spans = emptyList(),
                expandedPinyin = "",
                cleanPinyin = "",
                displayPreedit = "",
                inlinePreedit = "",
                auxFilter = null
            )
        }

        val validPartRegex = if (schema.usesSemicolon) VALID_PART_WITH_SEMICOLON else VALID_PART_ALPHA_ONLY
        val allSpans = ArrayList<SyllableSpan>()
        val rawTokens = ArrayList<String>()

        for (part in partRanges) {
            if (!validPartRegex.matches(part.text)) {
                allSpans.add(SyllableSpan(part.text, part.start, part.end))
                rawTokens.add(part.text)
                continue
            }
            if (schema.type == SchemaType.SHUANGPIN) {
                val spSpans = expandShuangpinChunkWithSpans(part.text, schema.id, part.start)
                if (spSpans.isEmpty()) {
                    // Semicolon-only chunk (`";"` or `"bz';"`): absorb into previous span if present,
                    // otherwise emit a fallback span so spans/displayPreedit/inlinePreedit stay consistent.
                    if (allSpans.isNotEmpty()) {
                        val lastIdx = allSpans.lastIndex
                        allSpans[lastIdx] = allSpans[lastIdx].copy(rawEnd = part.end)
                    } else {
                        allSpans.add(SyllableSpan(part.text, part.start, part.end))
                        rawTokens.add(part.text)
                    }
                } else {
                    allSpans.addAll(spSpans)
                    var i = 0
                    while (i < part.text.length) {
                        val tok = part.text.substring(i, minOf(i + 2, part.text.length))
                        if (tok != ";") {
                            rawTokens.add(tok)
                        }
                        i += 2
                    }
                }
            } else {
                val qSpans = segmentQuanpinChunkWithSpans(
                    part.text, part.start, allowTrailingCompletion = part === partRanges.last() && !hasTrailingApos
                )
                allSpans.addAll(qSpans)
                for (sp in qSpans) {
                    rawTokens.add(sp.syllable)
                }
            }
        }

        if (allSpans.isNotEmpty() && (auxIdx > 0 || hasTrailingApos)) {
            val lastIdx = allSpans.lastIndex
            allSpans[lastIdx] = allSpans[lastIdx].copy(rawEnd = rawInput.length)
        }

        val allSyllables = allSpans.map { it.syllable }
        val cleanPinyin = allSyllables.joinToString("")
        val auxSuffix = if (auxIdx > 0) "$auxDelim${auxFilter.orEmpty()}" else ""
        val trailingAposSuffix = if (hasTrailingApos) "'" else ""
        val displayPreedit = allSyllables.joinToString("'") + trailingAposSuffix + auxSuffix
        val inlinePreedit = rawTokens.joinToString(" ") + trailingAposSuffix + auxSuffix

        val expandedPinyin = if (schema.type == SchemaType.QUANPIN) {
            normalizeQuanpinText(mainInput)
        } else {
            allSyllables.joinToString("'")
        }

        return ExpandedInput(
            syllables = allSyllables,
            spans = allSpans,
            expandedPinyin = expandedPinyin,
            cleanPinyin = cleanPinyin,
            displayPreedit = displayPreedit,
            inlinePreedit = inlinePreedit,
            auxFilter = if (auxIdx > 0) auxFilter else null
        )
    }

    private val WUBI86_KEYCAP_HINTS: Map<Char, String> = mapOf(
        'g' to "王", 'f' to "土", 'd' to "大", 's' to "木", 'a' to "工",
        'h' to "目", 'j' to "日", 'k' to "口", 'l' to "田", 'm' to "山",
        't' to "禾", 'r' to "白", 'e' to "月", 'w' to "人", 'q' to "金",
        'y' to "言", 'u' to "立", 'i' to "水", 'o' to "火", 'p' to "之",
        'n' to "已", 'b' to "子", 'v' to "女", 'c' to "又", 'x' to "幺",
        'z' to "反查"
    )

    /**
     * Compact secondary keycap hint for 26-key (+ `;`) Shuangpin & Wubi 86 touch keyboards.
     */
    fun keycapHint(key: Char, schemaId: String): String? {
        val c = key.lowercaseChar()
        if (schemaId == "wubi86" || schemaId == "wubi_pinyin") {
            return WUBI86_KEYCAP_HINTS[c]
        }
        val schema = getSchema(schemaId)
        if (schema.type == SchemaType.QUANPIN || schema.type == SchemaType.T9) return null
        if (schema.type == SchemaType.WUBI) return WUBI86_KEYCAP_HINTS[c]
        if (c == ';') return if (schema.usesSemicolon) "ing" else null
        val (_, finalsMap) = getShuangpinTables(schema.id)
        val initialPrefix = when (c) {
            'v' -> "zh·"
            'i' -> "ch·"
            'u' -> "sh·"
            else -> ""
        }
        val finals = finalsMap[c]
            ?.map { if (it == "v") "ü" else it }
            ?.filter { it != c.toString() }
            ?.joinToString("/")
            .orEmpty()
        val combined = when {
            initialPrefix.isNotEmpty() && finals.isNotEmpty() -> initialPrefix + finals
            initialPrefix.isNotEmpty() -> initialPrefix.trimEnd('·')
            else -> finals
        }
        return combined.ifEmpty { null }
    }
}
