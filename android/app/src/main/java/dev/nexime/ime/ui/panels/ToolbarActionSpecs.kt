package dev.nexime.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.UserManager
import android.text.Html
import android.util.LruCache
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalResources

enum class NeximeToolbarAction(val id: String) {
    LAYOUT("layout"),
    EMOJI("emoji"),
    CLIPBOARD("clipboard"),
    SYMBOLS("full_symbols"),
    TEXT_EDIT("text_edit"),
    RESIZE("resize"),
    FLOATING("floating"),
    ONE_HANDED("one_handed"),
    THEME("theme"),
    HANDWRITING("handwriting"),
    QUICK_PHRASES("quick_phrases"),
    TRANSLATE("translate"),
    FANCY_TEXT("fancy_text"),
    LATEX("latex"),
    TWO_ROW_CANDIDATES("two_row_candidates"),
    LANGUAGES("languages"),
    CHINESE_SCRIPT("chinese_script"),
    VOICE("voice"),
    SETTINGS("settings")
}

internal val DEFAULT_NEXIME_TOOLBAR_ORDER: List<String> = listOf(
    NeximeToolbarAction.LAYOUT.id,
    NeximeToolbarAction.HANDWRITING.id,
    NeximeToolbarAction.CLIPBOARD.id,
    NeximeToolbarAction.SYMBOLS.id,
    NeximeToolbarAction.TEXT_EDIT.id,
    NeximeToolbarAction.VOICE.id,
    NeximeToolbarAction.SETTINGS.id
)

internal val ALL_NEXIME_TOOLBAR_TOOLS: List<String> = listOf(
    NeximeToolbarAction.LAYOUT.id,
    NeximeToolbarAction.EMOJI.id,
    NeximeToolbarAction.CLIPBOARD.id,
    NeximeToolbarAction.SYMBOLS.id,
    NeximeToolbarAction.TEXT_EDIT.id,
    NeximeToolbarAction.QUICK_PHRASES.id,
    NeximeToolbarAction.HANDWRITING.id,
    NeximeToolbarAction.TRANSLATE.id,
    NeximeToolbarAction.FANCY_TEXT.id,
    NeximeToolbarAction.LATEX.id,
    NeximeToolbarAction.TWO_ROW_CANDIDATES.id,
    NeximeToolbarAction.RESIZE.id,
    NeximeToolbarAction.FLOATING.id,
    NeximeToolbarAction.ONE_HANDED.id,
    NeximeToolbarAction.THEME.id,
    NeximeToolbarAction.VOICE.id,
    NeximeToolbarAction.SETTINGS.id,
    NeximeToolbarAction.LANGUAGES.id,
    NeximeToolbarAction.CHINESE_SCRIPT.id
)

internal val PRESET_QUICK_PHRASES: List<String> = listOf(
    "收到，谢谢！",
    "好的，没问题",
    "稍等，马上处理",
    "方便发一下吗？",
    "@gmail.com",
    "@qq.com",
    "@163.com",
    "https://"
)

internal data class ToolbarToolVisual(
    val id: String,
    val title: String,
    val icon: ImageVector,
    val isActive: Boolean,
    val showDotBadge: Boolean = false
)

