package com.goodcontent.scoutyourspawn.respawn

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.saveddata.SavedData
import net.minecraft.world.level.storage.LevelResource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Only coordinates explicitly vacated by a committed relocation are candidates. */
internal class MarkerRetirements : SavedData() {
    private val pending = linkedSetOf<PersonalRespawnPoint>()
    private var retryAfter = 0L

    fun enqueue(point: PersonalRespawnPoint) { if (pending.add(point)) setDirty() }

    fun process(server: MinecraftServer) {
        if (pending.isEmpty() || server.overworld().gameTime < retryAfter) return
        val loaded = pending.mapNotNull { point ->
            val level = PersonalRespawnService.resolveLevel(server, point.dim) ?: return@mapNotNull null
            val feet = BlockPos(point.x, point.y, point.z)
            if (!level.isInWorldBounds(feet)) return@mapNotNull null
            val pos = feet.below()
            if (!level.isInWorldBounds(pos) || level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) == null) null
            else Triple(point, level, pos)
        }
        if (loaded.isEmpty()) return
        // Include legacy/offline owners, not just players observed since this mod update.
        // Read player records only for a loaded retirement batch, never scan world blocks.
        val protected = try { retainedSites(server) } catch (e: Exception) {
            LogUtils.getLogger().warn("Cannot verify respawn marker ownership; leaving blocks intact", e)
            retryAfter = server.overworld().gameTime + 1200
            return
        }
        for ((point, level, pos) in loaded) {
            if (point !in protected && level.getBlockState(pos).`is`(RespawnMarker.BLOCK.get()) &&
                !level.setBlockAndUpdate(pos, Blocks.CRYING_OBSIDIAN.defaultBlockState())) continue
            pending.remove(point)
            setDirty()
        }
    }

    private fun retainedSites(server: MinecraftServer): Set<PersonalRespawnPoint> {
        val online = server.playerList.players.associateBy { it.uuid }
        val sites = online.values.mapNotNull { PersonalRespawnService.retainedMarker(it.persistentData) }.toMutableSet()
        sites += retainedOfflineMarkers(server.getWorldPath(LevelResource.PLAYER_DATA_DIR), online.keys)
        return sites
    }

    override fun save(tag: CompoundTag): CompoundTag = tag.apply {
        put("Pending", ListTag().apply {
            for (p in pending) add(CompoundTag().apply {
                putString("Dimension", p.dim); putInt("X", p.x); putInt("Y", p.y); putInt("Z", p.z)
            })
        })
    }

    companion object {
        fun get(server: MinecraftServer): MarkerRetirements = server.overworld().dataStorage.computeIfAbsent(
            ::load, ::MarkerRetirements, "scout_your_spawn_marker_retirements")

        internal fun load(tag: CompoundTag) = MarkerRetirements().apply {
            val entries = tag.getList("Pending", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until entries.size) entries.getCompound(i).let { entry ->
                val dimension = entry.getString("Dimension")
                if (dimension.isNotBlank() && !ResourceLocation.tryParse(dimension)?.path.isNullOrEmpty() &&
                    listOf("X", "Y", "Z").all { entry.contains(it, Tag.TAG_INT.toInt()) }) {
                    pending.add(PersonalRespawnPoint(dimension, entry.getInt("X"), entry.getInt("Y"), entry.getInt("Z")))
                }
            }
        }

        internal fun retainedOfflineMarkers(directory: Path, online: Set<UUID>): Set<PersonalRespawnPoint> = buildSet {
            Files.newDirectoryStream(directory, "*.dat").use { paths ->
                for (path in paths) {
                    val basename = path.fileName.toString().removeSuffix(".dat")
                    val id = try { UUID.fromString(basename) } catch (_: IllegalArgumentException) { continue }
                    if (id.toString() != basename || id in online) continue
                    // Fail closed if a real player's saved data is unreadable.
                    val saved = NbtIo.readCompressed(path.toFile())
                    check(!saved.contains("ForgeData") || saved.contains("ForgeData", Tag.TAG_COMPOUND.toInt())) {
                        "Invalid ForgeData for offline player $id"
                    }
                    PersonalRespawnService.retainedMarker(saved.getCompound("ForgeData"))?.let(::add)
                }
            }
        }
    }
}
