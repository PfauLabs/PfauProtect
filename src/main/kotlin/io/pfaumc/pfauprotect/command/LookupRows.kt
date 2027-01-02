package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.HolderRef
import io.pfaumc.pfauprotect.api.LookupPage
import io.pfaumc.pfauprotect.api.LookupRow
import io.pfaumc.pfauprotect.api.PlayerRef
import io.pfaumc.pfauprotect.attribution.atRest
import io.pfaumc.pfauprotect.attribution.quiet
import io.pfaumc.pfauprotect.capture.entity.likedOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.entity.significant
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.rollback.spot
import io.pfaumc.pfauprotect.rollback.writtenIn
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.Steps
import net.minecraft.core.UUIDUtil
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.resources.Identifier
import net.minecraft.world.level.block.EntityBlock
import java.util.UUID

private const val PLAYER_TYPE = "minecraft:player"

internal class LookupRows(
    private val ledger: RocksItemLog,
    private val names: Names,
    private val rowView: RowView,
    private val senders: Senders,
    private val knownName: (UUID) -> String?,
    private val entryLines: (List<LedgerEntry>, Long?) -> List<Line>,
) {
    /** A page of [found] as the API's rows, folded and cut as a player's page is. */
    fun pageOf(found: Found, query: LookupQuery): LookupPage {
        val page = paged(found, query.copy(reach = found.reach))
        senders.tell(page.runs, query.asOf)
        // A caller reads rows, not hovers: what a block line took into its hover follows it as rows again.
        val rows = page.runs.flatMap { run ->
            val twins = entryLines(told(run.twins), query.asOf).map { Folded(it, 1, it.fold.amount, it.timestamp) }
            (listOf(run) + twins).map { rowOf(it, query.hide) }
        }
        return LookupPage(rows, query.page, page.more, found.complete, listOfNotNull(found.note), query.asOf)
    }

    private fun rowOf(run: Folded, hide: Boolean): LookupRow {
        val row = baseRow(run, hide)
        return when (val source = run.first.anchor.source) {
            is LedgerEntry -> itemRow(row, source, hide).copy(
                sentBy = run.sent?.players?.map(::playerRef),
                sentByComplete = run.sent?.let { it.whole && it.proven },
            )
            is BlockRow -> blockRow(row, source)
            is EntityRow -> entityRow(row, source)
            else -> row
        }
    }

    private fun baseRow(run: Folded, hide: Boolean): LookupRow {
        val line = run.first
        val actorKind = when (line.who) {
            null -> "none"
            LIGHTNING -> "lightning"
            else -> "player"
        }
        val place = line.anchor.places.firstOrNull()
        val shown = place.takeIf { !hide }
        return LookupRow(
            time = line.timestamp,
            actor = line.who?.takeIf { it != LIGHTNING }?.let(::playerRef),
            actorKind = actorKind,
            action = "changed",
            cause = line.cause.name.lowercase(),
            confidence = "fact",
            world = shown?.let { Ui.worldName(it.world) },
            x = shown?.x,
            y = shown?.y,
            z = shown?.z,
            thing = null,
            thingAfter = null,
            name = null,
            amount = run.amount,
            from = null,
            to = null,
            container = null,
            slot = null,
            via = null,
            rolledBack = line.fold.undone,
            repeats = run.rows,
            event = line.anchor.event?.takeIf { run.rows == 1 }?.text(hide),
            place = place?.takeIf { hide }?.let { Places.text(it.world, it.x, it.y, it.z) },
        )
    }

    private fun itemRow(row: LookupRow, source: LedgerEntry, hide: Boolean): LookupRow {
        val (from, to) = if (source.qty > 0) source.counterparty to source.holder else source.holder to source.counterparty
        val container = (from as? Container) ?: (to as? Container)
        val action = when {
            source.kind == Kind.MUTATE -> "changed"
            source.qty > 0 -> "added"
            else -> "removed"
        }
        return row.copy(
            action = action,
            confidence = source.confidence.name.lowercase(),
            thing = itemKey(ledger, source.itemFormId),
            name = names.customName(source.itemFormId),
            from = holderRef(from, hide),
            to = holderRef(to, hide),
            container = container?.let { holderRef(it, hide) },
            slot = container?.slot,
        )
    }

    private fun blockRow(row: LookupRow, source: BlockRow): LookupRow {
        val change = rowView.blockChange(source)
        val pressed = if (source.cause == Cause.BLK_ENTITY_SWITCH) source.payloadAfter?.let(rowView::pressedBy) else null
        return row.copy(
            action = actionOf(change.sign),
            confidence = source.confidence.name.lowercase(),
            thing = change.from,
            thingAfter = change.to,
            via = pressed?.first,
        )
    }

    private fun entityRow(row: LookupRow, source: EntityRow): LookupRow = row.copy(
        action = actionOf(signOf(ledger, source)),
        confidence = source.confidence.name.lowercase(),
        thing = source.type,
        // Only a player's uuid is asked for a name: a mob's is looked up on disk and never found.
        to = HolderRef("entity", if (source.type == PLAYER_TYPE) playerRef(source.uuid) else PlayerRef(source.uuid, null)),
        via = source.via ?: source.death,
    )

    private fun actionOf(sign: String) = when (sign) {
        "+" -> "added"
        "-" -> "removed"
        else -> "changed"
    }

    private fun playerRef(uuid: UUID) = PlayerRef(uuid, knownName(uuid))

    private fun holderRef(holder: Holder, hide: Boolean): HolderRef = when (holder) {
        is PlayerInv -> HolderRef("inventory", playerRef(holder.uuid), slot = holder.slot)
        is PlayerEquip -> HolderRef("equipment", playerRef(holder.uuid), slot = holder.slot)
        is PlayerCursor -> HolderRef("cursor", playerRef(holder.uuid))
        is PlayerEnder -> HolderRef("ender_chest", playerRef(holder.uuid), slot = holder.slot)
        is CreativeStash -> HolderRef("creative_stash", playerRef(holder.uuid), slot = holder.slot)
        is MenuSlot -> HolderRef("menu", slot = holder.slot)
        is Container -> containerRef(holder, hide)
        is WorldBlock -> blockRef(holder, hide)
        is EntitySlot -> HolderRef(if (knownName(holder.uuid) != null) "crafting" else "entity", playerRef(holder.uuid), slot = holder.slot)
        is ItemEntityRef -> HolderRef("ground", PlayerRef(holder.uuid, null))
        is Nested -> HolderRef("nested", slot = holder.index)
        Void -> HolderRef("void")
    }

    private fun containerRef(holder: Container, hide: Boolean): HolderRef = if (hide) {
        HolderRef("container", slot = holder.slot, place = Places.text(holder.world, holder.x, holder.y, holder.z))
    } else {
        HolderRef("container", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z, holder.slot)
    }

    private fun blockRef(holder: WorldBlock, hide: Boolean): HolderRef = if (hide) {
        HolderRef("block", place = Places.text(holder.world, holder.x, holder.y, holder.z))
    } else {
        HolderRef("block", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z)
    }
}

