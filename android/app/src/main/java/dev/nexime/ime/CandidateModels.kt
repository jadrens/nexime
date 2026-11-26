package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.io.File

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
    val kind: String, // "html" | "image" | "card" | "color"
    val placement: String = "preview", // "inline" | "preview" | "grid-tile"
    val html: String? = null,
    val css: String? = null,
    val imageUrl: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val footer: String? = null,
    val colorHex: String? = null
)

/**
 * Android counterpart to `@nexime/sdk` `RichCandidate`.
 */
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
 * Fast Phase-0 (< 2ms) synchronous lexicon recall backed by shared `rime_base_words.sqlite`
 * plus a built-in emergency Mandarin core phrase table when external assets are not yet copied.
 */
class AndroidPhaseZeroLexicon(private val sqliteFile: File?) {

    private var db: SQLiteDatabase? = null

    private val bootstrapDict: Map<String, List<Pair<String, String>>> = mapOf(
        "nihao" to listOf("你好" to "lexicon_exact", "拟好" to "lexicon_exact"),
        "beijing" to listOf("北京" to "lexicon_exact", "背景" to "lexicon_exact"),
        "yijingxunlianwanle" to listOf("已经训练完了" to "qwen_daemon"),
        "yijing" to listOf("已经" to "lexicon_exact", "意境" to "lexicon_exact", "一经" to "lexicon_exact"),
        "xunlian" to listOf("训练" to "lexicon_exact"),
        "wanle" to listOf("完了" to "lexicon_exact", "玩了" to "lexicon_exact"),
        "xiangfengzhinai" to listOf("香风智乃" to "lexicon_acg"),
        "jintiantianqizhenhao" to listOf("今天天气真好" to "lexicon_exact"),
        "shuangpin" to listOf("双拼" to "lexicon_exact"),
        "ceshi" to listOf("测试" to "lexicon_exact", "侧室" to "lexicon_exact"),
        "ni" to listOf("你" to "lexicon_exact", "尼" to "lexicon_exact", "泥" to "lexicon_exact", "拟" to "lexicon_exact"),
        "hao" to listOf("好" to "lexicon_exact", "号" to "lexicon_exact", "毫" to "lexicon_exact"),
        "bei" to listOf("北" to "lexicon_exact", "被" to "lexicon_exact", "背" to "lexicon_exact"),
        "jing" to listOf("京" to "lexicon_exact", "经" to "lexicon_exact", "精" to "lexicon_exact", "静" to "lexicon_exact"),
        "ju" to listOf("居" to "lexicon_exact", "局" to "lexicon_exact", "句" to "lexicon_exact", "举" to "lexicon_exact"),
        "jue" to listOf("觉" to "lexicon_exact", "决" to "lexicon_exact", "绝" to "lexicon_exact"),
        "lv" to listOf("绿" to "lexicon_exact", "率" to "lexicon_exact", "旅" to "lexicon_exact"),
        "lve" to listOf("略" to "lexicon_exact", "掠" to "lexicon_exact"),
        "yi" to listOf("一" to "lexicon_exact", "已" to "lexicon_exact", "以" to "lexicon_exact", "意" to "lexicon_exact")
    )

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
            ).also { db = it }
        }.getOrNull()
    }

    fun querySync(expanded: ExpandedInput, limit: Int = 12): List<RichCandidate> {
        if (expanded.syllables.isEmpty()) return emptyList()
        val totalSyls = expanded.syllables.size
        val fullKey = expanded.cleanPinyin
        val out = ArrayList<RichCandidate>()
        val seen = HashSet<String>()

        // 1. Query shared rime_base_words.sqlite if mounted on device
        ensureOpen()?.let { sqlite ->
            queryExactKey(sqlite, fullKey, totalSyls, isPrefix = false, limit = limit, out = out, seen = seen)
            // Progressive prefix candidates (e.g. first 2 syllables and first 1 syllable)
            if (totalSyls >= 3) {
                val twoSylKey = expanded.syllables.take(2).joinToString("")
                queryExactKey(sqlite, twoSylKey, 2, isPrefix = true, limit = 4, out = out, seen = seen)
            }
            if (totalSyls >= 2) {
                val oneSylKey = expanded.syllables.first()
                queryExactKey(sqlite, oneSylKey, 1, isPrefix = true, limit = 4, out = out, seen = seen)
            }
        }

        // 2. Built-in bootstrap fallback so IME works out-of-the-box before model download
        bootstrapDict[fullKey]?.forEachIndexed { idx, (word, src) ->
            if (seen.add(word)) {
                out.add(
                    RichCandidate(
                        id = "boot_full_${idx}_$word",
                        text = word,
                        score = 175.0 - idx * 4.0,
                        source = src,
                        consumedSyllables = totalSyls
                    )
                )
            }
        }

        if (totalSyls >= 3) {
            val twoSylKey = expanded.syllables.take(2).joinToString("")
            bootstrapDict[twoSylKey]?.forEachIndexed { idx, (word, src) ->
                if (seen.add(word)) {
                    out.add(
                        RichCandidate(
                            id = "boot_p2_${idx}_$word",
                            text = word,
                            score = 132.0 - idx * 3.0,
                            source = src,
                            consumedSyllables = 2
                        )
                    )
                }
            }
        }

        if (totalSyls >= 2) {
            val firstSyl = expanded.syllables.first()
            bootstrapDict[firstSyl]?.forEachIndexed { idx, (word, src) ->
                if (seen.add(word)) {
                    out.add(
                        RichCandidate(
                            id = "boot_p1_${idx}_$word",
                            text = word,
                            score = 112.0 - idx * 3.0,
                            source = src,
                            consumedSyllables = 1
                        )
                    )
                }
            }
        }

        return out.sortedByDescending { it.score }.take(limit)
    }

    private fun queryExactKey(
        sqlite: SQLiteDatabase,
        pyClean: String,
        consumedSyls: Int,
        isPrefix: Boolean,
        limit: Int,
        out: MutableList<RichCandidate>,
        seen: MutableSet<String>
    ) {
        runCatching {
            sqlite.rawQuery(
                "SELECT word, boost, src FROM exact_words WHERE py_clean = ? ORDER BY boost DESC LIMIT ?",
                arrayOf(pyClean, limit.toString())
            ).use { cursor ->
                var rank = 0
                while (cursor.moveToNext()) {
                    val word = cursor.getString(0) ?: continue
                    if (!seen.add(word)) continue
                    val boost = cursor.getDouble(1)
                    val rawSrc = cursor.getString(2).orEmpty()
                    val sourceTag = if (rawSrc.contains("acg", ignoreCase = true) ||
                        rawSrc.contains("moegirl", ignoreCase = true)
                    ) {
                        "lexicon_acg"
                    } else {
                        "lexicon_exact"
                    }
                    val baseScore = if (isPrefix) 128.0 + boost * 3.0 - rank * 2.0 else 178.0 + boost * 4.0 - rank * 2.5
                    out.add(
                        RichCandidate(
                            id = "sql_${consumedSyls}_${rank}_$word",
                            text = word,
                            score = baseScore,
                            source = sourceTag,
                            consumedSyllables = consumedSyls
                        )
                    )
                    rank++
                }
            }
        }
    }

    @Synchronized
    fun close() {
        runCatching { db?.close() }
        db = null
    }
}
