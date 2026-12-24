package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.lootWaitsIn
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.EventRef
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** What commands made, wiped or carried off is read into the plan with the rest of what the player did. */
@ExtendWith(Vanilla::class)
class CommandUndoTest : PlannedRollbacks() {
    // Alice ran `/setblock … destroy` over a stone, `/loot spawn` and `/setblock … destroy` with what stood there already. The
    // stone's drop goes with the stone, the rest answers for itself, once; Bob's loot is not hers. Without a radius it is all
    // found by who ran the command.
    @Test
    fun `what commands made on the ground is undone with them`() {
        fun made(x: Int, cause: Cause, by: UUID) = ItemEntityRef(UUID.randomUUID()).also {
            shared.submit(Transfer(cause, Void, it, byteArrayOf(7), null, 1, T0 + 1, actor = by, spot = WorldBlock(world, x, 64, 1)))
        }
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_COMMAND, T0, actor = alice)))
        // Where a chest nobody had opened went for an empty one, only the tag tells of it.
        val table = bytesOf(TagParser.parseCompoundFully("""{LootTable:"minecraft:chests/simple_dungeon"}"""))
        val none = bytesOf(CompoundTag())
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        log.submit(
            listOf(BlockChange(5, 64, 1, chest, chest, Cause.BLK_COMMAND, T0, actor = alice, payloadBefore = table, payloadAfter = none)),
        )
        log.drain()
        val dropped = made(1, Cause.CMD_SETBLOCK_FILL_FILL, alice)
        val loot = made(3, Cause.CMD_LOOT, alice)
        val same = made(5, Cause.CMD_SETBLOCK_FILL_FILL, alice)
        made(7, Cause.CMD_LOOT, bob)
        shared.drain()

        val fallen = mapOf(1 to listOf(dropped.uuid), 5 to emptyList())
        fun read(causes: Set<Cause>? = null) = around(rollbackFilter(alice, causes = causes))
        for (planned in listOf(read(), read(Action.COMMAND.causes))) {
            assertEquals(fallen, positions(planned).associate { it.at.x to it.gone.dropped })
        }
        assertEquals(setOf<Holder>(loot, same), read().births.mapTo(HashSet()) { it.holder })
        assertTrue(read(Action.COMMAND.causes).births.isEmpty())

        val reader = RollbackReader(shared, logs)
        val spots = reader.touchedBy(setOf(alice), 0, Long.MAX_VALUE)!!.getValue(world)
        val everywhere = reader.at(world, spots, 0, Long.MAX_VALUE, rollbackFilter(alice)) as Planned
        assertEquals(fallen, positions(everywhere).associate { it.at.x to it.gone.dropped })
        assertEquals(setOf<Holder>(loot, same), everywhere.births.mapTo(HashSet()) { it.holder })

        // The stone Bob set there is no doing of hers, and what she only took off a pile is.
        log.submit(listOf(BlockChange(5, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.drain()
        val at = WorldBlock(world, 9, 64, 1)
        shared.submit(Transfer(Cause.CMD_DATA_MERGE, loot, Void, byteArrayOf(7), null, 1, T0 + 1, actor = alice, spot = at))
        shared.drain()
        assertEquals(listOf(-1, 1, 1), read().births.map { it.qty }.sorted())
        assertEquals(3, (reader.at(world, spots, 0, Long.MAX_VALUE, rollbackFilter(alice)) as Planned).births.size)

        val given = read().births.map { it.ref }
        shared.submit(Transfer(Cause.ROLLBACK, Void, Void, byteArrayOf(7), null, 1, T0 + 2, reverts = given))
        shared.drain()
        assertTrue(read().births.isEmpty(), "asked for once")
    }

    // Alice carried a chest with ten diamonds and one nobody had opened a hundred blocks off, both ways round the box: whichever
    // half the rollback is asked for, the other goes with it. Ten that a clone only copied stand for themselves.
    @Test
    fun `a chest a command moved goes back from both of its ends`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        val table = bytesOf(TagParser.parseCompoundFully("""{LootTable:"minecraft:chests/simple_dungeon"}"""))
        fun spot(x: Int) = WorldBlock(world, x, 64, 1)
        fun move(from: Int, to: Int, loot: ByteArray?) {
            val told = loot?.let {
                val where = UUIDUtil.uuidToIntArray(world) + intArrayOf(to, 64, 1)
                bytesOf(CompoundTag().apply { putIntArray("pfauprotect:moved_to", where) })
            }
            // Dirt that lay beside the chest came to its place.
            val left = BlockChange(from, 64, 1, chest, if (loot == null) AIR else DIRT, Cause.BLK_COMMAND, T0, actor = alice)
            log.submit(listOf(left.copy(payloadBefore = loot, payloadAfter = told)))
            log.submit(listOf(BlockChange(to, 64, 1, AIR, chest, Cause.BLK_COMMAND, T0, actor = alice, payloadAfter = loot)))
        }
        fun items(from: Holder, to: Holder) =
            shared.submit(Transfer(Cause.CMD_CLONE_CONTAINER, from, to, byteArrayOf(7), null, 10, T0, actor = alice))
        move(1, 101, null)
        items(Container(world, 1, 64, 1, 0), Container(world, 101, 64, 1, 0))
        move(102, 2, null)
        items(Container(world, 102, 64, 1, 0), Container(world, 2, 64, 1, 0))
        move(3, 103, table)
        items(Void, Container(world, 4, 64, 1, 0))
        log.drain()
        shared.drain()

        val filter = rollbackFilter(alice)
        val reader = RollbackReader(shared, logs)
        val near = around(filter)
        assertEquals(setOf(spot(101), spot(102), spot(103)), near.halves)
        val whole = Halves { world, spots -> reader.at(world, spots, 0, Long.MAX_VALUE, filter) }.joined(listOf(near))
        val plans = positions(whole.single() as Planned).associateBy { it.at.x }
        assertEquals(setOf(1, 2, 3, 4, 101, 102, 103), plans.keys)
        val refilled = plans.mapValues { (_, plan) -> plan.refills.sumOf { it.qty } }.filterValues { it != 0 }
        assertEquals(mapOf(1 to 10, 101 to -10, 2 to -10, 102 to 10, 4 to -10), refilled)
        assertTrue(lootWaitsIn(decide(DIRT, null, { false }, plans.getValue(3)).settled.back?.payloadBefore))
        assertEquals(AIR, decide(chest, table, { true }, plans.getValue(103)).target)

        // One event has the number of its own end alone.
        val event = log.at(1, 64, 1, 0, Long.MAX_VALUE, limit = 1, reverse = false).single().eventId
        val query = LookupQuery(event = EventRef(event, 1, 64, 1, T0))
        fun only(asked: LookupQuery) = RowFilter(shared, asked, listOf(setOf(alice)), rollback = true)
        val one = Halves { world, spots -> reader.at(world, spots, 0, Long.MAX_VALUE, only(query.forHalves())) }
            .joined(listOf(around(only(query))))
        val ends = positions(one.single() as Planned).associate { plan -> plan.at.x to plan.refills.sumOf { it.qty } }
        assertEquals(mapOf(1 to 10, 101 to -10), ends)

        // Nothing is asked twice of who has it: each end of a chest answers for the other.
        val tally = Tally()
        for (plan in plans.values) for (refill in plan.refills) if (plan.at.x != 4) tally.follow(refill, refill.qty)
        assertEquals(emptyList<Owed>(), owedFor(shared, tally))

        // With the other half's world shut, what went there is taken from the chest it stands in.
        val alone = Tally()
        for (refill in plans.getValue(1).refills) alone.follow(refill, refill.qty)
        val there = Stored(Container(world, 101, 64, 1, 0))
        assertEquals(mapOf<Taker, Int>(there to 10), owedFor(shared, alone).associate { it.taker to it.qty })
    }

    // Bob rolled back a chest Alice had carried from 1 to 101, and one nobody had opened from 3 to 103. His rows name no other
    // end, so the command's own tell it; what he put back at 5 went nowhere.
    @Test
    fun `the rollback of a moved chest is undone at both of its ends`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        val table = bytesOf(TagParser.parseCompoundFully("""{LootTable:"minecraft:chests/simple_dungeon"}"""))
        val where = UUIDUtil.uuidToIntArray(world) + intArrayOf(103, 64, 1)
        val told = bytesOf(CompoundTag().apply { putIntArray("pfauprotect:moved_to", where) })
        fun block(x: Int, loot: ByteArray?, tag: ByteArray?) {
            val left = BlockChange(x, 64, 1, chest, AIR, Cause.BLK_COMMAND, T0, actor = alice, payloadBefore = loot, payloadAfter = tag)
            log.submit(listOf(left))
            log.submit(listOf(BlockChange(x, 64, 1, AIR, chest, Cause.ROLLBACK, T0 + 5, actor = bob, payloadAfter = loot)))
        }
        block(1, null, null)
        block(3, table, told)
        block(5, table, null)
        val (here, there) = Container(world, 1, 64, 1, 0) to Container(world, 101, 64, 1, 0)
        shared.submit(Transfer(Cause.CMD_CLONE_CONTAINER, here, there, byteArrayOf(7), null, 10, T0, actor = alice))
        drainBoth()
        val back = around(rollbackFilter(alice)).let { positions(it).flatMap { plan -> plan.refills }.single().posting }
        shared.submit(Transfer(Cause.ROLLBACK, Void, here, byteArrayOf(7), null, 10, T0 + 5, actor = bob, reverts = listOf(back)))
        drainBoth()
        val undoing = around(rollbackFilter(bob, causes = setOf(Cause.ROLLBACK)))
        assertEquals(setOf(WorldBlock(world, 101, 64, 1), WorldBlock(world, 103, 64, 1)), undoing.halves)
        val event = LookupQuery(event = EventRef(1, 1, 64, 1, T0), causes = setOf(Cause.ROLLBACK))
        assertEquals(setOf(Cause.ROLLBACK), event.forHalves().causes)
    }

    @Test
    fun `two halves are refused together where they are too much for one rollback`() {
        val there = setOf(WorldBlock(world, 101, 64, 1))
        val most = MAX_ROLLBACK_ROWS / 2 + 1
        fun joined(rows: Int) = Halves { _, _ -> Planned(world, emptyList(), rows, 0) }
            .joined(listOf(Planned(world, emptyList(), most, 0, halves = there))).single()
        assertTrue(joined(most) is Refused)
        assertEquals(most + 1, (joined(1) as Planned).rows)
    }
}
