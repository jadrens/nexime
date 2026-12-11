package dev.nexime.ime

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class KeyboardLayoutGroup(
    val sectionId: String,
    @get:StringRes val title: Int,
    val keywords: String
) {
    PINYIN("layout_pinyin", R.string.settings_layout_pinyin, "拼音 全拼 双拼 雙拼 小鹤 小鶴 模糊音 ピンイン pinyin shuangpin chiboard fuzzy"),
    WUBI("layout_wubi", R.string.settings_layout_wubi, "五笔 五筆 五筆字型 wubi 86 極點"),
    KEYPAD("layout_keypad", R.string.settings_layout_keypad, "九键 九鍵 九宫格 九宮格 九鍵纠错 テンキー t9 keypad correction"),
    HANDWRITING("layout_handwriting", R.string.settings_layout_handwriting, "手写 手寫 手書き 日文 中文 半屏 全屏 自動確定 handwriting auto commit"),
    LANGUAGES("layout_languages", R.string.settings_layout_languages, "中英日 日语 日語 英文 英語 日本語 english japanese language")
}

private enum class KeyboardThumbnail { QWERTY, SHUANGPIN, WUBI, T9, HANDWRITING }

@Composable
internal fun SettingsScreenScope.KeyboardLayoutGroupContent(
    group: KeyboardLayoutGroup,
    t9Punctuation: @Composable () -> Unit
) {
    val selection = keyboardLayoutSelection
    val schema = selection.schema
    Column(
        modifier = Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        LayoutSectionLabel(stringResource(group.title), Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp))
        when (group) {
            KeyboardLayoutGroup.PINYIN -> {
                SchemaRow("quanpin", R.string.settings_layout_quanpin, R.string.settings_layout_quanpin_detail) {
                    FuzzyPinyinControls()
                }
                val shuangpin = schema.takeIf { it.type == SchemaType.SHUANGPIN }
                    ?: ShuangpinDecoder.getSchema("microsoft")
                val selected = selection.uses(SchemaType.SHUANGPIN)
                LayoutChoiceRow(
                    title = stringResource(R.string.settings_layout_shuangpin),
                    description = stringResource(R.string.settings_layout_shuangpin_detail, shuangpin.localizedVariant()),
                    thumbnail = KeyboardThumbnail.SHUANGPIN,
                    selected = selected,
                    onClick = { onSelectKeyboardLayout(selection.withSchema(shuangpin.id)) }
                )
                if (selected) {
                    LayoutDetails {
                        ShuangpinPicker(shuangpin) { onSelectKeyboardLayout(selection.withSchema(it)) }
                        FuzzyPinyinControls()
                    }
                }
                SchemaRow("chiboard", R.string.settings_layout_chiboard, R.string.settings_layout_chiboard_detail)
            }

            KeyboardLayoutGroup.WUBI -> {
                SchemaRow("wubi86", R.string.settings_layout_wubi86, R.string.settings_layout_wubi86_detail, KeyboardThumbnail.WUBI)
                SchemaRow(
                    "wubi_pinyin", R.string.settings_layout_wubi_pinyin, R.string.settings_layout_wubi_pinyin_detail, KeyboardThumbnail.WUBI
                )
            }

            KeyboardLayoutGroup.KEYPAD -> {
                SchemaRow("t9", R.string.settings_layout_t9, R.string.settings_layout_t9_detail, KeyboardThumbnail.T9) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(R.string.settings_layout_t9_correction), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.settings_layout_t9_correction_detail),
                            color = cs.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    FuzzyPinyinControls()
                    t9Punctuation()
                }
            }

            KeyboardLayoutGroup.HANDWRITING -> {
                LanguageRow(
                    NeximeInputLanguage.CHINESE_HANDWRITING,
                    R.string.settings_layout_handwriting_zh,
                    R.string.settings_layout_handwriting_zh_detail,
                    KeyboardThumbnail.HANDWRITING
                ) { HandwritingLayoutControls() }
                if (!hideJapaneseInput) {
                    LanguageRow(
                        NeximeInputLanguage.JAPANESE_HANDWRITING,
                        R.string.settings_layout_handwriting_ja,
                        R.string.settings_layout_handwriting_ja_detail,
                        KeyboardThumbnail.HANDWRITING
                    ) { HandwritingLayoutControls() }
                }
            }

            KeyboardLayoutGroup.LANGUAGES -> {
                LanguageRow(NeximeInputLanguage.ENGLISH, R.string.settings_layout_english, R.string.settings_layout_english_detail)
                if (!hideJapaneseInput) {
                    LanguageRow(NeximeInputLanguage.JAPANESE, R.string.settings_layout_japanese, R.string.settings_layout_japanese_detail)
                }
            }
        }
    }
}

