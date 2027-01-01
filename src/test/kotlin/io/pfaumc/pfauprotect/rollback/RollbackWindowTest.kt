package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.GRASS
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.boxAround
import io.pfaumc.pfauprotect.capture.block.Standing
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.EventRef
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.EntryCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.rawPut
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.DispenserBlockEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** Rollbacks read from both planes into a plan. */
open class PlannedRollbacks : BothPlanes() {
    internal fun around(filter: RowFilter, from: Long = 0, column: Boolean = false, to: Long = Long.MAX_VALUE): Planned {
        val box = boxAround(0, 64, 0, 15).let { if (column) it.column() else it }
        val reading = RollbackReader(shared, logs).around(world, box, from, to, filter)
        return reading as? Planned ?: throw AssertionError((reading as Refused).reason)
    }

    internal fun rollbackFilter(vararg users: UUID, causes: Set<Cause>? = null) =
        RowFilter(shared, LookupQuery(causes = causes), users.map { setOf(it) }, rollback = true)

    internal fun positions(planned: Planned) = planned.chunks.flatMap { it.positions }

    internal fun steps(planned: Planned) = positions(planned).flatMap { it.steps }
}

/** What a position goes back to where the window opens, or closes, in the middle of what was done there. */
@ExtendWith(Vanilla::class)
class RollbackWindowTest : PlannedRollbacks() {
    // Alice put stone down before the window and blew it up inside; an earlier rollback had already put the
    // air back. From the window's start the position would get her stone again; it stands as before
    // her, so there is nothing to do. Where it does not, the window's start is still what it goes back to.
    @Test
    fun `a position standing as before the player first touched it is left alone`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_TNT, T0 + 100, actor = alice)))
        log.drain()

        val planned = around(rollbackFilter(alice), from = T0 + 50)
        val position = positions(planned).single()
        assertEquals(AIR, position.origin)
        assertNull(settle(AIR, position.steps, position.origin).back)
    }

    // Alice built a chest long ago and a creeper blew it up inside the window. A rollback of the place names
    // nobody, so there is no "before her" to stop at: the window is undone and the chest stands again.
    @Test
    fun `a rollback of a place puts back what stood at the window's start whoever built it`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, chest, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, chest, AIR, Cause.BLK_CREEPER, T0 + 100, Confidence.AGGRO, actor = bob)))
        log.drain()

        val position = positions(around(rollbackFilter(), from = T0 + 50)).single()
        assertNull(position.origin)
        assertEquals(chest, settle(AIR, position.steps, position.origin).back?.before)
    }

    // A row stamped with the window's very start is the window's: undone, and not also read as what the
    // position stood as before it, where Bob's stone would otherwise be taken for her beginning.
    @Test
    fun `a row at the window's start is in the window and not before it`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 100, actor = alice)))
        log.drain()

        val position = positions(around(rollbackFilter(alice), from = T0 + 100)).single()
        assertEquals(listOf(STONE to DIRT), position.steps.map { it.before to it.after })
        assertNull(position.origin)
    }

    // Alice burnt a leaf before the window; a command put it back inside it, and she burnt it again. Air stands
    // as before her first burning, but the window opens on the command's leaf, and that is what goes back.
    @Test
    fun `a position somebody else changed inside the window goes back to the window's start`() {
        val leaf = "minecraft:oak_leaves[distance=2,persistent=false,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, leaf, AIR, Cause.BLK_FIRE_BURN, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, leaf, Cause.BLK_COMMAND, T0 + 100)))
        log.submit(listOf(BlockChange(1, 64, 1, leaf, AIR, Cause.BLK_FIRE_BURN, T0 + 200, actor = alice)))
        log.drain()

        val planned = around(rollbackFilter(alice), from = T0 + 50)
        val position = positions(planned).single()
        assertNull(position.origin)
        assertEquals(leaf, settle(AIR, position.steps, position.origin).back?.before)
    }

    // An unopened chest a command put another over lost its loot to nobody. A hand's break drops it, and a rollback since has
    // given the table back: somebody may have had the loot of it.
    @Test
    fun `a chest is taken for wiped only by a command and only once`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        val table = bytesOf(TagParser.parseCompoundFully("{LootTable:\"minecraft:chests/simple_dungeon\"}"))
        val none = bytesOf(TagParser.parseCompoundFully("{}"))
        fun over(x: Int, cause: Cause, at: Long) =
            log.submit(listOf(BlockChange(x, 64, 1, chest, chest, cause, at, actor = alice, payloadBefore = table, payloadAfter = none)))
        over(1, Cause.BLK_COMMAND, T0)
        over(2, Cause.BLK_PLAYER_BREAK, T0)
        over(3, Cause.BLK_COMMAND, T0)
        over(4, Cause.BLK_COMMAND, T0)
        for (x in 3..4) {
            log.submit(listOf(BlockChange(x, 64, 1, chest, chest, Cause.ROLLBACK, T0 + 500, payloadBefore = none, payloadAfter = table)))
        }
        // That one was undone.
        over(4, Cause.ROLLBACK, T0 + 600)
        // The empty one broken since and put back: that rollback had nothing to do with the table.
        over(6, Cause.BLK_COMMAND, T0)
        log.submit(listOf(BlockChange(6, 64, 1, AIR, chest, Cause.ROLLBACK, T0 + 600, payloadAfter = none)))
        // An unopened chest where Alice had broken one.
        val gone = BlockChange(5, 64, 1, chest, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice, payloadBefore = none)
        log.submit(listOf(gone))
        log.submit(listOf(BlockChange(5, 64, 1, AIR, chest, Cause.BLK_COMMAND, T0 + 1, actor = alice, payloadAfter = table)))
        log.drain()

        val wiped = positions(around(rollbackFilter(alice), to = T0 + 100)).associate { it.at.x to it.wiped }
        assertEquals(mapOf(1 to true, 2 to false, 3 to false, 4 to true, 5 to false, 6 to true), wiped)
        val over = positions(around(rollbackFilter(alice))).single { it.at.x == 5 }
        assertTrue(decide(chest, table, { true }, over).retagged, "the table goes with the command that brought it")
    }

    // A rewritten text leaves the state as it was, so the walk goes by the text. The window takes in what comes from
    // 50 to 150.
    @Test
    fun `a sign goes back to the text before the player's own and keeps what others wrote`() {
        assertEquals("b", rewritten("a>b alice 0", "b>c alice 100"))
        assertEquals("d, stopped", rewritten("a>b alice 0", "b>c alice 100", "c>d bob 200"), "rewritten after the window")
        assertEquals("d, stopped", rewritten("a>b alice 0", "b>c alice 100", "c>d bob 120"), "rewritten inside it")
        assertEquals("c, stopped", rewritten("a>b alice 100", "b>c bob 110", "c>d alice 120"), "the owner's repair comes back")
        assertEquals("a", rewritten("a>b alice 100", "b>c bob 200", "c>b ROLLBACK 210"), "the other's edit undone already")
        assertEquals("c, stopped", rewritten("a>b alice 100", "b>c bob 110", "c>d carol 120", "d>c ROLLBACK 130"), "another's edit undone")
        assertEquals("a", rewritten("a>b alice 100", "b>a ROLLBACK 200"), "her own undone already")
        assertEquals("a", rewritten("a>b alice 0", "b>a alice 100"), "put back by herself")
        assertEquals("d, stopped", rewritten("a>b alice 100", "b> bob 200", " >d bob 210"), "another sign in its place")
        assertEquals("d, stopped", rewritten("a>b alice 100", live = "d"), "rewritten since the plan was read")
    }

    // Of a place the whole window is undone, an earlier rollback in it included.
    @Test
    fun `a sign goes back to the window's start with the rollback of a place`() {
        assertEquals("a", rewritten("x>a alice 0", "a>b alice 100", "b>x ROLLBACK 120", of = rollbackFilter()))
    }

    // Bob hung the door inside the window and she opened it: what she did to it since is hers to undo.
    @Test
    fun `a block somebody put before the players changed it is not taken for a later one`() {
        fun door(open: Boolean) = "minecraft:oak_door[facing=south,half=lower,hinge=left,open=$open,powered=false]"
        log.submit(BlockChange(1, 64, 1, AIR, door(false), Cause.BLK_PLAYER_PLACE, T0, actor = bob))
        log.submit(BlockChange(1, 64, 1, door(false), door(true), Cause.BLK_PLAYER_USE, T0 + 100, actor = alice))
        log.drain()

        val decision = decide(door(true), null, { false }, positions(around(rollbackFilter(alice))).single())
        assertFalse(decision.settled.conflict)
        assertEquals(door(false), decision.target)
    }

    // A door she opened and shut all evening, then broke in the window: it goes back as she first found it.
    @Test
    fun `a place touched many times before the window goes back to how it was first found`() {
        fun door(open: Boolean) = "minecraft:oak_door[facing=south,half=lower,hinge=left,open=$open,powered=false]"
        fun played(x: Int, times: Int) {
            for (n in 0 until times) {
                log.submit(BlockChange(x, 64, 1, door(n % 2 == 1), door(n % 2 == 0), Cause.BLK_PLAYER_USE, T0 + n, actor = alice))
            }
            log.submit(BlockChange(x, 64, 1, door(times % 2 == 1), AIR, Cause.BLK_PLAYER_BREAK, T0 + 100_000, actor = alice))
        }
        played(1, 71)
        played(3, 5_001)
        log.drain()

        val origins = positions(around(rollbackFilter(alice), from = T0 + 50_000)).associate { it.at.x to it.origin }
        assertEquals(mapOf(1 to door(false), 3 to null), origins)
    }

    // Bob broke Alice's stone and put his own there: it stands just as hers did, and is his. So it is where he did it
    // after the window closed, and where grass took his dirt since. Her own later block, one nature or an earlier
    // rollback left, and air he left behind are no such thing.
    @Test
    fun `the same block somebody else put there since is theirs`() {
        fun rows(x: Int, vararg changes: Triple<String, String, Pair<Cause, UUID?>>) = changes.forEachIndexed { n, (before, after, by) ->
            log.submit(listOf(BlockChange(x, 64, 1, before, after, by.first, T0 + 100L * n, actor = by.second)))
        }
        val hers = Cause.BLK_PLAYER_PLACE to alice
        val his = Cause.BLK_PLAYER_PLACE to bob
        val broke = Cause.BLK_PLAYER_BREAK to bob
        val sheBroke = Cause.BLK_PLAYER_BREAK to alice
        rows(1, Triple(AIR, STONE, hers), Triple(STONE, AIR, broke), Triple(AIR, STONE, his))
        rows(3, Triple(AIR, DIRT, hers), Triple(DIRT, AIR, broke), Triple(AIR, DIRT, his), Triple(DIRT, GRASS, Cause.BLK_GROW to null))
        rows(5, Triple(AIR, STONE, hers), Triple(STONE, AIR, broke), Triple(AIR, STONE, hers))
        rows(7, Triple(AIR, STONE, his), Triple(STONE, AIR, sheBroke), Triple(AIR, DIRT, his), Triple(DIRT, AIR, broke))
        rows(9, Triple(AIR, STONE, hers), Triple(STONE, AIR, broke), Triple(AIR, STONE, Cause.ROLLBACK to bob))
        rows(11, Triple(AIR, STONE, hers), Triple(STONE, AIR, broke), Triple(AIR, STONE, his), Triple(STONE, AIR, sheBroke))
        val (pushed, pulled) = (Cause.BLK_PISTON_EXTEND to bob) to (Cause.BLK_PISTON_RETRACT to bob)
        rows(13, Triple(AIR, STONE, hers), Triple(STONE, AIR, pushed), Triple(AIR, STONE, pulled))
        log.drain()

        fun undone(x: Int, standing: String, to: Long) =
            decide(standing, null, { false }, positions(around(rollbackFilter(alice), to = to)).single { it.at.x == x })
        for (to in listOf(T0 + 50, Long.MAX_VALUE)) {
            assertTrue(undone(1, STONE, to).settled.conflict, "to $to")
            assertNull(undone(1, STONE, to).target)
            assertTrue(undone(3, GRASS, to).settled.conflict, "to $to")
            assertEquals(AIR, undone(5, STONE, to).target, "to $to")
            assertEquals(AIR, undone(9, STONE, to).target, "to $to")
        }
        assertEquals(STONE, undone(7, AIR, Long.MAX_VALUE).target)
        assertEquals(STONE, undone(11, AIR, Long.MAX_VALUE).target, "his block, not the air under hers")
        assertEquals(AIR, undone(13, STONE, Long.MAX_VALUE).target, "moved out and back by a piston")
    }

    // Alice's fire took planks a command had set, her lava ran in, and a rollback put the planks back. Asked again it finds
    // them as they were, and nobody who took the place since.
    @Test
    fun `what an earlier rollback put back is not somebody else's later change`() {
        val planks = "minecraft:oak_planks"
        val lava = "minecraft:lava[level=8]"
        val changes = listOf(
            Triple(AIR, planks, Cause.BLK_COMMAND to null),
            Triple(planks, AIR, Cause.BLK_FIRE_BURN to alice),
            Triple(AIR, lava, Cause.BLK_LIQUID_FLOW to alice),
            Triple(lava, planks, Cause.ROLLBACK to bob),
        )
        for ((n, change) in changes.withIndex()) {
            val (before, after, by) = change
            log.submit(BlockChange(1, 64, 1, before, after, by.first, T0 + 100L * n, actor = by.second))
        }
        log.drain()

        for (from in listOf(0, T0 + 50)) {
            val again = decide(planks, null, { false }, positions(around(rollbackFilter(alice), from = from)).single())
            assertEquals(false to null, again.settled.conflict to again.state, "from $from")
        }
    }

    // Alice broke Bob's chest and made off with what was in it. He built stone over it, and she broke that too: the stone
    // goes back, and the chest it stands in place of cannot take its diamonds, nor is what it was made of hers to give.
    @Test
    fun `what a block built over since gave up is left with whoever has it`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        val at = WorldBlock(world, 1, 64, 1)
        val changes = listOf(chest to AIR, AIR to STONE, STONE to AIR).withIndex()
        for ((n, change) in changes) {
            val by = if (n == 1) Cause.BLK_PLAYER_PLACE to bob else Cause.BLK_PLAYER_BREAK to alice
            log.submit(BlockChange(1, 64, 1, change.first, change.second, by.first, T0 + 100L * n, actor = by.second))
        }
        log.drain()
        val (box, diamond, stone) = Triple(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        shared.submit(Transfer(Cause.BLOCK_DROP, at, Void, box, null, 1, T0, actor = alice))
        val fell = ItemEntityRef(UUID.randomUUID())
        shared.submit(Transfer(Cause.CONTAINER_BREAK_DROP, Container(world, 1, 64, 1, 0), fell, diamond, null, 10, T0 + 40))
        shared.submit(Transfer(Cause.BLOCK_DROP, at, Void, stone, null, 1, T0 + 200, actor = alice))
        shared.drain()

        val plan = positions(around(rollbackFilter(alice))).single()
        assertEquals(STONE, decide(AIR, null, { false }, plan).target)
        assertEquals(emptyList<Int>(), plan.refills.map { it.qty })
        assertEquals(listOf(shared.forms.lookup(stone)), plan.gone.breaks.map { it.itemFormId })
    }

    // Alice broke stone, Bob put dirt there, she broke that, and a rollback put it back: it is Bob's again, whether she broke
    // it once more or not. What the stone gave up stays with her, as the stone is not coming back.
    @Test
    fun `a block an earlier rollback put back is whose it was`() {
        fun rows(x: Int, vararg changes: Triple<String, String, Pair<Cause, UUID?>>) = changes.forEachIndexed { n, (before, after, by) ->
            log.submit(listOf(BlockChange(x, 64, 1, before, after, by.first, T0 + 100L * n, actor = by.second)))
            if (after == AIR) {
                val form = byteArrayOf(if (before == STONE) 1 else 2)
                shared.submit(Transfer(Cause.BLOCK_DROP, WorldBlock(world, x, 64, 1), Void, form, null, 1, T0 + 100L * n, actor = alice))
            }
        }
        val broke = Cause.BLK_PLAYER_BREAK to alice
        val story = arrayOf(
            Triple(STONE, AIR, broke),
            Triple(AIR, DIRT, Cause.BLK_PLAYER_PLACE to bob),
            Triple(DIRT, AIR, broke),
            Triple(AIR, DIRT, Cause.ROLLBACK to bob),
        )
        rows(1, *story)
        rows(3, *story, Triple(DIRT, AIR, broke))
        log.drain()
        shared.drain()

        val plans = positions(around(rollbackFilter(alice))).associateBy { it.at.x }
        assertNull(decide(DIRT, null, { false }, plans.getValue(1)).target)
        assertEquals(DIRT, decide(AIR, null, { false }, plans.getValue(3)).target)
        assertEquals(listOf(T0 + 400), plans.getValue(3).gone.breaks.map { it.timestamp })
    }

    // What a rollback of Alice leaves on a sign with these edits, `from>to who when`; nothing for a side is air.
    private var column = 0

    private fun lineOf(sign: ByteArray) = nbtOf(sign).getCompoundOrEmpty("front_text").getListOrEmpty("messages").getStringOr(0, "")

    private fun rewritten(vararg edits: String, live: String? = null, of: RowFilter = rollbackFilter(alice)): String {
        val x = ++column
        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        fun text(line: String) = line.trim().takeIf { it.isNotEmpty() }
            ?.let { bytesOf(TagParser.parseCompoundFully("{front_text:{messages:['$it','','',''],color:'black'}}")) }
        var standing = ""
        for (edit in edits) {
            val (from, rest) = edit.split(">")
            val (to, who, at) = rest.split(" ")
            val cause = if (who == "ROLLBACK") Cause.ROLLBACK else Cause.BLK_SIGN_EDIT
            val actor = mapOf("alice" to alice, "bob" to bob)[who] ?: UUID(0, 9)
            val (before, after) = listOf(from, to).map { if (text(it) == null) AIR else sign }
            val row = BlockChange(x, 64, 1, before, after, cause, T0 + at.toLong(), actor = actor)
            log.submit(listOf(row.copy(payloadBefore = text(from), payloadAfter = text(to))))
            standing = live ?: to
        }
        log.drain()
        val position = positions(around(of, from = T0 + 50, to = T0 + 150)).single { it.at.x == x }
        val decision = decide(sign, text(standing), { false }, position)
        val left = if (decision.retagged) decision.settled.back?.payloadBefore?.let(::lineOf) else standing
        return left + if (decision.settled.conflict) ", stopped" else ""
    }
}

