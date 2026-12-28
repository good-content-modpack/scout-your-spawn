package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.ClassSelectionState
import com.goodcontent.scoutyourspawn.client.ClientOnboardingActions
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

class SelectionNoticePacket(private val message: String, private val status: Status = Status.NOTICE,
                            private val session: UUID? = null) {
    enum class Status { NOTICE, SELECTING, RELEASING, CLOSED }

    companion object {
        fun encode(packet: SelectionNoticePacket, buf: FriendlyByteBuf) {
            buf.writeUtf(packet.message.take(256), 256)
            buf.writeEnum(packet.status)
            buf.writeBoolean(packet.session != null)
            packet.session?.let(buf::writeUUID)
        }

        fun decode(buf: FriendlyByteBuf) = SelectionNoticePacket(buf.readUtf(256), buf.readEnum(Status::class.java),
            if (buf.readBoolean()) buf.readUUID() else null)

        fun handle(packet: SelectionNoticePacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                val active = ClientOnboardingActions.session ?: ClientOnboardingActions.release
                if (active != null && packet.session != null && packet.session != active) return@enqueueWork
                when (packet.status) {
                    Status.NOTICE -> Unit
                    Status.SELECTING -> if (ClientOnboardingActions.session != null) ClassSelectionState.selectionRequired = true
                    Status.RELEASING, Status.CLOSED -> {
                        ClientOnboardingActions.reset()
                        if (packet.status == Status.RELEASING) ClientOnboardingActions.release = packet.session
                        ClassSelectionState.selectionRequired = false
                        ClassSelectionState.reselectingSpawn = false
                        ClassSelectionState.promptOpen = false
                        ClassSelectionState.clearPendingLocks()
                    }
                }
                ClassSelectionState.showNotice(packet.message)
            }
            ctx.packetHandled = true
        }
    }
}
