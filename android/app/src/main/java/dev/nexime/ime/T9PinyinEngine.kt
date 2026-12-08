package dev.nexime.ime

import java.util.Locale
import kotlin.math.min

/**
 * Pure-JVM NexIME T9 (九宫格) Mandarin Pinyin Decoder.
 *
 * Features:
 * - Standard phone keypad mapping (`2=abc` .. `9=wxyz`)
 * - Complete Mandarin syllable index (~410 syllables) pre-indexed by exact T9 digits and prefixes
 * - Frequency-weighted Viterbi beam search (top 16 paths) with partial trailing syllable &
 *   initial support (`"9466"` -> `["zhong"]`, `"644"` -> `["ni", "h"]` / `["ni", "g"]`)
 * - Left-rail syllable disambiguation options (`sidebarSyllables`) + locked syllable prefixing
 * - `wordToT9Digits()` helper for direct T9 indexing of lexicons (`base_words`, `single_chars`, `user_words`)
 */
object T9PinyinEngine {

    data class T9SyllableOption(
        val syllable: String,
        val digitLength: Int,
        val digits: String,
        val isLocked: Boolean = false,
        val lockSlotIndex: Int = -1
    )

    data class T9ParseResult(
        val digits: String,
        val lockedSyllables: List<String>,
        val remainingDigits: String,
        val sidebarSyllables: List<T9SyllableOption>,
        val candidatePinyinPaths: List<List<String>>,
        val bestDisplayPreedit: String,
        val hasExplicitDelimiter: Boolean = false,
        val lockedDigitChunks: List<String> = emptyList()
    )

    val DIGIT_TO_LETTERS: Map<Char, String> = mapOf(
        '2' to "abc",
        '3' to "def",
        '4' to "ghi",
        '5' to "jkl",
        '6' to "mno",
        '7' to "pqrs",
        '8' to "tuv",
        '9' to "wxyz"
    )

    private val LETTER_TO_DIGIT = CharArray(26).apply {
        for ((digit, letters) in DIGIT_TO_LETTERS) {
            for (ch in letters) {
                this[ch - 'a'] = digit
            }
        }
    }

