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
        assertEquals("录音中", spaceVoiceHoldLabel(VoiceStatus.LISTENING, cancelArmed = false, compact = true))
        assertEquals("正在识别…", spaceVoiceHoldLabel(VoiceStatus.PROCESSING, cancelArmed = false))
        assertEquals("语音不可用 · 松开查看", spaceVoiceHoldLabel(VoiceStatus.ERROR, cancelArmed = false))
        assertEquals("松开取消", spaceVoiceHoldLabel(VoiceStatus.LISTENING, cancelArmed = true))
    }

    @Test
    fun popupCopyStatesTheReleaseAndSlideActions() {
        assertEquals("正在录音" to "松开发送  ·  上滑取消", spaceVoiceHoldPopupCopy(VoiceStatus.LISTENING, cancelArmed = false))
        assertEquals("准备录音" to "松开发送  ·  上滑取消", spaceVoiceHoldPopupCopy(VoiceStatus.IDLE, cancelArmed = false))
        assertEquals("松开取消" to "下滑继续录音", spaceVoiceHoldPopupCopy(VoiceStatus.LISTENING, cancelArmed = true))
        assertEquals("正在识别" to "请稍候，识别完成后写入文字", spaceVoiceHoldPopupCopy(VoiceStatus.PROCESSING, cancelArmed = false))
        assertEquals("语音不可用" to "松开后查看原因", spaceVoiceHoldPopupCopy(VoiceStatus.ERROR, cancelArmed = false))
        assertEquals("需要麦克风权限" to "松开后去授权", spaceVoiceHoldPopupCopy(VoiceStatus.REQUESTING_PERMISSION, cancelArmed = false))
    }

    @Test
    fun popupLiftStaysInsideAShortKeyboard() {
        assertEquals(208, spaceVoicePopupLiftPx(anchorTopInWindowPx = 400, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(74, spaceVoicePopupLiftPx(anchorTopInWindowPx = 80, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(0, spaceVoicePopupLiftPx(anchorTopInWindowPx = 4, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(208, spaceVoicePopupLiftPx(anchorTopInWindowPx = 0, popupHeightPx = 200, gapPx = 8, marginPx = 6))
    }
}
