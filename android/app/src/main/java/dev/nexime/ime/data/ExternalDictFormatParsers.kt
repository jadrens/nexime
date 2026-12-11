package dev.nexime.ime

import android.content.Context

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.min

// =========================================================================
// Format 1: Cell Lexicon `.scel` Binary Parser
// =========================================================================

internal fun ExternalDictImporter.hasScelMagic(bytes: ByteArray): Boolean {
    if (bytes.size < 8) return false
    return bytes[0] == 0x40.toByte() &&
        bytes[1] == 0x15.toByte() &&
        bytes[2] == 0x00.toByte() &&
        bytes[3] == 0x00.toByte() &&
        (bytes[4] == 0x44.toByte() || bytes[4] == 0x45.toByte()) &&
        bytes[5] == 0x43.toByte() &&
        bytes[6] == 0x53.toByte() &&
        bytes[7] == 0x01.toByte()
}

private fun ExternalDictImporter.readUint16LE(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || bytes.size - offset < 2) return -1
    val lo = bytes[offset].toInt() and 0xFF
    val hi = bytes[offset + 1].toInt() and 0xFF
    return lo or (hi shl 8)
}

private fun ExternalDictImporter.isDelTblFooter(bytes: ByteArray, pos: Int, end: Int): Boolean {
    // 12-byte UTF-16LE `DELTBL`: 44 00 45 00 4C 00 54 00 42 00 4C 00
    if (
        end - pos >= 12 &&
        bytes[pos] == 0x44.toByte() && bytes[pos + 1] == 0x00.toByte() &&
        bytes[pos + 2] == 0x45.toByte() && bytes[pos + 3] == 0x00.toByte() &&
        bytes[pos + 4] == 0x4C.toByte() && bytes[pos + 5] == 0x00.toByte() &&
        bytes[pos + 6] == 0x54.toByte() && bytes[pos + 7] == 0x00.toByte() &&
        bytes[pos + 8] == 0x42.toByte() && bytes[pos + 9] == 0x00.toByte() &&
        bytes[pos + 10] == 0x4C.toByte() && bytes[pos + 11] == 0x00.toByte()
    ) {
        return true
    }
    // 6-byte ASCII `DELTBL`
    if (
        end - pos >= 6 &&
        bytes[pos] == 'D'.code.toByte() &&
        bytes[pos + 1] == 'E'.code.toByte() &&
        bytes[pos + 2] == 'L'.code.toByte() &&
        bytes[pos + 3] == 'T'.code.toByte() &&
        bytes[pos + 4] == 'B'.code.toByte() &&
        bytes[pos + 5] == 'L'.code.toByte()
    ) {
        return true
    }
    return false
}

private fun ExternalDictImporter.extractScelTitleOrNull(bytes: ByteArray): String? {
    val start = 0x130
    val end = min(0x338, bytes.size)
    if (end - start <= 2) return null
    var len = 0
    while (end - start - len >= 2) {
        if (bytes[start + len] == 0.toByte() && bytes[start + len + 1] == 0.toByte()) {
            break
        }
        len += 2
    }
    if (len <= 0) return null
    val raw = runCatching {
        String(bytes, start, len, Charsets.UTF_16LE).trim('\u0000').trim()
    }.getOrNull() ?: return null
    return sanitizeImportedWord(raw).takeIf { it.isNotEmpty() }
}

