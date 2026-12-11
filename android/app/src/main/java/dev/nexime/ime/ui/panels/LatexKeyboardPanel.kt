package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalResources

/**
 * Dedicated STEM & Medical Grade Material You LaTeX math formula keyboard panel with:
 * - 6 categorized snippet tabs + session state hoisting (`initialCategory`, `initialShowMathQwerty`)
 * - Pure literal commit (`onCommitLatexLiteral`) bypassing calculator `=` and Chinese smart punctuation
 * - Smart Tab Jump (`⇥`, `onLatexSmartTabJump`) to leap across `{}{}`, `\partial`, `\right)`, and `\end{...}`
 * - 3-state Shift (`OFF -> ONCE -> CAPS_LOCK -> OFF`) in-panel 4-row Math QWERTY (`<= 10` keys/row)
 * - Responsive vertical/horizontal scaling for `75%` landscape (`< 165.dp`) and `72%` narrow (`< 320.dp`)
 */
@Composable
fun NeximeLatexPanel(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    bodyHeight: Dp,
    colors: NeximePalette,
    modifier: Modifier = Modifier,
    initialCategory: LatexCategory = LatexCategory.COMMON,
    onCategorySelected: (LatexCategory) -> Unit = {},
    initialShowMathQwerty: Boolean = false,
    onShowMathQwertyChanged: (Boolean) -> Unit = {},
    onCommitLatexLiteral: ((String) -> Unit)? = null,
    onLatexSmartTabJump: (() -> Unit)? = null,
    panelCallbacks: LatexPanelCallbacks? = null
) {
    val resolvedCallbacks = remember(callbacks, onCommitLatexLiteral, onLatexSmartTabJump, panelCallbacks) {
        panelCallbacks ?: LatexPanelCallbacks.fromKeyboardCallbacks(
            callbacks = callbacks,
            onCommitLatexLiteral = onCommitLatexLiteral,
            onLatexSmartTabJump = onLatexSmartTabJump
        )
    }
    NeximeLatexPanel(
        state = state,
        callbacks = resolvedCallbacks,
        bodyHeight = bodyHeight,
        colors = colors,
        modifier = modifier,
        initialCategory = initialCategory,
        onCategorySelected = onCategorySelected,
        initialShowMathQwerty = initialShowMathQwerty,
        onShowMathQwertyChanged = onShowMathQwertyChanged
    )
}

