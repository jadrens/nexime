package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * High-speed Wubi 86 (五笔字型) + Pinyin Reverse Lookup + English Word Autocomplete Engine.
 *
 * Never wakes up Qwen3-0.6B (`llama.cpp`), ensuring zero LLM RAM/battery overhead
 * during Wubi or English typing while unifying seamlessly with `external_words`
 * in `user_dict.sqlite`.
 */
class WubiAndEnglishEngine(
    internal val baseSqliteFile: File,
    internal val userSqliteFile: File
) : Closeable {

    internal val dbLock = Any()

    @Volatile
    internal var closed: Boolean = false

    private var baseDb: SQLiteDatabase? = null
    internal var baseOpenedLength: Long = -1L
    internal var baseOpenedMtime: Long = -1L

    @Volatile
    private var hasWubiWords: Boolean = false

    @Volatile
    private var hasCharPinyin: Boolean = false

    @Volatile
    internal var hasEnWords: Boolean = false

    @Volatile
    private var hasBaseWords: Boolean = false

    private var userDb: SQLiteDatabase? = null
    private var userCheckedEpoch: Int = -1

    @Volatile
    internal var hasExternalWords: Boolean = false

    private val extReverseLock = Any()
    private var extReverseCacheKey: String = ""
    private var extReverseEpoch: Int = -1
    private var extReverseBuilt: Boolean = false
    private var extWordToLongestWubi: Map<String, String> = emptyMap()

    internal val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-wubi-io").apply { isDaemon = true }
    }
    private val preloadScheduled = AtomicBoolean(false)
    private val openScheduled = AtomicBoolean(false)
    private val baseReverseBuildScheduled = AtomicBoolean(false)
    private val extReverseBuildScheduled = AtomicBoolean(false)

    init {
        preloadAsync()
    }

    internal fun isOnMainThread(): Boolean {
        return runCatching {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() === main
        }.getOrDefault(false)
    }

    fun preloadAsync() {
        if (closed) return
        if (!preloadScheduled.compareAndSet(false, true)) return
        val scheduled = runCatching {
            ioExecutor.execute {
                try {
                    if (closed) return@execute
                    withDbs(needBase = true, needUser = true) { bDb, uDb ->
                        if (bDb != null && (hasWubiWords || hasCharPinyin)) {
                            getOrBuildBaseReverseIndex(bDb)
                        }
                        if (bDb != null && hasEnWords) {
                            getOrBuildEnglishAutocorrectIndex(bDb)
                        }
                        if (uDb != null && hasExternalWords) {
                            getOrBuildExtReverseMap(uDb)
                        }
                    }
                } finally {
                    preloadScheduled.set(false)
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            preloadScheduled.set(false)
        }
    }

    private fun openDatabasesAsync() {
        if (closed) return
        if (!openScheduled.compareAndSet(false, true)) return
        val scheduled = runCatching {
            ioExecutor.execute {
                try {
                    if (closed) return@execute
                    synchronized(dbLock) {
                        if (!closed) {
                            ensureBaseDbLocked()
                            ensureUserDbLocked()
                        }
                    }
                } finally {
                    openScheduled.set(false)
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            openScheduled.set(false)
        }
    }

    internal fun ensureBaseDbLocked(): SQLiteDatabase? {
        if (closed) return null
        if (isOnMainThread()) {
            val existing = baseDb
            if (existing != null && existing.isOpen) {
                return existing
            }
            openDatabasesAsync()
            return null
        }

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

    internal fun ensureUserDbLocked(): SQLiteDatabase? {
        if (closed) return null
        val currentEpoch = ExternalDictSqlHelper.externalDictEpoch.get()
        if (isOnMainThread()) {
            val existing = userDb
            if (existing != null && existing.isOpen) {
                if (!hasExternalWords || userCheckedEpoch != currentEpoch) {
                    openDatabasesAsync()
                }
                return existing
            }
            openDatabasesAsync()
            return null
        }

        val existsAndNonEmpty = userSqliteFile.exists() && userSqliteFile.isFile && userSqliteFile.length() > 0L
        if (!existsAndNonEmpty) {
            userDb?.let { runCatching { it.close() } }
            userDb = null
            hasExternalWords = false
            userCheckedEpoch = -1
            return null
        }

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

    internal inline fun <T> withDbs(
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
        if (isOnMainThread()) {
            val expectedKey = if (baseOpenedLength > 0L) {
                "${baseSqliteFile.absolutePath}:$baseOpenedLength:$baseOpenedMtime"
            } else {
                null
            }
            synchronized(reverseCacheLock) {
                val cached = cachedReverseIndex
                if (cached != null && (expectedKey == null || cachedReverseKey == expectedKey)) {
                    return cached
                }
            }
            if (!closed && baseReverseBuildScheduled.compareAndSet(false, true)) {
                val scheduled = runCatching {
                    ioExecutor.execute {
                        try {
                            if (!closed) {
                                withDbs(needBase = true, needUser = false) { bgDb, _ ->
                                    if (bgDb != null && (hasWubiWords || hasCharPinyin)) {
                                        getOrBuildBaseReverseIndex(bgDb)
                                    }
                                }
                            }
                        } finally {
                            baseReverseBuildScheduled.set(false)
                        }
                    }
                    true
                }.getOrDefault(false)
                if (!scheduled) {
                    baseReverseBuildScheduled.set(false)
                }
            }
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
        val currentEpoch = ExternalDictSqlHelper.externalDictEpoch.get()
        if (isOnMainThread()) {
            synchronized(extReverseLock) {
                if (extReverseBuilt && extReverseEpoch == currentEpoch) {
                    return extWordToLongestWubi
                }
            }
            if (!closed && extReverseBuildScheduled.compareAndSet(false, true)) {
                val scheduled = runCatching {
                    ioExecutor.execute {
                        try {
                            if (!closed) {
                                withDbs(needBase = false, needUser = true) { _, bgUserDb ->
                                    if (bgUserDb != null && hasExternalWords) {
                                        getOrBuildExtReverseMap(bgUserDb)
                                    }
                                }
                            }
                        } finally {
                            extReverseBuildScheduled.set(false)
                        }
                    }
                    true
                }.getOrDefault(false)
                if (!scheduled) {
                    extReverseBuildScheduled.set(false)
                }
            }
            return emptyMap()
        }

        val key = "${userSqliteFile.absolutePath}:$currentEpoch:${userSqliteFile.length()}:${userSqliteFile.lastModified()}"
        synchronized(extReverseLock) {
            if (extReverseCacheKey == key && extReverseBuilt) {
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
            extReverseEpoch = currentEpoch
            extReverseBuilt = true
            extWordToLongestWubi = map
        }
        return map
    }

    fun queryWubi(
        rawCode: String,
        allowPinyinMix: Boolean,
        limit: Int = 96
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
                        "SELECT word FROM external_words WHERE kind = 'wubi' AND code = ? ORDER BY weight DESC LIMIT 32",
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
                                    score = 248.0 - idx * 0.5,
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
                        arrayOf(code, limit.coerceAtLeast(32).toString())
                    ).use { c ->
                        var idx = 0
                        while (c.moveToNext()) {
                            val word = c.getString(0) ?: continue
                            if (word.isEmpty()) continue
                            val rank = c.getInt(1).coerceAtLeast(0)
                            val exactScore = (245.0 - rank * 1.0).coerceAtLeast(196.0 - idx * 0.15)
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
                            "SELECT code, word FROM external_words WHERE kind = 'wubi' AND code > ? AND code < ? ORDER BY weight DESC LIMIT 24",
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
                                        score = 191.0 - prefixIdx * 0.4,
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
                            "SELECT code, word FROM wubi_words WHERE code > ? AND code < ? ORDER BY weight DESC LIMIT 48",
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
                                        score = 190.0 - bPrefIdx * 0.4,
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
                                        score = 190.0 - bootPrefIdx * 0.5,
                                        source = "wubi_prefix",
                                        consumedSyllables = 1
                                    )
                                )
                                bootPrefIdx++
                                if (bootPrefIdx >= 32) break
                            }
                        }
                        if (bootPrefIdx >= 32) break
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
                    val baseMixScore = if (exactWubiCount == 0) 210.0 else 170.0

                    if (uDb != null && hasExternalWords) {
                        runCatching {
                            uDb.rawQuery(
                                "SELECT word FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT 24",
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
                                            score = (baseMixScore + 2.0) - idx * 0.5,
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
                            val singleCap = limit.coerceAtLeast(64)
                            for (ch in singleChars.take(singleCap)) {
                                val mixScore = (baseMixScore - mixIdx * 0.35).coerceAtLeast(60.0 - mixIdx * 0.05)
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
                            val bwMixCap = min(limit, 48)
                            var bwMixIdx = 0
                            runCatching {
                                bDb.rawQuery(
                                    "SELECT word, rank, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                                    arrayOf(pyKey, maxOf(bwMixCap * 2, 48).toString())
                                ).use { c ->
                                    while (c.moveToNext()) {
                                        val word = c.getString(0) ?: continue
                                        if (word.isEmpty()) continue
                                        val rank = c.getInt(1).coerceAtLeast(0)
                                        val syls = c.getString(2).orEmpty()
                                        if (hasExplicitApos && syls.isNotEmpty() && syls != expectedSylStr) {
                                            continue
                                        }
                                        val mixScore = (baseMixScore - (bwMixIdx + rank) * 0.4)
                                            .coerceAtLeast(80.0 - bwMixIdx * 0.1)
                                        upsert(
                                            RichCandidate(
                                                id = "wb_py_${bwMixIdx}_$word",
                                                text = word,
                                                score = mixScore,
                                                source = "lexicon_exact",
                                                consumedSyllables = 1
                                            )
                                        )
                                        bwMixIdx++
                                        if (bwMixIdx >= bwMixCap) break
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
                    caption = CandidateCaption(R.string.service_reverse_wubi),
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
                revIdx.pinyinToSingleChars[py]?.take(limit.coerceAtLeast(64))?.forEach { ch ->
                    matchedWords.add(ch)
                }
            }

            if (bDb != null && hasBaseWords) {
                val fetchLim = limit.coerceAtLeast(48)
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
                if (matchedWords.size < 8) {
                    runCatching {
                        bDb.rawQuery(
                            "SELECT word, syls FROM base_words WHERE py >= ? AND py < ? ORDER BY weight DESC LIMIT 64",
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
                                if (matchedWords.size >= min(limit, 48)) break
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
                        score = 245.0 - idx * 0.5,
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


    override fun close() {
        closed = true
        val oldBase: SQLiteDatabase?
        val oldUser: SQLiteDatabase?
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
        if (oldBase != null || oldUser != null) {
            val offloaded = runCatching {
                ioExecutor.execute {
                    runCatching { oldBase?.close() }
                    runCatching { oldUser?.close() }
                }
                true
            }.getOrDefault(false)
            if (!offloaded && !isOnMainThread()) {
                runCatching { oldBase?.close() }
                runCatching { oldUser?.close() }
            }
        }
        runCatching { ioExecutor.shutdown() }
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

        internal val enAutocorrectCacheLock = Any()
        internal var cachedEnAutocorrectKey: String? = null
        internal var cachedEnAutocorrectIndex: EnglishAutocorrectIndex? = null
        internal val enAutocorrectBuildScheduled = AtomicBoolean(false)

        internal val FALLBACK_EN_AUTOCORRECT_INDEX: EnglishAutocorrectIndex by lazy {
            EnglishAutocorrectIndex.build(
                rawWords = WUBI_FALLBACK_ENGLISH_WORDS,
                maxWords = 4_000
            )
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
                    // Preserve the full char_pinyin bucket (including rare CJK Ext A-H Hanzi)
                    // instead of truncating at 36 so Wubi reverse-lookup & Wubi-Pinyin mixed mode
                    // can reach complex/rare single characters.
                    pyToChars[syl] = list.map { it.ch }
                }
            }

            return BaseReverseIndex(wordToWubi, pyToChars)
        }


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
    }
}
