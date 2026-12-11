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

internal fun SettingsScreenScope.buildAppearanceAndFeelSections(): List<SettingsSectionEntry> = listOf(
    // ==================== CATEGORY 2: 外观与手感 ====================
    SettingsSectionEntry(
        id = "appearance_theme",
        categories = setOf(SettingsCategoryTab.APPEARANCE_FEEL),
        title = "外观与主题",
        titleEn = "Appearance & Theme",
        titleJa = "外観とテーマ",
        icon = SettingsIcons.Palette,
        keywords = "外观 主题 配色 动态取色 默认蓝 纯黑 amoled 护眼 青黛绿 暮光粉 暖沙金 深色 浅色 边框 气泡 数字行 双拼韵母 五笔字根 提示 theme border wubi shuangpin"
    ) {
        Gm3SectionCard(title = tr("外观与主题", "Appearance & Theme", "外観とテーマ"), icon = SettingsIcons.Palette) {
            SettingsEntryLabel(SettingsIcons.Palette, tr("配色", "Colors", "配色"))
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
                                "AMOLED 纯黑"
                            } else {
                                preset.label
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
            SettingsEntryLabel(NeximeIcons.AutoTheme, tr("主题模式", "Theme mode", "テーマモード"))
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
                    val optTitle = opt.localizedTitle(currentUiLang())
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
                title = "按键边框",
                icon = NeximeIcons.AppsGrid,
                subtitle = "关闭可启用无边框 Material You 键帽",
                checked = showKeyBorders,
                onCheckedChange = onToggleShowKeyBorders
            )

            Gm3SwitchRow(
                title = "按键气泡预览",
                icon = NeximeIcons.ExpandOpen,
                subtitle = "按下字母键时显示放大确认气泡",
                checked = keyPreviewPopup,
                onCheckedChange = onToggleKeyPreviewPopup
            )

            Gm3SwitchRow(
                title = "独立数字行",
                icon = NeximeIcons.NumberRowIcon,
                checked = showNumberRow,
                onCheckedChange = onToggleNumberRow
            )

            Gm3SwitchRow(
                title = "双拼韵母 / 五笔字根提示",
                icon = NeximeIcons.InlineText,
                subtitle = "在键帽右上角显示双拼韵母或 86 五笔字根助记提示",
                checked = showShuangpinHints,
                onCheckedChange = onToggleShuangpinHints
            )
        }
    },

    SettingsSectionEntry(
        id = "toolbar_order",
        categories = setOf(SettingsCategoryTab.SIZE_LAYOUT),
        title = "自定义顶栏工具",
        titleEn = "Customize Toolbar",
        titleJa = "ツールバーをカスタマイズ",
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

    // Relocated from CORRECTION_DICT into APPEARANCE_FEEL!
    SettingsSectionEntry(
        id = "fancy_text",
        categories = setOf(SettingsCategoryTab.APPEARANCE_FEEL),
        title = "花漾字默认样式",
        titleEn = "Default Fancy Text Style",
        titleJa = "装飾文字のデフォルト",
        icon = NeximeIcons.FancyText,
        keywords = "花漾字 fancy 火星文 字体 样式 圈字 粗体 斜体 全角 装饰"
    ) {
        val activeFancy = FancyTextStyle.fromId(fancyTextStyleId)
        Gm3SectionCard(title = tr("花漾字默认样式", "Default Fancy Text Style", "装飾文字のデフォルト"), icon = NeximeIcons.FancyText) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "当前：${activeFancy.label}",
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp
                )
                Text(
                    text = activeFancy.preview,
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
                                label = "${style.label}  ${style.preview}",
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
        categories = setOf(SettingsCategoryTab.APPEARANCE_FEEL),
        title = "手感与智能输入",
        titleEn = "Haptics & Smart Typing",
        titleJa = "操作感とスマート入力",
        icon = NeximeIcons.VibrateHaptic,
        keywords = "手感 反馈 震动 振动 强度 声音 音效 音量 长按 延迟 滑行 glide swipe 自动大写 双击空格 句号 标点配对 上滑 下滑 数字标点 字母 词汇 英文 驼峰 代码 english 直出"
    ) {
        Gm3SectionCard(title = tr("手感与智能输入", "Haptics & Smart Typing", "操作感とスマート入力"), icon = NeximeIcons.VibrateHaptic) {
            Gm3MetricHeader(
                icon = NeximeIcons.History,
                title = "长按符号延迟",
                valueText = "${longPressDelayMs} ms"
            )
            Gm3IntSlider(
                value = longPressDelayMs,
                onValueChange = onUpdateLongPressDelayMs,
                valueRange = 150f..600f,
                modifier = Modifier.fillMaxWidth()
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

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
            SettingsEntryLabel(
                NeximeIcons.VibrateHaptic,
                tr("按键反馈风格", "Key feedback style", "キーのフィードバック")
            )
            for (styles in KeyFeedbackStyle.entries.chunked(3)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (style in styles) {
                        Gm3PresetChip(
                            label = when (style) {
                                KeyFeedbackStyle.LIGHT -> tr("轻触", "Light", "軽め")
                                KeyFeedbackStyle.CRISP -> tr("清脆", "Crisp", "軽快")
                                KeyFeedbackStyle.HEAVY -> tr("厚重", "Heavy", "重め")
                                KeyFeedbackStyle.MECHANICAL -> tr("机械", "Mechanical", "メカニカル")
                                KeyFeedbackStyle.SOFT -> tr("软阻尼", "Soft", "ソフト")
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
                label = tr("试听 / 试振", "Preview feedback", "試聴・振動テスト"),
                active = false,
                enabled = canPreview,
                onClick = { previewFeedback(keyFeedbackStyle) }
            )

            Gm3SwitchRow(
                title = "按键振动",
                icon = NeximeIcons.VibrateHaptic,
                checked = hapticEnabled,
                onCheckedChange = onToggleHaptic
            )
            if (hapticEnabled) {
                Gm3MetricHeader(
                    icon = NeximeIcons.VibrateHaptic,
                    title = "振动强度",
                    valueText = "${hapticIntensity}%"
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
                title = "按键音效",
                icon = SettingsIcons.Sound,
                checked = keySoundEnabled,
                onCheckedChange = onToggleKeySoundEnabled
            )
            if (keySoundEnabled) {
                Gm3MetricHeader(
                    icon = SettingsIcons.Sound,
                    title = "按键音量",
                    valueText = "${keySoundVolume}%"
                )
                Gm3IntSlider(
                    value = keySoundVolume,
                    onValueChange = onUpdateKeySoundVolume,
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            SettingsEntryLabel(NeximeIcons.Handwriting, tr("智能输入", "Smart typing", "スマート入力"))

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

            Gm3SwitchRow(
                title = "滑行输入 (Glide Typing)",
                icon = NeximeIcons.Handwriting,
                subtitle = "英文键盘连笔滑动输入单词",
                checked = glideTypingEnabled,
                onCheckedChange = onToggleGlideTyping
            )

            Gm3SwitchRow(
                title = "句首自动大写",
                icon = NeximeIcons.ShiftOutline,
                subtitle = "英文模式句末后自动切换大写",
                checked = autoCapEnabled,
                onCheckedChange = onToggleAutoCap
            )

            Gm3SwitchRow(
                title = "双击空格输入句号",
                icon = NeximeIcons.SpaceBar,
                subtitle = "英文输入“. ”，中文输入“。”",
                checked = doubleSpacePeriod,
                onCheckedChange = onToggleDoubleSpacePeriod
            )

            Gm3SwitchRow(
                title = "中文标点自动配对",
                icon = NeximeIcons.SymbolsOmega,
                subtitle = "输入“（「《【时自动补全右括号并回退光标",
                checked = chineseAutoPair,
                onCheckedChange = onToggleChineseAutoPair
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "按键上滑快输",
                icon = NeximeIcons.ChevronUp,
                subtitle = "上滑字母键 0 延迟输入数字/符号，上滑九宫格输数字",
                checked = flickUpEnabled,
                onCheckedChange = onToggleFlickUpEnabled
            )

            Gm3SwitchRow(
                title = "按键下滑大写",
                icon = NeximeIcons.ChevronDown,
                subtitle = "向下轻滑字母键快速输入大写字母",
                checked = flickDownUppercase,
                onCheckedChange = onToggleFlickDownUppercase
            )

            Gm3SwitchRow(
                title = "数字后智能英文标点",
                icon = NeximeIcons.NumberRowIcon,
                subtitle = "中文模式下数字后自动输出 . 与 :（如 3.14、12:30）",
                checked = smartDigitPunct,
                onCheckedChange = onToggleSmartDigitPunct
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "英文字母直出模式",
                icon = NeximeIcons.EnglishModeAbc,
                subtitle = "关闭 = 词汇模式（英文联想、自动纠错与滑行）；开启 = 字母模式（逐字符直出，适合代码、网址与公式，亦可直接在键盘工具栏一键切换）",
                checked = englishLetterMode,
                onCheckedChange = onToggleEnglishLetterMode
            )
        }
    }
)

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
    val moveUpLabel = tr("上移", "Move up", "上へ移動")
    val moveDownLabel = tr("下移", "Move down", "下へ移動")

    Gm3SectionCard(title = tr("自定义顶栏工具", "Customize Toolbar", "ツールバーをカスタマイズ"), icon = NeximeIcons.AppsGrid) {
        Text(
            text = tr(
                "打开开关显示工具，拖动把手调整顺序。放不下的工具收在「更多」。",
                "Switch tools on to show them. Drag to reorder. Tools that don’t fit appear under More.",
                "スイッチで表示を切り替え、ドラッグで並べ替えます。収まらない項目は「その他」に表示されます。"
            ),
            color = cs.onSurfaceVariant,
            fontSize = 12.sp
        )
        TextButton(onClick = {
            onUpdateToolbarOrder(resolveFullToolbarOrder(DEFAULT_NEXIME_TOOLBAR_ORDER))
            onUpdateHiddenToolbarTools(emptySet())
        }) {
            SettingsLeadingIcon(NeximeIcons.ResetUndo)
            Spacer(Modifier.width(8.dp))
            Text(tr("恢复默认", "Restore defaults", "初期設定に戻す"))
        }

        Column {
            availableOrder.forEachIndexed { index, id ->
                key(id) {
                    val (title, icon) = toolbarToolMeta(id)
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

    Gm3SectionCard(title = tr("默认行内翻译方向", "Default Inline Translation", "デフォルト翻訳方向"), icon = NeximeIcons.Translate) {
        Text(
            text = "设置键盘工具栏「翻译」开启后的默认语向（亦可在翻译栏左侧胶囊一键循环切换）。",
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
                            label = label,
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

    Gm3SectionCard(title = tr("常用语管理", "Quick Phrases", "定型文管理"), icon = NeximeIcons.QuickPhrases) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "支持 {date}、{cn_date}、{time}、{weekday}、{clipboard} 动态变量",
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
                    text = "恢复默认",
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
                    label = cat.label,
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
                label = { Text("标题(可选)", fontSize = 11.5.sp) },
                leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                placeholder = { Text("如：收货地址", fontSize = 11.5.sp) },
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
                label = { Text(if (editingPhraseId != null) "编辑常用语内容" else "常用语内容", fontSize = 11.5.sp) },
                leadingIcon = { SettingsLeadingIcon(NeximeIcons.QuickPhrases) },
                placeholder = { Text("输入常用回复、地址或模板…", fontSize = 11.5.sp) },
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
                    Text("取消编辑", fontSize = 12.5.sp)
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
                    text = if (editingPhraseId != null) "保存修改" else "添加常用语",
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
                label = "全部 (${phrases.size})",
                active = filterCategory == "all",
                onClick = { filterCategory = "all" }
            )
            QuickPhraseCategory.entries.forEach { cat ->
                val count = phrases.count { it.category == cat }
                Gm3PresetChip(
                    label = "${cat.label} ($count)",
                    active = filterCategory == cat.id,
                    onClick = { filterCategory = cat.id }
                )
            }
        }

        if (visiblePhrases.isEmpty()) {
            Text(
                text = "当前分类暂无常用语",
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
                                        text = if (item.pinned) "置顶 · ${item.category.label}" else item.category.label,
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
                                contentDescription = if (item.pinned) "取消置顶" else "置顶常用语",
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
                                contentDescription = "编辑常用语 ${item.title}",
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
                                contentDescription = "删除常用语 ${item.title}",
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

internal fun toolbarToolMeta(toolId: String): Pair<String, ImageVector> = when (toolId) {
    "layout" -> "键盘布局" to SettingsIcons.Layout
    "emoji" -> "表情" to NeximeIcons.EmojiSmile
    "clipboard" -> "剪贴板" to NeximeIcons.Clipboard
    "full_symbols", "symbols" -> "符号" to NeximeIcons.SymbolsOmega
    "text_edit" -> "编辑" to NeximeIcons.CursorEdit
    "quick_phrases" -> "常用语" to NeximeIcons.QuickPhrases
    "handwriting" -> "手写" to NeximeIcons.Handwriting
    "translate" -> "翻译" to NeximeIcons.Translate
    "fancy_text" -> "花漾字" to NeximeIcons.FancyText
    "latex" -> "LaTeX" to NeximeIcons.LatexMath
    "two_row_candidates" -> "双行" to NeximeIcons.TwoRowSplit
    "resize" -> "尺寸" to NeximeIcons.MoveFourWay
    "floating", "float_kb" -> "悬浮" to NeximeIcons.FloatingMode
    "one_handed" -> "单手" to NeximeIcons.OneHanded
    "theme" -> "主题" to SettingsIcons.Palette
    "voice" -> "语音" to SettingsIcons.Microphone
    "tools" -> "工具箱" to NeximeIcons.AppsGrid
    "settings" -> "设置" to NeximeIcons.SettingsGear
    else -> toolId to NeximeIcons.AppsGrid
}
