package dev.nexime.ime

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import kotlin.math.min

/**
 * Centralized Output-Stage Chinese Script Normalizer (`简体中文` <-> `繁體中文`).
 *
 * Uses lossless Apache-2.0 OpenCC character + phrase Forward Maximum Matching (`t2s` & `s2t`)
 * over Unicode code points (preserving UTF-16 surrogate pairs for CJK Extensions B–I) so:
 * 1. In `SIMPLIFIED` mode (default), free-form neural outputs (`qwen_daemon`, `llm_next`,
 *    `cloud_assoc`, `inline_translate`) can NEVER leak Traditional or mixed `简繁混杂` characters.
 * 2. In `TRADITIONAL` mode, all lexicon and neural Chinese candidates are deterministically
 *    converted to authentic Traditional Chinese (`头发`->`頭髮`, `发展`->`發展`, `皇后`->`皇后`, `后面`->`後面`)
 *    at the single output hub before deduplication and AI+Lexicon consensus scoring.
 */
object ChineseScriptConverter {

    private class Tables(
        val tsChar: HashMap<Int, String>,
        val tsPhrase: HashMap<String, String>,
        val tsPhraseFirstCp: HashSet<Int>,
        val tsMaxPhraseCp: Int,
        val stChar: HashMap<Int, String>,
        val stPhrase: HashMap<String, String>,
        val stPhraseFirstCp: HashSet<Int>,
        val stMaxPhraseCp: Int
    ) {
        fun convert(text: String, toTraditional: Boolean): String {
            if (text.isEmpty()) return text
            val chMap = if (toTraditional) stChar else tsChar
            val phMap = if (toTraditional) stPhrase else tsPhrase
            val phFirst = if (toTraditional) stPhraseFirstCp else tsPhraseFirstCp
            val maxPhCp = if (toTraditional) stMaxPhraseCp else tsMaxPhraseCp

            // Fast zero-allocation scan when no code point in `text` participates in conversion
            var needsWork = false
            var scanIdx = 0
            val len = text.length
            while (scanIdx < len) {
                val cp = text.codePointAt(scanIdx)
                if (chMap.containsKey(cp) || phFirst.contains(cp)) {
                    needsWork = true
                    break
                }
                scanIdx += Character.charCount(cp)
            }
            if (!needsWork) return text

            // Precompute code-point char offsets once for O(1) code-point slicing
            val cpCount = text.codePointCount(0, len)
            val offsets = IntArray(cpCount + 1)
            val cps = IntArray(cpCount)
            var charPos = 0
            for (k in 0 until cpCount) {
                offsets[k] = charPos
                val cp = text.codePointAt(charPos)
                cps[k] = cp
                charPos += Character.charCount(cp)
            }
            offsets[cpCount] = len

            val sb = StringBuilder(len + 8)
            var i = 0
            while (i < cpCount) {
                val cp = cps[i]
                if (phFirst.contains(cp) && i + 1 < cpCount) {
                    var matched = false
                    val upper = min(maxPhCp, cpCount - i)
                    for (span in upper downTo 2) {
                        val sub = text.substring(offsets[i], offsets[i + span])
                        val rep = phMap[sub]
                        if (rep != null) {
                            sb.append(rep)
                            i += span
                            matched = true
                            break
                        }
                    }
                    if (matched) continue
                }
                val chRep = chMap[cp]
                if (chRep != null) {
                    sb.append(chRep)
                } else {
                    sb.appendCodePoint(cp)
                }
                i++
            }
            val result = sb.toString()
            return if (result == text) text else result
        }
    }

    @Volatile
    private var cachedTables: Tables? = null
    private val loadLock = Any()

    internal fun withTablesForTest(stream: InputStream, block: () -> Unit) {
        synchronized(loadLock) {
            val previous = cachedTables
            cachedTables = parseTables(stream)
            try {
                block()
            } finally {
                cachedTables = previous
            }
        }
    }

    fun ensureInitialized(context: Context?) {
        if (cachedTables != null) return
        synchronized(loadLock) {
            if (cachedTables != null) return
            if (context != null) {
                for (name in bundledAssetNames) {
                    cachedTables = runCatching { context.assets.open(name).use { readTables(name, it) } }.getOrNull()
                    if (cachedTables != null) break
                }
            }
            if (cachedTables == null) {
                tryLoadFromJvmFilesystemLocked()
            }
        }
    }

    private fun ensureTablesReady(): Tables? {
        cachedTables?.let { return it }
        synchronized(loadLock) {
            cachedTables?.let { return it }
            tryLoadFromJvmFilesystemLocked()
            return cachedTables
        }
    }

    private fun tryLoadFromJvmFilesystemLocked() {
        for (dir in listOf("src/main/assets", "app/src/main/assets", "android/app/src/main/assets")) {
            for (name in bundledAssetNames) {
                val file = File(dir, name)
                if (!file.isFile) continue
                cachedTables = runCatching { FileInputStream(file).use { readTables(name, it) } }.getOrNull()
                if (cachedTables != null) return
            }
        }
    }

    private val bundledAssetNames = listOf(
        "dict/opencc_compact.tsv", "dict/opencc_compact.tsv.gz", "opencc_compact.tsv", "opencc_compact.tsv.gz"
    )

