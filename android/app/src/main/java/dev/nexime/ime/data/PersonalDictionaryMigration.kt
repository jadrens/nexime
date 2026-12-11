package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import org.json.JSONArray

internal object PersonalDictionaryMigration {
    const val BACKUP_FILE_NAME = "nexime-personal-dictionary.nexime-dict"
    private const val MAGIC = "NexIME Personal Dictionary Backup\t"
    private const val HEADER = "${MAGIC}1"
    private const val MAX_BYTES = 64 * 1024 * 1024

    enum class ImportMode { AUTO, WORDS, BACKUP }

    data class Result(
        val format: String,
        val imported: Int = 0,
        val skipped: Int = 0,
        val error: String? = null
    )

    private enum class Table(
        val columns: String,
        val keyCount: Int,
        val textCount: Int,
        val update: String
    ) {
        user_words("py, word, hits, updated_at", 2, 2, "hits = MAX(hits, ?), updated_at = MAX(updated_at, ?)"),
        en_user_words(
            "word, lower_word, freq, protected, updated_at", 1, 2,
            "lower_word = ?, freq = MAX(freq, ?), protected = MAX(protected, ?), updated_at = MAX(updated_at, ?)"
        ),
        user_bigrams("prev_word, next_word, hits, updated_at", 2, 2, "hits = MAX(hits, ?), updated_at = MAX(updated_at, ?)"),
        en_user_bigrams("prev_word, next_word, freq, updated_at", 2, 2, "freq = MAX(freq, ?), updated_at = MAX(updated_at, ?)"),
        user_shortcuts(
            "shortcut, expansion, lang, updated_at", 1, 3,
            "expansion = CASE WHEN ? > updated_at THEN ? ELSE expansion END, " +
                "lang = CASE WHEN ? > updated_at THEN ? ELSE lang END, updated_at = MAX(updated_at, ?)"
        ),
        blocked_words("word, created_at", 1, 1, "created_at = MIN(created_at, ?)");

        val fields = columns.split(", ")
        val keys = fields.take(keyCount).joinToString()
    }

    fun import(
        input: InputStream,
        fileName: String,
        baseFile: File,
        userFile: File,
        context: android.content.Context,
        mode: ImportMode = ImportMode.AUTO
    ): Result {
        val read = input.use { ExternalDictImporter.readStreamWithCap(it, MAX_BYTES) }
        if (read.exceededLimit) return Result("—", error = context.getString(R.string.service_backup_file_too_large))
        if (read.bytes.isEmpty()) return Result("—", error = context.getString(R.string.service_file_empty))
        val bytes = read.bytes
        if (bytes.size >= MAGIC.length && String(bytes, 0, MAGIC.length, Charsets.US_ASCII) == MAGIC) {
            val format = context.getString(R.string.service_dict_backup_format)
            if (mode == ImportMode.WORDS) return Result(format, error = context.getString(R.string.settings_restore_backup_in_clipboard_sync))
            return try {
                Result(format, imported = restoreBackup(bytes, userFile, context))
            } catch (e: Exception) {
                Result(format, error = e.localizedMessage ?: e.javaClass.simpleName)
            }
        }
        if (mode == ImportMode.BACKUP) return Result("—", error = context.getString(R.string.service_backup_invalid))

        val romanizer = ExternalDictImporter.CharPinyinRomanizer(baseFile, completeOnly = true)
        var records = 0
        var imported = 0
        val summary = ExternalDictImporter.dispatchDictionary(context, bytes, fileName, romanizer, { records++ }) { entries, format, source ->
            var error: String? = null
            try {
                if (entries.isNotEmpty()) {
                    imported = writeDatabase(userFile) { db ->
                        RowMerger(db).use { merge -> migrateWords(entries, romanizer, merge) }
                    }
                }
            } catch (e: Exception) {
                error = e.localizedMessage ?: e.javaClass.simpleName
            }
            DictImportSummary(error == null, imported, format, source, error.orEmpty())
        }
        return Result(summary.formatName, imported, records - imported, summary.message.takeUnless { summary.ok })
    }

