package io.pfaumc.pfauprotect.capture.block
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.attribution.LIQUIDS
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.item.placesBlock
import io.pfaumc.pfauprotect.capture.item.positionOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.BlockTags
import net.minecraft.tags.EnchantmentTags
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.CommandBlock
import net.minecraft.world.level.block.GameMasterBlock
import net.minecraft.world.level.block.IceBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import net.minecraft.world.level.block.state.properties.ChestType
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Levelled
import org.bukkit.block.data.type.Bed
import org.bukkit.block.data.type.Leaves
import org.bukkit.block.data.type.Piston
import org.bukkit.block.data.type.PistonHead
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.data.type.TrapDoor
import org.bukkit.craftbukkit.block.CraftBlock
import org.bukkit.craftbukkit.block.data.CraftBlockData
import org.bukkit.craftbukkit.entity.CraftPlayer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import java.util.UUID
import net.minecraft.world.item.ItemStack as NmsItemStack
import net.minecraft.world.level.block.state.BlockState as NmsBlockState

// The other position a block stands in. Only the clicked position is announced and the block clears its
// other half with no event, so a break not followed there leaves a row naming a block no longer standing.
// Being bisected is not the rule: a stair and a trapdoor carry a top-or-bottom half in one position alone.
internal fun partnerFace(data: BlockData): BlockFace? = when {
    data is Bed -> if (data.part == Bed.Part.HEAD) data.facing.oppositeFace else data.facing
    data is PistonHead -> data.facing.oppositeFace
    data is Piston -> if (data.isExtended) data.facing else null
    data is Stairs || data is TrapDoor -> null
    data is Bisected -> if (data.half == Bisected.Half.TOP) BlockFace.DOWN else BlockFace.UP
    else -> null
}

/**
 * The other half where one is really standing. The face is arithmetic off a single block, and a half left
 * alone (a door whose upper half a plugin took away) puts an unrelated block at the end of it: only a
 * block that names this position back is the half that goes with it. `data` is the block's own, for a
 * caller that has read it already.
 */
internal fun otherHalfOf(block: Block, data: BlockData = block.blockData): Block? {
    val face = partnerFace(data) ?: return null
    val partner = block.getRelative(face)
    return partner.takeIf { partnerFace(it.blockData) == face.oppositeFace }
}

/**
 * What a break leaves standing, by the server's own rule: `Level.removeBlock` writes the fluid the block
 * stood in back over it (a waterlogged stair leaves a water source, a dry block air), partner half too.
 * Ice melts over that by `IceBlock.afterDestroy`'s own condition (ice and frosted ice only), after the
 * removal and only where the break also dropped the block, which a creative break does not.
 */
internal fun brokenAfter(
    state: NmsBlockState,
    below: NmsBlockState,
    tool: NmsItemStack,
    dropsBlock: Boolean,
    waterEvaporates: Boolean,
): NmsBlockState {
    val removed = leftBehind(state)
    val ice = state.block as? IceBlock
    if (ice == null || !dropsBlock || waterEvaporates) return removed
    if (EnchantmentHelper.hasTag(tool, EnchantmentTags.PREVENTS_ICE_MELTING)) return removed
    return if (below.`is`(BlockTags.ICE_MELTS_WHEN_DESTROYED_ABOVE) || below.liquid()) ice.meltsInto() else removed
}

