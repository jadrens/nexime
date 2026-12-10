package dev.nexime.ime

import android.content.Context
import java.io.DataInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.sqrt

enum class HandwritingScript(internal val assetName: String) {
    CHINESE("zh_handwriting.bin.gz"),
    JAPANESE("ja_handwriting.bin.gz"),
}

data class HandwritingMatch(val character: String, val score: Float)

class GeometricHandwritingRecognizer(private val openTemplates: (HandwritingScript) -> InputStream) {

    private class Stroke(val points: FloatArray) {
        val directions = FloatArray((SAMPLES - 1) * 2)

        init {
            for (i in directions.indices step 2) {
                val x = points[i + 2] - points[i]
                val y = points[i + 3] - points[i + 1]
                val length = sqrt(x * x + y * y)
                if (length > 0f) {
                    directions[i] = x / length
                    directions[i + 1] = y / length
                }
            }
        }
    }

    private data class Template(val character: String, val prior: Float, val strokes: List<Stroke>)

    private val chinese by lazy { readTemplates(HandwritingScript.CHINESE) }
    private val japanese by lazy { readTemplates(HandwritingScript.JAPANESE) }

    @Throws(IOException::class)
    fun recognize(
        strokes: List<List<HandwritingStrokeRecognizer.InkPoint>>,
        script: HandwritingScript,
        limit: Int = 16,
    ): List<HandwritingMatch> {
        if (limit <= 0) return emptyList()
        val ink = strokes.filter { it.isNotEmpty() }
        if (ink.isEmpty() || ink.size > 256 || ink.any { stroke ->
                stroke.any { !it.x.isFinite() || !it.y.isFinite() }
            }) return emptyList()

        val templates = when (script) {
            HandwritingScript.CHINESE -> chinese
            HandwritingScript.JAPANESE -> japanese
        }
        val normalized = normalize(ink)
        val count = normalized.size
        val distances = FloatArray(count * (count + 1))
        val bestByCharacter = HashMap<String, Float>()
        for (size in (count - 1)..(count + 1)) {
            for (template in templates[size].orEmpty()) {
                for (i in 0 until count) {
                    for (j in 0 until size) {
                        distances[i * size + j] = strokeDistance(normalized[i], template.strokes[j])
                    }
                }
                val ordered = orderedDistance(distances, count, size)
                val unordered = unorderedDistance(distances, count, size)
                val countPenalty = if (size == count) 0f else 0.12f
                val score = 0.35f * ordered + 0.65f * unordered + countPenalty + template.prior
                if (score < (bestByCharacter[template.character] ?: Float.POSITIVE_INFINITY)) {
                    bestByCharacter[template.character] = score
                }
            }
        }
        return bestByCharacter.entries
            .sortedWith(compareBy({ it.value }, { it.key }))
            .take(limit)
            .map { HandwritingMatch(it.key, it.value) }
    }

    private fun readTemplates(script: HandwritingScript): Map<Int, List<Template>> =
        openTemplates(script).buffered().use { stream ->
            stream.mark(2)
            val isGzip = stream.read() == 0x1f && stream.read() == 0x8b
            stream.reset()
            DataInputStream(if (isGzip) GZIPInputStream(stream).buffered() else stream).use { input ->
                if (input.readInt() != 0x4e584857 || input.readUnsignedByte() != 1) {
                    throw IOException("Invalid handwriting template header: ${script.assetName}")
                }
                val entries = input.readInt()
                if (entries !in 1..65535) throw IOException("Invalid handwriting template count: $entries")
                val templates = HashMap<Int, MutableList<Template>>()
                repeat(entries) {
                    val length = input.readUnsignedByte()
                    if (length !in 1..4) throw IOException("Invalid handwriting character length: $length")
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    val character = bytes.toString(Charsets.UTF_8)
                    if (character.codePointCount(0, character.length) != 1 ||
                        !character.toByteArray(Charsets.UTF_8).contentEquals(bytes)
                    ) {
                        throw IOException("Invalid handwriting character")
                    }
                    val prior = (0.002 * ln1p(input.readUnsignedShort().toDouble())).toFloat()
                    val size = input.readUnsignedByte()
                    if (size == 0) throw IOException("Empty handwriting template: $character")
                    val strokes = List(size) { Stroke(FloatArray(SAMPLES * 2) { input.readUnsignedByte() / 255f }) }
                    templates.getOrPut(size) { mutableListOf() }.add(Template(character, prior, strokes))
                }
                if (input.read() != -1) throw IOException("Trailing handwriting template data: ${script.assetName}")
                templates
            }
        }

