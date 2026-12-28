package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.kit.ClassKit
import com.goodcontent.scoutyourspawn.kit.KitItemStackFactory
import com.goodcontent.scoutyourspawn.kit.KitSlot
import com.goodcontent.scoutyourspawn.kit.KitSlotTarget
import com.mojang.authlib.GameProfile
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.RemotePlayer
import net.minecraft.network.chat.Component
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.Pose
import net.minecraft.world.item.ItemStack
import java.util.UUID

class ClassSelectionScreen(private var kits: List<ClassKit>) : Screen(Component.literal("Class Lock-In")) {
    private companion object {
        private val PREVIEW_ID = UUID.nameUUIDFromBytes("scout_your_spawn-preview".toByteArray())
        private const val PANEL_BACKGROUND = 0xC8141820.toInt()
        private const val PANEL_BORDER = 0xFF33404D.toInt()
        private const val PANEL_ACCENT = 0xFF6E8CA6.toInt()
        private const val TEXT_PRIMARY = 0xF4F0E6
        private const val TEXT_MUTED = 0xAEB7C1
        private const val TEXT_WARM = 0xE0C58F
        private const val TEXT_GOOD = 0xA7E0A4
        private const val TEXT_BAD = 0xD58A8A
    }

    private data class DisplayItem(val stack: ItemStack, val slot: KitSlotTarget, val label: String?)
    private data class KitPreview(val kit: ClassKit, val level: ClientLevel?, val items: List<DisplayItem>, var model: RemotePlayer? = null)

    private var layout = ClassSelectionGeometry.at(0, 0)
    private var selectedKitIndex = preferredIndex()
    private var classPage = 0
    private var itemPage = 0
    private var showModel = false
    private var cached: KitPreview? = null
    private val classButtons = mutableListOf<Button>()
    private val actions = mutableListOf<Button>()
    private var previousClass: Button? = null
    private var nextClass: Button? = null
    private var previousItems: Button? = null
    private var nextItems: Button? = null
    private var modelButton: Button? = null
    private var hoveredItem = ItemStack.EMPTY

    private fun preferredIndex(): Int = sequenceOf(ClassSelectionState.previewClassId, ClassSelectionState.lockedClassId)
        .filterNotNull().map { id -> kits.indexOfFirst { it.id == id } }.firstOrNull { it >= 0 } ?: 0

    private fun applicable(): Boolean = ClassSelectionState.run {
        activeInCurrentWorld && selectionRequired && !reselectingSpawn && selectionMode == SelectionMode.CLASS
    }

    private fun useCurrentCatalog(): Boolean {
        val state = ClassSelectionState
        if (!applicable()) { onClose(); return false }
        if (kits === state.kits) return true
        val previous = kits.getOrNull(selectedKitIndex)?.id
        kits = state.kits
        selectedKitIndex = kits.indexOfFirst { it.id == previous }.takeIf { it >= 0 } ?: preferredIndex()
        state.previewClassId = kits.getOrNull(selectedKitIndex)?.id
        itemPage = 0
        cached = null
        rebuildWidgets()
        return false
    }

    override fun tick() {
        super.tick()
        if (useCurrentCatalog()) refreshWidgets()
    }

    override fun init() {
        layout = ClassSelectionGeometry.at(width, height)
        classButtons.clear()
        actions.clear()
        previousClass = null; nextClass = null; previousItems = null; nextItems = null; modelButton = null
        if (kits.isEmpty() || !layout.usable) return
        selectedKitIndex = selectedKitIndex.coerceIn(0, kits.lastIndex)
        ClassSelectionState.previewClassId = kits[selectedKitIndex].id
        classPage = ClassSelectionGeometry.pageFor(selectedKitIndex, layout.classCapacity)
        val classes = layout.classes
        repeat(layout.classCapacity) { slot ->
            classButtons += button("", classes.x + 8, classes.contentTop + slot * ClassSelectionGeometry.ROW_STRIDE, classes.width - 16) {
                val index = classPage * layout.classCapacity + slot
                if (index in kits.indices) {
                    selectedKitIndex = index
                    ClassSelectionState.previewClassId = kits[index].id
                    itemPage = 0
                    cached = null
                }
                refreshWidgets()
            }
        }
        previousClass = button("<", classes.x + 8, classes.navY, 20) { jumpClasses(-1) }
        nextClass = button(">", classes.x + classes.width - 28, classes.navY, 20) { jumpClasses(1) }
        val detail = layout.detail
        previousItems = button("<", detail.x + 8, detail.navY, 20) { jumpItems(-1) }
        nextItems = button(">", detail.x + detail.width - 28, detail.navY, 20) { jumpItems(1) }
        if (layout.preview == null) modelButton = button("Model", detail.x + detail.width - 52, detail.top + 1, 48, 17) {
            showModel = !showModel
            refreshWidgets()
        }
        action(0, "Lock Class") { ClassSelectionState.lockedClassId = kits.getOrNull(selectedKitIndex)?.id }
        action(1, "Unlock Class") { ClassSelectionState.lockedClassId = null }
        action(2, "Lock Spawn") { minecraft?.let(ClientOnboardingActions::lockCurrentRespawn) }
        action(3, "Unlock Spawn") { ClientOnboardingActions.clearLockedRespawn() }
        action(4, "Begin") {
            val id = ClassSelectionState.lockedClassId ?: return@action
            if (ClientOnboardingActions.submitClassSelection(id)) onClose()
        }
        refreshWidgets()
    }

