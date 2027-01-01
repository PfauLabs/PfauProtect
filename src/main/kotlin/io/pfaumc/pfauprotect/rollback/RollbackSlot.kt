package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import java.util.concurrent.ConcurrentHashMap

// A chunk task that never runs — its world unloaded under it — would hold the one rollback slot for
// good. Past this with no sign of life a running rollback is taken as lost and the slot handed on.
internal const val STALE_MILLIS = 10 * 60_000L

// [at] is when it was asked until it is [shown], then when it was shown.
internal class Asked(val target: LookupTarget, val query: LookupQuery, val at: Long, val shown: Boolean = false)

internal sealed interface Taking {
    data object NothingPending : Taking
    data object Reading : Taking
    data object Busy : Taking
    class Started(val asked: Asked, val at: Long) : Taking
}

/** Whose turn it is on the world: one rollback at a time, and none beside a purge. */
internal class Turn(private val clock: () -> Long) {
    // When the rollback running now started, or zero. Below zero a purge holds it: nothing to tell of or to stop.
    private var running = 0L

    // When it last said that it goes on, or [NEVER_LOST].
    private var alive = 0L

    // Asked by /pp cancel while one runs: the chunks not yet begun are left as they are.
    private var stopping = false

    @Synchronized
    fun runningSince(): Long? = running.takeIf { it > 0 }

    /** Whether [hold] would be refused now. */
    @Synchronized
    fun busy(): Boolean = running < 0 || running > 0 && clock() - alive < STALE_MILLIS

    // Two rollbacks over one place would each read the other's work as not done yet.
    fun begin(): Long? = clock().takeIf(::take)

    /**
     * Keeps rollbacks out until [release]; null while one runs. For a purge, however long: the ledger takes no rows
     * meanwhile, and a rollback would wait for its own in vain with the world already changed.
     */
    fun hold(): Long? = (-clock()).takeIf(::take)

    @Synchronized
    private fun take(mark: Long): Boolean {
        if (busy()) return false
        running = mark
        // It begins by reading.
        alive = NEVER_LOST
        stopping = false
        return true
    }

    /**
     * Asked by the run of [startedAt] before each step: false once it was told to stop, or is [lost]. What only [reads] ends
     * or fails, however long it takes; what waits for a region may never run.
     */
    @Synchronized
    fun goesOn(startedAt: Long, reads: Boolean): Boolean {
        if (lost(startedAt)) return false
        alive = if (reads) NEVER_LOST else clock()
        return !stopping
    }

    /** Whether the run of [startedAt] was taken as lost, and its turn by another. */
    @Synchronized
    fun lost(startedAt: Long): Boolean = running != startedAt

    /** Whether one runs that stops now, asked for the first time or again. */
    @Synchronized
    fun stop(): Boolean = (running > 0).also { if (it) stopping = true }

    // Only its own turn: a run taken as lost that finishes after all must not free the next one's.
    @Synchronized
    fun release(startedAt: Long) {
        if (running == startedAt) running = 0
    }
}

private const val NEVER_LOST = Long.MAX_VALUE

/** The previews waiting for apply, and the [turn] one of them takes. */
internal class RollbackSlot(private val clock: () -> Long = System::currentTimeMillis) {
    val turn = Turn(clock)
    private val pending = ConcurrentHashMap<String, Asked>()

    fun preview(key: String, target: LookupTarget, query: LookupQuery): Asked {
        val now = clock()
        // Apply runs what was shown: counted anew from its own moment, `time:` would leave out the first of it.
        val asked = Asked(target, query.spanFrom(now), now)
        pending[key] = asked
        return asked
    }

    /** Whether [asked] was neither taken, dropped nor replaced so far, shown yet or not. */
    fun waits(key: String, asked: Asked): Boolean = pending[key]?.query === asked.query

    /**
     * [asked] is read and shown now: its time for apply starts here, not when it was asked, as a long read
     * would use it up. Null when it was dropped or replaced while it read.
     */
    fun ready(key: String, asked: Asked): Long? {
        val now = clock()
        var marked = false
        pending.computeIfPresent(key) { _, current ->
            if (current !== asked) return@computeIfPresent current
            marked = true
            Asked(asked.target, asked.query, now, shown = true)
        }
        return now.takeIf { marked }
    }

    /** [asked] was refused or failed while it read: nothing waits for apply, unless a newer one took its place. */
    fun failed(key: String, asked: Asked) {
        pending.computeIfPresent(key) { _, current -> if (current === asked) null else current }
    }

    fun pendingAt(key: String): Long? = pending[key]?.takeIf { it.shown }?.at?.takeIf { clock() - it <= PENDING_MILLIS }

    fun take(key: String): Taking {
        // One still reading is not taken: its player has not seen what it would do.
        var taken: Asked? = null
        pending.computeIfPresent(key) { _, current -> if (current.shown) null.also { taken = current } else current }
        val asked = taken
        return when {
            asked == null -> if (pending.containsKey(key)) Taking.Reading else Taking.NothingPending
            clock() - asked.at > PENDING_MILLIS -> Taking.NothingPending
            else -> start(key, asked)
        }
    }

    private fun start(key: String, asked: Asked): Taking {
        val now = turn.begin()
        if (now == null) {
            pending.putIfAbsent(key, asked)
            return Taking.Busy
        }
        return Taking.Started(asked, now)
    }

    /** Whether there was one still: past its time, what a cancel is to stop is the rollback that runs. */
    fun drop(key: String): Boolean = pending.remove(key)?.let { !it.shown || clock() - it.at <= PENDING_MILLIS } == true
}