    fun export(userFile: File, output: OutputStream, context: android.content.Context): Int = writeDatabase(userFile) { db ->
        output.buffered().use { stream ->
            var written = 0L
            fun writeLine(line: String) {
                val bytes = line.toByteArray(Charsets.UTF_8)
                written += bytes.size + 1
                require(written <= MAX_BYTES) { context.getString(R.string.service_backup_too_large) }
                stream.write(bytes)
                stream.write('\n'.code)
            }

            writeLine(HEADER)
            var count = 0
            for (table in Table.entries) {
                if (!ExternalDictSqlHelper.tableExists(db, table.name)) continue
                db.rawQuery("SELECT ${table.columns} FROM ${table.name} ORDER BY ${table.keys}", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val row = JSONArray().put(table.name)
                        for (i in table.fields.indices) {
                            if (i < table.textCount) row.put(cursor.getString(i)) else row.put(cursor.getLong(i))
                        }
                        writeLine(row.toString())
                        count++
                    }
                }
            }
            writeLine(JSONArray().put("end").put(count).toString())
            count
        }
    }

    private fun restoreBackup(bytes: ByteArray, userFile: File, context: android.content.Context): Int =
        bytes.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
            require(reader.readLine() == HEADER) { context.getString(R.string.service_backup_version_unsupported) }
            writeDatabase(userFile) { db ->
                ensureChineseUserBigramSchema(db)
                RowMerger(db).use { merge ->
                    var count = 0
                    while (true) {
                        val line = reader.readLine()
                        require(line != null && line.length <= 32_768) { context.getString(R.string.service_backup_invalid) }
                        val row = JSONArray(line)
                        val type = row.getString(0)
                        if (type == "end") {
                            require(row.length() == 2 && row.get(1).toString() == count.toString() && reader.readLine() == null) {
                                context.getString(R.string.service_backup_count_mismatch)
                            }
                            break
                        }
                        val table = Table.valueOf(type)
                        require(row.length() == table.fields.size + 1) { context.getString(R.string.service_dict_invalid_record, type) }
                        val values = table.fields.indices.map { index ->
                            val value = row.get(index + 1)
                            if (index < table.textCount) {
                                require(value is String && value.isNotEmpty())
                                value
                            } else {
                                require(value is Int || value is Long)
                                value
                            }
                        }
                        merge.put(table, values)
                        count++
                    }
                    count
                }
            }
        }

    private fun migrateWords(
        entries: List<ExternalDictImporter.ParsedWordEntry>,
        romanizer: ExternalDictImporter.CharPinyinRomanizer,
        merge: RowMerger
    ): Int {
        val seen = HashSet<Triple<Table, String, String>>()
        val now = System.currentTimeMillis()
        var imported = 0
        for (entry in entries) {
            val word = entry.word
            val shortcut = entry.shortcut.trim().lowercase(Locale.ROOT)
            var newRecord = false
            val code = when {
                entry.kind == "wubi" ||
                    (entry.kind == "pinyin" && shortcut.isNotEmpty() && !ExternalDictImporter.isLikelyPinyin(word, entry.code)) ->
                    romanizer.romanizeWord(word)
                entry.kind == "pinyin" -> entry.code
                else -> ""
            }
            if (code.isNotEmpty() && code.length <= 256 && word.length <= 512) {
                newRecord = seen.add(Triple(Table.user_words, code, word))
                merge.put(Table.user_words, listOf(code, word, entry.weight.coerceAtMost(Long.MAX_VALUE / 2), now))
            } else if (entry.kind == "en" && word.length <= AndroidUserDict.MAX_EN_WORD_LEN &&
                word.any { it in 'a'..'z' || it in 'A'..'Z' }
            ) {
                newRecord = seen.add(Triple(Table.en_user_words, word, ""))
                merge.put(Table.en_user_words, listOf(word, word.lowercase(Locale.ROOT), entry.weight.coerceAtMost(1_000_000), 1, now))
            }
            if (shortcut.length in 1..AndroidUserDict.MAX_SHORTCUT_KEY_LEN && shortcut.none { it.isISOControl() } &&
                word.length <= AndroidUserDict.MAX_SHORTCUT_EXPANSION_LEN
            ) {
                val newShortcut = seen.add(Triple(Table.user_shortcuts, shortcut, ""))
                newRecord = newRecord || newShortcut
                if (newShortcut) merge.put(Table.user_shortcuts, listOf(shortcut, word, "all", 0L))
            }
            if (newRecord) imported++
        }
        return imported
    }

    private fun <T> writeDatabase(file: File, operation: (SQLiteDatabase) -> T): T =
        AndroidUserDict(file).use { dictionary ->
            val db = checkNotNull(dictionary.acquireDatabase(forWrite = true)) { "Unable to open personal dictionary" }
            try {
                synchronized(AndroidUserDict.PROCESS_WRITE_LOCK) {
                    dictionary.runWithWriteRetry { db.beginTransactionNonExclusive() }
                    try {
                        operation(db).also { db.setTransactionSuccessful() }
                    } finally {
                        db.endTransaction()
                    }
                }
            } finally {
                db.releaseReference()
            }
        }

    private class RowMerger(private val db: SQLiteDatabase) : AutoCloseable {
        private val inserts = mutableMapOf<Table, SQLiteStatement>()
        private val updates = mutableMapOf<Table, SQLiteStatement>()

        fun put(table: Table, values: List<Any>) {
            val insert = inserts.getOrPut(table) {
                val placeholders = table.fields.joinToString { "?" }
                db.compileStatement("INSERT OR IGNORE INTO ${table.name} (${table.columns}) VALUES ($placeholders)")
            }
            if (insert.bind(values).executeUpdateDelete() != 0) return

            val update = updates.getOrPut(table) {
                val where = table.fields.take(table.keyCount).joinToString(" AND ") { "$it = ?" }
                db.compileStatement("UPDATE ${table.name} SET ${table.update} WHERE $where")
            }
            val data = if (table == Table.user_shortcuts) {
                val time = values[3]
                listOf(time, values[1], time, values[2], time)
            } else {
                values.drop(table.keyCount)
            }
            update.bind(data + values.take(table.keyCount)).executeUpdateDelete()
        }

        private fun SQLiteStatement.bind(values: List<Any>) = apply {
            for ((index, value) in values.withIndex()) {
                if (value is Number) bindLong(index + 1, value.toLong()) else bindString(index + 1, value as String)
            }
        }

        override fun close() {
            inserts.values.forEach { it.close() }
            updates.values.forEach { it.close() }
        }
    }
}
