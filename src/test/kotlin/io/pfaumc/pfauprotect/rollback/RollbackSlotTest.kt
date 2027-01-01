package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.parseLookupQuery
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class RollbackSlotTest {
    private var now = 1_000L
    private val slot = RollbackSlot { now }
    private val here = LookupTarget(UUID.randomUUID(), 0, 64, 0, "here")

    private fun shown(key: String) = slot.ready(key, slot.preview(key, here, LookupQuery()))

    private fun started(key: String): Taking.Started {
        shown(key)
        return slot.take(key) as Taking.Started
    }

    @Test
    fun `a preview older than the wait is not applied`() {
        shown("alice")
        now += PENDING_MILLIS
        shown("bob")
        now += 1
        assertSame(Taking.NothingPending, slot.take("alice"))
        assertTrue(slot.take("bob") is Taking.Started)
    }

    // Four minutes between the two, and the griefer began at the very edge of the hour.
    @Test
    fun `apply takes the span the preview showed`() {
        val shown = now
        val hour = 3_600_000
        val spans = mapOf("time:1h" to (shown - hour to Long.MAX_VALUE), "time:2h-1h" to (shown - 2 * hour to shown - hour))
        for ((words, span) in spans) {
            now = shown
            slot.ready("alice", slot.preview("alice", here, parseLookupQuery(words)))
            now += 240_000
            val taken = slot.take("alice") as Taking.Started
            slot.turn.release(taken.at)
            assertEquals(span, taken.asked.query.fromTs(now) to taken.asked.query.toTs(now), words)
        }
    }

    // Applied the moment it is told of, its ghosts are drawn after that and have to go again.
    @Test
    fun `a preview waits until it is taken, shown or not`() {
        val asked = slot.preview("alice", here, LookupQuery())
        slot.ready("alice", asked)
        assertTrue(slot.waits("alice", asked))
        val busy = slot.turn.hold()!!
        assertSame(Taking.Busy, slot.take("alice"))
        assertTrue(slot.waits("alice", asked), "one put off waits on")
        slot.turn.release(busy)
        slot.take("alice")
        assertFalse(slot.waits("alice", asked))
    }

    // The ledger takes no rows while a purge walks it, an hour on a big one.
    @Test
    fun `no rollback starts beside a purge, however long it takes`() {
        val held = slot.turn.hold()!!
        now += STALE_MILLIS + 1
        shown("alice")
        assertSame(Taking.Busy, slot.take("alice"))
        assertNull(slot.turn.hold(), "nor another purge")
        assertTrue(slot.turn.busy(), "which is told so before it says that it began")
        assertNull(slot.turn.runningSince())
        assertFalse(slot.turn.stop(), "nothing for /pp cancel to stop")
        slot.turn.release(held)
        assertFalse(slot.turn.busy())
        assertTrue(slot.take("alice") is Taking.Started)
        assertNull(slot.turn.hold(), "and none beside a rollback")
        assertTrue(slot.turn.stop())
    }

    // A wide window reads for minutes; the wait for apply starts once it is shown.
    @Test
    fun `a preview read longer than the wait gets the whole wait once ready`() {
        val asked = slot.preview("alice", here, LookupQuery())
        now += PENDING_MILLIS + 60_000
        assertEquals(now, slot.ready("alice", asked))
        now += PENDING_MILLIS
        assertEquals(now - PENDING_MILLIS, slot.pendingAt("alice"))
        assertTrue(slot.take("alice") is Taking.Started)
    }

    @Test
    fun `a preview still reading is not applied and stays`() {
        val asked = slot.preview("alice", here, LookupQuery())
        assertSame(Taking.Reading, slot.take("alice"))
        assertNull(slot.pendingAt("alice"))
        slot.ready("alice", asked)
        assertTrue(slot.take("alice") is Taking.Started)
    }

    @Test
    fun `a preview refused while it read leaves nothing to apply, but not a newer one's`() {
        slot.failed("alice", slot.preview("alice", here, LookupQuery()))
        assertSame(Taking.NothingPending, slot.take("alice"))

        val older = slot.preview("bob", here, LookupQuery())
        slot.preview("bob", here, LookupQuery())
        slot.failed("bob", older)
        assertSame(Taking.Reading, slot.take("bob"))
    }

    @Test
    fun `a preview past its time is none to drop`() {
        shown("alice")
        shown("bob")
        now += PENDING_MILLIS
        assertTrue(slot.drop("bob"))
        now += 1
        assertFalse(slot.drop("alice"))
        assertNull(slot.pendingAt("alice"))
    }

    @Test
    fun `a preview dropped or replaced while it read does not come back when ready`() {
        val dropped = slot.preview("alice", here, LookupQuery())
        assertTrue(slot.waits("alice", dropped))
        slot.drop("alice")
        assertFalse(slot.waits("alice", dropped))
        assertNull(slot.ready("alice", dropped))
        assertNull(slot.pendingAt("alice"))

        val older = slot.preview("bob", here, LookupQuery())
        val newer = slot.preview("bob", here, LookupQuery())
        assertFalse(slot.waits("bob", older))
        assertNull(slot.ready("bob", older))
        assertEquals(now, slot.ready("bob", newer))
    }

    @Test
    fun `a second apply while one runs is refused and its preview kept`() {
        val first = started("alice")
        shown("bob")
        assertSame(Taking.Busy, slot.take("bob"))

        slot.turn.release(first.at)
        assertTrue(slot.take("bob") is Taking.Started, "the preview waited for the slot")
    }

    @Test
    fun `a run gone stale hands its slot on and its late release frees only its own`() {
        val lost = started("alice")
        assertTrue(slot.turn.goesOn(lost.at, reads = false))
        now += STALE_MILLIS
        val next = started("bob")

        slot.turn.release(lost.at)
        assertEquals(next.at, slot.turn.runningSince())
        slot.turn.release(next.at)
        assertNull(slot.turn.runningSince())
    }

    // On a slow server a big one works for longer than that.
    @Test
    fun `a run that goes on keeps its slot, and one taken as lost stops`() {
        val first = started("alice")
        repeat(3) {
            now += STALE_MILLIS - 1
            assertTrue(slot.turn.goesOn(first.at, reads = false))
        }
        shown("bob")
        assertSame(Taking.Busy, slot.take("bob"))
        assertFalse(slot.turn.lost(first.at))
        now += STALE_MILLIS
        val next = started("bob")
        assertFalse(slot.turn.goesOn(first.at, reads = false))
        assertTrue(slot.turn.lost(first.at))
        assertTrue(slot.turn.goesOn(next.at, reads = false))
    }

    @Test
    fun `a run that only reads is not taken as lost`() {
        val first = started("alice")
        now += STALE_MILLIS
        shown("bob")
        assertSame(Taking.Busy, slot.take("bob"), "it begins by reading")
        slot.turn.goesOn(first.at, reads = false)
        slot.turn.goesOn(first.at, reads = true)
        now += STALE_MILLIS
        shown("bob")
        assertSame(Taking.Busy, slot.take("bob"))
    }

    @Test
    fun `a cancel while the rollback still reads holds until the next one starts`() {
        assertFalse(slot.turn.stop(), "nothing runs to stop")
        val first = started("alice")
        assertTrue(slot.turn.stop())
        assertFalse(slot.turn.goesOn(first.at, reads = false))
        assertTrue(slot.turn.stop(), "asked again, it is still stopping")

        slot.turn.release(first.at)
        assertTrue(slot.turn.goesOn(started("bob").at, reads = false))
    }
}