// Of two in one millisecond the event says which came first; the halves put in one event are of one moment.
internal fun BlockRow.isAfter(other: BlockRow) = compareValuesBy(this, other, BlockRow::timestamp, BlockRow::eventId) > 0

/** A rollback's row and the oldest of those it put back. */
private class PutBack<R>(val back: R, val from: R)

// Newest first, so one undone is known by the time it is come to.
private fun <R : Any> standing(rollbacks: List<R>, cause: (R) -> Cause, found: (R) -> R?): List<PutBack<R>> {
    val undone = HashSet<R>()
    return rollbacks.mapNotNull { back ->
        val from = if (back in undone) null else found(back)
        if (from != null && cause(from) == Cause.ROLLBACK) undone += from
        from?.takeIf { cause(it) != Cause.ROLLBACK }?.let { PutBack(back, it) }
    }
}

/**
 * Which rows a rollback has put back. Its own row does not name them, but says what it put back: they are those from the
 * newest that found it so, down to the rollback. The ones before that, somebody else's perhaps, stand. A rollback undone
 * since, whose own row is that newest, has put back nothing.
 */
internal class Marks(private val ledger: RocksItemLog, private val blocks: BlockLogs) {
    /** Read among the [rows] at hand and the [later] ones, before a filter, which under action: would drop the rollback rows. */
    fun ofBlocks(world: UUID, rows: List<BlockRow>, later: List<BlockRow>): List<Pair<BlockRow, Boolean>> {
        val asked = rows.filter { it.cause != Cause.ROLLBACK }.mapTo(HashSet()) { it.spot }
        val newest = compareByDescending(BlockRow::timestamp).thenByDescending(BlockRow::eventId)
        // The long reads, one for all the rollbacks of a place: the newest of them, which is asked for first, reads for the rest.
        val read = HashMap<Triple<Int, Int, Int>, List<BlockRow>>()
        val reaches = (rows + later).filter { it.cause == Cause.ROLLBACK && it.spot in asked }.distinct().groupBy { it.spot }
            .mapValues { (_, all) -> standing(all.sortedWith(newest), BlockRow::cause) { back -> found(world, back, read) } }
        return rows.map { row -> row to (row.cause != Cause.ROLLBACK && reaches[row.spot].orEmpty().any { covers(it, row) }) }
    }

