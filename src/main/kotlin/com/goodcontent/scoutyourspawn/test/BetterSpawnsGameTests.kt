package com.goodcontent.scoutyourspawn.test

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.PlayerStartFinalizedEvent
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.network.Connection
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket
import net.minecraftforge.network.NetworkDirection
import com.goodcontent.scoutyourspawn.kit.ClassKitRepository
import com.goodcontent.scoutyourspawn.kit.KitItemStackFactory
import com.goodcontent.scoutyourspawn.kit.KitApplicator
import com.goodcontent.scoutyourspawn.kit.KitSlot
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnPoint
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.RecoveryCache
import com.goodcontent.scoutyourspawn.respawn.RecoveryCustody
import com.goodcontent.scoutyourspawn.respawn.RecoveryRecordData
import com.goodcontent.scoutyourspawn.respawn.RespawnMarker
import com.mojang.authlib.GameProfile
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.gametest.GameTestHolder
import net.minecraftforge.registries.ForgeRegistries
import java.util.UUID

@GameTestHolder(ClassSelectorMod.MOD_ID)
object BetterSpawnsGameTests {
    @JvmStatic
    @GameTest(template = "empty", batch = "spawn-admin")
    fun operatorCommands(helper: GameTestHelper) = verifySpawnCommands(helper)

    private fun testPlayer(helper: GameTestHelper): ServerPlayer = ServerPlayer(
        helper.level.server,
        helper.level,
        GameProfile(UUID.randomUUID(), "scout-your-spawn-test")
    )

