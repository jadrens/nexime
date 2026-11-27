package dev.nexime.ime

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteTableLockedException
import android.os.Build
import android.os.Looper
import android.os.Process
import android.text.Html
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

data class ClipboardClipItem(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val pinned: Boolean = false
)

/**
 * Persistent SQLite user dictionary (`user_dict.sqlite`) + external imported dictionary table
 * (`external_words`) for Nexime Android.
 *
 * Runs in WAL mode (`ENABLE_WRITE_AHEAD_LOGGING`) with read-reference counting, schema-existence
 * pre-checks (skipping write-locking DDL on existing databases), Main-thread write offloading,
 * and bounded lock-contention retries so synchronous `< 0.5ms` candidate lookups never contend
 * with commits or background dictionary imports.
 */
class AndroidUserDict(private val sqliteFile: File) : Closeable {

    private data class PendingWordDelta(
        val deltaHits: Long,
        val updatedAt: Long
    )

    private val dbLock = Any()
    private val pendingLock = Any()
    private var db: SQLiteDatabase? = null
    private var closed: Boolean = false
    private var schemaInitialized: Boolean = false

    @Volatile
    private var hasUserWordsTable: Boolean = false

    @Volatile
    private var hasExternalWordsTable: Boolean = false

    private val pendingCommits = LinkedHashMap<Pair<String, String>, PendingWordDelta>()

