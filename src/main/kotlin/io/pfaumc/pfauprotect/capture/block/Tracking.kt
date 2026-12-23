package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import org.bukkit.block.BlockState
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Growing a tree raises two events and only one may file it, since a second row would leave the
 * position's newest row out of step with what stands there. The fertilize event files the tree
 * wherever it fires, because the server gates the placement on it alone; the structure event, which
 * runs first and also fires for a tree nobody fertilized, only leaves a claim, and the two are handed
 * the same list, so identity matches them. The next tick's settle files what no fertilize event took:
 * the sweep runs on the global region, so settling in the same tick could land between the two events.
 */
internal class GrowClaims {
    private class Claim(val blocks: List<BlockState>, val tick: Long, val file: () -> Unit)

    private val claimed = ConcurrentLinkedQueue<Claim>()
    private val tick = AtomicLong()

    fun claim(blocks: List<BlockState>, file: () -> Unit) {
        claimed += Claim(blocks, tick.get(), file)
    }

    fun claims(blocks: List<BlockState>): Boolean = claimed.removeIf { it.blocks === blocks }

    fun settle() {
        val ripe = tick.getAndIncrement()
        for (claim in claimed) {
            if (claim.tick >= ripe) continue
            if (claimed.remove(claim)) claim.file()
        }
    }
}

// A read-back is queued in one tick and runs at the start of the next, so a claim on one has to stand
// for a tick and no longer.
internal const val READ_BACK_MILLIS = 50L

// How recent the row a read-back takes for its own change has to be: the tick before, under a lagging region.
private const val FILED_MILLIS = 5_000L

/**
 * The positions a read-back is already queued for. Two physics events reach one position in one tick:
 * `Level.setBlock` fires one through `updateNeighborsAt`, and the neighbour shape update behind it
 * fires a second from `VegetationBlock.updateShape` before that returns air. Both read back air and
 * both file it, which is one disappearance booked twice and a position driven below zero on the item
 * plane.
 *
 * A claim expires with the tick it was made in. Two steps between taking it and the task that releases
 * it can fail — the block-entity read and the queueing itself — and a task that was queued can still
 * never run, because the world unloaded or the plugin went down. Held for ever, such a claim would
 * refuse every later read-back of that position for as long as the server runs.
 */
class ReadBacks(private val now: () -> Long = System::currentTimeMillis) {
    private val queued = ConcurrentHashMap<WorldBlock, Long>()

    // The newest row any capture got accepted at each position, for as long as a read-back may still be
    // that same change. Kept off the journal: a read-back runs on the region thread, which must not seek
    // the base, and the base only has a row once its writer gets to it.
    private val journalled = ConcurrentHashMap<WorldBlock, Filed>()

    // Only the per-tick settle task sweeps.
    private var journalSwept = 0L

    // What a capture has just filed for itself, kept here because the journal cannot answer in time:
    // a submit only queues the row for a writer thread of its own, so a read-back a tick later asking
    // the journal whether this change is already there can be told no and file it a second time. A
    // ravager and a wither both raise their own event and then destroy the block, which is exactly
    // that pair, and the position goes negative on the item plane for it.
    private val recent = ConcurrentHashMap<WorldBlock, Filed>()

    private class Filed(val before: String, val after: String, val at: Long)

    val isEmpty: Boolean get() = queued.isEmpty() && recent.isEmpty() && journalled.isEmpty()

    fun claim(at: WorldBlock): Boolean {
        val taking = now()
        val held = queued.putIfAbsent(at, taking) ?: return true
        if (taking - held <= READ_BACK_MILLIS) return false
        return queued.replace(at, held, taking)
    }

    fun done(at: WorldBlock) {
        queued.remove(at)
    }

    /** Whether a read-back is on its way here: what changes at the position meanwhile is what it will find. */
    fun pending(at: WorldBlock): Boolean = queued[at]?.let { now() - it <= READ_BACK_MILLIS } == true

    fun filed(at: WorldBlock, before: String, after: String) {
        recent[at] = Filed(before, after, now())
    }

    fun wasFiled(at: WorldBlock, before: String, after: String): Boolean =
        fresh(at)?.let { it.before == before && it.after == after } == true

