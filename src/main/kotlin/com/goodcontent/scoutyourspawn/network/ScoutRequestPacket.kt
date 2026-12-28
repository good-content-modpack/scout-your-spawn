package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.respawn.DeathScoutIntegration
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

/** A request, never client permission to change spawn or handle items. */
data class ScoutRequestPacket(val episode: UUID, val action: Action = Action.RELOCATE) {
    // Both entry points use RELOCATE. Reserve the old SET_HERE ordinal for explicit rejection.
    enum class Action { WATCH, RETURN, RELOCATE, SET_HERE, RELEASE, LOCK }
    companion object {
        fun encode(packet: ScoutRequestPacket, buf: FriendlyByteBuf) { buf.writeUUID(packet.episode); buf.writeEnum(packet.action) }
        fun decode(buf: FriendlyByteBuf) = ScoutRequestPacket(buf.readUUID(), buf.readEnum(Action::class.java))
        fun handle(packet: ScoutRequestPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                val player = ctx.sender ?: return@enqueueWork
                when (packet.action) {
                    Action.LOCK -> PersonalRespawnService.lockSite(player, packet.episode)
                    Action.RELEASE -> PersonalRespawnService.retryRelease(player, packet.episode)
                    else -> DeathScoutIntegration.request(player, packet.episode, packet.action)
                }
            }
            ctx.packetHandled = true
        }
    }
}
