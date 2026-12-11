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
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalResources

private data class QuickThemeModeSpec(
    val id: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector
)

private val QUICK_THEME_MODES = listOf(
    QuickThemeModeSpec("system", R.string.keyboard_system, NeximeIcons.AutoTheme),
    QuickThemeModeSpec("light", R.string.keyboard_light, NeximeIcons.SunLight),
    QuickThemeModeSpec("dark", R.string.keyboard_dark, NeximeIcons.MoonDark)
)

private fun quickThemeSwatchAccent(preset: NeximeColorPreset, isDark: Boolean): Color = when (preset) {
    NeximeColorPreset.DYNAMIC -> if (isDark) Color(0xFFA8C7FA) else Color(0xFF0B57D0)
    NeximeColorPreset.DEFAULT_BLUE -> if (isDark) Color(0xFF8AB4F8) else Color(0xFF1A73E8)
    NeximeColorPreset.AMOLED_BLACK -> if (isDark) Color(0xFFA8C7FA) else Color(0xFF1A1C1E)
    NeximeColorPreset.SAGE -> if (isDark) Color(0xFF8CD6B5) else Color(0xFF1C6B50)
    NeximeColorPreset.ROSE -> if (isDark) Color(0xFFFFB1C8) else Color(0xFF9C3B5C)
    NeximeColorPreset.SAND -> if (isDark) Color(0xFFE9C37E) else Color(0xFF835B1A)
    NeximeColorPreset.SLATE -> if (isDark) Color(0xFFD5D7DB) else Color(0xFF1A1C1E)
}

/**
 * In-keyboard Quick Theme & Skin Picker (`快捷换肤`) Panel:
 * - Light/Dark/System 3-way pill selector
 * - Key borders instant toggle
 * - Live color-swatch cards for all [NeximeColorPreset] options
 */
