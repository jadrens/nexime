package dev.nexime.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.UserManager
import android.text.Html
import android.util.LruCache
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalResources

/**
 * Pure icon-first Material 3 3-Column Cursor Movement & Text Selection Panel (`NeximeOverlayPanel.TEXT_EDIT`):
 * - Left Column (`24%`): Select-All, Copy, Cut, Paste icons
 * - Center D-Pad (`52%`): Home, Up, End / Left, Selection-Lock toggle, Right / Clipboard, Down, Space icons
 * - Right Column (`24%`): Undo/Redo split row, Repeatable Backspace, Dynamic Editor Action, Return-to-Keyboard
 */
@Composable
fun NeximeTextEditPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val currentSelectionLockActive = rememberUpdatedState(state.selectionLockActive)
    var clearedSelectionInHold by remember { mutableStateOf(false) }

    val undoCd = stringResource(R.string.cd_toolbar_undo)
    val redoCd = stringResource(R.string.cd_toolbar_redo)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val backCd = stringResource(R.string.cd_panel_back)
    val clipCd = stringResource(R.string.cd_toolbar_clipboard)
    val spaceCd = stringResource(R.string.cd_key_space)
    val actionCd = remember(state.editorAction, context) {
        editorActionContentDescription(state.editorAction, context)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // 1. Left Column (24%): Pure icon controls for Select All / Copy / Cut / Paste
        Column(
            modifier = Modifier
                .weight(0.24f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            TextEditIconButton(
                icon = NeximeIcons.SelectAllIcon,
                contentDescription = stringResource(R.string.keyboard_select_all),
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onTextContextAction("select_all")
                }
            )
            TextEditIconButton(
                icon = NeximeIcons.CopyIcon,
                contentDescription = stringResource(R.string.keyboard_copy),
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onTextContextAction("copy")
                }
            )
            TextEditIconButton(
                icon = NeximeIcons.CutIcon,
                contentDescription = stringResource(R.string.keyboard_cut),
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onTextContextAction("cut")
                }
            )
            TextEditIconButton(
                icon = NeximeIcons.PasteAction,
                contentDescription = stringResource(R.string.keyboard_paste),
                accented = true,
                modifier = Modifier.weight(1f),
                onClick = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onTextContextAction("paste")
                }
            )
        }

        // 2. Center D-Pad Column (52%): 3x3 Pure Icon Cross/Grid
        Column(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.modifierKeyBg.copy(alpha = 0.55f))
                .border(0.7.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Row 1: LineStart | ↑ | LineEnd
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                DpadCornerIconButton(
                    icon = NeximeIcons.LineStart,
                    contentDescription = stringResource(R.string.keyboard_start_of_line),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                        callbacks.onCursorDpad(KeyEvent.KEYCODE_MOVE_HOME)
                    }
                )
                NeximeRepeatableActionSurface(
                    slotKey = "dpad_up",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    contentDescription = stringResource(R.string.keyboard_move_cursor_up),
                    onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_UP) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = NeximeIcons.DpadUp,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
                DpadCornerIconButton(
                    icon = NeximeIcons.LineEnd,
                    contentDescription = stringResource(R.string.keyboard_end_of_line),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                        callbacks.onCursorDpad(KeyEvent.KEYCODE_MOVE_END)
                    }
                )
            }

            // Row 2: ← | Selection Lock icon toggle | →
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                NeximeRepeatableActionSurface(
                    slotKey = "dpad_left",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    contentDescription = stringResource(R.string.keyboard_move_cursor_left),
                    onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_LEFT) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = NeximeIcons.DpadLeft,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }

                // Center Selection Lock Toggle (pure crisp icon)
                val selActive = state.selectionLockActive
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(if (selActive) colors.actionKeyBg else colors.pillKeyBg)
                        .border(
                            width = if (selActive) 1.2.dp else 0.7.dp,
                            color = if (selActive) colors.actionKeyBg else colors.divider,
                            shape = RoundedCornerShape(50)
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = if (selActive) uiResources.getString(R.string.keyboard_selection_mode_on) else uiResources.getString(R.string.keyboard_toggle_selection_mode)
                            selected = selActive
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onToggleSelectionLock()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.TextSelectHandle,
                        contentDescription = null,
                        tint = if (selActive) colors.actionKeyContent else colors.pillKeyContent,
                        modifier = Modifier.size(21.dp)
                    )
                }

                NeximeRepeatableActionSurface(
                    slotKey = "dpad_right",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    contentDescription = stringResource(R.string.keyboard_move_cursor_right),
                    onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_RIGHT) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = NeximeIcons.DpadRight,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }

            // Row 3: Clipboard | ↓ | Space
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                DpadCornerIconButton(
                    icon = NeximeIcons.Clipboard,
                    contentDescription = clipCd,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.CLIPBOARD)
                    }
                )
                NeximeRepeatableActionSurface(
                    slotKey = "dpad_down",
                    normalBg = colors.letterKeyBg,
                    pressedBg = colors.letterKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    borderWidth = 0.6.dp,
                    borderColor = colors.divider,
                    contentDescription = stringResource(R.string.keyboard_move_cursor_down),
                    onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
                    onFire = { callbacks.onCursorDpad(KeyEvent.KEYCODE_DPAD_DOWN) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(
                        imageVector = NeximeIcons.DpadDown,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(21.dp)
                    )
                }
                DpadCornerIconButton(
                    icon = NeximeIcons.SpaceBar,
                    contentDescription = spaceCd,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        callbacks.onKeyHaptic(KeyHapticKind.SPACE)
                        if (currentSelectionLockActive.value) {
                            callbacks.onToggleSelectionLock()
                        }
                        callbacks.onSpaceTap()
                    }
                )
            }
        }

        // 3. Right Column (24%): Undo+Redo / Repeatable Backspace / Dynamic Editor Action / Return
        Column(
            modifier = Modifier
                .weight(0.24f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Row 1: Undo | Redo split pill row
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.letterKeyBg)
                        .border(0.6.dp, colors.divider, RoundedCornerShape(10.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = undoCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onTextEditUndo()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.Undo,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.letterKeyBg)
                        .border(0.6.dp, colors.divider, RoundedCornerShape(10.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = redoCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onTextEditRedo()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.Redo,
                        contentDescription = null,
                        tint = colors.keyLabel,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            NeximeRepeatableActionSurface(
                slotKey = "text_edit_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(10.dp),
                borderWidth = 0.6.dp,
                borderColor = colors.divider,
                contentDescription = backspaceCd,
                onDownHaptic = {
                    clearedSelectionInHold = false
                    callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                },
                onFire = {
                    if (currentSelectionLockActive.value && !clearedSelectionInHold) {
                        clearedSelectionInHold = true
                        callbacks.onToggleSelectionLock()
                    }
                    callbacks.onBackspaceTap()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.modifierKeyBg)
                    .border(0.6.dp, colors.divider, RoundedCornerShape(10.dp))
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = actionCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.RETURN)
                        if (currentSelectionLockActive.value) {
                            callbacks.onToggleSelectionLock()
                        }
                        callbacks.onEnterTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = editorActionIcon(state.editorAction),
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = backCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.KeyboardReturn,
                    contentDescription = null,
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
    }
}

@Composable
private fun TextEditIconButton(
    icon: ImageVector,
    contentDescription: String,
    accented: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (accented) colors.pillKeyBg else colors.letterKeyBg)
            .border(
                width = 0.6.dp,
                color = if (accented) colors.candidateHighlightText.copy(alpha = 0.5f) else colors.divider,
                shape = RoundedCornerShape(10.dp)
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (accented) colors.candidateHighlightText else colors.keyLabel,
            modifier = Modifier.size(19.5.dp)
        )
    }
}

