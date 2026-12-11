package dev.nexime.ime

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class SmartClipEntityKind {
    OTP,
    URL,
    EMAIL,
    PHONE
}

data class SmartClipEntity(
    val kind: SmartClipEntityKind,
    val value: String,
    val label: CandidateCaption
)

/**
 * Pure-JVM smart entity extractor for clipboard items: detects 2FA/OTP codes, URLs,
 * email addresses, and phone numbers while avoiding false positives on years, prices, and dates.
 */
object SmartClipEntityExtractor {
    private val ZH_OTP_KEYWORDS = listOf(
        "验证码", "校验码", "动态码", "取件码", "安全码",
        "确认码", "授权码", "登录码", "短信码", "随机码"
    )
    private val EN_OTP_KEYWORD_REGEX = Regex(
        "(?i)\\b(?:code|otp|verify|verification|passcode|pin|2fa|mfa|auth|token|one[- ]time)\\b"
    )
    private val STANDALONE_OTP_REGEX = Regex("^\\d{4,8}$")
    private val STANDALONE_SPACED_OTP_REGEX = Regex("^(\\d{3})[-\\s](\\d{3})$")
    private val OTP_CANDIDATE_REGEX = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

    private val EMAIL_REGEX = Regex(
        "(?i)(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,24})(?![A-Za-z0-9_%+-])"
    )
    private val URL_REGEX = Regex(
        "(?i)(?<![A-Za-z0-9@._%+-])((?:https?://[^\\s<>\"'\\]）】}，。；！？、]+)|(?:www\\.[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+(?:[^\\s<>\"'\\]）】}，。；！？、]*)?))"
    )
    private val CN_MOBILE_REGEX = Regex(
        "(?<!\\d)((?:\\+?86[\\s-]?)?1[3-9]\\d(?:[\\s-]?\\d{4}){2})(?!\\d)"
    )
    private val INTL_PHONE_REGEX = Regex(
        "(?<![\\dA-Za-z])(\\+\\d{1,3}[\\s-]?(?:\\(\\d{1,4}\\)[\\s-]?)?\\d[\\d\\s-]{6,13}\\d)(?!\\d)"
    )
    private val US_PAREN_PHONE_REGEX = Regex(
        "(?<!\\d)(\\(\\d{3}\\)\\s?\\d{3}[-\\s]\\d{4})(?!\\d)"
    )
    private val DATE_LIKE_REGEX = Regex("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}$")
    private val CURRENCY_PREFIX_CHARS = setOf('¥', '￥', '$', '€', '£')
    private val UNIT_FOLLOW_PREFIXES = listOf(
        "元", "块", "美元", "人民币", "分钟", "分", "秒", "小时", "天", "年", "月", "日",
        "%", "mb", "gb", "kb", "tb", "ms", "px", "kg", "km", "cm", "mm"
    )
    private val PRICE_WORD_BEFORE_REGEX = Regex("(?i)(?:rmb|usd|cny|eur|gbp|hkd|jpy)\\s*$")

    fun extract(text: String): List<SmartClipEntity> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()

        val entities = ArrayList<SmartClipEntity>(4)
        val seen = HashSet<Pair<SmartClipEntityKind, String>>()
        val reservedSpans = ArrayList<IntRange>(4)

        fun addEntity(kind: SmartClipEntityKind, value: String, label: CandidateCaption) {
            if (value.isNotEmpty() && seen.add(kind to value)) {
                entities.add(SmartClipEntity(kind = kind, value = value, label = label))
            }
        }

        // 1. Extract Emails first so their domains aren't misread as bare URLs or OTPs.
        for (m in EMAIL_REGEX.findAll(trimmed)) {
            val email = m.groupValues[1].trimEnd('.')
            if (email.isNotEmpty()) {
                reservedSpans.add(m.range)
                addEntity(SmartClipEntityKind.EMAIL, email, CandidateCaption(R.string.service_clip_email, listOf(email)))
            }
        }

        // 2. Extract URLs (trimming trailing sentence punctuation while preserving balanced parens).
        for (m in URL_REGEX.findAll(trimmed)) {
            if (overlapsAny(m.range, reservedSpans)) continue
            val cleanedUrl = trimTrailingUrlPunctuation(m.groupValues[1])
            if (cleanedUrl.isNotEmpty()) {
                reservedSpans.add(m.range.first until (m.range.first + cleanedUrl.length))
                val hostLabel = extractShortHost(cleanedUrl)
                addEntity(
                    SmartClipEntityKind.URL,
                    cleanedUrl,
                    if (hostLabel.isNotEmpty()) CandidateCaption(R.string.service_clip_url, listOf(hostLabel)) else CandidateCaption(R.string.service_clip_link)
                )
            }
        }

