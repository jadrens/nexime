package dev.nexime.ime

import android.content.Context
import android.os.Process
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.min

/**
 * Extracts compressed bundled dictionary assets (`rime_base_words.sqlite.gz`,
 * `single_chars.json.gz`, `custom_phrases.json`, `typo_graph.json`) from APK `assets/dict/`
 * into `filesDir/models/` atomically via synced `.tmp` files and POSIX rename so live open
 * SQLite connections are never unlinked mid-query or lost on disk-full failures.
 */
object NeximeAssetInstaller {

    const val MIN_GGUF_BYTES = 10_000_000L
    private const val MIN_SQLITE_BYTES = 1_000_000L
    private const val MIN_SINGLE_CHARS_BYTES = 100_000L
    private const val MIN_CUSTOM_PHRASES_BYTES = 100L
    private const val MIN_TYPO_GRAPH_BYTES = 1_000L
    internal const val BUNDLE_STAMP_NAME = ".dict_bundle_v9"
    private const val BUNDLE_STAMP_VALUE = "9"
    private const val GGUF_BUNDLE_STAMP_NAME = ".gguf_bundle_v3_20pct"
    private const val GGUF_BUNDLE_STAMP_VALUE = "v3-20pct-q4_k_m"

    internal val ggufLock = Any()
    private val assetsLock = Any()
    private val ggufExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-gguf-installer").apply { isDaemon = true }
    }

    private fun isGgufMagicBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x47.toByte() &&
            bytes[2] == 0x55.toByte() &&
            bytes[3] == 0x46.toByte()
    }

    private fun isValidGgufFile(file: File): Boolean {
        return runCatching {
            if (!file.exists() || !file.isFile || file.length() < MIN_GGUF_BYTES) return false
            val header = ByteArray(4)
            FileInputStream(file).use { fis ->
                var off = 0
                while (off < 4) {
                    val r = fis.read(header, off, 4 - off)
                    if (r < 0) return false
                    off += r
                }
            }
            isGgufMagicBytes(header)
        }.getOrDefault(false)
    }

    private fun newUniqueTempFile(destFile: File, suffix: String = "tmp"): File {
        val dir = destFile.parentFile
        val pid = runCatching { Process.myPid() }.getOrDefault(0)
        @Suppress("DEPRECATION")
        val tid = Thread.currentThread().id
        val nano = System.nanoTime()
        return File(dir, ".${destFile.name}.${pid}_${tid}_${nano}.$suffix")
    }

    private fun atomicReplaceFile(tmpFile: File, destFile: File): Boolean {
        if (!tmpFile.exists() || !tmpFile.isFile) return false
        return runCatching {
            Files.move(
                tmpFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        }.getOrElse {
            runCatching {
                Files.move(
                    tmpFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                true
            }.getOrElse {
                runCatching { tmpFile.renameTo(destFile) }.getOrDefault(false)
            }
        }
    }

    fun hasBundledGgufAsset(context: Context): Boolean {
        return runCatching {
            context.assets.list("models")?.contains("qwen3_pinyin_0.6b_q4_k_m.gguf") == true
        }.getOrDefault(false)
    }

    fun isBundledGgufCurrent(context: Context): Boolean {
        val modelsDir = File(context.filesDir, "models")
        val destFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val ggufStamp = File(modelsDir, GGUF_BUNDLE_STAMP_NAME)
        val stampReady = runCatching {
            ggufStamp.exists() && ggufStamp.isFile &&
                ggufStamp.readText(Charsets.UTF_8).trim() == GGUF_BUNDLE_STAMP_VALUE
        }.getOrDefault(false)
        return isValidGgufFile(destFile) && stampReady
    }

    fun ensureBundledGgufExtracted(
        context: Context,
        onProgressMb: ((Int) -> Unit)? = null
    ): Boolean {
        val modelsDir = File(context.filesDir, "models")
        runCatching { modelsDir.mkdirs() }
        val destFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val hasBundled = hasBundledGgufAsset(context)
        val ggufStamp = File(modelsDir, GGUF_BUNDLE_STAMP_NAME)
        val stampReady = runCatching {
            ggufStamp.exists() && ggufStamp.isFile &&
                ggufStamp.readText(Charsets.UTF_8).trim() == GGUF_BUNDLE_STAMP_VALUE
        }.getOrDefault(false)
        if (!hasBundled) return isValidGgufFile(destFile)
        if (isValidGgufFile(destFile) && stampReady) return true

        synchronized(ggufLock) {
            val stampReadyLocked = runCatching {
                ggufStamp.exists() && ggufStamp.isFile &&
                    ggufStamp.readText(Charsets.UTF_8).trim() == GGUF_BUNDLE_STAMP_VALUE
            }.getOrDefault(false)
            if (isValidGgufFile(destFile) && stampReadyLocked) return true
            // Clean up any stale fixed-name temp file left by older builds
            runCatching {
                val legacyTmp = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf.extracting")
                if (legacyTmp.exists()) legacyTmp.delete()
            }

            val tmp = newUniqueTempFile(destFile, suffix = "extracting")
            return try {
                runCatching {
                    val magic = ByteArray(4)
                    var magicCollected = 0
                    var total = 0L

                    context.assets.open("models/qwen3_pinyin_0.6b_q4_k_m.gguf").use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(512 * 1024)
                            var lastMb = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue

                                if (magicCollected < 4) {
                                    val take = min(4 - magicCollected, n)
                                    System.arraycopy(buf, 0, magic, magicCollected, take)
                                    magicCollected += take
                                    if (magicCollected == 4 && !isGgufMagicBytes(magic)) {
                                        return@runCatching false
                                    }
                                }

                                output.write(buf, 0, n)
                                total += n
                                val mb = (total / (1024L * 1024L)).toInt()
                                if (mb != lastMb && mb % 25 == 0) {
                                    lastMb = mb
                                    onProgressMb?.invoke(mb)
                                }
                            }
                            output.flush()
                            runCatching { output.fd.sync() }
                        }
                    }

                    if (magicCollected < 4 || !isGgufMagicBytes(magic)) {
                        return@runCatching false
                    }
                    if (total < MIN_GGUF_BYTES || tmp.length() < MIN_GGUF_BYTES) {
                        return@runCatching false
                    }
                    val replaced = atomicReplaceFile(tmp, destFile)
                    if (replaced) {
                        writeStampAtomically(ggufStamp, GGUF_BUNDLE_STAMP_VALUE)
                    }
                    replaced
                }.getOrDefault(false)
            } finally {
                runCatching {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }
    }

    fun markCustomGgufImported(context: Context) {
        val modelsDir = File(context.filesDir, "models")
        runCatching {
            modelsDir.mkdirs()
            writeStampAtomically(File(modelsDir, GGUF_BUNDLE_STAMP_NAME), GGUF_BUNDLE_STAMP_VALUE)
        }
    }

    fun ensureBundledGgufExtractedAsync(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        runCatching {
            ggufExecutor.execute {
                val ok = ensureBundledGgufExtracted(context)
                onComplete?.invoke(ok)
            }
        }
    }

    private fun isValidAssetTarget(file: File, minBytes: Long): Boolean {
        return runCatching {
            file.exists() && file.isFile && file.length() >= minBytes
        }.getOrDefault(false)
    }

    private fun areAllBundledAssetsReady(modelsDir: File): Boolean {
        val stamp = File(modelsDir, BUNDLE_STAMP_NAME)
        if (!runCatching { stamp.exists() && stamp.isFile }.getOrDefault(false)) return false
        return isValidAssetTarget(File(modelsDir, "rime_base_words.sqlite"), MIN_SQLITE_BYTES) &&
            isValidAssetTarget(File(modelsDir, "single_chars.json"), MIN_SINGLE_CHARS_BYTES) &&
            isValidAssetTarget(File(modelsDir, "custom_phrases.json"), MIN_CUSTOM_PHRASES_BYTES) &&
            isValidAssetTarget(File(modelsDir, "typo_graph.json"), MIN_TYPO_GRAPH_BYTES)
    }

    fun ensureBundledAssetsExtracted(context: Context): File {
        val modelsDir = File(context.filesDir, "models")
        runCatching { modelsDir.mkdirs() }

        // Lock-free warm-start fast path: never block the UI thread when bundle v5 is already ready
        if (areAllBundledAssetsReady(modelsDir)) {
            return modelsDir
        }

        synchronized(assetsLock) {
            if (areAllBundledAssetsReady(modelsDir)) {
                return modelsDir
            }

            val stamp = File(modelsDir, BUNDLE_STAMP_NAME)
            val forceRefresh = !runCatching { stamp.exists() && stamp.isFile }.getOrDefault(false)

            val baseSqliteFile = File(modelsDir, "rime_base_words.sqlite")
            val singleCharsFile = File(modelsDir, "single_chars.json")
            val customPhrasesFile = File(modelsDir, "custom_phrases.json")
            val typoGraphFile = File(modelsDir, "typo_graph.json")

            // Never delete destFile before extraction succeeds: extract into per-call .tmp files,
            // fsync, verify minBytes, and atomically rename into place.
            extractSmartAsset(
                context = context,
                plainAssetPath = "dict/rime_base_words.sqlite",
                gzAssetPath = "dict/rime_base_words.sqlite.gz",
                destFile = baseSqliteFile,
                minBytes = MIN_SQLITE_BYTES,
                forceRefresh = forceRefresh
            )
            extractSmartAsset(
                context = context,
                plainAssetPath = "dict/single_chars.json",
                gzAssetPath = "dict/single_chars.json.gz",
                destFile = singleCharsFile,
                minBytes = MIN_SINGLE_CHARS_BYTES,
                forceRefresh = forceRefresh
            )
            extractPlainAsset(
                context = context,
                assetPath = "dict/custom_phrases.json",
                destFile = customPhrasesFile,
                minBytes = MIN_CUSTOM_PHRASES_BYTES,
                forceRefresh = forceRefresh
            )
            extractPlainAsset(
                context = context,
                assetPath = "dict/typo_graph.json",
                destFile = typoGraphFile,
                minBytes = MIN_TYPO_GRAPH_BYTES,
                forceRefresh = forceRefresh
            )

            val allReady = isValidAssetTarget(baseSqliteFile, MIN_SQLITE_BYTES) &&
                isValidAssetTarget(singleCharsFile, MIN_SINGLE_CHARS_BYTES) &&
                isValidAssetTarget(customPhrasesFile, MIN_CUSTOM_PHRASES_BYTES) &&
                isValidAssetTarget(typoGraphFile, MIN_TYPO_GRAPH_BYTES)

            if (allReady && (forceRefresh || !stamp.exists())) {
                writeStampAtomically(stamp, BUNDLE_STAMP_VALUE)
            }
        }

        return modelsDir
    }

    private fun writeStampAtomically(stampFile: File, value: String) {
        val tmp = newUniqueTempFile(stampFile)
        try {
            runCatching {
                val bytes = value.toByteArray(Charsets.UTF_8)
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                if (!atomicReplaceFile(tmp, stampFile)) {
                    stampFile.writeText(value, Charsets.UTF_8)
                }
            }
        } finally {
            runCatching {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun extractSmartAsset(
        context: Context,
        plainAssetPath: String,
        gzAssetPath: String,
        destFile: File,
        minBytes: Long,
        forceRefresh: Boolean
    ): Boolean {
        if (!forceRefresh && isValidAssetTarget(destFile, minBytes)) return true
        // AGP automatically gunzips `.gz` assets into plain asset names during mergeAssets
        if (extractPlainAsset(context, plainAssetPath, destFile, minBytes, forceRefresh)) {
            return true
        }
        return extractGzipAsset(context, gzAssetPath, destFile, minBytes, forceRefresh)
    }

    private fun extractGzipAsset(
        context: Context,
        assetPath: String,
        destFile: File,
        minBytes: Long,
        forceRefresh: Boolean
    ): Boolean {
        if (!forceRefresh && isValidAssetTarget(destFile, minBytes)) return true
        val tmp = newUniqueTempFile(destFile)
        return try {
            runCatching {
                destFile.parentFile?.mkdirs()
                context.assets.open(assetPath).use { raw ->
                    GZIPInputStream(BufferedInputStream(raw, 64 * 1024)).use { gz ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = gz.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                out.write(buf, 0, n)
                            }
                            out.flush()
                            runCatching { out.fd.sync() }
                        }
                    }
                }
                if (tmp.length() >= minBytes) {
                    atomicReplaceFile(tmp, destFile)
                } else {
                    false
                }
            }.getOrDefault(false)
        } finally {
            runCatching {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun extractPlainAsset(
        context: Context,
        assetPath: String,
        destFile: File,
        minBytes: Long,
        forceRefresh: Boolean
    ): Boolean {
        if (!forceRefresh && isValidAssetTarget(destFile, minBytes)) return true
        val tmp = newUniqueTempFile(destFile)
        return try {
            runCatching {
                destFile.parentFile?.mkdirs()
                context.assets.open(assetPath).use { raw ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = raw.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                        }
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                }
                if (tmp.length() >= minBytes) {
                    atomicReplaceFile(tmp, destFile)
                } else {
                    false
                }
            }.getOrDefault(false)
        } finally {
            runCatching {
                if (tmp.exists()) tmp.delete()
            }
        }
    }
}
