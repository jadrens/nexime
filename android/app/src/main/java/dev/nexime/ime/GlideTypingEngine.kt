package dev.nexime.ime

import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-JVM geometric QWERTY Glide / Swipe Typing Decoder (zero Android UI dependencies).
 *
 * Uses equidistant 32-point arc-length resampling over isotropic 2D QWERTY key-center coordinates
 * (`q..p` row 0, `a..l` row 1 offset +0.5, `z..m` row 2 offset +1.5), partitioned into
 * `(firstKey, lastKey)` buckets with spatial neighbor lookup so decoding checks only ~50-300
 * templates in `< 2ms`.
 *
 * Supports both English word glide decoding and Mandarin Pinyin syllable/word glide decoding.
 */
object GlideTypingEngine {

    const val RESAMPLE_COUNT = 32
    private const val DTW_RESAMPLE_COUNT = 16
    private const val DTW_BAND_RADIUS = 3
    private const val WAYPOINT_COVERAGE_THRESHOLD = 0.78f
    private const val TEMPLATE_SMOOTH_ALPHA_32 = 0.06f
    private const val TEMPLATE_SMOOTH_ALPHA_16 = 0.14f
    private const val MIN_SWIPE_ARC_LENGTH = 0.55f
    private const val ENDPOINT_NEIGHBOR_RADIUS = 1.65f
    private const val MAX_ENDPOINT_NEIGHBORS = 4

    data class GlidePoint(
        val x: Float,
        val y: Float,
        val timeMs: Long = 0L
    )

    data class GlideCandidate(
        val word: String,
        val score: Double,
        val pinyin: String = ""
    )

    private val KEY_X = FloatArray(26)
    private val KEY_Y = FloatArray(26)

    init {
        val row0 = "qwertyuiop"
        val row1 = "asdfghjkl"
        val row2 = "zxcvbnm"
        for (i in row0.indices) {
            val idx = row0[i] - 'a'
            KEY_X[idx] = i.toFloat()
            KEY_Y[idx] = 0.0f
        }
        for (i in row1.indices) {
            val idx = row1[i] - 'a'
            KEY_X[idx] = i.toFloat() + 0.5f
            KEY_Y[idx] = 1.0f
        }
        for (i in row2.indices) {
            val idx = row2[i] - 'a'
            KEY_X[idx] = i.toFloat() + 1.5f
            KEY_Y[idx] = 2.0f
        }
    }

    fun keyCenter(ch: Char): GlidePoint? {
        val idx = ch.lowercaseChar() - 'a'
        if (idx !in 0..25) return null
        return GlidePoint(KEY_X[idx], KEY_Y[idx])
    }

    /**
     * Converts pixel coordinates inside the 3-row QWERTY letter area (`0..widthPx`, `0..heightPx`)
     * into isotropic QWERTY key-grid coordinates (`x in ~0..9`, `y in ~0..2`).
     */
    fun screenToKeyGrid(
        xPx: Float,
        yPx: Float,
        areaWidthPx: Float,
        areaHeightPx: Float,
        timeMs: Long = 0L
    ): GlidePoint {
        if (areaWidthPx <= 0f || areaHeightPx <= 0f) return GlidePoint(0f, 0f, timeMs)
        val gx = (xPx / areaWidthPx) * 10.0f - 0.5f
        val gy = (yPx / areaHeightPx) * 3.0f - 0.5f
        return GlidePoint(gx.coerceIn(-0.5f, 9.5f), gy.coerceIn(-0.5f, 2.5f), timeMs)
    }

    /**
     * Converts normalized `[0..1] x [0..1]` letter-area coordinates to isotropic key-grid coordinates.
     */
    fun normalizedToKeyGrid(nx: Float, ny: Float, timeMs: Long = 0L): GlidePoint {
        return GlidePoint(
            x = (nx * 10.0f - 0.5f).coerceIn(-0.5f, 9.5f),
            y = (ny * 3.0f - 0.5f).coerceIn(-0.5f, 2.5f),
            timeMs = timeMs
        )
    }

    /**
     * Resamples a polyline into exactly `n` equidistant `(x, y)` pairs (`FloatArray(n * 2)`).
     */
    fun resamplePath(points: List<GlidePoint>, n: Int = RESAMPLE_COUNT): FloatArray {
        if (points.isEmpty() || n <= 0) return FloatArray(0)
        val out = FloatArray(n * 2)
        if (points.size == 1 || n == 1) {
            val px = points[0].x
            val py = points[0].y
            for (i in 0 until n) {
                out[i * 2] = px
                out[i * 2 + 1] = py
            }
            return out
        }

        val m = points.size
        val cumLen = FloatArray(m)
        var totalLen = 0f
        for (i in 1 until m) {
            val dx = points[i].x - points[i - 1].x
            val dy = points[i].y - points[i - 1].y
            totalLen += sqrt(dx * dx + dy * dy)
            cumLen[i] = totalLen
        }

        if (totalLen < 1e-5f) {
            val px = points[0].x
            val py = points[0].y
            for (i in 0 until n) {
                out[i * 2] = px
                out[i * 2 + 1] = py
            }
            return out
        }

        out[0] = points[0].x
        out[1] = points[0].y
        var segIdx = 0
        val step = totalLen / (n - 1).toFloat()

        for (k in 1 until n - 1) {
            val target = step * k
            while (segIdx < m - 2 && cumLen[segIdx + 1] < target) {
                segIdx++
            }
            val segStart = cumLen[segIdx]
            val segEnd = cumLen[segIdx + 1]
            val segSpan = segEnd - segStart
            val t = if (segSpan > 1e-6f) ((target - segStart) / segSpan).coerceIn(0f, 1f) else 0f
            val p0 = points[segIdx]
            val p1 = points[segIdx + 1]
            out[k * 2] = p0.x + (p1.x - p0.x) * t
            out[k * 2 + 1] = p0.y + (p1.y - p0.y) * t
        }

        out[(n - 1) * 2] = points[m - 1].x
        out[(n - 1) * 2 + 1] = points[m - 1].y
        return out
    }

