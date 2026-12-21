package io.pfaumc.pfauprotect.storage

/**
 * The newest time a block writer filed a row at. Key order is time order, so a row filed late must not sort behind
 * its position's newest: a row at this time or later is stored at its own time, an older one is clamped to what its
 * position already holds. Persisted by the writer, so a clock stepped back cannot skip the check after a restart.
 */
internal class NewestStamp {
    // Volatile for readers off the writer (a rollback stamps its marks past it); written by the writer only.
    @Volatile
    var newest = 0L
        private set

    /** Set from the persisted value on open, or back to an earlier one when a batch fails and is retried. */
    fun restore(value: Long) {
        newest = value
    }

    /** The time a row of [timestamp] is stored at; [held] is the newest its position already holds. */
    fun clamp(timestamp: Long, held: () -> Long): Long = if (timestamp >= newest) timestamp else maxOf(timestamp, held())

    /** Once a row is in the batch: a row refused is not filed, and its time must not count as filed. */
    fun filed(timestamp: Long) {
        newest = maxOf(newest, timestamp)
    }
}
