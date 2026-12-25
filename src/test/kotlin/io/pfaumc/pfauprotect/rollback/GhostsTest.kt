package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.math.Position
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler
import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.RegionScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.playerStub
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.state.properties.ChestType
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.function.Consumer

class GhostsTest {
    init {
        ServerRegistries.access
    }

    private val id = UUID(0, 5)
    private val air = Blocks.AIR.defaultBlockState().asBlockData()
    private val planks = Blocks.OAK_PLANKS.defaultBlockState().asBlockData()
    private val stone = Blocks.STONE.defaultBlockState().asBlockData()

    // What stands at each x of the world, and what the client was last told of it.
    private val standing = hashMapOf(1 to air, 2 to air)
    private val told = HashMap<Int, BlockData>()

    private val world = stub(
        World::class.java,
        mapOf(
            "getUID" to id,
            "equals" to true,
            "isChunkLoaded" to true,
            "getBlockData" to { a: Array<out Any?> -> standing[a[0] as Int] },
        ),
    )
    private val regions = stub(
        RegionScheduler::class.java,
        mapOf("execute" to { a: Array<out Any?> -> (a.last() as Runnable).run() }),
    )
    private val server = stub(
        Server::class.java,
        mapOf("getWorld" to world, "getRegionScheduler" to regions, "getAsyncScheduler" to stub(AsyncScheduler::class.java)),
    )

    @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
    private val ownThread = stub(
        EntityScheduler::class.java,
        mapOf("run" to { a: Array<out Any?> -> stub(ScheduledTask::class.java).also((a[1] as Consumer<ScheduledTask>)::accept) }),
    )

    @Suppress("UNCHECKED_CAST") // As above.
    private val player = playerStub(
        UUID(0, 1),
        mapOf(
            "getLocation" to Location(world, 0.0, 64.0, 0.0),
            "getWorld" to world,
            "getBoundingBox" to BoundingBox(0.0, 64.0, 0.0, 0.5, 66.0, 0.5),
            "getScheduler" to ownThread,
            "sendMultiBlockChange" to { a: Array<out Any?> ->
                (a[0] as Map<Position, BlockData>).forEach { (at, data) -> told[at.blockX()] = data }
            },
        ),
    )
    private val ghosts = Ghosts(stub(Plugin::class.java, mapOf("getServer" to server)))

    @Test
    fun `the halves of a chest drawn by two chunks stand as a pair`() {
        fun chest(type: ChestType) = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, type)
        val left = BlockPos(15, 64, 0)
        val right = ChestBlock.getConnectedBlockPos(left, chest(ChestType.LEFT))
        fun drawn(pos: BlockPos, type: ChestType) = Ghost(WorldBlock(id, pos.x, pos.y, pos.z), chest(type).asBlockData())
        assertEquals(
            mapOf(WorldBlock(id, right.x, right.y, right.z) to chest(ChestType.RIGHT).asBlockData()),
            halvesAcross(listOf(drawn(left, ChestType.LEFT), drawn(right, ChestType.SINGLE), ghost(1, planks))),
        )
        // Its other half is no part of the preview, and was looked at with its chunk.
        assertEquals(emptyMap<WorldBlock, BlockData>(), halvesAcross(listOf(drawn(left, ChestType.LEFT))))
    }

    private fun ghost(x: Int, data: BlockData) = Ghost(WorldBlock(id, x, 64, 0), data)

    @Test
    fun `an applied preview tells the client the blocks as the rollback left them`() {
        ghosts.show(player, listOf(ghost(1, planks), ghost(2, planks)))
        val tellReal = ghosts.takeDown(player)
        assertEquals(mapOf(1 to planks, 2 to planks), told)
        standing[1] = planks
        tellReal()
        assertEquals(mapOf(1 to planks, 2 to air), told)
    }

    @Test
    fun `a preview applied before it is drawn is not drawn`() {
        ghosts.show(player, listOf(ghost(1, planks))) { false }
        assertEquals(mapOf(1 to air), told)
    }

    @Test
    fun `a preview shown while the rollback ran keeps its ghosts`() {
        ghosts.show(player, listOf(ghost(1, planks), ghost(2, planks)))
        val tellReal = ghosts.takeDown(player)
        ghosts.show(player, listOf(ghost(2, stone)))
        tellReal()
        assertEquals(mapOf(1 to air, 2 to stone), told)
        ghosts.hide(player)
        assertEquals(mapOf(1 to air, 2 to air), told)
    }
}
