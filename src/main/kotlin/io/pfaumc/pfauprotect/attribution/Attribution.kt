package io.pfaumc.pfauprotect.attribution
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.Registries
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.entity.Entity
import org.bukkit.entity.Projectile
import org.bukkit.persistence.PersistentDataType
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

// How long a note stands for. It has to cover one step of a chain and no more: water reaching the
// next position and fire reaching the next block each write a fresh note where they arrived, so an
// arbitrarily long chain stays attributed while nothing is remembered for long. The long horizon
// between a block being placed and being set off is the journal's business, not this table's.
internal const val NOTE_MILLIS = 30_000L

// A block gives way in the tick the support goes or up to two after it, and two ticks are 100 ms only at
// a full 20 TPS: under the very TNT being traced a fall came 206 ms after its support, and was nobody's.
// The window is wall-clock because a note may be read on another region, whose tick counter is not this
// one's. Every removal is noted, an explosion included, so a few seconds of them is still a small table.
internal const val SUPPORT_MILLIS = 2_000L

// Leaves decay on random ticks, a minute on average and several in the tail, long after the log that
// held them is gone. The note is written when the log goes, so this only has to outlast the decay.
internal const val FELLED_MILLIS = 10 * 60 * 1000L

// A frame or a painting looks at its wall every hundred ticks, so it can come down five seconds after the
// wall went; the rest is slack for a server running behind.
internal const val HANGING_MILLIS = 10_000L

// Long enough for a block to fall from the build limit. An entity that never lands – one that fell
// out of the world, or that a plugin took away – leaves its note behind, and nothing else drops it. One stuck in the air
// for longer, or over a restart, is told by what it carries itself ([carryFall]).
internal const val FLIGHT_MILLIS = 60_000L

// How long a catalyst's bloom off one death goes on spreading sculk.
internal const val KILL_MILLIS = 60_000L

private val FACES = listOf(
    Triple(1, 0, 0),
    Triple(-1, 0, 0),
    Triple(0, 1, 0),
    Triple(0, -1, 0),
    Triple(0, 0, 1),
    Triple(0, 0, -1),
)

private val DIAGONALS = (-1..1).flatMap { dx ->
    (-1..1).flatMap { dy -> (-1..1).map { dz -> Triple(dx, dy, dz) } }
}.filter { (dx, dy, dz) -> abs(dx) + abs(dy) + abs(dz) > 1 }

// The causes under which a row is what put the block at its position. Everything else is a row about
// a block that was already standing there — a break writes a row at the position it emptied, and the
// surviving half of a double chest is rewritten to `type=single` when its partner goes — and the
// actor of such a row put nothing down.
internal val PLACING_CAUSES = setOf(Cause.BLK_PLAYER_PLACE, Cause.BLK_CREATIVE_PLACE, Cause.BLK_BONEMEAL)

// The same for a liquid source: a bucket emptied by hand or by a dispenser.
internal val POURING_CAUSES = setOf(Cause.BLK_BUCKET, Cause.BLK_DISPENSER)

// And for a liquid that ran into its position: the flow's row carries who let it run.
internal val FLOWING_CAUSES = POURING_CAUSES + Cause.BLK_LIQUID_FLOW

// And for a fire: lit by hand, by lava or by a fireball, leapt from another fire, or left by a block that burnt.
internal val FIRING_CAUSES = setOf(Cause.BLK_PLAYER_USE, Cause.BLK_FIRE_SPREAD, Cause.BLK_FIREBALL, Cause.BLK_FIRE_BURN)

private const val SWEEP_MILLIS = 1_000L

private const val WATER = "minecraft:water"

internal val LIQUIDS = setOf(WATER, "minecraft:lava")

private fun waterlogged(state: String) = "waterlogged=true" in state

internal val AIRS = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")

internal fun blockNameOf(state: String) = state.substringBefore('[')

// Every position within `reach` of the centre along each axis, x outermost and z innermost.
internal fun cube(at: WorldBlock, reach: Int): Sequence<WorldBlock> = sequence {
    for (dx in -reach..reach) {
        for (dy in -reach..reach) {
            for (dz in -reach..reach) yield(at.copy(x = at.x + dx, y = at.y + dy, z = at.z + dz))
        }
    }
}

/**
 * Liquid that ran somewhere rather than was poured there. Its arrival writes no row, so it is the
 * air it ran into to anything that reads a position back, and a source poured into it was put down.
 */
internal fun flowing(state: String): Boolean = blockNameOf(state) in LIQUIDS && "level=" in state && "level=0]" !in state

