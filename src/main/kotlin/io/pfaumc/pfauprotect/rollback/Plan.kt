package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.attribution.blockOf
import io.pfaumc.pfauprotect.attribution.mountOf
import io.pfaumc.pfauprotect.attribution.nameOf
import io.pfaumc.pfauprotect.attribution.quiet
import io.pfaumc.pfauprotect.attribution.sameBlock
import io.pfaumc.pfauprotect.capture.block.lootWaitsIn
import io.pfaumc.pfauprotect.capture.block.reshaped
import io.pfaumc.pfauprotect.capture.block.tableIn
import io.pfaumc.pfauprotect.capture.block.tookTable
import io.pfaumc.pfauprotect.capture.entity.changedBetween
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.item.ENTITY_ITEM_SLOT
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.MAX_UNDO_DEPTH
import io.pfaumc.pfauprotect.storage.RocksItemLog
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.Tag
import net.minecraft.world.level.block.CopperBulbBlock
import net.minecraft.world.level.block.entity.SignText
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import java.util.UUID
import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs
import kotlin.math.sign

/**
 * What a row stands for: a rollback's own, whose creative marks open a millisecond after it, or dynamite going off: what
 * stood there before the dynamite is gone back to through it, the dynamite is not.
 */
enum class By { ANYONE, ROLLBACK, FUSE }

/** One row of a position, which went from `before` to `after`. */
class Step(
    val before: String,
    val after: String,
    val payloadBefore: ByteArray?,
    val timestamp: Long = 0,
    val by: By = By.ANYONE,
    // Read only where the block stayed, its name is the same whoever wrote last, and what the tag says tells; and where the
    // block came with loot to roll.
    val payloadAfter: ByteArray? = null,
)

/** What undoing a position comes to: `back` is the step whose `before` it returns to, null for none. */
class Settled(val back: Step?, val conflict: Boolean) {
    // The writing goes back alone where the block itself is not the steps' to take back: water somebody else poured in stays.
    internal fun standingAs(state: String): Settled = when {
        back == null || quiet(back.before) == quiet(state) -> this
        else -> Settled(Step(state, back.after, back.payloadBefore, back.timestamp, back.by, back.payloadAfter), conflict)
    }
}

/**
 * One slot posting given back: `qty` above zero is what left the slot and goes back in, below zero is
 * what arrived and is taken out again. `lead` is where it went or came from, which is where a rollback
 * that put it back goes looking for it. `made` is one of it as it was then, made with the plan where it is
 * made at all: a box or a bundle gets its contents from the ledger, which the region threads must not read.
 * `undoes` is set where the rollback undoes an earlier one: how much of that one's own work this gives back, none where the
 * two only cancel out. Whoever that rollback took it from is on record, and is not looked for anew. `dispensed`, it is what
 * a dispenser gave up for an entity that goes or comes along.
 */
class Refill(
    entry: LedgerEntry,
    val form: ByteArray,
    val made: Made? = null,
    val undoes: Int? = null,
    internal val dispensed: Boolean = false,
) {
    val at = entry.holder as Container
    val formId: Long = entry.itemFormId
    val damage: Int? = entry.damage

    // What cancels out with another moves neither way: moved out and in again, what is no longer there would be made anew.
    val qty: Int = if (undoes == null) -entry.qty else if (entry.qty > 0) -undoes else undoes
    val posting: PostingRef = entry.ref
    val lead: Holder = entry.counterparty
    val timestamp: Long = entry.timestamp
}

/**
 * What the rows say an entity was: `before`, its whole NBT before the first of them; `health`, what it had
 * before the first blow, which goes back too, while a hand's change otherwise leaves health as it is; `left`,
 * a frame as the newest change the filter keeps left it, null for any other entity; `commanded`, the keys a command
 * rewrote.
 */
class EntityTags(
    val before: ByteArray?,
    val health: Float?,
    val left: ByteArray?,
    val commanded: Set<String>,
    // Whether an earlier rollback left it as it was before that row.
    val backTo: (rollback: EntityRow, row: EntityRow) -> Boolean,
)

// Where an entity keeps what it holds, and the notes of that.
internal val HOLDING = setOf("Items", "Inventory", "equipment", "Item", "BukkitValues")

