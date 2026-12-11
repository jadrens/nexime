package dev.nexime.ime

/**
 * Pure-JVM system & typing logic helpers for NexIME Android.
 *
 * All functions in this file have zero Android runtime side effects so they can be shared
 * between `NeximeInputMethodService`, Compose keyboard views, and fast JVM unit tests.
 */

enum class NeximeDigitSubMode {
    NUMBER_PLAIN,
    NUMBER_SIGNED_DECIMAL,
    NUMBER_PIN,
    PHONE,
    DATETIME
}

enum class KeyHapticKind {
    TAP,
    LONG_PRESS,
    CURSOR_MOVE,
    DELETE,
    SPACE,
    RETURN,
    FUNCTION
}

data class EditorProfile(
    val inputMode: String,
    val digitSubMode: NeximeDigitSubMode?,
    val editorAction: String,
    val isPassword: Boolean,
    val isIncognito: Boolean,
    val noSuggestions: Boolean,
    val isPrivacyHardened: Boolean,
    val allowAutoCap: Boolean,
    val allowAutocorrect: Boolean,
    val startInDigitLayer: Boolean
)

data class SmartPunctuationEdit(
    val deleteBefore: Int,
    val commitText: String,
    val cursorBackOffset: Int = 0,
    val isDoubleSpacePeriod: Boolean = false,
    val autoSpaceAfter: Boolean = false,
    val cursorForwardOffset: Int = 0
)

// Android InputType & EditorInfo bitmask constants mirrored verbatim for zero-framework JVM purity.
private const val INPUT_TYPE_MASK_CLASS = 0x0000000f
private const val INPUT_TYPE_MASK_VARIATION = 0x00000ff0
private const val INPUT_TYPE_MASK_FLAGS = 0x00fff000

private const val INPUT_TYPE_CLASS_TEXT = 0x00000001
private const val INPUT_TYPE_CLASS_NUMBER = 0x00000002
private const val INPUT_TYPE_CLASS_PHONE = 0x00000003
private const val INPUT_TYPE_CLASS_DATETIME = 0x00000004

private const val INPUT_TYPE_NUMBER_FLAG_SIGNED = 0x00001000
private const val INPUT_TYPE_NUMBER_FLAG_DECIMAL = 0x00002000
private const val INPUT_TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

private const val INPUT_TYPE_TEXT_VARIATION_URI = 0x00000010
private const val INPUT_TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020
private const val INPUT_TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
private const val INPUT_TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
private const val INPUT_TYPE_TEXT_VARIATION_FILTER = 0x000000b0
private const val INPUT_TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0x000000d0
private const val INPUT_TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
private const val INPUT_TYPE_TEXT_FLAG_NO_SUGGESTIONS = 0x00080000

private const val EDITOR_IME_MASK_ACTION = 0x000000ff
private const val EDITOR_IME_ACTION_NONE = 0x00000001
private const val EDITOR_IME_ACTION_GO = 0x00000002
private const val EDITOR_IME_ACTION_SEARCH = 0x00000003
private const val EDITOR_IME_ACTION_SEND = 0x00000004
private const val EDITOR_IME_ACTION_NEXT = 0x00000005
private const val EDITOR_IME_ACTION_DONE = 0x00000006
private const val EDITOR_IME_ACTION_PREVIOUS = 0x00000007
private const val EDITOR_IME_FLAG_NO_ENTER_ACTION = 0x40000000
private const val EDITOR_IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000

private val DOUBLE_SPACE_REJECT_PREV_CHARS = setOf(
    '.', '。', '!', '！', '?', '？', ',', '，', ';', '；', ':', '：'
)

private val ENGLISH_DOUBLE_SPACE_CLOSERS = setOf('"', '\'', ')', ']', '}', '”', '’')

private val CHINESE_DOUBLE_SPACE_CLOSERS = setOf('”', '’', '）', '》', '】', '」', '』', ')', ']')

private val SMART_PULLBACK_PUNCTS = setOf('.', ',', '!', '?', ':', ';')

private val SMART_TRAILING_SPACE_PUNCTS = setOf(',', '!', '?', ':', ';')

private val URL_SCHEMES = setOf("http", "https", "ftp", "mailto", "file", "tel", "sms", "ssh")

