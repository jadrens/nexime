package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PersistenceClipboardVoiceParityTest {

    // =========================================================================
    // 1. SmartClipEntityExtractor Tests
    // =========================================================================

    @Test
    fun `extracts Chinese SMS OTP and English 2FA codes accurately`() {
        val zhSms = "【阿里云】您的验证码为 839204，5分钟内有效"
        val zhEntities = SmartClipEntityExtractor.extract(zhSms)
        assertTrue("Expected OTP entity for Chinese SMS", zhEntities.isNotEmpty())
        assertEquals(SmartClipEntityKind.OTP, zhEntities[0].kind)
        assertEquals("839204", zhEntities[0].value)

        val en2fa = "Your verification code is 482910."
        val enEntities = SmartClipEntityExtractor.extract(en2fa)
        assertTrue("Expected OTP entity for English 2FA", enEntities.isNotEmpty())
        assertEquals(SmartClipEntityKind.OTP, enEntities[0].kind)
        assertEquals("482910", enEntities[0].value)

        val pickupCode = "【菜鸟驿站】凭取件码 592841 到南门丰巢领取快递"
        val pickupEntities = SmartClipEntityExtractor.extract(pickupCode)
        assertTrue(pickupEntities.any { it.kind == SmartClipEntityKind.OTP && it.value == "592841" })

        val standaloneOtp = "739201"
        val standaloneEntities = SmartClipEntityExtractor.extract(standaloneOtp)
        assertEquals(1, standaloneEntities.size)
        assertEquals(SmartClipEntityKind.OTP, standaloneEntities[0].kind)
        assertEquals("739201", standaloneEntities[0].value)
    }

    @Test
    fun `avoids false positive OTP extraction on years prices dates and phone numbers`() {
        val copyright = SmartClipEntityExtractor.extract("Copyright 2026 NexIME Inc.")
        assertTrue("Year in copyright must not trigger OTP: $copyright", copyright.none { it.kind == SmartClipEntityKind.OTP })

        val standaloneYear = SmartClipEntityExtractor.extract("2026")
        assertTrue("Standalone year 2026 must not trigger OTP: $standaloneYear", standaloneYear.none { it.kind == SmartClipEntityKind.OTP })

        val cnyPrice = SmartClipEntityExtractor.extract("总计金额 ¥1280 元，请核对")
        assertTrue("CNY price must not trigger OTP: $cnyPrice", cnyPrice.none { it.kind == SmartClipEntityKind.OTP })

        val usdPrice = SmartClipEntityExtractor.extract("Total price is $1500 USD")
        assertTrue("USD price must not trigger OTP: $usdPrice", usdPrice.none { it.kind == SmartClipEntityKind.OTP })

        val phoneOnly = SmartClipEntityExtractor.extract("客服电话 13800138000")
        assertTrue("Phone number must not trigger OTP", phoneOnly.none { it.kind == SmartClipEntityKind.OTP })
        assertTrue("Phone number should be extracted as PHONE", phoneOnly.any { it.kind == SmartClipEntityKind.PHONE && it.value == "13800138000" })
    }

    @Test
    fun `extracts URLs emails phones and mixed multi-entity messages cleanly`() {
        val urlEntities = SmartClipEntityExtractor.extract("Visit https://nexime.dev/docs?lang=zh&v=2. for details.")
        assertEquals(1, urlEntities.size)
        assertEquals(SmartClipEntityKind.URL, urlEntities[0].kind)
        assertEquals("https://nexime.dev/docs?lang=zh&v=2", urlEntities[0].value)

        val wwwEntities = SmartClipEntityExtractor.extract("打开 www.example.org/path_(test) 查看")
        assertEquals(1, wwwEntities.size)
        assertEquals(SmartClipEntityKind.URL, wwwEntities[0].kind)
        assertEquals("www.example.org/path_(test)", wwwEntities[0].value)

        val emailEntities = SmartClipEntityExtractor.extract("Send feedback to support.team@nexime.dev.")
        assertEquals(1, emailEntities.size)
        assertEquals(SmartClipEntityKind.EMAIL, emailEntities[0].kind)
        assertEquals("support.team@nexime.dev", emailEntities[0].value)

        val intlPhoneEntities = SmartClipEntityExtractor.extract("Call +1 650-555-0199 or +86 13912345678")
        val phones = intlPhoneEntities.filter { it.kind == SmartClipEntityKind.PHONE }.map { it.value }
        assertTrue("Expected +1 650-555-0199 in $phones", "+1 650-555-0199" in phones)
        assertTrue("Expected +86 13912345678 in $phones", "+86 13912345678" in phones)

        val mixed = SmartClipEntityExtractor.extract(
            "您的登录验证码是 654321，如有问题请联系 help@nexime.dev 或拨打 13800138000"
        )
        assertEquals(SmartClipEntityKind.OTP, mixed[0].kind)
        assertEquals("654321", mixed[0].value)
        assertTrue(mixed.any { it.kind == SmartClipEntityKind.EMAIL && it.value == "help@nexime.dev" })
        assertTrue(mixed.any { it.kind == SmartClipEntityKind.PHONE && it.value == "13800138000" })
    }

    // =========================================================================
    // 2. AndroidClipboardStore Retention: 1-Hour TTL & Decoupled Caps
    // =========================================================================

    @Test
    fun `prunes unpinned clips older than 1 hour while preserving old pinned clips`() {
        val now = 1_800_000_000_000L
        val ttl = AndroidClipboardStore.UNPINNED_TTL_MS
        assertEquals(3_600_000L, ttl)

        val items = listOf(
            ClipboardClipItem(id = "u_fresh", text = "fresh clip", timestampMs = now - 60_000L, pinned = false),
            ClipboardClipItem(id = "u_boundary", text = "exact 1h", timestampMs = now - ttl, pinned = false),
            ClipboardClipItem(id = "u_expired", text = "expired clip", timestampMs = now - ttl - 1L, pinned = false),
            ClipboardClipItem(id = "p_ancient", text = "ancient pinned", timestampMs = now - ttl * 48L, pinned = true)
        )

        val retained = AndroidClipboardStore.normalizeAndFilterClips(items, nowMs = now)
        val ids = retained.map { it.id }

        assertTrue("Pinned clip older than 1h must never expire", "p_ancient" in ids)
        assertTrue("Fresh unpinned clip must be kept", "u_fresh" in ids)
        assertTrue("Unpinned clip exactly at 1h boundary must be kept", "u_boundary" in ids)
        assertFalse("Unpinned clip older than 1h must be pruned", "u_expired" in ids)
    }

    @Test
    fun `decouples pinned cap from unpinned cap so 30 pinned items still allow 20 unpinned items`() {
        val now = 1_800_000_000_000L
        val items = ArrayList<ClipboardClipItem>()

        // 30 pinned items (within MAX_PINNED_ITEMS = 50, above legacy MAX_TOTAL_CLIPS = 24)
        for (i in 1..30) {
            items.add(
                ClipboardClipItem(
                    id = "pin_$i",
                    text = "Pinned snippet #$i",
                    timestampMs = now - i * 1000L,
                    pinned = true
                )
            )
        }
        // 25 fresh unpinned items (should retain newest 20 independently!)
        for (i in 1..25) {
            items.add(
                ClipboardClipItem(
                    id = "unpin_$i",
                    text = "Recent copy #$i",
                    timestampMs = now - i * 500L,
                    pinned = false
                )
            )
        }

        val retained = AndroidClipboardStore.normalizeAndFilterClips(items, nowMs = now)
        val retainedPinned = retained.filter { it.pinned }
        val retainedUnpinned = retained.filter { !it.pinned }

        assertEquals(30, retainedPinned.size)
        assertEquals(AndroidClipboardStore.MAX_UNPINNED_ITEMS, retainedUnpinned.size)
        assertEquals(50, retained.size)
        // Newest 20 unpinned (unpin_1 .. unpin_20) retained; oldest 5 (unpin_21 .. unpin_25) evicted
        assertTrue("unpin_1" in retainedUnpinned.map { it.id })
        assertTrue("unpin_20" in retainedUnpinned.map { it.id })
        assertFalse("unpin_25" in retainedUnpinned.map { it.id })

        // Verify pinned cap enforces MAX_PINNED_ITEMS (50)
        val sixtyPinned = (1..60).map { i ->
            ClipboardClipItem(id = "p_$i", text = "P$i", timestampMs = now - i * 100L, pinned = true)
        }
        val cappedPinned = AndroidClipboardStore.normalizeAndFilterClips(sixtyPinned, nowMs = now)
        assertEquals(AndroidClipboardStore.MAX_PINNED_ITEMS, cappedPinned.size)
    }

    // =========================================================================
    // 3. Voice Input Spoken Punctuation & English Sentence-Start Auto-Caps
    // =========================================================================

    @Test
    fun `auto-capitalizes English sentence starts and preserves mid-sentence lowercase`() {
        // Sentence-start contexts: empty, after '.', '!', '?', '\n'
        assertEquals(
            "Hello world",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "hello world",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = ""
            )
        )
        assertEquals(
            "Next sentence",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "next sentence",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "Done. "
            )
        )
        assertEquals(
            "Really",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "really",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "Great! "
            )
        )
        assertEquals(
            "Yes",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "yes",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "Ready?"
            )
        )
        assertEquals(
            "Second line",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "second line",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "First line\n"
            )
        )

        // Mid-sentence preserves lowercase
        assertEquals(
            "from android",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "from android",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "Hello "
            )
        )
        assertEquals(
            "and more",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "and more",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = "Apples, "
            )
        )

        // CamelCase brand preservation
        assertEquals(
            "iPhone is ready",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing(
                text = "iPhone is ready",
                locale = VoiceLocale.EN_US,
                textBeforeCursor = ""
            )
        )
    }

    @Test
    fun `converts spoken punctuation commands conservatively without mangling normal words`() {
        // Standalone Chinese spoken punctuation
        assertEquals("\n", AndroidVoiceInputController.applySpokenPunctuationAndCasing("换行", VoiceLocale.ZH_CN, ""))
        assertEquals("。", AndroidVoiceInputController.applySpokenPunctuationAndCasing("句号", VoiceLocale.ZH_CN, ""))
        assertEquals("？", AndroidVoiceInputController.applySpokenPunctuationAndCasing("问号", VoiceLocale.ZH_CN, ""))
        assertEquals("！", AndroidVoiceInputController.applySpokenPunctuationAndCasing("感叹号", VoiceLocale.ZH_CN, ""))
        assertEquals("，", AndroidVoiceInputController.applySpokenPunctuationAndCasing("逗号", VoiceLocale.ZH_CN, ""))

        // Pause-delimited Chinese spoken punctuation
        assertEquals(
            "第一行\n第二行",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("第一行 换行 第二行", VoiceLocale.ZH_CN, "")
        )
        assertEquals(
            "你好。",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("你好 句号", VoiceLocale.ZH_CN, "")
        )

        // Conservative guard: normal phrases containing punctuation words stay untouched!
        assertEquals(
            "这里不需要逗号",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("这里不需要逗号", VoiceLocale.ZH_CN, "")
        )
        assertEquals(
            "这个句号不对",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("这个句号不对", VoiceLocale.ZH_CN, "")
        )

        // English spoken punctuation commands
        assertEquals("\n", AndroidVoiceInputController.applySpokenPunctuationAndCasing("new line", VoiceLocale.EN_US, "Hello"))
        assertEquals(".", AndroidVoiceInputController.applySpokenPunctuationAndCasing("period", VoiceLocale.EN_US, "Hello"))
        assertEquals("?", AndroidVoiceInputController.applySpokenPunctuationAndCasing("question mark", VoiceLocale.EN_US, "Hello"))
        assertEquals(
            "How are you?",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("how are you question mark", VoiceLocale.EN_US, "")
        )
        assertEquals(
            "First line\nSecond line",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("first line new line second line", VoiceLocale.EN_US, "")
        )
        // Compound noun phrase "time period" must not be mangled into "time."
        assertEquals(
            "Short time period",
            AndroidVoiceInputController.applySpokenPunctuationAndCasing("short time period", VoiceLocale.EN_US, "")
        )
    }

    // =========================================================================
    // 4. In-Memory English Learning, Shortcuts, Blocked Words & Bigram Removal
    // =========================================================================

    @Test
    fun `supports in-memory English learning protection shortcuts and blocked words without SQLite`() {
        val missingFile = File("/nonexistent/nexime_parity_user_dict.sqlite")
        val dict = AndroidUserDict(missingFile)
        try {
            // Single commit is learned but not protected unless protectFromAutocorrect=true or committed twice
            dict.recordEnglishCommit("nexime")
            assertFalse("Single commit should not protect yet", "nexime" in dict.getProtectedEnglishWords())
            assertEquals("nexime" to 1, dict.getLearnedEnglishWords()["nexime"])

            dict.recordEnglishCommit("nexime")
            assertTrue("Second commit should auto-protect", "nexime" in dict.getProtectedEnglishWords())
            assertEquals("nexime" to 2, dict.getLearnedEnglishWords()["nexime"])

            // Explicit protectFromAutocorrect=true protects immediately on first commit (Backspace undo)
            dict.recordEnglishCommit("Kubernetes", protectFromAutocorrect = true)
            assertTrue("kubernetes" in dict.getProtectedEnglishWords())
            assertEquals("Kubernetes" to 1, dict.getLearnedEnglishWords()["kubernetes"])

            // English bigrams
            dict.recordEnglishBigram("hello", "Nexime")
            dict.recordEnglishBigram("hello", "Nexime")
            dict.recordEnglishBigram("hello", "world")
            val nextEn = dict.queryEnglishNextWords("Hello")
            assertEquals(listOf("Nexime" to 2, "world" to 1), nextEn)

            // Deleting English word removes it from both learned words and bigrams
            dict.deleteEnglishWord("Nexime")
            assertFalse("nexime" in dict.getProtectedEnglishWords())
            assertEquals(listOf("world" to 1), dict.queryEnglishNextWords("hello"))

            // Personal shortcuts: exact match precedes prefix match
            dict.addShortcut("mail", "dev@nexime.app", lang = "all")
            dict.addShortcut("mailbox", "inbox@nexime.app", lang = "en")
            val exactAndPrefix = dict.queryShortcuts("mail")
            assertEquals(listOf("mail", "mailbox"), exactAndPrefix.map { it.shortcut })
            assertEquals("dev@nexime.app", exactAndPrefix[0].expansion)

            dict.removeShortcut("mailbox")
            assertEquals(listOf("mail"), dict.listShortcuts().map { it.shortcut })

            // Blocked words
            dict.blockWord("spamword")
            assertTrue(dict.isBlocked("spamword"))
            assertTrue(dict.isBlocked("SPAMWORD"))
            assertTrue("spamword" in dict.listBlockedWords())
            dict.unblockWord("spamword")
            assertFalse(dict.isBlocked("spamword"))

            // clearAll preserves shortcuts by default, clears them when includeShortcuts=true
            dict.clearAll(includeShortcuts = false)
            assertTrue(dict.getLearnedEnglishWords().isEmpty())
            assertEquals(1, dict.listShortcuts().size)
            dict.clearAll(includeShortcuts = true)
            assertTrue(dict.listShortcuts().isEmpty())
        } finally {
            dict.close()
        }
    }

    @Test
    fun `supports zero-blocking user bigram recording deletion and clearing in PhoneticAutocorrectAndNextWordEngine`() {
        val engine = PhoneticAutocorrectAndNextWordEngine(
            baseSqliteFile = File("/nonexistent/nexime_parity_base.sqlite"),
            userSqliteFile = File("/nonexistent/nexime_parity_user.sqlite")
        )
        try {
            engine.recordUserBigram("属于", "极其")
            engine.recordUserBigram("属于", "极其")
            engine.recordUserBigram("属于", "非常")

            val nextBefore = engine.predictNextWords(recentContext = "属于", lastCommittedWord = "属于", limit = 6)
            assertEquals("极其", nextBefore.first().text)

            val boosts = engine.queryContextualCandidateBoosts(lastWord = "属于")
            assertTrue("Expected contextual boost for 极其", (boosts["极其"] ?: 0.0) > 20.0)

            engine.deleteUserBigram("属于", "极其")
            val boostsAfterSingleDelete = engine.queryContextualCandidateBoosts(lastWord = "属于")
            assertFalse("Deleted bigram 极其 should have no user boost", (boostsAfterSingleDelete["极其"] ?: 0.0) > 20.0)
            assertTrue("Remaining bigram 非常 should keep boost", (boostsAfterSingleDelete["非常"] ?: 0.0) > 20.0)

            engine.recordUserBigram("测试", "极其")
            engine.deleteUserBigramsForWord("极其")
            val afterWordDelete = engine.queryContextualCandidateBoosts(lastWord = "测试")
            assertFalse((afterWordDelete["极其"] ?: 0.0) > 20.0)

            engine.clearUserBigrams()
            val afterClear = engine.queryContextualCandidateBoosts(lastWord = "属于")
            assertFalse((afterClear["非常"] ?: 0.0) > 20.0)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `AndroidUserDict queryShortcutsForT9 matches yx on 99 and getProtectedEnglishWordMap preserves NexIME casing`() {
        val dict = AndroidUserDict(File("/nonexistent/nexime_t9_shortcut_casing_test.sqlite"))
        try {
            dict.addShortcut("yx", "team@nexime.dev", lang = "all")
            val t9Matches = dict.queryShortcutsForT9("99")
            assertTrue(
                "Expected 'yx' shortcut to match T9 digits '99', got ${t9Matches.map { it.shortcut }}",
                t9Matches.any { it.shortcut == "yx" && it.expansion == "team@nexime.dev" }
            )

            dict.recordEnglishCommit("NexIME", protectFromAutocorrect = true)
            val protectedMap = dict.getProtectedEnglishWordMap()
            assertEquals("NexIME", protectedMap["nexime"])
        } finally {
            dict.close()
        }
    }
}