    private fun readTables(name: String, input: InputStream): Tables =
        if (name.endsWith(".gz")) GZIPInputStream(input).use(::parseTables) else parseTables(input)

    private fun parseTables(stream: InputStream): Tables {
        val tsChar = HashMap<Int, String>(4600)
        val tsPhrase = HashMap<String, String>(600)
        val tsFirst = HashSet<Int>(512)
        var tsMax = 2

        val stChar = HashMap<Int, String>(5400)
        val stPhrase = HashMap<String, String>(10_000)
        val stFirst = HashSet<Int>(2048)
        var stMax = 2

        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
            for (line in lines) {
                if (line.length < 5) continue
                val t1 = line.indexOf('\t')
                if (t1 <= 0) continue
                val t2 = line.indexOf('\t', t1 + 1)
                if (t2 <= t1 + 1) continue
                val tag = line.substring(0, t1)
                val key = line.substring(t1 + 1, t2)
                val value = line.substring(t2 + 1)
                if (key.isEmpty() || value.isEmpty()) continue
                when (tag) {
                    "TC" -> {
                        if (key.codePointCount(0, key.length) == 1) {
                            tsChar[key.codePointAt(0)] = value
                        } else {
                            tsPhrase[key] = value
                            tsFirst.add(key.codePointAt(0))
                        }
                    }
                    "TP" -> {
                        val cpLen = key.codePointCount(0, key.length)
                        if (cpLen >= 2) {
                            tsPhrase[key] = value
                            tsFirst.add(key.codePointAt(0))
                            if (cpLen > tsMax) tsMax = cpLen
                        }
                    }
                    "SC" -> {
                        if (key.codePointCount(0, key.length) == 1) {
                            stChar[key.codePointAt(0)] = value
                        } else {
                            stPhrase[key] = value
                            stFirst.add(key.codePointAt(0))
                        }
                    }
                    "SP" -> {
                        val cpLen = key.codePointCount(0, key.length)
                        if (cpLen >= 2) {
                            stPhrase[key] = value
                            stFirst.add(key.codePointAt(0))
                            if (cpLen > stMax) stMax = cpLen
                        }
                    }
                }
            }
        }

        return Tables(
            tsChar = tsChar,
            tsPhrase = tsPhrase,
            tsPhraseFirstCp = tsFirst,
            tsMaxPhraseCp = tsMax,
            stChar = stChar,
            stPhrase = stPhrase,
            stPhraseFirstCp = stFirst,
            stMaxPhraseCp = stMax
        )
    }

    fun toSimplified(text: String): String {
        val tables = ensureTablesReady() ?: return text
        return tables.convert(text, toTraditional = false)
    }

    fun toTraditional(text: String): String {
        val tables = ensureTablesReady() ?: return text
        return tables.convert(text, toTraditional = true)
    }

    fun normalizeText(text: String, traditionalMode: Boolean): String =
        if (traditionalMode) toTraditional(text) else toSimplified(text)

    /**
     * Centralized candidate output normalizer:
     * - Leaves English (`en_*`, `mixed_en`), raw preedit fallbacks, user literal shortcuts,
     *   calculator/tool outputs, and single-codepoint Unihan/stroke/chaizi glyph lookups (in
     *   Simplified mode) untouched.
     * - Deterministically normalizes all neural LLM (`qwen_daemon`, `llm_next`, `cloud_assoc`),
     *   phrase/DAG, lexicon, T9, Wubi, and next-word Chinese candidates into the active target script!
     */
    fun shouldNormalizeCandidate(cand: RichCandidate, traditionalMode: Boolean): Boolean {
        val src = cand.source
        if (
            src.startsWith("en_") ||
            src == "mixed_en" ||
            src == "raw_fallback" ||
            src == "user_shortcut" ||
            src == "user_shortcut_prefix" ||
            src == "smart_v" ||
            src == "rime_tool"
        ) {
            return false
        }
        if (!traditionalMode) {
            // Preserve intentional single-glyph Unihan / 41448 / stroke / chaizi character picking in Simplified mode
            val isSingleGlyphLookup = (
                src == "single_char" ||
                    src == "single_chars" ||
                    src == "stroke" ||
                    src == "chaizi" ||
                    src == "smart_u"
                ) && cand.text.codePointCount(0, cand.text.length) == 1
            if (isSingleGlyphLookup) return false
        }
        return true
    }

    fun normalizeCandidate(cand: RichCandidate, traditionalMode: Boolean): RichCandidate {
        if (!shouldNormalizeCandidate(cand, traditionalMode)) return cand
        val normText = normalizeText(cand.text, traditionalMode)
        val commitText = cand.action?.commitText
        val normCommit = if (!commitText.isNullOrEmpty()) {
            normalizeText(commitText, traditionalMode)
        } else {
            commitText
        }
        if (normText === cand.text && normCommit === commitText) return cand
        if (normText == cand.text && normCommit == commitText) return cand
        return cand.copy(
            text = normText,
            action = if (cand.action != null && normCommit != null && normCommit != commitText) {
                cand.action.copy(commitText = normCommit)
            } else {
                cand.action
            }
        )
    }
}
