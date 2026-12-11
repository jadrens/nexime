package dev.nexime.ime

import kotlin.math.min

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Pure-JVM Chinese Calendar & Universal `v`-Mode Engine (zero Android UI dependencies):
 * 1. [ChineseCalendarLogic]: 1900–2100 Chinese Lunar Calendar (`农历`), 24 Solar Terms (`二十四节气`),
 *    Chinese numeral dates (`二〇二六年十一月二十九日`), and tone-marked Pinyin (`yan4` -> `yàn`).
 * 2. [NeximeVModeEngine]: Universal `v` mode (arithmetic calculator, RMB/Chinese numerals, date formatter).
 */

data class LunarDateInfo(
    val lunarYear: Int,
    val lunarMonth: Int,
    val lunarDay: Int,
    val isLeapMonth: Boolean,
    val ganZhiYear: String,
    val zodiac: String,
    val lunarMonthName: String,
    val lunarDayName: String,
    val fullLunarText: String,
    val shortLunarText: String
)

data class SolarTermInfo(
    val todayTerm: String?,
    val nextTermName: String,
    val nextTermMonth: Int,
    val nextTermDay: Int,
    val daysUntilNext: Int,
    val nextSolarTermHint: CandidateCaption
)

object ChineseCalendarLogic {

    private const val MIN_YEAR = 1900
    private const val MAX_YEAR = 2100

    private val LUNAR_EPOCH_DATE: LocalDate = LocalDate.of(1900, 1, 31)

    /**
     * Standard 1900–2100 (201 entries) bit-packed Chinese Lunar Calendar table:
     * - Bits 0..3 (`info and 0xF`): leap month number (1..12, or 0 if none)
     * - Bit 16 (`info and 0x10000`): 1 = 30-day leap month, 0 = 29-day leap month
     * - Bits 15..4 (`info and (0x10000 shr m)` for `m in 1..12`): 1 = 30-day month, 0 = 29-day month
     */
    private val LUNAR_INFO: IntArray = intArrayOf(
        0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2,
        0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977,
        0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970,
        0x06566, 0x0d4a0, 0x0ea50, 0x06e95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950,
        0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557,
        0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0,
        0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0,
        0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6,
        0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570,
        0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x055c0, 0x0ab60, 0x096d5, 0x092e0,
        0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5,
        0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930,
        0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530,
        0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45,
        0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0,
        0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06b20, 0x1a6c4, 0x0aae0,
        0x0a2e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4,
        0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0,
        0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160,
        0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252,
        0x0d520
    )

    private val HEAVENLY_STEMS = arrayOf("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸")
    private val EARTHLY_BRANCHES = arrayOf("子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥")
    private val ZODIAC_ANIMALS = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")

    private val LUNAR_MONTH_NAMES = arrayOf(
        "", "正月", "二月", "三月", "四月", "五月", "六月",
        "七月", "八月", "九月", "十月", "冬月", "腊月"
    )

    private val LUNAR_DAY_NAMES = arrayOf(
        "",
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十"
    )

    private val SOLAR_TERM_NAMES = arrayOf(
        "小寒", "大寒", "立春", "雨水", "惊蛰", "春分",
        "清明", "谷雨", "立夏", "小满", "芒种", "夏至",
        "小暑", "大暑", "立秋", "处暑", "白露", "秋分",
        "寒露", "霜降", "立冬", "小雪", "大雪", "冬至"
    )

    /** Minute offsets from 1900-01-06 02:05:00 UTC+8 (CST) for each of the 24 solar terms. */
    private val SOLAR_TERM_MINUTE_OFFSETS = longArrayOf(
        0L, 21208L, 42467L, 63836L, 85337L, 107014L,
        128867L, 150921L, 173149L, 195551L, 218072L, 240693L,
        263343L, 285989L, 308563L, 331033L, 353350L, 375494L,
        397447L, 419210L, 440795L, 462224L, 483532L, 504758L
    )

    private val CHINA_ZONE_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

    /** 1900-01-06T02:05:00+08:00 (Beijing Time Xiao Han epoch) in UTC epoch milliseconds. */
    private const val SOLAR_TERM_BASE_EPOCH_MS = -2208578100000L
    private const val TROPICAL_YEAR_MS = 31556925974.7

    private val DATE_NUMERAL_DIGITS = charArrayOf('〇', '一', '二', '三', '四', '五', '六', '七', '八', '九')
    private val WEEKDAY_ZH = arrayOf("一", "二", "三", "四", "五", "六", "日") // ISO 1=Mon..7=Sun

