package dev.nexime.ime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import org.json.JSONArray
import org.json.JSONObject

enum class QuickPhraseCategory(val id: String) {
    REPLY("reply"),
    CONTACT("contact"),
    WORK("work"),
    CUSTOM("custom");

    companion object {
        fun fromId(raw: String?): QuickPhraseCategory =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: CUSTOM
    }
}

data class QuickPhraseItem(
    val id: String,
    val category: QuickPhraseCategory,
    val title: String,
    val content: String,
    val pinned: Boolean = false,
    val updatedAtMs: Long = 0L
)

/**
 * Pure-JVM dynamic template expander for quick phrases.
 * Supports `{date}`, `{cn_date}`, `{time}`, `{weekday}`, and `{clipboard}` (strictly stripped
 * whenever [isPrivacyHardened] is `true`).
 */
object QuickPhraseTemplateExpander {

    private val CN_WEEKDAYS = arrayOf(
        "星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"
    )

    fun expand(
        template: String,
        clipboardText: String?,
        isPrivacyHardened: Boolean,
        nowMillis: Long = System.currentTimeMillis()
    ): String {
        if (template.isEmpty() || !template.contains('{')) return template
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val dowIdx = (cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY).coerceIn(0, 6)

        val dateStr = String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
        val cnDateStr = "${year}年${month}月${day}日"
        val timeStr = String.format(Locale.US, "%02d:%02d", hour, minute)
        val weekdayStr = CN_WEEKDAYS[dowIdx]
        val safeClipboard = if (isPrivacyHardened) "" else clipboardText.orEmpty()

        return template
            .replace("{date}", dateStr)
            .replace("{cn_date}", cnDateStr)
            .replace("{time}", timeStr)
            .replace("{weekday}", weekdayStr)
            .replace("{clipboard}", safeClipboard)
    }
}

/**
 * In-keyboard categorized quick phrase store (`models/quick_phrases.json`) with off-Main atomic
 * JSON persistence and pre-seeded categorized defaults.
 */
