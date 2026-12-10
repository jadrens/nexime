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

private data class ToolboxTileSpec(
    val icon: ImageVector? = null,
    val title: String,
    val glyph: String? = null,
    val contentDescription: String = title,
    val highlighted: Boolean,
    val badgeDot: Boolean = false,
    val onClick: () -> Unit
)

/**
 * Minimalist icon-first Material 3 Toolbox & Toolbar-Icon Reorder Panel (`NeximeOverlayPanel.TOOLBOX`):
 * - Slim icon-only action header (reorder toggle, reset, close)
 * - Responsive 4x3 / 6x2 Material 3 squircle/circle icon tiles with crisp 2-char labels
 */
@Composable
fun NeximeToolboxPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val resetOrderCd = stringResource(R.string.cd_reset_order)
    val doneReorderingCd = stringResource(R.string.cd_done_reordering)
    val reorderToolbarCd = stringResource(R.string.cd_reorder_toolbar)
    val closeToolboxCd = stringResource(R.string.cd_close_toolbox)
    val moveLeftCd = stringResource(R.string.cd_move_left)
    val moveRightCd = stringResource(R.string.cd_move_right)
    var reorderMode by remember { mutableStateOf(false) }
    var selectedSwapIndex by remember { mutableIntStateOf(-1) }

    val fullOrder = remember(state.toolbarOrder) {
        resolveFullToolbarOrder(state.toolbarOrder)
    }

    LaunchedEffect(fullOrder) {
        selectedSwapIndex = -1
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        val isNarrow = maxWidth < 310.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (isNarrow) 5.dp else 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (reorderMode && bodyHeight < 176.dp) 3.dp else 5.dp)
        ) {
            // Slim icon-only header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (reorderMode) NeximeIcons.SwapHoriz else NeximeIcons.AppsGrid,
                    contentDescription = null,
                    tint = colors.candidateHighlightText,
                    modifier = Modifier.size(16.dp)
                )
                if (reorderMode) {
                    Box(
                        modifier = Modifier
                            .height(20.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.modifierActiveBg.copy(alpha = 0.2f))
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "常驻 1–5",
                            color = colors.candidateHighlightText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                if (reorderMode) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = resetOrderCd
                            }
                            .clickable {
                                callbacks.onKeyPressHaptic()
                                selectedSwapIndex = -1
                                callbacks.onUpdateToolbarOrder(
                                    resolveFullToolbarOrder(DEFAULT_NEXIME_TOOLBAR_ORDER)
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.ResetUndo,
                            contentDescription = null,
                            tint = colors.headerIcon,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(width = 34.dp, height = 26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (reorderMode) colors.actionKeyBg else colors.modifierKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = if (reorderMode) doneReorderingCd else reorderToolbarCd
                        }
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            selectedSwapIndex = -1
                            reorderMode = !reorderMode
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (reorderMode) NeximeIcons.CheckDone else NeximeIcons.SwapHoriz,
                        contentDescription = null,
                        tint = if (reorderMode) colors.actionKeyContent else colors.headerIcon,
                        modifier = Modifier.size(15.5.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(width = 34.dp, height = 26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = closeToolboxCd
                        }
                        .clickable {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.pillKeyContent,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            if (reorderMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.composingPopupBg)
                        .border(0.6.dp, colors.candidateHighlightText.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
                        .padding(horizontal = if (isNarrow) 6.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "前 5 项常驻候选栏顶部 · 点击两项互换位置",
                        color = colors.candidateHighlightText,
                        fontSize = if (isNarrow) 10.sp else 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (selectedSwapIndex >= 0) {
                        Text(
                            text = "已选 #${selectedSwapIndex + 1}",
                            color = colors.keyLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

        if (!reorderMode) {
            val isT9Active = usesChineseT9(state.inputLanguage, state.inputMode, state.layer, state.schema.type)
            val isPrivacyBlocked = state.isIncognito || state.inputMode == NeximeInputMode.PASSWORD
            val toolHandwritingCd = stringResource(R.string.cd_tool_handwriting)
            val toolQuickPhrasesCd = stringResource(R.string.cd_tool_quick_phrases)
            val toolTranslateCd = stringResource(R.string.cd_tool_translate)
            val toolFancyTextCd = stringResource(R.string.cd_tool_fancy_text)
            val toolThemePickerCd = stringResource(R.string.cd_tool_theme_picker)
            val toolLatexTitle = stringResource(R.string.kb_tool_latex)
            val toolTwoRowTitle = stringResource(R.string.kb_tool_two_row)
            val toolEnModeTitle = stringResource(
                if (state.englishLetterMode) R.string.kb_tool_en_mode_letter else R.string.kb_tool_en_mode_word
            )
            val toolEnModeCd = stringResource(R.string.cd_en_mode_toggle)
            val tileSpecs = listOf(
                ToolboxTileSpec(
                    icon = NeximeIcons.Globe,
                    title = "语言与方案",
                    highlighted = false,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.QUICK_SCHEMAS)
                    }
                ),
                ToolboxTileSpec(
                    title = if (state.traditionalChinese) "繁體中文" else "简体中文",
                    glyph = "简↔繁",
                    contentDescription = if (state.traditionalChinese) "简繁切换，当前繁體中文" else "简繁切换，当前简体中文",
                    highlighted = state.traditionalChinese,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleChineseScript()
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.Mic,
                    title = "语音",
                    highlighted = state.voiceState.status == VoiceStatus.LISTENING,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onVoiceMicTap()
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.Clipboard,
                    title = "剪贴",
                    highlighted = false,
                    badgeDot = !isPrivacyBlocked && state.clipboardItems.isNotEmpty(),
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.CLIPBOARD)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.QuickPhrases,
                    title = "常用语",
                    contentDescription = toolQuickPhrasesCd,
                    highlighted = state.overlayPanel == NeximeOverlayPanel.QUICK_PHRASES,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.QUICK_PHRASES)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.Handwriting,
                    title = "手写",
                    contentDescription = toolHandwritingCd,
                    highlighted = state.overlayPanel == NeximeOverlayPanel.HANDWRITING,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.HANDWRITING)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.Translate,
                    title = "翻译",
                    contentDescription = toolTranslateCd,
                    highlighted = !isPrivacyBlocked && state.inlineTranslateActive,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        if (!isPrivacyBlocked) {
                            callbacks.onToggleInlineTranslate()
                        }
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.FancyText,
                    title = "花漾字",
                    contentDescription = toolFancyTextCd,
                    highlighted = state.fancyTextStyle != FancyTextStyle.OFF,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.FANCY_TEXT)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.ThemePalette,
                    title = "主题",
                    contentDescription = toolThemePickerCd,
                    highlighted = state.overlayPanel == NeximeOverlayPanel.THEME_PICKER,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.THEME_PICKER)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.CursorEdit,
                    title = "编辑",
                    highlighted = state.selectionLockActive,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.TEXT_EDIT)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.MoveFourWay,
                    title = "尺寸",
                    highlighted = state.keyboardWidthPercent < 100 || state.keyboardOffsetXDp != 0,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.RESIZE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.EmojiSmile,
                    title = "表情",
                    highlighted = false,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.EMOJI_KAOMOJI)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.SymbolsOmega,
                    title = "符号",
                    highlighted = false,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.FULL_SYMBOLS)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.LatexMath,
                    title = toolLatexTitle,
                    highlighted = state.overlayPanel == NeximeOverlayPanel.LATEX,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.TwoRowSplit,
                    title = toolTwoRowTitle,
                    highlighted = state.twoRowCandidateMode,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleTwoRowCandidateMode()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.EnglishModeAbc,
                    title = toolEnModeTitle,
                    contentDescription = toolEnModeCd,
                    highlighted = state.englishLetterMode,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleEnglishInputMode()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.Grid9,
                    title = "九键",
                    highlighted = isT9Active,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleT9Layout()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.FloatingMode,
                    title = "悬浮",
                    highlighted = state.floatingMode,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleFloatingMode()
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.OneHanded,
                    title = "单手",
                    highlighted = state.oneHandedMode != "off",
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        val next = when (state.oneHandedMode) {
                            "off" -> "right"
                            "right" -> "left"
                            else -> "off"
                        }
                        callbacks.onSetOneHandedMode(next)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    }
                ),
                ToolboxTileSpec(
                    icon = NeximeIcons.SettingsGear,
                    title = "设置",
                    highlighted = false,
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        callbacks.onOpenSettings()
                    }
                )
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val narrowGrid = maxWidth < 310.dp
                val useSixCols = maxWidth >= 460.dp || (maxHeight < 175.dp && !narrowGrid)
                val cols = if (useSixCols) 6 else 4
                val iconBoxSize = when {
                    narrowGrid -> 21.dp
                    useSixCols || maxHeight <= 200.dp -> 22.dp
                    else -> 26.dp
                }
                val iconSize = when {
                    narrowGrid -> 13.5.dp
                    useSixCols || maxHeight <= 200.dp -> 14.dp
                    else -> 16.dp
                }
                val rows = tileSpecs.chunked(cols)
                val rowGap = if (narrowGrid) 4.dp else 5.dp
                val colGap = if (narrowGrid) 3.5.dp else 5.dp
                val totalGaps = rowGap * (rows.size - 1).coerceAtLeast(0)
                val tileHeight = ((maxHeight - totalGaps) / rows.size.coerceAtLeast(1))
                    .coerceAtLeast(46.dp)

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(rowGap)
                ) {
                    rows.forEach { rowTiles ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(tileHeight),
                            horizontalArrangement = Arrangement.spacedBy(colGap)
                        ) {
                            rowTiles.forEach { spec ->
                                ToolboxFeatureTile(
                                    icon = spec.icon,
                                    title = spec.title,
                                    glyph = spec.glyph,
                                    contentDescription = spec.contentDescription,
                                    highlighted = spec.highlighted,
                                    badgeDot = spec.badgeDot,
                                    iconBoxSize = iconBoxSize,
                                    iconSize = iconSize,
                                    isNarrow = narrowGrid,
                                    modifier = Modifier.weight(1f),
                                    onClick = spec.onClick
                                )
                            }
                            if (rowTiles.size < cols) {
                                Spacer(modifier = Modifier.weight((cols - rowTiles.size).toFloat()))
                            }
                        }
                    }
                }
            }
        } else {
            // Reorder Mode: scrollable 4-column grid of all toolbar tools with chevron arrows + 2-tap swap
            val rows = remember(fullOrder) { fullOrder.chunked(4) }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                rows.forEachIndexed { rowIdx, rowTools ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 4.dp else 6.dp)
                    ) {
                        rowTools.forEachIndexed { colIdx, toolId ->
                            val globalIdx = rowIdx * 4 + colIdx
                            val inTopFive = globalIdx < 5
                            val isSelected = selectedSwapIndex == globalIdx
                            val visual = resolveToolbarToolVisual(toolId, state)
                            val slotBadgeText = if (inTopFive) "常驻 #${globalIdx + 1}" else "#${globalIdx + 1}"

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        when {
                                            isSelected -> colors.modifierActiveBg.copy(alpha = 0.25f)
                                            inTopFive -> colors.letterKeyBg
                                            else -> colors.modifierKeyBg.copy(alpha = 0.72f)
                                        }
                                    )
                                    .border(
                                        width = when {
                                            isSelected -> 1.6.dp
                                            inTopFive -> 1.dp
                                            else -> 0.5.dp
                                        },
                                        color = when {
                                            isSelected -> colors.actionKeyBg
                                            inTopFive -> colors.candidateHighlightText.copy(alpha = 0.55f)
                                            else -> colors.divider
                                        },
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        if (globalIdx !in fullOrder.indices) return@clickable
                                        callbacks.onKeyPressHaptic()
                                        if (selectedSwapIndex < 0) {
                                            selectedSwapIndex = globalIdx
                                        } else if (selectedSwapIndex == globalIdx) {
                                            selectedSwapIndex = -1
                                        } else {
                                            val mutable = fullOrder.toMutableList()
                                            if (selectedSwapIndex in mutable.indices && globalIdx in mutable.indices) {
                                                val tmp = mutable[selectedSwapIndex]
                                                mutable[selectedSwapIndex] = mutable[globalIdx]
                                                mutable[globalIdx] = tmp
                                                selectedSwapIndex = -1
                                                callbacks.onUpdateToolbarOrder(mutable)
                                            } else {
                                                selectedSwapIndex = globalIdx
                                            }
                                        }
                                    }
                                    .padding(horizontal = if (isNarrow) 2.dp else 4.dp, vertical = 3.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.SpaceBetween
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(
                                            if (inTopFive) {
                                                colors.modifierActiveBg.copy(alpha = 0.22f)
                                            } else {
                                                Color.Transparent
                                            }
                                        )
                                        .padding(horizontal = if (inTopFive) (if (isNarrow) 4.dp else 6.dp) else 2.dp, vertical = 1.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = slotBadgeText,
                                        color = if (inTopFive) colors.candidateHighlightText else colors.keyHintLabel,
                                        fontSize = if (isNarrow) 9.sp else 9.5.sp,
                                        lineHeight = 11.sp,
                                        fontWeight = if (inTopFive) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }

                                if (visual != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = visual.icon,
                                            contentDescription = visual.title,
                                            tint = colors.keyLabel,
                                            modifier = Modifier.size(if (isNarrow) 13.5.dp else 16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(if (isNarrow) 2.dp else 3.dp))
                                        Text(
                                            text = visual.title,
                                            color = colors.keyLabel,
                                            fontSize = if (isNarrow) 10.sp else 11.sp,
                                            lineHeight = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(20.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val canLeft = globalIdx > 0
                                    val canRight = globalIdx < fullOrder.lastIndex
                                    val indication = LocalIndication.current
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(colors.pillKeyBg.copy(alpha = if (canLeft) 0.85f else 0.3f))
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = if (canLeft) indication else null
                                            ) {
                                                if (canLeft && globalIdx in 1..fullOrder.lastIndex) {
                                                    callbacks.onKeyPressHaptic()
                                                    val mutable = fullOrder.toMutableList()
                                                    val tmp = mutable[globalIdx - 1]
                                                    mutable[globalIdx - 1] = mutable[globalIdx]
                                                    mutable[globalIdx] = tmp
                                                    selectedSwapIndex = -1
                                                    callbacks.onUpdateToolbarOrder(mutable)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.ChevronLeft,
                                            contentDescription = moveLeftCd,
                                            tint = colors.pillKeyContent.copy(alpha = if (canLeft) 1f else 0.3f),
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(if (isNarrow) 2.5.dp else 4.dp))
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(colors.pillKeyBg.copy(alpha = if (canRight) 0.85f else 0.3f))
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = if (canRight) indication else null
                                            ) {
                                                if (canRight && globalIdx >= 0 && globalIdx + 1 <= fullOrder.lastIndex) {
                                                    callbacks.onKeyPressHaptic()
                                                    val mutable = fullOrder.toMutableList()
                                                    val tmp = mutable[globalIdx + 1]
                                                    mutable[globalIdx + 1] = mutable[globalIdx]
                                                    mutable[globalIdx] = tmp
                                                    selectedSwapIndex = -1
                                                    callbacks.onUpdateToolbarOrder(mutable)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.ChevronRight,
                                            contentDescription = moveRightCd,
                                            tint = colors.pillKeyContent.copy(alpha = if (canRight) 1f else 0.3f),
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                        if (rowTools.size < 4) {
                            Spacer(
                                modifier = Modifier
                                    .weight((4 - rowTools.size).toFloat())
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun ToolboxFeatureTile(
    icon: ImageVector?,
    title: String,
    glyph: String? = null,
    contentDescription: String = title,
    highlighted: Boolean,
    badgeDot: Boolean = false,
    iconBoxSize: Dp = 28.dp,
    iconSize: Dp = 16.5.dp,
    isNarrow: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    val bg = if (highlighted) colors.modifierActiveBg.copy(alpha = 0.2f) else colors.letterKeyBg
    val borderCol = if (highlighted) colors.actionKeyBg else colors.divider.copy(alpha = 0.5f)
    val labelFontSize = when {
        isNarrow -> 10.sp
        title.length >= 5 -> 10.5.sp
        else -> 11.sp
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(if (highlighted) 1.1.dp else 0.5.dp, borderCol, RoundedCornerShape(12.dp))
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(onClick = onClick)
            .padding(horizontal = if (isNarrow) 1.dp else 3.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Box(
                    modifier = Modifier
                        .size(width = if (glyph == null) iconBoxSize else maxOf(iconBoxSize, 34.dp), height = iconBoxSize)
                        .clip(RoundedCornerShape(if (iconBoxSize <= 24.dp) 7.dp else 9.dp))
                        .background(
                            if (highlighted) colors.actionKeyBg else colors.modifierKeyBg
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    val iconColor = if (highlighted) colors.actionKeyContent else colors.keyLabel
                    if (glyph != null) {
                        Text(
                            text = glyph,
                            color = iconColor,
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            softWrap = false,
                            maxLines = 1
                        )
                    } else if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconColor,
                            modifier = Modifier.size(iconSize)
                        )
                    }
                }
                if (badgeDot) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.actionKeyBg)
                    )
                }
            }
            Spacer(modifier = Modifier.height(if (isNarrow) 1.5.dp else 2.dp))
            Text(
                text = title,
                color = if (highlighted) colors.candidateHighlightText else colors.keyLabel,
                fontSize = labelFontSize,
                lineHeight = if (isNarrow) 11.sp else 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