    // Common Mandarin syllable frequency priors (higher = more frequent in everyday Chinese)
    private val SYLLABLE_PRIORITY: Map<String, Double> = mapOf(
        // Tier 1: Ultra-high frequency function & everyday syllables
        "de" to 10.0, "shi" to 9.9, "yi" to 9.8, "bu" to 9.7, "wo" to 9.6,
        "ni" to 9.5, "hao" to 9.45, "zai" to 9.4, "you" to 9.35, "zhe" to 9.3,
        "le" to 9.25, "ta" to 9.2, "men" to 9.15, "zhong" to 9.1, "guo" to 9.05,
        "ren" to 9.0, "ge" to 8.95, "shang" to 8.9, "lai" to 8.85, "dao" to 8.8,
        "shuo" to 8.75, "he" to 8.7, "jiu" to 8.65, "yao" to 8.6, "hui" to 8.55,
        "ke" to 8.5, "neng" to 8.45, "xiang" to 8.4, "da" to 8.35, "xiao" to 8.3,
        "wei" to 8.25, "zhi" to 8.2, "dou" to 8.15, "ye" to 8.1, "hen" to 8.05,
        "duo" to 8.0, "mei" to 7.95, "hai" to 7.9, "dui" to 7.85, "qu" to 7.8,
        "kan" to 7.75, "zuo" to 7.7, "tian" to 7.65, "jin" to 7.6, "ming" to 7.55,
        "nian" to 7.5, "xin" to 7.45, "xie" to 7.4, "qing" to 7.35, "shen" to 7.3,
        "me" to 7.25, "ma" to 7.2, "ba" to 7.15, "ne" to 7.1, "bei" to 7.05,
        "jing" to 7.0, "xue" to 6.95, "xi" to 6.9, "gong" to 6.85, "jia" to 6.8,
        "zi" to 6.75, "ji" to 6.7, "dian" to 6.65, "hua" to 6.6, "shu" to 6.55,
        "ru" to 6.5, "fa" to 6.45, "xian" to 6.4, "cong" to 6.35,
        "gei" to 6.3, "rang" to 6.25, "dan" to 6.2, "yin" to 6.15, "suo" to 6.1,
        "qi" to 6.05, "li" to 6.0, "di" to 5.95, "xia" to 5.9,
        "chu" to 5.85, "kai" to 5.8, "jian" to 5.75, "fang" to 5.7,
        "cheng" to 5.65, "sheng" to 5.6, "dong" to 5.55, "wen" to 5.5, "ti" to 5.45,
        "tong" to 5.4, "yong" to 5.35, "wu" to 5.3, "yu" to 5.25, "an" to 5.2,
        "ai" to 5.15, "er" to 5.1, "san" to 5.05, "si" to 5.0, "liu" to 4.95,
        "bai" to 4.9, "qian" to 6.2, "wan" to 4.8,
        "fen" to 4.75, "miao" to 4.7, "hou" to 5.4,
        // Tier 2: Common everyday syllables
        "han" to 5.8, "gan" to 5.7, "gao" to 5.6,
        "huo" to 5.8, "huan" to 5.5, "huang" to 5.2, "hun" to 4.5, "hu" to 5.3,
        "mi" to 5.6, "mo" to 5.4, "mu" to 5.3, "man" to 5.5, "mang" to 5.2,
        "mao" to 5.1, "meng" to 5.2, "mian" to 5.6, "min" to 5.4,
        "na" to 6.6, "nan" to 5.8, "nao" to 4.8, "nei" to 5.6,
        "nin" to 5.9, "ning" to 4.8, "niu" to 5.0, "nong" to 4.9, "nu" to 4.7, "nv" to 5.5,
        "la" to 5.5, "lan" to 5.3, "lang" to 4.9, "lao" to 6.1, "lei" to 5.3,
        "leng" to 5.1, "lian" to 5.9, "liang" to 6.0, "liao" to 5.4, "lie" to 5.0,
        "lin" to 5.3, "ling" to 5.5, "long" to 5.3, "lou" to 5.0, "lu" to 5.8,
        "luan" to 4.8, "lun" to 5.1, "luo" to 5.2, "lv" to 5.2,
        "ban" to 6.0, "bang" to 5.9, "bao" to 6.1, "ben" to 5.7, "bi" to 6.2,
        "bian" to 6.0, "biao" to 5.8, "bie" to 6.0, "bin" to 4.8, "bing" to 5.6, "bo" to 5.5,
        "cai" to 6.0, "can" to 5.3, "cang" to 4.8, "cao" to 5.1, "ce" to 5.5,
        "ceng" to 5.3, "cha" to 5.9, "chai" to 4.8, "chan" to 5.4, "chang" to 6.3,
        "chao" to 5.5, "che" to 5.8, "chen" to 5.4, "chi" to 6.2, "chong" to 5.5,
        "chou" to 4.9, "chuan" to 5.5, "chuang" to 5.3, "chui" to 4.7, "chun" to 5.0,
        "ci" to 5.9, "cu" to 4.8, "cui" to 4.7, "cun" to 5.2, "cuo" to 5.6,
        "dai" to 6.1, "dang" to 6.2, "dei" to 5.0, "deng" to 6.3, "diao" to 5.4,
        "die" to 4.9, "ding" to 6.1, "diu" to 4.8, "du" to 6.0, "duan" to 5.5, "dun" to 4.8,
        "fan" to 6.1, "fei" to 6.0, "feng" to 5.8, "fu" to 6.2,
        "gai" to 6.1, "gang" to 6.0, "gen" to 6.2, "geng" to 6.1,
        "gou" to 5.8, "gu" to 5.9, "gua" to 5.0, "guai" to 5.1, "guan" to 6.4,
        "guang" to 5.7, "gui" to 5.5, "gun" to 4.6,
        "jiao" to 6.4, "jie" to 6.5, "jiong" to 4.2, "ju" to 6.1,
        "juan" to 4.9, "jue" to 6.2, "jun" to 5.2,
        "ka" to 5.5, "kang" to 5.0, "kao" to 5.5, "ken" to 5.3,
        "keng" to 4.8, "kong" to 5.8, "kou" to 5.7, "ku" to 5.4, "kua" to 4.9,
        "kuai" to 6.4, "kuan" to 5.2, "kuang" to 5.1, "kui" to 4.8, "kun" to 5.0, "kuo" to 4.9,
        "pa" to 5.5, "pai" to 5.7, "pan" to 5.3, "pang" to 5.0, "pao" to 5.4,
        "pei" to 5.5, "pen" to 4.7, "peng" to 5.8, "pi" to 5.5, "pian" to 5.6,
        "piao" to 5.3, "pie" to 4.6, "pin" to 5.6, "ping" to 6.0, "po" to 5.2, "pu" to 5.3,
        "qia" to 4.7, "qiang" to 5.6, "qiao" to 5.2, "qie" to 5.8,
        "qin" to 5.6, "qiu" to 5.7, "quan" to 6.0, "que" to 5.9, "qun" to 5.3,
        "ran" to 6.0, "rao" to 4.7, "re" to 5.8, "reng" to 5.0, "ri" to 6.0,
        "rong" to 5.6, "rou" to 5.2, "ruan" to 5.3, "rui" to 4.7, "run" to 4.7, "ruo" to 5.0,
        "sa" to 4.8, "sai" to 5.0, "sang" to 4.6, "sao" to 4.9, "se" to 5.5,
        "sen" to 4.7, "sha" to 5.3, "shai" to 4.9, "shan" to 5.7, "shao" to 6.0,
        "she" to 5.9, "shei" to 6.0, "shou" to 6.5, "shua" to 5.1, "shuai" to 5.2,
        "shuan" to 4.5, "shuang" to 5.6, "shui" to 6.3, "shun" to 5.3,
        "song" to 5.8, "sou" to 5.3, "su" to 5.7, "suan" to 6.0, "sui" to 5.8, "sun" to 5.0,
        "tai" to 6.5, "tan" to 5.6, "tang" to 5.4, "tao" to 5.6, "te" to 5.9,
        "teng" to 5.1, "tiao" to 5.9, "tie" to 5.3, "ting" to 6.3, "tou" to 5.9,
        "tu" to 5.8, "tuan" to 5.3, "tui" to 5.7, "tun" to 4.6, "tuo" to 5.3,
        "wa" to 5.2, "wai" to 5.9, "wang" to 6.5, "weng" to 4.5,
        "xiong" to 5.4, "xiu" to 5.7, "xu" to 6.2, "xuan" to 5.7, "xun" to 5.5,
        "ya" to 5.7, "yan" to 6.3, "yang" to 6.5, "ying" to 6.5,
        "yuan" to 6.3, "yue" to 6.4, "yun" to 5.8,
        "za" to 4.9, "zan" to 5.5, "zang" to 4.9, "zao" to 6.1, "ze" to 5.7,
        "zen" to 6.3, "zeng" to 5.2, "zha" to 5.3, "zhai" to 5.0, "zhan" to 5.9,
        "zhang" to 6.3, "zhao" to 6.4, "zhen" to 6.5, "zheng" to 6.4, "zhou" to 5.8,
        "zhu" to 6.4, "zhua" to 5.1, "zhuan" to 5.8, "zhuang" to 5.6, "zhui" to 5.1,
        "zhun" to 5.7, "zhuo" to 5.3, "zong" to 6.0, "zou" to 6.1, "zu" to 5.8,
        "zuan" to 4.7, "zui" to 6.5, "zun" to 4.9,
        // Rare/interjection syllables penalized
        "a" to 4.6, "e" to 4.2, "o" to 4.1, "en" to 4.5, "ei" to 3.8, "ou" to 4.0,
        "m" to 1.0, "n" to 1.0, "ng" to 0.8, "hm" to 0.8, "hng" to 0.8,
        "bong" to 1.2, "fiao" to 1.0, "chua" to 1.2, "rua" to 1.5, "den" to 1.2,
        "din" to 1.2, "tei" to 1.2, "cei" to 1.2, "len" to 1.2, "lo" to 1.5,
        "yo" to 2.0, "wong" to 1.2, "biang" to 2.2
    )

