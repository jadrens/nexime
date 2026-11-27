package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.math.log10
import kotlin.math.min

data class DictImportSummary(
    val ok: Boolean,
    val importedCount: Int,
    val formatName: String,
    val sourceName: String,
    val message: String
)

private object ExternalDictSqlHelper {
    // Dedicated writer lock for external dictionary mutations ONLY; read-only queries never acquire this lock.
    val writeLock = Any()
    val externalDictEpoch = AtomicInteger(0)

    const val CREATE_EXTERNAL_WORDS_SQL = """
        CREATE TABLE IF NOT EXISTS external_words(
            kind TEXT NOT NULL,
            code TEXT NOT NULL,
            word TEXT NOT NULL,
            weight INTEGER NOT NULL,
            source_name TEXT NOT NULL,
            PRIMARY KEY (kind, code, word)
        ) WITHOUT ROWID
    """

    fun configureConnectionPragmas(db: SQLiteDatabase, readOnly: Boolean) {
        if (!readOnly) {
            // Enable WAL BEFORE setting connection-local PRAGMAs so pooled connections inherit WAL mode.
            runCatching { db.enableWriteAheadLogging() }
            runCatching {
                db.rawQuery("PRAGMA synchronous = NORMAL", null).use { it.moveToFirst() }
            }
        }
        runCatching {
            db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        }
    }

