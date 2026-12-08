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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NeximeTwoRowIdleHeader(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    isCompact: Boolean,
    hasHiddenAutofill: Boolean = false,
    onRestoreAutofill: (() -> Unit)? = null
) {
    val colors = LocalNeximeColors.current
    val topRowHeight = if (isCompact) 23.dp else 27.dp
    val bottomRowHeight = if (isCompact) 37.dp else 44.dp
    val chipH = if (isCompact) 19.dp else 22.dp
    val chipFontSp = if (isCompact) 10.sp else 11.sp

    val chipLabel = when (state.inputLanguage) {
        NeximeInputLanguage.ENGLISH -> "En"
        NeximeInputLanguage.JAPANESE -> "日"
        NeximeInputLanguage.CHINESE -> state.schema.shortName
    }
    val isSchemaPanelOpen = state.overlayPanel == NeximeOverlayPanel.QUICK_SCHEMAS
    val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
    val suggestion = if (isPrivacyBlocked) null else state.clipboardSuggestion
    val smartEntities = if (isPrivacyBlocked) emptyList() else state.smartClipEntities
    val undoLabel = state.undoChipLabel
    val isFancyActive = state.fancyTextStyle != FancyTextStyle.OFF
    val showLatexReturnChip = state.latexReturnChipVisible && state.overlayPanel != NeximeOverlayPanel.LATEX

    val globeCd = stringResource(R.string.cd_key_globe)
    val restoreCd = stringResource(R.string.cd_toolbar_restore)
    val closeCd = stringResource(R.string.cd_panel_close)
    val dismissSmartChipsCd = stringResource(R.string.cd_dismiss_smart_chips)
    val clipCd = stringResource(R.string.cd_toolbar_clipboard)
    val fancyClearCd = stringResource(R.string.cd_fancy_text_clear)
    val enModeToggleCd = stringResource(R.string.cd_en_mode_toggle)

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

                // [中/En] Schema pill
                Box(
                    modifier = Modifier
                        .height(chipH)
                        .widthIn(min = 28.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (isSchemaPanelOpen) colors.modifierActiveBg else colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = globeCd
                        }
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onSetOverlayPanel(
                                    if (isSchemaPanelOpen) NeximeOverlayPanel.NONE else NeximeOverlayPanel.QUICK_SCHEMAS
                                )
                            },
                            onLongClick = {
                                callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                callbacks.onToggleLanguage()
                            }
                        )
                        .padding(horizontal = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "$chipLabel ▾",
                        color = if (isSchemaPanelOpen) colors.modifierActiveContent else colors.pillKeyContent,
                        fontSize = chipFontSp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                // [词汇/字母] English mode toggle pill
                if (state.englishMode) {
                    val isLetterMode = state.englishLetterMode
                    Box(
                        modifier = Modifier
                            .height(chipH)
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isLetterMode) colors.modifierActiveBg.copy(alpha = 0.24f) else colors.pillKeyBg
                            )
                            .border(
                                width = if (isLetterMode) 0.8.dp else 0.55.dp,
                                color = if (isLetterMode) colors.candidateHighlightText.copy(alpha = 0.72f) else colors.divider.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(50)
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = enModeToggleCd
                                selected = isLetterMode
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onToggleEnglishInputMode()
                            }
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isLetterMode) "字母" else "词汇",
                            color = if (isLetterMode) colors.candidateHighlightText else colors.pillKeyContent,
                            fontSize = chipFontSp,
                            fontWeight = if (isLetterMode) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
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
                                    contentDescription = "返回 LaTeX 公式键盘"
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                                }
                                .padding(start = 6.dp, end = 3.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "∑公式",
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
                                    contentDescription = "关闭 LaTeX 快捷返回"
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
                                contentDescription = "$fancyClearCd ${state.fancyTextStyle.label}"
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
                            text = state.fancyTextStyle.label,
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
                                        contentDescription = entity.label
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
                                    text = entity.label,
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
                                        contentDescription = "粘贴全文"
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
                                    text = "粘贴全文",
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
                        val normalized = remember(suggestion.id, suggestion.text, suggestion.isImage) {
                            if (suggestion.isImage) {
                                suggestion.text.ifEmpty { "图片" }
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