/** What a dispenser put down goes back into it when a rollback takes that away. */
@ExtendWith(Vanilla::class)
class DispenserRollbackTest : PlannedRollbacks() {
    private val diamond = byteArrayOf(9)

    // Bob set off a dispenser that put a cart down, and another whose cart is not in this rollback; a third slot threw its
    // item out as one.
    private fun cartPutDown(): UUID {
        val cart = UUID.randomUUID()
        val put = EntityChange(5, 64, 6, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, "minecraft:minecart", cart, T0, actor = bob)
        log.submit(listOf(put))
        log.drain()
        fun out(slot: Int, to: Holder) =
            shared.submit(Transfer(Cause.DISPENSER_EJECT, Container(world, 5, 64, 5, slot), to, diamond, null, 1, T0, actor = bob))
        out(0, EntitySlot(cart, 16))
        out(1, EntitySlot(UUID.randomUUID(), 16))
        out(2, ItemEntityRef(UUID.randomUUID()))
        shared.drain()
        return cart
    }

    private fun slotsRefilled(plans: List<PositionPlan>) = plans.flatMap { p -> p.refills.map { it.at.slot } }

    // The dispenser stands beside its cart: the event of the cart's row alone took the cart and gave nothing back.
    @Test
    fun `the rollback of a dispensed cart's own row gives the dispenser its item back`() {
        cartPutDown()
        val event = log.entitiesAt(5, 64, 6, 0, Long.MAX_VALUE, 10).rows.single().eventId
        val query = LookupQuery(event = EventRef(event, 5, 64, 6, T0))
        val planned = positions(around(RowFilter(shared, query, emptyList(), emptyMap(), rollback = true)))
        assertEquals(listOf(0), slotsRefilled(planned))
    }

