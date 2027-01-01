package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.attribution.blockOf
import io.pfaumc.pfauprotect.attribution.nameOf
import io.pfaumc.pfauprotect.capture.block.BlockDestructionListener
import io.pfaumc.pfauprotect.capture.block.lootWaitsIn
import io.pfaumc.pfauprotect.capture.block.movedTo
import io.pfaumc.pfauprotect.capture.block.partnerFace
import io.pfaumc.pfauprotect.capture.block.potted
import io.pfaumc.pfauprotect.capture.block.tableIn
import io.pfaumc.pfauprotect.capture.entity.VOLATILE
import io.pfaumc.pfauprotect.capture.entity.changedBetween
import io.pfaumc.pfauprotect.capture.entity.commandedKeys
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.command.namesUser
import io.pfaumc.pfauprotect.command.stateName
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.model.ownHolders
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.Box
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.Steps
import net.minecraft.commands.arguments.blocks.BlockStateParser
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.Item
import java.util.UUID
import kotlin.math.abs

// Rows one rollback may undo, per plane: those its filter keeps. A place with more of them in the window is
// more than one rollback should undo, and it is refused rather than cut. Other players' rows, which it only
// reads to see what stops it, do not count.
internal const val MAX_ROLLBACK_ROWS = 100_000

// How many entries one plane's walk may step over in all. Around a place: every entry of the window in the
// chunks the box touches, inside the box or not. At positions: a position's rows are keyed before time, so
// a window costs its whole history.
internal const val WALK_BUDGET = 2_000_000

// The entity rows that say what an entity was before: the rest only mark an event at a place.
private val STORIES = setOf(EntityKind.REMOVED, EntityKind.CREATED, EntityKind.CHANGED, EntityKind.MOVED)

// What the world does by itself, under rows nobody answers for: grass taking the dirt a griefer put down,
// his fire going out, his lava running on. A rollback walks past them on a position it undoes, and past
// what an earlier rollback did there, which is no later change either; a player's row and a command's
// still stop it.
private val NATURE = setOf(
    Cause.BLK_GROW, Cause.BLK_FADE, Cause.BLK_FORM, Cause.BLK_LEAF_DECAY, Cause.BLK_SCULK,
    Cause.BLK_FIRE_BURN, Cause.BLK_FIRE_SPREAD, Cause.BLK_FIREBALL, Cause.BLK_LIQUID_DESTROY, Cause.BLK_LIQUID_FORM,
    Cause.BLK_CP_FIRE,
)

// A storm's fire is nature too, for all that it names the bolt.
private fun passable(row: BlockRow) = row.cause == Cause.ROLLBACK || (row.actor == null || row.actor == LIGHTNING) && row.cause in NATURE

// How far a position is read past the window's ends for what it held before the players a rollback names first touched
// it, and who changed it last: a few rows tell nearly always, a farm's plot or a door somebody plays with take more.
internal val WALKS = listOf(64, 4096)

private val PISTONS = setOf(Cause.BLK_PISTON_EXTEND, Cause.BLK_PISTON_RETRACT, Cause.BLK_CP_PISTON)

/**
 * The row whose `before` a position held before the players a rollback names first touched it, of its rows older
 * than the window, newest first: back over their rows and past nature and earlier rollbacks, as far as somebody
 * else's row. Null where the rollback undoes rollbacks, which have no such beginning.
 */
internal fun originOf(older: List<BlockRow?>, keepsRow: (BlockRow) -> Boolean): BlockRow? {
    var origin: BlockRow? = null
    for (row in older) {
        // A row that cannot be read may be anybody's: no beginning is known past it, and the position is
        // rolled back as the window has it.
        if (row == null || keepsRow(row) && row.cause == Cause.ROLLBACK) return null
        if (keepsRow(row)) origin = row else if (!passable(row)) break
    }
    return origin
}

private val ROW_ORDER = compareBy<BlockRow> { it.eventId }.thenBy { it.ordinal }
internal val ENTITY_ROW_ORDER = compareBy<EntityRow> { it.eventId }.thenBy { it.ordinal }

internal val BlockRow.spot get() = Triple(x, y, z)

// What sets dynamite off rather than breaking it: a blast or a fire.
private val PRIMING = Action.EXPLOSION.causes + Action.FIRE.causes

/**
 * Dynamite a blast or a fire took was lit and went off; set again where it stood, beside the fire or the
 * trap that lit it, it goes off a second time. It is not put back; the crater around it is, and what stood there before it.
 */
internal fun primed(row: BlockRow, before: String): Boolean = row.cause in PRIMING && nameOf(before) == BlockDestructionListener.TNT

// What dies to dirt under a block put on it.
private val TURFS = setOf("minecraft:grass_block", "minecraft:dirt_path", "minecraft:mycelium", "minecraft:podzol", "minecraft:farmland")

/**
 * The rows of nature and of earlier rollbacks a rollback walks past: at a position it undoes, and after
 * the first of its rows there. What grew before that is part of what the position goes back to.
 *
 * `turf` says whether a fade row is one of [TURFS] dying under what stands on it, not a fire going out.
 */
internal fun passedBy(kept: List<BlockRow>, nature: List<BlockRow>, turf: (BlockRow) -> Boolean): List<BlockRow> =
    PassedBy(kept, nature).rows(turf)

private class PassedBy(kept: List<BlockRow>, private val nature: List<BlockRow>) {
    private val first = kept.groupBy { it.spot }.mapValues { (_, rows) -> rows.minWith(ROW_ORDER) }

    // What the world did after an earlier rollback had put the position back (grass under a restored wall
    // going to dirt) is the world's, not part of the grief, and is not walked past.
    private val undone = (kept + nature).filter { it.cause == Cause.ROLLBACK }.groupBy { it.spot }
        .mapValues { (_, rows) -> rows.maxWith(ROW_ORDER) }

    fun rows(turf: (BlockRow) -> Boolean): List<BlockRow> {
        val passed = nature.filterTo(LinkedHashSet()) { row ->
            beforeUndone(row, row.spot) && (after(row, row.spot) || diedUnder(row, turf))
        }
        // What grew out of a planting the rollback takes away goes with it: the rest of a tree its sapling
        // turned into, in the same event, and a stalk of bamboo, cactus or cane above it, block by block.
        val grew = passed.filter { it.cause == Cause.BLK_GROW }.mapTo(HashSet()) { it.eventId }
        nature.filterTo(passed) { it.cause == Cause.BLK_GROW && it.eventId in grew && beforeUndone(it, it.spot) }
        addStalks(passed)
        return passed.toList()
    }

    private fun addStalks(passed: MutableSet<BlockRow>) {
        val reached = (first.keys + passed.map { it.spot }).toHashSet()
        for (row in nature.filter { it.cause == Cause.BLK_GROW }.sortedBy { it.y }) {
            val below = Triple(row.x, row.y - 1, row.z)
            val plantedBefore = below in first && !after(row, below)
            if (below in reached && !plantedBefore && beforeUndone(row, row.spot)) {
                passed += row
                reached += row.spot
            }
        }
    }

    // Grass or a path gone to dirt under a block the rollback takes away went because of that block, and
    // comes back with its going: it would otherwise stay dirt under the air the griefer left.
    private fun diedUnder(row: BlockRow, turf: (BlockRow) -> Boolean): Boolean {
        val above = Triple(row.x, row.y + 1, row.z)
        return row.cause == Cause.BLK_FADE && turf(row) && after(row, above) && beforeUndone(row, above)
    }