@Composable
internal fun resolveToolbarToolVisual(
    toolId: String,
    state: NeximeUiState
): ToolbarToolVisual? {
    if (BuildConfig.OFFLINE && (toolId == "voice" || toolId == "translate")) return null
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    return when (toolId) {
        "layout" -> if (state.inputMode == NeximeInputMode.NORMAL) ToolbarToolVisual(
            id = "layout",
            title = stringResource(R.string.keyboard_keyboard_layout),
            icon = NeximeIcons.Grid9,
            isActive = state.overlayPanel == NeximeOverlayPanel.KEYBOARD_LAYOUT
        ) else null
        "clipboard" -> ToolbarToolVisual(
            id = "clipboard",
            title = stringResource(R.string.keyboard_clipboard),
            icon = NeximeIcons.Clipboard,
            isActive = state.overlayPanel == NeximeOverlayPanel.CLIPBOARD,
            showDotBadge = !isPrivacyBlocked && state.clipboardItems.isNotEmpty()
        )
        "full_symbols" -> ToolbarToolVisual(
            id = "full_symbols",
            title = stringResource(R.string.keyboard_symbols),
            icon = NeximeIcons.SymbolsOmega,
            isActive = state.overlayPanel == NeximeOverlayPanel.FULL_SYMBOLS
        )
        "text_edit" -> ToolbarToolVisual(
            id = "text_edit",
            title = stringResource(R.string.keyboard_edit),
            icon = NeximeIcons.CursorEdit,
            isActive = state.overlayPanel == NeximeOverlayPanel.TEXT_EDIT
        )
        "resize" -> ToolbarToolVisual(
            id = "resize",
            title = stringResource(R.string.keyboard_resize),
            icon = NeximeIcons.MoveFourWay,
            isActive = state.overlayPanel == NeximeOverlayPanel.RESIZE
        )
        "emoji" -> ToolbarToolVisual(
            id = "emoji",
            title = stringResource(R.string.keyboard_emoji),
            icon = NeximeIcons.EmojiSmile,
            isActive = state.overlayPanel == NeximeOverlayPanel.EMOJI_KAOMOJI
        )
        "floating" -> ToolbarToolVisual(
            id = "floating",
            title = stringResource(R.string.keyboard_float),
            icon = NeximeIcons.FloatingMode,
            isActive = state.floatingMode
        )
        "one_handed" -> ToolbarToolVisual(
            id = "one_handed",
            title = stringResource(R.string.keyboard_one_hand),
            icon = NeximeIcons.OneHanded,
            isActive = state.oneHandedMode != "off"
        )
        "theme" -> ToolbarToolVisual(
            id = "theme",
            title = stringResource(R.string.keyboard_theme),
            icon = NeximeIcons.ThemePalette,
            isActive = state.overlayPanel == NeximeOverlayPanel.THEME_PICKER
        )
        "handwriting" -> if (state.inputMode == NeximeInputMode.NORMAL) ToolbarToolVisual(
            id = "handwriting",
            title = stringResource(toolbarHandwritingLanguage(state.inputLanguage).menuLabelRes),
            icon = NeximeIcons.Handwriting,
            isActive = state.overlayPanel == NeximeOverlayPanel.HANDWRITING
        ) else null
        "quick_phrases" -> ToolbarToolVisual(
            id = "quick_phrases",
            title = stringResource(R.string.keyboard_quick_phrases),
            icon = NeximeIcons.QuickPhrases,
            isActive = state.overlayPanel == NeximeOverlayPanel.QUICK_PHRASES
        )
        "translate" -> ToolbarToolVisual(
            id = "translate",
            title = stringResource(R.string.keyboard_translate),
            icon = NeximeIcons.Translate,
            isActive = !isPrivacyBlocked && state.inlineTranslateActive
        )
        "fancy_text" -> ToolbarToolVisual(
            id = "fancy_text",
            title = stringResource(R.string.keyboard_fancy_text),
            icon = NeximeIcons.FancyText,
            isActive = state.overlayPanel == NeximeOverlayPanel.FANCY_TEXT ||
                state.fancyTextStyle != FancyTextStyle.OFF
        )
        "latex" -> ToolbarToolVisual(
            id = "latex",
            title = stringResource(R.string.kb_tool_latex),
            icon = NeximeIcons.LatexMath,
            isActive = state.overlayPanel == NeximeOverlayPanel.LATEX
        )
        "two_row_candidates" -> ToolbarToolVisual(
            id = "two_row_candidates",
            title = stringResource(R.string.keyboard_two_rows),
            icon = NeximeIcons.TwoRowSplit,
            isActive = state.twoRowCandidateMode
        )
        "languages" -> ToolbarToolVisual(
            id = "languages",
            title = stringResource(R.string.keyboard_languages),
            icon = NeximeIcons.Globe,
            isActive = state.overlayPanel == NeximeOverlayPanel.LANGUAGES
        )
        "chinese_script" -> ToolbarToolVisual(
            id = "chinese_script",
            title = stringResource(
                if (state.traditionalChinese) R.string.keyboard_switch_chinese_script_current_traditional_chinese
                else R.string.keyboard_switch_chinese_script_current_simplified_chinese
            ),
            icon = NeximeIcons.SwapHoriz,
            isActive = state.traditionalChinese
        )
        "settings" -> ToolbarToolVisual(
            id = "settings",
            title = stringResource(R.string.keyboard_settings),
            icon = NeximeIcons.SettingsGear,
            isActive = false
        )
        "voice" -> ToolbarToolVisual(
            id = "voice",
            title = stringResource(R.string.keyboard_voice),
            icon = NeximeIcons.Mic,
            isActive = state.overlayPanel == NeximeOverlayPanel.VOICE ||
                state.voiceState.status == VoiceStatus.LISTENING
        )
        else -> null
    }
}

