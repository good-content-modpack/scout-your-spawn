package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.kit.KitSlotTarget
import com.goodcontent.scoutyourspawn.embark.EmbarkPoolItem
import net.minecraft.world.entity.EquipmentSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelectionGeometryTest {
    @Test fun `class locks and coordinates have their own space at both short heights`() {
        for (height in listOf(240, 360)) for (width in listOf(320, 427, 760)) {
            val layout = ClassSelectionGeometry.at(width, height)
            assertTrue(layout.usable, "$width×$height")
            assertTrue(layout.classes.bottom < layout.statusY)
            assertTrue(layout.detail.bottom < layout.statusY)
            for (panel in listOfNotNull(layout.detail, layout.preview)) assertTrue(panel.contentTop >= panel.top + 19)
            assertTrue(layout.statusY + 30 < layout.actionTop)
            assertTrue(layout.action(4).y + 20 < height)
            if (width < 450) assertNull(layout.preview) else assertNotNull(layout.preview)
            for (index in 0 until 5) {
                val button = layout.action(index)
                assertTrue(button.x >= 14 && button.x + button.width <= width - 14)
            }
        }
    }

    @Test fun `class and item pages stay clear of both panel edges and footers`() {
        for ((width, height) in listOf(320 to 240, 427 to 240, 700 to 360)) {
            val geometry = ClassSelectionGeometry.at(width, height)
            val classes = geometry.classes
            assertTrue(classes.contentTop + (geometry.classCapacity - 1) * 24 + 20 <= classes.navY)
            val selected = 8
            val page = ClassSelectionGeometry.pageFor(selected, geometry.classCapacity)
            assertTrue(selected in page * geometry.classCapacity until (page + 1) * geometry.classCapacity)
            assertTrue(page <= ClassSelectionGeometry.lastPage(9, geometry.classCapacity))
            val grid = geometry.grid
            for (index in 0 until grid.capacity) {
                assertTrue(grid.x(index) + 28 <= geometry.detail.x + geometry.detail.width)
                assertTrue(grid.y(index) + 28 <= geometry.detail.navY)
            }
            assertTrue(ClassSelectionGeometry.lastPage(grid.capacity + 1, grid.capacity) > 0)
        }
    }

    @Test fun `embark slots and prices fit 320 and 426 widths with filter and navigation reserved`() {
        for (width in listOf(320, 426, 760)) {
            val layout = EmbarkGeometry.at(width, 240)
            assertTrue(layout.usable)
            assertEquals(if (width < 430) 1 else 2, layout.columns)
            assertTrue(layout.filterTop >= layout.top + 50)
            assertTrue(layout.itemTop > layout.filterTop + 20)
            for (index in 0 until layout.capacity) {
                val cell = layout.cell(index)
                assertTrue(cell.controlX > cell.x + 22)
                assertTrue(cell.textWidth >= 40)
                assertTrue(cell.controlX + 38 <= cell.x + cell.width)
                assertTrue(cell.y + EmbarkGeometry.ROW_HEIGHT < layout.pageY)
            }
            assertEquals((12 - 1) / layout.capacity, layout.maxPage(12))
            assertEquals((13 - 1) / layout.capacity, layout.maxPage(13))
            assertEquals(0, layout.maxPage(1))
        }
        val tall = EmbarkGeometry.at(760, 600)
        val short = EmbarkGeometry.at(320, 240)
        assertTrue(tall.capacity > short.capacity)
        assertEquals(0, tall.maxPage(13))
        assertTrue(short.maxPage(13) > 0)
    }

    @Test fun `compact embark summary fits above buttons without clipping the header`() {
        val compact = EmbarkGeometry.at(320, 240)
        assertTrue(compact.compactSummary)
        assertTrue(compact.summaryTop >= compact.top + 19)
        for (row in 0..2) assertTrue(compact.summaryFits(compact.summaryTop + row * 12, 9))
        assertTrue(compact.summaryBottom < compact.actionTop)
        assertTrue(!compact.summaryFits(compact.actionTop, 9))
    }

    @Test fun `embark category collisions have distinct identity and previews cache misses per catalog`() {
        fun item(id: String, category: String) = EmbarkPoolItem(id, id, category, "", "minecraft:stick", 1, 1, 2, null)
        val entries = listOf(item("a", "Recommended"), item("b", "All"), item("c", "Food"), item("d", " food "))
        var resolved = 0
        val view = EmbarkCatalogView(entries, listOf("d"), 2) { resolved++; "empty" }
        assertEquals(listOf("recommended", "all", "category:recommended", "category:all", "category:food"), view.filters.map { it.id })
        assertEquals("Category: All", view.filters[3].label)
        assertEquals(listOf("c", "d"), view.filtered("category:food").map { it.id })
        assertEquals(listOf("d", "a"), view.filtered("recommended").map { it.id })
        assertTrue(view.filtered("recommended") === view.filtered("recommended"))
        repeat(5) { assertEquals("empty", view.preview(entries[0])) }
        assertEquals(1, resolved)
        EmbarkCatalogView(entries, listOf("d"), 2) { resolved++; "new" }.preview(entries[0])
        assertEquals(2, resolved)
    }

    @Test fun `duplicate helmet and offhand preview keeps the first compatible entry`() {
        val helmet = KitSlotTarget.Armor(EquipmentSlot.HEAD)
        val slots = listOf(helmet, helmet, KitSlotTarget.Offhand, KitSlotTarget.Offhand, KitSlotTarget.Hotbar(0))
        assertEquals(mapOf(EquipmentSlot.HEAD to 0, EquipmentSlot.OFFHAND to 2, EquipmentSlot.MAINHAND to 4), previewEquipmentIndices(slots))
    }

    @Test fun `cached model prefers slot zero then first hotbar then inventory`() {
        val items = listOf(KitSlotTarget.Inventory, KitSlotTarget.Hotbar(7), KitSlotTarget.Offhand, KitSlotTarget.Hotbar(0))
        assertEquals(3, previewMainHandIndex(items))
        assertEquals(1, previewMainHandIndex(items.take(3)))
        assertEquals(0, previewMainHandIndex(items.take(1)))
        assertEquals(-1, previewMainHandIndex(listOf(KitSlotTarget.Offhand)))
    }
}
