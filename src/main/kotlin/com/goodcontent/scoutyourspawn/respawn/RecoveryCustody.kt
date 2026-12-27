package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.mojang.logging.LogUtils
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraftforge.fml.ModList
import top.theillusivec4.curios.api.CuriosApi
import java.util.UUID

/** Scout-only transfer of items still held *after* native final-death/drop callbacks. */
object RecoveryCustody {
    const val EPISODE = "scout_your_spawn:scout_episode"
    const val RECOVERY = "scout_your_spawn:scout_recovery"
    const val REQUESTED = "scout_your_spawn:scout_requested"
    const val READY = "scout_your_spawn:scout_custody_ready"
    const val LOCATION = "scout_your_spawn:recovery_location"
    const val DEATH_DIM = "scout_your_spawn:death_dimension"
    const val DEATH_X = "scout_your_spawn:death_x"
    const val DEATH_Y = "scout_your_spawn:death_y"
    const val DEATH_Z = "scout_your_spawn:death_z"
    const val FINAL_TICK = "scout_your_spawn:final_tick"
    const val FAILED = "scout_your_spawn:scout_custody_failed"
    const val SCOUT_ORIGIN = "scout_your_spawn:scout_origin"

    private val log = LogUtils.getLogger()
    data class Result(val record: RecoveryRecordData.Record?)

    // Only the server's native respawn handoff sets this, never ordinary spectators.
    const val WATCH = com.goodcontent.deathsdoor.DeathSpectator.WATCH
    fun watching(player: ServerPlayer): Boolean = player.persistentData.getBoolean(WATCH)

    fun copyWatchEpisode(old: ServerPlayer, next: ServerPlayer) {
        for (key in listOf(WATCH, EPISODE, DEATH_DIM, DEATH_X, DEATH_Y, DEATH_Z, FINAL_TICK, SCOUT_ORIGIN))
            old.persistentData.get(key)?.let { next.persistentData.put(key, it.copy()) }
    }

    fun eligible(player: ServerPlayer): Boolean =
        ClassSelectorScope.isActiveIn(player.server) && OnboardingIntegration.hasCompletedOnboarding(player) &&
            PersonalRespawnService.hasRespawnPoint(player) && !player.server.isHardcore &&
            (!player.isSpectator || watching(player)) && !player.isCreative

    /** FinalDeath notification only: no item/block/custody changes before native drops complete. */
    fun beginEpisode(player: ServerPlayer) {
        if (!eligible(player)) return
        val previous = PersonalRespawnService.getRespawnPoint(player) ?: return
        val originLevel = PersonalRespawnService.resolveLevel(player.server, previous.dim) ?: return
        if (!validRecoveryOrigin(originLevel, BlockPos(previous.x, previous.y, previous.z))) return
        val tag = player.persistentData
        tag.putUUID(EPISODE, UUID.randomUUID())
        tag.putString(DEATH_DIM, player.serverLevel().dimension().location().toString())
        tag.putInt(DEATH_X, player.blockX)
        tag.putInt(DEATH_Y, player.blockY)
        tag.putInt(DEATH_Z, player.blockZ)
        tag.putLong(FINAL_TICK, player.server.overworld().gameTime)
        tag.put(SCOUT_ORIGIN, CompoundTag().apply {
            putString("dimension", previous.dim)
            putInt("x", previous.x); putInt("y", previous.y); putInt("z", previous.z)
        })
        tag.remove(RECOVERY); tag.remove(LOCATION); tag.remove(REQUESTED); tag.remove(READY)
        tag.remove(FAILED)
    }

    fun previousSpawn(player: ServerPlayer): PersonalRespawnPoint? {
        val tag = player.persistentData.getCompound(SCOUT_ORIGIN)
        if (!tag.contains("dimension", 8) || !tag.contains("x", 3) ||
            !tag.contains("y", 3) || !tag.contains("z", 3)) return null
        return PersonalRespawnPoint(tag.getString("dimension"), tag.getInt("x"), tag.getInt("y"), tag.getInt("z"))
    }

    /** A failed site leaves the ordinary dead player and native Respawn path untouched. */
    fun secureForScout(player: ServerPlayer): Result? {
        val tag = player.persistentData
        val spectator = watching(player) && player.isSpectator && player.isAlive
        if (!eligible(player) || !tag.hasUUID(EPISODE) || tag.getBoolean(FAILED)) return null
        if (!spectator && (!player.isDeadOrDying ||
            tag.getString(DEATH_DIM) != player.serverLevel().dimension().location().toString())) return null
        val previous = previousSpawn(player) ?: return null
        val dim = ResourceLocation.tryParse(previous.dim) ?: return null
        val level = player.server.getLevel(ResourceKey.create(Registries.DIMENSION, dim)) ?: return null
        val origin = BlockPos(previous.x, previous.y, previous.z)
        if (!validRecoveryOrigin(level, origin)) return null
        val data = RecoveryRecordData.get(player.server)
        if (tag.getBoolean(READY)) {
            val record = if (tag.hasUUID(RECOVERY)) data.records[tag.getUUID(RECOVERY)] else null
            if (tag.hasUUID(RECOVERY) && record == null && tag.getUUID(RECOVERY) !in data.emptied) return null
            return Result(record) // idempotent retry; never collect player slots again
        }
        // Forge invalidates capabilities when the dead entity is removed, before the
        // death-screen click. Keep them available through the final slot readback only.
        val revive = player.isRemoved && ModList.get().isLoaded("curios")
        if (revive) player.reviveCaps()
        return try {
            transferRetainedItems(player, level, origin, data)
        } finally {
            if (revive) player.invalidateCaps()
        }
    }

