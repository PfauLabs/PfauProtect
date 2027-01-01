package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.boxAround
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.ownHolders
import io.pfaumc.pfauprotect.rollback.Planned
import io.pfaumc.pfauprotect.rollback.Refused
import io.pfaumc.pfauprotect.rollback.RollbackReader
import io.pfaumc.pfauprotect.rollback.settle
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

@ExtendWith(Vanilla::class)
class CoreProtectImportTest : BothPlanes() {
    // CoreProtect counts in seconds; the import keeps everything before UNTIL, which is where our own journal begins.
    private val t = 1_790_000_000L
    private val until = (t + 1000) * 1000

    private lateinit var chat: ChatLog

    override fun openPlanes() {
        super.openPlanes()
        chat = ChatLog(dir.resolve("chat"))
    }

    @AfterEach
    fun closeChat() = chat.close()

    // Alice replaced stone with dirt in CoreProtect's days, and in ours broke the dirt again; `#tnt` took two
    // stones in one second, `#water` ran, a sheep died. The replace is one row before ours, so rolling Alice back
    // goes all the way to the stone; the blast is one event with nobody behind it, the water stays out, a run
    // stopped and run again writes nothing twice, and a run with a later `until` takes what the first left.
    @Test
    fun `blocks come over as rows of their own, older than ours, and a second run adds nothing`() {
        val db = fixture { c ->
            c.block(1, t, ALICE, Pos(1, 64, 1), Edit("minecraft:stone", BREAK))
            c.block(2, t, ALICE, Pos(1, 64, 1), Edit("minecraft:dirt", PLACE))
            c.block(3, t + 1, ALICE, Pos(2, 64, 1), Edit("minecraft:oak_stairs", PLACE, listOf("facing=east", "half=bottom")))
            c.block(4, t + 2, TNT, Pos(3, 64, 1), Edit("minecraft:stone", BREAK))
            c.block(5, t + 2, TNT, Pos(4, 64, 1), Edit("minecraft:stone", BREAK))
            c.block(6, t + 3, WATER, Pos(5, 64, 1), Edit("minecraft:water", PLACE))
            c.createStatement().execute("INSERT INTO co_block VALUES ($t, $ALICE, 1, 6, 64, 1, 1, 0, NULL, NULL, 3, 0)")
            c.block(8, t + 2000, ALICE, Pos(7, 64, 1), Edit("minecraft:stone", PLACE))
        }
        log.submit(listOf(BlockChange(1, 64, 1, DIRT, AIR, Cause.BLK_PLAYER_BREAK, until + 5000, actor = alice)))
        log.drain()

        val job = importOf(db).also { it.run() }
        assertEquals("done", job.outcome, job.counts.toString())

        val history = log.at(1, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false)
        assertEquals(listOf(Cause.BLK_CP_PLACE, Cause.BLK_PLAYER_BREAK), history.map { it.cause })
        assertTrue(history.first().eventId < 0)
        val stairs = log.at(2, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).single()
        assertEquals(
            "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]",
            shared.registries.keyOf(RegistryNamespace.BLOCK_STATE, stairs.stateAfter),
        )
        val blast = listOf(3, 4).map { log.at(it, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).single() }
        assertEquals(listOf(Cause.BLK_CP_EXPLOSION, Cause.BLK_CP_EXPLOSION), blast.map { it.cause })
        assertEquals(1, blast.map { it.eventId }.distinct().size)
        assertNull(blast.first().actor)
        assertTrue(log.at(5, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).isEmpty())
        assertTrue(log.at(7, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).isEmpty())
        val kill = log.entitiesAt(6, 64, 1, 0, Long.MAX_VALUE, 10).rows.single()
        assertEquals(Cause.CP_ENTITY_KILLED to "minecraft:sheep", kill.cause to kill.type)

        val reading = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, filterOf())
        val planned = reading as? Planned ?: throw AssertionError((reading as Refused).reason)
        val replaced = planned.chunks.flatMap { it.positions }.single { it.at.x == 1 }
        assertEquals(STONE, settle(AIR, replaced.steps).back?.before)

        shared.setImportMark(CoreProtectImport.markOf(shared.importMark(CoreProtectImport.ORIGIN_MARK), "co_block"), 0)
        importOf(db).run()
        assertEquals(2, log.at(1, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).size)
        assertEquals(1, log.entitiesAt(6, 64, 1, 0, Long.MAX_VALUE, 10).rows.size)

        // A later `until` goes on from where the first one stopped, and takes what lay past it.
        importOf(db, until = (t + 3000) * 1000).run()
        assertEquals(Cause.BLK_CP_PLACE, log.at(7, 64, 1, 0, Long.MAX_VALUE, 10, reverse = false).single().cause)

