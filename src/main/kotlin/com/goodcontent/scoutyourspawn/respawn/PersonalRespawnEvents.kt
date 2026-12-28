package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.OnboardingVisibilitySync
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.SyncClassesPacket
import com.goodcontent.scoutyourspawn.network.SelectionNoticePacket
import com.mojang.brigadier.Command
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.nbt.NbtIo
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.living.LivingDeathEvent
import net.minecraftforge.event.entity.player.EntityItemPickupEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.entity.player.PlayerSetSpawnEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.event.server.ServerStoppingEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.network.PacketDistributor

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID)
object PersonalRespawnEvents {
    @JvmStatic
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    fun onSpectatorPickup(event: EntityItemPickupEvent) {
        // Forge 1.20.1 ItemEntity.playerTouch calls onItemPickup before Inventory.add,
        // without a spectator check; Result.ALLOW even bypasses inventory insertion.
        // Cancel at the last priority so another pickup handler cannot authorize it first.
        if (!event.entity.level().isClientSide && event.entity.isSpectator) event.isCanceled = true
    }

    @JvmStatic
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun onLivingDeath(event: LivingDeathEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (!ClassSelectorScope.isActiveIn(player.server)) return
        if (!OnboardingIntegration.hasCompletedOnboarding(player) || !PersonalRespawnService.hasRespawnPoint(player)) return

        PersonalRespawnService.refreshVanillaRespawnPosition(player)
    }

    @JvmStatic
    @SubscribeEvent(priority = EventPriority.LOWEST)
    fun cancelEffectsOnDeath(event: LivingDeathEvent) {
        (event.entity as? ServerPlayer)?.let(PersonalRespawnService::invalidateRespawnEffects)
    }

    @JvmStatic
    @SubscribeEvent
    fun cancelEffectsOnDimensionChange(event: PlayerEvent.PlayerChangedDimensionEvent) {
        (event.entity as? ServerPlayer)?.let(PersonalRespawnService::invalidateRespawnEffects)
    }

    @JvmStatic
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun onPlayerSetSpawn(event: PlayerSetSpawnEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (!ClassSelectorScope.isActiveIn(player.server)) return
        if (!OnboardingIntegration.hasCompletedOnboarding(player)) return
        if (!PersonalRespawnService.hasRespawnPoint(player)) return

        // Bed and respawn-anchor style updates are non-forced; keep the class-locked respawn authoritative.
        if (!event.isForced && event.newSpawn != null) {
            event.isCanceled = true
        }
    }

    @JvmStatic
    @SubscribeEvent(priority = EventPriority.LOWEST)
    fun onPlayerRespawn(event: PlayerEvent.PlayerRespawnEvent) {
        val player = event.entity as? ServerPlayer ?: return
        PersonalRespawnService.handleRespawn(player)
    }