    // Valid single-letter Mandarin initials ordered by frequency per T9 digit
    private val DIGIT_INITIALS: Map<Char, List<String>> = mapOf(
        '2' to listOf("b", "c", "a"),
        '3' to listOf("d", "f", "e"),
        '4' to listOf("h", "g"),
        '5' to listOf("j", "l", "k"),
        '6' to listOf("m", "n", "o"),
        '7' to listOf("s", "q", "r", "p"),
        '8' to listOf("t"),
        '9' to listOf("z", "y", "w", "x")
    )

    // Two-letter retroflex initials mapped by T9 digits
    private val TWO_DIGIT_INITIALS: Map<String, String> = mapOf(
        "94" to "zh",
        "24" to "ch",
        "74" to "sh"
    )

    private val exactDigitsToSyllables: Map<String, List<String>>
    private val prefixDigitsToSyllables: Map<String, List<String>>

    init {
        val exactBuckets = HashMap<String, ArrayList<String>>(512)
        val prefixBuckets = HashMap<String, ArrayList<String>>(1024)
        val allSyls = ShuangpinDecoder.validSyllables

        for (syl in allSyls) {
            val digits = wordToT9Digits(syl)
            if (digits.isEmpty()) continue
            exactBuckets.getOrPut(digits) { ArrayList(4) }.add(syl)
            for (prefLen in 1 until digits.length) {
                val pref = digits.substring(0, prefLen)
                prefixBuckets.getOrPut(pref) { ArrayList(8) }.add(syl)
            }
        }

        val exactOut = HashMap<String, List<String>>(exactBuckets.size * 2)
        for ((d, list) in exactBuckets) {
            list.sortWith(
                compareByDescending<String> { syllableScore(it) }
                    .thenBy { it }
            )
            exactOut[d] = list
        }

        val prefixOut = HashMap<String, List<String>>(prefixBuckets.size * 2)
        for ((pref, list) in prefixBuckets) {
            list.sortWith(
                compareByDescending<String> { syl ->
                    // Prefer high-frequency syllables that are close in length to the typed prefix
                    val missing = (syl.length - pref.length).coerceAtLeast(1)
                    syllableScore(syl) - missing * 1.15
                }.thenBy { it.length }.thenBy { it }
            )
            prefixOut[pref] = list.take(12)
        }

        exactDigitsToSyllables = exactOut
        prefixDigitsToSyllables = prefixOut
    }