        // 3. Extract Phone numbers (Chinese 11-digit mobiles, international +CC numbers, US (NNN) NNN-NNNN).
        val phoneSpans = ArrayList<IntRange>(4)
        fun tryAddPhone(range: IntRange, rawMatch: String) {
            if (overlapsAny(range, reservedSpans) || overlapsAny(range, phoneSpans)) return
            val cleanPhone = rawMatch.trim()
            if (DATE_LIKE_REGEX.matches(cleanPhone)) return
            val digitsOnly = cleanPhone.filter { it.isDigit() }
            if (digitsOnly.length !in 7..15) return
            phoneSpans.add(range)
            addEntity(SmartClipEntityKind.PHONE, cleanPhone, CandidateCaption(R.string.service_clip_phone, listOf(cleanPhone)))
        }

        for (m in CN_MOBILE_REGEX.findAll(trimmed)) {
            tryAddPhone(m.range, m.groupValues[1])
        }
        for (m in INTL_PHONE_REGEX.findAll(trimmed)) {
            tryAddPhone(m.range, m.groupValues[1])
        }
        for (m in US_PAREN_PHONE_REGEX.findAll(trimmed)) {
            tryAddPhone(m.range, m.groupValues[1])
        }

        // 4. Extract OTP / 2FA code (placed at front of returned list for highest priority).
        val otpCode = extractOtpCode(trimmed, reservedSpans, phoneSpans)
        if (otpCode != null && seen.add(SmartClipEntityKind.OTP to otpCode)) {
            entities.add(0, SmartClipEntity(SmartClipEntityKind.OTP, otpCode, CandidateCaption(R.string.service_clip_otp, listOf(otpCode))))
        }

