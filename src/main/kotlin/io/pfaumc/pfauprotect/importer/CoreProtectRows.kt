package io.pfaumc.pfauprotect.importer

import java.sql.ResultSet
import java.util.UUID

private const val MILLIS_PER_SECOND = 1000L

/** What CoreProtect's `action` column holds, in the block and sign tables. */
internal object CpAction {
    const val BREAK = 0
    const val PLACE = 1
    const val KILL = 3
}

/** Reads a row's columns left to right, in the order the SELECT lists them; the rowid comes first. */
internal class RowReader(private val row: ResultSet) {
    private var column = 0

    fun int(): Int = row.getInt(++column)

    fun long(): Long = row.getLong(++column)

    fun string(): String? = row.getString(++column)

    /** A column that is never null in CoreProtect's own tables: a null there fails the import. */
    fun name(): String = row.getString(++column)

    fun bytes(): ByteArray? = row.getBytes(++column)

    fun utf8(): String? = bytes()?.toString(Charsets.UTF_8)
}

/** The columns every table the import walks starts with, after the rowid. */
internal open class CpRow(row: RowReader) {
    val rowid = row.long()
    val time = row.long()
    val user = row.int()
    val wid = row.int()
    val x = row.int()
    val y = row.int()
    val z = row.int()

    val millis: Long get() = time * MILLIS_PER_SECOND

    fun samePlace(other: CpRow) = x == other.x && y == other.y && z == other.z
}

internal class CpBlock(row: RowReader) : CpRow(row) {
    val type = row.int()
    val blockdata = row.utf8()
    val action = row.int()
    val rolledBack = row.int()

    /** One user's rows of one second in one world are one event: an explosion, a replace. */
    fun sameEvent(other: CpBlock) = user == other.user && time == other.time && wid == other.wid

    companion object {
        const val COLUMNS = "time, user, wid, x, y, z, type, blockdata, action, rolled_back"
    }
}

/** One face of a sign: its four lines, the dye's colour as Bukkit has it, whether it glows. */
internal class CpSignSide(val lines: List<String?>, val color: Int, val glowing: Boolean)

internal class CpSign(row: RowReader) : CpRow(row) {
    val action = row.int()
    private val color = row.int()
    private val colorBack = row.int()
    private val glow = row.int()
    val waxed = row.int() != 0
    private val lines = List(SIDE_LINES * 2) { row.string() }

    val front = CpSignSide(lines.subList(0, SIDE_LINES), color, glow and GLOW_FRONT != 0)
    val back = CpSignSide(lines.subList(SIDE_LINES, SIDE_LINES * 2), colorBack, glow and GLOW_BACK != 0)

    companion object {
        private const val SIDE_LINES = 4
        private const val GLOW_FRONT = 1
        private const val GLOW_BACK = 2

        const val COLUMNS = "time, user, wid, x, y, z, action, color, color_secondary, data, waxed, " +
            "line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8"
    }
}

internal class CpItem(row: RowReader) : CpRow(row) {
    val type = row.int()
    val amount = row.int()
    val metadata = row.bytes()
    val action = row.int()
    val rolledBack = row.int()

    companion object {
        const val ADD = 1
        const val COLUMNS = "time, user, wid, x, y, z, type, amount, metadata, action, rolled_back"
    }
}

/** A line of `co_chat` or `co_command`. */
internal class CpMessage(row: RowReader) : CpRow(row) {
    val text = row.string().orEmpty()

    companion object {
        const val COLUMNS = "time, user, wid, x, y, z, message"
    }
}

internal class CpSession(row: RowReader) : CpRow(row) {
    val joined = row.int() == JOIN

    companion object {
        private const val JOIN = 1
        const val COLUMNS = "time, user, wid, x, y, z, action"
    }
}

internal class CpUser(val name: String, val uuid: UUID?) {
    // `#tnt`, `#piston`, `#water`: what CoreProtect files under a name that is nobody's.
    val agent = name.startsWith("#")

    /** Whose doing it was: nobody for an agent. */
    val actor: UUID? = if (agent) null else uuid

    /** An agent, or a player CoreProtect knew the UUID of. */
    val known: Boolean get() = agent || uuid != null
}