    private fun syllableScore(syl: String): Double {
        return SYLLABLE_PRIORITY[syl] ?: 4.2
    }

    /**
     * Converts a Pinyin string (with or without spaces/apostrophes, e.g. `"ni hao"` or `"zhong'guo"`)
     * into its canonical phone T9 digit sequence (`"64426"`, `"94664486"`).
     */
    fun wordToT9Digits(pinyinWithSpaces: String): String {
        if (pinyinWithSpaces.isEmpty()) return ""
        val sb = StringBuilder(pinyinWithSpaces.length)
        for (i in pinyinWithSpaces.indices) {
            val ch = pinyinWithSpaces[i]
            when {
                ch in 'a'..'z' -> sb.append(LETTER_TO_DIGIT[ch - 'a'])
                ch in 'A'..'Z' -> sb.append(LETTER_TO_DIGIT[ch - 'A'])
                ch == 'ü' || ch == 'Ü' -> sb.append('8') // v -> 8
                ch in '2'..'9' -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun exactSyllablesForDigits(digits: String): List<String> {
        return exactDigitsToSyllables[digits].orEmpty()
    }

    fun prefixSyllablesForDigits(digits: String): List<String> {
        return prefixDigitsToSyllables[digits].orEmpty()
    }

    private data class BeamState(
        val syllables: List<String>,
        val score: Double
    )

    private fun cleanT9Input(digits: String): String {
        val sb = StringBuilder(digits.length)
        var prevApos = false
        for (ch in digits) {
            when {
                ch in '2'..'9' -> {
                    sb.append(ch)
                    prevApos = false
                }
                ch == '\'' -> {
                    if (sb.isNotEmpty() && !prevApos) {
                        sb.append('\'')
                        prevApos = true
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Parses a T9 digit string (supporting explicit `'` syllable delimiters and optional locked
     * syllable prefixes tapped from the sidebar) into left-rail syllable choices and top-16
     * Viterbi candidate Pinyin paths.
     */
    fun parse(
        digits: String,
        lockedSyllables: List<String> = emptyList()
    ): T9ParseResult {
        val cleanDigits = cleanT9Input(digits)
        val hasExplicitDelimiter = cleanDigits.contains('\'')
        val cleanLocked = lockedSyllables
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        if (cleanDigits.isEmpty() && cleanLocked.isEmpty()) {
            return T9ParseResult(
                digits = "",
                lockedSyllables = emptyList(),
                remainingDigits = "",
                sidebarSyllables = emptyList(),
                candidatePinyinPaths = emptyList(),
                bestDisplayPreedit = "",
                hasExplicitDelimiter = false
            )
        }

        val (lockedChunks, consumedOffset) = computeLockedChunksAndOffset(cleanDigits, cleanLocked)
        val remaining = if (consumedOffset >= cleanDigits.length) {
            ""
        } else {
            cleanDigits.substring(consumedOffset).trimStart('\'')
        }

        return finalizeParse(
            cleanDigits = cleanDigits,
            cleanLocked = cleanLocked,
            lockedChunks = lockedChunks,
            remaining = remaining,
            hasExplicitDelimiter = hasExplicitDelimiter
        )
    }

    /**
     * Parses a T9 digit string while honoring each locked sidebar option's exact [T9SyllableOption.digitLength]
     * (accounting for any `'` delimiter characters skipped between segments).
     *
     * Example: locking partial `"zhong"` (`digitLength = 4` from `"9466"`) and then typing `"486"`
     * consumes exactly 4 digits and leaves `"486"` -> `["zhong", "guo"]`.
     */
    fun parseWithLockedOptions(
        digits: String,
        lockedOptions: List<T9SyllableOption>
    ): T9ParseResult {
        val cleanDigits = cleanT9Input(digits)
        val hasExplicitDelimiter = cleanDigits.contains('\'')
        val validOptions = lockedOptions.filter { it.syllable.isNotBlank() }
        val cleanLocked = validOptions.map { it.syllable.trim().lowercase(Locale.ROOT) }

        if (cleanDigits.isEmpty() && cleanLocked.isEmpty()) {
            return T9ParseResult(
                digits = "",
                lockedSyllables = emptyList(),
                remainingDigits = "",
                sidebarSyllables = emptyList(),
                candidatePinyinPaths = emptyList(),
                bestDisplayPreedit = "",
                hasExplicitDelimiter = false,
                lockedDigitChunks = emptyList()
            )
        }

        var pos = 0
        val lockedChunks = ArrayList<String>(validOptions.size)
        for (opt in validOptions) {
            while (pos < cleanDigits.length && cleanDigits[pos] == '\'') {
                pos++
            }
            var toEat = opt.digitLength.coerceAtLeast(0)
            val chunkSb = StringBuilder(toEat.coerceAtLeast(1))
            while (pos < cleanDigits.length && toEat > 0) {
                val ch = cleanDigits[pos]
                if (ch != '\'') {
                    chunkSb.append(ch)
                    toEat--
                }
                pos++
            }
            while (pos < cleanDigits.length && cleanDigits[pos] == '\'') {
                pos++
            }
            val resolvedChunk = if (chunkSb.isNotEmpty()) {
                chunkSb.toString()
            } else {
                opt.digits.filter { it in '2'..'9' }.ifEmpty { wordToT9Digits(opt.syllable) }
            }
            lockedChunks.add(resolvedChunk)
        }
        while (pos < cleanDigits.length && cleanDigits[pos] == '\'') {
            pos++
        }
        val remaining = if (pos >= cleanDigits.length) "" else cleanDigits.substring(pos)

        return finalizeParse(
            cleanDigits = cleanDigits,
            cleanLocked = cleanLocked,
            lockedChunks = lockedChunks,
            remaining = remaining,
            hasExplicitDelimiter = hasExplicitDelimiter
        )
    }

    private fun finalizeParse(
        cleanDigits: String,
        cleanLocked: List<String>,
        lockedChunks: List<String>,
        remaining: String,
        hasExplicitDelimiter: Boolean
    ): T9ParseResult {
        if (remaining.isEmpty()) {
            val paths = if (cleanLocked.isNotEmpty()) listOf(cleanLocked) else emptyList()
            val sidebar = if (cleanLocked.isEmpty()) {
                emptyList()
            } else {
                val lastSlot = cleanLocked.lastIndex
                val prefixLockedOptions = (0 until lastSlot).map { idx ->
                    val syl = cleanLocked[idx]
                    val chunk = lockedChunks.getOrElse(idx) { wordToT9Digits(syl) }
                    T9SyllableOption(
                        syllable = syl,
                        digitLength = chunk.length.coerceAtLeast(1),
                        digits = chunk,
                        isLocked = true,
                        lockSlotIndex = idx
                    )
                }
                val chosenLastSyl = cleanLocked[lastSlot]
                val lastChunk = lockedChunks.getOrElse(lastSlot) { wordToT9Digits(chosenLastSyl) }
                val currentLockedOpt = T9SyllableOption(
                    syllable = chosenLastSyl,
                    digitLength = lastChunk.length.coerceAtLeast(1),
                    digits = lastChunk,
                    isLocked = true,
                    lockSlotIndex = lastSlot
                )
                val altOptions = if (lastChunk.isNotEmpty()) {
                    buildSidebarOptions(lastChunk, chosenLastSyl)
                        .filter { it.syllable != chosenLastSyl }
                        .map { alt -> alt.copy(isLocked = false, lockSlotIndex = lastSlot) }
                } else {
                    emptyList()
                }
                prefixLockedOptions + currentLockedOpt + altOptions
            }
            return T9ParseResult(
                digits = cleanDigits,
                lockedSyllables = cleanLocked,
                remainingDigits = "",
                sidebarSyllables = sidebar,
                candidatePinyinPaths = paths,
                bestDisplayPreedit = cleanLocked.joinToString("'"),
                hasExplicitDelimiter = hasExplicitDelimiter,
                lockedDigitChunks = lockedChunks
            )
        }

        val tailPaths = if (remaining.contains('\'')) {
            val segments = remaining.split('\'').filter { it.isNotEmpty() }
            decodeSegmentedPaths(segments, beamWidth = 20)
        } else {
            decodeViterbiPaths(remaining, beamWidth = 16)
        }

        val fullPaths = if (cleanLocked.isEmpty()) {
            tailPaths
        } else {
            tailPaths.map { tail -> cleanLocked + tail }
        }

        val bestFirstSyl = tailPaths.firstOrNull()?.firstOrNull()
        val firstSegment = remaining.substringBefore('\'')
        val unlockedSidebar = buildSidebarOptions(firstSegment, bestFirstSyl)
        val sidebar = if (cleanLocked.isEmpty()) {
            unlockedSidebar
        } else {
            val lockedPrefixOptions = cleanLocked.mapIndexed { idx, syl ->
                val chunk = lockedChunks.getOrElse(idx) { wordToT9Digits(syl) }
                T9SyllableOption(
                    syllable = syl,
                    digitLength = chunk.length.coerceAtLeast(1),
                    digits = chunk,
                    isLocked = true,
                    lockSlotIndex = idx
                )
            }
            lockedPrefixOptions + unlockedSidebar
        }

        val displayPreedit = if (fullPaths.isNotEmpty()) {
            fullPaths[0].joinToString("'")
        } else {
            (cleanLocked + remaining).joinToString("'")
        }

        return T9ParseResult(
            digits = cleanDigits,
            lockedSyllables = cleanLocked,
            remainingDigits = remaining,
            sidebarSyllables = sidebar,
            candidatePinyinPaths = fullPaths,
            bestDisplayPreedit = displayPreedit,
            hasExplicitDelimiter = hasExplicitDelimiter,
            lockedDigitChunks = lockedChunks
        )
    }

    private fun computeLockedChunksAndOffset(
        cleanDigits: String,
        lockedSyllables: List<String>
    ): Pair<List<String>, Int> {
        if (lockedSyllables.isEmpty()) return emptyList<String>() to 0
        if (cleanDigits.isEmpty()) {
            return lockedSyllables.map { wordToT9Digits(it) } to 0
        }
        var offset = 0
        val chunks = ArrayList<String>(lockedSyllables.size)
        for (syl in lockedSyllables) {
            while (offset < cleanDigits.length && cleanDigits[offset] == '\'') {
                offset++
            }
            val sylDigits = wordToT9Digits(syl)
            if (offset >= cleanDigits.length) {
                chunks.add(sylDigits)
                continue
            }
            if (sylDigits.isEmpty()) {
                chunks.add("")
                continue
            }
            val remDigitOnly = cleanDigits.substring(offset).filter { it in '2'..'9' }
            val digitsToEat = when {
                remDigitOnly.startsWith(sylDigits) -> sylDigits.length
                sylDigits.startsWith(remDigitOnly) -> remDigitOnly.length
                else -> min(sylDigits.length, remDigitOnly.length)
            }
            var eaten = 0
            val chunkSb = StringBuilder(digitsToEat.coerceAtLeast(1))
            while (offset < cleanDigits.length && eaten < digitsToEat) {
                val ch = cleanDigits[offset]
                if (ch != '\'') {
                    chunkSb.append(ch)
                    eaten++
                }
                offset++
            }
            while (offset < cleanDigits.length && cleanDigits[offset] == '\'') {
                offset++
            }
            chunks.add(if (chunkSb.isNotEmpty()) chunkSb.toString() else sylDigits)
        }
        return chunks to offset.coerceIn(0, cleanDigits.length)
    }

    private fun decodeSegmentedPaths(
        segments: List<String>,
        beamWidth: Int = 20
    ): List<List<String>> {
        if (segments.isEmpty()) return emptyList()
        if (segments.size == 1) return decodeViterbiPaths(segments[0], beamWidth = beamWidth)

        val segBeam = if (segments.size <= 2) 12 else 8
        var combined: List<BeamState> = listOf(BeamState(emptyList(), 0.0))

        for (seg in segments) {
            val segStates = decodeViterbiStates(seg, beamWidth = segBeam)
            if (segStates.isEmpty()) continue
            val next = ArrayList<BeamState>(min(combined.size * segStates.size, 160))
            for (base in combined) {
                for (st in segStates) {
                    next.add(BeamState(base.syllables + st.syllables, base.score + st.score))
                }
            }
            next.sortByDescending { it.score }
            val deduped = ArrayList<BeamState>(beamWidth)
            val seen = HashSet<String>(beamWidth * 2)
            for (st in next) {
                val key = st.syllables.joinToString(" ")
                if (seen.add(key)) {
                    deduped.add(st)
                    if (deduped.size >= beamWidth) break
                }
            }
            combined = deduped
        }

        return combined.map { it.syllables }.filter { it.isNotEmpty() }
    }

    private fun buildSidebarOptions(
        remainingDigits: String,
        bestFirstSyllable: String?
    ): List<T9SyllableOption> {
        if (remainingDigits.isEmpty()) return emptyList()

        data class ScoredOption(
            val option: T9SyllableOption,
            val rankScore: Double
        )

        val seen = HashSet<String>(24)
        val scored = ArrayList<ScoredOption>(24)
        val maxLen = min(6, remainingDigits.length)

        // 1. Exact syllable matches for prefixes of remainingDigits (longest valid prefixes prioritized)
        for (len in maxLen downTo 1) {
            val sub = remainingDigits.substring(0, len)
            val exacts = exactDigitsToSyllables[sub].orEmpty()
            for (syl in exacts) {
                if (!seen.add(syl)) continue
                val baseFreq = syllableScore(syl)
                val singleLetterPenalty = if (len == 1 && syl !in setOf("a", "e", "o")) -4.5 else 0.0
                val bestBoost = if (syl == bestFirstSyllable) 6.0 else 0.0
                val rankScore = len * 5.0 + baseFreq + singleLetterPenalty + bestBoost
                scored.add(ScoredOption(T9SyllableOption(syl, len, sub), rankScore))
            }
        }

        // 2. Partial syllable prefix completions when remainingDigits (len 2..5) is a prefix of longer syllables
        //    e.g., `"9466"` -> `"zhong"`, `"yong"`, `"xiong"`
        if (remainingDigits.length in 2..5) {
            val partials = prefixDigitsToSyllables[remainingDigits].orEmpty()
            for (syl in partials.take(6)) {
                if (!seen.add(syl)) continue
                val missing = (syl.length - remainingDigits.length).coerceAtLeast(1)
                val bestBoost = if (syl == bestFirstSyllable) 5.5 else 0.0
                val rankScore = remainingDigits.length * 4.2 + syllableScore(syl) - missing * 1.5 + bestBoost
                scored.add(
                    ScoredOption(
                        T9SyllableOption(syl, remainingDigits.length, remainingDigits),
                        rankScore
                    )
                )
            }
        }

        // 3. Retroflex initial option (`94` -> `zh`, `24` -> `ch`, `74` -> `sh`)
        if (remainingDigits.length >= 2) {
            val d2 = remainingDigits.substring(0, 2)
            val retro = TWO_DIGIT_INITIALS[d2]
            if (retro != null && seen.add(retro)) {
                scored.add(
                    ScoredOption(
                        T9SyllableOption(retro, 2, d2),
                        2 * 4.0 + 4.8
                    )
                )
            }
        }

        // 4. Single-digit initials fallback when nothing longer exists
        if (scored.isEmpty()) {
            val d1 = remainingDigits[0]
            val inits = DIGIT_INITIALS[d1].orEmpty()
            inits.forEachIndexed { idx, initSyl ->
                if (seen.add(initSyl)) {
                    scored.add(
                        ScoredOption(
                            T9SyllableOption(initSyl, 1, d1.toString()),
                            5.0 - idx * 0.5
                        )
                    )
                }
            }
        }

        scored.sortByDescending { it.rankScore }
        return scored.take(18).map { it.option }
    }

    private fun decodeViterbiPaths(
        digits: String,
        beamWidth: Int = 16
    ): List<List<String>> {
        return decodeViterbiStates(digits, beamWidth).map { it.syllables }
    }

    private fun decodeViterbiStates(
        digits: String,
        beamWidth: Int = 16
    ): List<BeamState> {
        val n = digits.length
        if (n == 0) return emptyList()

        val dp = Array<ArrayList<BeamState>>(n + 1) { ArrayList() }
        dp[0].add(BeamState(emptyList(), 0.0))

        for (i in 0 until n) {
            val currentStates = dp[i]
            if (currentStates.isEmpty()) continue
            currentStates.sortByDescending { it.score }
            val activeBeam = if (currentStates.size > beamWidth) {
                currentStates.subList(0, beamWidth)
            } else {
                currentStates
            }

            val maxW = min(6, n - i)
            var hadAnyTransition = false

            // 1. Exact syllable transitions
            for (w in maxW downTo 1) {
                val sub = digits.substring(i, i + w)
                val syls = exactDigitsToSyllables[sub] ?: continue
                hadAnyTransition = true
                val takeCount = if (w == 1) min(2, syls.size) else min(6, syls.size)
                for (k in 0 until takeCount) {
                    val syl = syls[k]
                    val freq = syllableScore(syl)
                    val lenReward = when (w) {
                        1 -> if (syl in setOf("a", "e", "o")) -1.5 else -6.5
                        2 -> 6.2
                        3 -> 11.4
                        4 -> 16.5
                        5 -> 21.8
                        else -> 26.5
                    }
                    val stepScore = lenReward + freq * 0.65 - 2.2
                    val nextList = dp[i + w]
                    for (st in activeBeam) {
                        nextList.add(BeamState(st.syllables + syl, st.score + stepScore))
                    }
                }
            }

            // 2. Partial trailing syllable completions & trailing consonant initials (only at tail `i..n`)
            val remLen = n - i
            if (remLen in 1..5) {
                val tailDigits = digits.substring(i, n)

                // 2a. Full-syllable completion of a partial multi-digit tail (e.g., `"9466"` -> `"zhong"`)
                //     Keep strictly below exact syllable matches of the same digit length so `"426"` prefers `"hao"` over incomplete `"gang"`.
                if (remLen >= 2) {
                    val hasExactForTail = exactDigitsToSyllables.containsKey(tailDigits)
                    val completions = prefixDigitsToSyllables[tailDigits].orEmpty()
                    val takeComp = min(4, completions.size)
                    for (k in 0 until takeComp) {
                        val compSyl = completions[k]
                        val missing = (compSyl.length - remLen).coerceAtLeast(1)
                        val exactBaseReward = when (remLen) {
                            2 -> 6.2
                            3 -> 11.4
                            4 -> 16.5
                            else -> 21.8
                        }
                        val partialPenalty = if (hasExactForTail) 4.2 else 0.8
                        val stepScore = exactBaseReward - partialPenalty +
                            syllableScore(compSyl) * 0.58 - missing * 1.45 - 2.4
                        val nextList = dp[n]
                        for (st in activeBeam) {
                            nextList.add(BeamState(st.syllables + compSyl, st.score + stepScore))
                        }
                        hadAnyTransition = true
                    }
                }

                // 2b. Trailing 2-digit retroflex initial (`zh`/`ch`/`sh`)
                if (remLen == 2) {
                    val retro = TWO_DIGIT_INITIALS[tailDigits]
                    if (retro != null) {
                        val stepScore = 7.4 - 2.2
                        val nextList = dp[n]
                        for (st in activeBeam) {
                            nextList.add(BeamState(st.syllables + retro, st.score + stepScore))
                        }
                        hadAnyTransition = true
                    }
                }

                // 2c. Trailing 1-digit initial (`"644"` -> `["ni", "h"]`, `["ni", "g"]`)
                if (remLen == 1) {
                    val inits = DIGIT_INITIALS[tailDigits[0]].orEmpty()
                    inits.forEachIndexed { idx, initLetter ->
                        val stepScore = 3.2 - idx * 0.35 - 2.2
                        val nextList = dp[n]
                        for (st in activeBeam) {
                            nextList.add(BeamState(st.syllables + initLetter, st.score + stepScore))
                        }
                        hadAnyTransition = true
                    }
                }
            }

            // 3. Mid-string consonant-only transition (for jianpin-like T9 initials e.g. `94` = `z`+`g`? No, `94` is `zg` -> `z`(9)+`g`(4)!)
            // Allow 1-digit initial step at lower score so abbreviations like `94` (`zg`) or `25` (`bj`) still have a path if needed
            if (remLen >= 2) {
                val d1 = digits[i]
                val inits = DIGIT_INITIALS[d1].orEmpty()
                val topInits = if (hadAnyTransition) inits.take(2) else inits
                topInits.forEachIndexed { idx, initLetter ->
                    val stepScore = -2.8 - idx * 0.4
                    val nextList = dp[i + 1]
                    for (st in activeBeam) {
                        nextList.add(BeamState(st.syllables + initLetter, st.score + stepScore))
                    }
                }
            }
        }

        val finalStates = dp[n]
        if (finalStates.isEmpty()) return emptyList()
        finalStates.sortByDescending { it.score }

        val deduped = ArrayList<BeamState>(beamWidth)
        val seen = HashSet<String>(beamWidth * 2)
        for (st in finalStates) {
            val key = st.syllables.joinToString(" ")
            if (seen.add(key)) {
                deduped.add(st)
                if (deduped.size >= beamWidth) break
            }
        }
        return deduped
    }
}