    // What a command filled a chest with is not on its row: one filling is told from the next by nothing.
    private fun covers(reach: PutBack<BlockRow>, row: BlockRow): Boolean {
        val within = !row.isAfter(reach.back)
        return within && if (fills(row)) fills(reach.back) && putBack(reach.back, row) else !reach.from.isAfter(row)
    }

    // Whatever the window, the page or a filter leaves out, the newest row that found it so is in the journal: mostly among
    // the last ones there.
    // ponytail: past HOLDER_STEPS edits, of a command block's sign, it reads as standing; to say it is not known takes a third mark.
    private fun found(world: UUID, back: BlockRow, read: MutableMap<Triple<Int, Int, Int>, List<BlockRow>>): BlockRow? {
        val log = blocks.get(world) ?: return null
        fun last(limit: Int) = log.at(back.x, back.y, back.z, 0, back.timestamp, limit, reverse = true)
        fun undone(rows: List<BlockRow>) = rows.firstOrNull { back.isAfter(it) && fills(it) == fills(back) && putBack(back, it) }
        val near = last(PLACER_READ)
        if (near.size < PLACER_READ) return undone(near)
        // What was read for a later one ends sooner than this one's own reading would, where that place has more rows yet.
        return undone(near) ?: read.getOrPut(back.spot) { last(HOLDER_STEPS) }.let { all ->
            undone(all) ?: if (all.size < HOLDER_STEPS || !all.first().isAfter(back)) null else undone(last(HOLDER_STEPS))
        }
    }

    private fun writtenOf(payload: Long) = ledger.payload(payload)?.let(::writtenIn)

    // The state and what is written stay as they were: only what is in it changed.
    private fun fills(row: BlockRow): Boolean {
        val after = row.payloadAfter?.takeIf { row.stateBefore == row.stateAfter }
        return row.payloadBefore != null && after != null && writtenOf(row.payloadBefore) == writtenOf(after)
    }

    // A sign rewritten or a page turned leaves the state as it was: what was put back is then told by what is written.
    private fun putBack(back: BlockRow, row: BlockRow): Boolean {
        val restored = back.stateAfter == row.stateBefore ||
            quiet(stateOf(ledger, back.stateAfter)) == quiet(atRest(stateOf(ledger, row.stateBefore)))
        val told = row.payloadBefore != null && back.payloadAfter != null
        return restored && (!told || writtenOf(row.payloadBefore) == writtenOf(back.payloadAfter))
    }
}

/** The same of entity rows, by the story each entity has. */
internal class MobMarks(private val ledger: RocksItemLog, private val blocks: BlockLogs) {
    fun ofEntities(world: UUID, rows: List<EntityRow>, later: List<EntityRow> = emptyList()): List<Pair<EntityRow, Boolean>> {
        val asked = rows.filter { it.cause != Cause.ROLLBACK }.mapTo(HashSet()) { it.uuid }
        val read = HashMap<Triple<Int, Int, Int>, List<EntityRow>>()
        val there = { at: EntityRow -> read.getOrPut(Triple(at.x, at.y, at.z)) { storiesAt(world, at) } }
        val reaches = (rows + later).filter { it.cause == Cause.ROLLBACK && it.uuid in asked }.distinct().groupBy { it.uuid }
            .mapValues { (_, all) -> standing(all.sortedWith(NEWEST), EntityRow::cause) { back -> found(there(back), back) } }
        return rows.map { row ->
            val undone = reaches[row.uuid].orEmpty().any { NEWEST.compare(row, it.from) <= 0 && NEWEST.compare(row, it.back) >= 0 }
            row to (undone && row.cause != Cause.ROLLBACK)
        }
    }