        // Another database, its rowids the same, is refused before it writes a row.
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().execute("UPDATE co_version SET time = ${ORIGIN + 1}")
            c.block(9, t + 4, ALICE, Pos(3, 64, 3), Edit("minecraft:stone", PLACE))
        }
        val other = importOf(db, until = (t + 9000) * 1000).also { it.run() }
        assertTrue(other.outcome.orEmpty().let { it.startsWith("failed") && "another CoreProtect database" in it }, other.outcome)
        assertTrue(log.at(3, 64, 3, 0, Long.MAX_VALUE, 10, reverse = false).isEmpty())
    }

    @Test
    fun `meta Bukkit cannot read is thrown, to be counted as lost`() {
        // As a running server has it: through this alias Bukkit's own reader would log the failure and answer null.
        org.bukkit.configuration.serialization.ConfigurationSerialization.registerClass(
            org.bukkit.craftbukkit.inventory.SerializableMeta::class.java,
        )
        val bytes = ByteArrayOutputStream().also { out ->
            org.bukkit.util.io.BukkitObjectOutputStream(out).use { it.writeObject(listOf(listOf(mapOf("meta-type" to "NO_SUCH_META")))) }
        }.toByteArray()
        assertThrows(Throwable::class.java) { coreProtectMeta(bytes, ItemStack(Items.STONE)) }
    }

    // What Alice put into a chest and took out of it faces the void, so it never counts towards what she holds; the
    // sign she wrote on carries its text, and so does its break, from the snapshot CoreProtect took of it a second
    // early; her chat is marked as CoreProtect's, and her login keeps no password.
    @Test
    fun `containers, a sign's text and chat come over`() {
        val db = fixture { c ->
            c.createStatement().execute("INSERT INTO co_container VALUES ($t, $ALICE, 1, 9, 64, 9, $DIAMOND, 0, 5, NULL, 1, 0)")
            c.createStatement().execute("INSERT INTO co_container VALUES (${t + 1}, $ALICE, 1, 9, 64, 9, $DIAMOND, 0, 2, NULL, 0, 0)")
            c.createStatement().execute("INSERT INTO co_container VALUES (${t + 1}, $HOPPER, 1, 9, 63, 9, $DIAMOND, 0, 1, NULL, 1, 0)")
            val sign = Pos(8, 64, 8)
            c.block(1, t, ALICE, sign, Edit("minecraft:oak_sign", PLACE))
            c.sign(t + 1, PLACE, "hello", "there")
            c.sign(t + 3, BREAK, "hello", "there")
            c.block(2, t + 4, ALICE, sign, Edit("minecraft:oak_sign", BREAK))
            // Written in the second it broke and another went up: on which of the two is unknown, so it is not imported.
            c.block(3, t + 4, ALICE, sign, Edit("minecraft:oak_sign", PLACE))
            c.sign(t + 4, PLACE, "late")
            // A second later only the new sign stands, dyed red (CoreProtect files Bukkit's RGB of the dye), and the text is its.
            c.sign(t + 5, PLACE, "after", color = RED)
            c.createStatement().execute("INSERT INTO co_chat VALUES ($t, $ALICE, 1, 0, 64, 0, 'hi all')")
            c.createStatement().execute("INSERT INTO co_command VALUES ($t, $ALICE, 1, 0, 64, 0, '/login secret')")
            c.createStatement().execute("INSERT INTO co_session VALUES ($t, $ALICE, 1, 0, 64, 0, 1)")
        }

        assertEquals("done", importOf(db).also { it.run() }.outcome)

        val box = shared.holderEntries(Container(world, 9, 64, 9, 0), 0, Long.MAX_VALUE)
        assertEquals(listOf(Cause.CP_CONTAINER_ADD to 5, Cause.CP_CONTAINER_REMOVE to -2), box.map { it.cause to it.qty })
        assertTrue(box.all { it.actor == alice && it.txId < 0 })
        assertEquals(2, shared.actorPage(alice, 0..Long.MAX_VALUE, 10).entries.size)
        assertTrue(shared.holderEntries(Container(world, 9, 63, 9, 0), 0, Long.MAX_VALUE).isEmpty())
        assertTrue(shared.slotBalances(ownHolders(alice), Long.MAX_VALUE).values.all { it.isEmpty() })

        val signRows = log.at(8, 64, 8, 0, Long.MAX_VALUE, 10, reverse = false)
        assertEquals(listOf(Cause.BLK_CP_PLACE, Cause.BLK_CP_SIGN, Cause.BLK_CP_PLACE, Cause.BLK_CP_SIGN), signRows.map { it.cause })
        val after = nbtOf(shared.payload(signRows[3].payloadAfter!!)!!).toString()
        assertTrue("after" in after && "color:\"red\"" in after, after)
        val sign = signRows[1]
        val text = nbtOf(shared.payload(sign.payloadAfter!!)!!).toString()
        assertTrue("hello" in text && "there" in text, text)
        assertNull(sign.payloadBefore)
        assertEquals(text, nbtOf(shared.payload(signRows[2].payloadBefore!!)!!).toString())

        val lines = chat.read(0, Long.MAX_VALUE, 10) { true }
        assertEquals(
            setOf(ChatKind.CP_CHAT to "hi all", ChatKind.CP_COMMAND to "/login", ChatKind.CP_JOIN to ""),
            lines.map { it.kind to it.text }.toSet(),
        )
    }

    // A copy taken off a running server has pages that do not read: the import steps over them, counts what it lost
    // and goes on to the end of the table.
    @Test
    fun `a damaged page is stepped over and counted`() {
        val rows = 4000
        val db = fixture { c ->
            c.autoCommit = false
            c.prepareStatement("INSERT INTO co_chat VALUES (?, $ALICE, 1, 0, 64, 0, ?)").use { insert ->
                for (i in 1..rows) {
                    insert.setLong(1, t)
                    insert.setString(2, "line $i " + "x".repeat(200))
                    insert.addBatch()
                }
                insert.executeBatch()
            }
            c.commit()
        }
        RandomAccessFile(db.toFile(), "rw").use { file ->
            val pages = file.length() / PAGE_SIZE
            file.seek(pages * 2 / 3 * PAGE_SIZE)
            file.write(ByteArray(PAGE_SIZE) { 0x5A })
        }

        val job = importOf(db).also { it.run() }

        assertEquals("done", job.outcome, job.counts.toString())
        val lost = job.counts["co_chat unreadable"]
        val read = chat.read(0, Long.MAX_VALUE, rows) { true }.size
        assertTrue(lost > 0 && read > rows / 2, job.counts.toString())
        assertEquals(rows.toLong(), read + lost, job.counts.toString())
    }

    // Between the command and the beginning the base is read, and nothing ran yet for `/pp import stop` to stop.
    @Test
    fun `an import stopped before it begins does not begin`() {
        val turn = ImportTurn()
        fun ask() = AskedImport("2026-10-14T06:00:00Z", "copy", "co.db").also(turn::ask)
        val job = importOf(dir.resolve("none.db"))
        assertFalse(turn.stop(), "there is none")
        val asked = ask()
        assertTrue(turn.stop())
        assertFalse(turn.begin(asked, job))
        assertNull(turn.last)

        // One that was refused is none to stop either, and the next one begins.
        turn.forget(ask())
        assertFalse(turn.stop())
        assertTrue(turn.begin(ask(), job))
        turn.last!!.second.join(10_000)
        assertFalse(turn.alive)
        assertTrue(job.outcome!!.startsWith("failed"), "${job.outcome}")
    }

    private fun importOf(db: Path, until: Long = this.until) = CoreProtectImport(
        db,
        copy = true,
        until = until,
        journals = ImportJournals(
            ledger = shared,
            chat = chat,
            worldOf = { if (it == "world") world else null },
            logOf = { logs.get(it) },
        ),
        game = ImportGame(ServerRegistries.access, ItemFormCodec(shared.registries, ServerRegistries.access)),
    )

    private fun filterOf() = RowFilter(shared, LookupQuery(), listOf(setOf(alice)), rollback = true)

    // A CoreProtect database with CoreProtect's own tables, its maps filled with what the tests name.
    private fun fixture(fill: (Connection) -> Unit): Path {
        val path = dir.resolve("coreprotect.db")
        DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
            c.createStatement().use { s ->
                for (ddl in DDL) s.execute(ddl)
                s.execute("INSERT INTO co_version VALUES ($ORIGIN, '2.24.0')")
                s.execute("INSERT INTO co_world VALUES (1, 'world')")
                s.execute("INSERT INTO co_user VALUES ($ALICE, 0, 'Alice', '$alice')")
                s.execute("INSERT INTO co_user VALUES ($TNT, 0, '#tnt', NULL)")
                s.execute("INSERT INTO co_user VALUES ($WATER, 0, '#water', NULL)")
                s.execute("INSERT INTO co_user VALUES ($HOPPER, 0, '#hopper', NULL)")
                s.execute("INSERT INTO co_entity_map VALUES (1, 'sheep')")
                s.execute("INSERT INTO co_material_map VALUES ($DIAMOND, 'minecraft:diamond')")
            }
            fill(c)
            if (!c.autoCommit) c.commit()
        }
        return path
    }

    private val materials = HashMap<String, Int>()
    private val properties = HashMap<String, Int>()

    private class Pos(val x: Int, val y: Int, val z: Int)

    /** What a `co_block` row did: [material] put in or taken out ([PLACE], [BREAK]), with the block's property strings. */
    private class Edit(val material: String, val action: Int, val properties: List<String> = emptyList())

    private fun Connection.block(rowid: Long, time: Long, user: Int, at: Pos, edit: Edit) {
        val type = materials.getOrPut(edit.material) {
            (materials.size + 100).also { createStatement().execute("INSERT INTO co_material_map VALUES ($it, '${edit.material}')") }
        }
        val ids = edit.properties.map { p ->
            properties.getOrPut(p) {
                (properties.size + 1).also { createStatement().execute("INSERT INTO co_blockdata_map VALUES ($it, '$p')") }
            }
        }
        prepareStatement(
            "INSERT INTO co_block (rowid, time, user, wid, x, y, z, type, data, meta, blockdata, action, rolled_back) " +
                "VALUES (?, ?, ?, 1, ?, ?, ?, ?, 0, NULL, ?, ?, 0)",
        ).use {
            it.setLong(1, rowid)
            it.setLong(2, time)
            it.setInt(3, user)
            it.setInt(4, at.x)
            it.setInt(5, at.y)
            it.setInt(6, at.z)
            it.setInt(7, type)
            it.setBytes(8, ids.takeIf { l -> l.isNotEmpty() }?.joinToString(",")?.toByteArray())
            it.setInt(9, edit.action)
            it.executeUpdate()
        }
    }

    // A sign at (8, 64, 8) with up to four lines written on its front; the back has none.
    private fun Connection.sign(time: Long, action: Int, vararg lines: String, color: Int = SIGN_BLACK) {
        val front = (lines.toList() + List(4 - lines.size) { "" }).joinToString(", ") { "'$it'" }
        createStatement().execute(
            "INSERT INTO co_sign VALUES ($time, $ALICE, 1, 8, 64, 8, $action, $color, $SIGN_BLACK, 1, 0, 0, " +
                "$front, NULL, NULL, NULL, NULL)",
        )
    }

    private companion object {
        const val ALICE = 1
        const val TNT = 2
        const val WATER = 3
        const val HOPPER = 4
        const val DIAMOND = 7
        const val PAGE_SIZE = 4096
        const val ORIGIN = 1_783_226_854L

        // CoreProtect's `action` of a block row and of a sign row.
        const val BREAK = 0
        const val PLACE = 1

        // The RGB of the dyes as Bukkit gives it.
        const val SIGN_BLACK = 1908001
        const val RED = 11546150

        const val STAMP = "time INTEGER, user INTEGER, wid INTEGER, x INTEGER, y INTEGER, z INTEGER"

        // CoreProtect's SQLite tables as `Database.createDatabaseTables` makes them, the ones an import reads.
        val DDL = listOf(
            "CREATE TABLE co_block ($STAMP, type INTEGER, data INTEGER, meta BLOB, blockdata BLOB, action INTEGER, rolled_back INTEGER)",
            "CREATE INDEX block_index ON co_block(wid,x,z,time)",
            "CREATE TABLE co_container ($STAMP, type INTEGER, data INTEGER, amount INTEGER, metadata BLOB, " +
                "action INTEGER, rolled_back INTEGER)",
            "CREATE TABLE co_sign ($STAMP, action INTEGER, color INTEGER, color_secondary INTEGER, data INTEGER, " +
                "waxed INTEGER, face INTEGER, line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, " +
                "line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT)",
            "CREATE INDEX sign_index ON co_sign(wid,x,z,time)",
            "CREATE TABLE co_chat ($STAMP, message TEXT)",
            "CREATE TABLE co_command ($STAMP, message TEXT)",
            "CREATE TABLE co_session ($STAMP, action INTEGER)",
            "CREATE TABLE co_user (id INTEGER PRIMARY KEY ASC, time INTEGER, user TEXT, uuid TEXT)",
            "CREATE TABLE co_world (id INTEGER, world TEXT)",
            "CREATE TABLE co_version (time INTEGER, version TEXT)",
            "CREATE TABLE co_material_map (id INTEGER, material TEXT)",
            "CREATE TABLE co_blockdata_map (id INTEGER, data TEXT)",
            "CREATE TABLE co_entity_map (id INTEGER, entity TEXT)",
        )
    }
}