    private fun after(row: BlockRow, at: Triple<Int, Int, Int>) = first[at]?.let { ROW_ORDER.compare(row, it) > 0 } == true

    private fun beforeUndone(row: BlockRow, at: Triple<Int, Int, Int>) =
        row.cause == Cause.ROLLBACK || undone[at]?.let { ROW_ORDER.compare(row, it) < 0 } != false
}

// How far apart the entity row and the slot's change of one bucketing can be: the pass that books the
// slot runs a tick or so after the event that writes the row.
private const val BUCKETING_MILLIS = 5_000L

// Changes of an entity that no hand made.
private val NOT_BY_HAND = setOf(Cause.ROLLBACK, Cause.ENTITY_COMMAND)

// What falls out of an entity is written a moment before or after the row that says it went.
private const val GOING_MILLIS = 50L

/** The change of bucket that took this mob up, from the slots of the player the row names. */
internal fun bucketOf(ledger: RocksItemLog, row: EntityRow): Bucketed? {
    if (row.kind != EntityKind.REMOVED || row.cause != Cause.BUCKET_CAPTURE_MOB) return null
    val player = row.actor ?: return null
    // The slot never enters the key: slot 0 reads every slot of its kind. Two mobs bucketed within the window
    // are told apart by time: the change nearest the row is the one that took this one.
    val rows = listOf(PlayerInv(player, 0), PlayerEquip(player, 0)).flatMap {
        ledger.holderEntries(it, row.timestamp - BUCKETING_MILLIS, row.timestamp + BUCKETING_MILLIS, limit = 100)
    }.filter { it.cause == Cause.BUCKET_CAPTURE_MOB }
    val change = rows.groupBy { it.txId }.values
        .filter { tx -> tx.any { it.qty > 0 } && tx.any { it.qty < 0 } }
        .minByOrNull { tx -> abs(tx.first().timestamp - row.timestamp) } ?: return null
    val (full, empty) = change.partition { it.qty > 0 }
    return Bucketed(player, full.first().itemFormId, empty.first().itemFormId, row.uuid, change.first().timestamp)
}

// Which plane's history a refused read had too much of.
internal enum class History(val phrase: Phrase) {
    BLOCK(
        Phrase(
            "that window holds more block history than one rollback reads; narrow the radius or the time",
            "в этом окне больше истории блоков, чем читает один откат; сузь радиус или время",
        ),
    ),
    ITEM(
        Phrase(
            "that window holds more item history than one rollback reads; narrow the radius or the time",
            "в этом окне больше истории предметов, чем читает один откат; сузь радиус или время",
        ),
    ),
    ENTITY(
        Phrase(
            "that window holds more entity history than one rollback reads; narrow the radius or the time",
            "в этом окне больше истории сущностей, чем читает один откат; сузь радиус или время",
        ),
    ),
}

internal fun tooMany(positions: Int) = Refused(
    Phrase(
        "$positions positions changed in that window, more than the ${Settings.maxRollbackPositions} one rollback " +
            "may write; narrow the radius or the time",
        "за это окно изменилось позиций: $positions, а один откат записывает не больше " +
            "${Settings.maxRollbackPositions}; сузь радиус или время",
    ),
    positions,
)

private fun closed() = refused(Phrase("the block history of this world is not open", "журнал блоков этого мира не открыт"))

// What the admin is told names the plane; the log under `/pp debug` names the limit.
internal fun tooMuch(what: History, limit: String): Refused {
    Debug.log { "  refused: ${what.name.lowercase()} history over the $limit" }
    return Refused(what.phrase)
}

internal fun unreadable(count: Int) = refused(
    Phrase(
        "$count rows in that window could not be read by this build, and a rollback over part of the " +
            "history would put back part of the place; nothing was done",
        "строк в этом окне, которые эта сборка не смогла прочитать: $count; откат по части истории вернул бы " +
            "место лишь отчасти, ничего не сделано",
    ),
)

private fun refused(phrase: Phrase): Refused {
    Debug.log { "  refused: ${phrase.en}" }
    return Refused(phrase)
}

private val ON_PLACE = setOf(Cause.CONTAINER_PLACE_UNPACK)
private val ON_BREAK = setOf(Cause.BLOCK_DROP, Cause.CONTAINER_BREAK_DROP, Cause.CONTAINER_BREAK_PACK)

// The commands whose items fall out of the blocks they break.
private val BREAKING = setOf(Cause.CMD_SETBLOCK_FILL_FILL, Cause.CMD_CLONE_CONTAINER)

// Where a posting's place is in the world: its holder's own, or for a pile the spot it was made at.
internal val LedgerEntry.standsAt get() = holder.block ?: spot

// A break's own block row is written at once, what it moved out of the slots at the end of the tick.
private const val CARRIED_LAG_MILLIS = 1_000L

/** When what a rollback undoes was done: within [own], and what earlier rollbacks did within [all]. */
internal class Within(val all: LongRange, val own: LongRange = all) {
    fun takes(cause: Cause, at: Long) = cause == Cause.ROLLBACK || at in own
}

// What one rollback asks of one world.
private class WorldRead(
    val world: UUID,
    val logs: BlockLogs,
    val log: BlockLog,
    val within: Within,
    val keeps: RowFilter,
) {
    val fromTs: Long get() = within.all.first
    val toTs: Long get() = within.all.last
}

// The rows of one rollback's read, gathered window by window against one walk budget: the rows it undoes (those
// it keeps, except a liquid's flow), the nature it walks past, the changes somebody else made, and the postings.
private class Collected(val asked: WorldRead) {
    private val keeps = asked.keeps
    val rows = ArrayList<BlockRow>()
    val nature = ArrayList<BlockRow>()
    val foreign = ArrayList<BlockRow>()

    // An item row carries no event of its own: one event's are those at the places the event changed, whatever else is asked.
    val spots: MutableSet<Triple<Int, Int, Int>>? = keeps.event?.let { HashSet() }
    val entityRows = ArrayList<EntityRow>()

    // Every entity's appearance in the window, whatever the filter keeps: what was not there when it opened.
    val created = ArrayList<EntityRow>()

    // Every setting back of an entity by an earlier rollback, likewise.
    val setBack = ArrayList<EntityRow>()
    val slots = ArrayList<LedgerEntry>()

    // Of the slots' postings, those that go with an entity undone here, wherever and whatever else is asked.
    private val alongside = HashSet<PostingRef>()
    val losses = ArrayList<LedgerEntry>()

    /** What commands made on the ground. */
    val births = ArrayList<LedgerEntry>()
    var unreadable = 0
    var budget = WALK_BUDGET
        private set

    // Who changed which block, when, and whether by placing it, by the rows kept.
    private val movers = HashMap<Pair<Triple<Int, Int, Int>, UUID?>, MutableList<Pair<Long, Boolean>>>()

    /** The plane whose walk ran out of budget, which refuses the rollback, or null; the entity walk gets what is left. */
    fun collect(at: WorldBlock): History? {
        val window = asked.log.windowAt(at.x, at.y, at.z, asked.fromTs, asked.toTs, budget)
        if (!window.complete) return History.BLOCK
        budget -= window.walked
        val entities = asked.log.entitiesAt(at.x, at.y, at.z, asked.fromTs, asked.toTs, budget)
        if (entities.complete) {
            budget -= entities.walked
            add(window.rows, entities.rows, window.unreadable + entities.unreadable)
        }
        return History.ENTITY.takeIf { !entities.complete }
    }