    private fun action(index: Int, title: String, click: () -> Unit) {
        val box = layout.action(index)
        actions += button(title, box.x, box.y, box.width) { click(); refreshWidgets() }
    }

    private fun button(label: String, x: Int, y: Int, w: Int, h: Int = 20, click: () -> Unit): Button =
        addRenderableWidget(Button.builder(Component.literal(fit(label, w - 6))) {
            if (useCurrentCatalog()) click()
        }.pos(x, y).size(w, h).build())

    private fun jumpClasses(delta: Int) {
        classPage = (classPage + delta).coerceIn(0, ClassSelectionGeometry.lastPage(kits.size, layout.classCapacity))
        refreshWidgets()
    }

    private fun jumpItems(delta: Int) {
        itemPage = (itemPage + delta).coerceIn(0, ClassSelectionGeometry.lastPage(activePreview()?.items?.size ?: 0, layout.grid.capacity))
        refreshWidgets()
    }

    private fun refreshWidgets() {
        if (actions.isEmpty()) return
        val state = ClassSelectionState
        val selected = kits.getOrNull(selectedKitIndex)
        for ((slot, button) in classButtons.withIndex()) {
            val index = classPage * layout.classCapacity + slot
            val kit = kits.getOrNull(index)
            button.visible = kit != null
            button.active = kit != null && index != selectedKitIndex
            val prefix = (if (index == selectedKitIndex) "> " else "") + (if (kit?.id == state.lockedClassId) "[L] " else "")
            button.message = Component.literal(fit(prefix + kit?.title.orEmpty(), button.width - 8))
        }
        previousClass?.active = classPage > 0
        nextClass?.active = classPage < ClassSelectionGeometry.lastPage(kits.size, layout.classCapacity)
        val itemLastPage = ClassSelectionGeometry.lastPage(activePreview()?.items?.size ?: 0, layout.grid.capacity)
        itemPage = itemPage.coerceIn(0, itemLastPage)
        val showingItems = layout.preview != null || !showModel
        previousItems?.visible = showingItems
        nextItems?.visible = showingItems
        previousItems?.active = showingItems && itemPage > 0
        nextItems?.active = showingItems && itemPage < itemLastPage
        modelButton?.message = Component.literal(if (showModel) "Items" else "Model")
        actions[0].active = selected != null && state.lockedClassId != selected.id
        actions[1].active = state.lockedClassId != null
        actions[2].active = true
        actions[3].active = state.lockedRespawn != null
        actions[4].active = state.canBeginLockedClass()
    }

