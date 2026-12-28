package com.goodcontent.scoutyourspawn.network

import com.goodcontent.scoutyourspawn.embark.EmbarkPoolItem
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.kit.ClassKit
import com.goodcontent.scoutyourspawn.kit.KitItem
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

internal object CatalogWire {
    const val UTF_CHARS = 32767
    private const val UTF_BYTES = UTF_CHARS * 3

    data class Snapshot(val mode: SelectionMode, val quota: Int, val kits: List<ClassKit>, val supplies: List<EmbarkPoolItem>)

    fun requireFits(json: String, label: String) {
        require(json.length <= UTF_CHARS && json.toByteArray(Charsets.UTF_8).size <= UTF_BYTES) {
            "$label exceeds the $UTF_CHARS-character selection sync field"
        }
    }

    fun decode(active: Boolean, modeName: String, quota: Int, kitJson: String, supplyJson: String): Snapshot {
        val mode = requireNotNull(SelectionMode.entries.firstOrNull { it.wireName == modeName && it != SelectionMode.PROGRESSION })
        require(quota >= 0)
        val kits = array(kitJson, "class catalog").map { row ->
            val kit = row as? JsonObject ?: error("Expected class kit object")
            val items = kit.get("items") as? JsonArray ?: error("Expected class item array")
            require(items.size() > 0)
            ClassKit(kit.id(), kit.text("title"), kit.text("blurb"), kit.text("description"), items.map { raw ->
                val item = raw as? JsonObject ?: error("Expected class item object")
                KitItem(item.text("item"), item.positive("count"), item.optionalText("slot"))
            })
        }
        val supplies = array(supplyJson, "Embark catalog").map { row ->
            val item = row as? JsonObject ?: error("Expected Embark item object")
            EmbarkPoolItem(item.id(), item.text("title"), item.optionalText("category"), item.text("blurb"),
                item.text("item"), item.positive("count"), item.positive("cost"), item.positive("maxPurchases"), item.optionalText("slot"))
        }
        require(kits.distinctBy(ClassKit::id).size == kits.size && supplies.distinctBy(EmbarkPoolItem::id).size == supplies.size)
        when (if (active) mode else SelectionMode.NONE) {
            SelectionMode.CLASS -> require(kits.isNotEmpty() && supplies.isEmpty())
            SelectionMode.EMBARK_POINTS -> require(kits.isEmpty() && supplies.any { it.cost <= quota && it.count <= EmbarkPurchaseService.MAX_GRANTED_ITEMS })
            SelectionMode.NONE -> require(kits.isEmpty() && supplies.isEmpty())
            SelectionMode.PROGRESSION -> error("Progression must be resolved by the server")
        }
        return Snapshot(mode, quota, kits, supplies)
    }

    private fun array(raw: String, label: String): JsonArray {
        requireFits(raw, label)
        return JsonParser.parseString(raw) as? JsonArray ?: error("Expected $label array")
    }

    private fun JsonObject.id(): String = text("id").also { require(it.isNotBlank() && it.length <= EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH) }
    private fun JsonObject.text(field: String): String = requireNotNull(optionalText(field)) { "Missing $field" }
    private fun JsonObject.optionalText(field: String): String? {
        val value = get(field) ?: return null
        if (value.isJsonNull) return null
        require(value is JsonPrimitive && value.isString) { "Expected string $field" }
        return value.asString
    }
    private fun JsonObject.positive(field: String): Int {
        val number = get(field) as? JsonPrimitive ?: error("Missing $field")
        require(number.isNumber) { "Expected number $field" }
        return number.asBigDecimal.intValueExact().also { require(it > 0) }
    }
}