// What is done to an entity that stays.
private val LIVING = setOf(EntityKind.CHANGED, EntityKind.MOVED)

/** What the slots of an entity did since the moment it goes back to: [undone] with it, and what [others] did, which stays. */
class SlotMoves(val undone: List<LedgerEntry> = emptyList(), val others: List<LedgerEntry> = emptyList())

/**
 * What a rollback does to one entity. `oldest` is the row of its `story` in the window that says what the
 * entity goes back to. `slots` are what its own slots gave up or took since, given back along with it.
 */
class EntityPlan(
    val at: WorldBlock,
    story: List<EntityRow>,
    val oldest: EntityRow,
    tags: EntityTags,
    val moves: SlotMoves,
    val bucket: Bucketed?,
) {
    val slots: List<LedgerEntry> get() = moves.undone

    val uuid: UUID get() = oldest.uuid
    val type: String get() = oldest.type

    val before: ByteArray? = tags.before
    val health: Float? = tags.health
    val left: ByteArray? = tags.left
    val commanded: Set<String> = tags.commanded

    private val told = story.sortedWith(ENTITY_ROW_ORDER)
    private val reached = HashMap<EntityRow, Set<EntityRow>>()
    private val unmatched = Unmatched(told, EntityRow::timestamp, { it.cause == Cause.ROLLBACK }) { rollback, row ->
        when (rollback.kind) {
            EntityKind.CREATED -> row.kind == EntityKind.REMOVED
            EntityKind.REMOVED -> row.kind == EntityKind.CREATED
            else -> row.kind in LIVING && reached.getOrPut(rollback) { backTo(rollback, tags) }.let { it.isEmpty() || row in it }
        }
    }

    // One narrowed to a player took back what that one did and nothing that was done before it, and one that undid a rollback
    // only that; none told by what it says it was then, and it is the first there is.
    private fun backTo(rollback: EntityRow, tags: EntityTags): Set<EntityRow> = told.filterTo(HashSet()) {
        it.kind in LIVING && it !== rollback && it.timestamp <= rollback.timestamp && tags.backTo(rollback, it)
    }

    /** When the earlier rollback this one undoes worked on it; null for none. */
    val undoes: Long? = unmatched.rollback?.timestamp

    /** As its slot 0, by which what a rollback settles for it is kept. */
    val place = EntitySlot(oldest.uuid, 0)

    // What fell out of it when it went, and what a hand took off it in passing: shorn wool.
    val drops: List<UUID> = story.filterNot { unmatched.settled(it.timestamp) }.flatMap { it.drops }
    val fallen: List<Fell> = drops.map { Fell(it, place) }

    // It went within the window even when its oldest row was a change: a wolf whose armour broke under the
    // blows that then killed it is brought back, not looked for alive to be changed back.
    val removed = story.any { it.kind == EntityKind.REMOVED }

    // Struck and nothing else, so nothing but health goes back – not what its owner did to it since.
    val healOnly = story.isStruckOnly

    // Led away within the window, first or after a change: an allay robbed of its item and then handed another
    // follows the thief off, and goes back to where the first row found it.
    val led = story.any { it.kind == EntityKind.MOVED }

    // Changed by a hand within the window, not only led: a horse tamed on the ride, an allay handed an item. Only
    // then does one led away get its NBT back too; one only walked off on a lead keeps what its owner did to it since.
    val changed = story.any { it.kind == EntityKind.CHANGED && it.cause != Cause.ENTITY_HURT }

    /** What this undoes of an earlier rollback with the whole of it; nothing where it undoes none. */
    val undid: List<Undid> = listOfNotNull(undoes?.let { Undid(place, at, it) })

    /**
     * So many of each form the earlier rollback undone here put into its slots and nobody took out since. That is not to be
     * laid down when the entity is taken away: whoever it was taken from gets it again.
     */
    internal val put: Map<Long, Int>
        get() {
            val (given, since) = (moves.undone + moves.others).partition { it.cause == Cause.ROLLBACK }
            return given.groupBy { it.itemFormId }.mapValues { (form, all) ->
                all.sumOf { it.qty } + minOf(0, since.filter { it.itemFormId == form }.sumOf { it.qty })
            }
        }

    /** Whether [now] is another entity than the one to go back to, by what a hand or a command can change. */
    internal fun differs(now: ByteArray): Boolean {
        val wanted = nbtOf(checkNotNull(before) { "$type $uuid has nothing to go back to" })
        val current = nbtOf(now)
        // What others put in or took stays: with nothing of the slots left to undo, they are as they should be.
        if (moves.others.isNotEmpty() && moves.undone.isEmpty()) for (key in HOLDING) listOf(wanted, current).forEach { it.remove(key) }
        if (changedBetween(wanted, current)) return true
        return commanded.any { wanted.get(it) != current.get(it) }
    }

    /** Whether an earlier rollback answered already for what its slots did at this time. */
    internal fun settled(at: Long) = unmatched.settled(at)
}

