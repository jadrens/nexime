package dev.nexime.ime

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalResources

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NeximeTwoRowIdleHeader(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    isCompact: Boolean,
    hasHiddenAutofill: Boolean = false,
    onRestoreAutofill: (() -> Unit)? = null
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val topRowHeight = if (isCompact) 23.dp else 27.dp
    val bottomRowHeight = if (isCompact) 37.dp else 44.dp
    val chipH = if (isCompact) 19.dp else 22.dp
    val chipFontSp = if (isCompact) 10.sp else 11.sp

    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val suggestion = if (isPrivacyBlocked) null else state.clipboardSuggestion
    val smartEntities = if (isPrivacyBlocked) emptyList() else state.smartClipEntities
    val undoLabel = state.undoChipLabel
    val isFancyActive = state.fancyTextStyle != FancyTextStyle.OFF
    val showLatexReturnChip = state.latexReturnChipVisible && state.overlayPanel != NeximeOverlayPanel.LATEX

    val restoreCd = stringResource(R.string.cd_toolbar_restore)
    val closeCd = stringResource(R.string.cd_panel_close)
    val dismissSmartChipsCd = stringResource(R.string.cd_dismiss_smart_chips)
    val clipCd = stringResource(R.string.cd_toolbar_clipboard)
    val fancyLabel = stringResource(state.fancyTextStyle.labelRes)
    val fancyClearCd = stringResource(R.string.cd_fancy_text_clear)

    if (!state.isIncognito && !isFancyActive && !showLatexReturnChip &&
        undoLabel == null && smartEntities.isEmpty() && suggestion == null
    ) {
        NeximeIdleToolbar(
            state = state,
            callbacks = callbacks,
            hasHiddenAutofill = hasHiddenAutofill,
            onRestoreAutofill = onRestoreAutofill,
            isCompactSubRow = isCompact
        )
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top Sub-Row (27.dp / 23.dp compact): context status & proactive quick pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(topRowHeight)
                .padding(horizontal = 6.dp),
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
                if (state.isIncognito) {
                    NeximeIncognitoBadgePill()
                }

                // [∑公式] Sticky LaTeX return pill
                if (showLatexReturnChip) {
                    Row(
                        modifier = Modifier
                            .height(chipH)
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                            .border(0.75.dp, colors.candidateHighlightText.copy(alpha = 0.7f), RoundedCornerShape(50)),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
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
                                .padding(start = 6.dp, end = 3.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.keyboard_math),
                                color = colors.candidateHighlightText,
                                fontSize = chipFontSp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(18.dp)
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
                                modifier = Modifier.size(10.dp)
                            )
                        }
                    }
                }

                // [花漾字] Active FancyText pill
                if (isFancyActive) {
                    Row(
                        modifier = Modifier
                            .height(chipH)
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
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.FancyText,
                            contentDescription = null,
                            tint = colors.candidateHighlightText,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = fancyLabel,
                            color = colors.candidateHighlightText,
                            fontSize = chipFontSp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                // Proactive Undo / Smart Clip Entities (+ 粘贴全文) / Clipboard Suggestion
                when {
                    undoLabel != null -> {
                        Row(
                            modifier = Modifier
                                .height(chipH)
                                .clip(RoundedCornerShape(50))
                                .background(colors.pillKeyBg)
                                .border(0.75.dp, colors.candidateHighlightText.copy(alpha = 0.55f), RoundedCornerShape(50)),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = "$restoreCd $undoLabel"
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onUndoChipTap()
                                    }
                                    .padding(start = 7.dp, end = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.Restore,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(12.5.dp)
                                )
                                Text(
                                    text = undoLabel,
                                    color = colors.pillKeyContent,
                                    fontSize = chipFontSp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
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
                                    modifier = Modifier.size(10.dp)
                                )
                            }
                        }
                    }
                    smartEntities.isNotEmpty() -> {
                        smartEntities.forEach { entity ->
                            val label = stringResource(entity.label.resourceId, *entity.label.args.toTypedArray())
                            val isOtp = entity.kind == SmartClipEntityKind.OTP
                            Row(
                                modifier = Modifier
                                    .height(chipH)
                                    .clip(RoundedCornerShape(50))
                                    .background(if (isOtp) colors.modifierActiveBg.copy(alpha = 0.22f) else colors.pillKeyBg)
                                    .border(
                                        width = 0.75.dp,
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
                                    .padding(horizontal = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = smartClipEntityIcon(entity.kind),
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = label,
                                    color = colors.pillKeyContent,
                                    fontSize = chipFontSp,
                                    fontWeight = if (isOtp) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 140.dp)
                                )
                            }
                        }
                        if (suggestion != null &&
                            !suggestion.isImage &&
                            suggestion.text.trim().length > smartEntities.first().value.length + 2
                        ) {
                            Row(
                                modifier = Modifier
                                    .height(chipH)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .border(0.65.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(50))
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = uiResources.getString(R.string.keyboard_paste_full_text)
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onCommitClipboardClip(suggestion)
                                    }
                                    .padding(horizontal = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.PasteAction,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(11.5.dp)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_paste_full_text),
                                    color = colors.pillKeyContent,
                                    fontSize = chipFontSp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(18.dp)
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
                                modifier = Modifier.size(10.dp)
                            )
                        }
                    }
                    suggestion != null -> {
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
                                .height(chipH)
                                .clip(RoundedCornerShape(50))
                                .background(colors.pillKeyBg)
                                .border(0.75.dp, colors.candidateHighlightText.copy(alpha = 0.5f), RoundedCornerShape(50)),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = "$clipCd $normalized"
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onCommitClipboardClip(suggestion)
                                    }
                                    .padding(start = 7.dp, end = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = if (suggestion.isImage) NeximeIcons.ImagePhoto else NeximeIcons.Clipboard,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = normalized,
                                    color = colors.pillKeyContent,
                                    fontSize = chipFontSp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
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
                                    modifier = Modifier.size(10.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.divider.copy(alpha = 0.5f))
        )

        // Bottom Sub-Row (44.dp / 37.dp compact): full spacious idle toolbar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(bottomRowHeight)
        ) {
            NeximeIdleToolbar(
                state = state,
                callbacks = callbacks,
                hasHiddenAutofill = hasHiddenAutofill,
                onRestoreAutofill = onRestoreAutofill,
                omitStatusChipsMovedToTopRow = true,
                isCompactSubRow = isCompact
            )
        }
    }
}
