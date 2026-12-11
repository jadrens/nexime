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
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalResources

private enum class ClipboardCategoryFilter(@StringRes val labelRes: Int) {
    ALL(R.string.keyboard_all),
    PINNED(R.string.keyboard_pinned),
    IMAGES(R.string.keyboard_image),
    SMART(R.string.keyboard_links_and_codes)
}


/**
 * Minimalist Icon-First Clipboard & Pinned Phrases Panel (`NeximeOverlayPanel.CLIPBOARD`):
 * - Privacy-hardened: blocks system clipboard reads and history display in Incognito/Password fields
 * - Smart category filter tabs (`全部`, `置顶`, `图片`, `链接·验证码`) with live counts
 * - Inline Big-Bang (`分词`) chip overlay & full-text preview card
 * - Multi-select batch edit mode: batch pin & batch delete with crisp CheckCircle selection overlays
 * - Icon-only top action bar: Clipboard badge + count, Multi-select, Add (+), Paste, Clear-unpinned, Back
 * - Compact quick-pin strip + inline phrase drawer (with direct ASCII mini-keyboard + Settings jump)
 * - 2-column scrollable clip cards with 1-tap commit, Big-Bang, Expand, Pin, and Delete icons
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NeximeClipboardPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier,
    onOpenClipboardSettings: () -> Unit = NoOpPanelSettingsCallback
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val isCompact = bodyHeight < 176.dp
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val showInlineAdderState = remember(isPrivacyBlocked) { mutableStateOf(false) }
    var showInlineAdder by showInlineAdderState
    val showClipMiniKeyboardState = remember(isPrivacyBlocked) { mutableStateOf(false) }
    var showClipMiniKeyboard by showClipMiniKeyboardState
    val phraseDraftState = remember(isPrivacyBlocked) { mutableStateOf("") }
    var phraseDraft by phraseDraftState
    var selectedFilter by remember(isPrivacyBlocked) { mutableStateOf(ClipboardCategoryFilter.ALL) }
    val bigBangClipState = remember(isPrivacyBlocked) { mutableStateOf<ClipboardClipItem?>(null) }
    var bigBangClip by bigBangClipState
    val expandedPreviewClipState = remember(isPrivacyBlocked) { mutableStateOf<ClipboardClipItem?>(null) }
    var expandedPreviewClip by expandedPreviewClipState

    val backCd = stringResource(R.string.cd_panel_back)
    val closeCd = stringResource(R.string.cd_panel_close)
    val multiSelectCd = stringResource(R.string.cd_panel_clipboard_multiselect)
    val clipboardAddCd = stringResource(R.string.kb_clipboard_add)
    val deleteCd = stringResource(R.string.cd_panel_clipboard_delete)
    val incognitoBannerCd = stringResource(R.string.cd_incognito_banner)
    val clipReadSystemCd = stringResource(R.string.cd_clip_read_system)
    val clipClearDraftCd = stringResource(R.string.cd_clip_clear_draft)
    val clipSavePhraseCd = stringResource(R.string.cd_clip_save_phrase)
    val clipCloseBuilderCd = stringResource(R.string.cd_clip_close_builder)
    val clipBigBangCd = stringResource(R.string.cd_clip_big_bang)
    val bigBangPasteCd = stringResource(R.string.cd_big_bang_paste)
    val bigBangSelectAllCd = stringResource(R.string.cd_big_bang_select_all)
    val bigBangInvertCd = stringResource(R.string.cd_big_bang_invert)

    val hasUnpinned = remember(state.clipboardItems) {
        state.clipboardItems.any { !it.pinned }
    }
    val smartEntityClipIds = remember(state.clipboardItems, isPrivacyBlocked) {
        if (isPrivacyBlocked) {
            emptySet()
        } else {
            state.clipboardItems
                .filter { !it.isImage && SmartClipEntityExtractor.extract(it.text).isNotEmpty() }
                .map { it.id }
                .toSet()
        }
    }
    val pinnedCount = remember(state.clipboardItems) { state.clipboardItems.count { it.pinned } }
    val imageCount = remember(state.clipboardItems) { state.clipboardItems.count { it.isImage } }
    val smartCount = smartEntityClipIds.size
    val filteredClips = remember(state.clipboardItems, selectedFilter, smartEntityClipIds, isPrivacyBlocked) {
        if (isPrivacyBlocked) {
            emptyList()
        } else {
            when (selectedFilter) {
                ClipboardCategoryFilter.ALL -> state.clipboardItems
                ClipboardCategoryFilter.PINNED -> state.clipboardItems.filter { it.pinned }
                ClipboardCategoryFilter.IMAGES -> state.clipboardItems.filter { it.isImage }
                ClipboardCategoryFilter.SMART -> state.clipboardItems.filter { it.id in smartEntityClipIds }
            }
        }
    }
    val clipRows = remember(filteredClips) {
        filteredClips.chunked(2)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = if (isCompact) 3.dp else 4.dp),
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 3.dp else 4.dp)
    ) {
        // 1. Icon-Only Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isCompact) 26.dp else 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = if (isPrivacyBlocked) NeximeIcons.Incognito else NeximeIcons.Clipboard,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(16.dp)
            )
            if (!isPrivacyBlocked) {
                Box(
                    modifier = Modifier
                        .height(20.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .padding(horizontal = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = state.clipboardItems.size.toString(),
                        color = colors.keyLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.keyboard_privacy_protection_on),
                    color = colors.keyLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            if (!isPrivacyBlocked) {
                // Multi-select batch edit mode toggle
                if (state.clipboardItems.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.clipboardMultiSelectMode) colors.modifierActiveBg else colors.modifierKeyBg
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = multiSelectCd
                                selected = state.clipboardMultiSelectMode
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                showInlineAdder = false
                                callbacks.onToggleClipboardMultiSelect()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.SelectMultiple,
                            contentDescription = null,
                            tint = if (state.clipboardMultiSelectMode) colors.modifierActiveContent else colors.headerIcon,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                // Add quick phrase (+)
                if (!state.clipboardMultiSelectMode) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(if (showInlineAdder) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = clipboardAddCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                if (showInlineAdder) {
                                    phraseDraft = ""
                                    showClipMiniKeyboard = false
                                }
                                showInlineAdder = !showInlineAdder
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.PlusAdd,
                            contentDescription = null,
                            tint = if (showInlineAdder) colors.modifierActiveContent else colors.headerIcon,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    // Direct 1-tap System Paste
                    Box(
                        modifier = Modifier
                            .size(width = 34.dp, height = 26.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.actionKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = uiResources.getString(R.string.keyboard_paste)
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onTextContextAction("paste")
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.PasteAction,
                            contentDescription = null,
                            tint = colors.actionKeyContent,
                            modifier = Modifier.size(15.5.dp)
                        )
                    }

                    if (hasUnpinned) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = deleteCd
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onClearUnpinnedClips()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.DeleteTrash,
                                contentDescription = null,
                                tint = colors.headerIcon,
                                modifier = Modifier.size(14.5.dp)
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(width = 34.dp, height = 26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = backCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        if (state.clipboardMultiSelectMode) {
                            callbacks.onToggleClipboardMultiSelect()
                        }
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.ArrowBack,
                    contentDescription = null,
                    tint = colors.pillKeyContent,
                    modifier = Modifier.size(15.5.dp)
                )
            }
        }

        // Privacy shield screen when in Incognito or Password mode (never reads or displays clipboard)
        if (isPrivacyBlocked) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        contentDescription = incognitoBannerCd
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 20.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(colors.incognitoBannerBg)
                            .border(1.dp, colors.divider.copy(alpha = 0.7f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.Incognito,
                            contentDescription = null,
                            tint = colors.incognitoBannerContent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.keyboard_clipboard_history_is_paused_in_private_mode_or_password_fields),
                        color = colors.keyLabel,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = stringResource(R.string.keyboard_the_clipboard_is_not_read_and_typing_is_not_recorded_in_these_contexts),
                        color = colors.keyHintLabel,
                        fontSize = 11.5.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
            return@Column
        }

        // 1b. Inline Big-Bang Word Segmentation (`分词粘贴`) Overlay (strictly post-privacy-check)
        // 1b. Inline Big-Bang Word Segmentation (`分词粘贴`) Overlay (strictly post-privacy-check)
        val activeBigBang = bigBangClip
        if (activeBigBang != null) {
            ClipboardBigBangOverlay(
                activeBigBang = activeBigBang,
                bigBangClipState = bigBangClipState,
                callbacks = callbacks
            )
            return@Column
        }

        // 1c. Inline Expanded Full-Text Preview Card (with 1-tap 粘贴全文 & 分词 handoff)
        val previewClip = expandedPreviewClip
        if (previewClip != null) {
            ClipboardExpandedPreviewCard(
                previewClip = previewClip,
                bigBangClipState = bigBangClipState,
                expandedPreviewClipState = expandedPreviewClipState,
                callbacks = callbacks
            )
            return@Column
        }

        // 1d. Full-body Add Pinned Clip Sheet (Clipboard import + Inline ASCII mini-keyboard + Jump to Settings)
        if (showInlineAdder) {
            ClipboardInlineAdderSheet(
                isCompact = isCompact,
                phraseDraftState = phraseDraftState,
                showClipMiniKeyboardState = showClipMiniKeyboardState,
                showInlineAdderState = showInlineAdderState,
                callbacks = callbacks,
                onOpenClipboardSettings = onOpenClipboardSettings
            )
            return@Column
        }

        val showCompactScrollableChrome = isCompact && !state.clipboardMultiSelectMode && !showInlineAdder

        val renderCategoryFilterTabs: @Composable () -> Unit = {
            val tabCounts = listOf(
                ClipboardCategoryFilter.ALL to state.clipboardItems.size,
                ClipboardCategoryFilter.PINNED to pinnedCount,
                ClipboardCategoryFilter.IMAGES to imageCount,
                ClipboardCategoryFilter.SMART to smartCount
            )
            tabCounts.forEach { (tab, count) ->
                val active = selectedFilter == tab
                val tabLabel = stringResource(tab.labelRes)
                val label = if (count > 0) "$tabLabel $count" else tabLabel
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Tab
                            contentDescription = label
                            selected = active
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            selectedFilter = tab
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (active) colors.modifierActiveContent else colors.keyLabel,
                        fontSize = 10.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }

        val renderQuickPinControls: @Composable () -> Unit = {
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(colors.modifierKeyBg)
                    .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onAddPinnedClip("__PIN_SYSTEM_CLIP__")
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Pin,
                    contentDescription = null,
                    tint = colors.candidateHighlightText,
                    modifier = Modifier.size(12.5.dp)
                )
                Text(
                    text = stringResource(R.string.keyboard_favorites),
                    color = colors.keyLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

            if (!state.hasMediaPermission && !AndroidClipboardStore.hasMediaReadPermission(context)) {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg)
                        .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onRequestMediaPermission()
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.CameraCapture,
                        contentDescription = null,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = if (state.hasPartialMediaPermissionOnly) stringResource(R.string.keyboard_screenshots_full_access_required) else stringResource(R.string.keyboard_screenshot),
                        color = colors.candidateHighlightText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            PRESET_QUICK_PHRASES.forEach { preset ->
                val alreadyPinned = state.clipboardItems.any { it.text == preset && it.pinned }
                if (!alreadyPinned) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(colors.letterKeyBg)
                            .border(0.5.dp, colors.divider, RoundedCornerShape(50))
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onAddPinnedClip(preset)
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "+ $preset",
                            color = colors.keyHintLabel,
                            fontSize = 10.5.sp,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        val renderCompactChromeRow: @Composable () -> Unit = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (state.clipboardItems.isNotEmpty()) {
                    renderCategoryFilterTabs()
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(14.dp)
                            .background(colors.divider.copy(alpha = 0.7f))
                    )
                }
                renderQuickPinControls()
            }
        }

        // 2. Smart Category Filter Tabs (全部 / 置顶 / 图片 / 链接·验证码) — fixed only when not compact
        if (!isCompact && !state.clipboardMultiSelectMode && !showInlineAdder && state.clipboardItems.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                renderCategoryFilterTabs()
            }
        }

        // 3. Multi-Select Batch Action Bar OR Compact Quick-Pin Strip (non-compact) OR Inline Phrase Drawer
        if (state.clipboardMultiSelectMode) {
            val selectedCount = state.selectedClipIds.size
            val hasSelection = selectedCount > 0
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isCompact) 26.dp else 28.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.keyboard_1_d_selected, selectedCount),
                    color = colors.keyHintLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )

                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (hasSelection) colors.pillKeyBg else colors.modifierKeyBg.copy(alpha = 0.55f)
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_pin_selected)
                        }
                        .clickable(enabled = hasSelection) {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onBatchPinClipboard(true)
                        }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.Pin,
                        contentDescription = null,
                        tint = if (hasSelection) colors.candidateHighlightText else colors.keyHintLabel.copy(alpha = 0.5f),
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = stringResource(R.string.keyboard_pin_selected),
                        color = if (hasSelection) colors.pillKeyContent else colors.keyHintLabel.copy(alpha = 0.5f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (hasSelection) colors.actionKeyBg else colors.modifierKeyBg.copy(alpha = 0.55f)
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_delete_selected_1_d, selectedCount)
                        }
                        .clickable(enabled = hasSelection) {
                            callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                            callbacks.onBatchDeleteClipboard()
                        }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.DeleteTrash,
                        contentDescription = null,
                        tint = if (hasSelection) colors.actionKeyContent else colors.keyHintLabel.copy(alpha = 0.5f),
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = stringResource(R.string.keyboard_delete_selected_1_d, selectedCount),
                        color = if (hasSelection) colors.actionKeyContent else colors.keyHintLabel.copy(alpha = 0.5f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        } else if (!showInlineAdder && !isCompact) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                renderQuickPinControls()
            }
        }

        // 4. Clip History Grid or Minimalist Empty-State Icon
        if (filteredClips.isEmpty()) {
            if (showCompactScrollableChrome) {
                renderCompactChromeRow()
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.Clipboard,
                        contentDescription = null,
                        tint = colors.keyHintLabel.copy(alpha = 0.45f),
                        modifier = Modifier.size(if (isCompact) 22.dp else 28.dp)
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = if (state.clipboardItems.isEmpty()) stringResource(R.string.keyboard_clipboard_is_empty) else stringResource(R.string.keyboard_no_items_in_this_category),
                        color = colors.keyHintLabel.copy(alpha = 0.75f),
                        fontSize = 11.5.sp,
                        maxLines = 1
                    )
                    if (!state.clipboardMultiSelectMode) {
                        Spacer(modifier = Modifier.height(5.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .height(25.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = uiResources.getString(R.string.keyboard_add_pinned_clip)
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        showInlineAdder = true
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.keyboard_add_pinned_clip_2),
                                    color = colors.pillKeyContent,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .height(25.dp)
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
                                            explicitHandler = onOpenClipboardSettings
                                        )
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.keyboard_create_in_settings),
                                    color = colors.keyLabel,
                                    fontSize = 10.5.sp,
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
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 4.dp else 5.dp)
            ) {
                if (showCompactScrollableChrome) {
                    item(key = "compact_chrome") {
                        renderCompactChromeRow()
                    }
                }
                items(clipRows) { rowPair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowPair.forEach { clip ->
                            ClipboardGridCard(
                                clip = clip,
                                multiSelectMode = state.clipboardMultiSelectMode,
                                isSelected = clip.id in state.selectedClipIds,
                                onOpenBigBang = {
                                    expandedPreviewClip = null
                                    bigBangClip = clip
                                },
                                onOpenExpandPreview = {
                                    bigBangClip = null
                                    expandedPreviewClip = clip
                                },
                                callbacks = callbacks,
                                modifier = Modifier.weight(1f)
                            )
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

@Composable
private fun ClipboardGridCard(
    clip: ClipboardClipItem,
    multiSelectMode: Boolean,
    isSelected: Boolean,
    onOpenBigBang: () -> Unit,
    onOpenExpandPreview: () -> Unit,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val thumb = if (clip.isImage) rememberClipboardThumbnail(clip.imagePath, targetPx = 240) else null
    val pinCd = stringResource(R.string.cd_panel_clipboard_pin)
    val deleteCd = stringResource(R.string.cd_panel_clipboard_delete)
    val bigBangCd = stringResource(R.string.cd_clip_big_bang)
    val expandPreviewCd = stringResource(R.string.cd_clip_expand_preview)

    val cardBg = if (multiSelectMode && isSelected) {
        colors.modifierActiveBg.copy(alpha = 0.2f)
    } else {
        colors.letterKeyBg
    }
    val cardBorderColor = when {
        multiSelectMode && isSelected -> colors.actionKeyBg
        clip.pinned -> colors.candidateHighlightText.copy(alpha = 0.7f)
        else -> colors.divider.copy(alpha = 0.65f)
    }
    val cardBorderWidth = when {
        multiSelectMode && isSelected -> 1.4.dp
        clip.pinned -> 1.dp
        else -> 0.5.dp
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(cardBg)
            .border(
                width = cardBorderWidth,
                color = cardBorderColor,
                shape = RoundedCornerShape(10.dp)
            )
            .semantics {
                if (multiSelectMode) {
                    selected = isSelected
                }
            }
            .clickable {
                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                if (multiSelectMode) {
                    callbacks.onToggleClipboardSelection(clip.id)
                } else {
                    callbacks.onCommitClipboardClip(clip)
                }
            }
            .padding(start = if (clip.isImage) 5.dp else 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (clip.isImage) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(colors.modifierKeyBg),
                contentAlignment = Alignment.Center
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = clip.text,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = NeximeIcons.ImagePhoto,
                        contentDescription = clip.text.ifEmpty { stringResource(R.string.keyboard_image) },
                        tint = colors.keyHintLabel,
                        modifier = Modifier.size(22.dp)
                    )
                }
                val badgeText = when {
                    clip.mimeType == "image/gif" -> stringResource(R.string.keyboard_gif_badge)
                    clip.text.contains("截图") || clip.text.contains("截屏") -> stringResource(R.string.keyboard_screenshot)
                    else -> stringResource(R.string.keyboard_image_badge)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.58f))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = badgeText,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = clip.text.replace(Regex("\\s+"), " ").trim(),
                    color = colors.keyLabel,
                    fontSize = 12.5.sp,
                    lineHeight = 15.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!multiSelectMode && clip.text.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .height(19.dp)
                                .clip(RoundedCornerShape(50))
                                .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = bigBangCd
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    onOpenBigBang()
                                }
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = NeximeIcons.BigBang,
                                contentDescription = null,
                                tint = colors.candidateHighlightText,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = stringResource(R.string.keyboard_split_text),
                                color = colors.keyHintLabel,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }

                        if (clip.text.length > 36) {
                            Row(
                                modifier = Modifier
                                    .height(19.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = expandPreviewCd
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        onOpenExpandPreview()
                                    }
                                    .padding(horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.ExpandOpen,
                                    contentDescription = null,
                                    tint = colors.headerIcon,
                                    modifier = Modifier.size(10.5.dp)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_expand),
                                    color = colors.keyHintLabel,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.width(3.dp))
        if (multiSelectMode) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) colors.actionKeyBg else Color.Transparent
                    )
                    .border(
                        width = if (isSelected) 0.dp else 1.2.dp,
                        color = if (isSelected) Color.Transparent else colors.divider,
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = NeximeIcons.CheckCircle,
                        contentDescription = null,
                        tint = colors.actionKeyContent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(
                            if (clip.pinned) colors.modifierActiveBg.copy(alpha = 0.24f) else Color.Transparent
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = pinCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onTogglePinClipboardClip(clip.id)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.Pin,
                        contentDescription = null,
                        tint = if (clip.pinned) colors.candidateHighlightText else colors.headerIcon,
                        modifier = Modifier.size(13.5.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = deleteCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                            callbacks.onDeleteClipboardClip(clip.id)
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
        }
    }
}
