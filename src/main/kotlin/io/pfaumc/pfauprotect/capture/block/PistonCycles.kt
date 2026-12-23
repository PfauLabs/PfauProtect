package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.capture.item.positionOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.WorldChange
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.PistonType
import net.minecraft.world.level.material.PushReaction
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Directional
import org.bukkit.block.data.type.PistonHead
import org.bukkit.craftbukkit.block.data.CraftBlockData
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

// What a piston leaves in every position it clears and what stands in every position it fills before
// the move: plain air, and never the fluid the block was standing in. Lazy because touching the block
// registry before the server has bootstrapped it throws.
internal val AIR_DATA: BlockData by lazy { Blocks.AIR.defaultBlockState().asBlockData() }

/**
 * Whether a piston breaks this block where it stands instead of moving it. A piston event hands over
 * the blocks it moves and the blocks it destroys in one list and never says which is which; the push
 * reaction of what stands there is what the server itself decides by, and a block filed as moved when
 * it was broken would credit a position it never reached.
 */
internal fun pistonDestroys(data: BlockData) = (data as CraftBlockData).state.pistonPushReaction == PushReaction.POPPED

/**
 * A block the piston breaks takes its other half with it ([withOtherHalves]).
 *
 * A piston writes plain air over every position it empties, whatever the block was standing in, so a
 * waterlogged block takes its water with it rather than leaving a source behind.
 */
internal fun pistonSites(moving: List<Block>, step: BlockFace): Pair<ArrayList<Site>, ArrayList<Site>> {
    val emptied = ArrayList<Site>(moving.size + 1)
    val filled = ArrayList<Site>(moving.size + 2)
    for (block in moving) {
        val was = block.blockData
        if (pistonDestroys(was)) {
            for (half in withOtherHalves(block)) {
                emptied += Site(half, half.blockData, AIR, payloadAt(half))
            }
            continue
        }
        val to = block.getRelative(step)
        emptied += Site(block, was, AIR, payloadAt(block), went = positionOf(to))
        filled += Site(to, AIR_DATA, was.asString, payload = null)
    }
    return emptied to filled
}

/**
 * One move of a piston: what it files and whom it names, where two moves alike in this are one clock
 * repeating, and what each position it touches held before it and holds after.
 */
class PistonMove(val signature: String, val net: Map<WorldBlock, Pair<String, String>>)

internal fun pistonMove(cause: Cause, sites: List<Site>, by: Attributed?): PistonMove {
    val net = LinkedHashMap<WorldBlock, Pair<String, String>>()
    for (site in sites) net[site.at] = (net[site.at]?.first ?: site.beforeState) to site.after
    val signature = sites.joinToString(";", prefix = "${cause.name} ${by?.actor} ${by?.confidence} ") {
        "${it.at.x},${it.at.y},${it.at.z} ${it.beforeState}>${it.after}"
    }
    return PistonMove(signature, net)
}

// The head and the base's own state are derived rather than read, and a sticky piston that spits its block
// goes back in with no event: whether it stands out is the piston's own business, and a round is judged
// by the blocks it moves.
private fun outOfPiston(state: String): String = when (blockNameOf(state)) {
    "minecraft:piston_head", "minecraft:moving_piston" -> AIR
    "minecraft:piston", "minecraft:sticky_piston" -> state.replace("extended=true", "extended=false")
    else -> state
}

/** Whether the moves, one after another, leave every position they touch as they found it: one round. */
internal fun returns(moves: List<PistonMove>): Boolean = moves.flatMap { it.net.keys }.toSet().all { at ->
    val start = moves.first { at in it.net }.net.getValue(at).first
    val end = moves.last { at in it.net }.net.getValue(at).second
    outOfPiston(start) == outOfPiston(end)
}

/**
 * The head a piston puts down and takes back. It stands in a position of its own that no event names,
 * and it is derived rather than read: an extending piston has not put it down while the event runs,
 * and a retracting one that pulls a block has already taken it away.
 */
internal fun pistonHead(facing: Direction, sticky: Boolean): BlockData = Blocks.PISTON_HEAD
    .defaultBlockState()
    .setValue(BlockStateProperties.FACING, facing)
    .setValue(BlockStateProperties.PISTON_TYPE, if (sticky) PistonType.STICKY else PistonType.DEFAULT)
    .asBlockData()

