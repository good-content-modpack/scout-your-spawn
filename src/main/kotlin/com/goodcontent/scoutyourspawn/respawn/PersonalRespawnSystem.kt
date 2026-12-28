package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.network.SelectionNoticePacket.Status
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.RequestOpenMenuPacket
import net.minecraftforge.network.PacketDistributor
import com.mojang.brigadier.Command
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.MinecraftServer
import com.goodcontent.scoutyourspawn.network.SelectionNoticePacket
import java.util.UUID
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.entity.monster.Enemy
import kotlin.math.abs

private const val FX_DURATION_TICKS = 60L
private const val FX_PULSE_EVERY_TICKS = 2L
private const val FX_SPREAD = 1.0

private const val FX_COUNT_SOUL_PER_PULSE = 70
private const val FX_COUNT_CHARGE_PER_PULSE = 30
private const val FX_COUNT_POP_PER_PULSE = 20
private const val FX_COUNT_BLUE_PER_PULSE = 18

private const val SOUND_VOL = 6.0
private const val SOUND_MINVOL = 1.0
private const val SOUND_PITCH_BELL = 0.75
private const val SOUND_PITCH_PORTAL = 0.9
private const val SOUND_PITCH_WARDEN = 0.8
private const val SOUND_PITCH_EVOKER = 0.9
private const val RESPAWN_REPEL_RADIUS = 64.0
private val RESPAWN_PROTECTION_DELAYS_TICKS = longArrayOf(1L, 3L, 7L)
const val RESPAWN_PURGE_TAG = "scout_your_spawn:respawn_purge"
private const val RESPAWN_PURGE_TAG_LEGACY = "scoutyourspawn:respawn_purge"
internal fun isNearbySelectionCoordinate(requested: Int, current: Int): Boolean =
    abs(requested.toLong() - current.toLong()) <= 1L

internal fun adminReselectionRefusal(alive: Boolean, onboarded: Boolean, watching: Boolean): String? = when {
    !alive || !onboarded -> "Player must be alive and have completed onboarding."
    watching -> "Finish the current Death Watch before selecting another spawn."
    else -> null
}

internal fun isInsideRespawnPurge(dx: Double, dy: Double, dz: Double): Boolean =
    dx * dx + dy * dy + dz * dz <= RESPAWN_REPEL_RADIUS * RESPAWN_REPEL_RADIUS

data class PersonalRespawnPoint(val dim: String, val x: Int, val y: Int, val z: Int)
data class PreparedRespawnPoint(val point: PersonalRespawnPoint, val sitePrepared: Boolean, val locationAdjusted: Boolean,
                                val emptyFloor: Boolean = false)
internal class RespawnSiteUnavailable(message: String) : IllegalStateException(message)

object PersonalRespawnService {
    private const val PREVIOUS_POINT = "scout_your_spawn:previous_marker"
    private const val RESELECT_SPAWN_TAG = "scout_your_spawn:reselect_spawn"
    private const val RESPAWN_DIM_TAG = "scout_your_spawn:respawn_dim"
    private const val RESPAWN_X_TAG = "scout_your_spawn:respawn_x"
    private const val RESPAWN_Y_TAG = "scout_your_spawn:respawn_y"
    private const val RESPAWN_Z_TAG = "scout_your_spawn:respawn_z"

    fun assignCurrentLocation(player: ServerPlayer): PersonalRespawnPoint {
        val point = PersonalRespawnPoint(
            dim = dimensionId(player.serverLevel()),
            x = player.blockX,
            y = player.blockY,
            z = player.blockZ
        )
        return setRespawnPoint(player, point).point
    }

