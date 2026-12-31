package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.model.Confidence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.HexFormat
import java.util.UUID

class ChatLogTest {
    // Reopening loses no line, nor one of two said in the same millisecond.
    @Test
    fun `what was said comes back newest first and by filter`(@TempDir dir: Path) {
        ChatLog(dir).use { log ->
            log.submit(ChatLine(1_000, ChatKind.CHAT, alice, "hello"))
            log.submit(ChatLine(2_000, ChatKind.COMMAND, bob, "/give Bob diamond", "world", 1, 64, 2))
            log.submit(ChatLine(3_000, ChatKind.QUIT, bob, "", "world", 1, 64, 2))
            log.submit(ChatLine(4_000, ChatKind.CHAT, alice, "one"))
            log.submit(ChatLine(4_000, ChatKind.CHAT, bob, "two"))
        }
        ChatLog(dir).use { log ->
            val all = log.read(0, Long.MAX_VALUE, 10) { true }
            assertEquals(listOf(4_000L, 4_000L, 3_000L, 2_000L, 1_000L), all.map { it.timestamp })
            assertEquals(setOf("one", "two"), all.take(2).map { it.text }.toSet())
            val bobs = log.read(0, Long.MAX_VALUE, 10) { it.player == bob && "diamond" in it.text }
            assertEquals(listOf(ChatLine(2_000, ChatKind.COMMAND, bob, "/give Bob diamond", "world", 1, 64, 2)), bobs)
            assertEquals(listOf(1_000L), log.read(0, 1_500, 10) { true }.map { it.timestamp })
            // The limit counts what the filter kept, not what the read walked past.
            assertEquals(listOf("one", "hello"), log.read(0, Long.MAX_VALUE, 2) { it.player == alice }.map { it.text })
            assertEquals(listOf("hello"), log.read(0, Long.MAX_VALUE, 1) { it.text == "hello" }.map { it.text })
        }
    }

    // A line that no longer decodes is skipped without a word, so a changed layout would empty the log
    // silently; the bytes are written out by hand for that reason.
    @Test
    fun `a line keeps its stored layout`(@TempDir dir: Path) {
        ChatLog(dir).use { it.submit(ChatLine(2_000, ChatKind.COMMAND, bob, "/give", "world", 1, 64, 2)) }
        val (key, value) = rawRowsOf(dir, "default").entries.single()

        assertEquals("00000000000007d0", key.take(16), "the time, big-endian, then a sequence")
        assertEquals(24, key.length)
        // The version and the kind; the numbers of the player and the world; the place, each coordinate a zigzag.
        assertEquals("01" + "01" + "00" + "01" + "02" + "8001" + "04" + "/give".toByteArray().hex(), value)
        assertEquals(mapOf(bobHex to "00", "world".toByteArray().hex() to "01"), rawRowsOf(dir, "names"))
    }

    private val aliceHex = alice.toString().replace("-", "")
    private val bobHex = bob.toString().replace("-", "")

    // A hit's victim, damage and confidence sit between the place and the text.
    @Test
    fun `a hit comes back with whom it struck`(@TempDir dir: Path) {
        val hit = ChatLine(2_000, ChatKind.HIT, bob, "minecraft:wolf", "world", 1, 64, 2, Hit(alice, 7f, Confidence.INFERRED))
        ChatLog(dir).use { it.submit(hit) }
        val value = rawRowsOf(dir, "default").values.single()
        val expected = "01" + "04" + "00" + "01" + "02" + "8001" + "04" +
            "02" + "40e00000" + "01" + "minecraft:wolf".toByteArray().hex()
        assertEquals(expected, value)
        ChatLog(dir).use { assertEquals(listOf(hit), it.read(0, Long.MAX_VALUE, 10) { true }) }
    }

    // The base an older build left has no names in it and spells out every line; those stay, and read beside new ones.
    @Test
    fun `lines of the older layout read beside the new ones`(@TempDir dir: Path) {
        val place = "00000005" + "world".toByteArray().hex() + "00000001" + "ffffffc0" + "00000002"
        val older = mapOf(
            "00000000000003e8" + "00000001" to "00" + "01" + bobHex + place + "/give".toByteArray().hex(),
            "00000000000007d0" + "00000001" to
                "00" + "04" + bobHex + place + aliceHex + "40e00000" + "01" + "minecraft:wolf".toByteArray().hex(),
        )
        rawEdit(dir, listOf("default")) { raw, family ->
            for ((key, value) in older) raw.put(family("default"), HexFormat.of().parseHex(key), HexFormat.of().parseHex(value))
        }
        val lines = listOf(
            ChatLine(3_000, ChatKind.TOTEM, alice, "", "world_nether", -5, 300, 7, Hit(bob, 2f, Confidence.FACT)),
            ChatLine(2_000, ChatKind.HIT, bob, "minecraft:wolf", "world", 1, -64, 2, Hit(alice, 7f, Confidence.INFERRED)),
            ChatLine(1_000, ChatKind.COMMAND, bob, "/give", "world", 1, -64, 2),
        )
        ChatLog(dir).use { log ->
            assertEquals(lines.drop(1), log.read(0, Long.MAX_VALUE, 10) { true })
            log.submit(lines.first())
        }
        ChatLog(dir).use { assertEquals(lines, it.read(0, Long.MAX_VALUE, 10) { true }) }
        assertEquals(older, rawRowsOf(dir, "default").filterKeys { it in older })
    }

