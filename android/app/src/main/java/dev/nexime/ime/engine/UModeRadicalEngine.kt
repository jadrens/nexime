package dev.nexime.ime

import java.util.Locale
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM Radical/Component-Split (`u`拆字), 5-Stroke Lookup & Offline Handwriting Stroke Recognizer:
 * 1. [NeximeUModeEngine]: Component-split (`u`拆字) & 5-stroke (`h/s/p/n/z`) lookup with tone-marked Pinyin comments.
 * 2. [HandwritingStrokeRecognizer]: Offline geometric 5-stroke classifier & multi-stroke recognizer.
 */

object NeximeUModeEngine {

    private val STROKE_PATTERN_CHARS = setOf('h', 's', 'p', 'n', 'z', '*')

    private val RADICAL_ALIASES: List<Pair<String, String>> = listOf(
        "sandianshui" to "shui",
        "sandian" to "shui",
        "danrenpang" to "ren",
        "danren" to "ren",
        "shuangrenpang" to "chi",
        "shuangren" to "chi",
        "caozitou" to "cao",
        "caotou" to "cao",
        "tishoupang" to "shou",
        "tishou" to "shou",
        "shuxinpang" to "xin",
        "shuxin" to "xin",
        "yanzipang" to "yan",
        "jinzipang" to "jin",
        "muzipang" to "mu",
        "nvzipang" to "nv",
        "huozipang" to "huo",
        "tuzipang" to "tu",
        "kouzipang" to "kou",
        "baogaitou" to "mian",
        "baogai" to "mian",
        "zhuzitou" to "zhu",
        "yuzitou" to "yu",
        "san" to "shui",
        "dan" to "ren",
        "cao" to "cao"
    )

    internal val FALLBACK_CHAIZI_MAP: Map<String, List<String>> = mapOf(
        "huohuo" to listOf("炎"),
        "huohuohuo" to listOf("焱"),
        "huohuohuohuo" to listOf("燚"),
        "mumu" to listOf("林"),
        "mumumu" to listOf("森"),
        "riyue" to listOf("明"),
        "nvzi" to listOf("好"),
        "nvnvnv" to listOf("姦"),
        "jinjin" to listOf("鍂"),
        "jinjinjin" to listOf("鑫"),
        "shuishui" to listOf("沝"),
        "shuishuishui" to listOf("淼"),
        "shuishuishuishui" to listOf("㵘"),
        "koukou" to listOf("吕"),
        "koukoukou" to listOf("品"),
        "koukoukoukou" to listOf("㗊"),
        "longlong" to listOf("龖"),
        "longlonglong" to listOf("龘"),
        "tututu" to listOf("垚"),
        "shishishi" to listOf("磊"),
        "ririri" to listOf("晶"),
        "yueyue" to listOf("朋"),
        "yueyueyue" to listOf("朤"),
        "renren" to listOf("从"),
        "renrenren" to listOf("众"),
        "niuniuniu" to listOf("犇"),
        "mamama" to listOf("骉"),
        "yangyangyang" to listOf("羴"),
        "yuyuyu" to listOf("鱻"),
        "youyouyou" to listOf("叒"),
        "youyouyouyou" to listOf("叕"),
        "wenwu" to listOf("斌"),
        "wenbei" to listOf("赟"),
        "lululu" to listOf("麤"),
        "quanquanquan" to listOf("猋"),
        "zhizhizhi" to listOf("矗"),
        "checheche" to listOf("轟"),
        "beibeibei" to listOf("贔"),
        "baibaibai" to listOf("皛"),
        "shangkou" to listOf("忐"),
        "shangxin" to listOf("忐"),
        "xiaxin" to listOf("忑"),
        "tianli" to listOf("男"),
        "xiaotu" to listOf("尘"),
        "xiaoda" to listOf("尖"),
        "buzheng" to listOf("歪"),
        "bugao" to listOf("歪"),
        "renmu" to listOf("休"),
        "renyan" to listOf("信"),
        "renshan" to listOf("仙"),
        "baishui" to listOf("泉"),
        "tianxin" to listOf("思"),
        "menkou" to listOf("问"),
        "mener" to listOf("闻"),
        "menri" to listOf("间"),
        "menmu" to listOf("闲"),
        "menren" to listOf("闪"),
        "menxin" to listOf("闷"),
        "wangbai" to listOf("皇"),
        "wangbaishi" to listOf("碧"),
        "shuimu" to listOf("沐"),
        "shuigong" to listOf("江"),
        "shuike" to listOf("河"),
        "renwang" to listOf("任")
    )