    override fun render(gui: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        renderBackground(gui)
        hoveredItem = ItemStack.EMPTY
        gui.fill(0, 0, width, height, 0xE10A0D12.toInt())
        gui.drawCenteredString(font, title, width / 2, 10, TEXT_PRIMARY)
        if (!applicable() || kits !== ClassSelectionState.kits) return
        val data = activePreview()
        if (data == null || !layout.usable) {
            val notice = if (kits.isEmpty()) "No classes available." else "Make the window larger to choose a class."
            gui.drawCenteredString(font, notice, width / 2, height / 2, TEXT_MUTED)
            return
        }
        val classes = layout.classes
        drawPanel(gui, classes, "Classes")
        gui.drawCenteredString(font, "${classPage + 1} / ${ClassSelectionGeometry.lastPage(kits.size, layout.classCapacity) + 1}",
            classes.x + classes.width / 2, classes.navY + 6, TEXT_MUTED)

        drawPanel(gui, layout.detail, if (layout.preview == null && showModel) "Class Model" else "Selected Class")
        if (layout.preview == null && showModel) renderModel(gui, layout.detail, data, mouseX, mouseY)
        else renderDetails(gui, data, mouseX, mouseY)
        layout.preview?.let { panel ->
            drawPanel(gui, panel, "Equipment Preview")
            renderModel(gui, panel, data, mouseX, mouseY)
        }
        renderStatus(gui)
        super.render(gui, mouseX, mouseY, partialTick)
        if (!hoveredItem.isEmpty) gui.renderTooltip(font, hoveredItem, mouseX, mouseY)
    }

    override fun isPauseScreen(): Boolean = false

    private fun renderDetails(gui: GuiGraphics, preview: KitPreview, mouseX: Int, mouseY: Int) {
        val panel = layout.detail
        val grid = layout.grid
        val x = panel.x + 8
        val textWidth = panel.width - 16
        var y = panel.contentTop
        gui.drawString(font, fit(preview.kit.title, textWidth), x, y, TEXT_PRIMARY)
        y += 11
        fun wrap(text: String, maxLines: Int, color: Int) {
            val lines = minOf(maxLines, ((grid.y - 3 - y) / 10).coerceAtLeast(0))
            if (lines == 0 || text.isBlank()) return
            font.split(Component.literal(text), textWidth).take(lines).forEach {
                gui.drawString(font, it, x, y, color)
                y += 10
            }
        }
        wrap(preview.kit.blurb, 2, TEXT_WARM)
        wrap(preview.kit.description, 6, TEXT_MUTED)

        val from = itemPage * grid.capacity
        val end = minOf(from + grid.capacity, preview.items.size)
        for (index in from until end) {
            val entry = preview.items[index]
            val itemX = grid.x(index - from)
            val itemY = grid.y(index - from)
            gui.renderFakeItem(entry.stack, itemX, itemY)
            gui.renderItemDecorations(font, entry.stack, itemX, itemY)
            entry.label?.let { gui.drawString(font, fit(it, ClassSelectionGeometry.ITEM_CELL - 2), itemX, itemY + 17, TEXT_MUTED) }
            if (mouseX in itemX until itemX + 16 && mouseY in itemY until itemY + 16) hoveredItem = entry.stack
        }
        val totalPages = ClassSelectionGeometry.lastPage(preview.items.size, grid.capacity) + 1
        val invalid = preview.kit.items.size - preview.items.size
        val pageLabel = "${itemPage + 1}/$totalPages" + if (invalid > 0) " · $invalid invalid" else ""
        gui.drawCenteredString(font, fit(pageLabel, panel.width - 62), panel.x + panel.width / 2, panel.navY + 6,
            if (invalid > 0) TEXT_BAD else TEXT_MUTED)
    }

    private fun renderStatus(gui: GuiGraphics) {
        val y = layout.statusY
        val state = ClassSelectionState
        val lock = state.lockedRespawn
        val lockedClass = kits.firstOrNull { it.id == state.lockedClassId }?.title
        val statusWidth = if (layout.preview != null) (width - 36) / 2 else width - 28
        gui.drawString(font, fit("Class: ${lockedClass ?: "not locked"}", statusWidth), 14, y, if (lockedClass == null) TEXT_BAD else TEXT_GOOD)
        if (lock != null) {
            gui.drawString(font, fit("Locked spawn: ${lock.dim}", statusWidth), 14, y + 10, TEXT_GOOD)
            gui.drawString(font, "${lock.x} ${lock.y} ${lock.z}", 14, y + 20, TEXT_GOOD)
        } else {
            gui.drawString(font, "Spawn not locked", 14, y + 10, TEXT_BAD)
            val player = minecraft?.player
            if (player != null) gui.drawString(font, fit("Here: ${player.blockX} ${player.blockY} ${player.blockZ}", statusWidth), 14, y + 20, TEXT_MUTED)
        }
        if (layout.preview != null) minecraft?.player?.let { player ->
            val x = 22 + statusWidth
            gui.drawString(font, "Current spot", x, y, TEXT_PRIMARY)
            gui.drawString(font, fit(player.level().dimension().location().toString(), statusWidth), x, y + 10, TEXT_MUTED)
            gui.drawString(font, "${player.blockX} ${player.blockY} ${player.blockZ}", x, y + 20, TEXT_MUTED)
        }
    }