    private val TONE_MARKS: Map<Char, CharArray> = mapOf(
        'a' to charArrayOf('ā', 'á', 'ǎ', 'à', 'a'),
        'e' to charArrayOf('ē', 'é', 'ě', 'è', 'e'),
        'i' to charArrayOf('ī', 'í', 'ǐ', 'ì', 'i'),
        'o' to charArrayOf('ō', 'ó', 'ǒ', 'ò', 'o'),
        'u' to charArrayOf('ū', 'ú', 'ǔ', 'ù', 'u'),
        'ü' to charArrayOf('ǖ', 'ǘ', 'ǚ', 'ǜ', 'ü')
    )

    private fun leapMonthOfYear(year: Int): Int = LUNAR_INFO[year - MIN_YEAR] and 0x0F

    private fun leapMonthDays(year: Int): Int {
        return if (leapMonthOfYear(year) != 0) {
            if ((LUNAR_INFO[year - MIN_YEAR] and 0x10000) != 0) 30 else 29
        } else {
            0
        }
    }

    private fun monthDays(year: Int, month: Int): Int {
        return if ((LUNAR_INFO[year - MIN_YEAR] and (0x10000 shr month)) != 0) 30 else 29
    }

    private fun yearDays(year: Int): Int {
        var sum = 348
        val info = LUNAR_INFO[year - MIN_YEAR]
        var mask = 0x8000
        while (mask > 0x08) {
            if ((info and mask) != 0) sum += 1
            mask = mask shr 1
        }
        return sum + leapMonthDays(year)
    }

    /**
     * Converts a Gregorian `(year, month, day)` in `1900..2100` to exact Chinese Lunar date info.
     */
    fun solarToLunar(year: Int, month: Int, day: Int): LunarDateInfo? {
        if (year !in MIN_YEAR..MAX_YEAR || month !in 1..12 || day !in 1..31) return null
        val target = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        var offset = ChronoUnit.DAYS.between(LUNAR_EPOCH_DATE, target).toInt()
        if (offset < 0) return null

        var lunarYear = MIN_YEAR
        while (lunarYear <= MAX_YEAR && offset > 0) {
            val daysInYear = yearDays(lunarYear)
            if (offset < daysInYear) break
            offset -= daysInYear
            lunarYear++
        }
        if (lunarYear > MAX_YEAR) return null

        var lunarMonth = 1
        var isLeap = false
        val leapMonth = leapMonthOfYear(lunarYear)
        for (m in 1..12) {
            val regDays = monthDays(lunarYear, m)
            if (offset < regDays) {
                lunarMonth = m
                isLeap = false
                break
            }
            offset -= regDays
            if (leapMonth > 0 && m == leapMonth) {
                val leapDays = leapMonthDays(lunarYear)
                if (offset < leapDays) {
                    lunarMonth = m
                    isLeap = true
                    break
                }
                offset -= leapDays
            }
        }
        val lunarDay = offset + 1
        if (lunarMonth !in 1..12 || lunarDay !in 1..30) return null

        val stem = HEAVENLY_STEMS[(lunarYear - 4).mod(10)]
        val branch = EARTHLY_BRANCHES[(lunarYear - 4).mod(12)]
        val ganZhiYear = "${stem}${branch}年"
        val zodiac = ZODIAC_ANIMALS[(lunarYear - 4).mod(12)]
        val monthName = (if (isLeap) "闰" else "") + LUNAR_MONTH_NAMES[lunarMonth]
        val dayName = LUNAR_DAY_NAMES[lunarDay]
        val fullLunarText = "$ganZhiYear$monthName$dayName"
        val shortLunarText = "农历$monthName$dayName"

        return LunarDateInfo(
            lunarYear = lunarYear,
            lunarMonth = lunarMonth,
            lunarDay = lunarDay,
            isLeapMonth = isLeap,
            ganZhiYear = ganZhiYear,
            zodiac = zodiac,
            lunarMonthName = monthName,
            lunarDayName = dayName,
            fullLunarText = fullLunarText,
            shortLunarText = shortLunarText
        )
    }

    private fun solarTermDate(year: Int, termIndex: Int): LocalDate {
        val epochMs = (TROPICAL_YEAR_MS * (year - MIN_YEAR)).toLong() +
            SOLAR_TERM_MINUTE_OFFSETS[termIndex] * 60_000L +
            SOLAR_TERM_BASE_EPOCH_MS
        return Instant.ofEpochMilli(epochMs).atOffset(CHINA_ZONE_OFFSET).toLocalDate()
    }

