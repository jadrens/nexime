package dev.nexime.ime

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.IntOffset
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import dev.nexime.ime.SettingsActivity.*
import kotlinx.coroutines.CoroutineScope

@Composable
internal fun SettingsScreenScope.HandwritingAutoCommitControls() {
    val handwritingAutoCommitEnabled = handwritingAutoCommitMs in HANDWRITING_AUTO_COMMIT_RANGE
    Gm3SwitchRow(
        title = stringResource(R.string.handwriting_auto_commit),
        icon = NeximeIcons.Handwriting,
        subtitle = stringResource(R.string.handwriting_auto_commit_delay),
        checked = handwritingAutoCommitEnabled,
        onCheckedChange = { enabled ->
            onUpdateHandwritingAutoCommitMs(if (enabled) HANDWRITING_AUTO_COMMIT_DEFAULT_MS else 0)
        }
    )
    if (handwritingAutoCommitEnabled) {
        Gm3MetricHeader(
            icon = NeximeIcons.History,
            title = stringResource(R.string.handwriting_auto_commit_delay),
            valueText = stringResource(R.string.handwriting_delay_ms, handwritingAutoCommitMs)
        )
        Gm3IntSlider(
            value = handwritingAutoCommitMs,
            onValueChange = onUpdateHandwritingAutoCommitMs,
            valueRange = HANDWRITING_AUTO_COMMIT_RANGE.first.toFloat()..HANDWRITING_AUTO_COMMIT_RANGE.last.toFloat(),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun UiLanguagePicker() {
    val activity = LocalContext.current as? SettingsActivity ?: return
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(UiLocale.selected(activity).labelRes), Modifier.weight(1f))
            SettingsLeadingIcon(NeximeIcons.ChevronDown)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            UiLanguage.entries.forEach { language ->
                DropdownMenuItem(
                    text = { Text(stringResource(language.labelRes)) },
                    onClick = {
                        expanded = false
                        UiLocale.select(activity, language)
                    }
                )
            }
        }
    }
}

