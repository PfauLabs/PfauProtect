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
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.RunNote
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** What commands made, wiped or carried off is read into the plan with the rest of what the player did. */
@ExtendWith(Vanilla::class)
class CommandUndoTest : PlannedRollbacks() {
    private val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
    private val table by lazy { bytesOf(TagParser.parseCompoundFully("""{LootTable:"minecraft:chests/simple_dungeon"}""")) }

    // What the row of an unopened chest a clone carried off is tagged with.
    private fun told(x: Int): ByteArray {
        val where = UUIDUtil.uuidToIntArray(world) + intArrayOf(x, 64, 1)
        return bytesOf(CompoundTag().apply { putIntArray("pfauprotect:moved_to", where) })
    }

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
        val none = bytesOf(CompoundTag())
        log.submit(
            listOf(BlockChange(5, 64, 1, chest, chest, Cause.BLK_COMMAND, T0, actor = alice, payloadBefore = table, payloadAfter = none)),
        )
        log.drain()
        val dropped = made(1, Cause.CMD_SETBLOCK_FILL_FILL, alice)
        val loot = made(3, Cause.CMD_LOOT, alice)
        val same = made(5, Cause.CMD_SETBLOCK_FILL_FILL, alice)
        made(7, Cause.CMD_LOOT, bob)
        // What `/summon` gave a cart stays in the cart, which stays: it lies nowhere to be taken from, nor goes back anywhere.
        val inCart = EntitySlot(UUID.randomUUID(), 0)
        val beside = WorldBlock(world, 3, 64, 1)
        shared.submit(Transfer(Cause.CMD_SUMMON_ITEMS, Void, inCart, byteArrayOf(7), null, 5, T0 + 1, actor = alice, spot = beside))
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
        val everywhere = reader.at(world, spots, Within(0..Long.MAX_VALUE), rollbackFilter(alice)) as Planned
        assertEquals(fallen, positions(everywhere).associate { it.at.x to it.gone.dropped })
        assertEquals(setOf<Holder>(loot, same), everywhere.births.mapTo(HashSet()) { it.holder })
        // Of a door's other half only what fell there is asked for: all she ever made would be too much for it.
        fun half(x: Int) = OtherHalves(shared, reader, 0..Long.MAX_VALUE, 0..Long.MAX_VALUE, rollbackFilter(alice))
            .at(log, setOf(WorldBlock(world, x, 64, 1))) as Planned
        assertEquals(listOf(dropped.uuid) to emptyList<LedgerEntry>(), positions(half(1)).single().gone.dropped to half(1).births)