    // Without a radius the players' rows say where to read, and none of Bob's leads to the dispenser: the cart alone does.
    // Undone the same way, the cart is brought back and its item goes out again.
    @Test
    fun `a dispenser nobody's row leads to gets its item back and gives it up again`() {
        val cart = cartPutDown()
        val spots = setOf(WorldBlock(world, 5, 64, 6))
        fun refills(keeps: RowFilter) =
            positions(RollbackReader(shared, logs).at(world, spots, Within(0..Long.MAX_VALUE), keeps) as Planned).flatMap { it.refills }
        val item = refills(rollbackFilter(bob)).single()
        assertEquals(Container(world, 5, 64, 5, 0) to 1, item.at to item.qty)

        val back = T0 + 1000
        val nbt = bytesOf(CompoundTag())
        val taken = EntityChange(
            5, 64, 6, EntityKind.REMOVED, Cause.ROLLBACK, "minecraft:minecart", cart, back, actor = alice, before = nbt,
        )
        log.submit(listOf(taken))
        log.drain()
        val given = Transfer(Cause.ROLLBACK, Void, item.at, diamond, null, 1, back + 40, actor = alice, reverts = listOf(item.posting))
        shared.submit(given)
        shared.drain()
        assertEquals(listOf(item.at to -1), refills(rollbackFilter(alice, causes = setOf(Cause.ROLLBACK))).map { it.at to it.qty })
    }

