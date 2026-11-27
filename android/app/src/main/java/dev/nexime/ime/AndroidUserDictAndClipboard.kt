package dev.nexime.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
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
 * Runs in WAL mode (`PRAGMA journal_mode=WAL;`) so synchronous `< 0.5ms` candidate lookups
 * never contend with commits or background settings imports.
 */
class AndroidUserDict(private val sqliteFile: File) : Closeable {

    private val lock = Any()
    private var db: SQLiteDatabase? = null
    private var closed: Boolean = false

    companion object {
        private val NON_LOWER_ALPHA_REGEX = Regex("[^a-z]")
        private const val MAX_LEARNED_CODEPOINTS = 16
    }

    init {
        ensureOpen()
    }

    private fun ensureOpen(): SQLiteDatabase? {
        synchronized(lock) {
            if (closed) return null
            db?.let { if (it.isOpen) return it }
            return runCatching {
                sqliteFile.parentFile?.mkdirs()
                SQLiteDatabase.openOrCreateDatabase(sqliteFile, null).also { opened ->
                    runCatching { opened.enableWriteAheadLogging() }
                    runCatching {
                        opened.rawQuery("PRAGMA journal_mode=WAL;", null).use { it.moveToFirst() }
                    }
                    runCatching {
                        opened.rawQuery("PRAGMA synchronous=NORMAL;", null).use { it.moveToFirst() }
                    }
                    runCatching {
                        opened.rawQuery("PRAGMA busy_timeout=3000;", null).use { it.moveToFirst() }
                    }
                    opened.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS user_words (
                            py TEXT NOT NULL,
                            word TEXT NOT NULL,
                            hits INTEGER NOT NULL,
                            updated_at INTEGER NOT NULL,
                            PRIMARY KEY (py, word)
                        ) WITHOUT ROWID;
                        """.trimIndent()
                    )
                    opened.execSQL(
                        "CREATE INDEX IF NOT EXISTS idx_user_words_py ON user_words (py, hits DESC, updated_at DESC);"
                    )
                    opened.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS external_words (
                            kind TEXT NOT NULL,
                            code TEXT NOT NULL,
                            word TEXT NOT NULL,
                            weight INTEGER NOT NULL,
                            source_name TEXT NOT NULL,
                            PRIMARY KEY (kind, code, word)
                        ) WITHOUT ROWID;
                        """.trimIndent()
                    )
                    opened.execSQL(
                        "CREATE INDEX IF NOT EXISTS idx_external_words_lookup ON external_words (kind, code, weight DESC);"
                    )
                    db = opened
                }
            }.getOrNull()
        }
    }

    fun recordCommit(pyClean: String, word: String) {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return
        if (cleanWord.all { it.code <= 0x7F }) return
        val cpCount = cleanWord.codePointCount(0, cleanWord.length)
        if (cpCount <= 0 || cpCount > MAX_LEARNED_CODEPOINTS) return

        val normPy = pyClean.lowercase(Locale.ROOT).replace(NON_LOWER_ALPHA_REGEX, "")
        if (normPy.isEmpty()) return

        val now = System.currentTimeMillis()
        synchronized(lock) {
            val sqlite = ensureOpen() ?: return
            runCatching {
                sqlite.execSQL(
                    """
                    INSERT OR REPLACE INTO user_words (py, word, hits, updated_at)
                    VALUES (?, ?, COALESCE((SELECT hits FROM user_words WHERE py = ? AND word = ?), 0) + 1, ?)
                    """.trimIndent(),
                    arrayOf<Any>(normPy, cleanWord, normPy, cleanWord, now)
                )
            }
        }
    }

    fun deleteWord(pyClean: String?, word: String): Boolean {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return false
        val normPy = pyClean?.lowercase(Locale.ROOT)?.replace(NON_LOWER_ALPHA_REGEX, "").orEmpty()

        return synchronized(lock) {
            val sqlite = ensureOpen() ?: return@synchronized false
            runCatching {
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
            }.getOrDefault(false)
        }
    }

    fun querySync(expanded: ExpandedInput, limit: Int = 8): List<RichCandidate> {
        if (expanded.syllables.isEmpty() || expanded.auxFilter != null || limit <= 0) {
            return emptyList()
        }
        val fullKey = expanded.cleanPinyin.lowercase(Locale.ROOT).replace(NON_LOWER_ALPHA_REGEX, "")
        if (fullKey.isEmpty()) return emptyList()

        val totalSyls = expanded.syllables.size
        val results = ArrayList<RichCandidate>(limit + 4)
        val seenWords = HashSet<String>()

        synchronized(lock) {
            val sqlite = ensureOpen() ?: return emptyList()

            // 1. Exact full-key learned user dictionary match
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, hits FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT ?",
                    arrayOf(fullKey, limit.toString())
                ).use { c ->
                    var rank = 0
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        val hits = c.getLong(1).coerceAtLeast(0L)
                        if (seenWords.add(w)) {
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
                        }
                    }
                }
            }

            // 2. External imported dictionary exact pinyin match
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight FROM external_words WHERE kind = 'pinyin' AND code = ? ORDER BY weight DESC LIMIT 6",
                    arrayOf(fullKey)
                ).use { c ->
                    var rank = 0
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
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
                        }
                    }
                }
            }

            // 3. 2-syllable prefix match when composing 3+ syllables
            if (totalSyls >= 3) {
                val twoKey = expanded.syllables
                    .take(2)
                    .joinToString("")
                    .lowercase(Locale.ROOT)
                    .replace(NON_LOWER_ALPHA_REGEX, "")
                if (twoKey.isNotEmpty() && twoKey != fullKey) {
                    runCatching {
                        sqlite.rawQuery(
                            "SELECT word, hits FROM user_words WHERE py = ? ORDER BY hits DESC, updated_at DESC LIMIT 2",
                            arrayOf(twoKey)
                        ).use { c ->
                            var rank = 0
                            while (c.moveToNext()) {
                                val w = c.getString(0) ?: continue
                                val hits = c.getLong(1).coerceAtLeast(0L)
                                if (seenWords.add(w)) {
                                    val score = 152.0 + min(6.0, ln(hits + 1.0) * 2.0) - rank * 2.0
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
                                }
                            }
                        }
                    }
                }
            }
        }

        if (results.isEmpty()) return emptyList()
        results.sortByDescending { it.score }
        return if (results.size > limit) results.subList(0, limit).toList() else results
    }

    fun countWords(): Int {
        return synchronized(lock) {
            val sqlite = ensureOpen() ?: return@synchronized 0
            runCatching {
                sqlite.rawQuery("SELECT COUNT(*) FROM user_words", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            }.getOrDefault(0)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            val sqlite = ensureOpen() ?: return
            runCatching {
                sqlite.execSQL("DELETE FROM user_words")
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            runCatching { db?.close() }
            db = null
        }
    }
}

/**
 * Persistent clipboard history & pinboard manager (`clipboard_history.json`) with
 * Android 13+ (`EXTRA_IS_SENSITIVE`) password suppression and ephemeral paste suggestions.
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
        private const val DUPLICATE_EVENT_WINDOW_MS = 350L
    }

    init {
        loadFromDisk()
        runCatching {
            clipboardManager?.addPrimaryClipChangedListener(clipListener)
        }
    }

    private fun loadFromDisk() {
        if (!storageFile.exists() || !storageFile.isFile) return
        runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return
            val arr = if (raw.trimStart().startsWith("[")) {
                JSONArray(raw)
            } else {
                JSONObject(raw).optJSONArray("clips") ?: return
            }
            val loaded = ArrayList<ClipboardClipItem>(arr.length())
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
            synchronized(lock) {
                clips.clear()
                val seenText = HashSet<String>()
                for (item in loaded) {
                    if (seenText.add(item.text)) {
                        clips.add(item)
                    }
                }
                normalizeAndEvictLocked()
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
        return if (age <= maxAgeMs) newest else null
    }

    private fun persistAsync(snapshot: List<ClipboardClipItem>) {
        synchronized(lock) {
            if (closed) return
        }
        runCatching {
            ioExecutor.execute {
                runCatching {
                    storageFile.parentFile?.mkdirs()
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
                        put("version", 1)
                        put("clips", arr)
                    }
                    val jsonBytes = root.toString().toByteArray(Charsets.UTF_8)
                    val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
                    tmpFile.writeBytes(jsonBytes)
                    if (!tmpFile.renameTo(storageFile)) {
                        storageFile.writeBytes(jsonBytes)
                        tmpFile.delete()
                    }
                }
            }
        }
    }

    private fun handlePrimaryClipChanged() {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return

        val description = clip.description
        val extras = description?.extras
        if (extras != null) {
            val isSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
            }
            if (isSensitive) return
        }

        val rawText = runCatching { clip.getItemAt(0)?.text?.toString() }.getOrNull() ?: return
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CLIP_LENGTH) return

        val now = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null

        synchronized(lock) {
            if (closed) return
            val existingIdx = clips.indexOfFirst { it.text == trimmed }
            if (existingIdx >= 0) {
                val existing = clips[existingIdx]
                if (now - existing.timestampMs in 0..DUPLICATE_EVENT_WINDOW_MS &&
                    existing.id !in dismissedSuggestionIds
                ) {
                    return
                }
                clips.removeAt(existingIdx)
                dismissedSuggestionIds.remove(existing.id)
                clips.add(
                    0,
                    existing.copy(
                        timestampMs = now
                    )
                )
            } else {
                clips.add(
                    0,
                    ClipboardClipItem(
                        id = UUID.randomUUID().toString(),
                        text = trimmed,
                        timestampMs = now,
                        pinned = false
                    )
                )
            }
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = now)
        }

        val finalClips = snapshotClips ?: return
        persistAsync(finalClips)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun getClips(): List<ClipboardClipItem> {
        synchronized(lock) {
            return clips.toList()
        }
    }

    fun getRecentSuggestion(maxAgeMs: Long = 45_000L): ClipboardClipItem? {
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
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        synchronized(lock) {
            if (closed) return
            val idx = clips.indexOfFirst { it.id == id }
            if (idx < 0) return
            val target = clips[idx]
            clips[idx] = target.copy(pinned = !target.pinned)
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun deleteClip(id: String) {
        if (id.isEmpty()) return
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        synchronized(lock) {
            if (closed) return
            val removed = clips.removeAll { it.id == id }
            if (!removed) return
            dismissedSuggestionIds.remove(id)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips)
        onClipsChanged?.invoke(finalClips, snapshotSuggestion)
    }

    fun clearUnpinned() {
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        synchronized(lock) {
            if (closed) return
            val removed = clips.removeAll { !it.pinned }
            if (!removed) return
            normalizeAndEvictLocked()
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips)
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
        ioExecutor.shutdown()
    }
}
