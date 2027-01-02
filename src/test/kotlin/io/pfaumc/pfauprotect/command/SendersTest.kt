package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.api.LookupRow
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.lookupsOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.senderInto
import io.pfaumc.pfauprotect.storage.EntryCodec
import io.pfaumc.pfauprotect.storage.rawPut
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

// A hopper's row names whoever placed the hopper, and read as that player having put the item in.
@ExtendWith(Vanilla::class)
class SendersTest : BothPlanes() {
    private val stone = byteArrayOf(3)
    private val owner = UUID(7, 7)
    private val names = mapOf(alice to "Alice", bob to "Bob", owner to "Owner")
    private val chest = at(0)
    private val last = at(50)

    private fun at(x: Int, slot: Int = 0) = Container(world, x, 64, 0, slot)

    private fun moved(cause: Cause, from: Holder, to: Holder, ts: Long, qty: Int = 1) =
        shared.submit(Transfer(cause, from, to, stone, null, qty, T0 + ts))

    private fun carried(from: Holder, to: Holder, ts: Long, cause: Cause = Cause.HOPPER_PUSH) =
        shared.submit(Transfer(cause, from, to, stone, null, 1, T0 + ts, confidence = Confidence.INFERRED, actor = owner))

    private fun rowsAt(x: Int, query: LookupQuery = LookupQuery()): List<LookupRow> {
        shared.drain()
        val lookups = lookupsOf(shared, logs, nameOf = names::get)
        return lookups.rows.pageOf(lookups.find(LookupTarget(world, x, 64, 0, "here"), query), query).rows
    }

    private fun spoil(holder: Holder, ts: Long) {
        shared.drain()
        val row = shared.holderEntries(holder, T0 + ts, T0 + ts).single()
        val key = EntryCodec.key(row.holder, row.timestamp, row.txId, row.ordinal, shared.registries)
        closeAll()
        rawPut(dir.resolve("items"), "entries", key, byteArrayOf(0x07))
        openPlanes()
    }

    private fun LookupRow.senders() = sentBy?.map { it.name }

