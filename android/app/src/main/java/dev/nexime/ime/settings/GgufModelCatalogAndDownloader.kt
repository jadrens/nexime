package dev.nexime.ime

import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import android.content.Context
import androidx.annotation.StringRes

internal enum class GgufModelSlot {
    PINYIN_MAIN,
    CHIBOARD
}

internal data class GgufModelPreset(
    val id: String,
    val slot: GgufModelSlot,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    val sizeMb: Int,
    val url: String,
    val targetFileName: String
)

internal data class InstalledGgufModel(
    val fileName: String,
    val slot: GgufModelSlot,
    val sizeMb: Int,
    val presetId: String?,
    val isLegacyBundled: Boolean,
    val isSelectedForSlot: Boolean
) {
    fun displayTitle(context: Context): String {
        val preset = presetId?.let { id -> GgufModelCatalog.PRESETS.firstOrNull { it.id == id } }
        if (preset != null) return context.getString(preset.titleRes)
        if (fileName == GgufModelCatalog.BUNDLED_V2_FILE_NAME) {
            return context.getString(R.string.settings_qwen3_0_6b_v2_general_model)
        }
        if (fileName == GgufModelCatalog.LEGACY_CHIBOARD_FILE_NAME) {
            return context.getString(R.string.settings_qwen3_0_6b_chiboard_model)
        }
        return fileName.removeSuffix(".gguf")
    }
}

internal data class GgufInventorySnapshot(
    val models: List<InstalledGgufModel>,
    val activeMainModel: InstalledGgufModel?,
    val activeChiboardModel: InstalledGgufModel?
)

internal object GgufModelCatalog {
    const val CDN_BASE_URL = "https://file.koi.ci/d/cdn"
    const val BUNDLED_V2_FILE_NAME = "nexime-bundled-pinyin-v2-q4_k_m.gguf"
    const val LEGACY_MAIN_FILE_NAME = "qwen3_pinyin_0.6b_q4_k_m.gguf"
    const val LEGACY_CHIBOARD_FILE_NAME = "qwen3_chiboard_0.6b_q4_k_m.gguf"

    val PRESETS: List<GgufModelPreset> = listOf(
        GgufModelPreset(
            id = "v2_q4_k_m",
            slot = GgufModelSlot.PINYIN_MAIN,
            titleRes = R.string.settings_qwen3_0_6b_pinyin_v2_q4,
            descriptionRes = R.string.settings_smallest_download_recommended,
            sizeMb = 378,
            url = "$CDN_BASE_URL/qwen3-0.6b-pinyin-v2-q4_k_m.gguf",
            targetFileName = "qwen3-0.6b-pinyin-v2-q4_k_m.gguf"
        ),
        GgufModelPreset(
            id = "v2_q5_k_m",
            slot = GgufModelSlot.PINYIN_MAIN,
            titleRes = R.string.settings_qwen3_0_6b_pinyin_v2_q5,
            descriptionRes = R.string.settings_medium_download_size,
            sizeMb = 424,
            url = "$CDN_BASE_URL/qwen3-0.6b-pinyin-v2-q5_k_m.gguf",
            targetFileName = "qwen3-0.6b-pinyin-v2-q5_k_m.gguf"
        ),
        GgufModelPreset(
            id = "v2_q8_0",
            slot = GgufModelSlot.PINYIN_MAIN,
            titleRes = R.string.settings_qwen3_0_6b_pinyin_v2_q8,
            descriptionRes = R.string.settings_largest_download,
            sizeMb = 610,
            url = "$CDN_BASE_URL/qwen3-0.6b-pinyin-v2-q8_0.gguf",
            targetFileName = "qwen3-0.6b-pinyin-v2-q8_0.gguf"
        )
    )

    fun inferSlotFromName(name: String): GgufModelSlot {
        return if (name.contains("chiboard", ignoreCase = true)) {
            GgufModelSlot.CHIBOARD
        } else {
            GgufModelSlot.PINYIN_MAIN
        }
    }

    fun sanitizeGgufFileName(rawName: String?, slot: GgufModelSlot): String {
        val base = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.trim()
            .orEmpty()
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.')
            .take(96)
        if (cleaned.isEmpty() || cleaned.equals(".gguf", ignoreCase = true)) {
            return when (slot) {
                GgufModelSlot.PINYIN_MAIN -> LEGACY_MAIN_FILE_NAME
                GgufModelSlot.CHIBOARD -> LEGACY_CHIBOARD_FILE_NAME
            }
        }
        val fileName = if (cleaned.endsWith(".gguf", ignoreCase = true)) cleaned else "$cleaned.gguf"
        return if (fileName.equals(BUNDLED_V2_FILE_NAME, ignoreCase = true)) "imported-$fileName" else fileName
    }

