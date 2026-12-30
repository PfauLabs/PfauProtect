package io.pfaumc.pfauprotect.capture.item

import io.pfaumc.pfauprotect.model.Cause
import net.minecraft.core.BlockPos
import net.minecraft.server.commands.CloneCommands
import net.minecraft.world.level.levelgen.structure.BoundingBox
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A block command running on this thread. What drops inside the areas it writes while it runs, as from the blocks a
 * `fill … destroy` breaks, is the command's doing, and the spawn funnel names it so rather than
 * booking a birth nobody explained.
 */
object CommandBirths {
    // [command] is the server class whose frames write an awaited area. [patience] bounds the wait for a command that may
    // never answer: the area it leaves behind would claim the next one's doing.
    internal class Area(
        val world: UUID,
        private val box: BoundingBox,
        val cause: Cause,
        val actor: UUID?,
        val command: String = CloneCommands::class.java.name,
        private val patience: Long = Long.MAX_VALUE,
    ) {
        private val since = System.nanoTime()

        val expired: Boolean get() = System.nanoTime() - since > patience

        fun unnamed() = Area(world, box, cause, null, command, patience)

        // A drop is thrown from the middle of its block and bounces, so a block's width of slack.
        fun holds(world: UUID, x: Double, y: Double, z: Double) = world == this.world &&
            x >= box.minX() - 1 && x <= box.maxX() + 2 && y >= box.minY() - 1 && y <= box.maxY() + 2 &&
            z >= box.minZ() - 1 && z <= box.maxZ() + 2

        fun writes(world: UUID, x: Int, y: Int, z: Int) = world == this.world && box.isInside(BlockPos(x, y, z))
    }

    private val running = ThreadLocal<List<Area>?>()

    // Where a clone, a `/loot spawn` or a `/summon` is still to write, on whatever region that is: no thread is the command's
    // until it does.
    internal val awaited = CopyOnWriteArrayList<Area>()

    internal fun <T> during(areas: List<Area>, body: () -> T): T {
        val outer = running.get()
        running.set(areas)
        try {
            return body()
        } finally {
            running.set(outer)
        }
    }

    internal fun await(area: Area) {
        awaited.removeIf { it.expired }
        awaited.add(area)
    }

    internal fun written(area: Area) = awaited.remove(area)

    private inline fun find(holds: (Area) -> Boolean): Area? {
        running.get()?.firstOrNull(holds)?.let { return it }
        val due = awaited.filter { holds(it) && !it.expired && inside(it.command) }
        // Which of two commands due here is the one writing cannot be told: nobody is named rather than the other's author.
        return due.firstOrNull()?.let { first -> if (due.all { it.actor == first.actor }) first else first.unnamed() }
    }

    // Asked only inside an awaited area: a player's own doing there meanwhile is not the command's.
    private fun inside(command: String) = StackWalker.getInstance().walk { frames -> frames.anyMatch { it.className == command } }

    internal fun at(world: UUID, x: Double, y: Double, z: Double): Area? = find { it.holds(world, x, y, z) }

    /**
     * The block command this thread runs in [world], wherever its areas lie: a rail that loses its support to one, or the
     * upper half of a door, goes within the call, and may stand beyond what the command writes.
     */
    internal fun behind(world: UUID): Area? = find { it.world == world }

    /**
     * Whether a block command running on this thread is writing this position. The capture of the
     * world stands aside there: the command's own reading files the change, and a destroy or a
     * physics read-back raised inside it would file it a second time.
     */
    fun writing(world: UUID, x: Int, y: Int, z: Int): Boolean = find { it.writes(world, x, y, z) } != null
}
