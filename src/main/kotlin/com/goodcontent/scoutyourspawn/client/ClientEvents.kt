package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.respawn.RecoveryCache
import net.minecraftforge.client.event.RegisterColorHandlersEvent
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.hudnotifications.PersistentNotices
import com.goodcontent.hudnotifications.NoticeTheme
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraftforge.client.event.InputEvent
import net.minecraft.network.chat.Component
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.client.event.RenderGuiEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import org.lwjgl.glfw.GLFW

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID, value = [Dist.CLIENT], bus = Mod.EventBusSubscriber.Bus.MOD)
object ClientModEvents {
    @JvmStatic
    @SubscribeEvent
    fun registerCacheTint(event: RegisterColorHandlersEvent.Block) {
        event.register({ _, _, _, _ -> 0x52EADD }, RecoveryCache.BLOCK.get())
    }

    val openClassMenuKey: KeyMapping = KeyMapping(
        "key.scout_your_spawn.open_menu",
        InputConstants.Type.KEYSYM,
        GLFW.GLFW_KEY_K,
        "key.categories.scout_your_spawn"
    )
    @JvmStatic
    @SubscribeEvent
    fun registerKeys(event: RegisterKeyMappingsEvent) {
        event.register(openClassMenuKey)
    }
}

internal class ScoutPress {
    private var shift: Boolean? = null
    private var held = false
    private var waitForRelease = false
    fun observe(action: Int) {
        if (action == GLFW.GLFW_PRESS) held = true
        if (action == GLFW.GLFW_RELEASE) { held = false; waitForRelease = false }
    }
    fun capture(action: Int, modifiers: Int) {
        observe(action)
        if (action == GLFW.GLFW_PRESS && !waitForRelease && shift == null) shift = modifiers and GLFW.GLFW_MOD_SHIFT != 0
    }
    fun discardUntilReleased() { shift = null; waitForRelease = held }
    fun reset() { shift = null; held = false; waitForRelease = false }
    fun take(): Boolean? = shift.also { shift = null }
}

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID, value = [Dist.CLIENT])
object ClientForgeEvents {
    private const val INSTRUCTION_BACKGROUND = 0xB80A0D12.toInt()
    // Capture a physical edge and its modifier together. A repeat or a held
    // opening press must never become a second, irreversible operation.
    private val press = ScoutPress()
    // Forge's lookup shares the registered mapping table. A specific active
    // modifier binding takes precedence over a plain K or mouse binding.
    private val mappings = net.minecraftforge.client.settings.KeyMappingLookup()
    internal var deathInput: ((Boolean) -> Boolean)? = null
    internal var deathWatchActive: (() -> Boolean)? = null

    // Queried by Player Footprints & Death Echoes without requiring either mod to install the other.
    @JvmStatic
    fun scouting(): Boolean = (ClassSelectionState.activeInCurrentWorld && ClassSelectionState.selectionRequired) ||
        deathWatchActive?.invoke() == true

    private fun capture(action: Int, modifiers: Int, matches: Boolean) {
        if (!matches) return
        press.observe(action)
        if (action != GLFW.GLFW_PRESS) return
        val mc = Minecraft.getInstance()
        val key = ClientModEvents.openClassMenuKey
        if (mc.player == null || key !in mappings.getAll(key.key)) return
        val shift = modifiers and GLFW.GLFW_MOD_SHIFT != 0
        // Route the edge now, not against whichever phase happens to exist next tick.
        if (mc.screen == null || mc.screen is net.minecraft.client.gui.screens.DeathScreen ||
            mc.screen is net.minecraft.client.gui.screens.ReceivingLevelScreen) {
            if (deathInput?.invoke(shift) == true) return
        }
        if (mc.screen != null || !ClassSelectionState.activeInCurrentWorld) return
        if (ClientOnboardingActions.retryRelease()) return
        if (ClassSelectionState.selectionRequired && ClientOnboardingActions.session != null)
            press.capture(action, modifiers)
    }

    @JvmStatic @SubscribeEvent
    fun key(event: InputEvent.Key) = capture(event.action, event.modifiers,
        ClientModEvents.openClassMenuKey.matches(event.key, event.scanCode))

    @JvmStatic @SubscribeEvent
    fun mouse(event: InputEvent.MouseButton.Post) = capture(event.action, event.modifiers,
        ClientModEvents.openClassMenuKey.matchesMouse(event.button))

    private fun takePress(): Boolean? = press.take()

    internal fun onScoutOpened(arrival: Boolean) {
        // The same key starts scouting and confirms a site. Discard the opening press,
        // including any repeats queued while the server was handling the transition.
        onSelectionSubmitted()
        ScoutArrival.reset(arrival)
    }

    internal fun onSelectionSubmitted() {
        press.discardUntilReleased()
        while (ClientModEvents.openClassMenuKey.consumeClick()) Unit
    }