        return entities
    }

    private fun extractOtpCode(
        text: String,
        reservedSpans: List<IntRange>,
        phoneSpans: List<IntRange>
    ): String? {
        val keywordPositions = findOtpKeywordPositions(text)

        // Standalone 4-8 digit code (<= 12 chars trimmed) with no keyword
        if (keywordPositions.isEmpty()) {
            if (text.length > 12) return null
            val direct = STANDALONE_OTP_REGEX.matchEntire(text)?.value
                ?: STANDALONE_SPACED_OTP_REGEX.matchEntire(text)?.let {
                    it.groupValues[1] + it.groupValues[2]
                }
                ?: return null
            // Avoid false positives on standalone 4-digit years (e.g. 2024, 2025, 2026)
            if (isLikelyYear(direct)) return null
            return direct
        }

        data class OtpCandidate(val code: String, val score: Int)
        var best: OtpCandidate? = null

        for (m in OTP_CANDIDATE_REGEX.findAll(text)) {
            val range = m.range
            if (overlapsAny(range, reservedSpans) || overlapsAny(range, phoneSpans)) continue
            val code = m.groupValues[1]
            if (isDisqualifiedAsOtp(text, range, code)) continue

            // Compute distance to closest OTP keyword; strongly prefer codes right after the keyword.
            var minDist = Int.MAX_VALUE
            var afterKeyword = false
            for (kwEnd in keywordPositions) {
                val delta = range.first - kwEnd
                if (delta >= 0 && delta < minDist) {
                    minDist = delta
                    afterKeyword = true
                } else if (delta < 0 && abs(delta) + 12 < minDist) {
                    minDist = abs(delta) + 12
                }
            }
            if (minDist > 80) continue

            var score = 1000 - minDist * 8
            if (afterKeyword) score += 120
            if (code.length == 6) score += 60
            else if (code.length == 4) score += 20
            if (isLikelyYear(code)) score -= 180

            if (best == null || score > best.score) {
                best = OtpCandidate(code, score)
            }
        }

        return best?.code
    }

    private fun findOtpKeywordPositions(text: String): List<Int> {
        val positions = ArrayList<Int>(4)
        for (kw in ZH_OTP_KEYWORDS) {
            var idx = text.indexOf(kw)
            while (idx >= 0) {
                positions.add(idx + kw.length)
                idx = text.indexOf(kw, idx + kw.length)
            }
        }
        for (m in EN_OTP_KEYWORD_REGEX.findAll(text)) {
            positions.add(m.range.last + 1)
        }
        return positions
    }

    private fun isLikelyYear(digits: String): Boolean {
        if (digits.length != 4) return false
        val num = digits.toIntOrNull() ?: return false
        return num in 1900..2099
    }

    private fun isDisqualifiedAsOtp(text: String, range: IntRange, code: String): Boolean {
        // Check preceding char(s) for currency symbols, version dots, dates, or IP segments
        var prevIdx = range.first - 1
        while (prevIdx >= 0 && text[prevIdx].isWhitespace()) prevIdx--
        if (prevIdx >= 0) {
            val prevCh = text[prevIdx]
            if (prevCh in CURRENCY_PREFIX_CHARS) return true
            if (prevCh == '.' && range.first - 1 == prevIdx) return true // e.g. 192.168.1000 or decimal
        }
        if (range.first > 0) {
            val beforeSlice = text.substring(max(0, range.first - 8), range.first)
            if (PRICE_WORD_BEFORE_REGEX.containsMatchIn(beforeSlice)) return true
            val immediatePrev = text[range.first - 1]
            if ((immediatePrev == '-' || immediatePrev == '/' || immediatePrev == ':') &&
                range.first >= 2 && text[range.first - 2].isDigit()
            ) {
                return true
            }
        }

        // Check following char(s) for date/time separators or currency/time units
        val nextStart = range.last + 1
        if (nextStart < text.length) {
            val immediateNext = text[nextStart]
            if (immediateNext == '-' || immediateNext == '/' || immediateNext == ':') {
                if (nextStart + 1 < text.length && text[nextStart + 1].isDigit()) {
                    return true
                }
            }
            if (immediateNext == '.' && nextStart + 1 < text.length && text[nextStart + 1].isDigit()) {
                return true
            }
            var afterWs = nextStart
            while (afterWs < text.length && text[afterWs] == ' ') afterWs++
            val tailLower = text.substring(afterWs, min(text.length, afterWs + 6)).lowercase(Locale.ROOT)
            for (unit in UNIT_FOLLOW_PREFIXES) {
                if (tailLower.startsWith(unit)) {
                    // For ASCII units like "mb", require a non-letter boundary after the unit
                    val endIdx = afterWs + unit.length
                    val isAsciiUnit = unit[0].code < 128 && unit[0].isLetter()
                    if (!isAsciiUnit || endIdx >= text.length || !text[endIdx].isLetter()) {
                        return true
                    }
                }
            }
        }

        // Reject 4-digit year followed by "年" or preceded by "Copyright" / "©"
        if (isLikelyYear(code)) {
            val beforeCtx = text.substring(max(0, range.first - 16), range.first).lowercase(Locale.ROOT)
            if (beforeCtx.contains("copyright") || beforeCtx.contains("©")) return true
        }
        return false
    }

    private fun overlapsAny(range: IntRange, spans: List<IntRange>): Boolean {
        for (s in spans) {
            if (range.first <= s.last && s.first <= range.last) return true
        }
        return false
    }

    private fun trimTrailingUrlPunctuation(raw: String): String {
        var end = raw.length
        while (end > 0) {
            val ch = raw[end - 1]
            when (ch) {
                '.', ',', ';', ':', '!', '?', '\'', '"', '。', '，', '；', '！', '？', '）', '】', '》' -> end--
                ')' -> {
                    val opens = raw.substring(0, end).count { it == '(' }
                    val closes = raw.substring(0, end).count { it == ')' }
                    if (closes > opens) end-- else return raw.substring(0, end)
                }
                ']' -> {
                    val opens = raw.substring(0, end).count { it == '[' }
                    val closes = raw.substring(0, end).count { it == ']' }
                    if (closes > opens) end-- else return raw.substring(0, end)
                }
                else -> return raw.substring(0, end)
            }
        }
        return raw.substring(0, end)
    }

    private fun extractShortHost(url: String): String {
        val noScheme = url.removePrefix("https://").removePrefix("http://").removePrefix("HTTPS://").removePrefix("HTTP://")
        val host = noScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        return host.take(28)
    }
}

internal fun AndroidClipboardStore.Companion.sniffImageMimeAndExt(header: ByteArray, readLen: Int): Pair<String, String>? {
    if (readLen < 6) return null
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (
        readLen >= 8 &&
        (header[0].toInt() and 0xFF) == 0x89 &&
        header[1] == 'P'.code.toByte() &&
        header[2] == 'N'.code.toByte() &&
        header[3] == 'G'.code.toByte()
    ) {
        return "image/png" to "png"
    }
    // JPEG: FF D8 FF
    if (
        (header[0].toInt() and 0xFF) == 0xFF &&
        (header[1].toInt() and 0xFF) == 0xD8 &&
        (header[2].toInt() and 0xFF) == 0xFF
    ) {
        return "image/jpeg" to "jpg"
    }
    // GIF87a / GIF89a
    if (
        header[0] == 'G'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == '8'.code.toByte()
    ) {
        return "image/gif" to "gif"
    }
    // RIFF....WEBP
    if (
        readLen >= 12 &&
        header[0] == 'R'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() &&
        header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() &&
        header[11] == 'P'.code.toByte()
    ) {
        return "image/webp" to "webp"
    }
    // BMP: 42 4D
    if (header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
        return "image/bmp" to "bmp"
    }
    // ISO BMFF HEIC/HEIF: ....ftyp(heic|heix|hevc|mif1|msf1)
    if (
        readLen >= 12 &&
        header[4] == 'f'.code.toByte() &&
        header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() &&
        header[7] == 'p'.code.toByte()
    ) {
        val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase(Locale.ROOT)
        if (brand == "heic" || brand == "heix" || brand == "hevc" || brand == "mif1" || brand == "msf1") {
            return "image/heic" to "heic"
        }
    }
    return null
}

