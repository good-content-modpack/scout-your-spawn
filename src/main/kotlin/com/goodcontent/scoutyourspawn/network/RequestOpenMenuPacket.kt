package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.ClassSelectionState
import com.goodcontent.scoutyourspawn.client.ClientForgeEvents
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.function.Supplier

class RequestOpenMenuPacket(private val session: java.util.UUID, private val spawnOnly: Boolean, private val arrival: Boolean) {
    companion object {
        fun encode(packet: RequestOpenMenuPacket, buf: FriendlyByteBuf) {
            buf.writeUUID(packet.session)
            buf.writeBoolean(packet.spawnOnly)
            buf.writeBoolean(packet.arrival)
        }
        fun decode(buf: FriendlyByteBuf) = RequestOpenMenuPacket(buf.readUUID(), buf.readBoolean(), buf.readBoolean())
        fun handle(packet: RequestOpenMenuPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                // This server-directed packet is itself authority to enter scouting.
                ClassSelectionState.activeInCurrentWorld = true
                if (com.goodcontent.scoutyourspawn.client.ClientOnboardingActions.session != packet.session)
                    ClassSelectionState.clearPendingLocks()
                com.goodcontent.scoutyourspawn.client.ClientOnboardingActions.reset()
                com.goodcontent.scoutyourspawn.client.ClientOnboardingActions.session = packet.session
                ClassSelectionState.selectionRequired = true
                ClassSelectionState.reselectingSpawn = packet.spawnOnly
                if (packet.spawnOnly) {
                    ClassSelectionState.selectionMode = com.goodcontent.scoutyourspawn.embark.SelectionMode.NONE
                    ClassSelectionState.clearPendingLocks()
                }
                ClassSelectionState.promptOpen = !packet.spawnOnly
                ClientForgeEvents.onScoutOpened(packet.arrival)
            }
            ctx.packetHandled = true
        }
    }
}