/**
 * Somebody worked out rather than somebody witnessed. Whatever this file works out is `INFERRED`, or
 * `NEARBY` / `AGGRO` where the row it read only knew who stood near or whom a creeper was after; the direct source on the event — a TNT
 * entity whose source is a player — is the caller's own rung and the only one that may carry `FACT`.
 * A flight or an origin hands back the confidence it was noted with.
 */
data class Attributed(val actor: UUID, val confidence: Confidence = Confidence.INFERRED)

internal fun Entity.witnessed() = Attributed(uniqueId, Confidence.FACT)

/**
 * The player an item row may name. Such a row has no confidence of its own for its actor — its
 * confidence is about the movement — so a player who was only near is left off it rather than shown
 * as the one who did it; the block rows of the same chain say who was near.
 */
internal fun Attributed?.culprit(): UUID? = this?.takeIf { it.confidence != Confidence.NEARBY }?.actor

/**
 * The player a tracker note may keep. A note holds no confidence, and whatever reads it back takes the name
 * for a plain guess, so the one a creeper went off at is left to the journal, whose row says how it was.
 */
internal fun Attributed?.noted(): UUID? = this?.takeIf { it.confidence != Confidence.NEARBY && it.confidence != Confidence.AGGRO }?.actor

/**
 * A block between the position it broke loose from and the one it lands in. The form travels with the
 * block rather than being fetched back at the landing: the position it left is free the moment it leaves,
 * and whatever moves in there during the flight owns the note by then.
 */
data class Falling(
    val from: WorldBlock,
    val state: String,
    val by: Attributed?,
    val form: ByteArray? = null,
)

/** Where to ask the journal who let the [liquid] run that stands there as [standing]: in its own row, or in that of its source. */
internal class Pour(
    val liquid: WorldBlock,
    val standing: String,
    val causes: Set<Cause>,
    val source: WorldBlock = liquid,
    val state: String = standing,
)

/**
 * Who is behind a block change the event itself will not name. A player puts down TNT and walks away;
 * a week later somebody else lights it, and the explosion names nobody.
 *
 * Two rungs sit here: the tracker, a map lookup, is what an ordinary call gets; the journal costs a
 * seek and has a name of its own so that nobody reaches it without meaning to.
 */