    fun add(allBlocks: List<BlockRow>, allEntities: List<EntityRow>, unreadable: Int) {
        this.unreadable += unreadable
        val blocks = allBlocks.filter { asked.within.takes(it.cause, it.timestamp) }
        val entities = allEntities.filter { asked.within.takes(it.cause, it.timestamp) }
        spots?.addAll(blocks.filter { it.eventId == keeps.event }.map { it.spot })
        spots?.addAll(entities.filter { it.eventId == keeps.event }.map { Triple(it.x, it.y, it.z) })
        for (row in blocks) when {
            keeps.keeps(row) -> if (row.cause != Cause.BLK_LIQUID_FLOW) {
                rows += row
                val placing = row.cause == Cause.BLK_PLAYER_PLACE || row.cause == Cause.BLK_CREATIVE_PLACE
                // A page turned or a text rewritten moved nothing: what a break in the same second did is the break's.
                if (row.stateBefore != row.stateAfter) movers.getOrPut(row.spot to row.actor) { ArrayList() } += row.timestamp to placing
            }
            passable(row) -> nature += row
            else -> foreign += row
        }
        // A kill CoreProtect knew of came with no NBT to bring the mob back from: it is there to be looked up,
        // and a rollback over it goes on with the rest rather than refusing, or counting, a row it could never undo.
        entities.filterTo(entityRows) { keeps.keeps(it) && it.cause != Cause.CP_ENTITY_KILLED }
        // A rollback's own bringing back is nobody's placing: a frame it put back and the griefer blew up again comes back.
        entities.filterTo(created) { it.kind == EntityKind.CREATED && it.cause != Cause.ROLLBACK }
        entities.filterTo(setBack) { it.kind == EntityKind.CHANGED && it.cause == Cause.ROLLBACK }
    }

    /** What a plan of so many [steps] of blocks and [postings] comes to. */
    fun counted(steps: Int, postings: Int) = Counts(steps + entityRows.size, postings, rows.size, entityRows.size)

    // Of the postings of a position itself only what it gave up is wanted.
    fun addItems(entries: List<LedgerEntry>, unreadable: Int) {
        this.unreadable += unreadable
        for (entry in entries.filter { asked.within.takes(it.cause, it.timestamp) }) when {
            entry.holder is Container -> slots += entry
            entry.commanded -> births += entry
            entry.qty < 0 -> losses += entry
        }
    }

    fun addAlongside(entries: List<LedgerEntry>) {
        val read = slots.mapTo(HashSet()) { it.ref }
        entries.filterTo(slots) { alongside.add(it.ref) && it.ref !in read }
    }

    fun goesAlong(entry: LedgerEntry): Boolean = entry.ref in alongside

    // What a block's own break or placing moved, the block itself and its slots, goes back with the block
    // whatever words narrowed the rollback to blocks: `action:block` put a griefed shulker box back empty, and
    // left the box the griefer carried off full. Only a kept row's own: same place, same player, same moment, a
    // placing's unpacking with the placing and a break's drops with the break.
    fun keeps(entry: LedgerEntry): Boolean = keeps.keeps(entry) || when (entry.cause) {
        in ON_PLACE -> carried(entry, placing = true)
        in ON_BREAK -> carried(entry, placing = false)
        else -> entry.commandBorn && carried(entry, placing = false)
    }

    private fun carried(entry: LedgerEntry, placing: Boolean): Boolean {
        val at = entry.standsAt ?: return false
        return movers[Triple(at.x, at.y, at.z) to entry.actor].orEmpty()
            .any { (ts, placed) -> placed == placing && abs(entry.timestamp - ts) <= CARRIED_LAG_MILLIS }
    }

    // Dynamite whose placing the words left out leads nowhere: what its setter had broken there goes back without it.
    fun litTheirOwn(rows: List<BlockRow>, name: (Int) -> String): Set<BlockRow> {
        val lit = rows.filter { primed(it, name(it.stateBefore)) }
        val spots = lit.mapTo(HashSet()) { it.spot }
        val set = foreign.filter { it.spot in spots && name(it.stateAfter) == BlockDestructionListener.TNT }
            .groupBy({ it.spot }, { it.actor })
        return lit.filterTo(HashSet()) { row -> set[row.spot].orEmpty().any { it != null && (it == row.actor || keeps.names(it)) } }
    }

    // Each position's reads are capped on their own, so the sums are held to the cap here as around a place.
    fun overCap(): Refused? = when {
        rows.size + slots.size + births.size > MAX_ROLLBACK_ROWS ->
            tooMuch(if (slots.size + births.size > rows.size) History.ITEM else History.BLOCK, "rows cap $MAX_ROLLBACK_ROWS")
        entityRows.size > MAX_ROLLBACK_ROWS -> tooMuch(History.ENTITY, "entity rows cap $MAX_ROLLBACK_ROWS")
        losses.size > MAX_ROLLBACK_ROWS -> tooMuch(History.ITEM, "item rows cap $MAX_ROLLBACK_ROWS")
        else -> null
    }
}

/**
 * Reads what a rollback would undo: the block rows and the container postings in the window that the
 * filter keeps, grouped by position and by chunk. Everything the read could not see — a row it could not
 * decode, a walk that ran out of budget, a state or a payload the ledger cannot name — refuses the whole
 * rollback, because going ahead over part of the history puts back part of the place and calls it done.
 */
