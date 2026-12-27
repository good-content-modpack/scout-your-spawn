package com.goodcontent.scoutyourspawn.kit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KitGrantPackingTest {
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

    @Test fun `packing preserves tagged identity and reserves legal spillover slots`() {
        val first = ItemStack(Items.STONE, 63).apply { orCreateTag.putString("fixture", "same") }
        val different = ItemStack(Items.STONE, 1).apply { orCreateTag.putString("fixture", "different") }
        val input = first.copyWithCount(3)
        val slots = mutableListOf(first.copy(), different.copy(), ItemStack.EMPTY)
        assertTrue(KitApplicator.packInventory(slots, input, 64))
        assertEquals(listOf(64, 1, 2), slots.map { it.count })
        assertEquals("same", slots[2].tag?.getString("fixture"))
        assertTrue(ItemStack.matches(different, slots[1]))
        assertEquals(3, input.count)
    }

    @Test fun `full proposed inventory rejects grant without replacing any stack`() {
        val full = mutableListOf(ItemStack(Items.STONE, 64), ItemStack(Items.SHIELD, 1))
        val original = full.map(ItemStack::copy)
        assertFalse(KitApplicator.packInventory(full, ItemStack(Items.STONE, 1), 64))
        assertTrue(full.zip(original).all { (a, b) -> ItemStack.matches(a, b) })
    }
}
