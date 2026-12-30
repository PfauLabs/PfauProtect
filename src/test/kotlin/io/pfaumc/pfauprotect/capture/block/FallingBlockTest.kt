package io.pfaumc.pfauprotect.capture.block
import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.attribution.Falling
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import org.bukkit.ExplosionResult
import org.bukkit.Location
import org.bukkit.block.BlockState
import org.bukkit.block.data.BlockData
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry
import org.bukkit.entity.FallingBlock
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import net.minecraft.world.item.ItemStack as NmsItemStack
import net.minecraft.world.level.block.Block as NmsBlock

private const val SAND = "minecraft:sand"

@ExtendWith(Vanilla::class)
class FallingBlockTest : DestructionPlanes() {
    // A blast with nobody behind it took what Alice's sand stood on.
    @Test
    fun `what falls after a blast of nobody's is nobody's`() {
        val (attribution, listener) = watched()
        val sand = Blocks.SAND.defaultBlockState().asBlockData()
        attribution.placed(WorldBlock(world, 5, 71, 5), sand.asString, alice)
        val stone = Blocks.STONE.defaultBlockState().asBlockData()
        val gone = mutableListOf(blockStub(world, 5, 70, 5, stone))
        val source = stub(BlockState::class.java, mapOf("getBlockData" to stone))
        listener.onBlockExplode(BlockExplodeEvent(blockStub(world, 5, 68, 5, airData), source, gone, 1f, ExplosionResult.DESTROY))
        val falling = fallingStub(UUID.randomUUID(), 5.5, 71.0, 5.5)
        listener.onEntityChangeBlock(EntityChangeBlockEvent(falling, blockStub(world, 5, 71, 5, sand), airData))
        drainBoth()
        assertNull(rowsAt(5, 71, 5).single().actor)
    }

    // Alice had just put the two up, and a console took what they stood on.
    @Test
    fun `a column nobody undermined falls on nobody to its top`() {
        val (attribution, listener) = watched()
        val sand = Blocks.SAND.defaultBlockState().asBlockData()
        for (y in 70..71) attribution.placed(WorldBlock(world, 5, y, 5), sand.asString, alice)
        attribution.commanded(world, listOf(BlockChange(5, 69, 5, STONE, AIR, Cause.BLK_COMMAND)))
        for (y in 70..71) {
            val falling = fallingStub(UUID.randomUUID(), 5.5, y.toDouble(), 5.5)
            listener.onEntityChangeBlock(EntityChangeBlockEvent(falling, blockStub(world, 5, y, 5, sand), airData))
        }
        drainBoth()
        assertEquals(listOf(null, null), (70..71).map { rowsAt(5, it, 5).single().actor })
    }

    /**
     * The same movement with a flight in the middle of it. The two ends are separate events – nothing
     * positional survives the flight – and the item plane still books one transfer between the two
     * positions rather than a loss and a birth.
     */
    @Test
    fun `a block that fell is written at both ends and transferred once`() {
        val (attribution, listener, written) = watched()
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f4")
        val from = WorldBlock(world, 5, 70, 5)
        val to = WorldBlock(world, 5, 64, 5)
        heldAt(5, 70, 5, sandForm)
        shared.setFormAt(from, sandForm)
        log.submit(listOf(BlockChange(5, 70, 5, AIR, SAND, Cause.BLK_PLAYER_PLACE, longAgo, actor = alice)))
        drainBoth()
        // Bob took away what held it up.
        attribution.removed(WorldBlock(world, 5, 69, 5), bob)
        val sand = Blocks.SAND.defaultBlockState().asBlockData()
        val falling = fallingStub(entity, 5.5, 70.0, 5.5)

        listener.onEntityChangeBlock(EntityChangeBlockEvent(falling, blockStub(world, 5, 70, 5, sand), airData))
        assertEquals(emptyList<List<Transfer>>(), written)
        listener.onEntityChangeBlock(EntityChangeBlockEvent(falling, blockStub(world, 5, 64, 5, airData), sand))

        val move = written.flatten().single()
        assertEquals(from, move.from)
        assertEquals(to, move.to)
        assertArrayEquals(sandForm, move.form)
        assertEquals(Cause.BLK_FALL_LAND, move.cause)
        assertEquals(bob, move.actor)
        assertEquals(Confidence.FACT, move.confidence)

        shared.submit(listOf(move))
        drainBoth()
        val start = rowsAt(5, 70, 5)[1]
        val land = log.standingAt(5, 64, 5).row!!
        // Two events, not one: a flight has a tick or a minute in it and nothing joins its ends.
        assertNotEquals(start.eventId, land.eventId)
        assertEquals(listOf(Cause.BLK_FALL_START, Cause.BLK_FALL_LAND), listOf(start.cause, land.cause))
        // Who took the support away is the ladder's guess, and the landing carries that same guess on.
        assertEquals(listOf(bob, bob), listOf(start.actor, land.actor))
        assertEquals(listOf(Confidence.INFERRED, Confidence.INFERRED), listOf(start.confidence, land.confidence))
        assertEquals(AIR, nameOf(start.stateAfter))
        assertEquals(SAND, nameOf(land.stateAfter))

        assertEquals(0, shared.holderEntries(from, 0, Long.MAX_VALUE).sumOf { it.qty })
        assertEquals(1, shared.holderEntries(to, 0, Long.MAX_VALUE).sumOf { it.qty })

        val report = assertPlanesAgree(settled)
        assertEquals(2, report.checked)
        assertEquals(emptyList<String>(), shared.sweep(100).gaps)
    }

