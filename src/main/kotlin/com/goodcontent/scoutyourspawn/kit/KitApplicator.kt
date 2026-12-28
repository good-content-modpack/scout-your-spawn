package com.goodcontent.scoutyourspawn.kit

import com.goodcontent.scoutyourspawn.embark.EmbarkPurchaseService
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraftforge.fml.ModList
import net.minecraftforge.items.IItemHandler
import net.minecraftforge.registries.ForgeRegistries
import top.theillusivec4.curios.api.CuriosApi

object KitApplicator {
    const val SELECTED_CLASS_TAG: String = "scout_your_spawn:selected_class"

    internal data class Grant(val stack: ItemStack, val target: KitSlotTarget)
    internal data class PreparedKit(val grants: List<Grant>, val replacement: Slots?)
    internal data class Slots(val items: MutableList<ItemStack>, val armor: MutableList<ItemStack>, val offhand: MutableList<ItemStack>)

    fun apply(player: ServerPlayer, kit: ClassKit) = applyItems(player, kit.items, kit.id)

    fun applyItems(player: ServerPlayer, items: List<KitItem>, selectionId: String) {
        applyPrepared(player, prepare(player, items, includeSchematicannon = false, replaceVanillaInventory = true), selectionId)
    }

    fun giveStarterSchematicannon(player: ServerPlayer) {
        applyPrepared(player, prepare(player, emptyList(), includeSchematicannon = true, replaceVanillaInventory = false), null)
    }

    internal fun prepare(player: ServerPlayer, items: List<KitItem>, includeSchematicannon: Boolean,
                         replaceVanillaInventory: Boolean): PreparedKit {
        require(items.size <= EmbarkPurchaseService.MAX_MATERIALIZED_GRANTS &&
            items.sumOf { it.count.toLong() } + (if (includeSchematicannon) 1 else 0) <= EmbarkPurchaseService.MAX_GRANTED_ITEMS) {
            "This starting kit exceeds the total grant limit."
        }
        val limit = player.inventory.maxStackSize
        val grants = items.map { item ->
            require(item.count > 0) { "A starting item has an invalid count." }
            val stack = requireNotNull(KitItemStackFactory.create(item.item, item.count)) {
                "A starting item is unavailable in this world."
            }
            val target = KitSlot.parse(item.slot)
            val maxCount = when (target) {
                is KitSlotTarget.Armor -> 1
                else -> minOf(stack.maxStackSize, limit)
            }
            require(stack.count in 1..maxCount) { "A starting item exceeds the stack limit for its configured slot." }
            Grant(stack, target)
        }.toMutableList()
        if (includeSchematicannon) {
            val item = ForgeRegistries.ITEMS.getValue(ResourceLocation("create", "schematicannon"))
            require(item != null && item != Items.AIR) { "Create Schematicannon is not registered" }
            grants += Grant(ItemStack(item), KitSlotTarget.Inventory)
        }
        // Reserve all grants before touching Curios. Replacement plans contain only new
        // items, so they remain valid while terrain is being searched.
        val slots = planVanilla(player, grants, replaceVanillaInventory)
        return PreparedKit(grants, slots.takeIf { replaceVanillaInventory })
    }

    internal fun applyPrepared(player: ServerPlayer, prepared: PreparedKit, selectionId: String?) {
        if (prepared.replacement == null && prepared.grants.isEmpty()) return
        val slots = prepared.replacement ?: planVanilla(player, prepared.grants, false)
        if (ModList.get().isLoaded("curios")) {
            for (grant in prepared.grants) {
                val target = grant.target as? KitSlotTarget.Curio ?: continue
                val reserved = slots.items.firstOrNull { !it.isEmpty && ItemStack.isSameItemSameTags(it, grant.stack) } ?: continue
                if (equipCurio(player, grant.stack, target.identifier)) reserved.shrink(1)
            }
        }
        val inventory = player.inventory
        slots.items.forEachIndexed { index, stack -> inventory.items[index] = stack }
        slots.armor.forEachIndexed { index, stack -> inventory.armor[index] = stack }
        slots.offhand.forEachIndexed { index, stack -> inventory.offhand[index] = stack }
        inventory.setChanged()
        if (selectionId != null) player.persistentData.putString(SELECTED_CLASS_TAG, selectionId)
    }