    internal val FALLBACK_TONE_MAP: Map<String, String> = mapOf(
        "炎" to "yan2", "焱" to "yan4", "燚" to "yi4",
        "林" to "lin2", "森" to "sen1",
        "明" to "ming2", "好" to "hao3,hao4", "姦" to "jian1",
        "鍂" to "xin1", "鑫" to "xin1",
        "沝" to "zhui3", "淼" to "miao3", "㵘" to "man4",
        "吕" to "lv3", "品" to "pin3", "㗊" to "ji2,lei2",
        "龖" to "da2", "龘" to "da2",
        "垚" to "yao2", "磊" to "lei3", "晶" to "jing1",
        "朋" to "peng2", "朤" to "lang3",
        "从" to "cong2", "众" to "zhong4",
        "犇" to "ben1", "骉" to "biao1", "羴" to "shan1", "鱻" to "xian1",
        "叒" to "ruo4", "叕" to "zhuo2",
        "斌" to "bin1", "赟" to "yun1",
        "麤" to "cu1", "猋" to "biao1", "矗" to "chu4", "轟" to "hong1",
        "贔" to "bi4", "皛" to "xiao3,jiao3",
        "忐" to "tan3", "忑" to "te4", "男" to "nan2", "尘" to "chen2",
        "尖" to "jian1", "歪" to "wai1", "休" to "xiu1", "信" to "xin4",
        "仙" to "xian1", "泉" to "quan2", "思" to "si1",
        "问" to "wen4", "闻" to "wen2", "间" to "jian1,jian4", "闲" to "xian2",
        "闪" to "shan3", "闷" to "men1,men4", "皇" to "huang2", "碧" to "bi4",
        "沐" to "mu4", "江" to "jiang1", "河" to "he2", "任" to "ren4,ren2",
        "一" to "yi1,yi2,yi4", "二" to "er4", "三" to "san1", "十" to "shi2",
        "人" to "ren2", "大" to "da4", "天" to "tian1", "木" to "mu4",
        "火" to "huo3", "水" to "shui3", "口" to "kou3", "日" to "ri4",
        "月" to "yue4", "山" to "shan1", "土" to "tu3", "王" to "wang2",
        "中" to "zhong1,zhong4", "国" to "guo2", "你" to "ni3", "我" to "wo3"
    )

    private fun expandRadicalAliases(body: String): List<String> {
        val variants = LinkedHashSet<String>(3)
        variants.add(body)
        for ((alias, canonical) in RADICAL_ALIASES) {
            if (alias != canonical && body.contains(alias)) {
                val replaced = body.replace(alias, canonical)
                if (replaced.isNotEmpty() && replaced != body) {
                    variants.add(replaced)
                }
            }
        }
        return variants.toList()
    }