// An item leaves a block a moment before or after the row that says why.
private const val SETTLED_SLACK_MILLIS = 50L

/**
 * What is left of the rows of one place, oldest first, once each rollback among them is set against what it undid: a break
 * and the rollback of it come to nothing, and who has the drops was asked for them then.
 */
internal class Unmatched<S>(rows: List<S>, time: (S) -> Long, isRollback: (S) -> Boolean, undoes: (rollback: S, row: S) -> Boolean) {
    private val left = ArrayList<S>()
    private val settled = ArrayList<LongRange>()

    init {
        for (row in rows) {
            val from = if (isRollback(row)) left.indexOfFirst { undoes(row, it) } else -1
            if (from < 0) {
                left += row
            } else {
                settled += time(left[from]) - SETTLED_SLACK_MILLIS until time(row)
                left.subList(from, left.size).clear()
            }
        }
    }

    /** The newest rollback nothing undid since. */
    val rollback: S? = left.lastOrNull(isRollback)

    fun settled(at: Long) = settled.any { at in it }
}

internal val List<EntityRow>.isStruckOnly get() = all { it.cause == Cause.ENTITY_HURT }

/**
 * A mob taken up in a bucket: the bucket it went into, and the one it was before, in the slot of the
 * player who took it, `at` that moment. Brought back, the mob would be in the world and in the bucket at once.
 */
class Bucketed(val player: UUID, val withMob: Long, val empty: Long, val mob: UUID, val at: Long)

/** What a position held before the players first touched it, where the window opens on their work. */
class Beginning(val state: String, val tag: ByteArray? = null)

/**
 * What the rows around the undone ones say of a position: how it was before the players' work, and `retaken`, whether
 * somebody else put the block here after the last of the steps. It is theirs then, also where it is the same one. `wiped`: a
 * command put another chest over one nobody had opened, whose loot went nowhere. `unopened`: an earlier rollback put the
 * chest back with its loot still to be rolled.
 */
class Around(val first: Beginning? = null, val retaken: Boolean = false, val wiped: Boolean = false, val unopened: Boolean = false)

/**
 * What a position gave up: the item plane's side of the breaks, whose transactions also say what fell out of it,
 * and the items it dropped when something other than a hand, a command too, broke it. `plants` is who took a plant out of the flower pot
 * there, and who put one in, below zero. `undoes` is the step of an earlier rollback that this one undoes.
 */
class GivenUp(
    val breaks: List<LedgerEntry> = emptyList(),
    val dropped: List<UUID> = emptyList(),
    val plants: List<Trace> = emptyList(),
    val undoes: Step? = null,
)

/**
 * Everything a rollback does at one position: its block rows newest first, its slot postings, and the
 * entities whose story starts here.
 */
