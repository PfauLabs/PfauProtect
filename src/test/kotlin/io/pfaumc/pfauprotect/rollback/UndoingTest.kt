package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.UndoNote
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.Exchange
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.RunNote
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import org.bukkit.inventory.ItemStack as BukkitItemStack

/** What undoing a rollback gives back and asks for again: the rollbacks are filed as they would be, none of them run. */
class UndoingTest : TracedLoot() {
    private val spot = WorldBlock(world, 1, 64, 1)
    private val first = T0 + 10_000
    private val second = T0 + 20_000
    private val third = T0 + 30_000
    private val inBob = PlayerInv(bob, 4)

    private val id get() = log.forms.lookup(diamond)!!

    private fun posting(holder: Holder, at: Long) = log.holderEntries(holder, at, at).single().ref

    private fun steal(qty: Int, to: Holder = inBob) {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, to, diamond, null, qty, T0))
        log.drain()
    }

    private fun filed(run: Long, vararg notes: UndoNote) {
        log.fileRun(RunNote(run, run + 100, alice))
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, run + 50, notes = notes.toList()))
        log.drain()
    }

    private fun paid(run: Long, qty: Int, party: Party, place: Holder = chest, swap: Swap? = null) =
        Settlement(run, id, Share(place, qty), party, swap)

    // What a rollback of the chest did to the diamonds: so many put in by the row of that moment, or taken out.
    private fun undid(run: Long, qty: Int, place: Holder = chest, posting: PostingRef? = null) =
        Undid(place, spot, run + 10, id, qty, posting)

    private fun undo(at: Long, vararg undid: Undid, notes: List<HandNote> = emptyList()) =
        Undoing(log, undid.toList(), notes, Order(alice, sender = null, at), Spent(), hands = notes.isNotEmpty())

    private fun Undoing.done(run: Long = second) = apply {
        log.fileRun(RunNote(run, run + 100, alice, undoes))
        log.exchange(exchange())
    }

    // Bob put the loot into a chest of his, where the first rollback found it.
    private fun stashed(at: Long = first + 10): PostingRef {
        steal(5)
        log.submit(Transfer(Cause.CONTAINER_ADD, inBob, his, diamond, null, 5, T0 + 1))
        log.fileRun(RunNote(first, first + 100, alice))
        val party = Party(PlayerInv(bob, 0), T0, first + 9, stash)
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 5, at, notes = listOf(paid(first, 5, party))))
        log.drain()
        return posting(his, at)
    }

    private val stash get() = his.copy(slot = 0)

    private fun debts(player: UUID = bob) = log.owedBy(player).map { it.formId to it.qty }

    // Bob's five were put back and taken from him; the undoing takes them out of the chest again and owes them to him, and
    // undoing that in its turn asks him for them. The server is restarted in between.
    @Test
    fun `a thief gets the loot back with the undoing and pays again with the undoing of that`() {
        steal(5)
        filed(first, paid(first, 5, Party(PlayerInv(bob, 0), T0)))

        reopen()
        undo(second, undid(first, -5)).done()
        assertEquals(listOf(id to -5), debts())
        val answer = log.owedBy(bob).single().debt.answer!!
        assertEquals(second to listOf(chest to -5), answer.run to answer.shares.map { it.place to it.qty })
        assertEquals(emptyList<Settlement>(), log.settled(first, chest), "what is undone is settled no more")

        // He joined and got them.
        log.forgive(log.owedBy(bob))
        log.submit(
            Transfer(
                Cause.ROLLBACK,
                Void,
                inBob,
                diamond,
                null,
                5,
                second + 500,
                notes = listOf(paid(second, -5, Party(PlayerInv(bob, 0), second + 500))),
            ),
        )
        reopen()
        val again = undo(third, undid(second, 5))
        assertEquals(mapOf(Carrier(bob) to 5), summed(again.owed))
        assertEquals(listOf(chest to 5), again.owed.flatMap { it.shares.rest }.map { it.place to it.qty })
        assertTrue(again.owing.isEmpty())
    }

    // The same tool all three of them, but for the wear: each comes back as it was, whichever part of them is undone first.
    @Test
    fun `what was taken comes back as worn as it was`() {
        steal(3)
        filed(first, paid(first, 3, Party(PlayerInv(bob, 0), T0, worn = listOf(5, 0, 7))))

        undo(second, undid(first, -2)).done()
        assertEquals(listOf(5, 0), log.owedBy(bob).single().debt.kept.worn)
        // They did not get it yet, and one of them is not to: the other is still owed as it was, and so is the one let off.
        val struck = undo(third, undid(second, 1)).done(third)
        assertEquals(listOf(listOf(5)), struck.exchange().filed.map { it.party.worn })
        assertEquals(listOf(0), log.owedBy(bob).single().debt.kept.worn)
        val rest = undo(third + 10_000, undid(first, -1))
        assertEquals(listOf(listOf(7)), rest.owing.map { (_, debt) -> debt.kept.worn })
    }

    @Test
    fun `no more goes back than the undoing took out, and the rest can still be undone`() {
        steal(5)
        filed(first, paid(first, 5, Party(PlayerInv(bob, 0), T0)))

        undo(second, undid(first, -2)).done()
        assertEquals(listOf(id to -2), debts())
        assertEquals(listOf(3), log.settled(first, chest).map { it.share.qty })

        val rest = undo(third, undid(first, -5))
        assertEquals(listOf(bob to -3), rest.owing.map { (player, debt) -> player to debt.qty })
    }

    @Test
    fun `a preview tells the same and leaves the record as it is`() {
        steal(5)
        filed(first, paid(first, 5, Party(PlayerInv(bob, 0), T0)))

        assertEquals(listOf(bob to -5), undo(0, undid(first, -5)).owing.map { (player, debt) -> player to debt.qty })
        assertEquals(listOf(5), log.settled(first, chest).map { it.share.qty })
        assertTrue(debts().isEmpty())
    }

    // He never came to pay: with the undoing he owes nothing, and with the undoing of that he does again.
    @Test
    fun `a debt nobody paid is struck off and owed again`() {
        steal(5)
        filed(first)
        log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(chest, 5)))))
        // Another rollback's debt is none of this one's business.
        log.owe(bob, Debt(id, 7, alice, T0, answer = Answer(first - 5_000, id, listOf(Share(chest, 7)))))

        val undoing = undo(second, undid(first, -5)).done()
        assertTrue(undoing.owing.isEmpty(), "he has them already")
        assertEquals(mapOf(Carrier(bob) to 5), summed(undoing.released))
        assertEquals(listOf(id to 7), debts())

        assertEquals(mapOf(Carrier(bob) to 5), summed(undo(third, undid(second, 5)).owed))
    }

    @Test
    fun `a debt struck off in part keeps the rest of what it answers for`() {
        steal(5)
        filed(first)
        log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(chest, 3), Share(older, 2)))))

        undo(second, undid(first, -3)).done()
        val left = log.owedBy(bob).single()
        assertEquals(id to 2, left.formId to left.qty)
        assertEquals(listOf(older to 2), left.debt.answer!!.shares.map { it.place to it.qty })
    }

    // The loot was found in a chest of Bob's: undone there as well, it goes back into that chest by itself.
    @Test
    fun `loot taken out of a stash goes back to the stash where the undoing reaches it and to the thief where not`() {
        steal(5)
        log.submit(Transfer(Cause.CONTAINER_ADD, inBob, his, diamond, null, 5, T0 + 1))
        val stash = his.copy(slot = 0)
        log.fileRun(RunNote(first, first + 100, alice))
        val party = Party(PlayerInv(bob, 0), T0, first + 9, stash)
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 5, first + 10, notes = listOf(paid(first, 5, party))))
        log.drain()

        val taken = posting(his, first + 10)
        val both = undo(0, undid(first, -5), undid(first, 5, stash, taken))
        assertTrue(both.owing.isEmpty() && both.laid.isEmpty(), "it is in his chest again")

        val outside = undo(second, undid(first, -5))
        assertEquals(listOf(bob to -5), outside.owing.map { (player, debt) -> player to debt.qty })
        assertEquals(listOf(taken), outside.marks, "or a rollback of the stash later would give it a second time")
    }

    // Nine diamonds made into a block and a bit: the block was taken and the change given.
    @Test
    fun `what was taken as something made of it goes back as that and only whole`() {
        steal(7)
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, inBob, stone, null, 1, T0 + 1))
        log.drain()
        val block = log.forms.lookup(stone)!!
        filed(first, paid(first, 7, Party(PlayerInv(bob, 0), T0, first, worn = listOf(9)), swap = Swap(block, 1, id, 2)))

        val whole = undo(0, undid(first, -7)).owing.single().second
        assertEquals(block to -1, whole.formId to whole.qty)
        assertEquals(first to listOf(9), whole.since to whole.kept.worn, "as worn as it was, and with what it held")
        assertEquals(id to 2, whole.answer!!.swap!!.let { it.gaveForm to it.gaveQty })

        val part = undo(0, undid(first, -4)).owing.single().second
        assertEquals(id to -4, part.formId to part.qty)
        assertEquals(null, part.answer!!.swap)
    }

    // The block Bob broke came back and its drop was taken from him: no form is named, the block goes with all of it.
    @Test
    fun `a block gives back everything that was settled for it`() {
        steal(1)
        filed(first, paid(first, 1, Party(PlayerInv(bob, 0), T0), spot), paid(first, 3, Party(PlayerInv(alice, 0), T0), spot))

        val undoing = undo(0, Undid(spot, spot, first + 10))
        assertEquals(setOf(bob to -1, alice to -3), undoing.owing.mapTo(HashSet()) { (player, debt) -> player to debt.qty })
    }

    @Test
    fun `what was taken off the ground is put down where it lay`() {
        val pile = pile()
        steal(5, pile)
        val lay = WorldBlock(world, 3, 64, 3)
        filed(first, paid(first, 5, Party(pile, at = first, source = lay)))

        val undoing = undo(second, undid(first, -5))
        assertTrue(undoing.owing.isEmpty())
        assertEquals(listOf(Triple(lay, id, 5)), undoing.laid.map { Triple(it.at, it.gift.formId, it.gift.qty) })
    }

    // What Bob's break dropped was taken off the ground, the undoing put it down as another pile, and he is rolled back anew:
    // the block goes back again, so that pile goes as well, and not a second time once it did.
    @Test
    fun `a pile put down by an undoing is taken by a rollback made anew`() {
        val fell = pile()
        log.submit(Transfer(Cause.BLOCK_DROP, spot, fell, diamond, null, 5, T0, actor = bob))
        // The form has its number once it is written.
        log.drain()
        val off = { from: Holder, run: Long, n: Int ->
            val party = Party(from, at = run, source = spot)
            log.submit(Transfer(Cause.ROLLBACK, from, Void, diamond, null, n, run + 10, notes = listOf(paid(run, n, party, spot))))
            log.drain()
        }
        val anew = { summed(owedFor(log, Tally().apply { piles += Fell(fell.uuid, spot) })) }
        log.fileRun(RunNote(first, first + 100, alice))
        off(fell, first, 5)
        assertEquals(emptyMap<Taker, Int>(), anew())

        val laid = undo(second, Undid(spot, spot, first + 10)).done().laid.single()
        val again = pile()
        val party = Party(again, second, second, spot, laid.out)
        log.submit(laid.row(again, ItemKey(diamond, null), 5, Order(alice, null, second), listOf(paid(second, -5, party, spot))))
        log.drain()
        assertEquals(mapOf<Taker, Int>(Lying(again.uuid) to 5), anew())

        off(again, third, 5)
        assertEquals(emptyMap<Taker, Int>(), anew())

        // What took it was the undoing of the undoing, and that undone in its turn puts down a third.
        val undone = log.settled(second, spot).single { it.share.qty < 0 }
        log.exchange(Exchange(emptyList(), emptyList(), mapOf(undone to 5), emptyList()))
        val last = pile()
        val put = Party(last, third, third, spot, posting(again, third + 10))
        log.submit(laid.row(last, ItemKey(diamond, null), 5, Order(alice, null, third), listOf(paid(third, -5, put, spot))))
        log.drain()
        assertEquals(mapOf<Taker, Int>(Lying(last.uuid) to 5), anew())
    }

    // `/loot spawn` made five, and the rollback of it took them off the ground: undone they lie there again, undone once more
    // they are asked for where they were put.
    @Test
    fun `what a command made lies there again with the undoing and is taken with the undoing of that`() {
        val made = pile()
        log.submit(Transfer(Cause.CMD_LOOT, Void, made, diamond, null, 5, T0, actor = bob, spot = spot))
        log.drain()
        val birth = posting(made, T0)
        val mark = { of: PostingRef, note: HandNote ->
            log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, note.run + 60, reverts = listOf(of), notes = listOf(note)))
            log.drain()
        }
        filed(first, paid(first, 5, Party(made, at = first, source = spot), place = made))
        mark(birth, HandNote(first, made, back = false, spot, birth))

        val players = Undoing(log, emptyList(), log.handsOf(first), Order(alice, sender = null, second), Spent(), hands = true)
        assertTrue(players.empty, "it went through nobody's hands")
        val undoing = Undoing(log, emptyList(), log.handsOf(first), Order(alice, sender = null, second), Spent()).done()
        assertEquals(listOf(Triple(spot, id, 5)), undoing.laid.map { Triple(it.at, it.gift.formId, it.gift.qty) })
        val note = undoing.unmade.single()
        assertEquals(undoing.marks.single(), note.mark)
        mark(note.mark, note)
        assertTrue(Undoing(log, emptyList(), log.handsOf(first), Order(alice, null), Spent()).laid.isEmpty(), "undone once")

        val again = pile()
        filed(second)
        val put = listOf(paid(second, -5, Party(again, second, second, spot), made))
        log.submit(undoing.laid.single().row(again, ItemKey(diamond, null), 5, Order(alice, null, second), put))
        log.drain()
        val redone = Undoing(log, emptyList(), log.handsOf(second), Order(alice, sender = null, third), Spent())
        assertEquals(mapOf<Taker, Int>(Lying(again.uuid) to 5), summed(redone.owed))
    }

    // Two piles of one command: marked in one transaction, the undoing of this undoing would find but one of them.
    @Test
    fun `each thing a command made is marked in a transaction of its own`() {
        val piles = List(2) { pile() }
        for (made in piles) log.submit(Transfer(Cause.CMD_LOOT, Void, made, diamond, null, 5, T0, actor = bob, spot = spot))
        log.drain()
        filed(first)
        for (made in piles) {
            val birth = posting(made, T0)
            val note = HandNote(first, made, back = false, spot, birth)
            log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, first + 60, reverts = listOf(birth), notes = listOf(note)))
        }
        log.drain()
        val undoing = Undoing(log, emptyList(), log.handsOf(first), Order(alice, sender = null, second), Spent()).done()
        assertEquals(listOf(1 to 1, 1 to 1), undoing.markings.map { (marks, notes) -> marks.size to notes.size })
    }

    // Undone under `include:`, a giving back goes whole or not at all: what else it gave is not asked for.
    @Test
    fun `what a rollback moved is asked for by the items it moved`() {
        val dirt = byteArrayOf(42)
        for ((form, at) in listOf(dirt to T0, diamond to T0 - 1)) log.submit(Transfer(Cause.INVENTORY_LOAD, Void, inBob, form, null, 1, at))
        log.drain()
        val other = log.forms.lookup(dirt)!!
        fun note(slot: Int) = HandNote(first, PlayerInv(bob, slot), back = true, spot, posting(inBob, T0))
        val (one, both, owes) = listOf(note(0), note(1), note(2))
        filed(
            first,
            paid(first, 5, Party(Void), one.hands),
            paid(first, 5, Party(Void), both.hands),
            Settlement(first, other, Share(both.hands, 1), Party(Void)),
        )
        log.owe(bob, Debt(other, 2, alice, T0, answer = Answer(first, other, listOf(Share(owes.hands, 2)))))

        val forms = formsMoved(log, listOf(one, both, owes))
        assertEquals(listOf(setOf(id), setOf(id, other), setOf(other)), listOf(one, both, owes).map(forms::getValue))
    }

    // `/summon item` made five and `/data` added three to them: each has a mark of its own on the one pile.
    @Test
    fun `two commands on one pile are both undone`() {
        val made = pile()
        val births = listOf(5, 3).mapIndexed { i, n ->
            log.submit(Transfer(Cause.CMD_DATA_MERGE, Void, made, diamond, null, n, T0 + i, actor = bob, spot = spot))
            log.drain()
            posting(made, T0 + i)
        }
        for (birth in births) {
            val note = HandNote(first, made, back = false, spot, birth)
            log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, first + 60, reverts = listOf(birth), notes = listOf(note)))
        }
        filed(first, paid(first, 8, Party(made, at = first, source = spot), place = made))

        val undoing = Undoing(log, emptyList(), log.handsOf(first), Order(alice, sender = null, second), Spent())
        assertEquals(listOf(8), undoing.laid.map { it.gift.qty })
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, second + 60, reverts = undoing.marks))
        log.drain()
        assertTrue(log.compensated(births).isEmpty(), "a new rollback asks for both")
    }

    // Far from the chest nobody holds its chunk, and unloaded it would read as gone.
    @Test
    fun `a pile put down again is found where it lies`() {
        steal(5)
        val pile = pile()
        val lay = WorldBlock(world, 160, 64, 160)
        val party = Party(pile, second + 20, second + 20, lay)
        log.fileRun(RunNote(second, second + 100, alice))
        log.submit(Laid(lay, Gift(id, 5)).row(pile, ItemKey(diamond, null), 5, Order(alice, null), listOf(paid(second, -5, party))))
        log.drain()

        val found = undo(0, undid(second, 5)).owed.single().taker as Lying
        assertEquals(pile.uuid to lay, found.entity to found.spot)
    }

    // Alice, killed by Bob, got her five back out of nothing. Undone, they are taken from her; asked a second time, the
    // giving back does not stand any more.
    @Test
    fun `a giving back into a player's hands is undone once`() {
        val pile = pile()
        val died = T0 + 1
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 3), pile, diamond, null, 5, died))
        log.drain()
        val lost = posting(PlayerInv(alice, 3), died)
        val hands = PlayerInv(alice, 1)
        log.fileRun(RunNote(first, first + 100, bob))
        log.submit(Transfer(Cause.ROLLBACK, Void, PlayerInv(alice, 3), diamond, null, 5, first + 10))
        log.submit(
            Transfer(
                Cause.ROLLBACK,
                Void,
                Void,
                diamond,
                null,
                1,
                first + 20,
                reverts = listOf(lost),
                notes = listOf(HandNote(first, hands, back = true, spot, lost), paid(first, 5, Party(Void), hands)),
            ),
        )
        log.drain()

        val note = log.handsOf(first).single()
        assertEquals(Triple(alice, spot, lost), Triple(note.player, note.spot, note.mark))
        val move = undo(second, notes = listOf(note)).done().moves.single()
        assertFalse(move.back)
        assertEquals(mapOf(Carrier(alice) to 5), owedBy(listOf(move)))
        val given = log.compensated(listOf(lost)).getValue(lost)
        assertEquals(listOf(PostingRef(given, 0)), move.marks)

        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, second + 20, reverts = move.marks))
        log.drain()
        assertTrue(undo(third, notes = listOf(note)).moves.isEmpty())
    }

    @Test
    fun `a rollback no record was kept of is said to be one`() {
        steal(5)
        assertTrue(undo(second, undid(first, -5)).unrecorded)
        filed(first)
        assertFalse(undo(second, undid(first, -5)).unrecorded)
        // Nor does one that ran at another time answer for it.
        assertTrue(undo(second, Undid(chest, spot, first + 5_000, id, -5)).unrecorded)
    }

    // Bob gave the five to Charlie and left. Put back into the chest they were taken from, they are looked for at
    // Charlie's; only taken away from Bob, they are not.
    @Test
    fun `an offline thief's debt is followed to who has the loot only where its owner got it back`() {
        steal(5)
        val pile = pile()
        log.submit(Transfer(Cause.DROP_FROM_HAND, inBob, pile, diamond, null, 5, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(charlie, 0), diamond, null, 5, T0 + 2))
        log.drain()
        fun passed(place: Holder): Map<Taker, Int> {
            log.forgive(log.owedBy(bob))
            log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(place, 5)))))
            return summed(trailsOf(log, bob, log.owedBy(bob)).values.single().trail.passed)
        }

        assertEquals(mapOf(Carrier(charlie) to 5), passed(chest))
        assertEquals(mapOf(Carrier(charlie) to 5), passed(PlayerInv(alice, 1)))
        assertEquals(emptyMap<Taker, Int>(), passed(PlayerInv(bob, 1)))
    }

    // Bob joined as the rollback was undone: his debt is forgiven, and the five are on their way out of his chest still.
    @Test
    fun `an undoing waits for what a join is still taking`() {
        steal(5)
        filed(first)
        log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(chest, 5)))))
        log.chases.begin(first)
        log.forgive(log.owedBy(bob))
        val join = Thread {
            Thread.sleep(200)
            filed(first, paid(first, 5, Party(inBob, T0)))
            log.chases.end(first)
        }.apply { start() }
        assertEquals(listOf(bob to -5), undo(second, undid(first, -5)).owing.map { (who, debt) -> who to debt.qty })
        join.join()
    }

    // Undone, the loot is in Bob's chest again, and he takes it out before the undoing is undone.
    @Test
    fun `loot put back into a stash and taken out of it since is asked of who took it`() {
        val taken = stashed()
        undo(second, undid(first, -5), undid(first, 5, stash, taken)).done()
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 5, second + 10))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, his, inBob, diamond, null, 5, second + 500))
        log.drain()

        val owed = undo(third, undid(second, 5)).owed
        assertEquals(mapOf(Carrier(bob) to 5), summed(owed))
        val had = log.holderEntries(his, second + 500, second + 500).single().ref
        assertEquals(listOf(had), owed.flatMap { it.trail.ways }.map { it.got }, "by which he is asked for it once")
    }

    // The owner has emptied the chest already: it gives nothing up, and Bob's own is not to be filled for that.
    @Test
    fun `a stash keeps nothing the chest did not give up for it`() {
        val taken = stashed()
        val back = undid(first, 5, stash, taken)

        val nothing = undo(0, back)
        assertEquals(mapOf(Stored(stash) to 5), summed(nothing.owed))
        assertEquals(listOf(taken), nothing.again, "it stands as taken, for a later undoing")

        val part = undo(0, undid(first, -3), back)
        assertEquals(mapOf(Stored(stash) to 2), summed(part.owed))
        assertTrue(part.owing.isEmpty() && part.again.isEmpty())
    }

    // The undoing put all five back into Bob's chest and took two out again, their owner having kept them.
    @Test
    fun `loot left in a stash once the surplus was taken again is all asked for`() {
        val taken = stashed()
        undo(second, undid(first, -3), undid(first, 5, stash, taken)).done()
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 5, second + 10, reverts = listOf(taken)))
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 2, second + 20))
        log.drain()

        assertEquals(mapOf(Stored(stash) to 3), summed(undo(third, undid(second, 3)).owed))
    }

    // The first five of them are Bob's own, taken out with the loot and put back with it.
    @Test
    fun `one taking is taken again once, whatever else goes back into the stash`() {
        steal(5)
        filed(first, paid(first, 5, Party(stash, first, source = stash)))
        val undoing = undo(0, undid(first, 5, stash), undid(first, 5, stash))
        assertEquals(mapOf(Stored(stash) to 5), summed(undoing.owed))
    }

    // Taken away from Bob, who had it in a chest of his; undone, there is room for three in it.
    @Test
    fun `what did not fit into the stash of who it was taken away from goes to their hands`() {
        steal(5)
        val lost = posting(inBob, T0)
        val hands = PlayerInv(bob, 0)
        log.fileRun(RunNote(first, first + 100, alice))
        val party = Party(hands, T0, first + 9, stash)
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 5, first + 10, notes = listOf(paid(first, 5, party, hands))))
        val note = HandNote(first, hands, back = false, spot, lost)
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, first + 20, reverts = listOf(lost), notes = listOf(note)))
        log.drain()

        val back = undid(first, 3, stash, posting(his, first + 10))
        assertEquals(2, undo(0, back, notes = listOf(note)).moves.sumOf { move -> move.owed.sumOf { it.qty } })
    }

    // Bob's chest had room for three of them only.
    @Test
    fun `what did not fit into the stash goes to the thief`() {
        val taken = stashed()
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 3, second + 10, reverts = listOf(taken)))
        log.drain()
        val undoing = undo(0, undid(first, -5), undid(first, 3, stash, taken))
        assertEquals(listOf(bob to -2), undoing.owing.map { (player, debt) -> player to debt.qty })
        assertTrue(undoing.owed.isEmpty())
    }

    // Bob was offline: his chest was emptied for it when he joined, long after the rollback's end.
    @Test
    fun `a stash emptied on a late join is known by its posting`() {
        val late = first + 50_000
        val taken = stashed(late)
        val undoing = undo(0, undid(first, -5), Undid(stash, spot, late, id, 5, taken))
        assertTrue(undoing.owing.isEmpty() && undoing.owed.isEmpty(), "it is in his chest again")
        assertFalse(undoing.unrecorded)
    }

    @Test
    fun `what is left of something made of the loot goes back as the loot`() {
        steal(7)
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, inBob, stone, null, 1, T0 + 1))
        log.drain()
        filed(first, paid(first, 7, Party(PlayerInv(bob, 0), T0), swap = Swap(log.forms.lookup(stone)!!, 1, id, 2)))

        undo(second, undid(first, -4)).done()
        val rest = undo(0, undid(first, -3)).owing.single().second
        assertEquals(id to -3, rest.formId to rest.qty)
    }

    // Bob made the seven into a block and was never there again: in the end he is owed that block, not what it was made of.
    @Test
    fun `something made of the loot stays that through a debt struck off`() {
        steal(7)
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, inBob, stone, null, 1, T0 + 1))
        log.drain()
        val block = log.forms.lookup(stone)!!
        filed(first, paid(first, 7, Party(PlayerInv(bob, 0), T0), swap = Swap(block, 1, id, 2)))
        undo(second, undid(first, -7)).done()
        undo(third, undid(second, 7)).done(third)

        assertEquals(listOf(block to -1), undo(0, undid(third, -7)).owing.map { (_, debt) -> debt.formId to debt.qty })
    }

    // Rolled back, undone and rolled back again; then undone by a window that ends before the last two.
    @Test
    fun `what a redone rollback took goes back with the undoing of the first`() {
        steal(5)
        filed(first, paid(first, 5, Party(PlayerInv(bob, 0), T0, first + 9)))
        undo(second, undid(first, -5)).done()
        undo(third, undid(second, 5)).done(third)
        assertTrue(debts().isEmpty())

        val undoing = undo(0, undid(first, -5))
        assertEquals(listOf(bob to -5), undoing.owing.map { (player, debt) -> player to debt.qty })
        // Another rollback of the same chest is none of its redoing.
        filed(third + 5_000, paid(third + 5_000, 5, Party(PlayerInv(alice, 0), T0)))
        assertEquals(listOf(bob to -5), undo(0, undid(first, -5)).owing.map { (player, debt) -> player to debt.qty })
    }

    // Never there to get it back or to pay again: in the end it goes back as it was when it was taken, a box with all it held.
    @Test
    fun `a giving back struck off and undone keeps the moment it was taken at`() {
        steal(1)
        filed(first, paid(first, 1, Party(PlayerInv(bob, 0), T0, first + 9)))
        undo(second, undid(first, -1)).done()
        undo(third, undid(second, 1)).done(third)
        assertTrue(debts().isEmpty())

        assertEquals(first + 9, undo(0, undid(third, -1)).owing.single().second.since)
    }

    // A join and an undoing both read the debt; the join settles it first.
    @Test
    fun `a debt settled is not settled again by who read it before`() {
        steal(5)
        log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(chest, 5)))))
        val stale = log.owedBy(bob).single()
        assertTrue(log.claim(stale))
        log.forgive(listOf(stale))
        log.release(listOf(stale))
        assertFalse(log.claim(stale))

        // One that was not settled is for the next join.
        log.owe(bob, Debt(id, 5, alice, T0))
        val open = log.owedBy(bob).single()
        assertTrue(log.claim(open))
        log.release(listOf(open))
        assertTrue(log.claim(open))
    }

    // Given back to Alice, undone, and that undone again, Bob offline all along: her five are one giving back, not two.
    @Test
    fun `a giving back undone and redone is undone once`() {
        val pile = pile()
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 3), pile, diamond, null, 5, T0 + 1))
        log.drain()
        var mark = posting(PlayerInv(alice, 3), T0 + 1)
        val notes = listOf(first to alice, second to bob, third to alice).map { (run, player) ->
            handed(run, player, mark).also { mark = PostingRef(it.txId, 0) }
        }
        log.submit(Transfer(Cause.ROLLBACK, Void, PlayerInv(alice, 3), diamond, null, 5, third + 10))
        log.owe(bob, Debt(id, 5, alice, T0, answer = Answer(first, id, listOf(Share(PlayerInv(alice, 0), 5)))))
        log.submit(
            Transfer(
                Cause.ROLLBACK,
                Void,
                Void,
                diamond,
                null,
                1,
                third + 50,
                notes = listOf(paid(third, 5, Party(PlayerInv(bob, 0), third), PlayerInv(alice, 0))),
            ),
        )
        log.drain()

        // All three in the window, the first two, the first alone: what is undone is the one that stands, the last.
        for (seen in listOf(notes, notes.take(2), notes.take(1), notes.drop(2))) {
            val moves = undo(0, notes = seen).moves
            assertEquals(5, moves.sumOf { move -> move.owed.sumOf { it.qty } }, "${seen.size}")
        }
    }

    // Alice's giving back is undone while she is away: what she is to pay lies where it was already, and part of it is a debt.
    // That undone too, she keeps what she never paid and what lies for it goes; the rest of the pile is hers again, and what
    // she paid and nothing lies for comes out of nothing.
    @Test
    fun `what lies for a debt nobody paid goes with the debt and to nobody`() {
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 3), pile(), diamond, null, 5, T0 + 1))
        log.drain()
        val given = handed(first, alice, posting(PlayerInv(alice, 3), T0 + 1))
        val again = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.ROLLBACK, Void, again, diamond, null, 5, second + 10))
        val hands = PlayerInv(alice, 0)
        val from = Party(hands, T0)
        val put = Party(again, second, second, spot)
        val settled = listOf(1 to from, 3 to from, -2 to put, -3 to put).map { (n, party) -> paid(second, n, party, hands) }
        val took = handed(second, alice, PostingRef(given.txId, 0), back = false, *settled.toTypedArray())
        log.owe(alice, Debt(id, 3, bob, T0, answer = Answer(second, id, listOf(Share(hands, 3)))))

        val moves = undo(third, notes = listOf(took)).moves
        fun of(who: Taker, back: Boolean) =
            moves.filter { it.back == back }.flatMap { move -> move.owed.filter { it.taker == who } }.sumOf { owed -> owed.qty }
        assertEquals(3, of(Carrier(alice), back = true), "let off")
        assertEquals(3 to 2, of(Lying(again.uuid), back = false) to of(Lying(again.uuid), back = true))
        assertEquals(2, of(Vanished(alice), back = true))
        assertEquals(10, moves.sumOf { move -> move.owed.sumOf { it.qty } })
    }

    private fun handed(run: Long, player: UUID, mark: PostingRef, back: Boolean = true, vararg settled: UndoNote): HandNote {
        val note = HandNote(run, PlayerInv(player, 0), back, spot, mark)
        log.fileRun(RunNote(run, run + 100, alice, listOf(run - 10_000)))
        val notes = listOf(note, *settled)
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, run + 20, reverts = listOf(mark), notes = notes))
        log.drain()
        return log.handsOf(run).single()
    }

    // The same `a:rollback` run twice sees the rollback and its undoing, which come to nothing, as they do for the blocks. Rolled
    // back anew, not by undoing the undoing, Alice's five are given back a second time, and that alone is undone.
    @Test
    fun `a giving back and its undoing seen together come to nothing`() {
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 3), pile(), diamond, null, 5, T0 + 1))
        log.drain()
        val lost = posting(PlayerInv(alice, 3), T0 + 1)
        val given = handed(first, alice, lost)
        val undone = handed(second, bob, PostingRef(given.txId, 0))
        val standing = { seen: List<HandNote> -> undo(0, notes = seen).undoes }
        assertEquals(emptyList<Long>(), standing(listOf(given, undone)))
        assertEquals(listOf(second), standing(listOf(undone)))

        val anew = handed(third, alice, lost)
        assertEquals(listOf(third), standing(listOf(given, undone, anew)))
        assertEquals(emptyList<Long>(), standing(listOf(undone, anew)))
        assertEquals(listOf(third), standing(listOf(anew)))
    }

    // He made a better sword of the stolen one, and it is as worn as it was once he gets it back.
    @Test
    fun `how worn it was is kept of what was made of the loot`() {
        val gems = Gems()
        val order = Order(alice, sender = null, first)
        val sword = ItemStack(Items.NETHERITE_SWORD).apply { damageValue = 300 }
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, PlayerInv(bob, 0), gems.tools.codec.encode(sword).form, null, 1, T0))
        log.drain()
        gems.online = carrying(arrayOf(CraftItemStack.asBukkitCopy(sword)))
        val made = log.forms.lookup(gems.tools.codec.encode(sword).form)!!
        val owed = Owed(Carrier(bob), gems.id, 1, Trail(conversions = listOf(Conversion(made, 1, 1)))).at(chest)
        Pursuit(gems.tools, gems.giving, order).fromPlayer(gems.online!!, listOf(owed))
        log.drain()
        val party = log.settled(first, chest).single().party
        assertEquals(listOf(300), party.worn)
        assertTrue(party.at > first)

        // The diamond it was made of has no wear to come back with.
        val slots = arrayOf<BukkitItemStack?>(null)
        gems.giving.toPlayer(carrying(slots), Gift(gems.id, 1, Kept(worn = party.worn)), Made(ItemStack(Items.DIAMOND)), order)
        assertEquals(stackOf(Items.DIAMOND, 1), slots.single())
    }

    // An undoing begun by then would not find it.
    @Test
    fun `what a rollback hands out is on its way until it is on record`() {
        val gems = Gems()
        val left = ArrayDeque<() -> Unit>().also { gems.held = it }
        var over = false
        val order = Order(alice, sender = null, run = 7, errands = Errands { over = true })
        gems.giving.give(bob, Gift(gems.id, 3), order)
        gems.giving.layDown(Laid(WorldBlock(world, 1, 64, 1), Gift(999, 2)), order)
        order.errands.end()
        while (left.isNotEmpty()) {
            assertFalse(over)
            left.removeFirst()()
        }
        assertTrue(over)
        assertEquals(listOf(-3), log.owedBy(bob).map { it.qty })
    }
}
