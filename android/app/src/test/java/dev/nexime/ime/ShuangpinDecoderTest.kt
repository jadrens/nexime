package dev.nexime.ime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShuangpinDecoderTest {

    private fun locateGoldenVectorsFile(): File {
        val candidates = listOf(
            File("../../packages/sdk/test-vectors/shuangpin_vectors.json"),
            File("../packages/sdk/test-vectors/shuangpin_vectors.json"),
            File("packages/sdk/test-vectors/shuangpin_vectors.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Cannot find packages/sdk/test-vectors/shuangpin_vectors.json from ${File(".").absolutePath}")
    }

    @Test
    fun `matches all cross-platform golden shuangpin and quanpin vectors`() {
        val root = JSONObject(locateGoldenVectorsFile().readText(Charsets.UTF_8))
        val vectors = root.getJSONArray("vectors")
        assertTrue("Expected at least 30 golden vectors", vectors.length() >= 30)

        for (i in 0 until vectors.length()) {
            val vec = vectors.getJSONObject(i)
            val id = vec.getString("id")
            val schemaId = vec.getString("schemaId")
            val rawInput = vec.getString("rawInput")
            val expected = vec.getJSONObject("expected")

            val actual = ShuangpinDecoder.expandInputBySchema(rawInput, schemaId)

            val expectedSyllables = (0 until expected.getJSONArray("syllables").length()).map {
                expected.getJSONArray("syllables").getString(it)
            }
            val expectedSpans = (0 until expected.getJSONArray("spans").length()).map { idx ->
                val sp = expected.getJSONArray("spans").getJSONObject(idx)
                SyllableSpan(
                    syllable = sp.getString("syllable"),
                    rawStart = sp.getInt("rawStart"),
                    rawEnd = sp.getInt("rawEnd")
                )
            }
            val expectedAux = if (expected.isNull("auxFilter")) null else expected.getString("auxFilter")

            assertEquals("[$id] syllables mismatch", expectedSyllables, actual.syllables)
            assertEquals("[$id] spans mismatch", expectedSpans, actual.spans)
            assertEquals("[$id] expandedPinyin mismatch", expected.getString("expandedPinyin"), actual.expandedPinyin)
            assertEquals("[$id] cleanPinyin mismatch", expected.getString("cleanPinyin"), actual.cleanPinyin)
            assertEquals("[$id] displayPreedit mismatch", expected.getString("displayPreedit"), actual.displayPreedit)
            assertEquals("[$id] inlinePreedit mismatch", expected.getString("inlinePreedit"), actual.inlinePreedit)
            assertEquals("[$id] auxFilter mismatch", expectedAux, actual.auxFilter)
        }
    }

    @Test
    fun `matches all semicolon ing disambiguation vectors`() {
        val root = JSONObject(locateGoldenVectorsFile().readText(Charsets.UTF_8))
        val semiVectors = root.getJSONArray("semicolonVectors")
        assertTrue("Expected semicolon vectors", semiVectors.length() >= 10)

        for (i in 0 until semiVectors.length()) {
            val vec = semiVectors.getJSONObject(i)
            val id = vec.getString("id")
            val schemaId = vec.getString("schemaId")
            val rawInput = vec.getString("rawInput")
            val expectedConsume = vec.getBoolean("expectedConsume")

            val actualConsume = ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(rawInput, schemaId)
            assertEquals("[$id] semicolon consume mismatch", expectedConsume, actualConsume)
        }
    }
}