    fun queryUMode(
        rawInput: String,
        chaiziLookup: (String, Int) -> List<String>,
        strokeLookup: (String, Int) -> List<String>,
        toneLookup: (String) -> String?,
        exactChaiziLookup: ((String, Int) -> List<String>)? = null
    ): List<RichCandidate> {
        if (!rawInput.startsWith("u")) return emptyList()
        val body = rawInput.substring(1).lowercase(Locale.ROOT).trim()
        if (body.isEmpty()) {
            return listOf(
                RichCandidate(
                    id = "u_mode_help",
                    text = "u+拆字拼音(如uhuohuohuo)/笔画(h横s竖p撇n捺z折)",
                    displayText = "u+拆字拼音(如uhuohuohuo)/笔画(h横s竖p撇n捺z折)",
                    comment = "拆字 / 笔画反查",
                    score = 260.0,
                    source = "smart_u",
                    action = CandidateAction(type = CandidateActionType.NOOP)
                )
            )
        }

        // Mode 1: 5-Stroke Lookup (`h`横 `s`竖 `p`撇 `n`捺 `z`折 `*`通配)
        val isPureStroke = body.all { it in STROKE_PATTERN_CHARS }
        if (isPureStroke) {
            val strokeChars = LinkedHashSet<String>(48)
            for (ch in strokeLookup(body, 40)) {
                if (ch.isNotEmpty()) strokeChars.add(ch)
            }
            val out = ArrayList<RichCandidate>(strokeChars.size)
            var idx = 0
            for (ch in strokeChars) {
                val rawTone = toneLookup(ch)?.takeIf { it.isNotBlank() } ?: FALLBACK_TONE_MAP[ch]
                val comment = rawTone?.let { ChineseCalendarLogic.formatToneMarkPinyin(it) }.orEmpty()
                out.add(
                    RichCandidate(
                        id = "u_st_${idx}_$ch",
                        text = ch,
                        comment = comment,
                        score = 250.0 - idx * 1.2,
                        source = "smart_u",
                        consumedSyllables = 1
                    )
                )
                idx++
                if (idx >= 40) break
            }
            return out
        }

        // Mode 2: Component-Split (`拆字`) with radical alias expansion + exact vs prefix scoring
        val exactChars = LinkedHashSet<String>(32)
        val prefixChars = LinkedHashSet<String>(32)
        val queryKeys = expandRadicalAliases(body)
        for (key in queryKeys) {
            val primaryHits = if (exactChaiziLookup != null) {
                exactChaiziLookup(key, 24)
            } else {
                chaiziLookup(key, 24)
            }
            for (ch in primaryHits) {
                if (ch.isNotEmpty()) exactChars.add(ch)
            }
            FALLBACK_CHAIZI_MAP[key]?.forEach { ch ->
                if (ch.isNotEmpty()) exactChars.add(ch)
            }
        }
        if (exactChaiziLookup != null) {
            for (key in queryKeys) {
                for (ch in chaiziLookup(key, 24)) {
                    if (ch.isNotEmpty() && ch !in exactChars) {
                        prefixChars.add(ch)
                    }
                }
            }
        }
        // Prefix match against built-in fallback if exact & DB prefix yield nothing
        if (exactChars.isEmpty() && prefixChars.isEmpty() && body.length >= 3) {
            for ((code, list) in FALLBACK_CHAIZI_MAP) {
                if (code.startsWith(body)) {
                    for (ch in list) {
                        if (ch.isNotEmpty() && ch !in exactChars) {
                            prefixChars.add(ch)
                        }
                    }
                    if (prefixChars.size >= 16) break
                }
            }
        }

        val out = ArrayList<RichCandidate>(min(40, exactChars.size + prefixChars.size))
        var exactIdx = 0
        for (ch in exactChars) {
            val rawTone = toneLookup(ch)?.takeIf { it.isNotBlank() } ?: FALLBACK_TONE_MAP[ch]
            val comment = rawTone?.let { ChineseCalendarLogic.formatToneMarkPinyin(it) }.orEmpty()
            out.add(
                RichCandidate(
                    id = "u_cz_${out.size}_$ch",
                    text = ch,
                    comment = comment,
                    score = 235.0 - exactIdx * 2.0,
                    source = "smart_u",
                    consumedSyllables = 1
                )
            )
            exactIdx++
            if (out.size >= 40) return out
        }
        var prefixIdx = 0
        for (ch in prefixChars) {
            val rawTone = toneLookup(ch)?.takeIf { it.isNotBlank() } ?: FALLBACK_TONE_MAP[ch]
            val comment = rawTone?.let { ChineseCalendarLogic.formatToneMarkPinyin(it) }.orEmpty()
            out.add(
                RichCandidate(
                    id = "u_cz_${out.size}_$ch",
                    text = ch,
                    comment = comment,
                    score = 145.0 - prefixIdx * 1.5,
                    source = "smart_u",
                    consumedSyllables = 1
                )
            )
            prefixIdx++
            if (out.size >= 40) break
        }
        return out
    }
}

object HandwritingStrokeRecognizer {

    data class InkPoint(val x: Float, val y: Float)

    private val NEIGHBOR_STROKES: Map<Char, List<Char>> = mapOf(
        'h' to listOf('z', 'n'),
        's' to listOf('z', 'p'),
        'p' to listOf('n', 's'),
        'n' to listOf('p', 'h'),
        'z' to listOf('h', 's')
    )

