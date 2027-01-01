package io.pfaumc.pfauprotect.storage.rocks

import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ReadOptions
import org.rocksdb.RocksDB
import java.nio.ByteBuffer

// Longer than the longest tail a key can carry after any prefix this class scans, so a prefix padded
// with this many 0xFF bytes sorts after every key under it while still sharing its prefix.
private const val KEY_TAIL_PAD = 32

// The smallest key that sorts after everything under `prefix`. A prefix of nothing but 0xFF bytes has
// none, and an item key cannot produce one: it opens with a holder type, which is never 0xFF.
internal fun afterPrefix(prefix: ByteArray): ByteArray {
    val last = prefix.indexOfLast { it != 0xFF.toByte() }
    require(last >= 0) { "a prefix of nothing but 0xFF bytes has no key after it" }
    return prefix.copyOf(last + 1).also { it[last]++ }
}

// Padded rather than the key after the prefix: a backward seek lands on the last key at or before its
// target, and the key after the prefix may itself be a key, one that already belongs to the next prefix.
internal fun lastUnder(prefix: ByteArray): ByteArray = prefix.copyOf(prefix.size + KEY_TAIL_PAD)
    .also { it.fill(0xFF.toByte(), prefix.size) }

// Where a walk of keys that run on from [prefix] into their time starts at [ts]: walking back, past every key of
// that very time, whatever its tail.
internal fun seekKey(prefix: ByteArray, ts: Long, reverse: Boolean): ByteArray {
    val at = ByteBuffer.allocate(prefix.size + Long.SIZE_BYTES).put(prefix).putLong(ts).array()
    return if (reverse) lastUnder(at) else at
}

internal fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && java.util.Arrays.equals(this, 0, prefix.size, prefix, 0, prefix.size)

// In a family with a prefix extractor RocksDB defines a prefix-mode walk only inside the extractor prefix
// it was seeked into, and says the same of a seek key and its bounds; a walk here may span many extractor
// prefixes, start from the first key or run backwards, and total order with no bounds is defined for all
// of it. `action` returns false to stop.
internal inline fun RocksDB.forEachUnder(
    cf: ColumnFamilyHandle,
    prefix: ByteArray,
    reverse: Boolean,
    from: ByteArray? = null,
    action: (ByteArray, ByteArray) -> Boolean,
) {
    ReadOptions().setTotalOrderSeek(true).use { options ->
        newIterator(cf, options).use { iter ->
            if (reverse) iter.seekForPrev(from ?: lastUnder(prefix)) else iter.seek(from ?: prefix)
            while (iter.isValid) {
                val key = iter.key()
                if (!key.startsWith(prefix)) break
                if (!action(key, iter.value())) return
                if (reverse) iter.prev() else iter.next()
            }
            // An I/O error or a corrupt block ends the walk exactly as the last row does, and only the
            // status tells the two apart; a partial answer must not pass for a whole one.
            iter.status()
        }
    }
}

// The last row under the [prefix] of each place in turn, all through one iterator, until [action] says stop. The places are
// asked for one at a time: what is not got to is not even looked for.
internal inline fun <P> RocksDB.lastUnderEach(
    cf: ColumnFamilyHandle,
    places: Sequence<P>,
    prefix: (P) -> ByteArray,
    action: (P, ByteArray, ByteArray) -> Boolean,
) {
    ReadOptions().setTotalOrderSeek(true).use { options ->
        newIterator(cf, options).use { iter ->
            for (place in places) {
                val under = prefix(place)
                iter.seekForPrev(lastUnder(under))
                // As in forEachUnder: a place whose row could not be read looks like one that has none.
                if (!iter.isValid) iter.status()
                if (iter.isValid && iter.key().startsWith(under) && !action(place, iter.key(), iter.value())) return
            }
        }
    }
}

// Every row of a family in key order. Read once and not kept in the block cache, where a whole family would push out
// what lookups had read.
internal inline fun RocksDB.forEachRow(cf: ColumnFamilyHandle, action: (ByteArray, ByteArray) -> Unit) {
    ReadOptions().setTotalOrderSeek(true).setFillCache(false).use { options ->
        newIterator(cf, options).use { iter ->
            iter.seekToFirst()
            while (iter.isValid) {
                action(iter.key(), iter.value())
                iter.next()
            }
            // As in forEachUnder: a walk cut short by an error looks finished until asked.
            iter.status()
        }
    }
}
