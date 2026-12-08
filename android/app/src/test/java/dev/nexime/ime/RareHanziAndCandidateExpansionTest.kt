package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

class RareHanziAndCandidateExpansionTest {

    private fun locateSingleCharsGz(): File {
        val candidates = listOf(
            File("src/main/assets/dict/single_chars.json.gz"),
            File("app/src/main/assets/dict/single_chars.json.gz"),
            File("android/app/src/main/assets/dict/single_chars.json.gz")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
            ?: error("Cannot find single_chars.json.gz from ${File(".").absolutePath}")
    }

    private fun withBundledSingleCharsLexicon(block: (AndroidPhaseZeroLexicon) -> Unit) {
        val gz = locateSingleCharsGz()
        val tmpJson = File.createTempFile("nexime_single_chars_test_", ".json")
        try {
            GZIPInputStream(FileInputStream(gz)).use { input ->
                tmpJson.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            val lexicon = AndroidPhaseZeroLexicon(
                sqliteFile = null,
                singleCharsFile = tmpJson,
                customPhrasesFile = null
            )
            try {
                lexicon.awaitBackgroundLoadForTest(15_000L)
                block(lexicon)
            } finally {
                lexicon.close()
            }
        } finally {
            tmpJson.delete()
        }
    }

    @Test
    fun `unlocks full single-syllable pool and rare complex hanzi including non-BMP surrogate pairs`() {
        withBundledSingleCharsLexicon { lexicon ->
            // Supplement with representative SQLite `char_pinyin` rows missing from `single_chars.json`
            lexicon.mergeExtraCharPinyinForTest(
                listOf(
                    "\uD883\uDEDE" to "biang", // 𰻞 (U+30EDE, CJK Ext G, simplified biang)
                    "觿" to "wei xi",          // extra reading `wei` inherits aux codes from `xi`
                    "㐮" to "xiang",           // CJK Ext A char missing from single_chars.json
                    "略" to "lue lve",         // alias normalization
                    "\uD800" to "yi"           // broken lone surrogate MUST be rejected
                )
            )

            // 1. Largest syllable bucket `yi`: all 887+ chars reachable while top common chars stay in top 10
            val yiExp = ShuangpinDecoder.expandInputBySchema("yi", "quanpin")
            val yiCands = lexicon.querySync(yiExp, rawInput = "yi", schemaId = "quanpin", limit = 1000)
            assertTrue("Expected >= 887 candidates for `yi`, got ${yiCands.size}", yiCands.size >= 887)
            val yiTop10 = yiCands.take(10).map { it.text }
            assertTrue("Expected `一` in top 10 for `yi`, got $yiTop10", "一" in yiTop10)
            assertTrue("Expected `以` in top 10 for `yi`, got $yiTop10", "以" in yiTop10)
            assertFalse("Broken lone surrogate must never appear", yiCands.any { it.text == "\uD800" })

            // 2. All user-reported complex/rare Hanzi (BMP + CJK Ext B/G surrogate pairs)
            val expectedRareChecks = listOf(
                "da" to "龘",
                "da" to "龖",
                "bing" to "靐",
                "cuan" to "爨",
                "tao" to "饕",
                "tie" to "餮",
                "nang" to "齉",
                "yu" to "鬱",
                "biang" to "\uD883\uDEDD", // 𰻝 (U+30EDD) from single_chars.json
                "biang" to "\uD883\uDEDE", // 𰻞 (U+30EDE) merged from char_pinyin
                "zhe" to "\uD869\uDEA5",   // 𪚥 (U+2A6A5) 4-dragon CJK Ext B surrogate pair
                "he" to "\uD840\uDC00",    // 𠀀 (U+20000) CJK Ext B surrogate pair
                "shan" to "羴",
                "bi" to "贔",
                "xi" to "屭",
                "xi" to "觿",
                "wei" to "觿",             // extra reading merged from char_pinyin
                "ji" to "鬾",
                "qi" to "鬾",
                "zhi" to "鬾",
                "xiang" to "㐮"
            )
            for ((syl, expectedChar) in expectedRareChecks) {
                val exp = ShuangpinDecoder.expandInputBySchema(syl, "quanpin")
                val cands = lexicon.querySync(exp, rawInput = syl, schemaId = "quanpin", limit = 1000)
                val texts = cands.map { it.text }
                assertTrue(
                    "Expected `$expectedChar` in candidates for `$syl` (size=${cands.size})",
                    expectedChar in texts
                )
            }

            // 3. `nv`/`lv`/`nve`/`lve`/`nue`/`lue`/`ü` normalization in Quanpin and Shuangpin
            val umlautChecks = listOf(
                Triple("quanpin", "nv", "女"),
                Triple("quanpin", "nü", "女"),
                Triple("quanpin", "lv", "绿"),
                Triple("quanpin", "lü", "绿"),
                Triple("quanpin", "lve", "略"),
                Triple("quanpin", "lue", "略"),
                Triple("quanpin", "nve", "虐"),
                Triple("quanpin", "nue", "虐"),
                Triple("microsoft", "ny", "女"),
                Triple("microsoft", "ly", "绿"),
                Triple("microsoft", "lt", "略"),
                Triple("microsoft", "nt", "虐"),
                Triple("microsoft", "bd", "\uD883\uDEDD"), // biang in Microsoft Shuangpin
                Triple("xiaohe", "nv", "女"),
                Triple("xiaohe", "lv", "绿"),
                Triple("xiaohe", "bl", "\uD883\uDEDE")     // biang in Xiaohe Shuangpin
            )
            for ((schema, raw, expectedChar) in umlautChecks) {
                val exp = ShuangpinDecoder.expandInputBySchema(raw, schema)
                val cands = lexicon.querySync(exp, rawInput = raw, schemaId = schema, limit = 1000)
                assertTrue(
                    "[$schema] Expected `$expectedChar` for `$raw` (syls=${exp.syllables})",
                    cands.any { it.text == expectedChar }
                )
            }
        }
    }

    @Test
    fun `supports multi-syllable leading rare hanzi expansion and surrogate-pair aux filtering`() {
        withBundledSingleCharsLexicon { lexicon ->
            // Multi-syllable query (`da'jia`) still returns leading single chars including `龘` (rank ~25)
            val multiExp = ShuangpinDecoder.expandInputBySchema("dajia", "quanpin")
            val normalMulti = lexicon.querySync(
                expanded = multiExp,
                rawInput = "dajia",
                schemaId = "quanpin",
                limit = 200,
                singleCharPriority = false
            )
            val singleCharsInMulti = normalMulti.filter { it.source == "single_chars" }
            assertTrue(
                "Expected >= 100 leading single chars in multi-syllable query, got ${singleCharsInMulti.size}",
                singleCharsInMulti.size >= 100
            )
            assertTrue(
                "Expected rare `龘` in leading single chars of `dajia`",
                singleCharsInMulti.any { it.text == "龘" && it.consumedSyllables == 1 }
            )

            // When `singleCharPriority = true` (user toggled `单字` filter during multi-syllable input),
            // even index 619 `鬾` under `zhi` is exposed for `zhi'shi`!
            val zhishiExp = ShuangpinDecoder.expandInputBySchema("zhishi", "quanpin")
            val singlePriorityCands = lexicon.querySync(
                expanded = zhishiExp,
                rawInput = "zhishi",
                schemaId = "quanpin",
                limit = 1000,
                singleCharPriority = true
            )
            assertTrue(
                "Expected >= 600 single chars for `zhishi` under singleCharPriority, got ${singlePriorityCands.size}",
                singlePriorityCands.count { it.source == "single_chars" } >= 600
            )
            assertTrue(
                "Expected rare `鬾` under `zhishi` when singleCharPriority=true",
                singlePriorityCands.any { it.text == "鬾" && it.consumedSyllables == 1 }
            )

            // Auxiliary code filter on UTF-16 surrogate pair (`biang[zx` -> `𰻝`)
            val auxExp = ShuangpinDecoder.expandInputBySchema("biang[zx", "quanpin")
            val auxCands = lexicon.querySync(auxExp, rawInput = "biang[zx", schemaId = "quanpin", limit = 120)
            assertEquals(listOf("\uD883\uDEDD"), auxCands.map { it.text })

            // Surrogate validation helper unit checks
            assertTrue(AndroidPhaseZeroLexicon.isValidSingleCodePoint("龘"))
            assertTrue(AndroidPhaseZeroLexicon.isValidSingleCodePoint("\uD883\uDEDE"))
            assertFalse(AndroidPhaseZeroLexicon.isValidSingleCodePoint("你好"))
            assertFalse(AndroidPhaseZeroLexicon.isValidSingleCodePoint("\uD883"))
            assertFalse(AndroidPhaseZeroLexicon.isValidSingleCodePoint("\uDEDE"))
            assertTrue(AndroidPhaseZeroLexicon.hasBrokenSurrogate("a\uD800b"))
            assertFalse(AndroidPhaseZeroLexicon.hasBrokenSurrogate("\uD883\uDEDE\uD869\uDEA5"))
        }
    }
}
