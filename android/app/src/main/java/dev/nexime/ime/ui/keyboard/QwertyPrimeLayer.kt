package dev.nexime.ime

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

@Composable
internal fun NeximePrimeLayer(
    slice: NeximeKeyGridSlice,
    bodyHeight: Dp = 228.dp,
    callbacks: NeximeKeyboardCallbacks
) {
    val colors = LocalNeximeColors.current
    val density = LocalDensity.current
    val resetEpoch = LocalGestureResetEpoch.current

    val upperWeight = if (slice.showNumberRow) 0.805f else 0.762f
    val bottomWeight = if (slice.showNumberRow) 0.195f else 0.238f
    val upperRowCount = if (slice.showNumberRow) 4f else 3f
    val approxRowHeight = ((bodyHeight - 4.dp) * upperWeight) / upperRowCount
    val isCompactRow = approxRowHeight < 32.dp || bodyHeight < 156.dp
    val isUltraCompactRow = approxRowHeight < 28.dp || bodyHeight < 136.dp
    val allowTapPreview = slice.keyPreviewPopupEnabled && slice.inputMode != NeximeInputMode.PASSWORD
    val useAsciiSec = slice.englishMode || slice.inputMode != NeximeInputMode.NORMAL
    val showChineseHints = slice.showShuangpinHints && !slice.englishMode && isT9CapableInputMode(slice.inputMode)
    val isChineseComposing = !slice.englishMode &&
        isT9CapableInputMode(slice.inputMode) &&
        !slice.rawInputEmpty
    val includeChineseUpperAlt = !slice.englishMode && isT9CapableInputMode(slice.inputMode)
    val longPressDelayMs = slice.longPressDelayMs.coerceIn(150, 700)

    var shiftChordActive by remember(resetEpoch) { mutableStateOf(false) }
    val isShifted = shiftChordActive || (slice.shiftState != NeximeShiftState.OFF &&
        (slice.englishMode || slice.rawInputEmpty || slice.shiftState == NeximeShiftState.CAPS_LOCK))
    val letterFontSp = when {
        isUltraCompactRow -> if (isShifted) 16.5f else 17.5f
        isCompactRow -> if (isShifted) 17.5f else 19f
        else -> if (isShifted) 20f else 22f
    }
    val modIconSize = when {
        isUltraCompactRow -> 16.dp
        isCompactRow -> 18.dp
        else -> 21.dp
    }
    val globeIconSize = when {
        isUltraCompactRow -> 16.dp
        isCompactRow -> 17.5.dp
        else -> 20.dp
    }

    val currentCallbacks = rememberUpdatedState(callbacks)
    val currentAllowTapPreview = rememberUpdatedState(allowTapPreview)
    val currentLongPressDelayMs = rememberUpdatedState(longPressDelayMs)
    val currentCanGlide = rememberUpdatedState(
        slice.glideTypingEnabled &&
            isT9CapableInputMode(slice.inputMode) &&
            !(slice.englishMode && slice.englishLetterMode)
    )
    val currentIsShifted = rememberUpdatedState(isShifted)
    val currentFlickUpEnabled = rememberUpdatedState(slice.flickUpEnabled)
    val currentFlickDownUpperEnabled = rememberUpdatedState(slice.flickDownUppercaseEnabled || isChineseComposing)

    // Order-independent bounds map in root coordinates (converted to grid-local on hit-test)
    var gridBoundsInRoot by remember { mutableStateOf(Rect.Zero) }
    val keyBoundsInRoot = remember { HashMap<String, Rect>(32) }
    val activeTouches = remember(resetEpoch) { LinkedHashMap<PointerId, ActiveUnifiedTouch>(4) }
    var pressedKeyIds by remember(resetEpoch) { mutableStateOf<Set<String>>(emptySet()) }
    var previewState by remember(resetEpoch) { mutableStateOf<UnifiedPreviewState?>(null) }
    var glideTrail by remember(resetEpoch) { mutableStateOf<List<GlideTrailSample>>(emptyList()) }
    var glideTrailAlpha by remember(resetEpoch) { mutableFloatStateOf(0f) }
    var glideFadeJob by remember(resetEpoch) { mutableStateOf<Job?>(null) }
    var shiftChordConsumedByLetter by remember(resetEpoch) { mutableStateOf(false) }

    // Live metadata for every key in the unified 3-row QWERTY grid (recomputed cleanly on state changes)
    val keyMetaMap = remember(
        isShifted,
        useAsciiSec,
        showChineseHints,
        slice.showNumberRow,
        slice.schema.id,
        slice.schema.type,
        slice.schema.usesSemicolon,
        isChineseComposing,
        includeChineseUpperAlt
    ) {
        val map = HashMap<String, UnifiedKeyMeta>(32)

        PRIME_ROW_1.forEachIndexed { idx, baseCh ->
            val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
            val sec = PRIME_ROW_1_SEC[idx]
            val hint = when {
                showChineseHints -> ShuangpinDecoder.keycapHint(baseCh, slice.schema.id)
                slice.showNumberRow -> null // Hide redundant 1..0 hints when dedicated number row is visible
                else -> sec
            }
            val alts = resolveLetterAlternates(
                baseCh = baseCh,
                primarySec = sec,
                isShifted = isShifted,
                showNumberRow = slice.showNumberRow,
                includeUppercaseAlt = includeChineseUpperAlt
            )
            map["prime_r1_$baseCh"] = UnifiedKeyMeta(
                id = "prime_r1_$baseCh",
                baseChar = baseCh,
                displayLabel = activeCh.toString(),
                hint = hint,
                alternates = alts,
                flickUpSymbol = sec,
                isLetter = true
            )
        }

        PRIME_ROW_2.forEachIndexed { idx, baseCh ->
            val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
            val sec = if (useAsciiSec) PRIME_ROW_2_SEC_EN[idx] else PRIME_ROW_2_SEC_ZH[idx]
            val hint = if (showChineseHints) ShuangpinDecoder.keycapHint(baseCh, slice.schema.id) else sec
            val alts = resolveLetterAlternates(
                baseCh = baseCh,
                primarySec = sec,
                isShifted = isShifted,
                showNumberRow = slice.showNumberRow,
                includeUppercaseAlt = includeChineseUpperAlt
            )
            map["prime_r2_$baseCh"] = UnifiedKeyMeta(
                id = "prime_r2_$baseCh",
                baseChar = baseCh,
                displayLabel = activeCh.toString(),
                hint = hint,
                alternates = alts,
                flickUpSymbol = sec,
                isLetter = true
            )
        }

        val auxSec = if (slice.schema.type != SchemaType.WUBI) "[" else null
        when {
            isChineseComposing && slice.schema.usesSemicolon -> {
                map["prime_r3_left_mod"] = UnifiedKeyMeta(
                    id = "prime_r3_left_mod",
                    baseChar = ';',
                    displayLabel = ";",
                    hint = "'",
                    alternates = listOfNotNull("'", auxSec),
                    flickUpSymbol = "'",
                    isModifierStyle = true
                )
            }
            isChineseComposing -> {
                map["prime_r3_left_mod"] = UnifiedKeyMeta(
                    id = "prime_r3_left_mod",
                    baseChar = '\'',
                    displayLabel = "'",
                    hint = auxSec,
                    alternates = listOfNotNull(auxSec),
                    flickUpSymbol = auxSec,
                    isModifierStyle = true
                )
            }
            else -> {
                map[SLOT_PRIME_SHIFT] = UnifiedKeyMeta(
                    id = SLOT_PRIME_SHIFT,
                    baseChar = null,
                    displayLabel = "",
                    hint = null,
                    alternates = emptyList(),
                    isShift = true,
                    isModifierStyle = true
                )
            }
        }

        PRIME_ROW_3.forEachIndexed { idx, baseCh ->
            val activeCh = if (isShifted) baseCh.uppercaseChar() else baseCh
            val sec = if (useAsciiSec) PRIME_ROW_3_SEC_EN[idx] else PRIME_ROW_3_SEC_ZH[idx]
            val hint = if (showChineseHints) ShuangpinDecoder.keycapHint(baseCh, slice.schema.id) else sec
            val alts = resolveLetterAlternates(
                baseCh = baseCh,
                primarySec = sec,
                isShifted = isShifted,
                showNumberRow = slice.showNumberRow,
                includeUppercaseAlt = includeChineseUpperAlt
            )
            map["prime_r3_$baseCh"] = UnifiedKeyMeta(
                id = "prime_r3_$baseCh",
                baseChar = baseCh,
                displayLabel = activeCh.toString(),
                hint = hint,
                alternates = alts,
                flickUpSymbol = sec,
                isLetter = true
            )
        }
        map
    }
    val currentKeyMetaMap = rememberUpdatedState(keyMetaMap)

    fun localRectForKey(id: String): Rect? {
        val r = keyBoundsInRoot[id] ?: return null
        if (gridBoundsInRoot.width <= 0f || gridBoundsInRoot.height <= 0f) return null
        return r.translate(-gridBoundsInRoot.left, -gridBoundsInRoot.top)
    }

    val maxSnapDistPx = remember(density) { with(density) { 26.dp.toPx() } }

    fun findKeyAtLocal(pos: Offset): UnifiedKeyMeta? {
        val metas = currentKeyMetaMap.value
        var nearestMeta: UnifiedKeyMeta? = null
        var nearestDist = Float.MAX_VALUE
        for ((id, meta) in metas) {
            val rect = localRectForKey(id) ?: continue
            if (rect.contains(pos)) return meta
            val cx = pos.x.coerceIn(rect.left, rect.right)
            val cy = pos.y.coerceIn(rect.top, rect.bottom)
            val d = hypot(pos.x - cx, pos.y - cy)
            if (d < nearestDist) {
                nearestDist = d
                nearestMeta = meta
            }
        }
        return if (nearestDist <= maxSnapDistPx) nearestMeta else null
    }

    fun emitKeyById(id: String, forceUpper: Boolean = false) {
        val meta = currentKeyMetaMap.value[id] ?: return
        val base = meta.baseChar ?: return
        val emitCh = if (meta.isLetter && (forceUpper || currentIsShifted.value)) {
            base.uppercaseChar()
        } else {
            base
        }
        currentCallbacks.value.onPrimaryChar(emitCh)
    }

    fun refreshPressedSet() {
        val next = HashSet<String>(activeTouches.size)
        for (t in activeTouches.values) {
            if (!t.isGlide) next.add(t.keyId)
        }
        pressedKeyIds = next
    }

    fun commitUnifiedTouch(touch: ActiveUnifiedTouch) {
        if (touch.committed) return
        val startMeta = currentKeyMetaMap.value[touch.startKeyId]
        when (touch.flickState) {
            UnifiedFlickState.UP -> {
                val flickSym = startMeta?.flickUpSymbol
                if (!flickSym.isNullOrEmpty()) {
                    currentCallbacks.value.onSecondarySymbol(flickSym)
                } else {
                    if (shiftChordActive) shiftChordConsumedByLetter = true
                    emitKeyById(touch.keyId, forceUpper = shiftChordActive)
                }
            }
            UnifiedFlickState.DOWN -> {
                val base = startMeta?.baseChar
                if (startMeta?.isLetter == true && base != null) {
                    currentCallbacks.value.onPrimaryChar(base.uppercaseChar())
                } else {
                    if (shiftChordActive) shiftChordConsumedByLetter = true
                    emitKeyById(touch.keyId, forceUpper = shiftChordActive)
                }
            }
            UnifiedFlickState.NONE -> {
                if (shiftChordActive) shiftChordConsumedByLetter = true
                emitKeyById(touch.keyId, forceUpper = shiftChordActive)
            }
        }
        touch.committed = true
    }

    // Flush any pending held letter keys in chronological down order (used both for rollover & cross-row keys)
    fun flushPendingLetterTouches(excludePointerId: PointerId? = null) {
        for (other in activeTouches.values) {
            if (other.pointerId == excludePointerId) continue
            if (!other.isShiftChord && !other.isGlide && !other.isAltStripOpen && !other.committed) {
                other.longPressJob?.cancel()
                other.longPressJob = null
                commitUnifiedTouch(other)
            }
        }
    }

    DisposableEffect(resetEpoch) {
        onDispose {
            for (t in activeTouches.values) {
                t.longPressJob?.cancel()
            }
            activeTouches.clear()
            glideFadeJob?.cancel()
            pressedKeyIds = emptySet()
            previewState = null
            shiftChordActive = false
            shiftChordConsumedByLetter = false
            glideTrail = emptyList()
            glideTrailAlpha = 0f
        }
    }

    val glideThresholdPx = remember(density) { with(density) { 42.dp.toPx() } }
    val glideMinDxForFlickKeyPx = remember(density) { with(density) { 18.dp.toPx() } }
    val flickUpEnterPx = remember(density) { with(density) { 22.dp.toPx() } }
    val flickUpCancelPx = remember(density) { with(density) { 12.dp.toPx() } }
    val flickDownEnterPx = remember(density) { with(density) { 24.dp.toPx() } }
    val flickDownCancelPx = remember(density) { with(density) { 12.dp.toPx() } }
    val driftCancelLongPressPx = remember(density) { with(density) { 18.dp.toPx() } }
    val baseAltCellWidthPx = remember(density) { with(density) { 36.dp.toPx() } }
    val minAltCellWidthPx = remember(density) { with(density) { 24.dp.toPx() } }
    val altCellGapPx = remember(density) { with(density) { 2.dp.toPx() } }
    val altStripPadPx = remember(density) { with(density) { 4.dp.toPx() } }
    val altMarginPx = remember(density) { with(density) { 4.dp.toPx() } }
    val altLockSlopPx = remember(density) { with(density) { 6.dp.toPx() } }
    val minTrailStepPx = remember(density) { with(density) { 3.dp.toPx() } }

    Column(modifier = Modifier.fillMaxSize()) {
        // Upper typing rows (3 rows standard, or 4 rows with optional number row)
        Column(
            modifier = Modifier
                .weight(upperWeight)
                .fillMaxWidth()
        ) {
            // Optional Number Row (1..0, 10 x 10%)
            if (slice.showNumberRow) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    PRIME_ROW_DIGITS.forEachIndexed { idx, digit ->
                        val sec = if (useAsciiSec) NUM_ROW_SEC_EN[idx] else NUM_ROW_SEC_ZH[idx]
                        val digitAlts = resolveSymbolAlternates(digit.toString(), sec)
                        NeximeTypingKey(
                            slotId = "prime_num_$digit",
                            label = digit.toString(),
                            hint = sec,
                            secondarySymbol = sec,
                            alternates = digitAlts,
                            style = KeyVisualStyle.LETTER,
                            fontSizeSp = if (isCompactRow) 17.5f else 20f,
                            compactPadding = isCompactRow,
                            showPreviewPopup = allowTapPreview,
                            longPressDelayMs = longPressDelayMs,
                            alignAlternatesEnd = idx >= PRIME_ROW_DIGITS.size / 2,
                            onDownFlushOthers = { flushPendingLetterTouches() },
                            callbacks = callbacks,
                            onTap = { callbacks.onPrimaryChar(digit) },
                            onLongPress = { callbacks.onSecondarySymbol(it) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Unified 3-row QWERTY letter grid with multi-touch rollover, Shift chording, Glide & persistent overlay
            Box(
                modifier = Modifier
                    .weight(3f)
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        gridBoundsInRoot = coords.boundsInRoot()
                    }
                    .pointerInput(resetEpoch) {
                        coroutineScope {
                            val glideGridPoints = ArrayList<GlideTypingEngine.GlidePoint>(64)

                            fun openAlternateStrip(touch: ActiveUnifiedTouch) {
                                val meta = currentKeyMetaMap.value[touch.keyId] ?: return
                                val alts = meta.alternates
                                if (alts.isEmpty()) return
                                val keyRect = localRectForKey(touch.keyId) ?: return
                                val gridW = gridBoundsInRoot.width.coerceAtLeast(1f)
                                val maxStripW = (gridW - 2f * altMarginPx).coerceAtLeast(1f)
                                val totalGapW = (alts.size - 1).coerceAtLeast(0) * altCellGapPx
                                val rawStripW = altStripPadPx * 2f + alts.size * baseAltCellWidthPx + totalGapW
                                val effectiveCellWPx = if (rawStripW > maxStripW) {
                                    ((maxStripW - altStripPadPx * 2f - totalGapW) / alts.size)
                                        .coerceAtLeast(minAltCellWidthPx)
                                } else {
                                    baseAltCellWidthPx
                                }
                                val stripW = altStripPadPx * 2f + alts.size * effectiveCellWPx + totalGapW
                                val onRightHalf = keyRect.center.x > gridW * 0.55f && alts.size > 1
                                val idealLeft = if (onRightHalf) {
                                    keyRect.center.x - stripW + altStripPadPx + effectiveCellWPx / 2f
                                } else {
                                    keyRect.center.x - altStripPadPx - effectiveCellWPx / 2f
                                }
                                val maxLeft = (gridW - stripW - altMarginPx).coerceAtLeast(altMarginPx)
                                val clampedLeft = idealLeft.coerceIn(altMarginPx, maxLeft)
                                val cellWidthDp = with(density) { effectiveCellWPx.toDp() }

                                touch.isAltStripOpen = true
                                touch.altItems = alts
                                touch.altReversed = onRightHalf
                                touch.altStripLeftPx = clampedLeft
                                touch.altCellWidthPx = effectiveCellWPx
                                touch.altOpenX = touch.currentPos.x
                                touch.altSelectedIndex = 0
                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                previewState = UnifiedPreviewState.Alternates(
                                    keyRect = keyRect,
                                    items = alts,
                                    selectedIndex = 0,
                                    reversed = onRightHalf,
                                    stripLeftPx = clampedLeft,
                                    cellWidthDp = cellWidthDp
                                )
                            }

                            fun scheduleLongPress(touch: ActiveUnifiedTouch) {
                                touch.longPressJob?.cancel()
                                val meta = currentKeyMetaMap.value[touch.keyId] ?: return
                                if (meta.alternates.isEmpty()) return
                                touch.longPressJob = launch {
                                    delay(currentLongPressDelayMs.value.toLong())
                                    if (isActive &&
                                        activeTouches[touch.pointerId] === touch &&
                                        !touch.committed &&
                                        !touch.isGlide &&
                                        touch.flickState == UnifiedFlickState.NONE &&
                                        !touch.isAltStripOpen
                                    ) {
                                        openAlternateStrip(touch)
                                    }
                                }
                            }

                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val nowMs = SystemClock.uptimeMillis()

                                    for (change in event.changes) {
                                        val pid = change.id
                                        val isDownEdge = change.pressed && !change.previousPressed
                                        val isUpEdge = !change.pressed && change.previousPressed

                                        if (isDownEdge) {
                                            if (change.isConsumed) continue
                                            val hit = findKeyAtLocal(change.position) ?: continue
                                            change.consume()

                                            if (hit.isShift) {
                                                shiftChordActive = true
                                                shiftChordConsumedByLetter = false
                                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                                                activeTouches[pid] = ActiveUnifiedTouch(
                                                    pointerId = pid,
                                                    startKeyId = hit.id,
                                                    keyId = hit.id,
                                                    downPos = change.position,
                                                    currentPos = change.position,
                                                    downTimeMs = nowMs,
                                                    isShiftChord = true
                                                )
                                                refreshPressedSet()
                                            } else {
                                                // Chronological multi-touch rollover: flush earlier held letters first!
                                                flushPendingLetterTouches(excludePointerId = pid)
                                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)

                                                val initialVisitedRows = mutableSetOf<Int>()
                                                if (hit.isLetter) {
                                                    val startRowIdx = primeRowIndexOf(hit.id)
                                                    if (startRowIdx > 0) {
                                                        initialVisitedRows.add(startRowIdx)
                                                    }
                                                }
                                                val touch = ActiveUnifiedTouch(
                                                    pointerId = pid,
                                                    startKeyId = hit.id,
                                                    keyId = hit.id,
                                                    downPos = change.position,
                                                    currentPos = change.position,
                                                    downTimeMs = nowMs,
                                                    visitedKeyIds = linkedSetOf(hit.id),
                                                    visitedRows = initialVisitedRows,
                                                    preGlidePoints = arrayListOf(change.position to nowMs)
                                                )
                                                activeTouches[pid] = touch
                                                refreshPressedSet()

                                                if (currentAllowTapPreview.value) {
                                                    localRectForKey(hit.id)?.let { rect ->
                                                        val label = if (hit.isLetter && (shiftChordActive || currentIsShifted.value)) {
                                                            hit.baseChar?.uppercaseChar()?.toString() ?: hit.displayLabel
                                                        } else {
                                                            hit.displayLabel
                                                        }
                                                        previewState = UnifiedPreviewState.Single(rect, label)
                                                    }
                                                }
                                                scheduleLongPress(touch)
                                            }
                                        } else if (change.pressed) {
                                            val touch = activeTouches[pid] ?: continue
                                            change.consume()
                                            val prevPos = touch.currentPos
                                            val curPos = change.position
                                            touch.currentPos = curPos
                                            touch.minX = minOf(touch.minX, curPos.x)
                                            touch.maxX = maxOf(touch.maxX, curPos.x)
                                            touch.totalPathPx += (curPos - prevPos).getDistance()

                                            when {
                                                touch.isShiftChord -> {
                                                    val hit = findKeyAtLocal(curPos)
                                                    if (hit != null && !hit.isShift && hit.baseChar != null) {
                                                        touch.shiftDraggedToLetter = true
                                                        if (touch.keyId != hit.id) {
                                                            touch.keyId = hit.id
                                                            refreshPressedSet()
                                                        }
                                                        if (currentAllowTapPreview.value) {
                                                            localRectForKey(hit.id)?.let { rect ->
                                                                val upLabel = if (hit.isLetter) {
                                                                    hit.baseChar.uppercaseChar().toString()
                                                                } else {
                                                                    hit.displayLabel
                                                                }
                                                                previewState = UnifiedPreviewState.Single(rect, upLabel)
                                                            }
                                                        }
                                                    } else if (hit != null && hit.isShift) {
                                                        touch.shiftDraggedToLetter = false
                                                        touch.keyId = SLOT_PRIME_SHIFT
                                                        previewState = null
                                                        refreshPressedSet()
                                                    }
                                                }
                                                touch.isAltStripOpen -> {
                                                    val alts = touch.altItems
                                                    if (alts.isNotEmpty()) {
                                                        val movedFromOpen = abs(curPos.x - touch.altOpenX)
                                                        if (movedFromOpen >= altLockSlopPx) {
                                                            val cellWPx = touch.altCellWidthPx.takeIf { it > 0f } ?: baseAltCellWidthPx
                                                            val stride = cellWPx + altCellGapPx
                                                            val relX = curPos.x - touch.altStripLeftPx - altStripPadPx
                                                            val visualIdx = (relX / stride).toInt()
                                                                .coerceIn(0, alts.lastIndex)
                                                            val logicalIdx = if (touch.altReversed) {
                                                                alts.lastIndex - visualIdx
                                                            } else {
                                                                visualIdx
                                                            }
                                                            if (logicalIdx != touch.altSelectedIndex) {
                                                                touch.altSelectedIndex = logicalIdx
                                                                currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                                                localRectForKey(touch.keyId)?.let { rect ->
                                                                    previewState = UnifiedPreviewState.Alternates(
                                                                        keyRect = rect,
                                                                        items = alts,
                                                                        selectedIndex = logicalIdx,
                                                                        reversed = touch.altReversed,
                                                                        stripLeftPx = touch.altStripLeftPx,
                                                                        cellWidthDp = with(density) { cellWPx.toDp() }
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                touch.isGlide -> {
                                                    val lastSample = glideTrail.lastOrNull()
                                                    if (lastSample == null || (curPos - lastSample.pos).getDistance() >= minTrailStepPx) {
                                                        val nextTrail = if (glideTrail.size >= 48) {
                                                            glideTrail.drop(1) + GlideTrailSample(curPos, nowMs)
                                                        } else {
                                                            glideTrail + GlideTrailSample(curPos, nowMs)
                                                        }
                                                        glideTrail = nextTrail
                                                        glideTrailAlpha = 1f
                                                        glideGridPoints.add(
                                                            GlideTypingEngine.screenToKeyGrid(
                                                                xPx = curPos.x,
                                                                yPx = curPos.y,
                                                                areaWidthPx = gridBoundsInRoot.width,
                                                                areaHeightPx = gridBoundsInRoot.height,
                                                                timeMs = nowMs - touch.downTimeMs
                                                            )
                                                        )
                                                    }
                                                }
                                                !touch.committed -> {
                                                    val startMeta = currentKeyMetaMap.value[touch.startKeyId]
                                                    val canAttemptGlide = currentCanGlide.value &&
                                                        activeTouches.size == 1 &&
                                                        startMeta?.isLetter == true

                                                    // Continuously record single-finger letter drag path from pointer-down
                                                    // (even while flickState is UP/DOWN) so Glide breakout never drops the start key.
                                                    if (canAttemptGlide && touch.preGlidePoints.size < 96) {
                                                        val lastBuffered = touch.preGlidePoints.lastOrNull()
                                                        if (lastBuffered == null ||
                                                            (curPos - lastBuffered.first).getDistance() >= minTrailStepPx
                                                        ) {
                                                            touch.preGlidePoints.add(curPos to nowMs)
                                                        }
                                                    }
                                                    val hit = findKeyAtLocal(curPos)
                                                    if (hit != null && !hit.isShift && hit.isLetter) {
                                                        touch.visitedKeyIds.add(hit.id)
                                                        val hitRowIdx = primeRowIndexOf(hit.id)
                                                        if (hitRowIdx > 0) {
                                                            touch.visitedRows.add(hitRowIdx)
                                                        }
                                                    }
                                                    if (touch.totalPathPx >= driftCancelLongPressPx) {
                                                        touch.longPressJob?.cancel()
                                                        touch.longPressJob = null
                                                    }

                                                    val dx = curPos.x - touch.downPos.x
                                                    val dy = curPos.y - touch.downPos.y
                                                    val absDx = abs(dx)
                                                    val absDy = abs(dy)

                                                    // 1. Flick-Up quick input (digits / symbols / Shuangpin apostrophe)
                                                    val flickUpSym = startMeta?.flickUpSymbol
                                                    if (currentFlickUpEnabled.value &&
                                                        startMeta != null &&
                                                        !flickUpSym.isNullOrEmpty()
                                                    ) {
                                                        if (touch.flickState != UnifiedFlickState.UP &&
                                                            dy <= -flickUpEnterPx &&
                                                            absDy >= absDx * 1.45f
                                                        ) {
                                                            touch.flickState = UnifiedFlickState.UP
                                                            touch.longPressJob?.cancel()
                                                            touch.longPressJob = null
                                                            if (touch.keyId != touch.startKeyId) {
                                                                touch.keyId = touch.startKeyId
                                                                refreshPressedSet()
                                                            }
                                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                                            if (currentAllowTapPreview.value) {
                                                                localRectForKey(touch.startKeyId)?.let { rect ->
                                                                    previewState = UnifiedPreviewState.Single(
                                                                        keyRect = rect,
                                                                        label = flickUpSym,
                                                                        isAccentFlick = true
                                                                    )
                                                                }
                                                            }
                                                        } else if (touch.flickState == UnifiedFlickState.UP && dy > -flickUpCancelPx) {
                                                            touch.flickState = UnifiedFlickState.NONE
                                                            if (currentAllowTapPreview.value) {
                                                                localRectForKey(touch.startKeyId)?.let { rect ->
                                                                    val label = if (startMeta.isLetter && (shiftChordActive || currentIsShifted.value)) {
                                                                        startMeta.baseChar?.uppercaseChar()?.toString() ?: startMeta.displayLabel
                                                                    } else {
                                                                        startMeta.displayLabel
                                                                    }
                                                                    previewState = UnifiedPreviewState.Single(rect, label)
                                                                }
                                                            }
                                                        }
                                                    }

                                                    // 2. Optional Flick-Down Uppercase for letter keys
                                                    val startLetter = startMeta?.baseChar
                                                    if (currentFlickDownUpperEnabled.value &&
                                                        touch.flickState != UnifiedFlickState.UP &&
                                                        startMeta != null &&
                                                        startMeta.isLetter &&
                                                        startLetter != null &&
                                                        startLetter.isLetter()
                                                    ) {
                                                        if (touch.flickState != UnifiedFlickState.DOWN &&
                                                            dy >= flickDownEnterPx &&
                                                            absDy >= absDx * 1.45f
                                                        ) {
                                                            touch.flickState = UnifiedFlickState.DOWN
                                                            touch.longPressJob?.cancel()
                                                            touch.longPressJob = null
                                                            if (touch.keyId != touch.startKeyId) {
                                                                touch.keyId = touch.startKeyId
                                                                refreshPressedSet()
                                                            }
                                                            currentCallbacks.value.onKeyHaptic(KeyHapticKind.CURSOR_MOVE)
                                                            if (currentAllowTapPreview.value) {
                                                                localRectForKey(touch.startKeyId)?.let { rect ->
                                                                    previewState = UnifiedPreviewState.Single(
                                                                        keyRect = rect,
                                                                        label = startLetter.uppercaseChar().toString(),
                                                                        isAccentFlick = true
                                                                    )
                                                                }
                                                            }
                                                        } else if (touch.flickState == UnifiedFlickState.DOWN && dy < flickDownCancelPx) {
                                                            touch.flickState = UnifiedFlickState.NONE
                                                            if (currentAllowTapPreview.value) {
                                                                localRectForKey(touch.startKeyId)?.let { rect ->
                                                                    val label = if (shiftChordActive || currentIsShifted.value) {
                                                                        startLetter.uppercaseChar().toString()
                                                                    } else {
                                                                        startMeta.displayLabel
                                                                    }
                                                                    previewState = UnifiedPreviewState.Single(rect, label)
                                                                }
                                                            }
                                                        }
                                                    }

                                                    // 3. Glide activation (can break out of flickState on horizontal/diagonal or 3-row travel)
                                                    //    and drift-tolerant transfer (only when not locked in a flick)
                                                    val horizontalSpanPx = touch.maxX - touch.minX
                                                    val hasHorizontalExcursion = absDx >= glideMinDxForFlickKeyPx ||
                                                        horizontalSpanPx >= glideMinDxForFlickKeyPx
                                                    val crossedAllThreeRows = touch.visitedRows.size >= 3
                                                    val hasFlickAction = (currentFlickUpEnabled.value &&
                                                        !startMeta?.flickUpSymbol.isNullOrEmpty()) ||
                                                        (currentFlickDownUpperEnabled.value &&
                                                            startMeta?.isLetter == true)
                                                    val glideQualified = if (!canAttemptGlide) {
                                                        false
                                                    } else if (touch.flickState != UnifiedFlickState.NONE) {
                                                        // Break out of flick-up/down into Glide only on true 3-row vertical travel
                                                        // or horizontal/diagonal multi-key excursion, protecting straight-vertical flicks
                                                        // (including Row 2 -> Row 1 seam straddling and vigorous Row 1 overshoots).
                                                        crossedAllThreeRows ||
                                                            (touch.visitedKeyIds.size >= 2 &&
                                                                touch.totalPathPx >= glideThresholdPx &&
                                                                hasHorizontalExcursion) ||
                                                            (absDx >= glideMinDxForFlickKeyPx && absDy < absDx * 1.25f)
                                                    } else {
                                                        crossedAllThreeRows ||
                                                            (touch.visitedKeyIds.size >= 2 &&
                                                                touch.totalPathPx >= glideThresholdPx &&
                                                                (hasHorizontalExcursion || !hasFlickAction)) ||
                                                            (absDx >= glideMinDxForFlickKeyPx &&
                                                                absDy < absDx * 1.25f &&
                                                                touch.totalPathPx >= glideThresholdPx)
                                                    }

                                                    if (glideQualified) {
                                                        touch.flickState = UnifiedFlickState.NONE
                                                        touch.isGlide = true
                                                        touch.longPressJob?.cancel()
                                                        touch.longPressJob = null
                                                        previewState = null
                                                        glideFadeJob?.cancel()
                                                        glideGridPoints.clear()

                                                        // Seed full pre-threshold buffer so vertical-start & tight-corner glides preserve exact curvature
                                                        val seedSamples = ArrayList<Pair<Offset, Long>>(touch.preGlidePoints.size + 1)
                                                        if (touch.preGlidePoints.isEmpty()) {
                                                            seedSamples.add(touch.downPos to touch.downTimeMs)
                                                        } else {
                                                            seedSamples.addAll(touch.preGlidePoints)
                                                        }
                                                        if (seedSamples.last().first != curPos) {
                                                            seedSamples.add(curPos to nowMs)
                                                        }
                                                        touch.preGlidePoints.clear()

                                                        val trailSeed = ArrayList<GlideTrailSample>(seedSamples.size)
                                                        for ((pt, ts) in seedSamples) {
                                                            glideGridPoints.add(
                                                                GlideTypingEngine.screenToKeyGrid(
                                                                    xPx = pt.x,
                                                                    yPx = pt.y,
                                                                    areaWidthPx = gridBoundsInRoot.width,
                                                                    areaHeightPx = gridBoundsInRoot.height,
                                                                    timeMs = (ts - touch.downTimeMs).coerceAtLeast(0L)
                                                                )
                                                            )
                                                            trailSeed.add(GlideTrailSample(pt, ts))
                                                        }
                                                        glideTrail = if (trailSeed.size > 48) {
                                                            trailSeed.takeLast(48)
                                                        } else {
                                                            trailSeed
                                                        }
                                                        glideTrailAlpha = 1f
                                                        refreshPressedSet()
                                                    } else if (touch.flickState == UnifiedFlickState.NONE &&
                                                        hit != null &&
                                                        !hit.isShift &&
                                                        hit.id != touch.keyId
                                                    ) {
                                                        // Drift-tolerant transfer to adjacent key
                                                        touch.keyId = hit.id
                                                        refreshPressedSet()
                                                        if (currentAllowTapPreview.value) {
                                                            localRectForKey(hit.id)?.let { rect ->
                                                                val label = if (hit.isLetter && (shiftChordActive || currentIsShifted.value)) {
                                                                    hit.baseChar?.uppercaseChar()?.toString() ?: hit.displayLabel
                                                                } else {
                                                                    hit.displayLabel
                                                                }
                                                                previewState = UnifiedPreviewState.Single(rect, label)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (isUpEdge || !change.pressed) {
                                            val wasCancelled = change.isConsumed && !isUpEdge
                                            val touch = activeTouches.remove(pid) ?: continue
                                            change.consume()
                                            touch.longPressJob?.cancel()
                                            touch.longPressJob = null

                                            when {
                                                touch.isShiftChord -> {
                                                    val draggedKey = if (touch.shiftDraggedToLetter) touch.keyId else null
                                                    val anyOtherShift = activeTouches.values.any { it.isShiftChord }
                                                    if (!anyOtherShift) {
                                                        shiftChordActive = false
                                                    }
                                                    if (draggedKey != null) {
                                                        emitKeyById(draggedKey, forceUpper = true)
                                                    } else if (!shiftChordConsumedByLetter && !wasCancelled) {
                                                        currentCallbacks.value.onShiftTap()
                                                    }
                                                    shiftChordConsumedByLetter = false
                                                }
                                                touch.isGlide -> {
                                                    glideGridPoints.add(
                                                        GlideTypingEngine.screenToKeyGrid(
                                                            xPx = change.position.x,
                                                            yPx = change.position.y,
                                                            areaWidthPx = gridBoundsInRoot.width,
                                                            areaHeightPx = gridBoundsInRoot.height,
                                                            timeMs = (nowMs - touch.downTimeMs).coerceAtLeast(1L)
                                                        )
                                                    )
                                                    val completed = glideGridPoints.toList()
                                                    glideGridPoints.clear()
                                                    if (completed.size >= 2) {
                                                        currentCallbacks.value.onKeyHaptic(KeyHapticKind.TAP)
                                                        currentCallbacks.value.onGlideFinished(completed)
                                                    }
                                                    glideFadeJob?.cancel()
                                                    glideFadeJob = launch {
                                                        val steps = 8
                                                        for (s in steps downTo 0) {
                                                            glideTrailAlpha = s.toFloat() / steps.toFloat()
                                                            delay(20L)
                                                        }
                                                        glideTrail = emptyList()
                                                    }
                                                }
                                                touch.isAltStripOpen -> {
                                                    val chosen = touch.altItems.getOrNull(touch.altSelectedIndex)
                                                    if (!chosen.isNullOrEmpty()) {
                                                        if (chosen.length == 1 &&
                                                            chosen[0] in 'A'..'Z' &&
                                                            currentKeyMetaMap.value[touch.keyId]?.isLetter == true &&
                                                            !slice.englishMode
                                                        ) {
                                                            currentCallbacks.value.onPrimaryChar(chosen[0])
                                                        } else {
                                                            currentCallbacks.value.onSecondarySymbol(chosen)
                                                        }
                                                    }
                                                }
                                                !touch.committed -> {
                                                    if (!wasCancelled) {
                                                        commitUnifiedTouch(touch)
                                                    }
                                                }
                                            }

                                            refreshPressedSet()
                                            if (activeTouches.values.none { !it.isShiftChord && !it.isGlide && !it.committed }) {
                                                previewState = null
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Row 1: q w e r t y u i o p (10 x 10%)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        PRIME_ROW_1.forEach { baseCh ->
                            val id = "prime_r1_$baseCh"
                            val meta = keyMetaMap[id]!!
                            UnifiedGridLetterKeycap(
                                meta = meta,
                                pressed = id in pressedKeyIds,
                                fontSizeSp = letterFontSp,
                                compactPadding = isCompactRow,
                                onBoundsChanged = { keyBoundsInRoot[id] = it },
                                onAccessibleTap = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    emitKeyById(id)
                                },
                                onAccessibleLongTap = meta.alternates.firstOrNull()?.let { firstAlt ->
                                    {
                                        callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        callbacks.onSecondarySymbol(firstAlt)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    // Row 2: 5% left inset + 9 x 10% (a..l) + 5% right inset
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        PRIME_ROW_2.forEachIndexed { idx, baseCh ->
                            val id = "prime_r2_$baseCh"
                            val meta = keyMetaMap[id]!!
                            val isFirst = idx == 0
                            val isLast = idx == PRIME_ROW_2.lastIndex
                            val cellWeight = if (isFirst || isLast) 1.5f else 1.0f
                            val keyWidthFrac = if (isFirst || isLast) (2f / 3f) else 1.0f
                            val keyAlignment = when {
                                isFirst -> Alignment.CenterEnd
                                isLast -> Alignment.CenterStart
                                else -> Alignment.Center
                            }
                            UnifiedGridLetterKeycap(
                                meta = meta,
                                pressed = id in pressedKeyIds,
                                fontSizeSp = letterFontSp,
                                compactPadding = isCompactRow,
                                outerAlignment = keyAlignment,
                                keycapWidthFraction = keyWidthFrac,
                                onBoundsChanged = { keyBoundsInRoot[id] = it },
                                onAccessibleTap = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    emitKeyById(id)
                                },
                                onAccessibleLongTap = meta.alternates.firstOrNull()?.let { firstAlt ->
                                    {
                                        callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        callbacks.onSecondarySymbol(firstAlt)
                                    }
                                },
                                modifier = Modifier.weight(cellWeight)
                            )
                        }
                    }

                    // Row 3: 1.5f Shift / ';' / '\'' + 7 x 1.0f (z..m) + 1.5f Backspace
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        if (isChineseComposing) {
                            val id = "prime_r3_left_mod"
                            val meta = keyMetaMap[id]!!
                            UnifiedGridLetterKeycap(
                                meta = meta,
                                pressed = id in pressedKeyIds,
                                fontSizeSp = if (isCompactRow) 18f else if (slice.schema.usesSemicolon) 20f else 22f,
                                compactPadding = isCompactRow,
                                onBoundsChanged = { keyBoundsInRoot[id] = it },
                                onAccessibleTap = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    emitKeyById(id)
                                },
                                onAccessibleLongTap = meta.alternates.firstOrNull()?.let { firstAlt ->
                                    {
                                        callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        callbacks.onSecondarySymbol(firstAlt)
                                    }
                                },
                                modifier = Modifier.weight(1.5f)
                            )
                        } else {
                            val effectiveShiftState = when {
                                slice.shiftState == NeximeShiftState.CAPS_LOCK -> NeximeShiftState.CAPS_LOCK
                                shiftChordActive || slice.shiftState == NeximeShiftState.ONCE -> NeximeShiftState.ONCE
                                else -> NeximeShiftState.OFF
                            }
                            UnifiedGridShiftKeycap(
                                shiftState = effectiveShiftState,
                                pressed = SLOT_PRIME_SHIFT in pressedKeyIds,
                                iconSize = modIconSize,
                                compactPadding = isCompactRow,
                                onBoundsChanged = { keyBoundsInRoot[SLOT_PRIME_SHIFT] = it },
                                onAccessibleTap = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onShiftTap()
                                },
                                modifier = Modifier.weight(1.5f)
                            )
                        }

                        PRIME_ROW_3.forEach { baseCh ->
                            val id = "prime_r3_$baseCh"
                            val meta = keyMetaMap[id]!!
                            UnifiedGridLetterKeycap(
                                meta = meta,
                                pressed = id in pressedKeyIds,
                                fontSizeSp = letterFontSp,
                                compactPadding = isCompactRow,
                                onBoundsChanged = { keyBoundsInRoot[id] = it },
                                onAccessibleTap = {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    emitKeyById(id)
                                },
                                onAccessibleLongTap = meta.alternates.firstOrNull()?.let { firstAlt ->
                                    {
                                        callbacks.onKeyHaptic(KeyHapticKind.LONG_PRESS)
                                        callbacks.onSecondarySymbol(firstAlt)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }

                        NeximeBackspaceKey(
                            rawInputEmpty = slice.rawInputEmpty,
                            iconSize = modIconSize,
                            compactPadding = isCompactRow,
                            onDownFlushOthers = { flushPendingLetterTouches() },
                            callbacks = callbacks,
                            modifier = Modifier.weight(1.5f)
                        )
                    }
                }

                PrimeGlideTrailAndPreviewOverlay(
                    glideTrail = glideTrail,
                    glideTrailAlpha = glideTrailAlpha,
                    previewState = previewState,
                    showNumberRow = slice.showNumberRow,
                    gridWidthPx = gridBoundsInRoot.width,
                    altMarginPx = altMarginPx
                )
            }
        }

        // Row 4: 1.5f 123 pill | 1.0f comma/@// | 1.0f Globe | 4.0f Space | 1.0f period/.com | 1.5f Enter pill
        PrimeBottomActionRow(
            slice = slice,
            isCompactRow = isCompactRow,
            allowTapPreview = allowTapPreview,
            longPressDelayMs = longPressDelayMs,
            modIconSize = modIconSize,
            globeIconSize = globeIconSize,
            onFlushPendingLetters = { flushPendingLetterTouches() },
            callbacks = callbacks,
            modifier = Modifier
                .weight(bottomWeight)
                .fillMaxWidth()
        )
    }
}
