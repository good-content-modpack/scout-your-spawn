package com.goodcontent.scoutyourspawn.network

import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ScoutSnapshotCodecTest {
    private inline fun withBuffer(test: (FriendlyByteBuf) -> Unit) {
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try { test(buffer) } finally { buffer.release() }
    }

    @Test fun `long dimension ID survives and only malformed target is discarded`() = withBuffer { buffer ->
        val dimension = "example:" + "long_path/".repeat(12) + "x"
        assertEquals(129, dimension.length)
        val target = SyncScoutTargetsPacket.Target(UUID.randomUUID(), "Scout", 3.0, 123.0, -18.5)
        val invalid = target.copy(id = UUID.randomUUID(), x = Double.NaN)
        SyncScoutTargetsPacket.encode(SyncScoutTargetsPacket(dimension, listOf(invalid, target)), buffer)
        assertEquals(SyncScoutTargetsPacket(dimension, listOf(target)), SyncScoutTargetsPacket.decode(buffer))
    }

    @Test fun `target cap is shared and truncated packets cannot look like valid clears`() = withBuffer { buffer ->
        val targets = List(SyncScoutTargetsPacket.MAX_TARGETS) {
            SyncScoutTargetsPacket.Target(UUID(0, it.toLong()), "Scout", 1.0, 2.0, 3.0)
        }
        val snapshot = SyncScoutTargetsPacket("minecraft:overworld", targets)
        SyncScoutTargetsPacket.encode(snapshot, buffer)
        assertEquals(snapshot, SyncScoutTargetsPacket.decode(buffer))
        buffer.clear()
        assertFailsWith<IllegalArgumentException> { SyncScoutTargetsPacket.encode(snapshot.copy(targets = targets + targets.first()), buffer) }
        buffer.writeUtf("minecraft:overworld").writeVarInt(1)
        assertFailsWith<IllegalArgumentException> { SyncScoutTargetsPacket.decode(buffer) }
    }

    @Test fun `onboarding roster rejects oversized negative duplicate and short input`() = withBuffer { buffer ->
        val ids = (0 until SyncOnboardingPlayersPacket.MAX_PLAYERS).map { UUID(0, it.toLong()) }.toSet()
        SyncOnboardingPlayersPacket.encode(SyncOnboardingPlayersPacket(ids), buffer)
        assertEquals(ids, SyncOnboardingPlayersPacket.decode(buffer).playerIds)
        buffer.clear()
        assertFailsWith<IllegalArgumentException> { SyncOnboardingPlayersPacket.encode(SyncOnboardingPlayersPacket(ids + UUID(1, 1)), buffer) }
        listOf(-1, 1, SyncOnboardingPlayersPacket.MAX_PLAYERS + 1).forEach { count ->
            buffer.clear()
            buffer.writeVarInt(count)
            assertFailsWith<IllegalArgumentException> { SyncOnboardingPlayersPacket.decode(buffer) }
        }
        buffer.clear()
        buffer.writeVarInt(2).writeUUID(UUID(1, 1)).writeUUID(UUID(1, 1))
        assertFailsWith<IllegalArgumentException> { SyncOnboardingPlayersPacket.decode(buffer) }
    }

    @Test fun `saved watch label is bounded without losing coordinates`() = withBuffer { buffer ->
        val location = "example:" + "long_path/".repeat(60) + "home -10 64 815"
        val status = ScoutStatusPacket(UUID.randomUUID(), true, false, location = location, watching = true)
        ScoutStatusPacket.encode(status, buffer)
        val decoded = ScoutStatusPacket.decode(buffer)
        assertEquals(status.episode, decoded.episode)
        assertEquals(160, decoded.location.length)
        assertTrue(decoded.location.endsWith("-10 64 815"))
        assertTrue(decoded.watching)
    }
}
