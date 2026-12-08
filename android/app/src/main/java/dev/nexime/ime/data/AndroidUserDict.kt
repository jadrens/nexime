package dev.nexime.ime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteTableLockedException
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

/**
 * Exponential recency time-decay weight combining long-term frequency decay (half-life in days)
 * with a short-term 6-hour working-memory recency boost.
 */
internal fun computeDecayedRecencyWeight(
    hits: Long,
    updatedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    halfLifeDays: Double = 21.0
): Double {
    val safeHits = hits.coerceAtLeast(0L).toDouble()
    val ageMs = (nowMs - updatedAtMs).coerceAtLeast(0L).toDouble()
    val ageHours = ageMs / 3_600_000.0
    val ageDays = ageHours / 24.0
    val safeHalfLife = halfLifeDays.coerceAtLeast(0.1)
    return safeHits * 0.5.pow(ageDays / safeHalfLife) + 2.5 * exp(-ageHours / 6.0)
}

/**
 * Persistent SQLite user dictionary (`user_dict.sqlite`) + external imported dictionary table
 * (`external_words`) for Nexime Android.
 *
 * Runs in WAL mode (`ENABLE_WRITE_AHEAD_LOGGING`) with read-reference counting, schema-existence
 * pre-checks (skipping write-locking DDL on existing databases), Main-thread write offloading,
 * and bounded lock-contention retries so synchronous `< 0.5ms` candidate lookups never contend
 * with commits or background dictionary imports.
 */
class AndroidUserDict(internal val sqliteFile: File) : Closeable {

    internal data class PendingWordDelta(
        val deltaHits: Long,
        val updatedAt: Long
    )

    internal data class EnWordEntry(
        val word: String,
        val lowerWord: String,
        val freq: Int,
        val isProtected: Boolean,
        val updatedAt: Long
    )

    internal data class EnBigramEntry(
        val freq: Int,
        val updatedAt: Long
    )

    internal data class ShortcutEntry(
        val shortcut: UserShortcut,
        val updatedAt: Long
    )

    internal val dbLock = Any()
    internal val pendingLock = Any()
    internal var db: SQLiteDatabase? = null
    @Volatile
    internal var closed: Boolean = false
    @Volatile
    private var dbClosed: Boolean = false
    private var schemaInitialized: Boolean = false

    @Volatile
    internal var hasUserWordsTable: Boolean = false

    @Volatile
    internal var hasExternalWordsTable: Boolean = false

    @Volatile
    private var hasEnUserWordsTable: Boolean = false

    @Volatile
    private var hasEnUserBigramsTable: Boolean = false

    @Volatile
    private var hasUserShortcutsTable: Boolean = false

    @Volatile
    private var hasBlockedWordsTable: Boolean = false

    @Volatile
    internal var mirrorsPreloaded: Boolean = false

    @Volatile
    internal var userWordsCacheTruncated: Boolean = false

    @Volatile
    private var preloadScheduled: Boolean = false

    private val clearGeneration = AtomicLong(0L)
    internal val preInitDeletedUserWords = ConcurrentHashMap.newKeySet<String>()
    internal val preInitDeletedEnWordsLower = ConcurrentHashMap.newKeySet<String>()
    internal val preInitDeletedShortcuts = ConcurrentHashMap.newKeySet<String>()
    internal val preInitUnblockedWords = ConcurrentHashMap.newKeySet<String>()

    internal val pendingCommits = LinkedHashMap<Pair<String, String>, PendingWordDelta>()

    // Zero-latency in-memory read mirrors (populated asynchronously on writeExecutor at startup).
    internal val userWordsCache = ConcurrentHashMap<String, ConcurrentHashMap<String, Pair<Long, Long>>>()
    internal val enUserWords = ConcurrentHashMap<String, EnWordEntry>()
    internal val enUserBigrams = ConcurrentHashMap<String, ConcurrentHashMap<String, EnBigramEntry>>()
    internal val userShortcuts = ConcurrentHashMap<String, ShortcutEntry>()
    internal val blockedWords = ConcurrentHashMap.newKeySet<String>()
    internal val blockedWordsLower = ConcurrentHashMap<String, Int>()

