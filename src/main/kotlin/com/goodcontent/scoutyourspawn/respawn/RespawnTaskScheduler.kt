package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.server.MinecraftServer
import java.util.IdentityHashMap
import java.util.TreeMap

object RespawnTaskScheduler {
    private val queues = RespawnTaskQueues<MinecraftServer>()

    fun schedule(server: MinecraftServer, delayTicks: Long, task: (MinecraftServer) -> Unit) {
        queues.schedule(server, server.overworld().gameTime, delayTicks, task)
    }

    fun tick(server: MinecraftServer) = queues.tick(server, server.overworld().gameTime)

    internal fun clear(server: MinecraftServer) = queues.clear(server)
}

/** Main server thread only. A task always receives the precise lifetime that scheduled it. */
internal class RespawnTaskQueues<S : Any> {
    private val queues = IdentityHashMap<S, TreeMap<Long, MutableList<(S) -> Unit>>>()

    fun schedule(server: S, now: Long, delayTicks: Long, task: (S) -> Unit) {
        val executeAt = now + delayTicks.coerceAtLeast(1)
        queues.getOrPut(server) { TreeMap() }.getOrPut(executeAt) { mutableListOf() }.add(task)
    }

    fun tick(server: S, now: Long) {
        val queue = queues[server] ?: return
        val due = queue.headMap(now, true)
        val tasks = due.values.flatten()
        due.clear()
        if (queue.isEmpty()) queues.remove(server)
        tasks.forEach { it(server) }
    }

    fun clear(server: S) {
        queues.remove(server)
    }
}
