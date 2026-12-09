package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class BenchEnv(
    val tempDir: File,
    val sqliteFile: File,
    val singleCharsFile: File,
    val customPhrasesFile: File?,
    val userSqliteFile: File,
    val baseWordsRows: Long,
    val enWordsRows: Long,
    val charStrokesRows: Long,
    val lexicon: AndroidPhaseZeroLexicon,
    val wubiEngine: WubiAndEnglishEngine,
    val phoneticEngine: PhoneticAutocorrectAndNextWordEngine
)

internal data class EnTypoCase(
    val category: String,
    val input: String,
    val expected: String
)

internal data class ZhCase(
    val category: String,
    val schemaId: String,
    val input: String,
    val expected: String,
    val prevChar: Char? = null,
    val expectRank2: Boolean = false,
    val isAntiHijackNegative: Boolean = false
)

internal data class HandwritingCase(
    val ch: String,
    val canonicalCode: String,
    val strokeSpecs: List<StrokeSpec>
)

internal data class StrokeSpec(
    val kind: Char,
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val xMid: Float? = null,
    val yMid: Float? = null,
    val bow: Float = 0f
)


/**
 * Shared asset loader, human trajectory/stroke simulators, benchmark corpora, and Markdown report
 * aggregation backing [ImeQuantitativeBenchmarkTest].
 */
abstract class ImeBenchmarkFixtures {

    internal val RNG_SEED: Long get() = ImeBenchmarkStore.RNG_SEED
    internal val ENGLISH_GLIDE_WORDS: List<String> get() = ImeBenchmarkStore.ENGLISH_GLIDE_WORDS
    internal val PINYIN_GLIDE_WORDS: List<Pair<String, String>> get() = ImeBenchmarkStore.PINYIN_GLIDE_WORDS
    internal val ENGLISH_TYPO_CASES: List<EnTypoCase> get() = ImeBenchmarkStore.ENGLISH_TYPO_CASES
    internal val ENGLISH_FP_GUARD_WORDS: List<String> get() = ImeBenchmarkStore.ENGLISH_FP_GUARD_WORDS

    internal fun ensureInitialized(): BenchEnv = ImeBenchmarkStore.ensureInitialized()
    internal fun percentileMs(latenciesNs: List<Long>, p: Double): Double = ImeBenchmarkStore.percentileMs(latenciesNs, p)
    internal fun pct(num: Int, den: Int): String = ImeBenchmarkStore.pct(num, den)
    internal fun fmt3(v: Double): String = ImeBenchmarkStore.fmt3(v)
    internal fun fmt4(v: Double): String = ImeBenchmarkStore.fmt4(v)

    // ==================== Realistic Human Glide Trajectory Simulator ====================

    /**
     * Generates a realistic human thumb glide trajectory over isotropic QWERTY key centers:
     * 1. Deduplicates consecutive identical letters into key-center skeleton.
     * 2. Applies Gaussian finger landing/lift-off endpoint offset (`endpointSigma`) and subtle
     *    interior aim scatter.
     * 3. Rounds every interior polygon vertex with a quadratic Bezier curve (`cornerRounding`
     *    pullback along incoming & outgoing segments).
     * 4. Superimposes smooth low-frequency correlated AR(1) human tremor (`jitterSigma`,
     *    tapered at endpoints) with realistic 12ms touch-event timestamps.
     */
    internal fun buildHumanNoisyGlidePath(
        word: String,
        rng: Random,
        jitterSigma: Float = 0.18f,
        cornerRounding: Float = 0.28f,
        endpointSigma: Float = 0.14f
    ): List<GlideTypingEngine.GlidePoint> {
        val skeleton = collapseConsecutiveLetters(word)
        if (skeleton.isEmpty()) return emptyList()

        val rawCenters = ArrayList<GlideTypingEngine.GlidePoint>(skeleton.length)
        for (ch in skeleton) {
            GlideTypingEngine.keyCenter(ch)?.let { rawCenters.add(it) }
        }
        if (rawCenters.isEmpty()) return emptyList()
        if (rawCenters.size == 1) {
            val c = rawCenters[0]
            return listOf(GlideTypingEngine.GlidePoint(c.x, c.y, 0L))
        }

        // Apply realistic landing/lift-off offsets at endpoints + subtle interior aim scatter
        val anchors = ArrayList<Pair<Float, Float>>(rawCenters.size)
        for (i in rawCenters.indices) {
            val c = rawCenters[i]
            val isEndpoint = (i == 0 || i == rawCenters.lastIndex)
            val sigma = if (isEndpoint) endpointSigma else endpointSigma * 0.55f
            val dx = (rng.nextGaussian().toFloat() * sigma).coerceIn(-0.48f, 0.48f)
            val dy = (rng.nextGaussian().toFloat() * sigma).coerceIn(-0.42f, 0.42f)
            anchors.add(
                (c.x + dx).coerceIn(-0.5f, 9.5f) to (c.y + dy).coerceIn(-0.5f, 2.5f)
            )
        }

        // Build base polyline with quadratic Bezier corner rounding at interior vertices
        val basePts = ArrayList<Pair<Float, Float>>(anchors.size * 8)
        if (anchors.size == 2) {
            val (x0, y0) = anchors[0]
            val (x1, y1) = anchors[1]
            val mx = (x0 + x1) * 0.5f
            val my = (y0 + y1) * 0.5f
            val vx = x1 - x0
            val vy = y1 - y0
            val segLen = sqrt(vx * vx + vy * vy).coerceAtLeast(1e-4f)
            val perpOffset = rng.nextGaussian().toFloat() * (jitterSigma * 0.6f)
            val cx = mx + (-vy / segLen) * perpOffset
            val cy = my + (vx / segLen) * perpOffset
            val steps = 10
            for (s in 0..steps) {
                val t = s.toFloat() / steps.toFloat()
                val u = 1f - t
                val px = u * u * x0 + 2f * u * t * cx + t * t * x1
                val py = u * u * y0 + 2f * u * t * cy + t * t * y1
                basePts.add(px to py)
            }
        } else {
            val r = cornerRounding.coerceIn(0.05f, 0.45f)
            var curX = anchors[0].first
            var curY = anchors[0].second
            basePts.add(curX to curY)

            for (i in 1 until anchors.lastIndex) {
                val prev = anchors[i - 1]
                val curr = anchors[i]
                val next = anchors[i + 1]

                val ax = curr.first + (prev.first - curr.first) * r
                val ay = curr.second + (prev.second - curr.second) * r
                val bx = curr.first + (next.first - curr.first) * r
                val by = curr.second + (next.second - curr.second) * r

                // Linear approach from previous exit point to Bezier entry A_i
                val approachSteps = 4
                for (s in 1..approachSteps) {
                    val t = s.toFloat() / approachSteps.toFloat()
                    basePts.add((curX + (ax - curX) * t) to (curY + (ay - curY) * t))
                }

                // Quadratic Bezier curve through interior corner curr (A_i -> curr -> B_i)
                val curveSteps = 5
                for (s in 1..curveSteps) {
                    val t = s.toFloat() / curveSteps.toFloat()
                    val u = 1f - t
                    val px = u * u * ax + 2f * u * t * curr.first + t * t * bx
                    val py = u * u * ay + 2f * u * t * curr.second + t * t * by
                    basePts.add(px to py)
                }

                curX = bx
                curY = by
            }

            val endX = anchors.last().first
            val endY = anchors.last().second
            val exitSteps = 4
            for (s in 1..exitSteps) {
                val t = s.toFloat() / exitSteps.toFloat()
                basePts.add((curX + (endX - curX) * t) to (curY + (endY - curY) * t))
            }
        }

        // Superimpose correlated low-frequency AR(1) human tremor tapered at endpoints
        val m = basePts.size
        val rho = 0.72f
        val innovScale = sqrt(1f - rho * rho) * jitterSigma
        var ex = 0f
        var ey = 0f
        val out = ArrayList<GlideTypingEngine.GlidePoint>(m)
        for (i in 0 until m) {
            ex = rho * ex + rng.nextGaussian().toFloat() * innovScale
            ey = rho * ey + rng.nextGaussian().toFloat() * innovScale
            val taper = if (m <= 1) 0f else sin(PI * i.toDouble() / (m - 1).toDouble()).toFloat()
            val (bx, by) = basePts[i]
            val nx = (bx + ex * taper).coerceIn(-0.5f, 9.5f)
            val ny = (by + ey * taper).coerceIn(-0.5f, 2.5f)
            out.add(GlideTypingEngine.GlidePoint(x = nx, y = ny, timeMs = i * 12L))
        }
        return out
    }

