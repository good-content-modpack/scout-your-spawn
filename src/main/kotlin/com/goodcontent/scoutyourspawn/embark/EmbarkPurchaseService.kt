package com.goodcontent.scoutyourspawn.embark

import com.goodcontent.scoutyourspawn.kit.KitItem

object EmbarkPurchaseService {
    const val SELECTION_ID: String = "embark_points"
    internal const val MAX_SELECTION_ID_LENGTH = 128
    internal const val MAX_PURCHASE_ENTRIES = 256
    internal const val MAX_MATERIALIZED_GRANTS = 256
    internal const val MAX_GRANTED_ITEMS = 4_096

    fun validate(settings: EmbarkSettings, purchases: List<EmbarkPurchase>): EmbarkPurchaseResult {
        require(settings.mode == SelectionMode.EMBARK_POINTS) { "Embark purchases are only valid in embark_points mode" }
        require(purchases.isNotEmpty()) { "Select at least one embark item before beginning" }
        require(purchases.size <= MAX_PURCHASE_ENTRIES) { "Too many distinct embark purchases" }

        val poolById = settings.items.associateBy { it.id }
        val quantitiesById = linkedMapOf<String, Int>()

        purchases.forEach { purchase ->
            val id = purchase.itemId.trim()
            require(id.isNotBlank() && id.length <= MAX_SELECTION_ID_LENGTH) { "Invalid embark purchase item id" }
            require(purchase.quantity > 0) { "Embark purchase '$id' must have a positive quantity" }
            require(quantitiesById.put(id, purchase.quantity) == null) {
                "Embark purchase '$id' was submitted more than once"
            }
        }

        var totalCost = 0L
        var totalGrants = 0L
        var totalItems = 0L
        val validated = mutableListOf<Pair<EmbarkPoolItem, Int>>()

        quantitiesById.forEach { (id, quantity) ->
            val poolItem = poolById[id] ?: throw IllegalArgumentException("Embark item '$id' is not in the configured pool")
            require(quantity <= poolItem.maxPurchases) {
                "Embark item '${poolItem.title}' can only be purchased ${poolItem.maxPurchases} time(s)"
            }

            totalCost += poolItem.cost.toLong() * quantity.toLong()
            require(totalCost <= settings.pointQuota) {
                "Embark purchases cost $totalCost point(s), but only ${settings.pointQuota} are available"
            }

            totalGrants += quantity.toLong()
            totalItems += poolItem.count.toLong() * quantity
            require(totalGrants <= MAX_MATERIALIZED_GRANTS && totalItems <= MAX_GRANTED_ITEMS) {
                "Embark selection exceeds the total grant limit ($MAX_MATERIALIZED_GRANTS grants, $MAX_GRANTED_ITEMS items)."
            }
            validated += poolItem to quantity
        }

        // Expand only after all entries and cumulative limits have been validated.
        val selectedItems = buildList(totalGrants.toInt()) {
            validated.forEach { (poolItem, quantity) ->
                repeat(quantity) { add(KitItem(item = poolItem.item, count = poolItem.count, slot = poolItem.slot)) }
            }
        }
        return EmbarkPurchaseResult(
            selectedItems = selectedItems,
            totalCost = totalCost.toInt(),
            remainingPoints = settings.pointQuota - totalCost.toInt()
        )
    }
}
