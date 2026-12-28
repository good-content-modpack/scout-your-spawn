package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.embark.EmbarkPoolItem
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchase
import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.kit.ClassKit
import kotlin.random.Random

typealias PendingRespawnSelection = com.goodcontent.scoutyourspawn.respawn.PersonalRespawnPoint

object ClassSelectionState {
    private const val MAX_EXACT_RANDOMIZE_POINTS = 256
    private const val MAX_EXACT_RANDOMIZE_STEPS = 131_072L
    private data class Choice(val item: EmbarkPoolItem?, val previous: Choice?, val items: Int)

    var activeInCurrentWorld: Boolean = false
    var selectionMode: SelectionMode = SelectionMode.NONE
    var kits: List<ClassKit> = emptyList()
    var embarkItems: List<EmbarkPoolItem> = emptyList()
    var pointQuota: Int = 0
    var promptOpen: Boolean = false
    var selectionRequired: Boolean = false
    var reselectingSpawn: Boolean = false
    internal var previewClassId: String? = null
    var lockedClassId: String? = null
    var lockedRespawn: PendingRespawnSelection? = null
    var noticeText: String? = null
    var noticeTicksRemaining: Int = 0
    val embarkPurchases: MutableMap<String, Int> = linkedMapOf()

    fun clearPendingLocks() {
        lockedClassId = null
        lockedRespawn = null
        embarkPurchases.clear()
    }

    internal fun replaceKits(newKits: List<ClassKit>) {
        kits = newKits
        if (lockedClassId != null && !isAvailableClass(lockedClassId.orEmpty())) lockedClassId = null
    }

    internal fun isAvailableClass(id: String): Boolean = id.isNotBlank() &&
        id.length <= EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH && kits.any { it.id == id }

    internal fun canBeginLockedClass(): Boolean = activeInCurrentWorld && selectionRequired &&
        selectionMode == SelectionMode.CLASS && lockedRespawn != null && lockedClassId?.let(::isAvailableClass) == true

    fun showNotice(message: String) {
        noticeText = message
        noticeTicksRemaining = 200
    }

    internal fun tickNotice(hudVisible: Boolean) {
        if (!hudVisible || noticeTicksRemaining <= 0) return
        if (--noticeTicksRemaining == 0) noticeText = null
    }

    fun hasSelectionOptions(): Boolean = when (selectionMode) {
        SelectionMode.NONE -> true
        SelectionMode.CLASS -> kits.isNotEmpty()
        SelectionMode.EMBARK_POINTS -> canRandomizeEmbarkPurchases()
        SelectionMode.PROGRESSION -> false
    }

    fun selectedEmbarkPurchases(): List<EmbarkPurchase> =
        embarkItems.mapNotNull { item ->
            val quantity = embarkPurchases[item.id] ?: return@mapNotNull null
            if (quantity > 0) EmbarkPurchase(item.id, quantity) else null
        }

    private fun spentEmbarkPointsExact(): Long =
        embarkItems.sumOf { item -> (embarkPurchases[item.id] ?: 0).toLong() * item.cost }

    fun spentEmbarkPoints(): Int = spentEmbarkPointsExact().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    fun remainingEmbarkPoints(): Int = (pointQuota - spentEmbarkPointsExact())
        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    fun canPurchase(item: EmbarkPoolItem): Boolean {
        if (embarkItems.none { it == item }) return false
        val current = embarkPurchases[item.id] ?: 0
        val usedGrants = embarkPurchases.values.sumOf { it.toLong() }
        val usedItems = embarkItems.sumOf { (embarkPurchases[it.id] ?: 0).toLong() * it.count }
        return current < item.maxPurchases && validItem(item) && remainingEmbarkPoints() >= item.cost &&
            usedGrants < EmbarkPurchaseService.MAX_MATERIALIZED_GRANTS && usedItems + item.count <= EmbarkPurchaseService.MAX_GRANTED_ITEMS
    }

    fun addEmbarkPurchase(item: EmbarkPoolItem) {
        if (!canPurchase(item)) return
        embarkPurchases[item.id] = (embarkPurchases[item.id] ?: 0) + 1
    }

    fun removeEmbarkPurchase(item: EmbarkPoolItem) {
        if (embarkItems.none { it == item }) return
        val current = embarkPurchases[item.id] ?: return
        if (current <= 1) {
            embarkPurchases.remove(item.id)
        } else {
            embarkPurchases[item.id] = current - 1
        }
    }