class QuickPhraseStore(
    private val storageFile: File,
    private val resolveSeedTitle: ((Int) -> String)? = null,
    private val onChanged: (() -> Unit)? = null
) : Closeable {

    constructor(
        context: Context,
        onChanged: (() -> Unit)? = null
    ) : this(
        storageFile = File(File(context.filesDir, "models"), "quick_phrases.json"),
        resolveSeedTitle = { context.getString(it) },
        onChanged = onChanged
    )

    private val lock = Any()
    private val phrases = ArrayList<QuickPhraseItem>(24)
    private val pendingWrites = AtomicInteger(0)
    private var diskLoaded: Boolean = false
    @Volatile
    private var diskLoadInFlight: Boolean = false
    @Volatile
    private var closed: Boolean = false
    private var mutatedBeforeDiskLoad: Boolean = false

    private val mainHandler: Handler? = runCatching {
        val looper = Looper.getMainLooper()
        if (looper != null) Handler(looper) else null
    }.getOrNull()

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-quickphrase-io").apply { isDaemon = true }
    }

    init {
        phrases.addAll(defaultSeedPhrases(resolveSeedTitle))
        ensureLoadedAsync()
    }

    private fun isOnMainThread(): Boolean {
        return runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        }.getOrDefault(false)
    }

    private fun dispatchChanged() {
        val cb = onChanged ?: return
        val handler = mainHandler
        if (handler == null || isOnMainThread()) {
            cb.invoke()
        } else {
            handler.post { cb.invoke() }
        }
    }

    private fun ensureLoadedAsync() {
        val shouldLoad = synchronized(lock) { !diskLoaded && !closed }
        if (!shouldLoad) return
        if (!isOnMainThread()) {
            loadFromDiskIfNeeded(notifyIfLoaded = false)
            return
        }
        if (diskLoadInFlight) return
        diskLoadInFlight = true
        val scheduled = runCatching {
            ioExecutor.execute {
                try {
                    loadFromDiskIfNeeded(notifyIfLoaded = true)
                } finally {
                    diskLoadInFlight = false
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            diskLoadInFlight = false
        }
    }

    private fun loadFromDiskIfNeeded(notifyIfLoaded: Boolean) {
        synchronized(lock) {
            if (diskLoaded || closed) return
        }
        val (exists, parsed) = synchronized(globalDiskIoLock) {
            val fileExists = runCatching { storageFile.exists() && storageFile.isFile }.getOrDefault(false)
            if (!fileExists) {
                false to null
            } else {
                val parsedItems = runCatching {
                    val raw = storageFile.readText(Charsets.UTF_8)
                    if (raw.isBlank()) return@runCatching null
                    val arr = if (raw.trimStart().startsWith("[")) {
                        JSONArray(raw)
                    } else {
                        JSONObject(raw).optJSONArray("phrases")
                    } ?: return@runCatching null
                    val list = ArrayList<QuickPhraseItem>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                        val category = QuickPhraseCategory.fromId(obj.optString("category", "custom"))
                        val content = obj.optString("content", "").trim()
                        if (content.isEmpty() || content.length > MAX_CONTENT_LEN) continue
                        val title = obj.optString("title", "").trim().ifEmpty { content.take(MAX_TITLE_LEN) }
                        val pinned = obj.optBoolean("pinned", false)
                        val updatedAtMs = obj.optLong("updatedAtMs", 0L)
                        list.add(
                            QuickPhraseItem(
                                id = id,
                                category = category,
                                title = title.take(MAX_TITLE_LEN),
                                content = content,
                                pinned = pinned,
                                updatedAtMs = updatedAtMs
                            )
                        )
                    }
                    list
                }.getOrNull()
                true to parsedItems
            }
        }
        if (!exists) {
            synchronized(lock) {
                diskLoaded = true
            }
            return
        }

        var loadedChanged = false
        synchronized(lock) {
            if (diskLoaded) return
            if (parsed != null && !mutatedBeforeDiskLoad && pendingWrites.get() == 0) {
                phrases.clear()
                phrases.addAll(parsed.take(MAX_PHRASES))
                sortLocked()
                loadedChanged = true
            }
            diskLoaded = true
        }
        if (loadedChanged && notifyIfLoaded) {
            dispatchChanged()
        }
    }

    private fun sortLocked() {
        phrases.sortWith(
            compareByDescending<QuickPhraseItem> { it.pinned }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.id }
        )
    }

    private fun persistAsync(
        snapshot: List<QuickPhraseItem>,
        onPersisted: (() -> Unit)? = null
    ) {
        synchronized(lock) {
            if (closed) return
        }
        pendingWrites.incrementAndGet()
        val scheduled = runCatching {
            ioExecutor.execute {
                try {
                    val parentDir = storageFile.parentFile
                    if (parentDir != null) {
                        @Suppress("DEPRECATION")
                        val tid = Thread.currentThread().id
                        val tmpFile = File(parentDir, ".${storageFile.name}.${Process.myPid()}_${tid}.tmp")
                        synchronized(globalDiskIoLock) {
                            try {
                                runCatching {
                                    parentDir.mkdirs()
                                    val arr = JSONArray()
                                    for (item in snapshot) {
                                        arr.put(
                                            JSONObject().apply {
                                                put("id", item.id)
                                                put("category", item.category.id)
                                                put("title", item.title)
                                                put("content", item.content)
                                                put("pinned", item.pinned)
                                                put("updatedAtMs", item.updatedAtMs)
                                            }
                                        )
                                    }
                                    val root = JSONObject().apply {
                                        put("version", 1)
                                        put("phrases", arr)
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
                                        }
                                    }
                                }
                            } finally {
                                if (tmpFile.exists()) {
                                    runCatching { tmpFile.delete() }
                                }
                            }
                        }
                    }
                } finally {
                    pendingWrites.decrementAndGet()
                    if (onPersisted != null && !closed) {
                        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
                        if (mainLooper != null) {
                            Handler(mainLooper).post {
                                if (!closed) onPersisted()
                            }
                        } else {
                            onPersisted()
                        }
                    }
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            pendingWrites.decrementAndGet()
        }
    }

    fun getAll(): List<QuickPhraseItem> {
        ensureLoadedAsync()
        synchronized(lock) {
            sortLocked()
            return phrases.toList()
        }
    }

    fun byCategory(cat: QuickPhraseCategory?): List<QuickPhraseItem> {
        val all = getAll()
        return if (cat == null) all else all.filter { it.category == cat }
    }

    fun addPhrase(
        category: QuickPhraseCategory,
        title: String,
        content: String,
        pinned: Boolean = false,
        onPersisted: (() -> Unit)? = null
    ): QuickPhraseItem? {
        val cleanContent = content.trim()
        if (cleanContent.isEmpty() || cleanContent.length > MAX_CONTENT_LEN) return null
        val cleanTitle = title.trim().ifEmpty { cleanContent }.take(MAX_TITLE_LEN)
        ensureLoadedAsync()

        val rawNow = System.currentTimeMillis()
        val added: QuickPhraseItem
        val snapshot: List<QuickPhraseItem>
        synchronized(lock) {
            if (closed) return null
            if (!diskLoaded) mutatedBeforeDiskLoad = true
            val prevMax = phrases.maxOfOrNull { it.updatedAtMs } ?: 0L
            val now = if (rawNow <= prevMax) prevMax + 1L else rawNow
            added = QuickPhraseItem(
                id = UUID.randomUUID().toString(),
                category = category,
                title = cleanTitle,
                content = cleanContent,
                pinned = pinned,
                updatedAtMs = now
            )
            phrases.add(0, added)
            sortLocked()
            if (phrases.size > MAX_PHRASES) {
                val removeIdx = phrases.indexOfLast { !it.pinned }
                if (removeIdx >= 0) {
                    phrases.removeAt(removeIdx)
                } else {
                    phrases.removeAt(phrases.lastIndex)
                }
            }
            snapshot = phrases.toList()
        }
        persistAsync(snapshot, onPersisted)
        dispatchChanged()
        return added
    }

    fun removePhrase(id: String, onPersisted: (() -> Unit)? = null): Boolean {
        if (id.isEmpty()) return false
        ensureLoadedAsync()
        val snapshot: List<QuickPhraseItem> = synchronized(lock) {
            if (closed) return false
            if (!diskLoaded) mutatedBeforeDiskLoad = true
            val idx = phrases.indexOfFirst { it.id == id }
            if (idx < 0) return false
            phrases.removeAt(idx)
            phrases.toList()
        }
        persistAsync(snapshot, onPersisted)
        dispatchChanged()
        return true
    }

    fun updatePhrase(
        id: String,
        content: String,
        title: String = "",
        category: QuickPhraseCategory? = null,
        onPersisted: (() -> Unit)? = null
    ): Boolean {
        if (id.isEmpty()) return false
        val cleanContent = content.trim()
        if (cleanContent.isEmpty() || cleanContent.length > MAX_CONTENT_LEN) return false
        val cleanTitle = title.trim().ifEmpty { cleanContent }.take(MAX_TITLE_LEN)
        ensureLoadedAsync()
        val now = System.currentTimeMillis()
        val snapshot: List<QuickPhraseItem> = synchronized(lock) {
            if (closed) return false
            if (!diskLoaded) mutatedBeforeDiskLoad = true
            val idx = phrases.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val target = phrases[idx]
            phrases[idx] = target.copy(
                category = category ?: target.category,
                title = cleanTitle,
                content = cleanContent,
                updatedAtMs = max(now, target.updatedAtMs + 1L)
            )
            sortLocked()
            phrases.toList()
        }
        persistAsync(snapshot, onPersisted)
        dispatchChanged()
        return true
    }

    fun resetToDefaults(onPersisted: (() -> Unit)? = null): List<QuickPhraseItem> {
        val defaults = defaultSeedPhrases(resolveSeedTitle)
        val snapshot: List<QuickPhraseItem> = synchronized(lock) {
            if (closed) return emptyList()
            if (!diskLoaded) mutatedBeforeDiskLoad = true
            phrases.clear()
            phrases.addAll(defaults)
            sortLocked()
            diskLoaded = true
            phrases.toList()
        }
        persistAsync(snapshot, onPersisted)
        dispatchChanged()
        return snapshot
    }

    fun reloadFromDisk(): List<QuickPhraseItem> {
        if (pendingWrites.get() > 0 && !isOnMainThread()) {
            runCatching { ioExecutor.submit {}.get(1_000L, TimeUnit.MILLISECONDS) }
        }
        synchronized(lock) {
            if (closed) return emptyList()
            if (pendingWrites.get() > 0) {
                sortLocked()
                return phrases.toList()
            }
            diskLoaded = false
            mutatedBeforeDiskLoad = false
        }
        loadFromDiskIfNeeded(notifyIfLoaded = true)
        synchronized(lock) {
            sortLocked()
            return phrases.toList()
        }
    }

    fun togglePin(id: String, onPersisted: (() -> Unit)? = null): Boolean {
        if (id.isEmpty()) return false
        ensureLoadedAsync()
        val now = System.currentTimeMillis()
        val snapshot: List<QuickPhraseItem> = synchronized(lock) {
            if (closed) return false
            if (!diskLoaded) mutatedBeforeDiskLoad = true
            val idx = phrases.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val target = phrases[idx]
            phrases[idx] = target.copy(pinned = !target.pinned, updatedAtMs = max(now, target.updatedAtMs + 1L))
            sortLocked()
            phrases.toList()
        }
        persistAsync(snapshot, onPersisted)
        dispatchChanged()
        return true
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        runCatching { ioExecutor.shutdown() }
        if (!isOnMainThread()) {
            runCatching { ioExecutor.awaitTermination(500L, TimeUnit.MILLISECONDS) }
        }
    }

    companion object {
        private val globalDiskIoLock = Any()
        private const val MAX_PHRASES = 200
        private const val MAX_TITLE_LEN = 32
        private const val MAX_CONTENT_LEN = 1000

        private fun defaultSeedPhrases(resolveTitle: ((Int) -> String)?): List<QuickPhraseItem> {
            val baseTs = 1_700_000_000_000L
            return listOf(
                QuickPhraseItem(
                    id = "seed_reply_1",
                    category = QuickPhraseCategory.REPLY,
                    title = resolveTitle?.invoke(R.string.service_seed_reply_1) ?: "收到感谢",
                    content = "收到，谢谢！",
                    pinned = true,
                    updatedAtMs = baseTs + 120L
                ),
                QuickPhraseItem(
                    id = "seed_reply_2",
                    category = QuickPhraseCategory.REPLY,
                    title = resolveTitle?.invoke(R.string.service_seed_reply_2) ?: "马上处理",
                    content = "好的，马上处理",
                    pinned = false,
                    updatedAtMs = baseTs + 110L
                ),
                QuickPhraseItem(
                    id = "seed_reply_3",
                    category = QuickPhraseCategory.REPLY,
                    title = resolveTitle?.invoke(R.string.service_seed_reply_3) ?: "开会稍后",
                    content = "正在开会，稍后联系您",
                    pinned = false,
                    updatedAtMs = baseTs + 100L
                ),
                QuickPhraseItem(
                    id = "seed_reply_4",
                    category = QuickPhraseCategory.REPLY,
                    title = resolveTitle?.invoke(R.string.service_seed_reply_4) ?: "稍等回复",
                    content = "稍等一下，马上回复您",
                    pinned = false,
                    updatedAtMs = baseTs + 90L
                ),
                QuickPhraseItem(
                    id = "seed_contact_1",
                    category = QuickPhraseCategory.CONTACT,
                    title = resolveTitle?.invoke(R.string.service_seed_contact_1) ?: "快递放门口",
                    content = "麻烦放门口/快递柜，谢谢！",
                    pinned = false,
                    updatedAtMs = baseTs + 80L
                ),
                QuickPhraseItem(
                    id = "seed_contact_2",
                    category = QuickPhraseCategory.CONTACT,
                    title = resolveTitle?.invoke(R.string.service_seed_contact_2) ?: "到了联系我",
                    content = "到了请联系我，谢谢！",
                    pinned = false,
                    updatedAtMs = baseTs + 70L
                ),
                QuickPhraseItem(
                    id = "seed_work_1",
                    category = QuickPhraseCategory.WORK,
                    title = resolveTitle?.invoke(R.string.service_seed_work_1) ?: "今日日报",
                    content = "今日日报 {date}：",
                    pinned = false,
                    updatedAtMs = baseTs + 60L
                ),
                QuickPhraseItem(
                    id = "seed_work_2",
                    category = QuickPhraseCategory.WORK,
                    title = resolveTitle?.invoke(R.string.service_seed_work_2) ?: "会议纪要",
                    content = "会议纪要 {cn_date} {weekday}：",
                    pinned = false,
                    updatedAtMs = baseTs + 50L
                ),
                QuickPhraseItem(
                    id = "seed_work_3",
                    category = QuickPhraseCategory.WORK,
                    title = resolveTitle?.invoke(R.string.service_seed_work_3) ?: "请查收确认",
                    content = "已发送，请查收确认，有问题随时沟通。",
                    pinned = false,
                    updatedAtMs = baseTs + 40L
                ),
                QuickPhraseItem(
                    id = "seed_custom_1",
                    category = QuickPhraseCategory.CUSTOM,
                    title = resolveTitle?.invoke(R.string.service_seed_custom_1) ?: "时间+剪贴板",
                    content = "当前时间 {time}，剪贴板：{clipboard}",
                    pinned = false,
                    updatedAtMs = baseTs + 30L
                )
            )
        }
    }
}

typealias QuickPhrasesStore = QuickPhraseStore
