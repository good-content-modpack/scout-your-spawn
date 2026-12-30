package com.goodcontent.scoutyourspawn.client

import com.goodcontent.deathsdoor.client.DeathRecapOverlay
import com.goodcontent.deathsdoor.client.DeathSpectatorHud
import net.minecraftforge.event.TickEvent
import com.goodcontent.deathsdoor.client.ScoutDeathAction
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import com.goodcontent.scoutyourspawn.respawn.restoreWatchFlight
import net.minecraft.world.level.GameType
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.DeathScreen
import net.minecraft.network.chat.Component
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.ScreenEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.eventbus.api.EventPriority
import java.util.UUID

/** An eligibility broadcast isn't a response to the player's click. */
internal class ScoutRequestState(private val nanoTime: () -> Long = System::nanoTime) {
    private var requestedAt = 0L
    private var watchCloneAt: Long? = null
    var status: ScoutStatusPacket? = null
        private set

    fun receive(packet: ScoutStatusPacket) {
        val current = status
        if (current != null) {
            if (current.episode != packet.episode) return
            if (packet.available && !packet.pending && packet.error.isEmpty()) {
                if (current.error.isNotEmpty()) return // keep the rejection until retry
                if (current.pending) {
                    // A queued offer can cross the click. Only a continuing server offer,
                    // never a local timeout alone, can release an unanswered request.
                    if (nanoTime() - requestedAt < 5_000_000_000L) return
                    status = packet.copy(error = "Scout didn't finish. Retry or use Respawn.")
                    return
                }
            }
        }
        status = packet
    }

    fun canWatch(): Boolean = status?.let {
        it.available && !it.pending && it.error.isEmpty() && it.location.isEmpty()
    } == true

    fun watchTimedOut(): Boolean = status?.pending == true && nanoTime() - requestedAt >= 5_000_000_000L

    fun watchCloned() { watchCloneAt = nanoTime() }
    fun hasReplacement(): Boolean = watchCloneAt != null

    fun markWatchTimedOut(): UUID? {
        val current = status ?: return null
        status = current.copy(pending = false, error = "Death Watch did not respond. Retry Scout explicitly or use Respawn.")
        return current.episode
    }

    // The WATCH reply follows the death-site teleport. Never hold the view for the
    // full request timeout if the server stalls after the native respawn.
    fun awaitingWatchPosition(entering: UUID?): Boolean {
        val cloned = watchCloneAt ?: return false
        return entering != null && status?.episode == entering && status?.pending == true &&
            nanoTime() - cloned < 250_000_000L
    }

    fun begin(): UUID? {
        val current = status ?: return null
        if (!current.available || current.pending) return null
        watchCloneAt = null
        requestedAt = nanoTime()
        status = current.copy(pending = true, error = "")
        return current.episode
    }
}

/** Before the offer arrives, the dying player instance owns the edge. An ordinary
 * clone clears it; an acknowledged watch binds it to that episode only. */
internal data class DeathChoice(val episode: UUID?, val action: ScoutRequestPacket.Action) {
    fun request(current: UUID): ScoutRequestPacket? =
        if (episode == null || episode == current) ScoutRequestPacket(current, action) else null

    companion object {
        fun capture(episode: UUID?, dying: Boolean, relocate: Boolean): DeathChoice? {
            if (episode == null && !dying) return null
            return DeathChoice(episode, if (relocate) ScoutRequestPacket.Action.RELOCATE else ScoutRequestPacket.Action.RETURN)
        }
    }
}

internal fun acceptsWatchEpisode(known: UUID?, offered: UUID): Boolean = known == null || known == offered

internal class WatchChoiceWait(private val nanos: () -> Long = System::nanoTime) {
    private var pending: UUID? = null
    private var sentAt = 0L
    fun waiting(): Boolean = pending != null
    fun sent(episode: UUID) { pending = episode; sentAt = nanos() }
    fun accept(episode: UUID) { if (pending == episode) pending = null }
    fun expired(): UUID? {
        val episode = pending ?: return null
        if (nanos() - sentAt < 5_000_000_000L) return null
        pending = null
        return episode
    }
    fun reset() { pending = null }
}

