package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.server.Bootstrap
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryRecordValidationTest {
    @BeforeTest fun bootstrap() {
        SharedConstants.tryDetectVersion()
        try {
            Bootstrap.bootStrap()
        } catch (error: ExceptionInInitializerError) {
            if (generateSequence<Throwable>(error) { it.cause }.none {
                it is NoSuchMethodException && it.message?.startsWith("net.minecraftforge.network.NetworkEvent") == true
            }) throw error
        }
    }

    @Test fun `missing inventory is quarantined as raw data rather than exposed as collected`() {
        val id = UUID.randomUUID()
        val page = CompoundTag().apply { putInt("X", 0); putInt("Y", 71); putInt("Z", -4) }
        val record = CompoundTag().apply {
            putUUID("Id", id)
            putUUID("Owner", UUID.randomUUID())
            putString("Dimension", "minecraft:overworld")
            put("Pages", ListTag().apply { add(page) })
        }
        val saved = CompoundTag().apply { put("Records", ListTag().apply { add(record) }) }
        val data = RecoveryRecordData.load(saved)
        assertFalse(data.records.containsKey(id))
        assertFalse(id in data.emptied)
        assertNull(data.boundItems("minecraft:overworld", BlockPos(0, 71, -4), id, 0))
        assertEquals(saved.get("Records"), data.save(CompoundTag()).get("Records"))
        assertNull(RecoveryRecordData.readablePageSlots(page))
        page.put("Items", ListTag())
        assertEquals(emptySet(), RecoveryRecordData.readablePageSlots(page))
    }

    private fun playerSave(owner: UUID, persistent: CompoundTag = CompoundTag()) = CompoundTag().apply {
        putUUID("UUID", owner)
        put("ForgeData", persistent)
    }

    private fun record(owner: UUID) = RecoveryRecordData.Record(UUID.randomUUID(), owner, "minecraft:overworld",
        listOf(BlockPos(3, 70, 6)), listOf(NonNullList.withSize(54, ItemStack.EMPTY)))

    @Test fun `offline receipt survives restart until the matching owner saves both references clear`() {
        val owner = UUID.randomUUID()
        val record = record(owner)
        val data = RecoveryRecordData().apply { keep(record); retireResolved(record) }
        val reloaded = RecoveryRecordData.load(data.save(CompoundTag()))
        val receipt = record.id
        val empty = CompoundTag()
        val pending = CompoundTag().apply { putUUID(RecoveryCustody.EPISODE, receipt) }
        val invalid = CompoundTag().apply { putString(RecoveryCustody.EPISODE, "bad tag") }
        assertTrue(reloaded.hasReceiptOrRecord(receipt))
        assertFalse(reloaded.mayAcknowledge(owner, pending))
        reloaded.acknowledgeSavedPlayer(owner, empty, playerSave(owner, pending))
        reloaded.acknowledgeSavedPlayer(owner, pending, playerSave(owner))
        reloaded.acknowledgeSavedPlayer(owner, empty, playerSave(UUID.randomUUID()))
        reloaded.acknowledgeSavedPlayer(owner, empty, playerSave(owner, invalid))
        assertTrue(reloaded.hasReceiptOrRecord(receipt))
        assertFalse(reloaded.isDirty)
        assertTrue(reloaded.mayAcknowledge(owner, empty))
        reloaded.acknowledgeSavedPlayer(owner, empty, playerSave(owner))
        assertFalse(reloaded.hasReceiptOrRecord(receipt))
        assertTrue(reloaded.isDirty)
        assertFalse(RecoveryRecordData.load(reloaded.save(CompoundTag())).hasReceiptOrRecord(receipt))
    }

    @Test fun `recovery emptied long after a saved clear needs no receipt`() {
        val owner = UUID.randomUUID()
        val record = record(owner)
        record.inventories.single()[0] = ItemStack(Items.DIAMOND)
        val data = RecoveryRecordData().apply { keep(record) }
        data.acknowledgeSavedPlayer(owner, CompoundTag(), playerSave(owner))
        val reloaded = RecoveryRecordData.load(data.save(CompoundTag()))
        val active = assertNotNull(reloaded.records[record.id])
        assertTrue(active.referenceCleared)
        active.inventories.single()[0] = ItemStack.EMPTY
        reloaded.retireResolved(active)
        assertFalse(reloaded.hasReceiptOrRecord(record.id))
    }

    @Test fun `anonymous old receipts stay intact instead of assuming the wrong owner`() {
        val id = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val tag = CompoundTag().apply { put("Emptied", ListTag().apply { add(CompoundTag().apply { putUUID("Id", id) }) }) }
        val data = RecoveryRecordData.load(tag)
        assertFalse(data.mayAcknowledge(owner, CompoundTag()))
        data.acknowledgeSavedPlayer(owner, CompoundTag(), playerSave(owner))
        assertTrue(data.hasReceiptOrRecord(id))
    }

    @Test fun `repair keeps an occupied binding and moves a stale or drained shell to confirmed gear`() {
        val pos = BlockPos(3, 70, 6)
        val dimension = "minecraft:overworld"
        val owner = UUID.randomUUID()
        fun record(count: Int) = RecoveryRecordData.Record(UUID.randomUUID(), owner, dimension, listOf(pos),
            listOf(NonNullList.withSize(54, ItemStack.EMPTY).apply { this[0] = ItemStack(Items.DIAMOND, count) }))
        val first = record(3)
        val second = record(2)
        val data = RecoveryRecordData().apply { keep(first); keep(second) }
        assertEquals(RecoveryRecordData.Binding(second.id, 0), data.nextBinding(dimension, pos, second.id, 0))
        assertNull(data.boundItems(dimension, pos, second.id, 130))
        assertNull(data.boundItems("minecraft:the_nether", pos, second.id, 0))
        assertNull(data.boundItems(dimension, pos.east(), second.id, 0))
        first.beginAudit(listOf(RecoveryRecordData.AuditSlot("fixture:0", ItemStack(Items.DIAMOND, 4))), 3)
        first.inventories.single()[0] = ItemStack.EMPTY
        val reloaded = RecoveryRecordData.load(data.save(CompoundTag()))
        val binding = RecoveryRecordData.Binding(second.id, 0)
        assertEquals(binding, reloaded.nextBinding(dimension, pos, first.id, 0))
        assertEquals(binding, reloaded.nextBinding(dimension, pos, second.id, 130))
        assertEquals(binding, reloaded.nextBinding(dimension, pos, UUID.randomUUID(), 0))
        assertEquals(true, reloaded.records[first.id]?.unresolved())
        assertFalse(first.id in reloaded.emptied)
    }
}
