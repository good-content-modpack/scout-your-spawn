package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.lwjgl.glfw.GLFW

class ScoutPressTest {
    @Test fun `ordinary input cannot turn into a relocation and early death input is episode bound`() {
        val watch = UUID.randomUUID()
        assertNull(DeathChoice.capture(null, dying = false, relocate = true))
        val early = checkNotNull(DeathChoice.capture(null, dying = true, relocate = false))
        assertEquals(ScoutRequestPacket(watch, ScoutRequestPacket.Action.RETURN), early.request(watch))
        val relocation = checkNotNull(DeathChoice.capture(watch, dying = false, relocate = true))
        assertNull(relocation.request(UUID.randomUUID()))
        assertEquals(ScoutRequestPacket(watch, ScoutRequestPacket.Action.RELOCATE), relocation.request(watch))
    }

    @Test fun `quick shift tap retains the modifier and repeats cannot confirm arrival`() {
        val press = ScoutPress()
        press.capture(GLFW.GLFW_PRESS, GLFW.GLFW_MOD_SHIFT)
        press.capture(GLFW.GLFW_RELEASE, 0)
        assertEquals(true, press.take())
        press.capture(GLFW.GLFW_REPEAT, GLFW.GLFW_MOD_SHIFT)
        assertNull(press.take())
        press.capture(GLFW.GLFW_PRESS, GLFW.GLFW_MOD_SHIFT)
        assertEquals(true, press.take())
    }

    @Test fun `a submitted held press cannot replay when a delayed rejection reopens selection`() {
        val press = ScoutPress()
        press.capture(GLFW.GLFW_PRESS, GLFW.GLFW_MOD_SHIFT)
        press.discardUntilReleased()
        press.capture(GLFW.GLFW_REPEAT, GLFW.GLFW_MOD_SHIFT)
        assertNull(press.take())
        press.capture(GLFW.GLFW_PRESS, GLFW.GLFW_MOD_SHIFT)
        assertNull(press.take())
        press.observe(GLFW.GLFW_RELEASE)
        press.capture(GLFW.GLFW_PRESS, 0)
        assertEquals(false, press.take())
    }

    @Test fun `a second edge before the tick cannot turn return into irreversible relocation`() {
        val press = ScoutPress()
        press.capture(GLFW.GLFW_PRESS, 0)
        press.capture(GLFW.GLFW_PRESS, GLFW.GLFW_MOD_SHIFT)
        assertEquals(false, press.take())
        assertNull(press.take())
    }
}