    /**
     * Classifies a single drawn touch stroke into one of the 5 canonical Chinese stroke primitives:
     * - `'h'` (横 / 提): mostly horizontal left-to-right
     * - `'s'` (竖): mostly vertical top-to-bottom
     * - `'p'` (撇): diagonal down-left
     * - `'n'` (捺 / 点): diagonal down-right or short dot
     * - `'z'` (折 / 钩): contains a clear sharp direction turn `>= 55°` mid-stroke
     */
    fun classifyStroke(points: List<InkPoint>): Char {
        if (points.size < 2) return 'n'

        // Filter micro-jitter duplicates while preserving start & end
        val filtered = ArrayList<InkPoint>(points.size)
        filtered.add(points.first())
        for (i in 1 until points.lastIndex) {
            val prev = filtered.last()
            val cur = points[i]
            if (hypot((cur.x - prev.x).toDouble(), (cur.y - prev.y).toDouble()) >= 2.0) {
                filtered.add(cur)
            }
        }
        if (points.last() != filtered.last()) {
            filtered.add(points.last())
        }
        if (filtered.size < 2) return 'n'

        // Total arc length along the filtered stroke
        var totalLen = 0.0
        for (i in 1 until filtered.size) {
            totalLen += hypot(
                (filtered[i].x - filtered[i - 1].x).toDouble(),
                (filtered[i].y - filtered[i - 1].y).toDouble()
            )
        }

        val start = filtered.first()
        val end = filtered.last()
        val dx = (end.x - start.x).toDouble()
        val dy = (end.y - start.y).toDouble()
        val chordLen = hypot(dx, dy)

        // Very short tap/dot -> 点 ('n')
        if (totalLen < 12.0 && chordLen < 12.0) return 'n'
        if (chordLen < 2.0 && totalLen < 20.0) return 'n'

        // 1-pass 3-point weighted moving-average smoothing on oversampled strokes (`>= 5` points)
        // suppresses finger jitter before corner-turn detection while preserving sharp 3-4 point turns.
        val smoothed: List<InkPoint> = if (filtered.size >= 5) {
            ArrayList<InkPoint>(filtered.size).apply {
                add(filtered.first())
                for (i in 1 until filtered.lastIndex) {
                    val pPrev = filtered[i - 1]
                    val pCur = filtered[i]
                    val pNext = filtered[i + 1]
                    add(
                        InkPoint(
                            x = 0.25f * pPrev.x + 0.50f * pCur.x + 0.25f * pNext.x,
                            y = 0.25f * pPrev.y + 0.50f * pCur.y + 0.25f * pNext.y
                        )
                    )
                }
                add(filtered.last())
            }
        } else {
            filtered
        }

        val smoothCumLen = DoubleArray(smoothed.size)
        var smoothTotalLen = 0.0
        for (i in 1 until smoothed.size) {
            smoothTotalLen += hypot(
                (smoothed[i].x - smoothed[i - 1].x).toDouble(),
                (smoothed[i].y - smoothed[i - 1].y).toDouble()
            )
            smoothCumLen[i] = smoothTotalLen
        }

        // Detect sharp corner turn mid-stroke -> 折/钩 ('z')
        if (smoothed.size >= 3 && (smoothTotalLen >= 34.0 || chordLen < smoothTotalLen * 0.65)) {
            val minLeg = max(14.0, smoothTotalLen * 0.16)
            var maxTurnDeg = 0.0
            for (k in 1 until smoothed.lastIndex) {
                val lenBefore = smoothCumLen[k]
                val lenAfter = smoothTotalLen - smoothCumLen[k]
                if (lenBefore < minLeg || lenAfter < minLeg) continue
                val v1x = (smoothed[k].x - start.x).toDouble()
                val v1y = (smoothed[k].y - start.y).toDouble()
                val v2x = (end.x - smoothed[k].x).toDouble()
                val v2y = (end.y - smoothed[k].y).toDouble()
                val n1 = hypot(v1x, v1y)
                val n2 = hypot(v2x, v2y)
                if (n1 < minLeg * 0.65 || n2 < minLeg * 0.65) continue
                val cosTheta = ((v1x * v2x + v1y * v2y) / (n1 * n2)).coerceIn(-1.0, 1.0)
                val turnDeg = Math.toDegrees(acos(cosTheta))
                if (turnDeg > maxTurnDeg) {
                    maxTurnDeg = turnDeg
                }
            }
            if (maxTurnDeg >= 58.0 || (maxTurnDeg >= 52.0 && smoothTotalLen / max(1.0, chordLen) >= 1.15)) {
                return 'z'
            }
        }

        // Strongly folded / hooked curve where smoothed path length greatly exceeds chord length
        if (smoothTotalLen >= 25.0 && (chordLen < 1.0 || smoothTotalLen / chordLen >= 1.48)) {
            return 'z'
        }

        // Straight / gently curved stroke angle in screen coordinates (+x right, +y down)
        val angleDeg = Math.toDegrees(atan2(dy, dx))
        return when {
            angleDeg in -65.0..22.0 -> 'h'   // 横 (and upward-right 提)
            angleDeg in 22.0..68.0 -> 'n'    // 捺 / 点
            angleDeg in 68.0..112.0 -> 's'   // 竖
            angleDeg > 112.0 || angleDeg < -150.0 -> 'p' // 撇
            else -> 'n'
        }
    }

