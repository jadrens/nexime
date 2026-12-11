package dev.nexime.ime

import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

// =================================================================================================
// Unified Multi-Touch Rollover, Shift Chording, Glide Trail & Persistent Preview Overlay (QWERTY)
// =================================================================================================

internal enum class UnifiedFlickState {
    NONE,
    UP,
    DOWN
}

internal data class UnifiedKeyMeta(
    val id: String,
    val baseChar: Char?,
    val displayLabel: String,
    val hint: String?,
    val alternates: List<String>,
    val flickUpSymbol: String? = null,
    val isShift: Boolean = false,
    val isModifierStyle: Boolean = false,
    val isLetter: Boolean = false
)

internal data class ActiveUnifiedTouch(
    val pointerId: PointerId,
    val startKeyId: String,
    var keyId: String,
    val downPos: Offset,
    var currentPos: Offset,
    val downTimeMs: Long,
    val isShiftChord: Boolean = false,
    var shiftDraggedToLetter: Boolean = false,
    var isGlide: Boolean = false,
    var flickState: UnifiedFlickState = UnifiedFlickState.NONE,
    var isAltStripOpen: Boolean = false,
    var altItems: List<String> = emptyList(),
    var altReversed: Boolean = false,
    var altStripLeftPx: Float = 0f,
    var altCellWidthPx: Float = 0f,
    var altOpenX: Float = 0f,
    var altSelectedIndex: Int = 0,
    var committed: Boolean = false,
    var totalPathPx: Float = 0f,
    var minX: Float = downPos.x,
    var maxX: Float = downPos.x,
    val visitedKeyIds: MutableSet<String> = LinkedHashSet(),
    val visitedRows: MutableSet<Int> = mutableSetOf(),
    val preGlidePoints: MutableList<Pair<Offset, Long>> = ArrayList(16),
    var longPressJob: Job? = null
)

internal fun primeRowIndexOf(keyId: String?): Int = when {
    keyId == null -> 0
    keyId.startsWith("prime_r1_") -> 1
    keyId.startsWith("prime_r2_") -> 2
    keyId.startsWith("prime_r3_") -> 3
    else -> 0
}

internal data class GlideTrailSample(
    val pos: Offset,
    val timeMs: Long
)

internal sealed class UnifiedPreviewState {
    data class Single(
        val keyRect: Rect,
        val label: String,
        val isAccentFlick: Boolean = false
    ) : UnifiedPreviewState()

    data class Alternates(
        val keyRect: Rect,
        val items: List<String>,
        val selectedIndex: Int,
        val reversed: Boolean,
        val stripLeftPx: Float,
        val cellWidthDp: Dp
    ) : UnifiedPreviewState()
}

internal const val SLOT_PRIME_SHIFT = "prime_shift"


