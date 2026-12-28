package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.FinalizeSelectionPacket
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket
import com.goodcontent.scoutyourspawn.respawn.SpawnSelection
import net.minecraft.client.Minecraft

object ClientOnboardingActions {
    fun lockCurrentRespawn(mc: Minecraft): Boolean {
        val id = session ?: return false
        ClassSelectionState.lockedRespawn = currentSite(mc) ?: return false
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(id, ScoutRequestPacket.Action.LOCK))
        return true
    }

    fun clearLockedRespawn() {
        ClassSelectionState.lockedRespawn = null
    }

    internal var session: java.util.UUID? = null
    internal var release: java.util.UUID? = null

    internal fun reset() {
        session = null
        release = null
    }

    internal fun retryRelease(): Boolean {
        val id = release ?: return false
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(id, ScoutRequestPacket.Action.RELEASE))
        return true
    }

    fun submitSpawnOnly(mc: Minecraft): Boolean {
        if (!canSubmit(SelectionMode.NONE)) return false
        return submit(currentSite(mc) ?: return false)
    }

    private fun submit(site: PendingRespawnSelection, classId: String = "", purchases: List<EmbarkPurchase> = emptyList()): Boolean {
        val choice = SpawnSelection(session ?: return false, site, ClassSelectionState.selectionMode.wireName, classId, purchases)
        ClientForgeEvents.onSelectionSubmitted()
        markSelectionSubmitted()
        ClassSelectorNetwork.CHANNEL.sendToServer(FinalizeSelectionPacket(choice))
        return true
    }

    fun submitClassSelection(classId: String): Boolean {
        if (!canSubmit(SelectionMode.CLASS)) return false
        if (classId != ClassSelectionState.lockedClassId || !ClassSelectionState.isAvailableClass(classId)) {
            if (classId == ClassSelectionState.lockedClassId) ClassSelectionState.lockedClassId = null
            ClassSelectionState.showNotice("That class is no longer available. Choose a class again.")
            return false
        }
        val respawn = currentLock() ?: return false
        return submit(respawn, classId)
    }

    fun submitEmbarkSelection(purchases: List<EmbarkPurchase>): Boolean {
        if (!canSubmit(SelectionMode.EMBARK_POINTS) || purchases.isEmpty()) return false
        if (purchases.size > EmbarkPurchaseService.MAX_PURCHASE_ENTRIES || purchases.any {
            it.itemId.isBlank() || it.itemId.length > EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH || it.quantity <= 0
        }) {
            ClassSelectionState.showNotice("This embark selection cannot be sent. Review your purchases.")
            return false
        }
        val respawn = currentLock() ?: return false
        return submit(respawn, EmbarkPurchaseService.SELECTION_ID, purchases)
    }

    private fun canSubmit(mode: SelectionMode): Boolean = session != null && ClassSelectionState.activeInCurrentWorld &&
        ClassSelectionState.selectionRequired && ClassSelectionState.selectionMode == mode

    private fun validateDimensionLength(dimension: String): Boolean {
        if (dimension.length <= FinalizeSelectionPacket.MAX_DIMENSION_ID_LENGTH) return true
        ClassSelectionState.showNotice("This dimension's ID is too long for a spawn selection.")
        return false
    }

    private fun currentSite(mc: Minecraft): PendingRespawnSelection? {
        val player = mc.player ?: return null
        val dimension = player.level().dimension().location().toString()
        if (!validateDimensionLength(dimension)) return null
        return PendingRespawnSelection(dimension, player.blockX, player.blockY, player.blockZ)
    }

    private fun currentLock(): PendingRespawnSelection? {
        if (ClassSelectionState.lockedRespawn == null) lockCurrentRespawn(Minecraft.getInstance())
        return ClassSelectionState.lockedRespawn
    }

    internal fun markSelectionSubmitted() {
        ClassSelectionState.selectionRequired = false
        ClassSelectionState.promptOpen = false
        ClassSelectionState.noticeText = null
        ClassSelectionState.noticeTicksRemaining = 0
    }

}
