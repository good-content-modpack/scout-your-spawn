package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.PlaytestDiagnostics
import com.goodcontent.scoutyourspawn.diagnostics.FeatureTelemetry
import com.goodcontent.scoutyourspawn.diagnostics.PlaytestLog
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.OnboardingVisibilitySync
import com.goodcontent.scoutyourspawn.kit.KitApplicator
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.SelectionNoticePacket
import com.goodcontent.scoutyourspawn.network.SelectionNoticePacket.Status
import com.goodcontent.scoutyourspawn.network.SyncClassesPacket
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService as Respawns
import com.mojang.logging.LogUtils
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.network.PacketDistributor
import java.util.UUID

/** One player confirmation. Only the terrain cursor advances while a landing is pending. */
internal data class SpawnSelection(
    val session: UUID, val hint: PersonalRespawnPoint, val mode: String = SelectionMode.NONE.wireName,
    val classId: String = "", val purchases: List<EmbarkPurchase> = emptyList()
) {
    private fun notice(player: ServerPlayer, message: String, status: Status = Status.SELECTING) =
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SelectionNoticePacket(message, status, session))

    private fun context(player: ServerPlayer) = PlaytestLog.Context(
        "server", player.serverLevel().dimension().location().toString(), player.serverLevel().gameTime, player.uuid.toString(), "")

    private fun active(player: ServerPlayer) = player.isAlive && ClassSelectorScope.isActiveIn(player.server) &&
        player.server.playerList.getPlayer(player.uuid) === player

    fun submit(player: ServerPlayer) = submit(player, resuming = false)

    private fun submit(player: ServerPlayer, resuming: Boolean) {
        if (!active(player)) return
        if (Respawns.scoutSession(player) != session) {
            when {
                Respawns.scoutSession(player) != null -> Respawns.syncScouting(player)
                Respawns.releaseId(player) != null -> Respawns.syncRelease(player)
                else -> notice(player, "Selection closed.", Status.CLOSED)
            }
            return
        }
        fun invalid(message: String, reason: String) {
            if (resuming) Respawns.cancelSearch(player)
            val log = PlaytestDiagnostics.LOG
            if (log.enabled("selection")) log.debug("selection", "onboarding.finalize", context(player), "rejected", reason, null)
            notice(player, message)
        }
        if (!player.isSpectator || ResourceLocation.tryParse(hint.dim) == null)
            return invalid("Select a site while scouting.", "invalid_site")
        val relocating = Respawns.isReselectingSpawn(player)
        if (relocating != OnboardingIntegration.hasCompletedOnboarding(player))
            return invalid("Your starting selection has changed.", "selection_changed")
        if (relocating) {
            settle(player, resuming, relocating) { spawn -> OnboardingIntegration.recordStartingSite(player, spawn) }
            return
        }

        val data = SelectionDataRepository.getOrLoad()
        if (mode != data.mode.wireName) {
            ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SyncClassesPacket.fromSelectionData(true, data))
            return invalid("Starting selection mode changed. Open the menu and try again.", "selection_mode_changed")
        }
        val kit = if (data.mode == SelectionMode.CLASS) data.kits.firstOrNull { it.id == classId }
            ?: return invalid("Invalid class selection.", "invalid_class") else null
        val items = if (data.mode == SelectionMode.EMBARK_POINTS) {
            runCatching { EmbarkPurchaseService.validate(data.embarkSettings, purchases).selectedItems }.getOrElse {
                return invalid(it.message ?: "Invalid embark purchases.", "invalid_purchases")
            }
        } else kit?.items.orEmpty()
        val replace = data.mode != SelectionMode.NONE
        val selectionId = kit?.id ?: if (replace) EmbarkPurchaseService.SELECTION_ID else "spawn_only"
        val grants = try {
            KitApplicator.prepare(player, items, data.starterSchematicannon, replace)
        } catch (invalid: IllegalArgumentException) {
            return invalid(invalid.message ?: "Starting supplies are unavailable.", "invalid_grants")
        }
        settle(player, resuming, relocating) { spawn ->
            KitApplicator.applyPrepared(player, grants, selectionId.takeIf { replace })
            OnboardingIntegration.finalizeOnboarding(player, selectionId, spawn)
        }
    }

    private fun settle(player: ServerPlayer, resuming: Boolean, relocating: Boolean, finalize: (String) -> Unit) {
        // Only a validated new choice supersedes an accepted site. A reconnect must not
        // reinterpret the saved anchor against the player's later camera position.
        if (!resuming) Respawns.cancelSearch(player)
        val search = Respawns.startSearch(player, hint, options())
        fun advance() {
            if (!search.current || !active(player) || !player.isSpectator || Respawns.scoutSession(player) != session ||
                Respawns.isReselectingSpawn(player) != relocating || OnboardingIntegration.hasCompletedOnboarding(player) != relocating) return
            val committed = try {
                search.nextSites().firstNotNullOfOrNull { site ->
                    try {
                        if (relocating) Respawns.completeSpawnReselection(player, site)
                        else Respawns.commitPreparedRespawnPoint(player, site)
                    } catch (_: RespawnSiteUnavailable) { null }
                }
            } catch (failure: Exception) {
                LogUtils.getLogger().error("Starting site commit failed for {}", player.uuid, failure)
                search.restart()
                null
            }
            if (committed == null) {
                if (!search.pending) notice(player, "Waiting for a safe landing. Retrying automatically, or confirm another site.")
                RespawnTaskScheduler.schedule(player.server, if (search.pending) 1 else 200) { advance() }
                return
            }
            val released = Respawns.releaseAfterSelection(player) { finalize(OnboardingIntegration.buildSpawnId(committed.point)) }
            val log = PlaytestDiagnostics.LOG
            if (log.enabled("selection")) FeatureTelemetry.finalized(log, context(player), released, relocating)
            OnboardingVisibilitySync.sync(player.server)
        }
        advance()
        if (search.current && search.pending) notice(player, "Finding a safe landing nearby. Confirm again to change sites.")
    }

    // Persist choices, not item stacks. Revalidate once on reconnect against the current catalog.
    private fun options() = CompoundTag().apply {
        putString("mode", mode)
        putString("class", classId)
        put("purchases", ListTag().apply {
            for (item in purchases) add(CompoundTag().apply { putString("id", item.itemId); putInt("count", item.quantity) })
        })
    }

    companion object {
        fun resumeScouting(player: ServerPlayer, login: Boolean = true) {
            if (!player.isAlive || player.server.isHardcore || !ClassSelectorScope.isActiveIn(player.server) ||
                player.server.playerList.getPlayer(player.uuid) !== player || RecoveryCustody.watching(player)) return
            if (Respawns.releaseId(player) != null) {
                Respawns.retryRelease(player)
                return
            }
            val reselection = Respawns.isReselectingSpawn(player)
            if (!reselection && OnboardingIntegration.hasCompletedOnboarding(player)) return
            val id = Respawns.scoutSession(player)
            // Existing spectator status is not ours unless an authorized session or
            // an explicitly persisted reselection belongs to this player.
            if (player.isSpectator && id == null && !reselection) return
            val arriving = !player.isSpectator
            if (!Respawns.enterSpectator(player) || player.server.playerList.getPlayer(player.uuid) !== player) {
                player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "Scout Your Spawn could not enter spectator mode. No starter items or spawn were changed. Ask an operator to retry with /scout_your_spawn open after resolving the game-mode restriction."))
                return
            }
            val anchor = Respawns.acceptedSite(player)
            if (id == null) return Respawns.openScouting(player, arriving)
            Respawns.syncScouting(player, arriving)
            if (anchor == null || !login) return
            val options = Respawns.acceptedOptions(player)
            val purchases = options.getList("purchases", Tag.TAG_COMPOUND.toInt()).map {
                it as CompoundTag
                EmbarkPurchase(it.getString("id"), it.getInt("count"))
            }
            SpawnSelection(id, anchor, options.getString("mode"), options.getString("class"), purchases).submit(player, resuming = true)
        }
    }
}
