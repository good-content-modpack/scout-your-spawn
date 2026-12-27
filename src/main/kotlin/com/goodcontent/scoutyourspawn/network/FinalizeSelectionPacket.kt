package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.OnboardingVisibilitySync
import com.goodcontent.scoutyourspawn.kit.KitApplicator
import com.goodcontent.scoutyourspawn.network.FinalizeSelectionPacket.Companion.MAX_DIMENSION_ID_LENGTH
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnPoint
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.PreparedRespawnPoint
import com.goodcontent.scoutyourspawn.respawn.RespawnSiteUnavailable
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.network.NetworkEvent
import net.minecraftforge.network.PacketDistributor
import java.util.function.Supplier

class FinalizeSelectionPacket(
    private val selectionMode: String,
    private val classId: String,
    private val embarkPurchases: List<EmbarkPurchase>,
    private val dimensionId: String,
    private val x: Int,
    private val y: Int,
    private val z: Int
) {
    companion object {
        const val MAX_DIMENSION_ID_LENGTH: Int = 128
        private const val MAX_SELECTION_ID_LENGTH: Int = EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH
        private const val MAX_PURCHASES: Int = EmbarkPurchaseService.MAX_PURCHASE_ENTRIES

        private fun reject(player: ServerPlayer, message: String, reason: String, retrySelection: Boolean = true) {
            outcome(player, "rejected", reason)
            ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, SelectionNoticePacket(message, retrySelection))
        }

        private fun commitSite(player: ServerPlayer, reason: String, commit: () -> PreparedRespawnPoint): PreparedRespawnPoint? = try {
            commit()
        } catch (_: RespawnSiteUnavailable) {
            reject(player, "The selected spawn is no longer safe. Choose another site.", reason)
            null
        } catch (failure: Exception) {
            com.mojang.logging.LogUtils.getLogger().error("Starting site commit failed for {} ({})", player.uuid, reason, failure)
            reject(player, "Your spawn could not be saved. Contact an operator before retrying.", "site_commit_error", retrySelection = false)
            null
        }

        private fun context(player: ServerPlayer) = com.goodcontent.scoutyourspawn.diagnostics.PlaytestLog.Context(
            "server", player.serverLevel().dimension().location().toString(), player.serverLevel().gameTime, player.uuid.toString(), "")

        private fun outcome(player: ServerPlayer, result: String, reason: String) {
            val log = com.goodcontent.scoutyourspawn.PlaytestDiagnostics.LOG
            if (log.enabled("selection")) log.debug("selection", "onboarding.finalize", context(player), result, reason, null)
        }

        fun spawnOnly(dimensionId: String, x: Int, y: Int, z: Int): FinalizeSelectionPacket =
            FinalizeSelectionPacket(
                selectionMode = SelectionMode.NONE.wireName,
                classId = "",
                embarkPurchases = emptyList(),
                dimensionId = dimensionId,
                x = x,
                y = y,
                z = z
            )

        fun classSelection(classId: String, dimensionId: String, x: Int, y: Int, z: Int): FinalizeSelectionPacket =
            FinalizeSelectionPacket(
                selectionMode = SelectionMode.CLASS.wireName,
                classId = classId,
                embarkPurchases = emptyList(),
                dimensionId = dimensionId,
                x = x,
                y = y,
                z = z
            )

        fun embarkSelection(
            purchases: List<EmbarkPurchase>,
            dimensionId: String,
            x: Int,
            y: Int,
            z: Int
        ): FinalizeSelectionPacket =
            FinalizeSelectionPacket(
                selectionMode = SelectionMode.EMBARK_POINTS.wireName,
                classId = EmbarkPurchaseService.SELECTION_ID,
                embarkPurchases = purchases,
                dimensionId = dimensionId,
                x = x,
                y = y,
                z = z
            )

        fun encode(packet: FinalizeSelectionPacket, buf: FriendlyByteBuf) {
            buf.writeUtf(packet.selectionMode)
            buf.writeUtf(packet.classId)
            buf.writeVarInt(packet.embarkPurchases.size)
            packet.embarkPurchases.forEach { purchase ->
                buf.writeUtf(purchase.itemId)
                buf.writeVarInt(purchase.quantity)
            }
            buf.writeUtf(packet.dimensionId)
            buf.writeInt(packet.x)
            buf.writeInt(packet.y)
            buf.writeInt(packet.z)
        }

        fun decode(buf: FriendlyByteBuf): FinalizeSelectionPacket {
            val selectionMode = buf.readUtf(64)
            val classId = buf.readUtf(MAX_SELECTION_ID_LENGTH)
            val purchaseCount = buf.readVarInt()
            require(purchaseCount in 0..MAX_PURCHASES) { "Invalid embark purchase count $purchaseCount" }
            val purchases = List(purchaseCount) {
                EmbarkPurchase(
                    itemId = buf.readUtf(MAX_SELECTION_ID_LENGTH),
                    quantity = buf.readVarInt()
                )
            }

            return FinalizeSelectionPacket(
                selectionMode = selectionMode,
                classId = classId,
                embarkPurchases = purchases,
                dimensionId = buf.readUtf(MAX_DIMENSION_ID_LENGTH),
                x = buf.readInt(),
                y = buf.readInt(),
                z = buf.readInt()
            )
        }

        fun handle(packet: FinalizeSelectionPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                val player = ctx.sender ?: return@enqueueWork
                if (!ClassSelectorScope.isActiveIn(player.server)) {
                    outcome(player, "rejected", "inactive_scope")
                    return@enqueueWork
                }
                if (PersonalRespawnService.isReselectingSpawn(player)) {
                    if (!OnboardingIntegration.hasCompletedOnboarding(player) || !player.isSpectator ||
                        ResourceLocation.tryParse(packet.dimensionId) == null
                    ) {
                        reject(player, "Spawn reselection is not available right now.", "reselection_unavailable")
                        return@enqueueWork
                    }
                    val approved = PersonalRespawnService.validateOnboardingRespawnPoint(
                        player, PersonalRespawnPoint(packet.dimensionId, packet.x, packet.y, packet.z)
                    ) ?: run {
                        reject(player, "Choose a solid block directly below your current position.", "reselection_invalid_site")
                        return@enqueueWork
                    }
                    val committed = commitSite(player, "reselection_commit_rejected") {
                        PersonalRespawnService.completeSpawnReselection(player, approved)
                    } ?: return@enqueueWork
                    OnboardingIntegration.recordStartingSite(player, OnboardingIntegration.buildSpawnId(committed.point))
                    val released = PersonalRespawnService.releasePlayerFromSpectator(player)
                    val log = com.goodcontent.scoutyourspawn.PlaytestDiagnostics.LOG
                    if (log.enabled("selection")) com.goodcontent.scoutyourspawn.diagnostics.FeatureTelemetry.finalized(log, context(player), released, true)
                    OnboardingVisibilitySync.sync(player.server)
                    return@enqueueWork
                }
                if (OnboardingIntegration.hasCompletedOnboarding(player)) {
                    outcome(player, "rejected", "already_completed")
                    return@enqueueWork
                }
                if (!player.isSpectator || player.camera !== player) {
                    reject(player, "Start scouting before confirming a starting selection.", "not_scouting")
                    return@enqueueWork
                }

                val selectionData = SelectionDataRepository.getOrLoad()
                val requestedMode = runCatching { SelectionMode.parse(packet.selectionMode) }.getOrNull()
                if (requestedMode == null || requestedMode != selectionData.mode) {
                    ClassSelectorNetwork.CHANNEL.send(
                        PacketDistributor.PLAYER.with { player },
                        SyncClassesPacket.fromSelectionData(true, selectionData)
                    )
                    reject(player, "Starting selection mode changed. Open the menu and try again.", "selection_mode_changed")
                    return@enqueueWork
                }

                val kit = when (selectionData.mode) {
                    SelectionMode.CLASS -> selectionData.kits.firstOrNull { it.id == packet.classId } ?: run {
                        reject(player, "Invalid class selection.", "invalid_class")
                        return@enqueueWork
                    }
                    else -> null
                }
                val purchases = when (selectionData.mode) {
                    SelectionMode.EMBARK_POINTS -> runCatching {
                        EmbarkPurchaseService.validate(selectionData.embarkSettings, packet.embarkPurchases)
                    }.getOrElse { error ->
                        reject(player, error.message ?: "Invalid embark purchases.", "invalid_purchases")
                        return@enqueueWork
                    }
                    else -> null
                }
                if (ResourceLocation.tryParse(packet.dimensionId) == null) {
                    reject(player, "Invalid respawn dimension.", "invalid_dimension")
                    return@enqueueWork
                }
                val approvedPoint = PersonalRespawnService.validateOnboardingRespawnPoint(
                    player, PersonalRespawnPoint(packet.dimensionId, packet.x, packet.y, packet.z)
                ) ?: run {
                    reject(player, "Choose a valid respawn site at your current position.", "invalid_site")
                    return@enqueueWork
                }
                val selectionId = when (selectionData.mode) {
                    SelectionMode.NONE -> "spawn_only"
                    SelectionMode.CLASS -> requireNotNull(kit).id
                    SelectionMode.EMBARK_POINTS -> EmbarkPurchaseService.SELECTION_ID
                    SelectionMode.PROGRESSION -> error("Progression mode must resolve before selection finalization")
                }
                val replaceInventory = selectionData.mode != SelectionMode.NONE
                val grants = try {
                    KitApplicator.prepare(player, kit?.items ?: purchases?.selectedItems.orEmpty(),
                        includeSchematicannon = selectionData.starterSchematicannon, replaceVanillaInventory = replaceInventory)
                } catch (invalid: IllegalArgumentException) {
                    reject(player, invalid.message ?: "Starting supplies are unavailable.", "invalid_grants")
                    return@enqueueWork
                }
                val preparedPoint = commitSite(player, "site_commit_rejected") {
                    PersonalRespawnService.commitPreparedRespawnPoint(player, approvedPoint)
                } ?: return@enqueueWork
                KitApplicator.applyPrepared(player, grants, selectionId.takeIf { replaceInventory })
                OnboardingIntegration.finalizeOnboarding(player, selectionId, OnboardingIntegration.buildSpawnId(preparedPoint.point))

                val released = PersonalRespawnService.releasePlayerFromSpectator(player)
                val log = com.goodcontent.scoutyourspawn.PlaytestDiagnostics.LOG
                if (log.enabled("selection")) com.goodcontent.scoutyourspawn.diagnostics.FeatureTelemetry.finalized(log, context(player), released, false)
                if (!released) {
                    ClassSelectorNetwork.CHANNEL.send(
                        PacketDistributor.PLAYER.with { player },
                        SelectionNoticePacket("Your starting site is being prepared. You will enter shortly.", false)
                    )
                }
                OnboardingVisibilitySync.sync(player.server)
            }
            ctx.packetHandled = true
        }
    }
}
