package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.deathsdoor.DeathSpectator
import com.goodcontent.deathsdoor.RevivalManager
import com.goodcontent.deathsdoor.api.event.InjuryEvent
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.mixin.WatchTeleportAccessor
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket.Action
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import com.mojang.logging.LogUtils
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageTypes
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.GameType
import net.minecraft.world.phys.Vec3
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.entity.living.LivingAttackEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.network.PacketDistributor
import java.util.UUID

/** Repair a snap back to the native respawn, never pull a freely flying watcher back. */
internal fun watchSnappedHome(homeDistanceSquared: Double, impactDistanceSquared: Double): Boolean =
    homeDistanceSquared <= 4.0 && impactDistanceSquared > 16.0

internal fun shouldCorrectWatchSnap(ticket: Int, stillPending: Boolean, expectedTicket: Int,
                                   homeDistanceSquared: Double, impactDistanceSquared: Double): Boolean =
    stillPending && ticket == expectedTicket && homeDistanceSquared <= 0.001 && watchSnappedHome(homeDistanceSquared, impactDistanceSquared)

internal enum class NativeWatchResult { STILL_OLD, COMMITTED, COMMITTED_WITH_FAILURE, UNOWNED }

internal fun classifyNativeWatchRespawn(old: Any, next: Any, registered: Any?, sameConnection: Boolean,
                                        replacementAlive: Boolean, failed: Boolean): NativeWatchResult = when {
    registered !== next || !sameConnection -> NativeWatchResult.UNOWNED
    next === old -> NativeWatchResult.STILL_OLD
    !replacementAlive -> NativeWatchResult.UNOWNED
    failed -> NativeWatchResult.COMMITTED_WITH_FAILURE
    else -> NativeWatchResult.COMMITTED
}

/** Never grant flight based on a packet or saved marker alone. */
internal fun restoreWatchFlight(player: Player) {
    if (!player.isSpectator || !player.isAlive) return
    val abilities = player.abilities
    if (abilities.flying && abilities.mayfly && abilities.invulnerable) return
    GameType.SPECTATOR.updatePlayerAbilities(abilities)
    if (player is ServerPlayer) player.onUpdateAbilities()
}

/** Loaded only with Death's Door; it owns no native death/drop interception. */
object DeathScoutIntegration {
    private val log = LogUtils.getLogger()

    fun register() {
        if (DoorBridgeAvailability.available()) MinecraftForge.EVENT_BUS.register(this)
    }

    @SubscribeEvent
    fun finalDeath(event: InjuryEvent.FinalDeath) {
        val player = event.entity as? ServerPlayer ?: return
        if (!RecoveryCustody.eligible(player) || player.isSpectator ||
            com.goodcontent.deathsdoor.records.LifeRecords.inArena(player)) return
        DeathSpectator.clear(player)
        RecoveryCustody.beginEpisode(player)
        DeathSpectator.capture(player, event.source())
        if (player.connection != null) sendEligibility(player)
    }

