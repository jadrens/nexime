package dev.nexime.ime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShuangpinDecoderTest {
    @Test
    fun quanpinKeepsAnUnfinishedSyllableTogetherAtTheEndOfComposition() {
        val expanded = ShuangpinDecoder.expandInputBySchema("jintia", "quanpin")
        assertEquals(listOf(SyllableSpan("jin", 0, 3), SyllableSpan("tia", 3, 6)), expanded.spans)
        assertEquals(listOf("jin", "tian"), ShuangpinDecoder.expandInputBySchema("jintian", "quanpin").syllables)
        assertEquals(listOf("b", "e"), ShuangpinDecoder.expandInputBySchema("b'e", "quanpin").syllables)
        assertNull(ShuangpinDecoder.fullySegmentedQuanpin("be"))
    }

    private fun locateGoldenVectorsFile(): File {
        val candidates = listOf(
            File("../../package/sdk/test-vectors/shuangpin_vectors.json"),
            File("../package/sdk/test-vectors/shuangpin_vectors.json"),
            File("package/sdk/test-vectors/shuangpin_vectors.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Cannot find package/sdk/test-vectors/shuangpin_vectors.json from ${File(".").absolutePath}")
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

    @Test
    fun `registers wubi86 and wubi_pinyin schema definitions and keycap root hints`() {
        val wubi86 = ShuangpinDecoder.getSchema("wubi86")
        assertEquals("wubi86", wubi86.id)
        assertEquals(SchemaType.WUBI, wubi86.type)
        assertFalse(wubi86.usesSemicolon)
        assertEquals("五笔", wubi86.shortName)

        val wubiPinyin = ShuangpinDecoder.getSchema("wubi_pinyin")
        assertEquals("wubi_pinyin", wubiPinyin.id)
        assertEquals(SchemaType.WUBI, wubiPinyin.type)
        assertFalse(wubiPinyin.usesSemicolon)
        assertEquals("五拼", wubiPinyin.shortName)

        val expectedRoots = mapOf(
            'g' to "王", 'f' to "土", 'd' to "大", 's' to "木", 'a' to "工",
            'h' to "目", 'j' to "日", 'k' to "口", 'l' to "田", 'm' to "山",
            't' to "禾", 'r' to "白", 'e' to "月", 'w' to "人", 'q' to "金",
            'y' to "言", 'u' to "立", 'i' to "水", 'o' to "火", 'p' to "之",
            'n' to "已", 'b' to "子", 'v' to "女", 'c' to "又", 'x' to "幺",
            'z' to "反查"
        )
        for (schemaId in listOf("wubi86", "wubi_pinyin")) {
            for ((ch, root) in expectedRoots) {
                assertEquals("[$schemaId] lowercase '$ch' hint", root, ShuangpinDecoder.keycapHint(ch, schemaId))
                assertEquals(
                    "[$schemaId] uppercase '${ch.uppercaseChar()}' hint",
                    root,
                    ShuangpinDecoder.keycapHint(ch.uppercaseChar(), schemaId)
                )
            }
            assertNull("[$schemaId] ';' should have no Wubi keycap hint", ShuangpinDecoder.keycapHint(';', schemaId))
        }
        assertEquals("ing", ShuangpinDecoder.keycapHint(';', "microsoft"))
        assertEquals("ing", ShuangpinDecoder.keycapHint(';', "sogou"))
        assertEquals("zh·ü/ui", ShuangpinDecoder.keycapHint('v', "xiaohe"))

        val chiboard = ShuangpinDecoder.getSchema("chiboard")
        assertEquals("chiboard", chiboard.id)
        assertEquals(SchemaType.QUANPIN, chiboard.type)
        assertEquals("整句", chiboard.shortName)
        val cbExp = ShuangpinDecoder.expandInputBySchema("woxiangchifan, api 2026.", "chiboard")
        assertEquals("woxiangchifan, api 2026.", cbExp.expandedPinyin)
        assertEquals("woxiangchifan, api 2026.", cbExp.displayPreedit)
    }

    @Test
    fun `expands wubi86 codes z-reverse lookup and empty inputs accurately`() {
        val empty = ShuangpinDecoder.expandInputBySchema("", "wubi86")
        assertEquals(emptyList<String>(), empty.syllables)
        assertEquals(emptyList<SyllableSpan>(), empty.spans)
        assertEquals("", empty.expandedPinyin)
        assertEquals("", empty.cleanPinyin)
        assertEquals("", empty.displayPreedit)
        assertEquals("", empty.inlinePreedit)
        assertNull(empty.auxFilter)

        for (code in listOf("g", "gg", "wqv", "wqvb", "blue", "cnue")) {
            val exp = ShuangpinDecoder.expandInputBySchema(code, "wubi86")
            assertEquals("[$code] syllables", listOf(code), exp.syllables)
            assertEquals("[$code] spans", listOf(SyllableSpan(code, 0, code.length)), exp.spans)
            assertEquals("[$code] expandedPinyin", code, exp.expandedPinyin)
            assertEquals("[$code] cleanPinyin", code, exp.cleanPinyin)
            assertEquals("[$code] displayPreedit", code, exp.displayPreedit)
            assertEquals("[$code] inlinePreedit", code, exp.inlinePreedit)
            assertNull("[$code] auxFilter", exp.auxFilter)
        }

        val upper = ShuangpinDecoder.expandInputBySchema("WQVB", "wubi86")
        assertEquals(listOf("wqvb"), upper.syllables)
        assertEquals(listOf(SyllableSpan("wqvb", 0, 4)), upper.spans)
        assertEquals("wqvb", upper.cleanPinyin)
        assertEquals("wqvb", upper.displayPreedit)

        val zReverse = ShuangpinDecoder.expandInputBySchema("zbeijing", "wubi86")
        assertEquals(listOf("zbeijing"), zReverse.syllables)
        assertEquals(listOf(SyllableSpan("zbeijing", 0, 8)), zReverse.spans)
        assertEquals("zbeijing", zReverse.cleanPinyin)
        assertEquals("zbeijing", zReverse.displayPreedit)

        val zApos = ShuangpinDecoder.expandInputBySchema("zxi'an", "wubi86")
        assertEquals(listOf("zxian"), zApos.syllables)
        assertEquals(listOf(SyllableSpan("zxian", 0, 6)), zApos.spans)
        assertEquals("zxian", zApos.cleanPinyin)
        assertEquals("zxi'an", zApos.displayPreedit)
        assertEquals("zxi'an", zApos.inlinePreedit)

        val zUmlaut = ShuangpinDecoder.expandInputBySchema("zlü", "wubi86")
        assertEquals(listOf("zlv"), zUmlaut.syllables)
        assertEquals(listOf(SyllableSpan("zlv", 0, 3)), zUmlaut.spans)
        assertEquals("zlv", zUmlaut.cleanPinyin)
        assertEquals("zlv", zUmlaut.displayPreedit)
    }

    @Test
    fun `expands wubi_pinyin mixed codes and preserves apostrophes in preedit`() {
        val empty = ShuangpinDecoder.expandInputBySchema("", "wubi_pinyin")
        assertEquals(emptyList<String>(), empty.syllables)
        assertEquals(emptyList<SyllableSpan>(), empty.spans)
        assertEquals("", empty.cleanPinyin)
        assertEquals("", empty.displayPreedit)

        // Ensure Wubi codes containing "lue"/"nue" are NOT rewritten to "lve"/"nve" in wubi_pinyin
        val wubiLue = ShuangpinDecoder.expandInputBySchema("luer", "wubi_pinyin")
        assertEquals(listOf("luer"), wubiLue.syllables)
        assertEquals("luer", wubiLue.cleanPinyin)
        assertEquals("luer", wubiLue.displayPreedit)

        val mixedPinyin = ShuangpinDecoder.expandInputBySchema("nihao", "wubi_pinyin")
        assertEquals(listOf("nihao"), mixedPinyin.syllables)
        assertEquals(listOf(SyllableSpan("nihao", 0, 5)), mixedPinyin.spans)
        assertEquals("nihao", mixedPinyin.cleanPinyin)
        assertEquals("nihao", mixedPinyin.displayPreedit)
        assertNull(mixedPinyin.auxFilter)

        val disambiguated = ShuangpinDecoder.expandInputBySchema("xi'an", "wubi_pinyin")
        assertEquals(listOf("xian"), disambiguated.syllables)
        assertEquals(listOf(SyllableSpan("xian", 0, 5)), disambiguated.spans)
        assertEquals("xian", disambiguated.cleanPinyin)
        assertEquals("xi'an", disambiguated.displayPreedit)
        assertEquals("xi'an", disambiguated.inlinePreedit)

        val trailingApos = ShuangpinDecoder.expandInputBySchema("xi'", "wubi_pinyin")
        assertEquals(listOf("xi"), trailingApos.syllables)
        assertEquals(listOf(SyllableSpan("xi", 0, 3)), trailingApos.spans)
        assertEquals("xi", trailingApos.cleanPinyin)
        assertEquals("xi'", trailingApos.displayPreedit)

        val leadingApos = ShuangpinDecoder.expandInputBySchema("'wq", "wubi_pinyin")
        assertEquals(listOf("wq"), leadingApos.syllables)
        assertEquals(listOf(SyllableSpan("wq", 1, 3)), leadingApos.spans)
        assertEquals("wq", leadingApos.cleanPinyin)
        assertEquals("'wq", leadingApos.displayPreedit)
    }

    @Test
    fun `never consumes semicolon in wubi86 or wubi_pinyin even on odd ing-initial tails`() {
        val ingInitials = listOf("b", "p", "m", "d", "t", "n", "l", "j", "q", "x", "y")
        val wubiInputs = buildList {
            add("")
            addAll(ingInitials)
            addAll(ingInitials.map { it.uppercase() })
            add("wqb")
            add("tgd")
            add("znj")
            add("zny")
            add("wq")
            add("wqvb")
            add("xi'j")
            add("zxi'x")
        }

        for (schemaId in listOf("wubi86", "wubi_pinyin")) {
            for (raw in wubiInputs) {
                assertFalse(
                    "[$schemaId] must NOT consume ';' for rawInput=\"$raw\"",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(raw, schemaId)
                )
            }
        }
    }

    @Test
    fun `disambiguates semicolon across command aux rime-tool and shuangpin modes`() {
        val semicolonSchemas = listOf("microsoft", "sogou")

        // Slash `/` commands, `=` quick-math commands, `[`/`\`` aux modes, and Rime `U`/`R` tools must NEVER consume `;`
        val nonConsumingCommandAndToolInputs = listOf(
            "/",
            "/b",
            "/j",
            "/calc j",
            "/calc 1+b",
            "/bqb x",
            "/img d",
            "/u 4e2d",
            "/rmb 12d",
            "=",
            "=b",
            "=j",
            "=1+b",
            "=2*x",
            "=pow(2,y",
            "bzj[b",
            "nihk[j",
            "bzj`d",
            "b`y",
            "[b",
            "`j",
            "U4e2d",
            "Ufb",
            "R12b",
            "12b",
            "a1j",
            "bz'12j",
            "",
            "bz",
            "nihk",
            "bz'ni",
            "b'",
            "bzj'",
            "g",
            "f",
            "k",
            "h",
            "v",
            "u",
            "bzg",
            "bz'k"
        )

        for (schemaId in semicolonSchemas) {
            for (raw in nonConsumingCommandAndToolInputs) {
                assertFalse(
                    "[$schemaId] expected ';' NOT consumed for rawInput=\"$raw\"",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(raw, schemaId)
                )
            }
        }

        // Valid odd-length chunks ending in `-ing`-capable initials MUST consume `;` in microsoft & sogou
        val validIngInitials = listOf('b', 'p', 'm', 'd', 't', 'n', 'l', 'j', 'q', 'x', 'y')
        for (schemaId in semicolonSchemas) {
            for (init in validIngInitials) {
                assertTrue(
                    "[$schemaId] single '$init' should consume ';'",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(init.toString(), schemaId)
                )
                assertTrue(
                    "[$schemaId] uppercase '${init.uppercaseChar()}' should consume ';'",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin(init.uppercaseChar().toString(), schemaId)
                )
                assertTrue(
                    "[$schemaId] odd tail \"bz$init\" should consume ';'",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("bz$init", schemaId)
                )
                assertTrue(
                    "[$schemaId] apostrophe tail \"bz'$init\" should consume ';'",
                    ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("bz'$init", schemaId)
                )
            }
        }

        // Unknown schema IDs must never consume `;`
        assertFalse(ShuangpinDecoder.shouldConsumeSemicolonAsShuangpin("bzj", "nonexistent_schema"))
    }

    @Test
    fun clipboardImageSnifferAndIdentity_detectPngJpegGifWebpAndRejectNonImages() {
        val pngHeader = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A
        )
        assertEquals("image/png" to "png", AndroidClipboardStore.sniffImageMimeAndExt(pngHeader, pngHeader.size))

        val jpegHeader = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10
        )
        assertEquals("image/jpeg" to "jpg", AndroidClipboardStore.sniffImageMimeAndExt(jpegHeader, jpegHeader.size))

        val gifHeader = "GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)
        assertEquals("image/gif" to "gif", AndroidClipboardStore.sniffImageMimeAndExt(gifHeader, gifHeader.size))

        val webpHeader = "RIFF\u0024\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        assertEquals("image/webp" to "webp", AndroidClipboardStore.sniffImageMimeAndExt(webpHeader, webpHeader.size))

        val textHeader = "hello world not an image".toByteArray(Charsets.UTF_8)
        assertEquals(null, AndroidClipboardStore.sniffImageMimeAndExt(textHeader, textHeader.size))

        val imgClip = ClipboardClipItem(
            id = "c1",
            text = "屏幕截图",
            timestampMs = 1000L,
            imagePath = "/data/user/0/dev.nexime.ime/files/clipboard_images/clip_1.png",
            mimeType = "image/png",
            sourceUriKey = "content://media/external/images/media/42"
        )
        assertTrue(imgClip.isImage)
        assertEquals("img:content://media/external/images/media/42", imgClip.identityKey)

        val txtClip = ClipboardClipItem(
            id = "c2",
            text = "测试剪贴板文本",
            timestampMs = 1001L
        )
        assertFalse(txtClip.isImage)
        assertEquals("txt:测试剪贴板文本", txtClip.identityKey)
    }
}