@Composable
private fun SettingsScreenScope.SchemaRow(
    id: String,
    @StringRes title: Int,
    @StringRes description: Int,
    thumbnail: KeyboardThumbnail = KeyboardThumbnail.QWERTY,
    details: (@Composable () -> Unit)? = null
) {
    val selection = keyboardLayoutSelection
    val selected = selection.language == NeximeInputLanguage.CHINESE && selection.schema.id == id
    LayoutChoiceRow(stringResource(title), stringResource(description), thumbnail, selected) {
        onSelectKeyboardLayout(selection.withSchema(id))
    }
    if (selected && details != null) LayoutDetails(details)
}

@Composable
private fun SettingsScreenScope.LanguageRow(
    language: NeximeInputLanguage,
    @StringRes title: Int,
    @StringRes description: Int,
    thumbnail: KeyboardThumbnail = KeyboardThumbnail.QWERTY,
    details: (@Composable () -> Unit)? = null
) {
    val selected = keyboardLayoutSelection.language == language
    LayoutChoiceRow(
        stringResource(title),
        stringResource(description),
        thumbnail,
        selected
    ) {
        onSelectKeyboardLayout(keyboardLayoutSelection.copy(language = language))
    }
    if (selected && details != null) LayoutDetails(details)
}

@Composable
private fun LayoutChoiceRow(
    title: String,
    description: String,
    thumbnail: KeyboardThumbnail,
    selected: Boolean,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (selected) cs.primaryContainer.copy(alpha = 0.4f) else cs.surface)
            .border(1.dp, if (selected) cs.primary else cs.outlineVariant, shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 62.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LayoutThumbnail(thumbnail, selected)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                color = cs.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
            Text(
                description,
                color = cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Icon(NeximeIcons.CheckDone, contentDescription = null, tint = cs.primary, modifier = Modifier.size(18.dp))
        } else {
            Spacer(Modifier.size(18.dp))
        }
    }
}

@Composable
private fun LayoutThumbnail(type: KeyboardThumbnail, selected: Boolean) {
    val cs = MaterialTheme.colorScheme
    val ink = if (selected) cs.primary else cs.onSurfaceVariant
    val plate = if (selected) cs.primaryContainer else cs.surfaceVariant
    Canvas(Modifier.size(width = 56.dp, height = 34.dp)) {
        val sx = size.width / 56f
        val sy = size.height / 34f
        fun point(x: Float, y: Float) = Offset(x * sx, y * sy)
        fun key(x: Float, y: Float, width: Float, height: Float, alpha: Float = 0.64f) {
            drawRoundRect(
                ink.copy(alpha = alpha),
                point(x, y),
                Size(width * sx, height * sy),
                CornerRadius(sx)
            )
        }
        val inset = 0.5.dp.toPx()
        drawRoundRect(plate, cornerRadius = CornerRadius(4.dp.toPx()))
        drawRoundRect(
            ink.copy(alpha = 0.55f), Offset(inset, inset),
            Size(size.width - inset * 2, size.height - inset * 2),
            CornerRadius(4.dp.toPx()), style = Stroke(1.dp.toPx())
        )
        when (type) {
            KeyboardThumbnail.T9 -> {
                repeat(3) { row ->
                    repeat(3) { column -> key(15f + column * 11f, 5f + row * 8f, 9f, 6f) }
                    key(6f, 6f + row * 8f, 5f, 2.5f, 0.4f)
                }
            }
            KeyboardThumbnail.HANDWRITING -> {
                val stroke = Path().apply {
                    moveTo(15 * sx, 22 * sy)
                    quadraticTo(19 * sx, 17 * sy, 23 * sx, 9 * sy)
                    quadraticTo(23 * sx, 20 * sy, 26 * sx, 23 * sy)
                    quadraticTo(30 * sx, 15 * sy, 39 * sx, 12 * sy)
                }
                drawPath(stroke, ink, style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round))
                key(10f, 27f, 36f, 1f, 0.32f)
            }
            else -> {
                listOf(10, 9, 7).forEachIndexed { row, count ->
                    repeat(count) { column ->
                        val x = (56f - count * 4.6f + 1f) / 2f + column * 4.6f
                        val y = 5f + row * 6f
                        if (type == KeyboardThumbnail.SHUANGPIN) key(x + 1.7f, y, 1.8f, 1.2f, 0.45f)
                        val accent = type == KeyboardThumbnail.WUBI && row == 1 && column in 2..6
                        key(x, y + 1.7f, 3.6f, 3.2f, if (accent) 1f else 0.64f)
                    }
                }
                key(17f, 25f, 22f, 3.5f)
                key(8f, 25f, 6f, 3.5f, 0.42f)
                key(42f, 25f, 6f, 3.5f, 0.42f)
            }
        }
    }
}

