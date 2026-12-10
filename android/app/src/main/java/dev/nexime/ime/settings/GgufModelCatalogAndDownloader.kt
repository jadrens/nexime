package dev.nexime.ime

import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

internal enum class GgufModelSlot {
    PINYIN_MAIN,
    CHIBOARD
}

internal data class GgufModelPreset(
    val id: String,
    val slot: GgufModelSlot,
    val titleZh: String,
    val titleEn: String,
    val titleJa: String,
    val descZh: String,
    val descEn: String,
    val descJa: String,
    val sizeMb: Int,
    val url: String,
    val targetFileName: String
) {
    fun title(lang: NeximeUiLang): String = NeximeUiLocale.tr(lang, titleZh, titleEn, titleJa)
    fun desc(lang: NeximeUiLang): String = NeximeUiLocale.tr(lang, descZh, descEn, descJa)
}

internal data class InstalledGgufModel(
    val fileName: String,
    val slot: GgufModelSlot,
    val sizeMb: Int,
    val presetId: String?,
    val isLegacyBundled: Boolean,
    val isSelectedForSlot: Boolean
) {
    fun displayTitle(lang: NeximeUiLang): String {
        val preset = presetId?.let { id -> GgufModelCatalog.PRESETS.firstOrNull { it.id == id } }
        if (preset != null) return preset.title(lang)
        if (fileName == GgufModelCatalog.BUNDLED_V2_FILE_NAME) {
            return NeximeUiLocale.tr(
                lang,
                "Qwen3-0.6B v2 通用主模型 (内置)",
                "Qwen3-0.6B v2 General Model (Bundled)",
                "Qwen3-0.6B v2 汎用メインモデル (内蔵)"
            )
        }
        if (fileName == GgufModelCatalog.LEGACY_CHIBOARD_FILE_NAME) {
            return NeximeUiLocale.tr(
                lang,
                "Qwen3-0.6B 驰笔整句 (Chiboard)",
                "Qwen3-0.6B Chiboard Model",
                "Qwen3-0.6B Chiboard モデル"
            )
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
            id = "4scheme_10pct_q4",
            slot = GgufModelSlot.PINYIN_MAIN,
            titleZh = "Qwen3-0.6B 四方案通用 (10% 容错 · 推荐)",
            titleEn = "Qwen3-0.6B 4-Scheme (10% Typo · Recommended)",
            titleJa = "Qwen3-0.6B 4方式汎用 (10% 誤入力補正・推奨)",
            descZh = "全拼 / 双拼 / 九宫格通用端侧神经重排与纠错",
            descEn = "General Pinyin / Shuangpin / T9 on-device neural rerank & typo fix",
            descJa = "ピンイン / 双拼 / テンキー対応のオンデバイスAI再ランキング・誤入力補正",
            sizeMb = 379,
            url = "$CDN_BASE_URL/qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf",
            targetFileName = "qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf"
        ),
        GgufModelPreset(
            id = "4scheme_20pct_q4",
            slot = GgufModelSlot.PINYIN_MAIN,
            titleZh = "Qwen3-0.6B 触屏高容错 (20% 容错)",
            titleEn = "Qwen3-0.6B Mobile High-Typo (20% Typo)",
            titleJa = "Qwen3-0.6B モバイル高補正 (20% 誤入力補正)",
            descZh = "针对手机高速盲打与高频邻键误触加强容错",
            descEn = "Enhanced adjacent-key typo tolerance for fast mobile touch typing",
            descJa = "スマホ高速入力や隣接キー誤タップ向けの強化モデル",
            sizeMb = 379,
            url = "$CDN_BASE_URL/qwen3-0.6b-v3-4scheme-20pct-q4_k_m.gguf",
            targetFileName = "qwen3-0.6b-v3-4scheme-20pct-q4_k_m.gguf"
        ),
        GgufModelPreset(
            id = "chiboard_20pct_q4",
            slot = GgufModelSlot.CHIBOARD,
            titleZh = "Qwen3-0.6B 驰笔整句 (Chiboard 20%)",
            titleEn = "Qwen3-0.6B Chiboard Whole-Sentence (20%)",
            titleJa = "Qwen3-0.6B Chiboard 連文節変換 (20%)",
            descZh = "专用于全拼整句流式输入模式",
            descEn = "Dedicated continuous whole-sentence Pinyin-to-Hanzi model",
            descJa = "連続ピンイン一括変換（Chiboard）専用モデル",
            sizeMb = 379,
            url = "$CDN_BASE_URL/qwen3-0.6b-v3-chiboard-20pct-q4_k_m.gguf",
            targetFileName = "qwen3-0.6b-v3-chiboard-20pct-q4_k_m.gguf"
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
    data class Failure(
        val messageZh: String,
        val messageEn: String,
        val messageJa: String = messageEn
    ) : GgufDownloadResult() {
        fun message(lang: NeximeUiLang): String = NeximeUiLocale.tr(lang, messageZh, messageEn, messageJa)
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
            return GgufDownloadResult.Failure(
                messageZh = "请输入有效的 http:// 或 https:// 模型下载链接",
                messageEn = "Please enter a valid http:// or https:// model URL"
            )
        }

        val parentDir = targetFile.parentFile ?: return GgufDownloadResult.Failure(
            messageZh = "无法创建模型目录",
            messageEn = "Failed to resolve models directory"
        )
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
                return GgufDownloadResult.Failure(
                    messageZh = "下载失败：服务器返回 HTTP $code",
                    messageEn = "Download failed: server returned HTTP $code"
                )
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
                                return GgufDownloadResult.Failure(
                                    messageZh = "下载的文件不是有效的 GGUF 权重（文件头校验失败）",
                                    messageEn = "Downloaded file is not a valid GGUF weight (magic header mismatch)"
                                )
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
                return GgufDownloadResult.Failure(
                    messageZh = "下载的文件不是有效的 GGUF 权重",
                    messageEn = "Downloaded file is not a valid GGUF weight"
                )
            }
            if (downloaded < MIN_VALID_GGUF_BYTES) {
                return GgufDownloadResult.Failure(
                    messageZh = "下载文件不完整（小于 10 MB）",
                    messageEn = "Downloaded file is incomplete (< 10 MB)"
                )
            }
            if (totalBytes > 0L && downloaded != totalBytes) {
                return GgufDownloadResult.Failure(
                    messageZh = "下载中断：已接收 ${downloaded / (1024 * 1024)} MB / ${totalBytes / (1024 * 1024)} MB",
                    messageEn = "Download interrupted: ${downloaded / (1024 * 1024)} MB / ${totalBytes / (1024 * 1024)} MB"
                )
            }

            replaced = atomicReplace(tmpFile, targetFile)
            if (!replaced) {
                return GgufDownloadResult.Failure(
                    messageZh = "权重写入本地失败，请检查存储空间",
                    messageEn = "Failed to save model file; check available storage"
                )
            }
            onProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded)
            GgufDownloadResult.Success(downloaded)
        } catch (t: Throwable) {
            if (cancelled.get()) {
                GgufDownloadResult.Cancelled
            } else {
                val detail = t.message?.take(120) ?: t.javaClass.simpleName
                GgufDownloadResult.Failure(
                    messageZh = "下载出错：$detail",
                    messageEn = "Download error: $detail"
                )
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