    // One saved choice follows the death episode through native replacement. Login
    // and the normal retry tick both publish the result, even after repeated vetoes.
    internal fun reconcile(player: ServerPlayer, retry: Boolean, login: Boolean = false) {
        val tag = player.persistentData
        if (RecoveryCustody.watching(player)) {
            if (!tag.hasUUID(RecoveryCustody.EPISODE) || !player.isAlive || !player.isSpectator || !RecoveryCustody.eligible(player)) {
                recoverInvalidWatch(player)
                return
            }
            ensureFreeCamera(player)
            if (!retry) return
            when (tag.getString(RecoveryCustody.REQUESTED)) {
                Action.RETURN.name -> returnHome(player)
                Action.RELOCATE.name -> beginScout(player)
                else -> if (login || player.server.tickCount % 100 == 0) sendWatch(player)
            }
            return
        }
        if (!tag.hasUUID(RecoveryCustody.EPISODE)) return
        if (!RecoveryCustody.eligible(player)) {
            if (tag.contains(RecoveryCustody.REQUESTED)) {
                tag.remove(RecoveryCustody.REQUESTED)
                val location = tag.getString(RecoveryCustody.LOCATION)
                if (location.isNotBlank()) player.sendSystemMessage(Component.literal("Scout request canceled. Recovery cache: ${location.take(160)}"))
            }
            return
        }
        val choice = tag.getString(RecoveryCustody.REQUESTED)
        if (player.isDeadOrDying && RevivalManager.isFinalized(player)) {
            if (choice.isEmpty()) sendEligibility(player)
            else watch(player, tag.getUUID(RecoveryCustody.EPISODE))
        } else if (player.isAlive && choice == Action.RELOCATE.name && player.gameMode.gameModeForPlayer == GameType.SURVIVAL) {
            // Direct relocation survived native respawn but spectator entry was vetoed.
            // Do not collect items the player might have acquired since then.
            if (PersonalRespawnService.enterSpectator(player)) {
                tag.putBoolean(RecoveryCustody.WATCH, true)
                beginScout(player)
            }
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun protectWatcher(event: LivingAttackEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (player.isSpectator && RecoveryCustody.watching(player) && player.isAlive &&
            !event.source.`is`(DamageTypes.GENERIC_KILL)) event.isCanceled = true
    }

    @SubscribeEvent
    fun clone(event: PlayerEvent.Clone) {
        if (!event.isWasDeath) return
        val old = event.original as? ServerPlayer ?: return
        val next = event.entity as? ServerPlayer ?: return
        if (RecoveryCustody.watching(old) && !old.isSpectator) RecoveryCustody.copyWatchEpisode(old, next)
    }

    private fun beginScout(player: ServerPlayer) {
        val tag = player.persistentData
        if (!tag.hasUUID(RecoveryCustody.EPISODE) || !RecoveryCustody.eligible(player)) return recoverInvalidWatch(player)
        PersonalRespawnService.forgetSearch(player)
        val episode = tag.getUUID(RecoveryCustody.EPISODE)
        val origin = PersonalRespawnService.recoveryOrigin(player)
        val arrived = PersonalRespawnService.beginSpawnReselection(player, origin, canCommit = {
            RecoveryCustody.eligible(player) && RecoveryCustody.watching(player) && tag.hasUUID(RecoveryCustody.EPISODE) &&
                tag.getUUID(RecoveryCustody.EPISODE) == episode && tag.getString(RecoveryCustody.REQUESTED) == Action.RELOCATE.name
        }) { atHome ->
            val custody = if (!atHome) null else runCatching { RecoveryCustody.secureForScout(player) }
                .onFailure { log.warn("Scout custody unavailable for episode $episode", it) }.getOrNull()
            if (custody == null) {
                player.sendSystemMessage(Component.literal("Scouting with remaining equipment. No further items will be moved."))
            }
        }
        if (!arrived) {
            sendWatch(player, error = "Retrying relocation automatically. The spawn key still returns home.")
            return
        }
        val location = tag.getString(RecoveryCustody.LOCATION)
        if (location.isNotEmpty()) player.sendSystemMessage(Component.literal("Public recovery cache: $location"))
        tag.remove(RecoveryCustody.LOCATION)
    }

    private fun sendEligibility(player: ServerPlayer) {
        val tag = player.persistentData
        if (!RevivalManager.isFinalized(player) || !tag.hasUUID(RecoveryCustody.EPISODE)) return
        val episode = tag.getUUID(RecoveryCustody.EPISODE)
        if (tag.getBoolean(RecoveryCustody.READY)) {
            reply(player, episode, "Recovery is already secured. Retry Scout explicitly or use Respawn.")
        } else ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(episode, true, false))
    }

    private fun returnHome(player: ServerPlayer) {
        val continuing = PersonalRespawnService.returning(player)
        if (PersonalRespawnService.releasePlayerFromSpectator(player)) finishWatch(player)
        else if (!continuing || !PersonalRespawnService.returning(player))
            sendWatch(player, error = "Retrying return automatically. Shift + the spawn key still starts scouting.")
    }

    private fun recoverInvalidWatch(player: ServerPlayer) {
        val retained = RecoveryCustody.watching(player) && PersonalRespawnService.retainInterruptedWatchRelease(player)
        finishWatch(player)
        if (retained) PersonalRespawnService.retryRelease(player)
    }

    internal fun finishWatch(player: ServerPlayer) {
        PersonalRespawnService.forgetSearch(player)
        val tag = player.persistentData
        val episode = if (tag.hasUUID(RecoveryCustody.EPISODE)) tag.getUUID(RecoveryCustody.EPISODE) else ScoutStatusPacket.RESET
        tag.remove(RecoveryCustody.REQUESTED)
        DeathSpectator.clear(player)
        tag.remove(RecoveryCustody.EPISODE)
        tag.remove(RecoveryCustody.RECOVERY)
        tag.remove(RecoveryCustody.READY)
        tag.remove(RecoveryCustody.SCOUT_ORIGIN)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(episode, false, false))
    }

