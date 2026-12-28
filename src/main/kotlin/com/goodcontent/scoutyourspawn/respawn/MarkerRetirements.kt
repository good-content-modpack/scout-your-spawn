package com.goodcontent.scoutyourspawn.respawn

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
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
    private var scan: OfflineMarkerScan? = null
    private var candidates = emptyList<PersonalRespawnPoint>()

    fun enqueue(point: PersonalRespawnPoint) { if (pending.add(point)) setDirty() }

    // Invalidate even when a player connects and disconnects entirely between
    // scan slices: the newly saved ownership would not be in the old snapshot.
    fun invalidateOwnershipScan() {
        val old = scan
        scan = null
        candidates = emptyList()
        if (old != null) runCatching { old.close() }
            .onFailure { LogUtils.getLogger().warn("Cannot close respawn marker ownership scan", it) }
    }

    fun process(server: MinecraftServer) {
        if (pending.isEmpty() || server.overworld().gameTime < retryAfter) return
        try {
            val online = server.playerList.players.associateBy { it.uuid }
            if (scan?.online?.let { it != online.keys } == true) invalidateOwnershipScan()
            val batch = scan ?: run {
                candidates = pending.filter { loadedMarker(server, it) != null }
                if (candidates.isEmpty()) return
                OfflineMarkerScan(server.getWorldPath(LevelResource.PLAYER_DATA_DIR), online.keys).also { scan = it }
            }
            if (!batch.advance(4)) return
            val verified = candidates
            val protected = batch.protected + online.values.mapNotNull { PersonalRespawnService.retainedMarker(it.persistentData) }
            invalidateOwnershipScan()
            for (point in verified) {
                val (level, pos) = loadedMarker(server, point) ?: continue
                if (point !in protected && level.getBlockState(pos).`is`(RespawnMarker.BLOCK.get()) &&
                    !level.setBlockAndUpdate(pos, Blocks.CRYING_OBSIDIAN.defaultBlockState())) {
                    retryAfter = server.overworld().gameTime + 1200
                    continue
                }
                pending.remove(point)
                setDirty()
            }
        } catch (e: Exception) {
            invalidateOwnershipScan()
            LogUtils.getLogger().warn("Cannot verify respawn marker ownership; leaving unverified blocks intact", e)
            retryAfter = server.overworld().gameTime + 1200
        }
    }

    private fun loadedMarker(server: MinecraftServer, point: PersonalRespawnPoint): Pair<ServerLevel, BlockPos>? {
        val level = PersonalRespawnService.resolveLevel(server, point.dim) ?: return null
        val feet = BlockPos(point.x, point.y, point.z)
        if (!level.isInWorldBounds(feet)) return null
        val pos = feet.below()
        if (!level.isInWorldBounds(pos) || level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) == null) return null
        return level to pos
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

    }
}

/** Legacy player data is authoritative until fully scanned; partial results never authorize edits. */
internal class OfflineMarkerScan(directory: Path, online: Set<UUID>) : AutoCloseable {
    val online: Set<UUID> = online.toSet()
    private val stream = Files.newDirectoryStream(directory, "*.dat")
    private val paths = stream.iterator()
    private val retained = mutableSetOf<PersonalRespawnPoint>()
    private var complete = false
    val protected: Set<PersonalRespawnPoint>
        get() { check(complete); return retained }

    fun advance(limit: Int): Boolean {
        require(limit > 0)
        repeat(limit) {
            if (!paths.hasNext()) {
                complete = true
                return true
            }
            val path = paths.next()
            val basename = path.fileName.toString().removeSuffix(".dat")
            val id = try { UUID.fromString(basename) } catch (_: IllegalArgumentException) { return@repeat }
            if (id.toString() != basename || id in online) return@repeat
            // Fail closed if a real player's saved data is unreadable.
            val saved = NbtIo.readCompressed(path.toFile())
            check(!saved.contains("ForgeData") || saved.contains("ForgeData", Tag.TAG_COMPOUND.toInt())) {
                "Invalid ForgeData for offline player $id"
            }
            PersonalRespawnService.retainedMarker(saved.getCompound("ForgeData"))?.let(retained::add)
        }
        complete = !paths.hasNext()
        return complete
    }

    override fun close() = stream.close()
}
