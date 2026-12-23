package io.pfaumc.pfauprotect.storage.rocks

import org.rocksdb.RocksDB
import org.rocksdb.RocksDBException
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.read
import kotlin.concurrent.write

private val LOGGER = Logger.getLogger("PfauProtect")

/**
 * What each base has in common: reads run on any thread, so the native handles may only be freed once every
 * reader has left. A read holds the read lock, which nests, and a closed base answers nothing; closing takes the
 * write lock. The caller stops its own writers first and joins them before [close], as a write arriving from
 * a region thread during shutdown would dereference a freed handle and take the JVM down.
 */
internal class BaseGate {
    val lock = ReentrantReadWriteLock()

    @Volatile
    var closed = false
        private set

    /** [body] under the read lock, or [whenClosed] once the base is closed; a `return` in either leaves the caller. */
    inline fun <T> reading(whenClosed: () -> T, body: () -> T): T = lock.read { if (closed) whenClosed() else body() }

    /** Once: the first call flushes the log and frees the natives through [freeNatives], any other does nothing. */
    fun close(db: RocksDB, name: String, freeNatives: () -> Unit) {
        lock.write {
            if (closed) return
            closed = true
            // Closing does not sync the log, and most writes go in without a sync.
            try {
                db.flushWal(true)
            } catch (failure: RocksDBException) {
                LOGGER.log(Level.WARNING, "$name's last writes may not be on disk", failure)
            }
            freeNatives()
        }
    }
}
