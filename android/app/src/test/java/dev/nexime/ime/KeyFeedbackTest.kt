package dev.nexime.ime

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyFeedbackTest {
    @Test fun profilesHaveDistinctDampedPulsesAndSafeIntensityRange() {
        val pulses = KeyFeedbackStyle.entries.map { style ->
            assertEquals(style, KeyFeedbackStyle.fromId(style.id))
            assertTrue(keyFeedbackPulse(style, KeyHapticKind.TAP, 0).amplitudes.all { it == 0 })
            val pulse = keyFeedbackPulse(style, KeyHapticKind.TAP, 100)
            assertTrue(pulse.amplitudes.toList().zipWithNext().all { (a, b) -> a > b })
            assertTrue(pulse.fallbackMs in 1L..pulse.timings.sum())
            pulse.timings.toList() to pulse.amplitudes.toList()
        }
        assertEquals(KeyFeedbackStyle.entries.size, pulses.toSet().size)
    }

    @Test fun synthesizedSoundsAreDifferentByProfileAndKeyAndEndSilently() {
        val styles = KeyFeedbackStyle.entries
        val kinds = listOf(KeyHapticKind.TAP, KeyHapticKind.SPACE, KeyHapticKind.DELETE, KeyHapticKind.RETURN, KeyHapticKind.FUNCTION)
        val sounds = styles.flatMap { style -> kinds.map { synthesizeKeySound(style, it) } }
        for (sound in sounds) {
            val wav = ByteBuffer.wrap(sound).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(sound, 0, 4))
            assertEquals(sound.size - 44, wav.getInt(40))
            assertEquals(0, wav.getShort(sound.size - 2).toInt())
            assertTrue(wav.getShort(44 + 26).toInt() != 0)
        }
        assertEquals(styles.size * kinds.size, sounds.map { it.toList() }.toSet().size)
    }
}