    @JvmStatic
    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.HIGH)
    fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        val player = mc.player
        DoorBridgeAvailability.registerClient()

        if (player == null) {
            press.reset()
            ClientOnboardingActions.reset()
            ScoutTargets.clear()
            OnboardingPlayerVisibility.clear()
            ClassSelectionState.reset()
            ScoutArrival.reset()
            return
        }

        OnboardingPlayerVisibility.tick(mc)
        ScoutArrival.tick(mc)
        ClassSelectionState.tickNotice(hudVisible(mc))

        val key = ClientModEvents.openClassMenuKey
        val selecting = ClassSelectionState.activeInCurrentWorld && ClassSelectionState.selectionRequired
        if (selecting || ClientOnboardingActions.release != null) while (key.consumeClick()) Unit
        val shift = takePress()
        if (selecting && shift != null) {
            if (shift) {
                when (ClassSelectionState.selectionMode) {
                    SelectionMode.NONE -> ClientOnboardingActions.submitSpawnOnly(mc)
                    SelectionMode.CLASS -> if (ClassSelectionState.lockedClassId?.let(ClientOnboardingActions::submitClassSelection) != true) openSelectionScreen(mc)
                    SelectionMode.EMBARK_POINTS -> if (!ClientOnboardingActions.submitEmbarkSelection(ClassSelectionState.selectedEmbarkPurchases())) openSelectionScreen(mc)
                    SelectionMode.PROGRESSION -> Unit
                }
            } else if (ClassSelectionState.selectionMode == SelectionMode.NONE) {
                ClassSelectionState.showNotice("Press Shift+${ClientModEvents.openClassMenuKey.translatedKeyMessage.string} here to set your spawn and begin.")
            } else if (ClassSelectionState.hasSelectionOptions()) {
                openSelectionScreen(mc)
            } else {
                ClassSelectionState.showNotice("Starting options are still syncing.")
            }
        }

        if (ClassSelectionState.promptOpen && mc.screen == null) {
            ClassSelectionState.promptOpen = false
            if (ClassSelectionState.selectionMode != SelectionMode.NONE && ClassSelectionState.hasSelectionOptions()) {
                openSelectionScreen(mc)
            }
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun contributeGuidance(event: PersistentNotices) {
        val state = ClassSelectionState
        if (!state.activeInCurrentWorld || !state.selectionRequired) return
        val key = ClientModEvents.openClassMenuKey.translatedKeyMessage
        fun action(id: String, binding: Component) {
            event.put(PersistentNotices.Side.LEFT, "scout_your_spawn:$id", PersistentNotices.Row(
                Component.translatable("hud.scout_your_spawn.$id"), binding, NoticeTheme.SPAWN))
        }
        if (ClientModEvents.openClassMenuKey.isUnbound) {
            action("rebind", Component.empty())
            return
        }
        val begin = Component.translatable("hud.scout_your_spawn.shift", key)
        when (state.selectionMode) {
            SelectionMode.NONE -> action("begin_here", begin)
            SelectionMode.CLASS -> {
                action("class_site", key)
                if (state.lockedRespawn != null && state.lockedClassId != null) action("begin", begin)
            }
            SelectionMode.EMBARK_POINTS -> {
                action("supplies_site", key)
                if (state.lockedRespawn != null && state.embarkItems.any { (state.embarkPurchases[it.id] ?: 0) > 0 }) {
                    action("begin", begin)
                }
            }
            SelectionMode.PROGRESSION -> return
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onRenderGui(event: RenderGuiEvent.Post) {
        val mc = Minecraft.getInstance()
        if (!hudVisible(mc)) return
        ScoutTargets.draw(mc, event.guiGraphics, event.window.guiScaledWidth, event.window.guiScaledHeight)
        val notice = ClassSelectionState.noticeText?.let { Component.literal(it) } ?: return
        val font = mc.font
        val maxWidth = (event.window.guiScaledWidth - 24).coerceIn(1, 320)
        val lines = font.split(notice, maxWidth)
        val boxWidth = lines.maxOfOrNull(font::width) ?: return
        val x = 8
        val y = 8
        event.guiGraphics.fill(x - 4, y - 4, x + boxWidth + 4, y + lines.size * 10 + 4, INSTRUCTION_BACKGROUND)
        lines.forEachIndexed { index, line ->
            event.guiGraphics.drawString(font, line, x, y + index * 10, 0xD58A8A)
        }
    }

    private fun hudVisible(mc: Minecraft): Boolean = !mc.options.hideGui && mc.player != null && mc.screen == null

    private fun openSelectionScreen(mc: Minecraft) {
        when (ClassSelectionState.selectionMode) {
            SelectionMode.NONE -> {}
            SelectionMode.CLASS -> mc.setScreen(ClassSelectionScreen(ClassSelectionState.kits))
            SelectionMode.EMBARK_POINTS -> mc.setScreen(
                EmbarkSelectionScreen(ClassSelectionState.embarkItems, ClassSelectionState.pointQuota)
            )
            SelectionMode.PROGRESSION -> {}
        }
    }
}
