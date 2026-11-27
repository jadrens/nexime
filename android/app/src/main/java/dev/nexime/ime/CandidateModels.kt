package dev.nexime.ime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Process
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

enum class CandidateActionType {
    COMMIT,
    REPLACE_INPUT,
    COPY_IMAGE,
    PLUGIN_ACTION,
    NOOP
}

data class CandidateAction(
    val type: CandidateActionType = CandidateActionType.COMMIT,
    val commitText: String? = null,
    val newInput: String? = null,
    val imagePath: String? = null,
    val pluginId: String? = null,
    val actionId: String? = null,
    val payloadJson: String? = null
)

data class RichAttachment(
    val kind: String,
    val placement: String = "preview",
    val html: String? = null,
    val css: String? = null,
    val imageUrl: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val footer: String? = null,
    val colorHex: String? = null
)

data class RichCandidate(
    val id: String,
    val text: String,
    val displayText: String? = null,
    val comment: String = "",
    val score: Double = 100.0,
    val source: String = "lexicon_exact",
    val consumedSyllables: Int? = null,
    val rich: RichAttachment? = null,
    val action: CandidateAction? = null
)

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
    private const val BUNDLE_STAMP_NAME = ".dict_bundle_v4"
    private const val BUNDLE_STAMP_VALUE = "4"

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

    fun ensureBundledGgufExtracted(
        context: Context,
        onProgressMb: ((Int) -> Unit)? = null
    ): Boolean {
        val modelsDir = File(context.filesDir, "models")
        runCatching { modelsDir.mkdirs() }
        val destFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        if (isValidGgufFile(destFile)) return true
        if (!hasBundledGgufAsset(context)) return false

        synchronized(ggufLock) {
            if (isValidGgufFile(destFile)) return true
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
                    atomicReplaceFile(tmp, destFile)
                }.getOrDefault(false)
            } finally {
                runCatching {
                    if (tmp.exists()) tmp.delete()
                }
            }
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

        // Lock-free warm-start fast path: never block the UI thread when bundle v4 is already ready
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

data class SingleCharEntry(
    val ch: String,
    val weight: Double,
    val wb: List<String>,
    val moqi: List<String>,
    val flypy: List<String>,
    val zrm: List<String>
) {
    fun codesForSchema(schemaId: String): List<String> = when (schemaId) {
        "microsoft" -> wb.ifEmpty { moqi }
        "xiaohe" -> flypy.ifEmpty { moqi }.ifEmpty { wb }
        "ziranma" -> zrm.ifEmpty { moqi }.ifEmpty { wb }
        "moqi", "sogou", "quanpin" -> moqi.ifEmpty { wb }
        else -> wb.ifEmpty { moqi }
    }

    fun primaryHint(schemaId: String): String =
        codesForSchema(schemaId).firstOrNull().orEmpty()
}

/**
 * High-speed Phase-0 (< 2ms) synchronous lexicon engine backed by:
 * 1. `rime_base_words.sqlite` (`365,755` normative Rime words + `char_pinyin`)
 * 2. `single_chars.json` (`51,855` 8105/41448 single characters + Wubi/Moqi/Flypy/Zrm aux codes)
 * 3. `custom_phrases.json` (`u->是`, `v->这`, `w->我`, `d->的`, etc.)
 * 4. K-Best (`K=4`) Syllable-DAG Sentence Composer (`viyuruhe -> 至于如何`, `yij;xplmwjle -> 已经训练完了`)
 *    with odd-keystroke trailing-initial lookahead (`bzj -> 北京`, `viyuruh -> 至于如何`)
 * 5. Fuzzy Pinyin fallback (`z↔zh`, `c↔ch`, `s↔sh`, `an↔ang`, `en↔eng`, `in↔ing`, `l↔n`) &
 *    Rime-ice subtle typo reminder comments (`按步就班 -> → 按部就班`)
 * 6. Rime shortcuts (`date`/`rq`, `time`/`sj`, `week`/`xq`, `R1234.56` RMB, `U4e2d` Unicode)
 */