    // The dispenser's row is filed a tick after the cart's, and the window may close in between.
    @Test
    fun `a dispenser's row past the window's end is found by its cart`() {
        val cart = UUID.randomUUID()
        val put = EntityChange(5, 64, 6, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, "minecraft:minecart", cart, T0, actor = bob)
        log.submit(listOf(put))
        log.drain()
        val box = Container(world, 5, 64, 5, 0)
        shared.submit(Transfer(Cause.DISPENSER_EJECT, box, EntitySlot(cart, 16), diamond, null, 1, T0 + 50, actor = bob))
        shared.drain()
        val read = RollbackReader(shared, logs).at(world, setOf(WorldBlock(world, 5, 64, 6)), Within(0..T0 + 10), rollbackFilter(bob))
        assertEquals(listOf(0), slotsRefilled(positions(read as Planned)))
    }

    // Two stands out of one slot, taken away by one rollback and brought back one by one: each takes its own item out again.
    @Test
    fun `two stands out of one slot are undone one by one`() {
        val box = Container(world, 5, 64, 5, 0)
        val stands = listOf(6, 7).map { z ->
            val stand = UUID.randomUUID()
            val put = EntityChange(5, 64, z, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, "minecraft:armor_stand", stand, T0, actor = bob)
            log.submit(listOf(put))
            shared.submit(Transfer(Cause.DISPENSER_EJECT, box, EntitySlot(stand, 16), diamond, null, 1, T0, actor = bob))
            z to stand
        }
        log.drain()
        shared.drain()
        fun refills(z: Int, keeps: RowFilter): List<Refill> {
            val stand = setOf(WorldBlock(world, 5, 64, z))
            val read = RollbackReader(shared, logs).at(world, stand, Within(0..Long.MAX_VALUE), keeps)
            return positions(read as Planned).flatMap { it.refills }
        }

        val back = T0 + 1000
        val given = GivenBack()
        for ((z, _) in stands) refills(z, rollbackFilter(bob)).forEach { given.add(it, landed = it.qty) }
        val state = Blocks.DISPENSER.defaultBlockState()
        val difference = rollbackDifference(world, alice, back).apply {
            val two = ItemKey(diamond, null) to 2
            add(BlockPos(5, 64, 5), Standing(state, null, listOf(null)), Standing(state, null, listOf(two)))
        }
        val filed = given.apart(difference) + listOf(givenBackRows(difference, given, alice))
        assertEquals(listOf(listOf(1), listOf(1), emptyList()), filed.map { rows -> rows.map { it.qty } })
        filed.filter { it.isNotEmpty() }.forEach(shared::submit)
        val nbt = bytesOf(CompoundTag())
        for ((z, stand) in stands) {
            val taken = EntityChange(
                5, 64, z, EntityKind.REMOVED, Cause.ROLLBACK, "minecraft:armor_stand", stand, back, actor = alice, before = nbt,
            )
            log.submit(listOf(taken))
        }
        log.drain()
        shared.drain()

        val undoing = rollbackFilter(alice, causes = setOf(Cause.ROLLBACK))
        val first = refills(6, undoing).single()
        assertEquals(-1, first.qty)
        shared.submit(Transfer(Cause.ROLLBACK, box, Void, diamond, null, 1, back + 1000, actor = alice, reverts = listOf(first.posting)))
        shared.drain()
        assertEquals(emptyList<Int>(), refills(6, undoing).map { it.qty }.filter { it != 0 })
        assertEquals(listOf(-1), refills(7, undoing).map { it.qty })
    }

