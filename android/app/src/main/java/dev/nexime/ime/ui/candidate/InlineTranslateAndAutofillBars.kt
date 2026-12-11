package dev.nexime.ime

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalResources

@Composable
internal fun NeximeInlineTranslateBar(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val swapCd = stringResource(R.string.cd_translate_swap)
    val directionLabel = stringResource(state.inlineTranslateDirection.labelRes)
    val commitCd = stringResource(R.string.cd_translate_commit)
    val clearCd = stringResource(R.string.cd_translate_clear)
    val closeCd = stringResource(R.string.cd_translate_close)
    val placeholderText = stringResource(R.string.translate_bar_placeholder)
    val loadingText = stringResource(R.string.translate_bar_loading)

    val sourceText = state.inlineTranslateSourceText
    val resultText = state.inlineTranslateResultText
    val errorMsg = state.inlineTranslateErrorMessage?.takeIf { it.isNotBlank() }
    val hasSource = sourceText.isNotEmpty()
    val hasResult = resultText.isNotEmpty()
    val hasError = errorMsg != null
    val hasAnyContent = hasSource || hasResult || hasError
    val errorTint = if (colors.isDark) Color(0xFFF2B8B5) else Color(0xFFB3261E)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // Language direction swap pill
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.5f), RoundedCornerShape(50))
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = "$swapCd $directionLabel"
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onCycleTranslateDirection()
                }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = NeximeIcons.Translate,
                contentDescription = null,
                tint = colors.candidateHighlightText,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = directionLabel,
                color = colors.pillKeyContent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        // Source + Live translated preview / Error hint + Offline badge + Clear button
        Row(
            modifier = Modifier
                .weight(1f)
                .height(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.composingPopupBg)
                .border(
                    width = 0.6.dp,
                    color = if (hasError) errorTint.copy(alpha = 0.65f) else colors.divider.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp)
                )
                .padding(start = 8.dp, end = if (hasAnyContent) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(
                        if (hasError && hasSource) {
                            Modifier
                                .semantics {
                                    role = Role.Button
                                    contentDescription = uiResources.getString(R.string.keyboard_retry_translation)
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onRetryInlineTranslation()
                                }
                        } else {
                            Modifier
                        }
                    ),
                verticalArrangement = Arrangement.Center
            ) {
                when {
                    hasError -> {
                        if (hasSource) {
                            Text(
                                text = sourceText,
                                color = colors.keyHintLabel,
                                fontSize = 9.5.sp,
                                lineHeight = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = errorMsg,
                                    color = errorTint,
                                    fontSize = 11.sp,
                                    lineHeight = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Text(
                                    text = stringResource(R.string.keyboard_tap_to_retry),
                                    color = colors.candidateHighlightText,
                                    fontSize = 10.5.sp,
                                    lineHeight = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        } else {
                            Text(
                                text = errorMsg,
                                color = errorTint,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    hasSource && hasResult -> {
                        Text(
                            text = sourceText,
                            color = colors.keyHintLabel,
                            fontSize = 9.5.sp,
                            lineHeight = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "→ $resultText",
                            color = colors.candidateText,
                            fontSize = 12.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    hasSource -> {
                        if (state.inlineTranslateLoading) {
                            Text(
                                text = sourceText,
                                color = colors.candidateText,
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = loadingText,
                                color = colors.keyHintLabel,
                                fontSize = 9.5.sp,
                                lineHeight = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Text(
                                text = sourceText,
                                color = colors.candidateText,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    hasResult -> {
                        Text(
                            text = resultText,
                            color = colors.candidateText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    else -> {
                        Text(
                            text = if (state.inlineTranslateLoading) loadingText else placeholderText,
                            color = colors.keyHintLabel,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (hasResult && state.inlineTranslateOfflineFallback && !hasError) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(colors.modifierKeyBg)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.keyboard_offline),
                        color = colors.keyHintLabel,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
            if (hasAnyContent) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = clearCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                            callbacks.onClearInlineTranslation()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.headerIcon,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }

        // 1-tap commit pill when result is ready (blocked while loading or on error to prevent stale commit)
        if (hasResult && !state.inlineTranslateLoading && !hasError) {
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = commitCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onCommitInlineTranslation()
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_insert),
                    color = colors.actionKeyContent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        // Exit inline translate mode (distinct from Clear source/result button above)
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(colors.pillKeyBg)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = closeCd
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onToggleInlineTranslate()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.ArrowBack,
                contentDescription = null,
                tint = colors.pillKeyContent,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
internal fun NeximeForgetConfirmBar(
    word: String,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val confirmCd = stringResource(R.string.cd_forget_word_confirm)
    val cancelCd = stringResource(R.string.cd_panel_close)
    val subCharCd = stringResource(R.string.cd_subchar_commit)

    val wordChars = remember(word) {
        val out = ArrayList<String>(4)
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            out.add(String(Character.toChars(cp)))
            i += Character.charCount(cp)
        }
        out
    }
    val hasCjkMultiChar = remember(wordChars) {
        wordChars.size >= 2 && wordChars.any { ch ->
            val cp = ch.codePointAt(0)
            (cp in 0x4E00..0x9FFF) || (cp in 0x3400..0x4DBF) || (cp in 0x20000..0x2EBEF)
        }
    }
    val firstLabel = stringResource(R.string.keyboard_first)
    val lastLabel = stringResource(R.string.keyboard_last)
    val subCharPills = remember(wordChars, hasCjkMultiChar, firstLabel, lastLabel) {
        if (!hasCjkMultiChar) {
            emptyList()
        } else {
            wordChars.mapIndexed { idx, ch ->
                val tag = when (idx) {
                    0 -> firstLabel
                    wordChars.lastIndex -> lastLabel
                    else -> ""
                }
                Pair("$tag$ch", ch)
            }
        }
    }
    val shortWord = remember(word) {
        val cpLen = word.codePointCount(0, word.length)
        if (cpLen > 6) {
            val endIdx = word.offsetByCodePoints(0, 6)
            "${word.substring(0, endIdx)}…"
        } else {
            word
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (subCharPills.isNotEmpty()) {
            // Clean `以词定字` 1-tap single-char commit pills
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                subCharPills.forEach { (pillLabel, singleChar) ->
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.letterKeyBg)
                            .border(0.8.dp, colors.candidateHighlightText.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "$subCharCd $singleChar"
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onCandidateSubCharCommit(singleChar)
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = pillLabel,
                            color = colors.candidateText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(colors.pillKeyBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.DeleteForever,
                    contentDescription = null,
                    tint = colors.candidateHighlightText,
                    modifier = Modifier.size(16.dp)
                )
            }

            Text(
                text = stringResource(R.string.keyboard_stop_suggesting_1_s, word),
                color = colors.candidateText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        Box(
            modifier = Modifier
                .height(30.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.actionKeyBg)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = confirmCd
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onForgetWordConfirm(word)
                }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.keyboard_block_1_s, shortWord),
                color = colors.actionKeyContent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        Box(
            modifier = Modifier
                .height(30.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = cancelCd
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onForgetWordCancel()
                }
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.keyboard_cancel),
                color = colors.pillKeyContent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun NeximeInlineAutofillStrip(
    views: List<View>,
    isIncognito: Boolean,
    onShowToolbar: () -> Unit,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val appsCd = stringResource(R.string.cd_toolbar_apps)
    val hideCd = stringResource(R.string.cd_key_hide_keyboard)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // Compact left button to reveal the idle toolbar if needed
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = appsCd
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    onShowToolbar()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.ChevronRight,
                contentDescription = null,
                tint = colors.headerIcon,
                modifier = Modifier.size(18.dp)
            )
        }

        if (isIncognito) {
            NeximeIncognitoBadgePill()
        }

        LazyRow(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            itemsIndexed(
                items = views,
                key = { idx, view -> "autofill_${idx}_${System.identityHashCode(view)}" }
            ) { _, suggestionView ->
                AndroidView(
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            (suggestionView.parent as? ViewGroup)?.removeView(suggestionView)
                            addView(
                                suggestionView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    android.view.Gravity.CENTER_VERTICAL
                                )
                            )
                        }
                    },
                    update = { container ->
                        if (suggestionView.parent !== container) {
                            (suggestionView.parent as? ViewGroup)?.removeView(suggestionView)
                            container.removeAllViews()
                            container.addView(
                                suggestionView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    android.view.Gravity.CENTER_VERTICAL
                                )
                            )
                        }
                    },
                    onRelease = { container ->
                        container.removeAllViews()
                    },
                    modifier = Modifier.fillMaxHeight()
                )
            }
        }

        Box(
            modifier = Modifier
                .width(34.dp)
                .fillMaxHeight()
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = hideCd
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onHideKeyboard()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.KeyboardHide,
                contentDescription = null,
                tint = colors.headerIcon,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
internal fun NeximeIncognitoBadgePill() {
    val colors = LocalNeximeColors.current
    val incognitoCd = stringResource(R.string.cd_incognito_active)

    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(50))
            .background(colors.incognitoBannerBg)
            .border(0.7.dp, colors.divider.copy(alpha = 0.7f), RoundedCornerShape(50))
            .semantics(mergeDescendants = true) {
                contentDescription = incognitoCd
            }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = NeximeIcons.Incognito,
            contentDescription = null,
            tint = colors.incognitoBannerContent,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
internal fun NeximeToolboxCircleButton(
    active: Boolean,
    callbacks: NeximeKeyboardCallbacks,
    buttonSize: Dp = 36.dp
) {
    val colors = LocalNeximeColors.current
    val appsCd = stringResource(R.string.cd_toolbar_apps)
    val iconSize = if (buttonSize < 32.dp) 15.dp else 19.dp
    Box(
        modifier = Modifier
            .padding(start = 5.dp, end = 2.dp)
            .size(buttonSize)
            .clip(CircleShape)
            .background(
                if (active) {
                    colors.modifierActiveBg
                } else {
                    colors.modifierKeyBg.copy(alpha = 0.85f)
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = appsCd
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                callbacks.onSetOverlayPanel(
                    if (active) NeximeOverlayPanel.NONE else NeximeOverlayPanel.TOOLBOX
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = NeximeIcons.AppsGrid,
            contentDescription = null,
            tint = if (active) colors.modifierActiveContent else colors.headerIcon,
            modifier = Modifier.size(iconSize)
        )
    }
}

@Composable
internal fun NeximeSymbolHeaderCategoryBar(
    state: NeximeUiState,
    selectedCategory: Int,
    callbacks: NeximeKeyboardCallbacks,
    onOpenSymbolCategory: ((Int) -> Unit)?
) {
    val colors = LocalNeximeColors.current
    val backCd = stringResource(R.string.cd_panel_back)
    val allSymbolsCd = stringResource(R.string.cd_key_symbols)
    val inFullSymbols = state.overlayPanel == NeximeOverlayPanel.FULL_SYMBOLS
    val scrollState = rememberScrollState()
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    val tabBounds = remember { HashMap<Int, Pair<Int, Int>>() }

    LaunchedEffect(selectedCategory, inFullSymbols, viewportWidthPx) {
        if (!inFullSymbols || viewportWidthPx <= 0) return@LaunchedEffect
        val safeIdx = selectedCategory.coerceIn(0, NEXIME_SYMBOL_CATEGORIES.lastIndex)
        var bounds = tabBounds[safeIdx]
        if (bounds == null) {
            withFrameNanos { }
            bounds = tabBounds[safeIdx]
        }
        if (bounds != null) {
            val (itemLeft, itemWidth) = bounds
            val itemRight = itemLeft + itemWidth
            val curStart = scrollState.value
            val curEnd = curStart + viewportWidthPx
            val pad = (viewportWidthPx * 0.14f).toInt()
            when {
                safeIdx <= 0 -> scrollState.animateScrollTo(0, tween(durationMillis = 120))
                itemLeft < curStart + pad -> {
                    scrollState.animateScrollTo((itemLeft - pad).coerceAtLeast(0), tween(durationMillis = 120))
                }
                itemRight > curEnd - pad -> {
                    scrollState.animateScrollTo(
                        (itemRight - viewportWidthPx + pad).coerceAtLeast(0),
                        tween(durationMillis = 120)
                    )
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        NeximeToolboxCircleButton(
            active = state.overlayPanel == NeximeOverlayPanel.TOOLBOX,
            callbacks = callbacks
        )

        // Iconic 10-category quick tabs
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .onGloballyPositioned { viewportWidthPx = it.size.width }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState)
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                NEXIME_SYMBOL_CATEGORIES.forEachIndexed { idx, cat ->
                    val categoryTitle = stringResource(cat.titleRes)
                    val isSelected = inFullSymbols && idx == selectedCategory
                    val tabTint = if (isSelected) colors.modifierActiveContent else colors.keyLabel
                    Box(
                        modifier = Modifier
                            .size(width = 34.dp, height = 30.dp)
                            .onGloballyPositioned { coords ->
                                tabBounds[idx] = Pair(
                                    coords.positionInParent().x.roundToInt(),
                                    coords.size.width
                                )
                            }
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                contentDescription = categoryTitle
                                selected = isSelected
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                onOpenSymbolCategory?.invoke(idx)
                                if (!inFullSymbols) {
                                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.FULL_SYMBOLS)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        when (cat.id) {
                            "common" -> Icon(
                                imageVector = NeximeIcons.StarCommon,
                                contentDescription = null,
                                tint = tabTint,
                                modifier = Modifier.size(15.5.dp)
                            )
                            "kaomoji" -> Icon(
                                imageVector = NeximeIcons.KaomojiFace,
                                contentDescription = null,
                                tint = tabTint,
                                modifier = Modifier.size(16.dp)
                            )
                            else -> Text(
                                text = cat.iconGlyph,
                                color = tabTint,
                                fontSize = 15.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Compact 1-tap LaTeX keyboard jump pill
        val latexToolCd = stringResource(R.string.kb_tool_latex)
        Box(
            modifier = Modifier
                .padding(start = 3.dp)
                .height(30.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.pillKeyBg)
                .border(0.7.dp, colors.candidateHighlightText.copy(alpha = 0.45f), RoundedCornerShape(50))
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = latexToolCd
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onSetOverlayPanel(NeximeOverlayPanel.LATEX)
                }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.kb_tool_latex),
                color = colors.candidateHighlightText,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        // Right-side icon-only Full Symbols / Back pill
        Box(
            modifier = Modifier
                .padding(start = 3.dp, end = 6.dp)
                .size(width = 38.dp, height = 30.dp)
                .clip(RoundedCornerShape(50))
                .background(if (inFullSymbols) colors.pillKeyBg else colors.actionKeyBg)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = if (inFullSymbols) backCd else allSymbolsCd
                }
                .clickable {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    if (inFullSymbols) {
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    } else {
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.FULL_SYMBOLS)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (inFullSymbols) NeximeIcons.ArrowBack else NeximeIcons.SymbolsOmega,
                contentDescription = null,
                tint = if (inFullSymbols) colors.pillKeyContent else colors.actionKeyContent,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

internal fun smartClipEntityIcon(kind: SmartClipEntityKind): ImageVector = when (kind) {
    SmartClipEntityKind.OTP -> NeximeIcons.LockClosed
    SmartClipEntityKind.URL -> NeximeIcons.Globe
    SmartClipEntityKind.EMAIL -> NeximeIcons.Clipboard
    SmartClipEntityKind.PHONE -> NeximeIcons.NumpadGrid
}