internal fun connectedChestPos(pos: BlockPos, state: NmsBlockState): BlockPos? {
    if (state.block !is ChestBlock || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return null
    return ChestBlock.getConnectedBlockPos(pos, state)
}

/**
 * Whether `ServerPlayerGameMode.destroyBlock` is about to return without touching the world. All three
 * refusals sit behind the event: a creative player barred from game-master blocks punching a command block
 * would be journalled as turning it into air, an adventure-mode one handed whatever gives way nearby.
 */
private fun brokenRefused(player: ServerPlayer, pos: BlockPos, state: NmsBlockState): Boolean {
    // A plugin that emptied the position without cancelling has already had its say.
    if (state.isAir) return true
    val block = state.block
    if (block is GameMasterBlock &&
        !player.canUseGameMasterBlocks() &&
        !(block is CommandBlock && player.isCreative && player.bukkitEntity.hasPermission("minecraft.commandblock"))
    ) {
        return true
    }
    return player.blockActionRestricted(player.level(), pos, player.gameMode.gameModeForPlayer)
}

internal fun brokenRefused(event: BlockBreakEvent): Boolean {
    val block = event.block as? CraftBlock ?: return true
    return brokenRefused((event.player as CraftPlayer).handle, block.position, block.blockState)
}

// The whole tag, byte for byte. An edit to a sign has to be reproducible from what was kept, and a
// display serialisation keeps the letters while losing the styling, the dye, the glow and everything
// a plugin left in the container underneath them.
internal fun payloadOf(entity: BlockEntity?, registries: HolderLookup.Provider): ByteArray? {
    // Every break, explosion, command and rollback reads it here first: a slot switched just before is on record ahead of them.
    if (entity is CrafterBlockEntity) CrafterCaptureListener.told(entity)
    return entity?.saveWithFullMetadata(registries)?.let(::bytesOf)
}

internal fun payloadAt(block: Block): ByteArray? {
    // Every block on a running server is the server's own; a test's stub block has no block entity to read.
    if (block !is CraftBlock) return null
    return payloadOf(block.level.getBlockEntity(block.position), block.level.registryAccess())
}

internal fun pagePayload(page: Int): ByteArray = bytesOf(CompoundTag().apply { putInt("Page", page) })

// What a crafter's tag holds besides its settings: items the slot postings speak of, and what runs on by itself.
private val NO_SETTING = setOf("Items", "crafting_ticks_remaining", "triggered", "id", "x", "y", "z")

/** A crafter with these slots off, its name and its lock along: where it was broken later, this is what it goes back from. */
internal fun slotsPayload(tag: CompoundTag, disabled: List<Int>): ByteArray = bytesOf(
    tag.copy().apply {
        NO_SETTING.forEach(::remove)
        putIntArray("disabled_slots", disabled.toIntArray())
    },
)

// A block that no longer stands there leaves whatever it was standing in, which for anything dry
// is air. This is `Level.removeBlock`'s own rule, the same one a break follows.
internal fun leftBehind(state: NmsBlockState): NmsBlockState = state.fluidState.createLegacyBlock()

internal fun leftBehind(data: BlockData): BlockData = leftBehind((data as CraftBlockData).state).asBlockData()

/**
 * What every capture that takes a block away seeds in both halves of a two-position block: a removal note
 * for whatever gives way next, and a placement note naming what the removal leaves, so whoever put the old
 * block there stops answering for it and whoever emptied it never answers for what moves into the hole.
 * `data` and `partner` are the block's own, for a caller that has read them already.
 */
internal fun Attribution.cleared(
    block: Block,
    actor: UUID,
    data: BlockData = block.blockData,
    partner: Block? = otherHalfOf(block, data),
) {
    seedCleared(block, leftBehind(data), actor)
    if (partner != null) seedCleared(partner, leftBehind(partner.blockData), actor)
    felledBy(block, actor, data)
}

private fun Attribution.seedCleared(standing: Block, left: BlockData, actor: UUID) {
    val at = positionOf(standing)
    removed(at, actor)
    // The ice melt `brokenAfter` also carries is left out: a note naming air where water ends up answers
    // nobody, which is the direction to be wrong in.
    placed(at, left.asString, actor)
}

/**
 * A block giving way because of what someone took away, noted when it is known rather than at the
 * read-back a tick later, so what it holds up goes in the same tick. The placement note stays: the block
 * may yet stand.
 */
internal fun Attribution.givingWay(block: Block, actor: UUID) {
    for (standing in withOtherHalves(block)) removed(positionOf(standing), actor)
}

// How far a leaf reaches for a log, counted in steps through other leaves. The game's own number.
private const val LEAF_REACH = 6

/**
 * The leaves a log may have been holding up: every leaf that would decay by itself within the game's reach,
 * through leaves only. Whether each still has another log is the game's to decide later; a note on a leaf
 * that stays runs out. `owned` keeps the walk inside this region: a leaf over the border belongs to
 * another thread and goes without a note rather than being read from the wrong one.
 */
internal fun leavesHeldBy(log: Block, owned: (Block) -> Boolean = Bukkit::isOwnedByCurrentRegion): List<Block> =
    flood(log, depth = LEAF_REACH, withStart = false) { owned(it) && (it.blockData as? Leaves)?.isPersistent == false }
        .toList()

internal val SIX_FACES = listOf(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN)

/**
 * A walk out from `start` through the six faces, a layer at a time, into whatever `accept` takes. It stops
 * after `depth` layers or once `cap` blocks are found, asked only between layers. Without `withStart` the
 * start is not among the found, so a walk from a leaf comes back to it through the next.
 */
internal fun flood(
    start: Block,
    depth: Int = Int.MAX_VALUE,
    cap: Int = Int.MAX_VALUE,
    withStart: Boolean,
    accept: (Block) -> Boolean,
): Set<Block> {
    val found = LinkedHashSet<Block>()
    if (withStart) found += start
    var edge = listOf(start)
    var layers = 0
    while (edge.isNotEmpty() && layers++ < depth && found.size < cap) {
        val next = ArrayList<Block>()
        for (block in edge) {
            for (face in SIX_FACES) {
                val near = block.getRelative(face)
                if (near in found || !accept(near)) continue
                found += near
                next += near
            }
        }
        edge = next
    }
    return found
}

// How far a walk through a liquid goes looking for where it was poured, and how many sources it hands
// on: a griefer's bucket is a few steps away, and an ocean is not worth a seek per source.
private const val POUR_WALK = 64
private const val POUR_SOURCES = 4

private val POUR_FACES = listOf(BlockFace.UP, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)

private val LIQUID_MATERIALS = LIQUIDS.mapTo(HashSet()) { Material.matchMaterial(it)!! }

internal fun isLiquid(material: Material) = material in LIQUID_MATERIALS

/**
 * The sources a liquid may be running from, nearest first, stepping through the same liquid up and
 * sideways only: a liquid never runs upwards to where it stands. `owned` keeps the walk in this region.
 */
internal fun sourcesOf(liquid: Block, owned: (Block) -> Boolean = Bukkit::isOwnedByCurrentRegion): List<Block> {
    val kind = liquid.blockData.material.takeIf(::isLiquid) ?: return emptyList()
    val seen = hashSetOf(liquid)
    val queue = ArrayDeque(listOf(liquid))
    val sources = ArrayList<Block>()
    while (queue.isNotEmpty() && sources.size < POUR_SOURCES) {
        val block = queue.removeFirst()
        if ((block.blockData as Levelled).level == 0) sources += block
        for (face in POUR_FACES) {
            val near = block.getRelative(face)
            if (seen.size >= POUR_WALK || near in seen || !owned(near) || near.blockData.material != kind) continue
            seen += near
            queue += near
        }
    }
    return sources
}

// How far down a pillar of walls is looked at.
private const val PILLAR = 64

private fun isWall(block: Block) = block.blockData.material.key.key.endsWith("_wall")

/** The walls under this one, top to bottom: each takes its height from the one above, all the way down in one go. */
internal fun wallsUnder(wall: Block, owned: (Block) -> Boolean = Bukkit::isOwnedByCurrentRegion): List<Block> {
    if (!isWall(wall)) return emptyList()
    return generateSequence(wall) { it.getRelative(BlockFace.DOWN) }.drop(1)
        .takeWhile { owned(it) && isWall(it) }.take(PILLAR).toList()
}

// A column poured from the build limit and a wide spread of water at its foot, and no further: what is
// left beyond runs dry by itself, its source being gone.
private const val DRAIN_LIMIT = 4096

private val DRAIN_DIRECTIONS = listOf(Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)

/**
 * The running liquid a source fed: everything of the same liquid reachable from it down and sideways
 * through liquid that is not a source itself. Sources stop the walk, so an ocean beside a griefer's bucket
 * loses no more than the edge his water ran into, and that runs back in from the ocean.
 */
internal fun ranFrom(
    source: BlockPos,
    stateAt: (BlockPos) -> NmsBlockState,
    owned: (BlockPos) -> Boolean,
): List<Pair<BlockPos, NmsBlockState>> {
    val fluid = stateAt(source).fluidState.type
    val seen = hashSetOf(source)
    val queue = ArrayDeque(listOf(source))
    val found = ArrayList<Pair<BlockPos, NmsBlockState>>()
    while (queue.isNotEmpty()) {
        val at = queue.removeFirst()
        for (direction in DRAIN_DIRECTIONS) {
            val near = at.relative(direction)
            if (found.size >= DRAIN_LIMIT || !seen.add(near) || !owned(near)) continue
            val state = stateAt(near)
            if (state.block !is LiquidBlock || state.fluidState.isSource || !state.fluidState.`is`(fluid)) continue
            found += near to state
            queue += near
        }
    }
    return found
}

/**
 * Notes the leaves a log was holding up, and the leaves a leaf was the way to the log for: fire took the
 * leaves between a trunk and the far crown, and the crown decayed on nobody before the log beside it burnt.
 */
internal fun Attribution.felledBy(block: Block, actor: UUID, data: BlockData = block.blockData) {
    val state = (data as CraftBlockData).state
    if (state.`is`(BlockTags.LOGS) || state.`is`(BlockTags.LEAVES)) {
        felled(leavesHeldBy(block).map(::positionOf), actor)
    }
}

// A door, a bed and a double plant stand in two positions and arrive as one event.
private fun replacedBy(event: BlockPlaceEvent) = (event as? BlockMultiPlaceEvent)?.replacedBlockStates ?: listOf(event.blockReplacedState)

// A row at a position; the callers add what differs (`copy`).
private fun rowAt(pos: BlockPos, before: String, after: String, cause: Cause, actor: UUID) =
    BlockChange(pos.x, pos.y, pos.z, before, after, cause, actor = actor)

private fun Block.pos() = BlockPos(x, y, z)

/**
 * Notes are seeded behind the handler's cancellation, not ahead of it: a placement or break a protection
 * plugin cancels changes nothing, so an early note would offer the refused player for whatever happens
 * there next. Early seeding is for changes already done; the server's own refusals are checked likewise.
 */
class BlockCaptureListener(
    private val logs: BlockLogs,
    private val attribution: Attribution,
    private val touches: HandTouches = HandTouches(),
    private val later: (Block, () -> Unit) -> Unit = { _, _ -> },
    // Whether the player is in limited creative; passed in from the root wiring, which owns that state.
    private val creative: (Player) -> Boolean = { false },
) : Listener {
    // The event carries the lines the player sent, before the sign takes them, and a plugin at a higher
    // priority may still rewrite them. What the sign ended up saying is only readable once it has.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSignChange(event: SignChangeEvent) {
        val block = event.block
        val log = logs.get(block.world.uid) ?: return
        val before = payloadAt(block)
        val actor = event.player.uniqueId
        later(block) {
            val after = payloadAt(block)
            if (after == null || after.contentEquals(before)) return@later
            val state = block.blockData.asString
            log.submit(rowAt(block.pos(), state, state, Cause.BLK_SIGN_EDIT, actor).copy(payloadBefore = before, payloadAfter = after))
        }
    }

    // On MONITOR the block of a placement is already the new one, so the block answers for the after
    // side of the row while the event carries the side it replaced.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        // A refusal that is not the cancelled flag, so ignoreCancelled misses it: the item puts the old
        // block back. Vanilla spawn protection lands here, and a plugin that said setBuild(false).
        if (!event.canBuild()) return
        val log = logs.get(event.block.world.uid) ?: return
        // Both positions are the same placement, so they go in one submit and share its event id.
        val replaced = replacedBy(event)
        val actor = event.player.uniqueId
        for (was in replaced) attribution.placed(positionOf(was.block), was.block.blockData.asString, actor)
        // The server raises a placement for what a tool, wax, an eye of ender or a flint does to a block
        // too, and most of those changes are filed by their own event first. What does not put a block
        // down changed one or poured one out of a bucket; powder snow is asked first, its bucket places too.
        val type = event.itemInHand.type
        val cause = when {
            type.name.endsWith("_BUCKET") -> Cause.BLK_BUCKET
            placesBlock(type) -> if (creative(event.player)) Cause.BLK_CREATIVE_PLACE else Cause.BLK_PLAYER_PLACE
            else -> Cause.BLK_PLAYER_USE
        }
        val unfiled = replaced.filterNot { touches.filedSinceTouch(positionOf(it.block)) }
        if (unfiled.isEmpty()) return
        log.submit(
            unfiled.map { was ->
                val now = was.block
                rowAt(now.pos(), was.blockData.asString, now.blockData.asString, cause, actor).copy(payloadAfter = payloadAt(now))
            },
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        val block = event.block as CraftBlock
        val log = logs.get(block.world.uid) ?: return
        val player = (event.player as CraftPlayer).handle
        val state = block.blockState
        if (brokenRefused(player, block.position, state)) return
        val actor = event.player.uniqueId
        val data = state.asBlockData()
        // The other half is a direct neighbour, so the region ticking this block owns it too.
        val partner = otherHalfOf(block, data) as CraftBlock?
        attribution.cleared(block, actor, data, partner)
        // One submit for the whole break, so every position of it shares an event id and they are
        // found together.
        log.submit(
            listOfNotNull(
                brokenRow(block, state, player, actor),
                partner?.let { brokenRow(it, it.blockState, player, actor, alongside = true) },
                singledChestHalf(block, state, actor),
            ),
        )
    }

    private fun brokenRow(
        block: CraftBlock,
        state: NmsBlockState,
        player: ServerPlayer,
        actor: UUID,
        alongside: Boolean = false,
    ): BlockChange? {
        val level = block.level
        val pos = block.position
        val after = brokenAfter(
            state = state,
            below = level.getBlockState(pos.below()),
            tool = player.mainHandItem,
            dropsBlock = !player.preventsBlockDrops() && player.hasCorrectToolForDrops(state),
            waterEvaporates = level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, pos),
        )
        val was = state.asBlockData().asString
        val now = after.asBlockData().asString
        if (now == was) return null
        // The block entity is only there while the event runs.
        return rowAt(pos, was, now, Cause.BLK_PLAYER_BREAK, actor).copy(alongside = alongside, payloadBefore = payloadAt(block))
    }

    // Breaking one half of a double chest leaves the other standing but rewritten to `type=single`,
    // through a neighbour update that raises no event of its own, so without this row that position
    // keeps naming a chest that is no longer the one there.
    private fun singledChestHalf(block: CraftBlock, state: NmsBlockState, actor: UUID): BlockChange? {
        val pos = connectedChestPos(block.position, state) ?: return null
        val other = block.level.getBlockState(pos)
        if (other.block !is ChestBlock || other.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return null
        val before = other.asBlockData().asString
        val after = other.setValue(ChestBlock.TYPE, ChestType.SINGLE).asBlockData().asString
        return rowAt(pos, before, after, Cause.BLK_PLAYER_BREAK, actor)
    }
}
