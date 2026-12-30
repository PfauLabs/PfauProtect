package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.api.PreviewResult
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.senderInto
import io.pfaumc.pfauprotect.stub
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

class PreviewAskTest {
    // Rollbacks.kt's statics register a ticket type: run first in a fresh JVM, an unbooted registry breaks every
    // later test of that JVM.
    init {
        ServerRegistries.access
    }

    private val world = UUID(0, 5)

    @AfterEach
    fun reset() {
        Settings.hideCoordinates = false
    }

    private fun sender(permitted: Boolean): CommandSender =
        stub(CommandSender::class.java, mapOf("hasPermission" to { _: Array<out Any?> -> permitted }))

    @Test
    fun `a rollback heading names a token for a sender who may not read coordinates`() {
        Places.useKey(ByteArray(32) { it.toByte() })
        Settings.hideCoordinates = true
        val there = LookupTarget(world, 123, 64, -456, "123 64 -456")
        val (query, target) = previewAsk(sender(false), there, parseLookupQuery("r:5"))
        assertEquals(true, query.hide)
        assertEquals(Places.encode(world, 123, 64, -456), target.label)
        assertFalse(target.label.contains("123"))

        val (reader, plain) = previewAsk(sender(true), there, LookupQuery())
        assertEquals(false, reader.hide)
        assertEquals("123 64 -456", plain.label)
    }

    // Before it is applied, in the chat and to whoever asked through the API alike.
    @Test
    fun `a preview tells of positions that failed and of entities a later change stopped`() {
        val said = ArrayList<String>()
        var told: PreviewResult? = null
        val where = LookupTarget(world, 0, 64, 0, "0 64 0")
        val ask = Ask(senderInto(said), where, LookupQuery(), apply = false, Ends(done = { told = it }))
        val found = Found(Phrase("here", "здесь"), 0, emptyList(), Crossed(emptyList(), emptyList()), leftBefore = 0, began = 0)
        val total = Tally().apply {
            failed = 3
            entitiesStopped = 2
        }

        Report(ask, found, total).tell()
        assertEquals(3, told?.blocks?.failed)
        assertEquals(2, told?.entities?.stopped)
        assertTrue(said.any { it.contains("3 positions failed") }, "$said")
    }

    // The button shows the rows of the window the preview was read in, however much later it is clicked.
    @Test
    fun `the rows of a preview are read in its own window`() {
        fun shown(asked: LookupQuery): LookupQuery {
            val link = checkNotNull(asked.pageCommand(LookupTarget(world, 1, 64, 1, "1 64 1"), 1))
            // Another test of this process may have given the places a key, and then the link carries a token.
            val loaded = Places.loaded
            Places.loaded = { listOf(world) }
            return parseLookupQuery(link.substringAfter("/pp l ")).also { Places.loaded = loaded }
        }
        val asked = parseLookupQuery("r:5 t:2h-1h").spanFrom(10_000_000)
        assertEquals(asked.fromTs() to asked.toTs(), shown(asked).let { it.fromTs() to it.toTs() })
        // An hour of the day still ahead then is yesterday's, and stays so once it is past.
        val zone = ZoneId.systemDefault()
        val then = ZonedDateTime.of(2026, 3, 10, 13, 59, 0, 0, zone)
        val clock = parseLookupQuery("r:5 t:14:00", now = then).spanFrom(then.toInstant().toEpochMilli())
        assertEquals(then.minusDays(1).withHour(14).withMinute(0).toInstant().toEpochMilli(), shown(clock).fromTs())
        assertTrue(asked.spanInWords && LookupQuery().spanInWords)
        assertFalse(parseLookupQuery("r:5").copy(fromMillis = 1_000, untilMillis = 2_000).spanInWords)
    }

    // A /pp cancel leaves what is not begun: the places a rollback works in come before the hands it goes on to.
    @Test
    fun `a stopped rollback moves nothing through hands`() {
        val note = HandNote(1, PlayerInv(world, 0), back = true, spot = null, mark = PostingRef(1, 0))
        val found = Found(Phrase("here", "здесь"), 0, emptyList(), Crossed(emptyList(), listOf(note)), leftBefore = 0, began = 0)
        assertFalse(found.handless)
        assertTrue(found.withoutHands().handless)
    }
}