@Composable
private fun DpadCornerIconButton(
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.modifierKeyBg)
            .border(0.6.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.headerIcon,
            modifier = Modifier.size(18.dp)
        )
    }
}


internal val NoOpPanelSettingsCallback: () -> Unit = {}

private val INLINE_MINI_KB_QWERTY_1 = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
private val INLINE_MINI_KB_QWERTY_2 = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
private val INLINE_MINI_KB_QWERTY_3 = listOf("z", "x", "c", "v", "b", "n", "m")
private val INLINE_MINI_KB_NUM_1 = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
private val INLINE_MINI_KB_NUM_2 = listOf("@", "#", "$", "%", "&", "*", "-", "+", "(", ")")
private val INLINE_MINI_KB_NUM_3 = listOf("_", "=", "/", ":", ";", "!", "?")

internal fun launchImeSettingsSection(
    context: Context,
    callbacks: NeximeKeyboardCallbacks,
    targetSection: String,
    explicitHandler: () -> Unit
) {
    if (explicitHandler !== NoOpPanelSettingsCallback) {
        explicitHandler()
        return
    }
    callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
    val intent = Intent(context, SettingsActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra("target_section", targetSection)
        putExtra("extra_target_section", targetSection)
        putExtra("EXTRA_TARGET_SECTION", targetSection)
    }
    val started = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
    if (!started) {
        callbacks.onOpenSettings()
    }
}

/**
 * Compact responsive inline ASCII / digits / symbol mini-keyboard for direct text creation
 * inside `NeximeQuickPhrasesPanel` and `NeximeClipboardPanel`.
 */
