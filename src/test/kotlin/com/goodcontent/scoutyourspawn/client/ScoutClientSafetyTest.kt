package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.respawn.LandingSafety
import net.minecraft.core.BlockPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScoutClientSafetyTest {
    @Test fun `first sturdy base is picked once and returns an immutable target`() {
        val origin = BlockPos(4, 300, 5)
        val visited = mutableListOf<Int>()
        val base = LandingSafety.firstSturdyBase(origin, -64, 320) {
            visited += it.y
            it.y == 298 || it.y == 290
        }
        assertEquals(listOf(300, 299, 298), visited)
        assertEquals(BlockPos(4, 298, 5), base)
        assertFalse(base is BlockPos.MutableBlockPos)
        assertNull(LandingSafety.firstSturdyBase(origin, -64, 320) { false })
    }

    @Test fun `base feet and head caches all reject that exact landing`() {
        val feet = BlockPos(1, 80, 8)
        for (dy in -1..1) assertTrue(LandingSafety.overlapsLandingColumn(feet) { it == feet.above(dy) })
        assertFalse(LandingSafety.overlapsLandingColumn(feet) { it == feet.above(2) })
    }

    @Test fun `glow restoration uses live entity instances and handles untracking`() {
        data class Entity(val id: String) { var glowing = false }
        val first = Entity("same UUID")
        val replacement = Entity("same UUID").also { it.glowing = true }
        val unrelated = Entity("other")
        val glow = ScopedGlow<Entity>({ it.glowing }, { entity, value -> entity.glowing = value })
        var visited = 0
        glow.update(listOf(first, unrelated)) { visited++; it.id == first.id }
        assertEquals(2, visited)
        assertTrue(first.glowing)
        assertFalse(unrelated.glowing)
        glow.update(listOf(replacement, unrelated)) { it.id == first.id }
        assertFalse(first.glowing)
        assertTrue(replacement.glowing)
        glow.clear()
        assertTrue(replacement.glowing)
    }

    class Screen
    class Text
    class Vector
    class CurrentState(private val a: Boolean, private val p: Boolean, private val e: Text?) {
        fun available() = a
        fun pending() = p
        fun error() = e
        companion object { @JvmStatic fun hidden(): CurrentState = kotlin.error("Validation must not execute provider code") }
    }
    class OlderState(private val a: Boolean, private val p: Boolean, private val e: Text?) {
        fun available() = a
        fun pending() = p
        fun error() = e
    }
    interface CurrentAction {
        fun state(screen: Screen): CurrentState
        fun request(screen: Screen)
        fun close(screen: Screen)
    }
    interface OlderAction {
        fun state(screen: Screen): OlderState
        fun request(screen: Screen)
        fun close(screen: Screen)
    }
    object Overlay {
        @JvmStatic fun registerScoutAction(action: CurrentAction) { error("Must not install during preflight: $action") }
        @JvmStatic fun registerScoutAction(action: OlderAction) { error("Must not install during preflight: $action") }
    }
    object Hud {
        @JvmStatic fun prepare(screen: Screen) {}
        @JvmStatic fun start(binding: String, push: Vector) {}
        @JvmStatic fun stop() {}
        @JvmStatic fun tick(canRelocate: Boolean, notice: String) {}
    }
    object IncompleteHud {
        @JvmStatic fun prepare(screen: Screen) {}
        @JvmStatic fun start(binding: String, push: Vector) {}
        @JvmStatic fun stop() {}
    }
    @Test fun `client bridge accepts exact descriptors without running callbacks and rejects partial providers`() {
        fun verify(action: Class<*> = CurrentAction::class.java, state: Class<*> = CurrentState::class.java,
                   hud: Class<*>? = Hud::class.java): Boolean = DoorClientContract.compatible(
            action, state, Overlay::class.java, hud, Screen::class.java, Text::class.java, Vector::class.java)
        assertTrue(verify())
        assertFalse(verify(OlderAction::class.java, OlderState::class.java))
        assertFalse(verify(hud = IncompleteHud::class.java))
        assertFalse(verify(hud = null))
    }
}
