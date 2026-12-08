package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * LLM-free NexIME Quanpin & Shuangpin autocorrect (`Spatial QWERTY + Thumb-Transposition +
 * Dual-Stage Shuangpin Lattice`) and Chinese Next-Word / Classical Poetry Next-Clause Prediction
 * (`next_words` + `user_bigrams`).
 */
class PhoneticAutocorrectAndNextWordEngine(
    internal val baseSqliteFile: File,
    internal val userSqliteFile: File
) : Closeable {

    internal val baseLock = Any()
    internal val userLock = Any()

    internal var baseDb: SQLiteDatabase? = null
    private var baseOpenedLength: Long = -1L
    private var baseOpenedMtime: Long = -1L
    internal var userDb: SQLiteDatabase? = null

    @Volatile
    internal var hasBaseWordsTable: Boolean = false

    @Volatile
    internal var hasNextWordsTable: Boolean = false

    @Volatile
    internal var closed: Boolean = false

    @Volatile
    internal var userDbClosed: Boolean = false

    @Volatile
    internal var userBigramsPreloaded: Boolean = false

    @Volatile
    internal var baseOpenScheduled: Boolean = false

    internal val clearGeneration = AtomicLong(0L)
    internal val preInitDeletedPairs = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    internal val preInitDeletedWords = ConcurrentHashMap.newKeySet<String>()

    // Dedicated single-thread daemon executor so DB open/DDL/PRAGMAs/writes never block the Main thread.
    internal val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-phonetic-io").apply { isDaemon = true }
    }

    // In-memory read-through cache for zero-latency user bigram lookups with zero Main-thread SQLite I/O.
    internal val memoryUserBigrams = ConcurrentHashMap<String, ConcurrentHashMap<String, BigramStat>>()

    internal data class BigramStat(val hits: Int, val updatedAt: Long)

    private data class WordHit(
        val word: String,
        val weight: Long,
        val syls: String
    )

    internal data class NextWordHit(
        val rank: Int,
        val word: String,
        val weight: Long
    )

    private data class VariantProbe(
        val altRaw: String,
        val penalty: Double
    )

    companion object {
        private const val MAX_SHUANGPIN_SQLITE_PROBES = 36
        private const val MAX_QUANPIN_SQLITE_PROBES = 32
        internal const val MAX_BIGRAM_WORD_CODEPOINTS = 16
        internal const val MAX_PRELOAD_USER_BIGRAMS = 20_000

        private val PURE_QUANPIN_REGEX = Regex("^[a-z]+$")
        private val PURE_SHUANGPIN_REGEX = Regex("^[a-z;]+$")

        private val INCOMPLETE_INITIALS: Set<String> = setOf(
            "b", "p", "m", "f",
            "d", "t", "n", "l",
            "g", "k", "h",
            "j", "q", "x",
            "r", "z", "c", "s",
            "y", "w",
            "zh", "ch", "sh"
        )

        // Includes Shuangpin zero-initial lead keys ('o', 'a', 'e') on odd keystrokes (e.g. `fho` -> `fhoj` 方案).
        private val SHUANGPIN_ODD_LEADS: Set<String> = INCOMPLETE_INITIALS + setOf("a", "e", "o")

        private val INTERJECTION_ONLY_SYLLABLES: Set<String> = setOf(
            "m", "n", "hm", "hng", "ng"
        )

        private val NASAL_MISSING_VOWELS: CharArray = charArrayOf('i', 'a', 'e', 'o')

        /**
         * Exact 2D QWERTY key coordinates:
         * - Row 0: q(0,0) .. p(9,0)
         * - Row 1: a(0.5,1) .. l(8.5,1) ;(9.5,1)
         * - Row 2: z(1.5,2) .. m(7.5,2)
         */
        private val KEY_COORDS: Map<Char, Pair<Double, Double>> = linkedMapOf(
            'q' to (0.0 to 0.0), 'w' to (1.0 to 0.0), 'e' to (2.0 to 0.0), 'r' to (3.0 to 0.0), 't' to (4.0 to 0.0),
            'y' to (5.0 to 0.0), 'u' to (6.0 to 0.0), 'i' to (7.0 to 0.0), 'o' to (8.0 to 0.0), 'p' to (9.0 to 0.0),
            'a' to (0.5 to 1.0), 's' to (1.5 to 1.0), 'd' to (2.5 to 1.0), 'f' to (3.5 to 1.0), 'g' to (4.5 to 1.0),
            'h' to (5.5 to 1.0), 'j' to (6.5 to 1.0), 'k' to (7.5 to 1.0), 'l' to (8.5 to 1.0), ';' to (9.5 to 1.0),
            'z' to (1.5 to 2.0), 'x' to (2.5 to 2.0), 'c' to (3.5 to 2.0), 'v' to (4.5 to 2.0), 'b' to (5.5 to 2.0),
            'n' to (6.5 to 2.0), 'm' to (7.5 to 2.0)
        )

        private val NEIGHBORS_ALPHA_ONLY: Map<Char, List<Char>> = buildKeyNeighbors(includeSemicolon = false)
        private val NEIGHBORS_WITH_SEMICOLON: Map<Char, List<Char>> = buildKeyNeighbors(includeSemicolon = true)

        private val HORIZONTAL_LEFT_ALPHA: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = -1.0, includeSemicolon = false)
        private val HORIZONTAL_RIGHT_ALPHA: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = 1.0, includeSemicolon = false)
        private val HORIZONTAL_LEFT_SEMI: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = -1.0, includeSemicolon = true)
        private val HORIZONTAL_RIGHT_SEMI: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = 1.0, includeSemicolon = true)

        private fun buildKeyNeighbors(includeSemicolon: Boolean): Map<Char, List<Char>> {
            val keys = if (includeSemicolon) KEY_COORDS.keys else KEY_COORDS.keys.filter { it != ';' }
            val result = LinkedHashMap<Char, List<Char>>(keys.size + 1)

            for (ch in keys) {
                if (ch == ';' && includeSemicolon) {
                    // Mobile Microsoft/Sogou Shuangpin places `;` at Row 2 left (0.2, 2) next to z/a/s
                    // while desktop muscle memory maps `;` right of l/k/p.
                    result[';'] = listOf('l', 'k', 'p', 'z', 'a', 's')
                    continue
                }
                val (x0, y0) = KEY_COORDS.getValue(ch)
                data class NeighborEntry(val key: Char, val rowDelta: Double, val dist: Double)
                val candidates = ArrayList<NeighborEntry>(8)
                for (other in keys) {
                    if (other == ch) continue
                    val (x1, y1) = KEY_COORDS.getValue(other)
                    val d = hypot(x1 - x0, y1 - y0)
                    if (d <= 1.45) {
                        candidates.add(NeighborEntry(other, abs(y1 - y0), d))
                    }
                }
                // Horizontal same-row neighbors (rowDelta == 0.0) strictly precede cross-row neighbors.
                candidates.sortWith(compareBy<NeighborEntry> { it.rowDelta }.thenBy { it.dist })
                val ordered = LinkedHashSet<Char>(candidates.size + 2)
                for (entry in candidates) {
                    ordered.add(entry.key)
                }
                if (includeSemicolon && (ch == 'l' || ch == 'z' || ch == 'a')) {
                    ordered.add(';')
                }
                result[ch] = ordered.toList()
            }

            if (!includeSemicolon) {
                // Allow repairing an accidental `;` tap back to adjacent alpha keys even in non-; schemas.
                result[';'] = listOf('l', 'p', 'k', 'z', 'a')
            }
            return result
        }

        private fun buildHorizontalShiftMap(dxTarget: Double, includeSemicolon: Boolean): Map<Char, Char> {
            val keys = if (includeSemicolon) KEY_COORDS.keys else KEY_COORDS.keys.filter { it != ';' }
            val out = HashMap<Char, Char>(keys.size)
            for (ch in keys) {
                val (x0, y0) = KEY_COORDS[ch] ?: continue
                for (other in keys) {
                    val (x1, y1) = KEY_COORDS[other] ?: continue
                    if (abs(y1 - y0) < 1e-6 && abs((x1 - x0) - dxTarget) < 1e-6) {
                        out[ch] = other
                        break
                    }
                }
            }
            return out
        }

        /**
         * Emergency in-memory lexicon fallback so unit tests or cold startup prior to asset extraction
         * still resolve canonical words instantaneously.
         */
        private val BOOTSTRAP_BASE_WORDS: Map<String, List<WordHit>> = mapOf(
            "nihao" to listOf(
                WordHit("你好", 5328L, "ni hao"),
                WordHit("拟好", 64L, "ni hao")
            ),
            "beijing" to listOf(
                WordHit("背景", 31293L, "bei jing"),
                WordHit("北京", 22789L, "bei jing")
            ),
            "zhiyuruhe" to listOf(
                WordHit("至于如何", 65808L, "zhi yu ru he")
            ),
            "zhiyu" to listOf(
                WordHit("至于", 65808L, "zhi yu"),
                WordHit("治愈", 4879L, "zhi yu")
            ),
            "ruhe" to listOf(
                WordHit("如何", 105429L, "ru he")
            ),
            "chuangqian" to listOf(
                WordHit("窗前", 320L, "chuang qian"),
                WordHit("床前", 285L, "chuang qian")
            ),
            "shuangpin" to listOf(
                WordHit("双拼", 210L, "shuang pin"),
                WordHit("双频", 31L, "shuang pin")
            ),
            "zhongguo" to listOf(
                WordHit("中国", 139769L, "zhong guo")
            ),
            "shanghai" to listOf(
                WordHit("伤害", 18327L, "shang hai"),
                WordHit("上海", 2061L, "shang hai")
            ),
            "yijing" to listOf(
                WordHit("已经", 88420L, "yi jing"),
                WordHit("意境", 3120L, "yi jing")
            ),
            "xunlian" to listOf(
                WordHit("训练", 24600L, "xun lian")
            ),
            "women" to listOf(
                WordHit("我们", 195000L, "wo men")
            ),
            "jintian" to listOf(
                WordHit("今天", 64200L, "jin tian")
            ),
            "xianzai" to listOf(
                WordHit("现在", 92100L, "xian zai")
            ),
            "shenme" to listOf(
                WordHit("什么", 148000L, "shen me")
            ),
            "zenme" to listOf(
                WordHit("怎么", 78500L, "zen me")
            ),
            "keyi" to listOf(
                WordHit("可以", 162000L, "ke yi")
            ),
            "zhege" to listOf(
                WordHit("这个", 118000L, "zhe ge")
            ),
            "yinwei" to listOf(
                WordHit("因为", 86400L, "yin wei")
            ),
            "suoyi" to listOf(
                WordHit("所以", 74200L, "suo yi")
            ),
            "ruguo" to listOf(
                WordHit("如果", 91300L, "ru guo")
            ),
            "feichang" to listOf(
                WordHit("非常", 58900L, "fei chang")
            ),
            "xiexie" to listOf(
                WordHit("谢谢", 32400L, "xie xie")
            )
        )

        /**
         * Single-syllable high-frequency characters for 1-syllable Quanpin g/h repairs
         * (e.g. `shuan -> shuang`, `chuan -> chuang`, `zhon -> zhong`) since `base_words`
         * stores multi-character words.
         */
        private val SINGLE_SYLLABLE_TOP_CHARS: Map<String, List<WordHit>> = mapOf(
            "shuang" to listOf(WordHit("双", 2600L, "shuang"), WordHit("爽", 1800L, "shuang")),
            "chuang" to listOf(WordHit("床", 2400L, "chuang"), WordHit("窗", 2100L, "chuang")),
            "zhuang" to listOf(WordHit("装", 3200L, "zhuang"), WordHit("状", 2100L, "zhuang")),
            "zhong" to listOf(WordHit("中", 9500L, "zhong"), WordHit("重", 4200L, "zhong")),
            "shang" to listOf(WordHit("上", 9200L, "shang"), WordHit("商", 2800L, "shang")),
            "zhang" to listOf(WordHit("张", 5400L, "zhang"), WordHit("长", 4800L, "zhang")),
            "chang" to listOf(WordHit("长", 5200L, "chang"), WordHit("常", 4600L, "chang")),
            "cheng" to listOf(WordHit("成", 6200L, "cheng"), WordHit("城", 3400L, "cheng")),
            "sheng" to listOf(WordHit("生", 6800L, "sheng"), WordHit("声", 3500L, "sheng")),
            "zheng" to listOf(WordHit("正", 5800L, "zheng"), WordHit("整", 2900L, "zheng")),
            "huang" to listOf(WordHit("黄", 3400L, "huang"), WordHit("皇", 1900L, "huang")),
            "guang" to listOf(WordHit("光", 4600L, "guang"), WordHit("广", 3100L, "guang")),
            "xiang" to listOf(WordHit("想", 7400L, "xiang"), WordHit("向", 5600L, "xiang")),
            "jiang" to listOf(WordHit("将", 5800L, "jiang"), WordHit("讲", 3300L, "jiang")),
            "qiang" to listOf(WordHit("强", 4500L, "qiang"), WordHit("抢", 1900L, "qiang")),
            "liang" to listOf(WordHit("两", 6400L, "liang"), WordHit("亮", 2700L, "liang"))
        )


        /**
         * Exponential half-life (21-day) + short-term session recency (6-hour) decay for learned `user_bigrams`.
         */
        internal fun computeRecencyDecayedWeight(
            hits: Int,
            updatedAtMs: Long,
            nowMs: Long = System.currentTimeMillis()
        ): Double {
            val ageMs = (nowMs - updatedAtMs).coerceAtLeast(0L)
            val ageHours = ageMs / 3_600_000.0
            val ageDays = ageHours / 24.0
            return hits.coerceAtLeast(1) * 0.5.pow(ageDays / 21.0) + 2.5 * exp(-ageHours / 6.0)
        }
    }

    init {
        openDatabasesAsync()
    }

    internal fun isOnMainThread(): Boolean {
        return runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        }.getOrDefault(false)
    }

    private fun openDatabasesAsync() {
        baseOpenScheduled = true
        runCatching {
            ioExecutor.execute {
                if (closed) return@execute
                ensureBaseDbOpen()
                val sqlite = ensureUserDbOpen()
                if (sqlite != null && !closed) {
                    preloadUserBigrams(sqlite)
                }
                userBigramsPreloaded = true
                preInitDeletedPairs.clear()
                preInitDeletedWords.clear()
            }
        }
    }

    internal fun ensureBaseDbOpen(): SQLiteDatabase? {
        synchronized(baseLock) {
            return ensureBaseDbOpenLocked()
        }
    }

    internal fun ensureBaseDbOpenLocked(): SQLiteDatabase? {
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
            hasBaseWordsTable = false
            hasNextWordsTable = false
        }

        if (!existsAndNonEmpty) return null

        return runCatching {
            val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                baseSqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) ?: return null
            try {
                val baseExists = tableExists(opened, "base_words")
                val nextExists = tableExists(opened, "next_words")
                hasBaseWordsTable = baseExists
                hasNextWordsTable = nextExists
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

    internal inline fun <T> withBaseDb(block: (SQLiteDatabase?) -> T): T {
        val onMain = isOnMainThread()
        val dbRef: SQLiteDatabase? = synchronized(baseLock) {
            if (closed) {
                null
            } else {
                val opened = if (onMain) {
                    // Never execute openDatabase() or filesystem stat() on the Main thread.
                    val existing = baseDb
                    if (existing != null && existing.isOpen) {
                        existing
                    } else {
                        if (!baseOpenScheduled) {
                            baseOpenScheduled = true
                            runCatching { ioExecutor.execute { if (!closed) ensureBaseDbOpen() } }
                        }
                        null
                    }
                } else {
                    ensureBaseDbOpenLocked()
                }
                if (opened != null) {
                    val acquired = runCatching {
                        opened.acquireReference()
                        true
                    }.getOrDefault(false)
                    if (acquired) opened else null
                } else {
                    null
                }
            }
        }
        return try {
            block(dbRef)
        } finally {
            if (dbRef != null) {
                runCatching { dbRef.releaseReference() }
            }
        }
    }

    internal fun tableExists(sqlite: SQLiteDatabase, tableName: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(tableName)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    internal fun indexExists(sqlite: SQLiteDatabase, indexName: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1",
                arrayOf(indexName)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    internal inline fun execSqlWithBusyRetry(maxAttempts: Int = 3, block: () -> Unit) {
        var attempt = 0
        while (true) {
            try {
                block()
                return
            } catch (e: SQLiteException) {
                attempt++
                val isBusy = e is SQLiteDatabaseLockedException ||
                    e.message?.contains("locked", ignoreCase = true) == true ||
                    e.message?.contains("busy", ignoreCase = true) == true
                if (!isBusy || attempt >= maxAttempts) {
                    throw e
                }
                try {
                    Thread.sleep(15L * attempt)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        }
    }

    private fun lowercasePreservingLength(text: String, umlautReplacement: Char = 'v'): String {
        if (text.isEmpty()) return text
        val out = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            out[i] = when {
                ch in 'A'..'Z' -> (ch.code + 32).toChar()
                ch == 'ü' || ch == 'Ü' -> umlautReplacement
                else -> ch.lowercaseChar()
            }
        }
        return String(out)
    }

    private fun isValidMandarinSyllable(syl: String, multiSyllable: Boolean = true): Boolean {
        if (syl !in ShuangpinDecoder.validSyllables) return false
        if (multiSyllable && syl in INTERJECTION_ONLY_SYLLABLES) return false
        return true
    }

    /**
     * LLM-free NexIME Pinyin & Shuangpin autocorrect (< 2.5ms budget).
     * Handles both Quanpin (spatial fat-finger neighbor substitution, adjacent key transposition,
     * missing g/h) AND Shuangpin (Stage A: invalid 2-key pair neighbor repair e.g. `bzk;` -> `bzj;` 北京;
     * Stage B: valid-pair low-prior rescue & thumb-swap e.g. `nihl` -> `nihk` 你好, `inhk` -> `nihk` 你好,
     * `viyurugw` -> `viyuruhe` 至于如何).
     */
    fun queryAutocorrect(
        rawInput: String,
        schemaId: String,
        expanded: ExpandedInput,
        existingTopRawWeight: Long = 0L,
        limit: Int = 6
    ): List<RichCandidate> {
        if (closed || limit <= 0 || rawInput.isEmpty() || expanded.syllables.isEmpty()) {
            return emptyList()
        }
        val schema = ShuangpinDecoder.getSchema(schemaId)
        return when (schema.type) {
            SchemaType.SHUANGPIN -> queryShuangpinAutocorrect(
                rawInput = rawInput,
                schema = schema,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = limit
            )
            SchemaType.QUANPIN -> queryQuanpinAutocorrect(
                rawInput = rawInput,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = limit
            )
            SchemaType.WUBI, SchemaType.JAPANESE -> emptyList()
            SchemaType.T9 -> emptyList()
        }
    }

    private fun queryShuangpinAutocorrect(
        rawInput: String,
        schema: SchemaDefinition,
        expanded: ExpandedInput,
        existingTopRawWeight: Long,
        limit: Int
    ): List<RichCandidate> {
        if (
            rawInput.length !in 2..12 ||
            rawInput.contains('/') ||
            rawInput.contains('=') ||
            rawInput.contains('[') ||
            rawInput.contains('`') ||
            rawInput.contains('\'')
        ) {
            return emptyList()
        }
        val umlautChar = if (schema.id == "microsoft" || schema.id == "sogou") 'y' else 'v'
        val raw = lowercasePreservingLength(rawInput, umlautChar)
        if (!PURE_SHUANGPIN_REGEX.matches(raw)) return emptyList()

        val rawSpanCount = if (expanded.spans.isNotEmpty()) expanded.spans.size else expanded.syllables.size
        if (rawSpanCount == 0) return emptyList()

        val expectedSyls = (raw.length + 1) / 2
        val hasOddTrailing = raw.length % 2 == 1
        val multiSyl = expectedSyls > 1

        var hasInvalidRawSyllable = false
        val invalidIndices = LinkedHashSet<Int>()

        if (!schema.usesSemicolon && raw.contains(';')) {
            // Accidental `;` in non-semicolon schemas (`xiaohe`, `moqi`, `ziranma`) collapses
            // `expanded.spans` into a single raw token; pinpoint `;` and any invalid 2-key pairs.
            hasInvalidRawSyllable = true
            for (pos in raw.indices) {
                if (raw[pos] == ';') {
                    invalidIndices.add(pos)
                }
            }
            val pairCount = raw.length / 2
            for (p in 0 until pairCount) {
                val idx0 = p * 2
                val idx1 = idx0 + 1
                if (raw[idx0] == ';' || raw[idx1] == ';') continue
                val pairSyl = ShuangpinDecoder.expandInputBySchema(raw.substring(idx0, idx1 + 1), schema.id)
                    .syllables.firstOrNull()
                if (pairSyl == null || !isValidMandarinSyllable(pairSyl, multiSyllable = multiSyl)) {
                    invalidIndices.add(idx0)
                    invalidIndices.add(idx1)
                }
            }
            if (hasOddTrailing && raw.last() != ';') {
                val tailSyl = ShuangpinDecoder.expandInputBySchema(raw.last().toString(), schema.id)
                    .syllables.firstOrNull()
                if (tailSyl == null || tailSyl !in SHUANGPIN_ODD_LEADS) {
                    invalidIndices.add(raw.lastIndex)
                }
            }
        } else {
            val rawMultiSyl = expanded.syllables.size > 1
            for (idx in expanded.syllables.indices) {
                val syl = expanded.syllables[idx]
                val isTrailingOddLead = hasOddTrailing &&
                    idx == expanded.syllables.lastIndex &&
                    syl in SHUANGPIN_ODD_LEADS
                if (!isTrailingOddLead && !isValidMandarinSyllable(syl, multiSyllable = rawMultiSyl)) {
                    hasInvalidRawSyllable = true
                    val span = expanded.spans.getOrNull(idx)
                    if (span != null) {
                        for (pos in span.rawStart.coerceAtLeast(0) until min(raw.length, span.rawEnd)) {
                            invalidIndices.add(pos)
                        }
                    }
                }
            }
            // In semicolon schemas (`microsoft`, `sogou`), an odd trailing `;` (e.g. `nihk;`) is
            // absorbed into the preceding span's `rawEnd` by `ShuangpinDecoder`; flag it as invalid.
            if (schema.usesSemicolon && hasOddTrailing && raw.endsWith(';')) {
                hasInvalidRawSyllable = true
                invalidIndices.add(raw.lastIndex)
            }
        }

        // Never hijack unfinished odd-keystroke inputs (e.g. `nit`, `fho`, `fha`), valid 1-syllable
        // 2-key Shuangpin inputs, or valid Xiaohe shorthand phrases (`xhfzvn`, `jttqvhhc`).
        if (!hasInvalidRawSyllable && (hasOddTrailing || expectedSyls < 2 || expanded.syllables.size != expectedSyls)) {
            return emptyList()
        }
        if (!hasInvalidRawSyllable && existingTopRawWeight >= 1500L) {
            return emptyList()
        }

        val neighborsMap = if (schema.usesSemicolon) NEIGHBORS_WITH_SEMICOLON else NEIGHBORS_ALPHA_ONLY
        val bestVariantPenalty = LinkedHashMap<String, Double>(64)

        fun registerVariant(candidate: String, penalty: Double) {
            if (candidate == raw) return
            val prev = bestVariantPenalty[candidate]
            if (prev == null || penalty < prev) {
                bestVariantPenalty[candidate] = penalty
            }
        }

        // 1a. Priority Stage A: 1-key spatial neighbor inside invalid 2-key pairs (penalty 1.2)
        if (invalidIndices.isNotEmpty()) {
            for (pos in invalidIndices) {
                val orig = raw[pos]
                val neighbors = neighborsMap[orig].orEmpty()
                for (nb in neighbors) {
                    registerVariant(replaceCharAt(raw, pos, nb), 1.2)
                }
            }
        }

        // 1b. Adjacent key transpositions swap(i, i + 1) (penalty 1.8)
        for (i in 0 until raw.length - 1) {
            if (raw[i] != raw[i + 1]) {
                registerVariant(swapAdjacent(raw, i), 1.8)
            }
        }

        // 1c. Stage B: Horizontal same-row neighbor substitutions across all positions first,
        // followed by close cross-row neighbors (penalty 2.4).
        for (pass in 0..1) {
            for (pos in raw.indices) {
                if (pos in invalidIndices) continue
                val orig = raw[pos]
                val origCoord = KEY_COORDS[orig]
                val neighbors = neighborsMap[orig].orEmpty()
                for (nb in neighbors) {
                    val nbCoord = KEY_COORDS[nb]
                    val isSameRow = origCoord != null && nbCoord != null && abs(origCoord.second - nbCoord.second) < 1e-6 && nb != ';'
                    val isPrioritySemi = schema.usesSemicolon && (orig == ';' || nb == ';')
                    val inFirstPass = isSameRow || isPrioritySemi
                    if ((pass == 0 && inFirstPass) || (pass == 1 && !inFirstPass)) {
                        registerVariant(replaceCharAt(raw, pos, nb), 2.4)
                    }
                }
            }
        }

        // 1d. Coherent 2-key pair horizontal hand-shift (e.g. `viyurugw` -> `viyuruhe` where `gw` shifted left of `he`, penalty 2.4)
        val leftMap = if (schema.usesSemicolon) HORIZONTAL_LEFT_SEMI else HORIZONTAL_LEFT_ALPHA
        val rightMap = if (schema.usesSemicolon) HORIZONTAL_RIGHT_SEMI else HORIZONTAL_RIGHT_ALPHA
        val pairCount = raw.length / 2
        for (p in pairCount - 1 downTo 0) {
            val idx0 = p * 2
            val idx1 = idx0 + 1
            val c0 = raw[idx0]
            val c1 = raw[idx1]
            val r0 = rightMap[c0]
            val r1 = rightMap[c1]
            if (r0 != null && r1 != null) {
                val chars = raw.toCharArray()
                chars[idx0] = r0
                chars[idx1] = r1
                registerVariant(String(chars), 2.4)
            }
            val l0 = leftMap[c0]
            val l1 = leftMap[c1]
            if (l0 != null && l1 != null) {
                val chars = raw.toCharArray()
                chars[idx0] = l0
                chars[idx1] = l1
                registerVariant(String(chars), 2.4)
            }
        }

        val orderedVariants = bestVariantPenalty.entries
            .sortedBy { it.value }
            .map { VariantProbe(it.key, it.value) }

        return withBaseDb { sqlite ->
            val rawExactWeight = if (!hasInvalidRawSyllable) {
                queryExactBaseWords(
                    sqlite = sqlite,
                    pyClean = expanded.syllables.joinToString(""),
                    expectedSylStr = expanded.syllables.joinToString(" "),
                    limit = 1
                ).firstOrNull()?.weight ?: 0L
            } else {
                0L
            }
            val rawCompoundWeight = if (!hasInvalidRawSyllable && expanded.syllables.size == 4 && !hasOddTrailing) {
                queryTwoByTwoCompound(sqlite, expanded.syllables)?.weight ?: 0L
            } else {
                0L
            }
            val effectiveRawWeight = maxOf(
                existingTopRawWeight.coerceAtLeast(0L),
                rawExactWeight,
                rawCompoundWeight
            )
            if (!hasInvalidRawSyllable && effectiveRawWeight >= 1500L) {
                return@withBaseDb emptyList()
            }

            val resultsByText = LinkedHashMap<String, RichCandidate>()
            var sqliteProbes = 0

            for ((altRaw, editPenalty) in orderedVariants) {
                if (sqliteProbes >= MAX_SHUANGPIN_SQLITE_PROBES) break

                val altExp = ShuangpinDecoder.expandInputBySchema(altRaw, schema.id)
                if (altExp.syllables.size != expectedSyls) continue
                if (!hasInvalidRawSyllable && altExp.syllables == expanded.syllables) continue

                var allValid = true
                for (idx in altExp.syllables.indices) {
                    val syl = altExp.syllables[idx]
                    val allowOddInit = hasOddTrailing && idx == expectedSyls - 1 && syl in SHUANGPIN_ODD_LEADS
                    if (!allowOddInit && !isValidMandarinSyllable(syl, multiSyllable = multiSyl)) {
                        allValid = false
                        break
                    }
                }
                if (!allValid) continue

                sqliteProbes++
                val hits = queryCandidateWordsForSyllables(
                    sqlite = sqlite,
                    syllables = altExp.syllables,
                    hasOddTrailingInitial = hasOddTrailing && expectedSyls >= 2 && altExp.syllables.last() in SHUANGPIN_ODD_LEADS,
                    schemaId = schema.id,
                    rawCompoundWeight = rawCompoundWeight,
                    allowSingleSyllableFallback = false,
                    limit = 2
                )
                if (hits.isEmpty()) continue

                val commentText = "纠 ${altExp.inlinePreedit}"
                for ((rankIdx, hit) in hits.withIndex()) {
                    val w = hit.weight
                    val score = if (hasInvalidRawSyllable) {
                        if (w < 50L) continue
                        192.0 + log10(w.toDouble()) * 2.5 - editPenalty * 3.0 - rankIdx * 0.2
                    } else {
                        if (effectiveRawWeight >= 1500L || w < 1200L) continue
                        val margin = log10(w.toDouble()) - log10((effectiveRawWeight + 1L).toDouble())
                        if (margin < 1.6) continue
                        val base = if (effectiveRawWeight == 0L) 189.0 else 174.0
                        base + log10(w.toDouble()) * 2.2 - editPenalty * 2.5 - rankIdx * 0.2
                    }

                    val cand = RichCandidate(
                        id = "ac_sp_${altRaw}_${rankIdx}_${hit.word}",
                        text = hit.word,
                        comment = commentText,
                        score = score,
                        source = "lexicon_autocorrect",
                        consumedSyllables = rawSpanCount
                    )
                    val prev = resultsByText[cand.text]
                    if (prev == null || cand.score > prev.score) {
                        resultsByText[cand.text] = cand
                    }
                }
            }

            resultsByText.values
                .sortedByDescending { it.score }
                .take(limit)
        }
    }

    private fun queryQuanpinAutocorrect(
        rawInput: String,
        expanded: ExpandedInput,
        existingTopRawWeight: Long,
        limit: Int
    ): List<RichCandidate> {
        if (rawInput.length !in 3..16) return emptyList()
        val raw = lowercasePreservingLength(rawInput, 'v')
        if (!PURE_QUANPIN_REGEX.matches(raw)) return emptyList()

        val rawSpanCount = if (expanded.spans.isNotEmpty()) expanded.spans.size else expanded.syllables.size
        if (rawSpanCount == 0) return emptyList()

        val rawMultiSyl = expanded.syllables.size > 1
        var hasInvalidRawSyllable = false
        val priorityPositions = LinkedHashSet<Int>()

        for (span in expanded.spans) {
            val syl = span.syllable
            val suspiciousSingleConsonant = syl.length == 1 && syl != "a" && syl != "e" && syl != "o"
            if (suspiciousSingleConsonant || !isValidMandarinSyllable(syl, multiSyllable = rawMultiSyl)) {
                hasInvalidRawSyllable = true
                val start = (span.rawStart - 1).coerceAtLeast(0)
                val end = min(raw.lastIndex, span.rawEnd)
                for (pos in start..end) {
                    priorityPositions.add(pos)
                }
            }
        }

        val bestVariantPenalty = LinkedHashMap<String, Double>(64)

        fun registerVariant(candidate: String, penalty: Double) {
            if (candidate == raw || candidate.length !in 2..18) return
            val prev = bestVariantPenalty[candidate]
            if (prev == null || penalty < prev) {
                bestVariantPenalty[candidate] = penalty
            }
        }

        // 1. Missing / extra `g` or `h` (penalty 1.4)
        for (i in raw.indices) {
            val c = raw[i]
            if (c == 'n' && (i == raw.lastIndex || raw[i + 1] != 'g')) {
                // Missing `g` after `n` (e.g. `chuanqian` -> `chuangqian`, `shuan` -> `shuang`, `beijin` -> `beijing`)
                registerVariant(raw.substring(0, i + 1) + "g" + raw.substring(i + 1), 1.4)
            }
            if (c == 'g' && i > 0 && raw[i - 1] == 'n') {
                // Extra `g` after `n` (e.g. `xingwen` -> `xinwen`, `chuangqian` -> `chuanqian`)
                registerVariant(raw.removeRange(i, i + 1), 1.4)
            }
            if ((c == 'z' || c == 'c' || c == 's') && (i == raw.lastIndex || raw[i + 1] != 'h')) {
                // Missing `h` after `z`/`c`/`s` (e.g. `zongguo` -> `zhongguo`, `sanghai` -> `shanghai`)
                registerVariant(raw.substring(0, i + 1) + "h" + raw.substring(i + 1), 1.4)
            }
            if (c == 'h' && i > 0 && (raw[i - 1] == 'z' || raw[i - 1] == 'c' || raw[i - 1] == 's')) {
                // Extra `h` after `z`/`c`/`s` (e.g. `zhaijian` -> `zaijian`)
                registerVariant(raw.removeRange(i, i + 1), 1.4)
            }
        }

        // 1b. Missing vowel before `ng` (e.g. `yijng` -> `yijing`, `beijng` -> `beijing`,
        //     `zhngguo` -> `zhongguo`, `shnghai` -> `shanghai`, `dngxi` -> `dongxi`, `mngtian` -> `mingtian`, penalty 1.45)
        for (i in 1 until raw.length - 1) {
            if (raw[i] == 'n' && raw[i + 1] == 'g') {
                val prev = raw[i - 1]
                if (prev != 'a' && prev != 'e' && prev != 'i' && prev != 'o' && prev != 'u' && prev != 'v') {
                    val onset = if (
                        i >= 2 &&
                        prev == 'h' &&
                        (raw[i - 2] == 'z' || raw[i - 2] == 'c' || raw[i - 2] == 's')
                    ) {
                        raw.substring(i - 2, i)
                    } else {
                        prev.toString()
                    }
                    val validSyls = ShuangpinDecoder.validSyllables
                    for (v in NASAL_MISSING_VOWELS) {
                        if ((onset + v + "ng") in validSyls) {
                            registerVariant(raw.substring(0, i) + v + raw.substring(i), 1.45)
                        }
                    }
                }
            }
        }

        // 2. Adjacent transpositions swap(i, i + 1) (penalty 1.5)
        for (i in 0 until raw.length - 1) {
            if (raw[i] != raw[i + 1]) {
                registerVariant(swapAdjacent(raw, i), 1.5)
            }
        }

        // 3. 1-character spatial neighbor substitutions (prioritizing invalid syllable boundaries, penalty 2.0)
        for (pos in priorityPositions) {
            val orig = raw[pos]
            for (nb in NEIGHBORS_ALPHA_ONLY[orig].orEmpty()) {
                registerVariant(replaceCharAt(raw, pos, nb), 2.0)
            }
        }
        for (pass in 0..1) {
            for (pos in raw.indices) {
                if (pos in priorityPositions) continue
                val orig = raw[pos]
                val origCoord = KEY_COORDS[orig]
                for (nb in NEIGHBORS_ALPHA_ONLY[orig].orEmpty()) {
                    val nbCoord = KEY_COORDS[nb]
                    val sameRow = origCoord != null && nbCoord != null && abs(origCoord.second - nbCoord.second) < 1e-6
                    if ((pass == 0 && sameRow) || (pass == 1 && !sameRow)) {
                        registerVariant(replaceCharAt(raw, pos, nb), 2.0)
                    }
                }
            }
        }

        val orderedVariants = bestVariantPenalty.entries
            .sortedBy { it.value }
            .map { VariantProbe(it.key, it.value) }

        return withBaseDb { sqlite ->
            val rawExactWeight = if (!hasInvalidRawSyllable) {
                if (expanded.syllables.size >= 2) {
                    queryExactBaseWords(
                        sqlite = sqlite,
                        pyClean = expanded.syllables.joinToString(""),
                        expectedSylStr = expanded.syllables.joinToString(" "),
                        limit = 1
                    ).firstOrNull()?.weight ?: 0L
                } else {
                    SINGLE_SYLLABLE_TOP_CHARS[expanded.syllables[0]]?.firstOrNull()?.weight ?: 0L
                }
            } else {
                0L
            }
            val rawCompoundWeight = if (!hasInvalidRawSyllable && expanded.syllables.size == 4) {
                queryTwoByTwoCompound(sqlite, expanded.syllables)?.weight ?: 0L
            } else {
                0L
            }
            val effectiveRawWeight = maxOf(
                existingTopRawWeight.coerceAtLeast(0L),
                rawExactWeight,
                rawCompoundWeight
            )

            val resultsByText = LinkedHashMap<String, RichCandidate>()
            var sqliteProbes = 0

            for ((altRaw, editPenalty) in orderedVariants) {
                if (sqliteProbes >= MAX_QUANPIN_SQLITE_PROBES) break

                val altExp = ShuangpinDecoder.expandInputBySchema(altRaw, "quanpin")
                if (altExp.syllables.isEmpty()) continue
                if (!hasInvalidRawSyllable && altExp.syllables == expanded.syllables) continue

                val altMultiSyl = altExp.syllables.size > 1
                val allValid = altExp.syllables.all { syl ->
                    val validSingleVowel = syl.length > 1 || syl == "a" || syl == "e" || syl == "o"
                    validSingleVowel && isValidMandarinSyllable(syl, multiSyllable = altMultiSyl)
                }
                if (!allValid) continue

                sqliteProbes++
                val hits = queryCandidateWordsForSyllables(
                    sqlite = sqlite,
                    syllables = altExp.syllables,
                    hasOddTrailingInitial = false,
                    schemaId = "quanpin",
                    rawCompoundWeight = rawCompoundWeight,
                    allowSingleSyllableFallback = altExp.syllables.size == 1 &&
                        (hasInvalidRawSyllable || effectiveRawWeight < 1500L),
                    limit = 2
                )
                if (hits.isEmpty()) continue

                val commentText = "纠 ${altExp.displayPreedit}"

                for ((rankIdx, hit) in hits.withIndex()) {
                    val w = hit.weight
                    val score = when {
                        effectiveRawWeight == 0L || hasInvalidRawSyllable -> {
                            if (w < 50L) continue
                            191.0 + min(8.0, log10(w.toDouble()) * 1.8) - editPenalty * 2.0 - rankIdx * 0.3
                        }
                        rawExactWeight == 0L && rawCompoundWeight == 0L && existingTopRawWeight < 1000L && editPenalty <= 1.6 && w >= 5000L -> {
                            // High-confidence 1-edit repair (transposition / missing-g/h / missing-vowel-ng) to a
                            // high-frequency `base_words` entry when raw input has NO exact base_words match
                            // (only a weak `sentence_dag` composition at 188.0): rank cleanly above `sentence_dag`
                            // (189.5–191.5) while staying strictly below true exact `base_words` (>= 193–202).
                            189.5 + min(2.0, (log10(w.toDouble()) - 3.7).coerceAtLeast(0.0) * 1.2) -
                                (editPenalty - 1.4).coerceAtLeast(0.0) * 2.0 - rankIdx * 0.3
                        }
                        effectiveRawWeight >= 3000L -> {
                            // Strong exact word already exists: only keep high-frequency low-edit alternatives ranked below exact words.
                            if (editPenalty > 1.6 || w < max(3000L, effectiveRawWeight / 2L)) continue
                            166.0 + min(3.5, log10(w.toDouble()) * 0.7) - editPenalty * 1.5 - rankIdx * 0.3
                        }
                        else -> {
                            if (w < 600L) continue
                            val margin = log10(w.toDouble()) - log10((effectiveRawWeight + 1L).toDouble())
                            if (margin < 1.2) continue
                            178.0 + min(6.0, log10(w.toDouble()) * 1.6) - editPenalty * 2.0 - rankIdx * 0.3
                        }
                    }

                    val cand = RichCandidate(
                        id = "ac_qp_${altRaw}_${rankIdx}_${hit.word}",
                        text = hit.word,
                        comment = commentText,
                        score = score,
                        source = "lexicon_autocorrect",
                        consumedSyllables = rawSpanCount
                    )
                    val prev = resultsByText[cand.text]
                    if (prev == null || cand.score > prev.score) {
                        resultsByText[cand.text] = cand
                    }
                }
            }

            resultsByText.values
                .sortedByDescending { it.score }
                .take(limit)
        }
    }

    private fun queryCandidateWordsForSyllables(
        sqlite: SQLiteDatabase?,
        syllables: List<String>,
        hasOddTrailingInitial: Boolean,
        schemaId: String,
        rawCompoundWeight: Long,
        allowSingleSyllableFallback: Boolean,
        limit: Int
    ): List<WordHit> {
        if (syllables.isEmpty()) return emptyList()

        if (hasOddTrailingInitial && syllables.size >= 2) {
            return queryTrailingInitialWords(
                sqlite = sqlite,
                prefixSyllables = syllables.dropLast(1),
                tailInitial = syllables.last(),
                schemaId = schemaId,
                limit = limit
            )
        }

        val pyClean = syllables.joinToString("")
        val expectedSylStr = syllables.joinToString(" ")
        val exactHits = queryExactBaseWords(sqlite, pyClean, expectedSylStr, limit)
        if (exactHits.isNotEmpty()) {
            return exactHits
        }

        // Fast 2+2 compound rescue for 4-syllable phrases not stored monolithically in base_words (e.g. `至于如何`)
        if (syllables.size == 4) {
            val compound = queryTwoByTwoCompound(sqlite, syllables)
            if (compound != null && compound.weight > rawCompoundWeight * 10L) {
                return listOf(compound)
            }
        }

        if (allowSingleSyllableFallback && syllables.size == 1) {
            return SINGLE_SYLLABLE_TOP_CHARS[pyClean].orEmpty().take(limit)
        }

        return emptyList()
    }

    private fun queryExactBaseWords(
        sqlite: SQLiteDatabase?,
        pyClean: String,
        expectedSylStr: String,
        limit: Int
    ): List<WordHit> {
        if (pyClean.isEmpty()) return emptyList()
        if (sqlite != null && hasBaseWordsTable) {
            val rows = ArrayList<WordHit>(limit)
            val fetchLimit = max(limit * 2, 4)
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                    arrayOf(pyClean, fetchLimit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val word = cursor.getString(0) ?: continue
                        val weight = cursor.getLong(1)
                        val syls = cursor.getString(2).orEmpty()
                        if (syls.isNotEmpty() && expectedSylStr.isNotEmpty() && syls != expectedSylStr) {
                            continue
                        }
                        rows.add(WordHit(word, weight, syls))
                        if (rows.size >= limit) break
                    }
                }
            }
            return rows
        }

        return BOOTSTRAP_BASE_WORDS[pyClean]
            .orEmpty()
            .filter { it.syls.isEmpty() || expectedSylStr.isEmpty() || it.syls == expectedSylStr }
            .take(limit)
    }

    private fun queryTwoByTwoCompound(
        sqlite: SQLiteDatabase?,
        syllables: List<String>
    ): WordHit? {
        if (syllables.size != 4) return null
        val leftSyls = syllables.subList(0, 2)
        val rightSyls = syllables.subList(2, 4)
        val leftHit = queryExactBaseWords(
            sqlite = sqlite,
            pyClean = leftSyls.joinToString(""),
            expectedSylStr = leftSyls.joinToString(" "),
            limit = 1
        ).firstOrNull() ?: return null
        if (leftHit.weight < 1500L) return null

        val rightHit = queryExactBaseWords(
            sqlite = sqlite,
            pyClean = rightSyls.joinToString(""),
            expectedSylStr = rightSyls.joinToString(" "),
            limit = 1
        ).firstOrNull() ?: return null
        if (rightHit.weight < 1500L) return null

        return WordHit(
            word = leftHit.word + rightHit.word,
            weight = min(leftHit.weight, rightHit.weight),
            syls = syllables.joinToString(" ")
        )
    }

    private fun queryTrailingInitialWords(
        sqlite: SQLiteDatabase?,
        prefixSyllables: List<String>,
        tailInitial: String,
        schemaId: String,
        limit: Int
    ): List<WordHit> {
        val prefixKey = prefixSyllables.joinToString("") + tailInitial
        val expectedSylCount = prefixSyllables.size + 1
        val skipRetroflex = schemaId != "quanpin" &&
            (tailInitial == "z" || tailInitial == "c" || tailInitial == "s")

        if (sqlite != null && hasBaseWordsTable) {
            val upperBound = prefixKey + "\uffff"
            val maxPyLen = prefixKey.length + 5
            val out = ArrayList<WordHit>(limit)
            runCatching {
                val sql = if (skipRetroflex) {
                    """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ? AND (py < ? OR py >= ?) AND length(py) <= CAST(? AS INTEGER) AND rank < 4
                    ORDER BY weight DESC
                    LIMIT 24
                    """.trimIndent()
                } else {
                    """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ? AND length(py) <= CAST(? AS INTEGER) AND rank < 4
                    ORDER BY weight DESC
                    LIMIT 24
                    """.trimIndent()
                }
                val args = if (skipRetroflex) {
                    arrayOf(prefixKey, upperBound, "${prefixKey}h", "${prefixKey}i", maxPyLen.toString())
                } else {
                    arrayOf(prefixKey, upperBound, maxPyLen.toString())
                }
                sqlite.rawQuery(sql, args).use { cursor ->
                    while (cursor.moveToNext()) {
                        val word = cursor.getString(0) ?: continue
                        val weight = cursor.getLong(1)
                        val syls = cursor.getString(2).orEmpty()
                        if (syls.isEmpty()) continue
                        val parts = syls.split(' ')
                        if (parts.size != expectedSylCount) continue
                        var ok = true
                        for (i in prefixSyllables.indices) {
                            if (parts[i] != prefixSyllables[i]) {
                                ok = false
                                break
                            }
                        }
                        if (!ok) continue
                        val lastPart = parts.last()
                        if (!lastPart.startsWith(tailInitial)) continue
                        if (skipRetroflex && lastPart.startsWith("${tailInitial}h")) {
                            continue
                        }
                        out.add(WordHit(word, weight, syls))
                        if (out.size >= limit) break
                    }
                }
            }
            return out
        }

        val out = ArrayList<WordHit>(limit)
        for ((py, hits) in BOOTSTRAP_BASE_WORDS) {
            if (py.startsWith(prefixKey) && py.length <= prefixKey.length + 5) {
                for (hit in hits) {
                    val parts = hit.syls.split(' ')
                    if (parts.size == expectedSylCount &&
                        parts.dropLast(1) == prefixSyllables &&
                        parts.last().startsWith(tailInitial) &&
                        !(skipRetroflex && parts.last().startsWith("${tailInitial}h"))
                    ) {
                        out.add(hit)
                        if (out.size >= limit) return out
                    }
                }
            }
        }
        return out
    }

    private fun swapAdjacent(s: String, index: Int): String {
        val chars = s.toCharArray()
        val tmp = chars[index]
        chars[index] = chars[index + 1]
        chars[index + 1] = tmp
        return String(chars)
    }

    private fun replaceCharAt(s: String, index: Int, replacement: Char): String {
        val chars = s.toCharArray()
        chars[index] = replacement
        return String(chars)
    }

    private fun closeDatabasesLocked() {
        val oldBase = synchronized(baseLock) {
            val b = baseDb
            baseDb = null
            baseOpenedLength = -1L
            baseOpenedMtime = -1L
            hasBaseWordsTable = false
            hasNextWordsTable = false
            b
        }
        runCatching { oldBase?.close() }
        val oldUser = synchronized(userLock) {
            userDbClosed = true
            val u = userDb
            userDb = null
            u
        }
        runCatching { oldUser?.close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        val scheduled = runCatching {
            ioExecutor.execute {
                closeDatabasesLocked()
            }
            true
        }.getOrDefault(false)
        runCatching { ioExecutor.shutdown() }
        if (!scheduled) {
            closeDatabasesLocked()
        }
    }
}
