package com.goodcontent.scoutyourspawn.respawn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

class RespawnTaskQueuesTest {
    @Test fun `equal server identifiers cannot share delayed work across lifetimes`() {
        data class World(val directory: String)
        val old = World("world")
        val replacement = World("world")
        val queues = RespawnTaskQueues<World>()
        queues.schedule(old, 100, 5) { fail("stopped server task must never run") }
        val called = mutableListOf<World>()
        queues.schedule(replacement, 100, 5, called::add)
        queues.tick(replacement, 104)
        assertEquals(emptyList(), called)
        queues.clear(old)
        queues.tick(replacement, 107)
        queues.tick(old, 107)
        assertEquals(1, called.size)
        assertSame(replacement, called.single())
    }

    @Test fun `nested zero delay work runs on the next tick and only once`() {
        val queues = RespawnTaskQueues<Any>()
        val owner = Any()
        val called = mutableListOf<String>()
        queues.schedule(owner, 100, 1) {
            called += "first"
            queues.schedule(it, 101, 0) { called += "second" }
        }
        queues.tick(owner, 101)
        queues.tick(owner, 101)
        assertEquals(listOf("first"), called)
        queues.tick(owner, 102)
        queues.tick(owner, 103)
        assertEquals(listOf("first", "second"), called)
    }
}
