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

internal fun SettingsScreenScope.buildOnboardingAndSchemaSections(): List<SettingsSectionEntry> = listOf(
    SettingsSectionEntry(
        id = "onboarding_sandbox",
        categories = setOf(SettingsCategoryTab.ALL),
        title = "启用状态与输入测试",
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
        title = "中文输出",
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
        Gm3SectionCard(title = tr("中文输出", "Chinese output", "中国語の出力"), icon = NeximeIcons.Globe) {
            Gm3SwitchRow(
                title = tr("繁体中文输出", "Traditional Chinese", "繁体字で出力"),
                checked = traditional.value,
                onCheckedChange = {
                    traditional.value = it
                    prefs.edit().putBoolean(key, it).apply()
                }
            )
            Gm3SwitchRow(
                title = tr("内嵌拼音", "Inline pinyin", "インライン拼音"),
                subtitle = tr("在文本框内显示正在输入的拼音", "Show composing pinyin in the text field", "入力中の拼音をテキスト欄に表示"),
                checked = inlineComposing,
                onCheckedChange = onToggleInlineComposing
            )
        }
    },
    SettingsSectionEntry(
        id = "schema_select",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        title = "输入方案",
        keywords = "语言切换 中英 日语 隐藏日语 最近使用 language 输入方案 全拼 quanpin 双拼 shuangpin 微软 小鹤 自然码 搜狗 智能abc 紫光 九宫格 t9 九键 五笔 wubi 86 字根 五笔拼音"
    ) {
        Gm3SectionCard(title = tr("输入方案", "Input Schema", "入力方式"), icon = NeximeIcons.Globe) {
            Text(
                text = tr(
                    "轻点键盘底行的语言键，按最近使用的语言轮换。工具箱「语言与方案」里长按「日」可隐藏日语。",
                    "Tap the language key to rotate through recently used languages. Long-press 日 in Language & Input to hide Japanese.",
                    "言語キーで最近使った言語を切り替えます。言語と方式の「日」を長押しすると日本語を隠せます。"
                ),
                color = cs.onSurfaceVariant,
                fontSize = 13.sp
            )
            Gm3SwitchRow(
                title = tr("显示日语", "Show Japanese", "日本語を表示"),
                subtitle = tr(
                    "关闭后，语言键只在中文和英文之间按最近使用轮换。",
                    "When off, the language key rotates through recently used Chinese and English only.",
                    "オフにすると、言語キーは中国語と英語だけを最近の順で切り替えます。"
                ),
                checked = !hideJapaneseInput,
                onCheckedChange = { shown -> onSetHideJapanese(!shown) }
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                schemaRows.forEach { rowPair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowPair.forEach { schema ->
                            val active = schema.id == selectedSchema
                            val typeTag = when (schema.type) {
                                SchemaType.QUANPIN -> "全拼"
                                SchemaType.WUBI -> "五笔"
                                SchemaType.SHUANGPIN -> "双拼"
                                SchemaType.T9 -> "九宫格"
                                SchemaType.JAPANESE -> "日本語"
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (active) cs.primaryContainer else cs.surfaceVariant.copy(alpha = 0.65f))
                                    .border(
                                        width = 1.dp,
                                        color = if (active) cs.primary else Color.Transparent,
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable { onSelectSchema(schema.id) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = schema.name,
                                        color = if (active) cs.onPrimaryContainer else cs.onSurface,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = typeTag,
                                        color = if (active) cs.onPrimaryContainer.copy(alpha = 0.78f) else cs.onSurfaceVariant,
                                        fontSize = 11.sp,
                                        maxLines = 1
                                    )
                                }
                                if (active) {
                                    Icon(
                                        imageVector = NeximeIcons.CheckDone,
                                        contentDescription = selectedCd,
                                        tint = cs.primary,
                                        modifier = Modifier.size(17.dp)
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
    },

    SettingsSectionEntry(
        id = "featured_guide",
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        title = "特色功能速览",
        keywords = "特色 速览 latex 公式 数学 希腊 矩阵 跳空 手写 handwriting 五笔画 笔画 横竖撇点折 字母 词汇 英文 驼峰 代码 english 直出 翻译 translate 行内翻译 日语 韩语"
    ) {
        FeaturedCapabilitiesCard(
            toolbarOrder = toolbarOrder,
            englishLetterMode = englishLetterMode,
            onPinToolToTopFive = pinToolToTopFive,
            onToggleEnglishLetterMode = onToggleEnglishLetterMode
        )
    },

    SettingsSectionEntry(
        id = "dimensions_position",
        categories = setOf(SettingsCategoryTab.SIZE_LAYOUT),
        title = "尺寸与位置",
        keywords = "尺寸 位置 高度 宽度 单手 悬浮 底部间距 避让手势条 手势条 水平偏移 大小 缩放 恢复默认 height width one handed float floating padding offset"
    ) {
        val dockedControlAlpha = if (floatingMode) 0.5f else 1f
        Gm3SectionCard(title = tr("尺寸与位置", "Size & Position", "サイズと配置"), icon = NeximeIcons.MoveFourWay) {
            Gm3SwitchRow(
                title = "悬浮键盘",
                subtitle = "可自由拖拽定位的浮窗键盘",
                checked = floatingMode,
                onCheckedChange = onToggleFloatingMode
            )

            if (floatingMode) {
                Text(
                    text = "当前处于悬浮键盘模式，停靠边距/单手偏移暂不生效（可直接拖动悬浮窗把手）",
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
                    title = "底部间距",
                    valueText = "${bottomPaddingDp} dp"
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
                    title = "避让手势条",
                    checked = respectNavBarInset,
                    onCheckedChange = onToggleRespectNavBarInset,
                    enabled = !floatingMode
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // Keyboard Height (stays active & live-scaled in both docked and floating modes)
            Gm3MetricHeader(
                icon = NeximeIcons.ResizeHeight,
                title = "按键高度",
                valueText = "${keyboardHeightPercent}%"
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
                    title = "键盘宽度",
                    valueText = "${keyboardWidthPercent}%"
                )
                if (floatingMode) {
                    Text(
                        text = "悬浮模式下固定自适应悬浮窗宽度，停靠后恢复生效",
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
                keyboardOffsetXDp > 0 -> "+${keyboardOffsetXDp} dp"
                else -> "${keyboardOffsetXDp} dp"
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(dockedControlAlpha),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Gm3MetricHeader(
                    icon = NeximeIcons.SwapHoriz,
                    title = "水平偏移",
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
                        text = "恢复默认尺寸",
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
                        text = "单手模式",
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
                                contentDescription = opt.title,
                                tint = tint,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = opt.title,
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
        categories = setOf(SettingsCategoryTab.SCHEMA_LAYOUT),
        title = "九宫格左栏标点自定义",
        keywords = "九宫格 t9 九键 标点 左栏 符号 排序 自定义 punctuation"
    ) {
        Gm3SectionCard(
            title = tr("九宫格左栏标点自定义", "T9 Left-Bar Punctuation", "テンキー左列の記号設定"),
            icon = NeximeIcons.Grid9,
            defaultExpanded = false
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "点击当前标点可左移排序（最多 10 项）",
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
                        text = "恢复默认",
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
                text = "常用标点池（点击添加或移除）",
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
        resolveVisibleToolbarSlots(toolbarOrder, maxCount = 5)
    }

    Gm3SectionCard(
        title = tr("特色功能速览", "Featured Capabilities", "主な機能ガイド"),
        icon = NeximeIcons.SparkleAi,
        defaultExpanded = false
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FeaturedCapabilityRow(
                icon = NeximeIcons.LatexMath,
                title = "∑ LaTeX 公式键盘",
                desc = "键盘工具栏点「LaTeX」：含希腊字母、分式根号、矩阵 & / \\\\ 分隔与 ⇥ 跳空占位符。",
                pinned = "latex" in topFive,
                pinLabel = "固定 LaTeX 到顶栏",
                onPin = { onPinToolToTopFive("latex") }
            )
            FeaturedCapabilityRow(
                icon = NeximeIcons.Handwriting,
                title = "手写与五笔画筛选",
                desc = "工具栏点「手写」：连笔手写识别 + 横(一) 竖(丨) 撇(丿) 点(丶) 折(𠃍) 五笔画查生僻字。",
                pinned = "handwriting" in topFive,
                pinLabel = "固定手写到顶栏",
                onPin = { onPinToolToTopFive("handwriting") }
            )
            FeaturedCapabilityRow(
                icon = NeximeIcons.Translate,
                title = "行内实时翻译",
                desc = "工具栏点「翻译」：输入中文实时互译英 / 日 / 韩并一键上屏，断网支持常用语兜底。",
                pinned = "translate" in topFive,
                pinLabel = "固定翻译到顶栏",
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
                        text = "英文 字母 / 词汇直出切换",
                        color = cs.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "代码、驼峰标识符与 URL 可切至「字母直出」，日常聊天用「词汇联想/滑行」。",
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp,
                        lineHeight = 14.5.sp
                    )
                }
                Gm3PresetChip(
                    label = if (englishLetterMode) "当前：字母" else "当前：词汇",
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
                text = if (pinned) "✓ 已常驻顶栏" else pinLabel,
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

    Gm3SectionCard {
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
                    text = tr("NexIME 已就绪", "NexIME Ready", "NexIME 準備完了"),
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
                        text = tr("切换输入法", "Switch IME", "IME切替"),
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
                    stepNumber = 1,
                    title = tr("启用 NexIME", "Enable NexIME", "NexIME を有効化"),
                    completed = imeEnabled,
                    actionLabel = tr("去启用", "Enable", "有効化"),
                    enabled = true,
                    useDarkTheme = useDarkTheme,
                    onClick = onOpenSystemImeSettings
                )
                OnboardingStepRow(
                    stepNumber = 2,
                    title = tr("切换为默认输入法", "Set as Default IME", "デフォルトIMEに設定"),
                    completed = imeDefault,
                    actionLabel = tr("去切换", "Switch", "切替"),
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
            label = { Text(tr("输入测试", "Typing Sandbox", "入力テスト")) },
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
    stepNumber: Int,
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
                Text(
                    text = "$stepNumber",
                    color = cs.onPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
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
                text = "已完成",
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