@Composable
fun NeximeLatexPanel(
    state: NeximeUiState,
    callbacks: LatexPanelCallbacks,
    bodyHeight: Dp,
    colors: NeximePalette,
    modifier: Modifier = Modifier,
    initialCategory: LatexCategory = LatexCategory.COMMON,
    onCategorySelected: (LatexCategory) -> Unit = {},
    initialShowMathQwerty: Boolean = false,
    onShowMathQwertyChanged: (Boolean) -> Unit = {}
) {
    val uiResources = LocalResources.current
    val isCompact = bodyHeight < 180.dp
    val isTightHeight = bodyHeight < 165.dp
    val isUltraCompact = bodyHeight < 146.dp

    var selectedCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
    var showMathQwerty by remember(initialShowMathQwerty) { mutableStateOf(initialShowMathQwerty) }
    var mathShiftState by remember { mutableStateOf(LatexMathShiftState.OFF) }
    val gridListState = rememberLazyListState()

    val closeCd = stringResource(R.string.cd_latex_close)
    val lettersCd = stringResource(R.string.cd_key_letters)
    val spaceCd = stringResource(R.string.cd_key_space)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val enterCd = stringResource(R.string.cd_action_enter)

    val snippets = remember(selectedCategory, state.recentLatexIds) {
        LatexCatalog.snippetsForCategory(selectedCategory, state.recentLatexIds)
    }

    LaunchedEffect(selectedCategory) {
        gridListState.scrollToItem(0)
    }

    val topBarHeight = when {
        isUltraCompact -> 24.dp
        isTightHeight -> 27.dp
        isCompact -> 29.dp
        else -> 32.dp
    }
    val quickVarBarHeight = when {
        isUltraCompact -> 21.dp
        isTightHeight -> 24.dp
        isCompact -> 25.dp
        else -> 27.dp
    }
    val bottomBarHeight = when {
        isUltraCompact -> 26.dp
        isTightHeight -> 29.dp
        isCompact -> 32.dp
        else -> 36.dp
    }
    val verticalGap = when {
        isUltraCompact -> 1.5.dp
        isTightHeight -> 2.dp
        isCompact -> 2.5.dp
        else -> 3.5.dp
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
    ) {
        val isNarrow = maxWidth < 320.dp
        val isVeryNarrow = maxWidth < 306.dp
        val horizontalPad = if (isNarrow) 3.dp else 5.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalPad, vertical = verticalGap),
            verticalArrangement = Arrangement.spacedBy(verticalGap)
        ) {
            // 1. Top row: Back-to-main-keyboard button + `abc` toggle + 6-tab category strip + quick $|$ & $$|$$ pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(topBarHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 2.5.dp else 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(width = if (isNarrow || isTightHeight) 28.dp else 34.dp, height = topBarHeight)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = closeCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onClosePanel()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.ArrowBack,
                        contentDescription = null,
                        tint = colors.pillKeyContent,
                        modifier = Modifier.size(if (isCompact) 14.dp else 16.dp)
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 3.dp else 4.dp)
                ) {
                    // Quick in-panel `abc` math variable keyboard tab
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (showMathQwerty) colors.modifierActiveBg else colors.modifierKeyBg)
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                contentDescription = uiResources.getString(R.string.keyboard_math_letters_and_numbers_keyboard)
                                selected = showMathQwerty
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                val next = !showMathQwerty
                                showMathQwerty = next
                                onShowMathQwertyChanged(next)
                            }
                            .padding(horizontal = if (isCompact || isNarrow) 7.dp else 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "abc",
                            color = if (showMathQwerty) colors.modifierActiveContent else colors.candidateHighlightText,
                            fontSize = if (isCompact) 10.sp else 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }

                    LatexCategory.entries.forEach { category ->
                        val categoryLabel = stringResource(category.labelRes)
                        val isSelected = !showMathQwerty && selectedCategory == category
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = categoryLabel
                                    selected = isSelected
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    if (selectedCategory != category) {
                                        selectedCategory = category
                                        onCategorySelected(category)
                                    }
                                    if (showMathQwerty) {
                                        showMathQwerty = false
                                        onShowMathQwertyChanged(false)
                                    }
                                }
                                .padding(horizontal = if (isCompact || isNarrow) 7.dp else 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = categoryLabel,
                                color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = if (isCompact) 10.sp else 11.5.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Quick $|$ inline math pill
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_insert_inline_math_delimiters)
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onCommitLatexSnippet("\$", "\$", "common_inline_math")
                        }
                        .padding(horizontal = if (isNarrow) 5.5.dp else if (isCompact) 7.dp else 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "\$|\$",
                        color = colors.pillKeyContent,
                        fontSize = if (isCompact || isNarrow) 10.sp else 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                // Quick $$|$$ display math pill
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_insert_display_math_delimiters)
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onCommitLatexSnippet("\$\$\n", "\n\$\$", "common_display_math")
                        }
                        .padding(horizontal = if (isNarrow) 5.5.dp else if (isCompact) 7.dp else 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isNarrow) "\$\$" else "\$\$|\$\$",
                        color = colors.pillKeyContent,
                        fontSize = if (isCompact || isNarrow) 10.sp else 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            // 2. Center stage: either in-panel 4-row Math QWERTY (`showMathQwerty`) OR Snippet Grid + Quick Variable Strip
            if (showMathQwerty) {
                LatexInlineMathQwertyGrid(
                    shiftState = mathShiftState,
                    onCycleShift = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        mathShiftState = when (mathShiftState) {
                            LatexMathShiftState.OFF -> LatexMathShiftState.ONCE
                            LatexMathShiftState.ONCE -> LatexMathShiftState.CAPS_LOCK
                            LatexMathShiftState.CAPS_LOCK -> LatexMathShiftState.OFF
                        }
                    },
                    onCommitDirect = { text ->
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onCommitLatexLiteral(text)
                        if (mathShiftState == LatexMathShiftState.ONCE &&
                            text.length == 1 &&
                            text[0] in 'A'..'Z'
                        ) {
                            mathShiftState = LatexMathShiftState.OFF
                        }
                    },
                    colors = colors,
                    isCompact = isCompact,
                    isUltraCompact = isUltraCompact,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            } else {
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    val columns = when {
                        maxWidth >= 480.dp -> 6
                        maxWidth < 280.dp -> 4
                        else -> 5
                    }
                    val keyHeight = when {
                        isUltraCompact -> 28.dp
                        isTightHeight -> 32.dp
                        isCompact -> 35.dp
                        else -> 41.dp
                    }
                    val keyGap = if (isCompact || isNarrow) 2.5.dp else 4.dp

                    if (snippets.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.composingPopupBg.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.keyboard_no_recent_formulas_tap_a_symbol_to_add_it_here),
                                color = colors.keyHintLabel,
                                fontSize = if (isCompact) 11.sp else 12.5.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 12.dp)
                            )
                        }
                    } else {
                        val rows = remember(snippets, columns) { snippets.chunked(columns) }
                        LazyColumn(
                            state = gridListState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(keyGap)
                        ) {
                            items(
                                items = rows,
                                key = { row -> row.first().id }
                            ) { rowSnippets ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(keyGap)
                                ) {
                                    for (col in 0 until columns) {
                                        val snippet = rowSnippets.getOrNull(col)
                                        if (snippet != null) {
                                            LatexSnippetKeyCell(
                                                snippet = snippet,
                                                colors = colors,
                                                isCompact = isCompact,
                                                isUltraCompact = isUltraCompact,
                                                keyHeight = keyHeight,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                                    callbacks.onCommitLatexSnippet(
                                                        snippet.beforeCursor,
                                                        snippet.afterCursor,
                                                        snippet.id
                                                    )
                                                }
                                            )
                                        } else {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 2b. Pinned Quick Math Variable, Digit & Operator Strip
                // Commits pure literals via `onCommitLatexLiteral` (never triggers `=` calculator or smart-punct)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(quickVarBarHeight)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 2.5.dp else 3.5.dp)
                ) {
                    LATEX_QUICK_MATH_VARS.forEach { sym ->
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .widthIn(min = if (isCompact || isNarrow) 26.dp else 30.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(colors.letterKeyBg)
                                .border(0.55.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(7.dp))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_math_character_1_s, sym)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    val commitVal = if (sym == "\\\\") "\\\\ " else sym
                                    callbacks.onCommitLatexLiteral(commitVal)
                                }
                                .padding(horizontal = if (isCompact || isNarrow) 6.dp else 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = sym,
                                color = colors.keyLabel,
                                fontSize = if (isUltraCompact) 11.sp else if (isCompact) 12.sp else 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            // 3. Bottom compact utility bar: (abc <-> ∑公式/∑) | \ | {} | ^ | _ | ⇥ | ← | → | ␣ | ⌫ | ↵
            LatexBottomUtilityBar(
                showMathQwerty = showMathQwerty,
                isCompact = isCompact,
                isUltraCompact = isUltraCompact,
                isNarrow = isNarrow,
                isVeryNarrow = isVeryNarrow,
                bottomBarHeight = bottomBarHeight,
                lettersCd = lettersCd,
                spaceCd = spaceCd,
                backspaceCd = backspaceCd,
                enterCd = enterCd,
                colors = colors,
                callbacks = callbacks,
                onToggleMathQwerty = {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    val next = !showMathQwerty
                    showMathQwerty = next
                    onShowMathQwertyChanged(next)
                }
            )
        }
    }
}

@Composable
private fun LatexBottomUtilityBar(
    showMathQwerty: Boolean,
    isCompact: Boolean,
    isUltraCompact: Boolean,
    isNarrow: Boolean,
    isVeryNarrow: Boolean,
    bottomBarHeight: Dp,
    lettersCd: String,
    spaceCd: String,
    backspaceCd: String,
    enterCd: String,
    colors: NeximePalette,
    callbacks: LatexPanelCallbacks,
    onToggleMathQwerty: () -> Unit
) {
    val barGap = when {
        isVeryNarrow -> 1.5.dp
        isNarrow -> 1.5.dp
        else -> 2.5.dp
    }
    val modeLabel = when {
        !showMathQwerty -> "abc"
        isNarrow -> "∑"
        else -> stringResource(R.string.keyboard_math)
    }
    val modeCd = if (showMathQwerty) stringResource(R.string.keyboard_return_to_latex_panel) else lettersCd
    val iconSize = if (isUltraCompact) 13.5.dp else if (isCompact || isNarrow) 14.5.dp else 17.dp

    if (isVeryNarrow) {
        // Ultra-narrow (< 306dp, e.g. 72% width on 360dp phone): pin mode + backspace + enter and scroll middle keys >= 26.5dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(bottomBarHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(barGap)
        ) {
            LatexUtilityTextKey(
                label = modeLabel,
                contentDescription = modeCd,
                bg = if (showMathQwerty) colors.actionKeyBg else colors.pillKeyBg,
                fg = if (showMathQwerty) colors.actionKeyContent else colors.pillKeyContent,
                isCompact = true,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .width(28.dp)
                    .fillMaxHeight(),
                onClick = onToggleMathQwerty
            )

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(barGap)
            ) {
                val cellMod = Modifier
                    .width(26.5.dp)
                    .fillMaxHeight()
                LatexMiddleUtilityButtons(
                    cellModifier = { cellMod },
                    isCompact = true,
                    iconSize = iconSize,
                    spaceCd = spaceCd,
                    colors = colors,
                    callbacks = callbacks
                )
            }

            NeximeRepeatableActionSurface(
                slotKey = "latex_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(8.dp),
                contentDescription = backspaceCd,
                onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                onFire = { callbacks.onBackspaceTap() },
                modifier = Modifier
                    .width(27.dp)
                    .fillMaxHeight()
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(iconSize)
                )
            }

            Box(
                modifier = Modifier
                    .width(28.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = enterCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.RETURN)
                        callbacks.onEnterTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.EnterReturn,
                    contentDescription = null,
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(iconSize)
                )
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(bottomBarHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(barGap)
        ) {
            LatexUtilityTextKey(
                label = modeLabel,
                contentDescription = modeCd,
                bg = if (showMathQwerty) colors.actionKeyBg else colors.pillKeyBg,
                fg = if (showMathQwerty) colors.actionKeyContent else colors.pillKeyContent,
                isCompact = isCompact || isNarrow,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .weight(if (isNarrow) 1.02f else 1.22f)
                    .fillMaxHeight(),
                onClick = onToggleMathQwerty
            )

            LatexMiddleUtilityButtons(
                cellModifier = { w ->
                    Modifier
                        .weight(w)
                        .fillMaxHeight()
                },
                isCompact = isCompact || isNarrow,
                iconSize = iconSize,
                spaceCd = spaceCd,
                colors = colors,
                callbacks = callbacks
            )

            NeximeRepeatableActionSurface(
                slotKey = "latex_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(8.dp),
                contentDescription = backspaceCd,
                onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                onFire = { callbacks.onBackspaceTap() },
                modifier = Modifier
                    .weight(1.02f)
                    .fillMaxHeight()
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(iconSize)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1.10f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = enterCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.RETURN)
                        callbacks.onEnterTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.EnterReturn,
                    contentDescription = null,
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(iconSize)
                )
            }
        }
    }
}

