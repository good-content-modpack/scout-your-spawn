package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.network.SyncScoutTargetsPacket
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.cos
import java.util.UUID

internal data class ScoutDirection(val east: Double, val north: Double)

internal fun scoutDirection(dx: Double, dz: Double, cameraYaw: Float): ScoutDirection {
    val heading = atan2(-dx, dz) - Math.toRadians(cameraYaw.toDouble())
    return ScoutDirection(sin(heading), -cos(heading))
}

internal fun scoutLabel(arrow: String, name: String, distance: Int, maxWidth: Int,
                        width: (String) -> Int, clip: (String, Int) -> String): String? {
    val prefix = "$arrow "
    val range = "${distance}m"
    val suffix = " · $range"
    val nameWidth = maxWidth - width(prefix) - width(suffix)
    if (nameWidth > 0) {
        val clippedName = clip(name, nameWidth)
        if (clippedName.isNotEmpty()) return "$prefix$clippedName$suffix"
    }
    return "$prefix$range".takeIf { width(it) <= maxWidth }
}

internal class ScoutLabelSlots(private val top: Int, private val bottom: Int) {
    private data class Slot(val left: Int, val top: Int, val right: Int, val bottom: Int)
    private val used = mutableListOf<Slot>()

    fun reserve(left: Int, desired: Int, width: Int, height: Int): Int? {
        if (height <= 0 || width <= 0 || used.size >= 16 || top + height > bottom) return null
        val start = desired.coerceIn(top, bottom - height)
        val last = (bottom - top) / height + 1
        for (step in 0..last * 2) {
            val delta = (step + 1) / 2 * height * if (step % 2 == 1) -1 else 1
            val y = start + delta
            if (y < top || y + height > bottom) continue
            val slot = Slot(left, y, left + width, y + height)
            if (used.none { it.left < slot.right && slot.left < it.right && it.top < slot.bottom && slot.top < it.bottom }) {
                used += slot
                return y
            }
        }
        return null
    }
}

/** Client cache of server positions, not client entity tracking or chunk queries. */
object ScoutTargets {
    private data class Snapshot(val level: ClientLevel, val receivedTick: Int, val entries: List<SyncScoutTargetsPacket.Target>, val ids: Set<UUID>)
    private var snapshot: Snapshot? = null

    fun replace(packet: SyncScoutTargetsPacket) {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val level = mc.level
        if (!player.isSpectator || level?.dimension()?.location()?.toString() != packet.dimension) {
            clear(); return
        }
        val entries = packet.targets.filter { it.id != player.uuid }
        snapshot = Snapshot(requireNotNull(level), player.tickCount, entries, entries.mapTo(hashSetOf()) { it.id })
    }

    private fun currentSnapshot(mc: Minecraft): Snapshot? {
        val current = snapshot ?: return null
        val player = mc.player
        if (player == null || !player.isSpectator || mc.level !== current.level ||
            player.tickCount < current.receivedTick || player.tickCount - current.receivedTick >= 60) {
            clear(); return null
        }
        return current
    }

    fun current(mc: Minecraft): List<SyncScoutTargetsPacket.Target> = currentSnapshot(mc)?.entries.orEmpty()
    fun glowIds(mc: Minecraft): Set<UUID> = currentSnapshot(mc)?.ids.orEmpty()
    fun clear() { snapshot = null }

    fun draw(mc: Minecraft, graphics: net.minecraft.client.gui.GuiGraphics, width: Int, height: Int) {
        val player = mc.player ?: return
        if (width < 100 || height < 90) return
        val targets = current(mc)
        if (targets.isEmpty()) return
        val viewer = mc.cameraEntity ?: player
        val cameraYaw = mc.gameRenderer.mainCamera.yRot
        val slots = ScoutLabelSlots(16, height - 6)
        val font = mc.font
        val maxX = width / 2 - 66
        val maxY = height / 2 - 36
        for (target in targets) {
            val dx = target.x - viewer.x
            val dz = target.z - viewer.z
            val (east, north) = scoutDirection(dx, dz, cameraYaw)
            val factor = 1.0 / maxOf(abs(east) / maxX.coerceAtLeast(1), abs(north) / maxY.coerceAtLeast(1), 0.0001)
            val x = (width / 2 + east * factor).roundToInt().coerceIn(4, width - 4)
            val desiredY = (height / 2 + north * factor).roundToInt().coerceIn(18, height - 20)
            val arrow = if (abs(east) > abs(north)) {
                if (east < 0) "←" else "→"
            } else if (north < 0) "↑" else "↓"
            val distance = hypot(hypot(dx, dz), target.y - viewer.y).roundToInt()
            val clipped = scoutLabel(arrow, target.name, distance, (width - 16).coerceAtMost(190),
                font::width) { name, limit -> font.plainSubstrByWidth(name, limit) } ?: continue
            val textWidth = font.width(clipped)
            val left = (x - textWidth / 2).coerceIn(4, (width - 4 - textWidth).coerceAtLeast(4))
            val y = (slots.reserve(left - 3, desiredY - 2, textWidth + 6, font.lineHeight + 4) ?: continue) + 2
            graphics.fill(left - 3, y - 2, left + textWidth + 3, y + font.lineHeight + 2, 0xB810201A.toInt())
            graphics.drawString(font, clipped, left, y, 0xFFE9D9AD.toInt(), false)
        }
    }
}