    private fun validRecoveryOrigin(level: ServerLevel, origin: BlockPos): Boolean =
        level.isInWorldBounds(origin) && level.isInWorldBounds(origin.below()) && level.worldBorder.isWithinBounds(origin)

    private fun transferRetainedItems(player: ServerPlayer, level: ServerLevel, origin: BlockPos,
                                      data: RecoveryRecordData): Result? {
        val tag = player.persistentData
        val allSlots = gatherInventorySlots(player)
        val sources = allSlots.filter { !it.stack.isEmpty }
        if (sources.isEmpty()) { tag.putBoolean(READY, true); return Result(null) }
        // Every page shares the saved feet position directly on the old marker.
        val places = List((sources.size + 53) / 54) { origin }
        val id = UUID.randomUUID()
        // Pages begin empty: never put still-held player items in authoritative SavedData.
        val inventoryPages = List(places.size) { NonNullList.withSize(54, ItemStack.EMPTY) }
        val record = RecoveryRecordData.Record(id, player.uuid, level.dimension().location().toString(), places, inventoryPages)
        // Copy provider stacks into private evidence before even installing a cache shell.
        // Player and SavedData files are not atomic; this is the pre-debit setup boundary.
        record.beginAudit(sources.map { RecoveryRecordData.AuditSlot(it.label, it.stack) },
            player.server.overworld().gameTime)
        val existing = level.getBlockState(origin)
        val shared = existing.`is`(RecoveryCache.BLOCK.get())
        if (existing.hasBlockEntity() && !shared) return null
        var setupFinished = false
        var cache: RecoveryCache.CacheEntity? = null
        record.transferInFlight = true
        try {
            if (!shared && !level.setBlockAndUpdate(origin, RecoveryCache.BLOCK.get().defaultBlockState())) return null
            cache = level.getBlockEntity(origin) as? RecoveryCache.CacheEntity ?: return null
            data.keep(record)
            setupFinished = true
        } finally {
            if (!setupFinished) {
                if (data.records.remove(id, record)) data.touch()
                if (shared) cache?.clearBinding(id)
                else if (level.getBlockState(origin).`is`(RecoveryCache.BLOCK.get()) &&
                    (cache == null || level.getBlockEntity(origin) === cache)) {
                    level.setBlockAndUpdate(origin, existing)
                }
            }
        }
        // This flag is set before the first debit; any uncertain mutation fails Scout closed.
        tag.putBoolean(FAILED, true)
        tag.putUUID(RECOVERY, id)
        tag.putString(LOCATION, "${record.dimension} ${origin.x} ${origin.y} ${origin.z}")
        try {
            val credits = reconcileRecoveryTransfer(allSlots, { gatherInventorySlots(player) })
            // No live accessor sees any projected credits until reconciliation has finished.
            record.publishCredits(credits.stacks)
            if (credits.complete) {
                record.clearAudit()
                tag.putBoolean(READY, true)
                tag.remove(FAILED)
            } else {
                record.failAudit(if (credits.stacks.isEmpty()) "unverifiable inventory readback"
                    else "partial or unverifiable source transfer", player.server.overworld().gameTime)
                tag.remove(READY)
                log.error("Scout custody failed closed: episode {}, player {}, record {}, location {}; private audit retained",
                    tag.getUUID(EPISODE), player.uuid, id, tag.getString(LOCATION), credits.failure)
            }
            data.touch()
            // The cache shell is repairable; a neighbor/BE callback must not undo the
            // custody outcome or leave a fully transferred episode incorrectly marked failed.
            try {
                val installed = cache.takeIf { level.getBlockEntity(origin) === it }
                if (installed != null && !data.repairBinding(installed, record.dimension) && !shared) {
                    level.setBlockAndUpdate(origin, existing)
                }
            } catch (failure: Exception) {
                log.error("Could not update Scout recovery shell for record {}; saved custody unchanged", id, failure)
            }
            return if (credits.complete) Result(record) else null
        } finally {
            record.transferInFlight = false
        }
    }

    private fun gatherInventorySlots(player: ServerPlayer): List<RecoverySource> {
        val sources = mutableListOf<RecoverySource>()
        val inventory = player.inventory
        for (slot in 0 until inventory.containerSize) {
            val original = inventory.getItem(slot)
            val copy = original.copy()
            sources += RecoverySource("inventory:$slot", inventory, copy,
                { inventory.getItem(slot) },
                { inventory.setItem(slot, ItemStack.EMPTY) })
        }
        if (ModList.get().isLoaded("curios")) {
            val curios = CuriosApi.getCuriosInventory(player).resolve().orElse(null)
                ?: error("Curios inventory unavailable; Scout cannot verify retained items")
            curios.curios.toSortedMap().forEach { (identifier, handler) ->
                listOf("equipped" to handler.stacks, "cosmetic" to handler.cosmeticStacks).forEach { (kind, slots) ->
                    for (slot in 0 until slots.slots) {
                        val original = slots.getStackInSlot(slot)
                        val copy = original.copy()
                        sources += RecoverySource("curios:$identifier:$kind:$slot", slots, copy,
                            { slots.getStackInSlot(slot) },
                            { slots.setStackInSlot(slot, ItemStack.EMPTY) })
                    }
                }
            }
        }
        return sources
    }
}
