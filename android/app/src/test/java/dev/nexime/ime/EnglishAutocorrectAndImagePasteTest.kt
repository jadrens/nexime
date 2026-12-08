package dev.nexime.ime

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EnglishAutocorrectAndImagePasteTest {

    private fun newOfflineEngine(): WubiAndEnglishEngine {
        val missingBase = File("/nonexistent/nexime_test_base.sqlite")
        val missingUser = File("/nonexistent/nexime_test_user.sqlite")
        return WubiAndEnglishEngine(missingBase, missingUser)
    }

    @Test
    fun `autocorrects common English typos with literal raw word right beside correction`() {
        val engine = newOfflineEngine()
        val expectedFixes = mapOf(
            "teh" to "the",
            "hte" to "the",
            "adn" to "and",
            "taht" to "that",
            "waht" to "what",
            "wrold" to "world",
            "helpo" to "hello",
            "helo" to "hello",
            "recieve" to "receive",
            "becuase" to "because",
            "definately" to "definitely",
            "seperate" to "separate",
            "occured" to "occurred",
            "untill" to "until",
            "wierd" to "weird",
            "thier" to "their",
            "tpye" to "type",
            "fucntion" to "function",
            "gogle" to "google",
            "thansk" to "thanks",
            "knwo" to "know",
            "abotu" to "about",
            "jsut" to "just"
        )

        for ((typo, expected) in expectedFixes) {
            val cands = engine.queryEnglish(typo, typoTolerant = true)
            assertTrue("Expected candidates for '$typo'", cands.size >= 2)
            assertEquals("Top autocorrect for '$typo'", expected, cands[0].text)
            assertEquals("Top source for '$typo'", "en_autocorrect", cands[0].source)
            assertEquals("Literal raw word kept right beside correction for '$typo'", typo, cands[1].text)
            assertEquals("Second source for '$typo'", "en_raw", cands[1].source)
        }
    }

    @Test
    fun `preserves original capitalization and fixes contractions cleanly`() {
        val engine = newOfflineEngine()

        val titleTeh = engine.queryEnglish("Teh")
        assertEquals("The", titleTeh[0].text)
        assertEquals("en_autocorrect", titleTeh[0].source)
        assertEquals("Teh", titleTeh[1].text)
        assertEquals("en_raw", titleTeh[1].source)

        val capsWrold = engine.queryEnglish("WROLD")
        assertEquals("WORLD", capsWrold[0].text)
        assertEquals("en_autocorrect", capsWrold[0].source)
        assertEquals("WROLD", capsWrold[1].text)
        assertEquals("en_raw", capsWrold[1].source)

        val validTitle = engine.queryEnglish("Hello")
        assertEquals("Hello", validTitle[0].text)
        assertFalse(validTitle[0].source == "en_autocorrect")

        val contractions = mapOf(
            "dont" to "don't",
            "im" to "I'm",
            "i" to "I",
            "cant" to "can't",
            "wont" to "won't",
            "ive" to "I've",
            "youre" to "you're",
            "didnt" to "didn't",
            "doesnt" to "doesn't",
            "isnt" to "isn't",
            "thats" to "that's",
            "whats" to "what's"
        )
        for ((raw, expected) in contractions) {
            val cands = engine.queryEnglish(raw)
            assertTrue("Contraction candidates for '$raw'", cands.size >= 2)
            assertEquals("Contraction fix for '$raw'", expected, cands[0].text)
            assertEquals("en_contraction", cands[0].source)
            assertEquals("Raw literal preserved beside contraction for '$raw'", raw, cands[1].text)
            assertEquals("en_raw", cands[1].source)
        }
    }

    @Test
    fun `protects valid English and developer words from false autocorrect`() {
        val engine = newOfflineEngine()
        val protectedWords = listOf(
            "form", "from", "code", "test", "git", "ssh", "api",
            "hello", "world", "function", "google", "occurred", "kotlin", "android"
        )

        for (word in protectedWords) {
            val cands = engine.queryEnglish(word, typoTolerant = true)
            assertTrue("Candidates expected for '$word'", cands.isNotEmpty())
            assertEquals("Valid word '$word' must stay #1", word, cands[0].text)
            assertFalse(
                "Valid word '$word' must never be flagged en_autocorrect",
                cands[0].source == "en_autocorrect"
            )
        }
    }

    @Test
    fun `respects typoTolerant=false and suppressAutocorrect=true after undo`() {
        val engine = newOfflineEngine()

        // Disabling typoTolerant disables autocorrect promotion completely
        val noTypoTeh = engine.queryEnglish("teh", typoTolerant = false)
        assertEquals("teh", noTypoTeh[0].text)
        assertEquals("en_raw", noTypoTeh[0].source)
        assertTrue(noTypoTeh.none { it.source == "en_autocorrect" })

        val noTypoWrold = engine.queryEnglish("wrold", typoTolerant = false)
        assertEquals("wrold", noTypoWrold[0].text)
        assertEquals("en_raw", noTypoWrold[0].source)

        // Post-Backspace undo suppression keeps literal raw input #1 even for contractions & typos
        val suppressedTeh = engine.queryEnglish("teh", typoTolerant = true, suppressAutocorrect = true)
        assertEquals("teh", suppressedTeh[0].text)
        assertEquals("en_raw", suppressedTeh[0].source)

        val suppressedDont = engine.queryEnglish("dont", typoTolerant = true, suppressAutocorrect = true)
        assertEquals("dont", suppressedDont[0].text)
        assertEquals("en_raw", suppressedDont[0].source)
    }

    @Test
    fun `symspell and qwerty spatial weights rank adjacent slips above distant edits`() {
        // Verify QWERTY spatial cost ordering
        assertTrue(EnglishAutocorrectEngine.areQwertyAdjacent('d', 's'))
        assertTrue(EnglishAutocorrectEngine.areQwertyAdjacent('l', 'p'))
        assertFalse(EnglishAutocorrectEngine.areQwertyAdjacent('q', 'm'))

        val adjCost = EnglishAutocorrectEngine.qwertyDamerauDistance("worls", "world")
        val transCost = EnglishAutocorrectEngine.qwertyDamerauDistance("wrold", "world")
        val insDelCost = EnglishAutocorrectEngine.qwertyDamerauDistance("wrld", "world")
        val distantCost = EnglishAutocorrectEngine.qwertyDamerauDistance("worlq", "world")

        assertEquals(0.60, adjCost, 1e-6)
        assertEquals(0.70, transCost, 1e-6)
        assertEquals(0.95, insDelCost, 1e-6)
        assertEquals(1.35, distantCost, 1e-6)

        // Dynamic SymSpell corrections (NOT in CURATED_TYPOS)
        val idx = EnglishAutocorrectIndex.build(
            listOf(
                "world" to 900_000L,
                "computer" to 850_000L,
                "keyboard" to 840_000L,
                "hello" to 880_000L,
                "program" to 820_000L,
                "testing" to 810_000L
            )
        )

        val worls = idx.suggest("worls")
        assertTrue(worls.isNotEmpty())
        assertEquals("world", worls[0].word)
        assertTrue(worls[0].shouldAutoReplace)

        val compyter = idx.suggest("compyter")
        assertTrue(compyter.isNotEmpty())
        assertEquals("computer", compyter[0].word)
        assertTrue(compyter[0].shouldAutoReplace)

        val helllo = idx.suggest("helllo")
        assertTrue(helllo.isNotEmpty())
        assertEquals("hello", helllo[0].word)
        assertTrue(helllo[0].shouldAutoReplace)

        // Active prefix of a high-frequency word (`testi` -> `testing`) must NOT auto-replace
        val testi = idx.suggest("testi")
        assertTrue(testi.none { it.shouldAutoReplace })
    }

    @Test
    fun `verifies spacebar and punctuation auto-commit undo session matching`() {
        val acCand = RichCandidate(id = "ac", text = "the", score = 236.0, source = "en_autocorrect")
        val rawCand = RichCandidate(id = "raw", text = "teh", score = 233.5, source = "en_raw")
        val contractionCand = RichCandidate(id = "c", text = "don't", score = 236.0, source = "en_contraction")

        // Spacebar auto-commit records undo for autocorrect & contraction, NOT for literal raw
        val undoSpace = EnglishAutocorrectSessionLogic.createUndoRecord("teh", acCand, "the", " ")
        assertNotNull(undoSpace)
        assertEquals("teh", undoSpace!!.originalRaw)
        assertEquals("the ", undoSpace.committedFull)

        val undoPunct = EnglishAutocorrectSessionLogic.createUndoRecord("dont", contractionCand, "don't", ".")
        assertNotNull(undoPunct)
        assertEquals("don't.", undoPunct!!.committedFull)

        assertNull(EnglishAutocorrectSessionLogic.createUndoRecord("teh", rawCand, "teh", " "))

        // Auto-commit punctuation set
        for (p in listOf(".", ",", "!", "?", ";", ":")) {
            assertTrue("'$p' should trigger auto-commit", EnglishAutocorrectSessionLogic.isAutoCommitPunctuation(p))
        }
        assertFalse(EnglishAutocorrectSessionLogic.isAutoCommitPunctuation("/"))
        assertFalse(EnglishAutocorrectSessionLogic.isAutoCommitPunctuation("@"))

        // Backspace 1-tap undo only fires when rawInput is empty and text before cursor ends with committedFull
        assertTrue(
            EnglishAutocorrectSessionLogic.canApplyUndo(
                rawInput = "",
                pendingUndo = undoSpace,
                textBeforeCursor = "Hello the "
            )
        )
        assertFalse(
            EnglishAutocorrectSessionLogic.canApplyUndo(
                rawInput = "a",
                pendingUndo = undoSpace,
                textBeforeCursor = "Hello the "
            )
        )
        assertFalse(
            EnglishAutocorrectSessionLogic.canApplyUndo(
                rawInput = "",
                pendingUndo = undoSpace,
                textBeforeCursor = "Hello world "
            )
        )
    }

    @Test
    fun `detects screenshots across major Android OEMs and rejects regular camera photos`() {
        // Positive OEM screenshot paths & filenames
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/Screenshots/",
                dataPath = null,
                displayName = "Screenshot_20261128-153000.png"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "DCIM/Screenshots/",
                dataPath = null,
                displayName = "Screenshot_2026-11-28-15-30-00-123_com.tencent.mm.jpg"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/ScreenCapture/",
                dataPath = null,
                displayName = "IMG_20261128_153000.png"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/ScreenShots/",
                dataPath = null,
                displayName = "S20261128.jpg"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/截屏/",
                dataPath = null,
                displayName = "20261128_153000.png"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = null,
                dataPath = "/storage/emulated/0/DCIM/Screenshots/Screenshot_1234.png",
                displayName = "Screenshot_1234.png"
            )
        )
        assertTrue(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/",
                dataPath = null,
                displayName = "Screenshot_20261128.png"
            )
        )

        // Negative: camera photos, chat saves, downloads
        assertFalse(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "DCIM/Camera/",
                dataPath = "/storage/emulated/0/DCIM/Camera/IMG_20261128_153000.jpg",
                displayName = "IMG_20261128_153000.jpg"
            )
        )
        assertFalse(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Pictures/WeChat/",
                dataPath = null,
                displayName = "mmexport1764343000.jpg"
            )
        )
        assertFalse(
            RichImagePasteLogic.isScreenshotMediaEntry(
                relativePath = "Download/",
                dataPath = null,
                displayName = "wallpaper_4k.png"
            )
        )
    }

    @Test
    fun `resolves MIME transcode targets restricted editors and literal content uri rollback`() {
        // Empty supportedMimes (WeChat/WebView/Flutter): transcode webp/bmp/heic -> image/png, keep png/jpg/gif
        assertEquals(
            "image/png",
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/webp", emptyArray())
        )
        assertEquals(
            "image/png",
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/bmp", emptyArray())
        )
        assertEquals(
            "image/png",
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/heic", emptyArray())
        )
        assertNull(RichImagePasteLogic.resolveTargetImageMimeForEditor("image/png", emptyArray()))
        assertNull(RichImagePasteLogic.resolveTargetImageMimeForEditor("image/jpeg", emptyArray()))
        assertNull(RichImagePasteLogic.resolveTargetImageMimeForEditor("image/gif", emptyArray()))

        // Explicit editor MIME restrictions
        assertEquals(
            "image/jpeg",
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/webp", arrayOf("image/jpeg"))
        )
        assertNull(
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/webp", arrayOf("image/*"))
        )
        assertEquals(
            "image/png",
            RichImagePasteLogic.resolveTargetImageMimeForEditor("image/heif", arrayOf("image/png", "image/jpeg"))
        )

        // Restricted plain-text vs multiline/rich chat editors
        assertTrue(RichImagePasteLogic.isRestrictedPlainTextEditor(InputType.TYPE_CLASS_NUMBER))
        assertTrue(RichImagePasteLogic.isRestrictedPlainTextEditor(InputType.TYPE_CLASS_PHONE))
        assertTrue(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            )
        )
        assertTrue(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            )
        )
        assertTrue(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            )
        )
        assertTrue(RichImagePasteLogic.isRestrictedPlainTextEditor(InputType.TYPE_CLASS_TEXT))

        assertFalse(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            )
        )
        assertFalse(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE
            )
        )
        assertFalse(
            RichImagePasteLogic.isRestrictedPlainTextEditor(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT
            )
        )

        // Literal content:// paste rollback detection
        val uri = "content://dev.nexime.ime.fileprovider/nexime_clipboard_images/clip_1.png"
        assertEquals(
            uri.length,
            RichImagePasteLogic.detectLiteralContentUriPasteRollbackLength(
                beforePaste = "hello ",
                afterPaste = "hello $uri",
                contentUriStr = uri
            )
        )
        assertEquals(
            uri.length + 1,
            RichImagePasteLogic.detectLiteralContentUriPasteRollbackLength(
                beforePaste = "hello ",
                afterPaste = "hello $uri ",
                contentUriStr = uri
            )
        )
        assertEquals(
            0,
            RichImagePasteLogic.detectLiteralContentUriPasteRollbackLength(
                beforePaste = "hello ",
                afterPaste = "hello ",
                contentUriStr = uri
            )
        )

        // HEIC/PNG header sniffing
        val heicHeader = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'h'.code.toByte(), 'e'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte()
        )
        assertEquals("image/heic" to "heic", AndroidClipboardStore.sniffImageMimeAndExt(heicHeader, heicHeader.size))
    }

    @Test
    fun `repairs missing tail letters multi-edit skeleton spellings and run-together words`() {
        val engine = newOfflineEngine()

        // 1. Missing-tail-letter & multi-edit spelling fixes (auto-replace #1, literal #2)
        val newFixes = mapOf(
            "ther" to "there",
            "becaus" to "because",
            "peopl" to "people",
            "shoul" to "should",
            "dictonary" to "dictionary",
            "autocorect" to "autocorrect",
            "autocorrec" to "autocorrect",
            "occurence" to "occurrence",
            "embarass" to "embarrass",
            "maintenence" to "maintenance",
            "pronounciation" to "pronunciation",
            "unfortunatly" to "unfortunately",
            "terible" to "terrible",
            "alot" to "a lot",
            "thankyou" to "thank you",
            "aswell" to "as well",
            "atleast" to "at least"
        )
        for ((typo, expected) in newFixes) {
            val cands = engine.queryEnglish(typo, typoTolerant = true)
            assertTrue("Expected candidates for '$typo'", cands.size >= 2)
            assertEquals("Expected '$typo' -> '$expected'", expected, cands[0].text)
            assertEquals("en_autocorrect", cands[0].source)
            assertEquals(typo, cands[1].text)
            assertEquals("en_raw", cands[1].source)
        }

        // 2. Dynamic skeleton + missing-tail + run-together + Spacebar-neighbor (`b/v/n`) splits
        val idx = EnglishAutocorrectIndex.build(
            listOf(
                "the" to 1_000_000L,
                "of" to 920_000L,
                "in" to 900_000L,
                "is" to 880_000L,
                "to" to 940_000L,
                "too" to 220_000L,
                "bad" to 180_000L,
                "good" to 320_000L,
                "know" to 350_000L,
                "you" to 800_000L,
                "top" to 200_000L,
                "because" to 420_000L,
                "dictionary" to 120_000L,
                "occurrence" to 95_000L,
                "embarrass" to 65_000L,
                "testing" to 150_000L,
                "test" to 180_000L,
                " vulgarword ".trim() to 2L // Damped word (`weight <= 2`): exact-protected, never suggested
            )
        )

        // Dynamic forward 1-char completion (`dictionar` -> `dictionary`)
        val dictionar = idx.suggest("dictionar")
        assertTrue(dictionar.isNotEmpty())
        assertEquals("dictionary", dictionar[0].word)
        assertTrue(dictionar[0].shouldAutoReplace)

        // Dynamic phonetic/double-letter skeleton (`embaras` -> `embarrass`, 2 edits away and NOT in CURATED_TYPOS!)
        val embaras = idx.suggest("embaras")
        assertTrue("Skeleton should catch 'embaras'", embaras.isNotEmpty())
        assertEquals("embarrass", embaras[0].word)
        assertTrue(embaras[0].shouldAutoReplace)

        // Dynamic run-together splits (`toobad` -> `too bad`, `ofthe` -> `of the`, `dontknow` -> `don't know`)
        val toobad = idx.suggest("toobad")
        assertTrue(toobad.isNotEmpty())
        assertEquals("too bad", toobad[0].word)
        assertTrue(toobad[0].shouldAutoReplace)

        val ofthe = idx.suggest("ofthe")
        assertTrue(ofthe.isNotEmpty())
        assertEquals("of the", ofthe[0].word)
        assertTrue(ofthe[0].shouldAutoReplace)

        val dontknow = idx.suggest("dontknow")
        assertTrue(dontknow.isNotEmpty())
        assertEquals("don't know", dontknow[0].word)
        assertTrue(dontknow[0].shouldAutoReplace)

        // Spacebar-neighbor `'b'` slip (`ofbthe` -> `of the`)
        val ofbthe = idx.suggest("ofbthe")
        assertTrue(ofbthe.isNotEmpty())
        assertEquals("of the", ofbthe[0].word)
        assertTrue(ofbthe[0].shouldAutoReplace)

        // Context bigram tie-break (`tou` after `"thank"` prefers `"you"` over `"top"`/`"to"`)
        val touAfterThank = idx.suggest("tou", nextWordBoostSet = setOf("you"))
        assertTrue(touAfterThank.isNotEmpty())
        assertEquals("you", touAfterThank[0].word)

        // Damped `weight <= 2` word: protected when typed literally, NEVER suggested for 1-edit typo
        assertTrue(idx.isExactValidWord("vulgarword"))
        assertTrue(idx.suggest("vulgarword").isEmpty())
        assertTrue(idx.suggest("vulgarworx").none { it.word == "vulgarword" })

        // Modern vocabulary (`Dict`, `autocorrect`, `refactor`, `tokenizer`) never falsely replaced
        for (valid in listOf("Dict", "dict", "autocorrect", "autocomplete", "refactor", "tokenizer", "subagent")) {
            val cands = engine.queryEnglish(valid, typoTolerant = true)
            assertEquals("Valid modern word '$valid' must stay #1", valid, cands[0].text)
            assertFalse(cands[0].source == "en_autocorrect")
        }
    }
}