    // Newest first. ponytail: of a place with more than HOLDER_STEPS of them nothing is marked.
    private fun storiesAt(world: UUID, at: EntityRow): List<EntityRow> =
        blocks.get(world)?.entitiesAt(at.x, at.y, at.z, 0, Long.MAX_VALUE, HOLDER_STEPS)
            ?.takeIf { it.complete }?.rows.orEmpty().asReversed()

    // A rollback files its row where the oldest of what it undid happened, so that one is there, whatever a filter leaves out.
    private fun found(there: List<EntityRow>, back: EntityRow): EntityRow? {
        val older = there.filter { it.uuid == back.uuid }.dropWhile { it != back }.drop(1)
        if (back.kind != EntityKind.CHANGED) return older.firstOrNull { putBack(back, it) }
        // What others had put into it since went into it again, and is no part of what it was.
        val changed = older.firstOrNull { alike(it, back, ::significant) } ?: older.firstOrNull { alike(it, back, ::bare) }
        // A blow changes nothing but the health, which alone says whether it was healed, and from which blow on.
        val health = healthOf(back.payloadAfter)?.takeIf { it > (healthOf(back.payloadBefore) ?: it) }
        val struck = older.takeWhile { health != null && it.cause != Cause.ROLLBACK }
            .firstOrNull { it.cause == Cause.ENTITY_HURT && healthOf(it.payloadBefore) == health }
        return listOfNotNull(changed, struck).maxWithOrNull(NEWEST)
    }

    // One brought back says as what; of one that does not, only the going itself is known to be undone.
    private fun putBack(back: EntityRow, row: EntityRow): Boolean = when (back.kind) {
        EntityKind.CREATED -> back.payloadAfter?.let { it == row.payloadBefore } ?: (row.kind == EntityKind.REMOVED)
        EntityKind.REMOVED -> row.kind == EntityKind.CREATED
        else -> row.kind == EntityKind.MOVED
    }

    private fun alike(row: EntityRow, back: EntityRow, seen: (CompoundTag) -> CompoundTag): Boolean {
        if (row.kind !in REWRITTEN) return false
        val (was, now) = listOf(row.payloadBefore, back.payloadAfter).map { ledger.tagOf(it) ?: return false }
        return seen(was) == seen(now) && likedOf(was) == likedOf(now)
    }

    private fun bare(tag: CompoundTag) = significant(tag).also { for (key in CARRIED_KEYS) it.remove(key) }

    private fun healthOf(payload: Long?) = ledger.tagOf(payload)?.getFloat("Health")?.orElse(null)
}

// One that does not read says nothing, and costs the rest of the rows nothing.
private fun RocksItemLog.tagOf(payload: Long?): CompoundTag? = payload?.let(::payload)?.let { runCatching { nbtOf(it) }.getOrNull() }

// Where an entity keeps what is in its slots, which the item rows tell of.
private val CARRIED_KEYS = listOf("Items", "Inventory", "equipment")
private val NEWEST = compareByDescending(EntityRow::timestamp).thenByDescending(EntityRow::eventId).thenByDescending(EntityRow::ordinal)
private val REWRITTEN = setOf(EntityKind.CHANGED, EntityKind.MOVED)

// How the item a cart or a boat is made of comes into its own slot.
private val PUT_DOWN = setOf(Cause.PLACE_ENTITY_ITEM, Cause.DISPENSER_EJECT)

/** Which withdrawals took what was somebody else's. */
internal class Thefts(private val ledger: RocksItemLog, private val blocks: BlockLogs, private val isPlayer: (UUID) -> Boolean) {
    /** To be asked of the rows of one read: whose a chest or a cart was is read once for all of them. */
    fun among(): (LedgerEntry) -> Boolean {
        val read = Seen()
        return { entry ->
            val ends = listOf(entry.holder, entry.counterparty)
            val chest = ends.firstNotNullOfOrNull { it as? Container }?.copy(slot = 0)
            val cart = ends.firstNotNullOfOrNull { it as? EntitySlot }?.uuid?.takeUnless(isPlayer)
            // Knocked out of a frame it went to the ground: whose the frame was, its own row is asked.
            val taker = playerOf(entry.counterparty) ?: playerOf(entry.holder)
                ?: entry.actor.takeIf { entry.cause == Cause.CONTAINER_THROW }
            when {
                !Action.REMOVE.takes(entry) -> false
                chest != null -> fromChest(entry, chest, read.placers)
                cart == null || taker == null -> false
                else -> notTheirs(cart, taker, entry.timestamp, read)
            }
        }
    }

