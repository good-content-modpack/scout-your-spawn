package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.respawn.cacheOpenTransition
import kotlin.math.abs
import kotlin.test.*

class ScoutPresentationPolicyTest {
    @Test fun `cache render state agrees even when opener count has not changed`() {
        assertEquals(true, cacheOpenTransition(false, 1))
        assertEquals(false, cacheOpenTransition(true, 0))
        assertNull(cacheOpenTransition(true, 2))
        assertNull(cacheOpenTransition(false, 0))
    }

    @Test fun `camera yaw and watched origin determine the marker direction`() {
        val behind = scoutDirection(0.0, 10.0, 0f)
        val front = scoutDirection(0.0, 10.0, 180f)
        assertTrue(behind.north < -0.99)
        assertTrue(front.north > 0.99)
        assertTrue(abs(front.east) < 0.01)
        val fromWatchedEntity = scoutDirection(0.0, 10.0 - 20.0, 180f)
        assertTrue(fromWatchedEntity.north < -0.99)
    }

    @Test fun `long team name loses only name glyphs not direction or distance`() {
        val name = "[Caravan] " + "A".repeat(54)
        fun render(width: Int) = scoutLabel("→", name, 1274, width, String::length, String::take)
        val shortened = assertNotNull(render(23))
        assertTrue(shortened.startsWith("→ [Caravan]"))
        assertTrue(shortened.endsWith(" · 1274m"))
        assertEquals(23, shortened.length)
        assertEquals("→ 1274m", render(7))
        assertNull(render(6))
    }

    @Test fun `two same bearing labels occupy separate readable rows`() {
        val slots = ScoutLabelSlots(16, 100)
        val near = assertNotNull(slots.reserve(80, 16, 90, 13))
        val far = assertNotNull(slots.reserve(81, 16, 88, 13))
        assertTrue(abs(near - far) >= 13)
        assertTrue(near >= 16 && far + 13 <= 100)
    }

    @Test fun `hidden hud may not consume a notice duration`() {
        try {
            ClassSelectionState.showNotice("Still here")
            repeat(220) { ClassSelectionState.tickNotice(hudVisible = false) }
            assertEquals("Still here", ClassSelectionState.noticeText)
            repeat(199) { ClassSelectionState.tickNotice(hudVisible = true) }
            assertEquals("Still here", ClassSelectionState.noticeText)
            ClassSelectionState.tickNotice(hudVisible = true)
            assertNull(ClassSelectionState.noticeText)
        } finally {
            ClassSelectionState.reset()
        }
    }
}
