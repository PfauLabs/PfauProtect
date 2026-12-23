package io.pfaumc.pfauprotect.storage

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PayloadTableTest {

    private var full = false
    private var beforeWrite: () -> Unit = {}

    private fun withTable(dir: Path, body: (PayloadTable) -> Unit) {
        RocksDB.loadLibrary()
        RocksDB.open(dir.toString()).use { db ->
            body(
                PayloadTable(db, db.defaultColumnFamily, db.defaultColumnFamily, "next".toByteArray()) { fill ->
                    if (full) throw IOException("disk full")
                    beforeWrite()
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

    // The ledger takes its payloads and the world's own base refuses the rows: the retry comes after the other worlds have
    // pushed the values out of memory, and storing them again each time would fill the disk for as long as it lasts.
    @Test
    fun `a batch its own base refuses stores its payloads once however often it is tried`(@TempDir dir: Path) = withTable(dir) { table ->
        var writes = 0
        beforeWrite = { writes++ }
        val batch = (0 until 5_000).map { longBytes(it.toLong()) }
        val first = batch.map(table::idOf)
        assertThrows(IOException::class.java) { table.filing { throw IOException("the world's disk is full") } }
        CompletableFuture.runAsync {
            for (i in 5_000 until 10_000) table.idOf(longBytes(i.toLong()))
            table.sync()
        }.join()

        assertEquals(first, batch.map(table::idOf))
        table.filing {}

        assertEquals(2, writes, "one for each world")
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

    @Test
    fun `a slow write of one world holds up no world that needs none of it`(@TempDir dir: Path) = withTable(dir) { table ->
        val known = "known".toByteArray()
        table.idOf(known)
        table.sync()
        val writing = CountDownLatch(1)
        val done = CountDownLatch(1)
        beforeWrite = {
            writing.countDown()
            done.await()
        }
        val slow = thread {
            table.idOf("slow".toByteArray())
            table.sync()
        }
        try {
            writing.await()
            val other = CompletableFuture.supplyAsync {
                table.idOf(known)
                table.sync()
                table.idOf("minted meanwhile".toByteArray())
            }
            assertEquals(2L, other.get(10, TimeUnit.SECONDS))
        } finally {
            done.countDown()
            slow.join()
        }
        assertArrayEquals("slow".toByteArray(), table.valueOf(1))
        assertNull(table.valueOf(2), "minted after the write had its payloads, so the next one takes it")
    }
}
