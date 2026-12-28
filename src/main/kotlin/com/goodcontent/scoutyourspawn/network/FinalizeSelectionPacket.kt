package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnPoint
import com.goodcontent.scoutyourspawn.respawn.SpawnSelection
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.function.Supplier

internal class FinalizeSelectionPacket(val choice: SpawnSelection) {
    companion object {
        const val MAX_DIMENSION_ID_LENGTH = 128

        fun encode(packet: FinalizeSelectionPacket, buf: FriendlyByteBuf) {
            val choice = packet.choice
            buf.writeUtf(choice.mode)
            buf.writeUtf(choice.classId)
            buf.writeVarInt(choice.purchases.size)
            choice.purchases.forEach { purchase ->
                buf.writeUtf(purchase.itemId)
                buf.writeVarInt(purchase.quantity)
            }
            buf.writeUtf(choice.hint.dim)
            buf.writeInt(choice.hint.x)
            buf.writeInt(choice.hint.y)
            buf.writeInt(choice.hint.z)
            buf.writeUUID(choice.session)
        }

        fun decode(buf: FriendlyByteBuf): FinalizeSelectionPacket {
            val mode = buf.readUtf(64)
            val classId = buf.readUtf(EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH)
            val count = buf.readVarInt()
            require(count in 0..EmbarkPurchaseService.MAX_PURCHASE_ENTRIES) { "Invalid embark purchase count $count" }
            val purchases = List(count) { EmbarkPurchase(buf.readUtf(EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH), buf.readVarInt()) }
            val hint = PersonalRespawnPoint(buf.readUtf(MAX_DIMENSION_ID_LENGTH), buf.readInt(), buf.readInt(), buf.readInt())
            return FinalizeSelectionPacket(SpawnSelection(buf.readUUID(), hint, mode, classId, purchases))
        }

        fun handle(packet: FinalizeSelectionPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { ctx.sender?.let { packet.choice.submit(it) } }
            ctx.packetHandled = true
        }
    }
}
