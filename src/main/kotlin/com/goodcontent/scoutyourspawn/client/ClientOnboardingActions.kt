package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.FinalizeSelectionPacket
import net.minecraft.client.Minecraft
import kotlin.math.abs

object ClientOnboardingActions {
    fun lockCurrentRespawn(mc: Minecraft): Boolean {
        val player = mc.player ?: return false
        val dim = player.level().dimension().location().toString()
        ClassSelectionState.lockedRespawn = PendingRespawnSelection(dim, player.blockX, player.blockY, player.blockZ)
        return true
    }

    fun clearLockedRespawn() {
        ClassSelectionState.lockedRespawn = null
    }

    fun submitSpawnOnly(mc: Minecraft): Boolean {
        if (!canSubmit(SelectionMode.NONE)) return false
        val player = mc.player ?: return false
        val dimension = player.level().dimension().location().toString()
        if (!validateDimensionLength(dimension)) return false
        markSelectionSubmitted()
        ClassSelectorNetwork.CHANNEL.sendToServer(
            FinalizeSelectionPacket.spawnOnly(
                dimension,
                player.blockX,
                player.blockY,
                player.blockZ
            )
        )
        return true
    }

    fun submitClassSelection(classId: String): Boolean {
        if (!canSubmit(SelectionMode.CLASS)) return false
        if (classId.isBlank() || classId.length > EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH ||
            ClassSelectionState.kits.none { it.id == classId }) {
            ClassSelectionState.lockedClassId = null
            ClassSelectionState.showNotice("That class is no longer available. Choose a class again.")
            return false
        }
        val respawn = currentLock() ?: return false
        markSelectionSubmitted()
        ClassSelectorNetwork.CHANNEL.sendToServer(
            FinalizeSelectionPacket.classSelection(classId, respawn.dim, respawn.x, respawn.y, respawn.z)
        )
        return true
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
        markSelectionSubmitted()
        ClassSelectorNetwork.CHANNEL.sendToServer(
            FinalizeSelectionPacket.embarkSelection(purchases, respawn.dim, respawn.x, respawn.y, respawn.z)
        )
        return true
    }

    private fun canSubmit(mode: SelectionMode): Boolean = ClassSelectionState.activeInCurrentWorld &&
        ClassSelectionState.selectionRequired && ClassSelectionState.selectionMode == mode

    private fun validateDimensionLength(dimension: String): Boolean {
        if (dimension.length <= FinalizeSelectionPacket.MAX_DIMENSION_ID_LENGTH) return true
        ClassSelectionState.showNotice("This dimension's ID is too long for a spawn selection.")
        return false
    }

    private fun currentLock(): PendingRespawnSelection? {
        val player = Minecraft.getInstance().player ?: return null
        val point = ClassSelectionState.lockedRespawn ?: return null
        val dimension = player.level().dimension().location().toString()
        if (!validateDimensionLength(dimension)) return null
        if (point.dim != dimension || abs(point.x.toLong() - player.blockX) > 1 ||
            abs(point.y.toLong() - player.blockY) > 1 || abs(point.z.toLong() - player.blockZ) > 1) {
            clearLockedRespawn()
            ClassSelectionState.showNotice("You moved away from the locked spawn. Lock your current site again.")
            return null
        }
        return point
    }

    internal fun markSelectionSubmitted() {
        ClassSelectionState.selectionRequired = false
        ClassSelectionState.promptOpen = false
        ClassSelectionState.noticeText = null
        ClassSelectionState.noticeTicksRemaining = 0
    }

}