class RollbackReader(
    private val ledger: RocksItemLog,
    private val blocks: BlockLogs,
    // One of a slot posting's item as it was at the posting's moment: form, damage, timestamp.
    private val itemOf: (ByteArray, Int?, Long) -> Made? = { _, _, _ -> null },
    // The form a plain item goes by in the ledger, for a plant taken out of a flower pot.
    private val formOf: (Item) -> Long? = { null },
) {
    internal fun around(world: UUID, box: Box, fromTs: Long, toTs: Long, keeps: RowFilter): Reading {
        val log = blocks.get(world) ?: return closed()
        Debug.log { "rollback read of $world in $box, window $fromTs..$toTs" }
        val read = Collected(WorldRead(world, blocks, log, Within(fromTs..toTs), keeps))
        return blocksIn(box, read) ?: itemsIn(box, read) ?: planOf(read)
    }

    private fun blocksIn(box: Box, read: Collected): Refused? {
        val asked = read.asked
        // Other players' rows come too, to see what stops it, and a liquid's flow, which it never undoes; only the
        // rows it undoes count against the cap.
        val steps = Steps(WALK_BUDGET)
        val found = asked.log.windowInBox(box, asked.fromTs, asked.toTs, MAX_ROLLBACK_ROWS, steps) { row ->
            if (row is BlockRow) row.cause != Cause.BLK_LIQUID_FLOW && asked.keeps.keeps(row) else asked.keeps.keeps(row as EntityRow)
        }
        read.add(found.blocks, found.entities, found.unreadable)
        Debug.log {
            "  block plane: ${found.blocks.size} block and ${found.entities.size} entity rows in the window and the box; " +
                "kept ${read.rows.size} block and ${read.entityRows.size} entity rows, nature ${read.nature.size}, " +
                "others' ${read.foreign.size}, unreadable ${found.unreadable}; complete ${found.complete}, " +
                "steps ${steps.used} of $WALK_BUDGET${if (steps.ranOut) " (ran out)" else ""}"
        }
        return when {
            found.complete -> null
            // A base closed under the read answers incomplete without a step taken.
            steps.used == 0 -> closed()
            else -> tooMuch(History.BLOCK, if (steps.ranOut) "block walk budget" else "block rows cap $MAX_ROLLBACK_ROWS")
        }
    }

    private fun itemsIn(box: Box, read: Collected): Refused? {
        val asked = read.asked
        val steps = Steps(WALK_BUDGET)
        val page = ledger.boxPage(asked.world, box, asked.fromTs, asked.toTs, MAX_ROLLBACK_ROWS, steps) {
            // A player's drop or pickup comes with the box too, through its spot; filtered here so it neither
            // counts against the row cap nor the walk budget.
            (it.holder is Container || it.holder is WorldBlock || it.commanded) && read.keeps(it)
        }
        Debug.log {
            "  item plane: kept ${page.entries.size} postings, unreadable ${page.unreadable}; complete ${page.complete}, " +
                "steps ${steps.used} of $WALK_BUDGET${if (steps.ranOut) " (ran out)" else ""}"
        }
        if (!page.complete) return tooMuch(History.ITEM, if (steps.ranOut) "item walk budget" else "item rows cap $MAX_ROLLBACK_ROWS")
        read.addItems(page.entries, page.unreadable)
        return null
    }

    /**
     * What a rollback would undo at these positions of one world, read position by position, and what the players made on its
     * ground by commands: all over it, or where [halves] of what stands across an edge are read, only there.
     */
    internal fun at(world: UUID, positions: Set<WorldBlock>, within: Within, keeps: RowFilter, halves: Boolean = false): Reading {
        val log = blocks.get(world) ?: return closed()
        if (positions.size > Settings.maxRollbackPositions) return tooMany(positions.size)
        Debug.log { "rollback read at ${positions.size} positions of $world, window ${within.all}" }
        val read = Collected(WorldRead(world, blocks, log, within, keeps))
        val refusal = positions.firstNotNullOfOrNull { at ->
            val ranOut = read.collect(at)?.let { tooMuch(it, "walk budget $WALK_BUDGET at ${at.x} ${at.y} ${at.z}") }
            ranOut ?: itemsAt(at, read) ?: read.overCap()
        } ?: bornOf(read, positions.takeIf { halves }) ?: read.overCap()
        if (refusal != null) return refusal
        Debug.log {
            "  kept ${read.rows.size} block and ${read.entityRows.size} entity rows, ${read.slots.size} slot postings, " +
                "${read.losses.size} losses; nature ${read.nature.size}, others' ${read.foreign.size}, unreadable ${read.unreadable}, " +
                "steps ${WALK_BUDGET - read.budget} of $WALK_BUDGET"
        }
        return planOf(read)
    }

    private fun itemsAt(at: WorldBlock, read: Collected): Refused? {
        for (holder in listOf(Container(at.world, at.x, at.y, at.z, 0), at)) {
            val page = ledger.holderPage(holder, read.asked.fromTs, read.asked.toTs, limit = MAX_ROLLBACK_ROWS)
            if (!page.complete) return tooMuch(History.ITEM, "item rows cap $MAX_ROLLBACK_ROWS of $holder")
            read.addItems(page.entries.filter(read::keeps), page.unreadable)
        }
        return null
    }

    // By who ran the command, as the positions of a rollback without a radius are found: a pile is under no position.
    // [only] what fell there, where that alone is asked for.
    private fun bornOf(read: Collected, only: Set<WorldBlock>?): Refused? {
        val asked = read.asked
        for (player in asked.keeps.players) {
            val page = ledger.actorPage(player, asked.fromTs..asked.toTs, MAX_ROLLBACK_ROWS, {
                it.commanded && it.spot?.world == asked.world && (only == null || it.spot in only) && read.keeps(it)
            })
            if (!page.complete) return tooMuch(History.ITEM, "item rows cap $MAX_ROLLBACK_ROWS of what $player made by command")
            read.addItems(page.entries, page.unreadable)
        }
        return null
    }

    /**
     * Where the players' rows in the window stand, world by world: the block plane's index of rows by
     * actor, the positions they traded items with — the far ends of the rows under their own slots — and
     * the containers they threw out of, which only the ledger's actor index leads to.
     * Only worlds whose history is open are seen; a world that is not loaded cannot be rolled back.
     */
    fun touchedBy(users: Set<UUID>, fromTs: Long, toTs: Long): Map<UUID, Set<WorldBlock>>? {
        val touched = HashMap<UUID, MutableSet<WorldBlock>>()
        for (user in users) {
            val spots = changedBy(user, fromTs, toTs)?.let { changed -> tradedBy(user, fromTs, toTs)?.let { changed + it } }
            if (spots == null) return null
            for (at in spots) if (blocks.get(at.world) != null) touched.getOrPut(at.world) { HashSet() } += at
        }
        return touched
    }

    private fun changedBy(user: UUID, fromTs: Long, toTs: Long): List<WorldBlock>? {
        val found = blocks.worlds.mapNotNull { world ->
            blocks.get(world)?.touchedBy(user, fromTs, toTs, MAX_ROLLBACK_ROWS)?.let { world to it }
        }
        if (found.any { (_, touches) -> !touches.complete }) return null
        return found.flatMap { (world, touches) -> touches.positions.map { (x, y, z) -> WorldBlock(world, x, y, z) } }
    }

    private fun tradedBy(user: UUID, fromTs: Long, toTs: Long): List<WorldBlock>? {
        val ends = ArrayList<WorldBlock>()
        for (holder in ownHolders(user)) {
            val page = ledger.holderPage(holder, fromTs, toTs, limit = MAX_ROLLBACK_ROWS)
            if (!page.complete || page.unreadable > 0) return null
            page.entries.mapNotNullTo(ends) { it.counterparty.block }
        }
        val thrown = ledger.actorPage(user, fromTs..toTs, MAX_ROLLBACK_ROWS).takeIf { it.complete && it.unreadable == 0 }
        return thrown?.entries?.mapNotNullTo(ends) { it.standsAt }
    }

    /**
     * How many of the positions a rollback of these players would undo already stood as one of them had
     * left it when the window opened. Each goes back to that, which may be their own lava or their own
     * dirt: the window starts in the middle of what they did there, and only the admin can say whether a
     * longer one is what was meant.
     */
    fun leftByThemBefore(plans: List<Planned>, users: Set<UUID>, fromTs: Long): Int = plans.sumOf { plan ->
        val log = blocks.get(plan.world) ?: return@sumOf 0
        plan.chunks.flatMap { it.positions }.filter { it.steps.isNotEmpty() }.count { position ->
            val row = log.standingBefore(position.at.x, position.at.y, position.at.z, fromTs)
            row != null && row.cause != Cause.ROLLBACK && row.actor?.let { it in users } == true
        }
    }

    private fun planOf(read: Collected): Reading {
        if (read.unreadable > 0) return unreadable(read.unreadable)
        val dispensed = Dispensed(ledger, read.asked.world)
        read.addAlongside(dispensed.with(read.entityRows))
        return dispensed.refused ?: Planner(ledger, itemOf, formOf, read).plan(Neighbourhood(ledger, read))
    }
}

/**
 * A block somebody a rollback does not name put at a position: it is theirs, also where it is the same one. [last], the
 * players did nothing there after it; otherwise what they did before it is not to be undone through it.
 */
private class Others(val row: BlockRow, val last: Boolean)

/** What stood at the positions of one read before the players' work there, and which of them somebody else took since. */
private class Neighbourhood(private val ledger: RocksItemLog, private val read: Collected) {
    private val asked = read.asked

