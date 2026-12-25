package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.HolderType
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.afterPrefix
import io.pfaumc.pfauprotect.storage.rocks.forEachUnder
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB

// A row this build cannot decode is not a row without gaps: it is a row nobody looked at. Counting
// the two together would let a ledger that has become unreadable report a clean sweep.
data class SweepReport(val checked: Int, val unreadable: Int, val gaps: List<String>, val reachedEnd: Boolean)

// Everything the item plane holds against one block position, and the rows of that position nobody
// could decode. A row that did not decode never balanced to anything, so it is counted apart from the
// postings rather than left out of them; `at` is null only where no row of the position decoded at all
// and the position cannot even be named.
data class BlockPostings(val at: WorldBlock?, val entries: List<LedgerEntry>, val unreadable: Int)

data class BlockPostingsPage(val positions: List<BlockPostings>, val reachedEnd: Boolean)

private val META_SWEEP_CURSOR = "sweep_cursor".toByteArray()
private val META_BLOCK_CURSOR = "block_cursor".toByteArray()

private val WORLD_BLOCK_PREFIX = byteArrayOf(HolderType.WORLD_BLOCK.toByte())

/** Where a sweep of the caller's own has got to: kept apart from the stored cursor, which the periodic pass moves on. */
class Walk {
    @Volatile
    internal var at: ByteArray? = null
}

/** The sweeps over the whole ledger, a bounded stretch at a time, each resuming from its own stored cursor or the caller's. */
internal class LedgerChecks(
    private val db: RocksDB,
    private val entriesCf: ColumnFamilyHandle,
    private val metaCf: ColumnFamilyHandle,
    private val gate: BaseGate,
    private val registries: Registries,
    private val transactionEntries: (LedgerEntry) -> List<LedgerEntry>,
) {
    // Every posting that doesn't face the void needs its opposite half; a missing half is a hole in the
    // capture. Each pass resumes from a stored cursor, so the whole ledger is covered at a fixed cost per
    // pass.
    fun sweep(limit: Int, own: Walk? = null): SweepReport = gate.reading({ SweepReport(0, 0, emptyList(), false) }) {
        val gaps = ArrayList<String>()
        var checked = 0
        var unreadable = 0
        var last: ByteArray? = null
        var reachedEnd = true
        var found = false
        fun walk(from: ByteArray?) = db.forEachUnder(entriesCf, ByteArray(0), reverse = false, from = from) { key, value ->
            found = true
            // Unreadable rows spend the budget too: a stretch of them the length of a year would
            // otherwise be walked in a single pass, on the thread that asked for one pass worth.
            if (checked + unreadable >= limit) {
                reachedEnd = false
                return@forEachUnder false
            }
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            if (entry == null) {
                unreadable++
            } else {
                checked++
                gapOf(entry)?.let { gaps += it }
            }
            last = key
            true
        }
        val cursor = cursor(META_SWEEP_CURSOR, own)
        // A trailing zero byte makes the first key after the cursor itself.
        walk(cursor?.let { it.copyOf(it.size + 1) })
        // The walk throws on an error rather than end, so this never wraps round past damage to restart
        // every pass at the first key.
        if (cursor != null && !found) walk(null)
        park(META_SWEEP_CURSOR, own, last.takeUnless { reachedEnd })
        SweepReport(checked, unreadable, gaps, reachedEnd)
    }

    /**
     * The postings standing against block positions, walked under the one holder type that addresses
     * one. The rows of a position are contiguous — the key is the holder type, the world number, the
     * position, and only then the time — so every position comes back whole and is settled once.
     * Each pass picks up where the last one stopped, unloaded chunks and all.
     *
     * The budget is counted in rows but spent at a position boundary: half of a position's postings
     * balance to something the position never held.
     */
    fun blockPostings(limit: Int, own: Walk? = null): BlockPostingsPage = gate.reading({ BlockPostingsPage(emptyList(), false) }) {
        if (limit <= 0) return BlockPostingsPage(emptyList(), false)
        val cursor = cursor(META_BLOCK_CURSOR, own)
        val positions = ArrayList<BlockPostings>()
        val entries = ArrayList<LedgerEntry>()
        var unreadable = 0
        var position: ByteArray? = null
        var rows = 0
        var settled: ByteArray? = null
        var reachedEnd = true
        db.forEachUnder(entriesCf, WORLD_BLOCK_PREFIX, reverse = false, from = cursor) { key, value ->
            val at = key.copyOf(EntryCodec.POSITION_PREFIX_SIZE)
            val done = position
            if (done != null && !done.contentEquals(at)) {
                positions += BlockPostings(entries.firstOrNull()?.holder as? WorldBlock, ArrayList(entries), unreadable)
                entries.clear()
                unreadable = 0
                // Parked past the whole position rather than on its last row: the time follows the
                // position in the key, so a posting written to a position already settled sorts after
                // every row of it this pass read, and a cursor on that row would hand the next pass the
                // position with nothing but its new rows and a total that was never the position's.
                settled = afterPrefix(done)
                if (rows >= limit) {
                    reachedEnd = false
                    return@forEachUnder false
                }
            }
            position = at
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            if (entry == null) unreadable++ else entries += entry
            rows++
            true
        }
        if (reachedEnd && position != null) {
            positions += BlockPostings(entries.firstOrNull()?.holder as? WorldBlock, entries, unreadable)
        }
        park(META_BLOCK_CURSOR, own, settled.takeUnless { reachedEnd })
        BlockPostingsPage(positions, reachedEnd)
    }

    private fun cursor(key: ByteArray, own: Walk?): ByteArray? = if (own != null) own.at else db.get(metaCf, key)

    private fun park(key: ByteArray, own: Walk?, at: ByteArray?) = when {
        own != null -> own.at = at
        at == null -> db.delete(metaCf, key)
        else -> db.put(metaCf, key, at)
    }

    private fun gapOf(entry: LedgerEntry): String? {
        val other = entry.counterparty
        if (!other.addressable) return null
        // A transaction reassembled through the index brings back every posting it holds and not just
        // this pair, so the half that cancels this row is looked for rather than assumed to be second.
        val half = transactionEntries(entry).firstOrNull { it.holder == other && it.qty == -entry.qty }
        val where = "${entry.cause} of ${entry.qty} at ${entry.holder}, transaction ${entry.txId}"
        return when {
            half == null -> "$where: nothing at $other gives back the ${entry.qty}"
            half.itemFormId == entry.itemFormId -> null
            else -> "$where: the halves name different items"
        }
    }
}