        // The stone Bob set there is no doing of hers, and what she only took off a pile is.
        log.submit(listOf(BlockChange(5, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.drain()
        val at = WorldBlock(world, 9, 64, 1)
        shared.submit(Transfer(Cause.CMD_DATA_MERGE, loot, Void, byteArrayOf(7), null, 1, T0 + 1, actor = alice, spot = at))
        shared.drain()
        assertEquals(listOf(-1, 1, 1), read().births.map { it.qty }.sorted())
        assertEquals(3, (reader.at(world, spots, Within(0..Long.MAX_VALUE), rollbackFilter(alice)) as Planned).births.size)

        val given = read().births.map { it.ref }
        shared.submit(Transfer(Cause.ROLLBACK, Void, Void, byteArrayOf(7), null, 1, T0 + 2, reverts = given))
        shared.drain()
        assertTrue(read().births.isEmpty(), "asked for once")
    }

    // The box ends between the halves of Bob's bed, and between those of a door that Alice broke: hers goes back whole.
    @Test
    fun `a door cut in two by the edge of the radius goes back whole`() {
        fun door(half: String) = "minecraft:oak_door[facing=north,half=$half,hinge=left,open=false,powered=false]"
        fun broke(y: Int, was: String, by: UUID) =
            log.submit(listOf(BlockChange(1, y, 1, was, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = by)))
        broke(79, door("lower"), alice)
        broke(80, door("upper"), alice)
        broke(78, "minecraft:red_bed[facing=east,occupied=false,part=foot]", bob)
        log.drain()
        val filter = rollbackFilter(alice)
        val near = around(filter)
        val upper = WorldBlock(world, 1, 80, 1)
        assertEquals(setOf(upper), near.halves)
        val whole = Halves { world, spots -> RollbackReader(shared, logs).at(world, spots, Within(0..Long.MAX_VALUE), filter) }
            .joined(listOf(near))
        assertEquals(setOf(79, 80), positions(whole.single() as Planned).mapTo(HashSet()) { it.at.y })

        // Put back over the edge of a chunk each half has an event of its own.
        for ((y, half) in listOf(79 to "lower", 80 to "upper")) {
            log.submit(listOf(BlockChange(1, y, 1, AIR, door(half), Cause.ROLLBACK, T0 + 5, actor = bob)))
        }
        log.drain()
        val event = EventRef(log.at(1, 79, 1, T0 + 5, T0 + 5, limit = 1, reverse = false).single().eventId, 1, 79, 1, T0 + 5)
        val undoing = RowFilter(shared, LookupQuery(event = event, causes = Action.ROLLBACK.causes), emptyList(), rollback = true)
        assertTrue(upper in around(undoing).halves)
    }

    // Alice carried a chest with ten diamonds and one nobody had opened a hundred blocks off, both ways round the box: whichever
    // half the rollback is asked for, the other goes with it. Ten that a clone only copied stand for themselves.
    @Test
    fun `a chest a command moved goes back from both of its ends`() {
        fun spot(x: Int) = WorldBlock(world, x, 64, 1)
        fun move(from: Int, to: Int, loot: ByteArray?) {
            // Dirt that lay beside the chest came to its place.
            val left = BlockChange(from, 64, 1, chest, if (loot == null) AIR else DIRT, Cause.BLK_COMMAND, T0, actor = alice)
            log.submit(listOf(left.copy(payloadBefore = loot, payloadAfter = loot?.let { told(to) })))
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
        val whole = Halves { world, spots -> reader.at(world, spots, Within(0..Long.MAX_VALUE), filter) }.joined(listOf(near))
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
        val one = Halves { world, spots -> reader.at(world, spots, Within(0..Long.MAX_VALUE), only(query.forHalves())) }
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
        fun block(x: Int, loot: ByteArray?, tag: ByteArray?) {
            val left = BlockChange(x, 64, 1, chest, AIR, Cause.BLK_COMMAND, T0, actor = alice, payloadBefore = loot, payloadAfter = tag)
            log.submit(listOf(left))
            log.submit(listOf(BlockChange(x, 64, 1, AIR, chest, Cause.ROLLBACK, T0 + 5, actor = bob, payloadAfter = loot)))
        }
        shared.fileRun(RunNote(T0 + 5, T0 + 6, bob))
        block(1, null, null)
        block(3, table, told(103))
        log.submit(listOf(BlockChange(103, 64, 1, chest, AIR, Cause.ROLLBACK, T0 + 6, actor = bob, payloadBefore = table)))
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

    // Alice carried two chests off long ago, and Bob put them back. What he put back here since was stolen: undone, it leaves
    // the places she had carried them to alone. The first rollback undone and that undoing undone still know them.
    @Test
    fun `an undone rollback finds only the ends of the moves it undid`() {
        fun broke(cause: Cause, at: Long, tag: ByteArray?) {
            val gone = BlockChange(3, 64, 1, chest, AIR, cause, at, actor = alice, payloadBefore = table, payloadAfter = tag)
            log.submit(listOf(gone))
            log.submit(listOf(BlockChange(3, 64, 1, AIR, chest, Cause.ROLLBACK, at + 5, actor = bob, payloadAfter = table)))
        }
        for (run in listOf(T0 + 5, T0 + 15)) shared.fileRun(RunNote(run, run + 1, bob))
        broke(Cause.BLK_COMMAND, T0, told(103))
        // Somebody had looked into it there before it went back.
        log.submit(listOf(BlockChange(103, 64, 1, chest, AIR, Cause.ROLLBACK, T0 + 6, actor = bob)))
        broke(Cause.BLK_PLAYER_BREAK, T0 + 10, null)
        // What Bob put back over there in the same run is another chest, and none of this one's business.
        log.submit(listOf(BlockChange(103, 64, 1, AIR, chest, Cause.ROLLBACK, T0 + 16, actor = bob, payloadAfter = table)))
        val here = Container(world, 1, 64, 1, 0)
        fun rolled(from: Holder, to: Holder, qty: Int, at: Long, undone: Long?) {
            val back = undone?.let { listOf(shared.holderEntries(here, it, it).single().ref) }.orEmpty()
            shared.submit(Transfer(Cause.ROLLBACK, from, to, byteArrayOf(7), null, qty, at, actor = bob, reverts = back))
            shared.drain()
        }
        val there = Container(world, 101, 64, 1, 0)
        shared.submit(Transfer(Cause.CMD_CLONE_CONTAINER, here, there, byteArrayOf(7), null, 10, T0, actor = alice))
        drainBoth()
        rolled(Void, here, 10, T0 + 5, undone = T0)
        rolled(Void, here, 4, T0 + 15, undone = null)
        fun ends(from: Long, to: Long) =
            around(rollbackFilter(bob, causes = setOf(Cause.ROLLBACK)), from = from, to = to).halves.mapTo(HashSet()) { it.x }
        assertEquals(setOf(101, 103), ends(T0 + 3, T0 + 8))
        assertEquals(emptySet<Int>(), ends(T0 + 12, T0 + 17))
        rolled(here, Void, 10, T0 + 20, undone = T0 + 5)
        assertEquals(setOf(101), ends(T0 + 18, T0 + 23))
    }

    // Alice carried off two chests from one place, and Bob's own stood there for a while after: one rollback undid both moves.
    @Test
    fun `an undone rollback finds every move it undid behind what others did there since`() {
        fun row(x: Int, from: String, to: String, cause: Cause, at: Long, tag: ByteArray? = null) = log.submit(
            listOf(
                BlockChange(
                    x, 64, 1, from, to, cause, at, actor = alice,
                    payloadBefore = table.takeIf { from == chest }, payloadAfter = tag ?: table.takeIf { to == chest },
                ),
            ),
        )
        // The server stopped under it.
        shared.fileRun(RunNote(T0 + 10, 0, bob))
        row(3, chest, AIR, Cause.BLK_COMMAND, T0, told(103))
        row(3, chest, AIR, Cause.BLK_COMMAND, T0 + 1, told(203))
        row(3, AIR, chest, Cause.BLK_PLAYER_PLACE, T0 + 2)
        row(3, chest, AIR, Cause.BLK_PLAYER_BREAK, T0 + 3)
        row(3, AIR, chest, Cause.ROLLBACK, T0 + 10)
        for (x in listOf(103, 203)) row(x, chest, AIR, Cause.ROLLBACK, T0 + 12)
        drainBoth()
        val undoing = around(rollbackFilter(alice, causes = setOf(Cause.ROLLBACK)))
        assertEquals(setOf(103, 203), undoing.halves.mapTo(HashSet()) { it.x })
    }

    // Bob put back a chest and ten of what was in it. Two more were put in since, or the ten were not asked for.
    @Test
    fun `a chest does not go from under what its undoing leaves in it`() {
        fun undoing(x: Int, tag: ByteArray?): PositionPlan {
            log.submit(listOf(BlockChange(x, 64, 1, AIR, chest, Cause.ROLLBACK, T0, actor = bob, payloadAfter = tag)))
            shared.submit(Transfer(Cause.ROLLBACK, Void, Container(world, x, 64, 1, 0), byteArrayOf(7), null, 10, T0, actor = bob))
            drainBoth()
            return positions(around(rollbackFilter(bob, causes = setOf(Cause.ROLLBACK)))).single { it.at.x == x }
        }
        fun after(plan: PositionPlan, held: Int) = decide(chest, null, { true }, plan, listOf(null, ItemKey(byteArrayOf(7), null) to held))
        val plan = undoing(1, null)
        assertEquals(AIR, after(plan, 10).state)
        for (stopped in listOf(after(plan, 12), after(PositionPlan(plan.at, plan.steps, gone = plan.gone), 10))) {
            assertTrue(stopped.settled.conflict)
            assertNull(stopped.state)
        }
        assertEquals(AIR, after(undoing(3, table), 12).state, "it may be its loot, rolled since")
    }

    // A rollback files each chunk when it gets there: the other end of a move may be a while from the row that was clicked.
    @Test
    fun `the other ends of a rollback are looked for in the whole of its run`() {
        shared.fileRun(RunNote(T0, T0 + 500, bob))
        shared.fileRun(RunNote(T0 + 5000, 0, bob))
        assertEquals(T0..T0 + 1500, shared.wholeRuns(T0 + 100, T0 + 200), "with the second its last rows may be late by")
        assertEquals(T0 + 1600..T0 + 1700, shared.wholeRuns(T0 + 1600, T0 + 1700))
        assertEquals(T0 + 1600..Long.MAX_VALUE, shared.wholeRuns(T0 + 1600, T0 + 5200))
        // The server stopped under that one, which was over by the time of the next.
        shared.fileRun(RunNote(T0 + 6000, T0 + 6500, bob))
        assertEquals(T0 + 1600..T0 + 6000, shared.wholeRuns(T0 + 1600, T0 + 5200))
        assertEquals(listOf(T0 + 500, T0 + 6000, T0 + 6500), shared.runs().map { it.end })
    }

    // The server stopped in the middle of an earlier rollback, so that one reaches from then till now. A door put down after
    // that and broken within the window goes back whole; only what that rollback did itself is undone from before the window.
    @Test
    fun `a rollback cut by the window does not have the other half undone from further back`() {
        fun door(half: String) = "minecraft:oak_door[facing=north,half=$half,hinge=left,open=false,powered=false]"
        val filter = rollbackFilter(causes = setOf(Cause.ROLLBACK, Cause.BLK_PLAYER_PLACE, Cause.BLK_PLAYER_BREAK))
        val (window, runs) = T0 + 50..T0 + 200 to T0..Long.MAX_VALUE
        fun read(filter: RowFilter, x: Int) = OtherHalves(shared, RollbackReader(shared, logs), window, runs, filter)
            .at(log, setOf(WorldBlock(world, x, 80, 1))).let { positions(it as Planned).single() }
        fun undone(x: Int) = read(filter, x).steps.map { it.by to it.timestamp - T0 }
        // In the order of time, as the journal takes them: a row filed late is no older than the one before it.
        for (x in listOf(1, 3)) {
            log.submit(listOf(BlockChange(x, 80, 1, AIR, door("upper"), Cause.BLK_PLAYER_PLACE, T0 + 10, actor = alice)))
            if (x == 3) log.submit(listOf(BlockChange(x, 80, 1, door("upper"), door("upper"), Cause.ROLLBACK, T0 + 20, actor = bob)))
            log.submit(listOf(BlockChange(x, 80, 1, door("upper"), AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        }
        log.drain()
        assertEquals(listOf(By.ANYONE to 100L), undone(1))
        val both = listOf(By.ANYONE to 100L, By.ROLLBACK to 20L)
        assertEquals(both, undone(3), "with what it did, and not with what a player did on the far side of the window")

        // Bob put one there since, which is not alice's to lose.
        val hers = rollbackFilter(alice, causes = setOf(Cause.ROLLBACK, Cause.BLK_PLAYER_BREAK))
        assertFalse(read(hers, 3).retaken)
        log.submit(listOf(BlockChange(3, 80, 1, AIR, door("upper"), Cause.BLK_PLAYER_PLACE, T0 + 300, actor = bob)))
        log.drain()
        assertTrue(read(hers, 3).retaken)
    }

    @Test
    fun `two halves are refused together where they are too much for one rollback`() {
        val there = setOf(WorldBlock(world, 101, 64, 1))
        val most = MAX_ROLLBACK_ROWS / 2 + 1
        var first = Counts(most, 0)
        fun joined(rows: Int, postings: Int = 0) = Halves { _, _ -> Planned(world, emptyList(), Counts(rows, postings)) }
            .joined(listOf(Planned(world, emptyList(), first, halves = there))).single()
        assertTrue(joined(most) is Refused)
        assertEquals(most + 1, (joined(1) as Planned).rows)
        assertTrue(joined(1, postings = most) is Planned, "as many of each are read of one place")
        first = Counts(3 * most, 0, kept = most, entities = most)
        assertTrue(joined(1) is Planned, "nor what is only walked past")
    }
}