/**
 * The base of a piston taking its head back, asked of the head. A sticky piston that cannot pull what
 * stands in front of it raises no retract event at all: the server removes the head quietly, and the
 * block plane went on saying a head stood there. What it does not hide is the physics update the base
 * sends its neighbours once it has turned into the moving block, while the head is still standing to
 * be read. An extending piston never looks like this: its base stays a piston, and the moving block
 * stands where the head is going.
 */
internal fun retractingBase(head: Block): Block? {
    // Asked on every physics update in the world, so the cheap question goes first.
    if (head.type != Material.PISTON_HEAD) return null
    val data = head.blockData as? PistonHead ?: return null
    val base = head.getRelative(data.facing.oppositeFace)
    if (base.type != Material.MOVING_PISTON) return null
    return base.takeIf { (it.blockData as? Directional)?.facing == data.facing }
}

/**
 * The piston itself, which is the same block before and after and differs only in being extended. Both
 * sides are derived, because the base of a retracting sticky piston is already the moving block by the
 * time the event is raised: the row would otherwise start from an animation frame nobody asked about
 * and no longer meet the row the extension left.
 */
internal fun pistonBase(facing: Direction, sticky: Boolean, extended: Boolean): BlockData =
    (if (sticky) Blocks.STICKY_PISTON else Blocks.PISTON)
        .defaultBlockState()
        .setValue(BlockStateProperties.FACING, facing)
        .setValue(BlockStateProperties.EXTENDED, extended)
        .asBlockData()

// How far apart two moves of one piston may be and still be one clock running. A clock slower than
// this is filed move by move, and a move held back waits this long after the clock stops.
internal const val PISTON_CYCLE_MILLIS = 3_000L

// The longest round a clock is recognised in, in moves of one piston: out and back, and the idle push
// between a spat block and the pull that fetches it.
private const val PISTON_ROUND = 4

/**
 * A clock drives its piston out and back over the same positions several times a second, all day. The
 * first round is filed; a move that repeats one of the last few is not, as long as the moves from that
 * one on put everything back as they found it, and the moves left out since the journal last stood
 * where the world does are kept, to be filed once the clock stops. A piston that only ever pushes one
 * way, with another one bringing the blocks back — a flying machine stuck at a wall — repeats itself
 * without a round of its own, and every move of it is filed.
 *
 * A push that moves nothing is not filed while the journal has the piston in, and neither is the head
 * going back after one. A sticky piston on a short pulse spits its block and goes back in with no event
 * at all, and the journal has it out after that: its next push, idle or not, is filed, or a rollback puts
 * it back standing out.
 *
 * Every call for one piston comes from the region that owns it, so the writes handed back are run there,
 * in order, outside the lock. A move held back is filed ahead of any other row of a position it touched,
 * through [heldOver]: filed after one, it would sort behind it and stand as the newest state of a block
 * somebody has broken since. A rollback reading the journal [pause]s this first and has everything held
 * filed: it compares the world with the journal, and a clock it is about to stop would stand a move ahead.
 */
class PistonCycles(private val now: () -> Long = System::currentTimeMillis) {
    // A move left out, with when it was made: two pistons' moves over one position go in in that order.
    private class Held(val at: Long, val write: () -> Unit)

    private class Run(val base: WorldBlock, var written: String?, var at: Long) {
        val seen = ArrayDeque<PistonMove>(PISTON_ROUND)

        // Moves left out since the journal last stood where the world does, and the positions they touch.
        val held = ArrayList<Held>()
        val heldAt = HashSet<WorldBlock>()
        var flushing = false

        fun repeats(move: PistonMove): Boolean = (2..seen.size).any { back ->
            val since = seen.subList(seen.size - back, seen.size)
            since.first().signature == move.signature && returns(since)
        }

        fun saw(move: PistonMove, time: Long) {
            if (seen.size == PISTON_ROUND) seen.removeFirst()
            seen.addLast(move)
            at = time
        }
    }

    private val runs = HashMap<WorldBlock, Run>()

    // Which pistons hold a move back over each position — two pushing one stone back and forth both do.
    // Its emptiness is read without the lock by every row filed anywhere; the sets change only under it.
    private val heldBy = ConcurrentHashMap<WorldBlock, MutableSet<WorldBlock>>()

    // Readers that need every move filed as it is made, while they read.
    private val pauses = AtomicInteger()

    // Pistons the journal has standing out, and those whose head went out without a row: the row of it
    // going back in is left out as well.
    private val outOnFile = HashSet<WorldBlock>()
    private val headsOut = HashSet<WorldBlock>()

