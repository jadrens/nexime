package dev.nexime.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceLogicAndUiParityTest {

    // ==================== 1. analyzeEditorInfo ====================

    @Test
    fun `analyzeEditorInfo decodes number phone datetime and pin sub-modes`() {
        val plainNum = analyzeEditorInfo(InputType.TYPE_CLASS_NUMBER, EditorInfo.IME_ACTION_NEXT)
        assertEquals("number", plainNum.inputMode)
        assertEquals(NeximeDigitSubMode.NUMBER_PLAIN, plainNum.digitSubMode)
        assertEquals("NEXT", plainNum.editorAction)
        assertTrue(plainNum.startInDigitLayer)
        assertFalse(plainNum.isPassword)
        assertFalse(plainNum.isPrivacyHardened)

        val signedDecimal = analyzeEditorInfo(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL,
            EditorInfo.IME_ACTION_DONE
        )
        assertEquals(NeximeDigitSubMode.NUMBER_SIGNED_DECIMAL, signedDecimal.digitSubMode)
        assertEquals("DONE", signedDecimal.editorAction)
        assertTrue(signedDecimal.startInDigitLayer)

        val pin = analyzeEditorInfo(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_GO
        )
        assertEquals("number_pin", pin.inputMode)
        assertEquals(NeximeDigitSubMode.NUMBER_PIN, pin.digitSubMode)
        assertTrue(pin.isPassword)
        assertTrue(pin.isPrivacyHardened)
        assertTrue(pin.noSuggestions)
        assertTrue(pin.startInDigitLayer)
        assertEquals("GO", pin.editorAction)

        val phone = analyzeEditorInfo(InputType.TYPE_CLASS_PHONE, EditorInfo.IME_ACTION_SEND)
        assertEquals("phone", phone.inputMode)
        assertEquals(NeximeDigitSubMode.PHONE, phone.digitSubMode)
        assertTrue(phone.startInDigitLayer)
        assertEquals("SEND", phone.editorAction)

        val dateTime = analyzeEditorInfo(InputType.TYPE_CLASS_DATETIME, EditorInfo.IME_ACTION_PREVIOUS)
        assertEquals("datetime", dateTime.inputMode)
        assertEquals(NeximeDigitSubMode.DATETIME, dateTime.digitSubMode)
        assertTrue(dateTime.startInDigitLayer)
        assertEquals("PREVIOUS", dateTime.editorAction)
    }

    @Test
    fun `analyzeEditorInfo decodes email uri password incognito noSuggestions and actions`() {
        val email = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            EditorInfo.IME_ACTION_NEXT
        )
        assertEquals("email", email.inputMode)
        assertNull(email.digitSubMode)
        assertFalse(email.allowAutoCap)
        assertFalse(email.allowAutocorrect)
        assertTrue(email.noSuggestions)
        assertFalse(email.isPassword)

        val webEmail = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            EditorInfo.IME_ACTION_GO
        )
        assertEquals("email", webEmail.inputMode)
        assertFalse(webEmail.allowAutoCap)

        val uri = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            EditorInfo.IME_ACTION_GO
        )
        assertEquals("uri", uri.inputMode)
        assertFalse(uri.allowAutoCap)
        assertFalse(uri.allowAutocorrect)
        assertTrue(uri.noSuggestions)

        val passwords = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        )
        for (pwType in passwords) {
            val profile = analyzeEditorInfo(pwType, EditorInfo.IME_ACTION_DONE)
            assertEquals("password", profile.inputMode)
            assertTrue(profile.isPassword)
            assertTrue(profile.isPrivacyHardened)
            assertTrue(profile.noSuggestions)
            assertFalse(profile.allowAutoCap)
            assertFalse(profile.allowAutocorrect)
        }

        val incognito = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT,
            EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        )
        assertEquals("text", incognito.inputMode)
        assertEquals("SEARCH", incognito.editorAction)
        assertTrue(incognito.isIncognito)
        assertTrue(incognito.isPrivacyHardened)
        assertFalse(incognito.isPassword)
        assertTrue(incognito.allowAutoCap)
        assertTrue(incognito.allowAutocorrect)

        val noSug = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_NONE
        )
        assertTrue(noSug.noSuggestions)
        assertFalse(noSug.allowAutocorrect)
        assertEquals("NONE", noSug.editorAction)

        val filter = analyzeEditorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER,
            EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        assertEquals("filter", filter.inputMode)
        assertTrue(filter.noSuggestions)
        assertFalse(filter.allowAutoCap)
        assertEquals("ENTER", filter.editorAction)
    }

    // ==================== 2. shouldResetComposingOnSelectionUpdate ====================

    @Test
    fun `shouldResetComposingOnSelectionUpdate handles range and outside-span cursor jumps`() {
        // Inactive composing -> never resets
        assertFalse(shouldResetComposingOnSelectionUpdate(rawInputEmpty = true, 0, 5, 10, 12))

        // Selection became a range -> reset
        assertTrue(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 3, 6))

        // Cursor moved inside composing span -> keep composing
        assertFalse(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 2, 2))
        assertFalse(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 5, 5))
        assertFalse(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 7, 7))

        // Cursor jumped before or after composing span -> reset
        assertTrue(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 1, 1))
        assertTrue(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, 2, 7, 8, 8))

        // Unknown composing span (-1, -1) with collapsed cursor -> keep
        assertFalse(shouldResetComposingOnSelectionUpdate(rawInputEmpty = false, -1, -1, 4, 4))
    }

    // ==================== 3. resolveDoubleSpacePeriod ====================

    @Test
    fun `resolveDoubleSpacePeriod handles English Chinese timeout and double-period guards`() {
        val en = resolveDoubleSpacePeriod(
            textBeforeCursor = "hello ",
            elapsedMs = 240L,
            englishMode = true,
            doubleSpaceEnabled = true
        )
        assertNotNull(en)
        assertEquals(1, en!!.deleteBefore)
        assertEquals(". ", en.commitText)
        assertTrue(en.isDoubleSpacePeriod)
        assertTrue(en.autoSpaceAfter)

        val enCloser = resolveDoubleSpacePeriod(
            textBeforeCursor = "(ok) ",
            elapsedMs = 150L,
            englishMode = true,
            doubleSpaceEnabled = true
        )
        assertEquals(". ", enCloser?.commitText)

        val cn = resolveDoubleSpacePeriod(
            textBeforeCursor = "今天天气真好 ",
            elapsedMs = 220L,
            englishMode = false,
            doubleSpaceEnabled = true
        )
        assertNotNull(cn)
        assertEquals(1, cn!!.deleteBefore)
        assertEquals("。", cn.commitText)
        assertTrue(cn.isDoubleSpacePeriod)
        assertFalse(cn.autoSpaceAfter)

        // Timeout
        assertNull(resolveDoubleSpacePeriod("hello ", 501L, englishMode = true, doubleSpaceEnabled = true))
        // Disabled
        assertNull(resolveDoubleSpacePeriod("hello ", 100L, englishMode = true, doubleSpaceEnabled = false))
        // Double-period & consecutive-space guards
        assertNull(resolveDoubleSpacePeriod("hello. ", 100L, englishMode = true, doubleSpaceEnabled = true))
        assertNull(resolveDoubleSpacePeriod("hello  ", 100L, englishMode = true, doubleSpaceEnabled = true))
        assertNull(resolveDoubleSpacePeriod("你好。 ", 100L, englishMode = false, doubleSpaceEnabled = true))
        assertNull(resolveDoubleSpacePeriod(" ", 100L, englishMode = true, doubleSpaceEnabled = true))
    }

    // ==================== 4. resolveEnglishSmartPunctuation ====================

    @Test
    fun `resolveEnglishSmartPunctuation pulls back over auto-space and preserves decimals and URLs`() {
        val pulledPeriod = resolveEnglishSmartPunctuation('.', "hello ", lastCommitWasAutoSpace = true)
        assertEquals(1, pulledPeriod.deleteBefore)
        assertEquals(". ", pulledPeriod.commitText)
        assertTrue(pulledPeriod.autoSpaceAfter)

        val pulledComma = resolveEnglishSmartPunctuation(',', "hello ", lastCommitWasAutoSpace = true)
        assertEquals(1, pulledComma.deleteBefore)
        assertEquals(", ", pulledComma.commitText)
        assertTrue(pulledComma.autoSpaceAfter)

        // Decimal 3.14 must stay untouched
        val decimal = resolveEnglishSmartPunctuation('.', "3", lastCommitWasAutoSpace = false)
        assertEquals(0, decimal.deleteBefore)
        assertEquals(".", decimal.commitText)
        assertFalse(decimal.autoSpaceAfter)

        // Domain name github.com must not insert space after dot
        val domain = resolveEnglishSmartPunctuation('.', "github", lastCommitWasAutoSpace = false)
        assertEquals(0, domain.deleteBefore)
        assertEquals(".", domain.commitText)
        assertFalse(domain.autoSpaceAfter)

        // URL scheme colon https:// must not insert space
        val scheme = resolveEnglishSmartPunctuation(':', "https", lastCommitWasAutoSpace = false)
        assertEquals(0, scheme.deleteBefore)
        assertEquals(":", scheme.commitText)
        assertFalse(scheme.autoSpaceAfter)

        // Grouped number 1,000 and time 12:30 must not insert space
        val thousands = resolveEnglishSmartPunctuation(',', "1", lastCommitWasAutoSpace = false)
        assertEquals(",", thousands.commitText)
        assertFalse(thousands.autoSpaceAfter)

        val time = resolveEnglishSmartPunctuation(':', "12", lastCommitWasAutoSpace = false)
        assertEquals(":", time.commitText)
        assertFalse(time.autoSpaceAfter)

        // Normal word + comma gets smart trailing space
        val wordComma = resolveEnglishSmartPunctuation(',', "hello", lastCommitWasAutoSpace = false)
        assertEquals(0, wordComma.deleteBefore)
        assertEquals(", ", wordComma.commitText)
        assertTrue(wordComma.autoSpaceAfter)
    }

    // ==================== 5. Auto-pair & Empty-pair Backspace ====================

    @Test
    fun `resolveChineseAutoPair and shouldDeleteEmptyPairOnBackspace cover all bracket pairs`() {
        val expected = mapOf(
            '（' to "（）",
            '“' to "“”",
            '《' to "《》",
            '【' to "【】",
            '(' to "()",
            '[' to "[]"
        )
        for ((open, pair) in expected) {
            val edit = resolveChineseAutoPair(open, autoPairEnabled = true)
            assertNotNull("Expected auto-pair for $open", edit)
            assertEquals(0, edit!!.deleteBefore)
            assertEquals(pair, edit.commitText)
            assertEquals(1, edit.cursorBackOffset)

            assertNull(resolveChineseAutoPair(open, autoPairEnabled = false))
            assertTrue(shouldDeleteEmptyPairOnBackspace(pair[0], pair[1]))
        }

        assertNull(resolveChineseAutoPair('a', autoPairEnabled = true))
        assertFalse(shouldDeleteEmptyPairOnBackspace('（', ')'))
        assertFalse(shouldDeleteEmptyPairOnBackspace('(', null))
        assertFalse(shouldDeleteEmptyPairOnBackspace(null, ')'))
    }

    // ==================== 6. computeSwipeDeleteWordSpanLength ====================

    @Test
    fun `computeSwipeDeleteWordSpanLength traverses English words Chinese chunks and emoji safely`() {
        assertEquals(0, computeSwipeDeleteWordSpanLength("", 1))
        assertEquals(0, computeSwipeDeleteWordSpanLength("hello", 0))

        // English with trailing space
        assertEquals(6, computeSwipeDeleteWordSpanLength("hello world ", 1)) // "world "
        assertEquals(12, computeSwipeDeleteWordSpanLength("hello world ", 2)) // "hello world "
        assertEquals(12, computeSwipeDeleteWordSpanLength("hello world ", 5)) // clamped

        // English without trailing space
        assertEquals(5, computeSwipeDeleteWordSpanLength("hello world", 1)) // "world"
        assertEquals(11, computeSwipeDeleteWordSpanLength("hello world", 2)) // "hello world"

        // Chinese 5-char run -> 3 then 2
        val cn5 = "我们去公园"
        assertEquals(3, computeSwipeDeleteWordSpanLength(cn5, 1))
        assertEquals(5, computeSwipeDeleteWordSpanLength(cn5, 2))

        // Chinese clause separated by punctuation
        val cnClause = "你好，世界"
        assertEquals(2, computeSwipeDeleteWordSpanLength(cnClause, 1)) // "世界"
        assertEquals(3, computeSwipeDeleteWordSpanLength(cnClause, 2)) // "，世界"
        assertEquals(5, computeSwipeDeleteWordSpanLength(cnClause, 3)) // "你好，世界"

        // Surrogate pair emoji (2 UTF-16 code units) never split
        val withEmoji = "hi 😀"
        val span1 = computeSwipeDeleteWordSpanLength(withEmoji, 1)
        assertEquals(2, span1) // full 😀 surrogate pair
        assertEquals("hi ", withEmoji.dropLast(span1))
    }

    // ==================== 7. Toolbar Slots & Responsive Body Height ====================

    @Test
    fun `computeMaxVisibleToolbarSlots respects one-handed width buckets`() {
        assertEquals(3, computeMaxVisibleToolbarSlots(240f))
        assertEquals(3, computeMaxVisibleToolbarSlots(289.9f))
        assertEquals(4, computeMaxVisibleToolbarSlots(290f))
        assertEquals(4, computeMaxVisibleToolbarSlots(335.9f))
        assertEquals(5, computeMaxVisibleToolbarSlots(336f))
        assertEquals(5, computeMaxVisibleToolbarSlots(412f))
    }

    @Test
    fun `computeResponsiveKeyboardBodyDp caps landscape height cleanly`() {
        val portrait = computeResponsiveKeyboardBodyDp(
            basePortraitDp = 236f,
            heightPercent = 100,
            screenHeightDp = 840,
            isLandscape = false,
            showNumberRow = false
        )
        assertEquals(236f, portrait, 0.01f)

        val portraitWithNumRow = computeResponsiveKeyboardBodyDp(
            basePortraitDp = 236f,
            heightPercent = 100,
            screenHeightDp = 840,
            isLandscape = false,
            showNumberRow = true
        )
        assertTrue(portraitWithNumRow > portrait)

        val landscapeNormal = computeResponsiveKeyboardBodyDp(
            basePortraitDp = 236f,
            heightPercent = 100,
            screenHeightDp = 400,
            isLandscape = true,
            showNumberRow = false
        )
        assertTrue("Landscape body ($landscapeNormal) must be <= 56% of 400dp", landscapeNormal <= 400f * 0.56f + 0.01f)
        assertTrue("Landscape body ($landscapeNormal) should be compact", landscapeNormal in 156f..190f)

        val landscapeTight = computeResponsiveKeyboardBodyDp(
            basePortraitDp = 260f,
            heightPercent = 125,
            screenHeightDp = 360,
            isLandscape = true,
            showNumberRow = true
        )
        assertTrue("Tight landscape body ($landscapeTight) must be capped <= 56% while scaling above 100%", landscapeTight in (360f * 0.44f)..(360f * 0.56f + 0.01f))
    }

    // ==================== 8. Material You Theme Presets, Incognito & Vector Icons ====================

    @Test
    fun `temporary English editor does not change the selected input language`() {
        for (preferred in NeximeInputLanguage.entries) {
            for (mode in listOf(NeximeInputMode.PASSWORD, NeximeInputMode.EMAIL, NeximeInputMode.URI)) {
                assertEquals(NeximeInputLanguage.ENGLISH, resolveEditorInputLanguage(mode, preferred))
            }
            assertEquals(preferred, resolveEditorInputLanguage(NeximeInputMode.NORMAL, preferred))
        }
    }

    @Test
    fun `T9 schema does not replace Japanese or English keyboard`() {
        for (layer in listOf(NeximeLayer.PRIME, NeximeLayer.T9)) {
            assertFalse(usesChineseT9(NeximeInputLanguage.JAPANESE, NeximeInputMode.NORMAL, layer, SchemaType.T9))
            assertFalse(usesChineseT9(NeximeInputLanguage.ENGLISH, NeximeInputMode.NORMAL, layer, SchemaType.T9))
            assertTrue(usesChineseT9(NeximeInputLanguage.CHINESE, NeximeInputMode.NORMAL, layer, SchemaType.T9))
        }
    }

    @Test
    fun `preview is limited to appearance and layout and links land on the appropriate page`() {
        assertEquals(
            setOf(SettingsCategoryTab.UI, SettingsCategoryTab.INPUT),
            SettingsCategoryTab.entries.filter { it.hasKeyboardPreview }.toSet()
        )
        assertEquals(SettingsCategoryTab.UI to "dimensions_position", resolveDeepLinkTarget("all", "resize"))
        assertEquals(SettingsCategoryTab.UI to "toolbar_order", resolveDeepLinkTarget("appearance", "toolbar"))
        assertEquals(SettingsCategoryTab.MISC to "voice_api", resolveDeepLinkTarget(null, "voice"))
    }

    @Test
    fun `settings navigation has distinct home category and detail depths`() {
        assertEquals(0, SettingsPage(SettingsCategoryTab.ALL, null).depth)
        assertEquals(1, SettingsPage(SettingsCategoryTab.UI, null).depth)
        assertEquals(2, SettingsPage(SettingsCategoryTab.UI, "toolbar_order").depth)
    }

    @Test
    fun `settings categories and legacy entry links follow the reorganized home`() {
        assertEquals(
            listOf(SettingsCategoryTab.INPUT, SettingsCategoryTab.UI, SettingsCategoryTab.AI_DICTIONARY,
                SettingsCategoryTab.SOUND_VIBRATION, SettingsCategoryTab.CLIPBOARD_SYNC, SettingsCategoryTab.ADDONS,
                SettingsCategoryTab.MISC, SettingsCategoryTab.ABOUT),
            SettingsCategoryTab.entries.filter { it != SettingsCategoryTab.ALL }
        )
        assertEquals(SettingsCategoryTab.SOUND_VIBRATION to "key_feedback", resolveDeepLinkTarget("appearance", "haptics"))
        assertEquals(SettingsCategoryTab.ADDONS to "plugins_center", resolveDeepLinkTarget("dict", "shared_settings"))
        assertEquals(SettingsCategoryTab.AI_DICTIONARY to "quick_phrases", resolveDeepLinkTarget("voice", "phrases"))
        assertEquals(SettingsCategoryTab.INPUT to "layout_handwriting", resolveDeepLinkTarget(null, "handwriting"))
        assertEquals(SettingsCategoryTab.CLIPBOARD_SYNC to "clipboard_screenshot", resolveDeepLinkTarget("input", "clipboard"))
        for (category in SettingsCategoryTab.entries) {
            for (id in category.subgroups().flatMap { it.sectionIds }) {
                assertEquals(category to id, resolveDeepLinkTarget(null, id))
            }
        }
    }

    @Test
    fun `settings detail respects the category for shared entries and stale links`() {
        val entry = SettingsSectionEntry(
            id = "plugins_center",
            categories = setOf(SettingsCategoryTab.ADDONS, SettingsCategoryTab.INPUT),
            titleRes = R.string.settings_cross_platform_plugins_shared_settings,
            icon = NeximeIcons.AppsGrid,
            keywords = "shared settings"
        ) {}
        val sections = listOf(entry)
        val (category, sectionId) = resolveDeepLinkTarget(null, "plugins")
        assertEquals(entry, settingsSectionForPage(sections, category, sectionId))
        assertEquals(entry, settingsSectionForPage(sections, SettingsCategoryTab.INPUT, sectionId))
        assertNull(settingsSectionForPage(sections, SettingsCategoryTab.UI, sectionId))
        assertNull(settingsSectionForPage(sections, category, "removed_entry"))
        assertEquals(R.string.settings_cross_platform_plugins_shared_settings, entry.titleRes)
        assertTrue(matchesSettingsSearch(listOf("shared"), entry, "Plugins"))
    }

    @Test
    fun `slate palette supports both system appearances without an accent hue`() {
        assertEquals(NeximeColorPreset.SLATE, NeximeColorPreset.fromId("slate"))
        val light = resolveStaticThemePalette(useDark = false, colorPreset = "slate")
        val dark = resolveStaticThemePalette(useDark = true, colorPreset = "slate")
        assertFalse(light.isDark)
        assertTrue(dark.isDark)
        assertEquals(Color(0xFF1A1C1E), light.actionKeyBg)
        assertEquals(Color(0xFFD5D7DB), dark.actionKeyBg)
    }

    @Test
    fun `curated M3 presets AMOLED black key borders incognito and new icons resolve cleanly`() {
        assertEquals(NeximeColorPreset.DYNAMIC, NeximeColorPreset.fromId("dynamic"))
        assertEquals(NeximeColorPreset.AMOLED_BLACK, NeximeColorPreset.fromId("amoled_black"))
        assertEquals(NeximeColorPreset.SAGE, NeximeColorPreset.fromId("sage"))
        assertEquals(NeximeColorPreset.ROSE, NeximeColorPreset.fromId("rose"))
        assertEquals(NeximeColorPreset.SAND, NeximeColorPreset.fromId("sand"))
        assertEquals(NeximeColorPreset.DYNAMIC, NeximeColorPreset.fromId("unknown"))

        val amoledDark = resolveStaticThemePalette(useDark = true, colorPreset = "amoled_black")
        assertEquals(Color(0xFF000000), amoledDark.keyboardBg)
        assertEquals(Color(0xFF000000), amoledDark.headerBg)
        assertTrue(amoledDark.showKeyBorders)
        assertFalse(amoledDark.isIncognito)

        val borderless = resolveStaticThemePalette(
            useDark = false,
            colorPreset = "sage",
            showKeyBorders = false,
            isIncognito = false
        )
        assertFalse(borderless.showKeyBorders)
        assertEquals(Color.Transparent, borderless.keyShadow)

        val incognito = resolveStaticThemePalette(
            useDark = false,
            colorPreset = "rose",
            showKeyBorders = true,
            isIncognito = true
        )
        assertTrue(incognito.isIncognito)
        assertTrue(incognito.isDark)
        assertTrue(incognito.incognitoBannerBg != Color.Transparent)
        assertTrue(incognito.incognitoBannerContent != Color.Transparent)

        // Ensure all new 24dp vector icons build cleanly without path errors
        val newIcons = listOf(
            NeximeIcons.Incognito,
            NeximeIcons.Undo,
            NeximeIcons.Redo,
            NeximeIcons.ActionPrevious,
            NeximeIcons.ActionNext,
            NeximeIcons.Emoji,
            NeximeIcons.FloatingMode,
            NeximeIcons.Restore,
            NeximeIcons.History,
            NeximeIcons.CheckCircle,
            NeximeIcons.SelectMultiple,
            NeximeIcons.Search,
            NeximeIcons.Grid9,
            NeximeIcons.Block,
            NeximeIcons.DeleteForever
        )
        assertEquals(15, newIcons.size)
        for (icon in newIcons) {
            assertTrue(icon.viewportWidth == 24f && icon.viewportHeight == 24f)
        }
    }

    @Test
    fun parseRecentEmojisDedupesAndCapsAt32() {
        assertTrue(NeximeInputMethodService.parseRecentEmojis(null).isEmpty())
        assertTrue(NeximeInputMethodService.parseRecentEmojis("   ").isEmpty())

        val raw = (1..40).joinToString(",") { "e$it" } + ",e1,e2, ,e3"
        val parsed = NeximeInputMethodService.parseRecentEmojis(raw)
        assertEquals(32, parsed.size)
        assertEquals("e1", parsed.first())
        assertEquals("e32", parsed.last())
        assertEquals(32, parsed.distinct().size)
    }

    @Test
    fun `shouldResetComposingOnSelectionUpdate resets when editor drops active composing span`() {
        assertTrue(
            "Dropping an active editor composing span (-1/-1 with hadEditorComposing=true) must reset composing",
            shouldResetComposingOnSelectionUpdate(
                rawInputEmpty = false,
                candidatesStart = -1,
                candidatesEnd = -1,
                newSelStart = 5,
                newSelEnd = 5,
                hadEditorComposing = true
            )
        )
        assertFalse(
            "Non-editor composing (-1/-1 with hadEditorComposing=false) should not spuriously reset",
            shouldResetComposingOnSelectionUpdate(
                rawInputEmpty = false,
                candidatesStart = -1,
                candidatesEnd = -1,
                newSelStart = 5,
                newSelEnd = 5,
                hadEditorComposing = false
            )
        )

        // Verify domain & URL scheme punctuation do NOT emit stray trailing spaces during English composing flush
        val dotOnDomain = resolveEnglishSmartPunctuation('.', "google", lastCommitWasAutoSpace = false)
        assertEquals(".", dotOnDomain.commitText)
        assertFalse(dotOnDomain.autoSpaceAfter)

        val colonOnScheme = resolveEnglishSmartPunctuation(':', "https", lastCommitWasAutoSpace = false)
        assertEquals(":", colonOnScheme.commitText)
        assertFalse(colonOnScheme.autoSpaceAfter)
    }

    @Test
    fun `partitionAndInjectUserShortcuts keeps prefix matches below #1 and exactOnly blocks prefix fallback`() {
        val shortcuts = listOf(
            UserShortcut("addr", "123 Main St", "all"),
            UserShortcut("mail", "me@example.com", "all")
        )

        // 1-char input "a" must NOT inject prefix shortcuts at all
        val baseA = listOf(RichCandidate("en_raw_a", "a", score = 230.0, source = "en_raw"))
        val resA = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "a",
            shortcuts = shortcuts,
            existing = baseA,
            totalSpans = 1,
            isEnglish = true
        )
        assertEquals(listOf("a"), resA.map { it.text })

        // 2-char prefix "ad" keeps base #1 ("ad") at index 0 and inserts prefix shortcut at index 1
        val baseAd = listOf(
            RichCandidate("en_raw_ad", "ad", score = 230.0, source = "en_raw"),
            RichCandidate("en_lex_add", "add", score = 225.0, source = "en_lexicon")
        )
        val resAd = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "ad",
            shortcuts = listOf(shortcuts[0]),
            existing = baseAd,
            totalSpans = 1,
            isEnglish = true
        )
        assertEquals("ad", resAd[0].text)
        assertEquals("123 Main St", resAd[1].text)
        assertEquals("user_shortcut_prefix", resAd[1].source)
        assertTrue(resAd[1].score <= 220.0)
        assertEquals("add", resAd[2].text)

        // Exact match "addr" prepends at index 0 with score 260.0
        val baseAddr = listOf(RichCandidate("en_raw_addr", "addr", score = 230.0, source = "en_raw"))
        val resExact = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "addr",
            shortcuts = listOf(shortcuts[0]),
            existing = baseAddr,
            totalSpans = 1,
            isEnglish = true
        )
        assertEquals("123 Main St", resExact[0].text)
        assertEquals("user_shortcut", resExact[0].source)
        assertEquals("addr", resExact[1].text)

        // T9 2-digit prefix "62" (for "mail" = 6245) must NOT hijack #1 Chinese word
        val baseT9 = listOf(
            RichCandidate("zh_0", "买", score = 240.0, source = "lexicon_exact"),
            RichCandidate("zh_1", "吗", score = 235.0, source = "lexicon_exact")
        )
        val resT9Prefix = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "62",
            shortcuts = listOf(shortcuts[1]),
            existing = baseT9,
            totalSpans = 1,
            isEnglish = false,
            t9Mode = true
        )
        assertEquals("买", resT9Prefix[0].text)
        assertEquals("me@example.com", resT9Prefix[1].text)
        assertEquals("user_shortcut_prefix", resT9Prefix[1].source)

        // T9 exact match "6245" (for "mail") promotes to #1
        val resT9Exact = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "6245",
            shortcuts = listOf(shortcuts[1]),
            existing = baseT9,
            totalSpans = 2,
            isEnglish = false,
            t9Mode = true
        )
        assertEquals("me@example.com", resT9Exact[0].text)
        assertEquals("user_shortcut", resT9Exact[0].source)

        // Fast-fallback exactOnly=true rejects prefix matches and commits only exact shortcuts
        val fallbackPrefix = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "ad",
            shortcuts = listOf(shortcuts[0]),
            existing = emptyList(),
            totalSpans = 1,
            isEnglish = true,
            exactOnly = true
        )
        assertTrue(fallbackPrefix.isEmpty())

        val fallbackExact = NeximeInputMethodService.partitionAndInjectUserShortcuts(
            raw = "addr",
            shortcuts = listOf(shortcuts[0]),
            existing = emptyList(),
            totalSpans = 1,
            isEnglish = true,
            exactOnly = true
        )
        assertEquals(listOf("123 Main St"), fallbackExact.map { it.text })
    }

    @Test
    fun `isStandardLowercaseContraction distinguishes lowercase contractions from I contractions and brand names`() {
        assertTrue(EnglishAutocorrectEngine.isStandardLowercaseContraction("don't"))
        assertTrue(EnglishAutocorrectEngine.isStandardLowercaseContraction("it's"))
        assertTrue(EnglishAutocorrectEngine.isStandardLowercaseContraction("can't"))
        assertTrue(EnglishAutocorrectEngine.isStandardLowercaseContraction("we're"))
        assertTrue(EnglishAutocorrectEngine.isStandardLowercaseContraction("That's"))

        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("i'm"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("I'm"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("i'll"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("i've"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("i'd"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction("nexime"))
        assertFalse(EnglishAutocorrectEngine.isStandardLowercaseContraction(""))
    }
}