internal fun AndroidClipboardStore.pruneOrphanedImageFiles(activeClips: List<ClipboardClipItem>) {
    runCatching {
        val dir = imageCacheDir
        if (!dir.exists() || !dir.isDirectory) return
        val referencedPaths = activeClips.mapNotNullTo(HashSet()) { item ->
            item.imagePath?.let { runCatching { File(it).canonicalPath }.getOrNull() ?: it }
        }
        val now = System.currentTimeMillis()
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (!f.isFile) continue
            // Skip temporary files currently being written
            if (f.name.startsWith(".") && now - f.lastModified() < 30_000L) continue
            val canon = runCatching { f.canonicalPath }.getOrNull() ?: f.absolutePath
            if (canon !in referencedPaths) {
                runCatching { f.delete() }
            }
        }
    }
}

internal fun AndroidClipboardStore.mayContainImageClip(description: ClipDescription): Boolean {
    return runCatching {
        if (description.hasMimeType("image/*")) return@runCatching true
        for (i in 0 until description.mimeTypeCount) {
            val m = description.getMimeType(i)?.lowercase(Locale.ROOT).orEmpty()
            if (
                m.startsWith("image/") ||
                m == ClipDescription.MIMETYPE_TEXT_URILIST ||
                m == "application/octet-stream" ||
                m == "*/*"
            ) {
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)
}

private fun AndroidClipboardStore.resolveUriDisplayName(uri: Uri): String {
    if (uri.scheme == "content") {
        runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    }
    return uri.lastPathSegment.orEmpty()
}

private fun AndroidClipboardStore.resolveImageLabel(uri: Uri, descriptionLabel: String, mimeType: String): String {
    val combined = "${uri} ${resolveUriDisplayName(uri)} $descriptionLabel".lowercase(Locale.ROOT)
    return when {
        combined.contains("screenshot") ||
            combined.contains("screen_shot") ||
            combined.contains("截屏") ||
            combined.contains("截图") -> appContext.getString(R.string.keyboard_screenshot)
        mimeType == "image/gif" -> appContext.getString(R.string.service_clip_gif)
        combined.contains("sticker") || combined.contains("表情") -> appContext.getString(R.string.service_emoji_sticker)
        else -> appContext.getString(R.string.keyboard_image)
    }
}

internal data class CandidateClipboardImageUri(
    val uri: Uri,
    val declaredMime: String,
    val descriptionLabel: String
)

internal fun AndroidClipboardStore.extractClipImageUri(
    clip: ClipData,
    preDesc: ClipDescription?,
    allowContentResolverLookup: Boolean = false
): CandidateClipboardImageUri? {
    val count = runCatching { clip.itemCount }.getOrDefault(0)
    if (count <= 0) return null
    val desc = runCatching { clip.description }.getOrNull() ?: preDesc
    if (isDescriptionSensitive(desc)) return null
    val descLabel = runCatching { desc?.label?.toString().orEmpty() }.getOrDefault("")

    var descImageMime = ""
    var descHasGenericUriOrBinaryMime = false
    if (desc != null) {
        val mimeCount = runCatching { desc.mimeTypeCount }.getOrDefault(0)
        for (mIdx in 0 until mimeCount) {
            val m = runCatching { desc.getMimeType(mIdx) }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()
            if (m.startsWith("image/")) {
                descImageMime = m
                break
            } else if (m == ClipDescription.MIMETYPE_TEXT_URILIST || m == "application/octet-stream" || m == "*/*") {
                descHasGenericUriOrBinaryMime = true
            }
        }
    }

    for (i in 0 until count) {
        val item = runCatching { clip.getItemAt(i) }.getOrNull() ?: continue
        val uri = runCatching { item.uri }.getOrNull() ?: continue
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "content" && scheme != "file") continue
        val resolverMime = if (allowContentResolverLookup && scheme == "content") {
            runCatching { appContext.contentResolver.getType(uri)?.lowercase(Locale.ROOT).orEmpty() }
                .getOrDefault("")
        } else {
            ""
        }
        val effectiveMime = when {
            resolverMime.startsWith("image/") && resolverMime != "image/*" -> resolverMime
            descImageMime.isNotEmpty() && descImageMime != "image/*" -> descImageMime
            resolverMime.startsWith("image/") -> resolverMime
            descImageMime.startsWith("image/") -> descImageMime
            else -> ""
        }
        val pathLower = uri.toString().lowercase(Locale.ROOT)
        val looksLikeImagePath = pathLower.endsWith(".png") ||
            pathLower.endsWith(".jpg") ||
            pathLower.endsWith(".jpeg") ||
            pathLower.endsWith(".webp") ||
            pathLower.endsWith(".gif") ||
            pathLower.contains("/images/") ||
            pathLower.contains("screenshot")
        if (effectiveMime.startsWith("image/") || looksLikeImagePath || (!allowContentResolverLookup && descHasGenericUriOrBinaryMime)) {
            return CandidateClipboardImageUri(
                uri = uri,
                declaredMime = effectiveMime.ifEmpty { "image/*" },
                descriptionLabel = descLabel
            )
        }
    }
    return null
}

/**
 * Opens [uri] via `ContentResolver` and copies/sniffs the image completely off the Main thread
 * on [ioExecutor], so `openFileDescriptor()` / `getType()` never block UI rendering.
 */
internal fun AndroidClipboardStore.ingestImageUriAsync(
    uri: Uri,
    sourceKey: String,
    sysTs: Long,
    descriptionLabel: String,
    fromExplicitSync: Boolean,
    forcePin: Boolean = false,
    isMediaStoreScreenshot: Boolean = false,
    verifyImageMimeOnWorker: Boolean = false
) {
    val scheduled = runCatching {
        ioExecutor.execute {
            if (closed || (!forcePin && recordingPaused)) {
                synchronized(lock) { inFlightImageKeys.remove(sourceKey) }
                return@execute
            }
            if (verifyImageMimeOnWorker && uri.scheme.equals("content", ignoreCase = true)) {
                val mime = runCatching { appContext.contentResolver.getType(uri)?.lowercase(Locale.ROOT).orEmpty() }
                    .getOrDefault("")
                if (mime.isNotEmpty() && !mime.startsWith("image/") && mime != "application/octet-stream" && mime != "*/*") {
                    synchronized(lock) { inFlightImageKeys.remove(sourceKey) }
                    return@execute
                }
            }
            val pfd = runCatching {
                appContext.contentResolver.openFileDescriptor(uri, "r")
            }.getOrNull()
            if (pfd == null) {
                synchronized(lock) { inFlightImageKeys.remove(sourceKey) }
                if (isMediaStoreScreenshot && !recordingPaused) {
                    schedulePendingScreenshotRetries()
                }
                return@execute
            }
            ingestImageDescriptorOnWorker(
                pfd = pfd,
                uri = uri,
                sourceKey = sourceKey,
                sysTs = sysTs,
                descriptionLabel = descriptionLabel,
                fromExplicitSync = fromExplicitSync,
                forcePin = forcePin,
                isMediaStoreScreenshot = isMediaStoreScreenshot
            )
        }
        true
    }.getOrDefault(false)

    if (!scheduled) {
        synchronized(lock) { inFlightImageKeys.remove(sourceKey) }
    }
}

private fun AndroidClipboardStore.ingestImageDescriptorOnWorker(
    pfd: ParcelFileDescriptor,
    uri: Uri,
    sourceKey: String,
    sysTs: Long,
    descriptionLabel: String,
    fromExplicitSync: Boolean,
    forcePin: Boolean = false,
    isMediaStoreScreenshot: Boolean = false
) {
    val clipId = UUID.randomUUID().toString()
    val dir = imageCacheDir
    val tmpFile = File(dir, ".img_${clipId}.tmp")
    var finalFile: File? = null
    try {
        pfd.use { descriptor ->
            if (closed || (!forcePin && recordingPaused)) {
                synchronized(lock) { inFlightImageKeys.remove(sourceKey) }
                return
            }
            dir.mkdirs()
            val header = ByteArray(16)
            var headerLen = 0
            var totalBytes = 0L
            FileInputStream(descriptor.fileDescriptor).use { input ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (headerLen < header.size) {
                            val copyCount = min(n, header.size - headerLen)
                            System.arraycopy(buf, 0, header, headerLen, copyCount)
                            headerLen += copyCount
                        }
                        totalBytes += n
                        if (totalBytes > AndroidClipboardStore.MAX_IMAGE_CLIP_BYTES) {
                            throw IllegalStateException("Clipboard image exceeds 20MB cap")
                        }
                        out.write(buf, 0, n)
                    }
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            }

            val sniffed = AndroidClipboardStore.sniffImageMimeAndExt(header, headerLen)
                ?: throw IllegalArgumentException("Unsupported clipboard image binary header")
            val (canonicalMime, ext) = sniffed
            val dest = File(dir, "clip_${clipId}.$ext")
            val moved = runCatching {
                Files.move(
                    tmpFile.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
                true
            }.getOrElse {
                tmpFile.renameTo(dest)
            }
            if (!moved || !dest.exists()) {
                throw IllegalStateException("Failed to finalize cached clipboard image")
            }
            finalFile = dest

            val label = if (isMediaStoreScreenshot) {
                appContext.getString(R.string.keyboard_screenshot)
            } else {
                resolveImageLabel(uri, descriptionLabel, canonicalMime)
            }

            val rawNow = System.currentTimeMillis()
            var snapshotClips: List<ClipboardClipItem>? = null
            var snapshotSuggestion: ClipboardClipItem? = null
            var snapshotSysKey: Pair<Long, String>? = null
            var snapshotMediaKey: String? = null
            var discardDest = false

            synchronized(lock) {
                inFlightImageKeys.remove(sourceKey)
                if (closed || (!forcePin && recordingPaused)) {
                    discardDest = true
                } else {
                    val identityKey = "img:$sourceKey"
                    if (!forcePin) {
                        deletedKeysUntilNewCopy.remove(identityKey)
                    }
                    val newest = clips.maxByOrNull { it.timestampMs }
                    val prevMax = newest?.timestampMs ?: 0L
                    val candidateBaseTs = if (
                        fromExplicitSync &&
                        sysTs > 0L &&
                        rawNow - sysTs > AndroidClipboardStore.FRESH_SYSTEM_CLIP_MAX_SKEW_MS
                    ) {
                        sysTs
                    } else {
                        if (rawNow <= prevMax) prevMax + 1L else rawNow
                    }

                    val existingIdx = clips.indexOfFirst {
                        it.isImage && (it.sourceUriKey == sourceKey || it.imagePath == dest.absolutePath)
                    }
                    if (existingIdx >= 0) {
                        val existing = clips.removeAt(existingIdx)
                        // Keep the newly written file and let orphan pruner remove the old one if different
                        dismissedSuggestionIds.remove(existing.id)
                        clips.add(
                            0,
                            existing.copy(
                                text = label,
                                timestampMs = max(candidateBaseTs, existing.timestampMs + 1L),
                                pinned = existing.pinned || forcePin,
                                imagePath = dest.absolutePath,
                                mimeType = canonicalMime,
                                sourceUriKey = sourceKey
                            )
                        )
                    } else {
                        clips.add(
                            0,
                            ClipboardClipItem(
                                id = clipId,
                                text = label,
                                timestampMs = candidateBaseTs,
                                pinned = forcePin,
                                imagePath = dest.absolutePath,
                                mimeType = canonicalMime,
                                sourceUriKey = sourceKey
                            )
                        )
                    }

                    if (isMediaStoreScreenshot) {
                        lastObservedMediaScreenshotKey = sourceKey
                    } else {
                        lastObservedSystemClipKey = sysTs to "img:$sourceKey"
                    }
                    normalizeAndEvictLocked(rawNow)
                    snapshotClips = clips.toList()
                    snapshotSuggestion = getRecentSuggestionLocked(nowMs = rawNow)
                    snapshotSysKey = lastObservedSystemClipKey
                    snapshotMediaKey = lastObservedMediaScreenshotKey
                }
            }

            if (discardDest) {
                runCatching { dest.delete() }
            } else if (snapshotClips != null) {
                persistAsync(snapshotClips!!, snapshotSysKey, snapshotMediaKey)
                dispatchClipsChanged(snapshotClips!!, snapshotSuggestion)
            }
        }
    } catch (_: Throwable) {
        synchronized(lock) {
            inFlightImageKeys.remove(sourceKey)
        }
        runCatching { finalFile?.delete() }
        if (isMediaStoreScreenshot && !recordingPaused) {
            schedulePendingScreenshotRetries()
        }
    } finally {
        runCatching {
            if (tmpFile.exists()) tmpFile.delete()
        }
    }
}

internal fun AndroidClipboardStore.cancelPendingScreenshotRetries() {
    val handler = mainHandler ?: return
    synchronized(lock) {
        for (r in pendingScreenshotRetryRunnables) {
            handler.removeCallbacks(r)
        }
        pendingScreenshotRetryRunnables.clear()
    }
}

internal fun AndroidClipboardStore.schedulePendingScreenshotRetries() {
    if (recordingPaused) return
    val handler = mainHandler ?: return
    synchronized(lock) {
        if (closed || recordingPaused) return
        for (r in pendingScreenshotRetryRunnables) {
            handler.removeCallbacks(r)
        }
        pendingScreenshotRetryRunnables.clear()
        for (delayMs in AndroidClipboardStore.PENDING_SCREENSHOT_RETRY_DELAYS_MS) {
            val runnable = Runnable {
                if (!closed && !recordingPaused) {
                    pollRecentScreenshotFromMediaStore(
                        scheduleRetryOnPending = false,
                        force = true,
                        cancelRetriesIfResolved = true
                    )
                }
            }
            pendingScreenshotRetryRunnables.add(runnable)
            handler.postDelayed(runnable, delayMs)
        }
    }
}

/**
 * Schedules an off-Main-thread `MediaStore.Images` scan on [ioExecutor], deduplicating
 * rapid back-to-back triggers within [AndroidClipboardStore.MEDIA_SCAN_DEBOUNCE_MS] (250ms) unless [force] is true.
 */
fun AndroidClipboardStore.pollRecentScreenshotFromMediaStore(
    scheduleRetryOnPending: Boolean = true,
    force: Boolean = false,
    cancelRetriesIfResolved: Boolean = false
) {
    if (closed || recordingPaused) return
    val nowMonoMs = System.nanoTime() / 1_000_000L
    if (!force && lastMediaStoreScanMonoMs != 0L && nowMonoMs - lastMediaStoreScanMonoMs in 0 until AndroidClipboardStore.MEDIA_SCAN_DEBOUNCE_MS) {
        return
    }
    lastMediaStoreScanMonoMs = nowMonoMs
    runCatching {
        ioExecutor.execute {
            if (closed || recordingPaused) return@execute
            loadFromDiskIfNeeded(notifyIfLoaded = true)
            val stillPending = captureRecentMediaStoreScreenshotOnWorker(
                scheduleRetryOnPending = scheduleRetryOnPending
            )
            if (cancelRetriesIfResolved && !stillPending) {
                cancelPendingScreenshotRetries()
            }
        }
    }
}

/**
 * NexIME recent system screenshot detector via `MediaStore.Images` (always executes
 * off-Main on [ioExecutor] when the user has granted `READ_MEDIA_IMAGES` / `READ_EXTERNAL_STORAGE`).
 *
 * @return `true` if a recent screenshot is still pending flush on disk.
 */
private fun AndroidClipboardStore.captureRecentMediaStoreScreenshotOnWorker(
    scheduleRetryOnPending: Boolean = true
): Boolean {
    if (closed || recordingPaused) return false
    if (!AndroidClipboardStore.hasMediaReadPermission(appContext)) return false
    var sawPendingScreenshot = false
    runCatching {
        val nowSec = System.currentTimeMillis() / 1000L
        val suppressedUntilSec = suppressedScreenshotUntilSec
        val minDateAddedSec = max(nowSec - AndroidClipboardStore.RECENT_SCREENSHOT_WINDOW_SEC, suppressedUntilSec)
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.IS_PENDING,
                MediaStore.Images.Media.SIZE
            )
        } else {
            @Suppress("DEPRECATION")
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATA,
                MediaStore.Images.Media.SIZE
            )
        }

        appContext.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Images.Media.DATE_ADDED} >= ?",
            arrayOf(minDateAddedSec.toString()),
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            var inspected = 0
            while (cursor.moveToNext() && inspected < 8) {
                if (closed || recordingPaused) return false
                inspected++
                val id = cursor.getLong(0)
                val displayName = cursor.getString(1).orEmpty()
                val dateAddedSec = cursor.getLong(2)
                if (dateAddedSec <= suppressedUntilSec) {
                    continue
                }
                val pathInfo = cursor.getString(3).orEmpty()
                val isPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getInt(4)
                } else {
                    0
                }
                val sizeBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getLong(5)
                } else {
                    cursor.getLong(4)
                }

                val relPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pathInfo else null
                val dataPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) null else pathInfo
                if (!RichImagePasteLogic.isScreenshotMediaEntry(relPath, dataPath, displayName)) {
                    continue
                }

                if (isPending != 0 || sizeBytes <= 0L) {
                    // Screenshot is still being written by SystemUI; do NOT permanently skip it!
                    sawPendingScreenshot = true
                    continue
                }

                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id
                )
                val uriKey = contentUri.toString()
                var shouldIngest = false
                synchronized(lock) {
                    if (closed || recordingPaused) return false
                    if (
                        uriKey != lastObservedMediaScreenshotKey &&
                        uriKey !in inFlightImageKeys &&
                        "img:$uriKey" !in deletedKeysUntilNewCopy &&
                        clips.none { it.isImage && it.sourceUriKey == uriKey }
                    ) {
                        inFlightImageKeys.add(uriKey)
                        shouldIngest = true
                    }
                }
                if (shouldIngest) {
                    val pfd = runCatching {
                        appContext.contentResolver.openFileDescriptor(contentUri, "r")
                    }.getOrNull()
                    if (pfd != null) {
                        ingestImageDescriptorOnWorker(
                            pfd = pfd,
                            uri = contentUri,
                            sourceKey = uriKey,
                            sysTs = dateAddedSec * 1000L,
                            descriptionLabel = displayName,
                            fromExplicitSync = false,
                            isMediaStoreScreenshot = true
                        )
                    } else {
                        synchronized(lock) {
                            inFlightImageKeys.remove(uriKey)
                        }
                        sawPendingScreenshot = true
                    }
                }
                break
            }
        }
    }
    if (sawPendingScreenshot && scheduleRetryOnPending && !recordingPaused) {
        schedulePendingScreenshotRetries()
    }
    return sawPendingScreenshot
}