class Attribution(
    private val registries: Registries,
    private val blocks: BlockLogs,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Note(val actor: UUID, override val at: Long, val state: String? = null) : Stamped

    // `actor` is null where nobody answers for it: a console's command, say. `state` is what a command left there.
    // Put into the [empty], it took nothing away that something could have stood on.
    private class Removal(val actor: UUID?, override val at: Long, val state: String? = null, val empty: Boolean = false) : Stamped

    private class Flight(val falling: Falling, override val at: Long) : Stamped

    private val placements = Notes<WorldBlock, Note>(NOTE_MILLIS, now)
    private val removals = Notes<WorldBlock, Removal>(SUPPORT_MILLIS, now)

    // An entity id handed out again before the sweep would otherwise collect a stranger's flight.
    private val flights = Notes<UUID, Flight>(FLIGHT_MILLIS, now)
    private val felled = Notes<WorldBlock, Note>(FELLED_MILLIS, now)
    private val kills = Notes<WorldBlock, Note>(KILL_MILLIS, now)
    private val cracks = Notes<WorldBlock, Note>(NOTE_MILLIS, now)

    /**
     * `state` is what was put down, and a note answers for that block and no other. A break notes the
     * position it emptied as much as a placement does, so without it the breaker would go on to
     * answer for whatever moves into the hole while the note stands. A crack noted there was of the block
     * that stood before, so it goes.
     */
    fun placed(at: WorldBlock, state: String, actor: UUID) {
        placements[at] = Note(actor, now(), state)
        cracks.remove(at)
    }

    /**
     * Every removal, whoever made it: a support taken away by an explosion, a piston or water
     * attributes what follows exactly as much as one taken away by hand.
     */
    fun removed(at: WorldBlock, actor: UUID?) {
        removals[at] = Removal(actor, now())
    }

    /**
     * The same of what a command changed. A cactus gives way a tick after its sand is gone, when the command is through; and
     * where a console took the sand, whoever dug beside it before is not behind the fall.
     */
    fun commanded(world: UUID, rows: List<BlockChange>) {
        for (row in rows) {
            if (row.before == row.after) continue
            val empty = row.before?.let(::blockNameOf) in AIRS
            removals[WorldBlock(world, row.x, row.y, row.z)] = Removal(row.actor, now(), row.after, empty)
        }
    }

    /**
     * Who put down the block that stands at this position, by the tracker alone. `standing` is the
     * state of the block being asked about, and the answer is refused unless the note was written
     * about that same block: TNT that moved into a position somebody else emptied a moment ago must
     * not lend that somebody to the explosion. The comparison is by block rather than by the whole
     * state, so a re-oriented or waterlogged variant still matches itself.
     */
    fun placerAt(at: WorldBlock, standing: String): Attributed? = noted(placements, at, blockNameOf(standing))?.let { Attributed(it.actor) }

    /** The last to put down one of [spots], each a place and the block standing there. */
    fun latestPlacer(spots: List<Pair<WorldBlock, String>>): Attributed? =
        spots.mapNotNull { (at, state) -> noted(placements, at, blockNameOf(state)) }.maxByOrNull { it.at }?.let { Attributed(it.actor) }

    // Most positions carry no note, and serialising the block's state for nothing is the expensive part.
    fun placerAt(at: WorldBlock, block: Block): Attributed? {
        if (placements[at] == null) return null
        return placerAt(at, block.blockData.asString)
    }

    /**
     * The same question of the journal: a seek, asked once per event on its region thread and never
     * per destroyed block. Only a placing row whose position did not already hold this block lends its actor.
     */
    fun journalPlacerAt(at: WorldBlock, standing: String, causes: Set<Cause> = PLACING_CAUSES): Attributed? =
        newestRowAt(at)?.let { placerIn(it, standing, causes) }

    /**
     * [journalPlacerAt] of the first of [pours], all in one world, that has an answer: one pass over the journal per event,
     * on its region thread. The find is noted at the liquid, so the chain carries on from there as from a fresh pour.
     */
    internal fun journalPourer(world: UUID, pours: Sequence<Pour>): Attributed? {
        var found: Pair<Pour, Attributed>? = null
        blocks.get(world)?.standingAmong(pours.distinctBy { it.source to it.causes }, Pour::source) { pour, row ->
            found = placerIn(row, pour.state, pour.causes)?.let { pour to it }
            found == null
        }
        val (pour, by) = found ?: return null
        by.noted()?.let { placed(pour.liquid, pour.standing, it) }
        return by
    }

    private fun placerIn(row: BlockRow, standing: String, causes: Set<Cause>): Attributed? {
        if (row.cause !in causes) return null
        val after = registries.keyOf(RegistryNamespace.BLOCK_STATE, row.stateAfter) ?: return null
        val before = registries.keyOf(RegistryNamespace.BLOCK_STATE, row.stateBefore) ?: return null
        val block = blockNameOf(standing)
        // Water stands in a block as well as by itself: let into one that was dry till then, it is asked of by its own name.
        val arrived = if (block == WATER && waterlogged(after)) {
            !waterlogged(before) && blockNameOf(before) != WATER
        } else {
            blockNameOf(after) == block && (blockNameOf(before) != block || flowing(before))
        }
        return if (arrived) journalActorOf(row) else null
    }

    /**
     * Who planted the sapling standing here, or fed it last: bone meal that only moved it a stage on is a row of the
     * same block before and after, which [journalPlacerAt] refuses, and the tree that grows out of it later is the
     * feeder's. One journal read, on the region thread, per tree.
     */
    fun planterAt(at: WorldBlock, standing: String): Attributed? {
        placerAt(at, standing)?.let { return it }
        val row = newestRowAt(at) ?: return null
        if (row.cause !in PLACING_CAUSES) return null
        val after = registries.keyOf(RegistryNamespace.BLOCK_STATE, row.stateAfter) ?: return null
        if (blockNameOf(after) != blockNameOf(standing)) return null
        return journalActorOf(row)
    }

    /**
     * Who put down the thing standing here, by the tracker and then the journal. `renote` copies a
     * journal find back into the tracker, so the chain that carries on from this position has a fresh
     * note to find.
     */
    fun placerOrJournal(at: WorldBlock, standing: String, causes: Set<Cause> = PLACING_CAUSES, renote: Boolean = false): Attributed? {
        placerAt(at, standing)?.let { return it }
        val found = journalPlacerAt(at, standing, causes) ?: return null
        if (renote) found.noted()?.let { placed(at, standing, it) }
        return found
    }

    /**
     * The same question for a block that arrived by flowing or by catching fire, which the tracker
     * knows nothing about. A neighbour lends its actor only where its note is about the block that
     * has just arrived, and the most recent of those wins rather than whichever face is tried first.
     * The find is copied onto this position before it is handed back, so the next step of the chain
     * has a note of its own to find and the window only ever has to cover one step.
     */
    fun carriedTo(at: WorldBlock, standing: String): Attributed? {
        placerAt(at, standing)?.let { return it }
        val found = around(placements, at, FACES, blockNameOf(standing)) ?: return null
        placed(at, standing, found.actor)
        return Attributed(found.actor)
    }

    /**
     * Who took away the support under a block that has just given way. The six faces are what carries
     * support and are searched first; a corner neighbour counts as a hit, which is a guess and reads as one.
     * Within either ring the most recent removal is the answer, but one that went by itself beside the block, as a leaf
     * decays, comes after any somebody stands behind, at a corner too. A command nobody answers for did take the support, and so did what
     * became of the block right under it.
     */
    fun supportRemoverAt(at: WorldBlock): Attributed? = dugBeside(at)?.actor?.let(::Attributed)

    /**
     * Who let the block fall that stands here as [standing]: whoever took its support away, or put it where it had none,
     * by hand or by a command. The later of the two did: before that it had nothing to fall from. Its support is the block
     * under it, and what became of one beside it since is asked only where nothing is known of that.
     */
    fun droppedBy(at: WorldBlock, standing: String): Attributed? {
        val block = blockNameOf(standing)
        val put = noted(placements, at, block)?.let { Removal(it.actor, it.at) }
        val ran = removals[at]?.takeIf { it.state?.let(::blockNameOf) == block }
        return listOfNotNull(tookAt(at.copy(y = at.y - 1)) ?: dugBeside(at), put, ran).maxByOrNull { it.at }?.actor?.let(::Attributed)
    }

    private fun tookAt(at: WorldBlock): Removal? = removals[at]?.takeUnless { it.empty }

    private fun dugBeside(at: WorldBlock): Removal? {
        val newest = listOf(FACES, DIAGONALS).mapNotNull { ring ->
            ring.mapNotNull { (dx, dy, dz) ->
                val took = tookAt(at.copy(x = at.x + dx, y = at.y + dy, z = at.z + dz))
                val under = dx == 0 && dz == 0 && dy < 0
                took?.let { it to (under || it.actor != null || it.state != null) }
            }.maxWithOrNull(compareBy({ (_, counts) -> counts }, { (took, _) -> took.at }))
        }
        return (newest.firstOrNull { (_, counts) -> counts } ?: newest.firstOrNull())?.first
    }

    /**
     * The leaves a felled log was holding up, noted when the log goes. Whoever fells last is who the
     * leaves answer to: a tree two players cut is the second one's by the time it drops.
     */
    fun felled(leaves: Collection<WorldBlock>, actor: UUID) {
        val note = Note(actor, now())
        for (leaf in leaves) felled[leaf] = note
    }

    /**
     * A death somebody stands behind, where it happened: a sculk catalyst nearby blooms from it, and the
     * sculk it spreads over the next seconds is that player's doing.
     */
    fun killed(at: WorldBlock, actor: UUID) {
        kills[at] = Note(actor, now())
    }

    /**
     * Brittle ice cracked under a player, or shaken by ice that gave way under one. Apart from placements: ice
     * somebody put down is no evidence of who cracked it. A crack nobody answers for clears the note: whoever cracked
     * the ice before is not behind what a wild mob wears through.
     */
    fun cracked(at: WorldBlock, actor: UUID?) {
        if (actor == null) cracks.remove(at) else cracks[at] = Note(actor, now())
    }

    // Ice that gave way takes its note along, so ice put back there later is cracked afresh.
    fun crackerAt(at: WorldBlock, gone: Boolean): Attributed? = (if (gone) cracks.remove(at) else cracks[at])?.let { Attributed(it.actor) }

    fun killerNear(at: WorldBlock, reach: Int): Attributed? = kills.fresh()
        .filter { (where, _) ->
            where.world == at.world &&
                abs(where.x - at.x) <= reach && abs(where.y - at.y) <= reach && abs(where.z - at.z) <= reach
        }
        .maxByOrNull { it.value.at }?.let { Attributed(it.value.actor) }

    /** Who cut down what held this leaf up, taken once: a leaf decays only once. */
    fun fellerOf(at: WorldBlock): Attributed? = felled.remove(at)?.let { Attributed(it.actor) }

    /**
     * Who emptied this very position a moment ago. A silverfish comes out of the block that was broken,
     * where the support search never looks: it asks about the cells around a block, not the block.
     */
    fun removerAt(at: WorldBlock): Attributed? = removals[at]?.actor?.let(::Attributed)

    /**
     * Who last changed this position, by the journal: the newest row there, if it is no older than
     * `within`, for when the tracker note is long gone. A seek: a frame or a painting that falls asks it
     * once on its region thread, a death asks it off the region thread for the blocks around it. Whoever ran the rollback that
     * put the block there is behind nothing that comes of it. Of what came of it at [asOf], nothing changed since is the cause.
     */
    fun journalRemoverAt(at: WorldBlock, within: Long = HANGING_MILLIS, asOf: Long? = null): Attributed? {
        val row = (if (asOf == null) newestRowAt(at) else blocks.get(at.world)?.standingBefore(at.x, at.y, at.z, asOf + 1)) ?: return null
        if (row.cause == Cause.ROLLBACK || now() - row.timestamp > within) return null
        return journalActorOf(row)
    }

    private fun newestRowAt(at: WorldBlock): BlockRow? = blocks.get(at.world)?.standingAt(at.x, at.y, at.z)?.row

    // A row may name a player who was only near the block, or the one a creeper went off at, and the
    // answer stays that and no more.
    private fun journalActorOf(row: BlockRow): Attributed? {
        val confidence =
            if (row.confidence == Confidence.NEARBY || row.confidence == Confidence.AGGRO) row.confidence else Confidence.INFERRED
        return row.actor?.let { Attributed(it, confidence) }
    }

    /**
     * Who put down a block anywhere within reach of this position, whatever block it was. A wither and
     * the golems are built out of blocks and appear when the last of them is placed, so the answer is
     * the most recent placement around the shape rather than one at a position the event names.
     */
    fun builderNear(at: WorldBlock, reach: Int): Attributed? =
        cube(at, reach).mapNotNull { placements[it] }.maxByOrNull { it.at }?.let { Attributed(it.actor) }

    // A falling block is attributed in two halves and positional state does not survive the flight:
    // what stands in the source position by the time the block lands is whatever took its place.
    fun tookOff(entity: UUID, falling: Falling) {
        flights[entity] = Flight(falling, now())
    }

    /** Who a block still in the air answers to, without landing it: it hurts what it falls on first. */
    fun flying(entity: UUID): Attributed? = flights[entity]?.falling?.by

    fun landed(entity: UUID): Falling? = flights.remove(entity)?.falling

    private var sweptAt = 0L

    // Asked every tick, done every second: one tick of a vein miner can park thousands of two-second notes, and a `/fill`
    // one for each of its blocks, which are too many to walk twenty times over. The kills go too, since every spreading
    // sculk block scans all of them.
    fun sweepRemovals() {
        val now = now()
        if (now - sweptAt in 0 until SWEEP_MILLIS) return
        sweptAt = now
        sweepShort()
    }

    private fun sweepShort() {
        removals.sweep()
        kills.sweep()
    }

    /**
     * Every table, which reclaims heap and nothing else — each read enforces its own window, so a
     * note left standing here can never be read as a valid one. Minutes apart is often enough.
     */
    fun sweep() {
        sweepShort()
        placements.sweep()
        flights.sweep()
        felled.sweep()
        cracks.sweep()
    }

    private fun noted(notes: Notes<WorldBlock, Note>, at: WorldBlock, block: String): Note? =
        notes[at]?.takeIf { it.state != null && blockNameOf(it.state) == block }

    private fun around(notes: Notes<WorldBlock, Note>, at: WorldBlock, offsets: List<Triple<Int, Int, Int>>, block: String): Note? =
        offsets.mapNotNull { (dx, dy, dz) -> noted(notes, at.copy(x = at.x + dx, y = at.y + dy, z = at.z + dz), block) }
            .maxByOrNull { it.at }
}