@Composable
private fun LatexMiddleUtilityButtons(
    cellModifier: (Float) -> Modifier,
    isCompact: Boolean,
    iconSize: Dp,
    spaceCd: String,
    colors: NeximePalette,
    callbacks: LatexPanelCallbacks
) {
    LatexUtilityTextKey(
        label = "\\",
        contentDescription = stringResource(R.string.keyboard_backslash),
        bg = colors.modifierKeyBg,
        fg = colors.keyLabel,
        isCompact = isCompact,
        modifier = cellModifier(0.92f),
        onClick = {
            callbacks.onKeyHaptic(KeyHapticKind.TAP)
            callbacks.onCommitLatexSnippet("\\", "", "util_bslash")
        }
    )
    LatexUtilityTextKey(
        label = "{}",
        contentDescription = stringResource(R.string.keyboard_braces),
        bg = colors.modifierKeyBg,
        fg = colors.keyLabel,
        isCompact = isCompact,
        modifier = cellModifier(0.95f),
        onClick = {
            callbacks.onKeyHaptic(KeyHapticKind.TAP)
            callbacks.onCommitLatexSnippet("{", "}", "util_braces")
        }
    )
    LatexUtilityTextKey(
        label = "^",
        contentDescription = stringResource(R.string.keyboard_superscript),
        bg = colors.modifierKeyBg,
        fg = colors.keyLabel,
        isCompact = isCompact,
        modifier = cellModifier(0.92f),
        onClick = {
            callbacks.onKeyHaptic(KeyHapticKind.TAP)
            callbacks.onCommitLatexSnippet("^{", "}", "util_sup")
        }
    )
    LatexUtilityTextKey(
        label = "_",
        contentDescription = stringResource(R.string.keyboard_subscript),
        bg = colors.modifierKeyBg,
        fg = colors.keyLabel,
        isCompact = isCompact,
        modifier = cellModifier(0.92f),
        onClick = {
            callbacks.onKeyHaptic(KeyHapticKind.TAP)
            callbacks.onCommitLatexSnippet("_{", "}", "util_sub")
        }
    )
    LatexUtilityTextKey(
        label = "⇥",
        contentDescription = stringResource(R.string.keyboard_jump_to_next_placeholder),
        bg = colors.pillKeyBg,
        fg = colors.pillKeyContent,
        isCompact = isCompact,
        fontWeight = FontWeight.Bold,
        modifier = cellModifier(0.95f),
        onClick = {
            callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
            callbacks.onLatexSmartTabJump()
        }
    )
    NeximeRepeatableActionSurface(
        slotKey = "latex_cursor_left",
        normalBg = colors.modifierKeyBg,
        pressedBg = colors.modifierKeyPressedBg,
        shape = RoundedCornerShape(8.dp),
        contentDescription = stringResource(R.string.keyboard_move_cursor_left),
        onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
        onFire = { callbacks.onCursorMove(-1) },
        modifier = cellModifier(0.92f)
    ) {
        Icon(
            imageVector = NeximeIcons.DpadLeft,
            contentDescription = null,
            tint = colors.keyLabel,
            modifier = Modifier.size(iconSize)
        )
    }
    NeximeRepeatableActionSurface(
        slotKey = "latex_cursor_right",
        normalBg = colors.modifierKeyBg,
        pressedBg = colors.modifierKeyPressedBg,
        shape = RoundedCornerShape(8.dp),
        contentDescription = stringResource(R.string.keyboard_move_cursor_right),
        onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.CURSOR_MOVE) },
        onFire = { callbacks.onCursorMove(1) },
        modifier = cellModifier(0.92f)
    ) {
        Icon(
            imageVector = NeximeIcons.DpadRight,
            contentDescription = null,
            tint = colors.keyLabel,
            modifier = Modifier.size(iconSize)
        )
    }
    Box(
        modifier = cellModifier(1.00f)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.letterKeyBg)
            .then(
                if (colors.showKeyBorders) {
                    Modifier.border(0.6.dp, colors.divider.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                } else {
                    Modifier
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = spaceCd
            }
            .clickable {
                callbacks.onKeyHaptic(KeyHapticKind.SPACE)
                callbacks.onSpaceTap()
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = NeximeIcons.SpaceBar,
            contentDescription = null,
            tint = colors.keyLabel,
            modifier = Modifier.size(iconSize)
        )
    }
}

