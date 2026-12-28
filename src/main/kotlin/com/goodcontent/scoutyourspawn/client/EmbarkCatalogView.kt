package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.embark.EmbarkPoolItem
import java.util.Locale

internal const val RECOMMENDED_FILTER_ID = "recommended"
internal const val ALL_FILTER_ID = "all"
private const val CATEGORY_FILTER_PREFIX = "category:"

/** Detached lookups and icon results for one screen's exact catalog generation. */
internal class EmbarkCatalogView<T : Any>(
    private val items: List<EmbarkPoolItem>, recommendedIds: List<String>, limit: Int,
    private val createPreview: (EmbarkPoolItem) -> T
) {
    data class Filter(val id: String, val label: String)

    val byId = items.associateBy { it.id }
    private val previews = mutableMapOf<String, T>()
    private val categories = linkedMapOf<String, MutableList<EmbarkPoolItem>>()
    val filters: List<Filter>
    private val recommended: List<EmbarkPoolItem>

    init {
        val labels = linkedMapOf<String, String>()
        for (item in items) {
            val label = item.category?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val key = CATEGORY_FILTER_PREFIX + label.lowercase(Locale.ROOT)
            categories.getOrPut(key) { mutableListOf() }.add(item)
            labels.putIfAbsent(key, label)
        }
        filters = listOf(Filter(RECOMMENDED_FILTER_ID, "Recommended"), Filter(ALL_FILTER_ID, "All")) +
            labels.map { (id, label) ->
                val display = if (id.removePrefix(CATEGORY_FILTER_PREFIX) in setOf(ALL_FILTER_ID, RECOMMENDED_FILTER_ID))
                    "Category: $label" else label
                Filter(id, display)
            }
        val curated = recommendedIds.mapNotNull(byId::get).take(limit)
        val usedIds = curated.mapTo(hashSetOf()) { it.id }
        recommended = curated + items.asSequence().filterNot { it.id in usedIds }.take(limit - curated.size).toList()
    }

    fun filtered(id: String): List<EmbarkPoolItem> = when (id) {
        RECOMMENDED_FILTER_ID -> recommended
        ALL_FILTER_ID -> items
        else -> categories[id].orEmpty()
    }

    fun preview(item: EmbarkPoolItem): T = previews.getOrPut(item.id) { createPreview(item) }
}