internal fun SettingsScreenScope.buildAppearanceAndFeelSections(): List<SettingsSectionEntry> = listOf(
    // ==================== CATEGORY 2: 外观与手感 ====================
    SettingsSectionEntry(
        id = "ui_language",
        categories = setOf(SettingsCategoryTab.UI),
        titleRes = R.string.ui_language_title,
        icon = NeximeIcons.Globe,
        keywords = "界面语言 介面語言 表示言語 UI language"
    ) {
        Gm3SectionCard(title = stringResource(R.string.ui_language_title), icon = NeximeIcons.Globe) {
            UiLanguagePicker()
        }
    },
    SettingsSectionEntry(
        id = "number_pad_for_123",
        categories = setOf(SettingsCategoryTab.UI),
        titleRes = R.string.settings_123_number_pad,
        icon = NeximeIcons.Grid9,
        keywords = "数字键盘 數字鍵盤 テンキー number pad 123"
    ) {
        val context = LocalContext.current
        val prefs = remember(context) {
            context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        }
        val key = NeximeInputMethodService.PREF_NUMBER_PAD_FOR_123
        var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(key, false)) }
        Gm3SectionCard(
            title = stringResource(R.string.settings_123_number_pad),
            icon = NeximeIcons.Grid9
        ) {
            Gm3SwitchRow(
                title = stringResource(R.string.keyboard_number_pad),
                icon = NeximeIcons.Grid9,
                subtitle = stringResource(R.string.settings_123_number_pad_detail),
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    prefs.edit().putBoolean(key, it).apply()
                }
            )
        }
    },
    SettingsSectionEntry(
        id = "appearance_theme",
        categories = setOf(SettingsCategoryTab.UI),
        titleRes = R.string.settings_appearance_theme,
        icon = SettingsIcons.Palette,
        keywords = "外观 主题 配色 动态取色 默认蓝 纯黑 amoled 护眼 青黛绿 暮光粉 暖沙金 深色 浅色 边框 气泡 数字行 双拼韵母 五笔字根 提示 theme border wubi shuangpin"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_appearance_theme), icon = SettingsIcons.Palette) {
            SettingsEntryLabel(SettingsIcons.Palette, stringResource(R.string.settings_colors))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val isDarkPreview = when (themeMode) {
                    "dark" -> true
                    "light" -> false
                    else -> isSystemInDarkTheme()
                }
                presetRows.forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowPresets.forEach { preset ->
                            val selected = colorPreset == preset.id
                            val swatch = presetSwatchColor(preset, isDarkPreview)
                            val displayLabel = if (preset == NeximeColorPreset.AMOLED_BLACK) {
                                stringResource(R.string.settings_amoled_black_2)
                            } else {
                                stringResource(preset.settingsLabelRes)
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) cs.primaryContainer else cs.surfaceVariant.copy(alpha = 0.7f))
                                    .border(
                                        width = 1.dp,
                                        color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.4f),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .clickable { onSelectColorPreset(preset.id) }
                                    .padding(horizontal = 10.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(swatch)
                                        .border(0.7.dp, cs.outlineVariant, CircleShape)
                                )
                                Text(
                                    text = displayLabel,
                                    color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (rowPresets.size < 2) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            // Theme mode 3-segment selector
            SettingsEntryLabel(NeximeIcons.AutoTheme, stringResource(R.string.settings_theme_mode))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cs.surfaceVariant)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (opt in THEME_OPTIONS) {
                    val selected = themeMode == opt.id
                    val tint = if (selected) cs.onPrimaryContainer else cs.onSurface
                    val optTitle = stringResource(opt.titleRes)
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
                            .clickable { onSelectThemeMode(opt.id) }
                            .padding(horizontal = 6.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = opt.icon,
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = optTitle,
                            color = tint,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = stringResource(R.string.settings_key_borders),
                icon = NeximeIcons.AppsGrid,
                subtitle = stringResource(R.string.settings_turn_off_for_borderless_material_you),
                checked = showKeyBorders,
                onCheckedChange = onToggleShowKeyBorders
            )

            Gm3SwitchRow(
                title = stringResource(R.string.settings_key_popup_preview),
                icon = NeximeIcons.ExpandOpen,
                subtitle = stringResource(R.string.settings_show_an_enlarged_letter_when_a),
                checked = keyPreviewPopup,
                onCheckedChange = onToggleKeyPreviewPopup
            )

            Gm3SwitchRow(
                title = stringResource(R.string.settings_dedicated_number_row),
                icon = NeximeIcons.NumberRowIcon,
                checked = showNumberRow,
                onCheckedChange = onToggleNumberRow
            )

            Gm3SwitchRow(
                title = stringResource(R.string.settings_shuangpin_finals_and_wubi_radicals),
                icon = NeximeIcons.InlineText,
                subtitle = stringResource(R.string.settings_show_shuangpin_finals_or_wubi_86),
                checked = showShuangpinHints,
                onCheckedChange = onToggleShuangpinHints
            )
        }
    },

    SettingsSectionEntry(
        id = "toolbar_order",
        categories = setOf(SettingsCategoryTab.UI),
        titleRes = R.string.settings_customize_toolbar,
        icon = NeximeIcons.AppsGrid,
        keywords = "工具栏 toolbar 排序 显示 隐藏 顶栏 快捷工具 键盘布局 表情 剪贴板 符号 编辑 常用语 手写 翻译 语音 花漾字 latex 双行 尺寸 悬浮 九键 单手 主题 设置"
    ) {
        ToolbarOrderCard(
            toolbarOrder = toolbarOrder,
            hiddenToolbarTools = hiddenToolbarTools,
            onUpdateHiddenToolbarTools = {
                onUpdateHiddenToolbarTools(it)
                forceIdleHeaderEpoch++
            },
            onUpdateToolbarOrder = { updated ->
                onUpdateToolbarOrder(updated)
                forceIdleHeaderEpoch++
            }
        )
    },

    SettingsSectionEntry(
        id = "fancy_text",
        categories = setOf(SettingsCategoryTab.UI),
        titleRes = R.string.settings_default_fancy_text_style,
        icon = NeximeIcons.FancyText,
        keywords = "花漾字 fancy 火星文 字体 样式 圈字 粗体 斜体 全角 装饰"
    ) {
        val activeFancy = FancyTextStyle.fromId(fancyTextStyleId)
        Gm3SectionCard(title = stringResource(R.string.settings_default_fancy_text_style), icon = NeximeIcons.FancyText) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.settings_current_1_s, stringResource(activeFancy.settingsLabelRes)),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp
                )
                Text(
                    text = if (activeFancy == FancyTextStyle.OFF) stringResource(R.string.settings_normal) else activeFancy.preview,
                    color = cs.primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                fancyRows.forEach { rowStyles ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowStyles.forEach { style ->
                            val selected = activeFancy == style
                            Gm3PresetChip(
                                label = stringResource(R.string.settings_fancy_text_style_preview, stringResource(style.settingsLabelRes), if (style == FancyTextStyle.OFF) stringResource(R.string.settings_normal) else style.preview),
                                active = selected,
                                onClick = { onSelectFancyTextStyle(style.id) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (rowStyles.size < 2) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "feel_smart_typing",
        categories = setOf(SettingsCategoryTab.INPUT),
        titleRes = R.string.settings_smart_typing,
        icon = NeximeIcons.Handwriting,
        keywords = "长按 延迟 滑行 glide swipe 自动大写 双击空格 句号 标点配对 上滑 下滑 数字标点 字母 词汇 英文 驼峰 代码 english 直出"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_smart_typing), icon = NeximeIcons.Handwriting) {
            Gm3MetricHeader(
                icon = NeximeIcons.History,
                title = stringResource(R.string.settings_long_press_delay_for_symbols),
                valueText = stringResource(R.string.settings_1_d_ms, longPressDelayMs)
            )
            Gm3IntSlider(
                value = longPressDelayMs,
                onValueChange = onUpdateLongPressDelayMs,
                valueRange = 150f..600f,
                modifier = Modifier.fillMaxWidth()
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
            HandwritingAutoCommitControls()
            SmartTypingOptions()
        }
    },
    SettingsSectionEntry(
        id = "key_feedback",
        categories = setOf(SettingsCategoryTab.SOUND_VIBRATION),
        titleRes = R.string.settings_key_feedback_style,
        icon = NeximeIcons.VibrateHaptic,
        keywords = "手感 反馈 震动 振动 強度 声音 聲音 音效 音量 バイブレーション サウンド vibration sound volume haptics feedback"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_key_feedback_style), icon = NeximeIcons.VibrateHaptic) {
            val feedbackView = LocalView.current
            val canPreview = (hapticEnabled && hapticIntensity > 0) || (keySoundEnabled && keySoundVolume > 0)
            LaunchedEffect(keySoundEnabled) {
                if (keySoundEnabled) KeyFeedback.preload(feedbackView.context)
            }
            fun previewFeedback(style: KeyFeedbackStyle) {
                KeyFeedback.play(
                    feedbackView, KeyHapticKind.TAP, style,
                    if (hapticEnabled) hapticIntensity else 0,
                    if (keySoundEnabled) keySoundVolume else 0
                )
            }
            for (styles in KeyFeedbackStyle.entries.chunked(3)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (style in styles) {
                        Gm3PresetChip(
                            label = when (style) {
                                KeyFeedbackStyle.LIGHT -> stringResource(R.string.settings_light_2)
                                KeyFeedbackStyle.CRISP -> stringResource(R.string.settings_crisp)
                                KeyFeedbackStyle.HEAVY -> stringResource(R.string.settings_heavy)
                                KeyFeedbackStyle.MECHANICAL -> stringResource(R.string.settings_mechanical)
                                KeyFeedbackStyle.SOFT -> stringResource(R.string.settings_soft)
                            },
                            active = style == keyFeedbackStyle,
                            onClick = {
                                onSelectKeyFeedbackStyle(style)
                                previewFeedback(style)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Gm3PresetChip(
                label = stringResource(R.string.settings_preview_feedback),
                active = false,
                enabled = canPreview,
                onClick = { previewFeedback(keyFeedbackStyle) }
            )

            Gm3SwitchRow(
                title = stringResource(R.string.settings_key_vibration),
                icon = NeximeIcons.VibrateHaptic,
                checked = hapticEnabled,
                onCheckedChange = onToggleHaptic
            )
            if (hapticEnabled) {
                Gm3MetricHeader(
                    icon = NeximeIcons.VibrateHaptic,
                    title = stringResource(R.string.settings_vibration_strength),
                    valueText = stringResource(R.string.settings_percentage, hapticIntensity)
                )
                Gm3IntSlider(
                    value = hapticIntensity,
                    onValueChange = onUpdateHapticIntensity,
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = stringResource(R.string.settings_key_sounds),
                icon = SettingsIcons.Sound,
                checked = keySoundEnabled,
                onCheckedChange = onToggleKeySoundEnabled
            )
            if (keySoundEnabled) {
                Gm3MetricHeader(
                    icon = SettingsIcons.Sound,
                    title = stringResource(R.string.settings_key_sound_volume),
                    valueText = stringResource(R.string.settings_percentage, keySoundVolume)
                )
                Gm3IntSlider(
                    value = keySoundVolume,
                    onValueChange = onUpdateKeySoundVolume,
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }

        }
    }
)

@Composable
private fun SettingsScreenScope.SmartTypingOptions() {
    Gm3SwitchRow(
        title = stringResource(R.string.settings_glide_typing),
        icon = NeximeIcons.Handwriting,
        subtitle = stringResource(R.string.settings_swipe_across_the_english_keyboard_to),
        checked = glideTypingEnabled,
        onCheckedChange = onToggleGlideTyping
    )

    Gm3SwitchRow(
        title = stringResource(R.string.settings_auto_capitalization),
        icon = NeximeIcons.ShiftOutline,
        subtitle = stringResource(R.string.settings_capitalize_the_next_letter_after_a),
        checked = autoCapEnabled,
        onCheckedChange = onToggleAutoCap
    )

    Gm3SwitchRow(
        title = stringResource(R.string.settings_double_space_for_a_period),
        icon = NeximeIcons.SpaceBar,
        subtitle = stringResource(R.string.settings_inserts_in_english_and_in_chinese),
        checked = doubleSpacePeriod,
        onCheckedChange = onToggleDoubleSpacePeriod
    )

    Gm3SwitchRow(
        title = stringResource(R.string.settings_pair_chinese_punctuation),
        icon = NeximeIcons.SymbolsOmega,
        subtitle = stringResource(R.string.settings_insert_the_matching_closing_mark_and),
        checked = chineseAutoPair,
        onCheckedChange = onToggleChineseAutoPair
    )

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

    Gm3SwitchRow(
        title = stringResource(R.string.settings_swipe_up_for_shortcuts),
        icon = NeximeIcons.ChevronUp,
        subtitle = stringResource(R.string.settings_swipe_up_on_letter_keys_for),
        checked = flickUpEnabled,
        onCheckedChange = onToggleFlickUpEnabled
    )

    Gm3SwitchRow(
        title = stringResource(R.string.settings_swipe_down_for_capitals),
        icon = NeximeIcons.ChevronDown,
        subtitle = stringResource(R.string.settings_swipe_down_on_a_letter_key),
        checked = flickDownUppercase,
        onCheckedChange = onToggleFlickDownUppercase
    )

    Gm3SwitchRow(
        title = stringResource(R.string.settings_use_ascii_punctuation_after_numbers),
        icon = NeximeIcons.NumberRowIcon,
        subtitle = stringResource(R.string.settings_use_and_after_numbers_in_chinese),
        checked = smartDigitPunct,
        onCheckedChange = onToggleSmartDigitPunct
    )

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

    Gm3SwitchRow(
        title = stringResource(R.string.settings_english_letter_mode),
        icon = NeximeIcons.EnglishModeAbc,
        subtitle = stringResource(R.string.settings_off_word_suggestions_autocorrect_and_glide),
        checked = englishLetterMode,
        onCheckedChange = onToggleEnglishLetterMode
    )
}

@Composable
internal fun ToolbarOrderCard(
    toolbarOrder: List<String>,
    hiddenToolbarTools: Set<String>,
    onUpdateHiddenToolbarTools: (Set<String>) -> Unit,
    onUpdateToolbarOrder: (List<String>) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val fullOrder = resolveFullToolbarOrder(toolbarOrder)
    val availableOrder = fullOrder.filter { !BuildConfig.OFFLINE || (it != "voice" && it != "translate") }
    val rowHeight = 54.dp
    val rowHeightPx = with(LocalDensity.current) { rowHeight.roundToPx() }
    var draggedId by remember { mutableStateOf<String?>(null) }
    var dragDistance by remember { mutableStateOf(0f) }
    val from = availableOrder.indexOf(draggedId)
    val target = (from + (dragDistance / rowHeightPx).roundToInt()).coerceIn(availableOrder.indices)
    val move = rememberUpdatedState<(Int, Int) -> Unit> { source, destination ->
        onUpdateToolbarOrder(moveToolbarTool(fullOrder, availableOrder[source], availableOrder[destination]))
    }
    val moveUpLabel = stringResource(R.string.settings_move_up)
    val moveDownLabel = stringResource(R.string.settings_move_down)

    Gm3SectionCard(title = stringResource(R.string.settings_customize_toolbar), icon = NeximeIcons.AppsGrid) {
        Text(
            text = stringResource(R.string.settings_switch_tools_on_to_show_them),
            color = cs.onSurfaceVariant,
            fontSize = 12.sp
        )
        TextButton(onClick = {
            onUpdateToolbarOrder(resolveFullToolbarOrder(DEFAULT_NEXIME_TOOLBAR_ORDER))
            onUpdateHiddenToolbarTools(emptySet())
        }) {
            SettingsLeadingIcon(NeximeIcons.ResetUndo)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.settings_restore_defaults))
        }

        Column {
            availableOrder.forEachIndexed { index, id ->
                key(id) {
                    val (titleRes, icon) = toolbarToolMeta(id)
                    val title = titleRes?.let { stringResource(it) } ?: id
                    val rowPosition = index * rowHeightPx
                    val animatedPosition by animateIntAsState(rowPosition, tween(220), label = "toolbarPosition")
                    val rowBackground by animateColorAsState(
                        when {
                            draggedId != null && target == index -> cs.secondaryContainer
                            draggedId == id -> cs.surfaceVariant
                            else -> Color.Transparent
                        },
                        tween(150),
                        label = "toolbarHighlight"
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(rowHeight)
                            .offset { IntOffset(0, animatedPosition - rowPosition) }
                            .background(rowBackground)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .semantics {
                                    contentDescription = title
                                    customActions = buildList {
                                        if (index > 0) add(CustomAccessibilityAction(moveUpLabel) {
                                            move.value(index, index - 1)
                                            true
                                        })
                                        if (index < availableOrder.lastIndex) add(CustomAccessibilityAction(moveDownLabel) {
                                            move.value(index, index + 1)
                                            true
                                        })
                                    }
                                }
                                .pointerInput(index, rowHeightPx) {
                                    detectVerticalDragGestures(
                                        onDragStart = {
                                            draggedId = id
                                            dragDistance = 0f
                                        },
                                        onDragEnd = {
                                            val destination = (index + (dragDistance / rowHeightPx).roundToInt())
                                                .coerceIn(availableOrder.indices)
                                            draggedId = null
                                            if (destination != index) move.value(index, destination)
                                        },
                                        onDragCancel = { draggedId = null }
                                    ) { change, delta ->
                                        change.consume()
                                        dragDistance += delta
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                repeat(3) {
                                    Spacer(Modifier.width(14.dp).height(1.dp).background(cs.onSurfaceVariant))
                                }
                            }
                        }
                        SettingsLeadingIcon(icon)
                        Text(title, modifier = Modifier.weight(1f), color = cs.onSurface, fontSize = 14.sp)
                        Switch(
                            checked = id !in hiddenToolbarTools,
                            onCheckedChange = { show ->
                                onUpdateHiddenToolbarTools(if (show) hiddenToolbarTools - id else hiddenToolbarTools + id)
                            },
                            modifier = Modifier.semantics { contentDescription = title }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TranslateDirectionCard(
    selectedDirectionId: String,
    onSelectTranslateDirection: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val normalizedSelected = normalizeTranslateDirectionPref(selectedDirectionId)
    val rows = remember { TRANSLATE_DIRECTION_OPTIONS.chunked(3) }

    Gm3SectionCard(title = stringResource(R.string.settings_default_inline_translation), icon = NeximeIcons.Translate) {
        Text(
            text = stringResource(R.string.settings_choose_the_default_direction_for_toolbar),
            color = cs.onSurfaceVariant,
            fontSize = 12.sp,
            lineHeight = 16.sp
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { rowOpts ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    rowOpts.forEach { (dirId, label) ->
                        Gm3PresetChip(
                            label = stringResource(label),
                            active = normalizedSelected == dirId,
                            onClick = { onSelectTranslateDirection(dirId) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (rowOpts.size < 3) {
                        Spacer(modifier = Modifier.weight((3 - rowOpts.size).toFloat()))
                    }
                }
            }
        }
    }
}

@Composable
internal fun QuickPhrasesManageCard(
    phrases: List<QuickPhraseItem>,
    onAddPhrase: (QuickPhraseCategory, String, String) -> Unit,
    onUpdatePhrase: (String, QuickPhraseCategory?, String, String) -> Unit,
    onTogglePin: (String) -> Unit,
    onRemovePhrase: (String) -> Unit,
    onRequestResetDefaults: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    var filterCategory by rememberSaveable { mutableStateOf<String>("all") }
    var draftCategory by rememberSaveable { mutableStateOf(QuickPhraseCategory.CUSTOM.id) }
    var draftTitle by rememberSaveable { mutableStateOf("") }
    var draftContent by rememberSaveable { mutableStateOf("") }
    var editingPhraseId by rememberSaveable { mutableStateOf<String?>(null) }

    val visiblePhrases = remember(phrases, filterCategory) {
        if (filterCategory == "all") {
            phrases
        } else {
            val cat = QuickPhraseCategory.fromId(filterCategory)
            phrases.filter { it.category == cat }
        }
    }

    fun submitDraft() {
        val cleanContent = draftContent.trim()
        if (cleanContent.isEmpty()) return
        val cat = QuickPhraseCategory.fromId(draftCategory)
        val editId = editingPhraseId
        if (editId != null) {
            onUpdatePhrase(editId, cat, draftTitle.trim(), cleanContent)
            editingPhraseId = null
        } else {
            onAddPhrase(cat, draftTitle.trim(), cleanContent)
        }
        draftTitle = ""
        draftContent = ""
        focusManager.clearFocus()
    }

    Gm3SectionCard(title = stringResource(R.string.settings_quick_phrases), icon = NeximeIcons.QuickPhrases) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.settings_available_placeholders_date_cn_date_time),
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f)
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(cs.surfaceVariant)
                    .border(0.8.dp, cs.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(50))
                    .clickable(onClick = onRequestResetDefaults)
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

        // Category selector for adding / editing
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            QuickPhraseCategory.entries.forEach { cat ->
                Gm3PresetChip(
                    label = stringResource(cat.settingsLabelRes),
                    active = draftCategory == cat.id,
                    onClick = { draftCategory = cat.id },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = draftTitle,
                onValueChange = { if (it.length <= 32) draftTitle = it },
                modifier = Modifier.weight(0.36f),
                shape = RoundedCornerShape(12.dp),
                label = { Text(stringResource(R.string.settings_title_optional), fontSize = 11.5.sp) },
                leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                placeholder = { Text(stringResource(R.string.settings_e_g_delivery_address), fontSize = 11.5.sp) },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Next
                ),
                singleLine = true
            )
            OutlinedTextField(
                value = draftContent,
                onValueChange = { if (it.length <= 500) draftContent = it },
                modifier = Modifier.weight(0.64f),
                shape = RoundedCornerShape(12.dp),
                label = { Text(if (editingPhraseId != null) stringResource(R.string.settings_edit_quick_phrase) else stringResource(R.string.settings_quick_phrase_text), fontSize = 11.5.sp) },
                leadingIcon = { SettingsLeadingIcon(NeximeIcons.QuickPhrases) },
                placeholder = { Text(stringResource(R.string.settings_enter_a_reply_address_or_template), fontSize = 11.5.sp) },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = { submitDraft() }
                ),
                singleLine = true
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (editingPhraseId != null) {
                OutlinedButton(
                    onClick = {
                        editingPhraseId = null
                        draftTitle = ""
                        draftContent = ""
                    },
                    modifier = Modifier.weight(0.38f),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Text(stringResource(R.string.settings_cancel_editing), fontSize = 12.5.sp)
                }
            }
            Button(
                onClick = { submitDraft() },
                enabled = draftContent.trim().isNotEmpty(),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(22.dp)
            ) {
                Icon(
                    imageVector = if (editingPhraseId != null) NeximeIcons.CheckDone else NeximeIcons.PlusAdd,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (editingPhraseId != null) stringResource(R.string.settings_save_changes) else stringResource(R.string.settings_add_quick_phrase),
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

        // Filter bar for browsing saved phrases
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Gm3PresetChip(
                label = stringResource(R.string.settings_all_1_d, phrases.size),
                active = filterCategory == "all",
                onClick = { filterCategory = "all" }
            )
            QuickPhraseCategory.entries.forEach { cat ->
                val count = phrases.count { it.category == cat }
                Gm3PresetChip(
                    label = stringResource(R.string.settings_1_s_2_d, stringResource(cat.settingsLabelRes), count),
                    active = filterCategory == cat.id,
                    onClick = { filterCategory = cat.id }
                )
            }
        }

        if (visiblePhrases.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_no_quick_phrases_in_this_category),
                color = cs.onSurfaceVariant.copy(alpha = 0.75f),
                fontSize = 12.sp
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                visiblePhrases.forEach { item ->
                    val isBeingEdited = editingPhraseId == item.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isBeingEdited) cs.secondaryContainer
                                else cs.surfaceVariant.copy(alpha = 0.65f)
                            )
                            .border(
                                width = if (isBeingEdited) 1.dp else 0.dp,
                                color = if (isBeingEdited) cs.primary else Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (item.pinned) cs.primaryContainer else cs.surface)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (item.pinned) stringResource(R.string.settings_pinned_1_s, stringResource(item.category.settingsLabelRes)) else stringResource(item.category.settingsLabelRes),
                                        color = if (item.pinned) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                                if (item.title.isNotBlank() && item.title != item.content) {
                                    Text(
                                        text = item.title,
                                        color = cs.onSurface,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Text(
                                text = item.content,
                                color = cs.onSurface,
                                fontSize = 12.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable { onTogglePin(item.id) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.Pin,
                                contentDescription = if (item.pinned) stringResource(R.string.settings_unpin) else stringResource(R.string.settings_pin_quick_phrase),
                                tint = if (item.pinned) cs.primary else cs.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    editingPhraseId = item.id
                                    draftCategory = item.category.id
                                    draftTitle = if (item.title == item.content) "" else item.title
                                    draftContent = item.content
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.CursorEdit,
                                contentDescription = stringResource(R.string.settings_edit_quick_phrase_1_s, item.title),
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    if (editingPhraseId == item.id) {
                                        editingPhraseId = null
                                        draftTitle = ""
                                        draftContent = ""
                                    }
                                    onRemovePhrase(item.id)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = NeximeIcons.DeleteTrash,
                                contentDescription = stringResource(R.string.settings_delete_quick_phrase_1_s, item.title),
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun toolbarToolMeta(toolId: String): Pair<Int?, ImageVector> = when (toolId) {
    "layout" -> R.string.settings_keyboard_layout_2 to SettingsIcons.Layout
    "emoji" -> R.string.settings_emoji to NeximeIcons.EmojiSmile
    "clipboard" -> R.string.settings_clipboard to NeximeIcons.Clipboard
    "full_symbols", "symbols" -> R.string.settings_symbols to NeximeIcons.SymbolsOmega
    "text_edit" -> R.string.settings_edit to NeximeIcons.CursorEdit
    "quick_phrases" -> R.string.settings_quick_phrases_2 to NeximeIcons.QuickPhrases
    "handwriting" -> R.string.settings_handwriting to NeximeIcons.Handwriting
    "translate" -> R.string.settings_translate to NeximeIcons.Translate
    "fancy_text" -> R.string.settings_fancy_text to NeximeIcons.FancyText
    "latex" -> R.string.settings_latex to NeximeIcons.LatexMath
    "two_row_candidates" -> R.string.settings_two_rows to NeximeIcons.TwoRowSplit
    "resize" -> R.string.settings_resize to NeximeIcons.MoveFourWay
    "floating", "float_kb" -> R.string.settings_float to NeximeIcons.FloatingMode
    "one_handed" -> R.string.settings_one_hand to NeximeIcons.OneHanded
    "theme" -> R.string.settings_theme to SettingsIcons.Palette
    "voice" -> R.string.settings_voice to SettingsIcons.Microphone
    "languages" -> R.string.keyboard_languages to NeximeIcons.Globe
    "chinese_script" -> R.string.settings_chinese_script to NeximeIcons.SwapHoriz
    "settings" -> R.string.settings_settings to NeximeIcons.SettingsGear
    else -> null to NeximeIcons.AppsGrid
}