    private class Seen {
        val placers = HashMap<Container, Placements>()
        val carts = HashMap<UUID, List<LedgerEntry>>()
        val theirs = HashMap<UUID, Own>()
    }

    // A cart or a boat keeps the item it was put down from in a slot of its own, and that row says whose it was: unless a purge
    // took the row and left what was in the slot. Out of a dispenser it is whoever's set that off or had put that there. A
    // donkey has none, nor has what stood there before the plugin.
    private fun notTheirs(cart: UUID, taker: UUID, at: Long, read: Seen): Boolean {
        val put = read.carts.getOrPut(cart) {
            ledger.holderPage(EntitySlot(cart, 0), 0, Long.MAX_VALUE, limit = 1, keep = {
                it.cause in PUT_DOWN && it.qty > 0 || it.cause == Cause.PURGE_OPENING
            }, steps = HOLDER_STEPS).entries
        }.firstOrNull()
        if (put != null) {
            val dispenser = (put.counterparty as? Container)?.let { placementsOf(it.copy(slot = 0), read.placers).by(put.timestamp) }
            val owners = listOfNotNull(playerOf(put.counterparty) ?: put.actor, dispenser?.actor)
            return owners.isNotEmpty() && taker !in owners
        }
        val own = read.theirs.getOrPut(taker) { ownOf(taker) }
        return own.complete && own.since[cart]?.let { at < it } != false
    }

    /**
     * What a player put down or tamed, by their own rows, each with the moment it was theirs from: it goes about, and is found by
     * no place. [complete], all of those read.
     */
    private class Own(val since: Map<UUID, Long>, val complete: Boolean)

    private fun ownOf(player: UUID): Own {
        val logs = blocks.worlds.map { blocks.get(it) }
        val since = HashMap<UUID, Long>()
        // Theirs by then, and no telling since when: only where no row tells.
        val already = HashSet<UUID>()
        var unread = false
        val reads = logs.mapNotNull { log ->
            log?.byActor(player, 0, Long.MAX_VALUE, 1, HOLDER_STEPS, { false }) { row ->
                val from = if (broughtIn(row)) row.timestamp else ownedFrom(player, row) { unread = true }
                if (from == 0L) already += row.uuid else if (from != null) since.merge(row.uuid, from, ::minOf)
                false
            }
        }
        already.forEach { since.putIfAbsent(it, 0) }
        return Own(since, !unread && reads.size == logs.size && reads.all { it.complete })
    }

    private fun broughtIn(row: EntityRow) = row.kind == EntityKind.CREATED && row.cause != Cause.ROLLBACK

    // Before it was tamed it was nobody's. Null where it is not theirs by this row, [unread] told where a snapshot that may say
    // so does not read. One that is theirs after such a snapshot may have been theirs before.
    private inline fun ownedFrom(player: UUID, row: EntityRow, unread: () -> Unit): Long? {
        if (row.kind !in REWRITTEN) return null
        val payloads = listOf(row.payloadBefore, row.payloadAfter)
        val tags = payloads.map { it?.let(ledger::tagOf) }
        val (was, now) = tags.map { it?.read("Owner", UUIDUtil.CODEC)?.orElse(null) == player }
        val lost = payloads.zip(tags).any { (payload, tag) -> payload != null && tag == null }
        if (!was && !now && lost) unread()
        return if (was || now && lost) 0 else row.timestamp.takeIf { now }
    }

    // [looted]: when loot was first made in it since the oldest of the rows; what stood there earlier may have been another
    // container.
    private class Placements(val rows: List<BlockRow>, val complete: Boolean, looted: () -> Long?) {
        private val looted by lazy(looted)

        fun by(at: Long): BlockRow? = rows.firstOrNull { it.timestamp <= at && it.cause in PLACED_BY_PLAYER }

        fun knownBy(at: Long): Boolean = complete || looted.let { it != null && it <= at }
    }

    // Taken out of a container somebody else had put down by then, or one nobody did: a chest of the world's own.
    // A position whose placement may have been missed says nothing either way, and its withdrawals are not counted as
    // theft, the owner's own would be: one too busy for the read, one of a world whose log is closed, and one whose
    // oldest row found a container there already, which is how a purge leaves a chest whose placement it took. Unless its
    // loot was made in it by then: that is a chest of the world's own, broken since.
    private fun fromChest(entry: LedgerEntry, chest: Container, placers: MutableMap<Container, Placements>): Boolean {
        val read = placementsOf(chest, placers)
        val placed = read.by(entry.timestamp)
        // It names whoever took it as where it went rather than as its actor.
        val taker = entry.actor ?: playerOf(entry.counterparty) ?: playerOf(entry.holder)
        return (placed != null || read.knownBy(entry.timestamp)) && taker != null && taker != placed?.actor
    }