@Composable
internal fun NeximeInlineAsciiMiniKeyboard(
    colors: NeximeColorPalette,
    callbacks: NeximeKeyboardCallbacks,
    isCompact: Boolean,
    onAppend: (String) -> Unit,
    onBackspace: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    var symMode by remember { mutableStateOf(false) }
    var shiftUpper by remember { mutableStateOf(false) }
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val spaceCd = stringResource(R.string.cd_key_space)
    val rowGap = if (isCompact) 2.dp else 3.dp
    val keyGap = if (isCompact) 2.5.dp else 3.dp
    val keyFontSp = if (isCompact) 11.5.sp else 13.sp

    val row1 = if (symMode) {
        INLINE_MINI_KB_NUM_1
    } else if (shiftUpper) {
        INLINE_MINI_KB_QWERTY_1.map { it.uppercase() }
    } else {
        INLINE_MINI_KB_QWERTY_1
    }
    val row2 = if (symMode) {
        INLINE_MINI_KB_NUM_2
    } else if (shiftUpper) {
        INLINE_MINI_KB_QWERTY_2.map { it.uppercase() }
    } else {
        INLINE_MINI_KB_QWERTY_2
    }
    val row3 = if (symMode) {
        INLINE_MINI_KB_NUM_3
    } else if (shiftUpper) {
        INLINE_MINI_KB_QWERTY_3.map { it.uppercase() }
    } else {
        INLINE_MINI_KB_QWERTY_3
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(rowGap)
    ) {
        // Row 1
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(keyGap)
        ) {
            row1.forEach { keyText ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.letterKeyBg)
                        .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = keyText
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onAppend(keyText)
                            if (shiftUpper && !symMode) shiftUpper = false
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = keyText,
                        color = colors.keyLabel,
                        fontSize = keyFontSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Row 2
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = if (symMode) 0.dp else 10.dp),
            horizontalArrangement = Arrangement.spacedBy(keyGap)
        ) {
            row2.forEach { keyText ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.letterKeyBg)
                        .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = keyText
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onAppend(keyText)
                            if (shiftUpper && !symMode) shiftUpper = false
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = keyText,
                        color = colors.keyLabel,
                        fontSize = keyFontSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Row 3: Shift / "," + 7 keys + Repeatable Backspace
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(keyGap)
        ) {
            if (!symMode) {
                Box(
                    modifier = Modifier
                        .weight(1.35f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (shiftUpper) colors.modifierActiveBg else colors.modifierKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_toggle_case)
                            selected = shiftUpper
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            shiftUpper = !shiftUpper
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (shiftUpper) NeximeIcons.ShiftFilled else NeximeIcons.ShiftOutline,
                        contentDescription = null,
                        tint = if (shiftUpper) colors.modifierActiveContent else colors.keyLabel,
                        modifier = Modifier.size(if (isCompact) 13.dp else 15.dp)
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1.35f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.letterKeyBg)
                        .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = ","
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onAppend(",")
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = ",",
                        color = colors.keyLabel,
                        fontSize = keyFontSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            row3.forEach { keyText ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.letterKeyBg)
                        .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = keyText
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onAppend(keyText)
                            if (shiftUpper && !symMode) shiftUpper = false
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = keyText,
                        color = colors.keyLabel,
                        fontSize = keyFontSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            NeximeRepeatableActionSurface(
                slotKey = "inline_mini_kb_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(6.dp),
                contentDescription = backspaceCd,
                onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                onFire = onBackspace,
                modifier = Modifier
                    .weight(1.35f)
                    .fillMaxHeight()
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(if (isCompact) 14.dp else 16.dp)
                )
            }
        }

        // Row 4: 123#/ABC | @ | . | Space | 收起
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(keyGap)
        ) {
            Box(
                modifier = Modifier
                    .weight(1.45f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (symMode) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = if (symMode) uiResources.getString(R.string.keyboard_switch_to_letters) else uiResources.getString(R.string.keyboard_switch_to_numbers_and_symbols)
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        symMode = !symMode
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (symMode) "ABC" else "123#",
                    color = if (symMode) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            listOf("@", ".").forEach { punct ->
                Box(
                    modifier = Modifier
                        .weight(0.95f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.letterKeyBg)
                        .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = punct
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            onAppend(punct)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = punct,
                        color = colors.keyLabel,
                        fontSize = keyFontSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(3.2f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.letterKeyBg)
                    .border(0.4.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = spaceCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.SPACE)
                        onAppend(" ")
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_space),
                    color = colors.keyHintLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false
                )
            }

            Box(
                modifier = Modifier
                    .weight(1.55f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = uiResources.getString(R.string.keyboard_collapse_mini_keyboard)
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        onCollapse()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_collapse),
                    color = colors.pillKeyContent,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