    // Put down, taken away, brought back, and taken away again by the row of its coming back: the item follows each time.
    // Of two that were brought back at once each has its own; what somebody broke and a rollback gave back is not put there.
    @Test
    fun `a cart taken away again by the row that brought it back leaves its item in the dispenser`() {
        val box = Container(world, 5, 64, 5, 0)
        val two = ItemKey(diamond, null) to 2
        val (none, both) = listOf(null, two).map { Standing(Blocks.DISPENSER.defaultBlockState(), null, listOf(it)) }
        val carts = listOf(6, 7).associateWith { UUID.randomUUID() }
        fun told(z: Int, kind: EntityKind, cause: Cause, at: Long) = log.submit(
            listOf(
                EntityChange(
                    5, 64, z, kind, cause, "minecraft:minecart", carts.getValue(z), at,
                    actor = alice, before = bytesOf(CompoundTag()),
                ),
            ),
        )
        for ((z, cart) in carts) {
            told(z, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, T0)
            shared.submit(Transfer(Cause.DISPENSER_EJECT, box, EntitySlot(cart, 16), diamond, null, 1, T0, actor = alice))
        }
        fun refills(z: Int, since: Long): List<Refill> {
            log.drain()
            shared.drain()
            val keeps = rollbackFilter(alice, causes = if (since > T0) setOf(Cause.ROLLBACK) else null)
            val read = RollbackReader(shared, logs).at(world, setOf(WorldBlock(world, 5, 64, z)), Within(since..since + 10), keeps)
            return positions(read as Planned).flatMap { it.refills }
        }

        fun roll(from: Long, to: Long, kind: EntityKind, was: Standing, now: Standing) {
            val given = GivenBack()
            for (z in carts.keys) refills(z, from).forEach { given.add(it, landed = it.qty) }
            val difference = rollbackDifference(world, alice, to).apply { add(BlockPos(5, 64, 5), was, now) }
            given.apart(difference).forEach(shared::submit)
            assertEquals(emptyList<Transfer>(), givenBackRows(difference, given, alice))
            for (z in carts.keys) told(z, kind, Cause.ROLLBACK, to)
        }
        roll(T0, T0 + 1000, EntityKind.REMOVED, none, both)
        roll(T0 + 1000, T0 + 2000, EntityKind.CREATED, both, none)
        assertEquals(listOf(box to 1), refills(6, T0 + 2000).map { it.at to it.qty })
        roll(T0 + 2000, T0 + 3000, EntityKind.REMOVED, none, both)
        assertEquals(listOf(-1), refills(7, T0 + 3000).map { it.qty })

        told(6, EntityKind.CREATED, Cause.ROLLBACK, T0 + 9000)
        assertEquals(emptyList<Refill>(), refills(6, T0 + 9000))
    }

