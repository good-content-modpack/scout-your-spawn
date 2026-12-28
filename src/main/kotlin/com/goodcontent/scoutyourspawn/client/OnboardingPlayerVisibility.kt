package com.goodcontent.scoutyourspawn.client

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.entity.player.Player
import java.util.IdentityHashMap
import java.util.UUID

object OnboardingPlayerVisibility {
    private var onboardingIds: Set<UUID> = emptySet()
    private var levelScope: ClientLevel? = null
    private val glow = ScopedGlow(Player::hasGlowingTag, Player::setGlowingTag)

    fun replace(ids: Set<UUID>) {
        onboardingIds = ids.toSet()
    }

    fun tick(minecraft: Minecraft) {
        val level = minecraft.level ?: run { clear(); return }
        if (level !== levelScope) {
            glow.clear()
            levelScope = level
        }
        val localId = minecraft.player?.uuid
        val canSeeOnboarding = localId != null && localId in onboardingIds
        val scoutIds = ScoutTargets.glowIds(minecraft)
        glow.update(level.players()) { player ->
            player.uuid != localId && (player.uuid in scoutIds || canSeeOnboarding && player.uuid in onboardingIds)
        }
    }

    fun clear() {
        glow.clear()
        levelScope = null
        onboardingIds = emptySet()
    }
}

/** Apply membership while visiting live entities once. Ownership follows the actual entity, not its UUID. */
internal class ScopedGlow<T : Any>(private val read: (T) -> Boolean, private val write: (T, Boolean) -> Unit) {
    private data class Override(val original: Boolean, var stamp: Boolean)
    private val overrides = IdentityHashMap<T, Override>()
    private var stamp = false

    fun update(entities: Iterable<T>, desired: (T) -> Boolean) {
        stamp = !stamp
        for (entity in entities) {
            if (!desired(entity)) continue
            val existing = overrides[entity]
            if (existing == null) overrides[entity] = Override(read(entity), stamp) else existing.stamp = stamp
            if (!read(entity)) write(entity, true)
        }
        val entries = overrides.entries.iterator()
        while (entries.hasNext()) {
            val (entity, previous) = entries.next()
            if (previous.stamp != stamp) {
                write(entity, previous.original)
                entries.remove()
            }
        }
    }

    fun clear() {
        overrides.forEach { (entity, previous) -> write(entity, previous.original) }
        overrides.clear()
    }
}
