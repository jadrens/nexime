package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

private object LanguageMenuPosition : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset = IntOffset(
        (anchorBounds.center.x - popupContentSize.width / 2)
            .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        (anchorBounds.top - popupContentSize.height).coerceAtLeast(0)
    )
}

@Composable
internal fun NeximeLanguageKeyMenu(
    inputLanguage: NeximeInputLanguage,
    hideJapaneseInput: Boolean,
    callbacks: NeximeKeyboardCallbacks,
    onDismiss: () -> Unit
) {
    val colors = LocalNeximeColors.current
    val shape = RoundedCornerShape(12.dp)
    Popup(
        popupPositionProvider = LanguageMenuPosition,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Column(
            Modifier.width(148.dp)
                .clip(shape)
                .background(colors.keyboardBg)
                .border(1.dp, colors.divider, shape)
                .padding(4.dp)
        ) {
            enabledInputLanguages(hideJapaneseInput).forEach { language ->
                val active = language == inputLanguage
                val label = when (language) {
                    NeximeInputLanguage.CHINESE -> "中文"
                    NeximeInputLanguage.ENGLISH -> "English"
                    NeximeInputLanguage.JAPANESE -> "日本語"
                }
                LanguageMenuItem(label, active) {
                    onDismiss()
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    if (!active) callbacks.onSelectInputLanguage(language)
                }
            }
            LanguageMenuItem(tr("中文手写", "Chinese handwriting", "中国語手書き")) {
                onDismiss()
                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                if (inputLanguage != NeximeInputLanguage.CHINESE) {
                    callbacks.onSelectInputLanguage(NeximeInputLanguage.CHINESE)
                }
                callbacks.onSetOverlayPanel(NeximeOverlayPanel.HANDWRITING)
            }
        }
    }
}

@Composable
private fun LanguageMenuItem(label: String, active: Boolean = false, onClick: () -> Unit) {
    val colors = LocalNeximeColors.current
    val tint = if (active) colors.modifierActiveContent else colors.keyLabel
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) colors.modifierActiveBg else colors.keyboardBg)
            .semantics { selected = active }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = tint, fontSize = 14.sp, modifier = Modifier.weight(1f))
        if (active) Icon(NeximeIcons.CheckDone, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
    }
}
