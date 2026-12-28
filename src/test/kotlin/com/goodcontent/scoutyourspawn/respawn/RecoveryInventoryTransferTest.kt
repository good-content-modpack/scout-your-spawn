package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RecoveryInventoryTransferTest {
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

    @Test fun `unstable provider before debit leaves even the first slot untouched`() {
        val owner = Any()
        val stack = ItemStack(Items.DIAMOND, 4)
        var clears = 0
        val slot = RecoverySource("fixture:0", owner, stack.copy(), { stack }) { clears++ }
        val outcome = reconcileRecoveryTransfer(listOf(slot), { listOf(slot.copy(owner = Any())) })
        assertFalse(outcome.complete)
        assertTrue(outcome.stacks.isEmpty())
        assertEquals(0, clears)
        assertEquals(TransferOutcome.UNCHANGED, outcome.outcome)
    }

    @Test fun `a transient provider outage after debit retries only the read`() {
        val owner = Any()
        var stack = ItemStack(Items.DIAMOND, 4)
        var clears = 0
        var reads = 0
        fun enumerate() = listOf(RecoverySource("fixture:0", owner, stack.copy(), { stack }) {
            clears++
            stack = ItemStack.EMPTY
        })
        val outcome = reconcileRecoveryTransfer(enumerate(), {
            if (++reads == 2) error("temporary provider outage")
            enumerate()
        })
        assertTrue(outcome.complete)
        assertEquals(1, clears)
        assertEquals(3, reads)
        assertEquals(4, outcome.stacks.single().count)
    }

    @Test fun `relocation followed by throwing comparison exposes no staged credits`() {
        val slots = mutableListOf(ItemStack(Items.DIAMOND, 2), ItemStack(Items.EMERALD, 3), ItemStack.EMPTY)
        fun enumerate() = slots.indices.map { i ->
            RecoverySource("fixture:$i", slots, slots[i].copy(), { slots[i] }) {
                if (i == 1) slots[2] = slots[i]
                slots[i] = ItemStack.EMPTY
            }
        }
        val outcome = reconcileRecoveryTransfer(enumerate(), ::enumerate) { original, remaining ->
            if (original.`is`(Items.EMERALD)) error("late comparison failure after diamond reconciliation")
            ItemStack.isSameItemSameTags(original, remaining)
        }
        assertFalse(outcome.complete)
        assertNotNull(outcome.failure)
        assertTrue(outcome.stacks.isEmpty(), "even the previously reconciled diamond count must remain private")
        assertEquals(3, slots[2].count)
    }

    @Test fun `replacement handler and added slot are quarantined despite empty original slot reads`() {
        for (replaceHandler in listOf(true, false)) {
            var current = mutableListOf(ItemStack(Items.EMERALD, 2))
            fun enumerate(): List<RecoverySource> {
                val installed = current
                return installed.indices.map { i ->
                    RecoverySource("fixture:$i", installed, installed[i].copy(), { installed[i] }) {
                        val moved = installed[i]
                        installed[i] = ItemStack.EMPTY
                        if (replaceHandler) current = mutableListOf(moved)
                        else installed += moved
                    }
                }
            }
            val outcome = reconcileRecoveryTransfer(enumerate(), ::enumerate)
            assertFalse(outcome.complete)
            assertTrue(outcome.stacks.isEmpty())
            assertEquals(2, current.sumOf { it.count })
            assertEquals(TransferOutcome.UNRESOLVED, outcome.outcome)
        }
    }

    @Test fun `a fully reconciled deficit may be credited after a setter throws but never marked complete`() {
        val installed = mutableListOf(ItemStack(Items.DIAMOND, 2))
        fun enumerate() = listOf(RecoverySource("fixture:0", installed, installed[0].copy(), { installed[0] }) {
            installed[0] = ItemStack.EMPTY
            error("setter changed slot before throwing")
        })
        val outcome = reconcileRecoveryTransfer(enumerate(), ::enumerate)
        assertFalse(outcome.complete)
        assertNotNull(outcome.failure)
        assertEquals(TransferOutcome.PARTIAL, outcome.outcome)
        assertEquals(2, outcome.stacks.single().count)
        assertTrue(installed.single().isEmpty)
    }
}