    // Only where players are named: a rollback of everyone has nobody else. The rows past the window's end are read too.
    fun others(): Map<WorldBlock, Others> {
        if (!asked.keeps.namesUsers) return emptyMap()
        val within = (read.rows + read.foreign + read.nature).groupBy { it.spot }
        return read.rows.mapTo(HashSet()) { it.spot }.mapNotNull { at ->
            val rows = within.getValue(at).sortedWith(ROW_ORDER.reversed())
            val since = rows.takeWhile { !kept(it) }
            val put = (after(at) + since).firstOrNull(::puts)
            val under = rows.drop(since.size).firstOrNull { !kept(it) && puts(it) }
            when {
                put != null -> putBy(put, rows)?.takeIf(::theirs)?.let { Others(it, last = true) }
                under != null && blockOf(under.stateAfter) != "minecraft:air" ->
                    putBy(under, rows)?.takeIf(::theirs)?.let { Others(it, last = false) }
                else -> null
            }?.let { WorldBlock(asked.world, at.first, at.second, at.third) to it }
        }.toMap()
    }

    private fun after(at: Triple<Int, Int, Int>): List<BlockRow> {
        val closes = asked.within.own.last
        if (closes == Long.MAX_VALUE) return emptyList()
        val (x, y, z) = at
        // What an earlier rollback did past the window's end is undone too, where all of it is asked for.
        val stands = { row: BlockRow -> row.cause != Cause.ROLLBACK || row.timestamp > asked.toTs }
        val rows = walkBack({ asked.log.at(x, y, z, closes + 1, Long.MAX_VALUE, it, reverse = true) }) { puts(it) && stands(it) }
        return rows.orEmpty().filter(stands)
    }

    /**
     * Where a command put another chest over one nobody had opened, and its loot is not given back: of the rollbacks since
     * that gave its table back or took it away, the last one took it, or there is none.
     */
    fun wiped(): Set<WorldBlock> {
        val table = { payload: Long? -> tableIn(payload?.let(ledger::payload)) }
        return read.rows.groupBy { it.spot }.values.map { it.minWith(ROW_ORDER) }.filter { row ->
            val lost = if (row.cause == Cause.BLK_COMMAND) table(row.payloadBefore) else null
            lost != null && asked.log.at(row.x, row.y, row.z, row.timestamp + 1, Long.MAX_VALUE, WALKS.last(), reverse = true)
                .filter { it.cause == Cause.ROLLBACK }
                .map { (table(it.payloadBefore) == lost) to (table(it.payloadAfter) == lost) }
                .firstOrNull { (had, has) -> had != has }?.first != false
        }.mapTo(HashSet()) { WorldBlock(asked.world, it.x, it.y, it.z) }
    }

    // Whose a block is that a rollback put back: whoever had put it there before.
    private fun putBy(row: BlockRow, rows: List<BlockRow>): BlockRow? = if (row.cause != Cause.ROLLBACK) {
        row
    } else {
        rows.firstOrNull {
            it.cause != Cause.ROLLBACK && ROW_ORDER.compare(it, row) < 0 && puts(it) && blockOf(it.stateAfter) == blockOf(row.stateAfter)
        }
    }

    private fun kept(row: BlockRow) = asked.keeps.keeps(row)

    // A rollback's own is on whoever ran it, and is nobody's building.
    private fun theirs(row: BlockRow) = row.cause != Cause.ROLLBACK && !kept(row) && row.actor?.let(asked.keeps::names) != true

    private fun blockOf(state: Int) = ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, state)?.let(::nameOf)

    // The states alone cannot tell a block put anew from the first one. A piston only moves what somebody put.
    private fun puts(row: BlockRow) = (row.cause == Cause.ROLLBACK || !passable(row)) && row.cause !in PISTONS &&
        blockOf(row.stateBefore) != blockOf(row.stateAfter)

    // The rows [read] gives, newest first, as far as one that [tells] or there are no more; null where neither comes.
    private fun <R> walkBack(read: (Int) -> List<R>, tells: (R) -> Boolean): List<R>? = WALKS.firstNotNullOfOrNull { limit ->
        read(limit).takeIf { it.size < limit || it.any(tells) }
    }

    // Where [originOf] stops.
    private fun endsOrigin(row: BlockRow?) = row == null || if (kept(row)) row.cause == Cause.ROLLBACK else !passable(row)

    // Read off the region threads with the rest of the plan; a window from the beginning has nothing before it.
    // A position somebody else changed inside the window does not stand as the players found it, whatever it
    // holds, so it gets no origin. Nor does any position of a rollback that names nobody: every older row is
    // then "theirs", and the walk would reach back to before the chest a blast just took was ever built.
    fun origins(): Map<WorldBlock, BlockRow> {
        val opens = asked.within.own.first
        if (opens <= 0 || !asked.keeps.namesUsers) return emptyMap()
        val touched = read.foreign.mapTo(HashSet()) { it.spot }
        return read.rows.mapTo(HashSet()) { it.spot }.filter { it !in touched }.mapNotNull { (x, y, z) ->
            // Theirs all the way back, further than is read: no beginning is known.
            val older = walkBack({ asked.log.rowsBefore(x, y, z, opens, it) }) { endsOrigin(it) }
            older?.let { originOf(it, ::kept) }?.let { WorldBlock(asked.world, x, y, z) to it }
        }.toMap()
    }
}

// One walked past and undone since answers for nothing: what it undid is owed as if it had never run.
private fun unmatched(steps: List<Step>, undoing: Boolean): Unmatched<Step>? =
    Unmatched(steps.asReversed(), Step::timestamp, { it.by == By.ROLLBACK }) { rollback, step ->
        blockOf(rollback.after) == blockOf(step.before)
    }
        .takeIf { undoing || it.rollback == null }

