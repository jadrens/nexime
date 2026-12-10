package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun NeximeKeyboardLayoutButton(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    buttonSize: Dp = 34.dp
) {
    val active = state.overlayPanel == NeximeOverlayPanel.KEYBOARD_LAYOUT
    HeaderAccessPointIconButton(
        icon = NeximeIcons.Grid9,
        contentDescription = tr("键盘布局", "Keyboard layout", "キーボード配列"),
        active = active,
        buttonSize = buttonSize
    ) {
        callbacks.onKeyHaptic(KeyHapticKind.TAP)
        callbacks.onSetOverlayPanel(if (active) NeximeOverlayPanel.NONE else NeximeOverlayPanel.KEYBOARD_LAYOUT)
    }
}

private enum class LayoutGroup { PINYIN, WUBI, HANDWRITING }

@Composable
internal fun NeximeKeyboardLayoutPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val schemas = ShuangpinDecoder.SCHEMAS.values
    val pinyin = remember { schemas.filter { it.type == SchemaType.QUANPIN || it.type == SchemaType.SHUANGPIN } }
    val wubi = remember { schemas.filter { it.type == SchemaType.WUBI } }
    val activeSchema = state.schema.takeIf { state.inputLanguage == NeximeInputLanguage.CHINESE }
    var expandedGroup by remember { mutableStateOf<LayoutGroup?>(null) }

    fun select(id: String) {
        callbacks.onKeyPressHaptic()
        callbacks.onSelectSchemaId(id)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = tr("键盘布局", "Keyboard layout", "キーボード配列"),
                color = colors.keyLabel,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            HeaderAccessPointIconButton(
                icon = NeximeIcons.CloseX,
                contentDescription = stringResource(R.string.cd_close),
                active = false,
                buttonSize = 30.dp
            ) {
                callbacks.onKeyPressHaptic()
                callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((group, label, options) in listOf(
                    Triple(LayoutGroup.PINYIN, "拼音", pinyin),
                    Triple(LayoutGroup.WUBI, "五笔", wubi)
                )) {
                    val expanded = expandedGroup == group
                    LayoutChoice(
                        label = label,
                        active = activeSchema in options,
                        modifier = Modifier.weight(1f),
                        icon = if (expanded) NeximeIcons.ChevronUp else NeximeIcons.ChevronDown
                    ) {
                        callbacks.onKeyPressHaptic()
                        expandedGroup = if (expanded) null else group
                    }
                }
                LayoutChoice("九键", activeSchema?.type == SchemaType.T9, Modifier.weight(1f)) { select("t9") }
                val handwritingExpanded = expandedGroup == LayoutGroup.HANDWRITING
                LayoutChoice(
                    label = "手写",
                    active = state.inputLanguage.isHandwriting,
                    modifier = Modifier.weight(1f),
                    icon = if (handwritingExpanded) NeximeIcons.ChevronUp else NeximeIcons.ChevronDown
                ) {
                    callbacks.onKeyPressHaptic()
                    expandedGroup = if (handwritingExpanded) null else LayoutGroup.HANDWRITING
                }
            }
            if (expandedGroup == LayoutGroup.HANDWRITING) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (language in handwritingInputLanguages(state.hideJapaneseInput)) {
                        LayoutChoice(language.menuLabel, state.inputLanguage == language, Modifier.weight(1f)) {
                            callbacks.onKeyPressHaptic()
                            callbacks.onSelectInputLanguage(language)
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                        }
                    }
                    if (state.hideJapaneseInput) Spacer(Modifier.weight(1f))
                }
            }
            val choices = when (expandedGroup) {
                LayoutGroup.PINYIN -> pinyin
                LayoutGroup.WUBI -> wubi
                LayoutGroup.HANDWRITING, null -> emptyList()
            }
            choices.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { schema ->
                        LayoutChoice(
                            label = if (schema.id == "chiboard") schema.shortName else schema.name,
                            active = activeSchema?.id == schema.id,
                            modifier = Modifier.weight(1f)
                        ) { select(schema.id) }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun LayoutChoice(
    label: String,
    active: Boolean,
    modifier: Modifier,
    icon: ImageVector? = null,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    val tint = if (active) colors.modifierActiveContent else colors.keyLabel
    Row(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) colors.modifierActiveBg else colors.modifierKeyBg)
            .semantics { selected = active }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Text(label, color = tint, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (icon != null) Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
    }
}
