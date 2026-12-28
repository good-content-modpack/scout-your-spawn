package com.goodcontent.scoutyourspawn.test

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.ServerEvents
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnEvents
import com.goodcontent.scoutyourspawn.respawn.SpawnSelection
import net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.integration.doorFixtureAvailable
import com.goodcontent.scoutyourspawn.mixin.GameTestInfoAccessor
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.FinalizeSelectionPacket
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnPoint
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.RecoveryCache
import com.goodcontent.scoutyourspawn.respawn.RecoveryCustody
import com.goodcontent.scoutyourspawn.respawn.RecoveryRecordData
import com.mojang.authlib.GameProfile
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestGenerator
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.GameTestInfo
import net.minecraft.gametest.framework.GameTestListener
import net.minecraft.gametest.framework.TestFunction
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.GameRules
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraftforge.fml.ModList
import net.minecraftforge.gametest.GameTestHolder
import net.minecraftforge.network.NetworkDirection
import net.minecraftforge.registries.ForgeRegistries
import top.theillusivec4.curios.api.CuriosApi
import java.util.UUID

/** Paired server test: real Door finalization and PlayerList replacement, not a client click. */
@GameTestHolder(ClassSelectorMod.MOD_ID)
object DeathScoutGameTests {
    class ModeVeto(private val id: UUID, private val mode: GameType, private var remaining: Int = 1) {
        var blocked = false
        @net.minecraftforge.eventbus.api.SubscribeEvent
        fun mode(event: net.minecraftforge.event.entity.player.PlayerEvent.PlayerChangeGameModeEvent) {
            if (remaining > 0 && event.entity.uuid == id && event.newGameMode == mode) {
                remaining--
                blocked = true
                event.isCanceled = true
            }
        }
    }

    @JvmStatic
    @GameTestGenerator
    fun pairedTests(): List<TestFunction> {
        if (!doorFixtureAvailable(DoorBridgeAvailability.available(),
                java.lang.Boolean.getBoolean("scout_your_spawn.gametest.requireDoorBridge"))) return emptyList()
        val scenarios = listOf("immediate", "direct", "fail-closed", "watch-return", "watch-relocate",
            "watch-set-here", "retry", "watch-home", "watch-blocked", "watch-no-cache", "watch-adjacent", "watch-drift", "watch-veto",
            "watch-missing-return", "watch-missing-relocate", "watch-missing-before", "watch-release-veto",
            "watch-lost-episode", "watch-hazard", "watch-login-veto", "direct-veto", "watch-admin", "watch-resume", "watch-budget-return")
        fun test(scenario: String, providers: Boolean): TestFunction {
            val name = if (providers) "retained-$scenario" else scenario
            return TestFunction("scout-$name", "deathscout.$name", "scout_your_spawn:scoutyourspawngametests.empty",
                160, 0L, true) { request(it, scenario, providers) }
        }
        val tests = scenarios.map { test(it, false) }
        if (!listOf("configurabledeath", "curios", "keepcuriosinventory").all(ModList.get()::isLoaded)) return tests
        return tests + listOf("watch-return", "watch-no-cache", "watch-set-here", "watch-release-veto", "direct").map { test(it, true) }
    }

    private fun removeFixtureRecoveries(server: net.minecraft.server.MinecraftServer, owner: UUID) {
        val data = RecoveryRecordData.get(server)
        val owned = data.records.values.filter { it.owner == owner }
        val ids = owned.mapTo(hashSetOf()) { it.id }
        for (record in owned) data.discardRecord(record)
        for (record in owned) {
            val level = PersonalRespawnService.resolveLevel(server, record.dimension) ?: continue
            for (pos in record.pages) {
                if (!level.hasChunkAt(pos)) continue
                val cache = level.getBlockEntity(pos) as? RecoveryCache.CacheEntity ?: continue
                if (cache.recoveryId !in ids) continue
                val shared = data.records.values.any { it.dimension == record.dimension && pos in it.pages }
                if (shared) data.repairBinding(cache, record.dimension) else level.removeBlock(pos, false)
            }
        }
    }