internal fun ExternalDictImporter.importScelBytes(
    context: Context,
    bytes: ByteArray,
    fallbackSource: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)?,
    persist: (List<ExternalDictImporter.ParsedWordEntry>, String, String) -> DictImportSummary
): DictImportSummary {
    if (!hasScelMagic(bytes)) {
        return DictImportSummary(
            ok = false,
            importedCount = 0,
            formatName = context.getString(R.string.service_scel_dictionary),
            sourceName = fallbackSource,
            message = context.getString(R.string.service_scel_bad_header)
        )
    }

    // `.scel` header flag `0x45` starts the Chinese word table at `0x26C4` (`0x44` at `0x2628`).
    val wordTableOffset = if (bytes[4] == 0x45.toByte()) 0x26C4 else 0x2628
    if (bytes.size < wordTableOffset || bytes.size <= 0x1544) {
        return DictImportSummary(
            ok = false,
            importedCount = 0,
            formatName = context.getString(R.string.service_scel_dictionary),
            sourceName = fallbackSource,
            message = context.getString(R.string.service_scel_truncated)
        )
    }

    val sourceName = extractScelTitleOrNull(bytes) ?: fallbackSource

    // 1. Parse Pinyin index table at `0x1540` (4-byte header `9D 01 00 00` + entries)
    val pyTable = HashMap<Int, String>(512)
    var pos = 0x1544
    while (wordTableOffset - pos >= 4) {
        val pyIdx = readUint16LE(bytes, pos)
        val pyByteLen = readUint16LE(bytes, pos + 2)
        pos += 4
        if (
            pyIdx < 0 ||
            pyByteLen <= 0 ||
            pyByteLen > 64 ||
            pyByteLen % 2 != 0 ||
            wordTableOffset - pos < pyByteLen
        ) {
            break
        }
        val syl = runCatching {
            String(bytes, pos, pyByteLen, Charsets.UTF_16LE)
        }.getOrDefault("")
        val cleanSyl = normalizePinyinCode(syl)
        if (cleanSyl.isNotEmpty()) {
            pyTable[pyIdx] = cleanSyl
        }
        pos += pyByteLen
    }

    // 2. Parse UTF-16LE word records starting at `wordTableOffset`
    val entries = ArrayList<ExternalDictImporter.ParsedWordEntry>()
    pos = wordTableOffset
    val end = bytes.size

    while (end - pos >= 4 && (onRecord != null || entries.size < MAX_PARSED_ENTRIES)) {
        if (isDelTblFooter(bytes, pos, end)) {
            break
        }

        val samePyCount = readUint16LE(bytes, pos)
        val pyIdxByteLen = readUint16LE(bytes, pos + 2)
        pos += 4

        if (
            samePyCount <= 0 ||
            samePyCount > 4096 ||
            pyIdxByteLen <= 0 ||
            pyIdxByteLen > 256 ||
            pyIdxByteLen % 2 != 0 ||
            end - pos < pyIdxByteLen
        ) {
            break
        }

        val pySb = StringBuilder()
        val sylCount = pyIdxByteLen / 2
        var allSylsResolved = sylCount > 0
        for (i in 0 until sylCount) {
            val idx = readUint16LE(bytes, pos + i * 2)
            val mappedSyl = pyTable[idx]
            if (mappedSyl.isNullOrEmpty()) {
                allSylsResolved = false
            } else {
                pySb.append(mappedSyl)
            }
        }
        pos += pyIdxByteLen
        val groupPinyin = if (allSylsResolved) pySb.toString() else ""

        var malformedRecord = false
        for (w in 0 until samePyCount) {
            onRecord?.invoke()
            if (end - pos < 2) {
                malformedRecord = true
                break
            }
            val wordByteLen = readUint16LE(bytes, pos)
            pos += 2
            if (wordByteLen <= 0 || wordByteLen > 512 || wordByteLen % 2 != 0 || end - pos < wordByteLen) {
                malformedRecord = true
                break
            }
            val rawWord = runCatching {
                String(bytes, pos, wordByteLen, Charsets.UTF_16LE).trim('\u0000').trim()
            }.getOrDefault("")
            pos += wordByteLen

            if (end - pos < 2) {
                malformedRecord = true
                break
            }
            val extByteLen = readUint16LE(bytes, pos)
            pos += 2
            if (extByteLen < 0 || extByteLen > 1024 || end - pos < extByteLen) {
                malformedRecord = true
                break
            }
            val freq = if (extByteLen >= 2) readUint16LE(bytes, pos).coerceAtLeast(10) else 100
            pos += extByteLen

            val word = sanitizeImportedWord(rawWord)
            if (word.isNotEmpty() && entries.size < MAX_PARSED_ENTRIES) {
                val code = groupPinyin.ifEmpty { romanizer.romanizeWord(word) }
                if (code.isNotEmpty()) {
                    entries.add(
                        ExternalDictImporter.ParsedWordEntry(
                            kind = "pinyin",
                            code = code,
                            word = word,
                            weight = freq.toLong()
                        )
                    )
                }
            }
        }
        if (malformedRecord) break
    }

    return persist(entries, context.getString(R.string.service_scel_dictionary), sourceName)
}

// =========================================================================
// Format 2: Personal Dictionary `.zip` & `dictionary.txt`
// =========================================================================

internal fun ExternalDictImporter.hasZipMagic(bytes: ByteArray): Boolean {
    return bytes.size >= 4 &&
        bytes[0] == 0x50.toByte() &&
        bytes[1] == 0x4B.toByte() &&
        bytes[2] == 0x03.toByte() &&
        bytes[3] == 0x04.toByte()
}

