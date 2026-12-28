package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.ClassSelectionState
import com.goodcontent.scoutyourspawn.embark.SelectionData
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.google.gson.Gson
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.function.Supplier

class SyncClassesPacket(
    private val activeInCurrentWorld: Boolean,
    private val selectionMode: String,
    private val pointQuota: Int,
    private val kitsJsonPayload: String,
    private val embarkItemsJsonPayload: String
) {
    companion object {
        private val gson = Gson()

        fun fromSelectionData(activeInCurrentWorld: Boolean, selectionData: SelectionData): SyncClassesPacket {
            val mode = if (activeInCurrentWorld) selectionData.mode else SelectionMode.NONE
            val classes = if (mode == SelectionMode.CLASS) gson.toJson(selectionData.kits) else "[]"
            val embark = if (mode == SelectionMode.EMBARK_POINTS) gson.toJson(selectionData.embarkSettings.items) else "[]"
            CatalogWire.requireFits(classes, "class catalog")
            CatalogWire.requireFits(embark, "Embark catalog")
            return SyncClassesPacket(activeInCurrentWorld, mode.wireName,
                if (mode == SelectionMode.EMBARK_POINTS) selectionData.embarkSettings.pointQuota else 0, classes, embark)
        }

        fun encode(packet: SyncClassesPacket, buf: FriendlyByteBuf) {
            buf.writeBoolean(packet.activeInCurrentWorld)
            buf.writeUtf(packet.selectionMode, 64)
            buf.writeInt(packet.pointQuota)
            buf.writeUtf(packet.kitsJsonPayload, CatalogWire.UTF_CHARS)
            buf.writeUtf(packet.embarkItemsJsonPayload, CatalogWire.UTF_CHARS)
        }

        fun decode(buf: FriendlyByteBuf): SyncClassesPacket = SyncClassesPacket(
            buf.readBoolean(),
            buf.readUtf(64),
            buf.readInt(),
            buf.readUtf(CatalogWire.UTF_CHARS),
            buf.readUtf(CatalogWire.UTF_CHARS)
        )

        fun handle(packet: SyncClassesPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { packet.applyToClient() }
            ctx.packetHandled = true
        }
    }

    internal fun applyToClient(): Boolean {
        val state = ClassSelectionState
        val next = try {
            CatalogWire.decode(activeInCurrentWorld, selectionMode, pointQuota, kitsJsonPayload, embarkItemsJsonPayload)
        } catch (_: Exception) {
            state.showNotice("Invalid Scout Your Spawn catalog received; keeping the previous choices.")
            return false
        }
        val previousMode = state.selectionMode
        state.activeInCurrentWorld = activeInCurrentWorld
        state.selectionMode = if (state.reselectingSpawn) SelectionMode.NONE else next.mode
        state.pointQuota = next.quota
        state.replaceKits(next.kits)
        state.embarkItems = next.supplies
        if (previousMode != state.selectionMode) state.clearPendingLocks()
        state.reconcileEmbarkPurchases()
        if (!activeInCurrentWorld) {
            state.promptOpen = false
            state.selectionRequired = false
        }
        return true
    }
}
