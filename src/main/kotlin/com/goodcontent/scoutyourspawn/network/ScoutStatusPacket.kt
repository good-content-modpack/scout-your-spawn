package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import java.util.concurrent.atomic.AtomicReference
import net.minecraft.world.phys.Vec3
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

/** The client thread arms one connection once per ready period. Netty can only consume it. */
internal class WatchReplyGate<T : Any> {
    private val armed = AtomicReference<T?>()
    private var published: T? = null // client thread only

    fun publish(connection: T?) {
        if (published === connection) return
        published = connection
        armed.set(connection)
    }

    fun claim(connection: T, offer: ScoutStatusPacket): Boolean =
        offer.available && !offer.pending && !offer.watching && offer.error.isEmpty() && offer.location.isEmpty() &&
            armed.compareAndSet(connection, null)
}

/** Server decides when this exact death episode may offer a re-scout. */
data class ScoutStatusPacket(val episode: UUID, val available: Boolean, val pending: Boolean,
                             val error: String = "", val location: String = "",
                             val watching: Boolean = false, val impulse: Vec3 = Vec3.ZERO) {
    companion object {
        val RESET = UUID(0, 0)
        private const val ERROR_LIMIT = 256
        private const val LOCATION_LIMIT = 160

        internal fun displayLocation(location: String): String = if (location.length <= LOCATION_LIMIT) location
            else "…" + location.takeLast(LOCATION_LIMIT - 1) // keep the coordinate suffix

        fun encode(packet: ScoutStatusPacket, buf: FriendlyByteBuf) {
            buf.writeUUID(packet.episode)
            buf.writeBoolean(packet.available)
            buf.writeBoolean(packet.pending)
            buf.writeUtf(packet.error.take(ERROR_LIMIT), ERROR_LIMIT)
            buf.writeUtf(displayLocation(packet.location), LOCATION_LIMIT)
            buf.writeBoolean(packet.watching)
            if (packet.watching) buf.writeDouble(packet.impulse.x).writeDouble(packet.impulse.y).writeDouble(packet.impulse.z)
        }
        fun decode(buf: FriendlyByteBuf): ScoutStatusPacket {
            val status = ScoutStatusPacket(buf.readUUID(), buf.readBoolean(), buf.readBoolean(), buf.readUtf(ERROR_LIMIT), buf.readUtf(LOCATION_LIMIT))
            return if (!buf.readBoolean()) status else status.copy(watching = true,
                impulse = Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble()))
        }
        internal val watchReply = WatchReplyGate<Connection>()

        fun handle(packet: ScoutStatusPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            val origin = ctx.networkManager
            val requested = watchReply.claim(origin, packet)
            // Queue the offer before replying so the native clone cannot overtake it. No client
            // objects are read here. The server still validates final death and the exact episode.
            ctx.enqueueWork { DoorBridgeAvailability.receiveClient(origin, packet, requested) }
            if (requested) ClassSelectorNetwork.CHANNEL.reply(
                ScoutRequestPacket(packet.episode, ScoutRequestPacket.Action.WATCH), ctx)
            ctx.packetHandled = true
        }
    }
}