class PositionPlan(
    val at: WorldBlock,
    val steps: List<Step>,
    val refills: List<Refill> = emptyList(),
    val entities: List<EntityPlan> = emptyList(),
    val gone: GivenUp = GivenUp(),
    around: Around = Around(),
) {
    val origin: String? = around.first?.state
    val originTag: ByteArray? = around.first?.tag
    val retaken: Boolean = around.retaken

    // An earlier rollback that took a table away rolled nothing either, so the undoing of it may give the table back.
    val wiped: Boolean = around.wiped || steps.lastOrNull()?.let {
        it.by == By.ROLLBACK && tookTable(it.payloadBefore, it.payloadAfter) && !lootWaitsIn(it.payloadAfter)
    } == true
    private val unopened = around.unopened

    /**
     * The very block stood here all along: what it holds now is what its postings speak of. Not so where a row itself
     * took its loot table away: it held nothing before that but the table.
     */
    internal val stayed: Boolean
        get() = steps.all { sameBlock(it.before, it.after) && !tookTable(it.payloadBefore, it.payloadAfter) }

    /**
     * Whether the block goes back to waiting for its loot, holding [contents] now: its [tag] says so, nobody rolled it since,
     * and nothing in it is left by the postings for somebody else.
     */
    internal fun unrolls(tag: ByteArray?, contents: List<Pair<ItemKey, Int>?>?): Boolean =
        !stayed && lootWaitsIn(tag) && !leavesSome(contents)

    /**
     * Whether the block [standing] there now, holding [contents], is not to make way for [target]. Air is nobody's: what the
     * players broke goes back whoever emptied the place after them. And a chest does not go from under what is still in it.
     */
    internal fun inTheWay(standing: String, target: String?, contents: List<Pair<ItemKey, Int>?>?): Boolean {
        val emptied = target != null && blockOf(target) != blockOf(standing) && strands(contents)
        return emptied || retaken && blockOf(standing) != "minecraft:air"
    }

    // Whether undoing an earlier rollback would take the block away with something in it that is not taken out: put there
    // since, or left out by the filter. Not told of one whose loot was still to be rolled: what is in it now may be the loot.
    private fun strands(contents: List<Pair<ItemKey, Int>?>?): Boolean = gone.undoes != null && !unopened && leavesSome(contents)

    private fun leavesSome(contents: List<Pair<ItemKey, Int>?>?): Boolean {
        val left = HashMap<ItemKey, Int>()
        for (refill in refills) left.merge(ItemKey(refill.form, null), refill.qty, Int::plus)
        // More went out than came in: that is what fell out of the first one.
        left.replaceAll { _, qty -> minOf(qty, 0) }
        for ((key, count) in contents.orEmpty().filterNotNull()) left.merge(ItemKey(key.form, null), count, Int::plus)
        return left.values.any { it > 0 }
    }

    /**
     * The state the players first found, unless what stands there now reads otherwise than it did: a sign put anew is blank,
     * and a chest a command put there has loot to roll.
     */
    internal fun originFor(payload: ByteArray?): String? {
        val written = writtenIn(originTag)
        val reads = written.isEmpty() || writtenIn(payload) == written
        return origin?.takeIf { reads && (!brought(payload) || tableIn(payload) == tableIn(originTag)) }
    }

    /** Whether the table in the [payload] of what stands there is the one the steps left it with, water poured in since or not. */
    internal fun brought(payload: ByteArray?): Boolean {
        val left = steps.firstOrNull { it.payloadAfter != null || nameOf(it.before) != nameOf(it.after) }?.payloadAfter
        return tableIn(payload)?.let { it == tableIn(left) } == true
    }

    /** Whether the crafter standing there is one the steps put down themselves in place of another: its slots are as they left them. */
    internal fun putThere(payload: ByteArray?): Boolean {
        val put = steps.indexOfFirst { nameOf(it.before) != nameOf(it.after) }
        if (put < 0 || nameOf(steps[put].after) != "minecraft:crafter") return false
        return Setting.of(payload)?.disabled == steps.take(put).firstNotNullOfOrNull { Setting.of(it.payloadAfter)?.disabled }.orEmpty()
    }

    /** The slots to go off in the crafter standing there which hold what this rollback does not take out: they stay on. */
    internal fun heldOn(setting: Setting?, payload: ByteArray?, contents: List<Pair<ItemKey, Int>?>?): Set<Int> {
        if (setting?.disabled == null || Setting.of(payload)?.disabled == null) return emptySet()
        val taken = refills.filter { it.qty < 0 }.groupingBy { it.at.slot }.fold(0) { n, refill -> n - refill.qty }
        return setting.disabled.filterTo(HashSet()) { slot -> (contents?.getOrNull(slot)?.second ?: 0) > (taken[slot] ?: 0) }
    }
}

// ponytail: a bigger circuit than this is followed no further, and a bulb past it may stay turned over.
private const val CARRIER_LIMIT = 4096