    /**
     * Generates a synthetic QWERTY swipe path through the letters of `word` (deduplicating
     * consecutive identical letters like `hello` -> `helo`) for template building & unit tests.
     */
    fun buildSyntheticPath(
        word: String,
        samplesPerSegment: Int = 8,
        stepTimeMs: Long = 12L
    ): List<GlidePoint> {
        val skeleton = collapseConsecutiveLetters(word)
        if (skeleton.isEmpty()) return emptyList()
        val centers = ArrayList<GlidePoint>(skeleton.length)
        for (ch in skeleton) {
            keyCenter(ch)?.let { centers.add(it) }
        }
        if (centers.isEmpty()) return emptyList()
        if (centers.size == 1) return listOf(centers[0].copy(timeMs = 0L))

        val perSeg = samplesPerSegment.coerceAtLeast(1)
        val out = ArrayList<GlidePoint>((centers.size - 1) * perSeg + 1)
        var t = 0L
        out.add(GlidePoint(centers[0].x, centers[0].y, t))
        for (i in 0 until centers.size - 1) {
            val a = centers[i]
            val b = centers[i + 1]
            for (s in 1..perSeg) {
                t += stepTimeMs
                val frac = s.toFloat() / perSeg.toFloat()
                out.add(
                    GlidePoint(
                        x = a.x + (b.x - a.x) * frac,
                        y = a.y + (b.y - a.y) * frac,
                        timeMs = t
                    )
                )
            }
        }
        return out
    }

    internal fun collapseConsecutiveLetters(raw: String): String {
        val sb = StringBuilder(raw.length)
        var prev = '\u0000'
        for (i in raw.indices) {
            val c = raw[i].lowercaseChar()
            if (c in 'a'..'z' && c != prev) {
                sb.append(c)
                prev = c
            }
        }
        return sb.toString()
    }

    private fun pathArcLength(points: List<GlidePoint>): Float {
        if (points.size < 2) return 0f
        var len = 0f
        for (i in 1 until points.size) {
            val dx = points[i].x - points[i - 1].x
            val dy = points[i].y - points[i - 1].y
            len += sqrt(dx * dx + dy * dy)
        }
        return len
    }

    private fun resampledArcLength(pts: FloatArray): Float {
        if (pts.size < 4) return 0f
        var len = 0f
        var i = 2
        while (i < pts.size) {
            val dx = pts[i] - pts[i - 2]
            val dy = pts[i + 1] - pts[i - 1]
            len += sqrt(dx * dx + dy * dy)
            i += 2
        }
        return len
    }

    private fun nearestKeyIndices(x: Float, y: Float): IntArray {
        val scored = ArrayList<Pair<Int, Float>>(8)
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (k in 0 until 26) {
            val d = hypot(x - KEY_X[k], y - KEY_Y[k])
            if (d < bestDist) {
                bestDist = d
                bestIdx = k
            }
            if (d <= ENDPOINT_NEIGHBOR_RADIUS) {
                scored.add(k to d)
            }
        }
        if (scored.isEmpty()) {
            return intArrayOf(bestIdx)
        }
        scored.sortBy { it.second }
        val cap = min(MAX_ENDPOINT_NEIGHBORS, scored.size)
        val out = IntArray(cap)
        for (i in 0 until cap) out[i] = scored[i].first
        return out
    }

    private fun smoothInteriorWaypoints(rawPts: List<GlidePoint>, alpha: Float): List<GlidePoint> {
        if (alpha <= 0f || rawPts.size < 3) return rawPts
        val out = ArrayList<GlidePoint>(rawPts.size)
        val keep = 1f - alpha
        out.add(rawPts[0])
        for (i in 1 until rawPts.size - 1) {
            val prev = rawPts[i - 1]
            val curr = rawPts[i]
            val next = rawPts[i + 1]
            val mx = (prev.x + next.x) * 0.5f
            val my = (prev.y + next.y) * 0.5f
            out.add(
                GlidePoint(
                    x = curr.x * keep + mx * alpha,
                    y = curr.y * keep + my * alpha
                )
            )
        }
        out.add(rawPts[rawPts.size - 1])
        return out
    }

