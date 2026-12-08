package dev.nexime.ime

import android.text.InputType
import java.util.Locale

/**
 * Pure-JVM testable decision helpers for NexIME Rich Image & Screenshot Auto-Paste:
 * - Multi-OEM screenshot path & displayName detection (`Pictures/Screenshots`, `DCIM/Screenshots`,
 *   `ScreenCapture`, `ScreenShots`, `截屏`, `Screenshot_`, etc.)
 * - Target MIME transcode decision (converting `.webp`/`.bmp`/`.heic`/`.heif` to `.png` or `.jpg`
 *   when the target editor omits or rejects the raw MIME)
 * - Restricted single-line / plain-text / password / number / URI / email editor guard
 * - Literal `content://` URI accidental paste rollback detector
 */
object RichImagePasteLogic {

    private val SPECIAL_IMAGE_MIMES: Set<String> = setOf(
        "image/webp",
        "image/bmp",
        "image/x-ms-bmp",
        "image/heic",
        "image/heif"
    )

    private val SCREENSHOT_PATH_SEGMENTS: List<String> = listOf(
        "/screenshots/",
        "pictures/screenshots",
        "dcim/screenshots",
        "/screencapture/",
        "pictures/screencapture",
        "dcim/screencapture",
        "/screen_capture/",
        "/screen_shots/",
        "/截屏/",
        "/截图/",
        "pictures/截屏",
        "dcim/截屏",
        "pictures/截图",
        "dcim/截图"
    )

    /**
     * Returns `true` when a `MediaStore.Images` row belongs to a system screenshot across
     * AOSP/Pixel, Xiaomi/HyperOS, Huawei/HarmonyOS, Samsung OneUI, OPPO/ColorOS, vivo/OriginOS,
     * OnePlus, and Meizu/Flyme, while rejecting regular camera photos and chat downloads.
     */
    fun isScreenshotMediaEntry(
        relativePath: String?,
        dataPath: String?,
        displayName: String?
    ): Boolean {
        val normRel = relativePath.orEmpty().replace('\\', '/').trim().lowercase(Locale.ROOT)
        val normData = dataPath.orEmpty().replace('\\', '/').trim().lowercase(Locale.ROOT)
        val normName = displayName.orEmpty().trim().lowercase(Locale.ROOT)

        fun matchesDirPath(path: String): Boolean {
            if (path.isEmpty()) return false
            val padded = if (path.startsWith("/")) {
                if (path.endsWith("/")) path else "$path/"
            } else {
                if (path.endsWith("/")) "/$path" else "/$path/"
            }
            if (SCREENSHOT_PATH_SEGMENTS.any { seg -> padded.contains(seg) || path.contains(seg) }) {
                return true
            }
            // Match standalone folder segment names like `screenshots`, `screencapture`, `截屏`, `截图`
            val segments = path.split('/').filter { it.isNotEmpty() }
            return segments.any { seg ->
                seg == "screenshots" ||
                    seg == "screenshot" ||
                    seg == "screencapture" ||
                    seg == "screen_capture" ||
                    seg == "screen_shots" ||
                    seg == "截屏" ||
                    seg == "截图"
            }
        }

        if (matchesDirPath(normRel)) return true
        // For `DATA` full path, strip filename before checking directory segments so directory check is exact
        val dataDir = normData.substringBeforeLast('/', missingDelimiterValue = "")
        if (dataDir.isNotEmpty() && matchesDirPath(dataDir)) return true

        val effectiveFileName = normName.ifEmpty { normData.substringAfterLast('/') }
        if (effectiveFileName.isEmpty()) return false

        return effectiveFileName.startsWith("screenshot") ||
            effectiveFileName.startsWith("screen_shot") ||
            effectiveFileName.startsWith("screencapture") ||
            effectiveFileName.startsWith("screen_capture") ||
            effectiveFileName.startsWith("截屏") ||
            effectiveFileName.startsWith("截图") ||
            effectiveFileName.contains("_screenshot")
    }

