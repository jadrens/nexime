package dev.nexime.ime

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nexime.ime.SettingsActivity.*
import androidx.compose.ui.res.stringResource

internal fun SettingsScreenScope.buildOnboardingAndSchemaSections(): List<SettingsSectionEntry> = listOf(
    SettingsSectionEntry(
        id = "onboarding_sandbox",
        categories = setOf(SettingsCategoryTab.ALL),
        titleRes = R.string.settings_setup_typing_test,
        icon = SettingsIcons.Layout,
        keywords = "启用 默认 输入测试 沙盒 切换输入法 千韵 关于 onboarding sandbox test about nexime"
    ) {
        ImeOnboardingAndSandboxCard(
            imeEnabled = imeEnabled,
            imeDefault = imeDefault,
            sandboxText = sandboxText,
            onSandboxChange = onSandboxChange,
            onOpenSystemImeSettings = onOpenSystemImeSettings,
            onShowImePicker = onShowImePicker,
            useDarkTheme = useDarkTheme
        )
    },

    // ==================== CATEGORY 1: 方案与布局 ====================
    SettingsSectionEntry(
        id = "chinese_output",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        titleRes = R.string.settings_chinese_output_2,
        icon = NeximeIcons.Translate,
        keywords = "简体 繁体 简繁 繁简 opencc 内嵌拼音 行内拼音 preedit traditional simplified"
    ) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val prefs = remember(ctx) {
            val storage = if (ctx.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == false) {
                ctx.createDeviceProtectedStorageContext()
            } else {
                ctx
            }
            storage.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        }
        val key = NeximeInputMethodService.PREF_TRADITIONAL_CHINESE
        val traditional = remember(prefs) { mutableStateOf(prefs.getBoolean(key, false)) }
        androidx.compose.runtime.DisposableEffect(prefs) {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { updated, changed ->
                if (changed == key) traditional.value = updated.getBoolean(key, false)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        Gm3SectionCard(title = stringResource(R.string.settings_chinese_output), icon = NeximeIcons.Globe) {
            Gm3SwitchRow(
                title = stringResource(R.string.settings_traditional_chinese),
                icon = NeximeIcons.Translate,
                checked = traditional.value,
                onCheckedChange = {
                    traditional.value = it
                    prefs.edit().putBoolean(key, it).apply()
                }
            )
            Gm3SwitchRow(
                title = stringResource(R.string.settings_inline_pinyin),
                icon = NeximeIcons.InlineText,
                subtitle = stringResource(R.string.settings_show_composing_pinyin_in_the_text),
                checked = inlineComposing,
                onCheckedChange = onToggleInlineComposing
            )
        }
    },
    SettingsSectionEntry(
        id = "schema_select",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        titleRes = R.string.settings_input_schema,
        icon = NeximeIcons.Globe,
        keywords = "语言切换 中英 日语 隐藏日语 最近使用 language 输入方案 全拼 quanpin 双拼 shuangpin 微软 小鹤 自然码 搜狗 智能abc 紫光 九宫格 t9 九键 五笔 wubi 86 字根 五笔拼音"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_input_schema), icon = NeximeIcons.Globe) {
            Text(
                text = stringResource(R.string.settings_tap_the_language_key_to_rotate),
                color = cs.onSurfaceVariant,
                fontSize = 13.sp
            )
            Gm3SwitchRow(
                title = stringResource(R.string.settings_show_japanese),
                icon = NeximeIcons.Globe,
                subtitle = stringResource(R.string.settings_when_off_the_language_key_rotates),
                checked = !hideJapaneseInput,
                onCheckedChange = { shown -> onSetHideJapanese(!shown) }
            )
            Text(
                text = stringResource(R.string.settings_tap_keyboard_layout_in_the_keyboard),
                color = cs.onSurfaceVariant,
                fontSize = 13.sp
            )
        }
    },

    SettingsSectionEntry(
        id = "featured_guide",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        titleRes = R.string.settings_featured_capabilities,
        icon = SettingsIcons.Sparkle,
        keywords = "特色 速览 latex 公式 数学 希腊 矩阵 跳空 手写 handwriting 字母 词汇 英文 驼峰 代码 english 直出 翻译 translate 行内翻译 日语 韩语"
    ) {
        FeaturedCapabilitiesCard(
            toolbarOrder = resolveToolbarToolIds(toolbarOrder, hiddenToolbarTools),
            englishLetterMode = englishLetterMode,
            onPinToolToTopFive = pinToolToTopFive,
            onToggleEnglishLetterMode = onToggleEnglishLetterMode
        )
    },

    SettingsSectionEntry(
        id = "dimensions_position",
        categories = setOf(SettingsCategoryTab.SIZE_LAYOUT),
        titleRes = R.string.settings_size_position,
        icon = NeximeIcons.MoveFourWay,
        keywords = "尺寸 位置 高度 宽度 单手 悬浮 底部间距 避让手势条 手势条 水平偏移 大小 缩放 恢复默认 height width one handed float floating padding offset"
    ) {
        val dockedControlAlpha = if (floatingMode) 0.5f else 1f
        Gm3SectionCard(title = stringResource(R.string.settings_size_position), icon = NeximeIcons.MoveFourWay) {
            Gm3SwitchRow(
                title = stringResource(R.string.settings_floating_keyboard),
                icon = NeximeIcons.FloatingMode,
                subtitle = stringResource(R.string.settings_drag_the_floating_keyboard_anywhere),
                checked = floatingMode,
                onCheckedChange = onToggleFloatingMode
            )

            if (floatingMode) {
                Text(
                    text = stringResource(R.string.settings_docked_spacing_and_one_handed_offset),
                    color = cs.primary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // Docked-only Bottom Spacing & Nav Bar Inset (dimmed & disabled when floatingMode is ON)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(dockedControlAlpha),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3MetricHeader(
                    icon = NeximeIcons.BottomPadding,
                    title = stringResource(R.string.settings_bottom_spacing),
                    valueText = stringResource(R.string.settings_distance_dp, bottomPaddingDp)
                )
                Gm3IntSlider(
                    value = bottomPaddingDp,
                    onValueChange = onUpdateBottomPaddingDp,
                    valueRange = 0f..96f,
                    enabled = !floatingMode,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for ((presetDp, label) in BOTTOM_PADDING_PRESETS) {
                        Gm3PresetChip(
                            label = label,
                            active = bottomPaddingDp == presetDp,
                            onClick = { onUpdateBottomPaddingDp(presetDp) },
                            enabled = !floatingMode,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Gm3SwitchRow(
                title = stringResource(R.string.settings_keep_clear_of_the_gesture_bar),
                icon = NeximeIcons.NavBarInset,
                    checked = respectNavBarInset,
                    onCheckedChange = onToggleRespectNavBarInset,
                    enabled = !floatingMode
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // Keyboard Height (stays active & live-scaled in both docked and floating modes)
            Gm3MetricHeader(
                icon = NeximeIcons.ResizeHeight,
                title = stringResource(R.string.settings_key_height),
                valueText = stringResource(R.string.settings_percentage, keyboardHeightPercent)
            )
            Gm3IntSlider(
                value = keyboardHeightPercent,
                onValueChange = onUpdateKeyboardHeightPercent,
                valueRange = 75f..130f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((presetPct, label) in HEIGHT_PERCENT_PRESETS) {
                    Gm3PresetChip(
                        label = label,
                        active = keyboardHeightPercent == presetPct,
                        onClick = { onUpdateKeyboardHeightPercent(presetPct) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // Keyboard Width (docked-only: dimmed & disabled in floating mode)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (floatingMode) 0.5f else 1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3MetricHeader(
                    icon = NeximeIcons.ResizeWidth,
                    title = stringResource(R.string.settings_keyboard_width),
                    valueText = stringResource(R.string.settings_percentage, keyboardWidthPercent)
                )
                if (floatingMode) {
                    Text(
                        text = stringResource(R.string.settings_floating_width_adjusts_automatically_this_setting),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp
                    )
                }
                Gm3IntSlider(
                    value = keyboardWidthPercent,
                    onValueChange = onUpdateKeyboardWidthPercent,
                    valueRange = 72f..100f,
                    enabled = !floatingMode,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for ((presetWidth, label) in WIDTH_PERCENT_PRESETS) {
                        Gm3PresetChip(
                            label = label,
                            active = keyboardWidthPercent == presetWidth,
                            onClick = { onUpdateKeyboardWidthPercent(presetWidth) },
                            enabled = !floatingMode,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // Horizontal Offset X (dimmed & disabled when floatingMode is ON) + Undimmed Reset Button
            val offsetSummary = when {
                keyboardOffsetXDp > 0 -> stringResource(R.string.settings_1_d_dp_2, keyboardOffsetXDp)
                else -> stringResource(R.string.settings_distance_dp, keyboardOffsetXDp)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(dockedControlAlpha),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Gm3MetricHeader(
                    icon = NeximeIcons.SwapHoriz,
                    title = stringResource(R.string.settings_horizontal_offset),
                    valueText = offsetSummary
                )
                Gm3IntSlider(
                    value = keyboardOffsetXDp,
                    onValueChange = onUpdateKeyboardOffsetXDp,
                    valueRange = -80f..80f,
                    enabled = !floatingMode,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((presetOffset, label) in OFFSET_X_PRESETS) {
                    Gm3PresetChip(
                        label = label,
                        active = keyboardOffsetXDp == presetOffset,
                        onClick = { onUpdateKeyboardOffsetXDp(presetOffset) },
                        enabled = !floatingMode,
                        modifier = Modifier
                            .weight(1f)
                            .alpha(dockedControlAlpha)
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1.25f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(cs.surfaceVariant)
                        .border(1.dp, cs.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = resetDimensionsCd
                        }
                        .clickable(onClick = onResetKeyboardDimensions)
                        .padding(horizontal = 6.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = NeximeIcons.ResetUndo,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = stringResource(R.string.settings_reset_keyboard_dimensions),
                        color = cs.onSurfaceVariant,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // One-Handed Mode 3-Segment Icon Selector (dimmed & disabled when floatingMode is ON)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (floatingMode) 0.5f else 1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.OneHanded,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_one_handed_mode),
                        color = cs.onSurface,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(cs.surfaceVariant)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (opt in ONE_HANDED_OPTIONS) {
                        val selected = oneHandedMode == opt.id
                        val tint = if (selected) cs.onPrimaryContainer else cs.onSurface
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) cs.primaryContainer else Color.Transparent)
                                .border(
                                    width = if (selected) 1.dp else 0.dp,
                                    color = if (selected) cs.primary else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable(enabled = !floatingMode) { onSelectOneHandedMode(opt.id) }
                                .padding(horizontal = 8.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = opt.icon,
                                contentDescription = stringResource(opt.titleRes),
                                tint = tint,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(opt.titleRes),
                                color = tint,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "t9_punct",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT, SettingsCategoryTab.SIZE_LAYOUT),
        titleRes = R.string.settings_t9_left_bar_punctuation,
        icon = SettingsIcons.Keypad,
        keywords = "九宫格 t9 九键 标点 左栏 符号 排序 自定义 punctuation"
    ) {
        Gm3SectionCard(
            title = stringResource(R.string.settings_t9_left_bar_punctuation),
            icon = SettingsIcons.Keypad,
            defaultExpanded = false
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.settings_tap_punctuation_to_move_it_left),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(cs.surfaceVariant)
                        .border(0.8.dp, cs.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(50))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = resetOrderCd
                        }
                        .clickable { onUpdateT9PunctOrder(DEFAULT_T9_IDLE_PUNCTUATIONS) }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.ResetUndo,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_restore_defaults),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                t9PunctOrder.forEachIndexed { idx, sym ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(cs.primaryContainer)
                            .border(1.dp, cs.primary.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = if (idx > 0) "$sym $moveLeftCd" else sym
                            }
                            .clickable(enabled = idx > 0) {
                                val mutable = t9PunctOrder.toMutableList()
                                if (idx in 1..mutable.lastIndex) {
                                    val tmp = mutable[idx - 1]
                                    mutable[idx - 1] = mutable[idx]
                                    mutable[idx] = tmp
                                    onUpdateT9PunctOrder(mutable)
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        if (idx > 0) {
                            Icon(
                                imageVector = NeximeIcons.ChevronLeft,
                                contentDescription = null,
                                tint = cs.onPrimaryContainer.copy(alpha = 0.7f),
                                modifier = Modifier.size(11.dp)
                            )
                        }
                        Text(
                            text = sym,
                            color = cs.onPrimaryContainer,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Text(
                text = stringResource(R.string.settings_common_punctuation_tap_to_add_or),
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp
            )
            val poolRows = remember { T9_COMMON_PUNCT_POOL.chunked(7) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                poolRows.forEach { rowSyms ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowSyms.forEach { sym ->
                            val active = sym in t9PunctOrder
                            Gm3PresetChip(
                                label = sym,
                                active = active,
                                onClick = {
                                    val mutable = t9PunctOrder.toMutableList()
                                    if (active) {
                                        if (mutable.size > 1) {
                                            mutable.remove(sym)
                                            onUpdateT9PunctOrder(mutable)
                                        }
                                    } else {
                                        if (mutable.size >= 10) {
                                            mutable[mutable.lastIndex] = sym
                                        } else {
                                            mutable.add(sym)
                                        }
                                        onUpdateT9PunctOrder(mutable)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
)

@Composable
internal fun FeaturedCapabilitiesCard(
    toolbarOrder: List<String>,
    englishLetterMode: Boolean,
    onPinToolToTopFive: (String) -> Unit,
    onToggleEnglishLetterMode: (Boolean) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val topFive = remember(toolbarOrder) {
        toolbarOrder.take(5)
    }

    Gm3SectionCard(
        title = stringResource(R.string.settings_featured_capabilities),
        icon = SettingsIcons.Sparkle,
        defaultExpanded = false
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FeaturedCapabilityRow(
                icon = NeximeIcons.LatexMath,
                title = stringResource(R.string.settings_latex_keyboard),
                desc = stringResource(R.string.settings_tap_latex_in_the_toolbar_for),
                pinned = "latex" in topFive,
                pinLabel = stringResource(R.string.settings_pin_latex_to_toolbar),
                onPin = { onPinToolToTopFive("latex") }
            )
            FeaturedCapabilityRow(
                icon = NeximeIcons.Handwriting,
                title = stringResource(R.string.settings_handwriting_recognition),
                desc = stringResource(R.string.settings_tap_handwriting_in_the_toolbar_for),
                pinned = "handwriting" in topFive,
                pinLabel = stringResource(R.string.settings_pin_handwriting_to_toolbar),
                onPin = { onPinToolToTopFive("handwriting") }
            )
            FeaturedCapabilityRow(
                icon = NeximeIcons.Translate,
                title = stringResource(R.string.settings_live_inline_translation),
                desc = stringResource(R.string.settings_tap_translate_in_the_toolbar_to),
                pinned = "translate" in topFive,
                pinLabel = stringResource(R.string.settings_pin_translate_to_toolbar),
                onPin = { onPinToolToTopFive("translate") }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(cs.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.EnglishModeAbc,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_english_letter_and_word_modes),
                        color = cs.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.settings_use_letter_mode_for_code_camelcase),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp,
                        lineHeight = 14.5.sp
                    )
                }
                Gm3PresetChip(
                    label = if (englishLetterMode) stringResource(R.string.settings_current_letters) else stringResource(R.string.settings_current_words),
                    active = englishLetterMode,
                    onClick = { onToggleEnglishLetterMode(!englishLetterMode) }
                )
            }
        }
    }
}

@Composable
internal fun FeaturedCapabilityRow(
    icon: ImageVector,
    title: String,
    desc: String,
    pinned: Boolean,
    pinLabel: String,
    onPin: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(cs.surfaceVariant.copy(alpha = 0.55f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = cs.primary,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = cs.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = desc,
                color = cs.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 14.5.sp
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(if (pinned) cs.primaryContainer else cs.surface)
                .border(
                    width = 1.dp,
                    color = if (pinned) cs.primary.copy(alpha = 0.6f) else cs.outlineVariant,
                    shape = RoundedCornerShape(50)
                )
                .clickable(enabled = !pinned, onClick = onPin)
                .padding(horizontal = 9.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (pinned) stringResource(R.string.settings_pinned_to_toolbar) else pinLabel,
                color = if (pinned) cs.onPrimaryContainer else cs.primary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun ImeOnboardingAndSandboxCard(
    imeEnabled: Boolean,
    imeDefault: Boolean,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    useDarkTheme: Boolean = isSystemInDarkTheme()
) {
    val cs = MaterialTheme.colorScheme
    val readyGreenFg = if (useDarkTheme) Color(0xFF81C784) else Color(0xFF2E7D32)
    val readyGreenBg = if (useDarkTheme) {
        Color(0xFF81C784).copy(alpha = 0.14f)
    } else {
        Color(0xFF1B5E20).copy(alpha = 0.12f)
    }

    Gm3SectionCard(
        title = stringResource(R.string.settings_setup_typing_test),
        icon = SettingsIcons.Layout,
        collapsible = false
    ) {
        if (imeEnabled && imeDefault) {
            // Collapsed high-contrast green "NexIME 已就绪" pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(readyGreenBg)
                    .border(1.dp, readyGreenFg.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.CheckCircle,
                    contentDescription = null,
                    tint = readyGreenFg,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.settings_nexime_ready),
                    color = readyGreenFg,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(cs.surface)
                        .clickable(onClick = onShowImePicker)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_switch_ime),
                        color = cs.primary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        } else {
            // 2-Step Live Onboarding Banner
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OnboardingStepRow(
                    icon = NeximeIcons.SettingsGear,
                    title = stringResource(R.string.settings_enable_nexime),
                    completed = imeEnabled,
                    actionLabel = stringResource(R.string.settings_enable),
                    enabled = true,
                    useDarkTheme = useDarkTheme,
                    onClick = onOpenSystemImeSettings
                )
                OnboardingStepRow(
                    icon = NeximeIcons.SwapHoriz,
                    title = stringResource(R.string.settings_set_as_default_ime),
                    completed = imeDefault,
                    actionLabel = stringResource(R.string.settings_switch),
                    enabled = imeEnabled,
                    useDarkTheme = useDarkTheme,
                    onClick = onShowImePicker
                )
            }
        }

        OutlinedTextField(
            value = sandboxText,
            onValueChange = onSandboxChange,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            label = { Text(stringResource(R.string.settings_typing_sandbox)) },
            leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Default
            ),
            minLines = 2
        )
    }
}

@Composable
internal fun OnboardingStepRow(
    icon: ImageVector,
    title: String,
    completed: Boolean,
    actionLabel: String,
    enabled: Boolean,
    useDarkTheme: Boolean = isSystemInDarkTheme(),
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val doneColor = if (useDarkTheme) Color(0xFF81C784) else Color(0xFF2E7D32)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (completed) doneColor.copy(alpha = 0.12f) else cs.surfaceVariant.copy(alpha = 0.7f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(if (completed) doneColor else cs.primary),
            contentAlignment = Alignment.Center
        ) {
            if (completed) {
                Icon(
                    imageVector = NeximeIcons.CheckDone,
                    contentDescription = null,
                    tint = if (useDarkTheme) Color(0xFF0F2912) else Color.White,
                    modifier = Modifier.size(14.dp)
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = cs.onPrimary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Text(
            text = title,
            color = cs.onSurface,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        if (completed) {
            Text(
                text = stringResource(R.string.settings_done),
                color = doneColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        } else {
            Button(
                onClick = onClick,
                enabled = enabled,
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