    fun strokesToCode(strokes: List<List<InkPoint>>): String {
        if (strokes.isEmpty()) return ""
        val sb = StringBuilder(strokes.size)
        for (stroke in strokes) {
            if (stroke.isNotEmpty()) {
                sb.append(classifyStroke(stroke))
            }
        }
        return sb.toString()
    }

    fun recognize(
        strokes: List<List<InkPoint>>,
        strokeLookup: (String, Int) -> List<String>,
        exactStrokeCountLookup: ((Int, String, Int) -> List<String>)? = null,
        toneLookup: (String) -> String?
    ): List<RichCandidate> {
        val code = strokesToCode(strokes)
        if (code.isEmpty()) return emptyList()

        val scored = LinkedHashMap<String, Double>(48)
        fun record(ch: String, score: Double) {
            if (ch.isEmpty()) return
            val prev = scored[ch]
            if (prev == null || score > prev) {
                scored[ch] = score
            }
        }

        // 1. Exact stroke sequence & exact stroke count first
        if (exactStrokeCountLookup != null) {
            exactStrokeCountLookup(code.length, code, 24).forEachIndexed { idx, ch ->
                record(ch, 255.0 - idx * 1.4)
            }
        }
        strokeLookup(code, 32).forEachIndexed { idx, ch ->
            record(ch, 242.0 - idx * 1.1)
        }

        // 2. Relaxed neighboring-stroke substitutions (p<->n, h<->z, s<->z) filtered by strokeCount in N..(N+1)
        if (scored.size < 16) {
            val variants = LinkedHashSet<String>(12)
            // Prioritize relaxing the last stroke first, then earlier strokes
            for (pos in code.lastIndex downTo max(0, code.length - 4)) {
                val orig = code[pos]
                val alts = NEIGHBOR_STROKES[orig].orEmpty()
                for (alt in alts) {
                    val v = buildString(code.length) {
                        append(code, 0, pos)
                        append(alt)
                        if (pos + 1 < code.length) append(code, pos + 1, code.length)
                    }
                    variants.add(v)
                    if (variants.size >= 8) break
                }
                if (variants.size >= 8) break
            }

            for ((vIdx, variant) in variants.withIndex()) {
                val base = 224.0 - vIdx * 1.8
                val hits = if (exactStrokeCountLookup != null) {
                    exactStrokeCountLookup(code.length, variant, 12)
                } else {
                    strokeLookup(variant, 12)
                }
                hits.forEachIndexed { idx, ch ->
                    record(ch, base - idx * 1.0)
                }
                if (scored.size >= 30) break
            }
        }

        // 3. 1-wildcard tail relaxation when user drew >= 2 strokes and exact pool is sparse
        if (scored.size < 12 && code.length >= 2) {
            val wildcard = code.dropLast(1) + "*"
            val hits = if (exactStrokeCountLookup != null) {
                exactStrokeCountLookup(code.length, wildcard, 16)
            } else {
                strokeLookup(wildcard, 16)
            }
            hits.forEachIndexed { idx, ch ->
                record(ch, 210.0 - idx * 1.2)
            }
        }

        return scored.entries
            .sortedByDescending { it.value }
            .take(30)
            .mapIndexed { idx, (ch, score) ->
                val rawTone = toneLookup(ch)?.takeIf { it.isNotBlank() } ?: NeximeUModeEngine.FALLBACK_TONE_MAP[ch]
                val comment = rawTone?.let { ChineseCalendarLogic.formatToneMarkPinyin(it) }.orEmpty()
                RichCandidate(
                    id = "hw_${idx}_$ch",
                    text = ch,
                    comment = comment,
                    score = score,
                    source = "handwriting",
                    consumedSyllables = 1
                )
            }
    }
}
