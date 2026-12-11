package dev.nexime.ime

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import androidx.compose.ui.platform.LocalResources

private val QUICK_PHRASE_TEMPLATE_VARS = listOf(
    "{date}" to R.string.keyboard_date,
    "{time}" to R.string.keyboard_time,
    "{weekday}" to R.string.keyboard_day_of_week,
    "{cn_date}" to R.string.keyboard_date_in_chinese_characters
)

private val QUICK_PHRASE_STARTER_SNIPPETS = listOf(
    "收到，谢谢！",
    "正在开会，稍后回复",
    "今天是 {date} {weekday}",
    "当前时间 {time}"
)

/**
 * Categorized Quick Phrases (`常用语`) Panel with dynamic template variables
 * (`{date}`, `{time}`, `{weekday}`, `{cn_date}`, and privacy-gated `{clipboard}`), inline Quick-Add drawer,
 * Pin toggle, and 2-column scrollable card grid.
 */
@Composable
fun NeximeQuickPhrasesPanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    bodyHeight: Dp,
    modifier: Modifier = Modifier,
    onOpenQuickPhrasesSettings: () -> Unit = NoOpPanelSettingsCallback
) {
    val uiResources = LocalResources.current
    val context = LocalContext.current
    val isCompact = bodyHeight < 176.dp
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD

    var selectedCategory by remember { mutableStateOf<QuickPhraseCategory?>(null) }
    var showQuickAdd by remember(isPrivacyBlocked) { mutableStateOf(false) }
    var showPhraseMiniKeyboard by remember(isPrivacyBlocked) { mutableStateOf(false) }
    var draftCategory by remember { mutableStateOf(QuickPhraseCategory.CUSTOM) }
    var draftContent by remember { mutableStateOf("") }

    val addPhraseCd = stringResource(R.string.cd_quick_phrase_add)
    val closeCd = stringResource(R.string.cd_panel_close)
    val pinCd = stringResource(R.string.cd_panel_clipboard_pin)
    val deleteCd = stringResource(R.string.cd_panel_clipboard_delete)
    val readClipCd = stringResource(R.string.cd_clip_read_system)
    val clearDraftCd = stringResource(R.string.cd_clip_clear_draft)
    val savePhraseCd = stringResource(R.string.cd_clip_save_phrase)

    val filteredPhrases = remember(state.quickPhrases, selectedCategory) {
        if (selectedCategory == null) {
            state.quickPhrases
        } else {
            state.quickPhrases.filter { it.category == selectedCategory }
        }
    }
    val phraseRows = remember(filteredPhrases) { filteredPhrases.chunked(2) }
    val latestTextClip = remember(state.clipboardItems, isPrivacyBlocked) {
        if (isPrivacyBlocked) null else state.clipboardItems.firstOrNull { !it.isImage }?.text
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        val isNarrowWidth = maxWidth < 340.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = if (isCompact) 3.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
        ) {
            // 1. Compact Top Bar: Category Filter Pills + 去设置打字管理 + Quick-Add (+) + CloseX
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isCompact) 26.dp else 28.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val allSelected = selectedCategory == null
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (allSelected) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                contentDescription = uiResources.getString(R.string.keyboard_all)
                                selected = allSelected
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                selectedCategory = null
                                showQuickAdd = false
                                showPhraseMiniKeyboard = false
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_all),
                            color = if (allSelected) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 11.sp,
                            fontWeight = if (allSelected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    QuickPhraseCategory.entries.forEach { cat ->
                        val categoryLabel = stringResource(cat.settingsLabelRes)
                        val isSelected = selectedCategory == cat
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = categoryLabel
                                    selected = isSelected
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    selectedCategory = cat
                                    showQuickAdd = false
                                    showPhraseMiniKeyboard = false
                                }
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = categoryLabel,
                                color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Settings direct typing entry + Quick-Add (+) toggle (hidden in Incognito / Password privacy-blocked mode)
                if (!isPrivacyBlocked) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.pillKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_manage_in_settings)
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                launchImeSettingsSection(
                                    context = context,
                                    callbacks = callbacks,
                                    targetSection = "quick_phrases",
                                    explicitHandler = onOpenQuickPhrasesSettings
                                )
                            }
                            .padding(horizontal = if (isNarrowWidth) 7.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.SettingsGear,
                            contentDescription = null,
                            tint = colors.candidateHighlightText,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = if (isNarrowWidth) stringResource(R.string.keyboard_manage) else stringResource(R.string.keyboard_manage_in_settings),
                            color = colors.pillKeyContent,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(if (isCompact) 26.dp else 28.dp)
                            .clip(CircleShape)
                            .background(if (showQuickAdd) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = addPhraseCd
                                selected = showQuickAdd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                if (!showQuickAdd) {
                                    draftCategory = selectedCategory ?: QuickPhraseCategory.CUSTOM
                                } else {
                                    showPhraseMiniKeyboard = false
                                }
                                showQuickAdd = !showQuickAdd
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.PlusAdd,
                            contentDescription = null,
                            tint = if (showQuickAdd) colors.modifierActiveContent else colors.headerIcon,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                // CloseX
                Box(
                    modifier = Modifier
                        .size(width = 30.dp, height = if (isCompact) 26.dp else 28.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = closeCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.pillKeyContent,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            // 2. Quick-Add Drawer (Inline ASCII Mini-Keyboard + Clipboard Import + Jump to Settings) OR 2-Column Phrase List
            if (showQuickAdd && !isPrivacyBlocked) {
                val canSave = draftContent.trim().isNotEmpty()
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.composingPopupBg)
                        .border(0.8.dp, colors.actionKeyBg.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 7.dp, vertical = if (isCompact) 4.dp else 5.dp),
                    verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
                ) {
                    // Draft input preview + Clear + Save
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
                                .clip(RoundedCornerShape(7.dp))
                                .background(colors.letterKeyBg)
                                .border(
                                    width = if (showPhraseMiniKeyboard) 0.9.dp else 0.5.dp,
                                    color = if (showPhraseMiniKeyboard) colors.actionKeyBg else colors.divider,
                                    shape = RoundedCornerShape(7.dp)
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_quick_phrase_draft)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    showPhraseMiniKeyboard = !showPhraseMiniKeyboard
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                text = if (showPhraseMiniKeyboard) {
                                    "${draftContent}|"
                                } else {
                                    draftContent.ifEmpty { stringResource(R.string.keyboard_type_letters_or_digits_import_from_clipboard_or_create_in_settings) }
                                },
                                color = if (draftContent.isEmpty() && !showPhraseMiniKeyboard) {
                                    colors.keyHintLabel
                                } else {
                                    colors.keyLabel
                                },
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (draftContent.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(if (isCompact) 24.dp else 26.dp)
                                    .clip(CircleShape)
                                    .background(colors.modifierKeyBg)
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = clearDraftCd
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        draftContent = ""
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.DeleteTrash,
                                    contentDescription = null,
                                    tint = colors.headerIcon,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(colors.actionKeyBg.copy(alpha = if (canSave) 1f else 0.35f))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = savePhraseCd
                                }
                                .clickable(enabled = canSave) {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    val trimmed = draftContent.trim()
                                    val autoTitle = trimmed.replace(Regex("\\s+"), " ").take(10)
                                    callbacks.onAddQuickPhrase(draftCategory, autoTitle, trimmed)
                                    draftContent = ""
                                    showPhraseMiniKeyboard = false
                                    showQuickAdd = false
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
                    }

                    if (showPhraseMiniKeyboard) {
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
                                        contentDescription = readClipCd
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        val clipText = readSystemClipboardPlainText(context) ?: latestTextClip
                                        if (!clipText.isNullOrBlank()) {
                                            draftContent = if (draftContent.isEmpty()) clipText else "$draftContent$clipText"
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
                                            explicitHandler = onOpenQuickPhrasesSettings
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

                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = uiResources.getString(R.string.keyboard_change_category_1_s, uiResources.getString(draftCategory.settingsLabelRes))
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        val cats = QuickPhraseCategory.entries
                                        draftCategory = cats[(draftCategory.ordinal + 1) % cats.size]
                                    }
                                    .padding(horizontal = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.keyboard_category_1_s, stringResource(draftCategory.settingsLabelRes)),
                                    color = colors.candidateHighlightText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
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
                                if (draftContent.length < 500) {
                                    draftContent += ch
                                }
                            },
                            onBackspace = {
                                if (draftContent.isNotEmpty()) {
                                    val lastCp = draftContent.codePointBefore(draftContent.length)
                                    draftContent = draftContent.substring(0, draftContent.length - Character.charCount(lastCp))
                                }
                            },
                            onCollapse = { showPhraseMiniKeyboard = false },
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
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // Clear 3-way creation strip: 从剪贴板导入 | 英文/数字打字 | 去设置打字新建
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(25.dp)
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
                                            contentDescription = readClipCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            val clipText = readSystemClipboardPlainText(context) ?: latestTextClip
                                            if (!clipText.isNullOrBlank()) {
                                                draftContent = if (draftContent.isEmpty()) clipText else "$draftContent$clipText"
                                            }
                                        }
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.Clipboard,
                                        contentDescription = null,
                                        tint = colors.candidateHighlightText,
                                        modifier = Modifier.size(12.5.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.keyboard_import_from_clipboard),
                                        color = colors.keyLabel,
                                        fontSize = 10.5.sp,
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
                                            showPhraseMiniKeyboard = true
                                        }
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.EnglishModeAbc,
                                        contentDescription = null,
                                        tint = colors.candidateHighlightText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.keyboard_type_letters_or_digits),
                                        color = colors.pillKeyContent,
                                        fontSize = 10.5.sp,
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
                                                explicitHandler = onOpenQuickPhrasesSettings
                                            )
                                        }
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.SettingsGear,
                                        contentDescription = null,
                                        tint = colors.candidateHighlightText,
                                        modifier = Modifier.size(12.5.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.keyboard_create_in_settings),
                                        color = colors.candidateHighlightText,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }

                            // 1-tap template variable insert pills (privacy-gated {clipboard})
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(23.dp)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                QUICK_PHRASE_TEMPLATE_VARS.forEach { (token, labelRes) ->
                                    val label = stringResource(labelRes)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(50))
                                            .background(colors.pillKeyBg)
                                            .semantics(mergeDescendants = true) {
                                                role = Role.Button
                                                contentDescription = uiResources.getString(R.string.keyboard_insert_1_s, label)
                                            }
                                            .clickable {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                draftContent += token
                                            }
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = stringResource(R.string.keyboard_quick_phrase_token_label, token, label),
                                            color = colors.pillKeyContent,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(50))
                                        .background(colors.pillKeyBg)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = uiResources.getString(R.string.keyboard_insert_clipboard_variable)
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            draftContent += "{clipboard}"
                                        }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.keyboard_clipboard_clipboard),
                                        color = colors.pillKeyContent,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }

                            // Starter quick snippets row
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                QUICK_PHRASE_STARTER_SNIPPETS.forEach { snippet ->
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
                                                draftContent = if (draftContent.isEmpty()) snippet else "$draftContent $snippet"
                                            }
                                            .padding(horizontal = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "+ $snippet",
                                            color = colors.keyHintLabel,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }

                            // Category selector pills
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(24.dp)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                QuickPhraseCategory.entries.forEach { cat ->
                                    val categoryLabel = stringResource(cat.settingsLabelRes)
                                    val active = draftCategory == cat
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(50))
                                            .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
                                            .semantics(mergeDescendants = true) {
                                                role = Role.Tab
                                                contentDescription = categoryLabel
                                                selected = active
                                            }
                                            .clickable {
                                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                draftCategory = cat
                                            }
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = categoryLabel,
                                            color = if (active) colors.modifierActiveContent else colors.keyLabel,
                                            fontSize = 10.5.sp,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (filteredPhrases.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.QuickPhrases,
                            contentDescription = null,
                            tint = colors.keyHintLabel.copy(alpha = 0.5f),
                            modifier = Modifier.size(26.dp)
                        )
                        Text(
                            text = stringResource(R.string.keyboard_no_phrases_in_this_category),
                            color = colors.keyHintLabel,
                            fontSize = 11.5.sp,
                            maxLines = 1
                        )
                        if (!isPrivacyBlocked) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .height(26.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(colors.pillKeyBg)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = addPhraseCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            draftCategory = selectedCategory ?: QuickPhraseCategory.CUSTOM
                                            showQuickAdd = true
                                        }
                                        .padding(horizontal = 11.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.keyboard_new_phrase),
                                        color = colors.pillKeyContent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .height(26.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(colors.modifierKeyBg)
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
                                                explicitHandler = onOpenQuickPhrasesSettings
                                            )
                                        }
                                        .padding(horizontal = 11.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.keyboard_create_in_settings),
                                        color = colors.keyLabel,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(
                    items = phraseRows,
                    key = { row -> row.joinToString("_") { it.id } }
                ) { rowPair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        rowPair.forEach { item ->
                            val expandedPreview = remember(item.content, latestTextClip, isPrivacyBlocked) {
                                val rawExpanded = QuickPhraseTemplateExpander.expand(
                                    template = item.content,
                                    clipboardText = latestTextClip,
                                    isPrivacyHardened = isPrivacyBlocked
                                )
                                rawExpanded.replace(Regex("\\s+"), " ").trim().ifEmpty { item.content }
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.letterKeyBg)
                                    .border(
                                        width = if (item.pinned) 1.dp else 0.5.dp,
                                        color = if (item.pinned) {
                                            colors.candidateHighlightText.copy(alpha = 0.7f)
                                        } else {
                                            colors.divider.copy(alpha = 0.65f)
                                        },
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = expandedPreview
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onCommitQuickPhrase(item)
                                    }
                                    .padding(start = 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp)
                                ) {
                                    if (item.title.isNotBlank() && item.title != expandedPreview) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            if (item.pinned) {
                                                Icon(
                                                    imageVector = NeximeIcons.StarCommon,
                                                    contentDescription = null,
                                                    tint = colors.candidateHighlightText,
                                                    modifier = Modifier.size(10.5.dp)
                                                )
                                            }
                                            Text(
                                                text = item.title,
                                                color = colors.candidateHighlightText,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Text(
                                        text = expandedPreview,
                                        color = colors.keyLabel,
                                        fontSize = 12.sp,
                                        lineHeight = 15.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (!isPrivacyBlocked) {
                                    Spacer(modifier = Modifier.width(3.dp))

                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (item.pinned) {
                                                        colors.modifierActiveBg.copy(alpha = 0.24f)
                                                    } else {
                                                        Color.Transparent
                                                    }
                                                )
                                                .semantics(mergeDescendants = true) {
                                                    role = Role.Button
                                                    contentDescription = pinCd
                                                }
                                                .clickable {
                                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                    callbacks.onTogglePinQuickPhrase(item.id)
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = NeximeIcons.Pin,
                                                contentDescription = null,
                                                tint = if (item.pinned) colors.candidateHighlightText else colors.headerIcon,
                                                modifier = Modifier.size(12.5.dp)
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(CircleShape)
                                                .semantics(mergeDescendants = true) {
                                                    role = Role.Button
                                                    contentDescription = deleteCd
                                                }
                                                .clickable {
                                                    callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                                                    callbacks.onDeleteQuickPhrase(item.id)
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = NeximeIcons.DeleteTrash,
                                                contentDescription = null,
                                                tint = colors.headerIcon,
                                                modifier = Modifier.size(12.5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (rowPair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        }
    }
}