internal fun ExternalDictImporter.importZipBytes(
    context: Context,
    bytes: ByteArray,
    sourceName: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)?,
    persist: (List<ExternalDictImporter.ParsedWordEntry>, String, String) -> DictImportSummary
): DictImportSummary {
    val allEntries = ArrayList<ExternalDictImporter.ParsedWordEntry>()
    var limitExceededMessage: String? = null
    var hasGboardDictionary = false

    val zipOk = runCatching {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entryCount = 0
            var totalUncompressedBytes = 0L

            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    // Break directly without calling `closeEntry()` so remaining stream is never inflated.
                    limitExceededMessage = context.getString(R.string.service_zip_too_many_entries, MAX_ZIP_ENTRIES)
                    break
                }
                val declaredSize = entry.size
                if (
                    declaredSize > MAX_ZIP_ENTRY_BYTES ||
                    (declaredSize > 0 && totalUncompressedBytes + declaredSize > MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES)
                ) {
                    limitExceededMessage = context.getString(R.string.service_zip_size_limit)
                    break
                }

                val remainingBudget = (MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES - totalUncompressedBytes)
                    .coerceAtMost(MAX_ZIP_ENTRY_BYTES.toLong())
                    .toInt()
                if (remainingBudget <= 0) {
                    limitExceededMessage = context.getString(R.string.service_zip_total_limit)
                    break
                }

                val entryName = entry.name.lowercase(Locale.ROOT)
                val isSupportedTextEntry = entryName.endsWith(".txt") ||
                    entryName.endsWith(".yaml") ||
                    entryName.endsWith(".yml") ||
                    entryName.endsWith(".tsv")

                if (!isSupportedTextEntry) {
                    val skipCap = min(remainingBudget, 4 * 1024 * 1024)
                    val drained = drainBoundedBytes(zis, skipCap)
                    if (drained < 0) {
                        limitExceededMessage = context.getString(R.string.service_zip_large_non_dictionary)
                        break
                    }
                    totalUncompressedBytes += drained
                    zis.closeEntry()
                    continue
                }

                val readRes = readStreamWithCap(zis, remainingBudget)
                if (readRes.exceededLimit) {
                    limitExceededMessage = context.getString(R.string.service_zip_size_limit)
                    break
                }

                val entryBytes = readRes.bytes
                totalUncompressedBytes += entryBytes.size
                zis.closeEntry()

                if (entryBytes.isNotEmpty() && (onRecord != null || allEntries.size < MAX_PARSED_ENTRIES)) {
                    val (text, _) = decodeTextAutoCharset(entryBytes)
                    if (text.isNotBlank()) {
                        val trimmedStart = text.trimStart()
                        val isGboard = trimmedStart.startsWith("# Gboard Dictionary", ignoreCase = true)
                        hasGboardDictionary = hasGboardDictionary || isGboard
                        val parsed = when {
                            entryName.endsWith(".yaml") ||
                                entryName.endsWith(".yml") ||
                                looksLikeRimeYaml(trimmedStart) ->
                                parseRimeDictYaml(text, sourceName, romanizer, onRecord).second
                            looksLikeAospDictionary(text) ->
                                parseAospDictionary(text, romanizer, onRecord)
                            looksLikeRimeUserDb(text) ->
                                parseRimeUserDb(text, romanizer, onRecord)
                            isGboard ||
                                looksLikeHeaderlessPersonalDict(entryName, text) ->
                                parsePersonalDictTsvText(text, romanizer, onRecord)
                            else ->
                                parsePlainOrImeTxt(text, romanizer, onRecord)
                        }
                        val spaceLeft = MAX_PARSED_ENTRIES - allEntries.size
                        if (spaceLeft > 0) {
                            if (parsed.size <= spaceLeft) {
                                allEntries.addAll(parsed)
                            } else {
                                allEntries.addAll(parsed.subList(0, spaceLeft))
                            }
                        }
                    }
                }
            }
        }
        true
    }.getOrDefault(false)

    if (limitExceededMessage != null) {
        return DictImportSummary(
            ok = false,
            importedCount = 0,
            formatName = context.getString(R.string.service_dict_zip_archive),
            sourceName = sourceName,
            message = limitExceededMessage!!
        )
    }

    if (!zipOk && allEntries.isEmpty()) {
        return DictImportSummary(
            ok = false,
            importedCount = 0,
            formatName = context.getString(R.string.service_dict_personal_zip),
            sourceName = sourceName,
            message = context.getString(R.string.service_zip_extraction_failed)
        )
    }

    return persist(allEntries, if (hasGboardDictionary) context.getString(R.string.service_dict_gboard_zip) else context.getString(R.string.service_dict_personal_zip), sourceName)
}

internal fun ExternalDictImporter.looksLikeHeaderlessPersonalDict(fileName: String, text: String): Boolean =
    fileName.substringAfterLast('/') == "dictionary.txt" && text.lineSequence().take(32).any { line ->
        val fields = line.split('\t')
        fields.size in 2..3 && fields.none { isNumericWeightToken(it) }
    }

internal fun ExternalDictImporter.parsePersonalDictTsvText(
    text: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)? = null
): List<ExternalDictImporter.ParsedWordEntry> {
    val entries = ArrayList<ExternalDictImporter.ParsedWordEntry>()
    val hasPersonalDictHeader = text.lineSequence()
        .take(5)
        .any { it.trim().startsWith("# Gboard Dictionary", ignoreCase = true) }

    for (rawLine in text.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        onRecord?.invoke()
        if (entries.size >= MAX_PARSED_ENTRIES) {
            if (onRecord == null) break
            continue
        }

        val cols = rawLine.trimEnd('\r', '\n').split('\t')
        var shortcut = ""
        var rawWord = ""

        if (cols.size >= 2) {
            val c0 = cols[0].trim()
            val c1 = cols[1].trim()
            when {
                hasPersonalDictHeader -> {
                    shortcut = c0
                    rawWord = c1
                }
                c0.isEmpty() && c1.isNotEmpty() -> {
                    rawWord = c1
                    shortcut = ""
                }
                c1.isEmpty() && c0.isNotEmpty() -> {
                    rawWord = c0
                    shortcut = ""
                }
                containsCjk(c1) && !containsCjk(c0) -> {
                    shortcut = c0
                    rawWord = c1
                }
                containsCjk(c0) && !containsCjk(c1) -> {
                    rawWord = c0
                    shortcut = c1
                }
                c1.contains(' ') && !c0.contains(' ') -> {
                    shortcut = c0
                    rawWord = c1
                }
                c0.contains(' ') && !c1.contains(' ') -> {
                    rawWord = c0
                    shortcut = c1
                }
                cols.size >= 3 -> {
                    shortcut = c0
                    rawWord = c1
                }
                else -> {
                    rawWord = c0
                    shortcut = c1
                }
            }
        } else {
            rawWord = trimmed
        }

        val word = sanitizeImportedWord(rawWord)
        if (word.isEmpty()) continue

        if (isAsciiLettersWord(word) || (!containsCjk(word) && word.any { it.isLetter() })) {
            val code = shortcut.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                .ifEmpty { word.lowercase(Locale.ROOT).filter { it in 'a'..'z' } }
            if (code.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry("en", code, word, 500L, shortcut))
            }
        } else {
            val code = normalizePinyinCode(shortcut).ifEmpty { romanizer.romanizeWord(word) }
            if (code.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry("pinyin", code, word, 500L, shortcut))
            } else if (shortcut.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry("shortcut", "", word, 500L, shortcut))
            }
        }
    }
    return entries
}

