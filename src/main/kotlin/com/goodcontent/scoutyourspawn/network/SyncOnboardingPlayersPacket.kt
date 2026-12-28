package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.OnboardingPlayerVisibility
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

data class SyncOnboardingPlayersPacket(val playerIds: Set<UUID>) {
    companion object {
        const val MAX_PLAYERS = 1024

        fun encode(packet: SyncOnboardingPlayersPacket, buf: FriendlyByteBuf) {
            require(packet.playerIds.size <= MAX_PLAYERS) { "Too many onboarding players" }
            buf.writeVarInt(packet.playerIds.size)
            packet.playerIds.forEach(buf::writeUUID)
        }

        fun decode(buf: FriendlyByteBuf): SyncOnboardingPlayersPacket {
            val count = buf.readVarInt()
            require(count in 0..MAX_PLAYERS && buf.readableBytes() == count * 16) { "Invalid onboarding player count: $count" }
            val ids = buildSet(count) { repeat(count) { add(buf.readUUID()) } }
            require(ids.size == count) { "Duplicate onboarding player IDs" }
            return SyncOnboardingPlayersPacket(ids)
        }

        fun handle(packet: SyncOnboardingPlayersPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { OnboardingPlayerVisibility.replace(packet.playerIds) }
            ctx.packetHandled = true
        }
    }
}
