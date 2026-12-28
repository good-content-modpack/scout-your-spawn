package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.client.ClassSelectionState
import com.goodcontent.scoutyourspawn.client.PendingRespawnSelection
import com.goodcontent.scoutyourspawn.embark.EmbarkPoolItem
import com.goodcontent.scoutyourspawn.embark.EmbarkSettings
import com.goodcontent.scoutyourspawn.embark.SelectionData
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.kit.ClassKit
import com.goodcontent.scoutyourspawn.kit.KitItem
import com.google.gson.Gson
import kotlin.test.*

class CatalogWireTest {
    private val gson = Gson()
    private val supply = EmbarkPoolItem("rope", "Rope", null, "", "minecraft:string", 1, 6, 1, "inventory")
    private val kit = ClassKit("scout", "Scout", "Travel", "Try it", listOf(KitItem("minecraft:string")))

    @Test fun `malformed same-mode data leaves the entire usable snapshot intact`() {
        val state = ClassSelectionState
        state.reset()
        try {
            val effective = SelectionData(SelectionMode.CLASS, listOf(kit), EmbarkSettings(SelectionMode.CLASS, 0, emptyList()))
            assertTrue(SyncClassesPacket.fromSelectionData(true, effective).applyToClient())
            state.lockedClassId = kit.id
            val site = PendingRespawnSelection("minecraft:overworld", 10, 70, 12)
            state.lockedRespawn = site
            for (json in listOf("[null]", "[{}]", "null", "[{\"id\":\"scout\",\"items\":[null]}]")) {
                assertFalse(SyncClassesPacket(true, "class", 0, json, "[]").applyToClient())
                assertEquals(listOf(kit), state.kits)
                assertEquals(kit.id, state.lockedClassId)
                assertEquals(site, state.lockedRespawn)
            }
            assertFalse(SyncClassesPacket(true, "embark_points", 12, "[]", "[null]").applyToClient())
            assertEquals(SelectionMode.CLASS, state.selectionMode)
            assertEquals(site, state.lockedRespawn)
        } finally {
            state.reset()
        }
    }

    @Test fun `actual encoded class and Embark fields honor UTF bounds and omit dormant data`() {
        fun pad(serializedEmpty: String, text: String) = text.repeat((CatalogWire.UTF_CHARS - serializedEmpty.length) / 2) +
            "é".repeat((CatalogWire.UTF_CHARS - serializedEmpty.length) % 2)
        val baseClass = kit.copy(description = "")
        val classText = pad(gson.toJson(listOf(baseClass)), "\"") // escaped quote adds two serialized chars
        val classKit = baseClass.copy(description = classText)
        assertEquals(CatalogWire.UTF_CHARS, gson.toJson(listOf(classKit)).length)
        val classData = SelectionData(SelectionMode.CLASS, listOf(classKit), EmbarkSettings(SelectionMode.CLASS, 0, emptyList()))
        SyncClassesPacket.fromSelectionData(true, classData)
        val hugeClass = classKit.copy(description = classText + "é")
        assertFailsWith<IllegalArgumentException> { SyncClassesPacket.fromSelectionData(true, classData.copy(kits = listOf(hugeClass))) }

        val remaining = CatalogWire.UTF_CHARS - gson.toJson(listOf(supply)).length
        val costly = supply.copy(blurb = "漢".repeat(remaining))
        val settings = EmbarkSettings(SelectionMode.EMBARK_POINTS, 6, listOf(costly))
        val data = SelectionData(SelectionMode.EMBARK_POINTS, listOf(hugeClass), settings)
        assertEquals(CatalogWire.UTF_CHARS, gson.toJson(settings.items).length)
        SyncClassesPacket.fromSelectionData(true, data) // oversized inactive classes omitted
        val over = data.copy(embarkSettings = settings.copy(items = listOf(costly.copy(blurb = costly.blurb + "漢"))))
        assertFailsWith<IllegalArgumentException> { SyncClassesPacket.fromSelectionData(true, over) }
        SyncClassesPacket.fromSelectionData(false, over) // neither dormant field is sent
    }

    @Test fun `effective Embark pool requires a legal affordable registered selection`() {
        val settings = EmbarkSettings(SelectionMode.EMBARK_POINTS, 5, listOf(supply))
        assertFailsWith<IllegalArgumentException> { SelectionDataRepository.effectiveEmbarkPool(settings) { true } }
        val active = settings.copy(pointQuota = 6)
        assertFailsWith<IllegalArgumentException> { SelectionDataRepository.effectiveEmbarkPool(active) { false } }
        val optional = supply.copy(id = "optional", item = "missing:modded_item")
        assertEquals(listOf(supply), SelectionDataRepository.effectiveEmbarkPool(active.copy(items = listOf(supply, optional))) {
            it.id != "optional"
        }.items)
        val dormant = settings.copy(mode = SelectionMode.NONE, items = listOf(optional))
        assertSame(dormant, SelectionDataRepository.effectiveEmbarkPool(dormant) { fail("dormant catalog was resolved") })
    }
}