    private val plainSand by lazy { codec.encode(NmsItemStack(Items.SAND)).form }

    private fun fallingStub(entity: UUID, x: Double, y: Double, z: Double, block: NmsBlock = Blocks.SAND) = stub(
        FallingBlock::class.java,
        mapOf(
            "getUniqueId" to entity,
            "getLocation" to Location(worldStub(world), x, y, z),
            "getBlockData" to block.defaultBlockState().asBlockData(),
            "getPersistentDataContainer" to CraftPersistentDataContainer(CraftPersistentDataTypeRegistry()),
        ),
    )

    // The anvil chips in the air, and the server restarts while it is there: the entity alone still knows of its flight.
    @Test
    fun `an anvil chipped on the way down lands as what it is by then, over a restart too`() {
        val (attribution, listener, written) = watched()
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f6")
        val (whole, chipped) = listOf(Items.ANVIL, Items.CHIPPED_ANVIL).map { codec.encode(NmsItemStack(it)).form }
        val (anvil, lands) = listOf(Blocks.ANVIL, Blocks.CHIPPED_ANVIL).map { it.defaultBlockState().asBlockData() }
        val to = WorldBlock(world, 6, 64, 6)
        shared.setFormAt(to.copy(y = 70), whole)
        attribution.removed(WorldBlock(world, 6, 69, 6), bob)
        val data = CraftPersistentDataContainer(CraftPersistentDataTypeRegistry())
        fun falling(block: BlockData) =
            stub(FallingBlock::class.java, mapOf("getUniqueId" to entity, "getBlockData" to block, "getPersistentDataContainer" to data))

        listener.onEntityChangeBlock(EntityChangeBlockEvent(falling(anvil), blockStub(world, 6, 70, 6, anvil), airData))
        assertEquals(to.copy(y = 70), attribution.landed(entity)?.from)
        listener.onEntityChangeBlock(EntityChangeBlockEvent(falling(lands), blockStub(world, 6, 64, 6, airData), lands))
        listener.onEntityRemove(EntityRemoveEvent(falling(lands), EntityRemoveEvent.Cause.DESPAWN))

        val rows = written.single()
        assertEquals(listOf(to.copy(y = 70) to to, to to Void, Void to to), rows.map { it.from to it.to })
        assertEquals(listOf(bob), rows.map { it.actor }.distinct())
        listOf(whole, whole, chipped).zip(rows).forEach { (form, row) -> assertArrayEquals(form, row.form) }
        assertArrayEquals(chipped, shared.formAt(to))
        assertEquals(bob, attribution.placerAt(to, lands.asString)?.actor)
    }

    @Test
    fun `a named block broken in the air drops with no name`() {
        val watched = watched()
        val (attribution, listener, written) = watched
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f7")
        val from = WorldBlock(world, 8, 70, 8)
        val stack = NmsItemStack(Items.SAND).apply { set(DataComponents.CUSTOM_NAME, Component.literal("mine")) }
        val named = codec.encode(stack).form
        attribution.tookOff(entity, Falling(from, SAND, Attributed(bob), named))

        listener.onEntityRemove(EntityRemoveEvent(fallingStub(entity, 8.5, 64.0, 8.5), EntityRemoveEvent.Cause.DISCARD))
        assertEquals(1, origins.claim(UUID.randomUUID(), Spot(world, 8.5, 64.0, 8.5), ItemKey(plainSand, null), 1))
        watched.nextTick.forEach { it() }

        val (off, on) = written.single()
        assertEquals(listOf(from to Void, Void to from), listOf(off, on).map { it.from to it.to })
        assertArrayEquals(named, off.form)
        assertArrayEquals(plainSand, on.form)
    }