    fun isValidGgufFile(file: File): Boolean {
        return file.exists() && file.isFile && file.length() >= SettingsActivity.MIN_VALID_GGUF_BYTES
    }

    fun resolveEffectiveModelFile(
        modelsDir: File,
        slot: GgufModelSlot,
        preferredFileName: String?
    ): File? {
        val trimmed = preferredFileName?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') }
        if (trimmed != null) {
            val preferred = File(modelsDir, trimmed)
            if (isValidGgufFile(preferred)) {
                return preferred
            }
        }
        if (slot == GgufModelSlot.PINYIN_MAIN) {
            val bundled = File(modelsDir, BUNDLED_V2_FILE_NAME)
            if (isValidGgufFile(bundled)) return bundled
        }
        val presetCandidates = PRESETS
            .filter { it.slot == slot }
            .map { File(modelsDir, it.targetFileName) }
        for (candidate in presetCandidates) {
            if (isValidGgufFile(candidate)) return candidate
        }
        val legacy = File(
            modelsDir,
            if (slot == GgufModelSlot.CHIBOARD) LEGACY_CHIBOARD_FILE_NAME else LEGACY_MAIN_FILE_NAME
        )
        if (isValidGgufFile(legacy)) return legacy

        val discovered = modelsDir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && isValidGgufFile(it) }
            ?.filter { inferSlotFromName(it.name) == slot }
            ?.sortedByDescending { it.lastModified() }
            ?.firstOrNull()
        return discovered
    }

    fun scanInstalledModels(
        modelsDir: File,
        selectedMainFileName: String?,
        selectedChiboardFileName: String?
    ): GgufInventorySnapshot {
        val rawFiles = modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && isValidGgufFile(it) }
            .orEmpty()
        if (rawFiles.isEmpty()) {
            return GgufInventorySnapshot(emptyList(), null, null)
        }
        val effectiveMainName = resolveEffectiveModelFile(modelsDir, GgufModelSlot.PINYIN_MAIN, selectedMainFileName)?.name
        val effectiveChiboardName = resolveEffectiveModelFile(modelsDir, GgufModelSlot.CHIBOARD, selectedChiboardFileName)?.name

        val installed = rawFiles.map { f ->
            val matchedPreset = PRESETS.firstOrNull { it.targetFileName.equals(f.name, ignoreCase = true) }
            val slot = matchedPreset?.slot ?: inferSlotFromName(f.name)
            val selectedForSlot = when (slot) {
                GgufModelSlot.PINYIN_MAIN -> f.name == effectiveMainName
                GgufModelSlot.CHIBOARD -> f.name == effectiveChiboardName
            }
            InstalledGgufModel(
                fileName = f.name,
                slot = slot,
                sizeMb = (f.length() / (1024L * 1024L)).toInt(),
                presetId = matchedPreset?.id,
                isLegacyBundled = f.name == BUNDLED_V2_FILE_NAME ||
                    f.name == LEGACY_MAIN_FILE_NAME || f.name == LEGACY_CHIBOARD_FILE_NAME,
                isSelectedForSlot = selectedForSlot
            )
        }.sortedWith(
            compareByDescending<InstalledGgufModel> { it.isSelectedForSlot }
                .thenBy { it.slot.ordinal }
                .thenBy { it.fileName.lowercase() }
        )

        return GgufInventorySnapshot(
            models = installed,
            activeMainModel = installed.firstOrNull { it.slot == GgufModelSlot.PINYIN_MAIN && it.isSelectedForSlot },
            activeChiboardModel = installed.firstOrNull { it.slot == GgufModelSlot.CHIBOARD && it.isSelectedForSlot }
        )
    }
}

internal sealed class GgufDownloadResult {
    data class Success(val bytesWritten: Long) : GgufDownloadResult()
    object Cancelled : GgufDownloadResult()
    class Failure(@StringRes val messageRes: Int, vararg val formatArgs: Any) : GgufDownloadResult() {
        fun message(context: Context): String = context.getString(messageRes, *formatArgs)
    }
}

internal object GgufModelDownloader {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MIN_VALID_GGUF_BYTES = SettingsActivity.MIN_VALID_GGUF_BYTES