class ChunkPlan(val chunkX: Int, val chunkZ: Int, val positions: List<PositionPlan>) {
    // What stood where the rollback changed the world, for its neighbours to be told of once every chunk is done.
    internal val changed = LinkedHashMap<BlockPos, BlockState>()

    // What a signal that comes back late is new to, as it stood once every chunk was back and nothing had been told yet.
    internal val held = HashMap<BlockPos, BlockState>()

    /** Finds them along the signal from the changed blocks: what carries one hands it on to two blocks away, through a solid one. */
    internal fun noteHeld(stateAt: (BlockPos) -> BlockState?) {
        fun beside(pos: BlockPos) = Direction.entries.map(pos::relative)
        val seen = changed.keys.flatMapTo(LinkedHashSet()) { beside(it) + it }
        val queue = ArrayDeque(seen)
        var carriers = 0
        while (queue.isNotEmpty()) {
            val pos = queue.removeFirst()
            val state = stateAt(pos) ?: continue
            if (turnsOver(state)) held[pos] = state
            if (state.isSignalSource && carriers++ < CARRIER_LIMIT) queue += beside(pos).flatMap { beside(it) + it }.filter(seen::add)
        }
    }

    // A copper bulb is lit or put out by each signal, a dispenser fires at it, and a repeater locked by it kept what it had.
    private fun turnsOver(state: BlockState) = state.block is CopperBulbBlock ||
        listOf(BlockStateProperties.TRIGGERED, BlockStateProperties.LOCKED).any { state.getValueOrElse(it, false) == true }
}

sealed interface Reading

// `positions` is set where the refusal is the position limit, which a smaller radius gets under. The API takes the
// English `reason`; the chat reads the line in its language.
class Refused(val phrase: Phrase, val positions: Int? = null) : Reading {
    val reason get() = phrase.en
}

/** What a rollback undoes past the places. */
class Aside(
    val deaths: List<EntityRow> = emptyList(),
    // What commands did to piles, but for what fell out of a block: nothing stands there to go back with it.
    val births: List<LedgerEntry> = emptyList(),
)

/** What was read for a plan: [rows] of blocks and entities with those only walked past, of which so many are [kept] of each. */
class Counts(val rows: Int, val postings: Int, private val kept: Int = rows, private val entities: Int = 0) {
    // Each on its own, as they are read.
    internal val over: Boolean get() = maxOf(kept, entities, postings) > MAX_ROLLBACK_ROWS

    internal operator fun plus(other: Counts) =
        Counts(rows + other.rows, postings + other.postings, kept + other.kept, entities + other.entities)
}

class Planned(
    val world: UUID,
    val chunks: List<ChunkPlan>,
    private val counts: Counts,
    private val aside: Aside = Aside(),
    // Where the other ends are of what a `/clone … move` carried to or from here, and the other halves of doors and beds here,
    // but for those planned already.
    val halves: Set<WorldBlock> = emptySet(),
) : Reading {
    val positions: Int get() = chunks.sumOf { it.positions.size }
    val rows: Int get() = counts.rows
    val postings: Int get() = counts.postings
    internal val over: Boolean get() = counts.over
    val deaths get() = aside.deaths
    val births get() = aside.births

    /** The places alone, with nothing of what is undone past them. */
    internal fun places() = Planned(world, chunks, counts, halves = halves)

    /** With what [other] undoes in the same world, chunk by chunk. */
    internal fun with(other: Planned) = Planned(
        world,
        (chunks + other.chunks).groupBy { it.chunkX to it.chunkZ }
            .map { (at, plans) -> ChunkPlan(at.first, at.second, plans.flatMap { it.positions }) },
        counts + other.counts,
        aside,
        halves + other.halves,
    )
}

/**
 * The readings with the other half of every door and every chest a `/clone … move` carried, read by [at]: undone alone, a
 * half gives back what is still in the other, or loses it. A half whose world is not open is left out.
 */
