package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class UserShortcut(
    val shortcut: String,
    val expansion: String,
    val lang: String = "all"
)

typealias UserLearningDictionary = AndroidUserDict

// =========================================================================
// English Learning, Personal Shortcuts & Blocked Words APIs (Zero Main-Thread I/O)
// =========================================================================

fun AndroidUserDict.recordEnglishCommit(word: String, protectFromAutocorrect: Boolean = false) {
    if (closed) return
    val cleanWord = word.trim()
    if (cleanWord.isEmpty() || cleanWord.length > AndroidUserDict.MAX_EN_WORD_LEN) return
    if (!isValidCleanWord(cleanWord) || !hasAsciiLetter(cleanWord)) return

    val lowerWord = cleanWord.lowercase(Locale.ROOT)
    val now = System.currentTimeMillis()
    if (!mirrorsPreloaded) {
        preInitDeletedEnWordsLower.remove(lowerWord)
    }

    enUserWords.compute(cleanWord) { _, existing ->
        val nextFreq = (existing?.freq ?: 0) + 1
        val nextProtected = (existing?.isProtected == true) || protectFromAutocorrect || nextFreq >= 2
        AndroidUserDict.EnWordEntry(
            word = cleanWord,
            lowerWord = lowerWord,
            freq = nextFreq,
            isProtected = nextProtected,
            updatedAt = now
        )
    }

    val protFlag = if (protectFromAutocorrect) 1 else 0
    runDbWriteAsync { sqlite ->
        sqlite.execSQL(
            """
            INSERT OR REPLACE INTO en_user_words (word, lower_word, freq, protected, updated_at)
            VALUES (
                ?,
                ?,
                COALESCE((SELECT freq FROM en_user_words WHERE word = ?), 0) + 1,
                CASE
                    WHEN COALESCE((SELECT protected FROM en_user_words WHERE word = ?), 0) = 1
                      OR ? = 1
                      OR (COALESCE((SELECT freq FROM en_user_words WHERE word = ?), 0) + 1) >= 2
                    THEN 1 ELSE 0
                END,
                ?
            )
            """.trimIndent(),
            arrayOf<Any>(cleanWord, lowerWord, cleanWord, cleanWord, protFlag, cleanWord, now)
        )
    }
}

private fun AndroidUserDict.isPreferredCasingEntry(candidate: AndroidUserDict.EnWordEntry, current: AndroidUserDict.EnWordEntry): Boolean {
    if (candidate.freq != current.freq) return candidate.freq > current.freq
    if (candidate.updatedAt != current.updatedAt) return candidate.updatedAt > current.updatedAt
    val candHasExplicitCase = candidate.word != candidate.lowerWord
    val currHasExplicitCase = current.word != current.lowerWord
    return candHasExplicitCase && !currHasExplicitCase
}

fun AndroidUserDict.getProtectedEnglishWords(): Set<String> {
    if (enUserWords.isEmpty()) return emptySet()
    val result = HashSet<String>()
    for (entry in enUserWords.values) {
        if (entry.isProtected && !isBlocked(entry.word)) {
            result.add(entry.lowerWord)
        }
    }
    return result
}

/**
 * Returns a map of `lowerWord -> canonicalWord` for all protected (non-blocked) English user
 * words, preserving user-typed casing (e.g. `"nexime" -> "NexIME"`, `"alexchen" -> "Alexchen"`).
 */
fun AndroidUserDict.getProtectedEnglishWordMap(): Map<String, String> {
    if (enUserWords.isEmpty()) return emptyMap()
    val bestByLower = HashMap<String, AndroidUserDict.EnWordEntry>()
    for (entry in enUserWords.values) {
        if (!entry.isProtected || isBlocked(entry.word)) continue
        val prev = bestByLower[entry.lowerWord]
        if (prev == null || isPreferredCasingEntry(entry, prev)) {
            bestByLower[entry.lowerWord] = entry
        }
    }
    val out = LinkedHashMap<String, String>(bestByLower.size)
    for ((lower, best) in bestByLower) {
        out[lower] = best.word
    }
    return out
}