    /**
     * Whether any capture has filed a change at this position within the tick, whatever the change was.
     * A read-back carries the state the position held when it was queued, and a change filed behind its
     * back makes that state stale: whatever the read finds now, the row it would write names as old a
     * block that had already been replaced.
     */
    fun settled(at: WorldBlock): Boolean = fresh(at) != null

    private fun fresh(at: WorldBlock): Filed? {
        val filed = recent[at] ?: return null
        if (now() - filed.at > READ_BACK_MILLIS) {
            recent.remove(at)
            return null
        }
        return filed
    }

    /** Every change a world's log accepted, from any capture: what [rowFiled] answers from. */
    fun journalled(world: UUID, changes: List<BlockChange>) {
        // A change missing a side is refused by the writer and never becomes a row.
        for (change in changes) {
            if (change.before == null || change.after == null) continue
            val filed = Filed(change.before, change.after, change.timestamp)
            val at = WorldBlock(world, change.x, change.y, change.z)
            // The writer stores a row submitted later at no earlier a time than the position's newest, so
            // the later one is the newest whatever time it carries. Rows of one position are all submitted on
            // the region that owns it, so they come here in the order the writer's queue took them.
            journalled.merge(at, filed) { held, next -> if (next.at >= held.at) next else Filed(next.before, next.after, held.at) }
        }
    }

    /**
     * Whether the newest row at the position is this very change, filed a moment ago: one filed long before
     * is another change, after which something that writes no row put the block back.
     */
    fun rowFiled(at: WorldBlock, before: String, after: String): Boolean {
        val row = journalled[at] ?: return false
        return now() - row.at <= FILED_MILLIS && row.before == before && row.after == after
    }

    fun sweep() {
        val cutoff = now() - READ_BACK_MILLIS
        recent.values.removeIf { it.at < cutoff }
        queued.values.removeIf { it < cutoff }
        // A rollback or a big fill puts hundreds of thousands of rows in here at once, too many to walk every
        // tick; a row outlives its window by one more at most, and rowFiled ages it on its own.
        val stale = now() - FILED_MILLIS
        if (journalSwept >= stale) return
        journalSwept = now()
        journalled.values.removeIf { it.at < stale }
    }
}

// Long enough that a read-back that never ran — its chunk gone before the region got to it — does not
// shut the position to every later touch.
internal const val TOUCH_STALE_MILLIS = 5_000L

/**
 * Positions a player or a mechanism has just touched, waiting for the read a tick later that files
 * what the touch changed. Every row any capture submits passes through [filed], so a touch whose change
 * was already written by the capture that made it — a placement, a break, a switch, a sign — is left
 * to that row.
 */
class HandTouches(private val now: () -> Long = System::currentTimeMillis) {
    private class Touch(val at: Long, @Volatile var cause: Cause, val by: Attributed?) {
        @Volatile var filed = false
    }

    private val pending = ConcurrentHashMap<WorldBlock, Touch>()

    /** True when this touch is the one to read the position back; a second one in the tick is not. */
    fun touch(at: WorldBlock, cause: Cause = Cause.BLK_PLAYER_USE, by: Attributed? = null): Boolean {
        val taking = now()
        val held = pending[at]
        if (held != null && taking - held.at < TOUCH_STALE_MILLIS) {
            // The click comes first and the bucket after it, and the bucket names the change better.
            if (cause != Cause.BLK_PLAYER_USE) held.cause = cause
            return false
        }
        pending[at] = Touch(taking, cause, by)
        return true
    }

    /** Whoever touched the position and is still waiting for its read: a click the block answers with a
     *  change of its own, like a dragon egg leaving. */
    fun toucher(at: WorldBlock): Attributed? = pending[at]?.by

    fun filed(world: UUID, changes: List<BlockChange>) {
        if (pending.isEmpty()) return
        for (change in changes) pending[WorldBlock(world, change.x, change.y, change.z)]?.filed = true
    }

    /** Whether some capture filed the position since it was touched, while its read still waits. */
    fun filedSinceTouch(at: WorldBlock): Boolean = pending[at]?.filed == true

    /** Ends the wait: the cause to file under, or null where some capture filed the position already. */
    fun take(at: WorldBlock): Cause? = pending.remove(at)?.takeIf { !it.filed }?.cause
}
