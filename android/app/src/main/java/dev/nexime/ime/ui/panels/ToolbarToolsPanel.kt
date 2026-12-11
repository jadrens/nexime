package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun NeximeToolbarToolsPanel(state: NeximeUiState, bodyHeight: Dp, callbacks: NeximeKeyboardCallbacks) {
    val colors = LocalNeximeColors.current
    val tools = resolveFullToolbarOrder(DEFAULT_NEXIME_TOOLBAR_ORDER)
        .mapNotNull { resolveToolbarToolVisual(it, state) }

    Column(Modifier.fillMaxWidth().height(bodyHeight).background(colors.keyboardBg)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.cd_keyboard_tools_menu),
                modifier = Modifier.weight(1f),
                color = colors.keyLabel,
                fontSize = 13.sp
            )
            HeaderAccessPointIconButton(
                icon = NeximeIcons.CloseX,
                contentDescription = stringResource(R.string.cd_panel_close),
                active = false,
                onClick = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                }
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(72.dp),
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 6.dp, end = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(tools, key = { it.id }) { tool ->
                val labelColor = if (tool.isActive) colors.modifierActiveContent else colors.keyLabel
                Column(
                    Modifier.height(58.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (tool.isActive) colors.modifierActiveBg else colors.letterKeyBg)
                        .clickable(role = Role.Button) {
                            callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                            executeToolbarToolClick(tool.id, state, callbacks)
                        }
                        .padding(horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(tool.icon, contentDescription = null, tint = labelColor, modifier = Modifier.size(18.dp))
                    Text(
                        tool.title,
                        color = labelColor,
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
