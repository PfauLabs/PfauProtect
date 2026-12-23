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

class PayloadTableTest {

    // The writer mints a refused batch over again until the disk takes it, and a batch can hold more payloads than are
    // remembered by value: numbered anew each time, they would pile up in memory for as long as the disk is full.
    @Test
    fun `a batch the disk refuses keeps its numbers when it is tried again`(@TempDir dir: Path) {
        RocksDB.loadLibrary()
        RocksDB.open(dir.toString()).use { db ->
            var full = true
            val table = PayloadTable(db, db.defaultColumnFamily, db.defaultColumnFamily, "next".toByteArray()) { fill ->
                if (full) throw IOException("disk full")
                WriteBatch().use { batch ->
                    fill(batch)
                    WriteOptions().use { db.write(it, batch) }
                }
            }
            val batch = (0 until 5_000).map { longBytes(it.toLong()) }
            val first = batch.map(table::idOf)
            assertThrows(IOException::class.java) { table.sync() }

            assertEquals(first, batch.map(table::idOf))

            full = false
            table.sync()
            assertArrayEquals(batch.last(), table.valueOf(first.last()))
            assertEquals(5_000L, table.idOf("new".toByteArray()))
        }
    }
}