private val AUTO_PAIR_MAP: Map<Char, String> = mapOf(
    '（' to "（）",
    '“' to "“”",
    '‘' to "‘’",
    '《' to "《》",
    '【' to "【】",
    '「' to "「」",
    '『' to "『』",
    '(' to "()",
    '[' to "[]",
    '{' to "{}"
)

private val EMPTY_PAIR_SET: Set<Pair<Char, Char>> = setOf(
    '（' to '）',
    '“' to '”',
    '‘' to '’',
    '《' to '》',
    '【' to '】',
    '「' to '」',
    '『' to '』',
    '(' to ')',
    '[' to ']',
    '{' to '}'
)

private val AUTO_PAIR_CLOSERS: Set<Char> = setOf(
    '）', '”', '’', '》', '】', '」', '』', ')', ']', '}'
)

/**
 * Decodes Android `EditorInfo.inputType` and `EditorInfo.imeOptions` into a normalized
 * [EditorProfile] controlling digit sub-modes, privacy hardening, incognito, auto-cap,
 * autocorrect, and Enter/Action key presentation.
 */
fun analyzeEditorInfo(inputType: Int, imeOptions: Int): EditorProfile {
    val klass = inputType and INPUT_TYPE_MASK_CLASS
    val variation = inputType and INPUT_TYPE_MASK_VARIATION
    val flags = inputType and INPUT_TYPE_MASK_FLAGS

    val isTextPassword = klass == INPUT_TYPE_CLASS_TEXT && (
        variation == INPUT_TYPE_TEXT_VARIATION_PASSWORD ||
            variation == INPUT_TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == INPUT_TYPE_TEXT_VARIATION_WEB_PASSWORD
        )
    val isNumberPassword = klass == INPUT_TYPE_CLASS_NUMBER &&
        variation == INPUT_TYPE_NUMBER_VARIATION_PASSWORD
    val isPassword = isTextPassword || isNumberPassword

    val isEmail = klass == INPUT_TYPE_CLASS_TEXT && (
        variation == INPUT_TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == INPUT_TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        )
    val isUri = klass == INPUT_TYPE_CLASS_TEXT && variation == INPUT_TYPE_TEXT_VARIATION_URI
    val isFilter = klass == INPUT_TYPE_CLASS_TEXT && variation == INPUT_TYPE_TEXT_VARIATION_FILTER

    val digitSubMode: NeximeDigitSubMode? = when (klass) {
        INPUT_TYPE_CLASS_NUMBER -> when {
            isNumberPassword -> NeximeDigitSubMode.NUMBER_PIN
            (flags and (INPUT_TYPE_NUMBER_FLAG_SIGNED or INPUT_TYPE_NUMBER_FLAG_DECIMAL)) != 0 ->
                NeximeDigitSubMode.NUMBER_SIGNED_DECIMAL
            else -> NeximeDigitSubMode.NUMBER_PLAIN
        }
        INPUT_TYPE_CLASS_PHONE -> NeximeDigitSubMode.PHONE
        INPUT_TYPE_CLASS_DATETIME -> NeximeDigitSubMode.DATETIME
        else -> null
    }

    val inputMode = when {
        klass == INPUT_TYPE_CLASS_PHONE -> "phone"
        klass == INPUT_TYPE_CLASS_DATETIME -> "datetime"
        isNumberPassword -> "number_pin"
        klass == INPUT_TYPE_CLASS_NUMBER -> "number"
        isTextPassword -> "password"
        isEmail -> "email"
        isUri -> "uri"
        isFilter -> "filter"
        else -> "text"
    }

    val isIncognito = (imeOptions and EDITOR_IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
    val isPrivacyHardened = isPassword || isIncognito

    val noSuggestions = isPassword ||
        klass != INPUT_TYPE_CLASS_TEXT ||
        (flags and INPUT_TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0 ||
        isFilter ||
        isEmail ||
        isUri

    val allowAutoCap = klass == INPUT_TYPE_CLASS_TEXT &&
        !isPassword &&
        !isEmail &&
        !isUri &&
        !isFilter

    val allowAutocorrect = klass == INPUT_TYPE_CLASS_TEXT &&
        !isPassword &&
        !noSuggestions

    val editorAction = if ((imeOptions and EDITOR_IME_FLAG_NO_ENTER_ACTION) != 0) {
        "ENTER"
    } else {
        when (imeOptions and EDITOR_IME_MASK_ACTION) {
            EDITOR_IME_ACTION_SEARCH -> "SEARCH"
            EDITOR_IME_ACTION_SEND -> "SEND"
            EDITOR_IME_ACTION_GO -> "GO"
            EDITOR_IME_ACTION_NEXT -> "NEXT"
            EDITOR_IME_ACTION_PREVIOUS -> "PREVIOUS"
            EDITOR_IME_ACTION_DONE -> "DONE"
            EDITOR_IME_ACTION_NONE -> "NONE"
            else -> "ENTER"
        }
    }

    return EditorProfile(
        inputMode = inputMode,
        digitSubMode = digitSubMode,
        editorAction = editorAction,
        isPassword = isPassword,
        isIncognito = isIncognito,
        noSuggestions = noSuggestions,
        isPrivacyHardened = isPrivacyHardened,
        allowAutoCap = allowAutoCap,
        allowAutocorrect = allowAutocorrect,
        startInDigitLayer = digitSubMode != null
    )
}

/**
 * Returns `true` when active composing state should be reset upon an editor selection change:
 * - the selection became a non-empty range (`newSelStart != newSelEnd`),
 * - an active editor composing span was dropped (`hadEditorComposing && candidatesStart == -1 && candidatesEnd == -1`),
 * - or the cursor moved outside the active composing span `[candidatesStart, candidatesEnd]`.
 */
fun shouldResetComposingOnSelectionUpdate(
    rawInputEmpty: Boolean,
    candidatesStart: Int,
    candidatesEnd: Int,
    newSelStart: Int,
    newSelEnd: Int,
    hadEditorComposing: Boolean = false
): Boolean {
    if (rawInputEmpty) return false
    if (newSelStart != newSelEnd) return true
    if (hadEditorComposing && candidatesStart == -1 && candidatesEnd == -1) return true
    if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
        if (newSelStart < candidatesStart || newSelStart > candidatesEnd) {
            return true
        }
    }
    return false
}

/**
 * Resolves double-space-to-period in English (`". "`) and Chinese (`"。"`).
 */
fun resolveDoubleSpacePeriod(
    textBeforeCursor: String,
    elapsedMs: Long,
    englishMode: Boolean,
    doubleSpaceEnabled: Boolean,
    thresholdMs: Long = 500L
): SmartPunctuationEdit? {
    if (!doubleSpaceEnabled) return null
    if (elapsedMs < 0L || elapsedMs > thresholdMs) return null
    if (textBeforeCursor.length < 2) return null
    if (textBeforeCursor.last() != ' ') return null

    val prev = textBeforeCursor[textBeforeCursor.length - 2]
    if (prev.isWhitespace() || prev in DOUBLE_SPACE_REJECT_PREV_CHARS) return null

    return if (englishMode) {
        if (prev.isLetterOrDigit() || prev in ENGLISH_DOUBLE_SPACE_CLOSERS) {
            SmartPunctuationEdit(
                deleteBefore = 1,
                commitText = ". ",
                isDoubleSpacePeriod = true,
                autoSpaceAfter = true
            )
        } else {
            null
        }
    } else {
        if (isHanziChar(prev) || prev.isLetterOrDigit() || prev in CHINESE_DOUBLE_SPACE_CLOSERS) {
            SmartPunctuationEdit(
                deleteBefore = 1,
                commitText = "。",
                isDoubleSpacePeriod = true,
                autoSpaceAfter = false
            )
        } else {
            null
        }
    }
}

/**
 * Resolves NexIME English smart punctuation:
 * - Pulls punctuation back over a preceding auto-inserted space (`"hello "` + `.` -> `"hello. "`).
 * - Optionally appends a trailing space after `, ! ? : ;` following an English word while keeping
 *   decimals (`3.14`), grouped numbers (`1,000`), timestamps (`12:30`), and URLs (`https://`, `a.com`) intact.
 */
fun resolveEnglishSmartPunctuation(
    punct: Char,
    textBeforeCursor: String,
    lastCommitWasAutoSpace: Boolean
): SmartPunctuationEdit {
    if (punct == ':') {
        // C++ scope resolution `::`: second `:` after `"std: "` or `"std:"` deletes auto-space with NO trailing space
        if (textBeforeCursor.endsWith(": ") &&
            (textBeforeCursor.length < 3 || !textBeforeCursor[textBeforeCursor.length - 3].isWhitespace())
        ) {
            return SmartPunctuationEdit(
                deleteBefore = 1,
                commitText = ":",
                autoSpaceAfter = false
            )
        }
        if (textBeforeCursor.endsWith(":")) {
            return SmartPunctuationEdit(
                deleteBefore = 0,
                commitText = ":",
                autoSpaceAfter = false
            )
        }
        // Array/slice bracket expression `arr[start:end]` on current line: commit `:` literally with NO auto-space
        val lineStart = textBeforeCursor.lastIndexOfAny(charArrayOf('\n', '\r')) + 1
        val currentLine = textBeforeCursor.substring(lineStart)
        if (currentLine.lastIndexOf('[') > currentLine.lastIndexOf(']')) {
            val pullbackAutoSpace = lastCommitWasAutoSpace &&
                textBeforeCursor.length >= 2 &&
                textBeforeCursor.last() == ' ' &&
                !textBeforeCursor[textBeforeCursor.length - 2].isWhitespace()
            return SmartPunctuationEdit(
                deleteBefore = if (pullbackAutoSpace) 1 else 0,
                commitText = ":",
                autoSpaceAfter = false
            )
        }
    }

    if (punct in SMART_PULLBACK_PUNCTS &&
        lastCommitWasAutoSpace &&
        textBeforeCursor.length >= 2 &&
        textBeforeCursor.last() == ' ' &&
        !textBeforeCursor[textBeforeCursor.length - 2].isWhitespace()
    ) {
        return SmartPunctuationEdit(
            deleteBefore = 1,
            commitText = "$punct ",
            autoSpaceAfter = true
        )
    }

    if (punct in SMART_TRAILING_SPACE_PUNCTS && textBeforeCursor.isNotEmpty()) {
        val prev = textBeforeCursor.last()
        val isWordOrCloser = prev.isLetter() || prev in ENGLISH_DOUBLE_SPACE_CLOSERS
        val isUrlSchemeColon = punct == ':' && endsWithUrlScheme(textBeforeCursor)
        val isInsideUrlToken = hasActiveUrlToken(textBeforeCursor)
        if (isWordOrCloser && !isUrlSchemeColon && !isInsideUrlToken) {
            return SmartPunctuationEdit(
                deleteBefore = 0,
                commitText = "$punct ",
                autoSpaceAfter = true
            )
        }
    }

    return SmartPunctuationEdit(
        deleteBefore = 0,
        commitText = punct.toString(),
        autoSpaceAfter = false
    )
}

/**
 * Resolves Chinese/bracket auto-pair insertion with cursor moved back inside the pair.
 */
fun resolveChineseAutoPair(
    openChar: Char,
    autoPairEnabled: Boolean
): SmartPunctuationEdit? {
    if (!autoPairEnabled) return null
    val pair = AUTO_PAIR_MAP[openChar] ?: return null
    return SmartPunctuationEdit(
        deleteBefore = 0,
        commitText = pair,
        cursorBackOffset = 1
    )
}

/**
 * Pure-JVM NexIME Chinese smart punctuation resolver:
 * 1. Closing skip-over: typing a matching closer (or `"`/`“` over `”`, `'`/`‘` over `’`)
 *    when the cursor sits immediately before that closing delimiter advances cursor forward by 1
 *    instead of inserting a duplicate or nested pair.
 * 2. Digit-context half-width conversion: `'。'` -> `"."` and `'：'` -> `":"` after a digit (`3.14`, `12:30`).
 * 3. Auto-pair opening: delegates to [resolveChineseAutoPair].
 */
fun resolveChineseSmartPunctuation(
    inputChar: Char,
    textBeforeCursor: String,
    textAfterCursor: String,
    smartDigitPunctEnabled: Boolean,
    autoPairEnabled: Boolean
): SmartPunctuationEdit? {
    // 1. Closing delimiter skip-over
    if (autoPairEnabled) {
        val nextChar = textAfterCursor.firstOrNull()
        if (nextChar != null) {
            val isSkipMatch = (inputChar == nextChar && nextChar in AUTO_PAIR_CLOSERS) ||
                ((inputChar == '"' || inputChar == '“') && nextChar == '”') ||
                ((inputChar == '\'' || inputChar == '‘') && nextChar == '’')
            if (isSkipMatch) {
                return SmartPunctuationEdit(
                    deleteBefore = 0,
                    commitText = "",
                    cursorForwardOffset = 1
                )
            }
        }
    }

    // 2a. Second-tap revert after digit-context half-width conversion (`302.` + `。` -> `302。`, `1:` + `：` -> `1：`, `1,` + `，` -> `1，`)
    if (smartDigitPunctEnabled &&
        textBeforeCursor.length >= 2 &&
        textBeforeCursor[textBeforeCursor.length - 2].isDigit()
    ) {
        when {
            inputChar == '。' && textBeforeCursor.last() == '.' ->
                return SmartPunctuationEdit(deleteBefore = 1, commitText = "。")
            inputChar == '：' && textBeforeCursor.last() == ':' ->
                return SmartPunctuationEdit(deleteBefore = 1, commitText = "：")
            inputChar == '，' && textBeforeCursor.last() == ',' ->
                return SmartPunctuationEdit(deleteBefore = 1, commitText = "，")
        }
    }

    // 2b. Digit-context half-width conversion (`3` + `。` -> `.`, `12` + `：` -> `:`)
    if (smartDigitPunctEnabled && textBeforeCursor.lastOrNull()?.isDigit() == true) {
        when (inputChar) {
            '。' -> return SmartPunctuationEdit(deleteBefore = 0, commitText = ".")
            '：' -> return SmartPunctuationEdit(deleteBefore = 0, commitText = ":")
        }
    }

    // 3. Auto-pair opening delimiter
    return resolveChineseAutoPair(inputChar, autoPairEnabled)
}

/**
 * Returns `true` when Backspace is pressed directly between an empty auto-paired delimiter pair
 * (including unescaped inline math `$|$`, while ignoring `\$|$` and `$$|$`)
 * so both opening and closing characters are deleted together.
 */
fun shouldDeleteEmptyPairOnBackspace(
    beforeChar: Char?,
    afterChar: Char?,
    beforeContext: String = ""
): Boolean {
    if (beforeChar == null || afterChar == null) return false
    if (beforeChar == '$' && afterChar == '$') {
        val charTwoBefore = when {
            beforeContext.endsWith('$') -> beforeContext.getOrNull(beforeContext.length - 2)
            beforeContext.isNotEmpty() -> beforeContext.last()
            else -> null
        }
        return charTwoBefore != '\\' && charTwoBefore != '$'
    }
    return (beforeChar to afterChar) in EMPTY_PAIR_SET
}

/**
 * Pure-JVM Smart LaTeX Tab Jump (`⇥`) offset calculator.
 * Given up to 32 characters after the cursor, computes the UTF-16 offset (`>= 0`) to jump
 * directly into the next `{}` argument slot or cleanly past closing LaTeX delimiters.
 */
internal fun computeLatexSmartTabJumpOffset(textAfterCursor: String): Int {
    if (textAfterCursor.isEmpty()) return 0
    val window = if (textAfterCursor.length > 32) textAfterCursor.substring(0, 32) else textAfterCursor

    // 1. Immediate structural transitions at cursor
    when {
        window.startsWith("}{\\partial ") -> return 11
        window.startsWith("}{") -> return 2
        window.startsWith("}^{") || window.startsWith("}_{") -> return 3
        window.startsWith("]{") -> return 2
        window.startsWith(" \\right\\}") || window.startsWith(" \\right\\|") -> return 9
        window.startsWith(" \\right)") || window.startsWith(" \\right]") ||
            window.startsWith(" \\right|") || window.startsWith(" \\rangle") -> return 8
        window.startsWith("\\right\\}") || window.startsWith("\\right\\|") -> return 8
        window.startsWith("\\right)") || window.startsWith("\\right]") ||
            window.startsWith("\\right|") || window.startsWith("\\rangle") -> return 7
        window.startsWith(", ") -> return 2
        window.startsWith("\n\\end{") -> {
            val closeBrace = window.indexOf('}', startIndex = 6)
            return if (closeBrace > 0) closeBrace + 1 else 6
        }
        window.startsWith("\\end{") -> {
            val closeBrace = window.indexOf('}', startIndex = 5)
            return if (closeBrace > 0) closeBrace + 1 else 5
        }
        window.startsWith("\n$$") -> return 3
        window.startsWith("$$") -> return 2
        window.startsWith("\\|_2") -> return 4
        window[0] == '}' || window[0] == ')' || window[0] == ']' || window[0] == '$' -> return 1
    }

    // 2. Scan ahead within current line (up to 24 chars) for next empty `{}` slot or closing delimiter
    val nlIdx = window.indexOf('\n')
    val scanLimit = if (nlIdx == -1) minOf(24, window.length) else minOf(24, nlIdx)
    val lineSlice = window.substring(0, scanLimit)

    val emptySlotIdx = lineSlice.indexOf("{}")
    val delimiterJump: Pair<Int, Int>? = run {
        for (i in 0 until lineSlice.length) {
            if (window.startsWith("\\right\\}", i) || window.startsWith("\\right\\|", i)) {
                return@run i to (i + 8)
            }
            if (window.startsWith("\\right)", i) || window.startsWith("\\right]", i) ||
                window.startsWith("\\right|", i) || window.startsWith("\\rangle", i)
            ) {
                return@run i to (i + 7)
            }
            when (lineSlice[i]) {
                '}' -> {
                    val target = when {
                        window.startsWith("}{\\partial ", i) -> i + 11
                        window.startsWith("}{", i) -> i + 2
                        window.startsWith("}^{", i) || window.startsWith("}_{", i) -> i + 3
                        else -> i + 1
                    }
                    return@run i to target
                }
                ']' -> {
                    val target = if (window.startsWith("]{", i)) i + 2 else i + 1
                    return@run i to target
                }
                ')' -> return@run i to (i + 1)
                '$' -> {
                    val target = if (window.startsWith("$$", i)) i + 2 else i + 1
                    return@run i to target
                }
            }
        }
        null
    }

    if (emptySlotIdx >= 0 && (delimiterJump == null || emptySlotIdx < delimiterJump.first)) {
        return emptySlotIdx + 1
    }
    if (delimiterJump != null) {
        return delimiterJump.second
    }
    if (nlIdx in 0..23) {
        if (window.startsWith("\n\\end{", nlIdx)) {
            val closeBrace = window.indexOf('}', startIndex = nlIdx + 6)
            if (closeBrace > 0) return closeBrace + 1
        }
        if (window.startsWith("\n$$", nlIdx)) {
            return nlIdx + 3
        }
    }
    return 1
}

/**
 * Computes how many UTF-16 code units before the cursor should be highlighted/selected for
 * NexIME leftward swipe-to-delete from Backspace.
 *
 * Each step traverses one whole English/alphanumeric word (with trailing space), a natural
 * 2–4 Hanzi phrase/clause chunk, a newline, or a punctuation/emoji token without splitting
 * UTF-16 surrogate pairs.
 */
fun computeSwipeDeleteWordSpanLength(textBeforeCursor: String, steps: Int): Int {
    if (textBeforeCursor.isEmpty() || steps <= 0) return 0
    var idx = textBeforeCursor.length
    var remainingSteps = steps

    while (remainingSteps > 0 && idx > 0) {
        remainingSteps--

        var consumedHorizontalSpace = false
        while (idx > 0 && (textBeforeCursor[idx - 1] == ' ' || textBeforeCursor[idx - 1] == '\t')) {
            idx--
            consumedHorizontalSpace = true
        }
        if (idx == 0) break

        val ch = textBeforeCursor[idx - 1]
        when {
            ch == '\n' || ch == '\r' -> {
                if (!consumedHorizontalSpace) {
                    idx--
                    if (ch == '\n' && idx > 0 && textBeforeCursor[idx - 1] == '\r') {
                        idx--
                    }
                }
            }
            isAsciiWordChar(ch) -> {
                while (idx > 0 && isAsciiWordChar(textBeforeCursor[idx - 1])) {
                    idx--
                }
            }
            isHanziChar(ch) -> {
                var runStart = idx
                while (runStart > 0 && isHanziChar(textBeforeCursor[runStart - 1])) {
                    runStart--
                }
                val runLen = idx - runStart
                val take = when {
                    runLen <= 4 -> runLen
                    runLen == 5 -> 3
                    runLen == 6 -> 3
                    else -> 4
                }
                idx -= take
            }
            else -> {
                if (idx >= 2 &&
                    Character.isLowSurrogate(ch) &&
                    Character.isHighSurrogate(textBeforeCursor[idx - 2])
                ) {
                    idx -= 2
                } else {
                    idx--
                    while (idx > 0 && textBeforeCursor[idx - 1] == ch) {
                        idx--
                    }
                }
            }
        }
    }

    if (idx > 0 &&
        idx < textBeforeCursor.length &&
        Character.isLowSurrogate(textBeforeCursor[idx]) &&
        Character.isHighSurrogate(textBeforeCursor[idx - 1])
    ) {
        idx--
    }
    return textBeforeCursor.length - idx
}

/**
 * Dynamically caps visible toolbar slots (`0..maxSlots`) so narrowed / 72% / one-handed / floating
 * toolbars never overflow or crush icons to `0dp`.
 */
fun computeMaxVisibleToolbarSlots(availableWidthDp: Float, maxSlots: Int = 5): Int {
    if (maxSlots <= 0) return 0
    val count = when {
        availableWidthDp < 48f -> 0
        availableWidthDp < 90f -> 1
        availableWidthDp < 140f -> 2
        availableWidthDp < 290f -> 3
        availableWidthDp < 336f -> 4
        else -> 5
    }
    return count.coerceIn(0, maxSlots)
}

/**
 * Computes responsive keyboard body height (dp) for portrait & landscape viewports.
 * Caps landscape body height cleanly (`<= 56%` of `screenHeightDp`, compact `156..182dp` base)
 * so the `75%–130%` height slider scales smoothly in landscape while preserving editor viewport.
 */
fun computeResponsiveKeyboardBodyDp(
    basePortraitDp: Float,
    heightPercent: Int,
    screenHeightDp: Int,
    isLandscape: Boolean,
    showNumberRow: Boolean
): Float {
    val scale = heightPercent.coerceIn(75, 130) / 100f
    return if (isLandscape) {
        val compactBase = (basePortraitDp * 0.72f).coerceIn(156f, 182f)
        val numRowExtra = if (showNumberRow) 24f else 0f
        val scaled = (compactBase + numRowExtra) * scale
        val maxLandscape = if (screenHeightDp > 0) {
            (screenHeightDp * 0.56f).coerceAtLeast(112f)
        } else {
            248f
        }
        scaled.coerceIn(112f, maxLandscape)
    } else {
        val numRowExtra = if (showNumberRow) 38f else 0f
        val scaled = (basePortraitDp + numRowExtra) * scale
        val maxPortrait = if (screenHeightDp > 0) {
            (screenHeightDp * 0.52f).coerceAtLeast(180f)
        } else {
            420f
        }
        scaled.coerceIn(160f, maxPortrait)
    }
}

private fun isAsciiWordChar(c: Char): Boolean {
    return (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '\'' || c == '_'
}

private fun isHanziChar(c: Char): Boolean {
    val code = c.code
    return (code in 0x4E00..0x9FFF) ||
        (code in 0x3400..0x4DBF) ||
        (code in 0xF900..0xFAFF)
}

private fun endsWithUrlScheme(text: String): Boolean {
    val tokenStart = text.lastIndexOfAny(charArrayOf(' ', '\t', '\n', '\r', '(', '[', '"', '\'')) + 1
    val token = text.substring(tokenStart).lowercase()
    return token in URL_SCHEMES
}

private fun hasActiveUrlToken(text: String): Boolean {
    val tokenStart = text.lastIndexOfAny(charArrayOf(' ', '\t', '\n', '\r')) + 1
    val token = text.substring(tokenStart).lowercase()
    return token.contains("://") || token.startsWith("www.")
}