    private val writeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-userdict-writer").apply { isDaemon = true }
    }

    companion object {
        private val NON_LOWER_ALPHA_REGEX = Regex("[^a-z]")
        private const val MAX_LEARNED_CODEPOINTS = 16
        private const val MAX_PENDING_ENTRIES = 128
        private val PROCESS_WRITE_LOCK = Any()
        private val WRITE_RETRY_DELAYS_MS = longArrayOf(20L, 50L, 110L)

        private const val CREATE_USER_WORDS_WITHOUT_ROWID = """
            CREATE TABLE IF NOT EXISTS user_words (
                py TEXT NOT NULL,
                word TEXT NOT NULL,
                hits INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (py, word)
            ) WITHOUT ROWID;
        """

        private const val CREATE_USER_WORDS_FALLBACK = """
            CREATE TABLE IF NOT EXISTS user_words (
                py TEXT NOT NULL,
                word TEXT NOT NULL,
                hits INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (py, word)
            );
        """

        private const val CREATE_IDX_USER_WORDS_PY =
            "CREATE INDEX IF NOT EXISTS idx_user_words_py ON user_words (py, hits DESC, updated_at DESC);"

        private const val CREATE_EXTERNAL_WORDS_WITHOUT_ROWID = """
            CREATE TABLE IF NOT EXISTS external_words (
                kind TEXT NOT NULL,
                code TEXT NOT NULL,
                word TEXT NOT NULL,
                weight INTEGER NOT NULL,
                source_name TEXT NOT NULL,
                PRIMARY KEY (kind, code, word)
            ) WITHOUT ROWID;
        """

        private const val CREATE_EXTERNAL_WORDS_FALLBACK = """
            CREATE TABLE IF NOT EXISTS external_words (
                kind TEXT NOT NULL,
                code TEXT NOT NULL,
                word TEXT NOT NULL,
                weight INTEGER NOT NULL,
                source_name TEXT NOT NULL,
                PRIMARY KEY (kind, code, word)
            );
        """

        private const val CREATE_IDX_EXTERNAL_WORDS_LOOKUP =
            "CREATE INDEX IF NOT EXISTS idx_external_words_lookup ON external_words (kind, code, weight DESC);"
    }

    init {
        // Lazily inspect existing database if already present on disk without forcing write-locking DDL.
        runCatching {
            if (sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L) {
                acquireDatabase(forWrite = false)?.let { opened ->
                    runCatching { opened.releaseReference() }
                }
            }
        }
    }

    private fun isValidCleanWord(word: String): Boolean {
        var i = 0
        while (i < word.length) {
            val ch = word[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= word.length || !Character.isLowSurrogate(word[i + 1])) return false
                i += 2
                continue
            }
            if (Character.isLowSurrogate(ch)) return false
            if (ch.code < 0x20 || ch.code == 0xFFFD) return false
            i++
        }
        return true
    }

    private fun openDatabaseWithWal(forWrite: Boolean): SQLiteDatabase? {
        if (forWrite) {
            runCatching { sqliteFile.parentFile?.mkdirs() }
        } else {
            val existsNonEmpty = runCatching {
                sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L
            }.getOrDefault(false)
            if (!existsNonEmpty) return null
        }

        val rwOpened = runCatching {
            val builder = SQLiteDatabase.OpenParams.Builder()
            val flags = if (forWrite) {
                SQLiteDatabase.CREATE_IF_NECESSARY or
                    SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or
                    SQLiteDatabase.NO_LOCALIZED_COLLATORS
            } else {
                SQLiteDatabase.OPEN_READWRITE or
                    SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or
                    SQLiteDatabase.NO_LOCALIZED_COLLATORS
            }
            builder.addOpenFlags(flags)
            val params = builder.build()
            if (params != null) {
                SQLiteDatabase.openDatabase(sqliteFile, params)
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            if (forWrite) {
                SQLiteDatabase.openOrCreateDatabase(sqliteFile, null)?.also { fallbackDb ->
                    runCatching { fallbackDb.enableWriteAheadLogging() }
                }
            } else {
                SQLiteDatabase.openDatabase(
                    sqliteFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )?.also { fallbackDb ->
                    runCatching { fallbackDb.enableWriteAheadLogging() }
                }
            }
        }.getOrNull()

        if (rwOpened != null) return rwOpened
        if (forWrite) return null

        // Read-only fallback (e.g. Direct Boot or restricted file mode while reading)
        return runCatching {
            SQLiteDatabase.openDatabase(
                sqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
        }.getOrNull()
    }

    private fun refreshCatalogFlags(sqlite: SQLiteDatabase): Int {
        var foundUser = false
        var foundExt = false
        var foundObjects = 0
        runCatching {
            sqlite.rawQuery(
                """
                SELECT type, name FROM sqlite_master
                WHERE name IN ('user_words', 'external_words', 'idx_user_words_py', 'idx_external_words_lookup')
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val type = c.getString(0).orEmpty()
                    val name = c.getString(1).orEmpty()
                    if (type == "table" && name == "user_words") {
                        foundUser = true
                        foundObjects++
                    } else if (type == "table" && name == "external_words") {
                        foundExt = true
                        foundObjects++
                    } else if (type == "index" && (name == "idx_user_words_py" || name == "idx_external_words_lookup")) {
                        foundObjects++
                    }
                }
            }
        }
        hasUserWordsTable = foundUser
        hasExternalWordsTable = foundExt
        if (foundObjects >= 4) {
            schemaInitialized = true
        }
        return foundObjects
    }

    private fun ensureSchemaWritable(sqlite: SQLiteDatabase) {
        if (schemaInitialized && hasUserWordsTable && hasExternalWordsTable) return
        val existingCount = refreshCatalogFlags(sqlite)
        if (existingCount >= 4 && hasUserWordsTable && hasExternalWordsTable) {
            schemaInitialized = true
            return
        }
        runWithWriteRetry {
            synchronized(PROCESS_WRITE_LOCK) {
                runCatching {
                    sqlite.execSQL(CREATE_USER_WORDS_WITHOUT_ROWID.trimIndent())
                }.onFailure {
                    sqlite.execSQL(CREATE_USER_WORDS_FALLBACK.trimIndent())
                }
                sqlite.execSQL(CREATE_IDX_USER_WORDS_PY)

                runCatching {
                    sqlite.execSQL(CREATE_EXTERNAL_WORDS_WITHOUT_ROWID.trimIndent())
                }.onFailure {
                    sqlite.execSQL(CREATE_EXTERNAL_WORDS_FALLBACK.trimIndent())
                }
                sqlite.execSQL(CREATE_IDX_EXTERNAL_WORDS_LOOKUP)
            }
        }
        hasUserWordsTable = true
        hasExternalWordsTable = true
        schemaInitialized = true
    }

    private fun configureConnectionPragmas(sqlite: SQLiteDatabase) {
        runCatching {
            sqlite.rawQuery("PRAGMA busy_timeout=5000;", null).use { it.moveToFirst() }
        }
        if (!sqlite.isReadOnly) {
            runCatching {
                sqlite.rawQuery("PRAGMA synchronous=NORMAL;", null).use { it.moveToFirst() }
            }
        }
    }

    /**
     * Returns an open `SQLiteDatabase` with an acquired `SQLiteClosable` reference so callers can
     * execute queries outside `dbLock` without racing against `close()`. Caller MUST call
     * `releaseReference()` in a `finally` block.
     */
    private fun acquireDatabase(forWrite: Boolean): SQLiteDatabase? {
        synchronized(dbLock) {
            if (closed) return null

            db?.let { existing ->
                if (!existing.isOpen || (forWrite && existing.isReadOnly)) {
                    runCatching { existing.close() }
                    db = null
                    schemaInitialized = false
                }
            }

            var current = db
            if (current == null) {
                val opened = try {
                    openDatabaseWithWal(forWrite)
                } catch (_: SQLiteException) {
                    null
                } catch (_: SecurityException) {
                    null
                } catch (_: Throwable) {
                    null
                } ?: return null

                try {
                    configureConnectionPragmas(opened)
                    if (forWrite) {
                        ensureSchemaWritable(opened)
                    } else {
                        refreshCatalogFlags(opened)
                    }
                    db = opened
                    current = opened
                } catch (_: Throwable) {
                    runCatching { opened.close() }
                    return null
                }
            } else {
                try {
                    if (forWrite) {
                        ensureSchemaWritable(current)
                    } else if (!hasUserWordsTable || !hasExternalWordsTable) {
                        refreshCatalogFlags(current)
                    }
                } catch (_: Throwable) {
                    return null
                }
            }

            return try {
                current.acquireReference()
                current
            } catch (_: Throwable) {
                runCatching { current.close() }
                if (db === current) {
                    db = null
                    schemaInitialized = false
                }
                null
            }
        }
    }

    private inline fun <T> runWithWriteRetry(block: () -> T): T {
        var lastError: Throwable? = null
        for (attempt in 0..WRITE_RETRY_DELAYS_MS.size) {
            try {
                return block()
            } catch (locked: SQLiteDatabaseLockedException) {
                lastError = locked
            } catch (tableLocked: SQLiteTableLockedException) {
                lastError = tableLocked
            } catch (sqlErr: SQLiteException) {
                val msg = sqlErr.message.orEmpty()
                if (msg.contains("locked", ignoreCase = true) || msg.contains("busy", ignoreCase = true)) {
                    lastError = sqlErr
                } else {
                    throw sqlErr
                }
            }
            if (attempt < WRITE_RETRY_DELAYS_MS.size) {
                try {
                    Thread.sleep(WRITE_RETRY_DELAYS_MS[attempt])
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        throw (lastError ?: SQLiteException("SQLite write retry exhausted"))
    }

    private fun isOnMainThread(): Boolean {
        return runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        }.getOrDefault(false)
    }

    private fun persistCommitToSqlite(normPy: String, cleanWord: String, deltaHits: Long, updatedAt: Long): Boolean {
        if (deltaHits <= 0L) return true
        val sqlite = acquireDatabase(forWrite = true) ?: return false
        return try {
            runCatching {
                runWithWriteRetry {
                    synchronized(PROCESS_WRITE_LOCK) {
                        sqlite.execSQL(
                            """
                            INSERT OR REPLACE INTO user_words (py, word, hits, updated_at)
                            VALUES (?, ?, COALESCE((SELECT hits FROM user_words WHERE py = ? AND word = ?), 0) + ?, ?)
                            """.trimIndent(),
                            arrayOf<Any>(normPy, cleanWord, normPy, cleanWord, deltaHits, updatedAt)
                        )
                    }
                }
                true
            }.getOrDefault(false)
        } finally {
            runCatching { sqlite.releaseReference() }
        }
    }

    fun recordCommit(pyClean: String, word: String) {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return
        if (cleanWord.all { it.code <= 0x7F }) return
        if (!isValidCleanWord(cleanWord)) return
        val cpCount = cleanWord.codePointCount(0, cleanWord.length)
        if (cpCount <= 0 || cpCount > MAX_LEARNED_CODEPOINTS) return

        val normPy = pyClean.lowercase(Locale.ROOT).replace(NON_LOWER_ALPHA_REGEX, "")
        if (normPy.isEmpty()) return

        synchronized(dbLock) {
            if (closed) return
        }

        val now = System.currentTimeMillis()
        if (!isOnMainThread()) {
            persistCommitToSqlite(normPy, cleanWord, 1L, now)
            return
        }

        val key = normPy to cleanWord
        synchronized(pendingLock) {
            if (pendingCommits.size >= MAX_PENDING_ENTRIES && !pendingCommits.containsKey(key)) {
                val eldestKey = pendingCommits.keys.firstOrNull()
                if (eldestKey != null) pendingCommits.remove(eldestKey)
            }
            val prev = pendingCommits[key]
            pendingCommits[key] = PendingWordDelta(
                deltaHits = (prev?.deltaHits ?: 0L) + 1L,
                updatedAt = max(now, prev?.updatedAt ?: 0L)
            )
        }

        val scheduled = runCatching {
            writeExecutor.execute {
                val deltaToFlush: PendingWordDelta = synchronized(pendingLock) {
                    pendingCommits.remove(key)
                } ?: return@execute

                val ok = persistCommitToSqlite(normPy, cleanWord, deltaToFlush.deltaHits, deltaToFlush.updatedAt)
                if (!ok) {
                    var isStillOpen = false
                    synchronized(dbLock) { isStillOpen = !closed }
                    if (isStillOpen) {
                        synchronized(pendingLock) {
                            val newer = pendingCommits[key]
                            if (newer != null) {
                                pendingCommits[key] = PendingWordDelta(
                                    deltaHits = newer.deltaHits + deltaToFlush.deltaHits,
                                    updatedAt = max(newer.updatedAt, deltaToFlush.updatedAt)
                                )
                            } else if (pendingCommits.size < MAX_PENDING_ENTRIES) {
                                pendingCommits[key] = deltaToFlush
                            }
                        }
                    }
                }
            }
            true
        }.getOrDefault(false)

        if (!scheduled) {
            val fallbackDelta = synchronized(pendingLock) { pendingCommits.remove(key) }
            if (fallbackDelta != null) {
                persistCommitToSqlite(normPy, cleanWord, fallbackDelta.deltaHits, fallbackDelta.updatedAt)
            }
        }
    }

    fun deleteWord(pyClean: String?, word: String): Boolean {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return false
        val normPy = pyClean?.lowercase(Locale.ROOT)?.replace(NON_LOWER_ALPHA_REGEX, "").orEmpty()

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

        val existsOnDisk = runCatching {
            sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L
        }.getOrDefault(false)
        if (!existsOnDisk && db == null) {
            return removedPending
        }

        val sqlite = acquireDatabase(forWrite = true) ?: return removedPending
        return try {
            val dbDeleted = runCatching {
                runWithWriteRetry {
                    synchronized(PROCESS_WRITE_LOCK) {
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
            dbDeleted || removedPending
        } finally {
            runCatching { sqlite.releaseReference() }
        }
    }

    fun querySync(expanded: ExpandedInput, limit: Int = 8): List<RichCandidate> {
        if (expanded.syllables.isEmpty() || expanded.auxFilter != null || limit <= 0) {
            return emptyList()
        }
        val fullKey = expanded.cleanPinyin.lowercase(Locale.ROOT).replace(NON_LOWER_ALPHA_REGEX, "")
        if (fullKey.isEmpty()) return emptyList()

        val totalSyls = expanded.syllables.size
        val twoKey = if (totalSyls >= 3) {
            expanded.syllables
                .take(2)
                .joinToString("")
                .lowercase(Locale.ROOT)
                .replace(NON_LOWER_ALPHA_REGEX, "")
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

        val sqlite = acquireDatabase(forWrite = false)
        try {
            // 1. Exact full-key learned user dictionary match (merged with any in-flight pending commits)
            val exactMerged = LinkedHashMap<String, Pair<Long, Long>>()
            for ((w, dHits, uAt) in pendingExact) {
                exactMerged[w] = dHits to uAt
            }
            if (sqlite != null && hasUserWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, hits, updated_at FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT ?",
                        arrayOf(fullKey, max(limit * 2, 16).toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            val hits = c.getLong(1).coerceAtLeast(0L)
                            val updatedAt = c.getLong(2)
                            val pending = exactMerged[w]
                            exactMerged[w] = if (pending != null) {
                                (hits + pending.first) to max(updatedAt, pending.second)
                            } else {
                                hits to updatedAt
                            }
                        }
                    }
                }
            }
            if (exactMerged.isNotEmpty()) {
                val sortedExact = exactMerged.entries.sortedWith(
                    compareByDescending<Map.Entry<String, Pair<Long, Long>>> { it.value.first }
                        .thenByDescending { it.value.second }
                )
                var rank = 0
                for ((w, stats) in sortedExact) {
                    if (totalSyls == 1 && w.codePointCount(0, w.length) > 1) continue
                    if (seenWords.add(w)) {
                        val hits = stats.first.coerceAtLeast(0L)
                        val score = 208.0 + min(12.0, ln(hits + 1.0) * 4.5) - rank * 2.0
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

            // 2. External imported dictionary exact pinyin match
            if (sqlite != null && hasExternalWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, weight FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT 12",
                        arrayOf(fullKey)
                    ).use { c ->
                        var rank = 0
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            if (totalSyls == 1 && w.codePointCount(0, w.length) > 1) continue
                            if (seenWords.add(w)) {
                                results.add(
                                    RichCandidate(
                                        id = "ext_${rank}_$w",
                                        text = w,
                                        score = 198.0 - rank * 2.5,
                                        source = "external_dict",
                                        consumedSyllables = totalSyls
                                    )
                                )
                                rank++
                                if (rank >= 6) break
                            }
                        }
                    }
                }
            }

            // 3. 2-syllable prefix match when composing 3+ syllables
            if (totalSyls >= 3 && twoKey.isNotEmpty() && twoKey != fullKey) {
                val prefixMerged = LinkedHashMap<String, Pair<Long, Long>>()
                for ((w, dHits, uAt) in pendingTwoPrefix) {
                    prefixMerged[w] = dHits to uAt
                }
                if (sqlite != null && hasUserWordsTable) {
                    runCatching {
                        sqlite.rawQuery(
                            "SELECT word, hits, updated_at FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT 6",
                            arrayOf(twoKey)
                        ).use { c ->
                            while (c.moveToNext()) {
                                val w = c.getString(0) ?: continue
                                val hits = c.getLong(1).coerceAtLeast(0L)
                                val updatedAt = c.getLong(2)
                                val pending = prefixMerged[w]
                                prefixMerged[w] = if (pending != null) {
                                    (hits + pending.first) to max(updatedAt, pending.second)
                                } else {
                                    hits to updatedAt
                                }
                            }
                        }
                    }
                }
                if (prefixMerged.isNotEmpty()) {
                    val sortedPrefix = prefixMerged.entries.sortedWith(
                        compareByDescending<Map.Entry<String, Pair<Long, Long>>> { it.value.first }
                            .thenByDescending { it.value.second }
                    )
                    var rank = 0
                    for ((w, stats) in sortedPrefix) {
                        if (w.codePointCount(0, w.length) != 2) continue
                        if (seenWords.add(w)) {
                            val hits = stats.first.coerceAtLeast(0L)
                            val score = 172.0 + min(8.0, ln(hits + 1.0) * 2.5) - rank * 2.0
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
                            if (rank >= 2) break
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
    fun querySpanWords(pyClean: String, expectedChars: Int, limit: Int = 4): List<Pair<String, Long>> {
        if (pyClean.isEmpty() || expectedChars <= 0 || limit <= 0) return emptyList()
        val normPy = pyClean.lowercase(Locale.ROOT).replace(NON_LOWER_ALPHA_REGEX, "")
        if (normPy.isEmpty()) return emptyList()

        val merged = LinkedHashMap<String, Long>()
        synchronized(pendingLock) {
            if (pendingCommits.isNotEmpty()) {
                for ((k, v) in pendingCommits) {
                    if (k.first == normPy && k.second.codePointCount(0, k.second.length) == expectedChars) {
                        merged[k.second] = v.deltaHits.coerceAtLeast(1L)
                    }
                }
            }
        }

        val sqlite = acquireDatabase(forWrite = false)
        try {
            if (sqlite != null && hasUserWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, hits FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT ?",
                        arrayOf(normPy, (limit * 2).toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            if (w.codePointCount(0, w.length) != expectedChars) continue
                            val hits = c.getLong(1).coerceAtLeast(1L)
                            merged[w] = (merged[w] ?: 0L) + hits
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
                            if (w.codePointCount(0, w.length) != expectedChars) continue
                            if (!merged.containsKey(w)) {
                                merged[w] = 1L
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
            .map { it.key to it.value }
    }

    fun countWords(): Int {
        val pendingKeys: List<Pair<String, String>> = synchronized(pendingLock) {
            if (pendingCommits.isEmpty()) emptyList() else pendingCommits.keys.toList()
        }
        val sqlite = acquireDatabase(forWrite = false) ?: return pendingKeys.size
        return try {
            if (!hasUserWordsTable) {
                pendingKeys.size
            } else {
                val baseCount = runCatching {
                    sqlite.rawQuery("SELECT COUNT(*) FROM user_words", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
                }.getOrDefault(0)
                if (pendingKeys.isEmpty()) {
                    baseCount
                } else {
                    var unpersisted = 0
                    for ((py, word) in pendingKeys) {
                        val exists = runCatching {
                            sqlite.rawQuery(
                                "SELECT 1 FROM user_words WHERE py = ? AND word = ? LIMIT 1",
                                arrayOf(py, word)
                            ).use { it.moveToFirst() }
                        }.getOrDefault(false)
                        if (!exists) unpersisted++
                    }
                    baseCount + unpersisted
                }
            }
        } finally {
            runCatching { sqlite.releaseReference() }
        }
    }

    fun clearAll() {
        synchronized(pendingLock) {
            pendingCommits.clear()
        }
        val existsOnDisk = runCatching {
            sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L
        }.getOrDefault(false)
        if (!existsOnDisk && db == null) return

        val sqlite = acquireDatabase(forWrite = true) ?: return
        try {
            runCatching {
                runWithWriteRetry {
                    synchronized(PROCESS_WRITE_LOCK) {
                        sqlite.execSQL("DELETE FROM user_words")
                    }
                }
            }
        } finally {
            runCatching { sqlite.releaseReference() }
        }
    }

    override fun close() {
        val remainingPending: Map<Pair<String, String>, PendingWordDelta>
        synchronized(dbLock) {
            if (closed) return
            closed = true
        }
        runCatching {
            writeExecutor.shutdown()
            writeExecutor.awaitTermination(500L, TimeUnit.MILLISECONDS)
        }
        synchronized(pendingLock) {
            remainingPending = if (pendingCommits.isEmpty()) {
                emptyMap()
            } else {
                LinkedHashMap(pendingCommits).also { pendingCommits.clear() }
            }
        }
        val toClose: SQLiteDatabase?
        synchronized(dbLock) {
            toClose = db
            db = null
            schemaInitialized = false
            hasUserWordsTable = false
            hasExternalWordsTable = false
        }
        if (remainingPending.isNotEmpty() && toClose != null && toClose.isOpen && !toClose.isReadOnly) {
            runCatching {
                synchronized(PROCESS_WRITE_LOCK) {
                    for ((key, delta) in remainingPending) {
                        toClose.execSQL(
                            """
                            INSERT OR REPLACE INTO user_words (py, word, hits, updated_at)
                            VALUES (?, ?, COALESCE((SELECT hits FROM user_words WHERE py = ? AND word = ?), 0) + ?, ?)
                            """.trimIndent(),
                            arrayOf<Any>(key.first, key.second, key.first, key.second, delta.deltaHits, delta.updatedAt)
                        )
                    }
                }
            }
        }
        runCatching { toClose?.close() }
    }
}

/**
 * Persistent clipboard history & pinboard manager (`clipboard_history.json`) with
 * Android 13+ (`EXTRA_IS_SENSITIVE`) pre-read password suppression, MIME-type pre-filtering,
 * URI/Intent coercion blocking, system clip identity tracking, and ephemeral paste suggestions.
 */
class AndroidClipboardStore(
    context: Context,
    private val storageFile: File,
    private val onClipsChanged: ((List<ClipboardClipItem>, ClipboardClipItem?) -> Unit)? = null
) : Closeable {

    private val lock = Any()
    private val appContext: Context = context.applicationContext ?: context
    private val clipboardManager: ClipboardManager? = runCatching {
        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }.getOrNull()

    private val clips = ArrayList<ClipboardClipItem>()
    private val dismissedSuggestionIds = HashSet<String>()
    private val deletedTextsUntilNewCopy = HashSet<String>()
    private var lastObservedSystemClipKey: Pair<Long, String>? = null
    private var diskLoaded: Boolean = false
    private var closed: Boolean = false

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-clipboard-io").apply { isDaemon = true }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handlePrimaryClipChanged()
    }

    companion object {
        private const val MAX_TOTAL_CLIPS = 24
        private const val MAX_UNPINNED_CLIPS = 20
        private const val MAX_CLIP_LENGTH = 2000
        private const val MAX_HTML_EXTRACT_LENGTH = 32_768
        private const val DUPLICATE_EVENT_WINDOW_MS = 350L
        private const val FRESH_SYSTEM_CLIP_MAX_SKEW_MS = 60_000L
    }

    init {
        loadFromDiskIfNeeded()
        runCatching {
            clipboardManager?.addPrimaryClipChangedListener(clipListener)
        }
    }

    private fun loadFromDiskIfNeeded() {
        synchronized(lock) {
            if (diskLoaded || closed) return
        }
        val fileExists = runCatching {
            storageFile.exists() && storageFile.isFile
        }.getOrDefault(false)
        if (!fileExists) {
            // Confirm parent directory is accessible (post-Direct Boot) before marking loaded
            val storageAccessible = runCatching {
                val parent = storageFile.parentFile
                parent != null && (parent.exists() || parent.mkdirs())
            }.getOrDefault(false)
            if (storageAccessible) {
                synchronized(lock) { diskLoaded = true }
            }
            return
        }

        runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            var persistedLastSysKey: Pair<Long, String>? = null
            val arr: JSONArray? = if (raw.isBlank()) {
                JSONArray()
            } else if (raw.trimStart().startsWith("[")) {
                JSONArray(raw)
            } else {
                val rootObj = JSONObject(raw)
                val lastSysText = rootObj.optString("lastSysText", "")
                if (lastSysText.isNotEmpty()) {
                    persistedLastSysKey = rootObj.optLong("lastSysTs", -1L) to lastSysText
                }
                rootObj.optJSONArray("clips")
            }

            val loaded = ArrayList<ClipboardClipItem>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("text", "").trim()
                    if (text.isEmpty() || text.length > MAX_CLIP_LENGTH) continue
                    val id = obj.optString("id", "").ifEmpty { UUID.randomUUID().toString() }
                    val ts = obj.optLong("timestampMs", 0L)
                    val pinned = obj.optBoolean("pinned", false)
                    loaded.add(
                        ClipboardClipItem(
                            id = id,
                            text = text,
                            timestampMs = ts,
                            pinned = pinned
                        )
                    )
                }
            }

            synchronized(lock) {
                if (diskLoaded) return@runCatching
                val seenText = HashSet<String>()
                // Preserve any clips captured in-memory prior to Direct-Boot unlock ahead of disk entries
                val merged = ArrayList<ClipboardClipItem>(clips.size + loaded.size)
                for (item in clips) {
                    if (seenText.add(item.text)) {
                        merged.add(item)
                    }
                }
                for (item in loaded) {
                    if (seenText.add(item.text)) {
                        merged.add(item)
                    }
                }
                clips.clear()
                clips.addAll(merged)
                if (lastObservedSystemClipKey == null && persistedLastSysKey != null) {
                    lastObservedSystemClipKey = persistedLastSysKey
                }
                normalizeAndEvictLocked()
                diskLoaded = true
            }
        }
    }

    private fun normalizeAndEvictLocked() {
        val pinnedItems = clips.filter { it.pinned }.sortedByDescending { it.timestampMs }
        val unpinnedCap = min(MAX_UNPINNED_CLIPS, max(0, MAX_TOTAL_CLIPS - pinnedItems.size))
        val unpinnedItems = clips
            .filter { !it.pinned }
            .sortedByDescending { it.timestampMs }
            .take(unpinnedCap)

        clips.clear()
        clips.addAll(pinnedItems)
        clips.addAll(unpinnedItems)

        val activeIds = clips.mapTo(HashSet(clips.size)) { it.id }
        dismissedSuggestionIds.retainAll(activeIds)
    }

    private fun getRecentSuggestionLocked(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 45_000L
    ): ClipboardClipItem? {
        val newest = clips.maxByOrNull { it.timestampMs } ?: return null
        if (newest.id in dismissedSuggestionIds) return null
        val age = nowMs - newest.timestampMs
        return if (age in 0L..maxAgeMs) newest else null
    }

    private fun persistAsync(
        snapshot: List<ClipboardClipItem>,
        observedSysKey: Pair<Long, String>?
    ) {
        synchronized(lock) {
            if (closed) return
        }
        runCatching {
            ioExecutor.execute {
                val parentDir = storageFile.parentFile ?: return@execute
                @Suppress("DEPRECATION")
                val tid = Thread.currentThread().id
                val tmpFile = File(
                    parentDir,
                    ".${storageFile.name}.${Process.myPid()}_${tid}.tmp"
                )
                try {
                    runCatching {
                        parentDir.mkdirs()
                        val arr = JSONArray()
                        for (item in snapshot) {
                            arr.put(
                                JSONObject().apply {
                                    put("id", item.id)
                                    put("text", item.text)
                                    put("timestampMs", item.timestampMs)
                                    put("pinned", item.pinned)
                                }
                            )
                        }
                        val root = JSONObject().apply {
                            put("version", 2)
                            put("clips", arr)
                            if (observedSysKey != null) {
                                put("lastSysTs", observedSysKey.first)
                                put("lastSysText", observedSysKey.second)
                            }
                        }
                        val jsonBytes = root.toString().toByteArray(Charsets.UTF_8)
                        FileOutputStream(tmpFile).use { fos ->
                            fos.write(jsonBytes)
                            fos.flush()
                            runCatching { fos.fd.sync() }
                        }
                        val moved = runCatching {
                            Files.move(
                                tmpFile.toPath(),
                                storageFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE
                            )
                            true
                        }.getOrElse {
                            runCatching {
                                Files.move(
                                    tmpFile.toPath(),
                                    storageFile.toPath(),
                                    StandardCopyOption.REPLACE_EXISTING
                                )
                                true
                            }.getOrElse {
                                tmpFile.renameTo(storageFile)
                            }
                        }
                        if (!moved) {
                            FileOutputStream(storageFile).use { fos ->
                                fos.write(jsonBytes)
                                fos.flush()
                                runCatching { fos.fd.sync() }
                            }
                        }
                    }
                } finally {
                    runCatching {
                        if (tmpFile.exists()) tmpFile.delete()
                    }
                }
            }
        }
    }

    private fun isDescriptionSensitive(description: ClipDescription?): Boolean {
        if (description == null) return false
        return runCatching {
            val extras = description.extras ?: return@runCatching false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
            }
        }.getOrDefault(false)
    }

    private fun hasSupportedTextMimeType(description: ClipDescription): Boolean {
        return runCatching {
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        }.getOrDefault(false)
    }

    private fun extractClipText(clip: ClipData): String? {
        val count = runCatching { clip.itemCount }.getOrDefault(0)
        if (count <= 0) return null

        val description = runCatching { clip.description }.getOrNull()
        if (isDescriptionSensitive(description)) return null

        for (i in 0 until count) {
            val item = runCatching { clip.getItemAt(i) }.getOrNull() ?: continue
            val directText = runCatching { item.text?.toString() }.getOrNull()
            val rawText = if (directText != null) {
                directText
            } else {
                // Only decode inline HTML text; NEVER invoke item.coerceToText(appContext) on URI/Intent items.
                val html = runCatching { item.htmlText }.getOrNull()
                if (!html.isNullOrBlank() && html.length <= MAX_HTML_EXTRACT_LENGTH) {
                    runCatching {
                        Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString()
                    }.getOrNull()
                } else {
                    null
                }
            } ?: continue

            if (rawText.length > MAX_CLIP_LENGTH * 4) {
                if (rawText.trim().isNotEmpty()) return null
                continue
            }

            val trimmed = rawText.trim()
            if (trimmed.isNotEmpty()) {
                return if (trimmed.length <= MAX_CLIP_LENGTH) trimmed else null
            }
        }
        return null
    }

    private fun capturePrimaryClip(fromExplicitSync: Boolean) {
        loadFromDiskIfNeeded()
        val cm = clipboardManager ?: return

        // 1. Pre-check hasPrimaryClip() + primaryClipDescription BEFORE getPrimaryClip() to avoid
        //    Android 12–15 / OEM OP_READ_CLIPBOARD privacy banners on empty, image/URI, or sensitive clips.
        val hasClip = try {
            cm.hasPrimaryClip()
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
        if (!hasClip) return

        val preDesc = try {
            cm.primaryClipDescription
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        } ?: return

        if (isDescriptionSensitive(preDesc)) return
        if (!hasSupportedTextMimeType(preDesc)) return

        val clip = try {
            cm.primaryClip
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        } ?: return

        val trimmed = extractClipText(clip) ?: return
        val sysTs = runCatching {
            val ts = clip.description?.timestamp ?: preDesc.timestamp
            if (ts > 0L) ts else -1L
        }.getOrDefault(-1L)

        val rawNow = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null

        synchronized(lock) {
            if (closed) return

            val prevSysKey = lastObservedSystemClipKey
            val currentSysKey = sysTs to trimmed

            if (fromExplicitSync) {
                if (prevSysKey != null) {
                    if (sysTs > 0L && prevSysKey.first > 0L) {
                        if (prevSysKey.first == sysTs && prevSysKey.second == trimmed) {
                            return
                        }
                        deletedTextsUntilNewCopy.remove(trimmed)
                    } else if (prevSysKey.second == trimmed || trimmed in deletedTextsUntilNewCopy) {
                        return
                    }
                } else {
                    if (trimmed in deletedTextsUntilNewCopy) {
                        lastObservedSystemClipKey = currentSysKey
                        return
                    }
                    val existingOnInit = clips.firstOrNull { it.text == trimmed }
                    if (existingOnInit != null &&
                        (sysTs <= 0L || sysTs <= existingOnInit.timestampMs + 1_000L)
                    ) {
                        lastObservedSystemClipKey = currentSysKey
                        return
                    }
                }
            } else {
                deletedTextsUntilNewCopy.remove(trimmed)
            }

            val newest = clips.maxByOrNull { it.timestampMs }
            val prevMax = newest?.timestampMs ?: 0L
            // Preserve genuine older system copy timestamps on initial sync so hours-old clipboard
            // contents do not falsely trigger the 45-second ephemeral paste suggestion bar.
            val candidateBaseTs = if (fromExplicitSync &&
                sysTs > 0L &&
                rawNow - sysTs > FRESH_SYSTEM_CLIP_MAX_SKEW_MS
            ) {
                sysTs
            } else {
                if (rawNow == prevMax) rawNow + 1L else rawNow
            }

            val existingIdx = clips.indexOfFirst { it.text == trimmed }
            if (existingIdx >= 0) {
                val existing = clips[existingIdx]
                if (!fromExplicitSync &&
                    rawNow - existing.timestampMs in 0..DUPLICATE_EVENT_WINDOW_MS &&
                    existing.id !in dismissedSuggestionIds
                ) {
                    lastObservedSystemClipKey = currentSysKey
                    return
                }
                clips.removeAt(existingIdx)
                dismissedSuggestionIds.remove(existing.id)
                clips.add(
                    0,
                    existing.copy(
                        timestampMs = max(candidateBaseTs, existing.timestampMs + 1L)
                    )
                )
            } else {
                clips.add(
                    0,
                    ClipboardClipItem(
                        id = UUID.randomUUID().toString(),
                        text = trimmed,
                        timestampMs = candidateBaseTs,
                        pinned = false
                    )
                )
            }

            lastObservedSystemClipKey = currentSysKey
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = rawNow)
            snapshotSysKey = lastObservedSystemClipKey
        }

        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    private fun handlePrimaryClipChanged() {
        capturePrimaryClip(fromExplicitSync = false)
    }

    /**
     * Explicitly synchronizes the current system primary clip once the IME window is active/shown
     * (`onWindowShown` / `onStartInputView`), working around Android 10+ (API 29–35) returning
     * `null` from `ClipboardManager.primaryClip` when `OnPrimaryClipChangedListener` fires in
     * the background.
     */
    fun syncSystemClipboardNow(): List<ClipboardClipItem> {
        loadFromDiskIfNeeded()
        capturePrimaryClip(fromExplicitSync = true)
        return getClips()
    }

    /**
     * Creates or promotes a manual pinned phrase/snippet at the top of pinned clips.
     */
    fun addPinnedClip(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CLIP_LENGTH) return false
        loadFromDiskIfNeeded()

        val rawNow = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null

        synchronized(lock) {
            if (closed) return false
            deletedTextsUntilNewCopy.remove(trimmed)
            val prevMax = clips.maxOfOrNull { it.timestampMs } ?: 0L
            val now = if (rawNow <= prevMax) prevMax + 1L else rawNow

            val existingIdx = clips.indexOfFirst { it.text == trimmed }
            val pinnedItem = if (existingIdx >= 0) {
                val existing = clips.removeAt(existingIdx)
                existing.copy(
                    timestampMs = now,
                    pinned = true
                )
            } else {
                ClipboardClipItem(
                    id = UUID.randomUUID().toString(),
                    text = trimmed,
                    timestampMs = now,
                    pinned = true
                )
            }
            clips.add(0, pinnedItem)
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = rawNow)
            snapshotSysKey = lastObservedSystemClipKey
        }

        val finalClips = snapshotClips ?: return false
        persistAsync(finalClips, snapshotSysKey)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
        return true
    }

    fun getClips(): List<ClipboardClipItem> {
        loadFromDiskIfNeeded()
        synchronized(lock) {
            return clips.toList()
        }
    }

    fun getRecentSuggestion(maxAgeMs: Long = 45_000L): ClipboardClipItem? {
        loadFromDiskIfNeeded()
        synchronized(lock) {
            return getRecentSuggestionLocked(nowMs = System.currentTimeMillis(), maxAgeMs = maxAgeMs)
        }
    }

    fun dismissSuggestion(id: String) {
        if (id.isEmpty()) return
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        synchronized(lock) {
            if (closed) return
            if (dismissedSuggestionIds.add(id)) {
                snapshotClips = clips.toList()
                snapshotSuggestion = getRecentSuggestionLocked()
            }
        }
        val finalClips = snapshotClips ?: return
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun togglePin(id: String) {
        if (id.isEmpty()) return
        loadFromDiskIfNeeded()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            val idx = clips.indexOfFirst { it.id == id }
            if (idx < 0) return
            val target = clips[idx]
            clips[idx] = target.copy(pinned = !target.pinned)
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun deleteClip(id: String) {
        if (id.isEmpty()) return
        loadFromDiskIfNeeded()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            val idx = clips.indexOfFirst { it.id == id }
            if (idx < 0) return
            val removedItem = clips.removeAt(idx)
            deletedTextsUntilNewCopy.add(removedItem.text)
            dismissedSuggestionIds.remove(id)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun clearUnpinned() {
        loadFromDiskIfNeeded()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            var removedAny = false
            val iter = clips.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (!item.pinned) {
                    deletedTextsUntilNewCopy.add(item.text)
                    dismissedSuggestionIds.remove(item.id)
                    iter.remove()
                    removedAny = true
                }
            }
            if (!removedAny) return
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        runCatching {
            clipboardManager?.removePrimaryClipChangedListener(clipListener)
        }
        runCatching {
            ioExecutor.shutdown()
        }
    }
}
