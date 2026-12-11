package dev.nexime.ime

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.compose.ui.res.stringResource

@Composable
internal fun SettingsKeyboardPreview(state: NeximeUiState, forceIdleHeaderEpoch: Int) {
    var showIdleToolbar by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(forceIdleHeaderEpoch) {
        if (forceIdleHeaderEpoch > 0) showIdleToolbar = true
    }
    val input = if (state.schema.type == SchemaType.T9) "64" else "ni"
    val previewState = if (showIdleToolbar) state else state.copy(
        rawInput = input,
        composingPreedit = "ni",
        candidates = listOf(RichCandidate("ni", "你"), RichCandidate("ni2", "尼"))
    )
    val keyboardWidth = LocalConfiguration.current.screenWidthDp.dp

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.settings_keyboard_preview), style = MaterialTheme.typography.labelMedium)
            Text(
                text = if (showIdleToolbar) stringResource(R.string.settings_show_candidates)
                else stringResource(R.string.settings_show_toolbar),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.clickable { showIdleToolbar = !showIdleToolbar }.padding(8.dp)
            )
        }
        Layout(
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
            content = {
                Box {
                    AnimatedContent(
                        targetState = previewState,
                        contentKey = { listOf(it.schema.id, it.colorPreset, it.themeMode, it.rawInput) },
                        transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(200)) },
                        label = "settingsKeyboardPreview"
                    ) { keyboard ->
                        NeximeImeRoot(keyboard, PreviewKeyboardCallbacks)
                    }
                    Box(
                        Modifier.matchParentSize().pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    )
                }
            }
        ) { measurables, constraints ->
            val width = keyboardWidth.roundToPx().coerceAtLeast(1)
            val keyboard = measurables.single().measure(Constraints.fixedWidth(width))
            val scale = (constraints.maxWidth.toFloat() / width).coerceAtMost(0.72f)
            val height = (keyboard.height * scale).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(constraints.maxWidth, height) {
                keyboard.placeWithLayer(((constraints.maxWidth - width * scale) / 2f).roundToInt(), 0) {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = scale
                    scaleY = scale
                }
            }
        }
    }
}

private object PreviewKeyboardCallbacks : NeximeKeyboardCallbacks {
    override fun onKeyPressHaptic() = Unit
    override fun onPrimaryChar(ch: Char) = Unit
    override fun onSecondarySymbol(text: String) = Unit
    override fun onCommitSymbolText(text: String) = Unit
    override fun onBackspaceTap() = Unit
    override fun onClearComposing() = Unit
    override fun onSpaceTap() = Unit
    override fun onSpaceCursorMove(deltaSteps: Int) = Unit
    override fun onEnterTap() = Unit
    override fun onShiftTap() = Unit
    override fun onToggleLanguage() = Unit
    override fun onShowInputMethodPicker() = Unit
    override fun onSwitchLayer(layer: NeximeLayer) = Unit
    override fun onCandidateTap(index: Int, candidate: RichCandidate) = Unit
    override fun onCandidateLongPress(index: Int, candidate: RichCandidate) = Unit
    override fun onToggleMoreCandidates() = Unit
    override fun onToggleSingleCharFilter() = Unit
    override fun onOpenSettings() = Unit
    override fun onToggleNumberRow() = Unit
    override fun onToggleShuangpinHints() = Unit
    override fun onCycleThemeMode() = Unit
    override fun onTriggerAuxOrSlash() = Unit
    override fun onHideKeyboard() = Unit
    override fun onSetOverlayPanel(panel: NeximeOverlayPanel) = Unit
    override fun onUpdateBottomPaddingDp(dp: Int) = Unit
    override fun onToggleRespectNavBarInset() = Unit
    override fun onUpdateKeyboardHeightPercent(percent: Int) = Unit
    override fun onUpdateKeyboardWidthPercent(percent: Int) = Unit
    override fun onUpdateKeyboardOffsetXDp(offsetDp: Int) = Unit
    override fun onResetKeyboardDimensions() = Unit
    override fun onSetOneHandedMode(mode: String) = Unit
    override fun onSelectSchemaId(schemaId: String) = Unit
    override fun onCommitClipboardClip(clip: ClipboardClipItem) = Unit
    override fun onAddPinnedClip(text: String) = Unit
    override fun onDismissClipboardSuggestion(clipId: String) = Unit
    override fun onTogglePinClipboardClip(clipId: String) = Unit
    override fun onDeleteClipboardClip(clipId: String) = Unit
    override fun onClearUnpinnedClips() = Unit
    override fun onRequestMediaPermission() = Unit
    override fun onUpdateToolbarOrder(order: List<String>) = Unit
    override fun onToggleSelectionLock() = Unit
    override fun onCursorDpad(keyCode: Int) = Unit
    override fun onTextContextAction(action: String) = Unit
    override fun onVoiceMicTap() = Unit
    override fun onVoiceToggleListening() = Unit
    override fun onVoiceToggleLanguage() = Unit
    override fun onVoiceSelectAlternative(text: String) = Unit
    override fun onVoiceClose() = Unit
    override fun onVoiceOpenSystemSettings() = Unit
    override fun onVoiceOpenAppPermissionSettings() = Unit
    override fun onVoiceSwitchSystemVoiceIme() = Unit
}
