package dev.nexime.ime

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.text.Html
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONObject

internal fun SharedPreferences.getLongCompat(key: String, defaultValue: Long = 0L): Long {
    return try {
        getLong(key, defaultValue)
    } catch (_: ClassCastException) {
        try {
            getInt(key, defaultValue.toInt()).toLong()
        } catch (_: Throwable) {
            defaultValue
        }
    }
}

data class ClipboardClipItem(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val pinned: Boolean = false,
    val imagePath: String? = null,
    val mimeType: String? = null,
    val sourceUriKey: String? = null
) {
    val isImage: Boolean
        get() = !imagePath.isNullOrEmpty() && !mimeType.isNullOrEmpty()

    val identityKey: String
        get() = if (isImage) {
            "img:${sourceUriKey?.takeIf { it.isNotEmpty() } ?: imagePath.orEmpty()}"
        } else {
            "txt:$text"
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

    internal val lock = Any()
    internal val appContext: Context = context.applicationContext ?: context
    internal val clipboardManager: ClipboardManager? = runCatching {
        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }.getOrNull()

    @Volatile
    var onStoreChanged: (() -> Unit)? = null

    @Volatile
    internal var recordingPaused: Boolean = false

    @Volatile
    private var suppressCurrentSystemClip: Boolean = false

    @Volatile
    private var suppressedIncognitoClipTimestamp: Long = 0L

    @Volatile
    private var recordingPausedSinceMs: Long = 0L

    @Volatile
    internal var suppressedScreenshotUntilSec: Long = 0L

    @Volatile
    private var diskLoadInFlight: Boolean = false

    @Volatile
    internal var lastMediaStoreScanMonoMs: Long = 0L

    internal val clips = ArrayList<ClipboardClipItem>()
    internal val dismissedSuggestionIds = HashSet<String>()
    internal val deletedKeysUntilNewCopy = HashSet<String>()
    internal val inFlightImageKeys = HashSet<String>()
    internal var lastObservedSystemClipKey: Pair<Long, String>? = null
    internal var lastObservedMediaScreenshotKey: String? = null
    @Volatile
    internal var selfPublishedUriKey: String? = null
    private var diskLoaded: Boolean = false
    internal var closed: Boolean = false

    internal var screenshotObserver: ContentObserver? = null

    internal val imageCacheDir: File by lazy {
        val baseDir = runCatching { appContext.filesDir }.getOrNull() ?: storageFile.parentFile
        File(baseDir, "clipboard_images")
    }

    internal val mainHandler: Handler? = runCatching {
        val looper = Looper.getMainLooper()
        if (looper != null) Handler(looper) else null
    }.getOrNull()

    internal val pendingScreenshotRetryRunnables = ArrayList<Runnable>(4)

    internal val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-clipboard-io").apply { isDaemon = true }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handlePrimaryClipChanged()
    }

    companion object {
        const val UNPINNED_TTL_MS = 3_600_000L
        const val MAX_UNPINNED_ITEMS = 20
        const val MAX_PINNED_ITEMS = 50
        const val MAX_UNPINNED_IMAGE_CLIPS = 10
        internal const val MAX_CLIP_LENGTH = 2000
        private const val MAX_HTML_EXTRACT_LENGTH = 32_768
        internal const val MAX_IMAGE_CLIP_BYTES = 20L * 1024L * 1024L
        private const val DUPLICATE_EVENT_WINDOW_MS = 350L
        internal const val MEDIA_SCAN_DEBOUNCE_MS = 250L
        internal const val FRESH_SYSTEM_CLIP_MAX_SKEW_MS = 60_000L
        internal const val RECENT_SCREENSHOT_WINDOW_SEC = 120L
        internal const val DEFAULT_SUGGESTION_MAX_AGE_MS = 120_000L
        internal val PENDING_SCREENSHOT_RETRY_DELAYS_MS = longArrayOf(350L, 900L, 1_800L)

        /**
         * Pure-JVM retention & cap logic:
         * - Pinned items never expire by TTL and are independently capped at [maxPinnedItems] (50).
         * - Unpinned items older than [unpinnedTtlMs] (1 hour) are automatically pruned.
         * - Surviving unpinned items are independently capped at [maxUnpinnedItems] (20) with at
         *   most [maxUnpinnedImageItems] (10) unpinned images, regardless of pinned item count.
         */
        fun normalizeAndFilterClips(
            items: List<ClipboardClipItem>,
            nowMs: Long = System.currentTimeMillis(),
            unpinnedTtlMs: Long = UNPINNED_TTL_MS,
            maxPinnedItems: Int = MAX_PINNED_ITEMS,
            maxUnpinnedItems: Int = MAX_UNPINNED_ITEMS,
            maxUnpinnedImageItems: Int = MAX_UNPINNED_IMAGE_CLIPS
        ): List<ClipboardClipItem> {
            val pinnedKept = items
                .asSequence()
                .filter { it.pinned }
                .sortedByDescending { it.timestampMs }
                .take(maxPinnedItems.coerceAtLeast(0))
                .toList()

            val unpinnedSorted = items
                .asSequence()
                .filter { !it.pinned }
                .filter { item -> nowMs - item.timestampMs <= unpinnedTtlMs }
                .sortedByDescending { it.timestampMs }
                .toList()

            val unpinnedCap = maxUnpinnedItems.coerceAtLeast(0)
            val unpinnedKept = ArrayList<ClipboardClipItem>(min(unpinnedCap, unpinnedSorted.size))
            var unpinnedImages = 0
            for (item in unpinnedSorted) {
                if (unpinnedKept.size >= unpinnedCap) break
                if (item.isImage) {
                    if (unpinnedImages >= maxUnpinnedImageItems) continue
                    unpinnedImages++
                }
                unpinnedKept.add(item)
            }

            val combined = ArrayList<ClipboardClipItem>(pinnedKept.size + unpinnedKept.size)
            combined.addAll(pinnedKept)
            combined.addAll(unpinnedKept)
            return combined
        }

        fun hasFullMediaPermission(context: Context): Boolean {
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_MEDIA_IMAGES
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                }
            }.getOrDefault(false)
        }

        /**
         * Returns `true` on Android 14+ (`API 34+`) when the user selected "Allow limited access"
         * (`READ_MEDIA_VISUAL_USER_SELECTED`) instead of full `READ_MEDIA_IMAGES`.
         * Automatic background detection of newly captured screenshots requires full media access.
         */
        fun hasPartialMediaPermissionOnly(context: Context): Boolean {
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    !hasFullMediaPermission(context) &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                        ) == PackageManager.PERMISSION_GRANTED
                } else {
                    false
                }
            }.getOrDefault(false)
        }

        fun hasMediaReadPermission(context: Context): Boolean {
            return hasFullMediaPermission(context)
        }
    }
    init {
        // Dispatch initial disk read onto ioExecutor so Main thread never blocks during IME startup.
        ensureDiskLoadedAsync()
        runCatching {
            clipboardManager?.addPrimaryClipChangedListener(clipListener)
        }
    }

    internal fun isOnMainThread(): Boolean {
        return runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        }.getOrDefault(false)
    }

    /**
     * Pauses or resumes clipboard & screenshot recording (e.g., for Incognito mode or Password fields).
     * While paused, clipboard listeners record only the clip description timestamp (never reading
     * clipboard content) so post-Incognito `syncSystemClipboardNow()` never harvests clips copied
     * during Incognito/Password sessions.
     */
    fun setRecordingPaused(paused: Boolean) {
        val wasPaused = recordingPaused
        if (paused) {
            if (!wasPaused) {
                recordingPausedSinceMs = System.currentTimeMillis()
            }
            recordingPaused = true
            cancelPendingScreenshotRetries()
        } else {
            if (wasPaused) {
                // Metadata-only check: if a clip was copied while paused (even when the IME was
                // backgrounded and missed OnPrimaryClipChangedListener), suppress it cleanly.
                val desc = runCatching { clipboardManager?.primaryClipDescription }.getOrNull()
                val descTs = runCatching { desc?.timestamp ?: 0L }.getOrDefault(0L)
                val pausedSince = recordingPausedSinceMs
                if (descTs > 0L && pausedSince > 0L && descTs >= pausedSince) {
                    synchronized(lock) {
                        if (descTs > suppressedIncognitoClipTimestamp) {
                            suppressedIncognitoClipTimestamp = descTs
                        }
                        suppressCurrentSystemClip = true
                    }
                }
                val nowSec = System.currentTimeMillis() / 1000L
                if (nowSec > suppressedScreenshotUntilSec) {
                    suppressedScreenshotUntilSec = nowSec
                }
                recordingPausedSinceMs = 0L
            }
            recordingPaused = false
        }
    }

    fun isRecordingPaused(): Boolean = recordingPaused

    private fun markCurrentSystemClipSuppressed() {
        // Metadata-only read: NEVER read primaryClip content while paused/Incognito.
        val desc = runCatching { clipboardManager?.primaryClipDescription }.getOrNull()
        val descTs = runCatching { desc?.timestamp ?: 0L }.getOrDefault(0L)
        val effectiveTs = if (descTs > 0L) descTs else System.currentTimeMillis()
        synchronized(lock) {
            if (effectiveTs > suppressedIncognitoClipTimestamp) {
                suppressedIncognitoClipTimestamp = effectiveTs
            }
            suppressCurrentSystemClip = true
        }
    }

    private fun shouldSuppressSystemClip(descTimestamp: Long, fromExplicitSync: Boolean): Boolean {
        synchronized(lock) {
            if (!suppressCurrentSystemClip) return false
            val suppressedTs = suppressedIncognitoClipTimestamp
            if (descTimestamp > 0L && suppressedTs > 0L) {
                if (descTimestamp <= suppressedTs) {
                    return true
                }
                // A genuinely newer clip arrived outside Incognito — resume normal recording.
                suppressCurrentSystemClip = false
                suppressedIncognitoClipTimestamp = 0L
                return false
            }
            if (fromExplicitSync) {
                return true
            }
            // Explicit OnPrimaryClipChangedListener callback outside Incognito without timestamp metadata.
            suppressCurrentSystemClip = false
            suppressedIncognitoClipTimestamp = 0L
            return false
        }
    }

    internal fun dispatchClipsChanged(
        items: List<ClipboardClipItem>,
        suggestion: ClipboardClipItem?
    ) {
        val cb = onClipsChanged
        val storeCb = onStoreChanged
        if (cb == null && storeCb == null) return
        val handler = mainHandler
        if (handler == null || Looper.myLooper() === Looper.getMainLooper()) {
            cb?.invoke(items, suggestion)
            storeCb?.invoke()
        } else {
            handler.post {
                cb?.invoke(items, suggestion)
                storeCb?.invoke()
            }
        }
    }

    fun markSelfPublishedClipUri(uri: Uri) {
        selfPublishedUriKey = uri.toString()
    }

    internal fun ensureDiskLoadedAsync() {
        val shouldLoad = synchronized(lock) { !diskLoaded && !closed }
        if (!shouldLoad) return
        if (!isOnMainThread()) {
            loadFromDiskIfNeeded()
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

    internal fun loadFromDiskIfNeeded(notifyIfLoaded: Boolean = false) {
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

        var loadedSnapshot: List<ClipboardClipItem>? = null
        var loadedSuggestion: ClipboardClipItem? = null
        var prunedExpired = false
        var snapshotSysKey: Pair<Long, String>? = null
        var snapshotMediaKey: String? = null

        runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            var persistedLastSysKey: Pair<Long, String>? = null
            var persistedLastMediaKey: String? = null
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
                val lastMedia = rootObj.optString("lastMediaScreenshotKey", "")
                if (lastMedia.isNotEmpty()) {
                    persistedLastMediaKey = lastMedia
                }
                rootObj.optJSONArray("clips")
            }

            val loaded = ArrayList<ClipboardClipItem>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val imagePath = obj.optString("imagePath", "").trim().takeIf { it.isNotEmpty() }
                    val mimeType = obj.optString("mimeType", "").trim().takeIf { it.isNotEmpty() }
                    val sourceUriKey = obj.optString("sourceUriKey", "").trim().takeIf { it.isNotEmpty() }
                    val text = obj.optString("text", "").trim()
                    val id = obj.optString("id", "").ifEmpty { UUID.randomUUID().toString() }
                    val ts = obj.optLong("timestampMs", 0L)
                    val pinned = obj.optBoolean("pinned", false)

                    if (imagePath != null && mimeType != null) {
                        val imgFile = File(imagePath)
                        if (!runCatching { imgFile.exists() && imgFile.isFile && imgFile.length() > 0L }.getOrDefault(false)) {
                            continue
                        }
                        loaded.add(
                            ClipboardClipItem(
                                id = id,
                                text = text.ifEmpty { appContext.getString(R.string.keyboard_image) },
                                timestampMs = ts,
                                pinned = pinned,
                                imagePath = imagePath,
                                mimeType = mimeType,
                                sourceUriKey = sourceUriKey
                            )
                        )
                    } else {
                        if (text.isEmpty() || text.length > MAX_CLIP_LENGTH) continue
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
            }

            val nowMs = System.currentTimeMillis()
            synchronized(lock) {
                if (diskLoaded) return@runCatching
                val seenIdentity = HashSet<String>()
                // Preserve any clips captured in-memory prior to Direct-Boot unlock ahead of disk entries
                val merged = ArrayList<ClipboardClipItem>(clips.size + loaded.size)
                for (item in clips) {
                    if (seenIdentity.add(item.identityKey)) {
                        merged.add(item)
                    }
                }
                for (item in loaded) {
                    if (seenIdentity.add(item.identityKey)) {
                        merged.add(item)
                    }
                }
                clips.clear()
                clips.addAll(merged)
                if (lastObservedSystemClipKey == null && persistedLastSysKey != null) {
                    lastObservedSystemClipKey = persistedLastSysKey
                }
                if (lastObservedMediaScreenshotKey == null && persistedLastMediaKey != null) {
                    lastObservedMediaScreenshotKey = persistedLastMediaKey
                }
                prunedExpired = normalizeAndEvictLocked(nowMs)
                diskLoaded = true
                loadedSnapshot = clips.toList()
                loadedSuggestion = getRecentSuggestionLocked(nowMs = nowMs)
                snapshotSysKey = lastObservedSystemClipKey
                snapshotMediaKey = lastObservedMediaScreenshotKey
            }
        }

        val finalSnap = loadedSnapshot
        if (finalSnap != null) {
            if (prunedExpired) {
                persistAsync(finalSnap, snapshotSysKey, snapshotMediaKey)
            }
            if (notifyIfLoaded) {
                dispatchClipsChanged(finalSnap, loadedSuggestion)
            }
        }
    }

    internal fun normalizeAndEvictLocked(nowMs: Long = System.currentTimeMillis()): Boolean {
        val beforeCount = clips.size
        val filtered = normalizeAndFilterClips(
            items = clips,
            nowMs = nowMs,
            unpinnedTtlMs = UNPINNED_TTL_MS,
            maxPinnedItems = MAX_PINNED_ITEMS,
            maxUnpinnedItems = MAX_UNPINNED_ITEMS,
            maxUnpinnedImageItems = MAX_UNPINNED_IMAGE_CLIPS
        )
        val changed = filtered.size != beforeCount || filtered != clips
        clips.clear()
        clips.addAll(filtered)

        val activeIds = clips.mapTo(HashSet(clips.size)) { it.id }
        dismissedSuggestionIds.retainAll(activeIds)
        return changed
    }

    internal fun getRecentSuggestionLocked(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_SUGGESTION_MAX_AGE_MS
    ): ClipboardClipItem? {
        val newest = clips.maxByOrNull { it.timestampMs } ?: return null
        if (newest.id in dismissedSuggestionIds) return null
        val age = nowMs - newest.timestampMs
        return if (age in 0L..maxAgeMs) newest else null
    }

    internal fun persistAsync(
        snapshot: List<ClipboardClipItem>,
        observedSysKey: Pair<Long, String>?,
        observedMediaKey: String? = synchronized(lock) { lastObservedMediaScreenshotKey }
    ) {
        synchronized(lock) {
            if (closed) return
        }
        runCatching {
            ioExecutor.execute {
                pruneOrphanedImageFiles(snapshot)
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
                                    if (!item.imagePath.isNullOrEmpty()) {
                                        put("imagePath", item.imagePath)
                                    }
                                    if (!item.mimeType.isNullOrEmpty()) {
                                        put("mimeType", item.mimeType)
                                    }
                                    if (!item.sourceUriKey.isNullOrEmpty()) {
                                        put("sourceUriKey", item.sourceUriKey)
                                    }
                                }
                            )
                        }
                        val root = JSONObject().apply {
                            put("version", 3)
                            put("clips", arr)
                            if (observedSysKey != null) {
                                put("lastSysTs", observedSysKey.first)
                                put("lastSysText", observedSysKey.second)
                            }
                            if (!observedMediaKey.isNullOrEmpty()) {
                                put("lastMediaScreenshotKey", observedMediaKey)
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

    internal fun isDescriptionSensitive(description: ClipDescription?): Boolean {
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

    internal fun hasSupportedTextMimeType(description: ClipDescription): Boolean {
        return runCatching {
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        }.getOrDefault(false)
    }

    internal fun extractClipText(clip: ClipData): String? {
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
        if (recordingPaused) return
        ensureDiskLoadedAsync()
        val cm = clipboardManager ?: return

        // 1. Pre-check hasPrimaryClip() + primaryClipDescription BEFORE getPrimaryClip() to avoid
        //    Android 12–16 privacy banners on empty or sensitive password clips.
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

        val preDescTs = runCatching { preDesc.timestamp }.getOrDefault(0L)
        if (shouldSuppressSystemClip(preDescTs, fromExplicitSync)) return

        if (isDescriptionSensitive(preDesc)) return
        val canHaveText = hasSupportedTextMimeType(preDesc)
        val canHaveImage = mayContainImageClip(preDesc)
        if (!canHaveText && !canHaveImage) return

        val clip = try {
            cm.primaryClip
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        } ?: return

        val sysTs = runCatching {
            val ts = clip.description?.timestamp ?: preDesc.timestamp
            if (ts > 0L) ts else -1L
        }.getOrDefault(-1L)

        // 2. Prioritize Rich Image / Screenshot URI clips (all ContentResolver I/O runs off-Main on ioExecutor)
        if (canHaveImage) {
            val imageCand = extractClipImageUri(clip, preDesc, allowContentResolverLookup = false)
            if (imageCand != null) {
                val uriStr = imageCand.uri.toString()
                if (uriStr == selfPublishedUriKey) {
                    return
                }
                val sysIdentity = "img:$uriStr"
                var shouldIngest = false
                synchronized(lock) {
                    if (closed || recordingPaused) return
                    if (uriStr in inFlightImageKeys) return
                    val prevSysKey = lastObservedSystemClipKey
                    if (fromExplicitSync) {
                        if (prevSysKey != null) {
                            if (sysTs > 0L && prevSysKey.first > 0L) {
                                if (prevSysKey.first == sysTs && prevSysKey.second == sysIdentity) {
                                    return
                                }
                            } else if (prevSysKey.second == sysIdentity || sysIdentity in deletedKeysUntilNewCopy) {
                                return
                            }
                        } else {
                            if (sysIdentity in deletedKeysUntilNewCopy) {
                                lastObservedSystemClipKey = sysTs to sysIdentity
                                return
                            }
                            val existingOnInit = clips.firstOrNull { it.isImage && it.sourceUriKey == uriStr }
                            if (
                                existingOnInit != null &&
                                (sysTs <= 0L || sysTs <= existingOnInit.timestampMs + 1_000L)
                            ) {
                                lastObservedSystemClipKey = sysTs to sysIdentity
                                return
                            }
                        }
                    }
                    inFlightImageKeys.add(uriStr)
                    shouldIngest = true
                }

                if (shouldIngest) {
                    ingestImageUriAsync(
                        uri = imageCand.uri,
                        sourceKey = uriStr,
                        sysTs = sysTs,
                        descriptionLabel = imageCand.descriptionLabel,
                        fromExplicitSync = fromExplicitSync,
                        verifyImageMimeOnWorker = imageCand.declaredMime == "image/*"
                    )
                    if (!canHaveText || imageCand.declaredMime != "image/*") return
                }
            }
        }

        if (!canHaveText) return
        val trimmed = extractClipText(clip) ?: return

        val rawNow = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        val txtIdentity = "txt:$trimmed"

        synchronized(lock) {
            if (closed || recordingPaused) return

            val prevSysKey = lastObservedSystemClipKey
            val currentSysKey = sysTs to trimmed

            if (fromExplicitSync) {
                if (prevSysKey != null) {
                    if (sysTs > 0L && prevSysKey.first > 0L) {
                        if (prevSysKey.first == sysTs && prevSysKey.second == trimmed) {
                            return
                        }
                        deletedKeysUntilNewCopy.remove(txtIdentity)
                    } else if (prevSysKey.second == trimmed || txtIdentity in deletedKeysUntilNewCopy) {
                        return
                    }
                } else {
                    if (txtIdentity in deletedKeysUntilNewCopy) {
                        lastObservedSystemClipKey = currentSysKey
                        return
                    }
                    val existingOnInit = clips.firstOrNull { !it.isImage && it.text == trimmed }
                    if (existingOnInit != null &&
                        (sysTs <= 0L || sysTs <= existingOnInit.timestampMs + 1_000L)
                    ) {
                        lastObservedSystemClipKey = currentSysKey
                        return
                    }
                }
            } else {
                deletedKeysUntilNewCopy.remove(txtIdentity)
            }

            val newest = clips.maxByOrNull { it.timestampMs }
            val prevMax = newest?.timestampMs ?: 0L
            // Preserve genuine older system copy timestamps on initial sync so hours-old clipboard
            // contents do not falsely trigger the ephemeral paste suggestion bar.
            val candidateBaseTs = if (fromExplicitSync &&
                sysTs > 0L &&
                rawNow - sysTs > FRESH_SYSTEM_CLIP_MAX_SKEW_MS
            ) {
                sysTs
            } else {
                if (rawNow == prevMax) rawNow + 1L else rawNow
            }

            val existingIdx = clips.indexOfFirst { !it.isImage && it.text == trimmed }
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
            normalizeAndEvictLocked(rawNow)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = rawNow)
            snapshotSysKey = lastObservedSystemClipKey
        }

        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    private fun handlePrimaryClipChanged() {
        if (recordingPaused) {
            markCurrentSystemClipSuppressed()
            return
        }
        capturePrimaryClip(fromExplicitSync = false)
    }

    /**
     * Explicitly synchronizes the current system primary clip (both text AND screenshots/images)
     * plus recent MediaStore screenshots once the IME window is active/shown (`onWindowShown` /
     * `onStartInputView`). All disk, ContentResolver, and MediaStore I/O runs completely off-Main.
     */
    fun syncSystemClipboardNow(forceMediaScan: Boolean = false): List<ClipboardClipItem> {
        if (recordingPaused) {
            return getClips()
        }
        ensureDiskLoadedAsync()
        capturePrimaryClip(fromExplicitSync = true)
        pollRecentScreenshotFromMediaStore(scheduleRetryOnPending = true, force = forceMediaScan)
        return getClips()
    }

    fun addPinnedClip(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CLIP_LENGTH) return false
        ensureDiskLoadedAsync()

        val rawNow = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null

        synchronized(lock) {
            if (closed) return false
            deletedKeysUntilNewCopy.remove("txt:$trimmed")
            val prevMax = clips.maxOfOrNull { it.timestampMs } ?: 0L
            val now = if (rawNow <= prevMax) prevMax + 1L else rawNow

            val existingIdx = clips.indexOfFirst { !it.isImage && it.text == trimmed }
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
            normalizeAndEvictLocked(rawNow)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = rawNow)
            snapshotSysKey = lastObservedSystemClipKey
        }

        val finalClips = snapshotClips ?: return false
        persistAsync(finalClips, snapshotSysKey)
        dispatchClipsChanged(finalClips, snapshotSuggestion)
        return true
    }

    fun getItems(): List<ClipboardClipItem> = getClips()

    fun getClips(): List<ClipboardClipItem> {
        ensureDiskLoadedAsync()
        val nowMs = System.currentTimeMillis()
        var pruned = false
        var snapshotSysKey: Pair<Long, String>? = null
        val snapshot: List<ClipboardClipItem>
        synchronized(lock) {
            pruned = normalizeAndEvictLocked(nowMs)
            snapshot = clips.toList()
            snapshotSysKey = lastObservedSystemClipKey
        }
        if (pruned) {
            persistAsync(snapshot, snapshotSysKey)
        }
        return snapshot
    }

    fun getRecentSuggestion(maxAgeMs: Long = DEFAULT_SUGGESTION_MAX_AGE_MS): ClipboardClipItem? {
        ensureDiskLoadedAsync()
        val nowMs = System.currentTimeMillis()
        synchronized(lock) {
            normalizeAndEvictLocked(nowMs)
            return getRecentSuggestionLocked(nowMs = nowMs, maxAgeMs = maxAgeMs)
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
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    fun togglePin(id: String) {
        if (id.isEmpty()) return
        ensureDiskLoadedAsync()
        val nowMs = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            val idx = clips.indexOfFirst { it.id == id }
            if (idx < 0) return
            val target = clips[idx]
            val nextPinned = !target.pinned
            // Grant a fresh 1-hour TTL window when unpinning so long-pinned clips aren't evicted immediately.
            clips[idx] = if (target.pinned && !nextPinned) {
                target.copy(pinned = false, timestampMs = nowMs)
            } else {
                target.copy(pinned = nextPinned)
            }
            normalizeAndEvictLocked(nowMs)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = nowMs)
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    fun deleteClip(id: String) {
        if (id.isEmpty()) return
        ensureDiskLoadedAsync()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            val idx = clips.indexOfFirst { it.id == id }
            if (idx < 0) return
            val removedItem = clips.removeAt(idx)
            deletedKeysUntilNewCopy.add(removedItem.identityKey)
            dismissedSuggestionIds.remove(id)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked()
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    /**
     * Multi-select batch deletion of clipboard items by ID.
     */
    fun removeItems(ids: Set<String>) {
        if (ids.isEmpty()) return
        ensureDiskLoadedAsync()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            var removedAny = false
            val iter = clips.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (item.id in ids) {
                    deletedKeysUntilNewCopy.add(item.identityKey)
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
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    /**
     * Multi-select batch pin/unpin of clipboard items by ID.
     */
    fun pinItems(ids: Set<String>, pinned: Boolean) {
        if (ids.isEmpty()) return
        ensureDiskLoadedAsync()
        val nowMs = System.currentTimeMillis()
        var snapshotClips: List<ClipboardClipItem>? = null
        var snapshotSuggestion: ClipboardClipItem? = null
        var snapshotSysKey: Pair<Long, String>? = null
        synchronized(lock) {
            if (closed) return
            var changedAny = false
            for (i in clips.indices) {
                val item = clips[i]
                if (item.id in ids && item.pinned != pinned) {
                    // Grant a fresh 1-hour TTL window when unpinning so long-pinned clips aren't evicted immediately.
                    clips[i] = if (item.pinned && !pinned) {
                        item.copy(pinned = false, timestampMs = nowMs)
                    } else {
                        item.copy(pinned = pinned)
                    }
                    changedAny = true
                }
            }
            if (!changedAny) return
            normalizeAndEvictLocked(nowMs)
            snapshotClips = clips.toList()
            snapshotSuggestion = getRecentSuggestionLocked(nowMs = nowMs)
            snapshotSysKey = lastObservedSystemClipKey
        }
        val finalClips = snapshotClips ?: return
        persistAsync(finalClips, snapshotSysKey)
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    fun clearUnpinned() {
        ensureDiskLoadedAsync()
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
                    deletedKeysUntilNewCopy.add(item.identityKey)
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
        dispatchClipsChanged(finalClips, snapshotSuggestion)
    }

    override fun close() {
        cancelPendingScreenshotRetries()
        stopScreenshotObserver()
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