    // Login and ticks use the same ownership order. Spectator mode alone never
    // implies a death episode or a pending survival release.
    internal fun reconcile(player: ServerPlayer, login: Boolean = false, retry: Boolean = true) {
        val watching = RecoveryCustody.watching(player)
        when {
            watching && !DoorBridgeAvailability.available() -> {
                val retained = PersonalRespawnService.retainInterruptedWatchRelease(player)
                player.persistentData.remove(RecoveryCustody.WATCH)
                if (retained) PersonalRespawnService.retryRelease(player)
            }
            watching -> DeathScoutIntegration.reconcile(player, retry, login)
            login && (PersonalRespawnService.isReselectingSpawn(player) || !OnboardingIntegration.hasCompletedOnboarding(player)) ->
                SpawnSelection.resumeScouting(player)
            !retry -> return
            PersonalRespawnService.releaseId(player) != null -> PersonalRespawnService.retryRelease(player)
            player.persistentData.hasUUID(RecoveryCustody.EPISODE) && DoorBridgeAvailability.available() ->
                DeathScoutIntegration.reconcile(player, retry, login)
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        RespawnTaskScheduler.tick(event.server)
        if (event.server.tickCount % 3 == 0) PersonalRespawnService.showActiveMarkers(event.server)
        val retry = event.server.tickCount % 20 == 0
        val players = event.server.playerList.players
        // A native respawn can replace a player during this pass.
        for (player in if (retry) players.toList() else players) {
            val advance = retry || PersonalRespawnService.returning(player)
            if (advance || RecoveryCustody.watching(player)) reconcile(player, retry = advance)
        }
        if (retry) {
            OnboardingVisibilitySync.sync(event.server)
            RecoveryRecordData.get(event.server).retireEmpty(event.server)
            MarkerRetirements.get(event.server).process(event.server)
        }
    }

    @JvmStatic
    @SubscribeEvent(priority = EventPriority.LOWEST)
    fun onRecoveryOwnerSaved(event: PlayerEvent.SaveToFile) {
        val player = event.entity as? ServerPlayer ?: return
        val server = player.server
        if (!server.isSameThread) return
        val path = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).toAbsolutePath().normalize()
        if (event.playerDirectory.toPath().toAbsolutePath().normalize() != path || event.playerUUID != player.stringUUID) return
        val data = RecoveryRecordData.get(server)
        val live = player.persistentData
        if (!data.mayAcknowledge(player.uuid, live)) return
        try {
            val saved = NbtIo.readCompressed(path.resolve("${player.stringUUID}.dat").toFile())
            data.acknowledgeSavedPlayer(player.uuid, live, saved)
        } catch (e: Exception) {
            com.mojang.logging.LogUtils.getLogger().debug("Retaining recovery receipts for unreadable player save {}", player.uuid, e)
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onMarkerOwnerLogin(event: PlayerEvent.PlayerLoggedInEvent) {
        (event.entity as? ServerPlayer)?.let { MarkerRetirements.get(it.server).invalidateOwnershipScan() }
    }

    @JvmStatic
    @SubscribeEvent
    fun onMarkerOwnerLogout(event: PlayerEvent.PlayerLoggedOutEvent) {
        (event.entity as? ServerPlayer)?.let { MarkerRetirements.get(it.server).invalidateOwnershipScan() }
    }

    @JvmStatic
    @SubscribeEvent
    fun onMarkerScanServerStopping(event: ServerStoppingEvent) {
        MarkerRetirements.get(event.server).invalidateOwnershipScan()
    }

    @JvmStatic
    @SubscribeEvent
    fun onServerStopped(event: ServerStoppedEvent) {
        RespawnTaskScheduler.clear(event.server)
    }

    @JvmStatic
    @SubscribeEvent
    fun onRegisterCommands(event: RegisterCommandsEvent) {
        event.dispatcher.register(
            SpawnAdminCommands.root()
                .then(
                    Commands.literal("open")
                        .then(
                            Commands.argument("targets", EntityArgument.players())
                                .executes { ctx ->
                                    val targets = EntityArgument.getPlayers(ctx, "targets")
                                    val data = SelectionDataRepository.getOrLoad()
                                    targets.forEach { player ->
                                        ClassSelectorNetwork.CHANNEL.send(
                                            PacketDistributor.PLAYER.with { player },
                                            SyncClassesPacket.fromSelectionData(ClassSelectorScope.isActiveIn(player.server), data)
                                        )
                                        SpawnSelection.resumeScouting(player, login = false)
                                    }
                                    Command.SINGLE_SUCCESS
                                }
                        )
                )
                .then(
                    Commands.literal("resetrespawn")
                        .then(
                            Commands.argument("targets", EntityArgument.players())
                                .executes { ctx ->
                                    val targets = EntityArgument.getPlayers(ctx, "targets")
                                    var started = 0
                                    targets.forEach { player ->
                                        val refusal = PersonalRespawnService.adminReselectionRefusal(player)
                                        if (refusal != null || !PersonalRespawnService.beginSpawnReselection(player)) {
                                            ctx.source.sendFailure(Component.literal("${player.scoreboardName}: ${refusal ?: "Could not start scouting; spawn unchanged."}"))
                                            return@forEach
                                        }
                                        started++
                                        ClassSelectorNetwork.CHANNEL.send(
                                            PacketDistributor.PLAYER.with { player },
                                            SelectionNoticePacket("Scout in spectator, then hold Shift and press the \"Open Scout Your Spawn\" key to set your new spawn.")
                                        )
                                    }
                                    ctx.source.sendSuccess({ Component.literal("Started spawn reselection for $started player(s).") }, false)
                                    started
                                }
                        )
                )
        )
    }
}