internal class Halves(private val at: (UUID, Set<WorldBlock>) -> Reading?) {
    fun joined(first: List<Reading>): List<Reading> {
        val plans = first.filterIsInstance<Planned>().associateByTo(LinkedHashMap()) { it.world }
        val known = plans.values.flatMapTo(HashSet()) { plan -> plan.chunks.flatMap { it.positions }.map { it.at } }
        var fresh = plans.values.flatMap { it.halves }.filter(known::add)
        while (fresh.isNotEmpty()) {
            val found = fresh.groupBy { it.world }.mapNotNull { (world, spots) -> at(world, spots.toSet()) }
            // Whom the players killed there and what they made in that world was not asked for.
            val more = found.filterIsInstance<Planned>().map(Planned::places)
            for (plan in more) plans.merge(plan.world, plan, Planned::with)
            val over = plans.values.any { it.over }
            // One refused refuses the whole: half of it would be done otherwise.
            val refused = found.firstOrNull { it is Refused }
                ?: if (over) tooMuch(History.BLOCK, "rows cap $MAX_ROLLBACK_ROWS with the other halves") else null
            if (refused != null) return listOf(refused)
            fresh = more.flatMap { it.halves }.filter(known::add)
        }
        return first.filter { it !is Planned } + plans.values
    }
}

/**
 * A position the window opens on in the middle of the players' work, standing again as it did before they
 * first touched it, is done: undone from the window's start it would get back their own TNT, their own
 * burnt walls. A wall or a pane is that block only in the shape it had. Where the window only changed the
 * block that stands there, its name says nothing: a door opened is done when it is shut as at first, and a
 * sign's state does not tell its text, so the steps decide.
 */
fun settle(standing: String, steps: List<Step>, origin: String?): Settled {
    // The block itself, with fire and running liquid kept as what they are: air a break left is not the
    // running water the stone was put into, and taking one for the other would skip the stone's break.
    val name = nameOf(standing)
    val replaced = steps.any { nameOf(it.before) != name || nameOf(it.after) != name }
    val rewritten = steps.any { it.before == it.after }
    val asBefore = when {
        origin == null -> false
        replaced -> name == nameOf(origin) && mountOf(standing) == mountOf(origin) &&
            // Both ways: of a vine only a lost side counts as reshaped.
            !reshaped(standing, origin) && !reshaped(origin, standing)
        else -> !rewritten && quiet(standing) == quiet(origin)
    }
    return if (asBefore) Settled(null, conflict = false) else settle(standing, steps)
}

/**
 * Blocks are compared, not whole states: a fence, a wire or a leaf changes its properties with its
 * neighbours and never gets a row for it.
 *
 * Standing on the `before` of the chain's oldest row means an earlier rollback already undid the chain,
 * so the walk is done rather than in conflict.
 *
 * Water and lava are one block at any level: a flow turns into a source between two sources with no row.
 */
fun settle(standing: String, steps: List<Step>): Settled = walk(standing, steps, Step::before, Step::after, ::sameBlock)

private fun <S> walk(standing: S, steps: List<Step>, before: (Step) -> S, after: (Step) -> S, same: (S, S) -> Boolean): Settled {
    var state = standing
    var back: Step? = null
    for (step in steps) {
        if (same(state, after(step))) {
            state = before(step)
            if (step.by != By.FUSE) back = step
        } else if (!same(state, before(step))) {
            return Settled(back, conflict = !same(state, before(steps.last())))
        }
    }
    return Settled(back, conflict = false)
}

/**
 * Mounted as no step had a block of that name, it is another one put there since. As at the origin it is the owner's
 * put back, where the steps replaced the block; where they only changed it, they may have remounted it themselves
 * before the window, and it has to be the origin's block through and through.
 */
internal fun remounted(standing: String, steps: List<Step>, origin: String?): Boolean {
    val mounts = steps.flatMap { listOf(it.before, it.after) }.filter { nameOf(it) == nameOf(standing) }.map(::mountOf)
    val replaced = steps.any { nameOf(it.before) != nameOf(it.after) }
    val asFirst = origin != null && nameOf(standing) == nameOf(origin) &&
        (if (replaced) mountOf(standing) == mountOf(origin) else quiet(standing) == quiet(origin))
    return mounts.isNotEmpty() && mountOf(standing) !in mounts && !asFirst
}

/** Standing and reading as before the players first touched it, a sign is done, whatever the steps wrote on it. */
internal fun readsAsFirst(standing: String, payload: ByteArray?, plan: PositionPlan): Boolean {
    val written = writtenIn(plan.originTag)
    return plan.origin != null && written.isNotEmpty() && quiet(standing) == quiet(plan.origin) && writtenIn(payload) == written
}