// Makes the rows of one read into what a rollback does, position by position.
private class Planner(
    private val ledger: RocksItemLog,
    private val itemOf: (ByteArray, Int?, Long) -> Made?,
    private val formOf: (Item) -> Long?,
    private val read: Collected,
) {
    private val world = read.asked.world

    // States, forms and payloads this build has no name for.
    private var unnamed = 0

    fun plan(places: Neighbourhood): Reading {
        val others = places.others()
        val under = { at: WorldBlock, before: (BlockRow) -> Boolean -> others[at]?.let { !it.last && before(it.row) } == true }
        val mine = read.rows.filterNot { row -> under(WorldBlock(world, row.x, row.y, row.z)) { ROW_ORDER.compare(row, it) < 0 } }
        // What the block gave up that somebody else built over is not to be had back without it.
        val standing = { entry: LedgerEntry -> !under(checkNotNull(entry.standsAt)) { entry.timestamp < it.timestamp } }
        val rows = mine + passedBy(mine, read.nature) { stateName(ledger, it.stateBefore) in TURFS }
        val entries = owing(read.slots.filter(::ofEvent).filter(standing))
        val losses = read.losses.filter(::ofEvent).filter(standing)
        val steps = stepsOf(rows)
        val refills = refillsOf(entries)
        val unmatched = steps.mapValues { (_, all) -> unmatched(all, undoing) }
        val stories = Stories(ledger, read)
        val entities = stories.plans()
        val positions = steps.keys + refills.keys + entities.keys
        val firsts = places.origins()
            .mapNotNull { (at, row) -> state(row.stateBefore)?.let { at to Beginning(it, payload(row.payloadBefore)) } }.toMap()
        val wiped = places.wiped()
        val carried = Carried(ledger, read.asked, rows, ::payload)
        val halves = carried.otherEnds(entries.keys).filterNotTo(HashSet()) { it in positions }
        val refusal = stories.refused ?: when {
            unnamed + stories.unnamed > 0 -> unreadable(unnamed + stories.unnamed)
            positions.size > Settings.maxRollbackPositions -> tooMany(positions.size)
            else -> null
        }
        if (refusal != null) return refusal
        val dropped = read.entityRows.filter { it.kind == EntityKind.DROPPED }.groupBy { WorldBlock(world, it.x, it.y, it.z) }
            .mapValues { (at, rows) ->
                rows.filterNot { row -> under(at) { row.timestamp < it.timestamp } || unmatched[at]?.settled(row.timestamp) == true }
            }
        val breaks = losses.groupBy { it.holder as WorldBlock }
        // Out of a block a command broke, it is that block's drop, also where the rows of blocks are not asked for. Where a
        // command put the same block there again nothing comes back to answer for it: it wrote no row, or one of the tag alone.
        val changed = (read.rows + read.foreign).filter { it.cause == Cause.BLK_COMMAND && it.stateBefore != it.stateAfter }
            .mapTo(HashSet()) { WorldBlock(world, it.x, it.y, it.z) to it.actor }
        val (fell, made) = read.births.filter(::ofEvent).filter(standing)
            .partition { it.cause in BREAKING && it.standsAt to it.actor in changed }
        val spilled = fell.groupBy { it.standsAt }
        val births = ledger.compensated(made.map { it.ref }).let { given -> made.filter { it.ref !in given } }
        val plants = plantsOf(mine)
        val chunks = positions
            .map {
                val settled = { time: Long -> unmatched[it]?.settled(time) == true }
                val gone = GivenUp(
                    breaks[it].orEmpty().filterNot { entry -> settled(entry.timestamp) },
                    dropped[it].orEmpty().flatMap { row -> row.drops } +
                        spilled[it].orEmpty().filterNot { entry -> settled(entry.timestamp) }
                            .map { entry -> (entry.holder as ItemEntityRef).uuid },
                    plants[it].orEmpty().filterNot { plant -> settled(plant.left.at) },
                    unmatched[it]?.rollback?.takeIf { undoing },
                )
                val around = Around(firsts[it], retaken = others[it]?.last == true, it in wiped, it in carried.unopened)
                PositionPlan(it, steps[it].orEmpty(), refills[it].orEmpty(), entities[it].orEmpty(), gone, around)
            }
            .groupBy { (it.at.x shr 4) to (it.at.z shr 4) }
            .map { (chunk, plans) -> ChunkPlan(chunk.first, chunk.second, plans) }
        val deaths = read.entityRows.filter(::countsAsDeath)
        Debug.log {
            "  planned: ${positions.size} positions in ${chunks.size} chunks, ${rows.size} block and ${read.entityRows.size} " +
                "entity rows, ${entries.size} slot postings, ${losses.size} losses, ${births.size} births, ${deaths.size} deaths"
        }
        return Planned(world, chunks, read.counted(rows.size, entries.size), Aside(deaths, births), halves)
    }

    private fun ofEvent(entry: LedgerEntry) =
        read.spots?.let { spots -> entry.standsAt?.let { Triple(it.x, it.y, it.z) } in spots } != false || read.goesAlong(entry)

    // A death with nobody behind it is no one's to take back.
    private fun countsAsDeath(row: EntityRow) =
        row.actor != null && (row.kind == EntityKind.PLAYER_DIED || row.kind == EntityKind.TOTEM_POPPED)

    // Whether earlier rollbacks are what this one undoes, or it only walks past them.
    private val undoing = read.asked.keeps.keepsRollbacks

    // Given back once already, a posting is skipped — unless what gave it back is being rolled back
    // in this same run. Undoing a rollback together with its own undo has to leave both halves in,
    // or the slots come out of it as the first rollback left them while the blocks do not.
    private fun owing(kept: List<LedgerEntry>): Map<LedgerEntry, Int?> {
        val here = kept.mapTo(HashSet()) { it.txId }
        val givenBack = ledger.compensated(kept.map { it.ref })
        val (within, others) = kept.filter { it.ref !in givenBack || givenBack[it.ref] in here }.partition { it.ref in givenBack }
        // What this rollback undoes along with the rollback of it: the two come to nothing, and only the rest of the
        // earlier one's work there is undone.
        val both = within.groupingBy { wholeOf(it.holder) to it.itemFormId }.fold(0) { sum, entry -> sum - entry.qty }.toMutableMap()
        return within.associateWith { 0 } + others.associateWith { entry ->
            if (entry.cause != Cause.ROLLBACK) return@associateWith null
            val at = wholeOf(entry.holder) to entry.itemFormId
            val against = both[at] ?: 0
            val covered = if ((against > 0) == (entry.qty > 0)) minOf(abs(against), abs(entry.qty)) else 0
            both[at] = if (against > 0) against - covered else against + covered
            abs(entry.qty) - covered
        }
    }

    // Newest first by the counters, not by the clock: within a position the time never goes back,
    // but the event number is what the store promises.
    private fun stepsOf(rows: List<BlockRow>): Map<WorldBlock, List<Step>> {
        val steps = HashMap<WorldBlock, MutableList<Step>>()
        for (row in rows.sortedWith(ROW_ORDER.reversed()) - read.litTheirOwn(rows) { stateName(ledger, it) }) {
            stepOf(row)?.let { steps.getOrPut(WorldBlock(world, row.x, row.y, row.z)) { ArrayList() } += it }
        }
        // Dynamite that stood there first is what its going off would lead back to.
        return steps.mapValues { (_, all) -> all.dropLastWhile { it.by == By.FUSE } }.filterValues { it.isNotEmpty() }
    }

    private fun stepOf(row: BlockRow): Step? {
        val before = state(row.stateBefore)
        val after = state(row.stateAfter)
        if (before == null || after == null) {
            unnamed++
            return null
        }
        val payload = payload(row.payloadBefore)
        val written = if (nameOf(before) == nameOf(after)) {
            payload(row.payloadAfter)
        } else {
            row.payloadAfter?.let(ledger::payload)?.takeIf(::lootWaitsIn)
        }
        val by = when {
            primed(row, before) -> By.FUSE
            row.cause == Cause.ROLLBACK -> By.ROLLBACK
            else -> By.ANYONE
        }
        return Step(before, after, payload, row.timestamp, by, written)
    }

    // One on record that cannot be read is no missing one: taken for that, it would be somebody's text lost with no word.
    private fun payload(id: Long?): ByteArray? = id?.let { ledger.payload(it) ?: null.also { unnamed++ } }

    // The plant of a flower pot goes back with the block, so whoever took it out owes it as they owe what they took out of
    // a slot; one they planted themselves is that much less.
    private fun plantsOf(rows: List<BlockRow>): Map<WorldBlock, List<Trace>> = rows
        .filter { it.actor != null && it.cause == Cause.BLK_PLAYER_USE }
        .flatMap { row -> plantsIn(row).map { WorldBlock(world, row.x, row.y, row.z) to it } }
        .groupBy({ it.first }, { it.second })

    private fun plantsIn(row: BlockRow): List<Trace> {
        val change = state(row.stateBefore)?.let { before -> state(row.stateAfter)?.let { potted(before, it) } }
        val (planted, taken) = change ?: return emptyList()
        val hand = PlayerInv(checkNotNull(row.actor), 0)
        val left = Leaving(WorldBlock(world, row.x, row.y, row.z), at = row.timestamp)
        return listOf(taken to 1, planted to -1).mapNotNull { (plant, qty) ->
            formOf(plant.asItem())?.let { Trace(hand, it, qty, left) }
        }
    }

    private fun refillsOf(entries: Map<LedgerEntry, Int?>): Map<WorldBlock, List<Refill>> {
        val refills = HashMap<WorldBlock, MutableList<Refill>>()
        for (entry in entries.keys.sortedWith(compareByDescending<LedgerEntry> { it.txId }.thenByDescending { it.ordinal })) {
            val slot = entry.holder as Container
            val form = ledger.form(entry.itemFormId)
            if (form == null) {
                unnamed++
            } else {
                // Only what goes back in is made; what is taken out is found by its form.
                val made = if (entry.qty < 0) itemOf(form, entry.damage, entry.timestamp) else null
                refills.getOrPut(WorldBlock(world, slot.x, slot.y, slot.z)) { ArrayList() } +=
                    Refill(entry, form, made, entries[entry], dispensed = read.goesAlong(entry))
            }
        }
        return refills
    }

    private fun state(id: Int): String? = ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, id)
}