    @JvmStatic
    @GameTest(template = "empty")
    fun deathScoutStoresRetainedGearAtPreviousSpawn(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val previousFeet = BlockPos(3, 2, 3)
        val previous = helper.absolutePos(previousFeet)
        helper.setBlock(previousFeet.below(), Blocks.STONE)
        PersonalRespawnService.setRespawnPoint(player, PersonalRespawnPoint(
            helper.level.dimension().location().toString(), previous.x, previous.y, previous.z))
        player.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
        player.inventory.armor[2] = ItemStack(Items.IRON_CHESTPLATE)
        player.inventory.offhand[0] = ItemStack(Items.SHIELD)
        player.health = 0f
        RecoveryCustody.beginEpisode(player)
        player.persistentData.putLong(RecoveryCustody.FINAL_TICK, helper.level.server.overworld().gameTime - 21)
        val result = RecoveryCustody.secureForScout(player)
        val record = result?.record
        helper.assertTrue(record != null, "Retained gear must be stored before Scout can begin")
        if (record != null) {
            helper.assertTrue(record.dimension == helper.level.dimension().location().toString(),
                "Recovery cache must be in the old spawn dimension")
            val cache = helper.level.getBlockEntity(previous) as? RecoveryCache.CacheEntity
            helper.assertTrue(record.pages.isNotEmpty() && record.pages.all { it == previous } &&
                cache?.recoveryId == record.id, "All recovery pages must share the cache at the old spawn")
            val stored = record.inventories.flatten()
            helper.assertTrue(stored.any { it.`is`(Items.DIAMOND) && it.count == 17 } &&
                stored.any { it.`is`(Items.IRON_CHESTPLATE) } && stored.any { it.`is`(Items.SHIELD) },
                "Main inventory, armor and offhand must all be credited to the cache")
            helper.assertTrue(player.inventory.getItem(0).isEmpty &&
                player.inventory.armor[2].isEmpty && player.inventory.offhand[0].isEmpty,
                "Retained gear must be removed from Scout")
            helper.assertTrue(RecoveryRecordData.get(helper.level.server).records[record.id] === record,
                "Recovery record must remain authoritative")
            helper.assertTrue(RecoveryCustody.secureForScout(player)?.record === record,
                "Retry must not transfer the same gear a second time")
            player.persistentData.remove(RecoveryCustody.READY)
            player.persistentData.remove(RecoveryCustody.RECOVERY)
            player.inventory.setItem(0, ItemStack(Items.EMERALD, 3))
            helper.assertTrue(RecoveryCustody.secureForScout(player) == null && player.inventory.getItem(0).count == 3 &&
                RecoveryRecordData.get(helper.level.server).records.values.single { it.owner == player.uuid } === record,
                "An older player snapshot must not start a second debit for an existing episode")
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun deathScoutReadsRemovedPlayerCapabilities(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val feet = BlockPos(3, 3, 3)
        val pos = helper.absolutePos(feet)
        helper.setBlock(feet.below(), Blocks.STONE)
        PersonalRespawnService.setRespawnPoint(player, PersonalRespawnPoint(
            helper.level.dimension().location().toString(), pos.x, pos.y, pos.z))
        player.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        fun hasCurios() = top.theillusivec4.curios.api.CuriosApi.getCuriosInventory(player).isPresent
        helper.assertTrue(hasCurios(), "Curios must be attached before death")
        player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
        player.health = 0f
        RecoveryCustody.beginEpisode(player)
        player.persistentData.putLong(RecoveryCustody.FINAL_TICK, helper.level.server.overworld().gameTime - 21)
        player.remove(net.minecraft.world.entity.Entity.RemovalReason.KILLED)
        helper.assertTrue(!hasCurios(), "Death removal must invalidate Curios before the click")
        val record = RecoveryCustody.secureForScout(player)?.record
        helper.assertTrue(!hasCurios(), "Scout must restore the removed player's invalid capability state")
        helper.assertTrue(record?.pages == listOf(pos) && record.inventories.single()[0].count == 17 &&
            player.inventory.getItem(0).isEmpty, "Scout must transfer retained gear once after removal")
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun deathScoutPreservesObstructionAndSharesOneCache(helper: GameTestHelper) {
        val feet = BlockPos(3, 3, 3)
        val pos = helper.absolutePos(feet)
        val level = helper.level
        val point = PersonalRespawnPoint(level.dimension().location().toString(), pos.x, pos.y, pos.z)
        helper.setBlock(feet.below(), Blocks.STONE)
        val players = List(2) { testPlayer(helper) }
        players.forEach {
            PersonalRespawnService.setRespawnPoint(it, point)
            it.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        }
        helper.setBlock(feet, Blocks.STONE)
        helper.setBlock(feet.above(), Blocks.STONE)
        helper.setBlock(feet.east().below(), Blocks.STONE)
        helper.setBlock(feet.east(), Blocks.AIR)
        helper.setBlock(feet.east().above(), Blocks.AIR)
        fun transfer(index: Int): BlockPos {
            val player = players[index]
            player.inventory.setItem(0, ItemStack(Items.DIAMOND, index + 1))
            player.health = 0f
            RecoveryCustody.beginEpisode(player)
            player.persistentData.putLong(RecoveryCustody.FINAL_TICK, level.server.overworld().gameTime - 21)
            val location = checkNotNull(RecoveryCustody.secureForScout(player)?.record).pages.single()
            helper.assertTrue(location != pos && location.closerThan(pos, 2.0),
                "Both recoveries must use one adjacent cache, not overwrite the obstruction")
            helper.assertBlockPresent(Blocks.STONE, feet)
            return location
        }
        val shared = transfer(0)
        val cache = level.getBlockEntity(shared) as RecoveryCache.CacheEntity
        val open = net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN
        val viewer = testPlayer(helper)
        viewer.setPos(shared.x + 0.5, shared.y + 0.5, shared.z + 0.5)
        viewer.connection = net.minecraft.server.network.ServerGamePacketListenerImpl(
            level.server, net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND), viewer)
        // ContainerOpenersCounter queries the spatial entity index, not players().
        level.addNewPlayer(viewer)
        try {
            viewer.containerMenu = net.minecraft.world.inventory.ChestMenu.sixRows(1, viewer.inventory, cache)
            helper.assertTrue(level.getBlockState(shared).getValue(open), "Viewer must open the cache")
            helper.assertTrue(transfer(1) == shared, "Both recoveries must use the same adjacent cache")
            helper.assertTrue(level.getBlockState(shared).getValue(open), "Shared deposit must preserve the open state")
            level.setBlock(shared, level.getBlockState(shared).setValue(open, false), 2)
            cache.recheckOpeners()
            helper.assertTrue(level.getBlockState(shared).getValue(open), "A stable viewer must repair a stale closed state")
        } finally {
            cache.stopOpen(viewer)
            viewer.containerMenu = viewer.inventoryMenu
            level.removePlayerImmediately(viewer, net.minecraft.world.entity.Entity.RemovalReason.DISCARDED)
        }
        helper.assertTrue(!level.getBlockState(shared).getValue(open), "Last viewer must close the cache")
        helper.assertBlockPresent(Blocks.STONE, feet.above())
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), feet.below())
        val data = RecoveryRecordData.get(level.server)
        val first = requireNotNull(data.records[requireNotNull(cache.recoveryId)])
        first.beginAudit(listOf(RecoveryRecordData.AuditSlot("fixture:0", ItemStack(Items.DIAMOND, 1))), level.gameTime)
        helper.assertTrue(cache.removeItem(0, 64).count == 1, "Second Scout must preserve the first inventory")
        cache.identify(UUID.randomUUID(), 0)
        val hopperInput = ItemStack(Items.EMERALD, 3)
        val handler = net.minecraftforge.items.wrapper.InvWrapper(cache)
        helper.assertTrue(ItemStack.matches(handler.insertItem(0, hopperInput, false), hopperInput),
            "A shell without backing SavedData must return an entire automation deposit")
        data.retireEmpty(level.server)
        helper.assertTrue(data.records[first.id]?.unresolved() == true && first.id !in data.emptied,
            "Advancing the shell must not erase an unresolved debit audit or issue a receipt")
        val second = requireNotNull(cache.recoveryId)
        cache.identify(second, 99)
        level.setBlock(shared, level.getBlockState(shared).setValue(open, true), 2)
        cache.onLoad()
        helper.assertTrue(!level.getBlockState(shared).getValue(open), "Load with no viewers must close a saved open cache")
        helper.assertTrue(cache.removeItem(0, 64).count == 2, "A stale page must rebind the second inventory at the same marker")
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "tall")
    fun landingBudgetContinuesFromAcceptedColumn(helper: GameTestHelper) {
        val feet = BlockPos(4, 32, 4)
        for (block in BlockPos.betweenClosed(feet.offset(-4, 0, -4), feet.offset(4, 0, 4))) {
            helper.setBlock(block.below(), Blocks.STONE)
            helper.setBlock(block, Blocks.AIR)
            helper.setBlock(block.above(), Blocks.AIR)
        }
        val pos = helper.absolutePos(feet)
        val player = testPlayer(helper)
        player.setPos(pos.x + .5, pos.y.toDouble(), pos.z + .5)
        val hint = PersonalRespawnPoint(helper.level.dimension().location().toString(), pos.x, pos.y, pos.z)
        try {
            val search = PersonalRespawnService.startSearch(player, hint)
            val first = search.nextSites().map { it.point }.toSet()
            helper.assertTrue(first.size == 32 && hint in first, "Expected first batch of distinct sites")
            player.setPos(pos.x + 100.5, pos.y.toDouble(), pos.z + .5)
            val next = search.nextSites().first().point
            helper.assertTrue(next !in first && kotlin.math.abs(next.x - pos.x) <= 8,
                "Search must advance, not restart or follow the moving camera")
        } finally { PersonalRespawnService.forgetSearch(player) }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty", batch = "scout-site-lock")
    fun serverLockSurvivesMovementButNotANewSession(helper: GameTestHelper) {
        val level = helper.level
        val players = level.server.playerList
        val wire = Connection(PacketFlow.SERVERBOUND)
        val channel = EmbeddedChannel(wire)
        val player = ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), "SiteLock"))
        val service = PersonalRespawnService
        try {
            players.placeNewPlayer(wire, player)
            val pos = helper.absolutePos(BlockPos(2, 2, 2))
            val point = PersonalRespawnPoint(level.dimension().location().toString(), pos.x, pos.y, pos.z)
            player.setPos(pos.x + .5, pos.y.toDouble(), pos.z + .5)
            val session = checkNotNull(service.scoutSession(player))
            fun lock() = player.connection.handleCustomPayload(ClassSelectorNetwork.CHANNEL.toVanillaPacket(
                ScoutRequestPacket(session, ScoutRequestPacket.Action.LOCK), NetworkDirection.PLAY_TO_SERVER) as ServerboundCustomPayloadPacket)
            lock()
            player.setPos(pos.x + 80.5, pos.y.toDouble(), pos.z + .5)
            fun anchor(mode: SelectionMode): PersonalRespawnPoint? {
                service.cancelSearch(player)
                service.startSearch(player, point, net.minecraft.nbt.CompoundTag().apply { putString("mode", mode.wireName) })
                return service.acceptedSite(player)
            }
            for (mode in listOf(SelectionMode.CLASS, SelectionMode.EMBARK_POINTS))
                helper.assertTrue(anchor(mode) == point, "$mode must use the server lock, not the later camera")
            service.openScouting(player, false)
            lock()
            player.setPos(pos.x + 90.5, pos.y.toDouble(), pos.z + .5)
            helper.assertTrue(anchor(SelectionMode.CLASS) == point.copy(x = pos.x + 90),
                "A stale lock must not authorize remote coordinates in a new session")
        } finally {
            service.cancelSearch(player)
            players.getPlayer(player.uuid)?.let { players.remove(it); it.discard() }
            channel.finishAndReleaseAll()
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty", batch = "scout-interrupted-search")
    fun interruptedSelectionPreservesAnchorAndValuableFloor(helper: GameTestHelper) {
        val level = helper.level
        val pos = helper.absolutePos(BlockPos.ZERO).atY(level.maxBuildHeight - 12)
        val hint = PersonalRespawnPoint(level.dimension().location().toString(), pos.x, pos.y, pos.z)
        level.setBlockAndUpdate(pos.below(), Blocks.DIAMOND_BLOCK.defaultBlockState())
        val original = testPlayer(helper)
        val replacement = testPlayer(helper)
        original.setPos(pos.x + .5, pos.y.toDouble(), pos.z + .5)
        val service = PersonalRespawnService
        try {
            helper.assertTrue(service.validateOnboardingRespawnPoint(original, hint) == null,
                "A valuable preferred floor must not be replaced")
            val search = service.startSearch(original, hint)
            helper.assertTrue(search.nextSites().none() && search.pending,
                "Rejected positions must count toward the per-tick budget")
            service.forgetSearch(original)
            service.copyRespawnState(original.persistentData.copy(), replacement.persistentData)
            replacement.setPos(pos.x + 100.5, pos.y.toDouble(), pos.z + .5)
            val resumed = service.startSearch(replacement, hint)
            helper.assertTrue(!search.current && resumed.current, "Replacement must own the only live search")
            val site = (1..40).firstNotNullOfOrNull { resumed.nextSites().firstOrNull() }
                ?: throw GameTestAssertException("Expected a local air-supported fallback")
            val feet = BlockPos(site.point.x, site.point.y, site.point.z)
            helper.assertTrue(site.emptyFloor && feet.closerThan(pos, 3.0) && level.isEmptyBlock(feet.below()),
                "The resumed search must stay at the original site and only build in air")
            service.commitPreparedRespawnPoint(replacement, site)
            helper.assertTrue(level.getBlockState(pos.below()).`is`(Blocks.DIAMOND_BLOCK) &&
                level.getBlockState(feet.below()).`is`(RespawnMarker.BLOCK.get()) && service.acceptedSite(replacement) == null,
                "Committing an alternate marker must preserve the original floor and close the search")
        } finally {
            service.cancelSearch(original)
            service.cancelSearch(replacement)
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "tall")
    fun deathScoutUsesIsolatedMarkerWithoutBlockingSharedRespawn(helper: GameTestHelper) {
        // Clear the entire nearby support band, independent of the generated terrain.
        val feet = BlockPos(4, 32, 4)
        for (block in BlockPos.betweenClosed(feet.offset(-4, -5, -4), feet.offset(4, 4, 4))) {
            helper.setBlock(block, Blocks.AIR)
        }
        val pos = helper.absolutePos(feet)
        val point = PersonalRespawnPoint(helper.level.dimension().location().toString(), pos.x, pos.y, pos.z)
        helper.setBlock(feet.below(), Blocks.STONE)
        val scout = testPlayer(helper)
        val other = testPlayer(helper)
        other.connection = net.minecraft.server.network.ServerGamePacketListenerImpl(
            helper.level.server, net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND), other)
        for (player in listOf(scout, other)) {
            PersonalRespawnService.setRespawnPoint(player, point)
            player.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        }
        scout.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
        scout.health = 0f
        RecoveryCustody.beginEpisode(scout)
        scout.persistentData.putLong(RecoveryCustody.FINAL_TICK, helper.level.server.overworld().gameTime - 21)
        val record = RecoveryCustody.secureForScout(scout)?.record
            ?: throw GameTestAssertException("An isolated marker must support Scout recovery")
        val cachePos = record.pages.single()
        helper.assertTrue(cachePos == pos, "Expected cache directly on the marker at $pos, found $cachePos")
        PersonalRespawnService.handleRespawn(other)
        helper.assertTrue(other.blockPosition() == pos.above(), "Shared respawn must land above the cache")
        helper.assertTrue(PersonalRespawnService.getRespawnPoint(other) == point, "Landing must not move the marker")
        helper.assertTrue(PersonalRespawnService.validateOnboardingRespawnPoint(other, point.copy(y = pos.y + 1)) == null,
            "A new spawn must not replace the cache with a marker")
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), feet.below())
        val shell = helper.level.getBlockEntity(pos) as? RecoveryCache.CacheEntity
        helper.assertTrue(shell?.recoveryId == record.id && shell.getItem(0).count == 17 && scout.inventory.getItem(0).isEmpty,
            "Shared respawn must preserve access to the transferred gear")
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun deathScoutFailsClosedIfPreviousSpawnCannotBeResolved(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val previousFeet = BlockPos(3, 2, 3)
        val previous = helper.absolutePos(previousFeet)
        helper.setBlock(previousFeet.below(), Blocks.STONE)
        PersonalRespawnService.setRespawnPoint(player, PersonalRespawnPoint(
            helper.level.dimension().location().toString(), previous.x, previous.y, previous.z))
        player.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
        player.health = 0f
        RecoveryCustody.beginEpisode(player)
        player.persistentData.getCompound(RecoveryCustody.SCOUT_ORIGIN).putString("dimension", "missing:dimension")
        player.persistentData.putLong(RecoveryCustody.FINAL_TICK, helper.level.server.overworld().gameTime - 21)
        helper.assertTrue(RecoveryCustody.secureForScout(player) == null, "Scout must refuse an unavailable old spawn")
        helper.assertTrue(player.inventory.getItem(0).count == 17, "Failed Scout must retain all gear")
        helper.succeed()
    }

    private class FinalizationProbe {
        var count: Int = 0
        var completedAtEvent: Boolean = false
        var kitIdAtEvent: String? = null
        var spawnIdAtEvent: String? = null

        @SubscribeEvent
        fun onFinalized(event: PlayerStartFinalizedEvent) {
            val player = event.entity as ServerPlayer
            count++
            completedAtEvent = OnboardingIntegration.hasCompletedOnboarding(player)
            kitIdAtEvent = OnboardingIntegration.getStartingKit(player)
            spawnIdAtEvent = OnboardingIntegration.getStartingSite(player)
        }
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun kitsShouldLoad(helper: GameTestHelper) {
        val kits = ClassKitRepository.load()
        val expectedIds = setOf(
            "wayfinder",
            "field_cook",
            "rail_scout",
            "flood_runner",
            "market_runner",
            "trail_wrangler"
        )
        val actualIds = kits.map { it.id }.toSet()
        if (actualIds != expectedIds) {
            throw GameTestAssertException("Expected ids $expectedIds, found $actualIds")
        }

        val wayfinder = kits.firstOrNull { it.id == "wayfinder" }
            ?: throw GameTestAssertException("Expected wayfinder kit to exist")
        if (wayfinder.items.firstOrNull()?.slot != "weapon.offhand") {
            throw GameTestAssertException("Expected wayfinder compass to target weapon.offhand")
        }

        kits.forEach { kit ->
            kit.items.forEachIndexed { index, item ->
                if (!KitSlot.isSupported(item.slot)) {
                    throw GameTestAssertException("Unsupported slot '${item.slot}' in kit '${kit.id}' item #${index + 1}")
                }
                runCatching { KitItemStackFactory.parse(item.item) }.getOrElse { error ->
                    throw GameTestAssertException("Invalid item spec in kit '${kit.id}' item #${index + 1}: ${error.message}")
                }
            }
        }

        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun schematicannonCapstoneGrantsRegisteredCreateItem(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val schematicannon = ForgeRegistries.ITEMS.getValue(ResourceLocation("create", "schematicannon"))
            ?: throw GameTestAssertException("Create Schematicannon is not registered")
        KitApplicator.giveStarterSchematicannon(player)
        helper.assertTrue(
            player.inventory.items.any { it.`is`(schematicannon) },
            "Expected the capstone grant to place a registered Create Schematicannon in player inventory"
        )
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun flyingRespawnSelectionUsesFirstSolidBlockStraightBelow(helper: GameTestHelper) {
        val requestedFeetPos = BlockPos(1, 6, 1)
        val targetFeetPos = BlockPos(1, 2, 1)
        val sideFeetPos = BlockPos(2, 5, 1)
        for (y in 2..7) helper.setBlock(BlockPos(1, y, 1), Blocks.AIR)
        helper.setBlock(targetFeetPos.below(), Blocks.STONE)
        helper.setBlock(sideFeetPos.below(), Blocks.STONE)
        helper.setBlock(sideFeetPos, Blocks.AIR)
        helper.setBlock(sideFeetPos.above(), Blocks.AIR)

        val requestedFeetAbs = helper.absolutePos(requestedFeetPos)
        val targetFeetAbs = helper.absolutePos(targetFeetPos)

        val prepared = PersonalRespawnService.prepareRespawnPoint(
            helper.level.server,
            PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = requestedFeetAbs.x,
                y = requestedFeetAbs.y,
                z = requestedFeetAbs.z
            )
        )

        helper.assertTrue(prepared.locationAdjusted, "Expected flying selection to descend to terrain")
        helper.assertTrue(prepared.sitePrepared, "Expected the terrain block to be replaced with the respawn marker")
        helper.assertTrue(
            prepared.point == PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = targetFeetAbs.x,
                y = targetFeetAbs.y,
                z = targetFeetAbs.z
            ),
            "Expected respawn point directly below the player, found ${prepared.point}"
        )
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), targetFeetPos.below())
        helper.assertBlockPresent(Blocks.AIR, targetFeetPos)
        helper.assertBlockPresent(Blocks.AIR, targetFeetPos.above())
        helper.assertBlockPresent(Blocks.STONE, sideFeetPos.below())

        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun respawnSelectionUsesFirstSolidBlockInColumn(helper: GameTestHelper) {
        val requestedFeetPos = BlockPos(3, 7, 3)
        val firstFeetPos = BlockPos(3, 5, 3)
        val lowerFeetPos = BlockPos(3, 2, 3)

        for (x in 0..7) {
            for (y in 0..7) {
                for (z in 0..7) {
                    helper.setBlock(BlockPos(x, y, z), Blocks.AIR)
                }
            }
        }

        helper.setBlock(firstFeetPos.below(), Blocks.STONE)
        helper.setBlock(lowerFeetPos.below(), Blocks.STONE)

        val requestedFeetAbs = helper.absolutePos(requestedFeetPos)
        val firstFeetAbs = helper.absolutePos(firstFeetPos)

        val prepared = PersonalRespawnService.prepareRespawnPoint(
            helper.level.server,
            PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = requestedFeetAbs.x,
                y = requestedFeetAbs.y,
                z = requestedFeetAbs.z
            )
        )

        helper.assertTrue(
            prepared.point == PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = firstFeetAbs.x,
                y = firstFeetAbs.y,
                z = firstFeetAbs.z
            ),
            "Expected first solid block in the player's column, found ${prepared.point}"
        )
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), firstFeetPos.below())
        helper.assertBlockPresent(Blocks.STONE, lowerFeetPos.below())

        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun alreadyPreparedValidRespawnSiteIsLeftInPlace(helper: GameTestHelper) {
        val requestedFeetPos = BlockPos(1, 1, 1)

        helper.setBlock(requestedFeetPos.below(), RespawnMarker.BLOCK.get())
        helper.setBlock(requestedFeetPos, Blocks.AIR)
        helper.setBlock(requestedFeetPos.above(), Blocks.AIR)

        val requestedFeetAbs = helper.absolutePos(requestedFeetPos)
        val prepared = PersonalRespawnService.prepareRespawnPoint(
            helper.level.server,
            PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = requestedFeetAbs.x,
                y = requestedFeetAbs.y,
                z = requestedFeetAbs.z
            )
        )

        helper.assertTrue(!prepared.locationAdjusted, "Expected a valid requested site to stay selected")
        helper.assertTrue(!prepared.sitePrepared, "Expected already prepared site to avoid extra block writes")
        helper.assertTrue(
            prepared.point == PersonalRespawnPoint(
                dim = helper.level.dimension().location().toString(),
                x = requestedFeetAbs.x,
                y = requestedFeetAbs.y,
                z = requestedFeetAbs.z
            ),
            "Expected prepared point to equal requested point, found ${prepared.point}"
        )
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), requestedFeetPos.below())
        helper.assertBlockPresent(Blocks.AIR, requestedFeetPos)
        helper.assertBlockPresent(Blocks.AIR, requestedFeetPos.above())

        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun respawnUpgradesOnlyStoredLegacyMarkerAndRecreatesMissingMarker(helper: GameTestHelper) {
        val player = testPlayer(helper)
        player.connection = net.minecraft.server.network.ServerGamePacketListenerImpl(
            helper.level.server, net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND), player
        )
        val feet = BlockPos(1, 2, 1)
        val unrelated = BlockPos(4, 1, 4)
        helper.setBlock(feet.below(), Blocks.STONE)
        helper.setBlock(feet, Blocks.AIR)
        helper.setBlock(feet.above(), Blocks.AIR)
        helper.setBlock(unrelated, Blocks.CRYING_OBSIDIAN)
        val absolute = helper.absolutePos(feet)
        val point = PersonalRespawnPoint(helper.level.dimension().location().toString(), absolute.x, absolute.y, absolute.z)
        PersonalRespawnService.setRespawnPoint(player, point)
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), feet.below())
        OnboardingIntegration.finalizeOnboarding(player, "spawn_only", OnboardingIntegration.buildSpawnId(point))
        // Both legacy and missing bases can have clear feet/head; safety alone must not skip repair.
        for (base in listOf(Blocks.CRYING_OBSIDIAN, Blocks.AIR, Blocks.STONE)) {
            helper.setBlock(feet.below(), base)
            PersonalRespawnService.handleRespawn(player)
            helper.assertBlockPresent(RespawnMarker.BLOCK.get(), feet.below())
            helper.assertBlockPresent(Blocks.CRYING_OBSIDIAN, unrelated)
            helper.assertTrue(PersonalRespawnService.getRespawnPoint(player) == point, "Stored location must not move")
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun markerRetainsVanillaVisualsButCannotBeMined(helper: GameTestHelper) {
        val marker = RespawnMarker.BLOCK.get().defaultBlockState()
        val vanilla = Blocks.CRYING_OBSIDIAN.defaultBlockState()
        val pos = helper.absolutePos(BlockPos(1, 1, 1))
        helper.assertTrue(marker.lightEmission == vanilla.lightEmission, "Marker must retain crying-obsidian light")
        helper.assertTrue(marker.getDestroySpeed(helper.level, pos) == -1f, "Marker must be unbreakable in survival")
        helper.assertTrue(vanilla.getDestroySpeed(helper.level, pos) > 0f, "Retired crying obsidian must remain mineable")
        helper.assertTrue(marker.requiresCorrectToolForDrops(), "Marker must require the appropriate tool")
        helper.assertFalse(net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.IRON_PICKAXE).isCorrectToolForDrops(marker), "Iron pickaxe must not harvest marker")
        helper.assertTrue(net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_PICKAXE).isCorrectToolForDrops(marker), "Diamond pickaxe must still match the tool tag (not override unbreakable hardness)")
        helper.assertTrue(RespawnMarker.BLOCK.get() is net.minecraft.world.level.block.CryingObsidianBlock, "Native particle behavior must be inherited")
        val drops = net.minecraft.world.level.block.Block.getDrops(marker, helper.level, pos, null, null, net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_PICKAXE))
        helper.assertTrue(drops.isEmpty(), "Marker must not yield a movable physics-exempt block")
        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun finalizationPublishesCommittedPlayerStartOnce(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val spawnId = "${helper.level.dimension().location()}@10,64,-5"
        val probe = FinalizationProbe()
        MinecraftForge.EVENT_BUS.register(probe)

        try {
            helper.assertTrue(
                OnboardingIntegration.finalizeOnboarding(player, "spawn_only", spawnId),
                "Expected the first finalization attempt to commit"
            )
            helper.assertFalse(
                OnboardingIntegration.finalizeOnboarding(player, "replacement", "minecraft:overworld@0,0,0"),
                "Expected repeated finalization to be ignored"
            )
            helper.assertTrue(probe.count == 1, "Expected exactly one PlayerStartFinalizedEvent, found ${probe.count}")
            helper.assertTrue(probe.completedAtEvent, "Expected onboarding to be committed before the event is published")
            helper.assertTrue(probe.kitIdAtEvent == "spawn_only", "Expected committed kit data to be visible to event listeners")
            helper.assertTrue(probe.spawnIdAtEvent == spawnId, "Expected committed spawn data to be visible to event listeners")
        } finally {
            MinecraftForge.EVENT_BUS.unregister(probe)
        }

        helper.succeed()
    }

    @JvmStatic
    @GameTest(template = "empty")
    fun bedSpawnCannotReplacePermanentStartingSpawn(helper: GameTestHelper) {
        val player = testPlayer(helper)
        val lockedRelative = BlockPos(1, 1, 1)
        helper.setBlock(lockedRelative.below(), Blocks.CRYING_OBSIDIAN)
        helper.setBlock(lockedRelative, Blocks.AIR)
        helper.setBlock(lockedRelative.above(), Blocks.AIR)

        val lockedAbsolute = helper.absolutePos(lockedRelative)
        val lockedPoint = PersonalRespawnPoint(
            dim = helper.level.dimension().location().toString(),
            x = lockedAbsolute.x,
            y = lockedAbsolute.y,
            z = lockedAbsolute.z
        )
        PersonalRespawnService.setRespawnPoint(player, lockedPoint)
        OnboardingIntegration.finalizeOnboarding(player, "spawn_only", OnboardingIntegration.buildSpawnId(lockedPoint))

        val attemptedBedSpawn = helper.absolutePos(BlockPos(3, 1, 3))
        player.setRespawnPosition(helper.level.dimension(), attemptedBedSpawn, 0.0f, false, false)

        helper.assertTrue(
            PersonalRespawnService.getRespawnPoint(player) == lockedPoint,
            "Expected the permanent starting spawn to remain stored after using a bed"
        )
        helper.assertTrue(
            player.respawnPosition == lockedAbsolute,
            "Expected the vanilla respawn mirror to remain at the permanent starting spawn"
        )
        helper.assertTrue(player.isRespawnForced, "Expected the permanent starting spawn to remain forced")
        helper.succeed()
    }
}