    /** Derive the cue from current assignments; a leftover or hand-placed marker is not active. */
    fun showActiveMarkers(server: MinecraftServer) {
        if (!ClassSelectorScope.isActiveIn(server)) return
        val points = server.playerList.players.mapNotNull(::getRespawnPoint).distinct()
        for (point in points) {
            val level = resolveLevel(server, point.dim) ?: continue
            val base = BlockPos(point.x, point.y - 1, point.z)
            if (!level.hasChunkAt(base) || !level.getBlockState(base).`is`(RespawnMarker.BLOCK.get())) continue
            // Replace the first three sparks of each ascent, keeping one emission per step.
            val step = (level.gameTime / 3 % 16).toInt()
            val x = point.x + 0.5
            val z = point.z + 0.5
            when (step) {
                0, 1 -> {
                    val offset = if (step == 0) 0.3 else -0.3
                    level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME,
                        x + offset, point.y + 0.08, z - offset, 0, -offset * 0.08, 0.025, offset * 0.08, 1.0)
                }
                2 -> level.sendParticles(ParticleTypes.SCULK_SOUL,
                    x, point.y + 0.55, z, 0, 0.0, 0.06, 0.0, 1.0)
                else -> level.sendParticles(ParticleTypes.END_ROD,
                    x, point.y + step * 0.5, z, 0, 0.0, 0.012, 0.0, 1.0)
            }
        }
    }

    fun hasRespawnPoint(player: ServerPlayer): Boolean = getRespawnPoint(player) != null

    fun getRespawnPoint(player: ServerPlayer): PersonalRespawnPoint? {
        return readPoint(player.persistentData)
    }

    internal fun retainedMarker(data: net.minecraft.nbt.CompoundTag): PersonalRespawnPoint? =
        readPoint(data) ?: readPoint(data.getCompound(PREVIOUS_POINT))

    private fun readPoint(data: net.minecraft.nbt.CompoundTag): PersonalRespawnPoint? {
        if (!data.contains(RESPAWN_DIM_TAG, Tag.TAG_STRING.toInt()) ||
            listOf(RESPAWN_X_TAG, RESPAWN_Y_TAG, RESPAWN_Z_TAG).any { !data.contains(it, Tag.TAG_INT.toInt()) }) return null
        val dimension = data.getString(RESPAWN_DIM_TAG)
        if (dimension.isBlank() || ResourceLocation.tryParse(dimension)?.path.isNullOrEmpty()) return null
        return PersonalRespawnPoint(dimension, data.getInt(RESPAWN_X_TAG),
            data.getInt(RESPAWN_Y_TAG), data.getInt(RESPAWN_Z_TAG))
    }

    internal fun recoveryOrigin(player: ServerPlayer): PersonalRespawnPoint = recoveryOrigins(player).first()

    private fun recoveryOrigins(player: ServerPlayer): List<PersonalRespawnPoint> {
        val server = player.server
        val site = OnboardingIntegration.getStartingSite(player)
        val starting = site?.let {
            val coords = it.substringAfter('@', "").split(',')
            if (coords.size != 3) return@let null
            val values = coords.map { value -> value.toIntOrNull() ?: return@let null }
            PersonalRespawnPoint(it.substringBefore('@'), values[0], values[1], values[2])
        }
        val vanilla = player.respawnPosition?.let { PersonalRespawnPoint(player.respawnDimension.location().toString(), it.x, it.y, it.z) }
        val homes = listOfNotNull(retainedMarker(player.persistentData), RecoveryCustody.previousSpawn(player), starting, vanilla)
            .filter { point ->
                val world = resolveLevel(server, point.dim) ?: return@filter false
                val pos = BlockPos(point.x, point.y, point.z)
                world.isInWorldBounds(pos) && world.worldBorder.isWithinBounds(pos)
            }
        val fallback = listOf(server.overworld(), player.serverLevel()).distinct().map { world ->
            val spawn = clampFeetPos(world, world.sharedSpawnPos)
            PersonalRespawnPoint(dimensionId(world), spawn.x, spawn.y, spawn.z)
        }
        return (homes + fallback).distinct()
    }

    fun setRespawnPoint(player: ServerPlayer, point: PersonalRespawnPoint): PreparedRespawnPoint {
        val level = resolveLevel(player.server, point.dim) ?: error("Unknown respawn dimension")
        val resolved = resolveRespawnPoint(level, point) ?: error("No safe block below the requested respawn site")
        return commitPreparedRespawnPoint(player, PreparedRespawnPoint(resolved, false, resolved != point))
    }

    /**
     * Resolves an onboarding site without changing blocks or player data.  The packet handler uses
     * this before it grants a kit, stores a permanent spawn, or marks onboarding complete.
     */
    fun validateOnboardingRespawnPoint(player: ServerPlayer, requestedPoint: PersonalRespawnPoint): PreparedRespawnPoint? {
        if (requestedPoint.dim != dimensionId(player.serverLevel())) return null
        if (!isNearbySelectionCoordinate(requestedPoint.x, player.blockX) ||
            !isNearbySelectionCoordinate(requestedPoint.y, player.blockY) ||
            !isNearbySelectionCoordinate(requestedPoint.z, player.blockZ)) return null
        if (player.camera !== player) return null

        val level = player.serverLevel()
        val resolved = resolveRespawnPoint(level, requestedPoint) ?: return null
        val feet = BlockPos(resolved.x, resolved.y, resolved.z)
        if (!LandingSafety.markerFloor(level, feet.below()) || !canPrepareRespawnSite(level, feet) ||
            !LandingSafety.clear(level, feet, player)) return null
        return PreparedRespawnPoint(resolved, sitePrepared = false, locationAdjusted = resolved != requestedPoint)
    }

    private const val SESSION = "scout_your_spawn:selection_session"
    internal fun scoutSession(player: ServerPlayer) = player.persistentData.run {
        if (hasUUID(SESSION)) getUUID(SESSION) else null
    }
    private const val LOCK = "scout_your_spawn:site_lock"
    private const val ANCHOR = "scout_your_spawn:accepted_site"
    private const val RELEASE = "scout_your_spawn:release_session"
    private val searches = java.util.IdentityHashMap<ServerPlayer, LandingSearch>()
    internal fun forgetSearch(player: ServerPlayer) { searches.remove(player) }
    internal fun returning(player: ServerPlayer) = searches[player]?.returnTo != null

    // Only the server's own sample can authorize a distant class/Embark site later.
    internal fun lockSite(player: ServerPlayer, session: UUID) {
        if (!player.isAlive || !player.isSpectator || scoutSession(player) != session ||
            OnboardingIntegration.hasCompletedOnboarding(player) || !ClassSelectorScope.isActiveIn(player.server)) return
        val world = player.serverLevel()
        val pos = clampFeetPos(world, player.blockPosition())
        player.persistentData.put(LOCK, pointTag(PersonalRespawnPoint(dimensionId(world), pos.x, pos.y, pos.z)))
    }

    internal fun acceptedSite(player: ServerPlayer) = readPoint(player.persistentData.getCompound(ANCHOR))
    internal fun acceptedOptions(player: ServerPlayer) = player.persistentData.getCompound(ANCHOR).getCompound("options")
    internal fun cancelSearch(player: ServerPlayer) {
        forgetSearch(player)
        player.persistentData.remove(ANCHOR)
    }

    internal class LandingSearch(private val player: ServerPlayer, private val sites: Sequence<PreparedRespawnPoint?>,
                                 val returnTo: PersonalRespawnPoint? = null) {
        private var cursor = sites.iterator()
        val current get() = searches[player] === this
        var pending = true
            private set

        fun restart() { pending = false }

        fun nextSites(): Sequence<PreparedRespawnPoint> = sequence {
            if (!pending) cursor = sites.iterator()
            pending = true
            var candidates = 0
            // Count rejected probes too. A solid mountain must not consume a whole tick.
            repeat(512) {
                if (!cursor.hasNext()) {
                    pending = false
                    return@sequence
                }
                val site = cursor.next() ?: return@repeat
                yield(site)
                if (++candidates == 32) return@sequence
            }
        }
    }

    internal fun startSearch(player: ServerPlayer, hint: PersonalRespawnPoint, options: CompoundTag = CompoundTag()): LandingSearch {
        player.setCamera(player)
        val locked = if (options.getString("mode") in setOf(SelectionMode.CLASS.wireName, SelectionMode.EMBARK_POINTS.wireName))
            readPoint(player.persistentData.getCompound(LOCK)) else null
        // Packet coordinates are a hint, never authority to load a remote chunk.
        val anchor = acceptedSite(player) ?: locked ?: run {
            val world = player.serverLevel()
            val close = hint.dim == dimensionId(world) && abs(hint.x.toLong() - player.blockX) <= 1 &&
                abs(hint.y.toLong() - player.blockY) <= 1 && abs(hint.z.toLong() - player.blockZ) <= 1
            val sample = if (close) BlockPos(hint.x, hint.y, hint.z) else player.blockPosition()
            val pos = clampFeetPos(world, world.worldBorder.clampToBounds(sample.x.toDouble(), sample.y.toDouble(), sample.z.toDouble()))
            PersonalRespawnPoint(dimensionId(world), pos.x, pos.y, pos.z)
        }
        player.persistentData.put(ANCHOR, pointTag(anchor).apply { put("options", options) })
        return LandingSearch(player, landingSites(player, anchor, permanent = true)).also { searches[player] = it }
    }

    // Both actions use the same budgeted probes. Only settlement can replace an
    // approved natural floor; returning home never selects a new permanent marker.
    private fun landingSites(player: ServerPlayer, anchor: PersonalRespawnPoint, permanent: Boolean): Sequence<PreparedRespawnPoint?> = sequence {
        val world = resolveLevel(player.server, anchor.dim) ?: return@sequence
        val pos = BlockPos(anchor.x, anchor.y, anchor.z)
        if (!loadDestination(world, pos)) return@sequence
        val center = if (permanent) findFirstSolidFeetPos(world, pos) ?: pos else pos
        fun candidate(feet: BlockPos, air: Boolean): PreparedRespawnPoint? {
            if (!world.hasChunkAt(feet) && feet.closerThan(center, 5.0)) loadDestination(world, feet)
            if (!canInspectSite(world, feet)) return null
            if (air) {
                if (!(-1..1).all { world.isEmptyBlock(feet.above(it)) }) return null
            } else if (!hasStableBase(world, feet)) return null
            if (permanent) {
                if (!air && !LandingSafety.markerFloor(world, feet.below())) return null
                if (!canPrepareRespawnSite(world, feet, air)) return null
            } else if (!world.isEmptyBlock(feet) || !world.isEmptyBlock(feet.above()) || overlapsCache(world, feet)) return null
            if (!LandingSafety.clear(world, feet, player)) return null
            val point = PersonalRespawnPoint(anchor.dim, feet.x, feet.y, feet.z)
            return PreparedRespawnPoint(point, false, point != anchor, emptyFloor = air)
        }
        for (feet in BlockPos.withinManhattan(center, 16, 5, 16)) yield(candidate(feet, false))
        if (!permanent) {
            for (y in center.y + 6 until world.maxBuildHeight - 1) yield(candidate(BlockPos(center.x, y, center.z), false))
            if (!player.isSpectator) return@sequence
        }
        for (feet in BlockPos.withinManhattan(center, 16, 6, 16)) yield(candidate(feet, true))
        for (y in center.y + 7 until world.maxBuildHeight - 1) {
            for (feet in BlockPos.withinManhattan(BlockPos(center.x, y, center.z), 4, 0, 4)) yield(candidate(feet, true))
        }
    }

    private fun pointTag(point: PersonalRespawnPoint) = net.minecraft.nbt.CompoundTag().apply {
        putString(RESPAWN_DIM_TAG, point.dim); putInt(RESPAWN_X_TAG, point.x)
        putInt(RESPAWN_Y_TAG, point.y); putInt(RESPAWN_Z_TAG, point.z)
    }

    private fun loadDestination(level: ServerLevel, feet: BlockPos): Boolean {
        if (!level.isInWorldBounds(feet) || !level.worldBorder.isWithinBounds(feet)) return false
        level.getChunkAt(feet)
        return true
    }

    fun commitPreparedRespawnPoint(player: ServerPlayer, approved: PreparedRespawnPoint): PreparedRespawnPoint {
        val level = resolveLevel(player.server, approved.point.dim)
            ?: throw RespawnSiteUnavailable("Approved respawn dimension disappeared before commit")
        val feet = BlockPos(approved.point.x, approved.point.y, approved.point.z)
        if (approved.emptyFloor && !level.isEmptyBlock(feet.below()))
            throw RespawnSiteUnavailable("Emergency support is no longer empty")
        val old = retainedMarker(player.persistentData)?.takeUnless { it == approved.point }
        val retirements = old?.let { MarkerRetirements.get(player.server) }
        val prepared = approved.copy(sitePrepared = prepareRespawnSite(level, feet, repairMissingMarker = approved.emptyFloor))
        saveRespawnPoint(player, prepared.point)
        cancelSearch(player)
        player.persistentData.remove(PREVIOUS_POINT)
        if (old != null) requireNotNull(retirements).enqueue(old)
        return prepared
    }

    fun clearRespawnPoint(player: ServerPlayer) {
        player.persistentData.remove(RESPAWN_DIM_TAG)
        player.persistentData.remove(RESPAWN_X_TAG)
        player.persistentData.remove(RESPAWN_Y_TAG)
        player.persistentData.remove(RESPAWN_Z_TAG)
        updateVanillaSpawn(player, null)
    }

    fun isReselectingSpawn(player: ServerPlayer): Boolean = player.persistentData.getBoolean(RESELECT_SPAWN_TAG)

    fun enterSpectator(player: ServerPlayer): Boolean = changeMode(player, GameType.SPECTATOR)

    private fun changeMode(player: ServerPlayer, mode: GameType): Boolean {
        if (player.gameMode.gameModeForPlayer != mode) {
            try {
                player.setGameMode(mode)
            } catch (failure: Exception) {
                com.mojang.logging.LogUtils.getLogger().warn("Game mode hook failed for {} entering {}", player.uuid, mode, failure)
            }
        }
        return player.gameMode.gameModeForPlayer == mode
    }

    internal fun openScouting(player: ServerPlayer, arrival: Boolean) {
        if (!player.isAlive || !player.isSpectator || player.server.isHardcore || !ClassSelectorScope.isActiveIn(player.server)) return
        cancelSearch(player)
        player.persistentData.remove(RELEASE)
        player.persistentData.remove(LOCK)
        player.persistentData.putUUID(SESSION, UUID.randomUUID())
        syncScouting(player, arrival)
    }

    internal fun syncScouting(player: ServerPlayer, arrival: Boolean = false) {
        val session = scoutSession(player) ?: return
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
            RequestOpenMenuPacket(session, spawnOnly = isReselectingSpawn(player), arrival = arrival))
    }

    internal fun adminReselectionRefusal(player: ServerPlayer): String? = adminReselectionRefusal(
        player.isAlive, OnboardingIntegration.hasCompletedOnboarding(player), RecoveryCustody.watching(player))

    fun beginSpawnReselection(player: ServerPlayer, previousSpawn: PersonalRespawnPoint? = null,
                              canCommit: () -> Boolean = { true }, beforeCommit: (atHome: Boolean) -> Unit = {}): Boolean {
        if (!player.isAlive || player.server.isHardcore || !OnboardingIntegration.hasCompletedOnboarding(player) ||
            !ClassSelectorScope.isActiveIn(player.server) || !canCommit()) return false
        // Death Scout uses the predeath personal spawn; admin reset keeps the original
        // shared-spawn entry. Resolve the destination before clearing the saved spawn.
        val destination = previousSpawn?.let { resolveLevel(player.server, it.dim) }
        // If a dimension disappeared, the shared spawn below is still a scouting origin.
        // Forge can veto a game-mode change. Keep the existing spawn intact in that case.
        val wasSpectator = player.isSpectator
        if (!enterSpectator(player)) return false
        player.setCamera(player)
        // Commit the transition only after reaching the intended origin. Forge
        // can cancel cross-dimension travel without throwing or returning a result.
        val home = previousSpawn?.let { BlockPos(it.x, it.y, it.z) }
        val atHome = if (destination != null && home != null && loadDestination(destination, home)) {
            // Arrive clear of the cache *before* any debit. No unchecked move after custody.
            val entry = if (RecoveryCustody.watching(player)) home.above() else home
            val clear = spectatorEntry(destination, entry)
            clear != null && moveTo(player, destination, clear)
        } else false
        if (!atHome) {
            val arrived = listOf(player.server.overworld(), player.serverLevel()).distinct().any { world ->
                val spawn = clampFeetPos(world, world.sharedSpawnPos.above())
                loadDestination(world, spawn) && moveTo(player, world, spectatorEntry(world, spawn) ?: spawn)
            }
            if (!arrived) {
                if (!wasSpectator) recoverInterruptedWatch(player)
                return false
            }
        }
        if (player.server.playerList.getPlayer(player.uuid) !== player || !player.isAlive || !player.isSpectator || !canCommit()) {
            if (!wasSpectator && player.server.playerList.getPlayer(player.uuid) === player) recoverInterruptedWatch(player)
            return false
        }
        beforeCommit(atHome)
        if ((RecoveryCustody.watching(player) || player.persistentData.contains(RecoveryCustody.REQUESTED)) && DoorBridgeAvailability.available())
            DeathScoutIntegration.finishWatch(player)
        retainedMarker(player.persistentData)?.let { player.persistentData.put(PREVIOUS_POINT, pointTag(it)) }
        clearRespawnPoint(player)
        player.persistentData.putBoolean(RESELECT_SPAWN_TAG, true)
        openScouting(player, arrival = true)
        return true
    }

    private fun spectatorEntry(level: ServerLevel, origin: BlockPos): BlockPos? =
        BlockPos.withinManhattan(origin, 4, 6, 4).firstOrNull {
            canInspectSite(level, it) && level.isEmptyBlock(it) && level.isEmptyBlock(it.above())
        }?.immutable()

    fun completeSpawnReselection(player: ServerPlayer, approved: PreparedRespawnPoint): PreparedRespawnPoint {
        if (!isReselectingSpawn(player)) throw RespawnSiteUnavailable("Player is not selecting a new spawn")
        val committed = commitPreparedRespawnPoint(player, approved)
        player.persistentData.remove(RESELECT_SPAWN_TAG)
        return committed
    }

    fun releasePlayerFromSpectator(player: ServerPlayer): Boolean {
        if (!ClassSelectorScope.isActiveIn(player.server) || !OnboardingIntegration.hasCompletedOnboarding(player) ||
            player.server.isHardcore || player.server.playerList.getPlayer(player.uuid) !== player) return false
        if (!RecoveryCustody.watching(player) && releaseId(player) == null) return false
        if (!player.isSpectator) return player.gameMode.gameModeForPlayer == GameType.SURVIVAL
        val point = searches[player]?.returnTo ?: recoveryOrigin(player)

        // Never release a free-flying player at the camera position if landing is blocked.
        player.setCamera(player)
        if (!teleportPlayerToRespawnPoint(player, point) || player.server.playerList.getPlayer(player.uuid) !== player ||
            (!RecoveryCustody.watching(player) && releaseId(player) == null)) return false
        if (!changeMode(player, GameType.SURVIVAL)) return false
        player.fallDistance = 0f
        player.deltaMovement = net.minecraft.world.phys.Vec3.ZERO
        startRespawnEffects(player)
        return true
    }

    // Only callers retiring an owned watch or rolling back our own spectator entry.
    internal fun recoverInterruptedWatch(player: ServerPlayer) {
        if (!retainInterruptedWatchRelease(player)) return
        retryRelease(player)
    }

    /** Preserve an exit obligation before dropping invalid camera/episode metadata. */
    internal fun retainInterruptedWatchRelease(player: ServerPlayer): Boolean {
        if (!player.isAlive || !player.isSpectator || player.server.isHardcore || isReselectingSpawn(player) ||
            !ClassSelectorScope.isActiveIn(player.server) || !OnboardingIntegration.hasCompletedOnboarding(player)) return false
        if (releaseId(player) == null) player.persistentData.putUUID(RELEASE, UUID.randomUUID())
        return true
    }

    internal fun releaseId(player: ServerPlayer): UUID? = player.persistentData.run {
        if (hasUUID(RELEASE)) getUUID(RELEASE) else null
    }

    internal fun retryRelease(player: ServerPlayer, id: UUID? = null) {
        val pending = releaseId(player) ?: return
        if (id != null && id != pending) return
        if (!player.isAlive || !player.isSpectator || RecoveryCustody.watching(player) || isReselectingSpawn(player)) {
            forgetSearch(player)
            player.persistentData.remove(RELEASE)
            ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
                SelectionNoticePacket("Selection closed.", Status.CLOSED, pending))
            return
        }
        tryRelease(player, pending)
    }

    internal fun releaseAfterSelection(player: ServerPlayer, finalize: () -> Unit = {}): Boolean {
        // Consume the session before invoking external callbacks. Retries only attempt the landing.
        val id = scoutSession(player) ?: UUID.randomUUID()
        player.persistentData.putUUID(RELEASE, id)
        player.persistentData.remove(SESSION)
        player.persistentData.remove(LOCK)
        finalize()
        return tryRelease(player, id)
    }

    internal fun syncRelease(player: ServerPlayer) {
        val id = releaseId(player) ?: return
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SelectionNoticePacket(
            "Waiting for survival mode; retrying automatically. The spawn key retries now.", Status.RELEASING, id))
    }

    private fun tryRelease(player: ServerPlayer, id: UUID): Boolean {
        if (releaseId(player) != id) return false
        val continuing = returning(player)
        if (!releasePlayerFromSpectator(player)) {
            if (!continuing || !returning(player)) syncRelease(player)
            return false
        }
        player.persistentData.remove(RELEASE)
        val message = getRespawnPoint(player)?.let { "Spawn set at ${it.x}, ${it.y}, ${it.z}." } ?: "Returned to survival."
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SelectionNoticePacket(message, Status.CLOSED, id))
        return true
    }

    fun handleRespawn(player: ServerPlayer) {
        if (RecoveryCustody.watching(player)) return
        if (!ClassSelectorScope.isActiveIn(player.server) || !OnboardingIntegration.hasCompletedOnboarding(player)) return
        if (isReselectingSpawn(player)) {
            SpawnSelection.resumeScouting(player)
            return
        }
        val point = getRespawnPoint(player) ?: return
        if (teleportPlayerToRespawnPoint(player, point)) {
            startRespawnEffects(player)
        }
    }

    fun copyRespawnPoint(from: ServerPlayer, to: ServerPlayer) {
        copyRespawnState(from.persistentData, to.persistentData)
        getRespawnPoint(to)?.let { saveRespawnPoint(to, it) }
    }

    internal fun copyRespawnState(from: net.minecraft.nbt.CompoundTag, to: net.minecraft.nbt.CompoundTag) {
        for (key in listOf(PREVIOUS_POINT, RESELECT_SPAWN_TAG, ANCHOR, SESSION, LOCK, RELEASE, RESPAWN_DIM_TAG, RESPAWN_X_TAG, RESPAWN_Y_TAG, RESPAWN_Z_TAG)) {
            from.get(key)?.let { to.put(key, it.copy()) }
        }
    }

    fun refreshVanillaRespawnPosition(player: ServerPlayer): Boolean {
        val point = getRespawnPoint(player) ?: return false
        saveRespawnPoint(player, point)
        return true
    }

    private fun saveRespawnPoint(player: ServerPlayer, point: PersonalRespawnPoint) {
        player.persistentData.putString(RESPAWN_DIM_TAG, point.dim)
        player.persistentData.putInt(RESPAWN_X_TAG, point.x)
        player.persistentData.putInt(RESPAWN_Y_TAG, point.y)
        player.persistentData.putInt(RESPAWN_Z_TAG, point.z)

        updateVanillaSpawn(player, point)
    }

    private fun updateVanillaSpawn(player: ServerPlayer, point: PersonalRespawnPoint?) {
        // The personal marker is authoritative even when a third-party vanilla spawn hook fails.
        val pos = point?.let { BlockPos(it.x, it.y, it.z) }
        val key = point?.let { ResourceKey.create(Registries.DIMENSION, ResourceLocation.tryParse(it.dim) ?: return) }
            ?: net.minecraft.world.level.Level.OVERWORLD
        try {
            player.setRespawnPosition(key, pos, player.yRot, point != null, false)
        } catch (failure: Exception) {
            com.mojang.logging.LogUtils.getLogger().warn("Cannot mirror personal spawn for {}", player.uuid, failure)
        }
    }

    internal fun prepareRespawnPoint(server: MinecraftServer, requestedPoint: PersonalRespawnPoint): PreparedRespawnPoint {
        val level = resolveLevel(server, requestedPoint.dim)
            ?: return PreparedRespawnPoint(requestedPoint, sitePrepared = false, locationAdjusted = false)
        val point = resolveRespawnPoint(level, requestedPoint)
            ?: error("No solid block below the requested respawn site")
        val targetFeetPos = BlockPos(point.x, point.y, point.z)
        val sitePrepared = prepareRespawnSite(level, targetFeetPos)

        return PreparedRespawnPoint(
            point = point,
            sitePrepared = sitePrepared,
            locationAdjusted = point != requestedPoint
        )
    }

    private fun resolveRespawnPoint(level: ServerLevel, requestedPoint: PersonalRespawnPoint): PersonalRespawnPoint? {
        val origin = clampFeetPos(level, BlockPos(requestedPoint.x, requestedPoint.y, requestedPoint.z))
        if (!canInspectSite(level, origin)) return null
        val target = findFirstSolidFeetPos(level, origin) ?: return null
        if (overlapsCache(level, target)) return null
        return PersonalRespawnPoint(dimensionId(level), target.x, target.y, target.z)
    }

    private fun clampFeetPos(level: ServerLevel, pos: BlockPos): BlockPos {
        val clampedY = pos.y.coerceIn(level.minBuildHeight + 1, level.maxBuildHeight - 2)
        return BlockPos(pos.x, clampedY, pos.z)
    }

    private fun hasStableBase(level: ServerLevel, feetPos: BlockPos): Boolean {
        val basePos = feetPos.below()
        return level.isInWorldBounds(basePos) && level.getBlockState(basePos).isFaceSturdy(level, basePos, Direction.UP)
    }

    private fun findFirstSolidFeetPos(level: ServerLevel, origin: BlockPos): BlockPos? =
        LandingSafety.firstSturdyBase(origin, level.minBuildHeight, level.maxBuildHeight) { base ->
            level.isInWorldBounds(base) && level.getBlockState(base).isFaceSturdy(level, base, Direction.UP)
        }?.above()

    private fun overlapsCache(level: ServerLevel, feet: BlockPos): Boolean = LandingSafety.overlapsCache(level, feet)

    private fun canInspectSite(level: ServerLevel, feet: BlockPos): Boolean = LandingSafety.canInspect(level, feet)

    private fun canPrepareRespawnSite(level: ServerLevel, feet: BlockPos, repairMissingMarker: Boolean = false): Boolean =
        LandingSafety.canPrepareMarker(level, feet, repairMissingMarker)

    private fun prepareRespawnSite(level: ServerLevel, feetPos: BlockPos, repairMissingMarker: Boolean = false): Boolean {
        if (!canPrepareRespawnSite(level, feetPos, repairMissingMarker))
            throw RespawnSiteUnavailable("Choose a loaded, clear spawn with safe support.")
        val floor = feetPos.below()
        val edits = linkedMapOf(feetPos to Blocks.AIR.defaultBlockState(), feetPos.above() to Blocks.AIR.defaultBlockState(),
            floor to RespawnMarker.BLOCK.get().defaultBlockState())
            .filter { (pos, state) -> level.getBlockState(pos) != state }
        val original = edits.keys.associateWith(level::getBlockState)
        val applied = mutableListOf<BlockPos>()
        try {
            for ((pos, state) in edits) {
                if (level.getBlockState(pos) != original.getValue(pos))
                    throw RespawnSiteUnavailable("Respawn site changed during preparation")
                applied += pos
                if (!level.setBlockAndUpdate(pos, state) || level.getBlockState(pos) != state)
                    throw RespawnSiteUnavailable("Respawn site write was rejected")
            }
        } catch (failure: Exception) {
            var rollback: IllegalStateException? = null
            for (pos in applied.asReversed()) {
                try {
                    // Restore only our actual write, not another system's intervening change.
                    if (level.getBlockState(pos) == edits.getValue(pos)) {
                        check(level.setBlockAndUpdate(pos, original.getValue(pos)) && level.getBlockState(pos) == original.getValue(pos))
                    }
                } catch (restoreFailure: Exception) {
                    val error = rollback ?: IllegalStateException("Respawn terrain rollback could not complete", failure).also { rollback = it }
                    error.addSuppressed(restoreFailure)
                }
            }
            throw rollback ?: failure
        }
        return applied.isNotEmpty()
    }

    private fun returnSites(player: ServerPlayer, point: PersonalRespawnPoint): Sequence<PreparedRespawnPoint?> = sequence {
        val origins = if (player.isSpectator) recoveryOrigins(player) else listOf(point)
        val assigned = getRespawnPoint(player)
        for (origin in origins) {
            val world = resolveLevel(player.server, origin.dim) ?: continue
            val feet = BlockPos(origin.x, origin.y, origin.z)
            if (!loadDestination(world, feet)) continue
            val home = if (origin == assigned) preferredHome(world, feet) else null
            if (home != null && LandingSafety.clear(world, home, player)) {
                yield(PreparedRespawnPoint(origin.copy(y = home.y), false, home != feet))
                continue
            }
            for (site in landingSites(player, origin, permanent = false)) {
                yield(site)
                if (site != null) break // A vetoed trip should try the next origin, not every block.
            }
        }
    }

    private fun teleportPlayerToRespawnPoint(player: ServerPlayer, point: PersonalRespawnPoint): Boolean {
        // Ordinary native respawns are synchronous. Spectators can safely continue on the next tick.
        val search = if (!player.isSpectator) null else searches[player]?.takeIf { it.returnTo == point }
            ?: LandingSearch(player, returnSites(player, point), point).also { searches[player] = it }
        val sites = search?.nextSites() ?: returnSites(player, point).filterNotNull()
        for (site in sites) {
            val world = resolveLevel(player.server, site.point.dim) ?: continue
            val feet = BlockPos(site.point.x, site.point.y, site.point.z)
            if (!moveTo(player, world, feet)) continue
            // Recheck after teleport hooks. A cancelled trip must not change terrain.
            if (!LandingSafety.clear(world, feet, player)) continue
            if (site.point == getRespawnPoint(player) && preferredHome(world, feet) == feet) {
                try {
                    prepareRespawnSite(world, feet, repairMissingMarker = true)
                } catch (failure: IllegalStateException) {
                    com.mojang.logging.LogUtils.getLogger().warn("Cannot repair personal respawn at {}", feet, failure)
                }
            } else if (site.emptyFloor && world.isEmptyBlock(feet.below())) {
                world.setBlockAndUpdate(feet.below(), Blocks.STONE.defaultBlockState())
            }
            if (!hasStableBase(world, feet) || !LandingSafety.clear(world, feet, player)) continue
            forgetSearch(player)
            return true
        }
        if (search?.pending == false) forgetSearch(player)
        return false
    }

    private fun moveTo(player: ServerPlayer, level: ServerLevel, landing: BlockPos): Boolean {
        val at = net.minecraft.world.phys.Vec3.atBottomCenterOf(landing)
        if (player.serverLevel() === level && player.position().distanceToSqr(at) <= 0.001) return true
        try {
            player.teleportTo(level, at.x, at.y, at.z, player.yRot, player.xRot)
        } catch (failure: Exception) {
            com.mojang.logging.LogUtils.getLogger().warn("Travel hook failed for {} heading to {}", player.uuid, landing, failure)
        }
        return player.serverLevel() === level && player.position().distanceToSqr(at) <= 0.001
    }

    private val effectTokens = java.util.WeakHashMap<ServerPlayer, Any>()

    internal fun invalidateRespawnEffects(player: ServerPlayer) { effectTokens.remove(player) }

    private fun startRespawnEffects(player: ServerPlayer) {
        val level = player.serverLevel()
        val actual = PersonalRespawnPoint(dimensionId(level), player.blockX, player.blockY, player.blockZ)
        val token = Any()
        effectTokens[player] = token
        fun current(server: MinecraftServer): Boolean = effectTokens[player] === token && server.playerList.getPlayer(player.uuid) === player &&
            player.serverLevel() === level && player.isAlive && !player.isSpectator && !RecoveryCustody.watching(player)
        fun schedule(delay: Long, task: (MinecraftServer) -> Unit) = RespawnTaskScheduler.schedule(player.server, delay) { server ->
            if (current(server)) task(server)
        }
        schedule(1) { server ->
            playRespawnSoundForPlayer(server, player, actual, ::schedule)
            spawnRespawnParticlesForPlayer(server, player, actual, ::schedule)
        }
        RESPAWN_PROTECTION_DELAYS_TICKS.forEach { delay -> schedule(delay) { applyRespawnProtection(player) } }
    }

    private fun preferredHome(level: ServerLevel, feetPos: BlockPos): BlockPos? {
        if (!canInspectSite(level, feetPos)) return null
        val base = level.getBlockState(feetPos.below())
        val marker = base.`is`(RespawnMarker.BLOCK.get())
        return if (overlapsCache(level, feetPos)) {
            // Stand above a cache only if there is full headroom; otherwise search nearby.
            if (!marker || !level.getBlockState(feetPos).`is`(RecoveryCache.BLOCK.get()) ||
                !level.isInWorldBounds(feetPos.above(2)) || !level.getBlockState(feetPos.above()).isAir ||
                !level.getBlockState(feetPos.above(2)).isAir) return null
            feetPos.above()
        } else {
            // Preserve the approved legacy/missing-marker repair without treating a later
            // container, valuable block or solid obstruction as disposable terrain.
            val repairable = marker || base.isAir || base.`is`(Blocks.CRYING_OBSIDIAN) || base.`is`(Blocks.STONE)
            feetPos.takeIf { repairable && canPrepareRespawnSite(level, it, repairMissingMarker = true) }
        }
    }

    private fun applyRespawnProtection(player: ServerPlayer) {
        purgeHostileMobs(player)
    }

    private fun purgeHostileMobs(player: ServerPlayer) {
        val level = player.serverLevel()
        val hostiles = level.getEntities(player, player.boundingBox.inflate(RESPAWN_REPEL_RADIUS)) { entity ->
            entity is Enemy && isInsideRespawnPurge(entity.x - player.x, entity.y - player.y, entity.z - player.z)
        }
        hostiles.forEach { hostile ->
            hostile.persistentData.putBoolean(RESPAWN_PURGE_TAG, true)
            hostile.persistentData.putBoolean(RESPAWN_PURGE_TAG_LEGACY, true)
            hostile.discard()
        }
    }

    private fun playRespawnSoundForPlayer(server: MinecraftServer, player: ServerPlayer, point: PersonalRespawnPoint,
                                          schedule: (Long, (MinecraftServer) -> Unit) -> Unit) {
        val x = point.x + 0.5
        val y = point.y + 1.0
        val z = point.z + 0.5
        val name = player.scoreboardName
        val sounds = listOf(
            "playsound minecraft:block.bell.use master $name $x $y $z ${SOUND_VOL * 0.75} $SOUND_PITCH_BELL $SOUND_MINVOL",
            "playsound minecraft:block.end_portal.spawn master $name $x $y $z ${SOUND_VOL * 0.85} $SOUND_PITCH_PORTAL $SOUND_MINVOL",
            "playsound minecraft:entity.warden.ambient master $name $x $y $z ${SOUND_VOL * 0.45} $SOUND_PITCH_WARDEN $SOUND_MINVOL",
            "playsound minecraft:entity.evoker.prepare_summon master $name $x $y $z ${SOUND_VOL * 0.55} $SOUND_PITCH_EVOKER $SOUND_MINVOL"
        )
        // Server scheduling has one-tick (~50 ms) resolution; keep the first sound immediate.
        sounds.forEachIndexed { index, command ->
            if (index == 0) runSilentServerCommand(server, command)
            else schedule(index.toLong()) { scheduledServer ->
                runSilentServerCommand(scheduledServer, command)
            }
        }
    }

    private fun spawnRespawnParticlesForPlayer(server: MinecraftServer, player: ServerPlayer, point: PersonalRespawnPoint,
                                               schedule: (Long, (MinecraftServer) -> Unit) -> Unit) {
        val pulses = (FX_DURATION_TICKS / FX_PULSE_EVERY_TICKS).coerceAtLeast(1)
        emitRespawnParticlesOnce(server, player, point)
        for (index in 1 until pulses) schedule(index * FX_PULSE_EVERY_TICKS) { scheduledServer ->
            emitRespawnParticlesOnce(scheduledServer, player, point)
        }
    }

    private fun emitRespawnParticlesOnce(server: MinecraftServer, player: ServerPlayer, point: PersonalRespawnPoint) {
        val x = point.x + 0.5
        val y = point.y + 1.0
        val z = point.z + 0.5
        val targetName = player.scoreboardName
        val prefix = "execute in ${point.dim} run particle"
        runSilentServerCommand(
            server,
            "$prefix minecraft:sculk_soul $x $y $z $FX_SPREAD $FX_SPREAD $FX_SPREAD 0 $FX_COUNT_SOUL_PER_PULSE force $targetName"
        )
        runSilentServerCommand(
            server,
            "$prefix minecraft:sculk_charge $x $y $z $FX_SPREAD $FX_SPREAD $FX_SPREAD 0 $FX_COUNT_CHARGE_PER_PULSE force $targetName"
        )
        runSilentServerCommand(
            server,
            "$prefix minecraft:sculk_charge_pop $x $y $z $FX_SPREAD $FX_SPREAD $FX_SPREAD 0 $FX_COUNT_POP_PER_PULSE force $targetName"
        )
        runSilentServerCommand(
            server,
            "$prefix minecraft:soul_fire_flame $x $y $z $FX_SPREAD $FX_SPREAD $FX_SPREAD 0 $FX_COUNT_BLUE_PER_PULSE force $targetName"
        )
    }

    private fun runSilentServerCommand(server: MinecraftServer, command: String) {
        val source = server.createCommandSourceStack().withPermission(4).withSuppressedOutput()
        server.commands.performPrefixedCommand(source, command)
    }

    internal fun resolveLevel(server: MinecraftServer, dimensionId: String): ServerLevel? {
        val location = ResourceLocation.tryParse(dimensionId) ?: return null
        val key = ResourceKey.create(Registries.DIMENSION, location)
        return server.getLevel(key)
    }

    private fun dimensionId(level: ServerLevel): String = level.dimension().location().toString()
}