    private fun collapseConsecutiveLetters(raw: String): String {
        val sb = StringBuilder(raw.length)
        var prev = '\u0000'
        for (ch in raw.lowercase(Locale.ROOT)) {
            if (ch in 'a'..'z' && ch != prev) {
                sb.append(ch)
                prev = ch
            }
        }
        return sb.toString()
    }

    // ==================== Realistic Noisy Handwriting Stroke Renderer ====================

    internal fun renderNoisyHandwritingStrokes(
        specs: List<StrokeSpec>,
        rng: Random
    ): List<List<HandwritingStrokeRecognizer.InkPoint>> {
        val out = ArrayList<List<HandwritingStrokeRecognizer.InkPoint>>(specs.size)
        val jitterSigma = 3.5f
        for (spec in specs) {
            val pts = ArrayList<HandwritingStrokeRecognizer.InkPoint>(14)
            // Apply subtle per-stroke human angle/position perturbation
            val startOffX = rng.nextGaussian().toFloat() * 4.0f
            val startOffY = rng.nextGaussian().toFloat() * 4.0f
            val endOffX = rng.nextGaussian().toFloat() * 4.0f
            val endOffY = rng.nextGaussian().toFloat() * 4.0f

            val x0 = (spec.x0 + startOffX).coerceIn(4f, 296f)
            val y0 = (spec.y0 + startOffY).coerceIn(4f, 196f)
            val x1 = (spec.x1 + endOffX).coerceIn(4f, 296f)
            val y1 = (spec.y1 + endOffY).coerceIn(4f, 196f)

            if (spec.xMid != null && spec.yMid != null) {
                // Sharp turn stroke ('z'): two human-drawn legs meeting at (xMid, yMid)
                val xm = (spec.xMid + rng.nextGaussian().toFloat() * 4.0f).coerceIn(4f, 296f)
                val ym = (spec.yMid + rng.nextGaussian().toFloat() * 4.0f).coerceIn(4f, 196f)
                val leg1Steps = 5
                for (i in 0..leg1Steps) {
                    val t = i.toFloat() / leg1Steps
                    val jx = if (i == 0 || i == leg1Steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    val jy = if (i == 0 || i == leg1Steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    pts.add(
                        HandwritingStrokeRecognizer.InkPoint(
                            x = (x0 + (xm - x0) * t + jx).coerceIn(0f, 300f),
                            y = (y0 + (ym - y0) * t + jy).coerceIn(0f, 200f)
                        )
                    )
                }
                val leg2Steps = 5
                for (i in 1..leg2Steps) {
                    val t = i.toFloat() / leg2Steps
                    val jx = if (i == leg2Steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    val jy = if (i == leg2Steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    pts.add(
                        HandwritingStrokeRecognizer.InkPoint(
                            x = (xm + (x1 - xm) * t + jx).coerceIn(0f, 300f),
                            y = (ym + (y1 - ym) * t + jy).coerceIn(0f, 200f)
                        )
                    )
                }
            } else {
                // Smooth slightly bowed stroke ('h', 's', 'p', 'n') with slight random rotation (±6°)
                val angleNoiseRad = (rng.nextGaussian() * 4.0).coerceIn(-6.0, 6.0) * PI / 180.0
                val vx = x1 - x0
                val vy = y1 - y0
                val rvx = (vx * cos(angleNoiseRad) - vy * sin(angleNoiseRad)).toFloat()
                val rvy = (vx * sin(angleNoiseRad) + vy * cos(angleNoiseRad)).toFloat()
                val ex = (x0 + rvx).coerceIn(4f, 296f)
                val ey = (y0 + rvy).coerceIn(4f, 196f)
                val segLen = sqrt((ex - x0) * (ex - x0) + (ey - y0) * (ey - y0)).coerceAtLeast(1f)
                val nx = -(ey - y0) / segLen
                val ny = (ex - x0) / segLen
                val bowAmt = spec.bow + rng.nextGaussian().toFloat() * 4.0f
                val cx = (x0 + ex) * 0.5f + nx * bowAmt
                val cy = (y0 + ey) * 0.5f + ny * bowAmt

                val steps = 8
                for (i in 0..steps) {
                    val t = i.toFloat() / steps
                    val u = 1f - t
                    val px = u * u * x0 + 2f * u * t * cx + t * t * ex
                    val py = u * u * y0 + 2f * u * t * cy + t * t * ey
                    val jx = if (i == 0 || i == steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    val jy = if (i == 0 || i == steps) 0f else rng.nextGaussian().toFloat() * jitterSigma
                    pts.add(
                        HandwritingStrokeRecognizer.InkPoint(
                            x = (px + jx).coerceIn(0f, 300f),
                            y = (py + jy).coerceIn(0f, 200f)
                        )
                    )
                }
            }
            out.add(pts)
        }
        return out
    }

    // ==================== Benchmark 4 & 5 Datasets ====================

    internal fun buildChineseIntelligenceCases(): List<ZhCase> = buildList {
        // (a) Quanpin Fat-Finger / Transposition / Omission Typos (25 cases)
        val catA = "(a) Quanpin Typos"
        val quanpinTypos = listOf(
            "nihap" to "你好",
            "beijinh" to "北京",
            "zhognguo" to "中国",
            "xieixe" to "谢谢",
            "shagnhai" to "上海",
            "jinitan" to "今天",
            "mingtain" to "明天",
            "shijain" to "时间",
            "gonzuo" to "工作",
            "xuexu" to "学习",
            "pengypu" to "朋友",
            "dainnao" to "电脑",
            "shoujk" to "手机",
            "womne" to "我们",
            "shenem" to "什么",
            "meiyiu" to "没有",
            "zhidap" to "知道",
            "xihuna" to "喜欢",
            "wneti" to "问题",
            "zhonwen" to "中文",
            "guanghzou" to "广州",
            "shnezhen" to "深圳",
            "hangzohu" to "杭州",
            "kaixni" to "开心",
            "yijng" to "已经"
        )
        for ((inp, exp) in quanpinTypos) {
            add(ZhCase(catA, "quanpin", inp, exp))
        }

        // (b) Xiaohe & Microsoft Shuangpin + Anti-Hijack (20 cases)
        val catB = "(b) Xiaohe & MS Shuangpin + Anti-Hijack"
        val shuangpinCases = listOf(
            // 10 Xiaohe
            ZhCase(catB, "xiaohe", "nihc", "你好"),
            ZhCase(catB, "xiaohe", "vsgo", "中国"),
            ZhCase(catB, "xiaohe", "bwjk", "北京"),
            ZhCase(catB, "xiaohe", "uhhd", "上海"),
            ZhCase(catB, "xiaohe", "jbtm", "今天"),
            ZhCase(catB, "xiaohe", "ulpb", "双拼"),
            ZhCase(catB, "xiaohe", "xtxi", "学习"),
            ZhCase(catB, "xiaohe", "gszo", "工作"),
            ZhCase(catB, "xiaohe", "qqmi", "球迷", isAntiHijackNegative = true),
            ZhCase(catB, "xiaohe", "aayi", "阿姨", isAntiHijackNegative = true),
            // 10 Microsoft
            ZhCase(catB, "microsoft", "nihk", "你好"),
            ZhCase(catB, "microsoft", "vsgo", "中国"),
            ZhCase(catB, "microsoft", "bzj;", "北京"),
            ZhCase(catB, "microsoft", "uhhl", "上海"),
            ZhCase(catB, "microsoft", "jntm", "今天"),
            ZhCase(catB, "microsoft", "udpn", "双拼"),
            ZhCase(catB, "microsoft", "viyuruhe", "至于如何"),
            ZhCase(catB, "microsoft", "inhk", "你好"),
            ZhCase(catB, "microsoft", "bzk;", "北京"),
            ZhCase(catB, "microsoft", "ipji", "春季", isAntiHijackNegative = true)
        )
        addAll(shuangpinCases)

        // (c) T9 9-Key Disambiguation + Explicit `'` (20 cases)
        val catC = "(c) T9 Disambiguation + Explicit '"
        val t9Cases = listOf(
            "64426" to "你好",
            "94664486" to "中国",
            "2345464" to "北京",
            "74264424" to "上海",
            "943943" to "谢谢",
            "96636" to "我们",
            "743663" to "什么",
            "634968" to "没有",
            "5394" to "可以",
            "944326" to "知道",
            "5468426" to "今天",
            "7445426" to "时间",
            "746854" to "手机",
            "4664986" to "工作",
            "98394" to "学习",
            "466474" to "公司",
            "486542" to "国家",
            "94'26" to "西安",
            "3264'26" to "方案",
            "24264'26" to "长安"
        )
        for ((digits, exp) in t9Cases) {
            add(ZhCase(catC, "t9", digits, exp))
        }

        // (d) 4-Char Idiom Jianpin (15 cases)
        val catD = "(d) 4-Char Idiom Jianpin"
        val idiomJianpins = listOf(
            "yffs" to "一帆风顺",
            "mdcg" to "马到成功",
            "gxfc" to "恭喜发财",
            "djdl" to "大吉大利",
            "wsry" to "万事如意",
            "xxsc" to "心想事成",
            "hstz" to "画蛇添足",
            "bmnf" to "班门弄斧",
            "cygj" to "财源广进",
            "bbgs" to "步步高升",
            "xxxr" to "欣欣向荣",
            "ssqs" to "实事求是",
            "jyqj" to "精益求精",
            "wsqy" to "文思泉涌",
            "slsc" to "水落石出"
        )
        for ((abbr, exp) in idiomJianpins) {
            add(ZhCase(catD, "quanpin", abbr, exp))
        }

        // (e) Place Names, Airports, Landmarks & Hot Words (20 cases)
        val catE = "(e) Places, Landmarks & Hot Words"
        val placesAndHot = listOf(
            "beijing" to "北京",
            "suzhou" to "苏州",
            "xihu" to "西湖",
            "taishan" to "泰山",
            "chengdu" to "成都",
            "daxingjichang" to "大兴机场",
            "guangzhounanzhan" to "广州南站",
            "hongyadong" to "洪崖洞",
            "heishenhua" to "黑神话",
            "damoxing" to "大模型",
            "yuanshen" to "原神",
            "dazi" to "打字",
            "gaode" to "高的",
            "xinyu" to "信誉",
            "wuyuan" to "无缘",
            "bama" to "爸妈",
            "haixing" to "还行",
            "shule" to "输了",
            "jidong" to "激动",
            "lingshi" to "零食"
        )
        for ((py, exp) in placesAndHot) {
            add(ZhCase(catE, "quanpin", py, exp))
        }

        // (f) Mixed Terms Positive (10) + Anti-Hijack Negative (10)
        val catFPos = "(f-pos) Mixed Terms Positive"
        add(ZhCase(catFPos, "quanpin", "upan", "U盘"))
        add(ZhCase(catFPos, "quanpin", "wifimima", "WiFi密码"))
        add(ZhCase(catFPos, "quanpin", "appxiazai", "App下载"))
        add(ZhCase(catFPos, "quanpin", "ddayin", "D打印", prevChar = '3'))
        add(ZhCase(catFPos, "quanpin", "gwangluo", "G网络", prevChar = '5'))
        add(ZhCase(catFPos, "quanpin", "sdian", "S店", prevChar = '4'))
        add(ZhCase(catFPos, "quanpin", "kshipin", "K视频", prevChar = '4'))
        add(ZhCase(catFPos, "quanpin", "txu", "T恤"))
        add(ZhCase(catFPos, "quanpin", "kge", "K歌"))
        add(ZhCase(catFPos, "quanpin", "bili", "B站", expectRank2 = true))

        val catFNeg = "(f-neg) Mixed Terms Anti-Hijack"
        add(ZhCase(catFNeg, "quanpin", "bili", "比例", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "xiaohe", "qqmi", "球迷", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "xiaohe", "aayi", "阿姨", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "microsoft", "ipji", "春季", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "xiaohe", "krui", "款式", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "quanpin", "simen", "四门", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "quanpin", "abushi", "啊不是", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "quanpin", "ahaoba", "啊好吧", isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "quanpin", "shui", "水", prevChar = '3', isAntiHijackNegative = true))
        add(ZhCase(catFNeg, "quanpin", "geren", "个人", prevChar = '3', isAntiHijackNegative = true))
    }

    internal fun buildHandwritingCases(): List<HandwritingCase> {
        fun h(x0: Float, y0: Float, x1: Float) = StrokeSpec('h', x0, y0, x1, y0 - 4f, bow = -3f)
        fun s(x0: Float, y0: Float, y1: Float) = StrokeSpec('s', x0, y0, x0, y1, bow = 2f)
        fun p(x0: Float, y0: Float, x1: Float, y1: Float) = StrokeSpec('p', x0, y0, x1, y1, bow = 8f)
        fun n(x0: Float, y0: Float, x1: Float, y1: Float) = StrokeSpec('n', x0, y0, x1, y1, bow = -6f)
        fun dot(x0: Float, y0: Float) = StrokeSpec('n', x0, y0, x0 + 24f, y0 + 26f, bow = 2f)
        fun z(x0: Float, y0: Float, xm: Float, ym: Float, x1: Float, y1: Float) =
            StrokeSpec('z', x0, y0, x1, y1, xMid = xm, yMid = ym)

        return listOf(
            HandwritingCase("一", "h", listOf(h(50f, 100f, 250f))),
            HandwritingCase("二", "hh", listOf(h(80f, 65f, 220f), h(45f, 140f, 255f))),
            HandwritingCase("三", "hhh", listOf(h(75f, 45f, 225f), h(90f, 100f, 210f), h(45f, 155f, 255f))),
            HandwritingCase("十", "hs", listOf(h(55f, 95f, 245f), s(150f, 25f, 178f))),
            HandwritingCase("工", "hsh", listOf(h(75f, 45f, 225f), s(150f, 45f, 155f), h(50f, 155f, 250f))),
            HandwritingCase("土", "hsh", listOf(h(85f, 90f, 215f), s(150f, 28f, 158f), h(48f, 160f, 252f))),
            HandwritingCase("王", "hhsh", listOf(h(75f, 42f, 225f), h(85f, 98f, 215f), s(150f, 42f, 158f), h(48f, 160f, 252f))),
            HandwritingCase("人", "pn", listOf(p(155f, 28f, 65f, 175f), n(132f, 88f, 238f, 175f))),
            HandwritingCase("大", "hpn", listOf(h(60f, 82f, 240f), p(150f, 25f, 62f, 175f), n(150f, 82f, 242f, 175f))),
            HandwritingCase("天", "hhpn", listOf(h(78f, 45f, 222f), h(58f, 96f, 242f), p(150f, 46f, 62f, 175f), n(150f, 96f, 242f, 175f))),
            HandwritingCase("木", "hspn", listOf(h(62f, 75f, 238f), s(150f, 22f, 182f), p(150f, 75f, 62f, 168f), n(150f, 75f, 238f, 168f))),
            HandwritingCase("本", "hspnh", listOf(h(62f, 72f, 238f), s(150f, 22f, 182f), p(150f, 72f, 62f, 165f), n(150f, 72f, 238f, 165f), h(102f, 142f, 198f))),
            HandwritingCase("口", "szh", listOf(s(85f, 45f, 155f), z(85f, 45f, 215f, 45f, 215f, 155f), h(85f, 155f, 215f))),
            HandwritingCase("日", "szhh", listOf(s(90f, 35f, 165f), z(90f, 35f, 210f, 35f, 210f, 165f), h(92f, 100f, 208f), h(90f, 165f, 210f))),
            HandwritingCase("目", "szhhh", listOf(s(95f, 28f, 172f), z(95f, 28f, 205f, 28f, 205f, 172f), h(96f, 76f, 204f), h(96f, 124f, 204f), h(95f, 172f, 205f))),
            HandwritingCase("田", "szhsh", listOf(s(75f, 38f, 162f), z(75f, 38f, 225f, 38f, 225f, 162f), h(78f, 100f, 222f), s(150f, 40f, 160f), h(75f, 162f, 225f))),
            HandwritingCase("中", "szhs", listOf(s(78f, 62f, 132f), z(78f, 62f, 222f, 62f, 222f, 132f), h(78f, 132f, 222f), s(150f, 20f, 184f))),
            HandwritingCase("小", "zpn", listOf(z(150f, 30f, 150f, 168f, 118f, 145f), p(105f, 82f, 58f, 148f), dot(195f, 82f))),
            HandwritingCase("水", "zzpn", listOf(z(150f, 25f, 150f, 172f, 118f, 148f), z(62f, 88f, 122f, 88f, 64f, 158f), p(230f, 62f, 165f, 112f), n(156f, 98f, 242f, 168f))),
            HandwritingCase("火", "nppn", listOf(dot(72f, 78f), p(226f, 65f, 175f, 115f), p(150f, 26f, 68f, 174f), n(145f, 96f, 236f, 174f))),
            HandwritingCase("山", "szs", listOf(s(150f, 30f, 158f), z(72f, 78f, 72f, 158f, 228f, 158f), s(228f, 75f, 164f))),
            HandwritingCase("心", "nznn", listOf(dot(58f, 105f), z(102f, 85f, 118f, 156f, 215f, 150f), dot(142f, 58f), dot(224f, 88f))),
            HandwritingCase("手", "phhz", listOf(p(205f, 28f, 92f, 56f), h(78f, 82f, 222f), h(54f, 118f, 246f), z(150f, 48f, 152f, 174f, 115f, 152f))),
            HandwritingCase("月", "pzhh", listOf(p(112f, 30f, 42f, 168f), z(112f, 30f, 212f, 30f, 212f, 168f), h(100f, 82f, 210f), h(88f, 126f, 210f))),
            HandwritingCase("女", "zph", listOf(z(138f, 32f, 96f, 118f, 212f, 168f), p(192f, 68f, 82f, 172f), h(52f, 88f, 248f))),
            HandwritingCase("子", "zzh", listOf(z(88f, 40f, 205f, 40f, 148f, 82f), z(148f, 82f, 152f, 172f, 118f, 148f), h(55f, 106f, 245f))),
            HandwritingCase("马", "zzh", listOf(z(85f, 40f, 202f, 40f, 190f, 98f), z(92f, 42f, 82f, 108f, 216f, 114f), h(58f, 154f, 238f))),
            HandwritingCase("门", "snz", listOf(s(78f, 42f, 174f), dot(112f, 32f), z(138f, 42f, 222f, 42f, 222f, 174f))),
            HandwritingCase("飞", "zpn", listOf(z(72f, 48f, 195f, 44f, 238f, 168f), p(215f, 76f, 158f, 120f), dot(172f, 108f))),
            HandwritingCase("风", "pzpn", listOf(p(108f, 36f, 38f, 172f), z(108f, 36f, 215f, 36f, 238f, 168f), p(182f, 68f, 112f, 152f), n(116f, 74f, 186f, 152f)))
        )
    }

    // ==================== Formatting & Reporting Helpers ====================

    internal fun recordSection(key: String, summaryRow: String, markdown: String) {
        synchronized(ImeBenchmarkStore.reportLock) {
            ImeBenchmarkStore.reportSections[key] = markdown
            ImeBenchmarkStore.summaryRows[key] = summaryRow
            println(markdown)
            val reportFile = ImeBenchmarkStore.writeConsolidatedReport()
            assertTrue(
                "Benchmark report must exist and be non-empty at ${reportFile.absolutePath}",
                reportFile.exists() && reportFile.length() > 100L
            )
        }
    }

}

internal object ImeBenchmarkStore {
    internal const val RNG_SEED = 20261129L

    private val envLock = Any()
    private var cachedEnv: BenchEnv? = null

    internal val reportLock = Any()
    internal val reportSections = LinkedHashMap<String, String>()
    internal val summaryRows = LinkedHashMap<String, String>()

    private fun locateDictAsset(filename: String): File? {
        val candidates = listOf(
            File("src/main/assets/dict/$filename"),
            File("app/src/main/assets/dict/$filename"),
            File("android/app/src/main/assets/dict/$filename")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    private fun gunzipTo(src: File, dst: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(src), 64 * 1024)).use { gz ->
            FileOutputStream(dst).use { out ->
                gz.copyTo(out, 64 * 1024)
            }
        }
    }

    internal fun ensureInitialized(): BenchEnv = synchronized(envLock) {
        cachedEnv?.let { return it }

        val baseAsset = locateDictAsset("rime_base_words.sqlite.gz")
        val charsAsset = locateDictAsset("single_chars.json.gz")
        assumeTrue(
            "Production benchmark requires rime_base_words.sqlite.gz and single_chars.json.gz",
            baseAsset != null && charsAsset != null
        )

        val tempDir = Files.createTempDirectory("nexime-bench").toFile()
        val sqliteFile = File(tempDir, "rime_base_words.sqlite")
        val singleCharsFile = File(tempDir, "single_chars.json")
        val userSqliteFile = File(tempDir, "user_dict.sqlite")

        gunzipTo(checkNotNull(baseAsset), sqliteFile)
        gunzipTo(checkNotNull(charsAsset), singleCharsFile)

        val customSrc = listOf(
            File("src/main/assets/dict/custom_phrases.json"),
            File("app/src/main/assets/dict/custom_phrases.json"),
            File("android/app/src/main/assets/dict/custom_phrases.json")
        ).firstOrNull { it.exists() && it.isFile }
        val customPhrasesFile = customSrc?.let { src ->
            File(tempDir, "custom_phrases.json").also { src.copyTo(it, overwrite = true) }
        }

        // Instantiate real production engines
        val lexicon = AndroidPhaseZeroLexicon(
            sqliteFile = sqliteFile,
            singleCharsFile = singleCharsFile,
            customPhrasesFile = customPhrasesFile
        )
        val wubiEngine = WubiAndEnglishEngine(
            baseSqliteFile = sqliteFile,
            userSqliteFile = userSqliteFile
        )
        val phoneticEngine = PhoneticAutocorrectAndNextWordEngine(
            baseSqliteFile = sqliteFile,
            userSqliteFile = userSqliteFile
        )

        // 1. Wait for AndroidPhaseZeroLexicon background loader (DB + single_chars + jianpin + T9 + tones/strokes)
        lexicon.awaitBackgroundLoadForTest(timeoutMs = 60_000L)

        // 2. Warm up WubiAndEnglishEngine & PhoneticAutocorrectAndNextWordEngine on a non-main worker thread
        //    so main-thread DB guards never return null, and wait until the full 18.5k SymSpell index is ready.
        val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "nexime-bench-warmup").apply { isDaemon = true }
        }
        try {
            worker.submit {
                wubiEngine.queryEnglish("worls", limit = 8, typoTolerant = true)
                val exp = ShuangpinDecoder.expandInputBySchema("nihap", "quanpin")
                phoneticEngine.queryAutocorrect("nihap", "quanpin", exp, existingTopRawWeight = 0L, limit = 6)

                val deadlineMs = System.currentTimeMillis() + 60_000L
                while (System.currentTimeMillis() < deadlineMs) {
                    if (wubiEngine.isStandardLowercaseEnglishWord("architecture")) {
                        break
                    }
                    Thread.sleep(50L)
                }
            }.get(65L, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }

        // 3. Query real SQLite row counts and load production-sized GlideTypingEngine vocabularies
        //    (top 15,000 en_words + top 12,500 base_words) via SQLiteDatabase.OPEN_READONLY.
        var baseWordsRows = 0L
        var enWordsRows = 0L
        var charStrokesRows = 0L
        val enGlideWords = ArrayList<Pair<String, Long>>(15_000)
        val pyGlideWords = ArrayList<Triple<String, String, Long>>(12_500)

        val db = SQLiteDatabase.openDatabase(
            sqliteFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        try {
            db.rawQuery("SELECT COUNT(*) FROM base_words", null).use { c ->
                if (c.moveToFirst()) baseWordsRows = c.getLong(0)
            }
            db.rawQuery("SELECT COUNT(*) FROM en_words", null).use { c ->
                if (c.moveToFirst()) enWordsRows = c.getLong(0)
            }
            db.rawQuery("SELECT COUNT(*) FROM char_strokes", null).use { c ->
                if (c.moveToFirst()) charStrokesRows = c.getLong(0)
            }
            db.rawQuery(
                "SELECT word, weight FROM en_words WHERE rank = 0 ORDER BY weight DESC LIMIT 15000",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0) ?: continue
                    val wt = c.getLong(1).coerceAtLeast(1L)
                    if (w.length in 2..24) {
                        enGlideWords.add(w to wt)
                    }
                }
            }
            db.rawQuery(
                "SELECT word, py, weight FROM base_words WHERE length(py) BETWEEN 2 AND 20 ORDER BY weight DESC LIMIT 20000",
                null
            ).use { c ->
                while (c.moveToNext() && pyGlideWords.size < 12_500) {
                    val w = c.getString(0) ?: continue
                    val py = c.getString(1) ?: continue
                    val wt = c.getLong(2).coerceAtLeast(1L)
                    val cpCount = w.codePointCount(0, w.length)
                    if (cpCount in 1..4 && py.length in 2..20) {
                        pyGlideWords.add(Triple(w, py, wt))
                    }
                }
            }
        } finally {
            db.close()
        }

        assertTrue("Expected > 500,000 base_words rows, got $baseWordsRows", baseWordsRows > 500_000L)
        assertTrue("Expected > 10,000 en_words rows, got $enWordsRows", enWordsRows > 10_000L)
        assertTrue("Expected > 30,000 char_strokes rows, got $charStrokesRows", charStrokesRows > 30_000L)

        GlideTypingEngine.loadEnglishVocabulary(enGlideWords, maxWords = 15_000)
        GlideTypingEngine.loadPinyinVocabulary(pyGlideWords, maxWords = 12_500)

        assertTrue(
            "Expected English glide vocabulary >= 10,000, got ${GlideTypingEngine.englishVocabularySize}",
            GlideTypingEngine.englishVocabularySize >= 10_000
        )
        assertTrue(
            "Expected Pinyin glide vocabulary >= 10,000, got ${GlideTypingEngine.pinyinVocabularySize}",
            GlideTypingEngine.pinyinVocabularySize >= 10_000
        )

        BenchEnv(
            tempDir = tempDir,
            sqliteFile = sqliteFile,
            singleCharsFile = singleCharsFile,
            customPhrasesFile = customPhrasesFile,
            userSqliteFile = userSqliteFile,
            baseWordsRows = baseWordsRows,
            enWordsRows = enWordsRows,
            charStrokesRows = charStrokesRows,
            lexicon = lexicon,
            wubiEngine = wubiEngine,
            phoneticEngine = phoneticEngine
        ).also { cachedEnv = it }
    }

    private fun resolveReportFile(): File {
        val baseDir = when {
            File("build").exists() -> File("build/reports")
            File("app/build").exists() -> File("app/build/reports")
            else -> File("build/reports")
        }
        baseDir.mkdirs()
        return File(baseDir, "nexime_quantitative_benchmark.md")
    }

    internal fun writeConsolidatedReport(): File {
        val reportFile = resolveReportFile()
        val e = cachedEnv
        val content = buildString {
            appendLine("# NexIME Android — Quantitative Benchmark Scorecard")
            appendLine()
            appendLine("- **Deterministic RNG Seed**: `$RNG_SEED`")
            if (e != null) {
                appendLine("- **Production SQLite Rows**: `base_words` = `${e.baseWordsRows}`, `en_words` = `${e.enWordsRows}`, `char_strokes` = `${e.charStrokesRows}`")
                appendLine("- **Glide Vocabularies**: English = `${GlideTypingEngine.englishVocabularySize}`, Pinyin = `${GlideTypingEngine.pinyinVocabularySize}`")
            }
            appendLine()
            appendLine("## Executive Summary")
            appendLine()
            appendLine("| Suite | Primary Accuracy | Secondary / Guard Metric | Latency (p50 / p95) |")
            appendLine("|---|---|---|---|")
            for (row in summaryRows.values) {
                appendLine(row)
            }
            appendLine()
            for (section in reportSections.values) {
                append(section)
            }
        }
        reportFile.writeText(content, Charsets.UTF_8)
        return reportFile
    }

    fun tearDownEnv() {
        synchronized(reportLock) {
            if (reportSections.isNotEmpty()) {
                val f = writeConsolidatedReport()
                println("\n[NexIME Quantitative Benchmark] Consolidated report written to: ${f.absolutePath}")
            }
        }
        synchronized(envLock) {
            cachedEnv?.let { e ->
                runCatching { e.lexicon.close() }
                runCatching { e.wubiEngine.close() }
                runCatching { e.phoneticEngine.close() }
                runCatching { e.tempDir.deleteRecursively() }
            }
            cachedEnv = null
        }
    }

    internal fun percentileMs(latenciesNs: List<Long>, p: Double): Double {
        if (latenciesNs.isEmpty()) return 0.0
        val sorted = latenciesNs.sorted()
        val idx = ((p / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx] / 1_000_000.0
    }

    internal fun pct(num: Int, den: Int): String {
        if (den <= 0) return "0.00%"
        return String.format(Locale.US, "%.2f%%", (num * 100.0) / den.toDouble())
    }

    internal fun fmt3(v: Double): String = String.format(Locale.US, "%.3f", v)
    internal fun fmt4(v: Double): String = String.format(Locale.US, "%.4f", v)

    // -------------------- Benchmark 1 Dataset: 150 Diverse English Words --------------------
    internal val ENGLISH_GLIDE_WORDS: List<String> = listOf(
        // Short (2-3 letters, 25)
        "the", "and", "for", "you", "are", "not", "but", "can", "all", "one",
        "out", "day", "get", "has", "him", "his", "how", "now", "our", "see",
        "two", "way", "who", "yes", "new",
        // Everyday medium (4-6 letters, 45)
        "hello", "world", "about", "after", "again", "below", "could", "every", "first", "found",
        "great", "house", "large", "learn", "never", "other", "place", "plant", "point", "right",
        "small", "sound", "spell", "still", "study", "their", "there", "these", "thing", "think",
        "three", "water", "where", "which", "would", "write", "music", "phone", "smile", "thank",
        "today", "night", "light", "happy", "train",
        // Long & technical (7-12 letters, 35)
        "android", "keyboard", "computer", "internet", "software", "language", "question",
        "remember", "together", "tomorrow", "beautiful", "different", "important", "something",
        "sometimes", "understand", "wonderful", "yesterday", "available", "community", "developer",
        "education", "experience", "government", "information", "interesting", "performance",
        "programming", "technology", "university", "application", "environment", "engineering",
        "management", "restaurant",
        // Vertical / tight-cluster starts (20)
        "quick", "quiet", "quite", "power", "paper", "people", "please", "public", "window", "winter",
        "within", "without", "energy", "enough", "engine", "family", "friend", "future", "garden", "global",
        // Double-letter words (25)
        "coffee", "letter", "better", "little", "school", "summer", "dinner", "butter", "matter", "common",
        "follow", "happen", "middle", "office", "pretty", "really", "yellow", "sleep", "speed", "sweet",
        "apple", "green", "street", "screen", "meeting"
    )

    // -------------------- Benchmark 2 Dataset: 100 Everyday Chinese Pinyin Words --------------------
    internal val PINYIN_GLIDE_WORDS: List<Pair<String, String>> = listOf(
        // Greetings & High-Frequency Connectors (20)
        "nihao" to "你好", "xiexie" to "谢谢", "zhongguo" to "中国", "beijing" to "北京",
        "shanghai" to "上海", "women" to "我们", "nimen" to "你们", "tamen" to "他们",
        "shenme" to "什么", "meiyou" to "没有", "keyi" to "可以", "zhege" to "这个",
        "zhidao" to "知道", "jiushi" to "就是", "yige" to "一个", "danshi" to "但是",
        "suoyi" to "所以", "yinwei" to "因为", "ruguo" to "如果", "suiran" to "虽然",
        // Time & Daily Rhythm (20)
        "jintian" to "今天", "mingtian" to "明天", "zuotian" to "昨天", "xianzai" to "现在",
        "shijian" to "时间", "shihou" to "时候", "zaoshang" to "早上", "wanshang" to "晚上",
        "zhongwu" to "中午", "zhoumo" to "周末", "xingqi" to "星期", "yihou" to "以后",
        "yiqian" to "以前", "mashang" to "马上", "gangcai" to "刚才", "jingchang" to "经常",
        "yizhi" to "一直", "meitian" to "每天", "jinnian" to "今年", "qunian" to "去年",
        // Work & Technology (20)
        "gongzuo" to "工作", "xuexi" to "学习", "shouji" to "手机", "diannao" to "电脑",
        "wangluo" to "网络", "ruanjian" to "软件", "xitong" to "系统", "shuju" to "数据",
        "chengxu" to "程序", "kaifa" to "开发", "ceshi" to "测试", "wenti" to "问题",
        "fangfa" to "方法", "gongsi" to "公司", "laoban" to "老板", "tongshi" to "同事",
        "huiyi" to "会议", "xiangmu" to "项目", "jihua" to "计划", "baogao" to "报告",
        // People, Cities & Travel (20)
        "pengyou" to "朋友", "jiaren" to "家人", "laoshi" to "老师", "xuesheng" to "学生",
        "yisheng" to "医生", "guangzhou" to "广州", "shenzhen" to "深圳", "hangzhou" to "杭州",
        "chengdu" to "成都", "nanjing" to "南京", "wuhan" to "武汉", "chongqing" to "重庆",
        "suzhou" to "苏州", "ditie" to "地铁", "feiji" to "飞机", "huoche" to "火车",
        "jichang" to "机场", "jiudian" to "酒店", "gongyuan" to "公园", "yiyuan" to "医院",
        // Emotions, Food & Daily Verbs (20)
        "xihuan" to "喜欢", "kaixin" to "开心", "gaoxing" to "高兴", "kuaile" to "快乐",
        "ganxie" to "感谢", "duibuqi" to "对不起", "meiguanxi" to "没关系", "chifan" to "吃饭",
        "heshui" to "喝水", "shuijiao" to "睡觉", "shangban" to "上班", "xiaban" to "下班",
        "gouwu" to "购物", "lvyou" to "旅游", "yundong" to "运动", "kanshu" to "看书",
        "tingge" to "听歌", "dianying" to "电影", "kafei" to "咖啡", "naicha" to "奶茶"
    )

    // -------------------- Benchmark 3 Dataset: 120 English Typos + 30 FP Guard Words --------------------
    internal val ENGLISH_TYPO_CASES: List<EnTypoCase> = listOf(
        // Transpositions (25)
        EnTypoCase("Transpositions", "teh", "the"),
        EnTypoCase("Transpositions", "adn", "and"),
        EnTypoCase("Transpositions", "taht", "that"),
        EnTypoCase("Transpositions", "waht", "what"),
        EnTypoCase("Transpositions", "wrold", "world"),
        EnTypoCase("Transpositions", "thier", "their"),
        EnTypoCase("Transpositions", "recieve", "receive"),
        EnTypoCase("Transpositions", "becuase", "because"),
        EnTypoCase("Transpositions", "wierd", "weird"),
        EnTypoCase("Transpositions", "fucntion", "function"),
        EnTypoCase("Transpositions", "thansk", "thanks"),
        EnTypoCase("Transpositions", "knwo", "know"),
        EnTypoCase("Transpositions", "abotu", "about"),
        EnTypoCase("Transpositions", "jsut", "just"),
        EnTypoCase("Transpositions", "tpye", "type"),
        EnTypoCase("Transpositions", "fomr", "from"),
        EnTypoCase("Transpositions", "htis", "this"),
        EnTypoCase("Transpositions", "wtih", "with"),
        EnTypoCase("Transpositions", "hvae", "have"),
        EnTypoCase("Transpositions", "woudl", "would"),
        EnTypoCase("Transpositions", "peopel", "people"),
        EnTypoCase("Transpositions", "freind", "friend"),
        EnTypoCase("Transpositions", "serivce", "service"),
        EnTypoCase("Transpositions", "langauge", "language"),
        EnTypoCase("Transpositions", "compuetr", "computer"),

        // Fat-Finger Adjacent Substitutions (35)
        EnTypoCase("Fat-Finger Adjacent", "helpo", "hello"),
        EnTypoCase("Fat-Finger Adjacent", "worls", "world"),
        EnTypoCase("Fat-Finger Adjacent", "compyter", "computer"),
        EnTypoCase("Fat-Finger Adjacent", "keybiard", "keyboard"),
        EnTypoCase("Fat-Finger Adjacent", "mornung", "morning"),
        EnTypoCase("Fat-Finger Adjacent", "problen", "problem"),
        EnTypoCase("Fat-Finger Adjacent", "messafe", "message"),
        EnTypoCase("Fat-Finger Adjacent", "tiday", "today"),
        EnTypoCase("Fat-Finger Adjacent", "tomorriw", "tomorrow"),
        EnTypoCase("Fat-Finger Adjacent", "impirtant", "important"),
        EnTypoCase("Fat-Finger Adjacent", "debeloper", "developer"),
        EnTypoCase("Fat-Finger Adjacent", "androud", "android"),
        EnTypoCase("Fat-Finger Adjacent", "weatger", "weather"),
        EnTypoCase("Fat-Finger Adjacent", "projrct", "project"),
        EnTypoCase("Fat-Finger Adjacent", "meetung", "meeting"),
        EnTypoCase("Fat-Finger Adjacent", "studemt", "student"),
        EnTypoCase("Fat-Finger Adjacent", "busimess", "business"),
        EnTypoCase("Fat-Finger Adjacent", "imternet", "internet"),
        EnTypoCase("Fat-Finger Adjacent", "softwate", "software"),
        EnTypoCase("Fat-Finger Adjacent", "netwprk", "network"),
        EnTypoCase("Fat-Finger Adjacent", "custoner", "customer"),
        EnTypoCase("Fat-Finger Adjacent", "compamy", "company"),
        EnTypoCase("Fat-Finger Adjacent", "servuce", "service"),
        EnTypoCase("Fat-Finger Adjacent", "sysyem", "system"),
        EnTypoCase("Fat-Finger Adjacent", "progran", "program"),
        EnTypoCase("Fat-Finger Adjacent", "engimeer", "engineer"),
        EnTypoCase("Fat-Finger Adjacent", "histpry", "history"),
        EnTypoCase("Fat-Finger Adjacent", "sciemce", "science"),
        EnTypoCase("Fat-Finger Adjacent", "pictyre", "picture"),
        EnTypoCase("Fat-Finger Adjacent", "kitchrn", "kitchen"),
        EnTypoCase("Fat-Finger Adjacent", "chivken", "chicken"),
        EnTypoCase("Fat-Finger Adjacent", "wimdows", "windows"),
        EnTypoCase("Fat-Finger Adjacent", "battrry", "battery"),
        EnTypoCase("Fat-Finger Adjacent", "chargwr", "charger"),
        EnTypoCase("Fat-Finger Adjacent", "spesker", "speaker"),

        // Omissions & Double-Letter Slips (30)
        EnTypoCase("Omissions & Double-Letter", "helo", "hello"),
        EnTypoCase("Omissions & Double-Letter", "gogle", "google"),
        EnTypoCase("Omissions & Double-Letter", "wrld", "world"),
        EnTypoCase("Omissions & Double-Letter", "beter", "better"),
        EnTypoCase("Omissions & Double-Letter", "alwys", "always"),
        EnTypoCase("Omissions & Double-Letter", "evry", "every"),
        EnTypoCase("Omissions & Double-Letter", "diffrent", "different"),
        EnTypoCase("Omissions & Double-Letter", "probaly", "probably"),
        EnTypoCase("Omissions & Double-Letter", "realy", "really"),
        EnTypoCase("Omissions & Double-Letter", "finaly", "finally"),
        EnTypoCase("Omissions & Double-Letter", "usally", "usually"),
        EnTypoCase("Omissions & Double-Letter", "sucess", "success"),
        EnTypoCase("Omissions & Double-Letter", "adress", "address"),
        EnTypoCase("Omissions & Double-Letter", "tomorow", "tomorrow"),
        EnTypoCase("Omissions & Double-Letter", "necesary", "necessary"),
        EnTypoCase("Omissions & Double-Letter", "occured", "occurred"),
        EnTypoCase("Omissions & Double-Letter", "untill", "until"),
        EnTypoCase("Omissions & Double-Letter", "definately", "definitely"),
        EnTypoCase("Omissions & Double-Letter", "seperate", "separate"),
        EnTypoCase("Omissions & Double-Letter", "helllo", "hello"),
        EnTypoCase("Omissions & Double-Letter", "thiss", "this"),
        EnTypoCase("Omissions & Double-Letter", "goodd", "good"),
        EnTypoCase("Omissions & Double-Letter", "comming", "coming"),
        EnTypoCase("Omissions & Double-Letter", "runing", "running"),
        EnTypoCase("Omissions & Double-Letter", "stoped", "stopped"),
        EnTypoCase("Omissions & Double-Letter", "plannning", "planning"),
        EnTypoCase("Omissions & Double-Letter", "begining", "beginning"),
        EnTypoCase("Omissions & Double-Letter", "writting", "writing"),
        EnTypoCase("Omissions & Double-Letter", "happpy", "happy"),
        EnTypoCase("Omissions & Double-Letter", "cofffee", "coffee"),

        // Extra Insertions (15)
        EnTypoCase("Extra Insertions", "hhello", "hello"),
        EnTypoCase("Extra Insertions", "worldd", "world"),
        EnTypoCase("Extra Insertions", "compuiter", "computer"),
        EnTypoCase("Extra Insertions", "keyboadrd", "keyboard"),
        EnTypoCase("Extra Insertions", "mornigng", "morning"),
        EnTypoCase("Extra Insertions", "togetherr", "together"),
        EnTypoCase("Extra Insertions", "abouit", "about"),
        EnTypoCase("Extra Insertions", "thankls", "thanks"),
        EnTypoCase("Extra Insertions", "pleasde", "please"),
        EnTypoCase("Extra Insertions", "friewnd", "friend"),
        EnTypoCase("Extra Insertions", "schoiol", "school"),
        EnTypoCase("Extra Insertions", "imporetant", "important"),
        EnTypoCase("Extra Insertions", "understsand", "understand"),
        EnTypoCase("Extra Insertions", "messasge", "message"),
        EnTypoCase("Extra Insertions", "problerm", "problem"),

        // Contractions (15)
        EnTypoCase("Contractions", "dont", "don't"),
        EnTypoCase("Contractions", "im", "I'm"),
        EnTypoCase("Contractions", "cant", "can't"),
        EnTypoCase("Contractions", "wont", "won't"),
        EnTypoCase("Contractions", "ive", "I've"),
        EnTypoCase("Contractions", "youre", "you're"),
        EnTypoCase("Contractions", "didnt", "didn't"),
        EnTypoCase("Contractions", "doesnt", "doesn't"),
        EnTypoCase("Contractions", "isnt", "isn't"),
        EnTypoCase("Contractions", "thats", "that's"),
        EnTypoCase("Contractions", "whats", "what's"),
        EnTypoCase("Contractions", "wasnt", "wasn't"),
        EnTypoCase("Contractions", "couldnt", "couldn't"),
        EnTypoCase("Contractions", "wouldnt", "wouldn't"),
        EnTypoCase("Contractions", "shouldnt", "shouldn't")
    )

    internal val ENGLISH_FP_GUARD_WORDS: List<String> = listOf(
        "form", "from", "ill", "id", "were", "well", "hell", "shell", "wed", "shed",
        "its", "code", "test", "git", "ssh", "api", "sdk", "cli", "sql", "json",
        "yaml", "kotlin", "android", "linux", "docker", "nginx", "redis", "bruh", "lmao", "yolo"
    )
}
