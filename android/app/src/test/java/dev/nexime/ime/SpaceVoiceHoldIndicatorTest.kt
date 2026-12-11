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
        assertEquals(R.string.keyboard_getting_ready_swipe_up_to_cancel, spaceVoiceHoldLabelRes(VoiceStatus.IDLE, cancelArmed = false))
        assertEquals(R.string.keyboard_listening_swipe_up_to_cancel, spaceVoiceHoldLabelRes(VoiceStatus.LISTENING, cancelArmed = false))
        assertEquals(R.string.keyboard_recording_2, spaceVoiceHoldLabelRes(VoiceStatus.LISTENING, cancelArmed = false, compact = true))
        assertEquals(R.string.keyboard_recognizing_2, spaceVoiceHoldLabelRes(VoiceStatus.PROCESSING, cancelArmed = false))
        assertEquals(R.string.keyboard_voice_input_unavailable_release_for_details, spaceVoiceHoldLabelRes(VoiceStatus.ERROR, cancelArmed = false))
        assertEquals(R.string.keyboard_release_to_cancel, spaceVoiceHoldLabelRes(VoiceStatus.LISTENING, cancelArmed = true))
    }

    @Test
    fun popupCopyStatesTheReleaseAndSlideActions() {
        assertEquals(R.string.keyboard_recording to R.string.keyboard_release_to_send_swipe_up_to_cancel, spaceVoiceHoldPopupCopyRes(VoiceStatus.LISTENING, cancelArmed = false))
        assertEquals(R.string.keyboard_getting_ready_to_record to R.string.keyboard_release_to_send_swipe_up_to_cancel, spaceVoiceHoldPopupCopyRes(VoiceStatus.IDLE, cancelArmed = false))
        assertEquals(R.string.keyboard_release_to_cancel to R.string.keyboard_swipe_down_to_keep_recording, spaceVoiceHoldPopupCopyRes(VoiceStatus.LISTENING, cancelArmed = true))
        assertEquals(R.string.keyboard_recognizing to R.string.keyboard_text_will_appear_when_recognition_finishes, spaceVoiceHoldPopupCopyRes(VoiceStatus.PROCESSING, cancelArmed = false))
        assertEquals(R.string.keyboard_voice_input_unavailable to R.string.keyboard_release_for_details, spaceVoiceHoldPopupCopyRes(VoiceStatus.ERROR, cancelArmed = false))
        assertEquals(R.string.keyboard_microphone_permission_required to R.string.keyboard_release_to_grant_access, spaceVoiceHoldPopupCopyRes(VoiceStatus.REQUESTING_PERMISSION, cancelArmed = false))
    }

    @Test
    fun popupLiftStaysInsideAShortKeyboard() {
        assertEquals(208, spaceVoicePopupLiftPx(anchorTopInWindowPx = 400, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(74, spaceVoicePopupLiftPx(anchorTopInWindowPx = 80, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(0, spaceVoicePopupLiftPx(anchorTopInWindowPx = 4, popupHeightPx = 200, gapPx = 8, marginPx = 6))
        assertEquals(208, spaceVoicePopupLiftPx(anchorTopInWindowPx = 0, popupHeightPx = 200, gapPx = 8, marginPx = 6))
    }
}