    private fun validItem(item: EmbarkPoolItem): Boolean = item.id.isNotBlank() &&
        item.id.length <= EmbarkPurchaseService.MAX_SELECTION_ID_LENGTH && item.cost > 0 &&
        item.count in 1..EmbarkPurchaseService.MAX_GRANTED_ITEMS && item.maxPurchases > 0

    private fun quantityLimit(item: EmbarkPoolItem, points: Int, grants: Int, items: Int): Int =
        if (!validItem(item)) 0 else minOf(item.maxPurchases, points / item.cost, grants, items / item.count)

    fun canRandomizeEmbarkPurchases(): Boolean = pointQuota > 0 && embarkItems.any { validItem(it) && it.cost <= pointQuota }

    fun randomizeEmbarkPurchases(random: Random = Random.Default): Int {
        embarkPurchases.clear()
        if (!canRandomizeEmbarkPurchases()) return 0
        val grantLimit = EmbarkPurchaseService.MAX_MATERIALIZED_GRANTS
        val itemLimit = EmbarkPurchaseService.MAX_GRANTED_ITEMS
        val candidates = embarkItems.filter { validItem(it) && it.cost <= pointQuota }.distinctBy { it.id }.shuffled(random)
        val units = candidates.sumOf { quantityLimit(it, pointQuota, grantLimit, itemLimit).toLong() }
        if (pointQuota > MAX_EXACT_RANDOMIZE_POINTS || units * pointQuota > MAX_EXACT_RANDOMIZE_STEPS) {
            // Large or densely populated custom budgets use a bounded random fill instead
            // of allocating or iterating in proportion to the configured point quota.
            var points = pointQuota
            var grants = grantLimit
            var items = itemLimit
            for (item in candidates) {
                val quantity = quantityLimit(item, points, grants, items)
                if (quantity == 0) continue
                embarkPurchases[item.id] = quantity
                points -= quantity * item.cost
                grants -= quantity
                items -= quantity * item.count
                if (points == 0 || grants == 0 || items == 0) break
            }
            return pointQuota - points
        }

        val paths = arrayOfNulls<Choice>(pointQuota + 1)
        paths[0] = Choice(null, null, 0)
        for (item in candidates) {
            repeat(quantityLimit(item, pointQuota, grantLimit, itemLimit)) {
                for (spent in pointQuota - item.cost downTo 0) {
                    val previous = paths[spent] ?: continue
                    val grantedItems = previous.items + item.count
                    if (grantedItems > itemLimit) continue
                    val nextSpent = spent + item.cost
                    val existing = paths[nextSpent]
                    if (existing == null || grantedItems < existing.items || (grantedItems == existing.items && random.nextBoolean())) {
                        paths[nextSpent] = Choice(item, previous, grantedItems)
                    }
                }
            }
        }
        val targetSpend = (pointQuota downTo 1).firstOrNull { paths[it] != null } ?: return 0
        var choice = paths[targetSpend]
        while (choice != null) {
            val item = choice.item ?: break
            embarkPurchases[item.id] = (embarkPurchases[item.id] ?: 0) + 1
            choice = choice.previous
        }
        return targetSpend
    }

    fun reconcileEmbarkPurchases() {
        val poolById = embarkItems.associateBy { it.id }
        var points = pointQuota.coerceAtLeast(0)
        var grants = EmbarkPurchaseService.MAX_MATERIALIZED_GRANTS
        var items = EmbarkPurchaseService.MAX_GRANTED_ITEMS
        val iterator = embarkPurchases.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val item = poolById[entry.key]
            val quantity = if (item == null) 0 else minOf(entry.value, quantityLimit(item, points, grants, items))
            if (quantity <= 0 || item == null) {
                iterator.remove()
                continue
            }
            entry.setValue(quantity)
            points -= quantity * item.cost
            grants -= quantity
            items -= quantity * item.count
        }
    }

    fun reset() {
        activeInCurrentWorld = false
        selectionMode = SelectionMode.NONE
        kits = emptyList()
        embarkItems = emptyList()
        pointQuota = 0
        promptOpen = false
        selectionRequired = false
        reselectingSpawn = false
        previewClassId = null
        noticeText = null
        noticeTicksRemaining = 0
        clearPendingLocks()
    }
}
