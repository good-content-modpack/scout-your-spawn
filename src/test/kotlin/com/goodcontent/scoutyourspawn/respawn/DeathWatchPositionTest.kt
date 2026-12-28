package com.goodcontent.scoutyourspawn.respawn

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeathWatchPositionTest {
    @Test fun `only the same unacknowledged native correction can move a watcher back`() {
        assertTrue(shouldCorrectWatchSnap(7, true, 7, 0.0, 256.0))
        assertFalse(shouldCorrectWatchSnap(8, true, 7, 0.0, 256.0))
        assertFalse(shouldCorrectWatchSnap(7, false, 7, 0.0, 256.0))
        assertFalse(shouldCorrectWatchSnap(7, true, 7, 1.0, 256.0))
        assertFalse(shouldCorrectWatchSnap(7, true, 7, 0.0, 1.0))
    }

    @Test fun `native failures distinguish retryable old and registered partial replacement`() {
        val old = Any()
        val next = Any()
        assertEquals(NativeWatchResult.STILL_OLD, classifyNativeWatchRespawn(old, old, old, true, false, true))
        assertEquals(NativeWatchResult.UNOWNED, classifyNativeWatchRespawn(old, next, old, true, true, true))
        assertEquals(NativeWatchResult.UNOWNED, classifyNativeWatchRespawn(old, next, next, false, true, false))
        assertEquals(NativeWatchResult.COMMITTED_WITH_FAILURE, classifyNativeWatchRespawn(old, next, next, true, true, true))
        assertEquals(NativeWatchResult.COMMITTED, classifyNativeWatchRespawn(old, next, next, true, true, false))
    }

    @Test fun onlyCorrectDistantImpactWhenWatcherIsBackAtNativeSpawn() {
        assertTrue(watchSnappedHome(0.0, 1024.0 * 1024.0))
        assertTrue(watchSnappedHome(1.0, 256.0))
        assertFalse(watchSnappedHome(0.0, 1.0))
        assertFalse(watchSnappedHome(256.0, 0.0))
        assertFalse(watchSnappedHome(64.0, 64.0))
    }
}
