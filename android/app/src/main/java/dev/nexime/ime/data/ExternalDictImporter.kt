package dev.nexime.ime

import android.content.Context

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

data class DictImportSummary(
    val ok: Boolean,
    val importedCount: Int,
    val formatName: String,
    val sourceName: String,
    val message: String
)

internal object ExternalDictSqlHelper {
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
 * Universal External IME Dictionary Importer supporting:
 * 1. Cell Lexicon `.scel` (binary `0x1540` Pinyin table + `0x2628`/`0x26C4` UTF-16LE word records)
 * 2. Personal Dictionary `.zip` (`PK\x03\x04`) & `dictionary.txt` TSV exports
 * 3. Rime `.dict.yaml` / `.yaml` (Pinyin, Wubi 86, or English with `columns:` detection)
 * 4. Plain & annotated `.txt` word lists (auto UTF-8 / UTF-16LE / UTF-16BE / GB18030 + Hanzi auto-romanization)
 */
object ExternalDictImporter {

    private const val MAX_IMPORT_FILE_BYTES = 64 * 1024 * 1024
    internal const val MAX_ZIP_ENTRY_BYTES = 32 * 1024 * 1024
    internal const val MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES = 64 * 1024 * 1024
    internal const val MAX_ZIP_ENTRIES = 64
    internal const val MAX_PARSED_ENTRIES = 500_000
    private const val SQLITE_INSERT_BATCH_SIZE = 2_000

    private val JQXY_UMLAUT_REGEX = Regex("([jqxy])v")
    private val PINYIN_DIACRITIC_REGEX = Regex("\\p{M}+")

    internal data class ParsedWordEntry(
        val kind: String,
        val code: String,
        val word: String,
        val weight: Long,
        val shortcut: String = ""
    )

    internal data class BoundedReadResult(
        val bytes: ByteArray,
        val exceededLimit: Boolean
    )