    fun configureAndEnsureSchema(db: SQLiteDatabase) {
        configureConnectionPragmas(db, readOnly = false)
        if (!tableExists(db, "external_words")) {
            runCatching {
                db.execSQL(CREATE_EXTERNAL_WORDS_SQL)
            }.onFailure {
                // Fallback in case a custom test SQLite build lacks WITHOUT ROWID
                runCatching {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS external_words(
                            kind TEXT NOT NULL,
                            code TEXT NOT NULL,
                            word TEXT NOT NULL,
                            weight INTEGER NOT NULL,
                            source_name TEXT NOT NULL,
                            PRIMARY KEY (kind, code, word)
                        )
                        """.trimIndent()
                    )
                }
            }
        }
    }

    fun tableExists(db: SQLiteDatabase, name: String): Boolean {
        return runCatching {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(name)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    inline fun <T> runWithBusyRetry(
        maxAttempts: Int = 5,
        initialDelayMs: Long = 25L,
        block: () -> T
    ): T {
        var attempt = 0
        var delayMs = initialDelayMs
        while (true) {
            try {
                return block()
            } catch (e: SQLiteException) {
                attempt++
                val isBusy = e is SQLiteDatabaseLockedException ||
                    e.message?.contains("locked", ignoreCase = true) == true ||
                    e.message?.contains("busy", ignoreCase = true) == true
                if (!isBusy || attempt >= maxAttempts) {
                    throw e
                }
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
                delayMs = (delayMs * 2L).coerceAtMost(400L)
            }
        }
    }
}

/**
 * Pure local (< 1ms) Wubi 86 (`wubi86`), Wubi-Pinyin Mixed (`wubi_pinyin`), and
 * English Word Autocomplete + Next-Word Bigram Engine.
 *
 * Never wakes up Qwen3-0.6B (`llama.cpp`), ensuring zero LLM RAM/battery overhead
 * during Wubi or English typing while unifying seamlessly with `external_words`
 * in `user_dict.sqlite`.
 */
class WubiAndEnglishEngine(
    private val baseSqliteFile: File,
    private val userSqliteFile: File
) : Closeable {

    private val dbLock = Any()

    @Volatile
    private var closed: Boolean = false

    private var baseDb: SQLiteDatabase? = null
    private var baseOpenedLength: Long = -1L
    private var baseOpenedMtime: Long = -1L

    @Volatile
    private var hasWubiWords: Boolean = false

    @Volatile
    private var hasCharPinyin: Boolean = false

    @Volatile
    private var hasEnWords: Boolean = false

    @Volatile
    private var hasBaseWords: Boolean = false

    private var userDb: SQLiteDatabase? = null
    private var userCheckedEpoch: Int = -1

    @Volatile
    private var hasExternalWords: Boolean = false

    private val extReverseLock = Any()
    private var extReverseCacheKey: String = ""
    private var extWordToLongestWubi: Map<String, String> = emptyMap()

    init {
        if (baseSqliteFile.exists() && baseSqliteFile.isFile && baseSqliteFile.length() > 0L) {
            reversePreloadExecutor.execute {
                if (!closed) {
                    withDbs(needBase = true, needUser = false) { bDb, _ ->
                        if (bDb != null && (hasWubiWords || hasCharPinyin)) {
                            getOrBuildBaseReverseIndex(bDb)
                        }
                    }
                }
            }
        }
    }

    private fun ensureBaseDbLocked(): SQLiteDatabase? {
        if (closed) return null
        val existsAndNonEmpty = baseSqliteFile.exists() && baseSqliteFile.isFile && baseSqliteFile.length() > 0L
        val curLen = if (existsAndNonEmpty) baseSqliteFile.length() else -1L
        val curMtime = if (existsAndNonEmpty) baseSqliteFile.lastModified() else -1L

        baseDb?.let { existing ->
            if (existsAndNonEmpty && existing.isOpen && baseOpenedLength == curLen && baseOpenedMtime == curMtime) {
                return existing
            }
            runCatching { existing.close() }
            baseDb = null
            baseOpenedLength = -1L
            baseOpenedMtime = -1L
            hasWubiWords = false
            hasCharPinyin = false
            hasEnWords = false
            hasBaseWords = false
        }
        if (!existsAndNonEmpty) return null

        return runCatching {
            val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                baseSqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) ?: return null
            try {
                ExternalDictSqlHelper.configureConnectionPragmas(opened, readOnly = true)
                hasWubiWords = ExternalDictSqlHelper.tableExists(opened, "wubi_words")
                hasCharPinyin = ExternalDictSqlHelper.tableExists(opened, "char_pinyin")
                hasEnWords = ExternalDictSqlHelper.tableExists(opened, "en_words")
                hasBaseWords = ExternalDictSqlHelper.tableExists(opened, "base_words")
                baseOpenedLength = curLen
                baseOpenedMtime = curMtime
                baseDb = opened
                opened
            } catch (t: Throwable) {
                runCatching { opened.close() }
                throw t
            }
        }.getOrNull()
    }

    private fun ensureUserDbLocked(): SQLiteDatabase? {
        if (closed) return null
        val existsAndNonEmpty = userSqliteFile.exists() && userSqliteFile.isFile && userSqliteFile.length() > 0L
        if (!existsAndNonEmpty) {
            userDb?.let { runCatching { it.close() } }
            userDb = null
            hasExternalWords = false
            userCheckedEpoch = -1
            return null
        }

        val currentEpoch = ExternalDictSqlHelper.externalDictEpoch.get()
        userDb?.let { existing ->
            if (existing.isOpen) {
                if (!hasExternalWords || userCheckedEpoch != currentEpoch) {
                    hasExternalWords = ExternalDictSqlHelper.tableExists(existing, "external_words")
                    userCheckedEpoch = currentEpoch
                }
                return existing
            }
            runCatching { existing.close() }
            userDb = null
            hasExternalWords = false
        }

        // Open strictly READONLY so UI-thread keystrokes never contend with background imports or execute DDL.
        return runCatching {
            val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                userSqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) ?: return null
            try {
                ExternalDictSqlHelper.configureConnectionPragmas(opened, readOnly = true)
                hasExternalWords = ExternalDictSqlHelper.tableExists(opened, "external_words")
                userCheckedEpoch = currentEpoch
                userDb = opened
                opened
            } catch (t: Throwable) {
                runCatching { opened.close() }
                throw t
            }
        }.getOrNull()
    }

    private inline fun <T> withDbs(
        needBase: Boolean,
        needUser: Boolean,
        block: (SQLiteDatabase?, SQLiteDatabase?) -> T
    ): T {
        var bRef: SQLiteDatabase? = null
        var uRef: SQLiteDatabase? = null
        synchronized(dbLock) {
            if (!closed) {
                if (needBase) {
                    val b = ensureBaseDbLocked()
                    if (b != null && runCatching { b.acquireReference(); true }.getOrDefault(false)) {
                        bRef = b
                    }
                }
                if (needUser) {
                    val u = ensureUserDbLocked()
                    if (u != null && runCatching { u.acquireReference(); true }.getOrDefault(false)) {
                        uRef = u
                    }
                }
            }
        }
        return try {
            block(bRef, uRef)
        } finally {
            if (uRef != null) runCatching { uRef.releaseReference() }
            if (bRef != null) runCatching { bRef.releaseReference() }
        }
    }

    private fun getOrBuildBaseReverseIndex(bDb: SQLiteDatabase?): BaseReverseIndex {
        if (bDb == null || (!hasWubiWords && !hasCharPinyin)) {
            return BaseReverseIndex.EMPTY
        }
        val key = "${baseSqliteFile.absolutePath}:${baseSqliteFile.length()}:${baseSqliteFile.lastModified()}"
        synchronized(reverseCacheLock) {
            if (cachedReverseKey == key && cachedReverseIndex != null) {
                return cachedReverseIndex!!
            }
        }

        val built = buildBaseReverseIndex(bDb, hasWubiWords, hasCharPinyin)
        synchronized(reverseCacheLock) {
            cachedReverseKey = key
            cachedReverseIndex = built
        }
        return built
    }

    private fun getOrBuildExtReverseMap(uDb: SQLiteDatabase?): Map<String, String> {
        if (uDb == null || !hasExternalWords) return emptyMap()
        val key = "${userSqliteFile.absolutePath}:${ExternalDictSqlHelper.externalDictEpoch.get()}:${userSqliteFile.length()}:${userSqliteFile.lastModified()}"
        synchronized(extReverseLock) {
            if (extReverseCacheKey == key) {
                return extWordToLongestWubi
            }
        }
        val map = HashMap<String, String>()
        runCatching {
            uDb.rawQuery(
                "SELECT code, word FROM external_words WHERE kind = 'wubi'",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val wCode = c.getString(0) ?: continue
                    val word = c.getString(1) ?: continue
                    if (wCode.isEmpty() || word.isEmpty()) continue
                    val prev = map[word]
                    if (prev == null || wCode.length > prev.length) {
                        map[word] = wCode
                    }
                }
            }
        }
        synchronized(extReverseLock) {
            extReverseCacheKey = key
            extWordToLongestWubi = map
        }
        return map
    }

    fun queryWubi(
        rawCode: String,
        allowPinyinMix: Boolean,
        limit: Int = 24
    ): List<RichCandidate> {
        if (closed || limit <= 0) return emptyList()
        val normRaw = rawCode.replace("ü", "v", ignoreCase = true).lowercase(Locale.ROOT)
        val code = normRaw.filter { it in 'a'..'z' }
        val phoneticRaw = normRaw.filter { it in 'a'..'z' || it == '\'' }
        if (code.isEmpty()) return emptyList()

        // 1. `z` key reverse Pinyin lookup & symbol prompt
        if (code.startsWith("z")) {
            return queryWubiReverseLookup(code = code, phoneticRaw = phoneticRaw, limit = limit)
        }

        return withDbs(needBase = true, needUser = true) { bDb, uDb ->
            val out = LinkedHashMap<String, RichCandidate>()

            fun upsert(cand: RichCandidate) {
                val prev = out[cand.text]
                if (prev == null || cand.score > prev.score) {
                    out[cand.text] = cand
                }
            }

            // 2. Exact Wubi matches from external_words (`user_dict.sqlite`)
            if (uDb != null && hasExternalWords) {
                runCatching {
                    uDb.rawQuery(
                        "SELECT word FROM external_words WHERE kind = 'wubi' AND code = ? ORDER BY weight DESC LIMIT 8",
                        arrayOf(code)
                    ).use { c ->
                        var idx = 0
                        while (c.moveToNext()) {
                            val word = c.getString(0) ?: continue
                            if (word.isEmpty()) continue
                            upsert(
                                RichCandidate(
                                    id = "wb_ext_${idx}_$word",
                                    text = word,
                                    score = 248.0 - idx * 1.5,
                                    source = "external_dict",
                                    consumedSyllables = 1
                                )
                            )
                            idx++
                        }
                    }
                }
            }

            // 3. Exact Wubi matches from bundled `wubi_words` (`rime_base_words.sqlite`)
            if (bDb != null && hasWubiWords) {
                runCatching {
                    bDb.rawQuery(
                        "SELECT word, rank FROM wubi_words WHERE code = ? ORDER BY rank ASC LIMIT ?",
                        arrayOf(code, limit.coerceAtLeast(16).toString())
                    ).use { c ->
                        var idx = 0
                        while (c.moveToNext()) {
                            val word = c.getString(0) ?: continue
                            if (word.isEmpty()) continue
                            val rank = c.getInt(1).coerceAtLeast(0)
                            val exactScore = (245.0 - rank * 2.0).coerceAtLeast(196.0 - idx * 0.4)
                            upsert(
                                RichCandidate(
                                    id = "wb_exact_${idx}_$word",
                                    text = word,
                                    score = exactScore,
                                    source = "wubi_exact",
                                    consumedSyllables = 1
                                )
                            )
                            idx++
                        }
                    }
                }
            } else {
                BOOTSTRAP_WUBI_EXACT[code]?.forEachIndexed { idx, word ->
                    upsert(
                        RichCandidate(
                            id = "wb_boot_${idx}_$word",
                            text = word,
                            score = 245.0 - idx * 2.0,
                            source = "wubi_exact",
                            consumedSyllables = 1
                        )
                    )
                }
            }

            val exactWubiCount = out.size

            // 4. Prefix Wubi completion (`code.length in 1..3`) with residual code hint (`wq -> 你 iy`)
            if (code.length in 1..3) {
                val highBound = code + "\uffff"
                var prefixIdx = 0

                if (uDb != null && hasExternalWords) {
                    runCatching {
                        uDb.rawQuery(
                            "SELECT code, word FROM external_words WHERE kind = 'wubi' AND code > ? AND code < ? ORDER BY weight DESC LIMIT 8",
                            arrayOf(code, highBound)
                        ).use { c ->
                            while (c.moveToNext()) {
                                val fullCode = c.getString(0) ?: continue
                                val word = c.getString(1) ?: continue
                                if (word.isEmpty()) continue
                                upsert(
                                    RichCandidate(
                                        id = "wb_ext_pref_${prefixIdx}_$word",
                                        text = word,
                                        comment = fullCode.removePrefix(code),
                                        score = 191.0 - prefixIdx * 2.0,
                                        source = "external_dict",
                                        consumedSyllables = 1
                                    )
                                )
                                prefixIdx++
                            }
                        }
                    }
                }

                if (bDb != null && hasWubiWords) {
                    var bPrefIdx = 0
                    runCatching {
                        bDb.rawQuery(
                            "SELECT code, word FROM wubi_words WHERE code > ? AND code < ? ORDER BY weight DESC LIMIT 16",
                            arrayOf(code, highBound)
                        ).use { c ->
                            while (c.moveToNext()) {
                                val fullCode = c.getString(0) ?: continue
                                val word = c.getString(1) ?: continue
                                if (word.isEmpty()) continue
                                upsert(
                                    RichCandidate(
                                        id = "wb_pref_${bPrefIdx}_$word",
                                        text = word,
                                        comment = fullCode.removePrefix(code),
                                        score = 190.0 - bPrefIdx * 2.0,
                                        source = "wubi_prefix",
                                        consumedSyllables = 1
                                    )
                                )
                                bPrefIdx++
                            }
                        }
                    }
                } else {
                    var bootPrefIdx = 0
                    for ((fullCode, words) in BOOTSTRAP_WUBI_EXACT) {
                        if (fullCode.length > code.length && fullCode.startsWith(code)) {
                            for (word in words) {
                                upsert(
                                    RichCandidate(
                                        id = "wb_boot_pref_${bootPrefIdx}_$word",
                                        text = word,
                                        comment = fullCode.removePrefix(code),
                                        score = 190.0 - bootPrefIdx * 2.0,
                                        source = "wubi_prefix",
                                        consumedSyllables = 1
                                    )
                                )
                                bootPrefIdx++
                                if (bootPrefIdx >= 16) break
                            }
                        }
                        if (bootPrefIdx >= 16) break
                    }
                }
            }

            // 5. Mixed Pinyin fallback (`wubi_pinyin`)
            if (allowPinyinMix) {
                val expanded = ShuangpinDecoder.expandInputBySchema(phoneticRaw, "quanpin")
                val pyKey = expanded.cleanPinyin
                val expectedSylStr = expanded.syllables.joinToString(" ")
                val hasExplicitApos = phoneticRaw.contains('\'')

                if (pyKey.isNotEmpty()) {
                    val baseMixScore = if (exactWubiCount == 0) 210.0 else 178.0

                    if (uDb != null && hasExternalWords) {
                        runCatching {
                            uDb.rawQuery(
                                "SELECT word FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT 6",
                                arrayOf(pyKey)
                            ).use { c ->
                                var idx = 0
                                while (c.moveToNext()) {
                                    val word = c.getString(0) ?: continue
                                    if (word.isEmpty()) continue
                                    upsert(
                                        RichCandidate(
                                            id = "wb_py_ext_${idx}_$word",
                                            text = word,
                                            score = (baseMixScore + 2.0) - idx * 2.5,
                                            source = "external_dict",
                                            consumedSyllables = 1
                                        )
                                    )
                                    idx++
                                }
                            }
                        }
                    }

                    if (bDb != null && (hasBaseWords || hasCharPinyin)) {
                        var mixIdx = 0

                        // Single-character Pinyin matches (`base_words` only stores 2+ syllable phrases).
                        if (expanded.syllables.size == 1 && !hasExplicitApos) {
                            val revIdx = getOrBuildBaseReverseIndex(bDb)
                            val singleChars = revIdx.pinyinToSingleChars[pyKey].orEmpty()
                            for (ch in singleChars.take(8)) {
                                val mixScore = (baseMixScore - mixIdx * 2.5).coerceAtLeast(120.0 - mixIdx * 1.0)
                                upsert(
                                    RichCandidate(
                                        id = "wb_py_ch_${mixIdx}_$ch",
                                        text = ch,
                                        score = mixScore,
                                        source = "lexicon_exact",
                                        consumedSyllables = 1
                                    )
                                )
                                mixIdx++
                            }
                        }

                        if (hasBaseWords) {
                            runCatching {
                                bDb.rawQuery(
                                    "SELECT word, rank, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT 16",
                                    arrayOf(pyKey)
                                ).use { c ->
                                    while (c.moveToNext()) {
                                        val word = c.getString(0) ?: continue
                                        if (word.isEmpty()) continue
                                        val rank = c.getInt(1).coerceAtLeast(0)
                                        val syls = c.getString(2).orEmpty()
                                        if (hasExplicitApos && syls.isNotEmpty() && syls != expectedSylStr) {
                                            continue
                                        }
                                        val mixScore = (baseMixScore - (mixIdx + rank) * 2.5)
                                            .coerceAtLeast(120.0 - mixIdx * 1.0)
                                        upsert(
                                            RichCandidate(
                                                id = "wb_py_${mixIdx}_$word",
                                                text = word,
                                                score = mixScore,
                                                source = "lexicon_exact",
                                                consumedSyllables = 1
                                            )
                                        )
                                        mixIdx++
                                        if (mixIdx >= 12) break
                                    }
                                }
                            }
                        }
                    } else {
                        BOOTSTRAP_PINYIN_WORDS[pyKey]?.forEachIndexed { idx, word ->
                            upsert(
                                RichCandidate(
                                    id = "wb_py_boot_${idx}_$word",
                                    text = word,
                                    score = baseMixScore - idx * 2.5,
                                    source = "lexicon_exact",
                                    consumedSyllables = 1
                                )
                            )
                        }
                    }
                }
            }

            out.values.sortedByDescending { it.score }.take(limit)
        }
    }

    private fun queryWubiReverseLookup(
        code: String,
        phoneticRaw: String,
        limit: Int
    ): List<RichCandidate> {
        if (code == "z") {
            val symbols = listOf("？", "！", "……", "—", "、")
            return symbols.take(limit).mapIndexed { idx, sym ->
                RichCandidate(
                    id = "wb_z_sym_$idx",
                    text = sym,
                    comment = "z+拼音反查五笔",
                    score = 245.0 - idx * 2.0,
                    source = "wubi_reverse",
                    consumedSyllables = 1
                )
            }
        }

        val pyRaw = if (phoneticRaw.startsWith("z")) {
            phoneticRaw.substring(1).trim('\'')
        } else {
            code.substring(1)
        }
        if (pyRaw.isEmpty()) {
            return queryWubiReverseLookup("z", "z", limit)
        }

        val expanded = ShuangpinDecoder.expandInputBySchema(pyRaw, "quanpin")
        val py = expanded.cleanPinyin.ifEmpty { pyRaw.filter { it in 'a'..'z' } }
        val expectedSylStr = expanded.syllables.joinToString(" ")
        val hasExplicitApos = pyRaw.contains('\'')

        return withDbs(needBase = true, needUser = true) { bDb, uDb ->
            val revIdx = getOrBuildBaseReverseIndex(bDb)
            val extRevMap = getOrBuildExtReverseMap(uDb)
            val matchedWords = LinkedHashSet<String>()

            if (uDb != null && hasExternalWords) {
                runCatching {
                    uDb.rawQuery(
                        "SELECT word FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT 8",
                        arrayOf(py)
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0)
                            if (!w.isNullOrEmpty()) matchedWords.add(w)
                        }
                    }
                }
            }

            // Single-character Pinyin matches ahead of prefix phrases (e.g. `zni` -> `你 wqiy`, `zhao` -> `好 vbg`).
            if (bDb != null && expanded.syllables.size == 1 && !hasExplicitApos) {
                revIdx.pinyinToSingleChars[py]?.take(limit.coerceAtLeast(12))?.forEach { ch ->
                    matchedWords.add(ch)
                }
            }

            if (bDb != null && hasBaseWords) {
                val fetchLim = limit.coerceAtLeast(16)
                runCatching {
                    bDb.rawQuery(
                        "SELECT word, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                        arrayOf(py, fetchLim.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            val syls = c.getString(1).orEmpty()
                            if (hasExplicitApos && syls.isNotEmpty() && syls != expectedSylStr) {
                                continue
                            }
                            if (w.isNotEmpty()) matchedWords.add(w)
                        }
                    }
                }
                if (matchedWords.size < 4) {
                    runCatching {
                        bDb.rawQuery(
                            "SELECT word, syls FROM base_words WHERE py >= ? AND py < ? ORDER BY weight DESC LIMIT 32",
                            arrayOf(py, py + "\uffff")
                        ).use { c ->
                            while (c.moveToNext()) {
                                val w = c.getString(0) ?: continue
                                val syls = c.getString(1).orEmpty()
                                if (w.isEmpty()) continue
                                if (!matchesSyllableBoundaryPrefix(syls, expanded.syllables, hasExplicitApos)) {
                                    continue
                                }
                                matchedWords.add(w)
                                if (matchedWords.size >= 16) break
                            }
                        }
                    }
                }
            }

            if (matchedWords.isEmpty()) {
                BOOTSTRAP_PINYIN_WORDS[py]?.let { matchedWords.addAll(it) }
                if (matchedWords.size < 4) {
                    for ((k, words) in BOOTSTRAP_PINYIN_WORDS) {
                        if (k.startsWith(py)) {
                            matchedWords.addAll(words)
                            if (matchedWords.size >= 8) break
                        }
                    }
                }
            }

            val out = ArrayList<RichCandidate>(min(limit, matchedWords.size))
            var idx = 0
            for (word in matchedWords) {
                if (idx >= limit) break
                val wbHint = lookupWubiCodeForWord(word, revIdx, extRevMap)
                out.add(
                    RichCandidate(
                        id = "wb_rev_${idx}_$word",
                        text = word,
                        comment = wbHint,
                        score = 245.0 - idx * 2.0,
                        source = "wubi_reverse",
                        consumedSyllables = 1
                    )
                )
                idx++
            }
            out
        }
    }

    private fun matchesSyllableBoundaryPrefix(
        syls: String,
        querySyllables: List<String>,
        hasExplicitApos: Boolean
    ): Boolean {
        if (syls.isEmpty() || querySyllables.isEmpty()) return true
        val parts = syls.split(' ')
        if (parts.size < querySyllables.size) return false
        for (i in 0 until querySyllables.size - 1) {
            if (parts[i] != querySyllables[i]) return false
        }
        val lastQuery = querySyllables.last()
        val targetPart = parts[querySyllables.lastIndex]
        // When `lastQuery` is already a complete syllable (e.g. `xin`), require exact syllable match
        // (`xin xi` matches `xin`, whereas `xing wei` does NOT match `xin`).
        return if (hasExplicitApos || lastQuery in ShuangpinDecoder.validSyllables) {
            targetPart == lastQuery
        } else {
            targetPart.startsWith(lastQuery)
        }
    }

    private fun lookupWubiCodeForWord(
        word: String,
        revIdx: BaseReverseIndex,
        extRevMap: Map<String, String>
    ): String {
        revIdx.wordToLongestWubi[word]?.let { if (it.isNotEmpty()) return it }
        extRevMap[word]?.let { if (it.isNotEmpty()) return it }
        return BOOTSTRAP_WORD_TO_WUBI[word].orEmpty()
    }

    fun queryEnglish(
        rawPrefix: String,
        prevWord: String = "",
        limit: Int = 12
    ): List<RichCandidate> {
        if (closed || limit <= 0) return emptyList()
        val trimmed = rawPrefix.trim()

        // Case 1: Next-word bigram association right after Space (`rawPrefix.isEmpty()`)
        if (trimmed.isEmpty()) {
            val cleanPrev = prevWord.trim()
                .lowercase(Locale.ROOT)
                .trim { !it.isLetterOrDigit() && it != '\'' }
            if (cleanPrev.isEmpty()) return emptyList()

            val nextList = ENGLISH_BIGRAMS[cleanPrev]
                ?: ENGLISH_BIGRAMS[cleanPrev.replace("'", "")]
                ?: return emptyList()

            return nextList.take(limit).mapIndexed { idx, nextWord ->
                val displayWord = if (nextWord == "i") "I" else nextWord
                RichCandidate(
                    id = "en_next_${idx}_$displayWord",
                    text = displayWord,
                    score = 206.0 - idx * 3.0,
                    source = "en_bigram"
                )
            }
        }

        // Case 2: Word autocomplete + contraction fix + intelligent casing
        val lowerPrefix = trimmed.lowercase(Locale.ROOT)
        val apostropheCount = lowerPrefix.count { it == '\'' }
        val hasApostrophe = apostropheCount > 0
        val alphaOnlyPrefix = lowerPrefix.filter { it in 'a'..'z' }
        val queryPrefix = alphaOnlyPrefix.ifEmpty { lowerPrefix }

        val outByDedupKey = LinkedHashMap<String, RichCandidate>()

        fun upsertCaseInsensitive(cand: RichCandidate, allowExactCaseVariantKey: String? = null) {
            val key = allowExactCaseVariantKey ?: cand.text.lowercase(Locale.ROOT)
            val prev = outByDedupKey[key]
            if (prev == null || cand.score > prev.score) {
                outByDedupKey[key] = cand
            }
        }

        val contractionFixed = when {
            apostropheCount == 0 -> CONTRACTION_FIXES[lowerPrefix]
            apostropheCount == 1 -> EXPLICIT_APOSTROPHE_CONTRACTIONS[lowerPrefix]
                ?: CONTRACTION_FIXES[alphaOnlyPrefix]?.takeIf {
                    it.equals(lowerPrefix, ignoreCase = true) ||
                        it.replace("'", "").equals(alphaOnlyPrefix, ignoreCase = true) && lowerPrefix.endsWith('\'').not()
                }
            else -> null
        }

        if (contractionFixed != null) {
            val casedContraction = applyCase(contractionFixed, trimmed)
            upsertCaseInsensitive(
                RichCandidate(
                    id = "en_contraction_$casedContraction",
                    text = casedContraction,
                    score = 236.0,
                    source = "en_contraction"
                )
            )
            if (casedContraction != trimmed) {
                val rawDedupKey = if (casedContraction.equals(trimmed, ignoreCase = true)) {
                    "__raw_literal__:$trimmed"
                } else {
                    null
                }
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_raw_$trimmed",
                        text = trimmed,
                        score = 232.0,
                        source = "en_raw"
                    ),
                    allowExactCaseVariantKey = rawDedupKey
                )
            }
        } else {
            upsertCaseInsensitive(
                RichCandidate(
                    id = "en_raw_$trimmed",
                    text = trimmed,
                    score = 230.0,
                    source = "en_raw"
                )
            )
        }

        // Prefix-match contractions (`I'` -> `I'm`, `I'll`, `I've`, `I'd`; `don'` -> `don't`; `doesn` -> `doesn't`)
        if (hasApostrophe) {
            var cIdx = 0
            for (contraction in ORDERED_APOSTROPHE_CANDIDATES) {
                val lowerCand = contraction.lowercase(Locale.ROOT)
                if (lowerCand != lowerPrefix && lowerCand.startsWith(lowerPrefix)) {
                    val cased = applyCase(contraction, trimmed)
                    upsertCaseInsensitive(
                        RichCandidate(
                            id = "en_apos_pref_${cIdx}_$cased",
                            text = cased,
                            score = 234.5 - cIdx * 0.5,
                            source = "en_contraction"
                        )
                    )
                    cIdx++
                }
            }
        } else if (alphaOnlyPrefix.length >= 2) {
            var cIdx = 0
            for ((alphaKey, contraction) in CONTRACTION_FIXES) {
                if (alphaKey.length > alphaOnlyPrefix.length && alphaKey.startsWith(alphaOnlyPrefix)) {
                    val cased = applyCase(contraction, trimmed)
                    val lenDelta = (alphaKey.length - alphaOnlyPrefix.length).coerceAtLeast(0)
                    upsertCaseInsensitive(
                        RichCandidate(
                            id = "en_c_pref_${cIdx}_$cased",
                            text = cased,
                            score = 226.0 - lenDelta * 0.8 - cIdx * 0.2,
                            source = "en_contraction"
                        )
                    )
                    cIdx++
                }
            }
        }

        val lowBound = queryPrefix
        val highBound = queryPrefix + "\uffff"

        withDbs(needBase = true, needUser = true) { bDb, uDb ->
            if (uDb != null && hasExternalWords && queryPrefix.isNotEmpty()) {
                runCatching {
                    uDb.rawQuery(
                        "SELECT code, word, weight FROM external_words WHERE kind = 'en' AND code >= ? AND code < ? ORDER BY weight DESC LIMIT 24",
                        arrayOf(lowBound, highBound)
                    ).use { c ->
                        var idx = 0
                        while (c.moveToNext()) {
                            val dbCode = c.getString(0) ?: continue
                            val dbWord = c.getString(1) ?: continue
                            if (dbWord.isEmpty()) continue
                            val weight = c.getLong(2).coerceAtLeast(1L)
                            val casedWord = applyCase(dbWord, trimmed)
                            val matchesApostrophePrefix = !hasApostrophe ||
                                dbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                            val isExact = dbWord.equals(trimmed, ignoreCase = true) ||
                                (!hasApostrophe && dbCode == queryPrefix)
                            val lenDelta = (dbWord.length - trimmed.length).coerceAtLeast(0)
                            val weightBoost = min(10.0, log10(weight.toDouble()) * 1.5)
                            val baseScore = if (isExact) {
                                if (hasApostrophe) 235.0 else 231.0
                            } else {
                                216.0 + weightBoost - lenDelta * 0.8
                            }
                            val score = if (matchesApostrophePrefix) baseScore else baseScore - 25.0
                            upsertCaseInsensitive(
                                RichCandidate(
                                    id = "en_ext_${idx}_$casedWord",
                                    text = casedWord,
                                    score = score,
                                    source = "external_dict"
                                )
                            )
                            idx++
                        }
                    }
                }
            }

            if (bDb != null && hasEnWords && queryPrefix.isNotEmpty()) {
                runCatching {
                    bDb.rawQuery(
                        "SELECT code, word, weight FROM en_words WHERE code >= ? AND code < ? ORDER BY weight DESC LIMIT 32",
                        arrayOf(lowBound, highBound)
                    ).use { c ->
                        var idx = 0
                        while (c.moveToNext()) {
                            val dbCode = c.getString(0) ?: continue
                            val dbWord = c.getString(1) ?: continue
                            if (dbWord.isEmpty()) continue
                            val weight = c.getLong(2).coerceAtLeast(1L)
                            val casedWord = applyCase(dbWord, trimmed)
                            val matchesApostrophePrefix = !hasApostrophe ||
                                dbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                            val isExact = dbWord.equals(trimmed, ignoreCase = true) ||
                                (!hasApostrophe && dbCode == queryPrefix)
                            val lenDelta = (dbWord.length - trimmed.length).coerceAtLeast(0)
                            val weightBoost = min(10.0, log10(weight.toDouble()) * 1.5)
                            val baseScore = if (isExact) {
                                if (hasApostrophe) 234.0 else 230.0
                            } else {
                                215.0 + weightBoost - lenDelta * 0.8
                            }
                            val score = if (matchesApostrophePrefix) baseScore else baseScore - 25.0
                            upsertCaseInsensitive(
                                RichCandidate(
                                    id = "en_db_${idx}_$casedWord",
                                    text = casedWord,
                                    score = score,
                                    source = "en_lexicon"
                                )
                            )
                            idx++
                        }
                    }
                }
            } else if (queryPrefix.isNotEmpty()) {
                var idx = 0
                for ((fbWord, fbWeight) in FALLBACK_ENGLISH_WORDS) {
                    val fbCode = fbWord.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                    if (fbCode.startsWith(queryPrefix)) {
                        val casedWord = applyCase(fbWord, trimmed)
                        val matchesApostrophePrefix = !hasApostrophe ||
                            fbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                        val isExact = fbWord.equals(trimmed, ignoreCase = true) ||
                            (!hasApostrophe && fbCode == queryPrefix)
                        val lenDelta = (fbWord.length - trimmed.length).coerceAtLeast(0)
                        val weightBoost = min(10.0, log10(fbWeight.toDouble()) * 1.5)
                        val baseScore = if (isExact) {
                            if (hasApostrophe) 234.0 else 230.0
                        } else {
                            215.0 + weightBoost - lenDelta * 0.8
                        }
                        val score = if (matchesApostrophePrefix) baseScore else baseScore - 25.0
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_fb_${idx}_$casedWord",
                                text = casedWord,
                                score = score,
                                source = "en_lexicon"
                            )
                        )
                        idx++
                        if (idx >= 32) break
                    }
                }
            }
        }

        return outByDedupKey.values.sortedByDescending { it.score }.take(limit)
    }

    private fun applyCase(word: String, rawPrefix: String): String {
        if (word.isEmpty() || rawPrefix.isEmpty()) return word
        val lowerWord = word.lowercase(Locale.ROOT)
        val alphaWord = lowerWord.filter { it in 'a'..'z' }
        val base = EXPLICIT_APOSTROPHE_CONTRACTIONS[lowerWord]
            ?: CONTRACTION_FIXES[lowerWord]
            ?: (if (!word.contains('\'')) CONTRACTION_FIXES[alphaWord] else null)
            ?: word

        val letters = rawPrefix.filter { it.isLetter() }
        val isAllCaps = letters.length >= 2 && letters.all { it.isUpperCase() }
        if (isAllCaps) {
            return base.uppercase(Locale.ROOT)
        }

        val firstLetter = letters.firstOrNull()
        val isTitleCase = rawPrefix[0].isUpperCase() ||
            (rawPrefix[0] == '\'' && firstLetter?.isUpperCase() == true)
        if (isTitleCase) {
            return base.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }

        return base
    }

    override fun close() {
        closed = true
        var oldBase: SQLiteDatabase?
        var oldUser: SQLiteDatabase?
        synchronized(dbLock) {
            oldBase = baseDb
            baseDb = null
            baseOpenedLength = -1L
            baseOpenedMtime = -1L
            hasWubiWords = false
            hasCharPinyin = false
            hasEnWords = false
            hasBaseWords = false
            oldUser = userDb
            userDb = null
            hasExternalWords = false
            userCheckedEpoch = -1
        }
        runCatching { oldBase?.close() }
        runCatching { oldUser?.close() }
    }

    private class BaseReverseIndex(
        val wordToLongestWubi: Map<String, String>,
        val pinyinToSingleChars: Map<String, List<String>>
    ) {
        companion object {
            val EMPTY = BaseReverseIndex(emptyMap(), emptyMap())
        }
    }

    companion object {
        private val reverseCacheLock = Any()
        private var cachedReverseKey: String? = null
        private var cachedReverseIndex: BaseReverseIndex? = null

        private val reversePreloadExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "nexime-wubi-reverse-idx").apply { isDaemon = true }
        }

        private data class WeightedChar(val ch: String, val score: Long)

        private fun buildBaseReverseIndex(
            bDb: SQLiteDatabase,
            hasWubi: Boolean,
            hasCharPy: Boolean
        ): BaseReverseIndex {
            val wordToWubi = HashMap<String, String>(140_000)
            val wordToWubiWeight = HashMap<String, Long>(72_000)

            if (hasWubi) {
                runCatching {
                    bDb.rawQuery("SELECT code, word, weight FROM wubi_words", null).use { c ->
                        while (c.moveToNext()) {
                            val wCode = c.getString(0) ?: continue
                            val word = c.getString(1) ?: continue
                            if (wCode.isEmpty() || word.isEmpty()) continue
                            val weight = c.getLong(2).coerceAtLeast(1L)

                            val prevCode = wordToWubi[word]
                            val prevWeight = wordToWubiWeight[word] ?: 0L
                            if (prevCode == null || wCode.length > prevCode.length ||
                                (wCode.length == prevCode.length && weight > prevWeight)
                            ) {
                                wordToWubi[word] = wCode
                            }
                            if (weight > prevWeight) {
                                wordToWubiWeight[word] = weight
                            }
                        }
                    }
                }
            }

            val pyToChars = HashMap<String, List<String>>(512)
            if (hasCharPy) {
                val buckets = HashMap<String, ArrayList<WeightedChar>>(512)
                runCatching {
                    bDb.rawQuery("SELECT ch, readings FROM char_pinyin", null).use { c ->
                        while (c.moveToNext()) {
                            val ch = c.getString(0) ?: continue
                            val readings = c.getString(1) ?: continue
                            if (ch.isEmpty() || readings.isEmpty()) continue

                            val baseWeight = (wordToWubiWeight[ch] ?: 1L).coerceAtLeast(1L)
                            val rawSyls = readings.trim().split(' ', ',', '/', '|', ';', '\t')
                                .map { ExternalDictImporter.normalizePinyinSyllable(it) }
                                .filter { it.isNotEmpty() }
                                .distinct()
                            if (rawSyls.isEmpty()) continue

                            val curatedPrimary = ExternalDictImporter.CURATED_PRIMARY_POLYPHONES[ch]
                            for (syl in rawSyls) {
                                val effectiveScore = when {
                                    rawSyls.size == 1 -> baseWeight
                                    curatedPrimary != null && syl == curatedPrimary -> baseWeight
                                    curatedPrimary != null -> (baseWeight / 24L).coerceAtLeast(1L)
                                    else -> baseWeight
                                }
                                buckets.getOrPut(syl) { ArrayList() }.add(WeightedChar(ch, effectiveScore))
                            }
                        }
                    }
                }
                for ((syl, list) in buckets) {
                    list.sortByDescending { it.score }
                    pyToChars[syl] = list.take(36).map { it.ch }
                }
            }

            return BaseReverseIndex(wordToWubi, pyToChars)
        }

        private val CONTRACTION_FIXES: Map<String, String> = linkedMapOf(
            "i" to "I",
            "im" to "I'm",
            "ill" to "I'll",
            "ive" to "I've",
            "id" to "I'd",
            "dont" to "don't",
            "cant" to "can't",
            "wont" to "won't",
            "isnt" to "isn't",
            "doesnt" to "doesn't",
            "didnt" to "didn't",
            "wouldnt" to "wouldn't",
            "couldnt" to "couldn't",
            "shouldnt" to "shouldn't",
            "havent" to "haven't",
            "hasnt" to "hasn't",
            "hadnt" to "hadn't",
            "arent" to "aren't",
            "wasnt" to "wasn't",
            "werent" to "weren't",
            "thats" to "that's",
            "whats" to "what's",
            "lets" to "let's",
            "youre" to "you're",
            "youve" to "you've",
            "youll" to "you'll",
            "theyre" to "they're",
            "theyve" to "they've",
            "theyll" to "they'll",
            "weve" to "we've",
            "hes" to "he's",
            "shes" to "she's",
            "whos" to "who's",
            "heres" to "here's",
            "theres" to "there's",
            "wheres" to "where's"
        )

        // Contractions and apostrophe words that are unambiguous once the user explicitly types `'`.
        private val EXPLICIT_APOSTROPHE_CONTRACTIONS: Map<String, String> = linkedMapOf(
            "i'm" to "I'm",
            "i'll" to "I'll",
            "i've" to "I've",
            "i'd" to "I'd",
            "it's" to "it's",
            "we're" to "we're",
            "we'll" to "we'll",
            "we'd" to "we'd",
            "he'll" to "he'll",
            "he'd" to "he'd",
            "she'll" to "she'll",
            "she'd" to "she'd",
            "you'd" to "you'd",
            "they'd" to "they'd",
            "o'clock" to "o'clock",
            "ma'am" to "ma'am",
            "y'all" to "y'all"
        )

        private val ORDERED_APOSTROPHE_CANDIDATES: List<String> = run {
            val merged = LinkedHashSet<String>()
            merged.addAll(EXPLICIT_APOSTROPHE_CONTRACTIONS.values)
            for (v in CONTRACTION_FIXES.values) {
                if (v.contains('\'')) merged.add(v)
            }
            merged.toList()
        }

        private val ENGLISH_BIGRAMS: Map<String, List<String>> = mapOf(
            "i" to listOf("am", "have", "think", "will", "need", "would"),
            "im" to listOf("going", "not", "sure", "working", "ready", "happy"),
            "thank" to listOf("you", "goodness"),
            "thanks" to listOf("for", "a", "again"),
            "how" to listOf("are", "to", "about", "much", "many"),
            "what" to listOf("is", "are", "about", "do"),
            "when" to listOf("you", "is", "we", "the", "it"),
            "where" to listOf("is", "are", "do", "can", "to"),
            "why" to listOf("is", "not", "do", "are", "did"),
            "who" to listOf("is", "are", "can"),
            "looking" to listOf("forward", "for", "at"),
            "forward" to listOf("to", "it"),
            "let" to listOf("me", "us", "it"),
            "lets" to listOf("go", "do", "check", "see", "try"),
            "please" to listOf("check", "let", "help", "see"),
            "good" to listOf("morning", "night", "luck", "idea"),
            "have" to listOf("a", "to", "been"),
            "has" to listOf("been", "a", "to", "not"),
            "had" to listOf("a", "to", "been"),
            "can" to listOf("you", "we", "i"),
            "could" to listOf("you", "be", "we", "have"),
            "would" to listOf("you", "like", "be", "have"),
            "should" to listOf("be", "have", "we", "i"),
            "will" to listOf("be", "do", "have", "you"),
            "in" to listOf("the", "order", "addition"),
            "on" to listOf("the", "android", "github"),
            "at" to listOf("the", "least", "all", "first"),
            "to" to listOf("the", "be", "make", "get", "see"),
            "for" to listOf("the", "your", "example", "this", "me"),
            "of" to listOf("the", "course", "this", "all"),
            "with" to listOf("the", "a", "you", "this"),
            "from" to listOf("the", "my", "this", "scratch"),
            "by" to listOf("the", "default", "now"),
            "about" to listOf("the", "this", "it", "that"),
            "is" to listOf("a", "the", "not", "it", "ready"),
            "are" to listOf("you", "the", "not", "we"),
            "was" to listOf("a", "the", "not"),
            "were" to listOf("you", "not", "the"),
            "be" to listOf("able", "sure", "there"),
            "do" to listOf("you", "not", "it", "this"),
            "does" to listOf("not", "it", "this"),
            "did" to listOf("you", "not", "it"),
            "dont" to listOf("have", "know", "worry", "think", "forget"),
            "cant" to listOf("wait", "find", "believe", "see"),
            "it" to listOf("is", "was", "works", "will", "looks"),
            "its" to listOf("a", "not", "working", "good"),
            "this" to listOf("is", "will", "works", "week"),
            "that" to listOf("is", "was", "would", "sounds"),
            "there" to listOf("is", "are", "was", "were"),
            "you" to listOf("are", "can", "have", "need", "know"),
            "we" to listOf("are", "can", "have", "will", "need"),
            "they" to listOf("are", "have", "will", "can"),
            "he" to listOf("is", "was", "has", "will"),
            "she" to listOf("is", "was", "has", "will"),
            "my" to listOf("phone", "name", "code", "side"),
            "your" to listOf("help", "time", "message", "code"),
            "want" to listOf("to", "a", "it"),
            "need" to listOf("to", "a", "more", "help"),
            "going" to listOf("to", "well", "home"),
            "able" to listOf("to", "see"),
            "make" to listOf("sure", "it", "a", "sense"),
            "see" to listOf("you", "if", "the", "below"),
            "talk" to listOf("to", "soon", "later"),
            "take" to listOf("care", "a", "it", "time"),
            "no" to listOf("problem", "worries", "need", "way"),
            "not" to listOf("sure", "yet", "only", "working"),
            "as" to listOf("soon", "well", "expected", "a"),
            "so" to listOf("much", "far", "good", "that"),
            "nice" to listOf("to", "work", "job", "day"),
            "happy" to listOf("birthday", "to", "new"),
            "new" to listOf("version", "branch", "feature", "file"),
            "git" to listOf("status", "commit", "push", "pull", "diff"),
            "android" to listOf("studio", "sdk", "keyboard", "app"),
            "pull" to listOf("request", "changes"),
            "unit" to listOf("test", "tests")
        )

        // Compact Wubi 86 bootstrap table used before `rime_base_words.sqlite` finishes extracting
        private val BOOTSTRAP_WUBI_EXACT: Map<String, List<String>> = linkedMapOf(
            "g" to listOf("一"),
            "ggll" to listOf("一"),
            "gg" to listOf("五"),
            "ggh" to listOf("五"),
            "gghg" to listOf("五"),
            "ggtt" to listOf("五笔"),
            "f" to listOf("地"),
            "d" to listOf("在"),
            "s" to listOf("要"),
            "a" to listOf("工"),
            "aaaa" to listOf("工"),
            "h" to listOf("上"),
            "j" to listOf("是"),
            "k" to listOf("中"),
            "khk" to listOf("中"),
            "l" to listOf("国"),
            "lgyi" to listOf("国"),
            "kl" to listOf("中国"),
            "m" to listOf("同"),
            "t" to listOf("和"),
            "r" to listOf("的"),
            "e" to listOf("有"),
            "w" to listOf("人"),
            "wwww" to listOf("人"),
            "q" to listOf("我"),
            "trnt" to listOf("我"),
            "y" to listOf("主"),
            "u" to listOf("产"),
            "i" to listOf("不"),
            "o" to listOf("为"),
            "p" to listOf("这"),
            "n" to listOf("民"),
            "b" to listOf("了"),
            "v" to listOf("发"),
            "c" to listOf("以"),
            "x" to listOf("经"),
            "wq" to listOf("你"),
            "wqi" to listOf("你"),
            "wqiy" to listOf("你"),
            "vb" to listOf("好"),
            "vbg" to listOf("好"),
            "wqvb" to listOf("你好"),
            "rudj" to listOf("拼音"),
            "lpuu" to listOf("输入法")
        )

        private val BOOTSTRAP_WORD_TO_WUBI: Map<String, String> = mapOf(
            "你" to "wqiy",
            "好" to "vbg",
            "你好" to "wqvb",
            "五" to "gghg",
            "五笔" to "ggtt",
            "一" to "ggll",
            "工" to "aaaa",
            "人" to "wwww",
            "我" to "trnt",
            "中" to "khk",
            "国" to "lgyi",
            "中国" to "kl",
            "拼音" to "rudj",
            "输入法" to "lpuu"
        )

        private val BOOTSTRAP_PINYIN_WORDS: Map<String, List<String>> = mapOf(
            "ni" to listOf("你", "尼", "泥"),
            "hao" to listOf("好", "号", "毫"),
            "nihao" to listOf("你好", "拟好"),
            "wubi" to listOf("五笔", "无比"),
            "pinyin" to listOf("拼音"),
            "zhongguo" to listOf("中国"),
            "shurufa" to listOf("输入法"),
            "ceshi" to listOf("测试")
        )

        // Built-in top-300 high-frequency English words when `en_words` SQLite table is not open yet
        private val FALLBACK_ENGLISH_WORDS: List<Pair<String, Long>> = listOf(
            "the" to 1_000_000L, "be" to 950_000L, "to" to 940_000L, "of" to 930_000L, "and" to 920_000L,
            "a" to 910_000L, "in" to 900_000L, "that" to 890_000L, "have" to 880_000L, "it" to 870_000L,
            "for" to 860_000L, "not" to 850_000L, "on" to 840_000L, "with" to 830_000L, "he" to 820_000L,
            "as" to 810_000L, "you" to 805_000L, "do" to 800_000L, "at" to 795_000L, "this" to 790_000L,
            "but" to 785_000L, "his" to 780_000L, "by" to 775_000L, "from" to 770_000L, "they" to 765_000L,
            "we" to 760_000L, "say" to 755_000L, "her" to 750_000L, "she" to 745_000L, "or" to 740_000L,
            "an" to 735_000L, "will" to 730_000L, "my" to 725_000L, "one" to 720_000L, "all" to 715_000L,
            "would" to 710_000L, "there" to 705_000L, "their" to 700_000L, "what" to 695_000L, "so" to 690_000L,
            "up" to 685_000L, "out" to 680_000L, "if" to 675_000L, "about" to 670_000L, "who" to 665_000L,
            "get" to 660_000L, "which" to 655_000L, "go" to 650_000L, "me" to 645_000L, "when" to 640_000L,
            "make" to 635_000L, "can" to 630_000L, "like" to 625_000L, "time" to 620_000L, "no" to 615_000L,
            "just" to 610_000L, "him" to 605_000L, "know" to 600_000L, "take" to 595_000L, "people" to 590_000L,
            "into" to 585_000L, "year" to 580_000L, "your" to 575_000L, "good" to 570_000L, "some" to 565_000L,
            "could" to 560_000L, "them" to 555_000L, "see" to 550_000L, "other" to 545_000L, "than" to 540_000L,
            "then" to 535_000L, "now" to 530_000L, "look" to 525_000L, "only" to 520_000L, "come" to 515_000L,
            "its" to 510_000L, "over" to 505_000L, "think" to 500_000L, "also" to 495_000L, "back" to 490_000L,
            "after" to 485_000L, "use" to 480_000L, "two" to 475_000L, "how" to 470_000L, "our" to 465_000L,
            "work" to 460_000L, "first" to 455_000L, "well" to 450_000L, "way" to 445_000L, "even" to 440_000L,
            "new" to 435_000L, "want" to 430_000L, "because" to 425_000L, "any" to 420_000L, "these" to 415_000L,
            "give" to 410_000L, "day" to 405_000L, "most" to 400_000L, "us" to 395_000L, "is" to 960_000L,
            "are" to 875_000L, "was" to 865_000L, "were" to 740_000L, "been" to 710_000L, "has" to 730_000L,
            "had" to 720_000L, "did" to 680_000L, "does" to 660_000L, "hello" to 580_000L, "help" to 570_000L,
            "thanks" to 565_000L, "thank" to 560_000L, "please" to 555_000L, "world" to 540_000L, "android" to 530_000L,
            "keyboard" to 510_000L, "input" to 500_000L, "method" to 490_000L, "system" to 485_000L, "model" to 480_000L,
            "local" to 475_000L, "search" to 470_000L, "phone" to 465_000L, "message" to 460_000L, "update" to 455_000L,
            "version" to 450_000L, "check" to 445_000L, "build" to 440_000L, "test" to 435_000L, "code" to 430_000L,
            "file" to 425_000L, "data" to 420_000L, "user" to 415_000L, "name" to 410_000L, "number" to 405_000L,
            "always" to 400_000L, "already" to 395_000L, "again" to 390_000L, "around" to 385_000L, "another" to 380_000L,
            "available" to 375_000L, "actually" to 370_000L, "application" to 365_000L, "before" to 360_000L, "between" to 355_000L,
            "better" to 350_000L, "both" to 345_000L, "business" to 340_000L, "button" to 335_000L, "change" to 330_000L,
            "company" to 325_000L, "complete" to 320_000L, "config" to 315_000L, "context" to 310_000L, "continue" to 305_000L,
            "control" to 300_000L, "create" to 298_000L, "current" to 296_000L, "custom" to 294_000L, "default" to 292_000L,
            "delete" to 290_000L, "design" to 288_000L, "device" to 286_000L, "different" to 284_000L, "dictionary" to 282_000L,
            "display" to 280_000L, "download" to 278_000L, "during" to 276_000L, "each" to 274_000L, "early" to 272_000L,
            "easy" to 270_000L, "email" to 268_000L, "enable" to 266_000L, "engine" to 264_000L, "english" to 262_000L,
            "enough" to 260_000L, "error" to 258_000L, "every" to 256_000L, "everything" to 254_000L, "example" to 252_000L,
            "expect" to 250_000L, "export" to 248_000L, "external" to 246_000L, "family" to 244_000L, "fast" to 242_000L,
            "feature" to 240_000L, "find" to 238_000L, "finish" to 236_000L, "follow" to 234_000L, "format" to 232_000L,
            "forward" to 230_000L, "found" to 228_000L, "free" to 226_000L, "friend" to 224_000L, "full" to 222_000L,
            "function" to 220_000L, "future" to 218_000L, "general" to 216_000L, "github" to 214_000L, "global" to 212_000L,
            "going" to 210_000L, "google" to 208_000L, "great" to 206_000L, "group" to 204_000L, "happy" to 202_000L,
            "having" to 200_000L, "here" to 198_000L, "high" to 196_000L, "history" to 194_000L, "home" to 192_000L,
            "hope" to 190_000L, "hour" to 188_000L, "house" to 186_000L, "however" to 184_000L, "human" to 182_000L,
            "idea" to 180_000L, "image" to 178_000L, "import" to 176_000L, "important" to 174_000L, "include" to 172_000L,
            "index" to 170_000L, "information" to 168_000L, "install" to 166_000L, "instead" to 164_000L, "interface" to 162_000L,
            "internal" to 160_000L, "issue" to 158_000L, "item" to 156_000L, "keep" to 154_000L, "kotlin" to 152_000L,
            "language" to 150_000L, "large" to 148_000L, "last" to 146_000L, "later" to 144_000L, "layout" to 142_000L,
            "learn" to 140_000L, "least" to 138_000L, "leave" to 136_000L, "left" to 134_000L, "less" to 132_000L,
            "level" to 130_000L, "library" to 128_000L, "light" to 126_000L, "line" to 124_000L, "link" to 122_000L,
            "linux" to 120_000L, "list" to 118_000L, "little" to 116_000L, "live" to 114_000L, "load" to 112_000L,
            "long" to 110_000L, "looking" to 108_000L, "love" to 106_000L, "main" to 104_000L, "making" to 102_000L,
            "many" to 100_000L, "market" to 98_000L, "maybe" to 96_000L, "mean" to 94_000L, "memory" to 92_000L,
            "might" to 90_000L, "minute" to 88_000L, "mobile" to 86_000L, "mode" to 84_000L, "moment" to 82_000L,
            "money" to 80_000L, "month" to 79_000L, "more" to 78_000L, "morning" to 77_000L, "move" to 76_000L,
            "much" to 75_000L, "music" to 74_000L, "must" to 73_000L, "native" to 72_000L, "near" to 71_000L,
            "need" to 70_000L, "network" to 69_000L, "never" to 68_000L, "next" to 67_000L, "nice" to 66_000L,
            "night" to 65_000L, "normal" to 64_000L, "nothing" to 63_000L, "object" to 62_000L, "offline" to 61_000L,
            "often" to 60_000L, "once" to 59_000L, "online" to 58_000L, "open" to 57_000L, "option" to 56_000L,
            "order" to 55_000L, "output" to 54_000L, "page" to 53_000L, "part" to 52_000L, "person" to 51_000L,
            "pinyin" to 50_000L, "place" to 49_000L, "plan" to 48_000L, "play" to 47_000L, "plugin" to 46_000L,
            "point" to 45_000L, "possible" to 44_000L, "power" to 43_000L, "present" to 42_000L, "problem" to 41_000L,
            "process" to 40_000L, "product" to 39_000L, "program" to 38_000L, "project" to 37_000L, "provide" to 36_000L,
            "public" to 35_000L, "python" to 34_000L, "query" to 33_000L, "question" to 32_000L, "quick" to 31_000L,
            "quite" to 30_000L, "read" to 29_500L, "ready" to 29_000L, "real" to 28_500L, "really" to 28_000L,
            "reason" to 27_500L, "receive" to 27_000L, "record" to 26_500L, "release" to 26_000L, "remember" to 25_500L,
            "remove" to 25_000L, "report" to 24_500L, "request" to 24_000L, "require" to 23_500L, "result" to 23_000L,
            "return" to 22_500L, "right" to 22_000L, "room" to 21_500L, "running" to 21_000L, "same" to 20_500L,
            "schema" to 20_000L, "school" to 19_800L, "screen" to 19_600L, "script" to 19_400L, "second" to 19_200L,
            "section" to 19_000L, "security" to 18_800L, "select" to 18_600L, "send" to 18_400L, "server" to 18_200L,
            "service" to 18_000L, "setting" to 17_800L, "settings" to 17_600L, "several" to 17_400L, "should" to 17_200L,
            "show" to 17_000L, "side" to 16_800L, "simple" to 16_600L, "since" to 16_400L, "single" to 16_200L,
            "small" to 16_000L, "smart" to 15_800L, "something" to 15_600L, "source" to 15_400L, "space" to 15_200L,
            "special" to 15_000L, "sqlite" to 14_800L, "start" to 14_600L, "state" to 14_400L, "status" to 14_200L,
            "still" to 14_000L, "story" to 13_800L, "string" to 13_600L, "strong" to 13_400L, "studio" to 13_200L,
            "study" to 13_000L, "style" to 12_800L, "support" to 12_600L, "sure" to 12_400L, "switch" to 12_200L,
            "table" to 12_000L, "target" to 11_800L, "team" to 11_600L, "text" to 11_400L, "theme" to 11_200L,
            "thing" to 11_000L, "though" to 10_800L, "three" to 10_600L, "through" to 10_400L, "today" to 10_200L,
            "together" to 10_000L, "tomorrow" to 9_900L, "tonight" to 9_800L, "total" to 9_700L, "touch" to 9_600L,
            "true" to 9_500L, "type" to 9_400L, "under" to 9_300L, "understand" to 9_200L, "until" to 9_100L,
            "using" to 9_000L, "value" to 8_900L, "very" to 8_800L, "video" to 8_700L, "view" to 8_600L,
            "voice" to 8_500L, "wait" to 8_400L, "water" to 8_300L, "week" to 8_200L, "where" to 8_100L,
            "whether" to 8_000L, "while" to 7_900L, "white" to 7_800L, "whole" to 7_700L, "window" to 7_600L,
            "within" to 7_500L, "without" to 7_400L, "word" to 7_300L, "working" to 7_200L, "write" to 7_100L,
            "wubi" to 7_000L, "yesterday" to 6_900L, "young" to 6_800L
        )
    }
}

/**
 * Universal External IME Dictionary Importer supporting:
 * 1. Sogou Cell Lexicon `.scel` (binary `0x1540` Pinyin table + `0x2628`/`0x26C4` UTF-16LE word records)
 * 2. Gboard Personal Dictionary `.zip` (`PK\x03\x04`) & `dictionary.txt` (`# Gboard Dictionary version`)
 * 3. Rime `.dict.yaml` / `.yaml` (Pinyin, Wubi 86, or English with `columns:` detection)
 * 4. Sogou / Baidu / Plain `.txt` word lists (auto UTF-8 / UTF-16LE / UTF-16BE / GB18030 + Hanzi auto-romanization)
 */
object ExternalDictImporter {

    private const val MAX_IMPORT_FILE_BYTES = 64 * 1024 * 1024
    private const val MAX_ZIP_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES = 64 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 64
    private const val MAX_PARSED_ENTRIES = 500_000
    private const val SQLITE_INSERT_BATCH_SIZE = 2_000

    private val JQXY_UMLAUT_REGEX = Regex("([jqxy])v")

    private data class ParsedWordEntry(
        val kind: String,
        val code: String,
        val word: String,
        val weight: Long
    )

    private data class BoundedReadResult(
        val bytes: ByteArray,
        val exceededLimit: Boolean
    )

    private class CharPinyinRomanizer(private val baseSqliteFile: File) {
        private var loaded = false
        private val map = HashMap<String, String>(24_000)

        private fun ensureLoaded() {
            if (loaded) return
            loaded = true
            map.putAll(FALLBACK_CHAR_PINYIN)
            if (baseSqliteFile.exists() && baseSqliteFile.isFile && baseSqliteFile.length() > 0L) {
                runCatching {
                    val opened: SQLiteDatabase? = SQLiteDatabase.openDatabase(
                        baseSqliteFile.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    )
                    opened?.use { db ->
                        ExternalDictSqlHelper.configureConnectionPragmas(db, readOnly = true)
                        if (!ExternalDictSqlHelper.tableExists(db, "char_pinyin")) return@use
                        db.rawQuery("SELECT ch, readings FROM char_pinyin", null).use { c ->
                            while (c.moveToNext()) {
                                val ch = c.getString(0) ?: continue
                                val readings = c.getString(1) ?: continue
                                val primary = extractPrimarySyllable(readings)
                                if (ch.isNotEmpty() && primary.isNotEmpty()) {
                                    map[ch] = primary
                                }
                            }
                        }
                    }
                }
            }
            // Apply curated common polyphone overrides AFTER alphabetical Unihan `char_pinyin`
            // so `信` -> `xin` (not `shen`), `还` -> `hai` (not `fu`), `说` -> `shuo` (not `shui`), etc.
            map.putAll(CURATED_PRIMARY_POLYPHONES)
        }

        private fun extractPrimarySyllable(readings: String): String {
            val firstToken = readings.trim()
                .split(' ', ',', '/', '|', ';', '\t')
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
            return normalizePinyinSyllable(firstToken)
        }

        fun romanizeWord(word: String): String {
            ensureLoaded()
            val sb = StringBuilder()
            var i = 0
            while (i < word.length) {
                val cp = word.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code) {
                    sb.append(cp.toChar().lowercaseChar())
                } else if (!(charCount == 1 && Character.isSurrogate(word[i]))) {
                    val chStr = String(Character.toChars(cp))
                    val py = map[chStr]
                    if (!py.isNullOrEmpty()) {
                        sb.append(py)
                    }
                }
                i += charCount
            }
            return sb.toString()
        }
    }

    fun importDictionaryStream(
        inputStream: InputStream,
        fileName: String,
        baseSqliteFile: File,
        userSqliteFile: File,
        onProgressCount: ((Int) -> Unit)? = null
    ): DictImportSummary {
        val defaultSource = deriveSourceName(fileName)
        val readResult = runCatching {
            inputStream.use { stream ->
                readStreamWithCap(stream, MAX_IMPORT_FILE_BYTES)
            }
        }.getOrElse { err ->
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Unknown",
                sourceName = defaultSource,
                message = "读取词库文件失败: ${err.message ?: "IO Error"}"
            )
        }

        if (readResult.exceededLimit) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Oversized",
                sourceName = defaultSource,
                message = "词库文件体积超出安全上限 (最大 64 MB)"
            )
        }

        val rawBytes = readResult.bytes
        if (rawBytes.isEmpty()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Empty",
                sourceName = defaultSource,
                message = "词库文件为空"
            )
        }

        val lowerFileName = fileName.lowercase(Locale.ROOT)
        val romanizer = CharPinyinRomanizer(baseSqliteFile)

        // 1. Sogou `.scel` binary format
        if (hasScelMagic(rawBytes) || lowerFileName.endsWith(".scel")) {
            return importScelBytes(rawBytes, defaultSource, romanizer, userSqliteFile, onProgressCount)
        }

        // 2. Gboard / IME Dictionary `.zip` (`PK\x03\x04` magic)
        if (hasZipMagic(rawBytes) || lowerFileName.endsWith(".zip")) {
            return importZipBytes(rawBytes, defaultSource, romanizer, userSqliteFile, onProgressCount)
        }

        // Decode text with BOM / UTF-8 / UTF-16 / GB18030 auto-detection & binary rejection
        val (decodedText, detectedCharset) = decodeTextAutoCharset(rawBytes)
        if (decodedText.isBlank()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Text ($detectedCharset)",
                sourceName = defaultSource,
                message = if (detectedCharset == "Binary") {
                    "不支持的二进制文件格式，请选择 .scel / .zip / .dict.yaml / .txt 词库"
                } else {
                    "未在文件中检测到有效词条"
                }
            )
        }

        val trimmedStart = decodedText.trimStart()

        // 3. Gboard `dictionary.txt` plain export
        if (
            trimmedStart.startsWith("# Gboard Dictionary", ignoreCase = true) ||
            lowerFileName == "dictionary.txt" ||
            lowerFileName.endsWith("/dictionary.txt")
        ) {
            val entries = parseGboardTsvText(decodedText, romanizer)
            return persistParsedEntries(
                entries = entries,
                formatName = "Gboard Personal Dictionary",
                sourceName = defaultSource,
                userSqliteFile = userSqliteFile,
                onProgressCount = onProgressCount
            )
        }

        // 4. Rime `.dict.yaml` / `.yaml`
        if (
            lowerFileName.endsWith(".yaml") ||
            lowerFileName.endsWith(".yml") ||
            looksLikeRimeYaml(trimmedStart)
        ) {
            val (rimeSource, entries) = parseRimeDictYaml(decodedText, defaultSource, romanizer)
            return persistParsedEntries(
                entries = entries,
                formatName = "Rime Dict YAML",
                sourceName = rimeSource,
                userSqliteFile = userSqliteFile,
                onProgressCount = onProgressCount
            )
        }

        // 5. Sogou / Baidu / Plain `.txt` word list
        val entries = parsePlainOrImeTxt(decodedText, romanizer)
        return persistParsedEntries(
            entries = entries,
            formatName = "TXT Word List ($detectedCharset)",
            sourceName = defaultSource,
            userSqliteFile = userSqliteFile,
            onProgressCount = onProgressCount
        )
    }

    fun countExternalWords(userSqliteFile: File): Int {
        if (!userSqliteFile.exists() || !userSqliteFile.isFile || userSqliteFile.length() == 0L) {
            return 0
        }
        return runCatching {
            val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                userSqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) ?: return 0
            opened.use { db ->
                ExternalDictSqlHelper.configureConnectionPragmas(db, readOnly = true)
                if (!ExternalDictSqlHelper.tableExists(db, "external_words")) {
                    0
                } else {
                    db.rawQuery("SELECT COUNT(*) FROM external_words", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
                }
            }
        }.getOrDefault(0)
    }

    fun clearExternalWords(userSqliteFile: File) {
        if (!userSqliteFile.exists() || !userSqliteFile.isFile || userSqliteFile.length() == 0L) {
            return
        }
        synchronized(ExternalDictSqlHelper.writeLock) {
            runCatching {
                ExternalDictSqlHelper.runWithBusyRetry {
                    val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                        userSqliteFile.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    ) ?: return@runWithBusyRetry
                    opened.use { db ->
                        ExternalDictSqlHelper.configureAndEnsureSchema(db)
                        db.beginTransactionNonExclusive()
                        try {
                            db.execSQL("DELETE FROM external_words")
                            db.setTransactionSuccessful()
                        } finally {
                            db.endTransaction()
                        }
                    }
                }
                ExternalDictSqlHelper.externalDictEpoch.incrementAndGet()
            }
        }
    }

    private fun readStreamWithCap(input: InputStream, maxBytes: Int): BoundedReadResult {
        val out = ByteArrayOutputStream(min(maxBytes, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val remainingPlusOne = (maxBytes - total) + 1
            val toRead = min(buf.size, remainingPlusOne)
            val n = input.read(buf, 0, toRead)
            if (n < 0) break
            if (n == 0) continue
            if (n > maxBytes - total) {
                return BoundedReadResult(ByteArray(0), exceededLimit = true)
            }
            out.write(buf, 0, n)
            total += n
        }
        return BoundedReadResult(out.toByteArray(), exceededLimit = false)
    }

    private fun drainBoundedBytes(input: InputStream, maxBytes: Int): Int {
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val remainingPlusOne = (maxBytes - total) + 1
            val toRead = min(buf.size, remainingPlusOne)
            val n = input.read(buf, 0, toRead)
            if (n < 0) break
            if (n == 0) continue
            if (n > maxBytes - total) {
                return -1
            }
            total += n
        }
        return total
    }

    // =========================================================================
    // Format 1: Sogou Cell Lexicon `.scel` Binary Parser
    // =========================================================================

    private fun hasScelMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == 0x40.toByte() &&
            bytes[1] == 0x15.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x00.toByte() &&
            (bytes[4] == 0x44.toByte() || bytes[4] == 0x45.toByte()) &&
            bytes[5] == 0x43.toByte() &&
            bytes[6] == 0x53.toByte() &&
            bytes[7] == 0x01.toByte()
    }

    private fun readUint16LE(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || bytes.size - offset < 2) return -1
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt() and 0xFF
        return lo or (hi shl 8)
    }

    private fun isDelTblFooter(bytes: ByteArray, pos: Int, end: Int): Boolean {
        // 12-byte UTF-16LE `DELTBL`: 44 00 45 00 4C 00 54 00 42 00 4C 00
        if (
            end - pos >= 12 &&
            bytes[pos] == 0x44.toByte() && bytes[pos + 1] == 0x00.toByte() &&
            bytes[pos + 2] == 0x45.toByte() && bytes[pos + 3] == 0x00.toByte() &&
            bytes[pos + 4] == 0x4C.toByte() && bytes[pos + 5] == 0x00.toByte() &&
            bytes[pos + 6] == 0x54.toByte() && bytes[pos + 7] == 0x00.toByte() &&
            bytes[pos + 8] == 0x42.toByte() && bytes[pos + 9] == 0x00.toByte() &&
            bytes[pos + 10] == 0x4C.toByte() && bytes[pos + 11] == 0x00.toByte()
        ) {
            return true
        }
        // 6-byte ASCII `DELTBL`
        if (
            end - pos >= 6 &&
            bytes[pos] == 'D'.code.toByte() &&
            bytes[pos + 1] == 'E'.code.toByte() &&
            bytes[pos + 2] == 'L'.code.toByte() &&
            bytes[pos + 3] == 'T'.code.toByte() &&
            bytes[pos + 4] == 'B'.code.toByte() &&
            bytes[pos + 5] == 'L'.code.toByte()
        ) {
            return true
        }
        return false
    }

    private fun extractScelTitleOrNull(bytes: ByteArray): String? {
        val start = 0x130
        val end = min(0x338, bytes.size)
        if (end - start <= 2) return null
        var len = 0
        while (end - start - len >= 2) {
            if (bytes[start + len] == 0.toByte() && bytes[start + len + 1] == 0.toByte()) {
                break
            }
            len += 2
        }
        if (len <= 0) return null
        val raw = runCatching {
            String(bytes, start, len, Charsets.UTF_16LE).trim('\u0000').trim()
        }.getOrNull() ?: return null
        return sanitizeImportedWord(raw).takeIf { it.isNotEmpty() }
    }

    private fun importScelBytes(
        bytes: ByteArray,
        fallbackSource: String,
        romanizer: CharPinyinRomanizer,
        userSqliteFile: File,
        onProgressCount: ((Int) -> Unit)?
    ): DictImportSummary {
        if (!hasScelMagic(bytes)) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Sogou SCEL",
                sourceName = fallbackSource,
                message = "无效的搜狗 .scel 文件头"
            )
        }

        // Sogou `.scel` header flag `0x45` starts the Chinese word table at `0x26C4` (`0x44` at `0x2628`).
        val wordTableOffset = if (bytes[4] == 0x45.toByte()) 0x26C4 else 0x2628
        if (bytes.size < wordTableOffset || bytes.size <= 0x1544) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Sogou SCEL",
                sourceName = fallbackSource,
                message = ".scel 文件长度不完整或已损坏"
            )
        }

        val sourceName = extractScelTitleOrNull(bytes) ?: fallbackSource

        // 1. Parse Pinyin index table at `0x1540` (4-byte header `9D 01 00 00` + entries)
        val pyTable = HashMap<Int, String>(512)
        var pos = 0x1544
        while (wordTableOffset - pos >= 4) {
            val pyIdx = readUint16LE(bytes, pos)
            val pyByteLen = readUint16LE(bytes, pos + 2)
            pos += 4
            if (
                pyIdx < 0 ||
                pyByteLen <= 0 ||
                pyByteLen > 64 ||
                pyByteLen % 2 != 0 ||
                wordTableOffset - pos < pyByteLen
            ) {
                break
            }
            val syl = runCatching {
                String(bytes, pos, pyByteLen, Charsets.UTF_16LE)
            }.getOrDefault("")
            val cleanSyl = normalizePinyinCode(syl)
            if (cleanSyl.isNotEmpty()) {
                pyTable[pyIdx] = cleanSyl
            }
            pos += pyByteLen
        }

        // 2. Parse UTF-16LE word records starting at `wordTableOffset`
        val entries = ArrayList<ParsedWordEntry>()
        pos = wordTableOffset
        val end = bytes.size

        while (end - pos >= 4 && entries.size < MAX_PARSED_ENTRIES) {
            if (isDelTblFooter(bytes, pos, end)) {
                break
            }

            val samePyCount = readUint16LE(bytes, pos)
            val pyIdxByteLen = readUint16LE(bytes, pos + 2)
            pos += 4

            if (
                samePyCount <= 0 ||
                samePyCount > 4096 ||
                pyIdxByteLen <= 0 ||
                pyIdxByteLen > 256 ||
                pyIdxByteLen % 2 != 0 ||
                end - pos < pyIdxByteLen
            ) {
                break
            }

            val pySb = StringBuilder()
            val sylCount = pyIdxByteLen / 2
            var allSylsResolved = sylCount > 0
            for (i in 0 until sylCount) {
                val idx = readUint16LE(bytes, pos + i * 2)
                val mappedSyl = pyTable[idx]
                if (mappedSyl.isNullOrEmpty()) {
                    allSylsResolved = false
                } else {
                    pySb.append(mappedSyl)
                }
            }
            pos += pyIdxByteLen
            val groupPinyin = if (allSylsResolved) pySb.toString() else ""

            var malformedRecord = false
            for (w in 0 until samePyCount) {
                if (end - pos < 2) {
                    malformedRecord = true
                    break
                }
                val wordByteLen = readUint16LE(bytes, pos)
                pos += 2
                if (wordByteLen <= 0 || wordByteLen > 512 || wordByteLen % 2 != 0 || end - pos < wordByteLen) {
                    malformedRecord = true
                    break
                }
                val rawWord = runCatching {
                    String(bytes, pos, wordByteLen, Charsets.UTF_16LE).trim('\u0000').trim()
                }.getOrDefault("")
                pos += wordByteLen

                if (end - pos < 2) {
                    malformedRecord = true
                    break
                }
                val extByteLen = readUint16LE(bytes, pos)
                pos += 2
                if (extByteLen < 0 || extByteLen > 1024 || end - pos < extByteLen) {
                    malformedRecord = true
                    break
                }
                val freq = if (extByteLen >= 2) readUint16LE(bytes, pos).coerceAtLeast(10) else 100
                pos += extByteLen

                val word = sanitizeImportedWord(rawWord)
                if (word.isNotEmpty() && entries.size < MAX_PARSED_ENTRIES) {
                    val code = groupPinyin.ifEmpty { romanizer.romanizeWord(word) }
                    if (code.isNotEmpty()) {
                        entries.add(
                            ParsedWordEntry(
                                kind = "pinyin",
                                code = code,
                                word = word,
                                weight = freq.toLong()
                            )
                        )
                    }
                }
            }
            if (malformedRecord) break
        }

        return persistParsedEntries(
            entries = entries,
            formatName = "Sogou SCEL",
            sourceName = sourceName,
            userSqliteFile = userSqliteFile,
            onProgressCount = onProgressCount
        )
    }

    // =========================================================================
    // Format 2: Gboard Personal Dictionary `.zip` & `dictionary.txt`
    // =========================================================================

    private fun hasZipMagic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    private fun importZipBytes(
        bytes: ByteArray,
        sourceName: String,
        romanizer: CharPinyinRomanizer,
        userSqliteFile: File,
        onProgressCount: ((Int) -> Unit)?
    ): DictImportSummary {
        val allEntries = ArrayList<ParsedWordEntry>()
        var limitExceededMessage: String? = null

        val zipOk = runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var entryCount = 0
                var totalUncompressedBytes = 0L

                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        // Break directly without calling `closeEntry()` so remaining stream is never inflated.
                        limitExceededMessage = ".zip 压缩包内文件数量超出安全上限 ($MAX_ZIP_ENTRIES)"
                        break
                    }
                    if (entry.isDirectory) {
                        continue
                    }

                    val declaredSize = entry.size
                    if (
                        declaredSize > MAX_ZIP_ENTRY_BYTES ||
                        (declaredSize > 0 && totalUncompressedBytes + declaredSize > MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES)
                    ) {
                        limitExceededMessage = ".zip 词库解压体积超出安全上限 (单文件 32 MB / 总计 64 MB)"
                        break
                    }

                    val remainingBudget = (MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES - totalUncompressedBytes)
                        .coerceAtMost(MAX_ZIP_ENTRY_BYTES.toLong())
                        .toInt()
                    if (remainingBudget <= 0) {
                        limitExceededMessage = ".zip 词库累计解压体积超出安全上限 (64 MB)"
                        break
                    }

                    val entryName = entry.name.lowercase(Locale.ROOT)
                    val isSupportedTextEntry = entryName.endsWith(".txt") ||
                        entryName.endsWith(".yaml") ||
                        entryName.endsWith(".yml") ||
                        entryName.endsWith(".tsv")

                    if (!isSupportedTextEntry) {
                        val skipCap = min(remainingBudget, 4 * 1024 * 1024)
                        val drained = drainBoundedBytes(zis, skipCap)
                        if (drained < 0) {
                            limitExceededMessage = ".zip 压缩包含超大非词库文件，已拒绝解压"
                            break
                        }
                        totalUncompressedBytes += drained
                        zis.closeEntry()
                        continue
                    }

                    val readRes = readStreamWithCap(zis, remainingBudget)
                    if (readRes.exceededLimit) {
                        limitExceededMessage = ".zip 词库解压体积超出安全上限 (单文件 32 MB / 总计 64 MB)"
                        break
                    }

                    val entryBytes = readRes.bytes
                    totalUncompressedBytes += entryBytes.size
                    zis.closeEntry()

                    if (entryBytes.isNotEmpty() && allEntries.size < MAX_PARSED_ENTRIES) {
                        val (text, _) = decodeTextAutoCharset(entryBytes)
                        if (text.isNotBlank()) {
                            val trimmedStart = text.trimStart()
                            val parsed = when {
                                entryName.endsWith(".yaml") ||
                                    entryName.endsWith(".yml") ||
                                    looksLikeRimeYaml(trimmedStart) ->
                                    parseRimeDictYaml(text, sourceName, romanizer).second
                                trimmedStart.startsWith("# Gboard Dictionary", ignoreCase = true) ||
                                    entryName == "dictionary.txt" ||
                                    entryName.endsWith("/dictionary.txt") ->
                                    parseGboardTsvText(text, romanizer)
                                else ->
                                    parsePlainOrImeTxt(text, romanizer)
                            }
                            val spaceLeft = MAX_PARSED_ENTRIES - allEntries.size
                            if (spaceLeft > 0) {
                                if (parsed.size <= spaceLeft) {
                                    allEntries.addAll(parsed)
                                } else {
                                    allEntries.addAll(parsed.subList(0, spaceLeft))
                                }
                            }
                        }
                    }
                }
            }
            true
        }.getOrDefault(false)

        if (limitExceededMessage != null) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "ZIP Archive",
                sourceName = sourceName,
                message = limitExceededMessage!!
            )
        }

        if (!zipOk && allEntries.isEmpty()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = "Gboard ZIP",
                sourceName = sourceName,
                message = "无法解压 .zip 词库压缩包"
            )
        }

        return persistParsedEntries(
            entries = allEntries,
            formatName = "Gboard ZIP",
            sourceName = sourceName,
            userSqliteFile = userSqliteFile,
            onProgressCount = onProgressCount
        )
    }

    private fun parseGboardTsvText(
        text: String,
        romanizer: CharPinyinRomanizer
    ): List<ParsedWordEntry> {
        val entries = ArrayList<ParsedWordEntry>()
        val hasGboardHeader = text.lineSequence()
            .take(5)
            .any { it.trim().startsWith("# Gboard Dictionary", ignoreCase = true) }

        for (rawLine in text.lineSequence()) {
            if (entries.size >= MAX_PARSED_ENTRIES) break
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val cols = rawLine.trimEnd('\r', '\n').split('\t')
            var shortcut = ""
            var rawWord = ""

            if (cols.size >= 2) {
                val c0 = cols[0].trim()
                val c1 = cols[1].trim()
                when {
                    c0.isEmpty() && c1.isNotEmpty() -> {
                        rawWord = c1
                        shortcut = ""
                    }
                    c1.isEmpty() && c0.isNotEmpty() -> {
                        rawWord = c0
                        shortcut = ""
                    }
                    containsCjk(c1) && !containsCjk(c0) -> {
                        shortcut = c0
                        rawWord = c1
                    }
                    containsCjk(c0) && !containsCjk(c1) -> {
                        rawWord = c0
                        shortcut = c1
                    }
                    c1.contains(' ') && !c0.contains(' ') -> {
                        shortcut = c0
                        rawWord = c1
                    }
                    c0.contains(' ') && !c1.contains(' ') -> {
                        rawWord = c0
                        shortcut = c1
                    }
                    hasGboardHeader || cols.size >= 3 -> {
                        shortcut = c0
                        rawWord = c1
                    }
                    else -> {
                        rawWord = c0
                        shortcut = c1
                    }
                }
            } else {
                rawWord = trimmed
            }

            val word = sanitizeImportedWord(rawWord)
            if (word.isEmpty()) continue

            if (isAsciiLettersWord(word) || (!containsCjk(word) && word.any { it.isLetter() })) {
                val code = (if (shortcut.isNotEmpty()) shortcut else word)
                    .lowercase(Locale.ROOT)
                    .filter { it in 'a'..'z' }
                if (code.isNotEmpty()) {
                    entries.add(ParsedWordEntry(kind = "en", code = code, word = word, weight = 500L))
                }
            } else {
                val code = if (shortcut.isNotEmpty()) {
                    normalizePinyinCode(shortcut)
                } else {
                    romanizer.romanizeWord(word)
                }
                if (code.isNotEmpty()) {
                    entries.add(ParsedWordEntry(kind = "pinyin", code = code, word = word, weight = 500L))
                }
            }
        }
        return entries
    }

    // =========================================================================
    // Format 3: Rime `.dict.yaml` / `.yaml` Parser
    // =========================================================================

    private fun looksLikeRimeYaml(trimmedStart: String): Boolean {
        if (!trimmedStart.startsWith("---") && !trimmedStart.startsWith("# Rime", ignoreCase = true)) {
            return false
        }
        val head = trimmedStart.take(2048)
        return head.contains("\n...\n") || head.contains("\r\n...\r\n") || head.contains("\nname:")
    }

    private fun parseRimeDictYaml(
        text: String,
        fallbackSource: String,
        romanizer: CharPinyinRomanizer
    ): Pair<String, List<ParsedWordEntry>> {
        val lines = text.lines()
        val headerEndIdx = lines.indexOfFirst { it.trim() == "..." }
        var dictName = ""
        val columns = ArrayList<String>()

        if (headerEndIdx >= 0) {
            var inColumnsBlock = false
            for (i in 0 until headerEndIdx) {
                val raw = lines[i].substringBefore('#').trim()
                if (raw.isEmpty() || raw == "---") continue
                if (raw.startsWith("name:")) {
                    dictName = raw.removePrefix("name:").trim().trim('"', '\'')
                    inColumnsBlock = false
                } else if (raw.startsWith("columns:")) {
                    val rest = raw.removePrefix("columns:").trim()
                    if (rest.startsWith("[") && rest.endsWith("]")) {
                        rest.removeSurrounding("[", "]")
                            .split(',')
                            .map { it.trim().trim('"', '\'').lowercase(Locale.ROOT) }
                            .filter { it.isNotEmpty() }
                            .let { columns.addAll(it) }
                        inColumnsBlock = false
                    } else {
                        inColumnsBlock = true
                    }
                } else if (inColumnsBlock && raw.startsWith("-")) {
                    val colName = raw.removePrefix("-").trim().trim('"', '\'').lowercase(Locale.ROOT)
                    if (colName.isNotEmpty()) columns.add(colName)
                } else if (raw.contains(":")) {
                    inColumnsBlock = false
                }
            }
        }

        val effectiveColumns = if (columns.isNotEmpty()) columns else listOf("text", "code", "weight")
        val textColIdx = effectiveColumns.indexOf("text").let { if (it >= 0) it else 0 }
        val codeColIdx = effectiveColumns.indexOf("code").let {
            if (it >= 0) it else if (textColIdx == 0) 1 else 0
        }
        val weightColIdx = effectiveColumns.indexOf("weight")

        val lowerName = dictName.lowercase(Locale.ROOT)
        val forceWubiByHeader = lowerName.contains("wubi") ||
            lowerName == "wb" ||
            lowerName.startsWith("wb_") ||
            lowerName.endsWith("_wb") ||
            lowerName.contains("86")
        val forcePinyinByHeader = lowerName.contains("pinyin") ||
            lowerName.contains("luna") ||
            lowerName.contains("ice") ||
            lowerName.contains("clover")

        val entries = ArrayList<ParsedWordEntry>()
        val startLine = if (headerEndIdx >= 0) headerEndIdx + 1 else 0

        for (i in startLine until lines.size) {
            if (entries.size >= MAX_PARSED_ENTRIES) break
            val line = lines[i].trimEnd('\r', '\n')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed == "---" || trimmed == "...") continue
            if (headerEndIdx < 0 && !line.contains('\t') && trimmed.contains(":")) continue

            val cols = line.split('\t')
            val word = sanitizeImportedWord(cols.getOrNull(textColIdx)?.trim().orEmpty())
            if (word.isEmpty()) continue

            var rawCode = if (codeColIdx != textColIdx) cols.getOrNull(codeColIdx)?.trim().orEmpty() else ""
            var rawWeight = if (weightColIdx >= 0) cols.getOrNull(weightColIdx)?.trim().orEmpty() else ""

            // Handle 2-column `word\tweight` lines when `code` was omitted in Rime dict
            if (rawCode.isNotEmpty() && rawWeight.isEmpty() && isNumericWeightToken(rawCode)) {
                rawWeight = rawCode
                rawCode = ""
            }
            if (rawWeight.isEmpty() && cols.size >= 3 && weightColIdx < 0) {
                val third = cols.getOrNull(2)?.trim().orEmpty()
                if (isNumericWeightToken(third)) rawWeight = third
            }

            val weight = parseWeightValue(rawWeight, defaultWeight = 150L)

            if (isAsciiLettersWord(word) || (!containsCjk(word) && word.any { it.isLetter() })) {
                val enCode = (if (rawCode.isNotEmpty()) rawCode else word)
                    .lowercase(Locale.ROOT)
                    .filter { it in 'a'..'z' }
                if (enCode.isNotEmpty()) {
                    entries.add(ParsedWordEntry(kind = "en", code = enCode, word = word, weight = weight))
                }
                continue
            }

            if (rawCode.isEmpty()) {
                val autoPy = romanizer.romanizeWord(word)
                if (autoPy.isNotEmpty()) {
                    entries.add(ParsedWordEntry(kind = "pinyin", code = autoPy, word = word, weight = weight))
                }
                continue
            }

            val hasSylSeparators = rawCode.contains(' ') || rawCode.contains('\'')
            val hasExplicitUmlaut = rawCode.contains("u:", ignoreCase = true) ||
                rawCode.contains('ü', ignoreCase = true)
            // Extract pure ASCII letters BEFORE `lue -> lve` / `nue -> nve` normalization so Wubi 86
            // codes containing `lue` or `nue` (e.g. `blue` 阵前, `luer` 甲状腺, `cnue` 马前) stay intact.
            val rawAlpha = rawCode.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            val pinyinNormalized = normalizePinyinCode(rawCode)
            if (rawAlpha.isEmpty() && pinyinNormalized.isEmpty()) continue

            val kind = when {
                forceWubiByHeader -> "wubi"
                forcePinyinByHeader || hasSylSeparators || hasExplicitUmlaut -> "pinyin"
                rawAlpha.length in 1..4 && !isLikelyPinyin(word, pinyinNormalized) -> "wubi"
                else -> "pinyin"
            }
            val finalCode = if (kind == "wubi") rawAlpha else pinyinNormalized
            if (finalCode.isEmpty()) continue
            entries.add(ParsedWordEntry(kind = kind, code = finalCode, word = word, weight = weight))
        }

        val resolvedSource = sanitizeImportedWord(dictName).ifEmpty { fallbackSource }
        return resolvedSource to entries
    }

    // =========================================================================
    // Format 4: Sogou / Baidu / Plain `.txt` Word List Parser + Auto-Charset
    // =========================================================================

    private fun hasKnownBinaryMagic(bytes: ByteArray): Boolean {
        if (bytes.size >= 16) {
            val sqliteHeader = "SQLite format 3\u0000"
            var isSqlite = true
            for (i in 0 until 16) {
                if (bytes[i] != sqliteHeader[i].code.toByte()) {
                    isSqlite = false
                    break
                }
            }
            if (isSqlite) return true
        }
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            // GGUF (`47 47 55 46`), PDF (`%PDF`), ELF (`7F 45 4C 46`), PNG (`89 50 4E 47`), DEX (`dex\n`), RAR (`Rar!`), 7z
            if (b0 == 0x47 && b1 == 0x47 && b2 == 0x55 && b3 == 0x46) return true
            if (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) return true
            if (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) return true
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
            if (b0 == 0x64 && b1 == 0x65 && b2 == 0x78 && b3 == 0x0A) return true
            if (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) return true
            if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
            if (b0 == 0x37 && b1 == 0x7A && b2 == 0xBC && b3 == 0xAF) return true
        }
        if (bytes.size >= 3) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            // JPEG (`FF D8 FF`)
            if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // GZIP (`1F 8B`)
            if (b0 == 0x1F && b1 == 0x8B) return true
        }
        return false
    }

    private fun decodeStrictOrNull(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? {
        return runCatching {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val str = decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
            if (str.indexOf('\u0000') >= 0 || str.indexOf('\uFFFD') >= 0) {
                null
            } else {
                str
            }
        }.getOrNull()
    }

    private fun isPlausibleDecodedText(text: String): Boolean {
        if (text.isEmpty()) return false
        var illegalControlCount = 0
        val sampleLen = min(text.length, 4096)
        for (i in 0 until sampleLen) {
            val ch = text[i]
            if (ch == '\u0000' || ch == '\uFFFD') return false
            if (ch.isISOControl() && ch != '\r' && ch != '\n' && ch != '\t') {
                illegalControlCount++
            }
        }
        return illegalControlCount * 50 <= sampleLen
    }

    private fun decodeTextAutoCharset(bytes: ByteArray): Pair<String, String> {
        if (bytes.isEmpty() || hasKnownBinaryMagic(bytes)) {
            return "" to "Binary"
        }

        // 1. UTF-32LE (`FF FE 00 00`) & UTF-32BE (`00 00 FE FF`) BOMs MUST precede 2-byte UTF-16 BOM checks!
        if (
            bytes.size >= 4 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x00.toByte()
        ) {
            if ((bytes.size - 4) % 4 != 0) return "" to "Binary"
            val utf32Le = runCatching { Charset.forName("UTF-32LE") }.getOrNull() ?: return "" to "Binary"
            val decoded = decodeStrictOrNull(bytes, 4, bytes.size - 4, utf32Le)
            return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-32LE" else "" to "Binary"
        }
        if (
            bytes.size >= 4 &&
            bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0xFE.toByte() &&
            bytes[3] == 0xFF.toByte()
        ) {
            if ((bytes.size - 4) % 4 != 0) return "" to "Binary"
            val utf32Be = runCatching { Charset.forName("UTF-32BE") }.getOrNull() ?: return "" to "Binary"
            val decoded = decodeStrictOrNull(bytes, 4, bytes.size - 4, utf32Be)
            return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-32BE" else "" to "Binary"
        }

        // 2. UTF-8 BOM (`EF BB BF`)
        if (
            bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            val decoded = decodeStrictOrNull(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-8" else "" to "Binary"
        }

        // 3. UTF-16LE BOM (`FF FE`)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            if ((bytes.size - 2) % 2 != 0) return "" to "Binary"
            val decoded = decodeStrictOrNull(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-16LE" else "" to "Binary"
        }

        // 4. UTF-16BE BOM (`FE FF`)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            if ((bytes.size - 2) % 2 != 0) return "" to "Binary"
            val decoded = decodeStrictOrNull(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-16BE" else "" to "Binary"
        }

        // 5. BOM-less UTF-16LE / UTF-16BE detection supporting pure-CJK word lists (including chars
        // with `0x00` low byte like `一` `U+4E00` = `00 4E`, `开` `U+5F00`, `言` `U+8A00`).
        if (bytes.size >= 4 && bytes.size % 2 == 0) {
            val samplePairs = min(bytes.size / 2, 1024)
            var evenZeros = 0
            var oddZeros = 0
            var doubleZeros = 0
            var leNewlinesOrTabs = 0
            var beNewlinesOrTabs = 0

            for (i in 0 until samplePairs) {
                val lo = bytes[i * 2].toInt() and 0xFF
                val hi = bytes[i * 2 + 1].toInt() and 0xFF
                if (lo == 0 && hi == 0) {
                    doubleZeros++
                    break
                }
                if (lo == 0) evenZeros++
                if (hi == 0) oddZeros++
                if (hi == 0 && (lo == 0x0A || lo == 0x0D || lo == 0x09)) {
                    leNewlinesOrTabs++
                }
                if (lo == 0 && (hi == 0x0A || hi == 0x0D || hi == 0x09)) {
                    beNewlinesOrTabs++
                }
            }

            if (doubleZeros == 0) {
                val looksUtf16Le = (oddZeros >= 2 && oddZeros >= evenZeros * 4) ||
                    (leNewlinesOrTabs >= 1 && beNewlinesOrTabs == 0 && oddZeros >= evenZeros)
                if (looksUtf16Le) {
                    val decoded = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_16LE)
                    if (decoded != null && isPlausibleDecodedText(decoded)) {
                        return decoded to "UTF-16LE"
                    }
                }

                val looksUtf16Be = (evenZeros >= 2 && evenZeros >= oddZeros * 4) ||
                    (beNewlinesOrTabs >= 1 && leNewlinesOrTabs == 0 && evenZeros >= oddZeros)
                if (looksUtf16Be) {
                    val decoded = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_16BE)
                    if (decoded != null && isPlausibleDecodedText(decoded)) {
                        return decoded to "UTF-16BE"
                    }
                }
            }
        }

        // 6. Reject raw NUL bytes (`0x00`) before attempting UTF-8 / GB18030 text decoding so
        // arbitrary binary files are never decoded into GB18030 mojibake.
        for (b in bytes) {
            if (b == 0.toByte()) {
                return "" to "Binary"
            }
        }

        // 7. Strict UTF-8 validation; fallback to strict GB18030 (superset of GBK / GB2312)
        val strictUtf8 = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_8)
        if (strictUtf8 != null && isPlausibleDecodedText(strictUtf8)) {
            return strictUtf8 to "UTF-8"
        }

        val gbCharset = runCatching { Charset.forName("GB18030") }
            .recoverCatching { Charset.forName("GBK") }
            .getOrNull() ?: return "" to "Binary"
        val strictGb = decodeStrictOrNull(bytes, 0, bytes.size, gbCharset)
        if (strictGb != null && isPlausibleDecodedText(strictGb)) {
            return strictGb to gbCharset.name()
        }

        return "" to "Binary"
    }

    private val BAIDU_PAREN_REGEX = Regex("^([^\\s()]+)\\(([a-zA-Z'|:üÜ\\s0-9]+)\\)(?:\\s+(\\d+))?$")

    private fun parsePlainOrImeTxt(
        text: String,
        romanizer: CharPinyinRomanizer
    ): List<ParsedWordEntry> {
        val entries = ArrayList<ParsedWordEntry>()

        for (rawLine in text.lineSequence()) {
            if (entries.size >= MAX_PARSED_ENTRIES) break
            val trimmed = rawLine.trim().trimStart('\uFEFF')
            if (
                trimmed.isEmpty() ||
                trimmed.startsWith("#") ||
                trimmed.startsWith(";") ||
                trimmed.startsWith("//")
            ) {
                continue
            }

            // Handle Baidu `你好(ni|hao)` style lines
            BAIDU_PAREN_REGEX.matchEntire(trimmed)?.let { m ->
                val word = sanitizeImportedWord(m.groupValues[1])
                val py = normalizePinyinCode(m.groupValues[2])
                val wt = parseWeightValue(m.groupValues[3], 150L)
                if (word.isNotEmpty() && py.isNotEmpty()) {
                    entries.add(ParsedWordEntry(kind = "pinyin", code = py, word = word, weight = wt))
                    continue
                }
            }

            // Tab-separated lines (`ni'hao\t你好`, `你好\tni hao\t100`, `wqvb\t你好`, `香风智乃\t200`)
            if (trimmed.contains('\t')) {
                val cols = trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                parseTabColumns(cols, romanizer)?.let { entries.add(it) }
                continue
            }

            // Whitespace-separated or single-word lines (`'ni'hao 你好`, `你好 ni hao 100`, `wqvb 你好`, `香风智乃`)
            val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
            parseSpaceTokens(tokens, romanizer)?.let { entries.add(it) }
        }

        return entries
    }

    private fun parseTabColumns(
        cols: List<String>,
        romanizer: CharPinyinRomanizer
    ): ParsedWordEntry? {
        if (cols.isEmpty()) return null
        if (cols.size == 1) {
            return classifySingleWord(cols[0], 150L, romanizer)
        }

        val c0 = cols[0]
        val c1 = cols[1]
        val weight = if (cols.size >= 3) parseWeightValue(cols[2], 150L) else 150L

        // `word\t100`
        if (cols.size == 2 && isNumericWeightToken(c1) && !isNumericWeightToken(c0)) {
            return classifySingleWord(c0, parseWeightValue(c1, 150L), romanizer)
        }

        // `你好\tni hao\t100` or `你好\twqvb`
        if (containsCjk(c0) && !containsCjk(c1)) {
            return buildCodeAndCjkEntry(word = c0, rawCode = c1, weight = weight, romanizer = romanizer)
        }

        // `ni'hao\t你好` or `wqvb\t你好`
        if (!containsCjk(c0) && containsCjk(c1)) {
            return buildCodeAndCjkEntry(word = c1, rawCode = c0, weight = weight, romanizer = romanizer)
        }

        // Both ASCII (`omw\tOn my way` or `hello\thello\t500`)
        if (!containsCjk(c0) && !containsCjk(c1)) {
            val codePart = c0
            val wordPart = sanitizeImportedWord(c1)
            val enCode = codePart.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            if (enCode.isNotEmpty() && wordPart.any { it.isLetter() }) {
                return ParsedWordEntry(kind = "en", code = enCode, word = wordPart, weight = weight)
            }
        }

        return null
    }

    private fun parseSpaceTokens(
        tokens: List<String>,
        romanizer: CharPinyinRomanizer
    ): ParsedWordEntry? {
        if (tokens.isEmpty()) return null
        if (tokens.size == 1) {
            return classifySingleWord(tokens[0], 150L, romanizer)
        }

        var endIdx = tokens.size
        var weight = 150L
        if (endIdx >= 2 && isNumericWeightToken(tokens[endIdx - 1])) {
            weight = parseWeightValue(tokens[endIdx - 1], 150L)
            endIdx--
        }
        if (endIdx == 1) {
            return classifySingleWord(tokens[0], weight, romanizer)
        }

        val active = tokens.subList(0, endIdx)
        val first = active.first()
        val last = active.last()

        // `'ni'hao 你好` or `ni hao 你好` or `wqvb 你好`
        if (containsCjk(last) && active.dropLast(1).all { !containsCjk(it) }) {
            val rawCode = active.dropLast(1).joinToString(" ")
            return buildCodeAndCjkEntry(word = last, rawCode = rawCode, weight = weight, romanizer = romanizer)
        }

        // `你好 ni hao` or `你好 ni'hao` or `你好 wqvb`
        if (containsCjk(first) && active.drop(1).all { !containsCjk(it) }) {
            val rawCode = active.drop(1).joinToString(" ")
            return buildCodeAndCjkEntry(word = first, rawCode = rawCode, weight = weight, romanizer = romanizer)
        }

        // English `word1` or `code word`
        if (active.size == 2 && active.all { isAsciiLettersWord(it) }) {
            val enCode = first.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            val cleanWord = sanitizeImportedWord(last)
            if (enCode.isNotEmpty() && cleanWord.isNotEmpty()) {
                return ParsedWordEntry(kind = "en", code = enCode, word = cleanWord, weight = weight)
            }
        }

        return null
    }

    private fun classifySingleWord(
        token: String,
        weight: Long,
        romanizer: CharPinyinRomanizer
    ): ParsedWordEntry? {
        val cleaned = sanitizeImportedWord(token)
        if (cleaned.isEmpty()) return null
        if (isAsciiLettersWord(cleaned)) {
            val code = cleaned.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            return if (code.isNotEmpty()) {
                ParsedWordEntry(kind = "en", code = code, word = cleaned, weight = weight)
            } else {
                null
            }
        }
        if (containsCjk(cleaned)) {
            val py = romanizer.romanizeWord(cleaned)
            return if (py.isNotEmpty()) {
                ParsedWordEntry(kind = "pinyin", code = py, word = cleaned, weight = weight)
            } else {
                null
            }
        }
        return null
    }

    private fun buildCodeAndCjkEntry(
        word: String,
        rawCode: String,
        weight: Long,
        romanizer: CharPinyinRomanizer
    ): ParsedWordEntry? {
        val cleanWord = sanitizeImportedWord(word)
        val trimmedCode = rawCode.trim()
        if (cleanWord.isEmpty()) return null
        if (trimmedCode.isEmpty()) {
            val py = romanizer.romanizeWord(cleanWord)
            return if (py.isNotEmpty()) {
                ParsedWordEntry(kind = "pinyin", code = py, word = cleanWord, weight = weight)
            } else {
                null
            }
        }
        val hasSylDelim = trimmedCode.contains('\'') || trimmedCode.contains(' ') || trimmedCode.contains('|')
        val hasExplicitUmlaut = trimmedCode.contains("u:", ignoreCase = true) ||
            trimmedCode.contains('ü', ignoreCase = true)
        val rawAlpha = trimmedCode.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        val pinyinNormalized = normalizePinyinCode(trimmedCode)
        if (rawAlpha.isEmpty() && pinyinNormalized.isEmpty()) return null

        val kind = if (
            !hasSylDelim &&
            !hasExplicitUmlaut &&
            rawAlpha.length in 1..4 &&
            !isLikelyPinyin(cleanWord, pinyinNormalized)
        ) {
            "wubi"
        } else {
            "pinyin"
        }
        val finalCode = if (kind == "wubi") rawAlpha else pinyinNormalized
        if (finalCode.isEmpty()) return null
        return ParsedWordEntry(kind = kind, code = finalCode, word = cleanWord, weight = weight)
    }

    // =========================================================================
    // Batched WAL-Friendly SQLite Persistence & Phonetic Classification Helpers
    // =========================================================================

    private fun persistParsedEntries(
        entries: List<ParsedWordEntry>,
        formatName: String,
        sourceName: String,
        userSqliteFile: File,
        onProgressCount: ((Int) -> Unit)?
    ): DictImportSummary {
        if (entries.isEmpty()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = formatName,
                sourceName = sourceName,
                message = "未解析到可导入的词条 ($formatName)"
            )
        }

        // Deduplicate by `(kind, code, word)`, keeping max weight
        val dedup = LinkedHashMap<Triple<String, String, String>, Long>(min(entries.size, MAX_PARSED_ENTRIES))
        for (e in entries) {
            if (dedup.size >= MAX_PARSED_ENTRIES) break
            val cleanWord = sanitizeImportedWord(e.word)
            if (e.code.isEmpty() || cleanWord.isEmpty()) continue
            val key = Triple(e.kind, e.code, cleanWord)
            val prev = dedup[key]
            if (prev == null || e.weight > prev) {
                dedup[key] = e.weight
            }
        }

        if (dedup.isEmpty()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = formatName,
                sourceName = sourceName,
                message = "词条过滤后为空 ($formatName)"
            )
        }

        return runCatching {
            userSqliteFile.parentFile?.mkdirs()
            val allItems = dedup.entries.toList()
            var count = 0

            val opened: SQLiteDatabase = synchronized(ExternalDictSqlHelper.writeLock) {
                ExternalDictSqlHelper.runWithBusyRetry {
                    val db = SQLiteDatabase.openOrCreateDatabase(userSqliteFile, null)
                        ?: error("SQLite open returned null")
                    try {
                        ExternalDictSqlHelper.configureAndEnsureSchema(db)
                        db
                    } catch (t: Throwable) {
                        runCatching { db.close() }
                        throw t
                    }
                }
            }

            opened.use { db ->
                db.compileStatement(
                    "INSERT OR REPLACE INTO external_words(kind, code, word, weight, source_name) VALUES (?, ?, ?, ?, ?)"
                ).use { stmt ->
                    var offset = 0
                    while (offset < allItems.size) {
                        val endOffset = min(offset + SQLITE_INSERT_BATCH_SIZE, allItems.size)
                        // Batch each ~2,000-row chunk in its own short WAL transaction so concurrent
                        // IME user-word / bigram commits never starve or hit `SQLiteDatabaseLockedException`.
                        synchronized(ExternalDictSqlHelper.writeLock) {
                            ExternalDictSqlHelper.runWithBusyRetry {
                                db.beginTransactionNonExclusive()
                                try {
                                    for (idx in offset until endOffset) {
                                        val (triple, weight) = allItems[idx]
                                        stmt.clearBindings()
                                        stmt.bindString(1, triple.first)
                                        stmt.bindString(2, triple.second)
                                        stmt.bindString(3, triple.third)
                                        stmt.bindLong(4, weight)
                                        stmt.bindString(5, sourceName)
                                        stmt.executeInsert()
                                    }
                                    db.setTransactionSuccessful()
                                } finally {
                                    db.endTransaction()
                                }
                            }
                        }
                        count = endOffset
                        offset = endOffset
                        ExternalDictSqlHelper.externalDictEpoch.incrementAndGet()
                        onProgressCount?.invoke(count)
                    }
                }
            }

            DictImportSummary(
                ok = true,
                importedCount = count,
                formatName = formatName,
                sourceName = sourceName,
                message = "成功从 $sourceName ($formatName) 导入 $count 条词库"
            )
        }.getOrElse { err ->
            DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = formatName,
                sourceName = sourceName,
                message = "写入用户词库失败: ${err.message ?: "SQLite Error"}"
            )
        }
    }

    private fun sanitizeImportedWord(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (ch == '\u0000' || ch == '\uFFFD' || ch.isISOControl()) {
                return ""
            }
            val cp = trimmed.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (charCount == 1 && Character.isSurrogate(ch)) {
                return ""
            }
            i += charCount
        }
        return trimmed
    }

    private fun deriveSourceName(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val stripped = when {
            base.lowercase(Locale.ROOT).endsWith(".dict.yaml") -> base.dropLast(".dict.yaml".length)
            base.lowercase(Locale.ROOT).endsWith(".dict.yml") -> base.dropLast(".dict.yml".length)
            base.contains('.') -> base.substringBeforeLast('.')
            else -> base
        }.trim()
        return sanitizeImportedWord(stripped).ifEmpty { "external_dict" }
    }

    internal fun normalizePinyinSyllable(raw: String): String {
        return normalizePinyinCode(raw)
    }

    private fun normalizePinyinCode(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace("u:", "v")
            .replace("ü", "v")
            .replace(JQXY_UMLAUT_REGEX, "$1u")
            .replace("lue", "lve")
            .replace("nue", "nve")
            .filter { it in 'a'..'z' }
    }

    private fun isNumericWeightToken(token: String): Boolean {
        val s = token.trim().trimEnd('%')
        return s.isNotEmpty() && s.all { it.isDigit() || it == '.' } && s.any { it.isDigit() }
    }

    private fun parseWeightValue(raw: String, defaultWeight: Long): Long {
        val cleaned = raw.trim().trimEnd('%')
        if (cleaned.isEmpty()) return defaultWeight
        return cleaned.toDoubleOrNull()?.toLong()?.coerceAtLeast(1L) ?: defaultWeight
    }

    private fun containsCjk(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun countCjkChars(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }

    private fun isCjkCodePoint(cp: Int): Boolean {
        if (cp in 0xD800..0xDFFF) return false
        return cp == 0x3007 ||
            cp in 0x3400..0x4DBF ||
            cp in 0x4E00..0x9FFF ||
            cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2EE5F ||
            cp in 0x2F800..0x2FA1F ||
            cp in 0x30000..0x323AF ||
            Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
    }

    private fun isAsciiLettersWord(text: String): Boolean {
        if (text.isEmpty()) return false
        var hasLetter = false
        for (ch in text) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                hasLetter = true
            } else if (ch != '\'' && ch != '-' && ch != '_') {
                return false
            }
        }
        return hasLetter
    }

    /**
     * Distinguishes short Mandarin Pinyin (`ai`, `xian`, `nihao`, `lue`) from 1..4 letter Wubi 86
     * codes (`g`, `wq`, `wqiy`, `wqvb`, `ggtt`, `blue`) by checking whether `code` partitions into
     * `cjkCount` canonical Mandarin syllables.
     */
    private fun isLikelyPinyin(word: String, alphaCode: String): Boolean {
        val cjkCount = countCjkChars(word)
        if (cjkCount <= 0 || alphaCode.isEmpty()) return false
        if (alphaCode.length > 40) return true
        val validSyls = ShuangpinDecoder.validSyllables

        val n = alphaCode.length
        val maxSyls = cjkCount
        var currentPositions = HashSet<Int>()
        currentPositions.add(0)

        for (step in 0 until maxSyls) {
            val nextPositions = HashSet<Int>()
            for (pos in currentPositions) {
                val maxW = min(6, n - pos)
                for (w in 1..maxW) {
                    val sub = alphaCode.substring(pos, pos + w)
                    if (validSyls.contains(sub)) {
                        nextPositions.add(pos + w)
                    }
                }
            }
            if (nextPositions.isEmpty()) return false
            currentPositions = nextPositions
        }
        return currentPositions.contains(n)
    }

    // Curated high-frequency primary Mandarin readings for polyphones whose Unihan alphabetical
    // reading in `char_pinyin` is rare/archaic (e.g. `信`: `shen` vs `xin`, `还`: `fu` vs `hai`).
    internal val CURATED_PRIMARY_POLYPHONES: Map<String, String> = mapOf(
        "信" to "xin", "说" to "shuo", "还" to "hai", "行" to "xing", "重" to "zhong",
        "长" to "chang", "着" to "zhe", "了" to "le", "的" to "de", "地" to "di",
        "得" to "de", "都" to "dou", "会" to "hui", "觉" to "jue", "大" to "da",
        "车" to "che", "绿" to "lv", "率" to "lv", "好" to "hao", "女" to "nv",
        "便" to "bian", "传" to "chuan", "调" to "tiao", "参" to "can", "差" to "cha",
        "单" to "dan", "解" to "jie", "系" to "xi", "期" to "qi", "数" to "shu",
        "种" to "zhong", "省" to "sheng", "乐" to "le", "亲" to "qin", "似" to "si",
        "识" to "shi", "只" to "zhi", "正" to "zheng", "少" to "shao", "没" to "mei",
        "给" to "gei", "更" to "geng", "要" to "yao", "看" to "kan", "为" to "wei",
        "中" to "zhong", "发" to "fa", "当" to "dang", "应" to "ying", "分" to "fen"
    )

    // Compact built-in Hanzi readings fallback when `baseSqliteFile` (`char_pinyin`) isn't open
    private val FALLBACK_CHAR_PINYIN: Map<String, String> = mapOf(
        "香" to "xiang", "风" to "feng", "智" to "zhi", "乃" to "nai",
        "你" to "ni", "好" to "hao", "我" to "wo", "们" to "men", "的" to "de",
        "一" to "yi", "二" to "er", "三" to "san", "四" to "si", "五" to "wu",
        "六" to "liu", "七" to "qi", "八" to "ba", "九" to "jiu", "十" to "shi",
        "笔" to "bi", "拼" to "pin", "音" to "yin", "混" to "hun", "输" to "shu",
        "入" to "ru", "法" to "fa", "中" to "zhong", "国" to "guo", "人" to "ren",
        "大" to "da", "小" to "xiao", "模" to "mo", "型" to "xing", "词" to "ci",
        "库" to "ku", "搜" to "sou", "狗" to "gou", "百" to "bai", "度" to "du",
        "极" to "ji", "点" to "dian", "王" to "wang", "码" to "ma", "双" to "shuang",
        "鹤" to "he", "墨" to "mo", "奇" to "qi", "自" to "zi", "然" to "ran",
        "微" to "wei", "软" to "ruan", "安" to "an", "卓" to "zhuo", "手" to "shou",
        "机" to "ji", "键" to "jian", "盘" to "pan", "测" to "ce", "试" to "shi",
        "北" to "bei", "京" to "jing", "上" to "shang", "海" to "hai", "深" to "shen",
        "圳" to "zhen", "广" to "guang", "州" to "zhou", "今" to "jin", "天" to "tian",
        "气" to "qi", "真" to "zhen", "是" to "shi", "在" to "zai", "有" to "you",
        "不" to "bu", "了" to "le", "这" to "zhe", "那" to "na", "个" to "ge",
        "和" to "he", "与" to "yu", "或" to "huo", "已" to "yi", "经" to "jing",
        "训" to "xun", "练" to "lian", "完" to "wan", "至" to "zhi", "于" to "yu",
        "如" to "ru", "何" to "he", "细" to "xi", "胞" to "bao", "导" to "dao",
        "出" to "chu", "个" to "ge", "性" to "xing", "化" to "hua", "专" to "zhuan",
        "业" to "ye", "计" to "ji", "算" to "suan", "智" to "zhi", "能" to "neng",
        "开" to "kai", "源" to "yuan", "本" to "ben", "地" to "di", "高" to "gao",
        "速" to "su", "联" to "lian", "想" to "xiang", "英" to "ying", "文" to "wen"
    )
}
