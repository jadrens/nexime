package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ToolbarCustomizationTest {
    @Test
    fun defaultAndLegacyOrdersPutHandwritingNextToLayout() {
        val defaultOrder = NeximeInputMethodService.parseToolbarOrder(null)
        assertEquals(listOf("layout", "handwriting"), defaultOrder.take(2))
        assertEquals(
            listOf("layout", "handwriting", "voice", "emoji"),
            NeximeInputMethodService.parseToolbarOrder("voice,handwriting,emoji")
        )
    }

    @Test
    fun movedOrderSurvivesReloadAndHiddenToolsNeverAppearInToolbar() {
        val initial = resolveFullToolbarOrder(listOf("layout", "handwriting", "emoji", "voice"))
        val moved = moveToolbarTool(initial, "voice", "layout")
        val reloaded = NeximeInputMethodService.parseToolbarOrder(moved.joinToString(","))
        val available = resolveToolbarToolIds(reloaded, setOf("layout", "emoji"))
        assertEquals(listOf("voice", "handwriting"), available.take(2))
        assertEquals(listOf("languages", "chinese_script"), available.takeLast(2))
        assertFalse("layout" in available || "emoji" in available)
    }

    @Test
    fun toolbarHandwritingFollowsActiveScript() {
        assertEquals(NeximeInputLanguage.CHINESE_HANDWRITING, toolbarHandwritingLanguage(NeximeInputLanguage.CHINESE))
        assertEquals(NeximeInputLanguage.CHINESE_HANDWRITING, toolbarHandwritingLanguage(NeximeInputLanguage.ENGLISH))
        assertEquals(NeximeInputLanguage.JAPANESE_HANDWRITING, toolbarHandwritingLanguage(NeximeInputLanguage.JAPANESE))
        assertEquals(
            NeximeInputLanguage.JAPANESE_HANDWRITING,
            toolbarHandwritingLanguage(NeximeInputLanguage.JAPANESE_HANDWRITING)
        )
    }
}