    private fun ensureFreeCamera(player: ServerPlayer) {
        if (player.camera !== player) player.setCamera(player)
        restoreWatchFlight(player)
    }

    private fun sendWatch(player: ServerPlayer, impulse: Vec3 = Vec3.ZERO, error: String = "") {
        val tag = player.persistentData
        ensureFreeCamera(player)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(
            tag.getUUID(RecoveryCustody.EPISODE), true, false,
            error, tag.getString(RecoveryCustody.LOCATION), true, impulse))
    }

    private fun watch(old: ServerPlayer, episode: UUID) {
        val connection = old.connection ?: return
        val tag = old.persistentData
        val start = System.nanoTime()
        tag.putBoolean(RecoveryCustody.WATCH, true)
        var failed = false
        try {
            connection.handleClientCommand(ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
        } catch (failure: Exception) {
            failed = true
            log.warn("Native respawn failed for episode $episode", failure)
        } finally {
            tag.remove(RecoveryCustody.WATCH)
        }
        val respawned = System.nanoTime()
        val next = connection.player
        val sameConnection = next.connection === connection && next.uuid == old.uuid && next.server === old.server
        when (classifyNativeWatchRespawn(old, next, old.server.playerList.getPlayer(old.uuid), sameConnection, next.isAlive, failed)) {
            NativeWatchResult.STILL_OLD -> {
                reply(old, episode, "Waiting for respawn. Retrying automatically.")
                return
            }
            NativeWatchResult.COMMITTED_WITH_FAILURE -> {
                recoverInvalidWatch(next)
                next.sendSystemMessage(Component.literal("Death Watch paused after a respawn error; your spawn and recovery data were kept."))
                return
            }
            NativeWatchResult.UNOWNED -> {
                if (connection.connection.isConnected) connection.disconnect(Component.literal("Respawn did not finish safely. Reconnect to recover your spawn."))
                return
            }
            NativeWatchResult.COMMITTED -> Unit
        }
        val home = next.position()
        val homeLevel = next.serverLevel()
        val relocate = tag.getString(RecoveryCustody.REQUESTED) == Action.RELOCATE.name
        if (!RecoveryCustody.watching(next) || !PersonalRespawnService.enterSpectator(next)) {
            if (relocate && RecoveryCustody.watching(next)) {
                next.persistentData.remove(RecoveryCustody.WATCH)
                next.persistentData.remove(RecoveryCustody.SCOUT_ORIGIN)
                next.sendSystemMessage(Component.literal("Waiting for spectator mode. Retrying relocation automatically."))
            } else finishWatch(next)
            PersonalRespawnService.handleRespawn(next)
            return
        }
        if (relocate) {
            beginScout(next)
            return
        }
        next.persistentData.remove(RecoveryCustody.REQUESTED)
        val impulse = runCatching { DeathSpectator.enter(old, next) }
            .onFailure { log.warn("Could not enter death camera for episode $episode", it) }.getOrNull()
        val impactPos = net.minecraft.core.BlockPos(tag.getInt(RecoveryCustody.DEATH_X),
            tag.getInt(RecoveryCustody.DEATH_Y).coerceAtLeast(next.serverLevel().minBuildHeight), tag.getInt(RecoveryCustody.DEATH_Z))
        if (impulse == null || next.serverLevel().dimension().location().toString() != tag.getString(RecoveryCustody.DEATH_DIM) ||
            next.blockPosition() != impactPos) {
            next.persistentData.putString(RecoveryCustody.REQUESTED, Action.RETURN.name)
            returnHome(next)
            return
        }
        // Native respawn first sends the personal spawn. Finish moving the connection and
        // its chunk tracking to the impact before the watch HUD releases the held frame.
        if (next.serverLevel() === homeLevel && next.position().distanceToSqr(home) > 16.0) {
            val impact = next.position()
            val nativeTeleport = connection as WatchTeleportAccessor
            val ticket = nativeTeleport.`scoutYourSpawn$teleportSequence`()
            next.connection.resetPosition()
            homeLevel.chunkSource.move(next)
            RespawnTaskScheduler.schedule(next.server, 1) { server ->
                val current = server.playerList.getPlayer(next.uuid) ?: return@schedule
                if (current !== next || current.serverLevel() !== homeLevel || !current.isAlive ||
                    !current.isSpectator || !RecoveryCustody.watching(current) || current.persistentData.contains(RecoveryCustody.REQUESTED) ||
                    !current.persistentData.hasUUID(RecoveryCustody.EPISODE) ||
                    current.persistentData.getUUID(RecoveryCustody.EPISODE) != episode) return@schedule
                if (current.connection !== connection || !shouldCorrectWatchSnap(nativeTeleport.`scoutYourSpawn$teleportSequence`(),
                        nativeTeleport.`scoutYourSpawn$awaitedPosition`() == impact, ticket,
                        current.position().distanceToSqr(home), current.position().distanceToSqr(impact))) return@schedule
                connection.teleport(impact.x, impact.y, impact.z, current.yRot, current.xRot)
                connection.resetPosition()
            }
        }
        sendWatch(next, impulse)
        val end = System.nanoTime()
        if (end - start >= 100_000_000L) {
            log.warn("Slow death spectator transition: native respawn={}ms, spectator entry={}ms",
                (respawned - start) / 1_000_000L, (end - respawned) / 1_000_000L)
        }
    }

    fun request(player: ServerPlayer, episode: UUID, action: Action = Action.RELOCATE) {
        if (!DoorBridgeAvailability.available()) return
        val tag = player.persistentData
        val watching = RecoveryCustody.watching(player) && player.isSpectator && player.isAlive
        if ((!watching && (!RevivalManager.isFinalized(player) || !player.isDeadOrDying)) ||
            !RecoveryCustody.eligible(player) || !tag.hasUUID(RecoveryCustody.EPISODE) ||
            tag.getUUID(RecoveryCustody.EPISODE) != episode) {
            reply(player, episode, "Scout request expired; normal Respawn remains available.", false)
            return
        }
        if (watching) {
            when (action) {
                Action.WATCH -> sendWatch(player)
                Action.RETURN, Action.RELOCATE -> {
                    tag.putString(RecoveryCustody.REQUESTED, action.name)
                    reconcile(player, retry = true)
                }
                else -> sendWatch(player, error = "Scout from home to choose a new spawn.")
            }
        } else if (action == Action.WATCH && tag.getBoolean(RecoveryCustody.READY)) {
            reply(player, episode, "Recovery is already secured. Retry Scout explicitly or use Respawn.")
        } else if (action == Action.WATCH || action == Action.RELOCATE) {
            // A late automatic WATCH cannot supersede an explicit relocation.
            if (action == Action.RELOCATE || !tag.contains(RecoveryCustody.REQUESTED))
                tag.putString(RecoveryCustody.REQUESTED, action.name)
            watch(player, episode)
        } else reply(player, episode, "Scout from home to choose a new spawn.")
    }

    private fun reply(player: ServerPlayer, episode: UUID, message: String, available: Boolean = true) {
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
            ScoutStatusPacket(episode, available, false, message))
    }
}