    @Test
    fun `a flight that never landed is written off where it started`() {
        val watched = watched()
        val (attribution, listener, written) = watched
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f1")
        val from = WorldBlock(world, 2, 70, 2)
        val sand = Blocks.SAND.defaultBlockState().asBlockData()
        val named = releasedBy(listener, from, sand, AIR).single().form + 1
        heldAt(2, 70, 2, named)
        log.submit(listOf(BlockChange(2, 70, 2, AIR, SAND, Cause.BLK_PLAYER_PLACE, longAgo, actor = alice)))
        log.submit(listOf(BlockChange(2, 70, 2, SAND, AIR, Cause.BLK_FALL_START, longAgo + 1)))
        // The form left with the block: the position was free the moment it broke loose, and reading
        // the table now would take whatever has moved in behind it instead.
        attribution.tookOff(entity, Falling(from, SAND, Attributed(bob), named))

        listener.onEntityRemove(EntityRemoveEvent(fallingStub(entity, 2.5, -70.0, 2.5), EntityRemoveEvent.Cause.OUT_OF_WORLD))
        // Nothing until the tick in which a drop could have claimed it is over.
        assertEquals(emptyList<List<Transfer>>(), written)
        watched.nextTick.forEach { it() }

        val off = written.single().single()
        assertEquals(from, off.from)
        assertEquals(Void, off.to)
        assertEquals(Cause.BLK_FALL_START, off.cause)
        assertEquals(bob, off.actor)
        assertArrayEquals(named, off.form)
        assertNull(attribution.landed(entity))

        shared.submit(listOf(off))
        drainBoth()
        assertEquals(0, shared.holderEntries(from, 0, Long.MAX_VALUE).sumOf { it.qty })
        assertEquals(emptyList<String>(), shared.sweep(100).gaps)
    }

    /**
     * Sand that comes down on a torch is removed and then drops itself inside the same call, and that
     * item is what the position gave up: one movement out of the position into the item, on whoever
     * let the sand fall, and nothing left over to write off.
     */
    @Test
    fun `a flight broken on landing drops out of the position it left`() {
        val watched = watched()
        val (attribution, listener, written) = watched
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f3")
        val from = WorldBlock(world, 4, 70, 4)
        attribution.tookOff(entity, Falling(from, SAND, Attributed(bob), plainSand))

        listener.onEntityRemove(EntityRemoveEvent(fallingStub(entity, 4.5, 64.0, 4.5), EntityRemoveEvent.Cause.DISCARD))
        val item = UUID.randomUUID()
        assertEquals(1, origins.claim(item, Spot(world, 4.5, 64.0, 4.5), ItemKey(plainSand, null), 1))
        watched.nextTick.forEach { it() }

        assertEquals(emptyList<List<Transfer>>(), written)
        val row = spawns.rows().single()
        assertEquals(from, row.from)
        assertEquals(ItemEntityRef(item), row.to)
        assertArrayEquals(plainSand, row.form)
        assertEquals(1, row.qty)
        assertEquals(Cause.BLK_FALL_START, row.cause)
        assertEquals(bob, row.actor)
        assertEquals(Confidence.FACT, row.confidence)
    }

    // An unloading chunk saves the block mid-flight and it comes back to land; written off here, the
    // landing would credit a position nothing was taken from.
    @Test
    fun `a flight whose chunk unloads is not an ending`() {
        val watched = watched()
        val (attribution, listener, written) = watched
        val entity = UUID.fromString("00000000-0000-4000-8000-0000000000f2")
        val from = WorldBlock(world, 3, 70, 3)
        attribution.tookOff(entity, Falling(from, SAND, Attributed(bob), sandForm))

        listener.onEntityRemove(EntityRemoveEvent(fallingStub(entity, 3.5, 70.0, 3.5), EntityRemoveEvent.Cause.UNLOAD))
        watched.nextTick.forEach { it() }

        assertEquals(emptyList<List<Transfer>>(), written)
        // The flight is still there for the landing that follows the chunk coming back.
        assertEquals(from, attribution.landed(entity)?.from)
    }
}
