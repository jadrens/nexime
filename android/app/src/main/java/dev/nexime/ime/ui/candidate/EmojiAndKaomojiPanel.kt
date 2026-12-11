package dev.nexime.ime

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Alias for [NeximeEmojiKaomojiPanel] providing the full NexIME categorized Emoji,
 * bilingual keyword search, inline mini search keyboard, UTS #51 skin-tone picker, and Kaomoji panel.
 */
@Composable
fun NeximeEmojiPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    NeximeEmojiKaomojiPanel(
        state = state,
        bodyHeight = bodyHeight,
        callbacks = callbacks,
        modifier = modifier
    )
}

/**
 * Full NexIME Categorized Emoji (~781 curated emojis across 8 categories + RECENT),
 * Bilingual Instant Search with Inline Mini A-Z Keyboard, UTS #51 Skin-Tone Picker, and Kaomoji Panel
 * (`NeximeOverlayPanel.EMOJI_KAOMOJI`).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NeximeEmojiKaomojiPanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val searchCd = stringResource(R.string.cd_panel_emoji_search)
    val closeCd = stringResource(R.string.cd_panel_close)
    val lettersCd = stringResource(R.string.cd_key_letters)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val kaomojiCd = stringResource(R.string.cd_symbol_cat_kaomoji)

    var showKaomoji by remember { mutableStateOf(false) }
    var selectedCategory by remember {
        mutableStateOf(
            if (state.recentEmojis.isNotEmpty()) EmojiCategory.RECENT else EmojiCategory.SMILEYS
        )
    }
    var selectedKaomojiCategory by remember {
        mutableStateOf(
            if (state.recentKaomoji.isNotEmpty()) KaomojiCategory.RECENT else KaomojiCategory.HAPPY
        )
    }
    var searchActive by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var skinToneEntry by remember { mutableStateOf<EmojiEntry?>(null) }

    val gridListState = rememberLazyListState()
    val kaomojiListState = rememberLazyListState()
    val activeKaomojiList = remember(selectedKaomojiCategory, state.recentKaomoji) {
        if (selectedKaomojiCategory == KaomojiCategory.RECENT) {
            if (state.recentKaomoji.isNotEmpty()) {
                state.recentKaomoji
            } else {
                KaomojiCatalog.byCategory(KaomojiCategory.RECENT)
            }
        } else {
            KaomojiCatalog.byCategory(selectedKaomojiCategory)
        }
    }
    val kaomojiRows = remember(activeKaomojiList) { activeKaomojiList.chunked(3) }

    val recentEntries = remember(state.recentEmojis) {
        state.recentEmojis.map { em ->
            EmojiCatalog.findEntry(em) ?: EmojiEntry(
                emoji = em,
                category = EmojiCategory.RECENT,
                keywords = ""
            )
        }
    }

    val searchResults = remember(searchQuery, recentEntries) {
        if (searchQuery.isBlank()) {
            if (recentEntries.isNotEmpty()) recentEntries else EmojiCatalog.byCategory(EmojiCategory.SMILEYS).take(32)
        } else {
            EmojiCatalog.search(searchQuery, limit = 80)
        }
    }

    val activeEntries = remember(selectedCategory, recentEntries, searchQuery, searchActive) {
        when {
            searchQuery.isNotBlank() || searchActive -> searchResults
            selectedCategory == EmojiCategory.RECENT -> recentEntries
            else -> EmojiCatalog.byCategory(selectedCategory)
        }
    }

    val emojiRows = remember(activeEntries) { activeEntries.chunked(8) }

    LaunchedEffect(selectedCategory, searchQuery, showKaomoji, searchActive) {
        skinToneEntry = null
        runCatching { gridListState.scrollToItem(0) }
    }

    LaunchedEffect(selectedKaomojiCategory, showKaomoji) {
        if (showKaomoji) {
            runCatching { kaomojiListState.scrollToItem(0) }
        }
    }

    fun commitEmoji(selectedEmoji: String) {
        callbacks.onKeyHaptic(KeyHapticKind.TAP)
        callbacks.onEmojiSearchCommit(selectedEmoji)
        skinToneEntry = null
    }

    val panelVerticalPad = if (searchActive && bodyHeight < 175.dp) 2.dp else 3.dp
    val panelSpacing = if (searchActive && bodyHeight < 175.dp) 2.dp else 3.dp
    val topBarHeight = if (searchActive && bodyHeight < 175.dp) 26.dp else 30.dp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 6.dp, vertical = panelVerticalPad),
        verticalArrangement = Arrangement.spacedBy(panelSpacing)
    ) {
        // 1. Top Search & Bilingual Quick-Tag Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(topBarHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Toggleable inline search pill
            Row(
                modifier = Modifier
                    .widthIn(min = 96.dp, max = if (searchActive) 220.dp else 128.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(if (searchActive || searchQuery.isNotEmpty()) colors.composingPopupBg else colors.modifierKeyBg)
                    .border(
                        width = if (searchActive) 1.dp else 0.5.dp,
                        color = if (searchActive) colors.actionKeyBg else colors.divider.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(50)
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = searchCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        showKaomoji = false
                        skinToneEntry = null
                        searchActive = !searchActive
                    }
                    .padding(start = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.Search,
                    contentDescription = null,
                    tint = if (searchActive) colors.candidateHighlightText else colors.headerIcon,
                    modifier = Modifier.size(14.5.dp)
                )
                Text(
                    text = if (searchQuery.isNotEmpty()) searchQuery else if (searchActive) stringResource(R.string.keyboard_enter_a_keyword) else stringResource(R.string.keyboard_search_emoji),
                    color = if (searchQuery.isNotEmpty()) colors.keyLabel else colors.keyHintLabel,
                    fontSize = 11.5.sp,
                    fontWeight = if (searchQuery.isNotEmpty()) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (searchQuery.isNotEmpty() || searchActive) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = closeCd
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                if (searchQuery.isNotEmpty()) {
                                    searchQuery = ""
                                } else {
                                    searchActive = false
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.CloseX,
                            contentDescription = null,
                            tint = colors.headerIcon,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }

            // Bilingual quick-tag chips
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                EMOJI_SEARCH_QUICK_TAGS.forEach { tag ->
                    val tagActive = !showKaomoji && searchQuery.equals(tag, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .height(25.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (tagActive) colors.modifierActiveBg else colors.modifierKeyBg.copy(alpha = 0.85f))
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = tag
                                selected = tagActive
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                showKaomoji = false
                                searchQuery = if (tagActive) "" else tag
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tag,
                            color = if (tagActive) colors.modifierActiveContent else colors.keyLabel,
                            fontSize = 11.sp,
                            fontWeight = if (tagActive) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }
            }

            // Compact Kaomoji mode toggle pill
            Box(
                modifier = Modifier
                    .size(width = 34.dp, height = 28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (showKaomoji) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        contentDescription = kaomojiCd
                        selected = showKaomoji
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        searchActive = false
                        skinToneEntry = null
                        showKaomoji = !showKaomoji
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.KaomojiFace,
                    contentDescription = null,
                    tint = if (showKaomoji) colors.modifierActiveContent else colors.headerIcon,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // 2. Inline Long-Press Skin-Tone Selector Strip (automatically hidden while inline search keyboard is active)
        val picker = skinToneEntry
        if (picker != null && picker.skinTones.isNotEmpty() && !showKaomoji && !searchActive) {
            val allVariants = remember(picker) { listOf(picker.emoji) + picker.skinTones }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.popupBg)
                    .border(1.dp, colors.actionKeyBg.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                allVariants.forEach { variant ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { commitEmoji(variant) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = renderEmojiCompatText(variant),
                            fontSize = 22.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(colors.modifierKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = closeCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            skinToneEntry = null
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = null,
                        tint = colors.headerIcon,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }

        // 3. Main Content Area (Kaomoji Grid / Emoji Search + Mini Keyboard / Full Categorized Emoji Grid)
        if (showKaomoji) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                // 10-tab scrollable Kaomoji category pill rail (最近 + 9 emotion categories)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    KaomojiCategory.entries.forEach { cat ->
                        val isSelected = selectedKaomojiCategory == cat
                        val tabLabel = stringResource(cat.labelRes)
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (isSelected) colors.modifierActiveBg else colors.modifierKeyBg)
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    contentDescription = tabLabel
                                    selected = isSelected
                                }
                                .clickable {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    selectedKaomojiCategory = cat
                                }
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tabLabel,
                                color = if (isSelected) colors.modifierActiveContent else colors.keyLabel,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

                LazyColumn(
                    state = kaomojiListState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(kaomojiRows) { rowKaomoji ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            rowKaomoji.forEach { kao ->
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.letterKeyBg)
                                        .border(0.5.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                                        .semantics(mergeDescendants = true) {
                                            role = Role.Button
                                            contentDescription = kao
                                        }
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onCommitKaomoji(kao)
                                        }
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = kao,
                                        color = colors.keyLabel,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            if (rowKaomoji.size < 3) {
                                Spacer(modifier = Modifier.weight((3 - rowKaomoji.size).toFloat()))
                            }
                        }
                    }
                }
            }
        } else if (searchActive) {
            // Anti-clipping split view: crisp single-row horizontal LazyRow results directly above inline mini A-Z keyboard
            // (bottom category rail is hidden while searchActive to reclaim 35dp for full touch targets even at 156dp landscape)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(panelSpacing)
            ) {
                val resultStripHeight = when {
                    bodyHeight < 145.dp -> 32.dp
                    bodyHeight < 165.dp -> 38.dp
                    else -> 42.dp
                }
                if (activeEntries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(resultStripHeight),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.keyboard_no_emoji_found_for_1_s, searchQuery),
                            color = colors.keyHintLabel,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                } else {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(resultStripHeight),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(
                            items = activeEntries,
                            key = { entry -> "sr_${entry.emoji}" }
                        ) { entry ->
                            Box(
                                modifier = Modifier
                                    .width(40.dp)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(8.dp))
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        contentDescription = entry.keywords.substringBefore(' ').ifEmpty { entry.emoji }
                                    }
                                    .combinedClickable(
                                        onClick = { commitEmoji(entry.emoji) },
                                        onLongClick = {
                                            if (entry.skinTones.isNotEmpty()) {
                                                callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                                searchActive = false
                                                skinToneEntry = entry
                                            } else {
                                                commitEmoji(entry.emoji)
                                            }
                                        }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = renderEmojiCompatText(entry.emoji),
                                    fontSize = 22.sp,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1
                                )
                                if (entry.skinTones.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(end = 3.dp, bottom = 3.dp)
                                            .size(4.dp)
                                            .clip(CircleShape)
                                            .background(colors.keyHintLabel.copy(alpha = 0.65f))
                                    )
                                }
                            }
                        }
                    }
                }

                // Inline 3-row mini A-Z + Space + Backspace search keyboard
                EmojiInlineMiniSearchKeyboard(
                    isCompact = bodyHeight < 175.dp,
                    onAppend = { ch ->
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        if (searchQuery.length < 24) {
                            searchQuery += ch
                        }
                    },
                    onBackspace = {
                        callbacks.onKeyHaptic(KeyHapticKind.DELETE)
                        if (searchQuery.isNotEmpty()) {
                            searchQuery = searchQuery.dropLast(1)
                        }
                    },
                    onDone = {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        searchActive = false
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }
        } else {
            // Standard Full Categorized Emoji Grid
            if (activeEntries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (searchQuery.isNotBlank()) {
                                stringResource(R.string.keyboard_no_emoji_found_for_1_s, searchQuery)
                            } else {
                                stringResource(R.string.keyboard_no_recently_used_emoji)
                            },
                            color = colors.keyHintLabel,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                        if (selectedCategory == EmojiCategory.RECENT && searchQuery.isBlank()) {
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.pillKeyBg)
                                    .clickable {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        selectedCategory = EmojiCategory.SMILEYS
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.keyboard_browse_all_emoji),
                                    color = colors.pillKeyContent,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = gridListState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(emojiRows) { rowEntries ->
                        EmojiGridRow(
                            rowEntries = rowEntries,
                            rowHeight = 38.dp,
                            onTap = { entry -> commitEmoji(entry.emoji) },
                            onLongPress = { entry ->
                                if (entry.skinTones.isNotEmpty()) {
                                    callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                    skinToneEntry = entry
                                } else {
                                    commitEmoji(entry.emoji)
                                }
                            }
                        )
                    }
                }
            }
        }

        // 4. Bottom Action Bar: ABC | Category Tab Rail (RECENT + 8 Categories) | Repeatable Backspace
        // Hidden during inline search so mini A-Z rows never clip at 75% (171dp) or landscape (156dp)
        if (!searchActive) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Return-to-ABC pill
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = lettersCd
                    }
                    .clickable {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "ABC",
                    color = colors.pillKeyContent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            // Scrollable Category Tab Rail (RECENT + 8 EmojiCategory tabs)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                EmojiCategory.entries.forEach { cat ->
                    val categoryLabel = stringResource(
                        when (cat) {
                            EmojiCategory.RECENT -> R.string.keyboard_recent
                            EmojiCategory.SMILEYS -> R.string.keyboard_emoji_smileys
                            EmojiCategory.PEOPLE -> R.string.keyboard_emoji_people
                            EmojiCategory.ANIMALS -> R.string.keyboard_animals
                            EmojiCategory.FOOD -> R.string.keyboard_emoji_food
                            EmojiCategory.TRAVEL -> R.string.keyboard_emoji_travel
                            EmojiCategory.ACTIVITIES -> R.string.keyboard_emoji_activities
                            EmojiCategory.OBJECTS -> R.string.keyboard_emoji_objects
                            EmojiCategory.SYMBOLS_FLAGS -> R.string.keyboard_symbols
                        }
                    )
                    val isSelected = !showKaomoji && searchQuery.isBlank() && !searchActive && selectedCategory == cat
                    Box(
                        modifier = Modifier
                            .size(width = 32.dp, height = 30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (isSelected) colors.modifierActiveBg.copy(alpha = 0.24f) else Color.Transparent
                            )
                            .border(
                                width = if (isSelected) 0.9.dp else 0.dp,
                                color = if (isSelected) colors.candidateHighlightText.copy(alpha = 0.65f) else Color.Transparent,
                                shape = RoundedCornerShape(8.dp)
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                contentDescription = categoryLabel
                                selected = isSelected
                            }
                            .clickable {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                showKaomoji = false
                                searchActive = false
                                searchQuery = ""
                                selectedCategory = cat
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = renderEmojiCompatText(cat.icon),
                            fontSize = 15.5.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1
                        )
                    }
                }
            }

            // Repeatable Backspace
            NeximeRepeatableActionSurface(
                slotKey = "emoji_panel_backspace",
                normalBg = colors.modifierKeyBg,
                pressedBg = colors.modifierKeyPressedBg,
                shape = RoundedCornerShape(50),
                contentDescription = backspaceCd,
                onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                onFire = { callbacks.onBackspaceTap() },
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EmojiGridRow(
    rowEntries: List<EmojiEntry>,
    rowHeight: Dp,
    onTap: (EmojiEntry) -> Unit,
    onLongPress: (EmojiEntry) -> Unit
) {
    val colors = LocalNeximeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight)
    ) {
        rowEntries.forEach { entry ->
            val rendered = remember(entry.emoji) { renderEmojiCompatText(entry.emoji) }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = entry.keywords.substringBefore(' ').ifEmpty { entry.emoji }
                    }
                    .combinedClickable(
                        onClick = { onTap(entry) },
                        onLongClick = { onLongPress(entry) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = rendered,
                    fontSize = 21.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1
                )
                if (entry.skinTones.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 3.dp, bottom = 3.dp)
                            .size(4.dp)
                            .clip(CircleShape)
                            .background(colors.keyHintLabel.copy(alpha = 0.65f))
                    )
                }
            }
        }
        if (rowEntries.size < 8) {
            Spacer(modifier = Modifier.weight((8 - rowEntries.size).toFloat()))
        }
    }
}

@Composable
private fun EmojiInlineMiniSearchKeyboard(
    isCompact: Boolean = false,
    onAppend: (String) -> Unit,
    onBackspace: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val doneCd = stringResource(R.string.cd_action_done)
    val spaceCd = stringResource(R.string.cd_emoji_search_space)
    val rowGap = if (isCompact) 1.5.dp else 2.dp
    val iconSz = if (isCompact) 13.dp else 15.dp

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.modifierKeyBg.copy(alpha = 0.45f))
            .padding(horizontal = 2.dp, vertical = rowGap),
        verticalArrangement = Arrangement.spacedBy(rowGap)
    ) {
        // Row 1: q..p
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            EMOJI_MINI_KB_ROW_1.forEach { ch ->
                MiniSearchKeyCap(
                    label = ch,
                    isCompact = isCompact,
                    modifier = Modifier.weight(1f),
                    onClick = { onAppend(ch) }
                )
            }
        }

        // Row 2: a..l
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            EMOJI_MINI_KB_ROW_2.forEach { ch ->
                MiniSearchKeyCap(
                    label = ch,
                    isCompact = isCompact,
                    modifier = Modifier.weight(1f),
                    onClick = { onAppend(ch) }
                )
            }
        }

        // Row 3: Done | z..m | Space | Backspace
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1.25f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.actionKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = doneCd
                    }
                    .clickable(onClick = onDone),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.CheckDone,
                    contentDescription = null,
                    tint = colors.actionKeyContent,
                    modifier = Modifier.size(iconSz)
                )
            }

            EMOJI_MINI_KB_ROW_3.forEach { ch ->
                MiniSearchKeyCap(
                    label = ch,
                    isCompact = isCompact,
                    modifier = Modifier.weight(1f),
                    onClick = { onAppend(ch) }
                )
            }

            Box(
                modifier = Modifier
                    .weight(0.9f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = spaceCd
                    }
                    .clickable { onAppend(" ") },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.SpaceBar,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(iconSz)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1.25f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = backspaceCd
                    }
                    .clickable(onClick = onBackspace),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = NeximeIcons.Backspace,
                    contentDescription = null,
                    tint = colors.keyLabel,
                    modifier = Modifier.size(iconSz)
                )
            }
        }
    }
}

@Composable
private fun MiniSearchKeyCap(
    label: String,
    isCompact: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(colors.letterKeyBg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = colors.keyLabel,
            fontSize = if (isCompact) 11.sp else 13.sp,
            lineHeight = if (isCompact) 11.sp else 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
internal fun MoreRailIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 3.dp, vertical = 2.5.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.modifierKeyBg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.keyLabel,
            modifier = Modifier
                .size(20.dp)
                .alpha(if (enabled) 1f else 0.35f)
        )
    }
}

@Composable
internal fun MoreRailRepeatableBackspaceButton(
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val currentCallbacks = rememberUpdatedState(callbacks)
    val backspaceCd = stringResource(R.string.cd_key_backspace)
    var pressed by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { pressed = false }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = backspaceCd
                onClick(label = backspaceCd) {
                    currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                    currentCallbacks.value.onBackspaceTap()
                    true
                }
            }
            .pointerInput(Unit) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        var repeatJob: Job? = null
                        try {
                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.DELETE)
                            currentCallbacks.value.onBackspaceTap()
                            repeatJob = launch {
                                delay(380L)
                                while (isActive && pressed) {
                                    currentCallbacks.value.onBackspaceTap()
                                    delay(50L)
                                }
                            }
                            val up = waitForUpOrCancellation()
                            up?.consume()
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = NeximeIcons.Backspace,
            contentDescription = null,
            tint = colors.keyLabel,
            modifier = Modifier.size(19.dp)
        )
    }
}
