package com.goodcontent.scoutyourspawn.mixin;

import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Only the native pending teleport ticket can authorize a one-time watch correction. */
@Mixin(ServerGamePacketListenerImpl.class)
public interface WatchTeleportAccessor {
    @Accessor("awaitingTeleport") int scoutYourSpawn$teleportSequence();
    @Accessor("awaitingPositionFromClient") Vec3 scoutYourSpawn$awaitedPosition();
}