class AndroidPhaseZeroLexicon(
    private val sqliteFile: File?,
    private val singleCharsFile: File? = null,
    private val customPhrasesFile: File? = null
) {

    private val dbLock = Any()
    private var db: SQLiteDatabase? = null
    private var closed: Boolean = false
    private var dbOpenedLength: Long = -1L
    private var dbOpenedMtime: Long = -1L
    private var lastStatCheckNano: Long = 0L

    @Volatile
    private var hasBaseWordsTable: Boolean = false

    @Volatile
    private var exactTableName: String? = null

    @Volatile
    private var singleCharsBySyl: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    private var initialTopChars: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    private var bestAuxByChar: Map<String, SingleCharEntry> = emptyMap()

    @Volatile
    private var customPhrases: Map<String, List<String>> = emptyMap()

    @Volatile
    private var singleCharsLoaded: Boolean = false

    @Volatile
    private var customPhrasesLoaded: Boolean = false

    private val jsonReloadInFlight = AtomicBoolean(false)

    private val spanCache = object : LinkedHashMap<String, List<WordRow>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<WordRow>>?): Boolean {
            return size > SPAN_CACHE_MAX
        }
    }

    private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-phase0-loader").apply { isDaemon = true }
    }

    private val bootstrapDict: Map<String, List<Pair<String, String>>> = mapOf(
        "nihao" to listOf("你好" to "lexicon_exact", "拟好" to "lexicon_exact"),
        "beijing" to listOf("北京" to "lexicon_exact", "背景" to "lexicon_exact"),
        "yijingxunlianwanle" to listOf("已经训练完了" to "qwen_daemon"),
        "yijing" to listOf("已经" to "lexicon_exact", "意境" to "lexicon_exact", "一经" to "lexicon_exact"),
        "xunlian" to listOf("训练" to "lexicon_exact"),
        "wanle" to listOf("完了" to "lexicon_exact", "玩了" to "lexicon_exact"),
        "zhiyuruhe" to listOf("至于如何" to "lexicon_exact"),
        "zhiyu" to listOf("至于" to "lexicon_exact", "治愈" to "lexicon_exact"),
        "ruhe" to listOf("如何" to "lexicon_exact"),
        "xiangfengzhinai" to listOf("香风智乃" to "lexicon_acg"),
        "jintiantianqizhenhao" to listOf("今天天气真好" to "lexicon_exact"),
        "shuangpin" to listOf("双拼" to "lexicon_exact"),
        "ceshi" to listOf("测试" to "lexicon_exact", "侧室" to "lexicon_exact")
    )

    companion object {
        private const val SPAN_CACHE_MAX = 256
        private const val DAG_STEP_PENALTY = 2.8
        private const val FILE_CHECK_INTERVAL_NS = 1_500_000_000L

        private val INCOMPLETE_INITIALS: Set<String> = setOf(
            "b", "p", "m", "f",
            "d", "t", "n", "l",
            "g", "k", "h",
            "j", "q", "x",
            "r", "z", "c", "s",
            "y", "w",
            "zh", "ch", "sh"
        )

        /**
         * Classic Chinese misspelling variants -> normative form (`@nexime/core` `corrector.ts` parity).
         * Attaches a subtle `→ $normative` comment only when a candidate matches a known typo
         * and currently has an empty comment.
         */
        private val TYPO_CORRECTIONS: Map<String, String> = mapOf(
            "曾今" to "曾经",
            "按步就班" to "按部就班",
            "迫不急待" to "迫不及待",
            "走头无路" to "走投无路",
            "默守成规" to "墨守成规",
            "再接再励" to "再接再厉",
            "穿流不息" to "川流不息",
            "甘败下风" to "甘拜下风",
            "世外桃园" to "世外桃源",
            "金榜提名" to "金榜题名",
            "按耐" to "按捺",
            "按耐不住" to "按捺不住",
            "魔蝎座" to "摩羯座",
            "血脉喷张" to "血脉偾张",
            "一愁莫展" to "一筹莫展",
            "一诺千斤" to "一诺千金",
            "不径而走" to "不胫而走",
            "不加思索" to "不假思索",
            "不可思义" to "不可思议",
            "出奇致胜" to "出奇制胜",
            "专心至志" to "专心致志",
            "滥芋充数" to "滥竽充数",
            "烩炙人口" to "脍炙人口",
            "既往不究" to "既往不咎",
            "变本加利" to "变本加厉",
            "名列前矛" to "名列前茅",
            "谈笑风声" to "谈笑风生",
            "欢渡春节" to "欢度春节",
            "渡假" to "度假",
            "渡假村" to "度假村",
            "针贬时弊" to "针砭时弊",
            "关怀倍至" to "关怀备至",
            "相形见拙" to "相形见绌",
            "草管人命" to "草菅人命",
            "直接了当" to "直截了当",
            "悬梁刺骨" to "悬梁刺股",
            "委屈求全" to "委曲求全",
            "试目以待" to "拭目以待",
            "松驰" to "松弛",
            "寒喧" to "寒暄",
            "渲泄" to "宣泄",
            "幅射" to "辐射",
            "震憾" to "震撼",
            "震憾人心" to "震撼人心",
            "遗撼" to "遗憾",
            "报歉" to "抱歉",
            "烦燥" to "烦躁",
            "急燥" to "急躁",
            "步署" to "部署",
            "峻工" to "竣工",
            "家俱" to "家具",
            "美仑美奂" to "美轮美奂",
            "水笼头" to "水龙头",
            "名信片" to "明信片",
            "坐右铭" to "座右铭"
        )
    }

    init {
        loaderExecutor.execute {
            // Open SQLite (~1ms) ahead of parsing ~2.2MB single_chars.json so early keystrokes
            // never block on JSON parsing or perform cold SQLite open on the Main thread.
            acquireDbReference()?.let { opened ->
                runCatching { opened.releaseReference() }
            }
            loadCustomPhrases()
            loadSingleChars()
        }
    }

    private fun isClosed(): Boolean = synchronized(dbLock) { closed }

    private fun splitCsv(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<String>(2)
        for (part in s.split(',')) {
            val trimmed = part.trim().lowercase(Locale.ROOT)
            if (trimmed.isNotEmpty() && trimmed !in out) {
                out.add(trimmed)
            }
        }
        return out
    }

    private fun mergeUniqueCodes(primary: List<String>, secondary: List<String>): List<String> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val merged = ArrayList<String>(primary.size + secondary.size)
        merged.addAll(primary)
        for (c in secondary) {
            if (c !in merged) merged.add(c)
        }
        return merged
    }

    private fun loadCustomPhrases() {
        if (isClosed() || Thread.currentThread().isInterrupted) return
        val f = customPhrasesFile ?: return
        val exists = runCatching { f.exists() && f.isFile && f.length() > 0L }.getOrDefault(false)
        if (!exists) return
        runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val map = HashMap<String, List<String>>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                if (Thread.currentThread().isInterrupted) return
                val k = keys.next()
                val arr = root.optJSONArray(k) ?: continue
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val w = arr.optString(i)
                    if (w.isNotEmpty()) list.add(w)
                }
                if (list.isNotEmpty()) map[k.lowercase(Locale.ROOT)] = list
            }
            customPhrases = map
            customPhrasesLoaded = true
        }
    }

    private fun loadSingleChars() {
        if (isClosed() || Thread.currentThread().isInterrupted) return
        val f = singleCharsFile ?: return
        val exists = runCatching { f.exists() && f.isFile && f.length() > 0L }.getOrDefault(false)
        if (!exists) return
        runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val bySyl = HashMap<String, List<SingleCharEntry>>(430)
            val byChar = HashMap<String, SingleCharEntry>(16384)
            val byInitTmp = HashMap<String, ArrayList<SingleCharEntry>>(32)

            val keys = root.keys()
            while (keys.hasNext()) {
                if (Thread.currentThread().isInterrupted) return
                val syl = keys.next()
                val arr = root.optJSONArray(syl) ?: continue
                val entries = ArrayList<SingleCharEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val tuple = arr.optJSONArray(i) ?: continue
                    val ch = tuple.optString(0)
                    if (ch.isEmpty()) continue
                    val weight = tuple.optDouble(1, 0.5)
                    val wb = splitCsv(tuple.optString(2))
                    val moqi = splitCsv(tuple.optString(3))
                    val flypy = splitCsv(tuple.optString(4))
                    val zrm = splitCsv(tuple.optString(5))
                    val entry = SingleCharEntry(ch, weight, wb, moqi, flypy, zrm)
                    entries.add(entry)

                    val prev = byChar[ch]
                    if (prev == null) {
                        byChar[ch] = entry
                    } else if (weight > prev.weight) {
                        byChar[ch] = SingleCharEntry(
                            ch = ch,
                            weight = weight,
                            wb = mergeUniqueCodes(wb, prev.wb),
                            moqi = mergeUniqueCodes(moqi, prev.moqi),
                            flypy = mergeUniqueCodes(flypy, prev.flypy),
                            zrm = mergeUniqueCodes(zrm, prev.zrm)
                        )
                    } else {
                        byChar[ch] = SingleCharEntry(
                            ch = ch,
                            weight = prev.weight,
                            wb = mergeUniqueCodes(prev.wb, wb),
                            moqi = mergeUniqueCodes(prev.moqi, moqi),
                            flypy = mergeUniqueCodes(prev.flypy, flypy),
                            zrm = mergeUniqueCodes(prev.zrm, zrm)
                        )
                    }

                    if (syl.isNotEmpty()) {
                        // Partition retroflex zh/ch/sh strictly away from dental z/c/s buckets
                        val initKey = if (
                            syl.startsWith("zh") ||
                            syl.startsWith("ch") ||
                            syl.startsWith("sh")
                        ) {
                            syl.substring(0, 2)
                        } else {
                            syl.substring(0, 1)
                        }
                        byInitTmp.getOrPut(initKey) { ArrayList() }.add(entry)
                    }
                }
                bySyl[syl] = entries
            }

            val byInit = HashMap<String, List<SingleCharEntry>>(byInitTmp.size)
            for ((initKey, list) in byInitTmp) {
                list.sortByDescending { it.weight }
                val dedup = ArrayList<SingleCharEntry>(min(40, list.size))
                val seenCh = HashSet<String>()
                for (e in list) {
                    if (seenCh.add(e.ch)) {
                        dedup.add(e)
                        if (dedup.size >= 40) break
                    }
                }
                byInit[initKey] = dedup
            }

            singleCharsBySyl = bySyl
            bestAuxByChar = byChar
            initialTopChars = byInit
            singleCharsLoaded = true
        }
    }

    private fun maybeScheduleMissingJsonReload() {
        if (singleCharsLoaded && customPhrasesLoaded) return
        if (!jsonReloadInFlight.compareAndSet(false, true)) return
        val scheduled = runCatching {
            loaderExecutor.execute {
                try {
                    if (!customPhrasesLoaded) loadCustomPhrases()
                    if (!singleCharsLoaded) loadSingleChars()
                } finally {
                    jsonReloadInFlight.set(false)
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            jsonReloadInFlight.set(false)
        }
    }

    /**
     * Atomically opens or validates `rime_base_words.sqlite` and acquires a `SQLiteClosable`
     * reference so `querySync()` never races with `close()` or atomic `.tmp` replacement.
     * Caller MUST invoke `sqlite.releaseReference()` in a `finally` block.
     */
    private fun acquireDbReference(): SQLiteDatabase? {
        val nowNano = System.nanoTime()
        synchronized(dbLock) {
            if (closed) return null

            val shouldStat = db == null || (nowNano - lastStatCheckNano >= FILE_CHECK_INTERVAL_NS)
            if (shouldStat) {
                lastStatCheckNano = nowNano
                if (!singleCharsLoaded || !customPhrasesLoaded) {
                    maybeScheduleMissingJsonReload()
                }
                val file = sqliteFile
                if (file != null && db != null) {
                    val curLen = runCatching { file.length() }.getOrDefault(-1L)
                    val curMtime = runCatching { file.lastModified() }.getOrDefault(-1L)
                    if (curLen > 0L && (curLen != dbOpenedLength || curMtime != dbOpenedMtime)) {
                        val stale = db
                        db = null
                        hasBaseWordsTable = false
                        exactTableName = null
                        synchronized(spanCache) { spanCache.clear() }
                        runCatching { stale?.close() }
                    }
                }
            }

            db?.let { existing ->
                if (!existing.isOpen) {
                    runCatching { existing.close() }
                    db = null
                    hasBaseWordsTable = false
                    exactTableName = null
                }
            }

            var current = db
            if (current == null) {
                val file = sqliteFile ?: return null
                val existsNonEmpty = runCatching {
                    file.exists() && file.isFile && file.length() > 0L
                }.getOrDefault(false)
                if (!existsNonEmpty) return null

                val curLen = runCatching { file.length() }.getOrDefault(-1L)
                val curMtime = runCatching { file.lastModified() }.getOrDefault(-1L)

                val opened = try {
                    SQLiteDatabase.openDatabase(
                        file.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    )
                } catch (_: SQLiteException) {
                    null
                } catch (_: SecurityException) {
                    null
                } catch (_: Throwable) {
                    null
                } ?: return null

                try {
                    runCatching {
                        opened.rawQuery("PRAGMA busy_timeout=3000;", null).use { it.moveToFirst() }
                    }
                    val baseTbl = tableExists(opened, "base_words")
                    val exactTbl = when {
                        tableExists(opened, "exact_entries") -> "exact_entries"
                        tableExists(opened, "exact_words") -> "exact_words"
                        else -> null
                    }
                    // Publish volatile schema flags strictly before publishing `db`
                    hasBaseWordsTable = baseTbl
                    exactTableName = exactTbl
                    dbOpenedLength = curLen
                    dbOpenedMtime = curMtime
                    db = opened
                    current = opened
                } catch (_: Throwable) {
                    runCatching { opened.close() }
                    return null
                }
            }

            return try {
                current.acquireReference()
                current
            } catch (_: Throwable) {
                runCatching { current.close() }
                if (db === current) {
                    db = null
                    hasBaseWordsTable = false
                    exactTableName = null
                }
                null
            }
        }
    }

    private fun tableExists(sqlite: SQLiteDatabase, name: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(name)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    fun queryRimeToolsOrNull(rawInput: String): List<RichCandidate>? {
        if (rawInput.length >= 2 && rawInput[0] == 'R' && rawInput[1].isDigit()) {
            val numBody = rawInput.substring(1)
            if (numBody.matches(Regex("^\\d+(\\.\\d{0,2})?$"))) {
                val rmb = formatChineseRmb(numBody)
                if (rmb.isNotEmpty()) return rmb
            }
        }
        if (rawInput.length >= 2 && rawInput[0] == 'U') {
            val hex = rawInput.substring(1)
            if (hex.matches(Regex("^[0-9a-fA-F]{1,6}$"))) {
                val cp = hex.toIntOrNull(16)
                if (cp != null && cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
                    val ch = String(Character.toChars(cp))
                    return listOf(
                        RichCandidate(
                            id = "rime_u_$hex",
                            text = ch,
                            comment = "U+${hex.uppercase(Locale.ROOT)}",
                            score = 240.0,
                            source = "plugin"
                        )
                    )
                }
            }
        }
        return null
    }

    private fun formatChineseRmb(numStr: String): List<RichCandidate> {
        val digits = arrayOf("零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖")
        val units = arrayOf("", "拾", "佰", "仟")
        val bigUnits = arrayOf("", "万", "亿", "兆")
        val parts = numStr.split('.')
        val intPart = parts[0].trimStart('0').ifEmpty { "0" }
        if (intPart.length > 16) return emptyList()
        val decPart = if (parts.size > 1) parts[1].padEnd(2, '0').take(2) else "00"

        val jiao = decPart[0] - '0'
        val fen = decPart[1] - '0'

        val rmbFull = if (intPart == "0") {
            when {
                jiao == 0 && fen == 0 -> "零元整"
                jiao == 0 -> "${digits[fen]}分"
                fen == 0 -> "${digits[jiao]}角"
                else -> "${digits[jiao]}角${digits[fen]}分"
            }
        } else {
            val sb = StringBuilder()
            val len = intPart.length
            var zeroPending = false
            var groupHasNonZero = false
            for (i in 0 until len) {
                val d = intPart[i] - '0'
                val pos = len - 1 - i
                val groupIdx = pos / 4
                val unitIdx = pos % 4
                if (d == 0) {
                    zeroPending = true
                } else {
                    if (zeroPending && sb.isNotEmpty()) {
                        sb.append("零")
                    }
                    zeroPending = false
                    groupHasNonZero = true
                    sb.append(digits[d]).append(units[unitIdx])
                }
                if (unitIdx == 0) {
                    if (groupHasNonZero && groupIdx > 0) {
                        sb.append(bigUnits[groupIdx])
                    }
                    // Preserve `zeroPending` across group boundaries when `d == 0`
                    // (`1002000 -> 壹佰万零贰仟元整`, `100020000000 -> 壹仟亿零贰仟万元整`)
                    groupHasNonZero = false
                }
            }
            val rmbInt = sb.append("元").toString()
            when {
                jiao == 0 && fen == 0 -> "${rmbInt}整"
                fen == 0 -> "${rmbInt}${digits[jiao]}角"
                jiao == 0 -> "${rmbInt}零${digits[fen]}分"
                else -> "${rmbInt}${digits[jiao]}角${digits[fen]}分"
            }
        }

        return listOf(
            RichCandidate(
                id = "rmb_upper",
                text = rmbFull,
                comment = "金额大写",
                score = 242.0,
                source = "plugin"
            )
        )
    }

    private fun checkApostropheBoundaries(sylsStr: String, expandedWithApos: String): Boolean {
        if ('\'' !in expandedWithApos || sylsStr.isEmpty()) return true
        val parts = expandedWithApos.split('\'').filter { it.isNotEmpty() }
        if (parts.size <= 1) return true

        val requiredBoundaries = HashSet<Int>(parts.size)
        var acc = 0
        for (i in 0 until parts.size - 1) {
            acc += parts[i].length
            requiredBoundaries.add(acc)
        }

        val actualEnds = HashSet<Int>(8)
        var pos = 0
        for (s in sylsStr.split(' ')) {
            if (s.isEmpty()) continue
            pos += s.length
            actualEnds.add(pos)
        }
        for (b in requiredBoundaries) {
            if (b !in actualEnds) return false
        }
        return true
    }

    private fun isValidFullExactRow(
        row: WordRow,
        expanded: ExpandedInput,
        expectedSylStr: String,
        isShuangpin: Boolean
    ): Boolean {
        val totalSyls = expanded.syllables.size
        if (row.syls.isEmpty()) {
            return if (totalSyls == 1) {
                row.word.codePointCount(0, row.word.length) == 1
            } else {
                true
            }
        }
        if (isShuangpin) {
            return row.syls == expectedSylStr
        }
        // Quanpin: single-syllable inputs must not let multi-syllable words (e.g. `tian` -> `ti an` `提案`)
        // masquerade as 1-syllable matches above single characters.
        if (totalSyls == 1 && (' ' in row.syls || row.syls != expanded.syllables[0])) {
            return false
        }
        return checkApostropheBoundaries(row.syls, expanded.expandedPinyin)
    }

    fun querySync(
        expanded: ExpandedInput,
        rawInput: String = "",
        schemaId: String = "microsoft",
        limit: Int = 16,
        typoTolerant: Boolean = true,
        userSpanLookup: ((String, Int) -> List<Pair<String, Long>>)? = null
    ): List<RichCandidate> {
        queryRimeToolsOrNull(rawInput)?.let { return it }
        if (expanded.syllables.isEmpty() || limit <= 0) return emptyList()

        val isShuangpin = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
        val totalSyls = expanded.syllables.size
        val lastSyl = expanded.syllables.last()
        val hasTrailingInitial = totalSyls >= 2 && lastSyl in INCOMPLETE_INITIALS
        val fullKey = expanded.cleanPinyin
        val expectedFullSylStr = expanded.syllables.joinToString(" ")
        val aux = expanded.auxFilter?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val out = LinkedHashMap<String, RichCandidate>()

        fun upsert(cand: RichCandidate) {
            val prev = out[cand.text]
            if (prev == null || cand.score > prev.score) {
                out[cand.text] = cand
            }
        }

        // 0. Rime date / time / week phonetic shortcuts
        if (aux.isEmpty()) {
            injectPhoneticShortcuts(rawInput, fullKey, totalSyls, ::upsert)
        }

        // 1. Custom phrases (`u->是`, `v->这`, `w->我`, `d->的`, etc.)
        if (aux.isEmpty() && (schemaId == "microsoft" || schemaId == "ziranma" || schemaId == "sogou")) {
            val cleanRaw = rawInput.replace("'", "").lowercase(Locale.ROOT)
            customPhrases[cleanRaw]?.forEachIndexed { idx, phrase ->
                upsert(
                    RichCandidate(
                        id = "cp_${idx}_$phrase",
                        text = phrase,
                        score = 204.0 - idx * 4.0,
                        source = "custom_phrase",
                        consumedSyllables = totalSyls
                    )
                )
            }
        }

        val sqlite = acquireDbReference()
        try {
            if (sqlite != null) {
                // 2. Exact full-length words from SQLite (`base_words`) + syls boundary & aux validation
                val exactFetchLimit = if (aux.isNotEmpty()) 96 else max(limit * 2, 32)
                val exactRows = queryBaseWordsRaw(sqlite, fullKey, exactFetchLimit)
                var validExactCount = 0
                var emittedExactRank = 0
                for (row in exactRows) {
                    if (!isValidFullExactRow(row, expanded, expectedFullSylStr, isShuangpin)) continue
                    validExactCount++
                    if (aux.isNotEmpty() && !matchesWordAux(row.word, aux, schemaId)) continue
                    val wBonus = min(14.0, log10(row.weight.coerceAtLeast(1L).toDouble()) * 2.6)
                    upsert(
                        RichCandidate(
                            id = "bw_full_${emittedExactRank}_${row.word}",
                            text = row.word,
                            score = (if (aux.isNotEmpty()) 235.0 else 188.0) + wBonus - emittedExactRank * 2.2,
                            source = "lexicon_exact",
                            consumedSyllables = totalSyls
                        )
                    )
                    emittedExactRank++
                    if (emittedExactRank >= limit) break
                }

                // 2b. Odd-keystroke trailing consonant initial expansion (`bzj -> 北京`, `yiz -> 一组/椅子`)
                if (hasTrailingInitial) {
                    val trailRows = queryBaseWordsTrailingInitial(
                        sqlite = sqlite,
                        prefixSyllables = expanded.syllables.dropLast(1),
                        lastSyl = lastSyl,
                        schemaId = schemaId,
                        limit = 12
                    )
                    var trailRank = 0
                    for ((word, weight, _) in trailRows) {
                        if (aux.isNotEmpty() && !matchesWordAux(word, aux, schemaId)) continue
                        val wBonus = min(14.0, log10(weight.coerceAtLeast(1L).toDouble()) * 2.6)
                        upsert(
                            RichCandidate(
                                id = "bw_trail_${trailRank}_$word",
                                text = word,
                                score = (if (aux.isNotEmpty()) 232.0 else 185.0) + wBonus - trailRank * 2.2,
                                source = "lexicon_exact",
                                consumedSyllables = totalSyls
                            )
                        )
                        trailRank++
                        if (trailRank >= 12) break
                    }
                }

                // 2c. Fuzzy Pinyin fallback (`z↔zh`, `c↔ch`, `s↔sh`, `an↔ang`, `en↔eng`, `in↔ing`, `l↔n`)
                val exactSingleCharCount = if (totalSyls == 1) {
                    singleCharsBySyl[expanded.syllables[0]]?.size ?: 0
                } else {
                    0
                }
                val effectiveExactCount = if (totalSyls == 1) {
                    validExactCount + exactSingleCharCount
                } else {
                    validExactCount
                }
                if (typoTolerant &&
                    effectiveExactCount < 3 &&
                    aux.isEmpty() &&
                    totalSyls in 1..4 &&
                    lastSyl !in INCOMPLETE_INITIALS
                ) {
                    val fuzzyVariants = generateFuzzySyllableVariants(expanded.syllables, maxVariants = 3)
                    var fuzzyIdx = 0
                    for (variantSyls in fuzzyVariants) {
                        val fuzzyKey = variantSyls.joinToString("")
                        val expectedVariantSylStr = variantSyls.joinToString(" ")
                        val fuzzyRows = queryBaseWordsRaw(sqlite, fuzzyKey, 16)
                        var variantMatchedWords = 0
                        for ((word, _, syls) in fuzzyRows) {
                            if (syls.isNotEmpty()) {
                                if (syls != expectedVariantSylStr) continue
                            } else if (word.codePointCount(0, word.length) != totalSyls) {
                                continue
                            }
                            variantMatchedWords++
                            upsert(
                                RichCandidate(
                                    id = "bw_fuzzy_${fuzzyIdx}_$word",
                                    text = word,
                                    score = 168.0 - fuzzyIdx * 3.0,
                                    source = "lexicon_fuzzy",
                                    consumedSyllables = totalSyls
                                )
                            )
                            fuzzyIdx++
                            if (fuzzyIdx >= 8) break
                        }
                        if (totalSyls == 1 && variantMatchedWords == 0 && exactSingleCharCount < 3) {
                            for (entry in singleCharsBySyl[variantSyls[0]].orEmpty().take(2)) {
                                upsert(
                                    RichCandidate(
                                        id = "sc_fuzzy_${fuzzyIdx}_${entry.ch}",
                                        text = entry.ch,
                                        score = 168.0 - fuzzyIdx * 3.0,
                                        source = "lexicon_fuzzy",
                                        consumedSyllables = 1
                                    )
                                )
                                fuzzyIdx++
                            }
                        }
                        if (fuzzyIdx >= 8) break
                    }
                }

                // 3. K-Best Syllable-DAG Sentence Composer (`viyuruhe -> 至于如何`, `yij;xplmwjle -> 已经训练完了`)
                // Only `dagEmitted == 0` gets top-bar sentence priority (`188.0`); noisy homophone
                // tail permutations (`开发坂本`, `开发半本`, `开发板本`) stay below real progressive
                // prefix words (`开发`, `开`) so the 4-slot top bar matches Gboard/Rime ergonomics.
                if (totalSyls in 2..14) {
                    val composed = composeSentencesDag(
                        sqlite = sqlite,
                        expanded = expanded,
                        schemaId = schemaId,
                        aux = aux,
                        topK = if (aux.isNotEmpty()) 8 else 4,
                        userSpanLookup = userSpanLookup
                    )
                    var dagEmitted = 0
                    for (sentence in composed) {
                        if (aux.isNotEmpty() && !matchesWordAux(sentence, aux, schemaId)) continue
                        if (!out.containsKey(sentence)) {
                            val dagScore = when {
                                aux.isNotEmpty() -> 226.0 - dagEmitted * 3.5
                                dagEmitted == 0 -> 188.0
                                else -> 136.0 - dagEmitted * 3.5
                            }
                            upsert(
                                RichCandidate(
                                    id = "dag_${dagEmitted}_$sentence",
                                    text = sentence,
                                    score = dagScore,
                                    source = "sentence_dag",
                                    consumedSyllables = totalSyls
                                )
                            )
                        }
                        dagEmitted++
                        if (dagEmitted >= 4) break
                    }
                }

                // 4a. Progressive partial selection prefixes (3-syllable) when typing 4+ syllables
                if (totalSyls >= 4 && aux.isEmpty()) {
                    val threeSyls = expanded.syllables.take(3)
                    val threeKey = threeSyls.joinToString("")
                    val expectedThreeSylStr = threeSyls.joinToString(" ")
                    val threeRows = queryBaseWordsRaw(sqlite, threeKey, 12)
                    var p3Rank = 0
                    for ((word, weight, syls) in threeRows) {
                        if (syls.isNotEmpty()) {
                            if (syls != expectedThreeSylStr) continue
                        } else if (word.codePointCount(0, word.length) != 3) {
                            continue
                        }
                        val wBonus = min(8.0, log10(weight.coerceAtLeast(1L).toDouble()) * 1.4)
                        val base = if (p3Rank == 0) 168.0 else 146.0
                        upsert(
                            RichCandidate(
                                id = "bw_p3_${p3Rank}_$word",
                                text = word,
                                score = base + wBonus - p3Rank * 2.5,
                                source = "lexicon_exact",
                                consumedSyllables = 3
                            )
                        )
                        p3Rank++
                        if (p3Rank >= 2) break
                    }
                }

                // 4b. Progressive partial selection prefixes (2-syllable) with syllable boundary validation
                if (totalSyls >= 3 && aux.isEmpty()) {
                    val twoSyls = expanded.syllables.take(2)
                    val twoKey = twoSyls.joinToString("")
                    val expectedTwoSylStr = twoSyls.joinToString(" ")
                    val twoRows = queryBaseWordsRaw(sqlite, twoKey, 24)
                    var p2Rank = 0
                    for ((word, weight, syls) in twoRows) {
                        if (syls.isNotEmpty()) {
                            if (syls != expectedTwoSylStr) continue
                        } else if (word.codePointCount(0, word.length) != 2) {
                            continue
                        }
                        val wBonus = min(8.0, log10(weight.coerceAtLeast(1L).toDouble()) * 1.4)
                        val base = if (p2Rank == 0) 166.0 else 144.0
                        upsert(
                            RichCandidate(
                                id = "bw_p2_${p2Rank}_$word",
                                text = word,
                                score = base + wBonus - p2Rank * 2.5,
                                source = "lexicon_exact",
                                consumedSyllables = 2
                            )
                        )
                        p2Rank++
                        if (p2Rank >= 4) break
                    }
                }
            }
        } finally {
            if (sqlite != null) {
                runCatching { sqlite.releaseReference() }
            }
        }

        // 5. Single-character dictionary + `[` / `` ` `` Wubi/Moqi/Flypy/Zrm auxiliary filtering
        val firstSyl = expanded.syllables.first()
        val charPool = singleCharsBySyl[firstSyl] ?: initialTopChars[firstSyl].orEmpty()
        if (charPool.isNotEmpty()) {
            var charCount = 0
            val maxChars = when {
                totalSyls == 1 -> 24
                aux.isNotEmpty() -> 12
                else -> 6
            }
            for (entry in charPool) {
                if (aux.isNotEmpty()) {
                    val codes = entry.codesForSchema(schemaId)
                    if (codes.none { it.startsWith(aux) }) continue
                }
                val hint = if (totalSyls == 1 || aux.isNotEmpty()) entry.primaryHint(schemaId) else ""
                val baseScore = when {
                    aux.isNotEmpty() && totalSyls == 1 -> 244.0 - charCount * 1.5
                    aux.isNotEmpty() -> 218.0 - charCount * 1.5
                    totalSyls == 1 -> 182.0 - charCount * 2.0
                    else -> 122.0 - charCount * 2.0
                }
                upsert(
                    RichCandidate(
                        id = "sc_${charCount}_${entry.ch}",
                        text = entry.ch,
                        comment = hint,
                        score = baseScore,
                        source = "single_chars",
                        consumedSyllables = 1
                    )
                )
                charCount++
                if (charCount >= maxChars) break
            }
        }

        // 6. Emergency bootstrap fallback if assets haven't finished extracting yet
        if (out.isEmpty() && aux.isEmpty()) {
            bootstrapDict[fullKey]?.forEachIndexed { idx, (word, src) ->
                if (totalSyls == 1 && word.codePointCount(0, word.length) > 1) return@forEachIndexed
                upsert(
                    RichCandidate(
                        id = "boot_${idx}_$word",
                        text = word,
                        score = 175.0 - idx * 4.0,
                        source = src,
                        consumedSyllables = totalSyls
                    )
                )
            }
            if (out.isEmpty() && hasTrailingInitial) {
                var bootRank = 0
                for ((k, entries) in bootstrapDict) {
                    if (k.startsWith(fullKey) && k.length <= fullKey.length + 5) {
                        for ((word, src) in entries) {
                            upsert(
                                RichCandidate(
                                    id = "boot_trail_${bootRank}_$word",
                                    text = word,
                                    score = 172.0 - bootRank * 4.0,
                                    source = src,
                                    consumedSyllables = totalSyls
                                )
                            )
                            bootRank++
                        }
                    }
                }
            }
        }

        // 7. Sort, cap, and attach subtle Rime-ice typo reminders (`→ $normative`)
        return out.values
            .sortedByDescending { it.score }
            .take(limit)
            .map { cand ->
                if (cand.comment.isEmpty() && cand.rich == null) {
                    val normative = TYPO_CORRECTIONS[cand.text]
                    if (normative != null && normative != cand.text) {
                        cand.copy(comment = "→ $normative")
                    } else {
                        cand
                    }
                } else {
                    cand
                }
            }
    }

    private fun fuzzyAlternativesForSyllable(syl: String): List<String> {
        val valid = ShuangpinDecoder.validSyllables
        val alts = LinkedHashSet<String>(4)

        fun addIfValid(candidate: String) {
            if (candidate != syl && candidate in valid) {
                alts.add(candidate)
            }
        }

        var retroAlt: String? = null
        when {
            syl.startsWith("zh") -> retroAlt = "z" + syl.substring(2)
            syl.startsWith("z") -> retroAlt = "zh" + syl.substring(1)
            syl.startsWith("ch") -> retroAlt = "c" + syl.substring(2)
            syl.startsWith("c") -> retroAlt = "ch" + syl.substring(1)
            syl.startsWith("sh") -> retroAlt = "s" + syl.substring(2)
            syl.startsWith("s") -> retroAlt = "sh" + syl.substring(1)
        }
        if (retroAlt != null) addIfValid(retroAlt)

        fun flipNasal(base: String): String? = when {
            base.endsWith("ing") -> base.dropLast(3) + "in"
            base.endsWith("in") -> base.dropLast(2) + "ing"
            base.endsWith("eng") -> base.dropLast(3) + "en"
            base.endsWith("en") -> base.dropLast(2) + "eng"
            base.endsWith("ang") -> base.dropLast(3) + "an"
            base.endsWith("an") -> base.dropLast(2) + "ang"
            else -> null
        }
        flipNasal(syl)?.let(::addIfValid)

        var lnAlt: String? = null
        when {
            syl.startsWith("l") -> lnAlt = "n" + syl.substring(1)
            syl.startsWith("n") -> lnAlt = "l" + syl.substring(1)
        }
        if (lnAlt != null) addIfValid(lnAlt)

        if (retroAlt != null) {
            flipNasal(retroAlt)?.let(::addIfValid)
        }
        if (lnAlt != null) {
            flipNasal(lnAlt)?.let(::addIfValid)
        }

        return alts.toList()
    }

    private fun generateFuzzySyllableVariants(
        syllables: List<String>,
        maxVariants: Int = 3
    ): List<List<String>> {
        if (syllables.isEmpty() || maxVariants <= 0) return emptyList()
        val perSylAlts = syllables.map { fuzzyAlternativesForSyllable(it) }
        if (perSylAlts.all { it.isEmpty() }) return emptyList()

        val multiFuzzyCount = perSylAlts.count { it.isNotEmpty() }
        val reserveCombined = syllables.size >= 2 && multiFuzzyCount >= 2 && maxVariants >= 3
        val singleTarget = if (reserveCombined) maxVariants - 1 else maxVariants

        val variants = ArrayList<List<String>>(maxVariants)
        val seenKeys = HashSet<String>()
        seenKeys.add(syllables.joinToString(" "))

        val maxDepth = perSylAlts.maxOfOrNull { it.size } ?: 0
        outer@ for (altRank in 0 until maxDepth) {
            for (pos in syllables.indices) {
                val alt = perSylAlts[pos].getOrNull(altRank) ?: continue
                val mutated = ArrayList<String>(syllables)
                mutated[pos] = alt
                if (seenKeys.add(mutated.joinToString(" "))) {
                    variants.add(mutated)
                    if (variants.size >= singleTarget) break@outer
                }
            }
        }

        if (variants.size < maxVariants && syllables.size >= 2 && multiFuzzyCount >= 2) {
            val combined = syllables.mapIndexed { idx, orig ->
                perSylAlts[idx].firstOrNull() ?: orig
            }
            if (seenKeys.add(combined.joinToString(" "))) {
                variants.add(combined)
            }
        }

        if (variants.size < maxVariants) {
            outerFill@ for (altRank in 0 until maxDepth) {
                for (pos in syllables.indices) {
                    val alt = perSylAlts[pos].getOrNull(altRank) ?: continue
                    val mutated = ArrayList<String>(syllables)
                    mutated[pos] = alt
                    if (seenKeys.add(mutated.joinToString(" "))) {
                        variants.add(mutated)
                        if (variants.size >= maxVariants) break@outerFill
                    }
                }
            }
        }

        return variants
    }

    private fun injectPhoneticShortcuts(
        rawInput: String,
        fullKey: String,
        totalSyls: Int,
        upsert: (RichCandidate) -> Unit
    ) {
        val key = rawInput.lowercase(Locale.ROOT)
        val now = Date()
        when (key) {
            "date", "rq" -> {
                val base = if (key == "date") 212.0 else 145.0
                val d1 = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
                val d2 = SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(now)
                upsert(RichCandidate("rt_d1", d1, score = base, source = "plugin", consumedSyllables = totalSyls))
                upsert(RichCandidate("rt_d2", d2, score = base - 2.0, source = "plugin", consumedSyllables = totalSyls))
            }
            "time", "sj" -> {
                val base = if (key == "time") 212.0 else 145.0
                val t1 = SimpleDateFormat("HH:mm", Locale.US).format(now)
                val t2 = SimpleDateFormat("HH:mm:ss", Locale.US).format(now)
                upsert(RichCandidate("rt_t1", t1, score = base, source = "plugin", consumedSyllables = totalSyls))
                upsert(RichCandidate("rt_t2", t2, score = base - 2.0, source = "plugin", consumedSyllables = totalSyls))
            }
            "week", "xq" -> {
                val base = if (key == "week") 212.0 else 145.0
                val names = arrayOf("日", "一", "二", "三", "四", "五", "六")
                val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1
                val dName = names.getOrElse(dow) { "一" }
                upsert(RichCandidate("rt_w1", "星期$dName", score = base, source = "plugin", consumedSyllables = totalSyls))
                upsert(RichCandidate("rt_w2", "周$dName", score = base - 2.0, source = "plugin", consumedSyllables = totalSyls))
            }
        }
    }

    private fun matchesSingleCharAux(ch: String, aux: String, schemaId: String): Boolean {
        if (aux.isEmpty()) return true
        val codes = bestAuxByChar[ch]?.codesForSchema(schemaId).orEmpty()
        return codes.any { it.startsWith(aux) }
    }

    private fun matchesWordAux(word: String, aux: String, schemaId: String): Boolean {
        if (aux.isEmpty()) return true
        val codePoints = ArrayList<String>(word.length)
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            codePoints.add(String(Character.toChars(cp)))
            i += Character.charCount(cp)
        }
        if (codePoints.isEmpty()) return false
        if (codePoints.size == 1) {
            return matchesSingleCharAux(codePoints[0], aux, schemaId)
        }

        val codesPerPos = codePoints.map { ch ->
            bestAuxByChar[ch]?.codesForSchema(schemaId).orEmpty()
        }

        // 1. Full-length ordered subsequence across character aux prefixes (`ruhe[vw -> 如何`)
        if (aux.length >= 2 && aux.length <= codePoints.size) {
            var ptr = 0
            for (p in codePoints.indices) {
                if (ptr >= aux.length) break
                val chAux = aux.substring(ptr, ptr + 1)
                if (codesPerPos[p].any { it.startsWith(chAux) }) {
                    ptr++
                }
            }
            if (ptr == aux.length) return true
        }

        // 2. Last-character aux prefix match
        if (codesPerPos.last().any { it.startsWith(aux) }) return true

        // 3. Variant-position single-character aux prefix match
        return codesPerPos.any { codes -> codes.any { it.startsWith(aux) } }
    }

    private data class WordRow(val word: String, val weight: Long, val syls: String)

    private fun queryBaseWordsRaw(sqlite: SQLiteDatabase, pyClean: String, limit: Int): List<WordRow> {
        if (pyClean.isEmpty() || limit <= 0) return emptyList()
        val rows = ArrayList<WordRow>(min(limit, 32))
        if (hasBaseWordsTable) {
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                    arrayOf(pyClean, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        val wt = c.getLong(1)
                        val sy = c.getString(2).orEmpty()
                        rows.add(WordRow(w, wt, sy))
                    }
                }
            }
        } else {
            val exactTbl = exactTableName
            if (exactTbl == "exact_entries" || exactTbl == "exact_words") {
                runCatching {
                    sqlite.rawQuery(
                        "SELECT word, boost FROM $exactTbl WHERE py = ? ORDER BY boost DESC LIMIT ?",
                        arrayOf(pyClean, limit.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            val b = (c.getDouble(1) * 1000.0).toLong().coerceAtLeast(1L)
                            rows.add(WordRow(w, b, ""))
                        }
                    }
                }
            }
        }
        return rows
    }

    private fun queryBaseWordsTrailingInitial(
        sqlite: SQLiteDatabase,
        prefixSyllables: List<String>,
        lastSyl: String,
        schemaId: String,
        limit: Int = 12
    ): List<WordRow> {
        if (prefixSyllables.isEmpty() || lastSyl.isEmpty() || limit <= 0) return emptyList()
        val isShuangpin = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
        val skipRetroflexRange = isShuangpin && (lastSyl == "z" || lastSyl == "c" || lastSyl == "s")
        val prefixKey = prefixSyllables.joinToString("") + lastSyl
        val upperBound = prefixKey + "\uffff"
        val maxPyLen = prefixKey.length + 5
        val expectedSylCount = prefixSyllables.size + 1
        val rows = ArrayList<WordRow>(limit)
        val seenWords = HashSet<String>()

        if (hasBaseWordsTable) {
            runCatching {
                val sql: String
                val args: Array<String>
                if (skipRetroflexRange) {
                    sql = """
                        SELECT word, weight, syls
                        FROM base_words
                        WHERE py >= ? AND py < ?
                          AND (py < ? OR py >= ?)
                          AND length(py) <= CAST(? AS INTEGER)
                          AND rank < 8
                        ORDER BY weight DESC
                        LIMIT 48
                    """.trimIndent()
                    args = arrayOf(
                        prefixKey,
                        upperBound,
                        "${prefixKey}h",
                        "${prefixKey}i",
                        maxPyLen.toString()
                    )
                } else {
                    sql = """
                        SELECT word, weight, syls
                        FROM base_words
                        WHERE py >= ? AND py < ?
                          AND length(py) <= CAST(? AS INTEGER)
                          AND rank < 8
                        ORDER BY weight DESC
                        LIMIT 48
                    """.trimIndent()
                    args = arrayOf(prefixKey, upperBound, maxPyLen.toString())
                }

                sqlite.rawQuery(sql, args).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (w in seenWords) continue
                        val wt = c.getLong(1)
                        val sy = c.getString(2).orEmpty()
                        if (sy.isEmpty()) continue
                        val parts = sy.split(' ')
                        if (parts.size != expectedSylCount) continue
                        var prefixOk = true
                        for (k in prefixSyllables.indices) {
                            if (parts[k] != prefixSyllables[k]) {
                                prefixOk = false
                                break
                            }
                        }
                        if (!prefixOk) continue
                        val tailSyl = parts.last()
                        if (!tailSyl.startsWith(lastSyl)) continue
                        if (skipRetroflexRange && tailSyl.startsWith("${lastSyl}h")) {
                            continue
                        }
                        seenWords.add(w)
                        rows.add(WordRow(w, wt, sy))
                        if (rows.size >= limit) break
                    }
                }
            }
        } else {
            val exactTbl = exactTableName
            if (exactTbl == "exact_entries" || exactTbl == "exact_words") {
                runCatching {
                    val sql: String
                    val args: Array<String>
                    if (skipRetroflexRange) {
                        sql = """
                            SELECT word, boost FROM (
                                SELECT word, boost FROM $exactTbl
                                WHERE py >= ? AND py < ?
                                  AND (py < ? OR py >= ?)
                                  AND length(py) <= CAST(? AS INTEGER)
                                LIMIT 96
                            ) ORDER BY boost DESC LIMIT 36
                        """.trimIndent()
                        args = arrayOf(
                            prefixKey,
                            upperBound,
                            "${prefixKey}h",
                            "${prefixKey}i",
                            maxPyLen.toString()
                        )
                    } else {
                        sql = """
                            SELECT word, boost FROM (
                                SELECT word, boost FROM $exactTbl
                                WHERE py >= ? AND py < ?
                                  AND length(py) <= CAST(? AS INTEGER)
                                LIMIT 96
                            ) ORDER BY boost DESC LIMIT 36
                        """.trimIndent()
                        args = arrayOf(prefixKey, upperBound, maxPyLen.toString())
                    }
                    sqlite.rawQuery(sql, args).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0) ?: continue
                            if (w.codePointCount(0, w.length) != expectedSylCount) continue
                            if (seenWords.add(w)) {
                                val b = (c.getDouble(1) * 1000.0).toLong().coerceAtLeast(1L)
                                rows.add(WordRow(w, b, ""))
                                if (rows.size >= limit) break
                            }
                        }
                    }
                }
            }
        }
        return rows
    }

    private fun buildSubSpanAposKey(
        syllables: List<String>,
        spans: List<SyllableSpan>,
        start: Int,
        endExclusive: Int
    ): String {
        val sb = StringBuilder()
        for (k in start until endExclusive) {
            sb.append(syllables[k])
            if (k + 1 < endExclusive &&
                k + 1 < spans.size &&
                spans[k].rawEnd < spans[k + 1].rawStart
            ) {
                sb.append('\'')
            }
        }
        return sb.toString()
    }

    private fun getCachedSpanWords(
        sqlite: SQLiteDatabase,
        subSyls: List<String>,
        subAposKey: String,
        isShuangpin: Boolean
    ): List<WordRow> {
        val cacheKey = if (isShuangpin) {
            "sp:${subSyls.joinToString("'")}"
        } else {
            "qp:$subAposKey"
        }
        synchronized(spanCache) {
            spanCache[cacheKey]?.let { return it }
        }

        val pyKey = subSyls.joinToString("")
        val expectedSylStr = subSyls.joinToString(" ")
        val rawHits = queryBaseWordsRaw(sqlite, pyKey, 24)
        val filtered = ArrayList<WordRow>(min(12, rawHits.size))
        for (hit in rawHits) {
            if (hit.syls.isNotEmpty()) {
                if (isShuangpin) {
                    if (hit.syls != expectedSylStr) continue
                } else if (!checkApostropheBoundaries(hit.syls, subAposKey)) {
                    continue
                }
            }
            filtered.add(hit)
            if (filtered.size >= 12) break
        }

        synchronized(spanCache) {
            spanCache[cacheKey] = filtered
        }
        return filtered
    }

    private data class DagPath(val text: String, val score: Double)

    private fun composeSentencesDag(
        sqlite: SQLiteDatabase,
        expanded: ExpandedInput,
        schemaId: String = "microsoft",
        aux: String = "",
        topK: Int = 4,
        userSpanLookup: ((String, Int) -> List<Pair<String, Long>>)? = null
    ): List<String> {
        val syllables = expanded.syllables
        val spans = expanded.spans
        val n = syllables.size
        if (n < 2) return emptyList()

        val isShuangpin = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
        val tailIncomplete = syllables.last() in INCOMPLETE_INITIALS

        val dp = Array<List<DagPath>>(n + 1) { emptyList() }
        dp[0] = listOf(DagPath("", 0.0))

        for (j in 1..n) {
            val maxSpan = min(6, j)
            val nextByText = LinkedHashMap<String, DagPath>(topK * 4)

            for (span in 1..maxSpan) {
                val i = j - span
                val prevBeam = dp[i]
                if (prevBeam.isEmpty()) continue

                if (span == 1) {
                    val syl = syllables[i]
                    val rawPool = singleCharsBySyl[syl] ?: initialTopChars[syl].orEmpty()
                    if (rawPool.isEmpty()) continue

                    val selectedChars = if (aux.isEmpty()) {
                        rawPool.take(if (i == 0) topK else 2)
                    } else {
                        val matched = ArrayList<SingleCharEntry>(topK)
                        val fallback = ArrayList<SingleCharEntry>(2)
                        for (entry in rawPool) {
                            val codes = entry.codesForSchema(schemaId)
                            val ok = codes.any { it.startsWith(aux) } ||
                                (aux.length >= 2 && codes.any { it.startsWith(aux.substring(0, 1)) })
                            if (ok) {
                                matched.add(entry)
                                if (matched.size >= topK) break
                            } else if (fallback.size < 2) {
                                fallback.add(entry)
                            }
                        }
                        (matched + fallback).take(topK)
                    }

                    selectedChars.forEachIndexed { cIdx, entry ->
                        val lw = min(7.2, log10(max(1.0, entry.weight)))
                        var edgeScore = 2.35 + lw * 0.62 - DAG_STEP_PENALTY - cIdx * 0.35
                        if (aux.isNotEmpty() && matchesSingleCharAux(entry.ch, aux, schemaId)) {
                            edgeScore += 2.2
                        }
                        for (prev in prevBeam) {
                            val nextText = prev.text + entry.ch
                            val nextScore = prev.score + edgeScore
                            val existing = nextByText[nextText]
                            if (existing == null || nextScore > existing.score) {
                                nextByText[nextText] = DagPath(nextText, nextScore)
                            }
                        }
                    }
                } else {
                    val subSyls = syllables.subList(i, j)
                    val subAposKey = if (isShuangpin) "" else buildSubSpanAposKey(syllables, spans, i, j)
                    var spanHits = getCachedSpanWords(sqlite, subSyls, subAposKey, isShuangpin)
                    val userHits = if (userSpanLookup != null && (j < n || !tailIncomplete)) {
                        userSpanLookup.invoke(subSyls.joinToString(""), span)
                    } else {
                        emptyList()
                    }
                    var isTrailingLookahead = false

                    // Odd-initial trailing lookahead on the final span (`viyuruh -> 至于如何`), capped to span 2..3
                    if (spanHits.isEmpty() && userHits.isEmpty() && j == n && tailIncomplete && span in 2..3) {
                        spanHits = queryBaseWordsTrailingInitial(
                            sqlite = sqlite,
                            prefixSyllables = subSyls.dropLast(1),
                            lastSyl = subSyls.last(),
                            schemaId = schemaId,
                            limit = topK
                        )
                        isTrailingLookahead = true
                    }
                    if (spanHits.isEmpty() && userHits.isEmpty()) continue

                    val mergedEdges = LinkedHashMap<String, Triple<String, Double, Boolean>>()
                    for ((uWord, uHits) in userHits) {
                        val lenBonus = if (span >= 3) (span - 2) * 0.90 else 0.0
                        val auxMatch = aux.isNotEmpty() && matchesWordAux(uWord, aux, schemaId)
                        val quality = 7.45 + min(1.8, log10((uHits + 1L).toDouble()) * 0.65) + lenBonus
                        mergedEdges[uWord] = Triple(uWord, quality, auxMatch)
                    }
                    for (hit in spanHits) {
                        if (mergedEdges.containsKey(hit.word)) continue
                        val logW = log10(max(1.0, hit.weight.toDouble()))
                        val lenBonus = if (span >= 3) (span - 2) * 0.85 else 0.0
                        val advPenalty = if (span >= 5 && j < n && hit.word.endsWith("地")) -0.95 else 0.0
                        val trailPenalty = if (isTrailingLookahead) -0.15 else 0.0
                        val auxMatch = aux.isNotEmpty() && matchesWordAux(hit.word, aux, schemaId)
                        val quality = 2.75 + logW * 0.65 + lenBonus + advPenalty + trailPenalty
                        mergedEdges[hit.word] = Triple(hit.word, quality, auxMatch)
                    }
                    val scoredEdges = mergedEdges.values.toList()

                    val orderedEdges = if (aux.isEmpty()) {
                        scoredEdges
                            .sortedByDescending { (_, q, _) -> q }
                            .take(topK)
                    } else {
                        scoredEdges
                            .sortedByDescending { (_, q, auxMatch) -> q + if (auxMatch) 2.5 else 0.0 }
                            .take(topK)
                    }

                    orderedEdges.forEachIndexed { wIdx, (word, quality, auxMatch) ->
                        val auxBonus = if (auxMatch) 2.4 else 0.0
                        val edgeScore = span * quality + auxBonus - DAG_STEP_PENALTY - wIdx * 0.05
                        for (prev in prevBeam) {
                            val nextText = prev.text + word
                            val nextScore = prev.score + edgeScore
                            val existing = nextByText[nextText]
                            if (existing == null || nextScore > existing.score) {
                                nextByText[nextText] = DagPath(nextText, nextScore)
                            }
                        }
                    }
                }
            }

            if (nextByText.isNotEmpty()) {
                dp[j] = nextByText.values
                    .sortedByDescending { it.score }
                    .take(topK)
            }
        }

        return dp[n]
            .filter { it.text.isNotEmpty() }
            .map { it.text }
    }

    fun close() {
        val toClose: SQLiteDatabase?
        synchronized(dbLock) {
            if (closed) return
            closed = true
            toClose = db
            db = null
            hasBaseWordsTable = false
            exactTableName = null
        }
        synchronized(spanCache) {
            spanCache.clear()
        }
        runCatching { loaderExecutor.shutdownNow() }
        runCatching { toClose?.close() }
    }
}