    // An older build put both items back as one movement. Whichever cart is brought back first takes both out, and the other then
    // none: one alone is an item short, never one over, and with both back it is even.
    @Test
    fun `two carts an older build took away as one are even again once both are back`() {
        val box = Container(world, 5, 64, 5, 0)
        val carts = listOf(6, 7).associateWith { UUID.randomUUID() }
        fun told(z: Int, kind: EntityKind, cause: Cause, at: Long) = log.submit(
            listOf(
                EntityChange(
                    5, 64, z, kind, cause, "minecraft:minecart", carts.getValue(z), at,
                    actor = alice, before = bytesOf(CompoundTag()),
                ),
            ),
        )
        for ((z, cart) in carts) {
            told(z, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, T0)
            shared.submit(Transfer(Cause.DISPENSER_EJECT, box, EntitySlot(cart, 16), diamond, null, 1, T0, actor = alice))
            told(z, EntityKind.REMOVED, Cause.ROLLBACK, T0 + 1000)
        }
        shared.drain()
        val out = shared.holderPage(box, 0, Long.MAX_VALUE).entries.map { it.ref }
        shared.submit(Transfer(Cause.ROLLBACK, Void, box, diamond, null, 2, T0 + 1000, actor = alice, reverts = out))
        fun refill(z: Int): Refill? {
            log.drain()
            shared.drain()
            val keeps = rollbackFilter(alice, causes = setOf(Cause.ROLLBACK))
            val read = RollbackReader(shared, logs).at(world, setOf(WorldBlock(world, 5, 64, z)), Within(T0 + 1000..T0 + 1010), keeps)
            return positions(read as Planned).flatMap { it.refills }.singleOrNull { it.qty != 0 }
        }
        val first = checkNotNull(refill(6))
        assertEquals(-2, first.qty)
        // One of the two is gone from the slot by then: what is on record is what went out.
        val one = ItemKey(diamond, null) to 1
        val (was, now) = listOf(one, null).map { Standing(Blocks.DISPENSER.defaultBlockState(), null, listOf(it)) }
        val difference = rollbackDifference(world, alice, T0 + 2000).apply { add(BlockPos(5, 64, 5), was, now) }
        val given = GivenBack()
        Tally().giveBack(first, slotsOf(DispenserBlockEntity(BlockPos(5, 64, 5), Blocks.DISPENSER.defaultBlockState())), null, given) { 1 }
        val rows = given.apart(difference).single()
        assertEquals(listOf(1), rows.map { it.qty })
        shared.submit(rows)
        assertEquals(null, refill(7))
    }

