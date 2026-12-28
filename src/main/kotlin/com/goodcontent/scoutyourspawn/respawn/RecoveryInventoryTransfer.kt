package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.world.item.ItemStack

internal data class RecoverySource(
    val label: String,
    val owner: Any,
    val stack: ItemStack,
    val read: () -> ItemStack,
    val clear: () -> Unit
)

internal enum class TransferOutcome { UNCHANGED, TRANSFERRED, PARTIAL, UNRESOLVED }

internal data class RecoveryCredits(val stacks: List<ItemStack>, val outcome: TransferOutcome, val failure: Exception? = null) {
    val complete get() = outcome == TransferOutcome.TRANSFERRED
}

/** Debit source slots, then reconcile a detached proposal against the current handler layout. */
internal fun reconcileRecoveryTransfer(
    before: List<RecoverySource>,
    reread: () -> List<RecoverySource>,
    sameItem: (ItemStack, ItemStack) -> Boolean = ItemStack::isSameItemSameTags
): RecoveryCredits {
    val sourceIndices = before.indices.filter { !before[it].stack.isEmpty }
    val sources = sourceIndices.map(before::get)
    val attempted = BooleanArray(sources.size)
    fun sameLayout(observed: List<RecoverySource>) = observed.size == before.size && before.indices.all { index ->
        before[index].label == observed[index].label && before[index].owner === observed[index].owner
    }
    // Block installation can run arbitrary provider callbacks. Don't start a
    // destructive transfer if the entire original layout cannot still be read.
    try {
        val current = reread()
        check(sameLayout(current) && before.indices.all { ItemStack.matches(before[it].stack, current[it].stack) }) {
            "Recovery inventory changed before debit"
        }
    } catch (failure: Exception) {
        return RecoveryCredits(emptyList(), TransferOutcome.UNCHANGED, failure)
    }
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

    if (attempted.none { it }) return RecoveryCredits(emptyList(), TransferOutcome.UNCHANGED, debitFailure)
    try {
        // Retry only a transient read failure, never a debit or an observed layout change.
        val after = try { reread() } catch (_: Exception) { reread() }
        check(sameLayout(after)) { "Recovery inventory handler or slot layout changed during debit" }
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
        val outcome = when {
            complete -> TransferOutcome.TRANSFERRED
            credits.any { !it.isEmpty } -> TransferOutcome.PARTIAL
            else -> TransferOutcome.UNRESOLVED
        }
        return RecoveryCredits(credits, outcome, debitFailure)
    } catch (failure: Exception) {
        // No intermediate credit escapes even if a provider throws after we found a deficit.
        return RecoveryCredits(emptyList(), TransferOutcome.UNRESOLVED, failure)
    }
}