/**
 * [settle] for one block through all the steps, a sign or a spawner, by what is written there: what somebody else
 * wrote since stays, and a step with one tag, water poured in, left the writing as it was. Null for anything else, and
 * where the steps wrote nothing and nobody did since: then the states decide.
 * An earlier rollback in the way may have undone somebody else's edit, which is not to be walked back into: the walk
 * that runs into one is made again without them.
 */
internal fun settleText(standing: String, payload: ByteArray, steps: List<Step>): Settled? {
    if (!steps.all(::tellsWriting)) return null
    val before = steps.associateWith { writtenIn(it.payloadBefore ?: it.payloadAfter) }
    val after = steps.associateWith { writtenIn(it.payloadAfter ?: it.payloadBefore) }
    fun by(some: List<Step>) = walk(writtenIn(payload), some, before::getValue, after::getValue) { a, b -> a == b }
    val walked = if (by(steps).conflict) steps.filterNot { it.by == By.ROLLBACK }.ifEmpty { steps } else steps
    val settled = by(walked)
    val states = walk(quiet(standing), walked, { quiet(it.before) }, { quiet(it.after) }) { a, b -> a == b }
    return when {
        settled.back == null && !settled.conflict && poured(states, walked.last(), standing) -> states
        settled.conflict || steps.any { before[it] != after[it] } -> settled.standingAs(states.back?.before ?: standing)
        else -> null
    }
}

// The writing is back already, and the block stands as the steps left it: the water they poured in goes. Poured in
// between them by somebody else, it is no step's `before` on the way back, and stays.
private fun poured(states: Settled, first: Step, standing: String): Boolean =
    !states.conflict && states.back === first && quiet(first.before) != quiet(standing)

// One that changed the tag alone has to have both on record: with one it does not say what was written. Nor does a
// book put on a lectern, whose page then stands open with nothing said of it.
internal fun tellsWriting(step: Step): Boolean {
    if (step.payloadAfter == null && "has_book=false" in step.before && "has_book=true" in step.after) return false
    val tags = listOfNotNull(step.payloadBefore, step.payloadAfter).size
    return nameOf(step.before) == nameOf(step.after) && tags >= (if (step.before == step.after) 2 else 1)
}

// A container's name and its lock.
internal val LABELS = setOf("CustomName", "lock")

// What a hand or a command writes in a tag and the block never changes by itself. The rest of it moves on its own,
// a spawner's countdown or a command block's last output, and other plugins keep their data there.
private val WRITTEN = listOf(
    "front_text", "back_text", "is_waxed", "SpawnPotentials", "normal_config", "ominous_config",
    "Command", "auto", "profile", "patterns", "Page", "disabled_slots",
) + LABELS

/** The page a lectern's tag, or a turned page's, stands open at; null with no book on it. */
internal fun pageOf(payload: ByteArray?): Int? = payload?.let(::nbtOf)?.getInt("Page")?.getOrNull()

/** What a block's tag says, for two of them to be compared by, whatever else about them moved on by itself. */
internal fun writtenIn(payload: ByteArray?): Map<String, Any> {
    val tag = payload?.let(::nbtOf) ?: return emptyMap()
    return WRITTEN.mapNotNull { key -> tag.get(key)?.let { key to written(key, it, tag) } }.toMap()
}

private fun written(key: String, value: Tag, tag: CompoundTag): Any = when (key) {
    // By the letters: an imported text has none of the styling the sign itself keeps.
    "front_text", "back_text" -> SignText.CODEC.parse(NbtOps.INSTANCE, value).result().getOrNull()
        ?.let { side -> Triple(side.getMessages(false).map { it.string }, side.color, side.hasGlowingText()) } ?: value
    // With nothing to choose from, a spawner keeps to the mob an egg gave it; otherwise it draws the next one itself.
    "SpawnPotentials" -> (value as? ListTag)?.takeUnless { it.isEmpty() }
        ?: tag.getCompoundOrEmpty("SpawnData").getCompoundOrEmpty("entity").getStringOr("id", "")
    else -> value
}

