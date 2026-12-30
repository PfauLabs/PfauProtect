package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.model.WorldBlock
import net.minecraft.core.BlockPos
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.block.state.pattern.BlockInWorld
import java.util.function.Predicate

// Where a chest nobody had opened went to, in the tag of what stands there since: its loot is in no slot, and so in no posting.
private const val MOVED_TO = "pfauprotect:moved_to"

private const val WORLD_INTS = 4

/**
 * What a `/clone … move` carries from [source], where it [stood] so, to [target]: of what is no air, what is [picked], in the
 * order the source was read in.
 */
internal class Moving(
    private val source: Area,
    private val stood: Array<Standing>,
    private val target: Area,
    private val picked: BooleanArray,
) {
    /** Where what stands at a place of the target came from. */
    fun cameFrom(x: Int, y: Int, z: Int): WorldBlock? {
        val (fromX, fromY, fromZ) = Triple(x - target.minX + source.minX, y - target.minY + source.minY, z - target.minZ + source.minZ)
        return WorldBlock(source.level.world.uid, fromX, fromY, fromZ).takeIf { carried(fromX, fromY, fromZ) != null }
    }

    /** Whether what stood at a place of the source went to the target. */
    fun carries(x: Int, y: Int, z: Int): Boolean = carried(x, y, z) != null

    /** The same of a place of the target, which may lie in the source too. */
    fun leaves(x: Int, y: Int, z: Int): Boolean = target.level === source.level && carries(x, y, z)

    /** What a place of the source is left as, naming where its loot went if that is still to be rolled. */
    fun leftAs(x: Int, y: Int, z: Int, now: Standing): Standing {
        if (!lootWaitsIn(carried(x, y, z)?.payload)) return now
        val to = goesTo(x, y, z)
        val where = UUIDUtil.uuidToIntArray(to.world) + intArrayOf(to.x, to.y, to.z)
        val tag = now.payload?.let(::nbtOf) ?: CompoundTag()
        return Standing(now.state, bytesOf(tag.apply { putIntArray(MOVED_TO, where) }), now.contents)
    }

    private fun goesTo(x: Int, y: Int, z: Int) = WorldBlock(
        target.level.world.uid,
        x - source.minX + target.minX,
        y - source.minY + target.minY,
        z - source.minZ + target.minZ,
    )

    private fun carried(x: Int, y: Int, z: Int): Standing? {
        val index = if (source.contains(source.level, x, y, z)) source.indexOf(x, y, z) else return null
        // Past the top of the world nothing is set: what was to go there is gone.
        val arrives = y - source.minY <= target.maxY - target.minY
        return stood[index].takeIf { arrives && picked[index] && !it.state.isAir }
    }
}

/** Which blocks of its [source] a clone takes by its [filter]. The air a masked one leaves out is nothing to carry anyway. */
internal fun pickedOf(source: Area, filter: Predicate<BlockInWorld>?): BooleanArray {
    val picked = BooleanArray(source.volume.toInt()) { true }
    if (filter == null) return picked
    source.forEachPosition { x, y, z ->
        picked[source.indexOf(x, y, z)] = filter.test(BlockInWorld(source.level, BlockPos(x, y, z), false))
    }
    return picked
}

/** Where the chest went that stood where a command left this [tag]. */
internal fun movedTo(tag: ByteArray?): WorldBlock? {
    val where = tag?.let(::nbtOf)?.getIntArray(MOVED_TO)?.orElse(null)?.takeIf { it.size == WORLD_INTS + 3 } ?: return null
    return WorldBlock(UUIDUtil.uuidFromIntArray(where), where[WORLD_INTS], where[WORLD_INTS + 1], where[WORLD_INTS + 2])
}
