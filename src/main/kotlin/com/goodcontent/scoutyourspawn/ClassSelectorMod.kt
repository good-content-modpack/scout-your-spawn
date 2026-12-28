package com.goodcontent.scoutyourspawn

import com.goodcontent.scoutyourspawn.kit.KitApplicator
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnEvents
import com.goodcontent.scoutyourspawn.integration.OnboardingVisibilitySync
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.SyncClassesPacket
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.RespawnMarker
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.OnDatapackSyncEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent
import net.minecraftforge.event.server.ServerAboutToStartEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.network.PacketDistributor

@Mod(ClassSelectorMod.MOD_ID)
class ClassSelectorMod {
    init {
        RespawnMarker.register(FMLJavaModLoadingContext.get().modEventBus)
        com.goodcontent.scoutyourspawn.respawn.RecoveryCache.register(FMLJavaModLoadingContext.get().modEventBus)
        if (com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability.available())
            com.goodcontent.scoutyourspawn.respawn.DeathScoutIntegration.register()
        ClassSelectorNetwork.register()
    }

    companion object {
        const val MOD_ID = "scout_your_spawn"
    }
}

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID)
object ServerEvents {
    @JvmStatic
    @SubscribeEvent
    fun onServerAboutToStart(event: ServerAboutToStartEvent) {
        // Fail fast during initial startup if active selection config syntax is invalid.
        SelectionDataRepository.load(event.server)
    }

    @JvmStatic
    @SubscribeEvent
    fun onDatapackSync(event: OnDatapackSyncEvent) {
        // Joining a player is not a global config reload. Every recipient sees the
        // same server snapshot until an explicit datapack or admin reload publishes it.
        val selectionData = if (event.player == null) {
            try {
                SelectionDataRepository.load(event.playerList.server)
            } catch (failure: Exception) {
                com.mojang.logging.LogUtils.getLogger().warn("Selection reload rejected; keeping the previous catalog", failure)
                SelectionDataRepository.getOrLoad()
            }
        } else SelectionDataRepository.getOrLoad()
        val activeInWorld = ClassSelectorScope.isActiveIn(event.playerList.server)
        val packet = SyncClassesPacket.fromSelectionData(activeInWorld, selectionData)

        if (event.player != null) {
            ClassSelectorNetwork.CHANNEL.send(
                PacketDistributor.PLAYER.with { event.player }, packet
            )
            return
        }

        event.playerList.players.forEach { online ->
            ClassSelectorNetwork.CHANNEL.send(
                PacketDistributor.PLAYER.with { online }, packet
            )
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onPlayerJoin(event: PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        val selectionData = SelectionDataRepository.getOrLoad()
        val activeInWorld = ClassSelectorScope.isActiveIn(player.server)
        ClassSelectorNetwork.CHANNEL.send(
            PacketDistributor.PLAYER.with { player },
            SyncClassesPacket.fromSelectionData(activeInWorld, selectionData)
        )
        OnboardingVisibilitySync.sync(player.server)

        if (activeInWorld) PersonalRespawnEvents.reconcile(player, login = true)
    }

    @JvmStatic
    @SubscribeEvent
    fun onClone(event: PlayerEvent.Clone) {
        val original = event.original as? ServerPlayer ?: return
        val cloned = event.entity as? ServerPlayer ?: return
        val selected = original.persistentData.getString(KitApplicator.SELECTED_CLASS_TAG)
        if (selected.isNotBlank()) {
            cloned.persistentData.putString(KitApplicator.SELECTED_CLASS_TAG, selected)
        }
        PersonalRespawnService.forgetSearch(original)
        PersonalRespawnService.copyRespawnPoint(original, cloned)
        OnboardingIntegration.copyPersistentState(original, cloned)
    }

    @JvmStatic
    @SubscribeEvent
    fun onPlayerLogout(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer ?: return
        PersonalRespawnService.forgetSearch(player)
        PersonalRespawnService.invalidateRespawnEffects(player)
        OnboardingVisibilitySync.sync(player.server)
    }
}