    /**
     * Pure-JVM MIME match helper supporting exact matches, `image/*`, and `*/*`.
     */
    fun isMimeAcceptedByList(candidateMime: String, supportedMimes: Array<String>): Boolean {
        if (supportedMimes.isEmpty()) return false
        val normCand = candidateMime.trim().lowercase(Locale.ROOT)
        if (normCand.isEmpty()) return false
        val candType = normCand.substringBefore('/')
        return supportedMimes.any { rawPattern ->
            val pattern = rawPattern.trim().lowercase(Locale.ROOT)
            when {
                pattern.isEmpty() -> false
                pattern == "*/*" || pattern == "*" -> true
                pattern == normCand -> true
                pattern.endsWith("/*") -> pattern.substringBefore('/') == candType
                else -> false
            }
        }
    }

    /**
     * Decides whether an image file should be transcoded before sending to an Android editor.
     *
     * - Returns `null` when `rawMime` can be sent directly.
     * - Always transcodes `.webp` / `.bmp` / `.heic` / `.heif` to `image/png` (or `image/jpeg` if
     *   the editor explicitly accepts JPEG but not PNG) whenever `supportedMimes` does NOT
     *   explicitly accept `rawMime` — including when `supportedMimes` is empty (since `image/png`
     *   has the widest cross-app compatibility on Android).
     * - Preserves animated `image/gif` without flattening it unless needed.
     */
    fun resolveTargetImageMimeForEditor(
        rawMime: String,
        supportedMimes: Array<String>
    ): String? {
        val normRaw = rawMime.trim().lowercase(Locale.ROOT)
        if (normRaw.isEmpty() || normRaw == "image/gif") return null

        val isSpecialFormat = normRaw in SPECIAL_IMAGE_MIMES
        if (supportedMimes.isEmpty()) {
            return if (isSpecialFormat) "image/png" else null
        }

        if (isMimeAcceptedByList(normRaw, supportedMimes)) {
            return null
        }

        return when {
            isMimeAcceptedByList("image/png", supportedMimes) -> "image/png"
            isMimeAcceptedByList("image/jpeg", supportedMimes) -> "image/jpeg"
            isSpecialFormat -> "image/png"
            else -> null
        }
    }

    /**
     * Returns `true` for restricted single-line / plain-text / password / number / phone / URI /
     * email / filter fields where invoking `performContextMenuAction(android.R.id.paste)` with a
     * `FileProvider` URI clip would either fail or paste raw `content://...` text.
     *
     * Multiline chat composers, short/long message fields, and web rich editors return `false`.
     */
    fun isRestrictedPlainTextEditor(inputType: Int): Boolean {
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val flags = inputType and InputType.TYPE_MASK_FLAGS

        return when (inputClass) {
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME -> true
            InputType.TYPE_CLASS_TEXT -> {
                val isRestrictedVariation = when (variation) {
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_URI,
                    InputType.TYPE_TEXT_VARIATION_FILTER,
                    InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
                    InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_PHONETIC -> true
                    else -> false
                }
                if (isRestrictedVariation) return true

                val isMultiLine = (flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
                    (flags and InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0
                val isRichOrMessageVariation =
                    variation == InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE ||
                        variation == InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT
                !(isMultiLine || isRichOrMessageVariation)
            }
            else -> true
        }
    }

    /**
     * Detects when `ic.performContextMenuAction(android.R.id.paste)` accidentally coerced a
     * `FileProvider` image URI into literal `content://...` text inside an `EditText`, returning
     * the exact number of characters to delete immediately via `deleteSurroundingText(len, 0)`.
     */
    fun detectLiteralContentUriPasteRollbackLength(
        beforePaste: String?,
        afterPaste: String?,
        contentUriStr: String
    ): Int {
        if (afterPaste.isNullOrEmpty() || contentUriStr.isEmpty()) return 0
        if (afterPaste == beforePaste) return 0

        if (afterPaste.endsWith(contentUriStr) && beforePaste?.endsWith(contentUriStr) != true) {
            return contentUriStr.length
        }

        // Handle editors that append a trailing space after pasting a URI string
        val withSpace = "$contentUriStr "
        if (afterPaste.endsWith(withSpace) && beforePaste?.endsWith(withSpace) != true) {
            return withSpace.length
        }

        // Generic check for a freshly inserted `content://` suffix containing our authority
        val idx = afterPaste.lastIndexOf(contentUriStr)
        if (idx >= 0) {
            val tailLen = afterPaste.length - idx
            if (tailLen <= contentUriStr.length + 2) {
                val tail = afterPaste.substring(idx)
                if (beforePaste?.endsWith(tail) != true) {
                    return tailLen
                }
            }
        }
        return 0
    }
}