internal fun executeToolbarToolClick(
    toolId: String,
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks
) {
    callbacks.onKeyHaptic(KeyHapticKind.TAP)
    when (toolId) {
        "layout" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.KEYBOARD_LAYOUT) NeximeOverlayPanel.NONE
            else NeximeOverlayPanel.KEYBOARD_LAYOUT
        )
        "clipboard" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.CLIPBOARD) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.CLIPBOARD
            }
        )
        "full_symbols" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.FULL_SYMBOLS) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.FULL_SYMBOLS
            }
        )
        "text_edit" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.TEXT_EDIT) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.TEXT_EDIT
            }
        )
        "resize" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.RESIZE) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.RESIZE
            }
        )
        "emoji" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.EMOJI_KAOMOJI) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.EMOJI_KAOMOJI
            }
        )
        "floating" -> callbacks.onToggleFloatingMode()
        "one_handed" -> {
            val nextMode = when (state.oneHandedMode) {
                "off" -> "right"
                "right" -> "left"
                else -> "off"
            }
            callbacks.onSetOneHandedMode(nextMode)
        }
        "theme" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.THEME_PICKER) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.THEME_PICKER
            }
        )
        "handwriting" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.HANDWRITING) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.HANDWRITING
            }
        )
        "quick_phrases" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.QUICK_PHRASES) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.QUICK_PHRASES
            }
        )
        "fancy_text" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.FANCY_TEXT) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.FANCY_TEXT
            }
        )
        "latex" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.LATEX) {
                NeximeOverlayPanel.NONE
            } else {
                NeximeOverlayPanel.LATEX
            }
        )
        "two_row_candidates" -> callbacks.onToggleTwoRowCandidateMode()
        "languages" -> callbacks.onSetOverlayPanel(
            if (state.overlayPanel == NeximeOverlayPanel.LANGUAGES) NeximeOverlayPanel.NONE
            else NeximeOverlayPanel.LANGUAGES
        )
        "chinese_script" -> callbacks.onToggleChineseScript()
        "translate" -> {
            val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
            if (!isPrivacyBlocked) {
                callbacks.onToggleInlineTranslate()
            }
        }
        "settings" -> callbacks.onOpenSettings()
        "voice" -> callbacks.onVoiceMicTap()
    }
}

internal fun resolveFullToolbarOrder(rawOrder: List<String>): List<String> {
    val result = ArrayList<String>(ALL_NEXIME_TOOLBAR_TOOLS.size)
    val seen = HashSet<String>()
    for (id in rawOrder) {
        val clean = id.trim()
        if (clean in ALL_NEXIME_TOOLBAR_TOOLS && seen.add(clean)) {
            result.add(clean)
        }
    }
    for (fallback in ALL_NEXIME_TOOLBAR_TOOLS) {
        if (seen.add(fallback)) {
            result.add(fallback)
        }
    }
    return result
}

internal fun toolbarHandwritingLanguage(language: NeximeInputLanguage): NeximeInputLanguage =
    when (language) {
        NeximeInputLanguage.JAPANESE, NeximeInputLanguage.JAPANESE_HANDWRITING ->
            NeximeInputLanguage.JAPANESE_HANDWRITING
        else -> NeximeInputLanguage.CHINESE_HANDWRITING
    }

internal fun resolveToolbarToolIds(order: List<String>, hidden: Set<String>): List<String> =
    resolveFullToolbarOrder(order).filterNot { it in hidden }

internal fun moveToolbarTool(order: List<String>, source: String, destination: String): List<String> {
    val from = order.indexOf(source)
    val to = order.indexOf(destination)
    if (from < 0 || to < 0 || from == to) return order
    return order.toMutableList().apply { add(to, removeAt(from)) }
}

internal const val MAX_CLIPBOARD_TEXT_LENGTH = 2000