// =========================================================================
// Format 3: Rime `.dict.yaml` / `.yaml` Parser
// =========================================================================

internal fun ExternalDictImporter.looksLikeRimeYaml(trimmedStart: String): Boolean {
    if (!trimmedStart.startsWith("---") && !trimmedStart.startsWith("# Rime", ignoreCase = true)) {
        return false
    }
    val head = trimmedStart.take(2048)
    return head.contains("\n...\n") || head.contains("\r\n...\r\n") || head.contains("\nname:")
}

internal fun ExternalDictImporter.parseRimeDictYaml(
    text: String,
    fallbackSource: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)? = null
): Pair<String, List<ExternalDictImporter.ParsedWordEntry>> {
    val lines = text.lines()
    val headerEndIdx = lines.indexOfFirst { it.trim() == "..." }
    var dictName = ""
    val columns = ArrayList<String>()

    if (headerEndIdx >= 0) {
        var inColumnsBlock = false
        for (i in 0 until headerEndIdx) {
            val raw = lines[i].substringBefore('#').trim()
            if (raw.isEmpty() || raw == "---") continue
            if (raw.startsWith("name:")) {
                dictName = raw.removePrefix("name:").trim().trim('"', '\'')
                inColumnsBlock = false
            } else if (raw.startsWith("columns:")) {
                val rest = raw.removePrefix("columns:").trim()
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    rest.removeSurrounding("[", "]")
                        .split(',')
                        .map { it.trim().trim('"', '\'').lowercase(Locale.ROOT) }
                        .filter { it.isNotEmpty() }
                        .let { columns.addAll(it) }
                    inColumnsBlock = false
                } else {
                    inColumnsBlock = true
                }
            } else if (inColumnsBlock && raw.startsWith("-")) {
                val colName = raw.removePrefix("-").trim().trim('"', '\'').lowercase(Locale.ROOT)
                if (colName.isNotEmpty()) columns.add(colName)
            } else if (raw.contains(":")) {
                inColumnsBlock = false
            }
        }
    }

    val effectiveColumns = if (columns.isNotEmpty()) columns else listOf("text", "code", "weight")
    val textColIdx = effectiveColumns.indexOf("text").let { if (it >= 0) it else 0 }
    val codeColIdx = effectiveColumns.indexOf("code")
    val weightColIdx = effectiveColumns.indexOf("weight")

    val lowerName = dictName.lowercase(Locale.ROOT)
    val forceWubiByHeader = lowerName.contains("wubi") ||
        lowerName == "wb" ||
        lowerName.startsWith("wb_") ||
        lowerName.endsWith("_wb") ||
        lowerName.contains("86")
    val forcePinyinByHeader = lowerName.contains("pinyin") ||
        lowerName.contains("luna") ||
        lowerName.contains("ice") ||
        lowerName.contains("clover")

    val entries = ArrayList<ExternalDictImporter.ParsedWordEntry>()
    val startLine = if (headerEndIdx >= 0) headerEndIdx + 1 else 0

    for (i in startLine until lines.size) {
        val line = lines[i].trimEnd('\r', '\n')
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed == "---" || trimmed == "...") continue
        if (headerEndIdx < 0 && !line.contains('\t') && trimmed.contains(":")) continue
        onRecord?.invoke()
        if (entries.size >= MAX_PARSED_ENTRIES) {
            if (onRecord == null) break
            continue
        }

        val cols = line.split('\t')
        val word = sanitizeImportedWord(cols.getOrNull(textColIdx)?.trim().orEmpty())
        if (word.isEmpty()) continue

        var rawCode = if (codeColIdx != textColIdx) cols.getOrNull(codeColIdx)?.trim().orEmpty() else ""
        var rawWeight = if (weightColIdx >= 0) cols.getOrNull(weightColIdx)?.trim().orEmpty() else ""

        // Handle 2-column `word\tweight` lines when `code` was omitted in Rime dict
        if (rawCode.isNotEmpty() && rawWeight.isEmpty() && isNumericWeightToken(rawCode)) {
            rawWeight = rawCode
            rawCode = ""
        }
        if (rawWeight.isEmpty() && cols.size >= 3 && weightColIdx < 0) {
            val third = cols.getOrNull(2)?.trim().orEmpty()
            if (isNumericWeightToken(third)) rawWeight = third
        }

        val weight = parseWeightValue(rawWeight, defaultWeight = 150L)

        if (isAsciiLettersWord(word) || (!containsCjk(word) && word.any { it.isLetter() })) {
            val enCode = (if (rawCode.isNotEmpty()) rawCode else word)
                .lowercase(Locale.ROOT)
                .filter { it in 'a'..'z' }
            if (enCode.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry(kind = "en", code = enCode, word = word, weight = weight))
            }
            continue
        }

        if (rawCode.isEmpty()) {
            val autoPy = romanizer.romanizeWord(word)
            if (autoPy.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry(kind = "pinyin", code = autoPy, word = word, weight = weight))
            }
            continue
        }

        val hasSylSeparators = rawCode.contains(' ') || rawCode.contains('\'')
        val hasExplicitUmlaut = rawCode.contains("u:", ignoreCase = true) ||
            rawCode.contains('ü', ignoreCase = true)
        // Extract pure ASCII letters BEFORE `lue -> lve` / `nue -> nve` normalization so Wubi 86
        // codes containing `lue` or `nue` (e.g. `blue` 阵前, `luer` 甲状腺, `cnue` 马前) stay intact.
        val rawAlpha = rawCode.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        val pinyinNormalized = normalizePinyinCode(rawCode)
        if (rawAlpha.isEmpty() && pinyinNormalized.isEmpty()) continue

        val kind = when {
            forceWubiByHeader -> "wubi"
            forcePinyinByHeader || hasSylSeparators || hasExplicitUmlaut -> "pinyin"
            rawAlpha.length in 1..4 && !isLikelyPinyin(word, pinyinNormalized) -> "wubi"
            else -> "pinyin"
        }
        val finalCode = if (kind == "wubi") rawAlpha else pinyinNormalized
        if (finalCode.isEmpty()) continue
        entries.add(ExternalDictImporter.ParsedWordEntry(kind = kind, code = finalCode, word = word, weight = weight))
    }

    val resolvedSource = sanitizeImportedWord(dictName).ifEmpty { fallbackSource }
    return resolvedSource to entries
}