    /**
     * Returns the exact 24 Solar Term name (`小寒..冬至`) if `(year, month, day)` falls on one, else `null`.
     */
    fun getSolarTerm(year: Int, month: Int, day: Int): String? {
        if (year !in MIN_YEAR..MAX_YEAR || month !in 1..12 || day !in 1..31) return null
        val target = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        val firstIdx = (month - 1) * 2
        for (idx in firstIdx..(firstIdx + 1)) {
            if (solarTermDate(year, idx) == target) {
                return SOLAR_TERM_NAMES[idx]
            }
        }
        return null
    }

    /**
     * Returns today's solar term (if exact) AND the upcoming solar term with countdown hint.
     */
    fun getSolarTermInfo(year: Int, month: Int, day: Int): SolarTermInfo? {
        if (year !in MIN_YEAR..MAX_YEAR || month !in 1..12 || day !in 1..31) return null
        val target = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        var todayTerm: String? = null
        var nextName = SOLAR_TERM_NAMES[0]
        var nextDate = solarTermDate(min(year + 1, MAX_YEAR), 0)

        for (i in SOLAR_TERM_NAMES.indices) {
            val d = solarTermDate(year, i)
            if (d == target) {
                todayTerm = SOLAR_TERM_NAMES[i]
            } else if (d.isAfter(target)) {
                nextName = SOLAR_TERM_NAMES[i]
                nextDate = d
                break
            }
        }
        val daysUntil = ChronoUnit.DAYS.between(target, nextDate).toInt().coerceAtLeast(1)
        val hint = if (todayTerm != null) {
            CandidateCaption(R.string.service_solar_term_today_next, listOf(todayTerm, nextName, nextDate.monthValue, nextDate.dayOfMonth))
        } else {
            CandidateCaption(R.string.service_solar_term_countdown, listOf(nextName, nextDate.monthValue, nextDate.dayOfMonth, daysUntil))
        }
        return SolarTermInfo(
            todayTerm = todayTerm,
            nextTermName = nextName,
            nextTermMonth = nextDate.monthValue,
            nextTermDay = nextDate.dayOfMonth,
            daysUntilNext = daysUntil,
            nextSolarTermHint = hint
        )
    }

    /**
     * Formats `(year, month, day)` into traditional Chinese numeral date (`二〇二六年十一月二十九日`).
     */
    fun formatChineseNumeralDate(year: Int, month: Int, day: Int): String {
        val yearStr = buildString(4) {
            for (ch in year.toString()) {
                val d = ch - '0'
                append(if (d in 0..9) DATE_NUMERAL_DIGITS[d] else ch)
            }
        }
        val monthStr = formatSmallChineseOrdinal(month)
        val dayStr = formatSmallChineseOrdinal(day)
        return "${yearStr}年${monthStr}月${dayStr}日"
    }

    private fun formatSmallChineseOrdinal(n: Int): String = when {
        n <= 0 -> "〇"
        n < 10 -> DATE_NUMERAL_DIGITS[n].toString()
        n == 10 -> "十"
        n < 20 -> "十${DATE_NUMERAL_DIGITS[n - 10]}"
        n % 10 == 0 -> "${DATE_NUMERAL_DIGITS[n / 10]}十"
        else -> "${DATE_NUMERAL_DIGITS[n / 10]}十${DATE_NUMERAL_DIGITS[n % 10]}"
    }

    fun formatWeekdayZh(year: Int, month: Int, day: Int): String {
        val date = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return ""
        val idx = (date.dayOfWeek.value - 1).coerceIn(0, 6)
        return "星期${WEEKDAY_ZH[idx]}"
    }

    /**
     * Converts numbered Pinyin readings into tone-marked Unicode Pinyin:
     * `"yan4"` -> `"yàn"`, `"da2"` -> `"dá"`, `"miao3"` -> `"miǎo"`,
     * `"lv4"` -> `"lǜ"`, `"yi1,yi2,yi4"` -> `"yī / yí / yì"`.
     */
    fun formatToneMarkPinyin(numbered: String): String {
        if (numbered.isBlank()) return ""
        val parts = numbered.split(',', ';', '/', ' ', '\t')
        val out = LinkedHashSet<String>(parts.size)
        for (raw in parts) {
            val token = raw.trim().lowercase(Locale.ROOT)
            if (token.isEmpty()) continue
            val formatted = formatSingleToneSyllable(token)
            if (formatted.isNotEmpty()) {
                out.add(formatted)
            }
        }
        return out.joinToString(" / ")
    }

