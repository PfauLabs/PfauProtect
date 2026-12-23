package io.pfaumc.pfauprotect.storage

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class PayloadTableTest {

    private var full = false

    private fun withTable(dir: Path, body: (PayloadTable) -> Unit) {
        RocksDB.loadLibrary()
        RocksDB.open(dir.toString()).use { db ->
            body(
                PayloadTable(db, db.defaultColumnFamily, db.defaultColumnFamily, "next".toByteArray()) { fill ->
                    if (full) throw IOException("disk full")
                    WriteBatch().use { batch ->
                        fill(batch)
                        WriteOptions().use { db.write(it, batch) }
                    }
                },
            )
        }
    }

    // The writer mints a refused batch over again until the disk takes it, and a batch can hold more payloads than are
    // remembered by value: numbered anew each time, they would pile up in memory for as long as the disk is full.
    @Test
    fun `a batch the disk refuses keeps its numbers when it is tried again`(@TempDir dir: Path) = withTable(dir) { table ->
        full = true
        val batch = (0 until 5_000).map { longBytes(it.toLong()) }
        val first = batch.map(table::idOf)
        assertThrows(IOException::class.java) { table.sync() }

        assertEquals(first, batch.map(table::idOf))

        full = false
        table.sync()
        assertArrayEquals(batch.last(), table.valueOf(first.last()))
        assertEquals(5_000L, table.idOf("new".toByteArray()))
    }

    // Each world's writer is a thread of its own. One stuck on a payload the ledger refuses must not stop the others: a
    // world that waits drops what its queue no longer holds.
    @Test
    fun `a ledger that refuses a payload holds up only the worlds that cite it`(@TempDir dir: Path) = withTable(dir) { table ->
        val known = "known".toByteArray()
        val refused = "refused".toByteArray()
        table.idOf(known)
        table.sync()
        full = true
        table.idOf(refused)
        assertThrows(IOException::class.java) { table.sync() }

        fun world(vararg payloads: ByteArray) = CompletableFuture.runAsync {
            payloads.forEach { table.idOf(it) }
            table.sync()
        }
        world().join()
        world(known).join()
        assertThrows(CompletionException::class.java) { world(refused).join() }
    }
}