internal interface Stamped {
    val at: Long
}

// Each table states its window once: every read refuses a note older than it, and the sweep, which only
// reclaims heap, drops the same notes.
internal class Notes<K : Any, V : Stamped>(private val window: Long, private val now: () -> Long) {
    private val notes = ConcurrentHashMap<K, V>()

    operator fun set(key: K, note: V) {
        notes[key] = note
    }

    operator fun get(key: K): V? = notes[key]?.takeIf(::fresh)

    fun remove(key: K): V? = notes.remove(key)?.takeIf(::fresh)

    fun fresh(): Sequence<Map.Entry<K, V>> = notes.entries.asSequence().filter { fresh(it.value) }

    fun sweep() {
        val now = now()
        notes.values.removeIf { now - it.at > window }
    }

    private fun fresh(note: V) = now() - note.at <= window
}

// How long an origin stands for. An entity outlives every other note in this file: a wither built in
// the morning is still a wither in the evening. The origin is dropped when the entity goes, and this
// window only catches the ones whose going nobody saw.
internal const val ORIGIN_MILLIS = 6 * 60 * 60 * 1000L

/**
 * Which player an entity owes its existence to, and so who answers for the blocks it takes away. A
 * wither, a golem and a silverfish are summoned rather than born, and the server names none of them
 * on the event that destroys a block: without this rung every one of them reads as nobody.
 *
 * In memory only, and deliberately: an entity that outlived a restart is answered with nobody rather
 * than with a guess, because deriving an origin from the block journal would name the wrong wither the
 * first time two of them stood in one world. A summon is not a placement either, so the journal holds
 * nothing for this rung to fall back on. A projectile out of a dispenser is the exception: it carries
 * its origin in its own data ([carryOrigin]), because a shot can lie in an unloaded chunk across a
 * restart and strike when somebody walks up to it.
 */