    private fun formatSingleToneSyllable(token: String): String {
        val last = token.last()
        val tone = if (last in '1'..'5') last - '0' else 0
        val baseRaw = if (tone != 0) token.dropLast(1) else token
        if (baseRaw.isEmpty()) return ""
        val base = baseRaw.replace("u:", "ü").replace('v', 'ü')
        if (tone == 0 || tone == 5) return base

        val markIndex = findToneMarkVowelIndex(base)
        if (markIndex < 0) return base
        val vowel = base[markIndex]
        val marked = TONE_MARKS[vowel]?.getOrNull(tone - 1) ?: vowel
        return buildString(base.length) {
            append(base, 0, markIndex)
            append(marked)
            if (markIndex + 1 < base.length) {
                append(base, markIndex + 1, base.length)
            }
        }
    }

    private fun findToneMarkVowelIndex(syl: String): Int {
        val aIdx = syl.indexOf('a')
        if (aIdx >= 0) return aIdx
        val eIdx = syl.indexOf('e')
        if (eIdx >= 0) return eIdx
        val ouIdx = syl.indexOf("ou")
        if (ouIdx >= 0) return ouIdx
        for (i in syl.lastIndex downTo 0) {
            val ch = syl[i]
            if (ch == 'i' || ch == 'o' || ch == 'u' || ch == 'ü') {
                return i
            }
        }
        return -1
    }
}

object NeximeVModeEngine {

    private val DATE_REGEX = Regex("^(\\d{4})[.\\-/](\\d{1,2})[.\\-/](\\d{1,2})$")
    private val PURE_NUMBER_REGEX = Regex("^\\d+(\\.\\d+)?$")
    private val INT_NUMBER_REGEX = Regex("^\\d{1,16}$")
    private val MATH_OPERATOR_CHARS = charArrayOf('+', '-', '*', '/', '%', '^', '(')

    private val LOWER_DIGITS = arrayOf("零", "一", "二", "三", "四", "五", "六", "七", "八", "九")
    private val LOWER_UNITS = arrayOf("", "十", "百", "千")
    private val UPPER_DIGITS = arrayOf("零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖")
    private val UPPER_UNITS = arrayOf("", "拾", "佰", "仟")
    private val BIG_UNITS = arrayOf("", "万", "亿", "兆")