/** Where the other ends are of what a `/clone … move` carried to or from a place, and the other halves of what stands in two. */
private class Carried(
    private val ledger: RocksItemLog,
    private val asked: WorldRead,
    private val rows: List<BlockRow>,
    private val payload: (Long?) -> ByteArray?,
) {
    /** The chests an earlier rollback put back with their loot still to be rolled. */
    val unopened = rows.filter { it.cause == Cause.ROLLBACK && lootWaitsIn(it.payloadAfter?.let(ledger::payload)) }
        .mapTo(HashSet()) { WorldBlock(asked.world, it.x, it.y, it.z) }

    // How many rows of the chests' histories are still looked through, over all of them.
    private var budget = WALK_BUDGET

    fun otherEnds(entries: Collection<LedgerEntry>) = otherHalves() + tagged(rows) + rows.flatMap(::endsUndoneBy) +
        opposite(entries) + opposite(rolledBackIn(entries).flatMap { (chest, by) -> givenBack(chest, by.toSet()) })

    // A door or a bed cut in two by the edge of the radius: one half put back alone is gone at the next update. The halves of
    // one event have its number both; those a rollback put back over the edge of a chunk have not.
    private fun otherHalves(): List<WorldBlock> {
        if (asked.keeps.event != null && !asked.keeps.keepsRollbacks) return emptyList()
        val faces = rows.flatMapTo(HashSet()) { listOf(it.stateBefore, it.stateAfter) }.associateWith { state ->
            ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, state)
                ?.let { runCatching { BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, it, false).blockState() }.getOrNull() }
                ?.let { partnerFace(it.asBlockData()) }
        }
        return rows.flatMap { row ->
            listOfNotNull(faces[row.stateBefore], faces[row.stateAfter]).map {
                WorldBlock(asked.world, row.x + it.modX, row.y + it.modY, row.z + it.modZ)
            }
        }
    }

    private fun tagged(rows: List<BlockRow>) =
        rows.filter { it.cause == Cause.BLK_COMMAND }.mapNotNull { movedTo(payload(it.payloadAfter)) }

    // A clone that copies brings what it writes out of nowhere.
    private fun opposite(entries: Collection<LedgerEntry>) =
        entries.filter { it.cause == Cause.CMD_CLONE_CONTAINER }.mapNotNull { (it.counterparty as? Container)?.block }

    // The rows of a rollback do not say where the other end is, those of the commands it undid do: undone from one end alone, a
    // chest would be lost or there twice. Which commands it undid is told by the other end, where the chest went the other way
    // in the same run: where any other carried a chest to is no concern of this undoing.
    private fun endsUndoneBy(row: BlockRow): List<WorldBlock> {
        if (row.cause != Cause.ROLLBACK) return emptyList()
        val back = lootWaitsIn(payload(row.payloadAfter))
        if (!back && !lootWaitsIn(payload(row.payloadBefore))) return emptyList()
        val run = ledger.wholeRuns(row.timestamp, row.timestamp)
        val after = run.last.coerceAtMost(Long.MAX_VALUE - 1) + 1
        val chest = nameAt(if (back) row.stateAfter else row.stateBefore)
        return tagged(asked.log.rowsBefore(row.x, row.y, row.z, row.timestamp, WALKS.last()).filterNotNull()).distinct().filter { end ->
            val there = asked.logs.get(end.world)?.rowsBefore(end.x, end.y, end.z, after, WALKS.last()).orEmpty()
            there.any { it?.cause == Cause.ROLLBACK && it.timestamp in run && nameAt(if (back) it.stateBefore else it.stateAfter) == chest }
        }
    }

    private fun nameAt(state: Int) = nameOf(stateName(ledger, state))

    private fun rolledBackIn(entries: Collection<LedgerEntry>) = entries
        .filter { it.cause == Cause.ROLLBACK && it.holder is Container }
        .groupBy({ (it.holder as Container).copy(slot = 0) }, { it.txId })

    // ponytail: past the budget the other end is not found, and the chest is undone at this one alone. An index of moves by
    // chest, if a server ever has so long a history under one rollback.
    private fun givenBack(chest: Container, by: Set<Long>): List<LedgerEntry> {
        val moves = ledger.holderPage(chest, 0, asked.toTs, reverse = true, limit = WALKS.last(), steps = budget, keep = {
            budget--
            it.cause == Cause.CMD_CLONE_CONTAINER
        })
        return moves.entries.filter { move -> ledger.giversOf(move.ref).any(by::contains) }
    }
}

// What the entity rows of one read come to: one plan for each entity that changed, unless the read is refused.
private class Stories(private val ledger: RocksItemLog, private val read: Collected) {
    private val asked = read.asked
    private val appeared = read.created.groupBy { it.uuid }
    private val setBack = read.setBack.groupBy { it.uuid }
    var unnamed = 0
        private set
    var refused: Refused? = null
        private set

    fun plans(): Map<WorldBlock, List<EntityPlan>> {
        val plans = HashMap<WorldBlock, MutableList<EntityPlan>>()
        for (story in read.entityRows.filter { it.kind in STORIES }.groupBy { it.uuid }.values) {
            planOf(story)?.let { plans.getOrPut(it.at) { ArrayList() } += it }
            if (refused != null) break
        }
        return plans
    }

    private fun planOf(story: List<EntityRow>): EntityPlan? {
        // A blow only says what its health was: a mob struck and then led off or untied goes back by the
        // row that moved it, its health by the blow's own. One that went is brought back from the first row.
        val oldest = story.takeIf { s -> s.none { it.kind == EntityKind.REMOVED } }
            ?.filter { it.cause != Cause.ENTITY_HURT }?.minWithOrNull(ENTITY_ROW_ORDER)
            ?: story.minWith(ENTITY_ROW_ORDER)
        return if (setUpHere(oldest)) null else planFrom(oldest, story)
    }

    // Put there inside the window, in a row the words left out, by the player whose hand its first kept
    // row names or by one the rollback names: a crystal the griefer set down and blew up with the next
    // one, under `action:explosion`. It was not there when the window opened, and brought back it is
    // theirs, set up again. Unless somebody else's things went into it since: a stand wearing another's
    // armour. The item it was put down from goes into its slot too, and is the placer's own. A rollback's
    // own taking away is no blow: undoing it brings back what the operator had put down.
    private fun setUpHere(oldest: EntityRow): Boolean {
        if (oldest.kind == EntityKind.CREATED || oldest.cause == Cause.ROLLBACK) return false
        val put = appeared[oldest.uuid].orEmpty().filter { row ->
            ENTITY_ROW_ORDER.compare(row, oldest) < 0 && row.actor?.let { it == oldest.actor || asked.keeps.names(it) } == true
        }.minWithOrNull(ENTITY_ROW_ORDER) ?: return false
        val held = ledger.holderPage(EntitySlot(oldest.uuid, 0), put.timestamp, asked.toTs, limit = MAX_ROLLBACK_ROWS)
        val others = held.entries.any { it.qty > 0 && it.cause != Cause.PLACE_ENTITY_ITEM && it.actor != put.actor }
        return held.complete && held.unreadable == 0 && !others
    }

