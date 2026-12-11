package dev.nexime.ime

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.ui.platform.LocalResources

/**
 * Minimalist icon-first 44.dp header bar displayed when [NeximeOverlayPanel.VOICE] is open:
 * - `ArrowBack` icon (exit voice back to keyboard)
 * - Compact `中 / En` language pill toggle (`zh-CN` ↔ `en-US`)
 * - Compact `"连续"` continuous dictation toggle chip (`voice.continuousMode`)
 * - 1-tap `NeximeIcons.Undo` `"撤销上句"` pill whenever `voice.lastCommittedUtterance.isNotEmpty()`
 * - Optional micro-dot indicator when on-device recognition is active
 * - `SettingsGear` + `KeyboardHide` icons on the right
 */
@Composable
fun NeximeVoiceHeaderBar(
    state: NeximeUiState,
    callbacks: NeximeKeyboardCallbacks,
    onOpenVoiceSettings: () -> Unit = {
        callbacks.onVoiceClose()
        callbacks.onOpenSettings()
    }
) {
    val uiResources = LocalResources.current
    val colors = LocalNeximeColors.current
    val voice = state.voiceState
    val isEn = voice.languageTag.startsWith("en", ignoreCase = true)
    val onDeviceDotColor = if (colors.isDark) Color(0xFF34D399) else Color(0xFF10B981)

    val backCd = stringResource(R.string.cd_panel_back)
    val settingsCd = stringResource(R.string.cd_toolbar_settings)
    val hideCd = stringResource(R.string.cd_key_hide_keyboard)
    val undoCd = stringResource(R.string.cd_toolbar_undo)
    val globeCd = stringResource(R.string.cd_key_globe)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Back to keyboard
        Box(
            modifier = Modifier
                .padding(start = 2.dp, end = 4.dp)
                .size(34.dp)
                .clip(CircleShape)
                .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = backCd
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    callbacks.onVoiceClose()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.ArrowBack,
                contentDescription = null,
                tint = colors.headerIcon,
                modifier = Modifier.size(18.5.dp)
            )
        }

        // Scrollable control chips so narrow/one-handed keyboards never clip
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Compact 中 / En toggle pill
            Row(
                modifier = Modifier
                    .height(28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.pillKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = globeCd
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onVoiceToggleLanguage()
                    }
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                VoiceLangSegmentChip(label = stringResource(R.string.keyboard_chinese), selected = !isEn)
                VoiceLangSegmentChip(label = stringResource(R.string.keyboard_english), selected = isEn)
            }

            // Compact "连续" continuous dictation toggle chip
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (voice.continuousMode) colors.modifierActiveBg.copy(alpha = 0.24f) else colors.modifierKeyBg
                    )
                    .border(
                        width = if (voice.continuousMode) 0.9.dp else 0.5.dp,
                        color = if (voice.continuousMode) colors.candidateHighlightText.copy(alpha = 0.7f) else colors.divider,
                        shape = RoundedCornerShape(50)
                    )
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = uiResources.getString(R.string.keyboard_continuous_dictation)
                        selected = voice.continuousMode
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                        callbacks.onVoiceToggleContinuous()
                    }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_continuous),
                    color = if (voice.continuousMode) colors.candidateHighlightText else colors.keyHintLabel,
                    fontSize = 11.sp,
                    fontWeight = if (voice.continuousMode) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1
                )
            }

            // 1-tap Undo Last Utterance pill
            if (voice.lastCommittedUtterance.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .height(26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.pillKeyBg)
                        .border(
                            width = 0.75.dp,
                            color = colors.candidateHighlightText.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(50)
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = uiResources.getString(R.string.keyboard_1_s_undo_last_sentence, undoCd)
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                            callbacks.onVoiceUndoLastUtterance()
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.Undo,
                        contentDescription = null,
                        tint = colors.candidateHighlightText,
                        modifier = Modifier.size(13.5.dp)
                    )
                    Text(
                        text = stringResource(R.string.keyboard_undo_last_sentence),
                        color = colors.pillKeyContent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            // Optional on-device or Custom API micro-dot badge
            if (voice.isOnDevice || voice.isCustomApi) {
                Row(
                    modifier = Modifier
                        .height(22.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.modifierKeyBg.copy(alpha = 0.85f))
                        .padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (voice.isCustomApi) colors.candidateHighlightText else onDeviceDotColor)
                    )
                    Text(
                        text = stringResource(if (voice.isCustomApi) R.string.keyboard_api_badge else R.string.keyboard_offline),
                        color = colors.keyHintLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        // Settings gear
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = settingsCd
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                    onOpenVoiceSettings()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = NeximeIcons.SettingsGear,
                contentDescription = null,
                tint = colors.headerIcon,
                modifier = Modifier.size(18.5.dp)
            )
        }

        // Hide keyboard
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
private fun VoiceLangSegmentChip(
    label: String,
    selected: Boolean
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = Modifier
            .height(22.dp)
            .widthIn(min = 24.dp)
            .clip(RoundedCornerShape(50))
            .background(if (selected) colors.modifierActiveBg else Color.Transparent)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) colors.modifierActiveContent else colors.pillKeyContent.copy(alpha = 0.72f),
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

/**
 * Responsive minimalist icon-first inline Voice Input Panel (`NeximeOverlayPanel.VOICE`):
 * - Uses [BoxWithConstraints] to scale mic ring (`64..102dp`) and button (`44..62dp`) smoothly
 *   so 75% height (`171dp`) and landscape (`~156dp`) never clip
 * - Clear Idle (tonal pillKeyBg + border) vs Active Listening/Processing (vibrant actionKeyBg + pulsing rings)
 * - Bottom micro-action row: repeatable Backspace, SpaceBar, and dynamic Editor Action pill
 */
@Composable
fun NeximeVoicePanel(
    state: NeximeUiState,
    bodyHeight: Dp,
    callbacks: NeximeKeyboardCallbacks,
    modifier: Modifier = Modifier,
    rmsLevelProvider: () -> Float = { state.voiceState.rmsLevel },
    onOpenVoiceSettings: () -> Unit = {
        callbacks.onVoiceClose()
        callbacks.onOpenSettings()
    },
    onRetryLastUpload: () -> Unit = {}
) {
    val colors = LocalNeximeColors.current
    val context = LocalContext.current
    val voice = state.voiceState
    val isListening = voice.status == VoiceStatus.LISTENING
    val isProcessing = voice.status == VoiceStatus.PROCESSING
    val isActiveVoice = isListening || isProcessing
    val isUnavailable = voice.status == VoiceStatus.UNAVAILABLE
    val isError = voice.status == VoiceStatus.ERROR
    val isRequestingPerm = voice.status == VoiceStatus.REQUESTING_PERMISSION
    val isPermDeniedError = isError && !voice.hasPermission && voice.permissionPermanentlyDenied

    val backspaceCd = stringResource(R.string.cd_key_backspace)
    val spaceCd = stringResource(R.string.cd_key_space)
    val voiceStartCd = stringResource(R.string.cd_key_voice)
    val voiceStopCd = stringResource(R.string.cd_toolbar_voice_stop)
    val actionCd = remember(state.editorAction, context) {
        editorActionContentDescription(state.editorAction, context)
    }

    // Hold animation States without delegated composition reads so 60Hz RMS & pulse only invalidate Canvas draw phase
    val infiniteTransition = rememberInfiniteTransition(label = "voicePulse")
    val pulsePhaseState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "voicePhase"
    )
    val ringWaveState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "voiceRing"
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(bodyHeight)
            .background(colors.keyboardBg)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        val availHeight = if (maxHeight != Dp.Infinity && maxHeight > 0.dp) maxHeight else bodyHeight
        val isCompact = availHeight < 185.dp
        val needsTwoLineHeader =
            (isUnavailable && !voice.errorHint.isNullOrBlank()) ||
                (isError && !isPermDeniedError && !voice.errorHint.isNullOrBlank())
        val topBarHeight = when {
            needsTwoLineHeader -> if (isCompact) 44.dp else 50.dp
            else -> if (isCompact) 28.dp else 34.dp
        }
        val bottomBarHeight = if (isCompact) 36.dp else 42.dp
        val ringSize = if (needsTwoLineHeader) {
            (availHeight * 0.39f).coerceIn(58.dp, 94.dp)
        } else {
            (availHeight * 0.44f).coerceIn(64.dp, 102.dp)
        }
        val micButtonSize = (ringSize * 0.62f).coerceIn(42.dp, 62.dp)
        val micIconSize = (micButtonSize * (if (isListening || isProcessing) 0.40f else 0.45f)).coerceIn(18.dp, 28.dp)
        val waveHeight = (ringSize * 0.42f).coerceIn(24.dp, 42.dp)

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. Live partial transcript / alternatives / error reason + action pills
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(topBarHeight),
                contentAlignment = Alignment.Center
            ) {
                when {
                    voice.partialText.isNotEmpty() -> {
                        Text(
                            text = voice.partialText,
                            color = colors.candidateText,
                            fontSize = if (isCompact) 13.5.sp else 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp)
                        )
                    }
                    isUnavailable -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (!voice.errorHint.isNullOrBlank()) {
                                Text(
                                    text = voice.errorHint,
                                    color = colors.keyHintLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp)
                                )
                            }
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                VoiceCompactActionPill(
                                    label = stringResource(R.string.keyboard_configure_voice_api),
                                    accent = true,
                                    onClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        onOpenVoiceSettings()
                                    }
                                )
                                if (voice.hasActivityRecognizerFallback) {
                                    VoiceCompactActionPill(
                                        label = stringResource(R.string.keyboard_system_voice_dialog),
                                        accent = false,
                                        onClick = {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onVoiceLaunchSystemRecognizer()
                                        }
                                    )
                                }
                                if (voice.hasVoiceImeFallback) {
                                    VoiceCompactActionPill(
                                        label = stringResource(R.string.keyboard_system_voice_input),
                                        accent = false,
                                        onClick = {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onVoiceSwitchSystemVoiceIme()
                                        }
                                    )
                                }
                                VoiceCompactActionPill(
                                    label = stringResource(R.string.keyboard_system_settings),
                                    accent = false,
                                    onClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onVoiceOpenSystemSettings()
                                    }
                                )
                            }
                        }
                    }
                    isPermDeniedError -> {
                        VoiceCompactActionPill(
                            label = stringResource(R.string.keyboard_allow_microphone_access),
                            accent = true,
                            onClick = {
                                callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                callbacks.onVoiceOpenAppPermissionSettings()
                            }
                        )
                    }
                    isError -> {
                        val hintText = voice.errorHint.orEmpty()
                        val isConfigError = voice.isCustomApi && (
                            hintText.contains("401") ||
                                hintText.contains("403") ||
                                hintText.contains("404") ||
                                hintText.contains("Key", ignoreCase = true) ||
                                hintText.contains("API", ignoreCase = true) ||
                                hintText.contains("配置") ||
                                hintText.contains("地址") ||
                                hintText.contains("模型") ||
                                hintText.contains("HTTPS", ignoreCase = true) ||
                                hintText.contains("鉴权")
                        )
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (!voice.errorHint.isNullOrBlank()) {
                                Text(
                                    text = voice.errorHint,
                                    color = colors.keyHintLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp)
                                )
                            }
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (voice.canRetryUpload) {
                                    VoiceCompactActionPill(
                                        label = stringResource(R.string.keyboard_retry_last_recording),
                                        accent = true,
                                        onClick = {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            onRetryLastUpload()
                                        }
                                    )
                                }
                                VoiceCompactActionPill(
                                    label = if (voice.bufferedVoiceRetry) stringResource(R.string.keyboard_retry_with_system_voice_input) else stringResource(R.string.keyboard_speak_again),
                                    accent = !voice.canRetryUpload && !isConfigError,
                                    onClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        callbacks.onVoiceToggleListening()
                                    }
                                )
                                if (!voice.isCustomApi && voice.hasActivityRecognizerFallback) {
                                    VoiceCompactActionPill(
                                        label = stringResource(R.string.keyboard_system_voice_dialog),
                                        accent = false,
                                        onClick = {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onVoiceLaunchSystemRecognizer()
                                        }
                                    )
                                }
                                VoiceCompactActionPill(
                                    label = stringResource(R.string.keyboard_configure_api),
                                    accent = !voice.canRetryUpload && isConfigError,
                                    onClick = {
                                        callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                        onOpenVoiceSettings()
                                    }
                                )
                            }
                        }
                    }
                    isRequestingPerm -> {
                        Text(
                            text = stringResource(R.string.keyboard_waiting_for_microphone_permission),
                            color = colors.keyHintLabel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                    isProcessing -> {
                        Text(
                            text = voice.statusDetail.ifBlank {
                                if (voice.isCustomApi) stringResource(R.string.keyboard_recognizing_via_api_tap_to_cancel) else stringResource(R.string.keyboard_recognizing_tap_to_cancel)
                            },
                            color = colors.candidateHighlightText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                    isListening -> {
                        Text(
                            text = voice.statusDetail.ifBlank {
                                when {
                                    voice.isCustomApi ->
                                        stringResource(R.string.keyboard_listening_pause_to_transcribe)
                                    else ->
                                        stringResource(R.string.keyboard_listening)
                                }
                            },
                            color = colors.candidateHighlightText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                    voice.alternatives.isNotEmpty() -> {
                        Row(
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            voice.alternatives.forEach { alt ->
                                Box(
                                    modifier = Modifier
                                        .height(25.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(colors.letterKeyBg)
                                        .border(
                                            width = 0.7.dp,
                                            color = colors.divider.copy(alpha = 0.7f),
                                            shape = RoundedCornerShape(50)
                                        )
                                        .clickable {
                                            callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                            callbacks.onVoiceSelectAlternative(alt)
                                        }
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = alt,
                                        color = colors.candidateText,
                                        fontSize = 11.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        Text(
                            text = stringResource(R.string.keyboard_tap_the_microphone_to_start_speaking),
                            color = colors.keyHintLabel,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            // 2. Center stage: responsive RMS waveform bars + concentric pulsing rings + circular Mic/Stop button
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    VoiceWaveformBars(
                        rmsProvider = rmsLevelProvider,
                        active = isListening,
                        processing = isProcessing,
                        phaseProvider = { pulsePhaseState.value },
                        mirrored = true,
                        barColor = colors.actionKeyBg,
                        idleColor = colors.divider.copy(alpha = 0.55f),
                        barMaxHeight = waveHeight
                    )

                    Spacer(modifier = Modifier.width(if (isCompact) 8.dp else 12.dp))

                    // Concentric rings + circular button (dynamically scaled)
                    Box(
                        modifier = Modifier.size(ringSize),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            val baseRadius = (micButtonSize / 2f).toPx()
                            val maxExpansion = ((size.minDimension / 2f) - baseRadius).coerceAtLeast(3.dp.toPx())

                            if (isListening) {
                                val liveRms = rmsLevelProvider().coerceIn(0f, 1f)
                                val ringWave = ringWaveState.value
                                val outerExpansion = maxExpansion * (0.35f + 0.65f * liveRms) * ringWave
                                val outerAlpha = ((1f - ringWave) * (0.28f + 0.22f * liveRms)).coerceIn(0f, 0.45f)
                                drawCircle(
                                    color = colors.actionKeyBg.copy(alpha = outerAlpha),
                                    radius = baseRadius + outerExpansion,
                                    center = Offset(cx, cy)
                                )

                                val innerRadius = baseRadius + maxExpansion * (0.18f + 0.46f * liveRms)
                                drawCircle(
                                    color = colors.actionKeyBg.copy(alpha = 0.16f + 0.16f * liveRms),
                                    radius = innerRadius,
                                    center = Offset(cx, cy)
                                )
                            } else if (isProcessing) {
                                val shimmer = 0.5f + 0.5f * sin(pulsePhaseState.value)
                                drawCircle(
                                    color = colors.actionKeyBg.copy(alpha = 0.14f + 0.12f * shimmer),
                                    radius = baseRadius + maxExpansion * (0.32f + 0.28f * shimmer),
                                    center = Offset(cx, cy)
                                )
                            }
                        }

                        // Clear Idle (tonal pillKeyBg + border) vs Active Listening/Processing (vibrant actionKeyBg)
                        val buttonBg = when {
                            isListening -> colors.actionKeyBg
                            isProcessing -> colors.actionKeyBg.copy(alpha = 0.88f)
                            isUnavailable -> colors.modifierKeyBg
                            else -> colors.pillKeyBg
                        }
                        val iconTint = when {
                            isActiveVoice -> colors.actionKeyContent
                            isUnavailable -> colors.headerIcon
                            else -> colors.keyLabel
                        }
                        val showIdleBorder = !isActiveVoice && !isUnavailable
                        val centerIcon = when {
                            isListening -> NeximeIcons.StopSquare
                            isProcessing -> NeximeIcons.CloseX
                            isUnavailable -> NeximeIcons.MicOff
                            else -> NeximeIcons.Mic
                        }

                        Box(
                            modifier = Modifier
                                .size(micButtonSize)
                                .clip(CircleShape)
                                .background(buttonBg)
                                .then(
                                    if (showIdleBorder) {
                                        Modifier.border(
                                            width = 1.dp,
                                            color = colors.divider.copy(alpha = 0.85f),
                                            shape = CircleShape
                                        )
                                    } else {
                                        Modifier
                                    }
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = if (isListening || isProcessing) voiceStopCd else voiceStartCd
                                }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    callbacks.onKeyHaptic(KeyHapticKind.TAP)
                                    callbacks.onVoiceToggleListening()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = centerIcon,
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(micIconSize)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(if (isCompact) 8.dp else 12.dp))

                    VoiceWaveformBars(
                        rmsProvider = rmsLevelProvider,
                        active = isListening,
                        processing = isProcessing,
                        phaseProvider = { pulsePhaseState.value },
                        mirrored = false,
                        barColor = colors.actionKeyBg,
                        idleColor = colors.divider.copy(alpha = 0.55f),
                        barMaxHeight = waveHeight
                    )
                }
            }

            // 3. Bottom icon-only micro-action row: Backspace | Space | Dynamic Editor Action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(bottomBarHeight)
                    .padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                NeximeRepeatableActionSurface(
                    slotKey = "voice_backspace",
                    normalBg = colors.modifierKeyBg,
                    pressedBg = colors.modifierKeyPressedBg,
                    shape = RoundedCornerShape(10.dp),
                    contentDescription = backspaceCd,
                    onFire = { callbacks.onBackspaceTap() },
                    onDownHaptic = { callbacks.onKeyHaptic(KeyHapticKind.DELETE) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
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
                        .weight(1.9f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.letterKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = spaceCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.SPACE)
                            callbacks.onCommitSymbolText(" ")
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.SpaceBar,
                        contentDescription = null,
                        tint = colors.keyLabel.copy(alpha = 0.8f),
                        modifier = Modifier.size(22.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1.1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(colors.actionKeyBg)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = actionCd
                        }
                        .clickable {
                            callbacks.onKeyHaptic(KeyHapticKind.RETURN)
                            callbacks.onEnterTap()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = editorActionIcon(state.editorAction),
                        contentDescription = null,
                        tint = colors.actionKeyContent,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceWaveformBars(
    rmsProvider: () -> Float,
    active: Boolean,
    processing: Boolean,
    phaseProvider: () -> Float,
    mirrored: Boolean,
    barColor: Color,
    idleColor: Color,
    barMaxHeight: Dp = 42.dp
) {
    val barWeights = remember { floatArrayOf(1.0f, 0.82f, 0.64f, 0.48f, 0.34f) }
    Canvas(
        modifier = Modifier
            .width(44.dp)
            .height(barMaxHeight)
    ) {
        val rms = if (active) rmsProvider().coerceIn(0f, 1f) else 0f
        val phase = if (active || processing) phaseProvider() else 0f
        val count = barWeights.size
        val barWidth = 4.dp.toPx()
        val gap = (size.width - count * barWidth) / (count - 1).coerceAtLeast(1)
        val minBarH = 5.dp.toPx()
        val maxBarH = size.height

        for (idx in 0 until count) {
            val weightIdx = if (mirrored) (count - 1 - idx) else idx
            val weight = barWeights[weightIdx]
            val wave = 0.5f + 0.5f * sin(phase + weightIdx * 0.85f)
            val level = when {
                active -> (0.14f + 0.86f * rms * (0.65f + 0.35f * wave)) * weight
                processing -> (0.22f + 0.25f * wave) * weight
                else -> 0.12f * weight
            }.coerceIn(0f, 1f)

            val h = (minBarH + (maxBarH - minBarH) * level).coerceIn(minBarH, maxBarH)
            val x = idx * (barWidth + gap)
            val y = (size.height - h) / 2f
            val color = when {
                active -> barColor.copy(alpha = (0.45f + 0.55f * level).coerceIn(0.4f, 1f))
                processing -> barColor.copy(alpha = 0.5f)
                else -> idleColor
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
private fun VoiceCompactActionPill(
    label: String,
    accent: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(50))
            .background(if (accent) colors.actionKeyBg else colors.pillKeyBg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (accent) colors.actionKeyContent else colors.pillKeyContent,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