/**
 * Registers a lightweight `ContentObserver` on `MediaStore.Images.Media.EXTERNAL_CONTENT_URI`
 * while the IME window is visible, scheduling debounced off-Main screenshot scans.
 */
fun AndroidClipboardStore.startScreenshotObserver() {
    if (closed || recordingPaused) return
    if (!AndroidClipboardStore.hasMediaReadPermission(appContext)) return
    synchronized(lock) {
        if (closed || screenshotObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                if (!closed && !recordingPaused) {
                    pollRecentScreenshotFromMediaStore(scheduleRetryOnPending = true, force = false)
                }
            }
        }
        val registered = runCatching {
            appContext.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            true
        }.getOrDefault(false)
        if (registered) {
            screenshotObserver = observer
        }
    }
}

/**
 * Unregisters the `MediaStore` screenshot `ContentObserver` cleanly (e.g., on `onWindowHidden` or `close`).
 */
fun AndroidClipboardStore.stopScreenshotObserver() {
    val obs = synchronized(lock) {
        val current = screenshotObserver
        screenshotObserver = null
        current
    } ?: return
    runCatching {
        appContext.contentResolver.unregisterContentObserver(obs)
    }
}

/**
 * Inspects whether the system `ClipboardManager` currently holds a live image URI clip
 * using lightweight metadata (no blocking ContentResolver I/O on Main thread).
 */