class EntityOrigins(private val now: () -> Long = System::currentTimeMillis) {
    private class Note(val actor: UUID, override val at: Long, val confidence: Confidence) : Stamped

    private val origins = Notes<UUID, Note>(ORIGIN_MILLIS, now)

    // A dispenser set off by nobody but a witness hands the witness on as a witness.
    fun appeared(entity: UUID, actor: UUID, confidence: Confidence = Confidence.INFERRED) {
        origins[entity] = Note(actor, now(), confidence)
    }

    fun gone(entity: UUID) {
        origins.remove(entity)
    }

    /** Worked out from what a player did, never witnessed on the event that destroyed the block. */
    fun summonerOf(entity: UUID): Attributed? = origins[entity]?.let { Attributed(it.actor, it.confidence) }

    // The same, falling back on what a projectile carries once memory has lost it to a restart or the window.
    fun summonerOf(entity: Entity): Attributed? = summonerOf(entity.uniqueId) ?: (entity as? Projectile)?.let(::carriedOrigin)

    fun sweep() = origins.sweep()
}

private val FALL = NamespacedKey("pfauprotect", "fall")

internal fun carryFall(entity: Entity, falling: Falling) {
    val from = falling.from
    val place = "${from.world} ${from.x} ${from.y} ${from.z}"
    val by = falling.by?.let { "${it.actor} ${it.confidence.id}" } ?: "- -"
    val words = listOf(place, by, falling.form?.let(Base64.getEncoder()::encodeToString) ?: "-", falling.state)
    entity.persistentDataContainer.set(FALL, PersistentDataType.STRING, words.joinToString(" "))
}