    private fun placementsOf(chest: Container, placers: MutableMap<Container, Placements>) = placers.getOrPut(chest) {
        val log = blocks.get(chest.world)
        val rows = log?.at(chest.x, chest.y, chest.z, 0, Long.MAX_VALUE, limit = PLACER_READ, reverse = true).orEmpty()
        val whole = log != null && rows.size < PLACER_READ
        val since = if (whole) 0 else rows.lastOrNull()?.timestamp ?: Long.MAX_VALUE
        Placements(rows, whole && rows.lastOrNull()?.let(::foundContainer) != true) { lootedSince(chest, since) }
    }

    private fun lootedSince(chest: Container, since: Long): Long? = ledger
        .holderPage(chest, since, Long.MAX_VALUE, limit = 1, keep = { it.cause == Cause.LOOT_GENERATE }, steps = HOLDER_STEPS)
        .entries.firstOrNull()?.timestamp

    private fun foundContainer(row: BlockRow): Boolean =
        BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(stateName(ledger, row.stateBefore))) is EntityBlock
}

/**
 * Of these causes the actor is who put the machine down, not who put the item in. A dropper's throw is not one: its actor is
 * who set it off.
 */
internal val CARRYING_CAUSES = Action.HOPPER.causes - Cause.DROPPER_EJECT

/**
 * Whose items a run carried. Not [whole]: some of them came from no player, or were not followed to the end. Not [proven]: a slot
 * on the way has more history than was read, and somebody's older stock may have lain in it all along.
 */
internal class Sent(val players: Set<UUID>, val whole: Boolean, val proven: Boolean)

/**
 * Who put in what a hopper carried, worked out backwards: whatever lay in the slot the item left, where that came from, and so
 * on to a player's hands. Items of one form in one slot are the same item to the game, so everyone whose item could be the one is
 * named. Nothing of it is stored: the rows say it, older ones too.
 */
internal class Senders(private val ledger: RocksItemLog) {
    // What left one slot: the transactions that took it, the newest of them at [last].
    private class Leg(val from: Holder, val form: Long, val moves: Set<Long>, val last: Long) {
        operator fun plus(other: Leg) = Leg(from, form, moves + other.moves, maxOf(last, other.last))
    }

    // What the moves of a leg could have taken. Not [known]: one of them took what was there before the rows read.
    private class Came(val rows: List<LedgerEntry>, val known: Boolean, val proven: Boolean)

    /** Tells it on each of a page's [runs], by what was written before [asOf]. One busy farm's line cannot spend what the others need. */
    fun tell(runs: List<Folded>, asOf: Long?) {
        val page = Steps(SENDER_PAGE_STEPS)
        val before = asOf ?: Long.MAX_VALUE
        for (run in runs) if (run.carried.isNotEmpty()) run.sent = sentIn(run.carried, before, Steps(SENDER_STEPS, of = page))
    }

    private fun sentIn(moves: List<LedgerEntry>, asOf: Long, steps: Steps): Sent {
        val players = LinkedHashSet<UUID>()
        var whole = true
        var proven = true
        // By slot and form: the slots of a chest one pipe filled lead back to the same hopper, which is then read once for them all.
        val ahead = LinkedHashMap<Pair<Holder, Long>, Leg>()
        fun follow(rows: List<LedgerEntry>) = legsOf(rows).forEach { ahead.merge(it.from to it.form, it, Leg::plus) }
        follow(moves)
        var places = 0
        while (ahead.isNotEmpty()) {
            if (places++ == SENDER_PLACES) return Sent(players, whole = false, proven = false)
            val came = arrivals(ahead.pollFirstEntry().value, asOf, steps)
            val (given, rest) = came.rows.map { dispensed(it, steps) }.partition { giverOf(it) != null }
            given.mapNotNullTo(players, ::giverOf)
            val onward = rest.filter { it.counterparty is Container || it.counterparty is EntitySlot || it.counterparty is ItemEntityRef }
            if (!came.known || onward.size < rest.size) whole = false
            proven = proven && came.proven
            follow(onward)
        }
        return Sent(players, whole && !steps.ranOut, proven)
    }