    fun queryVMode(rawInput: String): List<RichCandidate> {
        if (!rawInput.startsWith("v")) return emptyList()
        if (rawInput == "v") {
            return listOf(
                RichCandidate(
                    id = "v_mode_help",
                    text = "v+算式/数字/日期",
                    displayCaption = CandidateCaption(R.string.service_v_mode_help),
                    comment = "v123*456 / v1234.56 / v2026.11.29",
                    score = 260.0,
                    source = "smart_v",
                    action = CandidateAction(type = CandidateActionType.NOOP)
                )
            )
        }

        val body = rawInput.substring(1)
            .replace('。', '.')
            .replace('×', '*')
            .replace('÷', '/')
            .replace('（', '(')
            .replace('）', ')')
            .trim()
        if (body.isEmpty()) return emptyList()

        // 1. Date mode (`v2026.11.29`, `v2026-11-29`, `v2026/11/29`)
        DATE_REGEX.matchEntire(body)?.let { match ->
            val year = match.groupValues[1].toIntOrNull() ?: return@let
            val month = match.groupValues[2].toIntOrNull() ?: return@let
            val day = match.groupValues[3].toIntOrNull() ?: return@let
            if (year in 1900..2100 && month in 1..12 && day in 1..31 &&
                runCatching { LocalDate.of(year, month, day) }.getOrNull() != null
            ) {
                val out = ArrayList<RichCandidate>(6)
                out.add(
                    RichCandidate(
                        id = "v_date_zh",
                        text = "${year}年${month}月${day}日",
                        caption = CandidateCaption(R.string.service_chinese_date),
                        score = 260.0,
                        source = "smart_v"
                    )
                )
                out.add(
                    RichCandidate(
                        id = "v_date_num",
                        text = ChineseCalendarLogic.formatChineseNumeralDate(year, month, day),
                        caption = CandidateCaption(R.string.service_han_date),
                        score = 256.0,
                        source = "smart_v"
                    )
                )
                out.add(
                    RichCandidate(
                        id = "v_date_iso",
                        text = String.format(Locale.US, "%04d-%02d-%02d", year, month, day),
                        caption = CandidateCaption(R.string.service_standard_date),
                        score = 252.0,
                        source = "smart_v"
                    )
                )
                val weekday = ChineseCalendarLogic.formatWeekdayZh(year, month, day)
                if (weekday.isNotEmpty()) {
                    out.add(
                        RichCandidate(
                            id = "v_date_week",
                            text = weekday,
                            caption = CandidateCaption(R.string.service_weekday),
                            score = 248.0,
                            source = "smart_v"
                        )
                    )
                }
                ChineseCalendarLogic.solarToLunar(year, month, day)?.let { lunar ->
                    out.add(
                        RichCandidate(
                            id = "v_date_lunar",
                            text = "${lunar.shortLunarText} (${lunar.ganZhiYear})",
                            caption = CandidateCaption(R.string.service_zodiac_year, listOf(lunar.zodiac)),
                            score = 244.0,
                            source = "smart_v"
                        )
                    )
                }
                ChineseCalendarLogic.getSolarTerm(year, month, day)?.let { term ->
                    out.add(
                        RichCandidate(
                            id = "v_date_term",
                            text = term,
                            caption = CandidateCaption(R.string.service_solar_terms),
                            score = 240.0,
                            source = "smart_v"
                        )
                    )
                }
                return out
            }
        }

        // 2. Arithmetic mode (`v123*456`, `v(12+8)/4`, `v2^10`)
        if (body.indexOfAny(MATH_OPERATOR_CHARS) >= 0 && body.length <= 128) {
            val value = SafeMathEvaluator.evaluate(body)
            if (value != null && value.isFinite()) {
                val formatted = SafeMathEvaluator.formatNumber(value)
                val out = ArrayList<RichCandidate>(4)
                out.add(
                    RichCandidate(
                        id = "v_calc_val",
                        text = formatted,
                        caption = CandidateCaption(R.string.service_calc_result),
                        score = 260.0,
                        source = "smart_v"
                    )
                )
                out.add(
                    RichCandidate(
                        id = "v_calc_eq",
                        text = "$body=$formatted",
                        caption = CandidateCaption(R.string.service_with_expression),
                        score = 256.0,
                        source = "smart_v"
                    )
                )
                if (INT_NUMBER_REGEX.matches(formatted)) {
                    val cnLower = formatChineseLowerNumeral(formatted)
                    if (cnLower.isNotEmpty()) {
                        out.add(
                            RichCandidate(
                                id = "v_calc_cn",
                                text = cnLower,
                                caption = CandidateCaption(R.string.service_lowercase_numerals),
                                score = 252.0,
                                source = "smart_v"
                            )
                        )
                    }
                    val cnUpper = formatChineseUpperNumeral(formatted)
                    if (cnUpper.isNotEmpty()) {
                        out.add(
                            RichCandidate(
                                id = "v_calc_cn_upper",
                                text = cnUpper,
                                caption = CandidateCaption(R.string.service_uppercase_numerals),
                                score = 248.0,
                                source = "smart_v"
                            )
                        )
                    }
                }
                return out
            }
        }

        // 3. Number / RMB mode (`v1234.56`)
        if (PURE_NUMBER_REGEX.matches(body)) {
            val out = ArrayList<RichCandidate>(4)
            val rmb = formatChineseRmb(body)
            if (rmb.isNotEmpty()) {
                out.add(
                    RichCandidate(
                        id = "v_num_rmb",
                        text = rmb,
                        caption = CandidateCaption(R.string.service_rmb_uppercase),
                        score = 260.0,
                        source = "smart_v"
                    )
                )
            }
            val lower = formatChineseLowerNumeral(body)
            if (lower.isNotEmpty()) {
                out.add(
                    RichCandidate(
                        id = "v_num_lower",
                        text = lower,
                        caption = CandidateCaption(R.string.service_lowercase_numerals),
                        score = 256.0,
                        source = "smart_v"
                    )
                )
            }
            val upper = formatChineseUpperNumeral(body)
            if (upper.isNotEmpty()) {
                out.add(
                    RichCandidate(
                        id = "v_num_upper",
                        text = upper,
                        caption = CandidateCaption(R.string.service_uppercase_numerals),
                        score = 252.0,
                        source = "smart_v"
                    )
                )
            }
            val digits = formatChineseDigits(body)
            if (digits.isNotEmpty()) {
                out.add(
                    RichCandidate(
                        id = "v_num_digits",
                        text = digits,
                        caption = CandidateCaption(R.string.service_read_digit_by_digit),
                        score = 248.0,
                        source = "smart_v"
                    )
                )
            }
            return out
        }

        return emptyList()
    }