    // A stand put in by hand went out of the slot as the dispensed one came back: nothing moved, and both are on record.
    @Test
    fun `what a dispenser got back is on record also where its slot stays as it was`() {
        val cart = cartPutDown()
        val box = Container(world, 5, 64, 5, 0)
        val spots = setOf(WorldBlock(world, 5, 64, 6))
        fun refills(keeps: RowFilter) =
            positions(RollbackReader(shared, logs).at(world, spots, Within(0..Long.MAX_VALUE), keeps) as Planned).flatMap { it.refills }
        val given = GivenBack()
        refills(rollbackFilter(bob)).forEach { given.add(it, landed = it.qty) }
        val back = T0 + 1000
        val full = Standing(Blocks.DISPENSER.defaultBlockState(), null, listOf(ItemKey(diamond, null) to 1))
        val difference = rollbackDifference(world, alice, back).apply { add(BlockPos(5, 64, 5), full, full) }
        val apart = given.apart(difference)
        val rows = givenBackRows(difference, given, alice)
        assertEquals(listOf(box to Void), rows.map { it.from to it.to })
        assertEquals(listOf(Void to box), apart.flatten().map { it.from to it.to })
        shared.submit(rows)
        apart.forEach(shared::submit)
        val taken = EntityChange(
            5, 64, 6, EntityKind.REMOVED, Cause.ROLLBACK, "minecraft:minecart", cart, back, actor = alice, before = bytesOf(CompoundTag()),
        )
        log.submit(listOf(taken))
        log.drain()
        shared.drain()
        assertEquals(listOf(-1), refills(rollbackFilter(alice, causes = setOf(Cause.ROLLBACK))).map { it.qty })
    }