/**
 * What a dispenser put down is the item it gave up: taken away, that goes back in, and brought back by the undoing of a
 * rollback, it goes out again. The dispenser stands beside it, where no row of a player's or of the entity's event leads
 * and the words may leave its slots out, so it is found by where the entity's own item came from. Its rows are filed a tick
 * after the entity's, so they are looked for past the window's end too.
 */
internal class Dispensed(private val ledger: RocksItemLog, private val world: UUID) {
    /** Why the dispensers' part cannot be told, and the entity must not go without it. */
    var refused: Refused? = null
        private set

    fun with(entities: List<EntityRow>): List<LedgerEntry> {
        val found = LinkedHashMap<PostingRef, LedgerEntry>()
        // How many of the entities each posting stands for.
        val times = HashMap<PostingRef, Int>()
        val stories = HashMap<UUID, List<LedgerEntry>>()
        for (row in entities.filter(::comesOrGoes)) {
            val story = stories.getOrPut(row.uuid) { givenUpFor(row.uuid)?.let(::storyOf).orEmpty() }
            val moved = if (row.cause == Cause.PLACE_ENTITY_ITEM) story.firstOrNull() else movedBy(row, story)
            if (moved != null && times.merge(moved.ref, 1, Int::plus) == 1) found[moved.ref] = moved
        }
        // Two brought back at once by an older build went out as one: with only one of them taken away, the other's item would
        // come back too, and be there twice.
        return found.values.filter { it.cause != Cause.ROLLBACK || it.qty > 0 || -it.qty <= times.getValue(it.ref) }
    }

    private fun comesOrGoes(row: EntityRow) = when (row.kind) {
        EntityKind.CREATED -> row.cause == Cause.PLACE_ENTITY_ITEM || row.cause == Cause.ROLLBACK
        EntityKind.REMOVED -> row.cause == Cause.ROLLBACK
        else -> false
    }

    private fun givenUpFor(uuid: UUID): LedgerEntry? {
        val item = EntitySlot(uuid, ENTITY_ITEM_SLOT)
        val came = read(item, 0..Long.MAX_VALUE) { it.cause == Cause.DISPENSER_EJECT && it.holder == item }.firstOrNull()
        val box = (came?.counterparty as? Container)?.takeIf { it.world == world } ?: return null
        return read(box, came.timestamp..came.timestamp) { it.txId == came.txId && it.counterparty == item }.firstOrNull()
    }

    // Given up, back in by a rollback, out again by the undoing of it, and so on. Each by a transaction of its own.
    private fun storyOf(out: LedgerEntry): List<LedgerEntry> = generateSequence(out) { last ->
        ledger.giverOf(last.ref)?.let { by ->
            val next = read(out.holder, out.timestamp..Long.MAX_VALUE) {
                it.txId == by && it.qty.sign == -last.qty.sign && it.itemFormId == out.itemFormId
            }
            next.firstOrNull { it.holder == out.holder } ?: next.firstOrNull()
        }
    }.take(MAX_UNDO_DEPTH).toList()

    // What went in as a rollback took the entity away, or out as one brought it back. One that brought it back after somebody
    // broke it is none of the dispenser's.
    private fun movedBy(row: EntityRow, story: List<LedgerEntry>): LedgerEntry? {
        if (story.size < 2) return null
        val run = ledger.wholeRuns(row.timestamp, row.timestamp)
        val sign = if (row.kind == EntityKind.REMOVED) 1 else -1
        val alike = story.drop(1).filter { it.qty.sign == sign }
        // A rollback from before they were kept on record is known by its moment alone, and its rows are not all of one.
        val unrecorded = sign > 0 && ledger.runsAt(row.timestamp).isEmpty()
        return alike.firstOrNull { it.timestamp in run }
            ?: if (unrecorded) alike.minByOrNull { abs(it.timestamp - row.timestamp) } else null
    }

    private fun read(holder: Holder, window: LongRange, keep: (LedgerEntry) -> Boolean): List<LedgerEntry> {
        val page = ledger.holderPage(holder, window.first, window.last, limit = MAX_ROLLBACK_ROWS, keep = keep, steps = WALK_BUDGET)
        refused = refused ?: when {
            !page.complete -> tooMuch(History.ITEM, "item walk budget $WALK_BUDGET of $holder")
            page.unreadable > 0 -> unreadable(page.unreadable)
            else -> null
        }
        return page.entries
    }
}