    private fun planFrom(oldest: EntityRow, story: List<EntityRow>): EntityPlan? {
        val tags = tagsOf(oldest, story)
        val slots = slotsSince(oldest, story) ?: return null
        // Changed or led first and bucketed after: the bucket is the removal's, not the first row's.
        val bucketed = story.filter { it.kind == EntityKind.REMOVED }.maxByOrNull { it.eventId } ?: oldest
        val at = WorldBlock(asked.world, oldest.x, oldest.y, oldest.z)
        return EntityPlan(at, story, oldest, tags, if (story.isStruckOnly) SlotMoves() else slots, bucketOf(ledger, bucketed))
    }

    private fun tagsOf(oldest: EntityRow, story: List<EntityRow>): EntityTags {
        // Only what brought it into the world has nothing before it.
        if (oldest.payloadBefore == null && oldest.kind != EntityKind.CREATED) unnamed++
        val firstBlow = story.filter { it.cause == Cause.ENTITY_HURT }.minWithOrNull(ENTITY_ROW_ORDER)
        val framed = story.filter { it.isFrame && it.kind == EntityKind.CHANGED }.maxWithOrNull(ENTITY_ROW_ORDER)
        val read = listOf(oldest.payloadBefore, firstBlow?.payloadBefore, framed?.payloadAfter).map { id ->
            id?.let { ledger.payload(it) ?: null.also { unnamed++ } }
        }
        val (before, struck, left) = read
        val health = struck?.let { nbtOf(it).getFloatOr("Health", 0f) }
        return EntityTags(before, health, left, commandedIn(story, before), ::wentBackTo)
    }

    // But for what it held: others may have put something in since, or taken it.
    private fun wentBackTo(rollback: EntityRow, row: EntityRow): Boolean {
        val (left, was) = listOf(rollback.payloadAfter, row.payloadBefore)
            .map { id -> id?.let(ledger::payload)?.let(::nbtOf)?.also { tag -> HOLDING.forEach(tag::remove) } }
        return left != null && was != null && !changedBetween(left, was)
    }

    // What a command changed, and what a rollback put back of it, for undoing that rollback. What changes by itself has gone on
    // since a rollback last set it to what it was [before], and is no reason to do that again.
    private fun commandedIn(story: List<EntityRow>, before: ByteArray?): Set<String> {
        val rewritten = story.filter { it.cause == Cause.ENTITY_COMMAND || it.cause == Cause.ROLLBACK }
        val keys = rewritten.flatMapTo(HashSet()) { row -> rewrittenBy(row) { unnamed++ } }
        if (before == null || keys.none { it in VOLATILE }) return keys
        val wanted = nbtOf(before)
        val last = HashMap<String, EntityRow>()
        for (row in (rewritten + setBack[story.first().uuid].orEmpty()).distinct().sortedWith(ENTITY_ROW_ORDER)) {
            for (key in rewrittenBy(row) {}) last[key] = row
        }
        return keys.filterNotTo(HashSet()) { key ->
            val row = last[key]?.takeIf { key in VOLATILE && it.cause == Cause.ROLLBACK }
            row?.payloadAfter?.let(ledger::payload)?.let { nbtOf(it).get(key) == wanted.get(key) } == true
        }
    }

    private fun rewrittenBy(row: EntityRow, unread: () -> Unit): List<String> {
        val (before, after) = listOf(row.payloadBefore, row.payloadAfter).map { id ->
            id?.let { ledger.payload(it) ?: null.also { unread() } }
        }
        return if (before == null || after == null) emptyList() else commandedKeys(nbtOf(before), nbtOf(after))
    }

    // Whatever its own slots did after the moment it goes back to is undone with it: the NBT it goes back to already holds them
    // as they were then. But for what others put into it or took out of it, as in a chest: that is done to it again.
    private fun slotsSince(oldest: EntityRow, story: List<EntityRow>): SlotMoves? {
        val page = ledger.holderPage(EntitySlot(oldest.uuid, 0), oldest.timestamp, asked.toTs, limit = MAX_ROLLBACK_ROWS)
        refused = when {
            !page.complete -> tooMuch(History.ENTITY, "item rows cap $MAX_ROLLBACK_ROWS of the slots of ${oldest.uuid}")
            page.unreadable > 0 -> unreadable(page.unreadable)
            else -> null
        }
        if (refused != null) return null
        // An earlier rollback's postings put the slots back as the NBT already holds them; only a run that
        // undoes that rollback, and so keeps its entity row, undoes them too, and with them what they gave back.
        val undoingRollback = story.any { it.cause == Cause.ROLLBACK }
        val own = if (undoingRollback) page.entries.mapTo(HashSet()) { it.txId } else emptySet()
        val givenBack = ledger.compensated(page.entries.map { it.ref }).filterValues { it !in own }
        val since = page.entries.filter {
            it.ref !in givenBack && it.cause != Cause.PURGE_OPENING && (undoingRollback || it.cause != Cause.ROLLBACK)
        }
        return apart(since, story)
    }

    private fun apart(since: List<LedgerEntry>, story: List<EntityRow>): SlotMoves {
        // How it went, everything that was in it with it, is one with its going, whoever's rows those are. It may have gone,
        // been brought back and gone again.
        val went = story.filter { it.kind == EntityKind.REMOVED }.map { it.timestamp - GOING_MILLIS..it.timestamp + GOING_MILLIS }
        fun going(row: LedgerEntry) = went.any { row.timestamp in it }
        // `action:` and `include:` may name the entity's row and not what its slot was written by: an item hung in a frame, or
        // knocked out of it. Whoever the row is on did both. What a command moved is told by its facing the void.
        val hands = story.filter { it.kind == EntityKind.CHANGED && it.cause !in NOT_BY_HAND }.mapTo(HashSet()) { it.actor }
        val along = { row: LedgerEntry ->
            val theirs = row.actor in hands || namesUser(row, hands.filterNotNullTo(HashSet()))
            theirs && row.cause != Cause.ROLLBACK && asked.keeps.keeps(row, withRow = true)
        }
        val (others, undone) = since.partition { !going(it) && it.changesHands && !asked.keeps.keeps(it) && !along(it) }
        // A box or a bundle cannot be made anew here with what it holds: one that fell out stays where it is by now.
        val boxes = if (went.isEmpty()) {
            emptySet()
        } else {
            others.groupBy { it.itemFormId }.filter { (form, all) -> all.sumOf { it.qty } > 0 && isNamed(form) }.keys
        }
        return SlotMoves(undone.filterNot { it.itemFormId in boxes && going(it) }, others.filterNot { it.itemFormId in boxes })
    }

    private fun isNamed(formId: Long) = ledger.form(formId)?.let(NestedItems::ownerIn) != null

    // To or from somebody or some place, and no guess of what was in it all along: a horse's oats eaten, a sword worn through
    // go back with it.
    private val LedgerEntry.changesHands: Boolean get() = counterparty != Void && cause != Cause.INVENTORY_LOAD
}
