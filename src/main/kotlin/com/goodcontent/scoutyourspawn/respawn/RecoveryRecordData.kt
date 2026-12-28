package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.core.Direction
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.world.ContainerHelper
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.saveddata.SavedData
import java.util.UUID

/** The only persisted recovery inventory. Blocks carry record/page references, never item copies. */
class RecoveryRecordData : SavedData() {
    /** Private recovery evidence; never served by CacheEntity or any public inventory. */
    data class AuditSlot(val source: String, val original: ItemStack)
    class Record(val id: UUID, val owner: UUID, val dimension: String, val pages: List<BlockPos>,
                 inventories: List<NonNullList<ItemStack>>) {
        init { require(pages.isNotEmpty() && pages.size == inventories.size) }
        var inventories = inventories
            private set
        internal var transferInFlight = false
        internal var referenceCleared = false
        private var audit: List<AuditSlot>? = null
        var failure: String? = null
            private set
        var failureTick: Long = 0
            private set
        fun empty() = inventories.all { page -> page.all(ItemStack::isEmpty) }
        fun unresolved() = audit != null
        fun auditForSave(): List<AuditSlot>? = audit
        fun beginAudit(slots: List<AuditSlot>, tick: Long) {
            audit = slots.map { AuditSlot(it.source, it.original.copy()) }
            failure = "source transfer incomplete"
            failureTick = tick
        }
        fun failAudit(reason: String, tick: Long) {
            check(unresolved()) { "Cannot quarantine recovery without its original slot snapshot" }
            failure = reason.take(256)
            failureTick = tick
        }
        internal fun publishCredits(credits: List<ItemStack>) {
            check(transferInFlight && unresolved() && empty()) { "Recovery credits must be published exactly once after reconciliation" }
            require(credits.size <= pages.size * 54)
            val projected = List(pages.size) { NonNullList.withSize(54, ItemStack.EMPTY) }
            credits.forEachIndexed { index, stack -> projected[index / 54][index % 54] = stack }
            inventories = projected
        }
        fun clearAudit() { audit = null; failure = null; failureTick = 0 }
    }
    private val storedRecords = linkedMapOf<UUID, Record>()
    val records: Map<UUID, Record> get() = storedRecords
    // Preserve undecodable entries, but never present them as empty, collectable pages.
    private val quarantinedRecords = mutableListOf<CompoundTag>()
    private val receipts = linkedSetOf<UUID>()
    val emptied: Set<UUID> get() = receipts
    // Old receipts have no owner; retain them instead of guessing or risking a double debit.
    private val receiptOwners = hashMapOf<UUID, UUID>()
    private val awaitingReferenceClear = hashMapOf<UUID, MutableSet<UUID>>()

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        records.values.forEach { record ->
            val entry = CompoundTag()
            entry.putUUID("Id", record.id)
            entry.putUUID("Owner", record.owner)
            if (record.referenceCleared) entry.putBoolean("ReferenceCleared", true)
            entry.putString("Dimension", record.dimension)
            val pages = ListTag()
            record.pages.forEachIndexed { index, pos ->
                val page = CompoundTag()
                page.putInt("X", pos.x); page.putInt("Y", pos.y); page.putInt("Z", pos.z)
                ContainerHelper.saveAllItems(page, record.inventories[index])
                pages.add(page)
            }
            entry.put("Pages", pages)
            record.auditForSave()?.let { audit ->
                val originals = ListTag()
                audit.forEach { slot ->
                    val original = CompoundTag()
                    original.putString("Source", slot.source)
                    original.put("Stack", slot.original.save(CompoundTag()))
                    originals.add(original)
                }
                entry.put("Audit", originals)
                entry.putString("Failure", record.failure ?: "unresolved source transfer")
                entry.putLong("FailureTick", record.failureTick)
            }
            list.add(entry)
        }
        quarantinedRecords.forEach { list.add(it.copy()) }
        tag.put("Records", list)
        tag.put("Emptied", ListTag().apply {
            receipts.forEach { id -> add(CompoundTag().also { receipt ->
                receipt.putUUID("Id", id)
                receiptOwners[id]?.let { receipt.putUUID("Owner", it) }
            }) }
        })
        return tag
    }

    internal fun hasReceiptOrRecord(id: UUID) = id in records || id in emptied ||
        quarantinedRecords.any { it.hasUUID("Id") && it.getUUID("Id") == id }

    fun keep(record: Record) {
        store(record)
        setDirty()
    }

    private fun store(record: Record) {
        storedRecords[record.id] = record
        if (!record.referenceCleared) awaitingReferenceClear.getOrPut(record.owner) { linkedSetOf() }.add(record.id)
    }

    internal fun discardRecord(record: Record) {
        if (!storedRecords.remove(record.id, record)) return
        awaitingReferenceClear[record.owner]?.let { ids ->
            ids.remove(record.id)
            if (ids.isEmpty()) awaitingReferenceClear.remove(record.owner)
        }
        setDirty()
    }

    internal fun mayAcknowledge(owner: UUID, persistent: CompoundTag): Boolean {
        val ids = awaitingReferenceClear[owner] ?: return false
        val referenced = recoveryReferences(persistent) ?: return false
        return ids.any { it !in referenced }
    }

    /** Read back the canonical player save. Forge's save event alone does not prove safeReplaceFile succeeded. */
    internal fun acknowledgeSavedPlayer(owner: UUID, live: CompoundTag, saved: CompoundTag) {
        if (!saved.hasUUID("UUID") || saved.getUUID("UUID") != owner || !saved.contains("ForgeData", Tag.TAG_COMPOUND.toInt())) return
        val savedReferences = recoveryReferences(saved.getCompound("ForgeData")) ?: return
        val liveReferences = recoveryReferences(live) ?: return
        val ids = awaitingReferenceClear[owner] ?: return
        val cursor = ids.iterator()
        while (cursor.hasNext()) {
            val id = cursor.next()
            if (id in savedReferences || id in liveReferences) continue
            storedRecords[id]?.takeIf { it.owner == owner }?.let { it.referenceCleared = true }
            if (receiptOwners.remove(id, owner)) receipts.remove(id)
            cursor.remove()
            setDirty()
        }
        if (ids.isEmpty()) awaitingReferenceClear.remove(owner)
    }

    internal fun retireResolved(record: Record) {
        if (!record.empty() || record.unresolved() || record.transferInFlight || !storedRecords.remove(record.id, record)) return
        if (!record.referenceCleared) {
            receipts += record.id
            receiptOwners[record.id] = record.owner
        }
        setDirty()
    }

    fun touch() { setDirty() }
    internal data class Binding(val id: UUID, val page: Int)

    internal fun boundItems(dimension: String, pos: BlockPos, id: UUID?, page: Int): NonNullList<ItemStack>? {
        val record = records[id ?: return null] ?: return null
        if (record.dimension != dimension || record.pages.getOrNull(page) != pos) return null
        return record.inventories.getOrNull(page)
    }

    internal fun nextBinding(dimension: String, pos: BlockPos, currentId: UUID?, currentPage: Int): Binding? {
        val current = boundItems(dimension, pos, currentId, currentPage)
        if (currentId != null && current?.any { !it.isEmpty } == true) return Binding(currentId, currentPage)
        // Multiple pages and recoveries can share the same physical cache.
        for (record in records.values) {
            if (record.dimension != dimension) continue
            val next = record.pages.indices.firstOrNull {
                record.pages[it] == pos && record.inventories[it].any { stack -> !stack.isEmpty }
            } ?: continue
            return Binding(record.id, next)
        }
        return null
    }

    internal fun repairBinding(cache: RecoveryCache.CacheEntity, dimension: String): Boolean {
        if (cache.isRemoved) return false
        val next = nextBinding(dimension, cache.blockPos, cache.recoveryId, cache.page)
        if (next != null) {
            if (next.id != cache.recoveryId || next.page != cache.page) cache.identify(next.id, next.page)
            return true
        }
        val stale = cache.recoveryId
        if (stale != null && boundItems(dimension, cache.blockPos, stale, cache.page) == null) cache.clearBinding(stale)
        return false
    }

    /** No chunk loading. Unexpected missing blocks retain authoritative inventory until repaired. */
    fun retireEmpty(server: MinecraftServer) {
        val visited = hashSetOf<Pair<String, BlockPos>>()
        for (record in records.values.toList()) {
            val key = ResourceLocation.tryParse(record.dimension)?.let {
                ResourceKey.create(Registries.DIMENSION, it)
            } ?: continue
            val level = server.getLevel(key) ?: continue
            record.pages.forEach { pos ->
                if (!visited.add(record.dimension to pos) || !level.hasChunkAt(pos)) return@forEach
                val cache = level.getBlockEntity(pos) as? RecoveryCache.CacheEntity
                if (cache != null) {
                    if (!repairBinding(cache, record.dimension) && records.values.none {
                            it.transferInFlight && it.dimension == record.dimension && pos in it.pages
                        }) level.removeBlock(pos, false)
                    return@forEach
                }
                val next = nextBinding(record.dimension, pos, null, -1) ?: return@forEach
                if (!level.hasChunkAt(pos.below()) || !level.getBlockState(pos).isAir || !level.getBlockState(pos.below())
                        .isFaceSturdy(level, pos.below(), Direction.UP)) return@forEach
                if (level.setBlockAndUpdate(pos, RecoveryCache.BLOCK.get().defaultBlockState()))
                    (level.getBlockEntity(pos) as? RecoveryCache.CacheEntity)?.identify(next.id, next.page)
            }
            // Empty public pages can stop owning a physical shell even when their private
            // debit audit must be retained. Only a resolved record is eligible for a receipt.
            if (record.empty() && !record.unresolved() && record.pages.all(level::hasChunkAt)) retireResolved(record)
        }
    }

    companion object {
        fun get(server: MinecraftServer): RecoveryRecordData = server.overworld().dataStorage.computeIfAbsent(
            { tag -> load(tag) }, { RecoveryRecordData() }, "scout_your_spawn_recoveries")
        private fun recoveryReferences(tag: CompoundTag): Set<UUID>? {
            val references = mutableSetOf<UUID>()
            for (key in listOf(RecoveryCustody.EPISODE, RecoveryCustody.RECOVERY)) {
                if (!tag.contains(key)) continue
                if (!tag.hasUUID(key)) return null
                references.add(tag.getUUID(key))
            }
            return references
        }

        internal fun load(tag: CompoundTag): RecoveryRecordData = RecoveryRecordData().apply {
            val entries = tag.getList("Records", Tag.TAG_COMPOUND.toInt())
            val counts = (0 until entries.size).map { entries.getCompound(it) }.filter { it.hasUUID("Id") }
                .groupingBy { it.getUUID("Id") }.eachCount()
            for (i in 0 until entries.size) {
                val entry = entries.getCompound(i)
                val id = if (entry.hasUUID("Id")) entry.getUUID("Id") else null
                val dimension = entry.getString("Dimension")
                val pageTags = entry.getList("Pages", Tag.TAG_COMPOUND.toInt())
                val pages = (0 until pageTags.size).map { pageTags.getCompound(it) }
                val itemSlots = pages.map(::readablePageSlots)
                if (id == null || counts[id] != 1 || !entry.hasUUID("Owner") || dimension.isBlank() ||
                    ResourceLocation.tryParse(dimension)?.path.isNullOrEmpty() || pages.isEmpty() || itemSlots.any { it == null }) {
                    quarantinedRecords += entry.copy()
                    continue
                }
                val positions = pages.map { BlockPos(it.getInt("X"), it.getInt("Y"), it.getInt("Z")) }
                val inventories = pages.map { page ->
                    NonNullList.withSize(54, ItemStack.EMPTY).also { ContainerHelper.loadAllItems(page, it) }
                }
                // An item from a temporarily absent provider can decode as air. Preserve
                // that raw record for recovery instead of issuing an emptied receipt.
                if (inventories.withIndex().any { (index, page) -> itemSlots[index]!!.any { page[it].isEmpty } }) {
                    quarantinedRecords += entry.copy()
                    continue
                }
                val record = Record(id, entry.getUUID("Owner"), dimension, positions, inventories)
                if (entry.contains("Audit", Tag.TAG_LIST.toInt())) {
                    val auditTags = entry.getList("Audit", Tag.TAG_COMPOUND.toInt())
                    val audit = (0 until auditTags.size).map { slotIndex ->
                        val slot = auditTags.getCompound(slotIndex)
                        AuditSlot(slot.getString("Source"), ItemStack.of(slot.getCompound("Stack")))
                    }
                    record.beginAudit(audit, entry.getLong("FailureTick"))
                    record.failAudit(entry.getString("Failure").ifBlank { "unresolved source transfer" },
                        entry.getLong("FailureTick"))
                }
                record.referenceCleared = entry.getBoolean("ReferenceCleared")
                store(record)
            }
            val savedReceipts = tag.getList("Emptied", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until savedReceipts.size) {
                val entry = savedReceipts.getCompound(i)
                if (!entry.hasUUID("Id")) continue
                val id = entry.getUUID("Id")
                receipts += id
                if (entry.hasUUID("Owner")) {
                    val owner = entry.getUUID("Owner")
                    receiptOwners[id] = owner
                    awaitingReferenceClear.getOrPut(owner) { linkedSetOf() }.add(id)
                }
            }
        }

        internal fun readablePageSlots(page: CompoundTag): Set<Int>? {
            if (listOf("X", "Y", "Z").any { !page.contains(it, Tag.TAG_INT.toInt()) }) return null
            val items = page.get("Items") as? ListTag ?: return null
            if (items.isNotEmpty() && items.elementType != Tag.TAG_COMPOUND) return null
            val slots = linkedSetOf<Int>()
            for (i in 0 until items.size) {
                val stack = items.getCompound(i)
                if (!stack.contains("Slot", Tag.TAG_BYTE.toInt()) || !stack.contains("id", Tag.TAG_STRING.toInt()) ||
                    !stack.contains("Count", Tag.TAG_BYTE.toInt()) || stack.getByte("Count") <= 0 || stack.getString("id").isBlank()) return null
                val slot = stack.getByte("Slot").toInt()
                if (slot !in 0 until 54 || !slots.add(slot)) return null
            }
            return slots
        }
    }
}