fun AndroidClipboardStore.isSystemPrimaryClipImage(): Boolean {
    val cm = clipboardManager ?: return false
    if (!runCatching { cm.hasPrimaryClip() }.getOrDefault(false)) return false
    val desc = runCatching { cm.primaryClipDescription }.getOrNull() ?: return false
    if (isDescriptionSensitive(desc)) return false
    if (!mayContainImageClip(desc)) return false
    val clip = runCatching { cm.primaryClip }.getOrNull() ?: return false
    return extractClipImageUri(clip, desc, allowContentResolverLookup = !isOnMainThread()) != null
}

/**
 * Pins whatever is currently on the system clipboard (either an image/screenshot or text).
 */
fun AndroidClipboardStore.pinSystemClipboardNow(): Boolean {
    ensureDiskLoadedAsync()
    val cm = clipboardManager ?: return false
    if (!runCatching { cm.hasPrimaryClip() }.getOrDefault(false)) return false
    val preDesc = runCatching { cm.primaryClipDescription }.getOrNull() ?: return false
    if (isDescriptionSensitive(preDesc)) return false
    val clip = runCatching { cm.primaryClip }.getOrNull() ?: return false

    val imageCand = if (mayContainImageClip(preDesc)) {
        extractClipImageUri(clip, preDesc, allowContentResolverLookup = false)
    } else {
        null
    }
    if (imageCand != null) {
        val uriStr = imageCand.uri.toString()
        var existingIdToPin: String? = null
        synchronized(lock) {
            val existing = clips.firstOrNull { it.isImage && it.sourceUriKey == uriStr }
            if (existing != null) {
                if (existing.pinned) return true
                existingIdToPin = existing.id
            }
        }
        if (existingIdToPin != null) {
            togglePin(existingIdToPin!!)
            return true
        }
        synchronized(lock) {
            if (closed || uriStr in inFlightImageKeys) return false
            inFlightImageKeys.add(uriStr)
        }
        val sysTs = runCatching { clip.description?.timestamp ?: -1L }.getOrDefault(-1L)
        ingestImageUriAsync(
            uri = imageCand.uri,
            sourceKey = uriStr,
            sysTs = sysTs,
            descriptionLabel = imageCand.descriptionLabel,
            fromExplicitSync = false,
            forcePin = true,
            verifyImageMimeOnWorker = imageCand.declaredMime == "image/*"
        )
        return true
    }

    val text = if (hasSupportedTextMimeType(preDesc)) extractClipText(clip) else null
    return if (!text.isNullOrEmpty()) {
        addPinnedClip(text)
    } else {
        false
    }
}
