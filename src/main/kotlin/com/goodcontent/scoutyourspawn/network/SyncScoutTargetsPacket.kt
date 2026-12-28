package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.ScoutTargets
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

/** Server-authored same-dimension snapshot; does not depend on client entity tracking. */
data class SyncScoutTargetsPacket(val dimension: String, val targets: List<Target>) {
    data class Target(val id: UUID, val name: String, val x: Double, val y: Double, val z: Double) {
        internal fun hasFinitePosition() = x.isFinite() && y.isFinite() && z.isFinite()
    }

    companion object {
        const val MAX_TARGETS = 1024
        const val MAX_DIMENSION_CHARS = 32767 // FriendlyByteBuf resource-location codec
        private const val NAME_CHARS = 64
        private const val MIN_TARGET_BYTES = 16 + 1 + 3 * Double.SIZE_BYTES

        fun encode(packet: SyncScoutTargetsPacket, buf: FriendlyByteBuf) {
            require(packet.targets.size <= MAX_TARGETS) { "Too many scout targets" }
            buf.writeResourceLocation(ResourceLocation.parse(packet.dimension))
            buf.writeVarInt(packet.targets.size)
            packet.targets.forEach { target ->
                buf.writeUUID(target.id)
                buf.writeUtf(target.name, NAME_CHARS)
                buf.writeDouble(target.x)
                buf.writeDouble(target.y)
                buf.writeDouble(target.z)
            }
        }

        fun decode(buf: FriendlyByteBuf): SyncScoutTargetsPacket {
            val dimension = buf.readResourceLocation().toString()
            val size = buf.readVarInt()
            require(size in 0..MAX_TARGETS && buf.readableBytes() >= size * MIN_TARGET_BYTES) { "Invalid scout target count: $size" }
            val targets = buildList(size) {
                repeat(size) {
                    val target = Target(buf.readUUID(), buf.readUtf(NAME_CHARS), buf.readDouble(), buf.readDouble(), buf.readDouble())
                    if (target.hasFinitePosition()) add(target)
                }
            }
            require(!buf.isReadable) { "Trailing scout target data" }
            return SyncScoutTargetsPacket(dimension, targets)
        }

        fun handle(packet: SyncScoutTargetsPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { ScoutTargets.replace(packet) }
            ctx.packetHandled = true
        }
    }
}
