package com.goodcontent.scoutyourspawn.respawn

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RespawnSelectionPolicyTest {
    @Test fun `bulk reset eligibility excludes newcomers and active watchers independently`() {
        assertNotNull(adminReselectionRefusal(alive = true, onboarded = false, watching = false))
        assertNotNull(adminReselectionRefusal(alive = true, onboarded = true, watching = true))
        assertNotNull(adminReselectionRefusal(alive = false, onboarded = true, watching = false))
        assertNull(adminReselectionRefusal(alive = true, onboarded = true, watching = false))
    }

    @Test fun `coordinate distance is checked before any clamping or world access`() {
        assertTrue(isNearbySelectionCoordinate(Int.MAX_VALUE, Int.MAX_VALUE - 1))
        assertTrue(isNearbySelectionCoordinate(Int.MIN_VALUE, Int.MIN_VALUE + 1))
        assertFalse(isNearbySelectionCoordinate(Int.MIN_VALUE, 0))
        assertFalse(isNearbySelectionCoordinate(Int.MAX_VALUE, Int.MIN_VALUE))
        assertFalse(isNearbySelectionCoordinate(60, 64))
    }
}