    // Both halves of a movement carry its transaction, so what came into one slot is found going out of the other by it.
    private fun legsOf(moves: List<LedgerEntry>): List<Leg> =
        moves.groupBy { (if (it.qty > 0) it.counterparty else it.holder) to it.itemFormId }.map { (left, rows) ->
            Leg(left.first, left.second, rows.mapTo(HashSet()) { it.txId }, rows.maxOf { it.timestamp })
        }

    // A shulker box a dispenser put down unpacks under whoever set the dispenser off, who never held what is in it. Whose the box
    // was is asked instead: the row of the box leaving the dispenser is written at the same moment. Where that does not read, nobody
    // is named.
    private fun dispensed(row: LedgerEntry, steps: Steps): LedgerEntry {
        val box = row.holder.block.takeIf { row.cause == Cause.CONTAINER_PLACE_UNPACK } ?: return row
        val page = ledger.holderPage(box, row.timestamp, row.timestamp, limit = 1, shared = steps, keep = {
            it.cause == Cause.DISPENSER_BEHAVIOR && it.qty > 0
        })
        return page.entries.firstOrNull() ?: if (page.complete && page.unreadable == 0) row else row.copy(actor = null)
    }

    private fun giverOf(row: LedgerEntry): UUID? = playerOf(row.counterparty) ?: row.actor.takeIf { row.cause in GIVING }

    // A click is written by the pass after it, which a hopper that took the item in the same tick may be written before. So is
    // what a dispensed box held, a tick late, but not what was in one put down by hand: [boxes] tells whether to allow for it.
    private fun momentOf(row: LedgerEntry, boxes: Boolean): Long {
        val late = if (row.cause == Cause.CONTAINER_PLACE_UNPACK) boxes else giverOf(row) != null
        return if (row.qty > 0 && late) row.timestamp - PASS_MILLIS else row.timestamp
    }

    private fun arrivals(leg: Leg, asOf: Long, steps: Steps): Came {
        val until = minOf(leg.last + PASS_MILLIS, asOf - 1)
        var limit = SENDER_READ
        while (true) {
            val page = ledger.holderPage(leg.from, 0, until, reverse = true, limit = limit, shared = steps, keep = {
                it.holder == leg.from && it.itemFormId == leg.form
            })
            // A row that does not read may be one more player's.
            val proven = page.complete && page.unreadable == 0
            fun played(boxes: Boolean) =
                replayed(page.entries.sortedWith(compareBy({ momentOf(it, boxes) }, LedgerEntry::txId)), leg.moves, proven)
            // As written first: a box put down right after the slot ran empty is not where the item came from.
            val came = played(boxes = false).takeIf { it.known } ?: played(boxes = true)
            val readOut = page.complete || steps.ranOut || limit >= MAX_FETCH
            if (came.known || readOut) return came
            limit *= SENDER_DEEPER
        }
    }

    // Plays a slot's [rows], oldest first: each of the [moves] could have taken whatever had come in since the slot was last empty.
    // ponytail: the least the slot held within the read is taken for empty, so what lies in an item sorter for good is passed
    // over and the answer not proven; its balance from the first row on would tell, at the cost of a container's whole history for
    // a line.
    private fun replayed(rows: List<LedgerEntry>, moves: Set<Long>, proven: Boolean): Came {
        val came = ArrayList<LedgerEntry>()
        // Came in since the slot was last empty, and not told of yet.
        val fresh = ArrayList<LedgerEntry>()
        var held = -rows.runningFold(0) { sum, row -> sum + row.qty }.min()
        var earlier = held > 0
        var found = 0
        var known = true
        for (row in rows) {
            held += row.qty
            if (row.qty > 0) fresh += row
            if (row.qty < 0 && row.txId in moves) {
                found++
                came += fresh
                fresh.clear()
                if (earlier) known = false
            }
            if (held == 0) {
                fresh.clear()
                earlier = false
            }
        }
        return Came(came, known && found >= moves.size, proven)
    }
}

// What a player let go of whose row has the thing it was in for its other end.
private val GIVING = setOf(Cause.CONTAINER_THROW, Cause.CONTAINER_PLACE_UNPACK, Cause.BUNDLE_DUMP, Cause.CP_CONTAINER_ADD)

private const val PASS_MILLIS = 100L
private const val SENDER_READ = 200
private const val SENDER_DEEPER = 8