    fun isGgufMagicBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'G'.code.toByte() &&
            bytes[2] == 'U'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
    }

    fun inferSlotFromUrl(url: String): GgufModelSlot {
        return if (url.contains("chiboard", ignoreCase = true)) {
            GgufModelSlot.CHIBOARD
        } else {
            GgufModelSlot.PINYIN_MAIN
        }
    }

    fun targetFileForSlot(modelsDir: File, slot: GgufModelSlot): File {
        val name = when (slot) {
            GgufModelSlot.PINYIN_MAIN -> "qwen3_pinyin_0.6b_q4_k_m.gguf"
            GgufModelSlot.CHIBOARD -> "qwen3_chiboard_0.6b_q4_k_m.gguf"
        }
        return File(modelsDir, name)
    }

    fun downloadGguf(
        urlString: String,
        targetFile: File,
        cancelled: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): GgufDownloadResult {
        val trimmed = urlString.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return GgufDownloadResult.Failure(R.string.settings_please_enter_a_valid_http_or)
        }

        val parentDir = targetFile.parentFile ?: return GgufDownloadResult.Failure(R.string.settings_failed_to_resolve_models_directory)
        parentDir.mkdirs()

        @Suppress("DEPRECATION")
        val tmpFile = File(
            parentDir,
            "${targetFile.name}.${Process.myPid()}_${Thread.currentThread().id}.downloading"
        )
        var conn: HttpURLConnection? = null
        var replaced = false
        return try {
            conn = openWithRedirects(trimmed)
            val code = conn.responseCode
            if (code !in 200..299) {
                return GgufDownloadResult.Failure(R.string.settings_download_failed_server_returned_http_1, code)
            }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            val magic = ByteArray(4)
            var magicCollected = 0
            var lastReportedBytes = -1L

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelled.get()) {
                            return GgufDownloadResult.Cancelled
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue

                        if (magicCollected < 4) {
                            val take = minOf(4 - magicCollected, n)
                            System.arraycopy(buf, 0, magic, magicCollected, take)
                            magicCollected += take
                            if (magicCollected == 4 && !isGgufMagicBytes(magic)) {
                                return GgufDownloadResult.Failure(R.string.settings_downloaded_file_is_not_a_valid)
                            }
                        }

                        output.write(buf, 0, n)
                        downloaded += n
                        if (downloaded - lastReportedBytes >= 2L * 1024L * 1024L ||
                            (totalBytes > 0L && downloaded >= totalBytes)
                        ) {
                            lastReportedBytes = downloaded
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }

            if (cancelled.get()) {
                return GgufDownloadResult.Cancelled
            }
            if (magicCollected < 4 || !isGgufMagicBytes(magic)) {
                return GgufDownloadResult.Failure(R.string.settings_downloaded_file_is_not_a_valid_2)
            }
            if (downloaded < MIN_VALID_GGUF_BYTES) {
                return GgufDownloadResult.Failure(R.string.settings_downloaded_file_is_incomplete_10_mb)
            }
            if (totalBytes > 0L && downloaded != totalBytes) {
                return GgufDownloadResult.Failure(R.string.settings_download_interrupted_1_d_mb_2, downloaded / (1024 * 1024), totalBytes / (1024 * 1024))
            }

            replaced = atomicReplace(tmpFile, targetFile)
            if (!replaced) {
                return GgufDownloadResult.Failure(R.string.settings_failed_to_save_model_file_check)
            }
            onProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded)
            GgufDownloadResult.Success(downloaded)
        } catch (t: Throwable) {
            if (cancelled.get()) {
                GgufDownloadResult.Cancelled
            } else {
                val detail = t.message?.take(120) ?: t.javaClass.simpleName
                GgufDownloadResult.Failure(R.string.settings_download_error_1_s, detail)
            }
        } finally {
            runCatching { conn?.disconnect() }
            if (!replaced && tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun openWithRedirects(initialUrl: String): HttpURLConnection {
        var current = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NexIME-Android/1.0")
                setRequestProperty("Accept", "application/octet-stream, */*")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect without Location header")
                }
                current = URL(URL(current), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun atomicReplace(tmpFile: File, targetFile: File): Boolean {
        if (tmpFile.renameTo(targetFile)) return true
        val backup = File(targetFile.parentFile, "${targetFile.name}.bak")
        val hadExisting = targetFile.exists()
        if (hadExisting) {
            if (backup.exists()) backup.delete()
            if (!targetFile.renameTo(backup)) return false
        }
        return if (tmpFile.renameTo(targetFile)) {
            if (hadExisting && backup.exists()) backup.delete()
            true
        } else {
            if (hadExisting && backup.exists()) backup.renameTo(targetFile)
            false
        }
    }
}