/** Optional Door UI provider. Its server status is the only source of availability. */
object ScoutDeathClient : ScoutDeathAction {
    private var registered = false
    private var requestState = ScoutRequestState()
    private val closed = LinkedHashSet<UUID>()
    private var entering: UUID? = null
    private var timedOutEpisode: UUID? = null
    private val choiceWait = WatchChoiceWait()
    private var watchKey: String? = null
    private var choiceTimedOut = false
    private var watch: ScoutStatusPacket? = null
    private var bufferedChoice: DeathChoice? = null
    private var heldDeath: DeathScreen? = null
    private var holdingFrame = false
    private var offerGrace = 0
    private var restoring = false

    fun register() {
        if (registered) return
        DeathRecapOverlay.registerScoutAction(this)
        ClientForgeEvents.deathInput = ::captureChoice
        ClientForgeEvents.deathWatchActive = { watch != null }
        // The death screen can be temporarily replaced (e.g. the quit confirmation).
        // Retire the episode on actual player replacement, not on a screen change.
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.Clone::class.java) {
            if (entering != null && it.oldPlayer.level() === it.newPlayer.level()) {
                requestState.watchCloned()
            } else if (entering == null && watch == null) {
                heldDeath = null
                // A server-side respawn retry can still acknowledge this same
                // episode after the clone. An unbound edge must not cross it.
                if (bufferedChoice?.episode == null) bufferedChoice = null
                retireEpisode()
            }
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.LoggingOut::class.java) {
            TypedDoorClientBridge.disconnected()
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, ScreenEvent.Opening::class.java, ::opening)
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent::class.java, ::tick)
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, TickEvent.RenderTickEvent::class.java, ::renderTick)
        registered = true
    }

    // In 1.20.1 Forge brackets GameRenderer.render with these events. Skip only
    // that draw: Minecraft still presents the previous target and processes packets.
    private fun renderTick(event: TickEvent.RenderTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            if (holdingFrame) {
                Minecraft.getInstance().noRender = false
                holdingFrame = false
            }
            return
        }
        if (!requestState.awaitingWatchPosition(entering)) return
        val mc = Minecraft.getInstance()
        if (!mc.noRender && mc.player != null && mc.screen == null && mc.overlay == null) {
            mc.noRender = true
            holdingFrame = true
        }
    }

    // Cancel before init/render, not after a round trip with the modal already visible.
    private fun opening(event: ScreenEvent.Opening) {
        val screen = event.newScreen as? DeathScreen ?: return
        val mc = Minecraft.getInstance()
        if (restoring || mc.level?.levelData?.isHardcore != false || mc.player == null) return
        if (watch != null) {
            if (mc.player?.isDeadOrDying == true) {
                // A fresh native death must not be hidden by a stale watch.
                retireEpisode(watch?.episode)
                watch = null
                bufferedChoice = null
                DeathSpectatorHud.stop()
            } else {
                event.isCanceled = true
                return
            }
        }
        if (entering == null && (ClientModEvents.openClassMenuKey.isUnbound ||
            (mc.gameMode?.playerMode != GameType.SURVIVAL && !requestState.canWatch()) ||
            (requestState.status != null && !requestState.canWatch()))) return
        if (heldDeath == null) {
            heldDeath = screen
            // Vanilla death and the custom offer can be processed on adjacent client ticks.
            offerGrace = 3
            if (entering != null) DeathSpectatorHud.prepare(screen)
        }
        event.isCanceled = true
    }

    private fun restoreDeath(mc: Minecraft) {
        val screen = heldDeath
        heldDeath = null
        if (mc.screen is DeathScreen || mc.player?.isDeadOrDying != true) return
        restoring = true
        try { mc.setScreen(screen ?: DeathScreen(null, false)) } finally { restoring = false }
    }

    fun receive(packet: ScoutStatusPacket, requested: Boolean) {
        val mc = Minecraft.getInstance()
        // FinalDeath can send the offer before vanilla sends the death screen and health.
        if (mc.player == null || mc.level == null ||
            mc.level!!.levelData.isHardcore) return
        if (packet.episode == ScoutStatusPacket.RESET) {
            disconnected()
            restoreDeath(mc)
            return
        }
        val knownEpisode = watch?.episode ?: entering ?: requestState.status?.episode
        if (packet.episode in closed && !(packet.watching && timedOutEpisode == packet.episode && knownEpisode == null)) return
        if (watch != null && watch?.episode != packet.episode) {
            if (packet.watching || mc.player?.isDeadOrDying != true) return
            retireEpisode(watch?.episode)
            watch = null
            bufferedChoice = null
            choiceWait.reset()
            DeathSpectatorHud.stop()
        }
        if (packet.watching) {
            if (!acceptsWatchEpisode(knownEpisode, packet.episode)) return
            closed.remove(packet.episode)
            timedOutEpisode = null
            choiceWait.accept(packet.episode)
            choiceTimedOut = false
            if (watch == null) {
                watchKey = watchBindingLabel()
                DeathSpectatorHud.start(requireNotNull(watchKey), packet.impulse)
            }
            ClientOnboardingActions.reset()
            ClassSelectionState.selectionRequired = false
            ClassSelectionState.reselectingSpawn = false
            watch = packet
            heldDeath = null
            entering = null
            if (mc.screen is DeathScreen && mc.player?.isAlive == true) mc.setScreen(null)
            return
        }
        if (watch?.episode == packet.episode) {
            watch = null
            bufferedChoice = null
            choiceWait.reset()
            DeathSpectatorHud.stop()
            retireEpisode(packet.episode)
            return
        }
        // A duplicate completion (or a late reply to an obsolete request) must
        // not become the current status and suppress the next death's offer.
        if (!packet.available && requestState.status?.episode != packet.episode) return
        if (packet.error.isNotEmpty() && requestState.hasReplacement() && mc.player?.isAlive == true &&
            mc.player?.isSpectator != true && knownEpisode == packet.episode) {
            entering = null
            bufferedChoice = null
            heldDeath = null
            timedOutEpisode = null
            DeathSpectatorHud.stop()
            retireEpisode(packet.episode)
            return
        }
        requestState.receive(packet)
        if (requested && requestState.status?.episode == packet.episode && requestState.canWatch()) {
            beginWatch(mc, alreadySent = true)
        }
        if (entering == packet.episode && (!packet.available || packet.error.isNotEmpty())) {
            entering = null
            DeathSpectatorHud.stop()
            if (!packet.available && packet.error.isEmpty()) retireEpisode()
            restoreDeath(mc)
        }
    }

    private fun captureChoice(relocate: Boolean): Boolean {
        val dying = heldDeath != null || Minecraft.getInstance().player?.isDeadOrDying == true
        val episode = watch?.episode ?: entering ?: requestState.status?.episode?.takeIf { dying }
        if (watch != null && choiceWait.waiting()) return true
        val choice = DeathChoice.capture(episode, dying, relocate) ?: return false
        bufferedChoice = choice
        return true
    }

    private fun beginWatch(mc: Minecraft, alreadySent: Boolean) {
        val id = requestState.begin() ?: return
        entering = id
        if (bufferedChoice?.episode == null) bufferedChoice = bufferedChoice?.copy(episode = id)
        (heldDeath ?: mc.screen as? DeathScreen)?.let(DeathSpectatorHud::prepare)
        if (!alreadySent) ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(id, ScoutRequestPacket.Action.WATCH))
    }

    private fun tick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        val player = mc.player
        val active = watch
        if (active == null && entering == null && heldDeath == null && player?.isDeadOrDying != true &&
            player?.isSpectator != true) bufferedChoice = null
        // Overlap the round trip with rendering only during ordinary, bound survival play.
        // Keep the original main-thread request for startup, menus, reconnect and late offers.
        val ready = player != null && player.isAlive && active == null && entering == null &&
            requestState.status == null && heldDeath == null && mc.screen == null &&
            mc.gameMode?.playerMode == GameType.SURVIVAL && mc.level?.levelData?.isHardcore == false &&
            !ClientModEvents.openClassMenuKey.isUnbound
        ScoutStatusPacket.watchReply.publish(if (ready) mc.connection?.connection else null)
        if (player == null) return
        if (active == null) {
            if (entering != null) {
                if (requestState.watchTimedOut() || requestState.status?.pending != true) {
                    entering = null
                    DeathSpectatorHud.stop()
                    if (requestState.watchTimedOut()) timedOutEpisode = requestState.markWatchTimedOut()
                    restoreDeath(mc)
                }
                return
            }
            if (!requestState.canWatch() || ClientModEvents.openClassMenuKey.isUnbound) {
                if (heldDeath != null && (requestState.status != null || --offerGrace <= 0)) restoreDeath(mc)
                return
            }
            if (!player.isDeadOrDying && heldDeath == null) return
            beginWatch(mc, alreadySent = false)
            return
        }
        // The watch ack, replacement player, game mode and health can settle on different
        // ticks. Don't retire a live server episode or close a real death screen early.
        if (!player.isAlive || !player.isSpectator || mc.gameMode?.playerMode != GameType.SPECTATOR) {
            return
        }
        if (mc.screen is DeathScreen) mc.setScreen(null)
        if (mc.cameraEntity !== player) mc.cameraEntity = player
        restoreWatchFlight(player)
        val binding = watchBindingLabel()
        if (binding != watchKey) {
            watchKey = binding
            DeathSpectatorHud.start(binding, net.minecraft.world.phys.Vec3.ZERO)
        }
        choiceWait.expired()?.let { episode ->
            choiceTimedOut = true
            bufferedChoice = null
            ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(episode, ScoutRequestPacket.Action.WATCH))
        }
        val notice = when {
            ClientModEvents.openClassMenuKey.isUnbound -> Component.translatable("hud.scout_your_spawn.rebind").string
            choiceWait.waiting() -> "Waiting for the server…"
            choiceTimedOut -> "No reply yet. Press the spawn key to retry, or wait for the server."
            else -> active.error
        }
        DeathSpectatorHud.tick(active.available, notice)
        if (mc.screen != null) return
        val choice = bufferedChoice ?: return
        bufferedChoice = null
        val request = choice.request(active.episode) ?: return
        if (request.action == ScoutRequestPacket.Action.RELOCATE && !active.available) return
        choiceTimedOut = false
        choiceWait.sent(active.episode)
        ClassSelectorNetwork.CHANNEL.sendToServer(request)
    }

    private fun watchBindingLabel(): String = ClientModEvents.openClassMenuKey.let { key ->
        if (key.isUnbound) Component.translatable("hud.scout_your_spawn.controls").string else key.translatedKeyMessage.string
    }

    fun disconnected() {
        ScoutStatusPacket.watchReply.publish(null)
        heldDeath = null
        bufferedChoice = null
        entering = null
        timedOutEpisode = null
        watch = null
        watchKey = null
        choiceWait.reset()
        choiceTimedOut = false
        DeathSpectatorHud.stop()
        requestState = ScoutRequestState()
        closed.clear()
    }

    override fun state(screen: DeathScreen): ScoutDeathAction.State {
        val mc = Minecraft.getInstance()
        if (mc.screen !== screen || mc.player == null || mc.level?.levelData?.isHardcore != false) {
            return ScoutDeathAction.State.hidden()
        }
        val status = requestState.status ?: return ScoutDeathAction.State.hidden()
        val error = when {
            status.error.isNotBlank() -> Component.literal(status.error)
            status.location.isNotBlank() -> Component.literal("Your recovery cache: ${status.location}")
            else -> null
        }
        return ScoutDeathAction.State(status.available, status.pending, error)
    }

    override fun request(screen: DeathScreen) {
        if (!state(screen).available()) return
        val current = requestState.begin() ?: return
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(current))
    }

    override fun close(screen: DeathScreen) {
        if (entering == null && watch == null && Minecraft.getInstance().player?.isDeadOrDying != true) retireEpisode()
    }

    private fun retireEpisode(episode: UUID? = requestState.status?.episode) {
        episode?.let {
            closed += it
            if (closed.size > 64) closed.remove(closed.first())
        }
        requestState = ScoutRequestState()
    }
}
