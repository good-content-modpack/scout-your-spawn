package com.goodcontent.scoutyourspawn.respawn

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.tags.BlockTags
import net.minecraft.tags.FluidTags
import net.minecraft.world.entity.Pose
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.Vec3

/** Non-mutating checks shared by the preview, settlement and survival release. */
internal object LandingSafety {
    inline fun firstSturdyBase(origin: BlockPos, minY: Int, maxYExclusive: Int, sturdy: (BlockPos) -> Boolean): BlockPos? {
        val cursor = BlockPos.MutableBlockPos()
        for (y in origin.y.coerceAtMost(maxYExclusive - 3) downTo minY) {
            cursor.set(origin.x, y, origin.z)
            if (sturdy(cursor)) return cursor.immutable()
        }
        return null
    }

    internal inline fun overlapsLandingColumn(feet: BlockPos, isCache: (BlockPos) -> Boolean): Boolean =
        (-1..1).any { isCache(feet.above(it)) }

    fun overlapsCache(level: Level, feet: BlockPos): Boolean =
        overlapsLandingColumn(feet) { level.getBlockState(it).`is`(RecoveryCache.BLOCK.get()) }

    fun canInspect(level: Level, feet: BlockPos): Boolean =
        level.isInWorldBounds(feet.below()) && level.isInWorldBounds(feet.above()) &&
            level.worldBorder.isWithinBounds(feet) && level.hasChunkAt(feet)

    fun canPrepareMarker(level: Level, feet: BlockPos, repairMissingMarker: Boolean = false): Boolean {
        if (!canInspect(level, feet) || overlapsCache(level, feet)) return false
        val floorPos = feet.below()
        val floor = level.getBlockState(floorPos)
        if (!floor.isFaceSturdy(level, floorPos, Direction.UP) && !(repairMissingMarker && floor.isAir)) return false
        if (floor.hasBlockEntity() || !floor.fluidState.isEmpty ||
            (!floor.`is`(RespawnMarker.BLOCK.get()) && floor.getDestroySpeed(level, floorPos) < 0f)) return false
        return (0..1).all { dy ->
            val state = level.getBlockState(feet.above(dy))
            !state.hasBlockEntity() && state.fluidState.isEmpty && state.canBeReplaced()
        }
    }

    fun markerFloor(level: Level, pos: BlockPos): Boolean {
        val floor = level.getBlockState(pos)
        if (floor.`is`(RespawnMarker.BLOCK.get())) return true
        return !floor.hasBlockEntity() && floor.fluidState.isEmpty && floor.getDestroySpeed(level, pos) >= 0 &&
            (floor.`is`(BlockTags.DIRT) || floor.`is`(BlockTags.BASE_STONE_OVERWORLD) ||
                floor.`is`(BlockTags.BASE_STONE_NETHER) || floor.`is`(BlockTags.SAND) || floor.`is`(Blocks.END_STONE))
    }

    fun clear(level: Level, feet: BlockPos, player: Player): Boolean {
        val body = player.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.atBottomCenterOf(feet))
        // WorldBorder.isWithinBounds(AABB) accepts partial overlap.
        val border = level.worldBorder
        if (body.minX < border.minX || body.maxX > border.maxX || body.minZ < border.minZ || body.maxZ > border.maxZ ||
            body.minY < level.minBuildHeight || body.maxY > level.maxBuildHeight || !level.noCollision(body)) return false
        for (delta in -1..1) {
            val pos = feet.above(delta)
            val state = level.getBlockState(pos)
            if (delta >= 0 && (!state.canBeReplaced() || state.hasBlockEntity() || !state.fluidState.isEmpty)) return false
            if (state.`is`(Blocks.MAGMA_BLOCK) || state.`is`(Blocks.CACTUS) || state.`is`(Blocks.CAMPFIRE) ||
                state.`is`(Blocks.SOUL_CAMPFIRE) || state.`is`(BlockTags.FIRE) || state.fluidState.`is`(FluidTags.LAVA)) return false
        }
        return Direction.Plane.HORIZONTAL.none { direction ->
            val adjacent = feet.relative(direction)
            level.hasChunkAt(adjacent) && (0..1).any { dy ->
                val state = level.getBlockState(adjacent.above(dy))
                state.fluidState.`is`(FluidTags.LAVA) || state.`is`(BlockTags.FIRE) || state.`is`(Blocks.CACTUS)
            }
        }
    }
}
