package dev.nexime.ime

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.isActive
import androidx.compose.ui.platform.LocalResources

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NeximeIdleToolbar(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    hasHiddenAutofill: Boolean = false,
    onRestoreAutofill: (() -> Unit)? = null,
    omitStatusChipsMovedToTopRow: Boolean = false,
    isCompactSubRow: Boolean = false
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val isToolboxOpen = state.overlayPanel == NeximeOverlayPanel.TOOLBOX
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val suggestion = if (isPrivacyBlocked) null else state.clipboardSuggestion
    val smartEntities = if (isPrivacyBlocked) emptyList() else state.smartClipEntities
    val undoLabel = state.undoChipLabel
    val hasProactiveCenterPill = !omitStatusChipsMovedToTopRow &&
        state.overlayPanel == NeximeOverlayPanel.NONE &&
        (undoLabel != null || smartEntities.isNotEmpty() || suggestion != null)

    var peekToolbarIcons by remember(undoLabel, smartEntities, suggestion?.id) {
        mutableStateOf(false)
    }

    val hideCd = stringResource(R.string.cd_key_hide_keyboard)
    val restoreCd = stringResource(R.string.cd_toolbar_restore)
    val closeCd = stringResource(R.string.cd_panel_close)
    val dismissSmartChipsCd = stringResource(R.string.cd_dismiss_smart_chips)
    val clipCd = stringResource(R.string.cd_toolbar_clipboard)
    val appsCd = stringResource(R.string.cd_toolbar_apps)
    val fancyLabel = stringResource(state.fancyTextStyle.labelRes)
    val fancyClearCd = stringResource(R.string.cd_fancy_text_clear)
    val isFancyActive = state.fancyTextStyle != FancyTextStyle.OFF
    val showLatexReturnChip = state.latexReturnChipVisible && state.overlayPanel != NeximeOverlayPanel.LATEX

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val rawAvailWidthDp = if (maxWidth != Dp.Infinity && maxWidth > 0.dp) maxWidth.value else 360f
        val availWidthDp = if (omitStatusChipsMovedToTopRow) {
            rawAvailWidthDp
        } else {
            (
                rawAvailWidthDp -
                    (if (state.isIncognito) 36f else 0f) -
                    (if (isFancyActive) 66f else 0f) -
                    (if (showLatexReturnChip) 64f else 0f)
                ).coerceAtLeast(0f)
        }
        val maxSlots = computeMaxVisibleToolbarSlots(availWidthDp).coerceAtLeast(1)
        val toolbarTools = resolveToolbarToolIds(state.toolbarOrder, state.hiddenToolbarTools)
            .mapNotNull { resolveToolbarToolVisual(it, state) }
        val specs = toolbarTools.associateBy { it.id }
        val slots = partitionToolbarSlots(toolbarTools.map { it.id }, maxSlots)
        val showProactivePill = hasProactiveCenterPill && !peekToolbarIcons
        val proactiveSlots = if (showProactivePill) {
            slots.visible.filter { it == "layout" || it == "handwriting" }
        } else {
            emptyList()
        }
        val overflow = if (showProactivePill) toolbarTools.map { it.id }.filterNot { it in proactiveSlots }
            else slots.overflow

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1. Far-left Toolbox circle button (or compact restore-autofill arrow)
            if (hasHiddenAutofill && onRestoreAutofill != null) {
                Box(
                    modifier = Modifier
                        .padding(start = 5.dp, end = 2.dp)
                        .size(if (isCompactSubRow) 28.dp else 32.dp)
                        .clip(CircleShape)
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = restoreCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onRestoreAutofill()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.ChevronLeft,
                        contentDescription = null,
                        tint = colors.pillKeyContent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                NeximeToolboxCircleButton(
                    active = isToolboxOpen,
                    callbacks = callbacks,
                    buttonSize = if (isCompactSubRow) 30.dp else 36.dp
                )
            }

            proactiveSlots.forEach { id ->
                NeximeToolbarToolButton(specs.getValue(id), state, callbacks)
            }

            if (!omitStatusChipsMovedToTopRow) {
                // 2. Incognito visual indicator badge when Incognito is active
                if (state.isIncognito) {
                    NeximeIncognitoBadgePill()
                    Spacer(modifier = Modifier.width(3.dp))
                }

                // 3b. Active Fancy Text (`花漾字`) compact tonal pill (tap turns off, long-press opens style picker)
                if (isFancyActive) {
                    Row(
                        modifier = Modifier
                            .padding(end = 3.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                            .border(0.75.dp, colors.candidateHighlightText.copy(alpha = 0.65f), RoundedCornerShape(50))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "$fancyClearCd $fancyLabel"
                            }
                            .combinedClickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSelectFancyTextStyle(FancyTextStyle.OFF)
                                },
                                onLongClick = {
                                    callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.FANCY_TEXT)
                                }
                            )
                            .padding(horizontal = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.FancyText,
                            contentDescription = null,
                            tint = colors.candidateHighlightText,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = fancyLabel,
                            color = colors.candidateHighlightText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                // 3c. Sticky 1-tap "∑ 公式" return pill after exiting LaTeX panel so switching between prose/letters & LaTeX is 1 tap
                if (showLatexReturnChip) {
                    Row(
                        modifier = Modifier
                            .padding(end = 3.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                            .border(0.8.dp, colors.candidateHighlightText.copy(alpha = 0.7f), RoundedCornerShape(50)),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxHeight()
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_return_to_latex_keyboard)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                                }
                                .padding(start = 7.dp, end = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.keyboard_math),
                                color = colors.candidateHighlightText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_dismiss_latex_shortcut)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onDismissLatexReturnChip()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.CloseX,
                                contentDescription = null,
                                tint = colors.headerIcon,
                                modifier = Modifier.size(10.5.dp)
                            )
                        }
                    }
                }
            }

            // 4. Center area: Undo/Restore chip -> Smart Clip entities -> Clipboard suggestion -> Toolbar slots
            if (hasProactiveCenterPill && !peekToolbarIcons) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Compact expand button to toggle back to toolbar icons (Material 3 pattern)
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(colors.modifierKeyBg.copy(alpha = 0.7f))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = appsCd
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                peekToolbarIcons = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.ChevronRight,
                            contentDescription = null,
                            tint = colors.headerIcon,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    when {
                        undoLabel != null -> {
                            val previewText = remember(state.undoChipPreview) {
                                val raw = state.undoChipPreview?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                                if (raw.isEmpty()) {
                                    ""
                                } else {
                                    val cpCount = raw.codePointCount(0, raw.length)
                                    if (cpCount > 10) {
                                        val endOffset = raw.offsetByCodePoints(0, 10)
                                        "${raw.substring(0, endOffset)}…"
                                    } else {
                                        raw
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .border(
                                        width = 0.85.dp,
                                        color = colors.candidateHighlightText.copy(alpha = 0.55f),
                                        shape = RoundedCornerShape(50)
                                    ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .fillMaxHeight()
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = "$restoreCd $undoLabel"
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onUndoChipTap()
                                        }
                                        .padding(start = 9.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.Restore,
                                        contentDescription = null,
                                        tint = colors.candidateHighlightText,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = undoLabel,
                                        color = colors.pillKeyContent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                    if (previewText.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.keyboard_undo_preview_quote, previewText),
                                            color = colors.keyHintLabel,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = closeCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onUndoChipDismiss()
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.CloseX,
                                        contentDescription = null,
                                        tint = colors.headerIcon,
                                        modifier = Modifier.size(12.5.dp)
                                    )
                                }
                            }
                        }

                        smartEntities.isNotEmpty() -> {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .horizontalScroll(rememberScrollState()),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    smartEntities.forEach { entity ->
                                        val label = stringResource(entity.label.resourceId, *entity.label.args.toTypedArray())
                                        val isOtp = entity.kind == SmartClipEntityKind.OTP
                                        Row(
                                            modifier = Modifier
                                                .height(30.dp)
                                                .clip(RoundedCornerShape(50))
                                                .background(if (isOtp) colors.modifierActiveBg.copy(alpha = 0.22f) else colors.pillKeyBg)
                                                .border(
                                                    width = 0.8.dp,
                                                    color = colors.candidateHighlightText.copy(alpha = if (isOtp) 0.72f else 0.45f),
                                                    shape = RoundedCornerShape(50)
                                                )
                                                .semantics(mergeDescendants = true) {
                                                    role = Role.Button
                                                    contentDescription = label
                                                }
                                                .clickable {
                                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                    callbacks.onSmartClipEntityTap(entity)
                                                }
                                                .padding(horizontal = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = smartClipEntityIcon(entity.kind),
                                                contentDescription = null,
                                                tint = colors.candidateHighlightText,
                                                modifier = Modifier.size(13.5.dp)
                                            )
                                            Text(
                                                text = label,
                                                color = colors.pillKeyContent,
                                                fontSize = 11.5.sp,
                                                fontWeight = if (isOtp) FontWeight.SemiBold else FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 156.dp)
                                            )
                                        }
                                    }
                                    if (suggestion != null &&
                                        !suggestion.isImage &&
                                        suggestion.text.trim().length > smartEntities.first().value.length + 2
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .height(30.dp)
                                                .clip(RoundedCornerShape(50))
                                                .background(colors.pillKeyBg)
                                                .border(
                                                    width = 0.75.dp,
                                                    color = colors.divider.copy(alpha = 0.65f),
                                                    shape = RoundedCornerShape(50)
                                                )
                                                .semantics(mergeDescendants = true) {
                                                    role = Role.Button
                                                    contentDescription = uiResources.getString(R.string.keyboard_paste_full_text)
                                                }
                                                .clickable {
                                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                    callbacks.onCommitClipboardClip(suggestion)
                                                }
                                                .padding(horizontal = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(
                                                imageVector = NeximeIcons.PasteAction,
                                                contentDescription = null,
                                                tint = colors.candidateHighlightText,
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Text(
                                                text = stringResource(R.string.keyboard_paste_full_text),
                                                color = colors.pillKeyContent,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(colors.modifierKeyBg.copy(alpha = 0.7f))
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = dismissSmartChipsCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onDismissClipboardSuggestion(suggestion?.id.orEmpty())
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.CloseX,
                                        contentDescription = null,
                                        tint = colors.headerIcon,
                                        modifier = Modifier.size(12.5.dp)
                                    )
                                }
                            }
                        }

                        suggestion != null -> {
                            val suggestionThumb = if (suggestion.isImage) {
                                rememberClipboardThumbnail(suggestion.imagePath, targetPx = 128)
                            } else {
                                null
                            }
                            val imageLabel = stringResource(R.string.keyboard_image)
                            val normalized = remember(suggestion.id, suggestion.text, suggestion.isImage, imageLabel) {
                                if (suggestion.isImage) {
                                    suggestion.text.ifEmpty { imageLabel }
                                } else {
                                    val singleLine = suggestion.text.replace(Regex("\\s+"), " ").trim()
                                    val cpCount = singleLine.codePointCount(0, singleLine.length)
                                    if (cpCount > 14) {
                                        val endOffset = singleLine.offsetByCodePoints(0, 14)
                                        "${singleLine.substring(0, endOffset)}…"
                                    } else {
                                        singleLine
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .border(
                                        width = 0.8.dp,
                                        color = colors.candidateHighlightText.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(50)
                                    ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .fillMaxHeight()
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = "$clipCd $normalized"
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onCommitClipboardClip(suggestion)
                                        }
                                        .padding(start = if (suggestion.isImage) 4.dp else 9.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    if (suggestion.isImage) {
                                        Box(
                                            modifier = Modifier
                                                .size(width = 28.dp, height = 24.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(colors.modifierKeyBg)
                                                .border(0.5.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(6.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (suggestionThumb != null) {
                                                Image(
                                                    bitmap = suggestionThumb,
                                                    contentDescription = null,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = NeximeIcons.ImagePhoto,
                                                    contentDescription = null,
                                                    tint = colors.pillKeyContent,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    } else {
                                        Icon(
                                            imageVector = NeximeIcons.Clipboard,
                                            contentDescription = null,
                                            tint = colors.candidateHighlightText,
                                            modifier = Modifier.size(13.5.dp)
                                        )
                                    }
                                    Text(
                                        text = normalized,
                                        color = colors.pillKeyContent,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = closeCd
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onDismissClipboardSuggestion(suggestion.id)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.CloseX,
                                        contentDescription = null,
                                        tint = colors.headerIcon,
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasProactiveCenterPill && peekToolbarIcons) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(colors.pillKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = restoreCd
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    peekToolbarIcons = false
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.ChevronLeft,
                                contentDescription = null,
                                tint = colors.pillKeyContent,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                    slots.visible.forEach { id ->
                        NeximeToolbarToolButton(specs.getValue(id), state, callbacks)
                    }
                }
            }

            if (overflow.isNotEmpty()) {
                var expanded by remember(state.overlayPanel) { mutableStateOf(false) }
                Box {
                    HeaderAccessPointIconButton(
                        icon = NeximeIcons.ChevronDown,
                        contentDescription = stringResource(R.string.keyboard_more),
                        active = expanded,
                        onClick = {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            expanded = !expanded
                        }
                    )
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        overflow.forEach { id ->
                            val spec = specs.getValue(id)
                            DropdownMenuItem(
                                text = { Text(spec.title) },
                                leadingIcon = { Icon(spec.icon, contentDescription = null) },
                                onClick = {
                                    expanded = false
                                    executeToolbarToolClick(id, state, callbacks)
                                }
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .width(36.dp)
                    .fillMaxHeight()
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = hideCd
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onHideKeyboard()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.KeyboardHide,
                    contentDescription = null,
                    tint = colors.headerIcon,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
internal fun NeximeToolbarToolButton(
    spec: ToolbarToolVisual,
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    buttonSize: Dp = 34.dp
) {
    HeaderAccessPointIconButton(
        icon = spec.icon,
        contentDescription = spec.title,
        active = spec.isActive,
        showDotBadge = spec.showDotBadge,
        buttonSize = buttonSize,
        onClick = { executeToolbarToolClick(spec.id, state, callbacks) }
    )
}

@Composable
internal fun HeaderAccessPointIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    showDotBadge: Boolean = false,
    buttonSize: Dp = 34.dp,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    val bg = if (active) colors.modifierActiveBg else Color.Transparent
    val tint = if (active) colors.modifierActiveContent else colors.headerIcon
    Box(
        modifier = Modifier
            .size(buttonSize)
            .clip(CircleShape)
            .background(bg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(19.dp)
        )
        if (showDotBadge && !active) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 5.dp, end = 5.dp)
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(colors.candidateHighlightText)
            )
        }
    }
}
