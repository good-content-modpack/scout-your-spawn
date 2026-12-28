package com.goodcontent.scoutyourspawn.client

import com.goodcontent.deathsdoor.client.DeathRecapOverlay
import com.goodcontent.deathsdoor.client.DeathSpectatorHud
import com.goodcontent.deathsdoor.client.ScoutDeathAction
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.DeathScreen
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.world.phys.Vec3

/** Client-only optional Door API references; never load from a dedicated-server entry point. */
internal object TypedDoorClientBridge {
    fun compatible(): Boolean = ScoutDeathAction::class.java.isAssignableFrom(ScoutDeathClient::class.java) &&
        DoorClientContract.compatible(ScoutDeathAction::class.java, ScoutDeathAction.State::class.java,
            DeathRecapOverlay::class.java, DeathSpectatorHud::class.java,
            DeathScreen::class.java, Component::class.java, Vec3::class.java)
    fun register() = ScoutDeathClient.register()
    fun disconnected() = ScoutDeathClient.disconnected()
    fun receive(origin: Connection, packet: ScoutStatusPacket, requested: Boolean) {
        if (Minecraft.getInstance().connection?.connection !== origin) return
        ScoutDeathClient.receive(packet, requested)
    }
}