    internal class CharPinyinRomanizer(private val baseSqliteFile: File, private val completeOnly: Boolean = false) {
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
                    } else if (completeOnly && isCjkCodePoint(cp)) {
                        return ""
                    }
                }
                i += charCount
            }
            return sb.toString()
        }
    }

    fun importDictionaryStream(
        context: Context,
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
                formatName = context.getString(R.string.service_dict_unknown_format),
                sourceName = defaultSource,
                message = context.getString(R.string.service_dict_read_error, err.message ?: err.javaClass.simpleName)
            )
        }

        if (readResult.exceededLimit) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = context.getString(R.string.service_dict_unknown_format),
                sourceName = defaultSource,
                message = context.getString(R.string.service_backup_file_too_large)
            )
        }

        val rawBytes = readResult.bytes
        if (rawBytes.isEmpty()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = context.getString(R.string.service_dict_unknown_format),
                sourceName = defaultSource,
                message = context.getString(R.string.service_file_empty)
            )
        }

        return dispatchDictionary(context, rawBytes, fileName, CharPinyinRomanizer(baseSqliteFile)) { entries, format, source ->
            persistParsedEntries(context, entries, format, source, userSqliteFile, onProgressCount)
        }
    }

    internal fun dispatchDictionary(
        context: Context,
        rawBytes: ByteArray,
        fileName: String,
        romanizer: CharPinyinRomanizer,
        onRecord: (() -> Unit)? = null,
        persist: (List<ParsedWordEntry>, String, String) -> DictImportSummary
    ): DictImportSummary {
        val defaultSource = deriveSourceName(fileName)
        val lowerFileName = fileName.lowercase(Locale.ROOT)

        // 1. Cell Lexicon `.scel` binary format
        if (hasScelMagic(rawBytes) || lowerFileName.endsWith(".scel")) {
            return importScelBytes(context, rawBytes, defaultSource, romanizer, onRecord, persist)
        }

        // 2. Personal / IME Dictionary `.zip` (`PK\x03\x04` magic)
        if (hasZipMagic(rawBytes) || lowerFileName.endsWith(".zip")) {
            return importZipBytes(context, rawBytes, defaultSource, romanizer, onRecord, persist)
        }

        // Decode text with BOM / UTF-8 / UTF-16 / GB18030 auto-detection & binary rejection
        val (decodedText, detectedCharset) = decodeTextAutoCharset(rawBytes)
        if (decodedText.isBlank()) {
            return DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = context.getString(R.string.service_dict_format_text, detectedCharset),
                sourceName = defaultSource,
                message = if (detectedCharset == "Binary") {
                    context.getString(R.string.service_dict_binary_unsupported)
                } else {
                    context.getString(R.string.service_dict_no_entries)
                }
            )
        }

        val trimmedStart = decodedText.trimStart()
        if (looksLikeAospDictionary(decodedText)) {
            return persist(parseAospDictionary(decodedText, romanizer, onRecord), context.getString(R.string.service_dict_aosp), defaultSource)
        }
        if (looksLikeRimeUserDb(decodedText)) {
            return persist(parseRimeUserDb(decodedText, romanizer, onRecord), context.getString(R.string.service_dict_rime_user_db), defaultSource)
        }

        // 3. Personal Dictionary `dictionary.txt` TSV export
        if (
            trimmedStart.startsWith("# Gboard Dictionary", ignoreCase = true) ||
            looksLikeHeaderlessPersonalDict(lowerFileName, decodedText)
        ) {
            val entries = parsePersonalDictTsvText(decodedText, romanizer, onRecord)
            val format = if (trimmedStart.startsWith("# Gboard Dictionary", ignoreCase = true)) {
                context.getString(R.string.service_dict_gboard_tsv)
            } else {
                context.getString(R.string.service_dict_personal_tsv)
            }
            return persist(entries, format, defaultSource)
        }

        // 4. Rime `.dict.yaml` / `.yaml`
        if (
            lowerFileName.endsWith(".yaml") ||
            lowerFileName.endsWith(".yml") ||
            looksLikeRimeYaml(trimmedStart)
        ) {
            val (rimeSource, entries) = parseRimeDictYaml(decodedText, defaultSource, romanizer, onRecord)
            return persist(entries, context.getString(R.string.service_dict_rime_yaml), rimeSource)
        }

        // 5. Plain & annotated `.txt` word list
        val entries = parsePlainOrImeTxt(decodedText, romanizer, onRecord)
        return persist(entries, context.getString(R.string.service_dict_txt_word_list, detectedCharset), defaultSource)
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

    internal fun readStreamWithCap(input: InputStream, maxBytes: Int): BoundedReadResult {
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

    internal fun drainBoundedBytes(input: InputStream, maxBytes: Int): Int {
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
    // Batched WAL-Friendly SQLite Persistence & Phonetic Classification Helpers
    // =========================================================================

    internal fun persistParsedEntries(
        context: Context,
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
                message = context.getString(R.string.service_dict_no_importable_entries, formatName)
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
                message = context.getString(R.string.service_dict_filtered_empty, formatName)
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
                message = context.resources.getQuantityString(R.plurals.service_dict_imported, count, sourceName, formatName, count)
            )
        }.getOrElse { err ->
            DictImportSummary(
                ok = false,
                importedCount = 0,
                formatName = formatName,
                sourceName = sourceName,
                message = context.getString(R.string.service_dict_write_error, err.message ?: err.javaClass.simpleName)
            )
        }
    }

    internal fun sanitizeImportedWord(raw: String): String {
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

    internal fun normalizePinyinCode(raw: String): String {
        val lower = raw.lowercase(Locale.ROOT).replace("u:", "v")
        val letters = if (lower.any { it > '\u007f' }) {
            Normalizer.normalize(lower, Normalizer.Form.NFD).replace("u\u0308", "v")
                .replace(PINYIN_DIACRITIC_REGEX, "")
        } else {
            lower
        }
        return letters.replace(JQXY_UMLAUT_REGEX, "$1u")
            .replace("lue", "lve")
            .replace("nue", "nve")
            .filter { it in 'a'..'z' }
    }

    internal fun isNumericWeightToken(token: String): Boolean {
        val s = token.trim().trimEnd('%')
        return s.isNotEmpty() && s.all { it.isDigit() || it == '.' } && s.any { it.isDigit() }
    }

    internal fun parseWeightValue(raw: String, defaultWeight: Long): Long {
        val cleaned = raw.trim().trimEnd('%')
        if (cleaned.isEmpty()) return defaultWeight
        return cleaned.toDoubleOrNull()?.toLong()?.coerceAtLeast(1L) ?: defaultWeight
    }

    internal fun containsCjk(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    internal fun countCjkChars(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }

    internal fun isCjkCodePoint(cp: Int): Boolean {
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

    internal fun isAsciiLettersWord(text: String): Boolean {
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
    internal fun isLikelyPinyin(word: String, alphaCode: String): Boolean {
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
