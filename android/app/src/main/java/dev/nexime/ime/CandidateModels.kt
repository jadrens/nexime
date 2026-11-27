package dev.nexime.ime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.ln
import kotlin.math.log10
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
 * into `filesDir/models/` once on first launch so Nexime works 100% offline out-of-the-box.
 */
object NeximeAssetInstaller {

    private val ggufLock = Any()
    private val ggufExecutor = Executors.newSingleThreadExecutor()

    fun hasBundledGgufAsset(context: Context): Boolean {
        return runCatching {
            context.assets.list("models")?.contains("qwen3_pinyin_0.6b_q4_k_m.gguf") == true
        }.getOrDefault(false)
    }

    fun ensureBundledGgufExtracted(
        context: Context,
        onProgressMb: ((Int) -> Unit)? = null
    ): Boolean {
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val destFile = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        if (destFile.exists() && destFile.length() > 100_000_000L) return true
        if (!hasBundledGgufAsset(context)) return false

        synchronized(ggufLock) {
            if (destFile.exists() && destFile.length() > 100_000_000L) return true
            return runCatching {
                val tmp = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf.extracting")
                context.assets.open("models/qwen3_pinyin_0.6b_q4_k_m.gguf").use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(512 * 1024)
                        var total = 0L
                        var lastMb = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            total += n
                            val mb = (total / (1024 * 1024)).toInt()
                            if (mb != lastMb && mb % 25 == 0) {
                                lastMb = mb
                                onProgressMb?.invoke(mb)
                            }
                        }
                    }
                }
                if (tmp.length() > 100_000_000L) {
                    if (destFile.exists()) destFile.delete()
                    tmp.renameTo(destFile)
                } else {
                    tmp.delete()
                    false
                }
            }.getOrDefault(false)
        }
    }

    fun ensureBundledGgufExtractedAsync(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        ggufExecutor.execute {
            val ok = ensureBundledGgufExtracted(context)
            onComplete?.invoke(ok)
        }
    }

    @Synchronized
    fun ensureBundledAssetsExtracted(context: Context): File {
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        extractSmartAssetIfMissing(
            context = context,
            plainAssetPath = "dict/rime_base_words.sqlite",
            gzAssetPath = "dict/rime_base_words.sqlite.gz",
            destFile = File(modelsDir, "rime_base_words.sqlite"),
            minBytes = 1_000_000L
        )
        extractSmartAssetIfMissing(
            context = context,
            plainAssetPath = "dict/single_chars.json",
            gzAssetPath = "dict/single_chars.json.gz",
            destFile = File(modelsDir, "single_chars.json"),
            minBytes = 100_000L
        )
        extractPlainAssetIfMissing(
            context = context,
            assetPath = "dict/custom_phrases.json",
            destFile = File(modelsDir, "custom_phrases.json"),
            minBytes = 100L
        )
        extractPlainAssetIfMissing(
            context = context,
            assetPath = "dict/typo_graph.json",
            destFile = File(modelsDir, "typo_graph.json"),
            minBytes = 1_000L
        )
        return modelsDir
    }

    private fun extractSmartAssetIfMissing(
        context: Context,
        plainAssetPath: String,
        gzAssetPath: String,
        destFile: File,
        minBytes: Long
    ) {
        if (destFile.exists() && destFile.length() >= minBytes) return
        // AGP automatically gunzips `.gz` assets into plain asset names during mergeAssets
        extractPlainAssetIfMissing(context, plainAssetPath, destFile, minBytes)
        if (!destFile.exists() || destFile.length() < minBytes) {
            extractGzipAssetIfMissing(context, gzAssetPath, destFile, minBytes)
        }
    }

    private fun extractGzipAssetIfMissing(
        context: Context,
        assetPath: String,
        destFile: File,
        minBytes: Long
    ) {
        if (destFile.exists() && destFile.length() >= minBytes) return
        runCatching {
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            context.assets.open(assetPath).use { raw ->
                GZIPInputStream(BufferedInputStream(raw, 64 * 1024)).use { gz ->
                    FileOutputStream(tmp).use { out ->
                        gz.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
            }
            if (tmp.length() >= minBytes) {
                tmp.renameTo(destFile)
            } else {
                tmp.delete()
            }
        }
    }

    private fun extractPlainAssetIfMissing(
        context: Context,
        assetPath: String,
        destFile: File,
        minBytes: Long
    ) {
        if (destFile.exists() && destFile.length() >= minBytes) return
        runCatching {
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            context.assets.open(assetPath).use { raw ->
                FileOutputStream(tmp).use { out ->
                    raw.copyTo(out, bufferSize = 32 * 1024)
                }
            }
            if (tmp.length() >= minBytes) {
                tmp.renameTo(destFile)
            } else {
                tmp.delete()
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
        "moqi" -> moqi.ifEmpty { wb }
        "xiaohe" -> flypy.ifEmpty { wb }
        "ziranma" -> zrm.ifEmpty { wb }
        else -> wb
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
 * 5. Rime shortcuts (`date`/`rq`, `time`/`sj`, `week`/`xq`, `R1234.56` RMB, `U4e2d` Unicode)
 */
class AndroidPhaseZeroLexicon(
    private val sqliteFile: File?,
    private val singleCharsFile: File? = null,
    private val customPhrasesFile: File? = null
) {

    private var db: SQLiteDatabase? = null
    private var hasBaseWordsTable: Boolean = false
    private var hasExactEntriesTable: Boolean = false

    @Volatile
    private var singleCharsBySyl: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    private var initialTopChars: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    private var bestAuxByChar: Map<String, SingleCharEntry> = emptyMap()

    @Volatile
    private var customPhrases: Map<String, List<String>> = emptyMap()

    private val loaderExecutor = Executors.newSingleThreadExecutor()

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

    init {
        loaderExecutor.execute {
            loadCustomPhrases()
            loadSingleChars()
            ensureOpen()
        }
    }

    private fun splitCsv(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        return s.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    }

    private fun loadCustomPhrases() {
        val f = customPhrasesFile ?: return
        if (!f.exists() || !f.isFile) return
        runCatching {
            val root = JSONObject(f.readText())
            val map = HashMap<String, List<String>>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = root.optJSONArray(k) ?: continue
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val w = arr.optString(i)
                    if (w.isNotEmpty()) list.add(w)
                }
                if (list.isNotEmpty()) map[k.lowercase()] = list
            }
            customPhrases = map
        }
    }

    private fun loadSingleChars() {
        val f = singleCharsFile ?: return
        if (!f.exists() || !f.isFile) return
        runCatching {
            val root = JSONObject(f.readText())
            val bySyl = HashMap<String, List<SingleCharEntry>>(430)
            val byChar = HashMap<String, SingleCharEntry>(16384)
            val byInitTmp = HashMap<String, ArrayList<SingleCharEntry>>(32)

            val keys = root.keys()
            while (keys.hasNext()) {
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
                    if (prev == null || weight > prev.weight) {
                        byChar[ch] = entry
                    }

                    if (syl.isNotEmpty()) {
                        val init1 = syl.substring(0, 1)
                        byInitTmp.getOrPut(init1) { ArrayList() }.add(entry)
                        if (syl.startsWith("zh") || syl.startsWith("ch") || syl.startsWith("sh")) {
                            val init2 = syl.substring(0, 2)
                            byInitTmp.getOrPut(init2) { ArrayList() }.add(entry)
                        }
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
        }
    }

    @Synchronized
    private fun ensureOpen(): SQLiteDatabase? {
        db?.let { if (it.isOpen) return it }
        val file = sqliteFile ?: return null
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ).also { opened ->
                db = opened
                hasBaseWordsTable = tableExists(opened, "base_words")
                hasExactEntriesTable = tableExists(opened, "exact_entries") || tableExists(opened, "exact_words")
            }
        }.getOrNull()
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
                            comment = "U+${hex.uppercase()}",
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

        val rmbInt = if (intPart == "0") {
            "零元"
        } else {
            val sb = StringBuilder()
            val len = intPart.length
            var zeroPending = false
            for (i in 0 until len) {
                val d = intPart[i] - '0'
                val pos = len - 1 - i
                val groupIdx = pos / 4
                val unitIdx = pos % 4
                if (d == 0) {
                    zeroPending = true
                } else {
                    if (zeroPending) {
                        sb.append("零")
                        zeroPending = false
                    }
                    sb.append(digits[d]).append(units[unitIdx])
                }
                if (unitIdx == 0 && sb.isNotEmpty() && !sb.endsWith("亿") && !sb.endsWith("兆")) {
                    sb.append(bigUnits[groupIdx])
                    zeroPending = false
                }
            }
            sb.append("元").toString()
        }

        val jiao = decPart[0] - '0'
        val fen = decPart[1] - '0'
        val rmbFull = when {
            jiao == 0 && fen == 0 -> "${rmbInt}整"
            fen == 0 -> "${rmbInt}${digits[jiao]}角"
            jiao == 0 -> "${rmbInt}零${digits[fen]}分"
            else -> "${rmbInt}${digits[jiao]}角${digits[fen]}分"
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

    fun querySync(
        expanded: ExpandedInput,
        rawInput: String = "",
        schemaId: String = "microsoft",
        limit: Int = 16
    ): List<RichCandidate> {
        queryRimeToolsOrNull(rawInput)?.let { return it }
        if (expanded.syllables.isEmpty()) return emptyList()

        val totalSyls = expanded.syllables.size
        val fullKey = expanded.cleanPinyin
        val aux = expanded.auxFilter?.trim()?.lowercase().orEmpty()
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
            val cleanRaw = rawInput.replace("'", "").lowercase()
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

        val sqlite = ensureOpen()

        // 2. Exact full-length words from SQLite (`base_words`) + aux filtering if `[` / `` ` `` active
        if (sqlite != null) {
            val exactFetchLimit = if (aux.isNotEmpty()) 80 else limit
            val exactRows = queryBaseWordsRaw(sqlite, fullKey, exactFetchLimit)
            var matchedRank = 0
            for ((word, weight, _) in exactRows) {
                if (aux.isNotEmpty() && !matchesWordAux(word, aux, schemaId)) continue
                val wBonus = min(14.0, log10(weight.coerceAtLeast(1).toDouble()) * 2.6)
                upsert(
                    RichCandidate(
                        id = "bw_full_${matchedRank}_$word",
                        text = word,
                        score = (if (aux.isNotEmpty()) 235.0 else 188.0) + wBonus - matchedRank * 2.2,
                        source = "lexicon_exact",
                        consumedSyllables = totalSyls
                    )
                )
                matchedRank++
                if (matchedRank >= limit) break
            }

            // 3. K-Best Syllable-DAG Sentence Composer for multi-word inputs (`viyuruhe -> 至于如何`)
            if (totalSyls in 2..14 && aux.isEmpty()) {
                val composed = composeSentencesDag(sqlite, expanded.syllables, topK = 4)
                composed.forEachIndexed { idx, sentence ->
                    if (!out.containsKey(sentence)) {
                        upsert(
                            RichCandidate(
                                id = "dag_${idx}_$sentence",
                                text = sentence,
                                score = 186.0 - idx * 3.5,
                                source = "sentence_dag",
                                consumedSyllables = totalSyls
                            )
                        )
                    }
                }
            }

            // 4. Progressive partial selection prefixes (2-syllable & 1-syllable)
            if (totalSyls >= 3 && aux.isEmpty()) {
                val twoKey = expanded.syllables.take(2).joinToString("")
                queryBaseWordsRaw(sqlite, twoKey, 4).forEachIndexed { idx, (word, weight, _) ->
                    val wBonus = min(8.0, log10(weight.coerceAtLeast(1).toDouble()) * 1.4)
                    upsert(
                        RichCandidate(
                            id = "bw_p2_${idx}_$word",
                            text = word,
                            score = 142.0 + wBonus - idx * 2.5,
                            source = "lexicon_exact",
                            consumedSyllables = 2
                        )
                    )
                }
            }
        }

        // 5. Single-character dictionary + `[` / `` ` `` Wubi/Moqi/Flypy/Zrm auxiliary filtering
        val firstSyl = expanded.syllables.first()
        val charPool = singleCharsBySyl[firstSyl] ?: initialTopChars[firstSyl].orEmpty()
        if (charPool.isNotEmpty()) {
            var charCount = 0
            val maxChars = if (totalSyls == 1) 24 else 6
            for (entry in charPool) {
                if (aux.isNotEmpty() && totalSyls == 1) {
                    val codes = entry.codesForSchema(schemaId)
                    if (codes.none { it.startsWith(aux) }) continue
                } else if (aux.isNotEmpty() && totalSyls > 1) {
                    continue
                }
                val hint = if (totalSyls == 1) entry.primaryHint(schemaId) else ""
                val baseScore = when {
                    aux.isNotEmpty() && totalSyls == 1 -> 244.0 - charCount * 1.5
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
        if (out.isEmpty()) {
            bootstrapDict[fullKey]?.forEachIndexed { idx, (word, src) ->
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
        }

        return out.values.sortedByDescending { it.score }.take(limit)
    }

    private fun injectPhoneticShortcuts(
        rawInput: String,
        fullKey: String,
        totalSyls: Int,
        upsert: (RichCandidate) -> Unit
    ) {
        val key = rawInput.lowercase()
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

    private fun matchesWordAux(word: String, aux: String, schemaId: String): Boolean {
        val codePoints = ArrayList<String>()
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            val s = String(Character.toChars(cp))
            codePoints.add(s)
            i += Character.charCount(cp)
        }
        if (codePoints.isEmpty()) return false
        val lastCodes = bestAuxByChar[codePoints.last()]?.codesForSchema(schemaId).orEmpty()
        if (lastCodes.any { it.startsWith(aux) }) return true

        if (codePoints.size >= 2 && aux.length >= 2) {
            val firstCodes = bestAuxByChar[codePoints.first()]?.codesForSchema(schemaId).orEmpty()
            val a0 = aux.substring(0, 1)
            val a1 = aux.substring(1, 2)
            if (firstCodes.any { it.startsWith(a0) } && lastCodes.any { it.startsWith(a1) }) {
                return true
            }
        }
        return codePoints.any { ch ->
            bestAuxByChar[ch]?.codesForSchema(schemaId).orEmpty().any { it.startsWith(aux) }
        }
    }

    private data class WordRow(val word: String, val weight: Long, val syls: String)

    private fun queryBaseWordsRaw(sqlite: SQLiteDatabase, pyClean: String, limit: Int): List<WordRow> {
        if (pyClean.isEmpty()) return emptyList()
        val rows = ArrayList<WordRow>()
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
        } else if (hasExactEntriesTable) {
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, boost FROM exact_entries WHERE py = ? LIMIT ?",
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
        return rows
    }

    private data class DagPath(val text: String, val score: Double)

    private fun composeSentencesDag(
        sqlite: SQLiteDatabase,
        syllables: List<String>,
        topK: Int = 4
    ): List<String> {
        val n = syllables.size
        val dp = Array<ArrayList<DagPath>>(n + 1) { ArrayList() }
        dp[0].add(DagPath("", 0.0))

        for (i in 0 until n) {
            if (dp[i].isEmpty()) continue
            val maxSpan = min(6, n - i)
            for (span in 1..maxSpan) {
                val subSyls = syllables.subList(i, i + span)
                val pyKey = subSyls.joinToString("")
                val expectedSylStr = subSyls.joinToString(" ")
                val candidatesAtSpan = ArrayList<Pair<String, Double>>(3)

                val dbHits = queryBaseWordsRaw(sqlite, pyKey, if (span == 1) 3 else 5)
                for (hit in dbHits) {
                    if (hit.syls.isNotEmpty() && hit.syls != expectedSylStr) continue
                    val logW = ln((hit.weight.coerceAtLeast(1L) + 10L).toDouble())
                    // Reward multi-syllable words over disconnected single characters
                    val spanBonus = if (span >= 2) span * 6.2 else -2.5
                    candidatesAtSpan.add(hit.word to (logW + spanBonus))
                    if (candidatesAtSpan.size >= 3) break
                }

                if (span == 1 && candidatesAtSpan.isEmpty()) {
                    val sc = (singleCharsBySyl[pyKey] ?: initialTopChars[pyKey])?.firstOrNull()
                    if (sc != null) {
                        val logW = ln((sc.weight.coerceAtLeast(1.0) + 5.0))
                        candidatesAtSpan.add(sc.ch to (logW - 3.0))
                    }
                }

                if (candidatesAtSpan.isEmpty()) continue

                val dest = dp[i + span]
                for (prefix in dp[i]) {
                    for ((word, edgeScore) in candidatesAtSpan) {
                        dest.add(DagPath(prefix.text + word, prefix.score + edgeScore))
                    }
                }
                if (dest.size > topK * 3) {
                    dest.sortByDescending { it.score }
                    val dedup = ArrayList<DagPath>(topK)
                    val seen = HashSet<String>()
                    for (p in dest) {
                        if (seen.add(p.text)) {
                            dedup.add(p)
                            if (dedup.size >= topK) break
                        }
                    }
                    dest.clear()
                    dest.addAll(dedup)
                }
            }
        }

        val finalPaths = dp[n]
        finalPaths.sortByDescending { it.score }
        val out = ArrayList<String>(topK)
        val seen = HashSet<String>()
        for (p in finalPaths) {
            if (p.text.isNotEmpty() && seen.add(p.text)) {
                out.add(p.text)
                if (out.size >= topK) break
            }
        }
        return out
    }

    @Synchronized
    fun close() {
        loaderExecutor.shutdownNow()
        runCatching { db?.close() }
        db = null
    }
}
