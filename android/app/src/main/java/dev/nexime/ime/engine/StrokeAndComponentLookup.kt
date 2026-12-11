package dev.nexime.ime

import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

internal fun AndroidPhaseZeroLexicon.loadJianpinAndT9Indices() {
    if (isClosed() || Thread.currentThread().isInterrupted) return
    val sqlite = acquireDbReference(triggerAsyncReload = false) ?: return
    try {
        if (!hasBaseWordsTable) {
            jianpinAndT9Loaded = true
            return
        }
        val jpBuckets = HashMap<String, ArrayList<Pair<String, Double>>>(24_000)
        val t9Buckets = HashMap<String, ArrayList<AndroidPhaseZeroLexicon.T9IndexEntry>>(32_000)
        val glidePinyinEntries = ArrayList<Triple<String, String, Long>>(12_500)
        val jpCap = 16
        val t9Cap = 16
        var rowCount = 0

        runCatching {
            sqlite.rawQuery(
                "SELECT word, weight, syls, py FROM base_words ORDER BY weight DESC LIMIT 80000",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    if (isClosed() || Thread.currentThread().isInterrupted) return
                    val word = c.getString(0) ?: continue
                    if (word.isEmpty()) continue
                    val weight = c.getLong(1).coerceAtLeast(1L)
                    val syls = c.getString(2).orEmpty()
                    val py = c.getString(3).orEmpty()
                    val weightD = weight.toDouble()
                    rowCount++

                    // 1. Feed top 12,000 1-4 syllable words into GlideTypingEngine Pinyin index
                    if (glidePinyinEntries.size < 12_000 && py.length in 2..20) {
                        val cpCount = word.codePointCount(0, word.length)
                        if (cpCount in 1..4) {
                            glidePinyinEntries.add(Triple(word, py, weight))
                        }
                    }

                    // 2. Build T9 word index (top 80k words) preserving true syllable lists per entry
                    val t9Source = if (syls.isNotEmpty()) syls else py
                    val t9Key = T9PinyinEngine.wordToT9Digits(t9Source)
                    if (t9Key.length in 2..18) {
                        val t9List = t9Buckets.getOrPut(t9Key) { ArrayList(4) }
                        if (t9List.size < t9Cap && t9List.none { it.word == word }) {
                            val parsedSyls = if (syls.isNotEmpty()) {
                                syls.split(' ').filter { it.isNotEmpty() }
                            } else {
                                emptyList()
                            }
                            t9List.add(AndroidPhaseZeroLexicon.T9IndexEntry(word = word, weight = weightD, syls = parsedSyls))
                        }
                    }

                    // 3. Build Jianpin (简拼) index (top 60k words with 2..6 syllables)
                    if (rowCount <= 60_000 && syls.isNotEmpty() && ' ' in syls) {
                        val parts = syls.split(' ')
                        if (parts.size in 2..6) {
                            val singleSb = StringBuilder(parts.size)
                            val hybridSb = StringBuilder(parts.size + 3)
                            var hasRetro = false
                            var validParts = true
                            for (p in parts) {
                                if (p.isEmpty()) {
                                    validParts = false
                                    break
                                }
                                singleSb.append(p[0])
                                if (p.length >= 2 && (p.startsWith("zh") || p.startsWith("ch") || p.startsWith("sh"))) {
                                    hybridSb.append(p, 0, 2)
                                    hasRetro = true
                                } else {
                                    hybridSb.append(p[0])
                                }
                            }
                            if (validParts) {
                                val abbr1 = singleSb.toString()
                                val l1 = jpBuckets.getOrPut(abbr1) { ArrayList(4) }
                                if (l1.size < jpCap && l1.none { it.first == word }) {
                                    l1.add(word to weightD)
                                }
                                if (hasRetro) {
                                    val abbr2 = hybridSb.toString()
                                    if (abbr2 != abbr1) {
                                        val l2 = jpBuckets.getOrPut(abbr2) { ArrayList(4) }
                                        if (l2.size < jpCap && l2.none { it.first == word }) {
                                            l2.add(word to weightD)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Second lightweight pass: index 4-char idioms (e.g. `心想事成` -> `xxsc`, `万事如意` -> `wsry`, `马到成功` -> `mdcg`)
        runCatching {
            sqlite.rawQuery(
                "SELECT py, word, weight, syls FROM base_words WHERE length(word) = 4 AND weight >= 30 ORDER BY weight DESC LIMIT 80000",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    if (isClosed() || Thread.currentThread().isInterrupted) return
                    val word = c.getString(1) ?: continue
                    if (word.isEmpty()) continue
                    val weightD = c.getLong(2).coerceAtLeast(1L).toDouble()
                    val syls = c.getString(3).orEmpty()
                    if (syls.isEmpty() || ' ' !in syls) continue
                    val parts = syls.split(' ')
                    if (parts.size != 4) continue
                    val singleSb = StringBuilder(4)
                    val hybridSb = StringBuilder(8)
                    var hasRetro = false
                    var validParts = true
                    for (p in parts) {
                        if (p.isEmpty()) {
                            validParts = false
                            break
                        }
                        singleSb.append(p[0])
                        if (p.length >= 2 && (p.startsWith("zh") || p.startsWith("ch") || p.startsWith("sh"))) {
                            hybridSb.append(p, 0, 2)
                            hasRetro = true
                        } else {
                            hybridSb.append(p[0])
                        }
                    }
                    if (!validParts) continue
                    val abbr1 = singleSb.toString()
                    val l1 = jpBuckets.getOrPut(abbr1) { ArrayList(4) }
                    if (l1.size < jpCap && l1.none { it.first == word }) {
                        l1.add(word to weightD)
                    }
                    if (hasRetro) {
                        val abbr2 = hybridSb.toString()
                        if (abbr2 != abbr1) {
                            val l2 = jpBuckets.getOrPut(abbr2) { ArrayList(4) }
                            if (l2.size < jpCap && l2.none { it.first == word }) {
                                l2.add(word to weightD)
                            }
                        }
                    }
                }
            }
        }

        if (jpBuckets.isNotEmpty()) {
            jianpinIndex = jpBuckets
        }
        if (t9Buckets.isNotEmpty()) {
            t9WordIndex = t9Buckets
        }
        if (glidePinyinEntries.isNotEmpty()) {
            runCatching { GlideTypingEngine.loadPinyinVocabulary(glidePinyinEntries) }
        }
        jianpinAndT9Loaded = true
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

internal fun AndroidPhaseZeroLexicon.loadToneAndStrokeCaches() {
    if (isClosed() || Thread.currentThread().isInterrupted) return
    val sqlite = acquireDbReference(triggerAsyncReload = false) ?: return
    try {
        if (hasCharTonesTable) {
            runCatching {
                sqlite.rawQuery("SELECT ch, tone_readings FROM char_tones", null).use { c ->
                    while (c.moveToNext()) {
                        if (isClosed() || Thread.currentThread().isInterrupted) return
                        val ch = c.getString(0) ?: continue
                        val readings = c.getString(1) ?: continue
                        if (ch.isNotEmpty() && readings.isNotEmpty()) {
                            toneReadingsCache[ch] = readings
                        }
                    }
                }
            }
        }
        if (hasCharStrokesTable) {
            runCatching {
                sqlite.rawQuery("SELECT ch, stroke_count FROM char_strokes", null).use { c ->
                    while (c.moveToNext()) {
                        if (isClosed() || Thread.currentThread().isInterrupted) return
                        val ch = c.getString(0) ?: continue
                        val count = c.getInt(1)
                        if (ch.isNotEmpty() && count > 0) {
                            strokeCountCache[ch] = count
                        }
                    }
                }
            }
        }
        toneAndStrokeLoaded = true
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Looks up characters by 5-stroke sequence (`h`横 `s`竖 `p`撇 `n`捺 `z`折, supporting `*` wildcard).
 * Exact matches & shorter stroke counts appear first, broken by common-character frequency.
 */
fun AndroidPhaseZeroLexicon.lookupCharStrokes(pattern: String, limit: Int = 40): List<String> {
    val clean = pattern.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || limit <= 0 || isClosed()) return emptyList()
    val sqlite = acquireDbReference() ?: return emptyList()
    return try {
        if (!hasCharStrokesTable) return emptyList()
        val hasWildcard = '*' in clean
        val fetchLimit = min(max(limit * 4, 80), 240)
        val rows = ArrayList<Triple<String, String, Int>>(fetchLimit)
        runCatching {
            val cursor = if (hasWildcard) {
                val likePat = clean.replace('*', '%').let { if (it.endsWith("%")) it else "$it%" }
                sqlite.rawQuery(
                    "SELECT ch, strokes, stroke_count FROM char_strokes WHERE strokes LIKE ? ORDER BY stroke_count ASC LIMIT ?",
                    arrayOf(likePat, fetchLimit.toString())
                )
            } else {
                sqlite.rawQuery(
                    "SELECT ch, strokes, stroke_count FROM char_strokes WHERE strokes >= ? AND strokes < ? ORDER BY stroke_count ASC LIMIT ?",
                    arrayOf(clean, "$clean\uffff", fetchLimit.toString())
                )
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    val ch = c.getString(0) ?: continue
                    val st = c.getString(1).orEmpty()
                    val cnt = c.getInt(2)
                    if (ch.isNotEmpty()) {
                        rows.add(Triple(ch, st, cnt))
                    }
                }
            }
        }
        val freqMap = bestAuxByChar
        rows.sortWith(
            compareByDescending<Triple<String, String, Int>> { !hasWildcard && it.second == clean }
                .thenBy { it.third }
                .thenByDescending { freqMap[it.first]?.weight ?: 0.0 }
        )
        rows.asSequence().map { it.first }.distinct().take(limit).toList()
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Stroke lookup constrained to `stroke_count in targetLen..(targetLen + 1)` for offline Handwriting recognition.
 */
fun AndroidPhaseZeroLexicon.lookupCharStrokesNearCount(targetLen: Int, prefix: String, limit: Int = 30): List<String> {
    val clean = prefix.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || targetLen <= 0 || limit <= 0 || isClosed()) return emptyList()
    val sqlite = acquireDbReference() ?: return emptyList()
    return try {
        if (!hasCharStrokesTable) return emptyList()
        val hasWildcard = '*' in clean
        val fetchLimit = min(max(limit * 4, 80), 240)
        val maxLen = targetLen + 1
        val rows = ArrayList<Triple<String, String, Int>>(fetchLimit)
        runCatching {
            val cursor = if (hasWildcard) {
                val likePat = clean.replace('*', '_') + "%"
                sqlite.rawQuery(
                    "SELECT ch, strokes, stroke_count FROM char_strokes WHERE strokes LIKE ? AND stroke_count BETWEEN ? AND ? ORDER BY stroke_count ASC LIMIT ?",
                    arrayOf(likePat, targetLen.toString(), maxLen.toString(), fetchLimit.toString())
                )
            } else {
                sqlite.rawQuery(
                    "SELECT ch, strokes, stroke_count FROM char_strokes WHERE strokes >= ? AND strokes < ? AND stroke_count BETWEEN ? AND ? ORDER BY stroke_count ASC LIMIT ?",
                    arrayOf(clean, "$clean\uffff", targetLen.toString(), maxLen.toString(), fetchLimit.toString())
                )
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    val ch = c.getString(0) ?: continue
                    val st = c.getString(1).orEmpty()
                    val cnt = c.getInt(2)
                    if (ch.isNotEmpty()) {
                        rows.add(Triple(ch, st, cnt))
                    }
                }
            }
        }
        val freqMap = bestAuxByChar
        rows.sortWith(
            compareByDescending<Triple<String, String, Int>> { !hasWildcard && it.second == clean }
                .thenBy { abs(it.third - targetLen) }
                .thenByDescending { freqMap[it.first]?.weight ?: 0.0 }
        )
        rows.asSequence().map { it.first }.distinct().take(limit).toList()
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Looks up characters by exact component-split Pinyin (`radical_chaizi`: exact match only).
 */
fun AndroidPhaseZeroLexicon.lookupRadicalChaiziExact(code: String, limit: Int = 24): List<String> {
    val clean = code.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || limit <= 0 || isClosed()) return emptyList()
    val sqlite = acquireDbReference() ?: return emptyList()
    return try {
        if (!hasRadicalChaiziTable) return emptyList()
        val out = LinkedHashSet<String>(min(limit, 32))
        runCatching {
            sqlite.rawQuery(
                "SELECT ch FROM radical_chaizi WHERE code = ? ORDER BY rank ASC LIMIT ?",
                arrayOf(clean, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val ch = c.getString(0) ?: continue
                    if (ch.isNotEmpty()) out.add(ch)
                }
            }
        }
        out.toList()
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Looks up characters by component-split Pinyin (`radical_chaizi`: exact match + prefix fallback).
 */
fun AndroidPhaseZeroLexicon.lookupRadicalChaizi(code: String, limit: Int = 24): List<String> {
    val clean = code.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || limit <= 0 || isClosed()) return emptyList()
    val sqlite = acquireDbReference() ?: return emptyList()
    return try {
        if (!hasRadicalChaiziTable) return emptyList()
        val out = LinkedHashSet<String>(min(limit, 32))
        runCatching {
            sqlite.rawQuery(
                "SELECT ch FROM radical_chaizi WHERE code = ? ORDER BY rank ASC LIMIT ?",
                arrayOf(clean, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val ch = c.getString(0) ?: continue
                    if (ch.isNotEmpty()) out.add(ch)
                }
            }
        }
        if (out.size < limit && clean.length >= 2) {
            val remaining = limit - out.size
            runCatching {
                sqlite.rawQuery(
                    "SELECT ch FROM radical_chaizi WHERE code > ? AND code < ? ORDER BY weight DESC, rank ASC LIMIT ?",
                    arrayOf(clean, "$clean\uffff", max(remaining * 2, 16).toString())
                ).use { c ->
                    while (c.moveToNext() && out.size < limit) {
                        val ch = c.getString(0) ?: continue
                        if (ch.isNotEmpty()) out.add(ch)
                    }
                }
            }
        }
        out.toList()
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Looks up raw numbered tone readings for a single Hanzi (`"yi1,yi2,yi4"`), cached in memory.
 */
fun AndroidPhaseZeroLexicon.lookupCharToneReadings(ch: String): String? {
    if (ch.isEmpty() || isClosed()) return null
    toneReadingsCache[ch]?.let { cached ->
        return cached.ifEmpty { null }
    }
    if (toneAndStrokeLoaded || isOnMainThread()) {
        return null
    }
    val sqlite = acquireDbReference(triggerAsyncReload = false) ?: return null
    return try {
        if (!hasCharTonesTable) return null
        var found: String? = null
        runCatching {
            sqlite.rawQuery(
                "SELECT tone_readings FROM char_tones WHERE ch = ? LIMIT 1",
                arrayOf(ch)
            ).use { c ->
                if (c.moveToFirst()) {
                    found = c.getString(0)?.takeIf { it.isNotEmpty() }
                }
            }
        }
        toneReadingsCache[ch] = found.orEmpty()
        found
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Returns a 5-bit tone bitmask for [ch] (optionally scoped to [syllable]):
 * bit 0 = tone 1 (阴平), bit 1 = tone 2 (阳平), bit 2 = tone 3 (上声),
 * bit 3 = tone 4 (去声), bit 4 = tone 5 (轻声).
 */
fun AndroidPhaseZeroLexicon.getToneMaskForChar(ch: String, syllable: String? = null): Int {
    val raw = lookupCharToneReadings(ch) ?: return 0
    val targetSyl = syllable?.let { AndroidPhaseZeroLexicon.normalizeSyllableKey(it) }?.takeIf { it.isNotEmpty() }
    var matchedMask = 0
    var allMask = 0
    for (part in raw.split(',')) {
        val token = part.trim().lowercase(Locale.ROOT)
        if (token.length < 2) continue
        val last = token.last()
        if (last !in '1'..'5') continue
        val bit = 1 shl (last - '1')
        allMask = allMask or bit
        if (targetSyl != null) {
            val baseSyl = AndroidPhaseZeroLexicon.normalizeSyllableKey(token.dropLast(1))
            if (baseSyl == targetSyl) {
                matchedMask = matchedMask or bit
            }
        }
    }
    return if (targetSyl != null && matchedMask != 0) matchedMask else allMask
}

/**
 * Returns total stroke count for a single Hanzi (`0` if unavailable), cached in memory.
 */
fun AndroidPhaseZeroLexicon.getStrokeCountForChar(ch: String): Int {
    if (ch.isEmpty() || isClosed()) return 0
    strokeCountCache[ch]?.let { return it }
    if (toneAndStrokeLoaded || isOnMainThread()) {
        return 0
    }
    val sqlite = acquireDbReference(triggerAsyncReload = false) ?: return 0
    return try {
        if (!hasCharStrokesTable) return 0
        var count = 0
        runCatching {
            sqlite.rawQuery(
                "SELECT stroke_count FROM char_strokes WHERE ch = ? LIMIT 1",
                arrayOf(ch)
            ).use { c ->
                if (c.moveToFirst()) {
                    count = c.getInt(0).coerceAtLeast(0)
                }
            }
        }
        strokeCountCache[ch] = count
        count
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

/**
 * Verifies that every CJK character in [word] phonetically matches the corresponding syllable
 * in [expectedSyllables] (or its enabled [FuzzyPinyinConfig] alternatives).
 * Used to reject off-reading Cloud Pinyin suggestions (e.g. `黑神话钟馗` for `heishenhuawukong`).
 */
fun AndroidPhaseZeroLexicon.verifyPhoneticMatch(
    word: String,
    expectedSyllables: List<String>,
    fuzzyConfig: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT
): Boolean {
    if (word.isEmpty() || expectedSyllables.isEmpty()) return false
    val codePoints = ArrayList<String>(expectedSyllables.size)
    var idx = 0
    while (idx < word.length) {
        val cp = word.codePointAt(idx)
        codePoints.add(String(Character.toChars(cp)))
        idx += Character.charCount(cp)
    }
    if (codePoints.size != expectedSyllables.size) return false

    val chMap = charToSyllables
    val sylMap = singleCharsBySyl
    val sqlite = if (chMap.isEmpty() && !isOnMainThread()) acquireDbReference(triggerAsyncReload = false) else null
    try {
        for (i in codePoints.indices) {
            val ch = codePoints[i]
            val expected = AndroidPhaseZeroLexicon.normalizeSyllableKey(expectedSyllables[i])
            if (expected.isEmpty()) return false
            val allowed = LinkedHashSet<String>(6)
            allowed.add(expected)
            if (fuzzyConfig.enabled) {
                allowed.addAll(FuzzyPinyinConfig.fuzzyAlternativesForSyllable(expected, fuzzyConfig))
            }

            val memReadings = chMap[ch]
            if (memReadings != null) {
                if (memReadings.any { it in allowed }) continue
                return false
            }

            if (sylMap.isNotEmpty() && allowed.any { syl -> sylMap[syl]?.any { it.ch == ch } == true }) {
                continue
            }

            // Fallback to cached tone readings or SQLite `char_pinyin`
            val toneRaw = lookupCharToneReadings(ch)
            if (toneRaw != null) {
                val matchedTone = toneRaw.split(',').any { tok ->
                    val base = AndroidPhaseZeroLexicon.normalizeSyllableKey(tok.trim().trimEnd { it in '1'..'5' })
                    base in allowed
                }
                if (matchedTone) continue
                return false
            }

            if (sqlite != null && hasCharPinyinTable) {
                var matchedDb = false
                runCatching {
                    sqlite.rawQuery(
                        "SELECT readings FROM char_pinyin WHERE ch = ? LIMIT 1",
                        arrayOf(ch)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            val r = c.getString(0).orEmpty()
                            matchedDb = r.split(' ', ',', '/', '|', ';', '\t').any { tok ->
                                AndroidPhaseZeroLexicon.normalizeSyllableKey(tok) in allowed
                            }
                        }
                    }
                }
                if (matchedDb) continue
            }

            return false
        }
        return true
    } finally {
        if (sqlite != null) {
            runCatching { sqlite.releaseReference() }
        }
    }
}


fun AndroidPhaseZeroLexicon.queryRimeToolsOrNull(rawInput: String): List<RichCandidate>? {
    if (rawInput.length >= 2 && rawInput[0] == 'R' && rawInput[1].isDigit()) {
        val numBody = rawInput.substring(1)
        if (numBody.matches(Regex("^\\d+(\\.\\d+)?$"))) {
            val rmb = formatChineseRmb(numBody)
            if (rmb.isNotEmpty()) return rmb
        }
    }
    if (rawInput.length >= 2 && rawInput[0] == 'U') {
        val hex = rawInput.substring(1)
        if (hex.matches(Regex("^[0-9a-fA-F]{1,6}$"))) {
            val cp = hex.toIntOrNull(16)
            if (cp != null && cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
                val ch = String(Character.toChars(cp))
                return listOf(
                    RichCandidate(
                        id = "rime_u_$hex",
                        text = ch,
                        comment = "U+${hex.uppercase(Locale.ROOT)}",
                        score = 240.0,
                        source = "plugin"
                    )
                )
            }
        }
    }
    return null
}

private fun AndroidPhaseZeroLexicon.formatChineseRmb(numStr: String): List<RichCandidate> {
    val rmbFull = NeximeVModeEngine.formatChineseRmb(numStr)
    if (rmbFull.isEmpty()) return emptyList()
    val out = ArrayList<RichCandidate>(3)
    out.add(
        RichCandidate(
            id = "rmb_upper",
            text = rmbFull,
            caption = CandidateCaption(R.string.service_amount_uppercase),
            score = 242.0,
            source = "plugin"
        )
    )
    val lower = NeximeVModeEngine.formatChineseLowerNumeral(numStr)
    if (lower.isNotEmpty()) {
        out.add(
            RichCandidate(
                id = "rmb_lower",
                text = lower,
                caption = CandidateCaption(R.string.service_lowercase_numerals),
                score = 238.0,
                source = "plugin"
            )
        )
    }
    val digits = NeximeVModeEngine.formatChineseDigits(numStr)
    if (digits.isNotEmpty()) {
        out.add(
            RichCandidate(
                id = "rmb_digits",
                text = digits,
                caption = CandidateCaption(R.string.service_read_digit_by_digit),
                score = 234.0,
                source = "plugin"
            )
        )
    }
    return out
}

/**
 * T9 (九宫格) synchronous query engine (`< 2ms`):
 * 1. Parses digits + locked syllable prefixes via [T9PinyinEngine.parse]
 * 2. Direct lookup against the top-80k T9 word index (`t9WordIndex` / cold-start fallback)
 * 3. Multi-path Viterbi fallback across top candidate Pinyin paths via [querySync] + [userDictQuery]
 * 4. Short 1-2 digit single-character enrichment (`"94"` -> `一/中/在/这/着/西/字`)
 */
fun AndroidPhaseZeroLexicon.queryT9Sync(
    digits: String,
    lockedSyllables: List<String> = emptyList(),
    userDictQuery: ((ExpandedInput) -> List<RichCandidate>)? = null,
    maxResults: Int = 80,
    fuzzyConfig: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT,
    lockedOptions: List<T9PinyinEngine.T9SyllableOption>? = null,
    userSpanLookup: ((String, Int) -> List<Pair<String, Double>>)? = null,
    singleCharPriority: Boolean = false,
    deferSupplementRanking: Boolean = false
): Pair<T9PinyinEngine.T9ParseResult, List<RichCandidate>> {
    val parsed = if (lockedOptions != null) {
        T9PinyinEngine.parseWithLockedOptions(digits, lockedOptions)
    } else {
        T9PinyinEngine.parse(digits, lockedSyllables)
    }
    if ((parsed.digits.isEmpty() && parsed.lockedSyllables.isEmpty()) || maxResults <= 0) {
        return parsed to emptyList()
    }
    val cleanDigits = parsed.digits.filter { it in '2'..'9' }

    val longUserSpanLookup: ((String, Int) -> List<Pair<String, Long>>)? = userSpanLookup?.let { fn ->
        { key, span ->
            fn(key, span).map { (word, score) -> word to score.toLong().coerceAtLeast(1L) }
        }
    }

    val out = LinkedHashMap<String, RichCandidate>(min(maxResults * 2, 512))
    fun upsert(cand: RichCandidate) {
        val prev = out[cand.text]
        if (prev == null) {
            out[cand.text] = cand
        } else {
            val (winner, runnerUp) = if (cand.score > prev.score) cand to prev else prev to cand
            val mergedToneMask = winner.toneMask or runnerUp.toneMask
            val mergedStrokeCount = if (winner.strokeCount > 0) winner.strokeCount else runnerUp.strokeCount
            val mergedMatchedSyls = winner.matchedSyllables ?: runnerUp.matchedSyllables
            val mergedConsumedSyls = winner.consumedSyllables ?: runnerUp.consumedSyllables
            val mergedConsumedRaw = winner.consumedRawLength ?: runnerUp.consumedRawLength
            out[cand.text] = if (
                mergedToneMask != winner.toneMask ||
                mergedStrokeCount != winner.strokeCount ||
                mergedMatchedSyls != winner.matchedSyllables ||
                mergedConsumedSyls != winner.consumedSyllables ||
                mergedConsumedRaw != winner.consumedRawLength
            ) {
                winner.copy(
                    toneMask = mergedToneMask,
                    strokeCount = mergedStrokeCount,
                    matchedSyllables = mergedMatchedSyls,
                    consumedSyllables = mergedConsumedSyls,
                    consumedRawLength = mergedConsumedRaw
                )
            } else {
                winner
            }
        }
    }

    // 1. Direct T9 digit-sequence lookup (instant O(1) hit against top 80k words).
    //    When user typed explicit `'` delimiters (e.g. `94'26` -> `西安`, `3264'26` -> `方案`),
    //    filter direct hits strictly to entries whose syllable T9 digit boundaries honor every `'`.
    if (parsed.lockedSyllables.isEmpty() && cleanDigits.isNotEmpty()) {
        val requiredBoundaries: Set<Int>? = if (parsed.hasExplicitDelimiter) {
            val segs = parsed.digits.split('\'').filter { it.isNotEmpty() }
            if (segs.size >= 2) {
                val boundaries = HashSet<Int>(segs.size)
                var acc = 0
                for (i in 0 until segs.lastIndex) {
                    acc += segs[i].length
                    boundaries.add(acc)
                }
                boundaries
            } else {
                null
            }
        } else {
            null
        }
        val rawDirectHits = lookupT9Words(cleanDigits)
        val directHits = if (requiredBoundaries == null) {
            rawDirectHits
        } else {
            rawDirectHits.filter { entry ->
                if (entry.syls.isEmpty()) return@filter false
                val ends = HashSet<Int>(entry.syls.size * 2)
                var pos = 0
                for (s in entry.syls) {
                    pos += T9PinyinEngine.wordToT9Digits(s).length
                    ends.add(pos)
                }
                requiredBoundaries.all { it in ends }
            }
        }
        val topPath = parsed.candidatePinyinPaths.firstOrNull()
        directHits.forEachIndexed { idx, entry ->
            val wBonus = min(14.0, log10(entry.weight.coerceAtLeast(1.0)) * 2.5)
            val entrySyls = entry.syls.takeIf { it.isNotEmpty() }
            val isSingleChar = entry.word.codePointCount(0, entry.word.length) == 1
            val needToneAndStroke = isSingleChar && (singleCharPriority || cleanDigits.length <= 2)
            upsert(
                RichCandidate(
                    id = "t9_dir_${idx}_${entry.word}",
                    text = entry.word,
                    score = 196.0 + wBonus - idx * 1.4,
                    source = "t9_exact",
                    consumedSyllables = entrySyls?.size ?: topPath?.size,
                    matchedSyllables = entrySyls,
                    consumedRawLength = cleanDigits.length,
                    toneMask = if (needToneAndStroke) {
                        getToneMaskForChar(entry.word, entrySyls?.firstOrNull())
                    } else {
                        0
                    },
                    strokeCount = if (needToneAndStroke) getStrokeCountForChar(entry.word) else 0
                )
            )
        }
    }

    // 2. Query top Viterbi Pinyin paths via userDictQuery + querySync
    val maxPaths = if (parsed.hasExplicitDelimiter) {
        min(16, parsed.candidatePinyinPaths.size)
    } else {
        min(5, parsed.candidatePinyinPaths.size)
    }
    val validLockedOptions = lockedOptions?.filter { it.syllable.isNotBlank() }
    for (pIdx in 0 until maxPaths) {
        val path = parsed.candidatePinyinPaths[pIdx]
        if (path.isEmpty()) continue
        val cleanPy = path.joinToString("")
        val preedit = path.joinToString("'")
        // Spans are indexed strictly over pure digit positions (`0 until cleanDigits.length`)
        // so `consumedRawLength` matches `resolvePartialSelectionSlice`'s pure-digit counter
        // even when explicit `'` delimiters are present (e.g. `94'26'426` -> `西安` consumes 4 digits).
        val spans = ArrayList<SyllableSpan>(path.size)
        var digitPos = 0
        for ((idx, syl) in path.withIndex()) {
            val startPos = digitPos
            val digitsLen = validLockedOptions?.getOrNull(idx)?.digitLength?.coerceAtLeast(1)
                ?: T9PinyinEngine.wordToT9Digits(syl).length.coerceAtLeast(1)
            val endPos = min(digitPos + digitsLen, cleanDigits.length)
            spans.add(SyllableSpan(syl, startPos, endPos))
            digitPos = endPos
        }
        val pathExpanded = ExpandedInput(
            syllables = path,
            spans = spans,
            expandedPinyin = preedit,
            cleanPinyin = cleanPy,
            displayPreedit = preedit,
            inlinePreedit = parsed.digits
        )

        val pathDecay = if (parsed.hasExplicitDelimiter) pIdx * 0.30 else pIdx * 4.5
        val userDictPathDecay = if (parsed.hasExplicitDelimiter) pIdx * 0.60 else pIdx * 3.0
        val userDictPathLimit = if (parsed.hasExplicitDelimiter) maxPaths else 3
        if (userDictQuery != null && pIdx < userDictPathLimit) {
            val userHits = runCatching { userDictQuery.invoke(pathExpanded) }.getOrDefault(emptyList())
            for (u in userHits) {
                val consumedSyls = (u.consumedSyllables ?: path.size).coerceIn(1, path.size)
                val matchedSyls = u.matchedSyllables ?: path.take(consumedSyls)
                val rawLen = u.consumedRawLength
                    ?: spans.getOrNull(consumedSyls - 1)?.rawEnd
                    ?: cleanDigits.length
                val isSingleChar = u.text.codePointCount(0, u.text.length) == 1
                val needToneAndStroke = isSingleChar && (singleCharPriority || cleanDigits.length <= 2)
                val tone = if (u.toneMask != 0) {
                    u.toneMask
                } else if (needToneAndStroke) {
                    getToneMaskForChar(u.text, matchedSyls.firstOrNull())
                } else {
                    0
                }
                val stroke = if (u.strokeCount > 0) {
                    u.strokeCount
                } else if (needToneAndStroke) {
                    getStrokeCountForChar(u.text)
                } else {
                    0
                }
                upsert(
                    u.copy(
                        score = u.score - userDictPathDecay,
                        matchedSyllables = matchedSyls,
                        consumedRawLength = rawLen,
                        toneMask = tone,
                        strokeCount = stroke
                    )
                )
            }
        }

        val pathLimit = if (pIdx == 0) {
            if (singleCharPriority) maxOf(maxResults, 240) else min(maxResults, 48)
        } else {
            if (singleCharPriority) 64 else 16
        }
        val pathCands = querySync(
            expanded = pathExpanded,
            rawInput = if (parsed.hasExplicitDelimiter) preedit else cleanPy,
            schemaId = "quanpin",
            limit = pathLimit,
            typoTolerant = (pIdx == 0),
            userSpanLookup = longUserSpanLookup,
            singleCharPriority = singleCharPriority,
            fuzzyConfig = if (pIdx == 0) fuzzyConfig else FuzzyPinyinConfig.DISABLED,
            quanpinCompletion = false
        )
        for (c in pathCands) {
            val consumedSyls = (c.consumedSyllables ?: path.size).coerceIn(1, path.size)
            val matchedSyls = c.matchedSyllables ?: path.take(consumedSyls)
            val rawLen = c.consumedRawLength
                ?: spans.getOrNull(consumedSyls - 1)?.rawEnd
                ?: cleanDigits.length
            upsert(
                c.copy(
                    score = c.score - pathDecay,
                    matchedSyllables = matchedSyls,
                    consumedRawLength = rawLen
                )
            )
        }
    }

    // 3. Short 1-2 digit single-char enrichment (e.g. `"94"` -> `一`, `中`, `在`, `这`, `着`, `西`, `字`)
    if (parsed.lockedSyllables.isEmpty() && !parsed.hasExplicitDelimiter && cleanDigits.length in 1..2) {
        val exactSyls = T9PinyinEngine.exactSyllablesForDigits(cleanDigits)
        val perSylCap = if (singleCharPriority) 48 else 8
        exactSyls.forEachIndexed { sIdx, syl ->
            lookupSingleCharPool(syl).take(perSylCap).forEachIndexed { cIdx, entry ->
                upsert(
                    RichCandidate(
                        id = "t9_sc_${sIdx}_${cIdx}_${entry.ch}",
                        text = entry.ch,
                        score = 186.0 - sIdx * 2.5 - cIdx * 1.1,
                        source = "single_chars",
                        consumedSyllables = 1,
                        matchedSyllables = listOf(syl),
                        consumedRawLength = cleanDigits.length,
                        toneMask = getToneMaskForChar(entry.ch, syl),
                        strokeCount = getStrokeCountForChar(entry.ch)
                    )
                )
            }
        }
        val retroInit = when (cleanDigits) {
            "94" -> "zh"
            "24" -> "ch"
            "74" -> "sh"
            else -> null
        }
        if (retroInit != null) {
            val retroCap = if (singleCharPriority) 48 else 10
            lookupSingleCharPool(retroInit).take(retroCap).forEachIndexed { cIdx, entry ->
                upsert(
                    RichCandidate(
                        id = "t9_retro_${cIdx}_${entry.ch}",
                        text = entry.ch,
                        score = 185.0 - cIdx * 1.2,
                        source = "single_chars",
                        consumedSyllables = 1,
                        matchedSyllables = listOf(retroInit),
                        consumedRawLength = cleanDigits.length,
                        toneMask = getToneMaskForChar(entry.ch),
                        strokeCount = getStrokeCountForChar(entry.ch)
                    )
                )
            }
        }
    }

    val typed = out.values.sortedByDescending { it.score }.take(maxResults)
    val supplements = if (singleCharPriority) {
        emptyList()
    } else {
        val corrections = if (parsed.lockedSyllables.isEmpty() && !parsed.hasExplicitDelimiter) {
            t9Corrections(cleanDigits)
        } else emptyList()
        corrections + t9WholeSentences(cleanDigits, parsed, typed.firstOrNull()?.text)
    }
    val candidates = typed + supplements
    return parsed to if (deferSupplementRanking) candidates else rankT9Suggestions(candidates).take(maxResults)
}
