package dev.nexime.ime

import dev.nexime.ime.HandwritingScript.CHINESE
import dev.nexime.ime.HandwritingScript.JAPANESE
import dev.nexime.ime.HandwritingStrokeRecognizer.InkPoint
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometricHandwritingRecognizerTest {
    private val opened = mutableListOf<HandwritingScript>()
    private val recognizer = GeometricHandwritingRecognizer { script ->
        opened += script
        File("src/main/assets/handwriting", script.assetName).inputStream()
    }

    @Test
    fun ranksHandDrawnChineseCharacters() {
        assertCandidate(CHINESE, "中", middle, top = 3)
        assertCandidate(CHINESE, "人", ink(
            stroke(52, 15, 48, 34, 34, 56, 12, 78),
            stroke(47, 38, 62, 55, 78, 68, 89, 75),
        ))
        assertCandidate(CHINESE, "大", ink(
            stroke(16, 41, 40, 39, 77, 36),
            stroke(45, 9, 46, 33, 39, 55, 29, 72, 12, 84),
            stroke(48, 52, 61, 66, 77, 78, 88, 82),
        ))
        assertCandidate(CHINESE, "一", ink(stroke(10, 48, 49, 48, 90, 45)))
        assertCandidate(CHINESE, "十", ink(stroke(9, 44, 48, 40, 89, 40), stroke(50, 10, 49, 45, 50, 85)))
    }

    @Test
    fun ranksHandDrawnJapaneseCharactersWithoutDuplicateVariants() {
        assertCandidate(JAPANESE, "あ", ink(
            stroke(30, 32, 45, 34, 62, 31, 74, 28),
            stroke(50, 17, 48, 41, 45, 67, 48, 91),
            stroke(66, 43, 59, 66, 48, 78, 31, 88, 27, 75, 40, 56, 64, 49, 80, 56, 88, 73, 79, 87, 64, 95),
        ), top = 3)
        assertCandidate(JAPANESE, "い", ink(
            stroke(21, 29, 23, 51, 27, 71, 33, 78, 41, 71),
            stroke(73, 36, 84, 47, 90, 60, 93, 72),
        ))
        assertCandidate(JAPANESE, "の", ink(
            stroke(55, 27, 53, 45, 44, 63, 23, 74, 20, 59, 33, 37, 55, 26, 75, 29, 89, 44, 92, 60, 80, 77, 64, 85),
        ))
        assertCandidate(JAPANESE, "ア", ink(
            stroke(23, 26, 42, 25, 66, 22, 86, 22, 76, 34, 60, 43),
            stroke(53, 41, 51, 59, 43, 76, 33, 92),
        ))
    }

    @Test
    fun toleratesAnAdjacentStrokeSwapOrOneExtraStroke() {
        assertCandidate(CHINESE, "中", listOf(middle[0], middle[2], middle[1], middle[3]))
        assertCandidate(CHINESE, "中", middle + ink(stroke(52, 52)))
    }

    @Test
    fun ignoresEmptyOrInvalidInkAndLoadsEachScriptOnlyWhenNeeded() {
        assertTrue(recognizer.recognize(emptyList(), CHINESE).isEmpty())
        assertTrue(recognizer.recognize(listOf(emptyList()), JAPANESE).isEmpty())
        assertTrue(recognizer.recognize(listOf(listOf(InkPoint(Float.NaN, 0f))), JAPANESE).isEmpty())
        assertTrue(recognizer.recognize(middle, JAPANESE, limit = 0).isEmpty())
        assertTrue(opened.isEmpty())
        assertEquals(1, recognizer.recognize(middle, CHINESE, limit = 1).size)
        recognizer.recognize(middle, CHINESE)
        recognizer.recognize(middle, JAPANESE)
        assertEquals(listOf(CHINESE, JAPANESE), opened)
    }

    @Test
    fun rejectsInvalidOrTruncatedTemplateData() {
        val invalidHeader = java.io.ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(byteArrayOf(0, 0, 0, 0)) }
        }.toByteArray()
        val invalid = GeometricHandwritingRecognizer { ByteArrayInputStream(invalidHeader) }
        assertEquals("Invalid handwriting template header: zh_handwriting.bin.gz",
            assertThrows(IOException::class.java) { invalid.recognize(middle, CHINESE) }.message)
        val truncated = GeometricHandwritingRecognizer { ByteArrayInputStream(byteArrayOf(31, -117, 8)) }
        assertThrows(IOException::class.java) { truncated.recognize(middle, CHINESE) }
    }

    private val middle = ink(
        stroke(19, 32, 23, 46, 26, 65),
        stroke(23, 33, 51, 32, 78, 30, 78, 42, 73, 59),
        stroke(27, 61, 50, 60, 76, 58),
        stroke(48, 9, 50, 30, 50, 60, 49, 89),
    )

    private fun assertCandidate(script: HandwritingScript, expected: String, ink: List<List<InkPoint>>, top: Int = 8) {
        val matches = recognizer.recognize(ink, script)
        val characters = matches.map { it.character }
        assertTrue("Expected $expected in top $top, got $characters", expected in characters.take(top))
        assertEquals(characters, characters.distinct())
        assertTrue(matches.zipWithNext().all { (a, b) -> a.score <= b.score })
    }

    private fun stroke(vararg coords: Int): List<InkPoint> = coords.toList().chunked(2).map { (x, y) ->
        InkPoint(x * 2.6f + 16f, y * 2.6f + 22f)
    }

    private fun ink(vararg strokes: List<InkPoint>): List<List<InkPoint>> = strokes.toList()
}
