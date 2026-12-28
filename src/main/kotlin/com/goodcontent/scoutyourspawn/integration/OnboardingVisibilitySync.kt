package com.goodcontent.scoutyourspawn.integration

import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.SyncOnboardingPlayersPacket
import com.goodcontent.scoutyourspawn.network.SyncScoutTargetsPacket
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.Level
import net.minecraftforge.network.PacketDistributor

object OnboardingVisibilitySync {
    fun sync(server: MinecraftServer) {
        if (!ClassSelectorScope.isActiveIn(server)) return
        val onboarding = server.playerList.players
            .filterNot(OnboardingIntegration::hasCompletedOnboarding)
            .mapTo(linkedSetOf()) { it.uuid }
        val players = server.playerList.players
        val byDimension = players.groupBy { it.level().dimension() }
        val targetSnapshots = mutableMapOf<ResourceKey<Level>, List<SyncScoutTargetsPacket.Target>>()
        val visibleRoster = onboarding.take(SyncOnboardingPlayersPacket.MAX_PLAYERS).toSet()
        val rosterWithoutLast = visibleRoster.take(SyncOnboardingPlayersPacket.MAX_PLAYERS - 1).toSet()
        players.forEach { player ->
            // Visibility is a bounded hint for unusually large servers. Always include
            // the recipient in their own onboarding set, even beyond the shared cap.
            val visible = when (player.uuid) {
                !in onboarding -> emptySet()
                in visibleRoster -> visibleRoster
                else -> rosterWithoutLast + player.uuid
            }
            ClassSelectorNetwork.CHANNEL.send(
                PacketDistributor.PLAYER.with { player },
                SyncOnboardingPlayersPacket(visible)
            )
            if (player.isSpectator) {
                val dimension = player.level().dimension()
                val id = dimension.location().toString()
                if (id.length > SyncScoutTargetsPacket.MAX_DIMENSION_CHARS) return@forEach
                val shared = targetSnapshots.getOrPut(dimension) {
                    byDimension[dimension].orEmpty().asSequence()
                        .filter { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
                        .take(SyncScoutTargetsPacket.MAX_TARGETS + 1) // one spare for a spectator in the roster
                        .map { SyncScoutTargetsPacket.Target(it.uuid, it.displayName.string.take(64), it.x, it.y, it.z) }
                        .toList()
                }
                val others = shared.asSequence().filter { it.id != player.uuid }.take(SyncScoutTargetsPacket.MAX_TARGETS).toList()
                ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SyncScoutTargetsPacket(id, others))
            }
        }
    }
}