@Composable
internal fun PrimeGlideTrailAndPreviewOverlay(
    glideTrail: List<GlideTrailSample>,
    glideTrailAlpha: Float,
    previewState: UnifiedPreviewState?,
    showNumberRow: Boolean,
    gridWidthPx: Float,
    altMarginPx: Float
) {
    val colors = LocalNeximeColors.current
    val density = LocalDensity.current

    // Single Canvas overlay for tapered quadratic-Bézier fading Glide typing trail
    if (glideTrail.size >= 2 && glideTrailAlpha > 0.01f) {
        val accentColor = colors.actionKeyBg
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(15f)
        ) {
            val pts = glideTrail
            val count = pts.size
            val minStroke = 2.dp.toPx()
            val maxStroke = 9.dp.toPx()
            for (i in 1 until count) {
                val progress = i.toFloat() / (count - 1).coerceAtLeast(1).toFloat()
                val segAlpha = (0.08f + 0.78f * progress * progress) * glideTrailAlpha
                val strokeW = minStroke + (maxStroke - minStroke) * progress
                val pPrev = pts[i - 1].pos
                val pCur = pts[i].pos
                val segPath = Path().apply {
                    if (i >= 2) {
                        val pPrev2 = pts[i - 2].pos
                        val mid1 = Offset((pPrev2.x + pPrev.x) * 0.5f, (pPrev2.y + pPrev.y) * 0.5f)
                        val mid2 = Offset((pPrev.x + pCur.x) * 0.5f, (pPrev.y + pCur.y) * 0.5f)
                        moveTo(mid1.x, mid1.y)
                        quadraticTo(pPrev.x, pPrev.y, mid2.x, mid2.y)
                    } else {
                        moveTo(pPrev.x, pPrev.y)
                        lineTo(pCur.x, pCur.y)
                    }
                }
                drawPath(
                    path = segPath,
                    color = accentColor.copy(alpha = segAlpha.coerceIn(0f, 1f)),
                    style = Stroke(
                        width = strokeW,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            }
        }
    }

    // Single persistent in-overlay Key Preview & Alternate Strip (ZERO WindowManager Popup churn!)
    val activePreview = previewState
    if (activePreview != null) {
        val bubbleW = with(density) { 46.dp.toPx() }
        val bubbleH = with(density) { 54.dp.toPx() }
        val altStripH = with(density) { 48.dp.toPx() }
        val gapPx = with(density) { 6.dp.toPx() }
        val maxAboveGridPx = with(density) {
            (if (showNumberRow) 80.dp else 36.dp).toPx()
        }
        val gridW = gridWidthPx.coerceAtLeast(bubbleW)

        when (activePreview) {
            is UnifiedPreviewState.Single -> {
                val leftPx = (activePreview.keyRect.center.x - bubbleW / 2f)
                    .coerceIn(altMarginPx, (gridW - bubbleW - altMarginPx).coerceAtLeast(altMarginPx))
                val topPx = (activePreview.keyRect.top - bubbleH - gapPx)
                    .coerceAtLeast(-maxAboveGridPx)
                val previewBg = if (activePreview.isAccentFlick) colors.popupSelectedBg else colors.popupBg
                val previewFg = if (activePreview.isAccentFlick) colors.popupSelectedText else colors.popupText
                    Box(
                    modifier = Modifier
                        .zIndex(25f)
                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                        .neximePreviewPopIn()
                        .widthIn(min = 46.dp)
                        .height(54.dp)
                        .shadow(6.dp, RoundedCornerShape(10.dp), clip = false)
                        .clip(RoundedCornerShape(10.dp))
                        .background(previewBg)
                        .border(0.8.dp, colors.divider.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = activePreview.label,
                        color = previewFg,
                        fontSize = 26.sp,
                        fontWeight = if (activePreview.isAccentFlick) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
            is UnifiedPreviewState.Alternates -> {
                val topPx = (activePreview.keyRect.top - altStripH - gapPx)
                    .coerceAtLeast(-maxAboveGridPx)
                val displayIndices = if (activePreview.reversed) {
                    activePreview.items.indices.reversed()
                } else {
                    activePreview.items.indices
                }
                Row(
                    modifier = Modifier
                        .zIndex(25f)
                        .offset { IntOffset(activePreview.stripLeftPx.roundToInt(), topPx.roundToInt()) }
                        .neximePreviewPopIn()
                        .height(48.dp)
                        .shadow(8.dp, RoundedCornerShape(10.dp), clip = false)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.popupBg)
                        .border(0.8.dp, colors.divider.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (idx in displayIndices) {
                        val sym = activePreview.items[idx]
                        val isSel = idx == activePreview.selectedIndex
                        Box(
                            modifier = Modifier
                                .width(activePreview.cellWidthDp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (isSel) colors.popupSelectedBg else Color.Transparent),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = sym,
                                color = if (isSel) colors.popupSelectedText else colors.popupText,
                                fontSize = when {
                                    sym.length > 2 -> 14.sp
                                    activePreview.cellWidthDp < 32.dp -> 16.5.sp
                                    else -> 19.sp
                                },
                                fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PrimeBottomActionRow(
    slice: NeximeKeyGridSlice,
    isCompactRow: Boolean,
    allowTapPreview: Boolean,
    longPressDelayMs: Int,
    modIconSize: Dp,
    globeIconSize: Dp,
    onFlushPendingLetters: () -> Unit,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    Row(modifier = modifier) {
        NeximeActionTextKey(
            slotId = "prime_r4_sym",
            label = "123",
            contentDescription = context.getString(R.string.cd_key_symbols),
            style = KeyVisualStyle.PILL,
            fontSizeSp = 13.5f,
            onDownFlushOthers = onFlushPendingLetters,
            callbacks = callbacks,
            onTap = { callbacks.onSwitchLayer(NeximeLayer.SYMBOL_1) },
            modifier = Modifier.weight(1.5f)
        )

        val leftPuncChar = when {
            slice.inputMode == NeximeInputMode.EMAIL -> '@'
            slice.inputMode == NeximeInputMode.URI -> '/'
            slice.englishMode || slice.inputMode == NeximeInputMode.PASSWORD -> ','
            slice.inputLanguage == NeximeInputLanguage.JAPANESE -> '、'
            else -> '，'
        }

        if (slice.inputMode == NeximeInputMode.NORMAL && slice.rawInputEmpty) {
            val commaFlickUp = if (slice.flickUpEnabled) {
                when (leftPuncChar) {
                    '，' -> "！"
                    ',' -> "!"
                    else -> null
                }
            } else {
                null
            }
            NeximeCommaQuickActionKey(
                primaryChar = leftPuncChar,
                oneHandedMode = slice.oneHandedMode,
                showTapPreviewPopup = allowTapPreview,
                longPressDelayMs = longPressDelayMs,
                flickUpSymbol = commaFlickUp,
                onDownFlushOthers = onFlushPendingLetters,
                callbacks = callbacks,
                modifier = Modifier.weight(1.0f)
            )
        } else {
            val leftPuncSec = if (
                !slice.englishMode &&
                slice.inputMode == NeximeInputMode.NORMAL &&
                slice.schema.type != SchemaType.WUBI
            ) {
                "["
            } else {
                null
            }
            NeximeTypingKey(
                slotId = "prime_r4_left_punc",
                label = leftPuncChar.toString(),
                hint = leftPuncSec,
                secondarySymbol = leftPuncSec,
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = if (isCompactRow) 16.5f else 18f,
                compactPadding = isCompactRow,
                showPreviewPopup = allowTapPreview,
                longPressDelayMs = longPressDelayMs,
                onDownFlushOthers = onFlushPendingLetters,
                callbacks = callbacks,
                onTap = { callbacks.onPrimaryChar(leftPuncChar) },
                onLongPress = { callbacks.onSecondarySymbol(it) },
                modifier = Modifier.weight(1.0f)
            )
        }

        NeximeGlobeKey(
            inputLanguage = slice.inputLanguage,
            recentInputLanguages = slice.recentInputLanguages,
            hideJapaneseInput = slice.hideJapaneseInput,
            languageSelectionEnabled = slice.inputMode == NeximeInputMode.NORMAL,
            iconSize = globeIconSize,
            compactPadding = isCompactRow,
            onDownFlushOthers = onFlushPendingLetters,
            callbacks = callbacks,
            modifier = Modifier.weight(1.0f)
        )

        val showEnglishModeKey = slice.englishMode && slice.inputMode == NeximeInputMode.NORMAL
        if (showEnglishModeKey) {
            NeximeIconTapKey(
                slotId = "prime_en_input_mode",
                icon = if (slice.englishLetterMode) NeximeIcons.EnglishModeAbc else NeximeIcons.SpellCheck,
                contentDescription = context.getString(R.string.cd_en_mode_toggle) + " · " + context.getString(
                    if (slice.englishLetterMode) R.string.kb_tool_en_mode_letter else R.string.kb_tool_en_mode_word
                ),
                style = if (slice.englishLetterMode) KeyVisualStyle.MODIFIER_ACTIVE else KeyVisualStyle.MODIFIER,
                iconSize = modIconSize,
                compactPadding = isCompactRow,
                onDownFlushOthers = onFlushPendingLetters,
                callbacks = callbacks,
                onTap = { callbacks.onToggleEnglishInputMode() },
                modifier = Modifier.weight(1.0f)
            )
        }

        val isEmailOrUri = slice.inputMode == NeximeInputMode.EMAIL || slice.inputMode == NeximeInputMode.URI
        val spaceLabel = when {
            !slice.rawInputEmpty -> ""
            slice.inputLanguage == NeximeInputLanguage.ENGLISH -> "En"
            slice.inputLanguage == NeximeInputLanguage.JAPANESE -> "日本語"
            else -> stringResource(slice.schema.shortNameRes)
        }
        NeximeSpacebarKey(
            label = spaceLabel,
            isIncognito = slice.isIncognito,
            allowVoiceHold = !slice.isIncognito && slice.inputMode != NeximeInputMode.PASSWORD,
            onDownFlushOthers = onFlushPendingLetters,
            callbacks = callbacks,
            modifier = Modifier.weight(if (isEmailOrUri || showEnglishModeKey) 3.0f else 4.0f)
        )

        if (isEmailOrUri) {
            NeximeTypingKey(
                slotId = "prime_r4_email_dot",
                label = ".",
                style = KeyVisualStyle.MODIFIER,
                fontSizeSp = if (isCompactRow) 16.5f else 18f,
                compactPadding = isCompactRow,
                showPreviewPopup = allowTapPreview,
                longPressDelayMs = longPressDelayMs,
                onDownFlushOthers = onFlushPendingLetters,
                callbacks = callbacks,
                onTap = { callbacks.onCommitSymbolText(".") },
                modifier = Modifier.weight(1.0f)
            )
        }

        val useHalfPeriod = slice.englishMode || slice.inputMode != NeximeInputMode.NORMAL
        val rightPrimaryText = when {
            isEmailOrUri -> ".com"
            useHalfPeriod -> "."
            else -> "。"
        }
        val rightPopupItems = when {
            isEmailOrUri -> DOMAIN_POPUP_ITEMS
            useHalfPeriod -> PERIOD_POPUP_EN
            else -> PERIOD_POPUP_ZH
        }

        val periodFlickUp = if (slice.flickUpEnabled && !isEmailOrUri) {
            when (rightPrimaryText) {
                "。" -> "？"
                "." -> "?"
                else -> null
            }
        } else {
            null
        }

        NeximePeriodPopupKey(
            primaryText = rightPrimaryText,
            popupSymbols = rightPopupItems,
            showTapPreviewPopup = allowTapPreview,
            longPressDelayMs = longPressDelayMs,
            flickUpSymbol = periodFlickUp,
            onDownFlushOthers = onFlushPendingLetters,
            onPrimaryTap = {
                if (isEmailOrUri) {
                    callbacks.onCommitSymbolText(".com")
                } else {
                    callbacks.onPrimaryChar(rightPrimaryText[0])
                }
            },
            callbacks = callbacks,
            modifier = Modifier.weight(1.0f)
        )

        NeximeEnterKey(
            rawInputEmpty = slice.rawInputEmpty,
            englishMode = slice.englishMode,
            editorAction = slice.editorAction,
            iconSize = modIconSize,
            compactPadding = isCompactRow,
            onDownFlushOthers = onFlushPendingLetters,
            callbacks = callbacks,
            modifier = Modifier.weight(1.5f)
        )
    }
}

@Composable
internal fun UnifiedGridLetterKeycap(
    meta: UnifiedKeyMeta,
    pressed: Boolean,
    fontSizeSp: Float,
    compactPadding: Boolean = false,
    outerAlignment: Alignment = Alignment.Center,
    keycapWidthFraction: Float = 1f,
    onBoundsChanged: (Rect) -> Unit,
    onAccessibleTap: () -> Unit,
    onAccessibleLongTap: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val bgColor = if (meta.isModifierStyle) {
        if (pressed) colors.modifierKeyPressedBg else colors.modifierKeyBg
    } else {
        if (pressed) colors.letterKeyPressedBg else colors.letterKeyBg
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .onGloballyPositioned { coords ->
                onBoundsChanged(coords.boundsInRoot())
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = meta.displayLabel
                onClick(label = meta.displayLabel) {
                    onAccessibleTap()
                    true
                }
                if (onAccessibleLongTap != null) {
                    onLongClick {
                        onAccessibleLongTap()
                        true
                    }
                }
            },
        contentAlignment = outerAlignment
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(keycapWidthFraction)
                .fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = true,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed,
                    isActionOrActive = false
                )
        ) {
            if (!meta.hint.isNullOrEmpty()) {
                Text(
                    text = meta.hint,
                    color = colors.readableKeyHint,
                    fontSize = if (compactPadding) 8.sp else if (meta.hint.length >= 4) 8.5.sp else 9.5.sp,
                    lineHeight = if (compactPadding) 9.sp else 10.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = if (compactPadding) 1.dp else 2.dp, end = 3.dp)
                )
            }

            val isLowerSingle = meta.displayLabel.length == 1 && meta.displayLabel[0].isLowerCase()
            Text(
                text = meta.displayLabel,
                color = colors.keyLabel,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = if (!meta.hint.isNullOrEmpty() && isLowerSingle && !compactPadding) 1.dp else 0.dp)
            )
        }
    }
}

@Composable
internal fun UnifiedGridShiftKeycap(
    shiftState: NeximeShiftState,
    pressed: Boolean,
    iconSize: Dp = 21.dp,
    compactPadding: Boolean = false,
    onBoundsChanged: (Rect) -> Unit,
    onAccessibleTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalNeximeColors.current
    val shiftCd = if (shiftState == NeximeShiftState.CAPS_LOCK) {
        stringResource(R.string.cd_key_shift_locked)
    } else {
        stringResource(R.string.cd_key_shift)
    }
    val icon = when (shiftState) {
        NeximeShiftState.OFF -> NeximeIcons.ShiftOutline
        NeximeShiftState.ONCE -> NeximeIcons.ShiftFilled
        NeximeShiftState.CAPS_LOCK -> NeximeIcons.CapsLock
    }
    val isActive = shiftState != NeximeShiftState.OFF
    val bgColor = when {
        isActive -> colors.modifierActiveBg
        pressed -> colors.modifierKeyPressedBg
        else -> colors.modifierKeyBg
    }
    val tint = if (isActive) colors.modifierActiveContent else colors.keyLabel

    Box(
        modifier = modifier
            .fillMaxHeight()
            .onGloballyPositioned { coords ->
                onBoundsChanged(coords.boundsInRoot())
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = shiftCd
                onClick(label = shiftCd) {
                    onAccessibleTap()
                    true
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 3.dp, vertical = if (compactPadding) 2.2.dp else 3.5.dp)
                .drawNeximeKeySurface(
                    bgColor = bgColor,
                    shadowColor = colors.keyShadow,
                    isPill = false,
                    hasElevation = !isActive,
                    showKeyBorders = colors.showKeyBorders,
                    pressed = pressed,
                    isActionOrActive = isActive
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}