    private fun renderModel(gui: GuiGraphics, panel: ClassSelectionGeometry.Panel, data: KitPreview, mouseX: Int, mouseY: Int) {
        val level = data.level ?: return
        val model = data.model ?: RemotePlayer(level, GameProfile(PREVIEW_ID, minecraft?.player?.gameProfile?.name ?: "Preview")).apply {
            setPos(0.0, 0.0, 0.0)
            setOnGround(true)
            setInvisible(false)
            setPose(Pose.STANDING)
            previewEquipmentIndices(data.items.map { it.slot }).forEach { (slot, index) ->
                setItemSlot(slot, data.items[index].stack.copy())
            }
        }.also { data.model = it }
        val size = minOf(42, (panel.height - 29) * 2 / 5, panel.width / 3)
        val x = panel.x + panel.width / 2
        val bottom = panel.bottom - 8
        gui.enableScissor(panel.x + 2, panel.contentTop, panel.x + panel.width - 2, panel.bottom - 2)
        try {
            InventoryScreen.renderEntityInInventoryFollowsMouse(gui, x, bottom, size,
                (x - mouseX).toFloat(), (bottom - size - mouseY).toFloat(), model)
        } finally {
            gui.disableScissor()
        }
    }

    private fun activePreview(): KitPreview? {
        val kit = kits.getOrNull(selectedKitIndex) ?: return null
        val level = minecraft?.level
        cached?.takeIf { it.kit === kit && it.level === level }?.let { return it }
        val items = kit.items.mapNotNull { item ->
            val stack = KitItemStackFactory.create(item.item, item.count) ?: return@mapNotNull null
            DisplayItem(stack, KitSlot.parse(item.slot), KitSlot.label(item.slot))
        }
        return KitPreview(kit, level, items).also { cached = it }
    }

    private fun drawPanel(gui: GuiGraphics, panel: ClassSelectionGeometry.Panel, label: String) {
        val x = panel.x
        val y = panel.top
        val right = x + panel.width
        gui.fill(x, y, right, panel.bottom, PANEL_BORDER)
        gui.fill(x + 1, y + 1, right - 1, panel.bottom - 1, PANEL_BACKGROUND)
        gui.fill(x, y, right, y + 18, 0x66243340)
        gui.fill(x, y + 18, right, y + 19, PANEL_ACCENT)
        gui.drawString(font, fit(label, panel.width - 16), x + 8, y + 5, TEXT_PRIMARY)
    }

    private fun fit(text: String, w: Int): String {
        if (w <= 0) return ""
        if (font.width(text) <= w) return text
        val suffix = "..."
        if (font.width(suffix) >= w) return font.plainSubstrByWidth(text, w)
        return font.plainSubstrByWidth(text, w - font.width(suffix)).trimEnd() + suffix
    }
}

internal fun previewEquipmentIndices(slots: List<KitSlotTarget>): Map<EquipmentSlot, Int> {
    val equipped = linkedMapOf<EquipmentSlot, Int>()
    val main = previewMainHandIndex(slots)
    if (main >= 0) equipped[EquipmentSlot.MAINHAND] = main
    slots.forEachIndexed { index, slot ->
        when (slot) {
            KitSlotTarget.Offhand -> equipped.putIfAbsent(EquipmentSlot.OFFHAND, index)
            is KitSlotTarget.Armor -> equipped.putIfAbsent(slot.slot, index)
            else -> Unit
        }
    }
    return equipped
}

internal fun previewMainHandIndex(slots: List<KitSlotTarget>): Int {
    var fallbackInventory = -1
    var fallbackHotbar = -1
    for ((index, slot) in slots.withIndex()) {
        if (slot == KitSlotTarget.Hotbar(0)) return index
        if (fallbackHotbar < 0 && slot is KitSlotTarget.Hotbar) fallbackHotbar = index
        if (fallbackInventory < 0 && slot == KitSlotTarget.Inventory) fallbackInventory = index
    }
    return if (fallbackHotbar >= 0) fallbackHotbar else fallbackInventory
}