// Taken off the entity as it is read. Anyone may edit an entity's data, so a bad value reads as no flight.
internal fun takeCarriedFall(entity: Entity): Falling? = runCatching {
    val words = entity.persistentDataContainer.get(FALL, PersistentDataType.STRING)?.split(' ')?.iterator() ?: return null
    entity.persistentDataContainer.remove(FALL)
    val from = WorldBlock(UUID.fromString(words.next()), words.next().toInt(), words.next().toInt(), words.next().toInt())
    val (actor, confidence) = words.next() to words.next().toIntOrNull()?.let(Confidence.byId)
    val form = words.next().takeIf { it != "-" }?.let(Base64.getDecoder()::decode)
    Falling(from, words.next(), confidence?.let { Attributed(UUID.fromString(actor), it) }, form)
}.getOrNull()

private val ORIGIN = NamespacedKey("pfauprotect", "origin")

internal fun carryOrigin(projectile: Projectile, by: Attributed) =
    projectile.persistentDataContainer.set(ORIGIN, PersistentDataType.STRING, "${by.actor} ${by.confidence.id}")

// Written by us, but an entity's data is anyone's to edit: a bad value, or one of another type, reads as nobody.
internal fun carriedOrigin(projectile: Projectile): Attributed? = runCatching {
    val raw = projectile.persistentDataContainer.get(ORIGIN, PersistentDataType.STRING) ?: return null
    val (actor, confidence) = raw.split(' ').takeIf { it.size == 2 } ?: return null
    Attributed(UUID.fromString(actor), Confidence.byId(confidence.toInt())!!)
}.getOrNull()