    /**
     * Zero-allocation Sakoe-Chiba banded DTW mean Euclidean distance over `DTW_RESAMPLE_COUNT` (16)
     * points (`band = 3`), absorbing phase drift caused by human corner-rounding.
     */
    private fun bandedDtwMeanDist(
        u16: FloatArray,
        t16: FloatArray,
        band: Int,
        prevBuf: FloatArray,
        currBuf: FloatArray
    ): Double {
        val n = DTW_RESAMPLE_COUNT
        var prev = prevBuf
        var curr = currBuf
        val inf = 1e9f
        for (i in 0 until n) {
            val ux = u16[i * 2]
            val uy = u16[i * 2 + 1]
            val j0 = max(0, i - band)
            val j1 = min(n - 1, i + band)
            // Reset band neighbors needed by recurrence without clearing the full row unnecessarily
            if (j0 > 0) curr[j0 - 1] = inf
            if (j1 + 1 < n) curr[j1 + 1] = inf
            for (j in j0..j1) {
                val dx = ux - t16[j * 2]
                val dy = uy - t16[j * 2 + 1]
                val d = sqrt(dx * dx + dy * dy)
                if (i == 0 && j == 0) {
                    curr[0] = d
                } else {
                    var best = inf
                    if (i > 0) {
                        val up = prev[j]
                        if (up < best) best = up
                    }
                    if (j > j0) {
                        val left = curr[j - 1]
                        if (left < best) best = left
                    }
                    if (i > 0 && j > 0) {
                        val diag = prev[j - 1]
                        if (diag < best) best = diag
                    }
                    curr[j] = d + best
                }
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n - 1].toDouble() / n.toDouble()
    }

    /**
     * Penalizes candidate words containing distinct key waypoints that the user's swipe path
     * never approaches within `WAYPOINT_COVERAGE_THRESHOLD`, cleanly rejecting phantom-letter
     * distractors (`preschooler` vs `paper`, `adhd` vs `and`, `travis` vs `thanks`, `snell` vs `small`).
     */
    private fun computeWaypointPenalty(u16: FloatArray, uniqueKeyIdx: IntArray): Double {
        val count = uniqueKeyIdx.size
        if (count == 0) return 0.0
        val threshSq = WAYPOINT_COVERAGE_THRESHOLD * WAYPOINT_COVERAGE_THRESHOLD
        var missSum = 0.0
        val uLen = u16.size
        for (kIdx in 0 until count) {
            val key = uniqueKeyIdx[kIdx]
            val kx = KEY_X[key]
            val ky = KEY_Y[key]
            var minDistSq = Float.MAX_VALUE
            var i = 0
            while (i < uLen) {
                val dx = u16[i] - kx
                val dy = u16[i + 1] - ky
                val dSq = dx * dx + dy * dy
                if (dSq < minDistSq) minDistSq = dSq
                i += 2
            }
            if (minDistSq > threshSq) {
                missSum += (sqrt(minDistSq.toDouble()) - WAYPOINT_COVERAGE_THRESHOLD.toDouble())
            }
        }
        return missSum / count.toDouble()
    }

    /**
     * Compact bucketed 32-point + 16-point DTW geometric trajectory index partitioned by `(firstKey, lastKey)`.
     */
    class GlideWordIndex private constructor(
        private val buckets: Array<Array<TemplateEntry>?>,
        val size: Int
    ) {
        internal class TemplateEntry(
            val word: String,
            val pinyin: String,
            val firstKey: Int,
            val lastKey: Int,
            val skeletonLen: Int,
            val pathLen: Float,
            val logFreq: Double,
            val resampled: FloatArray,
            val resampled16: FloatArray,
            val uniqueKeyIdx: IntArray
        )

        fun decode(points: List<GlidePoint>, limit: Int = 8): List<GlideCandidate> {
            if (points.size < 2 || limit <= 0 || size == 0) return emptyList()
            val userLen = pathArcLength(points)
            if (userLen < MIN_SWIPE_ARC_LENGTH) return emptyList()

            val userResampled = resamplePath(points, RESAMPLE_COUNT)
            if (userResampled.size != RESAMPLE_COUNT * 2) return emptyList()
            val user16 = resamplePath(points, DTW_RESAMPLE_COUNT)
            if (user16.size != DTW_RESAMPLE_COUNT * 2) return emptyList()

            val startPt = points.first()
            val endPt = points.last()
            val startKeys = nearestKeyIndices(startPt.x, startPt.y)
            val endKeys = nearestKeyIndices(endPt.x, endPt.y)

            val bestByWord = HashMap<String, GlideCandidate>(32)
            // Preallocate DTW scratch buffers once per decode call (zero per-candidate allocation).
            val dtwPrev = FloatArray(DTW_RESAMPLE_COUNT)
            val dtwCurr = FloatArray(DTW_RESAMPLE_COUNT)

            for (sk in startKeys) {
                val sdx = startPt.x - KEY_X[sk]
                val sdy = startPt.y - KEY_Y[sk]
                val startDist = sqrt(sdx * sdx + sdy * sdy).toDouble()

                for (ek in endKeys) {
                    val bucket = buckets[sk * 26 + ek] ?: continue
                    val edx = endPt.x - KEY_X[ek]
                    val edy = endPt.y - KEY_Y[ek]
                    val endDist = sqrt(edx * edx + edy * edy).toDouble()

                    for (entry in bucket) {
                        val lenRatio = abs(userLen - entry.pathLen) / max(1.5f, entry.pathLen)
                        if (lenRatio > 1.85f) continue

                        val tmpl = entry.resampled
                        var sumDist = 0.0
                        var maxDist = 0.0
                        var k = 0
                        while (k < RESAMPLE_COUNT * 2) {
                            val dx = (userResampled[k] - tmpl[k]).toDouble()
                            val dy = (userResampled[k + 1] - tmpl[k + 1]).toDouble()
                            val d = sqrt(dx * dx + dy * dy)
                            sumDist += d
                            if (d > maxDist) maxDist = d
                            k += 2
                        }
                        val meanDist = sumDist / RESAMPLE_COUNT.toDouble()
                        if (meanDist > 2.35) continue

                        val dtwDist = bandedDtwMeanDist(
                            u16 = user16,
                            t16 = entry.resampled16,
                            band = DTW_BAND_RADIUS,
                            prevBuf = dtwPrev,
                            currBuf = dtwCurr
                        )
                        val waypointPenalty = computeWaypointPenalty(user16, entry.uniqueKeyIdx)

                        // Direction / shape alignment over 8 coarse chords
                        var shapeSum = 0.0
                        val stride = (RESAMPLE_COUNT / 8) * 2
                        var s = 0
                        while (s + stride < RESAMPLE_COUNT * 2) {
                            val ux = (userResampled[s + stride] - userResampled[s]).toDouble()
                            val uy = (userResampled[s + stride + 1] - userResampled[s + 1]).toDouble()
                            val tx = (tmpl[s + stride] - tmpl[s]).toDouble()
                            val ty = (tmpl[s + stride + 1] - tmpl[s + 1]).toDouble()
                            val uNorm = sqrt(ux * ux + uy * uy)
                            val tNorm = sqrt(tx * tx + ty * ty)
                            if (uNorm > 0.15 && tNorm > 0.15) {
                                val cosSim = ((ux * tx + uy * ty) / (uNorm * tNorm)).coerceIn(-1.0, 1.0)
                                shapeSum += (1.0 - cosSim) * 0.5
                            }
                            s += stride
                        }
                        val shapePenalty = shapeSum / 7.0

                        val cost = dtwDist * 0.65 +
                            meanDist * 0.35 +
                            (startDist + endDist) * 0.40 +
                            maxDist * 0.12 +
                            shapePenalty * 0.55 +
                            lenRatio.toDouble() * 0.32 +
                            waypointPenalty * 0.85 -
                            entry.logFreq * 0.088

                        val confidence = (100.0 - cost * 18.0).coerceAtLeast(0.5)
                        val prev = bestByWord[entry.word]
                        if (prev == null || confidence > prev.score) {
                            bestByWord[entry.word] = GlideCandidate(
                                word = entry.word,
                                score = confidence,
                                pinyin = entry.pinyin
                            )
                        }
                    }
                }
            }

            if (bestByWord.isEmpty()) return emptyList()
            return bestByWord.values
                .sortedByDescending { it.score }
                .take(limit)
        }

        companion object {
            /**
             * Builds an immutable bucketed trajectory index from `(displayWord, swipeKeyLetters, weight)` triples.
             */
            fun build(
                entries: Iterable<Triple<String, String, Long>>,
                maxEntries: Int = 16_000
            ): GlideWordIndex {
                data class RawSpec(
                    val word: String,
                    val cleanKey: String,
                    val skeleton: String,
                    val weight: Long
                )
                val dedup = LinkedHashMap<String, RawSpec>(min(maxEntries, 4096))
                for ((word, swipeKey, weight) in entries) {
                    val trimmedWord = word.trim()
                    if (trimmedWord.isEmpty()) continue
                    val cleanKey = swipeKey.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                    val skeleton = collapseConsecutiveLetters(cleanKey)
                    if (skeleton.length < 2 || skeleton.length > 22) continue
                    val dedupKey = "$trimmedWord\u0000$cleanKey"
                    val prev = dedup[dedupKey]
                    val w = weight.coerceAtLeast(1L)
                    if (prev == null || w > prev.weight) {
                        dedup[dedupKey] = RawSpec(trimmedWord, cleanKey, skeleton, w)
                    }
                }

                val sorted = dedup.values
                    .sortedByDescending { it.weight }
                    .take(maxEntries)

                val bucketLists = Array<ArrayList<TemplateEntry>?>(26 * 26) { null }
                var totalCount = 0

                for (rankIdx in sorted.indices) {
                    val spec = sorted[rankIdx]
                    val word = spec.word
                    val cleanKey = spec.cleanKey
                    val skeleton = spec.skeleton
                    val rawPts = ArrayList<GlidePoint>(skeleton.length)
                    var uniqMask = 0
                    var uniqCount = 0
                    for (ch in skeleton) {
                        val idx = ch - 'a'
                        if (idx in 0..25) {
                            rawPts.add(GlidePoint(KEY_X[idx], KEY_Y[idx]))
                            val bit = 1 shl idx
                            if ((uniqMask and bit) == 0) {
                                uniqMask = uniqMask or bit
                                uniqCount++
                            }
                        }
                    }
                    if (rawPts.size < 2) continue
                    val resampled = resamplePath(
                        smoothInteriorWaypoints(rawPts, TEMPLATE_SMOOTH_ALPHA_32),
                        RESAMPLE_COUNT
                    )
                    val pathLen = resampledArcLength(resampled)
                    if (pathLen < MIN_SWIPE_ARC_LENGTH) continue
                    val resampled16 = resamplePath(
                        smoothInteriorWaypoints(rawPts, TEMPLATE_SMOOTH_ALPHA_16),
                        DTW_RESAMPLE_COUNT
                    )

                    val uniqueKeyIdx = IntArray(uniqCount)
                    var uPos = 0
                    for (k in 0 until 26) {
                        if ((uniqMask and (1 shl k)) != 0) {
                            uniqueKeyIdx[uPos++] = k
                        }
                    }

                    val fk = skeleton.first() - 'a'
                    val lk = skeleton.last() - 'a'
                    val bIdx = fk * 26 + lk
                    val list = bucketLists[bIdx] ?: ArrayList<TemplateEntry>(8).also { bucketLists[bIdx] = it }
                    val isPinyin = word.any { it.code > 127 }
                    // Rank-based Zipfian prior invariant to compressed corpus weight scales
                    // (e.g. en_words weights in [976k, 1M] vs base_words Zipfian [2k, 660k]).
                    val rankLogFreq = ln(100_000.0 / (rankIdx.toDouble() + 40.0)).coerceAtLeast(0.0)
                    list.add(
                        TemplateEntry(
                            word = word,
                            pinyin = if (isPinyin) cleanKey else "",
                            firstKey = fk,
                            lastKey = lk,
                            skeletonLen = skeleton.length,
                            pathLen = pathLen,
                            logFreq = rankLogFreq,
                            resampled = resampled,
                            resampled16 = resampled16,
                            uniqueKeyIdx = uniqueKeyIdx
                        )
                    )
                    totalCount++
                }

                val frozen = Array<Array<TemplateEntry>?>(26 * 26) { i ->
                    bucketLists[i]?.toTypedArray()
                }
                return GlideWordIndex(frozen, totalCount)
            }
        }
    }

    private val coreEnglishIndex: GlideWordIndex by lazy { buildCoreEnglishIndex() }
    private val corePinyinIndex: GlideWordIndex by lazy { buildCorePinyinIndex() }

    @Volatile
    private var customEnglishIndex: GlideWordIndex? = null

    @Volatile
    private var customPinyinIndex: GlideWordIndex? = null

    private val activeEnglishIndex: GlideWordIndex
        get() = customEnglishIndex ?: coreEnglishIndex

    private val activePinyinIndex: GlideWordIndex
        get() = customPinyinIndex ?: corePinyinIndex

    val englishVocabularySize: Int get() = activeEnglishIndex.size
    val pinyinVocabularySize: Int get() = activePinyinIndex.size

    fun loadEnglishVocabulary(words: Iterable<Pair<String, Long>>, maxWords: Int = 15_000) {
        val merged = ArrayList<Triple<String, String, Long>>(maxWords + CORE_ENGLISH_WORDS.size)
        val seenLower = HashSet<String>(min(maxWords * 2, 32_768))
        var highBandCount = 0
        var minHighBandWeight = Long.MAX_VALUE
        var maxInputWeight = 0L
        for ((w, wt) in words) {
            val clean = w.trim()
            if (clean.length in 2..24) {
                val lower = clean.lowercase(Locale.ROOT)
                if (lower.all { it in 'a'..'z' }) {
                    val safeWt = wt.coerceAtLeast(1L)
                    if (safeWt > maxInputWeight) maxInputWeight = safeWt
                    if (safeWt >= 850_000L) {
                        highBandCount++
                        if (safeWt < minHighBandWeight) minHighBandWeight = safeWt
                    }
                    seenLower.add(lower)
                    merged.add(Triple(clean, lower, safeWt))
                }
            }
        }
        val hasCompressedHighBand = highBandCount >= 2_000 && minHighBandWeight < maxInputWeight
        val bandSpan = if (hasCompressedHighBand) (maxInputWeight - minHighBandWeight).toDouble() else 0.0
        for ((w, wt) in CORE_ENGLISH_WORDS) {
            val lower = w.lowercase(Locale.ROOT)
            if (lower !in seenLower) {
                val effectiveWeight = if (hasCompressedHighBand) {
                    val frac = (wt.toDouble() / 1_000_000.0).coerceIn(0.0, 1.0)
                    max(wt, minHighBandWeight + (bandSpan * (0.65 + 0.345 * frac)).toLong())
                } else {
                    wt
                }
                seenLower.add(lower)
                merged.add(Triple(w, lower, effectiveWeight))
            }
        }
        customEnglishIndex = GlideWordIndex.build(merged, maxEntries = maxWords)
    }

    /**
     * Loads Pinyin vocabulary entries of `(hanziWord, cleanPinyinNoSpaces, weight)` plus all
     * valid Mandarin syllables so both multi-syllable words (`你好` / `nihao`) and standalone
     * syllables (`zhong`, `hao`) decode cleanly.
     */
    fun loadPinyinVocabulary(
        words: Iterable<Triple<String, String, Long>>,
        maxWords: Int = 12_500
    ) {
        val merged = ArrayList<Triple<String, String, Long>>(maxWords + CORE_PINYIN_WORDS.size + 450)
        for ((word, py, wt) in words) {
            val cleanPy = py.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            if (cleanPy.length in 2..20 && word.isNotEmpty()) {
                merged.add(Triple(word, cleanPy, wt.coerceAtLeast(1L)))
            }
        }
        for ((word, py, wt) in CORE_PINYIN_WORDS) {
            merged.add(Triple(word, py, wt))
        }
        for (syl in ShuangpinDecoder.validSyllables) {
            if (syl.length >= 2) {
                merged.add(Triple(syl, syl, 25_000L))
            }
        }
        customPinyinIndex = GlideWordIndex.build(merged, maxEntries = maxWords)
    }

    fun decodeEnglish(points: List<GlidePoint>, limit: Int = 8): List<GlideCandidate> {
        return activeEnglishIndex.decode(points, limit)
    }

    fun decodePinyin(points: List<GlidePoint>, limit: Int = 8): List<GlideCandidate> {
        val raw = activePinyinIndex.decode(points, limit)
        return raw.map { cand ->
            if (cand.pinyin.isEmpty() && cand.word.all { it in 'a'..'z' }) {
                cand.copy(pinyin = cand.word)
            } else {
                cand
            }
        }
    }

    private fun buildCoreEnglishIndex(): GlideWordIndex {
        val list = ArrayList<Triple<String, String, Long>>(CORE_ENGLISH_WORDS.size + 160)
        for ((w, wt) in CORE_ENGLISH_WORDS) {
            list.add(Triple(w, w.lowercase(Locale.ROOT), wt))
        }
        for ((w, wt) in EnglishAutocorrectEngine.PROTECTED_TECH_AND_COMMON_WORDS) {
            list.add(Triple(w, w.lowercase(Locale.ROOT), wt))
        }
        return GlideWordIndex.build(list, maxEntries = 4_000)
    }

    private fun buildCorePinyinIndex(): GlideWordIndex {
        val list = ArrayList<Triple<String, String, Long>>(CORE_PINYIN_WORDS.size + 450)
        for ((word, py, wt) in CORE_PINYIN_WORDS) {
            list.add(Triple(word, py, wt))
        }
        for (syl in ShuangpinDecoder.validSyllables) {
            if (syl.length >= 2) {
                list.add(Triple(syl, syl, 25_000L))
            }
        }
        return GlideWordIndex.build(list, maxEntries = 2_000)
    }

    private val CORE_ENGLISH_WORDS: List<Pair<String, Long>> = listOf(
        "the" to 1_000_000L, "be" to 950_000L, "to" to 940_000L, "of" to 930_000L, "and" to 920_000L,
        "in" to 900_000L, "that" to 890_000L, "have" to 880_000L, "it" to 870_000L, "for" to 860_000L,
        "not" to 850_000L, "on" to 840_000L, "with" to 830_000L, "he" to 820_000L, "as" to 810_000L,
        "you" to 805_000L, "do" to 800_000L, "at" to 795_000L, "this" to 790_000L, "but" to 785_000L,
        "his" to 780_000L, "by" to 775_000L, "from" to 770_000L, "they" to 765_000L, "we" to 760_000L,
        "say" to 755_000L, "her" to 750_000L, "she" to 745_000L, "or" to 740_000L, "an" to 735_000L,
        "will" to 730_000L, "my" to 725_000L, "one" to 720_000L, "all" to 715_000L, "would" to 710_000L,
        "there" to 705_000L, "their" to 700_000L, "what" to 695_000L, "so" to 690_000L, "up" to 685_000L,
        "out" to 680_000L, "if" to 675_000L, "about" to 670_000L, "who" to 665_000L, "get" to 660_000L,
        "which" to 655_000L, "go" to 650_000L, "me" to 645_000L, "when" to 640_000L, "make" to 635_000L,
        "can" to 630_000L, "like" to 625_000L, "time" to 620_000L, "no" to 615_000L, "just" to 610_000L,
        "him" to 605_000L, "know" to 600_000L, "take" to 595_000L, "people" to 590_000L, "into" to 585_000L,
        "year" to 580_000L, "your" to 575_000L, "good" to 570_000L, "some" to 565_000L, "could" to 560_000L,
        "them" to 555_000L, "see" to 550_000L, "other" to 545_000L, "than" to 540_000L, "then" to 535_000L,
        "now" to 530_000L, "look" to 525_000L, "only" to 520_000L, "come" to 515_000L, "its" to 510_000L,
        "over" to 505_000L, "think" to 500_000L, "also" to 495_000L, "back" to 490_000L, "after" to 485_000L,
        "use" to 480_000L, "two" to 475_000L, "how" to 470_000L, "our" to 465_000L, "work" to 460_000L,
        "first" to 455_000L, "well" to 450_000L, "way" to 445_000L, "even" to 440_000L, "new" to 435_000L,
        "want" to 430_000L, "because" to 425_000L, "any" to 420_000L, "these" to 415_000L, "give" to 410_000L,
        "day" to 405_000L, "most" to 400_000L, "us" to 395_000L, "is" to 960_000L, "are" to 875_000L,
        "was" to 865_000L, "were" to 740_000L, "been" to 710_000L, "has" to 730_000L, "had" to 720_000L,
        "did" to 680_000L, "does" to 660_000L, "hello" to 580_000L, "help" to 570_000L, "thanks" to 565_000L,
        "thank" to 560_000L, "please" to 555_000L, "world" to 540_000L, "android" to 530_000L,
        "keyboard" to 510_000L, "input" to 500_000L, "method" to 490_000L, "system" to 485_000L,
        "model" to 480_000L, "local" to 475_000L, "search" to 470_000L, "phone" to 465_000L,
        "message" to 460_000L, "update" to 455_000L, "version" to 450_000L, "check" to 445_000L,
        "build" to 440_000L, "test" to 435_000L, "code" to 430_000L, "file" to 425_000L, "data" to 420_000L,
        "user" to 415_000L, "name" to 410_000L, "number" to 405_000L, "always" to 400_000L,
        "already" to 395_000L, "again" to 390_000L, "around" to 385_000L, "another" to 380_000L,
        "available" to 375_000L, "actually" to 370_000L, "before" to 360_000L, "between" to 355_000L,
        "better" to 350_000L, "business" to 340_000L, "button" to 335_000L, "change" to 330_000L,
        "company" to 325_000L, "complete" to 320_000L, "continue" to 305_000L, "control" to 300_000L,
        "create" to 298_000L, "current" to 296_000L, "custom" to 294_000L, "default" to 292_000L,
        "delete" to 290_000L, "design" to 288_000L, "device" to 286_000L, "different" to 284_000L,
        "dictionary" to 282_000L, "display" to 280_000L, "download" to 278_000L, "during" to 276_000L,
        "early" to 272_000L, "easy" to 270_000L, "email" to 268_000L, "enable" to 266_000L,
        "engine" to 264_000L, "english" to 262_000L, "enough" to 260_000L, "error" to 258_000L,
        "every" to 256_000L, "everything" to 254_000L, "example" to 252_000L, "family" to 244_000L,
        "fast" to 242_000L, "feature" to 240_000L, "find" to 238_000L, "finish" to 236_000L,
        "follow" to 234_000L, "forward" to 230_000L, "friend" to 224_000L, "function" to 220_000L,
        "future" to 218_000L, "going" to 210_000L, "google" to 208_000L, "great" to 206_000L,
        "group" to 204_000L, "happy" to 202_000L, "here" to 198_000L, "history" to 194_000L,
        "home" to 192_000L, "hope" to 190_000L, "house" to 186_000L, "however" to 184_000L,
        "idea" to 180_000L, "image" to 178_000L, "important" to 174_000L, "include" to 172_000L,
        "information" to 168_000L, "install" to 166_000L, "instead" to 164_000L, "issue" to 158_000L,
        "keep" to 154_000L, "language" to 150_000L, "later" to 144_000L, "learn" to 140_000L,
        "leave" to 136_000L, "library" to 128_000L, "light" to 126_000L, "little" to 116_000L,
        "looking" to 108_000L, "love" to 106_000L, "maybe" to 96_000L, "memory" to 92_000L,
        "minute" to 88_000L, "mobile" to 86_000L, "money" to 80_000L, "morning" to 77_000L,
        "music" to 74_000L, "need" to 70_000L, "network" to 69_000L, "never" to 68_000L,
        "next" to 67_000L, "nice" to 66_000L, "night" to 65_000L, "nothing" to 63_000L,
        "offline" to 61_000L, "online" to 58_000L, "open" to 57_000L, "option" to 56_000L,
        "order" to 55_000L, "person" to 51_000L, "place" to 49_000L, "play" to 47_000L,
        "point" to 45_000L, "possible" to 44_000L, "problem" to 41_000L, "project" to 37_000L,
        "question" to 32_000L, "quick" to 31_000L, "ready" to 29_000L, "really" to 28_000L,
        "remember" to 25_500L, "request" to 24_000L, "result" to 23_000L, "return" to 22_500L,
        "right" to 22_000L, "school" to 19_800L, "screen" to 19_600L, "second" to 19_200L,
        "send" to 18_400L, "server" to 18_200L, "service" to 18_000L, "settings" to 17_600L,
        "should" to 17_200L, "show" to 17_000L, "simple" to 16_600L, "something" to 15_600L,
        "sorry" to 420_000L, "space" to 15_200L, "start" to 14_600L, "status" to 14_200L,
        "still" to 14_000L, "string" to 13_600L, "support" to 12_600L, "sure" to 12_400L,
        "switch" to 12_200L, "table" to 12_000L, "team" to 11_600L, "text" to 11_400L,
        "thing" to 11_000L, "though" to 10_800L, "through" to 10_400L, "today" to 10_200L,
        "together" to 10_000L, "tomorrow" to 9_900L, "tonight" to 9_800L, "touch" to 9_600L,
        "true" to 9_500L, "type" to 9_400L, "understand" to 9_200L, "until" to 9_100L,
        "very" to 8_800L, "video" to 8_700L, "voice" to 8_500L, "wait" to 8_400L,
        "water" to 8_300L, "week" to 8_200L, "welcome" to 410_000L, "where" to 8_100L,
        "while" to 7_900L, "window" to 7_600L, "without" to 7_400L, "word" to 7_300L,
        "working" to 7_200L, "write" to 7_100L, "yesterday" to 6_900L,
        "internet" to 450_000L, "computer" to 430_000L, "software" to 420_000L,
        "windows" to 390_000L, "developer" to 380_000L, "paper" to 360_000L,
        "stopped" to 350_000L, "student" to 350_000L, "meeting" to 350_000L,
        "coffee" to 340_000L, "weather" to 340_000L, "science" to 340_000L,
        "picture" to 340_000L, "office" to 340_000L, "pretty" to 340_000L,
        "apple" to 340_000L, "battery" to 330_000L, "summer" to 330_000L,
        "dinner" to 330_000L, "common" to 330_000L, "street" to 330_000L,
        "charger" to 320_000L, "letter" to 320_000L, "sleep" to 320_000L,
        "speed" to 320_000L, "green" to 320_000L, "terminal" to 320_000L,
        "hardware" to 310_000L, "middle" to 310_000L, "sweet" to 310_000L,
        "chicken" to 300_000L, "speaker" to 300_000L, "kitchen" to 290_000L,
        "yellow" to 290_000L, "butter" to 280_000L
    )

    internal val CORE_PINYIN_WORDS: List<Triple<String, String, Long>> = listOf(
        Triple("你好", "nihao", 980_000L),
        Triple("中国", "zhongguo", 970_000L),
        Triple("谢谢", "xiexie", 960_000L),
        Triple("我们", "women", 950_000L),
        Triple("你们", "nimen", 940_000L),
        Triple("他们", "tamen", 930_000L),
        Triple("什么", "shenme", 920_000L),
        Triple("没有", "meiyou", 910_000L),
        Triple("可以", "keyi", 900_000L),
        Triple("这个", "zhege", 890_000L),
        Triple("那个", "nage", 880_000L),
        Triple("知道", "zhidao", 870_000L),
        Triple("北京", "beijing", 865_000L),
        Triple("上海", "shanghai", 860_000L),
        Triple("深圳", "shenzhen", 850_000L),
        Triple("广州", "guangzhou", 845_000L),
        Triple("杭州", "hangzhou", 840_000L),
        Triple("今天", "jintian", 835_000L),
        Triple("明天", "mingtian", 830_000L),
        Triple("昨天", "zuotian", 825_000L),
        Triple("现在", "xianzai", 820_000L),
        Triple("时间", "shijian", 815_000L),
        Triple("时候", "shihou", 810_000L),
        Triple("因为", "yinwei", 805_000L),
        Triple("所以", "suoyi", 800_000L),
        Triple("但是", "danshi", 795_000L),
        Triple("如果", "ruguo", 790_000L),
        Triple("已经", "yijing", 785_000L),
        Triple("大家", "dajia", 780_000L),
        Triple("自己", "ziji", 775_000L),
        Triple("喜欢", "xihuan", 770_000L),
        Triple("工作", "gongzuo", 765_000L),
        Triple("学习", "xuexi", 760_000L),
        Triple("问题", "wenti", 755_000L),
        Triple("朋友", "pengyou", 750_000L),
        Triple("好的", "haode", 745_000L),
        Triple("好的", "haode", 745_000L),
        Triple("手机", "shouji", 740_000L),
        Triple("电脑", "diannao", 735_000L),
        Triple("输入法", "shurufa", 730_000L),
        Triple("双拼", "shuangpin", 725_000L),
        Triple("全拼", "quanpin", 720_000L),
        Triple("拼音", "pinyin", 715_000L),
        Triple("怎么", "zenme", 710_000L),
        Triple("为什么", "weishenme", 705_000L),
        Triple("怎么样", "zenmeyang", 700_000L),
        Triple("对不起", "duibuqi", 695_000L),
        Triple("没关系", "meiguanxi", 690_000L),
        Triple("不客气", "bukeqi", 685_000L),
        Triple("再见", "zaijian", 680_000L),
        Triple("晚安", "wanan", 675_000L),
        Triple("早安", "zaoan", 670_000L),
        Triple("早上好", "zaoshanghao", 665_000L),
        Triple("晚上好", "wanshanghao", 660_000L),
        Triple("吃饭", "chifan", 655_000L),
        Triple("睡觉", "shuijiao", 650_000L),
        Triple("回家", "huijia", 645_000L),
        Triple("上班", "shangban", 640_000L),
        Triple("下班", "xiaban", 635_000L),
        Triple("开心", "kaixin", 630_000L),
        Triple("快乐", "kuaile", 625_000L),
        Triple("天气", "tianqi", 620_000L),
        Triple("测试", "ceshi", 615_000L),
        Triple("软件", "ruanjian", 610_000L),
        Triple("系统", "xitong", 605_000L),
        Triple("模型", "moxing", 600_000L),
        Triple("人工智能", "rengongzhineng", 595_000L),
        Triple("中国人", "zhongguoren", 590_000L),
        Triple("生日快乐", "shengrikuaile", 585_000L),
        Triple("新年快乐", "xinniankuaile", 580_000L),
        Triple("身体健康", "shentijiankang", 575_000L),
        Triple("一切顺利", "yiqieshunli", 570_000L),
        Triple("非常感谢", "feichangganxie", 565_000L),
        Triple("不好意思", "buhaoyisi", 560_000L),
        Triple("一下子", "yixiazi", 555_000L),
        Triple("非常", "feichang", 550_000L),
        Triple("觉得", "juede", 545_000L),
        Triple("需要", "xuyao", 540_000L),
        Triple("应该", "yinggai", 535_000L),
        Triple("希望", "xiwang", 530_000L),
        Triple("开始", "kaishi", 525_000L),
        Triple("完成", "wancheng", 520_000L),
        Triple("发展", "fazhan", 515_000L),
        Triple("生活", "shenghuo", 510_000L),
        Triple("世界", "shijie", 505_000L),
        Triple("公司", "gongsi", 500_000L),
        Triple("老师", "laoshi", 495_000L),
        Triple("同学", "tongxue", 490_000L),
        Triple("孩子", "haizi", 485_000L),
        Triple("家人", "jiaren", 480_000L),
        Triple("微信", "weixin", 475_000L),
        Triple("电话", "dianhua", 470_000L),
        Triple("照片", "zhaopian", 465_000L),
        Triple("视频", "shipin", 460_000L),
        Triple("音乐", "yinyue", 455_000L),
        Triple("电影", "dianying", 450_000L),
        Triple("游戏", "youxi", 445_000L),
        Triple("咖啡", "kafei", 440_000L),
        Triple("奶茶", "naicha", 435_000L),
        Triple("火锅", "huoguo", 430_000L)
    )
}