    fun formatChineseRmb(numStr: String): String {
        val parts = numStr.split('.')
        val intPart = parts[0].trimStart('0').ifEmpty { "0" }
        if (intPart.length > 16 || !intPart.all { it.isDigit() }) return ""
        val rawDec = if (parts.size > 1) parts[1] else ""
        if (!rawDec.all { it.isDigit() }) return ""
        val decPart = rawDec.padEnd(2, '0').take(2)
        val jiao = decPart[0] - '0'
        val fen = decPart[1] - '0'

        if (intPart == "0") {
            return when {
                jiao == 0 && fen == 0 -> "零元整"
                jiao == 0 -> "${UPPER_DIGITS[fen]}分"
                fen == 0 -> "${UPPER_DIGITS[jiao]}角"
                else -> "${UPPER_DIGITS[jiao]}角${UPPER_DIGITS[fen]}分"
            }
        }

        val intText = formatIntegerChinese(intPart, UPPER_DIGITS, UPPER_UNITS, dropLeadingOneTen = false)
        val rmbInt = "${intText}元"
        return when {
            jiao == 0 && fen == 0 -> "${rmbInt}整"
            fen == 0 -> "${rmbInt}${UPPER_DIGITS[jiao]}角"
            jiao == 0 -> "${rmbInt}零${UPPER_DIGITS[fen]}分"
            else -> "${rmbInt}${UPPER_DIGITS[jiao]}角${UPPER_DIGITS[fen]}分"
        }
    }

    fun formatChineseLowerNumeral(numStr: String): String {
        return formatChineseNumeral(numStr, LOWER_DIGITS, LOWER_UNITS, dropLeadingOneTen = true)
    }

    fun formatChineseUpperNumeral(numStr: String): String {
        return formatChineseNumeral(numStr, UPPER_DIGITS, UPPER_UNITS, dropLeadingOneTen = false)
    }

    fun formatChineseDigits(numStr: String): String {
        if (numStr.isEmpty()) return ""
        val sb = StringBuilder(numStr.length)
        for (ch in numStr) {
            when {
                ch in '0'..'9' -> sb.append(LOWER_DIGITS[ch - '0'])
                ch == '.' -> sb.append('点')
                else -> return ""
            }
        }
        return sb.toString()
    }

    private fun formatChineseNumeral(
        numStr: String,
        digits: Array<String>,
        units: Array<String>,
        dropLeadingOneTen: Boolean
    ): String {
        val parts = numStr.split('.')
        val intPart = parts[0].trimStart('0').ifEmpty { "0" }
        if (intPart.length > 16 || !intPart.all { it.isDigit() }) return ""
        val decPart = if (parts.size > 1) parts[1] else ""
        if (!decPart.all { it.isDigit() }) return ""

        val intText = if (intPart == "0") {
            digits[0]
        } else {
            formatIntegerChinese(intPart, digits, units, dropLeadingOneTen)
        }
        if (decPart.isEmpty()) return intText

        val sb = StringBuilder(intText.length + decPart.length + 1)
        sb.append(intText).append('点')
        for (ch in decPart) {
            sb.append(digits[ch - '0'])
        }
        return sb.toString()
    }

    private fun formatIntegerChinese(
        intPart: String,
        digits: Array<String>,
        units: Array<String>,
        dropLeadingOneTen: Boolean
    ): String {
        val sb = StringBuilder()
        val len = intPart.length
        var zeroPending = false
        var groupHasNonZero = false
        for (i in 0 until len) {
            val d = intPart[i] - '0'
            val pos = len - 1 - i
            val groupIdx = pos / 4
            val unitIdx = pos % 4
            if (d == 0) {
                zeroPending = true
            } else {
                if (zeroPending && sb.isNotEmpty()) {
                    sb.append(digits[0])
                }
                zeroPending = false
                groupHasNonZero = true
                val omitOne = dropLeadingOneTen && d == 1 && unitIdx == 1 && sb.isEmpty()
                if (!omitOne) {
                    sb.append(digits[d])
                }
                sb.append(units[unitIdx])
            }
            if (unitIdx == 0) {
                if (groupHasNonZero && groupIdx > 0) {
                    sb.append(BIG_UNITS[groupIdx])
                }
                groupHasNonZero = false
            }
        }
        return sb.toString()
    }
}
