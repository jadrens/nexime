package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceVoiceHoldIndicatorTest {
    @Test
    fun levelRisesFasterThanItFalls() {
        val rise = smoothVoiceLevel(0f, 1f)
        val fall = 1f - smoothVoiceLevel(1f, 0f)
        assertTrue(rise > fall)
        assertEquals(0f, smoothVoiceLevel(0f, Float.NaN), 0f)
        assertTrue(smoothVoiceLevel(0.5f, 3f) <= 1f)
    }

    @Test
    fun labelReflectsListeningAndCancelState() {
        assertEquals("准备中 · 上滑取消", spaceVoiceHoldLabel(VoiceStatus.IDLE, cancelArmed = false))
        assertEquals("正在聆听 · 上滑取消", spaceVoiceHoldLabel(VoiceStatus.LISTENING, cancelArmed = false))
        assertEquals("松开取消", spaceVoiceHoldLabel(VoiceStatus.LISTENING, cancelArmed = true))
    }
}
