package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.world.item.ItemStack

internal data class RecoverySource(
    val label: String,
    val owner: Any,
    val stack: ItemStack,
    val read: () -> ItemStack,
    val clear: () -> Unit
)

internal data class RecoveryCredits(val stacks: List<ItemStack>, val complete: Boolean, val failure: Exception? = null)

/** Debit source slots, then reconcile a detached proposal against the current handler layout. */
internal fun reconcileRecoveryTransfer(
    before: List<RecoverySource>,
    reread: () -> List<RecoverySource>,
    sameItem: (ItemStack, ItemStack) -> Boolean = ItemStack::isSameItemSameTags
): RecoveryCredits {
    val sourceIndices = before.indices.filter { !before[it].stack.isEmpty }
    val sources = sourceIndices.map(before::get)
    val attempted = BooleanArray(sources.size)
    var complete = true
    var debitFailure: Exception? = null
    for ((index, source) in sources.withIndex()) {
        try {
            if (!ItemStack.matches(source.read(), source.stack)) { complete = false; break }
            attempted[index] = true
            // A setter may throw after a debit. Neither this operation nor its local
            // readback confers any public custody without the full reconciliation below.
            source.clear()
            if (!source.read().isEmpty) { complete = false; break }
        } catch (failure: Exception) {
            complete = false
            debitFailure = failure
            break
        }
    }

    try {
        val after = reread()
        check(after.size == before.size && before.indices.all { index ->
            val original = before[index]
            val observed = after[index]
            original.label == observed.label && original.owner === observed.owner
        }) { "Recovery inventory handler or slot layout changed during debit" }
        if (before.indices.any { before[it].stack.isEmpty && !after[it].stack.isEmpty }) complete = false
        val credits = MutableList(sources.size) { ItemStack.EMPTY }
        val grouped = BooleanArray(sources.size)
        for ((index, source) in sources.withIndex()) {
            if (grouped[index]) continue
            val original = source.stack
            val members = (index until sources.size).filter { !grouped[it] && (it == index || sameItem(original, sources[it].stack)) }
            members.forEach { grouped[it] = true }
            val startingCount = before.sumOf { if (!it.stack.isEmpty && sameItem(original, it.stack)) it.stack.count.toLong() else 0L }
            val remainingCount = after.sumOf { if (!it.stack.isEmpty && sameItem(original, it.stack)) it.stack.count.toLong() else 0L }
            var allowance = (startingCount - remainingCount).coerceAtLeast(0)
            if (remainingCount > startingCount) complete = false
            for (member in members) {
                val sampled = after[sourceIndices[member]].stack
                val originalMember = sources[member].stack
                val localDebit = when {
                    sampled.isEmpty -> originalMember.count
                    !sameItem(originalMember, sampled) || sampled.count > originalMember.count -> null
                    else -> originalMember.count - sampled.count
                }
                val confirmed = if (attempted[member]) minOf(localDebit?.toLong() ?: 0L, allowance).toInt() else 0
                if (confirmed > 0) credits[member] = originalMember.copyWithCount(confirmed)
                allowance -= confirmed
                if (confirmed != originalMember.count) complete = false
            }
        }
        return RecoveryCredits(credits, complete, debitFailure)
    } catch (failure: Exception) {
        // No intermediate credit escapes even if a provider throws after we found a deficit.
        return RecoveryCredits(emptyList(), false, failure)
    }
}
