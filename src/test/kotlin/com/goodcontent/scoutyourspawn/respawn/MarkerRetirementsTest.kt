package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtIo
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import net.minecraft.nbt.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MarkerRetirementsTest {
    @Test fun `queue survives a save and reload without duplicating a vacated site`() {
        val queue = MarkerRetirements()
        val site = PersonalRespawnPoint("minecraft:the_nether", -5, 62, 9)
        queue.enqueue(site)
        queue.enqueue(site)
        queue.enqueue(site.copy(dim = "minecraft:overworld"))
        val saved = queue.save(CompoundTag())
        assertEquals(2, saved.getList("Pending", Tag.TAG_COMPOUND.toInt()).size)
        assertEquals(saved, MarkerRetirements.load(saved).save(CompoundTag()))
    }

    @Test fun `malformed retirement coordinates are not interpreted as a real zero`() {
        val valid = CompoundTag().apply { putString("Dimension", "minecraft:overworld"); putInt("X", 0); putInt("Y", 62); putInt("Z", 8) }
        val tag = CompoundTag().apply { put("Pending", ListTag().apply {
            add(valid.copy().apply { remove("X") })
            add(valid.copy().apply { putString("X", "0") })
            add(valid.copy().apply { putString("Dimension", "minecraft:") })
            add(valid)
        }) }
        val data = MarkerRetirements.load(tag)
        assertFalse(data.isDirty)
        assertEquals(listOf<net.minecraft.nbt.Tag>(valid), data.save(CompoundTag()).getList("Pending", Tag.TAG_COMPOUND.toInt()).toList())
        data.enqueue(PersonalRespawnPoint("minecraft:overworld", 1, 62, 8))
        assertTrue(data.isDirty)
    }

    @Test fun `offline scan reads canonical player files and ignores unrelated dat files`(@TempDir dir: Path) {
        val owner = UUID.randomUUID()
        val point = PersonalRespawnPoint("minecraft:overworld", 0, 80, 4)
        val player = CompoundTag().apply { put("ForgeData", CompoundTag().apply {
            putString("scout_your_spawn:respawn_dim", point.dim)
            putInt("scout_your_spawn:respawn_x", point.x)
            putInt("scout_your_spawn:respawn_y", point.y)
            putInt("scout_your_spawn:respawn_z", point.z)
        }) }
        Files.writeString(dir.resolve("backup.dat"), "not player NBT")
        NbtIo.writeCompressed(player, dir.resolve("$owner.dat").toFile())
        OfflineMarkerScan(dir, emptySet()).use { scan ->
            assertFalse(scan.advance(1))
            assertFailsWith<IllegalStateException> { scan.protected }
            assertTrue(scan.advance(1))
            assertEquals(setOf(point), scan.protected)
        }
        OfflineMarkerScan(dir, setOf(owner)).use { scan ->
            assertTrue(scan.advance(2))
            assertEquals(emptySet(), scan.protected)
        }
    }

    @Test fun `invalid offline data never publishes a partial ownership result`(@TempDir dir: Path) {
        val player = CompoundTag().apply { putString("ForgeData", "not a compound") }
        NbtIo.writeCompressed(player, dir.resolve("${UUID.randomUUID()}.dat").toFile())
        OfflineMarkerScan(dir, emptySet()).use { scan ->
            assertFailsWith<IllegalStateException> { scan.advance(1) }
            assertFailsWith<IllegalStateException> { scan.protected }
        }
    }

    @Test fun `offline assignments and uncommitted reselections retain the old marker`() {
        val original = CompoundTag().apply {
            putString("scout_your_spawn:respawn_dim", "minecraft:overworld")
            putInt("scout_your_spawn:respawn_x", 10); putInt("scout_your_spawn:respawn_y", 40); putInt("scout_your_spawn:respawn_z", -2)
        }
        val point = PersonalRespawnPoint("minecraft:overworld", 10, 40, -2)
        assertEquals(point, PersonalRespawnService.retainedMarker(original))
        val reselecting = CompoundTag().apply { put("scout_your_spawn:previous_marker", original) }
        reselecting.putBoolean("scout_your_spawn:reselect_spawn", true)
        assertEquals(point, PersonalRespawnService.retainedMarker(reselecting))
        val replacement = CompoundTag()
        PersonalRespawnService.copyRespawnState(reselecting, replacement)
        assertTrue(replacement.getBoolean("scout_your_spawn:reselect_spawn"))
        assertEquals(point, PersonalRespawnService.retainedMarker(replacement))
        val malformed = original.copy().apply { putString("scout_your_spawn:respawn_x", "0") }
        assertEquals(null, PersonalRespawnService.retainedMarker(malformed))
        assertEquals(null, PersonalRespawnService.retainedMarker(CompoundTag()))
    }
}
