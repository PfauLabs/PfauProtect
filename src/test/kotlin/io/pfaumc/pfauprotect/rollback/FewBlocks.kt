package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.redstone.Orientation
import net.minecraft.world.phys.AABB
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.persistence.PersistentDataContainer
import sun.misc.Unsafe
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer
import org.bukkit.block.Block as BukkitBlock
import org.bukkit.entity.Item as BukkitItem
import org.bukkit.inventory.ItemStack as BukkitItemStack

private fun <T> no(): T = error("made without its constructor")

private val UNSAFE = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

/** What stands and lies in a world of a few blocks, and what goes wrong with it. */
internal class Ground(val world: UUID) {
    val states = HashMap<BlockPos, BlockState>()
    val entities = HashMap<BlockPos, BlockEntity>()
    val piles = LinkedHashMap<UUID, Pile>()

    /** A block that will not be put anywhere else. */
    var stays: BlockPos? = null
    var turnsAway: () -> Boolean = { false }
    var unloaded: () -> Boolean = { false }

    // Neither has a constructor that a test could call: they are made without one.
    val level = UNSAFE.allocateInstance(FewBlocks::class.java) as FewBlocks
    val bukkit = UNSAFE.allocateInstance(FewPiles::class.java) as FewPiles

    init {
        level.ground = this
        bukkit.ground = this
    }

    fun slotsAt(at: Container): Slots = checkNotNull(slotsOf(entities[BlockPos(at.x, at.y, at.z)]))

    fun put(pos: BlockPos, state: BlockState) {
        val at = pos.immutable()
        if (states.put(at, state)?.block !== state.block) entities.remove(at)
        (state.block as? EntityBlock)?.newBlockEntity(at, state)?.let { entities.putIfAbsent(at, it) }
    }

    fun lay(at: Location, stack: BukkitItemStack) = Pile(this, at, stack).also { piles[it.id] = it }
}

/** A level of a few blocks, and of nothing else a rollback asks about. */
internal class FewBlocks : ServerLevel(no(), no(), no(), no(), no(), no(), no(), no(), no(), no(), no(), no(), no(), no()) {
    lateinit var ground: Ground

    override fun getBlockState(pos: BlockPos): BlockState = ground.states[pos] ?: Blocks.AIR.defaultBlockState()

    override fun getBlockEntity(pos: BlockPos): BlockEntity? = ground.entities[pos]

    override fun setBlock(pos: BlockPos, blockState: BlockState, updateFlags: Int, updateLimit: Int): Boolean {
        check(pos != ground.stays) { "the block does not go there" }
        ground.put(pos, blockState)
        return true
    }

    override fun getWorld(): CraftWorld = ground.bukkit
    override fun registryAccess() = ServerRegistries.access
    override fun getMinY() = 0
    override fun getHeight() = 128
    override fun getMaxY() = 127
    override fun <T : Entity> getEntitiesOfClass(entityClass: Class<T>, boundingBox: AABB): List<T> = emptyList()
    override fun neighborChanged(pos: BlockPos, changedBlock: Block, orientation: Orientation?) = Unit
    override fun updateNeighboursOnBlockSet(pos: BlockPos, oldState: BlockState) = Unit
    override fun neighborShapeChanged(
        direction: Direction,
        pos: BlockPos,
        neighborPos: BlockPos,
        neighborState: BlockState,
        updateFlags: Int,
        updateLimit: Int,
    ) = Unit
}

/** Its world, and what lies on the ground there. */
internal class FewPiles : CraftWorld(no(), no(), no(), no()) {
    lateinit var ground: Ground

    override fun getHandle(): ServerLevel = ground.level
    override fun getUID(): UUID = ground.world
    override fun getName() = "world"
    override fun getMinHeight() = 0
    override fun isChunkLoaded(x: Int, z: Int) = true
    override fun getBlockAt(x: Int, y: Int, z: Int): BukkitBlock {
        val chunk = stub(
            Chunk::class.java,
            mapOf("getPersistentDataContainer" to stub(PersistentDataContainer::class.java, lenient = true)),
        )
        return stub(BukkitBlock::class.java, mapOf("getWorld" to this, "getX" to x, "getY" to y, "getZ" to z, "getChunk" to chunk))
    }

    override fun getChunkAtAsync(loc: Location): CompletableFuture<Chunk> = if (ground.unloaded()) {
        CompletableFuture.failedFuture(IllegalStateException("not loaded"))
    } else {
        CompletableFuture.completedFuture(null)
    }

    override fun dropItem(location: Location, item: BukkitItemStack, function: Consumer<in BukkitItem>?): BukkitItem {
        val pile = ground.lay(location, item.clone())
        function?.accept(pile.item)
        if (ground.turnsAway()) ground.piles.remove(pile.id)
        return pile.item
    }
}

internal class Pile(private val ground: Ground, at: Location, var stack: BukkitItemStack) {
    val id: UUID = UUID.randomUUID()
    private val there get() = ground.piles[id] === this
    val item: BukkitItem = stub(
        BukkitItem::class.java,
        mapOf(
            "getUniqueId" to id,
            "isValid" to { _: Array<out Any?> -> there },
            "isInWorld" to { _: Array<out Any?> -> there },
            "getItemStack" to { _: Array<out Any?> -> stack.clone() },
            "setItemStack" to { a: Array<out Any?> -> null.also { stack = a[0] as BukkitItemStack } },
            "getLocation" to at,
            "getWorld" to ground.bukkit,
            "remove" to { _: Array<out Any?> -> null.also { ground.piles.remove(id) } },
            "getScheduler" to stub(EntityScheduler::class.java, mapOf("run" to { a: Array<out Any?> -> done(a[1]) })),
        ),
    )
}

/** Runs what a scheduler was given, and answers as it would. */
@Suppress("UNCHECKED_CAST") // The schedulers' own signature, lost in the stub's array of arguments.
internal fun done(task: Any?): ScheduledTask = stub(ScheduledTask::class.java).also { (task as Consumer<ScheduledTask>).accept(it) }