    // The cart must not go while what its dispenser gave up cannot be told.
    @Test
    fun `a dispenser's row that cannot be read refuses the rollback of its cart`() {
        cartPutDown()
        val item = Container(world, 5, 64, 5, 0)
        val out = shared.holderEntries(item, 0, Long.MAX_VALUE).single { it.holder == item }
        val key = EntryCodec.key(item, out.timestamp, out.txId, out.ordinal, shared.registries)
        closeAll()
        rawPut(dir.resolve("items"), "entries", key, byteArrayOf(0x07))
        openPlanes()

        val cartAt = setOf(WorldBlock(world, 5, 64, 6))
        val read = RollbackReader(shared, logs).at(world, cartAt, Within(0..Long.MAX_VALUE), rollbackFilter(bob))
        assertTrue(read is Refused)
    }

    // `action:spawn` takes the first away, so its item goes back; the other's, and what was thrown out, stay as they are.
    @Test
    fun `a dispenser gets back what it put down when a narrowed rollback takes that away`() {
        val cart = cartPutDown()

        val planned = positions(around(rollbackFilter(bob, causes = Action.SPAWN.causes)))
        assertEquals(listOf(cart), planned.flatMap { p -> p.entities.map { it.uuid } })
        assertEquals(listOf(0), slotsRefilled(planned))
        val broken = positions(around(rollbackFilter(bob, causes = Action.BLOCK.causes)))
        assertEquals(emptyList<Int>(), slotsRefilled(broken))
    }
}
