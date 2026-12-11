package dev.nexime.ime

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal const val PREF_KEY_FEEDBACK_STYLE = "key_feedback_style"
internal const val PREF_HAPTIC_INTENSITY = "haptic_intensity"

internal fun readHapticIntensity(prefs: SharedPreferences): Int =
    prefs.getInt(PREF_HAPTIC_INTENSITY, -1).takeIf { it >= 0 }?.coerceAtMost(100)
        ?: prefs.getInt(PREF_HAPTIC_STRENGTH_MS, 0).let { if (it <= 0) 65 else (it * 2).coerceAtMost(100) }

internal enum class KeyFeedbackStyle(
    val id: String,
    val pulseMs: Int,
    val peak: Int,
    val damping: Double,
    val pitchHz: Double,
    val noiseMix: Double
) {
    LIGHT("light", 2, 150, 0.93, 1020.0, 0.15),
    CRISP("crisp", 3, 205, 0.78, 1430.0, 0.27),
    HEAVY("heavy", 6, 255, 0.52, 360.0, 0.14),
    MECHANICAL("mechanical", 4, 245, 0.69, 710.0, 0.61),
    SOFT("soft", 5, 132, 0.43, 510.0, 0.04);

    companion object {
        fun fromId(id: String?): KeyFeedbackStyle = entries.firstOrNull { it.id == id } ?: LIGHT
    }
}

private data class KeyFeedbackAccent(val duration: Double, val force: Double, val pitch: Double)

private fun KeyHapticKind.accent(): KeyFeedbackAccent = when (this) {
    KeyHapticKind.TAP -> KeyFeedbackAccent(1.0, 1.0, 1.0)
    KeyHapticKind.SPACE -> KeyFeedbackAccent(1.28, 0.83, 0.68)
    KeyHapticKind.DELETE -> KeyFeedbackAccent(0.82, 1.10, 1.21)
    KeyHapticKind.RETURN -> KeyFeedbackAccent(1.60, 1.25, 0.84)
    KeyHapticKind.FUNCTION -> KeyFeedbackAccent(1.12, 0.92, 1.12)
    KeyHapticKind.LONG_PRESS, KeyHapticKind.CURSOR_MOVE -> KeyFeedbackAccent(1.0, 1.0, 1.0)
}

internal data class KeyFeedbackPulse(val timings: LongArray, val amplitudes: IntArray) {
    val fallbackMs: Long
        get() = timings.indices.sumOf { timings[it] * amplitudes[it] / 255.0 }
            .roundToInt().coerceAtLeast(1).toLong()
}

internal fun keyFeedbackPulse(style: KeyFeedbackStyle, kind: KeyHapticKind, intensity: Int): KeyFeedbackPulse {
    val accent = kind.accent()
    val slice = (style.pulseMs * accent.duration).roundToInt().coerceAtLeast(1).toLong()
    return KeyFeedbackPulse(
        LongArray(4) { slice },
        IntArray(4) { index ->
            (style.peak * accent.force * intensity.coerceIn(0, 100) / 100.0 * exp(-style.damping * index))
                .roundToInt().coerceIn(0, 255)
        }
    )
}

internal fun synthesizeKeySound(style: KeyFeedbackStyle, kind: KeyHapticKind): ByteArray {
    val accent = kind.accent()
    val rate = 24_000
    val duration = (0.019 + style.pulseMs * 0.005) * accent.duration
    val samples = (duration * rate).roundToInt()
    val noise = Random(style.ordinal * 31 + kind.ordinal)
    val wav = ByteBuffer.allocate(44 + 2 * samples).order(ByteOrder.LITTLE_ENDIAN)
    wav.put("RIFF".toByteArray()).putInt(wav.capacity() - 8).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(samples * 2)
    for (index in 0 until samples) {
        val phase = 2 * PI * style.pitchHz * accent.pitch * index / rate
        val fade = (1.0 - index.toDouble() / (samples - 1)) * exp(-style.damping * 12 * index / samples)
        val attack = (index / 10.0).coerceAtMost(1.0)
        val tone = 0.76 * sin(phase) + 0.24 * sin(phase * 1.87)
        val grit = (noise.nextDouble() * 2 - 1) * exp(-index / (rate * 0.004))
        val sample = (tone * (1 - style.noiseMix) + grit * style.noiseMix) * attack * fade
        wav.putShort((sample * accent.force * 16_000).roundToInt().toShort())
    }
    return wav.array()
}

internal object KeyFeedback {
    private data class Sample(val style: KeyFeedbackStyle, val kind: KeyHapticKind)
    private val clips = ConcurrentHashMap<Sample, Int>()
    private val ready = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var pool: SoundPool? = null
    private val audioKinds = listOf(KeyHapticKind.TAP, KeyHapticKind.SPACE, KeyHapticKind.DELETE, KeyHapticKind.RETURN, KeyHapticKind.FUNCTION)

    @Synchronized
    fun preload(context: Context) {
        if (pool != null) return
        val soundPool = runCatching {
            SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                .build()
        }.getOrNull() ?: return
        soundPool.setOnLoadCompleteListener { _, id, status -> if (status == 0) ready.add(id) }
        pool = soundPool
        val cache = context.cacheDir
        thread(name = "NeximeKeySounds") {
            for (style in KeyFeedbackStyle.entries) {
                for (kind in audioKinds) {
                    runCatching {
                        val file = File.createTempFile("key-sound-", ".wav", cache)
                        try {
                            file.writeBytes(synthesizeKeySound(style, kind))
                            clips[Sample(style, kind)] = soundPool.load(file.path, 1)
                        } finally {
                            file.delete()
                        }
                    }
                }
            }
        }
    }

    fun play(
        view: View,
        kind: KeyHapticKind,
        style: KeyFeedbackStyle,
        hapticIntensity: Int,
        soundVolume: Int
    ) {
        if (hapticIntensity > 0 && view.isHapticFeedbackEnabled) {
            runCatching { vibrate(view, kind, style, hapticIntensity) }
        }
        if (soundVolume > 0 && kind in audioKinds && view.isSoundEffectsEnabled) {
            runCatching { playSound(view.context, kind, style, soundVolume) }
        }
    }

    private fun vibrate(view: View, kind: KeyHapticKind, style: KeyFeedbackStyle, intensity: Int) {
        val context = view.context
        if (Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
        if (kind == KeyHapticKind.LONG_PRESS || kind == KeyHapticKind.CURSOR_MOVE) {
            view.performHapticFeedback(if (kind == KeyHapticKind.LONG_PRESS) HapticFeedbackConstants.LONG_PRESS
            else HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            return
        }
        @Suppress("DEPRECATION")
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            return
        }
        val pulse = keyFeedbackPulse(style, kind, intensity)
        if (pulse.amplitudes.all { it == 0 }) return
        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(pulse.timings, pulse.amplitudes, -1)
        } else {
            VibrationEffect.createOneShot(pulse.fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        } else {
            vibrator.vibrate(effect)
        }
    }

    private fun playSound(context: Context, kind: KeyHapticKind, style: KeyFeedbackStyle, volume: Int) {
        if (Settings.System.getInt(context.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) == 0) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val gain = volume.coerceIn(0, 100) / 100f
        val clip = clips[Sample(style, kind)]
        if (clip != null && clip in ready) {
            pool?.play(clip, gain, gain, 1, 0, 1f)
        } else {
            preload(context)
            audio.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, gain)
        }
    }
}