// =========================================================================
// Format 4: Plain & Annotated `.txt` Word List Parser + Auto-Charset
// =========================================================================

private fun ExternalDictImporter.hasKnownBinaryMagic(bytes: ByteArray): Boolean {
    if (bytes.size >= 16) {
        val sqliteHeader = "SQLite format 3\u0000"
        var isSqlite = true
        for (i in 0 until 16) {
            if (bytes[i] != sqliteHeader[i].code.toByte()) {
                isSqlite = false
                break
            }
        }
        if (isSqlite) return true
    }
    if (bytes.size >= 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // GGUF (`47 47 55 46`), PDF (`%PDF`), ELF (`7F 45 4C 46`), PNG (`89 50 4E 47`), DEX (`dex\n`), RAR (`Rar!`), 7z
        if (b0 == 0x47 && b1 == 0x47 && b2 == 0x55 && b3 == 0x46) return true
        if (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) return true
        if (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) return true
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        if (b0 == 0x64 && b1 == 0x65 && b2 == 0x78 && b3 == 0x0A) return true
        if (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) return true
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        if (b0 == 0x37 && b1 == 0x7A && b2 == 0xBC && b3 == 0xAF) return true
    }
    if (bytes.size >= 3) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        // JPEG (`FF D8 FF`)
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
    }
    if (bytes.size >= 2) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // GZIP (`1F 8B`)
        if (b0 == 0x1F && b1 == 0x8B) return true
    }
    return false
}

