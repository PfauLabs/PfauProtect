package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.model.WorldBlock
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag

// Where a chest nobody had opened went to, in the tag of the air it left: its loot is in no slot, and so in no posting.
private const val MOVED_TO = "pfauprotect:moved_to"

private const val WORLD_INTS = 4

/**
 * What a `/clone … move` carries from [source], where it [stood] so, to [target]. [every] block but air goes, or only those a
 * filter let through, which are told by how they arrived.
 */
internal class Moving(
    private val source: Area,
    private val stood: Array<Standing>,
    private val target: Area,
    private val every: Boolean,
) {
    /** Where what stands [now] at a place of the target came from. */
    fun cameFrom(x: Int, y: Int, z: Int, now: Standing): WorldBlock? {
        val (fromX, fromY, fromZ) = Triple(x - target.minX + source.minX, y - target.minY + source.minY, z - target.minZ + source.minZ)
        val was = at(fromX, fromY, fromZ)?.takeUnless { it.state.isAir } ?: return null
        val same = was.state == now.state && was.contents == now.contents
        return if (every || same) WorldBlock(source.level.world.uid, fromX, fromY, fromZ) else null
    }

    /** Whether what stood at a place is gone from there to the target, which stands so [after]. */
    fun leaves(x: Int, y: Int, z: Int, after: (WorldBlock) -> Standing): Boolean {
        if (target.level !== source.level || at(x, y, z) == null) return false
        val to = goesTo(x, y, z)
        return cameFrom(to.x, to.y, to.z, after(to)) != null
    }

    /** What a place of the source is left as, naming where its loot went if that is still to be rolled. */
    fun leftAs(x: Int, y: Int, z: Int, now: Standing): Standing {
        if (!now.state.isAir || !lootWaitsIn(at(x, y, z)?.payload)) return now
        val to = goesTo(x, y, z)
        val where = UUIDUtil.uuidToIntArray(to.world) + intArrayOf(to.x, to.y, to.z)
        return Standing(now.state, bytesOf(CompoundTag().apply { putIntArray(MOVED_TO, where) }), now.contents)
    }

    private fun goesTo(x: Int, y: Int, z: Int) = WorldBlock(
        target.level.world.uid,
        x - source.minX + target.minX,
        y - source.minY + target.minY,
        z - source.minZ + target.minZ,
    )

    private fun at(x: Int, y: Int, z: Int): Standing? = if (source.contains(source.level, x, y, z)) stood[source.indexOf(x, y, z)] else null
}

/** Where the chest went that stood where a command left this [tag] on the air. */
internal fun movedTo(tag: ByteArray?): WorldBlock? {
    val where = tag?.let(::nbtOf)?.getIntArray(MOVED_TO)?.orElse(null)?.takeIf { it.size == WORLD_INTS + 3 } ?: return null
    return WorldBlock(UUIDUtil.uuidFromIntArray(where), where[WORLD_INTS], where[WORLD_INTS + 1], where[WORLD_INTS + 2])
}