    private fun normalize(ink: List<List<HandwritingStrokeRecognizer.InkPoint>>): List<Stroke> {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (stroke in ink) {
            for (point in stroke) {
                minX = minOf(minX, point.x.toDouble())
                minY = minOf(minY, point.y.toDouble())
                maxX = maxOf(maxX, point.x.toDouble())
                maxY = maxOf(maxY, point.y.toDouble())
            }
        }
        val midpointX = (minX + maxX) / 2
        val midpointY = (minY + maxY) / 2
        val span = maxOf(maxX - minX, maxY - minY)
        fun quantize(value: Double, midpoint: Double): Float =
            if (span < 1e-4) 128 / 255f
            else ((value - midpoint) / span * 255 + 128).toInt().coerceIn(0, 255) / 255f

        return ink.map { stroke ->
            val lengths = DoubleArray(stroke.size)
            for (i in 1 until stroke.size) {
                val dx = stroke[i].x.toDouble() - stroke[i - 1].x
                val dy = stroke[i].y.toDouble() - stroke[i - 1].y
                lengths[i] = lengths[i - 1] + hypot(dx, dy)
            }
            val points = FloatArray(SAMPLES * 2)
            var segment = 1
            for (i in 0 until SAMPLES) {
                val point = when {
                    i == 0 || lengths.last() == 0.0 -> stroke.first()
                    i == SAMPLES - 1 -> stroke.last()
                    else -> null
                }
                if (point != null) {
                    points[i * 2] = quantize(point.x.toDouble(), midpointX)
                    points[i * 2 + 1] = quantize(point.y.toDouble(), midpointY)
                } else {
                    val along = lengths.last() * i / (SAMPLES - 1)
                    while (lengths[segment] < along) segment++
                    val t = (along - lengths[segment - 1]) / (lengths[segment] - lengths[segment - 1])
                    val a = stroke[segment - 1]
                    val b = stroke[segment]
                    points[i * 2] = quantize(a.x + (b.x.toDouble() - a.x) * t, midpointX)
                    points[i * 2 + 1] = quantize(a.y + (b.y.toDouble() - a.y) * t, midpointY)
                }
            }
            Stroke(points)
        }
    }

    private fun strokeDistance(a: Stroke, b: Stroke): Float {
        var positions = 0f
        var directions = 0f
        for (i in a.points.indices step 2) {
            val dx = a.points[i] - b.points[i]
            val dy = a.points[i + 1] - b.points[i + 1]
            positions += sqrt(dx * dx + dy * dy)
        }
        for (i in a.directions.indices step 2) {
            val ax = a.directions[i]
            val ay = a.directions[i + 1]
            val bx = b.directions[i]
            val by = b.directions[i + 1]
            if ((ax != 0f || ay != 0f) && (bx != 0f || by != 0f)) {
                directions += 1f - (ax * bx + ay * by).coerceIn(-1f, 1f)
            }
        }
        return positions / SAMPLES + 0.08f * directions / (SAMPLES - 1)
    }

    private fun orderedDistance(distances: FloatArray, rows: Int, columns: Int): Float {
        val paired = minOf(rows, columns)
        if (rows == columns) {
            var total = 0f
            for (i in 0 until paired) total += distances[i * columns + i]
            return total / paired
        }
        val offset = if (rows > columns) columns else 1
        var total = 0f
        for (i in 0 until paired) total += distances[i * columns + i + offset]
        var best = total
        for (i in 0 until paired) {
            val diagonal = i * columns + i
            total += distances[diagonal] - distances[diagonal + offset]
            best = minOf(best, total)
        }
        return best / paired
    }

    private fun unorderedDistance(distances: FloatArray, rows: Int, columns: Int): Float {
        var total = 0f
        for (i in 0 until rows) {
            var best = Float.POSITIVE_INFINITY
            for (j in 0 until columns) best = minOf(best, distances[i * columns + j])
            total += best
        }
        for (j in 0 until columns) {
            var best = Float.POSITIVE_INFINITY
            for (i in 0 until rows) best = minOf(best, distances[i * columns + j])
            total += best
        }
        return total / (rows + columns)
    }

    companion object {
        private const val SAMPLES = 5

        fun loadFromAssets(context: Context, script: HandwritingScript): InputStream {
            val path = "handwriting/${script.assetName}"
            return try {
                context.assets.open(path.removeSuffix(".gz"))
            } catch (_: FileNotFoundException) {
                context.assets.open(path)
            }
        }

        fun fromAssets(context: Context): GeometricHandwritingRecognizer {
            val appContext = context.applicationContext
            return GeometricHandwritingRecognizer { loadFromAssets(appContext, it) }
        }
    }
}