private fun ExternalDictImporter.decodeStrictOrNull(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? {
    return runCatching {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val str = decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        if (str.indexOf('\u0000') >= 0 || str.indexOf('\uFFFD') >= 0) {
            null
        } else {
            str
        }
    }.getOrNull()
}

private fun ExternalDictImporter.isPlausibleDecodedText(text: String): Boolean {
    if (text.isEmpty()) return false
    var illegalControlCount = 0
    val sampleLen = min(text.length, 4096)
    for (i in 0 until sampleLen) {
        val ch = text[i]
        if (ch == '\u0000' || ch == '\uFFFD') return false
        if (ch.isISOControl() && ch != '\r' && ch != '\n' && ch != '\t') {
            illegalControlCount++
        }
    }
    return illegalControlCount * 50 <= sampleLen
}

internal fun ExternalDictImporter.decodeTextAutoCharset(bytes: ByteArray): Pair<String, String> {
    if (bytes.isEmpty() || hasKnownBinaryMagic(bytes)) {
        return "" to "Binary"
    }

    // 1. UTF-32LE (`FF FE 00 00`) & UTF-32BE (`00 00 FE FF`) BOMs MUST precede 2-byte UTF-16 BOM checks!
    if (
        bytes.size >= 4 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xFE.toByte() &&
        bytes[2] == 0x00.toByte() &&
        bytes[3] == 0x00.toByte()
    ) {
        if ((bytes.size - 4) % 4 != 0) return "" to "Binary"
        val utf32Le = runCatching { Charset.forName("UTF-32LE") }.getOrNull() ?: return "" to "Binary"
        val decoded = decodeStrictOrNull(bytes, 4, bytes.size - 4, utf32Le)
        return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-32LE" else "" to "Binary"
    }
    if (
        bytes.size >= 4 &&
        bytes[0] == 0x00.toByte() &&
        bytes[1] == 0x00.toByte() &&
        bytes[2] == 0xFE.toByte() &&
        bytes[3] == 0xFF.toByte()
    ) {
        if ((bytes.size - 4) % 4 != 0) return "" to "Binary"
        val utf32Be = runCatching { Charset.forName("UTF-32BE") }.getOrNull() ?: return "" to "Binary"
        val decoded = decodeStrictOrNull(bytes, 4, bytes.size - 4, utf32Be)
        return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-32BE" else "" to "Binary"
    }

    // 2. UTF-8 BOM (`EF BB BF`)
    if (
        bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) {
        val decoded = decodeStrictOrNull(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-8" else "" to "Binary"
    }

    // 3. UTF-16LE BOM (`FF FE`)
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        if ((bytes.size - 2) % 2 != 0) return "" to "Binary"
        val decoded = decodeStrictOrNull(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-16LE" else "" to "Binary"
    }

    // 4. UTF-16BE BOM (`FE FF`)
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        if ((bytes.size - 2) % 2 != 0) return "" to "Binary"
        val decoded = decodeStrictOrNull(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        return if (decoded != null && isPlausibleDecodedText(decoded)) decoded to "UTF-16BE" else "" to "Binary"
    }

    // 5. BOM-less UTF-16LE / UTF-16BE detection supporting pure-CJK word lists (including chars
    // with `0x00` low byte like `一` `U+4E00` = `00 4E`, `开` `U+5F00`, `言` `U+8A00`).
    if (bytes.size >= 4 && bytes.size % 2 == 0) {
        val samplePairs = min(bytes.size / 2, 1024)
        var evenZeros = 0
        var oddZeros = 0
        var doubleZeros = 0
        var leNewlinesOrTabs = 0
        var beNewlinesOrTabs = 0

        for (i in 0 until samplePairs) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt() and 0xFF
            if (lo == 0 && hi == 0) {
                doubleZeros++
                break
            }
            if (lo == 0) evenZeros++
            if (hi == 0) oddZeros++
            if (hi == 0 && (lo == 0x0A || lo == 0x0D || lo == 0x09)) {
                leNewlinesOrTabs++
            }
            if (lo == 0 && (hi == 0x0A || hi == 0x0D || hi == 0x09)) {
                beNewlinesOrTabs++
            }
        }

        if (doubleZeros == 0) {
            val looksUtf16Le = (oddZeros >= 2 && oddZeros >= evenZeros * 4) ||
                (leNewlinesOrTabs >= 1 && beNewlinesOrTabs == 0 && oddZeros >= evenZeros)
            if (looksUtf16Le) {
                val decoded = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_16LE)
                if (decoded != null && isPlausibleDecodedText(decoded)) {
                    return decoded to "UTF-16LE"
                }
            }

            val looksUtf16Be = (evenZeros >= 2 && evenZeros >= oddZeros * 4) ||
                (beNewlinesOrTabs >= 1 && leNewlinesOrTabs == 0 && evenZeros >= oddZeros)
            if (looksUtf16Be) {
                val decoded = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_16BE)
                if (decoded != null && isPlausibleDecodedText(decoded)) {
                    return decoded to "UTF-16BE"
                }
            }
        }
    }

    // 6. Reject raw NUL bytes (`0x00`) before attempting UTF-8 / GB18030 text decoding so
    // arbitrary binary files are never decoded into GB18030 mojibake.
    for (b in bytes) {
        if (b == 0.toByte()) {
            return "" to "Binary"
        }
    }

    // 7. Strict UTF-8 validation; fallback to strict GB18030 (superset of GBK / GB2312)
    val strictUtf8 = decodeStrictOrNull(bytes, 0, bytes.size, Charsets.UTF_8)
    if (strictUtf8 != null && isPlausibleDecodedText(strictUtf8)) {
        return strictUtf8 to "UTF-8"
    }

    val gbCharset = runCatching { Charset.forName("GB18030") }
        .recoverCatching { Charset.forName("GBK") }
        .getOrNull() ?: return "" to "Binary"
    val strictGb = decodeStrictOrNull(bytes, 0, bytes.size, gbCharset)
    if (strictGb != null && isPlausibleDecodedText(strictGb)) {
        return strictGb to gbCharset.name()
    }

    return "" to "Binary"
}

private val EXTERNAL_DICT_PAREN_PINYIN_REGEX = Regex("^([^\\s()]+)\\(([a-zA-Z'|:üÜ\\s0-9]+)\\)(?:\\s+(\\d+))?$")
private val TEXT_WORD_SEPARATOR = Regex("[\\s,;，；]+")
private val AOSP_WORD_FIELD = Regex("[,;](?=(?:f|frequency|locale|shortcut|not_a_word|possibly_offensive)=)")
private val AOSP_WORD_START = Regex("^word=.+[,;](?:f|frequency|locale|shortcut)=")
private val RIME_COMMIT_COUNT = Regex("(?:^|\\s)c=(-?\\d+)(?:\\s|$)")

internal fun ExternalDictImporter.looksLikeAospDictionary(text: String): Boolean =
    text.lineSequence().take(32).any { AOSP_WORD_START.containsMatchIn(it.trim()) }

internal fun ExternalDictImporter.parseAospDictionary(
    text: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)?
): List<ExternalDictImporter.ParsedWordEntry> = buildList {
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (!line.startsWith("word=")) continue
        onRecord?.invoke()
        if (size >= MAX_PARSED_ENTRIES) continue
        val fields = line.split(AOSP_WORD_FIELD)
        val word = sanitizeImportedWord(fields[0].removePrefix("word="))
        if (word.isEmpty()) continue
        val attributes = fields.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
        if (attributes["not_a_word"] == "true") continue
        val shortcut = attributes["shortcut"].orEmpty()
        val weight = parseWeightValue((attributes["f"] ?: attributes["frequency"]).orEmpty(), 150L)
        val entry = classifySingleWord(word, weight, romanizer)
        if (entry != null) {
            add(entry.copy(shortcut = shortcut))
        } else if (shortcut.isNotBlank()) {
            add(ExternalDictImporter.ParsedWordEntry("shortcut", "", word, weight, shortcut))
        }
    }
}