    /**
     * The writes to run for this move of the piston at [base], in order. [move] is null for one never left
     * out (it breaks something); an idle move pushes and pulls nothing.
     */
    @Synchronized
    fun move(base: WorldBlock, extending: Boolean, idle: Boolean, move: PistonMove?, write: () -> Unit): List<() -> Unit> {
        if (idle && (if (extending) base !in outOnFile else base in headsOut)) {
            if (extending) headsOut += base else headsOut -= base
            return emptyList()
        }
        headsOut -= base
        if (extending) outOnFile += base else outOnFile -= base
        val time = now()
        val run = runs[base]?.takeIf { time - it.at <= PISTON_CYCLE_MILLIS }
        if (move != null && run != null && pauses.get() == 0 && run.repeats(move)) {
            run.saw(move, time)
            if (move.signature == run.written) {
                release(run)
            } else {
                run.held += Held(time, write)
                for (at in move.net.keys) {
                    run.heldAt += at
                    heldBy.getOrPut(at) { HashSet() } += base
                }
            }
            run.flushing = false
            return emptyList()
        }
        val writes = ArrayList<() -> Unit>()
        runs.remove(base)?.let { writes += inOrder(release(it)) }
        writes += write
        if (move != null) {
            runs[base] = (run ?: Run(base, null, time)).also {
                it.written = move.signature
                it.saw(move, time)
            }
        }
        return writes
    }

    /**
     * The moves held back over this position, handed out to be filed before whatever is filed there now.
     * The journal then stands where the piston's latest move left the world.
     */
    fun heldOver(at: WorldBlock): List<() -> Unit> {
        if (heldBy.isEmpty()) return emptyList()
        synchronized(this) {
            val bases = heldBy[at]?.toList() ?: return emptyList()
            return inOrder(
                bases.mapNotNull { runs[it] }.flatMap { run ->
                    run.written = run.seen.last().signature
                    release(run)
                },
            )
        }
    }

    /**
     * The moves to file ahead of this row: only a block row is a state its position is read back to. An
     * entity row is not, and it is written off the region threads too, where filing a move reads the
     * world and throws, losing both the row and the moves.
     */
    fun heldBefore(world: UUID, change: WorldChange): List<() -> Unit> =
        if (change is BlockChange) heldOver(WorldBlock(world, change.x, change.y, change.z)) else emptyList()

    /** Every move is filed as it is made until [resume]; the pistons holding moves back, to have them filed. */
    @Synchronized
    fun pause(): List<WorldBlock> {
        pauses.incrementAndGet()
        return runs.filterValues { it.held.isNotEmpty() }.keys.toList()
    }

    fun resume() {
        pauses.decrementAndGet()
    }

    /** The moves a piston holds back, whatever its clock does now, asked on its own region. */
    @Synchronized
    fun takeHeld(base: WorldBlock): List<() -> Unit> {
        val run = runs[base] ?: return emptyList()
        run.written = run.seen.last().signature
        return inOrder(release(run))
    }

    private fun release(run: Run): List<Held> {
        for (at in run.heldAt) {
            val holders = heldBy[at] ?: continue
            holders -= run.base
            if (holders.isEmpty()) heldBy.remove(at)
        }
        run.heldAt.clear()
        return ArrayList(run.held).also { run.held.clear() }
    }

    private fun inOrder(held: List<Held>): List<() -> Unit> = held.sortedBy { it.at }.map { it.write }

    /** Pistons gone quiet with moves held back, each marked so it is handed out once. */
    @Synchronized
    fun quiet(): List<WorldBlock> {
        val cutoff = now() - PISTON_CYCLE_MILLIS
        val found = ArrayList<WorldBlock>()
        val each = runs.entries.iterator()
        while (each.hasNext()) {
            val (base, run) = each.next()
            if (run.at >= cutoff || run.flushing) continue
            if (run.held.isEmpty()) {
                each.remove()
            } else {
                run.flushing = true
                found += base
            }
        }
        return found
    }

    /** The held moves of a piston still quiet, asked on its own region, where its moves are raised. */
    @Synchronized
    fun takeQuiet(base: WorldBlock): List<() -> Unit> {
        val run = runs[base] ?: return emptyList()
        if (now() - run.at <= PISTON_CYCLE_MILLIS) {
            run.flushing = false
            return emptyList()
        }
        runs.remove(base)
        return inOrder(release(run))
    }
}