internal fun truncateSafeClipboardText(text: String, maxChars: Int = MAX_CLIPBOARD_TEXT_LENGTH): String {
    if (text.length <= maxChars) return text
    if (maxChars <= 0) return ""
    val cut = if (Character.isHighSurrogate(text[maxChars - 1])) maxChars - 1 else maxChars
    return if (cut <= 0) "" else text.substring(0, cut).trimEnd()
}

private val clipboardThumbCache = object : LruCache<String, Bitmap>(4 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int {
        return (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
}

internal fun evictClipboardThumbCache() {
    synchronized(clipboardThumbCache) {
        clipboardThumbCache.evictAll()
    }
}

@Composable
internal fun rememberClipboardThumbnail(imagePath: String?, targetPx: Int = 220): ImageBitmap? {
    if (imagePath.isNullOrEmpty()) return null
    val cacheKey = "$imagePath@$targetPx"
    var bitmap by remember(cacheKey) {
        mutableStateOf(
            synchronized(clipboardThumbCache) { clipboardThumbCache.get(cacheKey)?.asImageBitmap() }
        )
    }
    LaunchedEffect(cacheKey) {
        if (bitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val f = java.io.File(imagePath)
                if (!f.exists() || !f.isFile || f.length() <= 0L) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(imagePath, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0) return@runCatching null
                var sample = 1
                while ((w / sample) > targetPx * 2 && (h / sample) > targetPx * 2) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(imagePath, opts)
            }.getOrNull()
        }
        if (decoded != null) {
            synchronized(clipboardThumbCache) {
                clipboardThumbCache.put(cacheKey, decoded)
            }
            bitmap = decoded.asImageBitmap()
        }
    }
    return bitmap
}

internal fun readSystemClipboardPlainText(context: Context): String? {
    val cm = runCatching {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }.getOrNull() ?: return null
    if (!runCatching { cm.hasPrimaryClip() }.getOrDefault(false)) return null

    val preDesc = runCatching { cm.primaryClipDescription }.getOrNull()
    if (preDesc != null) {
        val preSensitive = runCatching {
            val ex = preDesc.extras
            if (ex == null) {
                false
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ex.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                ex.getBoolean("android.content.extra.IS_SENSITIVE", false)
            }
        }.getOrDefault(false)
        if (preSensitive) return null
    }

    val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
    if (clip.itemCount <= 0) return null

    val postSensitive = runCatching {
        val ex = clip.description?.extras
        if (ex == null) {
            false
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ex.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
        } else {
            ex.getBoolean("android.content.extra.IS_SENSITIVE", false)
        }
    }.getOrDefault(false)
    if (postSensitive) return null

    for (i in 0 until clip.itemCount) {
        val item = runCatching { clip.getItemAt(i) }.getOrNull() ?: continue
        val rawText = runCatching {
            item.text?.toString()
                ?: item.htmlText?.let { html ->
                    Html.fromHtml(html.take(16_384), Html.FROM_HTML_MODE_COMPACT).toString()
                }
                ?: if (item.uri == null) item.coerceToText(context)?.toString() else null
        }.getOrNull()
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            return truncateSafeClipboardText(trimmed, MAX_CLIPBOARD_TEXT_LENGTH)
                .takeIf { it.isNotEmpty() }
        }
    }
    return null
}

/**
 * Reusable zero-latency press-and-hold repeatable action surface (used for D-Pad arrows & Backspace).
 */