internal fun ExternalDictImporter.looksLikeRimeUserDb(text: String): Boolean =
    text.lineSequence().take(16).any {
        it.startsWith("# Rime user dictionary", ignoreCase = true) ||
            it.startsWith("#@/db_type") && it.substringAfter("#@/db_type").trim() == "userdb"
    }

internal fun ExternalDictImporter.parseRimeUserDb(
    text: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)?
): List<ExternalDictImporter.ParsedWordEntry> = buildList {
    for (raw in text.lineSequence()) {
        if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
        onRecord?.invoke()
        if (size >= MAX_PARSED_ENTRIES) continue
        val cols = raw.split('\t', limit = 3)
        if (cols.size != 3) continue
        val hits = RIME_COMMIT_COUNT.find(cols[2])?.groupValues?.get(1)?.toLongOrNull() ?: continue
        if (hits <= 0L) continue
        buildCodeAndCjkEntry(cols[1], cols[0], hits, romanizer)?.let(::add)
    }
}

internal fun ExternalDictImporter.parsePlainOrImeTxt(
    text: String,
    romanizer: ExternalDictImporter.CharPinyinRomanizer,
    onRecord: (() -> Unit)? = null
): List<ExternalDictImporter.ParsedWordEntry> {
    val entries = ArrayList<ExternalDictImporter.ParsedWordEntry>()

    for (rawLine in text.lineSequence()) {
        val trimmed = rawLine.trim().trimStart('\uFEFF')
        if (
            trimmed.isEmpty() ||
            trimmed.startsWith("#") ||
            trimmed.startsWith(";") ||
            trimmed.startsWith("//")
        ) {
            continue
        }
        onRecord?.invoke()
        if (entries.size >= MAX_PARSED_ENTRIES) {
            if (onRecord == null) break
            continue
        }

        // Handle parenthesized Pinyin `你好(ni|hao)` style lines
        EXTERNAL_DICT_PAREN_PINYIN_REGEX.matchEntire(trimmed)?.let { m ->
            val word = sanitizeImportedWord(m.groupValues[1])
            val py = normalizePinyinCode(m.groupValues[2])
            val wt = parseWeightValue(m.groupValues[3], 150L)
            if (word.isNotEmpty() && py.isNotEmpty()) {
                entries.add(ExternalDictImporter.ParsedWordEntry(kind = "pinyin", code = py, word = word, weight = wt))
                continue
            }
        }

        // Tab-separated lines (`ni'hao\t你好`, `你好\tni hao\t100`, `wqvb\t你好`, `香风智乃\t200`)
        if (trimmed.contains('\t')) {
            val cols = trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            parseTabColumns(cols, romanizer)?.let { entries.add(it) }
            continue
        }

        // Whitespace-separated or single-word lines (`'ni'hao 你好`, `你好 ni hao 100`, `wqvb 你好`, `香风智乃`)
        val tokens = trimmed.split(TEXT_WORD_SEPARATOR).filter { it.isNotEmpty() }
        parseSpaceTokens(tokens, romanizer)?.let { entries.add(it) }
    }

    return entries
}

private fun ExternalDictImporter.parseTabColumns(
    cols: List<String>,
    romanizer: ExternalDictImporter.CharPinyinRomanizer
): ExternalDictImporter.ParsedWordEntry? {
    if (cols.isEmpty()) return null
    if (cols.size == 1) {
        return classifySingleWord(cols[0], 150L, romanizer)
    }
    if (cols.size in 2..3 && isNumericWeightToken(cols[0]) && !isNumericWeightToken(cols[1])) {
        val weight = parseWeightValue(cols[0], 150L)
        return if (cols.size == 2) classifySingleWord(cols[1], weight, romanizer)
        else parseTabColumns(listOf(cols[1], cols[2], cols[0]), romanizer)
    }

    val c0 = cols[0]
    val c1 = cols[1]
    val weight = if (cols.size >= 3) parseWeightValue(cols[2], 150L) else 150L

    // `word\t100`
    if (cols.size == 2 && isNumericWeightToken(c1) && !isNumericWeightToken(c0)) {
        return classifySingleWord(c0, parseWeightValue(c1, 150L), romanizer)
    }
    if (cols.size == 3 && isNumericWeightToken(c1) && !isNumericWeightToken(c0) && !isNumericWeightToken(cols[2])) {
        return parseTabColumns(listOf(c0, cols[2], c1), romanizer)
    }

    // `你好\tni hao\t100` or `你好\twqvb`
    if (containsCjk(c0) && !containsCjk(c1)) {
        return buildCodeAndCjkEntry(word = c0, rawCode = c1, weight = weight, romanizer = romanizer)
    }

    // `ni'hao\t你好` or `wqvb\t你好`
    if (!containsCjk(c0) && containsCjk(c1)) {
        return buildCodeAndCjkEntry(word = c1, rawCode = c0, weight = weight, romanizer = romanizer)
    }

    // Both ASCII (`omw\tOn my way` or `hello\thello\t500`)
    if (!containsCjk(c0) && !containsCjk(c1)) {
        val codePart = c0
        val wordPart = sanitizeImportedWord(c1)
        val enCode = codePart.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (enCode.isNotEmpty() && wordPart.any { it.isLetter() }) {
            return ExternalDictImporter.ParsedWordEntry(kind = "en", code = enCode, word = wordPart, weight = weight)
        }
    }

    return null
}