@Composable
fun NeximeQuickThemePanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    bodyHeight: Dp,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    val isCompact = bodyHeight < 176.dp
    val systemDark = isSystemInDarkTheme()
    val forceLightMode = state.themeMode.equals("light", ignoreCase = true)
    val previewDark = when (state.themeMode.lowercase()) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val closeCd = stringResource(R.string.cd_panel_close)
    val selectedCd = stringResource(R.string.cd_selected)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = if (isCompact) 3.dp else 5.dp),
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 4.dp else 6.dp)
    ) {
        // 1. Compact Header: 快捷换肤 + 按键边框 toggle + CloseX
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isCompact) 26.dp else 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = NeximeIcons.ThemePalette,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = stringResource(R.string.keyboard_quick_theme_switch),
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )

            Spacer(modifier = Modifier.weight(1f))

            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(if (state.showKeyBorders) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = uiResources.getString(R.string.keyboard_key_borders)
                        selected = state.showKeyBorders
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onToggleShowKeyBorders()
                    }
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                if (state.showKeyBorders) {
                    Icon(
                        imageVector = NeximeIcons.CheckDone,
                        contentDescription = null,
                        tint = colors.modifierActiveContent,
                        modifier = Modifier.size(12.5.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.keyboard_key_borders),
                    color = if (state.showKeyBorders) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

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

        // 2. Scrollable responsive body (zero clipping at 156dp & 171dp)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val useSingleRowLandscape = maxWidth >= 460.dp || (bodyHeight < 162.dp && maxWidth >= 420.dp)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 4.dp else 6.dp)
            ) {
                if (state.isIncognito) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.incognitoBannerBg)
                            .border(0.6.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.Incognito,
                            contentDescription = null,
                            tint = colors.incognitoBannerContent,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(R.string.keyboard_private_mode_overrides_the_dark_theme_your_choice_applies_when_you_exit_private_mode),
                            color = colors.incognitoBannerContent,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // 3-way Theme Mode Segmented Pill Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isCompact) 28.dp else 32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.modifierKeyBg)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    QUICK_THEME_MODES.forEach { modeSpec ->
                        val active = state.themeMode.equals(modeSpec.id, ignoreCase = true)
                        val modeLabel = stringResource(modeSpec.labelRes)
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) colors.modifierActiveBg else Color.Transparent)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = modeLabel
                                    selected = active
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSetThemeMode(modeSpec.id)
                                },
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = modeSpec.icon,
                                contentDescription = null,
                                tint = if (active) colors.modifierActiveContent else colors.keyLabel,
                                modifier = Modifier.size(13.5.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = modeLabel,
                                color = if (active) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

                val presetRows = remember(useSingleRowLandscape) {
                    NeximeColorPreset.entries.chunked(if (useSingleRowLandscape) 4 else 3)
                }
                val cardHeight = if (useSingleRowLandscape) 46.dp else if (isCompact) 40.dp else 48.dp

                presetRows.forEach { rowPresets ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(cardHeight),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        rowPresets.forEach { preset ->
                            val presetLabel = stringResource(preset.labelRes)
                            val isSelected = state.colorPreset.equals(preset.id, ignoreCase = true)
                            val effectivePresetDark = previewDark ||
                                (preset == NeximeColorPreset.AMOLED_BLACK && !forceLightMode)
                            val previewPalette = remember(preset.id, effectivePresetDark, forceLightMode) {
                                resolveStaticThemePalette(
                                    useDark = effectivePresetDark,
                                    colorPreset = preset.id,
                                    showKeyBorders = true,
                                    isIncognito = false,
                                    forceLightOverride = forceLightMode
                                )
                            }
                            val swatchColor = quickThemeSwatchAccent(preset, effectivePresetDark)
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isSelected) {
                                            colors.modifierActiveBg.copy(alpha = 0.2f)
                                        } else {
                                            colors.letterKeyBg
                                        }
                                    )
                                    .border(
                                        width = if (isSelected) 1.3.dp else 0.6.dp,
                                        color = if (isSelected) colors.actionKeyBg else colors.divider.copy(alpha = 0.65f),
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = if (isSelected) {
                                            "$presetLabel $selectedCd"
                                        } else {
                                            presetLabel
                                        }
                                        selected = isSelected
                                    }
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onSelectColorPreset(preset.id)
                                    }
                                    .padding(horizontal = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(previewPalette.keyboardBg)
                                        .border(1.dp, swatchColor, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(swatchColor)
                                    )
                                }
                                Text(
                                    text = presetLabel,
                                    color = if (isSelected) colors.candidateHighlightText else colors.keyLabel,
                                    fontSize = if (useSingleRowLandscape) 10.5.sp else 11.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isSelected) {
                                    Icon(
                                        imageVector = NeximeIcons.CheckDone,
                                        contentDescription = null,
                                        tint = colors.candidateHighlightText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Unicode Fancy Text / Flower Font (`花漾字`) Style Picker Panel.
 */
@Composable
fun NeximeFancyTextPanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    colors: NeximeColorPalette,
    bodyHeight: Dp,
    modifier: Modifier = Modifier
) {
    val isCompact = bodyHeight < 176.dp
    val closeCd = stringResource(R.string.cd_panel_close)
    val clearFancyCd = stringResource(R.string.cd_fancy_text_clear)
    val selectedCd = stringResource(R.string.cd_selected)
    val styleRows = remember { FancyTextStyle.entries.chunked(2) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = if (isCompact) 3.dp else 5.dp),
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 4.dp else 5.dp)
    ) {
        // 1. Compact Header: 花漾字样式 + active badge + 恢复正常 + CloseX
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isCompact) 26.dp else 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = NeximeIcons.FancyText,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = stringResource(R.string.keyboard_fancy_text_style),
                color = colors.keyLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            if (state.fancyTextStyle != FancyTextStyle.OFF) {
                Box(
                    modifier = Modifier
                        .height(20.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierActiveBg.copy(alpha = 0.22f))
                        .padding(horizontal = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(state.fancyTextStyle.labelRes),
                        color = colors.candidateHighlightText,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (state.fancyTextStyle == FancyTextStyle.OFF) {
                            colors.modifierKeyBg.copy(alpha = 0.65f)
                        } else {
                            colors.pillKeyBg
                        }
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = clearFancyCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSelectFancyTextStyle(FancyTextStyle.OFF)
                    }
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_reset_to_normal),
                    color = if (state.fancyTextStyle == FancyTextStyle.OFF) {
                        colors.keyHintLabel
                    } else {
                        colors.pillKeyContent
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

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

        // 2. Scrollable 2-Column LazyColumn of all 10 FancyTextStyle entries
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            items(
                items = styleRows,
                key = { row -> row.joinToString("_") { it.id } }
            ) { rowPair ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isCompact) 40.dp else 44.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    rowPair.forEach { style ->
                        val styleLabel = stringResource(style.labelRes)
                        val stylePreview = if (style == FancyTextStyle.OFF) stringResource(R.string.settings_normal) else style.preview
                        val isSelected = state.fancyTextStyle == style
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) {
                                        colors.modifierActiveBg.copy(alpha = 0.2f)
                                    } else {
                                        colors.letterKeyBg
                                    }
                                )
                                .border(
                                    width = if (isSelected) 1.3.dp else 0.6.dp,
                                    color = if (isSelected) colors.actionKeyBg else colors.divider.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = if (isSelected) {
                                        "$styleLabel $stylePreview $selectedCd"
                                    } else {
                                        "$styleLabel $stylePreview"
                                    }
                                    selected = isSelected
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onSelectFancyTextStyle(style)
                                }
                                .padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = styleLabel,
                                color = if (isSelected) colors.candidateHighlightText else colors.keyHintLabel,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                modifier = Modifier.widthIn(min = 32.dp)
                            )
                            Text(
                                text = stylePreview,
                                color = if (isSelected) colors.candidateHighlightText else colors.keyLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Start,
                                modifier = Modifier.weight(1f)
                            )
                            if (isSelected) {
                                Icon(
                                    imageVector = NeximeIcons.CheckDone,
                                    contentDescription = null,
                                    tint = colors.candidateHighlightText,
                                    modifier = Modifier.size(13.5.dp)
                                )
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