    // Numbers go on from the ones on disk: one handed out twice would put a line in another player's mouth.
    @Test
    fun `a name keeps its number over a restart and a purge`(@TempDir dir: Path) {
        val players = List(200) { UUID(7, it.toLong()) }
        val lines = players.mapIndexed { i, player -> ChatLine(1_000L + i, ChatKind.CHAT, player, "line $i", "world") }
        ChatLog(dir).use { log -> log.importLines(lines.take(100).map { it to 1 }) }
        ChatLog(dir).use { log ->
            log.purgeBefore(1_050, dryRun = false)
            log.importLines(lines.drop(100).map { it to 1 })
            log.submit(ChatLine(9_000, ChatKind.CHAT, players.first(), "again", "world"))
        }
        ChatLog(dir).use { log ->
            val read = log.read(0, Long.MAX_VALUE, 1_000) { true }.reversed()
            assertEquals(lines.drop(50), read.dropLast(1))
            assertEquals(players.first(), read.last().player)
        }
        assertEquals((0..200).toList(), rawRowsOf(dir, "names").values.map { ByteReader(HexFormat.of().parseHex(it)).varInt() }.sorted())
    }

    // A lookup or a line can arrive while the plugin is being disabled; after the close it meets a base
    // that says it is closed, never the freed native handle.
    @Test
    fun `a closed log answers with nothing and takes nothing`(@TempDir dir: Path) {
        val log = ChatLog(dir)
        log.submit(ChatLine(1_000, ChatKind.CHAT, alice, "before"))
        log.close()

        assertEquals(emptyList<ChatLine>(), log.read(0, Long.MAX_VALUE, 10) { true })
        log.submit(ChatLine(2_000, ChatKind.CHAT, alice, "after"))
        log.close()

        ChatLog(dir).use { reopened ->
            assertEquals(listOf("before"), reopened.read(0, Long.MAX_VALUE, 10) { true }.map { it.text })
        }
    }

    // A purge takes every line older than its cutoff and only those; a count first changes nothing.
    @Test
    fun `a purge forgets the lines before its cutoff`(@TempDir dir: Path) {
        ChatLog(dir).use { log ->
            log.submit(ChatLine(1_000, ChatKind.CHAT, alice, "old"))
            log.submit(ChatLine(2_000, ChatKind.CHAT, alice, "edge"))
            log.submit(ChatLine(3_000, ChatKind.CHAT, bob, "new"))
        }
        ChatLog(dir).use { log ->
            assertEquals(1L, log.purgeBefore(2_000, dryRun = true))
            assertEquals(3, log.read(0, Long.MAX_VALUE, 10) { true }.size)
            assertEquals(1L, log.purgeBefore(2_000, dryRun = false))
            assertEquals(listOf("new", "edge"), log.read(0, Long.MAX_VALUE, 10) { true }.map { it.text })
        }
    }

    // A book line keeps its pages however they are written, newlines and all, and only the pages that changed.
    @Test
    fun `a book edit comes back page by page`(@TempDir dir: Path) {
        val pages = BookEdit.changed(listOf("same", "old\ntext", "gone"), listOf("same", "new\ntext"))
        assertEquals(listOf(BookEdit.Page(2, "old\ntext", "new\ntext"), BookEdit.Page(3, "gone", "")), pages)
        val edit = BookEdit("#3f2a1c0d", "Deeds", pages)
        val line = ChatLine(2_000, ChatKind.BOOK, bob, edit.text(), "world", 1, 64, 2)
        ChatLog(dir).use { it.submit(line) }
        ChatLog(dir).use { log ->
            val read = log.read(0, Long.MAX_VALUE, 10) { true }.single()
            assertEquals(line, read)
            assertEquals(edit, BookEdit.of(read.text))
        }
        assertEquals(BookEdit("#00000000", null, emptyList()), BookEdit.of(BookEdit("#00000000", null, emptyList()).text()))
        // A page holding the separators reads back as that one page, not as pages nobody wrote.
        val forged = BookEdit("#00000000", "T\u001Fx", listOf(BookEdit.Page(1, "a\u001Eb", "x\u001E2\u001Fa\u001Fb"))).text()
        assertEquals(
            BookEdit("#00000000", "T\uFFFDx", listOf(BookEdit.Page(1, "a\uFFFDb", "x\uFFFD2\uFFFDa\uFFFDb"))),
            BookEdit.of(forged),
        )
    }
}