    private fun planVanilla(player: ServerPlayer, grants: List<Grant>, replace: Boolean): Slots {
        val inventory = player.inventory
        fun base(current: List<ItemStack>) = MutableList(current.size) { index ->
            if (replace) ItemStack.EMPTY else current[index].copy()
        }
        val slots = Slots(base(inventory.items), base(inventory.armor), base(inventory.offhand))
        val pending = mutableListOf<ItemStack>()
        for (grant in grants) {
            val stack = grant.stack.copy()
            when (val target = grant.target) {
                is KitSlotTarget.Hotbar -> {
                    val displaced = slots.items[target.index]
                    // This stack belongs to the plan, not an aliased live hotbar slot.
                    slots.items[target.index] = stack
                    if (!displaced.isEmpty) pending += displaced
                }
                is KitSlotTarget.Armor -> placeOrPack(slots.armor, target.slot.index, stack, pending)
                KitSlotTarget.Offhand -> placeOrPack(slots.offhand, EquipmentSlot.OFFHAND.index, stack, pending)
                else -> pending += stack
            }
        }
        for (stack in pending) {
            require(packInventory(slots.items, stack, inventory.maxStackSize)) { "There is not enough inventory space for the starting supplies." }
        }
        return slots
    }

    private fun placeOrPack(section: MutableList<ItemStack>, index: Int, stack: ItemStack, pending: MutableList<ItemStack>) {
        if (section[index].isEmpty) section[index] = stack else pending += stack
    }

    internal fun packInventory(slots: MutableList<ItemStack>, stack: ItemStack, slotLimit: Int): Boolean {
        var remaining = stack.count
        val max = minOf(stack.maxStackSize, slotLimit)
        if (max <= 0) return false
        for (current in slots) {
            if (!current.isEmpty && ItemStack.isSameItemSameTags(current, stack)) {
                val moved = minOf(remaining, (max - current.count).coerceAtLeast(0))
                current.grow(moved)
                remaining -= moved
                if (remaining == 0) return true
            }
        }
        for (index in slots.indices) {
            if (!slots[index].isEmpty) continue
            val moved = minOf(remaining, max)
            slots[index] = stack.copyWithCount(moved)
            remaining -= moved
            if (remaining == 0) return true
        }
        return remaining == 0
    }

    private fun equipCurio(player: ServerPlayer, stack: ItemStack, identifier: String): Boolean {
        try {
            val handler = CuriosApi.getCuriosInventory(player).resolve().orElse(null)
                ?.getStacksHandler(identifier)?.orElse(null)?.stacks ?: return false
            for (slot in 0 until handler.slots) {
                if (!handler.getStackInSlot(slot).isEmpty) continue
                val single = stack.copyWithCount(1)
                if (!handler.insertItem(slot, single.copy(), true).isEmpty) continue
                return consumesReservation(handler, slot, single)
            }
        } catch (failure: Exception) {
            com.mojang.logging.LogUtils.getLogger().warn("Curio unavailable for {} in {}; using inventory", player.uuid, identifier, failure)
        }
        return false
    }

    /** Only a verified empty slot permits fallback after a throwing write. */
    internal fun consumesReservation(handler: IItemHandler, slot: Int, item: ItemStack): Boolean = try {
        handler.insertItem(slot, item, false).isEmpty
    } catch (failure: Exception) {
        val occupied = runCatching { !handler.getStackInSlot(slot).isEmpty }.getOrDefault(true)
        com.mojang.logging.LogUtils.getLogger().warn("Curio write failed in slot {}; keeping inventory fallback={}", slot, !occupied, failure)
        occupied
    }
}