fun AndroidUserDict.getLearnedEnglishWords(): Map<String, Pair<String, Int>> {
    if (enUserWords.isEmpty()) return emptyMap()
    val bestByLower = HashMap<String, AndroidUserDict.EnWordEntry>()
    val totalFreqByLower = HashMap<String, Int>()
    for (entry in enUserWords.values) {
        if (isBlocked(entry.word)) continue
        totalFreqByLower[entry.lowerWord] = (totalFreqByLower[entry.lowerWord] ?: 0) + entry.freq
        val prev = bestByLower[entry.lowerWord]
        if (prev == null || isPreferredCasingEntry(entry, prev)) {
            bestByLower[entry.lowerWord] = entry
        }
    }
    val out = LinkedHashMap<String, Pair<String, Int>>(bestByLower.size)
    for ((lower, best) in bestByLower) {
        out[lower] = best.word to (totalFreqByLower[lower] ?: best.freq)
    }
    return out
}

fun AndroidUserDict.recordEnglishBigram(prevWord: String, nextWord: String) {
    if (closed) return
    val cleanPrev = prevWord.trim().lowercase(Locale.ROOT)
    val cleanNext = nextWord.trim()
    if (cleanPrev.isEmpty() || cleanNext.isEmpty()) return
    if (cleanPrev.length > AndroidUserDict.MAX_EN_WORD_LEN || cleanNext.length > AndroidUserDict.MAX_EN_WORD_LEN) return
    if (!isValidCleanWord(cleanPrev) || !isValidCleanWord(cleanNext)) return
    if (!hasAsciiLetter(cleanPrev) || !hasAsciiLetter(cleanNext)) return

    val now = System.currentTimeMillis()
    enUserBigrams
        .computeIfAbsent(cleanPrev) { ConcurrentHashMap() }
        .compute(cleanNext) { _, existing ->
            AndroidUserDict.EnBigramEntry(
                freq = (existing?.freq ?: 0) + 1,
                updatedAt = now
            )
        }

    runDbWriteAsync { sqlite ->
        sqlite.execSQL(
            """
            INSERT OR REPLACE INTO en_user_bigrams (prev_word, next_word, freq, updated_at)
            VALUES (
                ?,
                ?,
                COALESCE((SELECT freq FROM en_user_bigrams WHERE prev_word = ? AND next_word = ?), 0) + 1,
                ?
            )
            """.trimIndent(),
            arrayOf<Any>(cleanPrev, cleanNext, cleanPrev, cleanNext, now)
        )
    }
}

fun AndroidUserDict.queryEnglishNextWords(prevWord: String, limit: Int = 8): List<Pair<String, Int>> {
    if (closed || limit <= 0) return emptyList()
    val prevKey = prevWord.trim().lowercase(Locale.ROOT)
    if (prevKey.isEmpty()) return emptyList()
    val map = enUserBigrams[prevKey] ?: return emptyList()
    val nowMs = System.currentTimeMillis()
    return map.entries
        .asSequence()
        .filter { !isBlocked(it.key) }
        .sortedWith(
            compareByDescending<Map.Entry<String, AndroidUserDict.EnBigramEntry>> {
                computeDecayedRecencyWeight(it.value.freq.toLong(), it.value.updatedAt, nowMs)
            }
                .thenByDescending { it.value.updatedAt }
        )
        .take(limit)
        .map { it.key to it.value.freq }
        .toList()
}

fun AndroidUserDict.deleteEnglishWord(word: String) {
    if (closed) return
    val clean = word.trim()
    if (clean.isEmpty()) return
    val lower = clean.lowercase(Locale.ROOT)

    if (!mirrorsPreloaded) {
        preInitDeletedEnWordsLower.add(lower)
    }

    val wordIter = enUserWords.entries.iterator()
    while (wordIter.hasNext()) {
        val e = wordIter.next()
        if (e.key == clean || e.value.lowerWord == lower) {
            wordIter.remove()
        }
    }
    enUserBigrams.remove(lower)
    for ((prevKey, nextMap) in enUserBigrams) {
        val nIter = nextMap.keys.iterator()
        while (nIter.hasNext()) {
            val nKey = nIter.next()
            if (nKey == clean || nKey.lowercase(Locale.ROOT) == lower) {
                nIter.remove()
            }
        }
        if (nextMap.isEmpty()) {
            enUserBigrams.remove(prevKey, nextMap)
        }
    }

    runDbWriteAsync { sqlite ->
        sqlite.delete("en_user_words", "word = ? OR lower_word = ?", arrayOf(clean, lower))
        sqlite.delete("en_user_bigrams", "prev_word = ? OR lower(next_word) = ?", arrayOf(lower, lower))
    }
}

fun AndroidUserDict.addShortcut(shortcut: String, expansion: String, lang: String = "all") {
    addShortcutInternal(shortcut, expansion, lang, blocking = false)
}