private fun ExternalDictImporter.parseSpaceTokens(
    tokens: List<String>,
    romanizer: ExternalDictImporter.CharPinyinRomanizer
): ExternalDictImporter.ParsedWordEntry? {
    if (tokens.isEmpty()) return null
    if (tokens.size > 1 && isNumericWeightToken(tokens.first()) && !isNumericWeightToken(tokens.last())) {
        return parseSpaceTokens(tokens.drop(1) + tokens.first(), romanizer)
    }
    if (tokens.size == 1) {
        return classifySingleWord(tokens[0], 150L, romanizer)
    }

    var endIdx = tokens.size
    var weight = 150L
    if (endIdx >= 2 && isNumericWeightToken(tokens[endIdx - 1])) {
        weight = parseWeightValue(tokens[endIdx - 1], 150L)
        endIdx--
    }
    if (endIdx == 1) {
        return classifySingleWord(tokens[0], weight, romanizer)
    }

    val active = tokens.subList(0, endIdx)
    val first = active.first()
    val last = active.last()

    // `'ni'hao 你好` or `ni hao 你好` or `wqvb 你好`
    if (containsCjk(last) && active.dropLast(1).all { !containsCjk(it) }) {
        val rawCode = active.dropLast(1).joinToString(" ")
        return buildCodeAndCjkEntry(word = last, rawCode = rawCode, weight = weight, romanizer = romanizer)
    }

    // `你好 ni hao` or `你好 ni'hao` or `你好 wqvb`
    if (containsCjk(first) && active.drop(1).all { !containsCjk(it) }) {
        val rawCode = active.drop(1).joinToString(" ")
        return buildCodeAndCjkEntry(word = first, rawCode = rawCode, weight = weight, romanizer = romanizer)
    }

    // English `word1` or `code word`
    if (active.size == 2 && active.all { isAsciiLettersWord(it) }) {
        val enCode = first.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        val cleanWord = sanitizeImportedWord(last)
        if (enCode.isNotEmpty() && cleanWord.isNotEmpty()) {
            return ExternalDictImporter.ParsedWordEntry(kind = "en", code = enCode, word = cleanWord, weight = weight)
        }
    }

    return null
}

private fun ExternalDictImporter.classifySingleWord(
    token: String,
    weight: Long,
    romanizer: ExternalDictImporter.CharPinyinRomanizer
): ExternalDictImporter.ParsedWordEntry? {
    val cleaned = sanitizeImportedWord(token)
    if (cleaned.isEmpty()) return null
    if (isAsciiLettersWord(cleaned)) {
        val code = cleaned.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        return if (code.isNotEmpty()) {
            ExternalDictImporter.ParsedWordEntry(kind = "en", code = code, word = cleaned, weight = weight)
        } else {
            null
        }
    }
    if (containsCjk(cleaned)) {
        val py = romanizer.romanizeWord(cleaned)
        return if (py.isNotEmpty()) {
            ExternalDictImporter.ParsedWordEntry(kind = "pinyin", code = py, word = cleaned, weight = weight)
        } else {
            null
        }
    }
    return null
}

private fun ExternalDictImporter.buildCodeAndCjkEntry(
    word: String,
    rawCode: String,
    weight: Long,
    romanizer: ExternalDictImporter.CharPinyinRomanizer
): ExternalDictImporter.ParsedWordEntry? {
    val cleanWord = sanitizeImportedWord(word)
    val trimmedCode = rawCode.trim()
    if (cleanWord.isEmpty()) return null
    if (trimmedCode.isEmpty()) {
        val py = romanizer.romanizeWord(cleanWord)
        return if (py.isNotEmpty()) {
            ExternalDictImporter.ParsedWordEntry(kind = "pinyin", code = py, word = cleanWord, weight = weight)
        } else {
            null
        }
    }
    val hasSylDelim = trimmedCode.contains('\'') || trimmedCode.contains(' ') || trimmedCode.contains('|')
    val hasExplicitUmlaut = trimmedCode.contains("u:", ignoreCase = true) ||
        trimmedCode.contains('ü', ignoreCase = true)
    val rawAlpha = trimmedCode.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
    val pinyinNormalized = normalizePinyinCode(trimmedCode)
    if (rawAlpha.isEmpty() && pinyinNormalized.isEmpty()) return null

    val kind = if (
        !hasSylDelim &&
        !hasExplicitUmlaut &&
        rawAlpha.length in 1..4 &&
        !isLikelyPinyin(cleanWord, pinyinNormalized)
    ) {
        "wubi"
    } else {
        "pinyin"
    }
    val finalCode = if (kind == "wubi") rawAlpha else pinyinNormalized
    if (finalCode.isEmpty()) return null
    return ExternalDictImporter.ParsedWordEntry(kind = kind, code = finalCode, word = cleanWord, weight = weight)
}