// Of one line: a long pipe is a place a hopper, and two hoppers passing an item between them never end.
private const val SENDER_PLACES = 128
private const val SENDER_STEPS = 40_000
private const val SENDER_PAGE_STEPS = 200_000

internal const val FOLD_MILLIS = 60_000L

// A farm's hopper, dispenser or crafter repeats the same move every minute or two for hours: at a minute's gap each was a line of its own.
private const val MACHINE_FOLD_MILLIS = 3_600_000L

// One smelt is a row of what went in and one of what came out, with a row of fuel every so often, and furnaces side by side
// take turns: a stack smelted was 171 lines of nobody's, and who had filled the furnace stood pages below them.
private val FURNACE_CAUSES = setOf(Cause.SMELT, Cause.FURNACE_FUEL_CONSUME, Cause.FURNACE_FUEL_REMAINDER)

private val MACHINE_CAUSES =
    Action.HOPPER.causes + Action.DISPENSER.causes + Cause.DISPENSER_EJECT + Cause.CRAFTER_CONSUME + Cause.CRAFTER_EMIT +
        FURNACE_CAUSES

internal class Folded(val first: Line, var rows: Int, var amount: Int, var oldest: Long) {
    val twins: MutableList<LedgerEntry> = ArrayList(first.twins)

    /** Every row of it, where a machine carried the item and whose the item was is still to be told. */
    val carried: MutableList<LedgerEntry> = listOfNotNull(carriedOn(first)).toMutableList()

    var sent: Sent? = null
}

private fun carriedOn(line: Line) = (line.anchor.source as? LedgerEntry)?.takeIf { it.cause in CARRYING_CAUSES }

internal fun folded(lines: List<Line>, all: Boolean): List<Folded> {
    val out = ArrayList<Folded>()
    for (line in lines) {
        val run = if (all) null else candidates(out, line).firstOrNull { continues(it, line) }
        if (run != null) {
            run.rows++
            run.amount += line.fold.amount
            run.oldest = line.timestamp
            run.twins += line.twins
            carriedOn(line)?.let { run.carried += it }
        } else {
            out += Folded(line, 1, line.fold.amount, line.timestamp)
        }
    }
    return out
}

// The runs a line may join: the last one, or for a furnace's line any since the last thing that was not a furnace's.
private fun candidates(runs: List<Folded>, line: Line): Sequence<Folded> {
    val newest = runs.asReversed().asSequence()
    return if (line.cause in FURNACE_CAUSES) newest.takeWhile { it.first.cause in FURNACE_CAUSES } else newest.take(1)
}

private fun continues(run: Folded, line: Line): Boolean {
    val window = if (line.cause in MACHINE_CAUSES) MACHINE_FOLD_MILLIS else FOLD_MILLIS
    return run.first.fold.same == line.fold.same && run.first.fold.undone == line.fold.undone && run.oldest - line.timestamp <= window
}

internal class Paged(val runs: List<Folded>, val more: Boolean)

internal fun shownOf(found: List<Line>, query: LookupQuery): List<Line> =
    (query.rolledBack?.let { wanted -> found.filter { it.fold.undone == wanted } } ?: found).sortedByDescending { it.timestamp }

internal fun paged(found: Found, query: LookupQuery): Paged {
    val matched = shownOf(found.lines, query)
    val runs = folded(matched, query.all)
    // The read stops before the filter runs, so a cut-short page must say so even when few rows matched. One that saw
    // everything folded it all into these.
    val more = runs.size > query.limit * query.page || !found.complete && matched.size > query.wanted
    return Paged(runs.drop(query.limit * (query.page - 1)).take(query.limit), more)
}

// Whether [lines] hold the page to its end: a run past it, and none on it that an older row could still join. A furnace's
// run stays open under the runs after it, and a page cut there would count its smelts short.
// ponytail: a bank of furnaces that writes over MAX_FETCH rows an hour never closes its runs, and the answer says it is not
// whole; a cursor kept between passes, as for `deepened`, if such banks turn up.
internal fun fills(lines: List<Line>, query: LookupQuery): Boolean {
    val runs = folded(shownOf(lines, query), query.all)
    val wanted = query.limit * query.page
    if (runs.size <= wanted || query.all) return runs.size > wanted
    val closed = runs.indexOfLast { it.first.cause !in FURNACE_CAUSES } + 1
    val end = runs.minOf { it.oldest }
    return runs.subList(minOf(closed, wanted), wanted).none { it.oldest - end <= MACHINE_FOLD_MILLIS }
}