@Composable
internal fun NeximeRepeatableActionSurface(
    slotKey: String,
    normalBg: Color,
    pressedBg: Color,
    shape: RoundedCornerShape = RoundedCornerShape(8.dp),
    borderWidth: Dp = 0.dp,
    borderColor: Color = Color.Transparent,
    initialDelayMs: Long = 360L,
    repeatIntervalMs: Long = 52L,
    contentDescription: String = "",
    onFire: () -> Unit,
    onDownHaptic: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val currentOnFire = rememberUpdatedState(onFire)
    val currentOnHaptic = rememberUpdatedState(onDownHaptic)
    val currentInitialDelayMs = rememberUpdatedState(initialDelayMs)
    val currentRepeatIntervalMs = rememberUpdatedState(repeatIntervalMs)
    var pressed by remember(slotKey) { mutableStateOf(false) }

    DisposableEffect(slotKey) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(if (pressed) pressedBg else normalBg)
            .then(
                if (borderWidth > 0.dp) {
                    Modifier.border(borderWidth, borderColor, shape)
                } else {
                    Modifier
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (contentDescription.isNotEmpty()) {
                    this.contentDescription = contentDescription
                }
                onClick(label = contentDescription.ifEmpty { null }) {
                    currentOnHaptic.value()
                    currentOnFire.value()
                    true
                }
            }
            .pointerInput(slotKey) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        var repeatJob: Job? = null
                        try {
                            currentOnHaptic.value()
                            currentOnFire.value()
                            repeatJob = launch {
                                delay(currentInitialDelayMs.value.coerceAtLeast(16L))
                                while (isActive && pressed) {
                                    currentOnFire.value()
                                    delay(currentRepeatIntervalMs.value.coerceAtLeast(16L))
                                }
                            }
                            val up = waitForUpOrCancellation()
                            up?.consume()
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}


@Composable
internal fun ColumnScope.ClipboardInlineAdderSheet(
    isCompact: Boolean,
    phraseDraftState: MutableState<String>,
    showClipMiniKeyboardState: MutableState<Boolean>,
    showInlineAdderState: MutableState<Boolean>,
    callbacks: NeximeKeyboardCallbacks,
    onOpenClipboardSettings: () -> Unit
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    var phraseDraft by phraseDraftState
    var showClipMiniKeyboard by showClipMiniKeyboardState
    var showInlineAdder by showInlineAdderState
    val clipReadSystemCd = stringResource(R.string.cd_clip_read_system)
    val clipClearDraftCd = stringResource(R.string.cd_clip_clear_draft)
    val clipSavePhraseCd = stringResource(R.string.cd_clip_save_phrase)
    val clipCloseBuilderCd = stringResource(R.string.cd_clip_close_builder)
            val trimmedDraft = phraseDraft.trim()
            val canSave = trimmedDraft.isNotEmpty() && trimmedDraft.length <= MAX_CLIPBOARD_TEXT_LENGTH
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.composingPopupBg)
                    .border(0.8.dp, colors.actionKeyBg.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 7.dp, vertical = if (isCompact) 4.dp else 5.dp),
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isCompact) 24.dp else 26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.letterKeyBg)
                            .border(
                                width = if (showClipMiniKeyboard) 0.9.dp else 0.5.dp,
                                color = if (showClipMiniKeyboard) colors.actionKeyBg else colors.divider,
                                shape = RoundedCornerShape(6.dp)
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_pinned_clip_draft)
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                showClipMiniKeyboard = !showClipMiniKeyboard
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = if (showClipMiniKeyboard) {
                                "${phraseDraft}|"
                            } else {
                                phraseDraft.ifEmpty { stringResource(R.string.keyboard_type_letters_or_digits_import_from_clipboard_or_create_in_settings_2) }
                            },
                            color = if (phraseDraft.isEmpty() && !showClipMiniKeyboard) {
                                colors.keyHintLabel
                            } else {
                                colors.keyLabel
                            },
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (phraseDraft.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(if (isCompact) 24.dp else 26.dp)
                                .clip(CircleShape)
                                .background(colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = clipClearDraftCd
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    phraseDraft = ""
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.DeleteTrash,
                                contentDescription = null,
                                tint = colors.headerIcon,
                                modifier = Modifier.size(13.5.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .height(if (isCompact) 24.dp else 26.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg.copy(alpha = if (canSave) 1f else 0.35f))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = clipSavePhraseCd
                            }
                            .clickable(enabled = canSave) {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                val safeClip = truncateSafeClipboardText(trimmedDraft, MAX_CLIPBOARD_TEXT_LENGTH)
                                if (safeClip.isNotEmpty()) {
                                    callbacks.onAddPinnedClip(safeClip)
                                }
                                phraseDraft = ""
                                showClipMiniKeyboard = false
                                showInlineAdder = false
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_save),
                            color = colors.actionKeyContent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(if (isCompact) 24.dp else 26.dp)
                            .clip(CircleShape)
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = clipCloseBuilderCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                phraseDraft = ""
                                showClipMiniKeyboard = false
                                showInlineAdder = false
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.CloseX,
                            contentDescription = null,
                            tint = colors.pillKeyContent,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                if (showClipMiniKeyboard) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(20.dp)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = clipReadSystemCd
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    val sysText = readSystemClipboardPlainText(context)
                                    if (!sysText.isNullOrEmpty()) {
                                        phraseDraft = truncateSafeClipboardText(
                                            if (phraseDraft.isEmpty()) sysText else "$phraseDraft$sysText",
                                            MAX_CLIPBOARD_TEXT_LENGTH
                                        )
                                    }
                                }
                                .padding(horizontal = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = NeximeIcons.Clipboard,
                                contentDescription = null,
                                tint = colors.candidateHighlightText,
                                modifier = Modifier.size(11.5.dp)
                            )
                            Text(
                                text = stringResource(R.string.keyboard_import_from_clipboard),
                                color = colors.keyLabel,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.pillKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_create_in_settings)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    launchImeSettingsSection(
                                        context = context,
                                        callbacks = callbacks,
                                        targetSection = "quick_phrases",
                                        explicitHandler = onOpenClipboardSettings
                                    )
                                }
                                .padding(horizontal = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = NeximeIcons.SettingsGear,
                                contentDescription = null,
                                tint = colors.candidateHighlightText,
                                modifier = Modifier.size(11.5.dp)
                            )
                            Text(
                                text = stringResource(R.string.keyboard_create_in_settings),
                                color = colors.pillKeyContent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    NeximeInlineAsciiMiniKeyboard(
                        colors = colors,
                        callbacks = callbacks,
                        isCompact = isCompact,
                        onAppend = { ch ->
                            phraseDraft = truncateSafeClipboardText("$phraseDraft$ch", MAX_CLIPBOARD_TEXT_LENGTH)
                        },
                        onBackspace = {
                            if (phraseDraft.isNotEmpty()) {
                                val lastCp = phraseDraft.codePointBefore(phraseDraft.length)
                                phraseDraft = phraseDraft.substring(0, phraseDraft.length - Character.charCount(lastCp))
                            }
                        },
                        onCollapse = { showClipMiniKeyboard = false },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        // Clear dual creation entry: 从剪贴板导入 vs 英文/数字直输 vs 去设置打字新建
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(26.dp)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.modifierKeyBg)
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = clipReadSystemCd
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        val sysText = readSystemClipboardPlainText(context)
                                        if (!sysText.isNullOrEmpty()) {
                                            phraseDraft = truncateSafeClipboardText(
                                                if (phraseDraft.isEmpty()) sysText else "$phraseDraft$sysText",
                                                MAX_CLIPBOARD_TEXT_LENGTH
                                            )
                                        }
                                    }
                                    .padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.Clipboard,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_import_from_clipboard),
                                    color = colors.keyLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = uiResources.getString(R.string.keyboard_open_letters_and_numbers_keyboard)
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        showClipMiniKeyboard = true
                                    }
                                    .padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.EnglishModeAbc,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(13.5.dp)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_type_letters_or_digits),
                                    color = colors.pillKeyContent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                                    .border(
                                        0.7.dp,
                                        colors.candidateHighlightText.copy(alpha = 0.6f),
                                        RoundedCornerShape(50)
                                    )
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = uiResources.getString(R.string.keyboard_create_in_settings)
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        launchImeSettingsSection(
                                            context = context,
                                            callbacks = callbacks,
                                            targetSection = "quick_phrases",
                                            explicitHandler = onOpenClipboardSettings
                                        )
                                    }
                                    .padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.SettingsGear,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_create_in_settings),
                                    color = colors.candidateHighlightText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        Text(
                            text = stringResource(R.string.keyboard_type_addresses_urls_or_numbers_here_for_longer_text_use_settings_or_import_from_the_clipboard),
                            color = colors.keyHintLabel,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            maxLines = 2
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(22.dp)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            PRESET_QUICK_PHRASES.forEach { snippet ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(50))
                                        .background(colors.modifierKeyBg)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = uiResources.getString(R.string.keyboard_insert_phrase_1_s, snippet)
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            val combined = if (phraseDraft.isEmpty()) {
                                                snippet
                                            } else {
                                                "$phraseDraft$snippet"
                                            }
                                            phraseDraft = truncateSafeClipboardText(combined, MAX_CLIPBOARD_TEXT_LENGTH)
                                        }
                                        .padding(horizontal = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "+ $snippet",
                                        color = colors.keyLabel,
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
}