    internal val writeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-userdict-writer").apply { isDaemon = true }
    }

    companion object {
        internal val NON_LOWER_ALPHA_REGEX = Regex("[^a-z0-9]")
        internal const val MAX_LEARNED_CODEPOINTS = 16
        internal const val MAX_PENDING_ENTRIES = 128
        private const val MAX_PRELOAD_USER_WORDS = 20_000
        private const val MAX_PRELOAD_EN_WORDS = 20_000
        private const val MAX_PRELOAD_EN_BIGRAMS = 20_000
        internal const val MAX_SHORTCUT_KEY_LEN = 32
        internal const val MAX_SHORTCUT_EXPANSION_LEN = 512
        internal const val MAX_EN_WORD_LEN = 64
        internal val PROCESS_WRITE_LOCK = Any()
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

        private const val CREATE_EN_USER_WORDS = """
            CREATE TABLE IF NOT EXISTS en_user_words (
                word TEXT PRIMARY KEY,
                lower_word TEXT NOT NULL,
                freq INTEGER NOT NULL DEFAULT 1,
                protected INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            );
        """

        private const val CREATE_IDX_EN_USER_WORDS_LOWER =
            "CREATE INDEX IF NOT EXISTS idx_en_user_words_lower ON en_user_words (lower_word, freq DESC);"

        private const val CREATE_EN_USER_BIGRAMS = """
            CREATE TABLE IF NOT EXISTS en_user_bigrams (
                prev_word TEXT NOT NULL,
                next_word TEXT NOT NULL,
                freq INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (prev_word, next_word)
            );
        """

        private const val CREATE_IDX_EN_USER_BIGRAMS_PREV =
            "CREATE INDEX IF NOT EXISTS idx_en_user_bigrams_prev ON en_user_bigrams (prev_word, freq DESC, updated_at DESC);"

        private const val CREATE_USER_SHORTCUTS = """
            CREATE TABLE IF NOT EXISTS user_shortcuts (
                shortcut TEXT PRIMARY KEY,
                expansion TEXT NOT NULL,
                lang TEXT NOT NULL DEFAULT 'all',
                updated_at INTEGER NOT NULL
            );
        """

        private const val CREATE_BLOCKED_WORDS = """
            CREATE TABLE IF NOT EXISTS blocked_words (
                word TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL
            );
        """

        fun defaultSqliteFile(context: Context): File =
            File(File(context.filesDir, "models"), "user_dict.sqlite")

        fun readUserShortcutsIo(context: Context): List<UserShortcut> =
            readUserShortcutsIo(defaultSqliteFile(context))

        fun readUserShortcutsIo(userDictFile: File): List<UserShortcut> {
            if (!userDictFile.exists() || !userDictFile.isFile || userDictFile.length() == 0L) {
                return emptyList()
            }
            return runCatching {
                SQLiteDatabase.openDatabase(
                    userDictFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                ).use { db ->
                    val hasTable = db.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='user_shortcuts' LIMIT 1",
                        null
                    ).use { it.moveToFirst() }
                    if (!hasTable) {
                        emptyList()
                    } else {
                        val out = ArrayList<UserShortcut>()
                        db.rawQuery(
                            "SELECT shortcut, expansion, lang FROM user_shortcuts ORDER BY shortcut ASC",
                            null
                        ).use { c ->
                            while (c.moveToNext()) {
                                val key = c.getString(0)?.trim().orEmpty()
                                val exp = c.getString(1)?.trim().orEmpty()
                                val lang = c.getString(2)?.trim().orEmpty().ifEmpty { "all" }
                                if (key.isNotEmpty() && exp.isNotEmpty()) {
                                    out.add(UserShortcut(key, exp, lang))
                                }
                            }
                        }
                        out
                    }
                }
            }.getOrDefault(emptyList())
        }

        fun readBlockedWordsIo(context: Context): Set<String> =
            readBlockedWordsIo(defaultSqliteFile(context))

        fun readBlockedWordsIo(userDictFile: File): Set<String> {
            if (!userDictFile.exists() || !userDictFile.isFile || userDictFile.length() == 0L) {
                return emptySet()
            }
            return runCatching {
                SQLiteDatabase.openDatabase(
                    userDictFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                ).use { db ->
                    val hasTable = db.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='blocked_words' LIMIT 1",
                        null
                    ).use { it.moveToFirst() }
                    if (!hasTable) {
                        emptySet()
                    } else {
                        val out = LinkedHashSet<String>()
                        db.rawQuery(
                            "SELECT word FROM blocked_words ORDER BY created_at DESC",
                            null
                        ).use { c ->
                            while (c.moveToNext()) {
                                val w = c.getString(0)?.trim().orEmpty()
                                if (w.isNotEmpty()) out.add(w)
                            }
                        }
                        out
                    }
                }
            }.getOrDefault(emptySet())
        }
    }

    init {
        // Never touch SQLite or filesystem synchronously on the Main thread during startup.
        scheduleInitialPreloadAsync()
    }

    private fun scheduleInitialPreloadAsync() {
        if (preloadScheduled || closed) return
        preloadScheduled = true
        runCatching {
            writeExecutor.execute {
                if (closed) return@execute
                preloadMirrorsOnWorker()
            }
        }
    }

    private fun preloadMirrorsOnWorker() {
        val startGen = clearGeneration.get()
        val existsOnDisk = runCatching {
            sqliteFile.exists() && sqliteFile.isFile && sqliteFile.length() > 0L
        }.getOrDefault(false)
        if (!existsOnDisk) {
            mirrorsPreloaded = true
            preInitDeletedUserWords.clear()
            preInitDeletedEnWordsLower.clear()
            preInitDeletedShortcuts.clear()
            preInitUnblockedWords.clear()
            return
        }

        val sqlite = acquireDatabase(forWrite = false) ?: run {
            mirrorsPreloaded = true
            return
        }
        try {
            if (hasUserWordsTable) {
                var loadedCount = 0
                runCatching {
                    sqlite.rawQuery(
                        "SELECT py, word, hits, updated_at FROM user_words ORDER BY hits DESC, updated_at DESC LIMIT ?",
                        arrayOf((MAX_PRELOAD_USER_WORDS + 1).toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            if (closed || clearGeneration.get() != startGen) return
                            if (loadedCount >= MAX_PRELOAD_USER_WORDS) {
                                userWordsCacheTruncated = true
                                break
                            }
                            val py = c.getString(0) ?: continue
                            val w = c.getString(1) ?: continue
                            if (py.isEmpty() || w.isEmpty() || w in preInitDeletedUserWords) continue
                            val hits = c.getLong(2).coerceAtLeast(1L)
                            val updatedAt = c.getLong(3)
                            userWordsCache
                                .computeIfAbsent(py) { ConcurrentHashMap() }
                                .compute(w) { _, existing ->
                                    if (existing == null) hits to updatedAt
                                    else max(existing.first, hits) to max(existing.second, updatedAt)
                                }
                            loadedCount++
                        }
                    }
                }
            }

            if (hasEnUserWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, lower_word, freq, protected, updated_at FROM en_user_words ORDER BY freq DESC, updated_at DESC LIMIT ?",
                        arrayOf(MAX_PRELOAD_EN_WORDS.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            if (closed || clearGeneration.get() != startGen) return
                            val word = c.getString(0) ?: continue
                            val lower = c.getString(1)?.lowercase(Locale.ROOT) ?: word.lowercase(Locale.ROOT)
                            if (word.isEmpty() || lower in preInitDeletedEnWordsLower) continue
                            val freq = c.getInt(2).coerceAtLeast(1)
                            val isProt = c.getInt(3) != 0 || freq >= 2
                            val updatedAt = c.getLong(4)
                            enUserWords.compute(word) { _, existing ->
                                if (existing == null) {
                                    EnWordEntry(word, lower, freq, isProt, updatedAt)
                                } else {
                                    val mergedFreq = existing.freq + freq
                                    EnWordEntry(
                                        word = existing.word,
                                        lowerWord = existing.lowerWord,
                                        freq = mergedFreq,
                                        isProtected = existing.isProtected || isProt || mergedFreq >= 2,
                                        updatedAt = max(existing.updatedAt, updatedAt)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (hasEnUserBigramsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT prev_word, next_word, freq, updated_at FROM en_user_bigrams ORDER BY freq DESC, updated_at DESC LIMIT ?",
                        arrayOf(MAX_PRELOAD_EN_BIGRAMS.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            if (closed || clearGeneration.get() != startGen) return
                            val prev = c.getString(0)?.lowercase(Locale.ROOT) ?: continue
                            val next = c.getString(1) ?: continue
                            val nextLower = next.lowercase(Locale.ROOT)
                            if (prev.isEmpty() || next.isEmpty()) continue
                            if (prev in preInitDeletedEnWordsLower || nextLower in preInitDeletedEnWordsLower) continue
                            val freq = c.getInt(2).coerceAtLeast(1)
                            val updatedAt = c.getLong(3)
                            enUserBigrams
                                .computeIfAbsent(prev) { ConcurrentHashMap() }
                                .compute(next) { _, existing ->
                                    if (existing == null) EnBigramEntry(freq, updatedAt)
                                    else EnBigramEntry(existing.freq + freq, max(existing.updatedAt, updatedAt))
                                }
                        }
                    }
                }
            }

            if (hasUserShortcutsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT shortcut, expansion, lang, updated_at FROM user_shortcuts",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            if (closed || clearGeneration.get() != startGen) return
                            val key = c.getString(0)?.trim()?.lowercase(Locale.ROOT) ?: continue
                            val exp = c.getString(1)?.trim() ?: continue
                            val lang = c.getString(2)?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "all" }
                            val updatedAt = c.getLong(3)
                            if (key.isEmpty() || exp.isEmpty() || key in preInitDeletedShortcuts) continue
                            userShortcuts.putIfAbsent(key, ShortcutEntry(UserShortcut(key, exp, lang), updatedAt))
                        }
                    }
                }
            }

            if (hasBlockedWordsTable) {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word FROM blocked_words",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            if (closed || clearGeneration.get() != startGen) return
                            val w = c.getString(0)?.trim() ?: continue
                            if (w.isEmpty() || w in preInitUnblockedWords) continue
                            addBlockedWordInMemory(w)
                        }
                    }
                }
            }
        } finally {
            runCatching { sqlite.releaseReference() }
            mirrorsPreloaded = true
            preInitDeletedUserWords.clear()
            preInitDeletedEnWordsLower.clear()
            preInitDeletedShortcuts.clear()
            preInitUnblockedWords.clear()
        }
    }

    internal fun isValidCleanWord(word: String): Boolean {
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
        var foundEnWords = false
        var foundEnBigrams = false
        var foundShortcuts = false
        var foundBlocked = false
        var foundObjects = 0
        runCatching {
            sqlite.rawQuery(
                """
                SELECT type, name FROM sqlite_master
                WHERE name IN (
                    'user_words', 'external_words',
                    'idx_user_words_py', 'idx_external_words_lookup',
                    'en_user_words', 'idx_en_user_words_lower',
                    'en_user_bigrams', 'idx_en_user_bigrams_prev',
                    'user_shortcuts', 'blocked_words'
                )
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val type = c.getString(0).orEmpty()
                    val name = c.getString(1).orEmpty()
                    if (type == "table") {
                        when (name) {
                            "user_words" -> { foundUser = true; foundObjects++ }
                            "external_words" -> { foundExt = true; foundObjects++ }
                            "en_user_words" -> { foundEnWords = true; foundObjects++ }
                            "en_user_bigrams" -> { foundEnBigrams = true; foundObjects++ }
                            "user_shortcuts" -> { foundShortcuts = true; foundObjects++ }
                            "blocked_words" -> { foundBlocked = true; foundObjects++ }
                        }
                    } else if (type == "index") {
                        when (name) {
                            "idx_user_words_py",
                            "idx_external_words_lookup",
                            "idx_en_user_words_lower",
                            "idx_en_user_bigrams_prev" -> foundObjects++
                        }
                    }
                }
            }
        }
        hasUserWordsTable = foundUser
        hasExternalWordsTable = foundExt
        hasEnUserWordsTable = foundEnWords
        hasEnUserBigramsTable = foundEnBigrams
        hasUserShortcutsTable = foundShortcuts
        hasBlockedWordsTable = foundBlocked
        if (foundObjects >= 10) {
            schemaInitialized = true
        }
        return foundObjects
    }

    private fun ensureSchemaWritable(sqlite: SQLiteDatabase) {
        if (
            schemaInitialized &&
            hasUserWordsTable &&
            hasExternalWordsTable &&
            hasEnUserWordsTable &&
            hasEnUserBigramsTable &&
            hasUserShortcutsTable &&
            hasBlockedWordsTable
        ) {
            return
        }
        val existingCount = refreshCatalogFlags(sqlite)
        if (
            existingCount >= 10 &&
            hasUserWordsTable &&
            hasExternalWordsTable &&
            hasEnUserWordsTable &&
            hasEnUserBigramsTable &&
            hasUserShortcutsTable &&
            hasBlockedWordsTable
        ) {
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

                sqlite.execSQL(CREATE_EN_USER_WORDS.trimIndent())
                sqlite.execSQL(CREATE_IDX_EN_USER_WORDS_LOWER)

                sqlite.execSQL(CREATE_EN_USER_BIGRAMS.trimIndent())
                sqlite.execSQL(CREATE_IDX_EN_USER_BIGRAMS_PREV)

                sqlite.execSQL(CREATE_USER_SHORTCUTS.trimIndent())
                sqlite.execSQL(CREATE_BLOCKED_WORDS.trimIndent())
            }
        }
        hasUserWordsTable = true
        hasExternalWordsTable = true
        hasEnUserWordsTable = true
        hasEnUserBigramsTable = true
        hasUserShortcutsTable = true
        hasBlockedWordsTable = true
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
    internal fun acquireDatabase(forWrite: Boolean, allowFlushWhileClosing: Boolean = false): SQLiteDatabase? {
        val onMain = isOnMainThread()
        synchronized(dbLock) {
            if (dbClosed) return null
            if (closed && !allowFlushWhileClosing) return null

            db?.let { existing ->
                if (!existing.isOpen || (forWrite && existing.isReadOnly)) {
                    if (onMain && !forWrite) return null
                    runCatching { existing.close() }
                    db = null
                    schemaInitialized = false
                }
            }

            var current = db
            if (current == null) {
                // Never open SQLite or run DDL on the Main thread.
                if (onMain) {
                    scheduleInitialPreloadAsync()
                    return null
                }
                if (closed && !allowFlushWhileClosing) return null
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
                        if (onMain) return null
                        ensureSchemaWritable(current)
                    } else if (!onMain && (!hasUserWordsTable || !hasExternalWordsTable)) {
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

    internal fun <T> runWithWriteRetry(block: () -> T): T {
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

    internal fun isOnMainThread(): Boolean {
        return runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        }.getOrDefault(false)
    }

    internal fun persistCommitToSqlite(
        normPy: String,
        cleanWord: String,
        deltaHits: Long,
        updatedAt: Long,
        allowFlushWhileClosing: Boolean = false
    ): Boolean {
        if (deltaHits <= 0L) return true
        val sqlite = acquireDatabase(forWrite = true, allowFlushWhileClosing = allowFlushWhileClosing) ?: return false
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

    internal fun runDbWriteAsync(task: (SQLiteDatabase) -> Unit) {
        if (closed) return
        val runner = Runnable {
            val sqlite = acquireDatabase(forWrite = true, allowFlushWhileClosing = true) ?: return@Runnable
            try {
                runCatching {
                    runWithWriteRetry {
                        synchronized(PROCESS_WRITE_LOCK) {
                            task(sqlite)
                        }
                    }
                }
            } finally {
                runCatching { sqlite.releaseReference() }
            }
        }
        if (isOnMainThread()) {
            runCatching { writeExecutor.execute(runner) }
        } else {
            // Queue on writeExecutor so all writes serialize cleanly with startup preload;
            // if executor is unavailable, execute directly off-Main.
            val scheduled = runCatching {
                writeExecutor.execute(runner)
                true
            }.getOrDefault(false)
            if (!scheduled) {
                runner.run()
            }
        }
    }

    internal fun runDbWriteBlocking(timeoutMs: Long = 3_000L, task: (SQLiteDatabase) -> Unit) {
        if (closed) return
        val runner = Runnable {
            val sqlite = acquireDatabase(forWrite = true, allowFlushWhileClosing = true) ?: return@Runnable
            try {
                runCatching {
                    runWithWriteRetry {
                        synchronized(PROCESS_WRITE_LOCK) {
                            task(sqlite)
                        }
                    }
                }
            } finally {
                runCatching { sqlite.releaseReference() }
            }
        }
        val future = runCatching { writeExecutor.submit(runner) }.getOrNull()
        if (future != null) {
            runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
        } else if (!isOnMainThread()) {
            runner.run()
        }
    }

    fun awaitPendingWritesIo(timeoutMs: Long = 3_000L) {
        if (closed) return
        runDbWriteBlocking(timeoutMs = timeoutMs) { /* barrier ensuring prior queued writes committed */ }
    }

    internal fun isAsciiText(s: String): Boolean {
        for (ch in s) {
            if (ch.code > 0x7F) return false
        }
        return true
    }

    internal fun hasAsciiLetter(s: String): Boolean {
        for (ch in s) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') return true
        }
        return false
    }

    internal fun addBlockedWordInMemory(cleanWord: String) {
        if (blockedWords.add(cleanWord) && isAsciiText(cleanWord)) {
            val lower = cleanWord.lowercase(Locale.ROOT)
            blockedWordsLower.compute(lower) { _, c -> (c ?: 0) + 1 }
        }
    }

    internal fun removeBlockedWordInMemory(cleanWord: String) {
        if (blockedWords.remove(cleanWord) && isAsciiText(cleanWord)) {
            val lower = cleanWord.lowercase(Locale.ROOT)
            blockedWordsLower.compute(lower) { _, c ->
                val next = (c ?: 0) - 1
                if (next <= 0) null else next
            }
        }
        if (isAsciiText(cleanWord)) {
            val lower = cleanWord.lowercase(Locale.ROOT)
            val iter = blockedWords.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (isAsciiText(entry) && entry.lowercase(Locale.ROOT) == lower) {
                    iter.remove()
                }
            }
            blockedWordsLower.remove(lower)
        }
    }

    fun countWords(): Int {
        if (mirrorsPreloaded && !userWordsCacheTruncated) {
            var count = 0
            for (bucket in userWordsCache.values) {
                count += bucket.size
            }
            return count
        }
        val pendingKeys: List<Pair<String, String>> = synchronized(pendingLock) {
            if (pendingCommits.isEmpty()) emptyList() else pendingCommits.keys.toList()
        }
        val sqlite = acquireDatabase(forWrite = false) ?: run {
            var count = 0
            for (bucket in userWordsCache.values) count += bucket.size
            return max(count, pendingKeys.size)
        }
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

    fun clearAll(includeShortcuts: Boolean = false) {
        clearGeneration.incrementAndGet()
        preInitDeletedUserWords.clear()
        preInitDeletedEnWordsLower.clear()
        preInitDeletedShortcuts.clear()
        preInitUnblockedWords.clear()
        synchronized(pendingLock) {
            pendingCommits.clear()
        }
        userWordsCache.clear()
        userWordsCacheTruncated = false
        enUserWords.clear()
        enUserBigrams.clear()
        blockedWords.clear()
        blockedWordsLower.clear()
        if (includeShortcuts) {
            userShortcuts.clear()
        }

        if (isOnMainThread()) {
            // Offload all SQLite DELETE statements to writeExecutor so Main thread never blocks.
            runDbWriteAsync { sqlite ->
                sqlite.execSQL("DELETE FROM user_words")
                sqlite.execSQL("DELETE FROM en_user_words")
                sqlite.execSQL("DELETE FROM en_user_bigrams")
                sqlite.execSQL("DELETE FROM blocked_words")
                if (includeShortcuts) {
                    sqlite.execSQL("DELETE FROM user_shortcuts")
                }
            }
            return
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
                        sqlite.execSQL("DELETE FROM en_user_words")
                        sqlite.execSQL("DELETE FROM en_user_bigrams")
                        sqlite.execSQL("DELETE FROM blocked_words")
                        if (includeShortcuts) {
                            sqlite.execSQL("DELETE FROM user_shortcuts")
                        }
                    }
                }
            }
        } finally {
            runCatching { sqlite.releaseReference() }
        }
    }

    private fun closeDbLocked() {
        val remainingPending: Map<Pair<String, String>, PendingWordDelta>
        synchronized(pendingLock) {
            remainingPending = if (pendingCommits.isEmpty()) {
                emptyMap()
            } else {
                LinkedHashMap(pendingCommits).also { pendingCommits.clear() }
            }
        }
        val toClose: SQLiteDatabase?
        synchronized(dbLock) {
            dbClosed = true
            toClose = db
            db = null
            schemaInitialized = false
            hasUserWordsTable = false
            hasExternalWordsTable = false
            hasEnUserWordsTable = false
            hasEnUserBigramsTable = false
            hasUserShortcutsTable = false
            hasBlockedWordsTable = false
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

    override fun close() {
        synchronized(dbLock) {
            if (closed) return
            closed = true
        }
        val scheduled = runCatching {
            writeExecutor.execute {
                closeDbLocked()
            }
            true
        }.getOrDefault(false)
        runCatching { writeExecutor.shutdown() }
        if (!isOnMainThread()) {
            runCatching { writeExecutor.awaitTermination(500L, TimeUnit.MILLISECONDS) }
            if (!dbClosed) {
                closeDbLocked()
            }
        } else if (!scheduled) {
            // Never awaitTermination or run blocking SQLite I/O on Main thread when executor is alive.
            synchronized(dbLock) { dbClosed = true }
        }
    }
}