    private fun request(helper: GameTestHelper, scenario: String, providers: Boolean) {
        val transientFailure = scenario == "fail-closed"
        val immediate = scenario == "immediate"
        val watch = scenario.startsWith("watch-") || scenario == "retry"
        val confirmSite = scenario in setOf("watch-set-here", "retry", "watch-home", "watch-drift", "watch-release-veto")
        val level = helper.level
        val players = level.server.playerList
        val id = UUID.randomUUID()
        val player = ServerPlayer(level.server, level, GameProfile(id, "ScoutFixture"))
        val wire = Connection(PacketFlow.SERVERBOUND)
        var fixtureChannel: EmbeddedChannel? = null
        var cameraTarget: ArmorStand? = null
        val veto = when {
            scenario == "direct-veto" -> ModeVeto(id, GameType.SPECTATOR)
            scenario == "watch-login-veto" -> ModeVeto(id, GameType.SURVIVAL, 5)
            scenario.endsWith("-veto") -> ModeVeto(id, GameType.SURVIVAL)
            else -> null
        }
        var cleaned = false
        fun cleanup() {
            if (cleaned) return
            cleaned = true
            var error: Throwable? = null
            fun release(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    val aggregate = error ?: IllegalStateException("Death Scout fixture cleanup failed").also { error = it }
                    aggregate.addSuppressed(failure)
                }
            }
            release { veto?.let { net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(it) } }
            release { cameraTarget?.discard() }
            release { players.getPlayer(id)?.let { try { players.remove(it) } finally { it.discard() } } }
            release { fixtureChannel?.finishAndReleaseAll() }
            release { removeFixtureRecoveries(level.server, id) }
            error?.let { throw it }
        }
        val test = (helper as GameTestInfoAccessor).`scoutYourSpawn$testInfo`()
        test.addListener(object : GameTestListener {
            override fun testStructureLoaded(info: GameTestInfo) = Unit
            override fun testPassed(info: GameTestInfo) { cleanup() }
            override fun testFailed(info: GameTestInfo) {
                try { cleanup() } catch (failure: Throwable) {
                    val primary = info.error
                    if (primary != null) primary.addSuppressed(failure) else throw failure
                }
            }
        })
        fun step(tick: Long, action: () -> Unit) = helper.runAtTickTime(tick) { action() }
        val channel = EmbeddedChannel(wire).also { fixtureChannel = it }
        players.placeNewPlayer(wire, player)
        // Isolate the landing from falling blocks and water outside the 1x1 template.
        // The 16-block search can reach other fixtures' platforms. Keep the no-floor
        // case above their search band and its death impact below build height.
        val depth = if (scenario == "watch-budget-return") 26 else 36
        val feet = BlockPos(3, level.maxBuildHeight - helper.absolutePos(BlockPos.ZERO).y - depth, 3)
        val pos = helper.absolutePos(feet)
        helper.setBlock(feet.below(), Blocks.STONE)
        helper.setBlock(feet, Blocks.AIR)
        helper.setBlock(feet.above(), Blocks.AIR)
        val point = PersonalRespawnPoint(level.dimension().location().toString(), pos.x, pos.y, pos.z)
        val destination = pos.east(2)
        val chosen = point.copy(x = destination.x)
        PersonalRespawnService.setRespawnPoint(player, point)
        OnboardingIntegration.finalizeOnboarding(player, "spawn_only", OnboardingIntegration.buildSpawnId(point))
        player.setGameMode(GameType.SURVIVAL)
        player.setNoGravity(true)
        player.setPos(pos.x + 0.5, pos.y + 20.0, pos.z + 0.5)
        // Provider runs seed only the original live player. No post-death injection,
        // vanilla keepInventory override or manual restoration can satisfy these checks.
        fun curios(owner: ServerPlayer) = CuriosApi.getCuriosInventory(owner).resolve().orElseThrow()
        fun head(owner: ServerPlayer) = curios(owner).getStacksHandler("head").orElseThrow().stacks
        val kit = if (!providers) emptyList() else listOf(
            ItemStack(Items.DIAMOND, 17), ItemStack(Items.EMERALD, 8), ItemStack(Items.IRON_CHESTPLATE),
            ItemStack(Items.SHIELD), ItemStack(checkNotNull(ForgeRegistries.ITEMS.getValue(ResourceLocation("create", "goggles"))))
        ).onEach { it.orCreateTag.putUUID("Fixture", id) }
        val cached = scenario != "watch-return" && scenario != "watch-no-cache"
        fun verifyOwnership(owner: ServerPlayer, cached: Boolean) {
            val held = (0 until owner.inventory.containerSize).map(owner.inventory::getItem) +
                curios(owner).curios.values.flatMap { group ->
                    listOf(group.stacks, group.cosmeticStacks).flatMap { (0 until it.slots).map(it::getStackInSlot) }
                }
            val records = RecoveryRecordData.get(level.server).records.values.filter { it.owner == id }
            val cacheStacks = records.flatMap { it.inventories.flatten() }
            helper.assertTrue(records.size == (if (cached) 1 else 0) && records.none { it.unresolved() },
                "Unexpected recovery records for $scenario")
            for (expected in kit) {
                fun count(stacks: List<ItemStack>) = stacks.filter { ItemStack.isSameItemSameTags(expected, it) }.sumOf { it.count }
                helper.assertTrue(count(held) == (if (cached) 0 else expected.count) && count(cacheStacks) == (if (cached) expected.count else 0),
                    "$scenario: expected $expected in ${if (cached) "cache" else "player"}; held=${count(held)}, cached=${count(cacheStacks)}")
            }
            if (!cached) helper.assertTrue(ItemStack.matches(kit.last(), head(owner).getStackInSlot(0)), "Curio must stay equipped")
        }
        fun verifyRejoin(owner: ServerPlayer) {
            // PlayerList saves on logout and reloads the same UUID into a fresh player.
            val mode = owner.gameMode.gameModeForPlayer
            val home = PersonalRespawnService.getRespawnPoint(owner)
            val scouting = PersonalRespawnService.isReselectingSpawn(owner)
            players.remove(owner)
            val connection = Connection(PacketFlow.SERVERBOUND)
            val rejoin = EmbeddedChannel(connection)
            try {
                val loaded = ServerPlayer(level.server, level, owner.gameProfile)
                players.placeNewPlayer(connection, loaded)
                verifyOwnership(loaded, cached)
                helper.assertTrue(loaded.gameMode.gameModeForPlayer == mode && PersonalRespawnService.getRespawnPoint(loaded) == home &&
                    PersonalRespawnService.isReselectingSpawn(loaded) == scouting && !RecoveryCustody.watching(loaded),
                    "$scenario: rejoining must preserve mode, home and scouting state")
            } finally {
                try { players.getPlayer(id)?.let(players::remove) } finally { rejoin.finishAndReleaseAll() }
            }
        }
        step(65) {
            if (providers) {
                helper.assertTrue(!level.gameRules.getBoolean(GameRules.RULE_KEEPINVENTORY), "Vanilla retention would mask the provider")
                player.inventory.setItem(0, kit[0].copy())
                player.inventory.setItem(15, kit[1].copy())
                player.inventory.armor[2] = kit[2].copy()
                player.inventory.offhand[0] = kit[3].copy()
                // Curios revalidates equipped stacks on clone; use a real tagged accessory.
                val slot = head(player)
                helper.assertTrue(slot.isItemValid(0, kit.last()) && slot.insertItem(0, kit.last().copy(), false).isEmpty,
                    "Create goggles must equip in curios:head")
                verifyOwnership(player, false)
            }
            if (scenario == "watch-missing-before") PersonalRespawnService.clearRespawnPoint(player)
            player.invulnerableTime = 0
            player.hurt(player.damageSources().fellOutOfWorld(), 1000f)
            helper.assertTrue(player.isDeadOrDying && player.persistentData.hasUUID(RecoveryCustody.EPISODE),
                "Final death must arm Scout")
        }
        val clickTick = if (immediate) 66L else 110L
        step(clickTick) {
            // Supply a retained item after the native drop path, not a second copy of a drop.
            if (providers) helper.assertTrue(player.inventory.getItem(0).isEmpty && player.inventory.getItem(15).isEmpty,
                "Configurable Death must take custody before respawn")
            else if (!watch) player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
            val tag = player.persistentData
            val episode = tag.getUUID(RecoveryCustody.EPISODE)
            val expected = FriendlyByteBuf(Unpooled.buffer())
            try {
                ClassSelectorNetwork.CHANNEL.encodeMessage(ScoutStatusPacket(episode, true, false), expected)
                val advertised = channel.outboundMessages().filterIsInstance<ClientboundCustomPayloadPacket>().any { packet ->
                    if (packet.identifier.namespace != ClassSelectorMod.MOD_ID) return@any false
                    val data = packet.data
                    try { data == expected } finally { data.release() }
                }
                helper.assertTrue(advertised, "The dead client must receive an enabled Scout offer")
            } finally { expected.release() }
            // A missing custody origin must prevent a debit but not a requested relocation.
            if (transientFailure) tag.getCompound(RecoveryCustody.SCOUT_ORIGIN).putString("dimension", "missing:dimension")
            val first = if (watch) ScoutRequestPacket.Action.WATCH else ScoutRequestPacket.Action.RELOCATE
            val request = ClassSelectorNetwork.CHANNEL.toVanillaPacket(ScoutRequestPacket(episode, first), NetworkDirection.PLAY_TO_SERVER)
            // Model native retention through the actual PlayerList clone rather than
            // transferring from the dead entity. Never change how death drops were run.
            val keep = level.gameRules.getRule(GameRules.RULE_KEEPINVENTORY)
            val original = keep.get()
            try {
                if (!watch && !providers) keep.set(true, level.server)
                if (scenario == "direct-veto") net.minecraftforge.common.MinecraftForge.EVENT_BUS.register(checkNotNull(veto))
                player.connection.handleCustomPayload(request as ServerboundCustomPayloadPacket)
                if (scenario == "direct-veto") helper.assertTrue(veto?.blocked == true && !player.connection.player.isSpectator,
                    "Direct relocation must actually encounter the spectator veto")
            } finally {
                if (!watch && !providers) keep.set(original, level.server)
            }
        }
        if (watch) step(clickTick + 1) {
            val watcher = checkNotNull(players.getPlayer(id))
            helper.assertTrue(watcher.isSpectator && watcher.abilities.flying && watcher.abilities.invulnerable,
                "Watch must start with spectator abilities")
            // Vanilla redirects a spectator's attack into a camera attachment. Simulate a
            // follow-up combat click and a stale abilities write before the next server tick.
            val target = ArmorStand(level, watcher.x, watcher.y, watcher.z)
            cameraTarget = target
            level.addFreshEntity(target)
            watcher.attack(target)
            helper.assertTrue(watcher.camera === target, "Fixture must exercise vanilla spectator camera attachment")
            watcher.abilities.flying = false
            watcher.abilities.mayfly = false
            watcher.abilities.invulnerable = false
            val health = watcher.health
            helper.assertTrue(!watcher.hurt(watcher.damageSources().fellOutOfWorld(), 2f) && watcher.health == health,
                "Even damage bypassing normal invulnerability must not hit the death spectator")
        }
        if (watch) step(clickTick + 2) {
            val next = checkNotNull(players.getPlayer(id))
            helper.assertTrue(next !== player && next.isSpectator && RecoveryCustody.watching(next) &&
                !PersonalRespawnService.isReselectingSpawn(next) &&
                PersonalRespawnService.getRespawnPoint(next) == point.takeUnless { scenario == "watch-missing-before" } &&
                next.y > pos.y + 10 && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                "Watch must enter at death without relocation or a cache")
            helper.assertTrue(next.camera === next && next.abilities.flying && next.abilities.mayfly &&
                next.abilities.invulnerable, "Watch must recover free flight and the player's own camera")
            if (providers) verifyOwnership(next, false)
            else next.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
            val episode = next.persistentData.getUUID(RecoveryCustody.EPISODE)
            veto?.let { net.minecraftforge.common.MinecraftForge.EVENT_BUS.register(it) }
            val choice = when {
                scenario in setOf("watch-return", "watch-blocked", "watch-veto", "watch-missing-return", "watch-missing-before", "watch-hazard") -> ScoutRequestPacket.Action.RETURN
                else -> ScoutRequestPacket.Action.RELOCATE
            }
            fun send(packet: ScoutRequestPacket) {
                val wirePacket = ClassSelectorNetwork.CHANNEL.toVanillaPacket(packet, NetworkDirection.PLAY_TO_SERVER)
                next.connection.handleCustomPayload(wirePacket as ServerboundCustomPayloadPacket)
            }
            send(ScoutRequestPacket(UUID.randomUUID(), ScoutRequestPacket.Action.RELOCATE))
            helper.assertTrue(next.inventory.getItem(0).count == 17 && RecoveryCustody.watching(next), "Stale action changed watch")
            if (confirmSite) {
                // Prepare the landing column when the watcher arrives, not before the death delay.
                level.setBlockAndUpdate(destination.below(), Blocks.STONE.defaultBlockState())
                for (height in 0..2) level.setBlockAndUpdate(destination.above(height), Blocks.AIR.defaultBlockState())
                val watched = if (scenario == "retry") pos else destination
                next.setPos(watched.x + .5, watched.y + 1.5, watched.z + .5)
                val camera = next.position()
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.SET_HERE))
                helper.assertTrue(RecoveryCustody.watching(next) && next.position() == camera &&
                    next.inventory.getItem(0).count == 17 && PersonalRespawnService.getRespawnPoint(next) == point &&
                    level.getBlockEntity(pos) == null && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Retired direct landing must preserve watch, old spawn and inventory without creating a cache")
                next.setPos(destination.x + .5, destination.y + 1.5, destination.z + .5)
            }
            if (scenario == "watch-no-cache") {
                for (candidate in BlockPos.withinManhattan(pos, 3, 1, 3))
                    if (candidate != pos.below()) level.setBlockAndUpdate(candidate, Blocks.STONE.defaultBlockState())
                level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState())
            }
            if (scenario == "watch-hazard") {
                level.setBlockAndUpdate(pos.west(), Blocks.CACTUS.defaultBlockState())
                level.setBlockAndUpdate(destination.below(), Blocks.STONE.defaultBlockState())
                for (height in 0..2) level.setBlockAndUpdate(destination.above(height), Blocks.AIR.defaultBlockState())
            }
            if (scenario == "watch-adjacent" || scenario == "watch-blocked") {
                level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState())
                level.setBlockAndUpdate(destination.below(), Blocks.STONE.defaultBlockState())
                for (height in 0..2) level.setBlockAndUpdate(destination.above(height), Blocks.AIR.defaultBlockState())
            }
            if (scenario == "watch-budget-return") {
                level.setBlockAndUpdate(pos.below(), Blocks.OAK_FENCE.defaultBlockState())
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.RETURN))
                helper.assertTrue(next.isSpectator && PersonalRespawnService.returning(next),
                    "A return without walkable terrain must yield after its first batch")
                return@step
            }
            if (scenario == "watch-admin") {
                helper.assertTrue(PersonalRespawnService.beginSpawnReselection(next), "Admin reselection should start")
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.RETURN))
                helper.assertTrue(!RecoveryCustody.watching(next) && PersonalRespawnService.isReselectingSpawn(next) &&
                    next.isSpectator && next.inventory.getItem(0).count == 17, "Admin reselection must retire watch without a debit")
                cleanup()
                helper.succeed()
                return@step
            }
            if (scenario == "watch-login-veto") {
                val home = ScoutRequestPacket(episode, ScoutRequestPacket.Action.RETURN)
                repeat(4) { send(home) }
                val before = channel.outboundMessages().size
                PersonalRespawnEvents.reconcile(next, login = true)
                val synced = channel.outboundMessages().drop(before).filterIsInstance<ClientboundCustomPayloadPacket>().any {
                    if (it.identifier.namespace != ClassSelectorMod.MOD_ID) return@any false
                    val buf = it.data
                    try {
                        buf.readVarInt() // channel discriminator
                        val status = ScoutStatusPacket.decode(buf)
                        status.watching && status.episode == episode && status.error.isNotEmpty()
                    } finally { buf.release() }
                }
                helper.assertTrue(next.isSpectator && synced, "Login during repeated vetoes must publish watch controls")
                send(home)
                helper.assertTrue(!next.isSpectator && !RecoveryCustody.watching(next) && next.inventory.getItem(0).count == 17,
                    "Manual return must wake the pending choice and keep gear")
                next.setGameMode(GameType.SPECTATOR)
                ServerEvents.onPlayerJoin(PlayerLoggedInEvent(next))
                helper.assertTrue(next.isSpectator && PersonalRespawnService.releaseId(next) == null,
                    "An unrelated spectator login must not start a survival release")
                cleanup()
                helper.succeed()
                return@step
            }
            if (scenario == "watch-lost-episode") {
                next.persistentData.remove(RecoveryCustody.EPISODE)
                return@step
            }
            if (scenario == "watch-missing-return" || scenario == "watch-missing-relocate") {
                next.persistentData.remove(RecoveryCustody.SCOUT_ORIGIN)
                PersonalRespawnService.clearRespawnPoint(next)
            }
            send(ScoutRequestPacket(episode, choice))
            if (scenario != "watch-veto") send(ScoutRequestPacket(episode, choice))
            else helper.assertTrue(veto?.blocked == true && next.isSpectator, "First survival release must be vetoed")
            if (scenario == "watch-set-here") {
                // A delayed Return from the same episode cannot cancel an accepted relocation.
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.RETURN))
            }
        }
        val checkTick = when {
            scenario == "watch-budget-return" -> clickTick + 40
            transientFailure || scenario == "watch-veto" || scenario == "direct-veto" -> 140L
            else -> clickTick + 5
        }
        step(checkTick) {
            val next = checkNotNull(players.getPlayer(id))
            helper.assertTrue(next !== player && player.connection.player === next && next.isAlive,
                "Respawn must replace the dead player on the same connection")
            if (transientFailure || scenario.startsWith("watch-missing-") || scenario == "direct-veto") {
                val relocating = transientFailure || scenario == "watch-missing-relocate" || scenario == "direct-veto"
                val stack = next.inventory.getItem(0)
                helper.assertTrue(next.isSpectator == relocating && PersonalRespawnService.isReselectingSpawn(next) == relocating &&
                    !RecoveryCustody.watching(next) && !next.persistentData.contains(RecoveryCustody.REQUESTED) &&
                    next.blockPosition().closerThan(pos, 2.0) && stack.`is`(Items.DIAMOND) && stack.count == 17 &&
                    RecoveryRecordData.get(level.server).records.values.none { it.owner == id } &&
                    level.getBlockEntity(pos) !is RecoveryCache.CacheEntity,
                    "Missing origin must preserve the requested action and all gear without a cache")
                cleanup()
                helper.succeed()
                return@step
            }
            if (watch) helper.assertTrue(!RecoveryCustody.watching(next), "Choice must retire death spectator")
            if (providers) verifyOwnership(next, cached)
            if (scenario == "watch-budget-return") {
                helper.assertTrue(!PersonalRespawnService.returning(next) && next.gameMode.gameModeForPlayer == GameType.SURVIVAL &&
                    next.blockPosition().closerThan(pos, 4.0) && level.getBlockState(pos.below()).`is`(Blocks.OAK_FENCE) &&
                    level.getBlockState(next.blockPosition().below()).`is`(Blocks.STONE) &&
                    PersonalRespawnService.getRespawnPoint(next) == point && next.inventory.getItem(0).count == 17,
                    "Expected budgeted return near $pos; got ${next.blockPosition()} on ${level.getBlockState(next.blockPosition().below())}, " +
                        "original floor=${level.getBlockState(pos.below())}, mode=${next.gameMode.gameModeForPlayer}, " +
                        "spawn=${PersonalRespawnService.getRespawnPoint(next)}, gear=${next.inventory.getItem(0)}, searching=${PersonalRespawnService.returning(next)}")
                cleanup()
                helper.succeed()
                return@step
            }
            if (scenario == "watch-no-cache" || scenario == "watch-blocked") {
                helper.assertTrue(level.getBlockState(pos).`is`(Blocks.CHEST) && next.inventory.getItem(0).count == 17 &&
                    RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Obstruction must not destroy the chest or debit gear")
                if (scenario == "watch-no-cache") {
                    helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next),
                        "Cache failure must still start scouting")
                    if (providers) verifyRejoin(next)
                } else {
                    helper.assertTrue(!next.isSpectator && next.blockPosition() != pos && next.blockPosition().closerThan(pos, 4.0) &&
                        PersonalRespawnService.getRespawnPoint(next) == point, "Blocked return must land nearby without moving home")
                }
                cleanup()
                helper.succeed()
                return@step
            }
            if (scenario == "watch-hazard") {
                helper.assertTrue(next.gameMode.gameModeForPlayer == GameType.SURVIVAL &&
                    next.blockPosition() != pos && next.blockPosition().closerThan(pos, 4.0) &&
                    next.inventory.getItem(0).count == 17 && PersonalRespawnService.getRespawnPoint(next) == point,
                    "An adjacent hazard must move the landing, not the home or gear")
                cleanup()
                helper.succeed()
                return@step
            }
            if (scenario == "watch-return" || scenario == "watch-veto" || scenario == "watch-lost-episode") {
                helper.assertTrue(!next.isSpectator && !next.abilities.flying && !next.abilities.invulnerable &&
                    next.inventory.getItem(0).count == 17 &&
                    next.blockPosition() == pos && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Return must keep the slot and land at the saved spawn without creating a cache")
                if (providers) verifyRejoin(next)
                cleanup()
                helper.succeed()
                return@step
            }
            helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next),
                "Scout must enter reselection; mode=${next.gameMode.gameModeForPlayer} at ${next.blockPosition()}, home=$pos, block=${level.getBlockState(pos)}")
            val record = RecoveryRecordData.get(level.server).records.values.single { it.owner == id }
            val shell = level.getBlockEntity(record.pages.single()) as? RecoveryCache.CacheEntity
            helper.assertTrue(shell?.recoveryId == record.id && shell.getItem(0).count == 17 &&
                next.inventory.items.none { it.`is`(Items.DIAMOND) }, "Only the recovery cache may retain the gear")
            if (scenario == "watch-resume") {
                val service = PersonalRespawnService
                val site = pos.above(20)
                level.setBlockAndUpdate(site.below(), Blocks.DIAMOND_BLOCK.defaultBlockState())
                next.setPos(site.x + .5, site.y.toDouble(), site.z + .5)
                val packet = FinalizeSelectionPacket(SpawnSelection(checkNotNull(service.scoutSession(next)), point.copy(y = site.y)))
                next.connection.handleCustomPayload(ClassSelectorNetwork.CHANNEL.toVanillaPacket(
                    packet, NetworkDirection.PLAY_TO_SERVER) as ServerboundCustomPayloadPacket)
                helper.assertTrue(service.acceptedSite(next) == point.copy(y = site.y) && next.isSpectator,
                    "The first batch must leave an accepted site pending")
                // Exercise the login handlers without a second confirmation or a real client.
                service.forgetSearch(next)
                next.setPos(site.x + 100.5, site.y.toDouble(), site.z + .5)
                ServerEvents.onPlayerJoin(PlayerLoggedInEvent(next))
                step(clickTick + 40) {
                    helper.assertTrue(next.gameMode.gameModeForPlayer == GameType.SURVIVAL && next.blockPosition().closerThan(site, 3.0) &&
                        service.acceptedSite(next) == null && service.scoutSession(next) == null && next.respawnPosition == next.blockPosition() &&
                        level.getBlockState(site.below()).`is`(Blocks.DIAMOND_BLOCK) && shell?.getItem(0)?.count == 17,
                        "Resumed settlement must land at the original choice, preserving the valuable floor and cached gear")
                    cleanup()
                    helper.succeed()
                }
                return@step
            }
            if (scenario == "watch-adjacent") helper.assertTrue(record.pages.single() != pos &&
                level.getBlockState(pos).`is`(Blocks.CHEST), "Use a nearby cache without replacing the obstruction")
            if (confirmSite) {
                helper.assertTrue(next.blockPosition() == pos.above() && record.pages.single() == pos &&
                    !PersonalRespawnService.hasRespawnPoint(next), "Scouting must start over home $pos, got ${next.blockPosition()}, cache=${record.pages}")
                fun confirm() {
                    // A stale client sample must not load or commit a remote column.
                    val sampleX = if (scenario == "watch-drift") next.blockX + 256 else next.blockX
                    val hint = PersonalRespawnPoint(point.dim, sampleX, next.blockY, next.blockZ)
                    fun submit(session: UUID) = next.connection.handleCustomPayload(ClassSelectorNetwork.CHANNEL.toVanillaPacket(
                        FinalizeSelectionPacket(SpawnSelection(session, hint)), NetworkDirection.PLAY_TO_SERVER) as ServerboundCustomPayloadPacket)
                    submit(UUID.randomUUID())
                    helper.assertTrue(PersonalRespawnService.isReselectingSpawn(next), "Stale confirmation changed this scouting session")
                    submit(checkNotNull(PersonalRespawnService.scoutSession(next)))
                }
                if (scenario != "watch-home") next.setPos(destination.x + .5, destination.y + 1.5, destination.z + .5)
                if (scenario == "retry" || scenario == "watch-home") {
                    if (scenario == "retry") level.setBlockAndUpdate(destination.below(), Blocks.BEDROCK.defaultBlockState())
                    val alternative = destination.west()
                    level.setBlockAndUpdate(alternative.below(), Blocks.STONE.defaultBlockState())
                    for (height in 0..2) level.setBlockAndUpdate(alternative.above(height), Blocks.AIR.defaultBlockState())
                    confirm()
                    val saved = checkNotNull(PersonalRespawnService.getRespawnPoint(next))
                    val landing = BlockPos(saved.x, saved.y, saved.z)
                    helper.assertTrue(!next.isSpectator && !PersonalRespawnService.isReselectingSpawn(next) &&
                        next.blockPosition() == landing && next.respawnPosition == landing && landing == alternative &&
                        OnboardingIntegration.getStartingSite(next) == OnboardingIntegration.buildSpawnId(saved) &&
                        (scenario != "retry" || level.getBlockState(destination.below()).`is`(Blocks.BEDROCK)) &&
                        level.getBlockEntity(pos) === shell && shell?.getItem(0)?.count == 17 &&
                        next.inventory.items.none { it.`is`(Items.DIAMOND) },
                        "One confirmation must land nearby without changing bedrock or the home cache; got $landing")
                    cleanup()
                    helper.succeed()
                    return@step
                }
                confirm()
                if (scenario == "watch-release-veto") {
                    val release = checkNotNull(PersonalRespawnService.releaseId(next))
                    helper.assertTrue(veto?.blocked == true && next.isSpectator && PersonalRespawnService.scoutSession(next) == null &&
                        PersonalRespawnService.getRespawnPoint(next) == chosen, "Settlement must commit before retrying release")
                    fun retry(session: UUID) = next.connection.handleCustomPayload(ClassSelectorNetwork.CHANNEL.toVanillaPacket(
                        ScoutRequestPacket(session, ScoutRequestPacket.Action.RELEASE), NetworkDirection.PLAY_TO_SERVER) as ServerboundCustomPayloadPacket)
                    retry(UUID.randomUUID())
                    helper.assertTrue(next.isSpectator, "Stale retry must not release this session")
                    retry(release)
                    helper.assertTrue(PersonalRespawnService.releaseId(next) == null, "Retry must finish the pending release")
                }
                if (providers) verifyOwnership(next, true)
                helper.assertTrue(next.gameMode.gameModeForPlayer == GameType.SURVIVAL && !next.abilities.flying &&
                    !PersonalRespawnService.isReselectingSpawn(next) && next.blockPosition() == destination &&
                    next.respawnPosition == destination && PersonalRespawnService.getRespawnPoint(next) == chosen &&
                    OnboardingIntegration.getStartingSite(next) == OnboardingIntegration.buildSpawnId(chosen) &&
                    shell?.getItem(0)?.count == 17 && next.inventory.items.none { it.`is`(Items.DIAMOND) },
                    "Expected survival at $destination with cached gear; got ${next.blockPosition()}, " +
                        "spawn=${next.respawnPosition}, ground=${level.getBlockState(destination.below())}, " +
                        "feet=${level.getBlockState(destination)}, head=${level.getBlockState(destination.above())}")
            }
            if (providers) verifyRejoin(next)
            cleanup()
            helper.succeed()
        }
    }
}