    @Test
    fun `an item is told by who put it in, however many hoppers on`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 0)
        carried(chest, at(1), 400, Cause.HOPPER_PULL_CONTAINER)
        for (x in 1..3) carried(at(x), at(x + 1), 400L + 400 * x)
        carried(at(4), last, 2400)

        val row = rowsAt(last.x).single()
        assertEquals(listOf("Alice"), row.senders())
        assertEquals(true, row.sentByComplete)
        // What a rollback and `user:` go by stays who placed the hopper.
        assertEquals("Owner", row.actor?.name)

        val said = ArrayList<String>()
        lookupsOf(shared, logs, nameOf = names::get).report(
            senderInto(said, PlainTextComponentSerializer.plainText()::serialize, CommandSender::class.java),
            LookupTarget(world, last.x, 64, 0, "here"),
            LookupQuery(),
        )
        val line = said.single { "Owner" in it }
        assertTrue(line.indexOf("Alice?") in 0 until line.indexOf("placed by Owner"), line)
    }

    @Test
    fun `a pile off the ground is told by everyone who threw into it`() {
        val (small, large) = List(2) { ItemEntityRef(UUID.randomUUID()) }
        moved(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), small, 0)
        moved(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), large, 100)
        moved(Cause.ITEM_MERGE, small, large, 500)
        carried(large, last, 1000, Cause.HOPPER_PULL_GROUND)

        assertEquals(setOf("Alice", "Bob"), rowsAt(last.x).single().senders()?.toSet())
    }

    // The hopper was empty between the two: the earlier player's item is long gone from it.
    @Test
    fun `who filled a slot before it was last empty is not named`() {
        for ((player, ts) in listOf(alice to 0L, bob to 10_000L)) {
            moved(Cause.CONTAINER_ADD, PlayerInv(player, 0), chest, ts, qty = 2)
            repeat(2) { carried(chest, last, ts + 400 + it * 400) }
        }

        val each = rowsAt(last.x, LookupQuery(all = true))
        assertEquals(listOf("Bob", "Bob", "Alice", "Alice"), each.map { it.senders()?.single() })
        // Folded, the line stands for both.
        assertEquals(setOf("Alice", "Bob"), rowsAt(last.x).single { it.repeats == 4 }.senders()?.toSet())
    }

    // Between two pulls of one folded line another player's stack lay in the slot and was taken back whole.
    @Test
    fun `who took their own back before the hopper did is not named`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 0)
        carried(chest, last, 400)
        moved(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chest, 10_000, qty = 64)
        moved(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), 20_000, qty = 64)
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 30_000)
        carried(chest, last, 30_400)

        val row = rowsAt(last.x).single()
        assertEquals(2, row.repeats)
        assertEquals(listOf("Alice") to true, row.senders() to row.sentByComplete)
    }

    // The click is written by a pass of its own, which the hopper's tick may come before.
    @Test
    fun `an item taken within the tick it was put in is told`() {
        carried(chest, last, 0, Cause.HOPPER_PULL_CONTAINER)
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 40)

        assertEquals(listOf("Alice"), rowsAt(last.x).single().senders())
    }

    @Test
    fun `what no player put in names nobody, and mixed with a player's it says so`() {
        moved(Cause.CRAFTER_EMIT, Void, chest, 0)
        carried(chest, last, 400)
        moved(Cause.CRAFTER_EMIT, Void, chest, 10_000)
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 10_200)
        carried(chest, last, 10_400)

        val (mixed, farmed) = rowsAt(last.x, LookupQuery(all = true))
        assertEquals(listOf("Alice") to false, mixed.senders() to mixed.sentByComplete)
        assertEquals(emptyList<String>() to false, farmed.senders() to farmed.sentByComplete)
    }

    // Bob's lever sets the dispenser off; he never held the box, nor what is in it. Out of a player's own hand it is theirs.
    @Test
    fun `what a dispensed shulker box held is told by whose the box was`() {
        val box = byteArrayOf(4)
        val dispenser = at(30)
        fun unpacked(x: Int, from: Holder, ts: Long) {
            shared.submit(Transfer(Cause.DISPENSER_BEHAVIOR, from, WorldBlock(world, x, 64, 0), box, null, 1, T0 + ts, actor = bob))
            shared.submit(Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(UUID(8, 8), 0), at(x), stone, null, 1, T0 + ts, actor = bob))
            carried(at(x), last, ts + 400)
        }
        shared.submit(Transfer(Cause.CRAFTER_EMIT, Void, dispenser, box, null, 1, T0))
        unpacked(1, dispenser, 1_000)
        shared.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), dispenser, box, null, 1, T0 + 10_000))
        unpacked(2, dispenser, 11_000)
        shared.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(bob, 0), WorldBlock(world, 3, 64, 0), box, null, 1, T0 + 20_000))
        shared.submit(Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(UUID(8, 8), 0), at(3), stone, null, 1, T0 + 20_000, actor = bob))
        carried(at(3), last, 20_400)

        val told = rowsAt(last.x, LookupQuery(all = true)).map { it.senders() to it.sentByComplete }
        assertEquals(listOf(listOf("Bob") to true, listOf("Alice") to true, emptyList<String>() to false), told)
    }

    // Nobody set it off, and the hopper under it took the first item in the tick the box came, which is written a tick later.
    @Test
    fun `an item taken out of a dispensed box before its contents are written is told`() {
        val (dispenser, box) = at(30) to byteArrayOf(4)
        shared.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), dispenser, box, null, 1, T0))
        carried(at(1), last, 960, Cause.HOPPER_PULL_CONTAINER)
        shared.submit(Transfer(Cause.DISPENSER_BEHAVIOR, dispenser, WorldBlock(world, 1, 64, 0), box, null, 1, T0 + 1_000))
        moved(Cause.CONTAINER_PLACE_UNPACK, Nested(UUID(8, 8), 0), at(1), 1_000)

        val row = rowsAt(last.x).single()
        assertEquals(listOf("Alice") to true, row.senders() to row.sentByComplete)
    }

    @Test
    fun `a box put down where the hopper had just emptied another is not where its item came from`() {
        for ((player, ts) in listOf(alice to 0L, bob to 450L)) {
            shared.submit(
                Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(UUID(8, ts), 0), chest, stone, null, 1, T0 + ts, actor = player),
            )
        }
        carried(chest, last, 400, Cause.HOPPER_PULL_CONTAINER)

        val row = rowsAt(last.x).single()
        assertEquals(listOf("Alice") to true, row.senders() to row.sentByComplete)
    }

    // Whether a dispenser put the box down is not known then, and Bob may only have pulled its lever.
    @Test
    fun `a dispensed box whose own row does not read names nobody`() {
        val box = WorldBlock(world, 1, 64, 0)
        shared.submit(Transfer(Cause.DISPENSER_BEHAVIOR, at(30), box, byteArrayOf(4), null, 1, T0, actor = bob))
        shared.submit(Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(UUID(8, 8), 0), at(1), stone, null, 1, T0, actor = bob))
        carried(at(1), last, 400)
        spoil(box, 0)

        val row = rowsAt(last.x).single()
        assertEquals(emptyList<String>() to false, row.senders() to row.sentByComplete)
    }

    @Test
    fun `a row that does not read may be one more player's`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 0)
        moved(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chest, 100)
        carried(chest, last, 400)
        spoil(chest, 100)

        val row = rowsAt(last.x).single()
        assertEquals(listOf("Alice") to false, row.senders() to row.sentByComplete)
    }

    // Every slot of the chest leads back through the same twelve hoppers: followed a slot at a time, they are more places
    // than one line may read.
    @Test
    fun `a chest one pipe filled slot by slot is followed to the end of the pipe`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), at(1), 0, qty = 27)
        repeat(27) { slot ->
            for (x in 1..11) carried(at(x), at(x + 1), slot * 1_000L + x * 50)
            carried(at(12), at(20, slot), slot * 1_000L + 600)
            carried(at(20, slot), last, 100_000L + slot * 400)
        }

        val row = rowsAt(last.x).single()
        assertEquals(27, row.repeats)
        assertEquals(listOf("Alice") to true, row.senders() to row.sentByComplete)
    }

    // An item sorter keeps a stock in its slot for good, put in long before what is read for a line.
    @Test
    fun `a slot with more history than is read does not rule others out`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 0, qty = 32)
        repeat(150) {
            moved(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chest, 10_000L + it * 1_000)
            carried(chest, last, 10_400L + it * 1_000)
        }

        val newest = rowsAt(last.x, LookupQuery(all = true, rows = 1)).single()
        assertEquals(listOf("Bob") to false, newest.senders() to newest.sentByComplete)
    }

    // Two hoppers facing each other pass an item to and fro without end.
    @Test
    fun `a loop of hoppers ends, and says it was not followed through`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, 0)
        repeat(400) { carried(at(it % 2), at(1 - it % 2), 400L + it * 400) }
        carried(chest, last, 200_000)

        assertEquals(false, rowsAt(last.x).single().sentByComplete)
    }

    @Test
    fun `a player's own row has no sender apart`() {
        moved(Cause.CONTAINER_ADD, PlayerInv(alice, 0), last, 0)
        assertNull(rowsAt(last.x).single().sentBy)
    }
}