/**
 * Synchronous-on-IO variant of [addShortcut] that updates the in-memory mirror and awaits the
 * serialized `writeExecutor` SQLite commit (up to 3 seconds) before returning. Call from
 * `Dispatchers.IO` (e.g., in `SettingsActivity`) before bumping `PREF_SHORTCUTS_EPOCH`.
 */
fun AndroidUserDict.addShortcutBlocking(shortcut: String, expansion: String, lang: String = "all") {
    addShortcutInternal(shortcut, expansion, lang, blocking = true)
}

private fun AndroidUserDict.addShortcutInternal(
    shortcut: String,
    expansion: String,
    lang: String,
    blocking: Boolean
) {
    if (closed) return
    val normKey = shortcut.trim().lowercase(Locale.ROOT)
    val cleanExp = expansion.trim()
    val cleanLang = lang.trim().lowercase(Locale.ROOT).ifEmpty { "all" }
    if (normKey.isEmpty() || cleanExp.isEmpty()) return
    if (normKey.length > AndroidUserDict.MAX_SHORTCUT_KEY_LEN || cleanExp.length > AndroidUserDict.MAX_SHORTCUT_EXPANSION_LEN) return
    if (!isValidCleanWord(normKey) || !isValidCleanWord(cleanExp)) return

    val now = System.currentTimeMillis()
    if (!mirrorsPreloaded) {
        preInitDeletedShortcuts.remove(normKey)
    }
    userShortcuts[normKey] = AndroidUserDict.ShortcutEntry(
        shortcut = UserShortcut(shortcut = normKey, expansion = cleanExp, lang = cleanLang),
        updatedAt = now
    )

    val dbWrite: (SQLiteDatabase) -> Unit = { sqlite ->
        sqlite.execSQL(
            """
            INSERT OR REPLACE INTO user_shortcuts (shortcut, expansion, lang, updated_at)
            VALUES (?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any>(normKey, cleanExp, cleanLang, now)
        )
    }
    if (blocking) {
        runDbWriteBlocking(timeoutMs = 3_000L, task = dbWrite)
    } else {
        runDbWriteAsync(dbWrite)
    }
}

fun AndroidUserDict.removeShortcut(shortcut: String) {
    removeShortcutInternal(shortcut, blocking = false)
}

/**
 * Synchronous-on-IO variant of [removeShortcut] that updates the in-memory mirror and awaits
 * the serialized `writeExecutor` SQLite DELETE (up to 3 seconds) before returning. Call from
 * `Dispatchers.IO` (e.g., in `SettingsActivity`) before bumping `PREF_SHORTCUTS_EPOCH`.
 */
fun AndroidUserDict.removeShortcutBlocking(shortcut: String) {
    removeShortcutInternal(shortcut, blocking = true)
}

private fun AndroidUserDict.removeShortcutInternal(shortcut: String, blocking: Boolean) {
    if (closed) return
    val normKey = shortcut.trim().lowercase(Locale.ROOT)
    if (normKey.isEmpty()) return
    if (!mirrorsPreloaded) {
        preInitDeletedShortcuts.add(normKey)
    }
    userShortcuts.remove(normKey)
    val dbWrite: (SQLiteDatabase) -> Unit = { sqlite ->
        sqlite.delete("user_shortcuts", "shortcut = ?", arrayOf(normKey))
    }
    if (blocking) {
        runDbWriteBlocking(timeoutMs = 3_000L, task = dbWrite)
    } else {
        runDbWriteAsync(dbWrite)
    }
}

fun AndroidUserDict.listShortcuts(): List<UserShortcut> {
    if (userShortcuts.isEmpty()) return emptyList()
    return userShortcuts.values
        .sortedBy { it.shortcut.shortcut }
        .map { it.shortcut }
}

fun AndroidUserDict.queryShortcuts(rawInput: String): List<UserShortcut> {
    if (closed || userShortcuts.isEmpty()) return emptyList()
    val norm = rawInput.trim().lowercase(Locale.ROOT)
    if (norm.isEmpty()) return emptyList()

    val exact = ArrayList<AndroidUserDict.ShortcutEntry>(2)
    val prefix = ArrayList<AndroidUserDict.ShortcutEntry>(6)
    for (entry in userShortcuts.values) {
        val key = entry.shortcut.shortcut
        if (key == norm) {
            exact.add(entry)
        } else if (key.startsWith(norm)) {
            prefix.add(entry)
        }
    }
    if (exact.isEmpty() && prefix.isEmpty()) return emptyList()
    prefix.sortWith(
        compareBy<AndroidUserDict.ShortcutEntry> { it.shortcut.shortcut.length }
            .thenByDescending { it.updatedAt }
    )
    val out = ArrayList<UserShortcut>(min(8, exact.size + prefix.size))
    for (e in exact) out.add(e.shortcut)
    for (e in prefix) {
        if (out.size >= 8) break
        out.add(e.shortcut)
    }
    return out
}

/**
 * Queries personal shortcuts for a T9 digit sequence, matching against BOTH literal numeric
 * shortcuts and `T9PinyinEngine.wordToT9Digits(entry.shortcut)` (exact matches first, then
 * prefix matches, capped at 4 results).
 */
fun AndroidUserDict.queryShortcutsForT9(digits: String): List<UserShortcut> {
    if (closed || userShortcuts.isEmpty()) return emptyList()
    val norm = digits.trim()
    if (norm.isEmpty()) return emptyList()

    val exactLiteral = ArrayList<AndroidUserDict.ShortcutEntry>(2)
    val exactT9 = ArrayList<AndroidUserDict.ShortcutEntry>(4)
    val prefixLiteral = ArrayList<AndroidUserDict.ShortcutEntry>(4)
    val prefixT9 = ArrayList<AndroidUserDict.ShortcutEntry>(4)

    for (entry in userShortcuts.values) {
        val key = entry.shortcut.shortcut
        val isAllDigits = key.all { it in '0'..'9' }
        val t9Key = if (isAllDigits) "" else T9PinyinEngine.wordToT9Digits(key)
        when {
            key == norm -> exactLiteral.add(entry)
            t9Key.isNotEmpty() && t9Key == norm -> exactT9.add(entry)
            key.startsWith(norm) -> prefixLiteral.add(entry)
            t9Key.isNotEmpty() && t9Key.startsWith(norm) -> prefixT9.add(entry)
        }
    }
    if (
        exactLiteral.isEmpty() &&
        exactT9.isEmpty() &&
        prefixLiteral.isEmpty() &&
        prefixT9.isEmpty()
    ) {
        return emptyList()
    }

    val exactComparator = compareByDescending<AndroidUserDict.ShortcutEntry> { it.updatedAt }
        .thenBy { it.shortcut.shortcut }
    exactLiteral.sortWith(exactComparator)
    exactT9.sortWith(exactComparator)

    val prefixComparator = compareBy<AndroidUserDict.ShortcutEntry> { it.shortcut.shortcut.length }
        .thenByDescending { it.updatedAt }
        .thenBy { it.shortcut.shortcut }
    prefixLiteral.sortWith(prefixComparator)
    prefixT9.sortWith(prefixComparator)

    val out = ArrayList<UserShortcut>(4)
    fun appendUpToLimit(list: List<AndroidUserDict.ShortcutEntry>) {
        for (e in list) {
            if (out.size >= 4) return
            out.add(e.shortcut)
        }
    }
    appendUpToLimit(exactLiteral)
    appendUpToLimit(exactT9)
    appendUpToLimit(prefixLiteral)
    appendUpToLimit(prefixT9)
    return out
}

fun AndroidUserDict.blockWord(word: String) {
    if (closed) return
    val clean = word.trim()
    if (clean.isEmpty()) return
    val now = System.currentTimeMillis()
    if (!mirrorsPreloaded) {
        preInitUnblockedWords.remove(clean)
    }
    addBlockedWordInMemory(clean)
    runDbWriteAsync { sqlite ->
        sqlite.execSQL(
            "INSERT OR REPLACE INTO blocked_words (word, created_at) VALUES (?, ?)",
            arrayOf<Any>(clean, now)
        )
    }
}

fun AndroidUserDict.unblockWord(word: String) {
    unblockWordInternal(word, blocking = false)
}

/**
 * Synchronous-on-IO variant of [unblockWord] that updates the in-memory mirror and awaits the
 * serialized `writeExecutor` SQLite DELETE (up to 3 seconds) before returning. Call from
 * `Dispatchers.IO` (e.g., in `SettingsActivity`) before bumping `PREF_SHORTCUTS_EPOCH`.
 */
fun AndroidUserDict.unblockWordBlocking(word: String) {
    unblockWordInternal(word, blocking = true)
}

private fun AndroidUserDict.unblockWordInternal(word: String, blocking: Boolean) {
    if (closed) return
    val clean = word.trim()
    if (clean.isEmpty()) return
    if (!mirrorsPreloaded) {
        preInitUnblockedWords.add(clean)
    }
    removeBlockedWordInMemory(clean)
    val isAscii = isAsciiText(clean)
    val lower = clean.lowercase(Locale.ROOT)
    val dbWrite: (SQLiteDatabase) -> Unit = { sqlite ->
        if (isAscii) {
            sqlite.delete("blocked_words", "word = ? OR lower(word) = ?", arrayOf(clean, lower))
        } else {
            sqlite.delete("blocked_words", "word = ?", arrayOf(clean))
        }
    }
    if (blocking) {
        runDbWriteBlocking(timeoutMs = 3_000L, task = dbWrite)
    } else {
        runDbWriteAsync(dbWrite)
    }
}

fun AndroidUserDict.isBlocked(word: String): Boolean {
    val clean = word.trim()
    if (clean.isEmpty()) return false
    if (clean in blockedWords) return true
    if (isAsciiText(clean)) {
        return blockedWordsLower.containsKey(clean.lowercase(Locale.ROOT))
    }
    return false
}

fun AndroidUserDict.listBlockedWords(): Set<String> {
    return blockedWords.toSet()
}

fun AndroidUserDict.recordCommit(pyClean: String, word: String) {
    val cleanWord = word.trim()
    if (cleanWord.isEmpty()) return
    if (cleanWord.all { it.code <= 0x7F }) return
    if (!isValidCleanWord(cleanWord)) return
    val cpCount = cleanWord.codePointCount(0, cleanWord.length)
    if (cpCount <= 0 || cpCount > AndroidUserDict.MAX_LEARNED_CODEPOINTS) return

    val normPy = pyClean.lowercase(Locale.ROOT).replace(AndroidUserDict.NON_LOWER_ALPHA_REGEX, "")
    if (normPy.isEmpty()) return

    synchronized(dbLock) {
        if (closed) return
    }

    val now = System.currentTimeMillis()
    if (!mirrorsPreloaded) {
        preInitDeletedUserWords.remove(cleanWord)
    }
    userWordsCache
        .computeIfAbsent(normPy) { ConcurrentHashMap() }
        .compute(cleanWord) { _, existing ->
            ((existing?.first ?: 0L) + 1L) to max(now, existing?.second ?: 0L)
        }

    if (!isOnMainThread()) {
        persistCommitToSqlite(normPy, cleanWord, 1L, now)
        return
    }

    val key = normPy to cleanWord
    synchronized(pendingLock) {
        if (pendingCommits.size >= AndroidUserDict.MAX_PENDING_ENTRIES && !pendingCommits.containsKey(key)) {
            val eldestKey = pendingCommits.keys.firstOrNull()
            if (eldestKey != null) pendingCommits.remove(eldestKey)
        }
        val prev = pendingCommits[key]
        pendingCommits[key] = AndroidUserDict.PendingWordDelta(
            deltaHits = (prev?.deltaHits ?: 0L) + 1L,
            updatedAt = max(now, prev?.updatedAt ?: 0L)
        )
    }

    runCatching {
        writeExecutor.execute {
            val deltaToFlush: AndroidUserDict.PendingWordDelta = synchronized(pendingLock) {
                pendingCommits.remove(key)
            } ?: return@execute

            val ok = persistCommitToSqlite(
                normPy = normPy,
                cleanWord = cleanWord,
                deltaHits = deltaToFlush.deltaHits,
                updatedAt = deltaToFlush.updatedAt,
                allowFlushWhileClosing = true
            )
            if (!ok) {
                var isStillOpen = false
                synchronized(dbLock) { isStillOpen = !closed }
                if (isStillOpen) {
                    synchronized(pendingLock) {
                        val newer = pendingCommits[key]
                        if (newer != null) {
                            pendingCommits[key] = AndroidUserDict.PendingWordDelta(
                                deltaHits = newer.deltaHits + deltaToFlush.deltaHits,
                                updatedAt = max(newer.updatedAt, deltaToFlush.updatedAt)
                            )
                        } else if (pendingCommits.size < AndroidUserDict.MAX_PENDING_ENTRIES) {
                            pendingCommits[key] = deltaToFlush
                        }
                    }
                }
            }
        }
    }
}

fun AndroidUserDict.deleteWord(pyClean: String?, word: String): Boolean {
    val cleanWord = word.trim()
    if (cleanWord.isEmpty()) return false
    val normPy = pyClean?.lowercase(Locale.ROOT)?.replace(AndroidUserDict.NON_LOWER_ALPHA_REGEX, "").orEmpty()

    if (!mirrorsPreloaded) {
        preInitDeletedUserWords.add(cleanWord)
    }

    var removedPending = false
    synchronized(pendingLock) {
        val iter = pendingCommits.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key.second == cleanWord) {
                iter.remove()
                removedPending = true
            }
        }
    }

    var removedCache = false
    if (normPy.isNotEmpty()) {
        userWordsCache[normPy]?.let { map ->
            if (map.remove(cleanWord) != null) removedCache = true
            if (map.isEmpty()) userWordsCache.remove(normPy, map)
        }
    }
    for ((pyKey, map) in userWordsCache) {
        if (map.remove(cleanWord) != null) {
            removedCache = true
            if (map.isEmpty()) userWordsCache.remove(pyKey, map)
        }
    }

    if (isOnMainThread()) {
        // Never execute SQLite writes or Thread.sleep retry loops on the Main thread.
        runDbWriteAsync { sqlite ->
            if (normPy.isNotEmpty()) {
                sqlite.delete("user_words", "py = ? AND word = ?", arrayOf(normPy, cleanWord))
            }
            sqlite.delete("user_words", "word = ?", arrayOf(cleanWord))
        }
        return removedPending || removedCache || hasUserWordsTable
    }

    val existsOnDisk = runCatching {
        sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L
    }.getOrDefault(false)
    if (!existsOnDisk && db == null) {
        return removedPending || removedCache
    }

    val sqlite = acquireDatabase(forWrite = true) ?: return removedPending || removedCache
    return try {
        val dbDeleted = runCatching {
            runWithWriteRetry {
                synchronized(AndroidUserDict.PROCESS_WRITE_LOCK) {
                    var deleted = 0
                    if (normPy.isNotEmpty()) {
                        deleted += sqlite.delete(
                            "user_words",
                            "py = ? AND word = ?",
                            arrayOf(normPy, cleanWord)
                        )
                    }
                    deleted += sqlite.delete(
                        "user_words",
                        "word = ?",
                        arrayOf(cleanWord)
                    )
                    deleted > 0
                }
            }
        }.getOrDefault(false)
        dbDeleted || removedPending || removedCache
    } finally {
        runCatching { sqlite.releaseReference() }
    }
}

fun AndroidUserDict.querySync(expanded: ExpandedInput, limit: Int = 24): List<RichCandidate> {
    if (expanded.syllables.isEmpty() || expanded.auxFilter != null || limit <= 0) {
        return emptyList()
    }
    val fullKey = expanded.cleanPinyin.lowercase(Locale.ROOT).replace(AndroidUserDict.NON_LOWER_ALPHA_REGEX, "")
    if (fullKey.isEmpty()) return emptyList()

    val totalSyls = expanded.syllables.size
    val twoKey = if (totalSyls >= 3) {
        expanded.syllables
            .take(2)
            .joinToString("")
            .lowercase(Locale.ROOT)
            .replace(AndroidUserDict.NON_LOWER_ALPHA_REGEX, "")
    } else {
        ""
    }

    val pendingExact = ArrayList<Triple<String, Long, Long>>()
    val pendingTwoPrefix = ArrayList<Triple<String, Long, Long>>()
    synchronized(pendingLock) {
        if (pendingCommits.isNotEmpty()) {
            for ((k, v) in pendingCommits) {
                if (k.first == fullKey) {
                    pendingExact.add(Triple(k.second, v.deltaHits, v.updatedAt))
                } else if (twoKey.isNotEmpty() && twoKey != fullKey && k.first == twoKey) {
                    pendingTwoPrefix.add(Triple(k.second, v.deltaHits, v.updatedAt))
                }
            }
        }
    }

    val results = ArrayList<RichCandidate>(limit + 4)
    val seenWords = HashSet<String>()

    val needDbForUserWords = !mirrorsPreloaded || userWordsCacheTruncated
    val needDb = needDbForUserWords || hasExternalWordsTable
    val sqlite = if (needDb) acquireDatabase(forWrite = false) else null
    try {
        // 1. Exact full-key learned user dictionary match (zero Main-thread SQLite when preloaded)
        val exactMerged = LinkedHashMap<String, Pair<Long, Long>>()
        userWordsCache[fullKey]?.forEach { (w, stats) ->
            if (!isBlocked(w)) {
                exactMerged[w] = stats
            }
        }
        if (needDbForUserWords) {
            for ((w, dHits, uAt) in pendingExact) {
                if (isBlocked(w)) continue
                val prev = exactMerged[w]
                exactMerged[w] = if (prev != null) {
                    max(prev.first, dHits) to max(prev.second, uAt)
                } else {
                    dHits to uAt
                }
            }
            if (sqlite != null && hasUserWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, hits, updated_at FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT ?",
                        arrayOf(fullKey, max(limit * 2, 16).toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            if (isBlocked(w)) continue
                            val hits = c.getLong(1).coerceAtLeast(0L)
                            val updatedAt = c.getLong(2)
                            val existing = exactMerged[w]
                            exactMerged[w] = if (existing != null) {
                                max(existing.first, hits) to max(existing.second, updatedAt)
                            } else {
                                hits to updatedAt
                            }
                        }
                    }
                }
            }
        }
        val nowMs = System.currentTimeMillis()
        if (exactMerged.isNotEmpty()) {
            val sortedExact = exactMerged.entries.sortedWith(
                compareByDescending<Map.Entry<String, Pair<Long, Long>>> {
                    computeDecayedRecencyWeight(it.value.first, it.value.second, nowMs)
                }
                    .thenByDescending { it.value.second }
            )
            var rank = 0
            for ((w, stats) in sortedExact) {
                if (seenWords.add(w)) {
                    val decayed = computeDecayedRecencyWeight(stats.first, stats.second, nowMs)
                    val baseScore = if (decayed < 0.65) {
                        // Deeply stale 1-hit typos gracefully decay below top base_words (~202)
                        192.0 + decayed * 12.0
                    } else {
                        204.0 + min(16.0, ln(decayed + 1.0) * 5.2)
                    }
                    val score = baseScore - rank * 2.0
                    results.add(
                        RichCandidate(
                            id = "ud_exact_${rank}_$w",
                            text = w,
                            score = score,
                            source = "user_dict",
                            consumedSyllables = totalSyls
                        )
                    )
                    rank++
                    if (rank >= limit) break
                }
            }
        }

        // 2. External imported dictionary exact pinyin match (including single-syllable multi-char shortcuts!)
        if (sqlite != null && hasExternalWordsTable) {
            val extCap = min(limit, 16)
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT ?",
                    arrayOf(fullKey, max(extCap * 2, 24).toString())
                ).use { c ->
                    var rank = 0
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (isBlocked(w)) continue
                        if (seenWords.add(w)) {
                            results.add(
                                RichCandidate(
                                    id = "ext_${rank}_$w",
                                    text = w,
                                    score = 198.0 - rank * 1.0,
                                    source = "external_dict",
                                    consumedSyllables = totalSyls
                                )
                            )
                            rank++
                            if (rank >= extCap) break
                        }
                    }
                }
            }
        }

        // 3. 2-syllable prefix match when composing 3+ syllables
        if (totalSyls >= 3 && twoKey.isNotEmpty() && twoKey != fullKey) {
            val prefixMerged = LinkedHashMap<String, Pair<Long, Long>>()
            userWordsCache[twoKey]?.forEach { (w, stats) ->
                if (!isBlocked(w)) {
                    prefixMerged[w] = stats
                }
            }
            if (needDbForUserWords) {
                for ((w, dHits, uAt) in pendingTwoPrefix) {
                    if (isBlocked(w)) continue
                    val prev = prefixMerged[w]
                    prefixMerged[w] = if (prev != null) {
                        max(prev.first, dHits) to max(prev.second, uAt)
                    } else {
                        dHits to uAt
                    }
                }
                if (sqlite != null && hasUserWordsTable) {
                    runCatching {
                        sqlite.rawQuery(
                            "SELECT word, hits, updated_at FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT 12",
                            arrayOf(twoKey)
                        ).use { c ->
                            while (c.moveToNext()) {
                                val w = c.getString(0) ?: continue
                                if (isBlocked(w)) continue
                                val hits = c.getLong(1).coerceAtLeast(0L)
                                val updatedAt = c.getLong(2)
                                val existing = prefixMerged[w]
                                prefixMerged[w] = if (existing != null) {
                                    max(existing.first, hits) to max(existing.second, updatedAt)
                                } else {
                                    hits to updatedAt
                                }
                            }
                        }
                    }
                }
            }
            if (prefixMerged.isNotEmpty()) {
                val sortedPrefix = prefixMerged.entries.sortedWith(
                    compareByDescending<Map.Entry<String, Pair<Long, Long>>> {
                        computeDecayedRecencyWeight(it.value.first, it.value.second, nowMs)
                    }
                        .thenByDescending { it.value.second }
                )
                var rank = 0
                for ((w, stats) in sortedPrefix) {
                    if (w.codePointCount(0, w.length) != 2) continue
                    if (seenWords.add(w)) {
                        val decayed = computeDecayedRecencyWeight(stats.first, stats.second, nowMs)
                        val score = 170.0 + min(10.0, ln(decayed + 1.0) * 3.0) - rank * 1.2
                        results.add(
                            RichCandidate(
                                id = "ud_prefix_${rank}_$w",
                                text = w,
                                score = score,
                                source = "user_dict_prefix",
                                consumedSyllables = 2
                            )
                        )
                        rank++
                        if (rank >= 6) break
                    }
                }
            }
        }
    } finally {
        if (sqlite != null) {
            runCatching { sqlite.releaseReference() }
        }
    }

    if (results.isEmpty()) return emptyList()
    results.sortByDescending { it.score }
    return if (results.size > limit) results.subList(0, limit).toList() else results
}

/**
 * Fast sub-span lookup used by `AndroidPhaseZeroLexicon.composeSentencesDag` so learned
 * user words (`user_words`) and imported dictionaries (`external_words`) immediately
 * participate inside multi-word sentence composition (e.g. `wo zhao dao le li man cai xiang`).
 */
fun AndroidUserDict.querySpanWords(pyClean: String, expectedChars: Int, limit: Int = 4): List<Pair<String, Long>> {
    if (pyClean.isEmpty() || expectedChars <= 0 || limit <= 0) return emptyList()
    val normPy = pyClean.lowercase(Locale.ROOT).replace(AndroidUserDict.NON_LOWER_ALPHA_REGEX, "")
    if (normPy.isEmpty()) return emptyList()

    val nowMs = System.currentTimeMillis()
    val merged = LinkedHashMap<String, Double>()
    userWordsCache[normPy]?.forEach { (w, stats) ->
        if (w.codePointCount(0, w.length) == expectedChars && !isBlocked(w)) {
            val decayed = computeDecayedRecencyWeight(stats.first.coerceAtLeast(1L), stats.second, nowMs)
            merged[w] = max(merged[w] ?: 0.0, decayed)
        }
    }

    val needDbForUserWords = !mirrorsPreloaded || userWordsCacheTruncated
    if (needDbForUserWords) {
        synchronized(pendingLock) {
            if (pendingCommits.isNotEmpty()) {
                for ((k, v) in pendingCommits) {
                    if (k.first == normPy && k.second.codePointCount(0, k.second.length) == expectedChars && !isBlocked(k.second)) {
                        val decayed = computeDecayedRecencyWeight(v.deltaHits.coerceAtLeast(1L), v.updatedAt, nowMs)
                        merged[k.second] = max(merged[k.second] ?: 0.0, decayed)
                    }
                }
            }
        }
    }

    val needDb = needDbForUserWords || (hasExternalWordsTable && merged.size < limit)
    val sqlite = if (needDb) acquireDatabase(forWrite = false) else null
    try {
        if (needDbForUserWords && sqlite != null && hasUserWordsTable) {
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, hits, updated_at FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT ?",
                    arrayOf(normPy, (limit * 2).toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (w.codePointCount(0, w.length) != expectedChars || isBlocked(w)) continue
                        val hits = c.getLong(1).coerceAtLeast(1L)
                        val updatedAt = c.getLong(2)
                        val decayed = computeDecayedRecencyWeight(hits, updatedAt, nowMs)
                        merged[w] = max(merged[w] ?: 0.0, decayed)
                    }
                }
            }
        }
        if (sqlite != null && hasExternalWordsTable && merged.size < limit) {
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT ?",
                    arrayOf(normPy, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (w.codePointCount(0, w.length) != expectedChars || isBlocked(w)) continue
                        if (!merged.containsKey(w)) {
                            merged[w] = 1.0
                        }
                    }
                }
            }
        }
    } finally {
        if (sqlite != null) {
            runCatching { sqlite.releaseReference() }
        }
    }

    if (merged.isEmpty()) return emptyList()
    return merged.entries
        .sortedByDescending { it.value }
        .take(limit)
        .map { it.key to it.value.roundToLong().coerceAtLeast(1L) }
}
