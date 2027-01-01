package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.OneLedger
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.ledgerEntry
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.owe
import io.pfaumc.pfauprotect.world
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.rocksdb.RocksDBException
import java.nio.file.Path
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StorageTest : OneLedger() {
    private val chest = Container(world, 100, 64, -200, 0)
    private val chestUpperSlot = Container(world, 100, 64, -200, 5)
    private val aliceInv = PlayerInv(alice, 9)
    private val farSideOfChunk = Container(world, 104, 64, -200, 0)
    private val cobblestone = byteArrayOf(1, 2, 3)
    private val pickaxe = byteArrayOf(4, 5)
    private val torch = byteArrayOf(6, 7, 8, 9)

    // Above any world, so no posting to it has a key.
    private val unreachable = Container(world, 100, 1_000_000, -200, 0)

    @BeforeEach
    fun seed() {
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 32, T0))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chestUpperSlot, aliceInv, cobblestone, null, 5, T0 + 10))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, pickaxe, 7, 1, T0 + 20))
        log.submit(Transfer(Cause.ITEM_DESPAWN, chest, Void, cobblestone, null, 3, T0 + 30, confidence = Confidence.INFERRED))
        log.drain()
    }

    // A holder prefix covers every slot its owner has, so this is every row of one form alice holds.
    private fun aliceRows(form: ByteArray): List<LedgerEntry> = log.holderEntries(PlayerInv(alice, 0), 0, Long.MAX_VALUE, limit = 1000)
        .filter { it.itemFormId == log.forms.lookup(form) }

    // A stack moved between two slots of one inventory is the commonest movement there is, and both
    // of its ends address the same player.
    @Test
    fun `a move between two slots of one player leaves two rows that cancel`() {
        fun balance() = HashMap<FormKey, Int>().apply {
            for (slots in log.slotBalances(listOf(PlayerInv(alice, 0)), Long.MAX_VALUE).values) {
                for ((form, qty) in slots) merge(form, qty, Int::plus)
            }
        }
        val before = balance()
        assertEquals(mapOf(FormKey(cobblestone) to -27, FormKey(pickaxe) to -1), before)
        log.submit(
            Transfer(Cause.QUICK_MOVE, PlayerInv(alice, 0), PlayerInv(alice, 9), cobblestone, null, 32, T0 + 40),
        )
        log.drain()

        val moved = aliceRows(cobblestone).filter { it.timestamp == T0 + 40 }
        assertEquals(listOf(-32, 32), moved.map { it.qty })
        assertEquals(listOf(PlayerInv(alice, 0), PlayerInv(alice, 9)), moved.map { it.holder })
        assertEquals(listOf(PlayerInv(alice, 9), PlayerInv(alice, 0)), moved.map { it.counterparty })
        assertEquals(1, moved.map { it.txId }.distinct().size)
        assertEquals(before, balance())
        for (half in moved) assertEquals(moved.toSet(), log.transactionEntries(half).toSet(), "from $half")
        assertEquals(emptyList<String>(), log.sweep(100).gaps)
    }

    @Test
    fun `a balance up to a moment leaves out the rows after it`() {
        assertEquals(
            mapOf(aliceInv to mapOf(FormKey(cobblestone) to -27)),
            log.slotBalances(listOf(PlayerInv(alice, 0)), T0 + 10),
        )
    }

    // An item changing in place is one holder losing the old form and taking on the new one, written
    // as two movements through the Void under a single transaction. Both of them land on the same
    // holder at the same instant, so the ordinal is the only thing keeping them from being one row.
    @Test
    fun `an item changed in place keeps a row for each form`() {
        val bench = PlayerInv(alice, 3)
        log.submit(
            listOf(
                Transfer(Cause.ANVIL_COMBINE, bench, Void, pickaxe, 7, 1, T0 + 40, kind = Kind.MUTATE),
                Transfer(Cause.ANVIL_COMBINE, Void, bench, torch, 7, 1, T0 + 40, kind = Kind.MUTATE),
            ),
        )
        log.drain()

        val rows = log.holderEntries(bench, 0, Long.MAX_VALUE).filter { it.kind == Kind.MUTATE }
        assertEquals(2, rows.size)
        assertEquals(listOf(-1, 1), rows.map { it.qty })
        assertEquals(listOf(0, 1), rows.map { it.ordinal })
        assertEquals(listOf(log.forms.lookup(pickaxe), log.forms.lookup(torch)), rows.map { it.itemFormId })
        assertEquals(1, rows.map { it.txId }.distinct().size)
        assertEquals(emptyList<String>(), log.sweep(100).gaps)
    }

    // Past the first pair a posting sits at an ordinal that faces nothing, so a transaction asked
    // from one of its own halves must not come back smaller than it does from the others.
    @Test
    fun `a transaction of four postings reads the same from each of them`() {
        log.submit(
            listOf(
                Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 40, actor = bob),
                Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chestUpperSlot, torch, null, 2, T0 + 40, actor = bob),
            ),
        )
        log.drain()

        val rows = (
            aliceRows(torch) +
                log.holderEntries(PlayerInv(bob, 0), 0, Long.MAX_VALUE) +
                log.holderEntries(chest, 0, Long.MAX_VALUE)
            ).filter { it.timestamp == T0 + 40 }
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.ordinal }.sorted())

        for (posting in rows) {
            assertEquals(rows.toSet(), log.transactionEntries(posting).toSet(), "unreachable from $posting")
        }
        assertEquals(setOf(bob), rows.map { it.actor }.toSet())
        assertEquals(emptyList<String>(), log.sweep(100).gaps)

        val intoVoid = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.counterparty === Void }
        assertEquals(listOf(intoVoid), log.transactionEntries(intoVoid))
    }

    // The ordinal is one byte, and a chunk of a rollback moves more than that in one transaction.
    @Test
    fun `a transaction with more postings than an ordinal counts still writes every row`() {
        val into = (0 until 200).map { Container(world, it, 70, 0, 0) }
        log.submit(into.map { Transfer(Cause.CONTAINER_ADD, aliceInv, it, torch, null, 1, T0 + 50) })
        log.drain()

        assertEquals(200, into.count { log.holderEntries(it, 0, Long.MAX_VALUE).size == 1 })
        assertEquals(emptyList<String>(), log.sweep(10_000).gaps)
    }

    // A resumed sweep seeks per prefix, so an unflushed row under a fresh prefix stays invisible unless the
    // walk asks for total order.
    @Test
    fun `a resumed sweep sees a row written since the pause and never flushed`() {
        val paused = log.sweep(2)
        assertFalse(paused.reachedEnd)

        // Everything above is now on disk and the memtable below is empty.
        reopen()

        val position = WorldBlock(world, 900, 40, 900)
        log.submit(Transfer(Cause.BLOCK_DROP, position, Void, cobblestone, null, 1, T0 + 90, actor = alice))
        log.drain()

        assertEquals(6, sweptInSteps(100), "the rest of the seeded rows plus the one written since the pause")
        assertEquals(1, log.holderEntries(position, 0, Long.MAX_VALUE).size)
    }

    // The periodic pass stopped half way; a check run by hand reads from the first row and leaves its place alone.
    @Test
    fun `a walk of one's own starts at the first row and moves nobody else's`() {
        val whole = sweptInSteps(100)
        val blocks = log.blockPostings(1_000).positions.size
        log.sweep(2)
        log.blockPostings(1)
        assertEquals(whole, log.sweep(1_000, Walk()).checked)
        assertEquals(blocks, log.blockPostings(1_000, Walk()).positions.size)
        val own = Walk()
        assertFalse(log.sweep(3, own).reachedEnd)
        assertEquals(whole - 3, log.sweep(1_000, own).checked)
        assertEquals(whole - 2, sweptInSteps(100), "the stored one goes on from where it stood")
    }

    private fun sweptInSteps(step: Int): Int {
        var seen = 0
        do {
            val pass = log.sweep(step)
            seen += pass.checked
        } while (!pass.reachedEnd)
        return seen
    }

    // Versions 5, 6 and 7 only add families, so an older ledger is opened, given them and stamped anew, with
    // every row it had still there; 6 also indexes the rows it had by chunk and time. Version 8 adds the spot
    // to a value and its entries to the index, but a 7 has the index and no spot rows, so it only gets the stamp.
    // Version 9 adds the actor index, which no older row belongs in, and 10 no family at all.
    @Test
    fun `a version 4 to 9 ledger is widened in place`(@TempDir older: Path) {
        var current = 0L
        reopen { current = storedSchemaOf(dir) }
        val widensFrom = mapOf(
            4L to everyColumnFamily - "compensated" - "confiscations" - "by_chunk" - "by_actor",
            5L to everyColumnFamily - "confiscations" - "by_chunk" - "by_actor",
            6L to everyColumnFamily - "by_chunk" - "by_actor",
            7L to everyColumnFamily - "by_actor",
            8L to everyColumnFamily - "by_actor",
            9L to everyColumnFamily,
        )
        for ((version, earlier) in widensFrom) {
            val base = older.resolve("v$version")
            RocksItemLog(base).use { written ->
                written.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 7, T0))
                written.drain()
            }
            rawEdit(base) { raw, family ->
                for (added in everyColumnFamily - earlier.toSet()) raw.dropColumnFamily(family(added))
            }
            stampSchema(base, version)
            assertEquals(earlier.sorted(), familiesOf(base).sorted(), "version $version as it was left")

            RocksItemLog(base).use { widened ->
                val old = widened.holderEntries(chest, 0, Long.MAX_VALUE).single()
                assertEquals(7, old.qty, "from version $version")
                assertArrayEquals(cobblestone, widened.forms.valueOf(old.itemFormId), "from version $version")
                assertEquals(0, widened.registries.lookupUuid(RegistryNamespace.PLAYER, alice), "from version $version")
                val around = Box(chest.x, chest.x, chest.y, chest.y, chest.z, chest.z)
                val inBox = widened.boxPage(world, around, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries
                assertEquals(listOf(7), inBox.map { it.qty }, "the chunk-time index from version $version")

                widened.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 1))
                widened.drain()
                val rows = widened.holderEntries(chest, 0, Long.MAX_VALUE)
                assertEquals(listOf(7, 1), rows.map { it.qty }, "from version $version")
                assertEquals(listOf(cobblestone, torch).map(::FormKey), rows.map { FormKey(widened.forms.valueOf(it.itemFormId)!!) })
            }
            assertEquals(everyColumnFamily.sorted(), familiesOf(base).sorted(), "from version $version")
            assertEquals(current, storedSchemaOf(base), "from version $version")
        }
    }

    // Given back once, a posting must not be given back again; but a rollback that is itself rolled
    // back owes it anew, and the undo of that owes nothing again.
    @Test
    fun `a posting given back stays given back until the giving back is given back`() {
        val theft = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.qty == -5 }
        assertEquals(emptySet<PostingRef>(), log.compensated(listOf(theft.ref)).keys)

        log.submit(Transfer(Cause.ROLLBACK, Void, chestUpperSlot, cobblestone, null, 5, T0 + 100, reverts = listOf(theft.ref)))
        log.drain()
        val givenBack = log.holderEntries(chest, T0 + 100, T0 + 100).single()
        assertEquals(
            mapOf(theft.ref to givenBack.ref.txId),
            log.compensated(listOf(theft.ref)),
            "named by the transaction that gave it back",
        )

        log.submit(Transfer(Cause.ROLLBACK, chestUpperSlot, Void, cobblestone, null, 5, T0 + 200, reverts = listOf(givenBack.ref)))
        log.drain()
        assertEquals(emptySet<PostingRef>(), log.compensated(listOf(theft.ref)).keys)
        assertEquals(setOf(givenBack.ref), log.compensated(listOf(givenBack.ref)).keys)

        val undone = log.holderEntries(chest, T0 + 200, T0 + 200).single()
        log.submit(Transfer(Cause.ROLLBACK, Void, chestUpperSlot, cobblestone, null, 5, T0 + 300, reverts = listOf(undone.ref)))
        log.drain()
        assertEquals(setOf(theft.ref), log.compensated(listOf(theft.ref)).keys)
    }

    // A rollback over many positions gives them all back in one transaction, and undoing it at any one
    // of them undoes the whole of it.
    @Test
    fun `a posting is owed again when any posting of the transaction that gave it back is given back`() {
        val theft = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.qty == -5 }
        val deposit = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.itemFormId == log.forms.lookup(pickaxe) }
        log.submit(
            listOf(
                Transfer(Cause.ROLLBACK, chest, Void, pickaxe, 7, 1, T0 + 100, reverts = listOf(deposit.ref)),
                Transfer(Cause.ROLLBACK, Void, chestUpperSlot, cobblestone, null, 5, T0 + 100, reverts = listOf(theft.ref)),
            ),
        )
        log.drain()
        val givenBack = log.holderEntries(chest, T0 + 100, T0 + 100).single { it.qty == 5 }
        assertEquals(1, givenBack.ordinal)
        assertEquals(setOf(theft.ref, deposit.ref), log.compensated(listOf(theft.ref, deposit.ref)).keys)

        log.submit(Transfer(Cause.ROLLBACK, chestUpperSlot, Void, cobblestone, null, 5, T0 + 200, reverts = listOf(givenBack.ref)))
        log.drain()
        assertEquals(emptySet<PostingRef>(), log.compensated(listOf(theft.ref, deposit.ref)).keys)
    }

    // Past the depth the chain is followed to, the posting counts as given back whatever the parity
    // below would say: the other answer gives the items back once more, out of nothing.
    @Test
    fun `a posting under a chain of undos deeper than is followed counts as given back`() {
        val theft = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.qty == -5 }
        var last = theft.ref
        for (i in 1..MAX_UNDO_DEPTH + 2) {
            val into = i % 2 == 1
            log.submit(
                Transfer(
                    Cause.ROLLBACK,
                    if (into) Void else chestUpperSlot,
                    if (into) chestUpperSlot else Void,
                    cobblestone,
                    null,
                    5,
                    T0 + 100L * i,
                    reverts = listOf(last),
                ),
            )
            log.drain()
            last = log.holderEntries(chest, T0 + 100L * i, T0 + 100L * i).single().ref
        }
        assertEquals(setOf(theft.ref), log.compensated(listOf(theft.ref)).keys, "an even number of undos, read as given back")
    }

    @Test
    fun `items owed to a rollback are kept per player until forgiven`() {
        log.owe(alice, 7, 5, bob)
        log.owe(alice, 8, 1, null)
        log.owe(bob, 7, 2, null)

        val owed = log.owedBy(alice)
        assertEquals(listOf(7L to 5, 8L to 1), owed.map { it.formId to it.qty })
        assertEquals(listOf(bob, null), owed.map { it.actor })
        log.forgive(owed.take(1))
        assertEquals(listOf(8L), log.owedBy(alice).map { it.formId })
        assertEquals(listOf(2), log.owedBy(bob).map { it.qty })

        // A player who is offline when the rollback runs pays at a join that can come after a restart.
        reopen()
        assertEquals(listOf(8L to 1), log.owedBy(alice).map { it.formId to it.qty })
        assertEquals(listOf(2), log.owedBy(bob).map { it.qty })
    }

    // A totem owed to a player who was offline goes back into the hand it was spent from: the slot trails the
    // value after `since`, which is written as zero to keep its place.
    @Test
    fun `a debt keeps the slots it goes back to`() {
        log.owe(alice, Debt(7, -1, bob, kept = Kept(listOf(40))))
        log.owe(alice, Debt(8, -1, null, T0, Kept(listOf(3, 4))))
        log.owe(alice, 9, 2, null)

        assertEquals(listOf(listOf(40), listOf(3, 4), emptyList()), log.owedBy(alice).map { it.debt.kept.slots })
        assertEquals(listOf(0L, T0, 0L), log.owedBy(alice).map { it.since })
    }

    // By its form alone a worn tool would come back as good as new, out of a debt and out of what a rollback settled.
    @Test
    fun `a debt and a settlement keep how worn an item was`() {
        log.owe(alice, Debt(7, -2, bob, T0, Kept(listOf(40), listOf(0, 12))))
        val answer = Answer(T0 + 9, 7, listOf(Share(chest, -1)))
        log.owe(alice, Debt(7, -1, bob, T0, Kept(worn = listOf(300)), answer))
        val party = Party(PlayerInv(alice, 0), T0, T0 + 1, worn = listOf(5, 6, 0))
        val pile = Party(PlayerInv(bob, 0), T0, source = chest.copy(slot = 0), worn = listOf(9))
        val notes = listOf(party, pile).map { Settlement(T0, 7, Share(chest, it.worn.size), it) }
        log.submit(Transfer(Cause.ROLLBACK, chest, Void, byteArrayOf(1), null, 1, T0, notes = notes))
        reopen()

        val (bare, answering) = log.owedBy(alice).map { it.debt }
        assertEquals(listOf(listOf(40), listOf(0, 12)), listOf(bare.kept.slots, bare.kept.worn))
        assertNull(bare.answer)
        assertEquals(listOf(listOf(300), listOf(7L)), listOf(answering.kept.worn, listOf(answering.answer!!.formId)))
        val (first, second) = log.settled(T0, chest).sortedBy { -it.share.qty }
        assertEquals(listOf(5, 6, 0), first.party.worn)
        assertNull(first.party.source ?: first.party.ref)
        assertEquals(listOf(9), second.party.worn)
        assertEquals(chest.copy(slot = 0), second.party.source)
        assertNotNull(second.party.ref)
        // The first of them went back: the rest are as they were.
        log.exchange(Exchange(undone = mapOf(first to 1)))
        log.drain()
        assertEquals(listOf(6, 0), log.settled(T0, chest).first { it.share.qty == 2 }.party.worn)
    }

    // A drain gives up at once on a writer that was refused, though it is about to try again.
    private fun untilRetried(refused: () -> Boolean = { true }) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!refused() || log.backlog > 0 || log.failing) {
            check(System.nanoTime() < deadline) { "the writer did not write again what was refused" }
            Thread.sleep(5)
        }
    }

    // Whoever it is of may join before the disk has room again, and is asked for it all the same.
    @Test
    fun `a debt the disk refused is on record until it is written`() {
        log.beforeWrite = { throw RocksDBException("No space left on device") }
        log.owe(alice, Debt(7, 5, bob, T0))
        log.owe(bob, Debt(8, 2, bob, T0))
        val refused = log.owedBy(alice).single()
        assertTrue(log.stands(refused))
        assertEquals(listOf(7L to 5, 8L to 2), log.allOwed().map { it.formId to it.qty })
        log.forgive(listOf(refused))
        assertTrue(log.owedBy(alice).isEmpty())

        log.beforeWrite = {}
        log.submit(dropTransfer(T0))
        untilRetried()
        assertEquals(listOf(8L to 2), log.allOwed().map { it.formId to it.qty })
        reopen()
        assertEquals(listOf(8L to 2), log.allOwed().map { it.formId to it.qty })
    }

    // Read the moment it is owed, it is paid with its own write on the way to the disk, and is not to come back by that.
    @Test
    fun `a debt settled while it was being written stays settled`() {
        log.beforeWrite = {
            log.beforeWrite = {}
            log.forgive(log.owedBy(alice))
        }
        log.owe(alice, Debt(7, 5, bob, T0))
        assertTrue(log.owedBy(alice).isEmpty())
        reopen()
        assertTrue(log.owedBy(alice).isEmpty())
    }

    @Test
    fun `an exchange that fails leaves every debt as it was`() {
        log.owe(alice, Debt(7, 5, bob, T0))
        val owed = log.owedBy(alice)
        val unfiled = Settlement(T0, 7, Share(PlayerInv(bob, 0), 1), Party(PlayerInv(bob, 0), T0))
        assertThrows(IllegalStateException::class.java) {
            log.exchange(Exchange(forgiven = owed, owed = listOf(bob to Debt(8, 2, bob, T0)), undone = mapOf(unfiled to 1)))
        }
        assertTrue(log.stands(owed.single()))
        assertEquals(listOf(7L), log.allOwed().map { it.formId })
    }

    // What a debt answers for trails the slots, and one written before there was any reads as one without.
    @Test
    fun `a debt keeps what it answers for`() {
        val swap = Swap(5, 1, 7, 2, T0)
        val shares = listOf(Share(chest, 3, PostingRef(12, 1)), Share(PlayerInv(bob, 2), -2))
        log.owe(alice, Debt(7, 5, bob, T0, answer = Answer(T0 + 9, 6, shares, swap)))
        log.owe(alice, 8, 1, null, since = T0)
        reopen()

        val (kept, plain) = log.owedBy(alice).map { it.debt }
        val answer = kept.answer!!
        assertEquals(listOf(T0 + 9, 6L), listOf(answer.run, answer.formId))
        assertEquals(listOf(chest to 3, PlayerInv(bob, 2) to -2), answer.shares.map { it.place to it.qty })
        assertEquals(listOf(PostingRef(12, 1), null), answer.shares.map { it.got })
        assertEquals(
            listOf<Number>(5L, 1, 7L, 2, T0),
            answer.swap!!.let { listOf(it.tookForm, it.tookQty, it.gaveForm, it.gaveQty, it.since) },
        )
        assertNull(plain.answer)
    }

    // A rollback's records go with its rows: gone sooner, the rows could still be undone and nobody would get anything back.
    @Test
    fun `a purge leaves what a rollback settled for as long as any of its rows`() {
        val form = byteArrayOf(1)
        fun run(start: Long, end: Long) {
            log.fileRun(RunNote(start, end, bob))
            val settled = Settlement(start, 7, Share(chest, 5), Party(PlayerInv(alice, 0), start - 1))
            log.submit(Transfer(Cause.ROLLBACK, Void, chest, form, null, 5, start, notes = listOf(settled)))
        }
        run(T0, T0 + 100)
        run(T0 + 1_000, T0 + 3_000)
        // The server stopped under this one.
        run(T0 + 5_000, 0)
        log.drain()

        log.purgeBefore(T0 + 2_000, dryRun = true)
        assertEquals(3, log.runs().size)
        log.purgeBefore(T0 + 2_000, dryRun = false)
        assertEquals(listOf(T0 + 1_000, T0 + 5_000), log.runs().map { it.start })
        assertTrue(log.settled(T0, chest).isEmpty())
        assertEquals(listOf(5), log.settled(T0 + 1_000, chest).map { it.share.qty })
        assertEquals(listOf(T0 + 5_000), log.runsAt(T0 + 9_000).map { it.start })
    }

    // A mob led home files its row late, so a rollback is put down as over a second after its last chunk.
    @Test
    fun `a rollback over before the next began is not at work under it`() {
        log.fileRun(RunNote(T0, T0 + 300, bob))
        log.fileRun(RunNote(T0 + 400, T0 + 2_000, bob))
        assertEquals(listOf(T0), log.runsAt(T0 + 399).map { it.start })
        assertEquals(listOf(T0 + 400), log.runsAt(T0 + 400).map { it.start })
        assertEquals(listOf(T0 + 399, T0 + 3_000), log.runs().map { it.last })
        // One taken for lost that went on.
        log.fileRun(RunNote(T0, T0 + 700, bob))
        assertEquals(listOf(T0 + 400, T0), log.runsAt(T0 + 500).map { it.start })
    }

    // Bob joined long after the rollback, and what he had stashed was taken out of his chest then: its row outlives the run.
    @Test
    fun `a purge leaves what a late join settled for as long as the row it came out by`() {
        val form = byteArrayOf(1)
        val stash = Container(world, 5, 64, 5, 0)
        log.fileRun(RunNote(T0, T0 + 100, bob))
        fun late(at: Long) = log.submit(
            Transfer(
                Cause.ROLLBACK,
                stash,
                Void,
                form,
                null,
                1,
                at,
                notes = listOf(Settlement(T0, 7, Share(chest, 1), Party(PlayerInv(bob, 0), T0 - 1, source = stash))),
            ),
        )
        late(T0 + 5_000)
        late(T0 + 9_000)
        log.drain()
        assertEquals(2, log.settledOnce().outOf(setOf(stash)).size)

        log.purgeBefore(T0 + 7_000, dryRun = false)
        assertEquals(1, log.settledOnce().outOf(setOf(stash)).size)
        log.purgeBefore(T0 + 10_000, dryRun = false)
        assertTrue(log.settledOnce().outOf(setOf(stash)).isEmpty())
    }

    // A search goes over the slots of every cart around, and one with a long story leaves the less for the rest.
    @Test
    fun `holders read for one search share its steps`() {
        val carts = List(2) { EntitySlot(UUID.randomUUID(), 1) }
        for (cart in carts) {
            repeat(3) { log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), cart, byteArrayOf(7), null, 1, T0 + it)) }
        }
        log.drain()
        val steps = Steps(5)
        val pages = carts.map { log.holderPage(it, 0, Long.MAX_VALUE, shared = steps) }
        assertEquals(listOf(3 to true, 2 to false), pages.map { it.entries.size to it.complete })
        assertEquals(listOf(false, true), pages.map { it.walkedOut })
        // One with a longer story than that takes its own share, and the next is read still.
        val parted = Steps(5)
        assertEquals(listOf(2, 2), carts.map { log.holderPage(it, 0, Long.MAX_VALUE, shared = Steps(2, of = parted)).entries.size })
    }

    // Whoever read it before it was paid has it on their list still, for a while: then it is out of mind too.
    @Test
    fun `a debt paid long ago is not kept in mind`() {
        var now = 0L
        val struck = StruckOff { now }
        val (first, second, third) = List(3) { OwedItem(bob, ByteArray(24) { _ -> it.toByte() }, Debt(7, 3, alice)) }
        struck.add(listOf(first, second))
        now += 3_600_000_000_000L
        struck.add(listOf(third))
        assertEquals(emptyList<Long>(), struck.forget { true })
        now++
        assertEquals(listOf(first.number), struck.forget { it[23] != second.key[23] }, "the disk has the second still")
        assertEquals(listOf(false, true, true), listOf(first, second, third).map { it in struck })
    }

    // The disk is full while Bob joins and pays: struck off, his debt is not asked for again, and a new one is not lost.
    @Test
    fun `a debt the disk refused is written once it can be`() {
        log.owe(bob, Debt(7, 3, alice))
        val paid = log.owedBy(bob)
        val full = AtomicBoolean(true)
        log.beforeWrite = { if (full.get()) throw RocksDBException("No space left on device") }
        assertTrue(paid.all(log::claim))
        log.forgive(paid)
        log.release(paid)
        assertTrue(log.owedBy(bob).isEmpty())
        assertFalse(log.stands(paid.single()))
        log.owe(alice, Debt(8, 2, bob))
        // What the end of a rollback is not written for, it still takes back.
        log.fileRun(RunNote(T0, T0 + 100, bob))
        assertTrue(log.runs().isEmpty())

        full.set(false)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (log.runs().isEmpty()) {
            check(System.nanoTime() < deadline) { "what was refused was not written again" }
            Thread.sleep(5)
        }
        reopen()
        assertTrue(log.owedBy(bob).isEmpty())
        assertEquals(listOf(2), log.owedBy(alice).map { it.qty })
        assertEquals(listOf(T0 + 100), log.runs().map { it.end })
    }

    // A box changed in the pass that first sees it: its rows are still with the writer when the question comes.
    @Test
    fun `what was submitted before the question is on record already`() {
        val box = Nested(UUID.randomUUID(), 0)
        repeat(2_000) { log.submit(Transfer(Cause.ITEM_VANISHED, chest, Void, byteArrayOf(1), null, 1, T0)) }
        log.submit(Transfer(Cause.ITEM_VANISHED, Void, box, byteArrayOf(1), null, 1, T0))
        assertTrue(log.everFiled(box, Long.MAX_VALUE))
        assertFalse(log.everFiled(Nested(UUID.randomUUID(), 0), Long.MAX_VALUE))
    }

    // A rollback goes ahead on what a region read hands it, so a row the read could not decode has to
    // be counted where the rollback can see it.
    @Test
    fun `a region read counts the rows it could not decode`() {
        // Spoiled in place: the index entry that leads to it stays.
        val spoiled = log.holderEntries(chest, T0 + 30, T0 + 30).single()
        val key = EntryCodec.key(spoiled.holder, spoiled.timestamp, spoiled.txId, spoiled.ordinal, log.registries)
        reopen { rawPut(dir, "entries", key, byteArrayOf(0x07)) }

        val page = inSquare()
        assertEquals(1, page.unreadable)
        assertEquals(3, page.entries.size)
    }

    // The square the chest and the rows around it stand in, at every height.
    private val square = Box(96, 112, -64, 320, -208, -192)

    private fun inSquare(from: Long = 0, to: Long = Long.MAX_VALUE, wanted: Int = 100, box: Box = square, at: UUID = world) =
        log.boxPage(at, box, from, to, wanted, Steps(10_000)) { true }

    // A refusal that has already widened the database is not a refusal: the build that wrote it can
    // no longer open it either, so one failed start of a newer jar would leave the ledger readable by
    // nothing at all.
    @Test
    fun `a database refused for its schema is left as it was found`(@TempDir older: Path) {
        val earlier = everyColumnFamily - "block_payloads"
        stampSchema(older, 2L, earlier)

        val refused = assertThrows(IllegalArgumentException::class.java) { RocksItemLog(older) }

        assertTrue(refused.message.orEmpty().contains("schema"), "the refusal has to name the reason: $refused")
        assertEquals(earlier.sorted(), familiesOf(older).sorted())
        assertEquals(2L, storedSchemaOf(older))
    }

    private val everyColumnFamily = listOf(
        "default", "entries", "item_forms", "registry", "meta", "nested_owners", "tx", "placed_forms",
        "block_payloads", "compensated", "confiscations", "by_chunk", "by_actor",
    )

    // Fails when the families change: bump the schema version, don't just edit the list.
    @Test
    fun `a fresh ledger is stamped with the version that matches its families`() {
        reopen {
            assertEquals(10L, storedSchemaOf(dir))
            assertEquals(everyColumnFamily.sorted(), familiesOf(dir).sorted())
        }
    }

    private val aliceHex = "000000000000400080000000000000a1"
    private val bobHex = "000000000000400080000000000000b0"
    private val worldHex = "00000000000040008000000000000001"

    // Every expected row below is written out by hand: a reopen reads with the same code that wrote,
    // so it cannot notice a layout change made to both sides.
    @Test
    fun `registry rows and their counters keep their stored layout`() {
        log.registries.id(RegistryNamespace.PLAYER, bob)
        log.registries.idForKey(RegistryNamespace.BLOCK_STATE, "minecraft:air")
        log.registries.batched {
            for (i in 0L until 128L) log.registries.id(RegistryNamespace.PLAYER, UUID(0, i))
        }
        var registry = emptyMap<String, String>()
        var meta = emptyMap<String, String>()
        reopen {
            registry = rawRowsOf(dir, "registry")
            meta = rawRowsOf(dir, "meta")
        }

        assertEquals("00", registry["06$aliceHex"])
        assertEquals("01", registry["06$bobHex"])
        assertEquals("8101", registry["06" + "0000000000000000000000000000007f"], "id 129 as a varint")
        assertEquals("00", registry["05$worldHex"])
        assertEquals("00", registry["07" + "minecraft:air".toByteArray().hex()])
        assertEquals(130 + 1 + 1, registry.size)

        assertEquals("0000000000000082", meta["reg:6".toByteArray().hex()])
        assertEquals("0000000000000001", meta["reg:5".toByteArray().hex()])
        assertEquals("0000000000000001", meta["reg:7".toByteArray().hex()])
    }

    @Test
    fun `interned forms and payloads keep their stored layout`() {
        assertEquals(0L, log.payloads.idOf(byteArrayOf(0x0A, 0x0B)))
        assertEquals(1L, log.payloads.idOf(byteArrayOf(0x0C)))
        log.payloads.sync()
        val stored = HashMap<String, Map<String, String>>()
        reopen { for (family in listOf("item_forms", "block_payloads", "meta")) stored[family] = rawRowsOf(dir, family) }

        assertEquals(mapOf("0000000000000000" to "010203", "0000000000000001" to "0405"), stored["item_forms"])
        assertEquals(mapOf("0000000000000000" to "0a0b", "0000000000000001" to "0c"), stored["block_payloads"])
        assertEquals("0000000000000002", stored.getValue("meta")["item_form_id".toByteArray().hex()])
        assertEquals("0000000000000002", stored.getValue("meta")["block_payload_id".toByteArray().hex()])
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), log.payload(0), "read by its number after a reopen")
        assertEquals(2L, log.payloads.idOf(byteArrayOf(0x0D)), "numbered on from the stored counter")
    }

    // Each world's writer mints in turn and syncs before its own batch, the other's numbers among what it writes: a
    // counter filed behind any of them would hand the number out again after a restart.
    @Test
    fun `payloads minted by several writers are all read back and never renumbered after a restart`() {
        val minted = ConcurrentHashMap<Long, Byte>()
        val writers = (0 until 4).map { w ->
            CompletableFuture.runAsync {
                for (i in 0 until 25) {
                    val value = (w * 25 + i).toByte()
                    minted[log.payloads.idOf(byteArrayOf(value))] = value
                    if (i % 3 == w % 3) log.payloads.sync()
                }
                log.payloads.sync()
            }
        }
        writers.forEach { it.join() }
        assertEquals(100, minted.size)

        reopen {}

        for ((id, value) in minted) assertArrayEquals(byteArrayOf(value), log.payload(id), "payload $id")
        assertEquals(100L, log.payloads.idOf(byteArrayOf(1, 2)))
    }

    @Test
    fun `postings given back, debts and notes on a position keep their stored layout`() {
        val theft = log.holderEntries(chest, 0, Long.MAX_VALUE).single { it.qty == -5 }
        assertEquals(PostingRef(1, 0), theft.ref)
        log.submit(Transfer(Cause.ROLLBACK, Void, chestUpperSlot, cobblestone, null, 5, T0 + 100, reverts = listOf(theft.ref)))
        log.owe(alice, 300, 5, bob)
        log.owe(alice, 7, 1, null)
        log.owe(alice, 7, 1, null, since = 1000)
        log.setFormAt(WorldBlock(world, 100, 64, -200), pickaxe)
        log.setOwnerAt(world, 100, 64, -200, bob)
        log.drain()
        val stored = HashMap<String, Map<String, String>>()
        reopen {
            for (family in listOf("compensated", "confiscations", "placed_forms", "nested_owners")) {
                stored[family] = rawRowsOf(dir, family)
            }
        }

        // The posting's transaction and ordinal, then the transaction that gave it back.
        assertEquals(mapOf("0000000000000001" + "00" to "0000000000000004"), stored["compensated"])

        // The player, then a sequence that keeps a player's debts in the order they were made.
        val debts = stored.getValue("confiscations")
        assertEquals(3, debts.size)
        for (key in debts.keys) {
            assertEquals(48, key.length, key)
            assertTrue(key.startsWith(aliceHex), key)
        }
        val (first, second) = debts.keys.map { it.substring(aliceHex.length).toULong(16) }
        assertEquals(first + 1u, second, "the sequence is a big-endian long")
        // When the window opened trails the value, so a debt kept without it still reads.
        assertEquals(listOf("ac0205" + "01" + bobHex, "0701" + "00", "0701" + "00" + "e807"), debts.values.toList())
        assertEquals(listOf(0L, 0L, 1000L), log.owedBy(alice).map { it.since })

        val position = worldHex + "9555555555" + "2d488040"
        assertEquals(mapOf(position to "0405"), stored["placed_forms"])
        assertEquals(mapOf(position to bobHex), stored["nested_owners"])
    }

    // A transaction of more than one movement is reassembled through its tx row: the count, then each
    // posting's entry key behind its length.
    @Test
    fun `a transaction's index row and the transaction counter keep their stored layout`() {
        val txIdKey = "tx_id".toByteArray().hex()
        var entriesBefore = emptySet<String>()
        var nextBefore = 0L
        reopen {
            entriesBefore = rawRowsOf(dir, "entries").keys
            nextBefore = rawRowsOf(dir, "meta").getValue(txIdKey).toLong(16)
        }
        log.submit(
            listOf(
                Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 50),
                Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 3), chestUpperSlot, torch, null, 2, T0 + 50),
            ),
        )
        log.drain()
        val stored = HashMap<String, Map<String, String>>()
        reopen { for (family in listOf("entries", "tx", "meta")) stored[family] = rawRowsOf(dir, family) }

        val postings = stored.getValue("entries").keys - entriesBefore
        assertEquals(4, postings.size)
        val (txKey, packed) = stored.getValue("tx").entries.single()
        assertEquals("%016x".format(nextBefore), txKey, "the id the counter stood at")
        // The marker, four postings, the earliest time; then each one's holder and how long after that it was.
        val moment = longBytes(T0 + 50).hex()
        assertEquals("0004" + moment, packed.take(20))
        val holders = ArrayList<String>()
        var at = 20
        while (at < packed.length) {
            val length = packed.substring(at, at + 2).toInt(16)
            holders += packed.substring(at + 2, at + 2 + 2 * length)
            assertEquals("00", packed.substring(at + 2 + 2 * length, at + 4 + 2 * length))
            at += 4 + 2 * length
        }
        val whole = holders.mapIndexed { ordinal, holder -> holder + moment + txKey + byteHex(ordinal) }
        assertEquals(postings.sorted(), whole.sorted())
        assertEquals("%016x".format(nextBefore + 1), stored.getValue("meta")[txIdKey], "the next id to hand out")
    }

    // A batch the disk refused named a form for the first time. Its form row went down with it, and a retry
    // that still held the number interned would write postings naming a form no row stands behind.
    @Test
    fun `a batch the disk refused is written whole once it can be, the forms it named first among it`() {
        val shovel = byteArrayOf(10, 11)
        val refusals = AtomicInteger(1)
        log.beforeWrite = { if (refusals.getAndDecrement() > 0) throw RocksDBException("No space left on device") }
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, shovel, null, 1, T0 + 40))
        untilRetried { refusals.get() < 0 }

        reopen()
        assertEquals(listOf(-1), aliceRows(shovel).map { it.qty })
        assertEquals(emptyList<String>(), log.sweep(100).gaps)
    }

    // A region thread sets a note and reads it back within one event, long before the writer has put
    // it in the database; a read in between has to see it, and a clear the same.
    @Test
    fun `a note is read back at once and written by the writer`() {
        val world = UUID.randomUUID()
        val here = WorldBlock(world, 1, 2, 3)
        val there = WorldBlock(world, 4, 5, 6)
        log.setFormAt(there, pickaxe)
        log.drain()

        log.setFormAt(here, pickaxe)
        assertArrayEquals(pickaxe, log.formAt(here))
        // One still a note, the other written, and both gone the moment they are taken.
        assertEquals(setOf(here, there), log.takeFormsAt(listOf(here, there)).keys)
        assertEquals(emptySet<WorldBlock>(), log.takeFormsAt(listOf(here, there)).keys)
        log.setFormAt(here, pickaxe)

        log.drain()
        assertArrayEquals(pickaxe, log.formAt(here))
        assertNull(log.formAt(there))
    }

    // What stands at a place and what was written off there, oldest first, by the writer's own order.
    private fun formsOf(at: WorldBlock) = log.formAt(at)?.toList() to
        log.holderEntries(at, 0, Long.MAX_VALUE).sortedBy { it.txId }.map { log.form(it.itemFormId)!!.toList() to it.qty }

    private fun writeOff(at: WorldBlock) = log.writeOff(listOf(at, at.copy(y = 200))) { where, form ->
        Transfer(Cause.BLK_COMMAND, where, Void, form, null, 1, T0 + 50)
    }

    // The writer waits in the middle of a batch for as long as [body] runs, so all of it is still on its way.
    private fun whileWriting(body: () -> Unit) {
        val (writing, go) = CountDownLatch(1) to CountDownLatch(1)
        log.beforeWrite = {
            writing.countDown()
            go.await()
        }
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 40))
        writing.await()
        try {
            body()
        } finally {
            log.beforeWrite = {}
            go.countDown()
        }
    }

    // The writer is the one to tell whose the form is, and until then it is there to be broken with the block.
    @Test
    fun `a form that may stay is there until the writer has told`() {
        val at = WorldBlock(world, 1, 2, 3)
        log.setFormAt(at, pickaxe)
        whileWriting {
            log.writeOff(listOf(at), some = true) { _, _ -> null }
            assertArrayEquals(pickaxe, log.formAt(at))
        }
        log.drain()
        assertArrayEquals(pickaxe, log.formAt(at))

        // Broken before the writer got to it, it went with the drop, and is not written off beside that.
        whileWriting {
            log.writeOff(listOf(at), some = true) { where, form -> Transfer(Cause.BLK_PLUGIN, where, Void, form, null, 1, T0 + 50) }
            assertEquals(1, log.takeFormsAt(listOf(at)).size)
        }
        log.drain()
        assertEquals(null to emptyList<Any>(), formsOf(at))

        // Nor with another block there since.
        log.setFormAt(at, pickaxe)
        log.drain()
        whileWriting {
            log.writeOff(listOf(at), some = true) { where, form -> Transfer(Cause.BLK_PLUGIN, where, Void, form, null, 1, T0 + 50) }
            assertEquals(1, log.takeFormsAt(listOf(at)).size)
            for (form in listOf(pickaxe, cobblestone)) log.setFormAt(at, form)
        }
        log.drain()
        assertEquals(cobblestone.toList() to emptyList<Any>(), formsOf(at))

        // One broken before all that says nothing of the one the plugin took.
        whileWriting {
            log.clearFormAt(at)
            log.setFormAt(at, pickaxe)
            log.writeOff(listOf(at), some = true) { where, form -> Transfer(Cause.BLK_PLUGIN, where, Void, form, null, 1, T0 + 60) }
            log.setFormAt(at, cobblestone)
        }
        log.drain()
        assertEquals(cobblestone.toList() to listOf(pickaxe.toList() to -1), formsOf(at))
    }

    // A command takes a block away, a player puts the very same one down, and only then the writer gets to either.
    @Test
    fun `a block put down after a write-off keeps its own form`() {
        val at = WorldBlock(world, 1, 2, 3)
        log.setFormAt(at, pickaxe)
        log.drain()
        whileWriting {
            writeOff(at)
            assertNull(log.formAt(at))
            log.setFormAt(at, pickaxe)
            assertArrayEquals(pickaxe, log.formAt(at))
        }
        log.drain()
        val once = pickaxe.toList() to listOf(pickaxe.toList() to -1)
        assertEquals(once, formsOf(at))
        reopen()
        assertEquals(once, formsOf(at))

        whileWriting {
            writeOff(at)
            log.setFormAt(at, cobblestone)
            writeOff(at)
        }
        log.drain()
        assertEquals(null to listOf(pickaxe, pickaxe, cobblestone).map { it.toList() to -1 }, formsOf(at))
    }

    // Thrown on, it would be tried again ahead of every batch, and nothing would be written any more.
    @Test
    fun `a form no row can be made of is lost alone`() {
        val (bad, good) = WorldBlock(world, 1, 2, 3) to WorldBlock(world, 1, 2, 4)
        for (at in listOf(bad, good)) log.setFormAt(at, pickaxe)
        log.writeOff(listOf(bad, good)) { where, form ->
            check(where != bad) { "damaged" }
            Transfer(Cause.BLK_COMMAND, where, Void, form, null, 1, T0 + 50)
        }
        log.drain()
        assertEquals(null to emptyList<Any>(), formsOf(bad))
        assertEquals(null to listOf(pickaxe.toList() to -1), formsOf(good))
        log.writeOff(listOf(good)) { _, _ -> error("damaged") }
        log.submit(dropTransfer(T0 + 60))
        log.drain()
        assertFalse(log.failing)
    }

    // The row and the clearing go down together: once each on a disk that refused them at first, both when the server stops
    // with them still queued, neither when the disk never takes them.
    @Test
    fun `a write-off is written whole or not at all`() {
        val at = WorldBlock(world, 1, 2, 3)
        val written = null to listOf(pickaxe.toList() to -1)
        fun placed() {
            log.setFormAt(at, pickaxe)
            log.drain()
        }
        val refusals = AtomicInteger(1)
        placed()
        log.beforeWrite = { if (refusals.getAndDecrement() > 0) throw RocksDBException("No space left on device") }
        writeOff(at)
        untilRetried { refusals.get() < 0 }
        assertEquals(written, formsOf(at))

        placed()
        log.beforeWrite = { throw RocksDBException("No space left on device") }
        writeOff(at)
        reopen()
        assertEquals(pickaxe.toList() to written.second, formsOf(at))

        whileWriting { writeOff(at) }
        reopen()
        assertEquals(null to written.second + written.second, formsOf(at))
    }

    // A shulker loses its mark when it is broken, so the name has to outlive the box standing there,
    // restarts included.
    @Test
    fun `the name of a placed container outlives the session`() {
        val owner = UUID.randomUUID()
        assertNoteOutlivesSession(
            owner,
            get = { log.ownerAt(it.world, it.x, it.y, it.z) },
            set = { log.setOwnerAt(it.world, it.x, it.y, it.z, owner) },
            clear = { log.clearOwnerAt(it.world, it.x, it.y, it.z) },
        )
    }

    @Test
    fun `a damaged owner note costs only its own box`() {
        log.setOwnerAt(world, 1, 64, 1, alice)
        log.setOwnerAt(world, 2, 64, 2, bob)
        log.drain()
        reopen {
            val damaged = rawRowsOf(dir, "nested_owners").entries.single { it.value == alice.toString().replace("-", "") }.key
            rawPut(dir, "nested_owners", HexFormat.of().parseHex(damaged), ByteArray(3))
            rawPut(dir, "nested_owners", ByteArray(5), ByteArray(16))
        }
        assertNull(log.ownerAt(world, 1, 64, 1))
        assertEquals(bob, log.ownerAt(world, 2, 64, 2))
    }

    // A block answers with the bare item whatever was put down, so the position has to give back the
    // form it took over rather than one built from the block, restarts included.
    @Test
    fun `the form a position took over outlives the session`() {
        assertNoteOutlivesSession(
            pickaxe.toList(),
            get = { log.formAt(it)?.toList() },
            set = { log.setFormAt(it, pickaxe) },
            clear = { log.clearFormAt(it) },
        )
    }

    private fun <T : Any> assertNoteOutlivesSession(
        value: T,
        get: (WorldBlock) -> T?,
        set: (WorldBlock) -> Unit,
        clear: (WorldBlock) -> Unit,
    ) {
        val here = WorldBlock(UUID.randomUUID(), 1, 2, 3)
        assertNull(get(here))
        set(here)
        assertEquals(value, get(here))
        assertNull(get(here.copy(z = 4)))
        assertNull(get(here.copy(world = UUID.randomUUID())))

        reopen()
        assertEquals(value, get(here))

        clear(here)
        assertNull(get(here))
    }

    // An explosion asks about a few thousand positions in one event and clears them together.
    @Test
    fun `a set of written positions answers only those holding a form and clears only those named`() {
        val here = WorldBlock(world, 1, 2, 3)
        val next = WorldBlock(world, 2, 2, 3)
        val bare = WorldBlock(world, 3, 2, 3)
        val also = WorldBlock(world, 4, 2, 3)
        val elsewhere = WorldBlock(UUID.randomUUID(), 1, 2, 3)
        log.setFormAt(here, pickaxe)
        log.setFormAt(next, torch)
        log.setFormAt(also, cobblestone)
        log.drain()

        val forms = log.takeFormsAt(listOf(here, bare, also, elsewhere))

        assertEquals(setOf(here, also), forms.keys)
        assertArrayEquals(pickaxe, forms[here])
        assertArrayEquals(cobblestone, forms[also])
        assertEquals(emptyMap<WorldBlock, ByteArray>(), log.takeFormsAt(emptyList()))

        assertNull(log.formAt(here))
        assertNull(log.formAt(also))
        assertArrayEquals(torch, log.formAt(next))
        assertEquals(setOf(next), log.takeFormsAt(listOf(here, next, bare, also)).keys)
    }

    // Read straight after being set, so the answers come from the notes not yet written.
    @Test
    fun `the form of a position and the name of its container are kept apart`() {
        val world = UUID.randomUUID()
        val owner = UUID.randomUUID()
        log.setOwnerAt(world, 1, 2, 3, owner)
        assertNull(log.formAt(WorldBlock(world, 1, 2, 3)))

        log.setFormAt(WorldBlock(world, 1, 2, 3), pickaxe)
        assertEquals(owner, log.ownerAt(world, 1, 2, 3))

        log.clearFormAt(WorldBlock(world, 1, 2, 3))
        assertEquals(owner, log.ownerAt(world, 1, 2, 3))
        assertNull(log.formAt(WorldBlock(world, 1, 2, 3)))
    }

    @Test
    fun `holder entries respect the time window and the limit`() {
        assertEquals(listOf(T0 + 10), log.holderEntries(aliceInv, T0 + 10, T0 + 10).map { it.timestamp })
        assertEquals(listOf(T0 + 10, T0 + 20), log.holderEntries(aliceInv, T0 + 10, Long.MAX_VALUE).map { it.timestamp })
        assertEquals(listOf(T0), log.holderEntries(aliceInv, 0, Long.MAX_VALUE, limit = 1).map { it.timestamp }, "the oldest first")
        assertEquals(-1, log.holderPage(aliceInv, 0, Long.MAX_VALUE, reverse = true, limit = 1).entries.single().qty)
        assertTrue(log.holderEntries(PlayerInv(UUID.randomUUID(), 0), 0, Long.MAX_VALUE).isEmpty())
    }

    // Not the size of the list: a range ending exactly on the limit is complete, and rows the time window
    // dropped are not room to spare.
    @Test
    fun `a page says whether it ran out of rows or out of room`() {
        assertTrue(log.holderPage(aliceInv, 0, Long.MAX_VALUE, limit = 3).complete)
        assertFalse(log.holderPage(aliceInv, 0, Long.MAX_VALUE, limit = 2).complete)

        val window = log.holderPage(aliceInv, 0, T0, limit = 1)
        assertEquals(1, window.entries.size)
        assertTrue(window.complete)

        assertFalse(inSquare(wanted = 2).complete)
        assertTrue(inSquare(wanted = 4).complete)
        assertTrue(inSquare(at = UUID.randomUUID()).complete)
    }

    // Unknown version, or torn after the header.
    @Test
    fun `rows this build cannot read are counted apart from the ones it checked`() {
        val unreadable = listOf(
            byteArrayOf(0x07),
            byteArrayOf(EntryCodec.header(Kind.TRANSFER, Confidence.FACT).toByte()),
        )
        val readable = log.sweep(1000).checked
        val orphan = EntryCodec.key(chest, T0 + 40, 99L, 0, log.registries)
        for (value in unreadable) {
            reopen { rawPut(dir, "entries", orphan, value) }

            val report = log.sweep(1000)
            assertEquals(readable, report.checked)
            assertEquals(1, report.unreadable)
            assertTrue(report.reachedEnd)
        }
    }

    @Test
    fun `a region scan answers with every block holder in the box and nothing else`() {
        val position = WorldBlock(world, 101, 65, -200)
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, Container(world, 200, 64, -200, 0), cobblestone, null, 7, T0 + 15))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, farSideOfChunk, cobblestone, null, 2, T0 + 50))
        log.submit(Transfer(Cause.BLOCK_PLACE, aliceInv, position, cobblestone, null, 1, T0 + 70))
        log.drain()

        // Newest first, both holder kinds in one order: the index is by time, whatever the holder.
        val inBox = inSquare().entries
        assertEquals(listOf(1, 2, -3, 1, -5, 32), inBox.map { it.qty })
        assertEquals(listOf(T0 + 70, T0 + 50, T0 + 30, T0 + 20, T0 + 10, T0), inBox.map { it.timestamp })
        assertEquals(chestUpperSlot, inBox[4].holder)
        assertEquals(farSideOfChunk, inBox[1].holder)
        assertEquals(position, inBox[0].holder)

        val window = inSquare(T0 + 10, T0 + 30).entries
        assertEquals(listOf(T0 + 30, T0 + 20, T0 + 10), window.map { it.timestamp })
        assertTrue(inSquare(T0 + 80).entries.isEmpty())
        assertTrue(inSquare(box = Box(5000, 5016, -64, 320, 5000, 5016)).entries.isEmpty())
        assertTrue(inSquare(at = UUID.randomUUID()).entries.isEmpty())
    }

    // Under a prefix extractor a scan must be bounded at both ends, seek backwards only to a key inside the
    // prefix, and ask for total order wherever the prefix is shorter than the extractor.
    @Test
    fun `every scan still answers with the ledger under a prefix extractor`() {
        val position = WorldBlock(world, 100, 70, -200)
        for (i in 0 until 20) {
            log.submit(Transfer(Cause.BLOCK_PLACE, aliceInv, position, cobblestone, null, 1, T0 + 100 + i))
        }
        log.drain()

        // Nothing has asked for a flush, so every one of these rows is still in the memtable.
        assertEveryScanAnswers(position)

        reopen()
        val sstFiles = dir.toFile().listFiles().orEmpty().count { it.name.endsWith(".sst") }
        assertTrue(sstFiles > 0, "nothing was flushed, so the table's own prefix filter never had a turn")
        assertEveryScanAnswers(position)
    }

    private fun assertEveryScanAnswers(position: WorldBlock) {
        // A position: its prefix is exactly the width the extractor is sized for, which is the case
        // where seeking to the key just past the prefix asks the filter about the wrong prefix.
        assertEquals(20, log.holderEntries(position, 0, Long.MAX_VALUE, limit = 1000).size)
        val newestFirst = log.holderPage(position, 0, Long.MAX_VALUE, reverse = true, limit = 1000).entries
        assertEquals(20, newestFirst.size)
        assertEquals(T0 + 119, newestFirst.first().timestamp)
        assertEquals(
            listOf(T0 + 119, T0 + 118),
            inSquare(wanted = 2).entries.map { it.timestamp },
        )

        // A player: its prefix is shorter than the extractor, so its rows are spread over many
        // extractor prefixes and no single one of them can stand for the lot.
        val fromAlice = log.holderEntries(aliceInv, 0, Long.MAX_VALUE, limit = 1000)
        assertEquals(3 + 20, fromAlice.size, "the seeded rows plus the placements")
        assertEquals(fromAlice.reversed(), log.holderPage(aliceInv, 0, Long.MAX_VALUE, reverse = true, limit = 1000).entries)
        assertEquals(
            mapOf(aliceInv to mapOf(FormKey(cobblestone) to -32 + 5 - 20, FormKey(pickaxe) to -1)),
            log.slotBalances(listOf(aliceInv), Long.MAX_VALUE),
        )

        // The whole ledger, walked from the start and then again a few rows at a time from a cursor.
        // Counted against the prefixes rather than against another walk, or a walk that stopped early
        // would agree with itself: these three prefixes hold every row the log has been given.
        val everyRow = fromAlice.size + newestFirst.size +
            log.holderEntries(chest, 0, Long.MAX_VALUE, limit = 1000).size
        val whole = log.sweep(1000)
        assertTrue(whole.reachedEnd)
        assertEquals(everyRow, whole.checked, "the walk of the whole ledger did not see every row")
        assertEquals(emptyList<String>(), whole.gaps)
        assertEquals(whole.checked, sweptInSteps(3), "a resumed walk lost rows the one from the start could see")
    }

    @Test
    fun `a reopened log keeps entries forms and counters`() {
        val before = log.holderEntries(chest, 0, Long.MAX_VALUE)
        reopen()

        assertEquals(before, log.holderEntries(chest, 0, Long.MAX_VALUE))
        assertArrayEquals(cobblestone, log.form(before[0].itemFormId))

        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 8, T0 + 40))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 50))
        log.drain()
        val after = log.holderEntries(chest, 0, Long.MAX_VALUE)
        assertEquals(before.size + 2, after.size)
        assertEquals(after.size, after.map { it.txId }.distinct().size)
        assertEquals(before[0].itemFormId, after[after.size - 2].itemFormId)

        val freshForm = after.last().itemFormId
        assertTrue(before.none { it.itemFormId == freshForm }, "a form first seen after the reopen took an old id")
        assertArrayEquals(torch, log.form(freshForm))
        assertArrayEquals(pickaxe, log.form(before[2].itemFormId))
        assertNull(log.form(9999))
    }

    // A row the capture cannot encode must cost only itself, not stop the writer.
    @Test
    fun `a movement that cannot be written costs only itself`() {
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 40))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, unreachable, torch, null, 2, T0 + 41))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 3, T0 + 42))
        log.drain()

        val landed = log.holderEntries(chest, 0, Long.MAX_VALUE, limit = 1000)
            .filter { it.itemFormId == log.forms.lookup(torch) }
        assertEquals(listOf(1, 3), landed.map { it.qty })

        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 5, T0 + 43))
        log.drain()
        assertEquals(
            listOf(1, 3, 5),
            log.holderEntries(chest, 0, Long.MAX_VALUE, limit = 1000)
                .filter { it.itemFormId == log.forms.lookup(torch) }.map { it.qty },
        )
        assertEquals(emptyList<String>(), log.sweep(1000).gaps)
    }

    // Of the seeded rows, the two movements before the cutoff are four postings: alice's slot 9 gave 32
    // and took back 5, slot 0 of the chest took 32 and slot 5 gave 5. A damaged copy and a second form
    // moved through the same slots must each keep an opening of their own, or the purge would merge
    // items that are not interchangeable.
    @Test
    fun `a purge leaves each holder its balance at the cutoff`() {
        val cutoff = T0 + 15
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, 3, 2, T0 + 11))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 4, T0 + 12))
        log.drain()
        fun rows() = listOf(chest, aliceInv).flatMap { log.holderEntries(it, 0, Long.MAX_VALUE, limit = 1000) }
        fun balance() = rows().groupBy { Triple(it.holder, it.itemFormId, it.damage) }.mapValues { (_, rows) -> rows.sumOf { it.qty } }
        val before = balance()

        assertEquals(8 to 7, log.purgeBefore(cutoff, dryRun = true))
        assertEquals(before, balance())
        assertEquals(8 to 7, log.purgeBefore(cutoff, dryRun = false))

        assertEquals(before, balance())
        // The chunk-time index follows: an entry for every posting of a position left, none for one purged.
        val inBox = log.boxPage(
            world,
            Box(chest.x, chest.x, chest.y, chest.y, chest.z, chest.z),
            0,
            Long.MAX_VALUE,
            1000,
            Steps(10_000),
        ) { true }
        assertEquals(log.holderEntries(chest, 0, Long.MAX_VALUE, limit = 1000).map { it.ref }.toSet(), inBox.entries.map { it.ref }.toSet())
        var positional = 0
        log.forEachEntry { if (it.holder.block != null) positional++ }
        reopen { assertEquals(positional, rawRowsOf(dir, "by_chunk").size) }
        val left = rows()
        assertTrue(left.none { it.timestamp < cutoff }, "$left")
        val openings = left.filter { it.cause == Cause.PURGE_OPENING }
        assertEquals(
            setOf(
                listOf(aliceInv, cobblestone.toList(), null, -27),
                listOf(chest, cobblestone.toList(), null, 32),
                listOf(chestUpperSlot, cobblestone.toList(), null, -5),
                listOf(aliceInv, cobblestone.toList(), 3, -2),
                listOf(chest, cobblestone.toList(), 3, 2),
                listOf(aliceInv, torch.toList(), null, -4),
                listOf(chest, torch.toList(), null, 4),
            ),
            openings.map { listOf(it.holder, log.form(it.itemFormId)?.toList(), it.damage, it.qty) }.toSet(),
        )
        assertEquals(7, openings.size)
        assertTrue(openings.all { it.counterparty == Void && it.timestamp == cutoff }, "$openings")
    }

    // The row naming a transaction's postings names their holders, players and places among them: it goes with the
    // first posting purged, also when the one numbered zero is the newer and stays.
    @Test
    fun `a purge forgets the index of a transaction it takes any posting of`() {
        log.submit(
            listOf(
                Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 1, T0 + 1_000),
                Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 40),
            ),
        )
        log.drain()
        reopen { assertEquals(1, rawRowsOf(dir, "tx").size) }

        log.purgeBefore(T0 + 500, dryRun = false)

        assertEquals(1, log.holderEntries(chest, T0 + 501, Long.MAX_VALUE).size)
        reopen { assertEquals(emptyMap<String, String>(), rawRowsOf(dir, "tx")) }
    }

    private val dropAt = WorldBlock(world, 500, 70, 500)
    private val aroundDrop = Box(499, 501, 69, 71, 499, 501)
    private val aroundChest = Box(chest.x, chest.x, chest.y, chest.y, chest.z, chest.z)

    private fun spotRows(): List<Pair<String, String>> =
        rawRowsOf(dir, "by_chunk").entries.filter { it.key.length == 58 && it.key.substring(50, 52) == "f0" }.map { it.key to it.value }

    private fun dropTransfer(ts: Long) = Transfer(
        Cause.DROP_FROM_HAND, aliceInv, ItemEntityRef(UUID.randomUUID()), torch, null, 2, ts, actor = alice, spot = dropAt,
    )

    @Test
    fun `a spot entry keeps its stored layout`() {
        log.submit(dropTransfer(T0 + 40))
        log.drain()
        reopen {
            val (index, holder) = spotRows().single()
            // The world's number, the chunk, then the tail the posting's key ends with.
            val posting = rawRowsOf(dir, "entries").keys.single { it.endsWith(index.substring(16, 50)) && it.startsWith("00") }
            assertEquals(posting.dropLast(34), holder)
        }
    }

    private fun byteHex(value: Int) = byteArrayOf(value.toByte()).hex()

    // As schema 9 left them: the row of a transaction and the entry of a spot with the whole keys of their postings.
    private fun rewriteAsSchema9() {
        val postings = rawRowsOf(dir, "entries").keys
        val bytes = HexFormat.of()
        for (txKey in rawRowsOf(dir, "tx").keys) {
            val own = postings.filter { it.substring(it.length - 18, it.length - 2) == txKey }.sortedBy { it.takeLast(2) }
            val packed = byteHex(own.size) + own.joinToString("") { byteHex(it.length / 2) + it }
            rawPut(dir, "tx", bytes.parseHex(txKey), bytes.parseHex(packed))
        }
        for ((index, holder) in spotRows()) {
            val whole = holder + index.substring(16, 50)
            assertTrue(whole in postings, "$whole is no posting")
            rawPut(dir, "by_chunk", bytes.parseHex(index), bytes.parseHex(whole))
        }
        stampSchema(dir, 9)
    }

    // Rows are never rewritten, so a base from before schema 10 holds both layouts from then on: whoever reads one has
    // to read the other to the same answer, and a purge has to take either.
    @Test
    fun `rows of schema 9 read as they did beside the new ones`() {
        fun four(ts: Long) = listOf(
            Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, ts, actor = bob),
            Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chestUpperSlot, torch, null, 2, ts + 3, actor = bob),
        )
        fun transactionAt(ts: Long) = log.holderEntries(aliceInv, ts, ts).single().let(log::transactionEntries)
        fun drops() = log.boxPage(world, aroundDrop, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries
        log.submit(four(T0 + 40))
        log.submit(dropTransfer(T0 + 50))
        log.drain()
        val before = transactionAt(T0 + 40)
        assertEquals(4, before.size)
        val dropped = drops()
        val start = log.journalStart()
        assertEquals(T0 + 40, start)
        val stored = HashMap<String, Map<String, String>>()
        reopen {
            rewriteAsSchema9()
            for (family in listOf("tx", "by_chunk")) stored[family] = rawRowsOf(dir, family)
        }

        assertEquals(before, transactionAt(T0 + 40))
        assertNull(log.transactionEntries(before.first(), 3))
        assertEquals(before, log.transactionEntries(before.last(), 4))
        assertEquals(dropped, drops())
        assertEquals(start, log.journalStart())

        log.submit(four(T0 + 1_040))
        log.submit(dropTransfer(T0 + 1_050))
        log.drain()
        assertEquals(before, transactionAt(T0 + 40))
        assertEquals(4, transactionAt(T0 + 1_040).size)
        assertEquals(listOf(T0 + 1_050, T0 + 50), drops().map { it.timestamp })
        assertEquals(emptyList<String>(), log.sweep(1_000).gaps)
        reopen {
            assertEquals(10L, storedSchemaOf(dir))
            for ((family, rows) in stored) assertEquals(rows, rawRowsOf(dir, family).filterKeys { it in rows }, family)
        }

        log.purgeBefore(T0 + 500, dryRun = false)
        assertEquals(listOf(T0 + 1_050), drops().map { it.timestamp })
        assertEquals(4, transactionAt(T0 + 1_040).size)
        reopen {
            assertEquals(1, rawRowsOf(dir, "tx").size)
            assertEquals(1, spotRows().size)
        }
    }

    // A holder's walk starts at its window: twenty newer rows past the window's end must not use up a budget of five
    // steps before the one row inside it is reached, read either way.
    @Test
    fun `a holder read starts at its window and spends no steps outside it`() {
        // A chest of its own: the fixture's chest already has rows in this window.
        val chest = Container(world, 900, 64, 900, 0)
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, torch, null, 1, T0 + 10))
        repeat(20) { log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 1, T0 + 100 + it)) }
        repeat(20) { log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 1, T0 - 100 - it)) }
        log.drain()

        for (reverse in listOf(true, false)) {
            val page = log.holderPage(chest, T0, T0 + 50, reverse = reverse, limit = 10, steps = 5)
            assertEquals(listOf(1), page.entries.map { it.qty }, "reverse $reverse")
            assertTrue(page.complete, "reverse $reverse")
        }
        // Out of steps it stops where a longer page would too, out of room it does not.
        assertTrue(log.holderPage(chest, T0 + 50, T0 + 200, limit = 10, steps = 5).walkedOut)
        assertFalse(log.holderPage(chest, T0 + 50, T0 + 200, limit = 5, steps = 10).walkedOut)
    }

    // A throw out of a chest touches none of the thrower's slots, so only the actor index leads from them to it:
    // once per movement, on the chest's side.
    @Test
    fun `a throw out of a chest is found by its actor`() {
        log.submit(
            Transfer(Cause.CONTAINER_THROW, chest, ItemEntityRef(UUID.randomUUID()), torch, null, 3, T0 + 40, actor = alice, spot = dropAt),
        )
        log.submit(dropTransfer(T0 + 50))
        log.drain()

        assertEquals(listOf(chest to -3), log.actorPage(alice, 0..Long.MAX_VALUE, 10).entries.map { it.holder to it.qty })
        assertTrue(log.actorPage(alice, T0 + 41..Long.MAX_VALUE, 10).entries.isEmpty())
        assertTrue(log.actorPage(bob, 0..Long.MAX_VALUE, 10).entries.isEmpty())

        // An older build's purge knows not every index entry: one left without its row is no row that does not read.
        reopen { empty("entries") }
        assertEquals(0 to 0, log.actorPage(alice, 0..Long.MAX_VALUE, 10).let { it.entries.size to it.unreadable })
    }

    @Test
    fun `a purge takes the actor's index entry with the posting`() {
        log.submit(
            Transfer(Cause.CONTAINER_THROW, chest, ItemEntityRef(UUID.randomUUID()), torch, null, 3, T0 + 40, actor = alice, spot = dropAt),
        )
        log.drain()
        log.purgeBefore(T0 + 100, dryRun = false)
        assertTrue(log.actorPage(alice, 0..Long.MAX_VALUE, 10).entries.isEmpty())
        reopen { assertEquals(emptyMap<String, String>(), rawRowsOf(dir, "by_actor")) }
    }

    // Zcode holds y in -32768..32767; a drop from above that is still booked, without a spot.
    @Test
    fun `a drop from a y the position code cannot hold is kept without its spot`() {
        log.submit(
            Transfer(
                Cause.DROP_FROM_HAND, aliceInv,
                ItemEntityRef(UUID.randomUUID()),
                torch, null, 2, T0 + 40, actor = alice, spot = WorldBlock(world, 500, 40_000, 500),
            ),
        )
        log.drain()
        val kept = log.holderEntries(aliceInv, T0 + 40, T0 + 40).single()
        assertEquals(-2, kept.qty)
        assertNull(kept.spot)
    }

    // What a command drops or puts on an entity comes out of the void, so no other half can be found in its place. A pile
    // a rollback laid is told by the row of what it gave back.
    @Test
    fun `what a command made without a place of its own is found around its spot`() {
        val pile = ItemEntityRef(UUID.randomUUID())
        val frame = EntitySlot(UUID.randomUUID(), 0)
        log.submit(Transfer(Cause.CMD_LOOT, Void, pile, torch, null, 2, T0 + 40, actor = alice, spot = dropAt))
        log.submit(Transfer(Cause.CMD_DATA_MERGE, frame, Void, torch, null, 1, T0 + 41, actor = alice, spot = dropAt))
        log.submit(Transfer(Cause.ROLLBACK, Void, ItemEntityRef(UUID.randomUUID()), torch, null, 3, T0 + 42, spot = dropAt))
        log.drain()

        val found = log.boxPage(world, aroundDrop, 0, Long.MAX_VALUE, 10, Steps(100)) { true }.entries
        assertEquals(setOf(pile to 2, frame to -1), found.map { it.holder to it.qty }.toSet())

        log.purgeBefore(T0 + 100, dryRun = false)
        reopen { assertTrue(spotRows().isEmpty()) }
    }

    // The drop has no positional holder: the spot finds the player's posting, and only that one, so a radius
    // does not see the movement twice. A purge takes the index entry with the posting.
    @Test
    fun `a drop with a spot is found around the spot and its index entry goes with a purge`() {
        log.submit(dropTransfer(T0 + 40))
        log.drain()

        val found = log.boxPage(world, aroundDrop, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries
        assertEquals(listOf(aliceInv to -2), found.map { it.holder to it.qty })
        assertEquals(dropAt, found.single().spot)
        assertTrue(log.boxPage(world, aroundChest, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries.none { it.spot != null })
        reopen { assertEquals(1, spotRows().size) }

        log.purgeBefore(T0 + 100, dryRun = false)
        assertTrue(log.boxPage(world, aroundDrop, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries.isEmpty())
        reopen { assertEquals(emptyList<Pair<String, String>>(), spotRows()) }
    }

    private fun empty(name: String) = rawEdit(dir) { raw, family ->
        val keys = ArrayList<ByteArray>()
        raw.newIterator(family(name)).use {
            it.seekToFirst()
            while (it.isValid) {
                keys += it.key()
                it.next()
            }
        }
        keys.forEach { raw.delete(family(name), it) }
    }

    // A base stamped older than 7 has no chunk-time index; opening it indexes every posting, spot ones included,
    // so a lost index is rebuilt from the values.
    @Test
    fun `the spot entries are rebuilt from the values when the schema is older`() {
        log.submit(dropTransfer(T0 + 40))
        log.drain()
        reopen {
            empty("by_chunk")
            stampSchema(dir, 6)
        }
        assertEquals(listOf(-2), log.boxPage(world, aroundDrop, 0, Long.MAX_VALUE, 10, Steps(1000)) { true }.entries.map { it.qty })
    }

    @Test
    fun `a half with no partner and halves naming different items are both gaps`() {
        val lonely = ledgerEntry(chest, aliceInv).copy(timestamp = T0 + 40, txId = 98L, itemFormId = 1L)
        val given = ledgerEntry(chest, aliceInv).copy(timestamp = T0 + 50, txId = 99L, itemFormId = 1L)
        val taken = ledgerEntry(aliceInv, chest).copy(timestamp = T0 + 50, txId = 99L, itemFormId = 2L, qty = -1)
        val rows = listOf(lonely to 0, given to 0, taken to 1).map { (entry, ordinal) ->
            EntryCodec.key(entry.holder, entry.timestamp, entry.txId, ordinal, log.registries) to
                EntryCodec.value(entry, log.registries)
        }
        reopen { for ((key, value) in rows) rawPut(dir, "entries", key, value) }

        val gaps = log.sweep(1000).gaps
        assertEquals(3, gaps.size, "$gaps")
        assertEquals(1, gaps.count { "transaction 98" in it && "gives back" in it }, "$gaps")
        assertEquals(2, gaps.count { "transaction 99" in it && "different items" in it }, "$gaps")
    }

    @Test
    fun `a purge keeps a posting whose form it cannot read`() {
        val formless = ledgerEntry(chest, Void).copy(timestamp = T0 + 5, txId = 99L, itemFormId = 9999L)
        val key = EntryCodec.key(chest, formless.timestamp, formless.txId, 0, log.registries)
        val value = EntryCodec.value(formless, log.registries)
        reopen { rawPut(dir, "entries", key, value) }

        log.purgeBefore(T0 + 15, dryRun = false)

        assertEquals(listOf(T0 + 5), log.holderEntries(chest, 0, Long.MAX_VALUE).filter { it.itemFormId == 9999L }.map { it.timestamp })
    }

    // A form first named by a transaction that is then dropped was rolled back out of the batch with it,
    // so a later movement of the same item has to intern it anew rather than reuse a number with no row.
    @Test
    fun `a form first named by a dropped transaction is written when it comes again`() {
        val fresh = byteArrayOf(42, 43)
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, unreachable, fresh, null, 1, T0 + 40))
        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, fresh, null, 1, T0 + 41))
        log.drain()
        reopen()

        val landed = log.holderEntries(chest, T0 + 41, T0 + 41).single()
        assertArrayEquals(fresh, log.form(landed.itemFormId))
    }

    @Test
    fun `a submit after close is refused rather than taken and never written`() {
        log.drain()
        log.close()

        log.submit(Transfer(Cause.CONTAINER_ADD, aliceInv, chest, cobblestone, null, 1, T0 + 50))
        assertEquals(0, log.backlog)
    }
}