@Composable
private fun LayoutDetails(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        content()
    }
}

@Composable
private fun LayoutSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier = modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge
    )
}

@Composable
private fun SchemaDefinition.localizedVariant(): String {
    val resource = when (id) {
        "microsoft" -> R.string.settings_layout_variant_microsoft
        "xiaohe" -> R.string.settings_layout_variant_xiaohe
        "moqi" -> R.string.settings_layout_variant_moqi
        "ziranma" -> R.string.settings_layout_variant_ziranma
        "sogou" -> R.string.settings_layout_variant_sogou
        else -> return name
    }
    return stringResource(resource)
}

@Composable
private fun SettingsScreenScope.HandwritingLayoutControls() {
    LayoutSectionLabel(stringResource(R.string.settings_layout_handwriting_area))
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LayoutDetailChoice(stringResource(R.string.handwriting_half_screen), !handwritingFullScreen, Modifier.weight(1f)) {
            onSetHandwritingFullScreen(false)
        }
        LayoutDetailChoice(stringResource(R.string.handwriting_full_screen), handwritingFullScreen, Modifier.weight(1f)) {
            onSetHandwritingFullScreen(true)
        }
    }
    HandwritingAutoCommitControls()
}

@Composable
private fun ShuangpinPicker(selected: SchemaDefinition, onSelect: (String) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ShuangpinDecoder.AVAILABLE_SCHEMAS.filter { it.type == SchemaType.SHUANGPIN }.chunked(3).forEach { variants ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                variants.forEach { variant ->
                    LayoutDetailChoice(
                        variant.localizedVariant(),
                        variant.id == selected.id,
                        Modifier.weight(1f)
                    ) {
                        onSelect(variant.id)
                    }
                }
                repeat(3 - variants.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    LayoutSectionLabel(stringResource(R.string.settings_layout_mapping))
    ShuangpinMappingPreview(selected)
}

@Composable
private fun LayoutDetailChoice(
    label: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier.heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) cs.primaryContainer else cs.surface)
            .border(1.dp, if (selected) cs.primary else cs.outlineVariant, shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) cs.onPrimaryContainer else cs.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(4.dp)
        )
    }
}

@Composable
private fun ShuangpinMappingPreview(schema: SchemaDefinition) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    val rows = listOf("qwertyuiop", "asdfghjkl" + if (schema.usesSemicolon) ";" else "", "zxcvbnm")
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        rows.forEach { keys ->
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                val inset = (10 - keys.length) / 2f
                if (inset > 0) Spacer(Modifier.weight(inset))
                keys.forEach { key ->
                    val hint = ShuangpinDecoder.keycapHint(key, schema.id)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().heightIn(min = 40.dp)
                            .background(cs.surfaceVariant.copy(alpha = 0.6f), shape)
                            .padding(vertical = 3.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(key.uppercaseChar().toString(), style = MaterialTheme.typography.labelMedium)
                        if (hint != null) {
                            Text(
                                hint.replace("/", "\n").replace("·", "\n"),
                                color = cs.onSurfaceVariant,
                                fontSize = 8.sp,
                                lineHeight = 10.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
                if (inset > 0) Spacer(Modifier.weight(inset))
            }
        }
    }
}
