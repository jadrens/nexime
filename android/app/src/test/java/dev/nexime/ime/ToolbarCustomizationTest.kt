package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun movedOrderSurvivesReloadAndHiddenToolsNeverAppearInOverflow() {
        val initial = resolveFullToolbarOrder(listOf("layout", "handwriting", "emoji", "voice"))
        val moved = moveToolbarTool(initial, "voice", "layout")
        val reloaded = NeximeInputMethodService.parseToolbarOrder(moved.joinToString(","))
        val available = resolveToolbarToolIds(reloaded, setOf("layout", "emoji"))
        val slots = partitionToolbarSlots(available, capacity = 3)

        assertEquals(listOf("voice", "handwriting"), slots.visible)
        assertTrue(slots.overflow.isNotEmpty())
        assertEquals(available, slots.visible + slots.overflow)
        assertFalse("layout" in available || "emoji" in available)
    }

    @Test
    fun moreOnlyUsesASlotWhenThereIsOverflow() {
        val ids = listOf("layout", "handwriting", "clipboard")
        assertEquals(ToolbarSlots(ids, emptyList()), partitionToolbarSlots(ids, capacity = 3))
        assertEquals(ToolbarSlots(ids.take(1), ids.drop(1)), partitionToolbarSlots(ids, capacity = 2))
        assertEquals(ToolbarSlots(emptyList(), ids), partitionToolbarSlots(ids, capacity = 1))
        assertEquals(ToolbarSlots(emptyList(), emptyList()), partitionToolbarSlots(emptyList(), capacity = 1))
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
