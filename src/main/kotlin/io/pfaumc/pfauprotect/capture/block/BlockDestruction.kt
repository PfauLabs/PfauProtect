package io.pfaumc.pfauprotect.capture.block
import com.destroystokyo.paper.event.block.AnvilDamagedEvent
import com.destroystokyo.paper.event.block.BlockDestroyEvent
import io.canvasmc.canvas.event.EntityPortalAsyncEvent
import io.papermc.paper.event.block.DragonEggFormEvent
import io.papermc.paper.event.entity.EntityConstructEvent
import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.attribution.Energy
import io.pfaumc.pfauprotect.attribution.EntityOrigins
import io.pfaumc.pfauprotect.attribution.FIRING_CAUSES
import io.pfaumc.pfauprotect.attribution.FLOWING_CAUSES
import io.pfaumc.pfauprotect.attribution.Falling
import io.pfaumc.pfauprotect.attribution.LIQUIDS
import io.pfaumc.pfauprotect.attribution.POURING_CAUSES
import io.pfaumc.pfauprotect.attribution.Pour
import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.attribution.carryFall
import io.pfaumc.pfauprotect.attribution.culprit
import io.pfaumc.pfauprotect.attribution.energyAt
import io.pfaumc.pfauprotect.attribution.inferred
import io.pfaumc.pfauprotect.attribution.noted
import io.pfaumc.pfauprotect.attribution.takeCarriedFall
import io.pfaumc.pfauprotect.attribution.witnessed
import io.pfaumc.pfauprotect.capture.item.CommandBirths
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.containerAt
import io.pfaumc.pfauprotect.capture.item.packShulker
import io.pfaumc.pfauprotect.capture.item.positionOf
import io.pfaumc.pfauprotect.check.emptied
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.item.BucketItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.block.AbstractCauldronBlock
import net.minecraft.world.level.block.BaseFireBlock
import net.minecraft.world.level.block.BaseRailBlock
import net.minecraft.world.level.block.DiodeBlock
import net.minecraft.world.level.block.GrowingPlantBodyBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.LiquidBlockContainer
import net.minecraft.world.level.block.RedstoneWireBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity
import net.minecraft.world.level.block.state.properties.RailShape
import net.minecraft.world.level.material.FlowingFluid
import org.bukkit.Bukkit
import org.bukkit.ExplosionResult
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.CreatureSpawner
import org.bukkit.block.ShulkerBox
import org.bukkit.block.Sign
import org.bukkit.block.TrialSpawner
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Directional
import org.bukkit.block.data.type.Bed
import org.bukkit.block.data.type.PistonHead
import org.bukkit.block.data.type.TechnicalPiston
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.block.CraftBlock
import org.bukkit.craftbukkit.block.data.CraftBlockData
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.inventory.CraftItemType
import org.bukkit.entity.Creeper
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.Fireball
import org.bukkit.entity.LightningStrike
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.entity.TNTPrimed
import org.bukkit.entity.Vehicle
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockFormEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockGrowEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockPhysicsEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.EntityBlockFormEvent
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.block.SpongeAbsorbEvent
import org.bukkit.event.block.TNTPrimeEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntitySpawnEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.world.item.ItemStack as NmsItemStack
import net.minecraft.world.level.block.Block as NmsBlock
import net.minecraft.world.level.block.state.BlockState as NmsBlockState

// These drop themselves and leave with no destroy event, so their drops are expected from the shake that takes them.
internal fun goesUnannounced(block: NmsBlock) = block is BaseRailBlock || block is RedstoneWireBlock || block is DiodeBlock

/** The side a climbing rail leans on. It falls without it, though it says it can stand on what is below. */
internal fun leansOn(state: NmsBlockState): Direction? = when ((state.block as? BaseRailBlock)?.let { state.getValue(it.shapeProperty) }) {
    RailShape.ASCENDING_EAST -> Direction.EAST
    RailShape.ASCENDING_WEST -> Direction.WEST
    RailShape.ASCENDING_NORTH -> Direction.NORTH
    RailShape.ASCENDING_SOUTH -> Direction.SOUTH
    else -> null
}

/** Whether a block told of a change beside it goes: it cannot stand there any more, or has nothing to lean on. */
internal fun givesWay(state: NmsBlockState, level: LevelReader, pos: BlockPos): Boolean =
    !state.canSurvive(level, pos) || leansOn(state)?.let { !NmsBlock.canSupportRigidBlock(level, pos.relative(it)) } == true

// Only these two take blocks away. A wind charge raises the same event with `TRIGGER_BLOCK` and moves
// nothing, and a plugin can turn any explosion into `KEEP`.
private val DESTROYING = setOf(ExplosionResult.DESTROY, ExplosionResult.DESTROY_WITH_DECAY)

internal const val AIR = "minecraft:air"

// One position of one change. The block entity is read as the site is built, not when the row is: a
// read-back builds its site after the block is gone. `went` is where the block moved to, for positions
// a movement emptied; it decides nothing about the row, only the item side.
internal class Site(
    val block: Block,
    val before: BlockData,
    val after: String,
    val payload: ByteArray? = payloadAt(block),
    val went: WorldBlock? = null,
) {
    val at: WorldBlock = positionOf(block)
    val beforeState: String = before.asString
}

// Why positions change, who stands behind it and when: what every row and item movement of one change is
// filed under, and how its drops are waited for.
private class Deed(
    val cause: Cause,
    val by: Attributed?,
    val timestamp: Long = System.currentTimeMillis(),
    val dropReach: Double = SPAWN_REACH,
    // A block the world overwrites rather than destroys drops nothing to wait for.
    val expectsDrops: Boolean = true,
)

// How long after a break its drops are named: they spawn in the call that breaks the block, or in the
// tick after it for a read-back.
private const val DROPS_SETTLE_TICKS = 2L

/**
 * Only a player break raises the drop event, so what any other break drops would reach the spawn funnel
 * with no cause or culprit. The drops are read while the block still stands; a note nobody claims is
 * swept, so a block that survives after all costs the note and nothing else.
 */
internal fun expectDrops(
    origins: SpawnOrigins,
    codec: ItemFormCodec,
    block: Block,
    cause: Cause,
    actor: UUID?,
    // The name a shulker box's contents were packed under. The box that falls out has to carry it, and
    // the name is part of its form, so the drop is expected under the named form and the entity is
    // named the same way before its spawn reads it.
    boxOwner: UUID? = null,
    reach: Double = SPAWN_REACH,
    // Under which event the block's own drops are remembered. Not what it held: that is already tied to
    // its slots by the movement out of them.
    tag: Any? = null,
) {
    val spot = spotOf(block.location)
    for (drop in block.drops) {
        val stack = CraftItemStack.asNMSCopy(drop)
        if (stack.isEmpty) continue
        if (boxOwner != null && NestedItems.isShulkerBox(stack)) {
            origins.expectBox(stack, boxOwner, spot)
            NestedItems.mark(stack, boxOwner)
        }
        origins.expect(Void, cause, codec.encode(stack).key, spot, drop.amount, actor, reach, rolled = true, tag = tag)
    }
    // The roll above is this capture's own and the drop comes out of the server's, and where chance
    // decides the two can disagree on more than the count.
    origins.expectAny(Void, cause, spot, actor, reach, tag)
    // What it held spills out of the slots it was booked to, as from a hand's break.
    spilled(block.getState(false)).forEachIndexed { slot, item ->
        val encoded = codec.encodeOrNull(item) ?: return@forEachIndexed
        origins.expect(containerAt(block, slot), Cause.CONTAINER_BREAK_DROP, encoded.key, spot, encoded.count, actor, reach)
    }
}

// How far apart two blocks of one crater can stand, along any axis: an explosion drops each pile where
// the first block of its kind stood, which can be anywhere in the crater.
internal fun craterReach(blocks: Collection<Block>): Double {
    if (blocks.isEmpty()) return SPAWN_REACH
    val span = maxOf(
        blocks.maxOf { it.x } - blocks.minOf { it.x },
        blocks.maxOf { it.y } - blocks.minOf { it.y },
        blocks.maxOf { it.z } - blocks.minOf { it.z },
    )
    return maxOf(SPAWN_REACH, span + 1.0)
}

/**
 * The cause an entity answers with wherever it turns up. A wither takes blocks away with its head and
 * with its skull, and the skull is an entity of its own raising an explosion event; filed apart, a
 * lookup by cause finds half of one incident.
 */
private val ENTITY_CAUSES = mapOf(
    EntityType.TNT to Cause.BLK_TNT,
    EntityType.TNT_MINECART to Cause.BLK_TNT,
    EntityType.CREEPER to Cause.BLK_CREEPER,
    EntityType.END_CRYSTAL to Cause.BLK_END_CRYSTAL,
    EntityType.WITHER to Cause.BLK_WITHER,
    EntityType.WITHER_SKULL to Cause.BLK_WITHER,
    EntityType.ENDERMAN to Cause.BLK_ENDERMAN,
    EntityType.RAVAGER to Cause.BLK_RAVAGER,
    EntityType.SILVERFISH to Cause.BLK_SILVERFISH,
    EntityType.SNOW_GOLEM to Cause.BLK_SNOWMAN,
)

internal fun explosionCause(source: EntityType): Cause = ENTITY_CAUSES[source] ?: Cause.BLK_EXPLOSION

internal fun explosionCause(exploded: String): Cause {
    val name = blockNameOf(exploded)
    return when {
        name.endsWith("_bed") -> Cause.BLK_BED_EXPLOSION
        name == "minecraft:respawn_anchor" -> Cause.BLK_RESPAWN_ANCHOR
        else -> Cause.BLK_EXPLOSION
    }
}

/**
 * The player behind an entity that goes off, read from the platform's own record: dynamite remembers who
 * primed it, a creeper whoever lit it (flint, fire charge, or a plugin through the API).
 */
internal fun litBy(source: Entity): Player? = when (source) {
    is TNTPrimed -> source.source as? Player
    is Creeper -> source.igniter as? Player
    // A fireball a player hit back is theirs from then on.
    is Projectile -> source.shooter as? Player
    else -> null
}

/**
 * The last rung for a creeper nobody lit: whoever it went off at. Led to a wall, that is the one who led it;
 * met by chance, the one it met, and the row says which kind of guess it is, so a moderator can tell one
 * unlucky blast from a run of them.
 */
internal fun aggroOf(source: Entity): Attributed? =
    ((source as? Creeper)?.target as? Player)?.let { Attributed(it.uniqueId, Confidence.AGGRO) }

// A bolt answers to the player whose trident called it down, else to whoever summoned it, else to the weather.
internal fun boltBy(bolt: LightningStrike, summonerOf: (UUID) -> Attributed?): Attributed = (bolt.causingEntity as? Player)?.witnessed()
    ?: summonerOf(bolt.uniqueId)
    ?: Attributed(LIGHTNING, Confidence.FACT)

// A skull a wither fires is a projectile with no origin of its own, so it is the wither behind it that
// the summoner rung has to ask about.
internal fun firedBy(source: Entity): Entity = (source as? Projectile)?.shooter as? Entity ?: source

/**
 * An entity changing a block. Null for the two that belong to somebody else: a player using a shovel,
 * an axe or a honeycomb arrives here as well and is not a mob griefing anything, and a falling block
 * is a movement with two ends rather than a destruction.
 */
internal fun entityBlockCause(entity: EntityType): Cause? = when (entity) {
    EntityType.PLAYER, EntityType.FALLING_BLOCK -> null
    else -> ENTITY_CAUSES[entity] ?: Cause.BLK_MOB_GRIEF
}

// A block formed under an entity: the trail a snow golem leaves, and otherwise the ice an enchantment
// lays down under whoever is wearing it.
internal fun entityFormCause(entity: EntityType): Cause = if (entity == EntityType.SNOW_GOLEM) Cause.BLK_SNOWMAN else Cause.BLK_FROST_WALKER

/**
 * A block forming where a liquid stood is the liquid turning into stone, cobblestone, obsidian or
 * basalt; everything else forming — ice over water is not this, since the water is still there under
 * the ice — is the world's own weather and dripstone.
 */
internal fun formCause(before: String): Cause = if (blockNameOf(before) in LIQUIDS) Cause.BLK_LIQUID_FORM else Cause.BLK_FORM

// A catalyst blooms within eight blocks of a death, and its sculk spreads a few blocks further on.
private const val SCULK_REACH = 12

private const val FIRE = "minecraft:fire"

internal val FIRES = setOf(FIRE, "minecraft:soul_fire")

private val SCULK = setOf("minecraft:sculk", "minecraft:sculk_vein")

internal fun spreadCause(after: String): Cause = when (blockNameOf(after)) {
    in FIRES -> Cause.BLK_FIRE_SPREAD
    in SCULK -> Cause.BLK_SCULK
    else -> Cause.BLK_GROW
}

/**
 * What runs out of a block, as the notes of the chain name it: a waterlogged slab lets out water, and the bucket
 * that filled it noted water there, not a slab.
 */
internal fun liquidOf(state: NmsBlockState): String = if (state.block is LiquidBlock || state.fluidState.isEmpty) {
    state.asBlockData().asString
} else {
    state.fluidState.createLegacyBlock().asBlockData().asString
}

/**
 * The server's own rule (`FlowingFluid.spreadTo`, `canHoldAnyFluid`): without it every block water ran over
 * would be booked as a loss. A position already holding a fluid is a level changing, not a destruction.
 */
internal fun liquidDestroys(state: NmsBlockState): Boolean = !state.isAir &&
    state.fluidState.isEmpty &&
    state.block !is LiquidBlockContainer &&
    FlowingFluid.canHoldAnyFluid(state)

/**
 * What a bucket puts into the world at the event's position, null where nothing goes in. Filling a cauldron
 * raises the same event with the cauldron as the changed block and the fluid goes inside it; a bucket of
 * fish puts down water, a bucket of milk nothing.
 */
internal fun bucketPlaced(bucket: Material, target: NmsBlockState): String? {
    if (target.block is AbstractCauldronBlock) return null
    val fluid = (CraftItemType.bukkitToMinecraft(bucket) as? BucketItem)?.content as? FlowingFluid ?: return null
    return fluid.defaultFluidState().createLegacyBlock().asBlockData().asString
}

/**
 * What a piston's moving block carries: the block that will stand there once the stroke ends. The moving
 * block alone is no block anybody built, and put back by a rollback without its block entity it is an
 * invisible one nothing breaks or builds into. Null for anything else, or a moving block with no entity.
 */
internal fun cargoOf(block: Block): BlockData? =
    if (block !is CraftBlock || block.type != Material.MOVING_PISTON) null else cargoOf(block.level.getBlockEntity(block.position))

internal fun cargoOf(entity: BlockEntity?): BlockData? = (entity as? PistonMovingBlockEntity)?.movedState?.asBlockData()

internal fun wentAway(before: String, now: String) = blockNameOf(before) != blockNameOf(now)

// The state a position ends up in travels as its string, and only the block behind the string says
// whether anything an item was ever made into is standing there now.
internal fun blockBehind(state: String): NmsBlock = BuiltInRegistries.BLOCK.getValue(Identifier.parse(blockNameOf(state)))

/**
 * The item a block is made of. A stem (kelp, twisting/weeping/cave vines) has no item: a tip turns into one
 * when something grows on it, and what was put down was the tip. Without this the stem gives back nothing and
 * the position holds the tip's item for ever. The game offers no public way to ask.
 */
internal fun itemOf(block: NmsBlock): Item {
    val own = block.asItem()
    if (own != Items.AIR || block !is GrowingPlantBodyBlock) return own
    return blockBehind(BuiltInRegistries.BLOCK.getKey(block).toString().removeSuffix("_plant")).asItem()
}

/**
 * What the block was made of, not what breaking it yields: a crop answers with the seed it was planted
 * from, and a block with no item form of its own — fire, a liquid, a portal — answers with nothing and so
 * is never written off.
 */
internal fun ItemFormCodec.shellOf(block: NmsBlock): ByteArray? {
    val stack = NmsItemStack(itemOf(block))
    return if (stack.isEmpty) null else encode(stack).form
}

internal fun ItemFormCodec.shellOf(data: BlockData): ByteArray? = shellOf((data as CraftBlockData).state.block)

/**
 * The form the position holds, falling back to the block's own shell where nothing was remembered. A block
 * in two positions was paid for once and remembered in one, so only that one may speak for it.
 */
internal fun heldForm(remembered: ByteArray?, shell: ByteArray?, twoPositions: Boolean): ByteArray? {
    if (twoPositions && remembered == null) return null
    return gaveBack(remembered, shell)
}

/**
 * One transfer naming both ends of a block that changed position: written off at one end and born at the
 * other, one block would be two and the old position would hand its form back a second time.
 */
internal fun moved(from: WorldBlock, to: Holder, form: ByteArray, cause: Cause, by: Attributed?, timestamp: Long) = Transfer(
    cause = cause,
    from = from,
    to = to,
    form = form,
    damage = null,
    qty = 1,
    timestamp = timestamp,
    actor = by.culprit(),
)

/**
 * A position whose block turned into another with an item form of its own: nothing was destroyed or dropped,
 * so a write-off would invent a loss, and left alone the credit stands for ever where no self-check reaches
 * it. The old form leaves and the new arrives, both facing the void, in one transaction.
 */
internal fun tookOver(at: WorldBlock, held: ByteArray, taken: ByteArray, cause: Cause, by: Attributed?, timestamp: Long): List<Transfer> {
    val actor = by.culprit()
    fun mutation(from: Holder, to: Holder, form: ByteArray) =
        Transfer(cause, from, to, form, null, 1, timestamp, Kind.MUTATE, actor = actor)
    return listOf(mutation(at, Void, held), mutation(Void, at, taken))
}

/** The blocks plus the other half of each two-position block, which the server clears with no event. */
internal fun withOtherHalves(blocks: List<Block>): Set<Block> = LinkedHashSet(blocks + blocks.mapNotNull(::otherHalfOf))

internal fun withOtherHalves(block: Block): List<Block> = listOfNotNull(block, otherHalfOf(block))

/**
 * The other half of a bed, from the half the event names. Both halves are gone by the time the
 * explosion is announced, so neither the block nor `otherHalfOf` can be asked and the state of the
 * partner is derived from the one the event carries.
 */
internal fun otherBedHalf(data: BlockData): BlockData? {
    val bed = data as? Bed ?: return null
    val other = bed.clone() as Bed
    other.part = if (bed.part == Bed.Part.HEAD) Bed.Part.FOOT else Bed.Part.HEAD
    return other
}

// Properties that carry the signal rather than a hand's change; the switch rows already file those, and
// a clock sets the rest over and over with no hand anywhere near.
private val SIGNAL_PROPERTIES = setOf("powered", "power", "triggered", "crafting", "enabled", "locked")

// A lamp, a redstone torch or a copper bulb is lit by the signal alone; a candle or a campfire by a hand.
private fun litBySignal(name: String) = name == "minecraft:redstone_lamp" || name.endsWith("copper_bulb") ||
    name == "minecraft:redstone_torch" || name == "minecraft:redstone_wall_torch"

private val PISTON_PARTS = setOf(Material.PISTON, Material.STICKY_PISTON, Material.PISTON_HEAD, Material.MOVING_PISTON)

// Kept as constants: shapeKeysOf is asked for every neighbour of a change.
private val SIDES = setOf("north", "south", "east", "west", "up", "attached")
private val STAIR_SHAPE = setOf("shape")
private val GATE_IN_WALL = setOf("in_wall")
private val SNOWY = setOf("snowy")

// What clings to its neighbours by the sides it has. A hand adds one, so they are no shape of the block's own; but one that
// loses its wall is gone with no event, like a fence's.
private val CLINGING = setOf("minecraft:vine", "minecraft:glow_lichen", "minecraft:sculk_vein", "minecraft:resin_clump")

/**
 * The properties a block takes from its neighbours alone. A hand never sets them, and the server rewrites
 * them as a neighbour changes without raising anything: they get rows of their own, [Cause.BLK_SHAPE].
 * A vine's or a lichen's sides are what it clings to, and are not.
 */
internal fun shapeKeysOf(name: String): Set<String> = when {
    name.endsWith("_fence") || name.endsWith("_pane") || name.endsWith("_wall") || name.endsWith("_bars") ||
        name == "minecraft:redstone_wire" || name == "minecraft:tripwire" -> SIDES
    name.endsWith("_stairs") -> STAIR_SHAPE
    name.endsWith("_fence_gate") -> GATE_IN_WALL
    name == "minecraft:grass_block" || name == "minecraft:podzol" || name == "minecraft:mycelium" -> SNOWY
    else -> emptySet()
}

internal fun reshaped(before: String, after: String): Boolean {
    val name = blockNameOf(before)
    if (before == after || name != blockNameOf(after)) return false
    val keys = shapeKeysOf(name)
    return if (name in CLINGING) lostSides(before, after) else changedKeys(before, after).all { it in keys }
}

private fun lostSides(before: String, after: String): Boolean {
    val was = propertiesOf(before)
    val now = propertiesOf(after)
    return changedKeys(before, after).all { was[it] == "true" && now[it] == "false" }
}

// Besides what it takes from its neighbours, what a hand flips and the block flips back by itself.
private fun selfRevertingKeyOf(name: String): String? = when {
    name == "minecraft:barrel" -> "open"
    name.endsWith("_bed") -> "occupied"
    name.endsWith("redstone_ore") -> "lit"
    name == "minecraft:vault" -> "vault_state"
    name == "minecraft:big_dripleaf" -> "tilt"
    // A brush stroke dusts the block a step and the block settles back if the brushing stops; only
    // the brushing that finishes changes what stands there, and that changes the block's name.
    name.startsWith("minecraft:suspicious_") -> "dusted"
    else -> null
}

private fun propertiesOf(state: String): Map<String, String> =
    state.substringAfter('[', "").removeSuffix("]").split(',').filter { it.isNotEmpty() }
        .associate { it.substringBefore('=') to it.substringAfter('=') }

private fun changedKeys(before: String, after: String): List<String> {
    val was = propertiesOf(before)
    val now = propertiesOf(after)
    return (was.keys + now.keys).filter { was[it] != now[it] }
}

/** Whether going from one state to the other is a change worth a row, rather than signal or noise. */
internal fun handMade(before: String, after: String): Boolean {
    if (before == after) return false
    val name = blockNameOf(before)
    if (name != blockNameOf(after)) return true
    val shape = shapeKeysOf(name)
    val reverting = selfRevertingKeyOf(name)
    return changedKeys(before, after).any {
        it !in SIGNAL_PROPERTIES && it !in shape && it != reverting && !(it == "lit" && litBySignal(name))
    }
}

/**
 * Who wore brittle ice through. A crack under a player is noted; the last step fades the ice and shakes a
 * crack into its neighbours with no name on it. The ice that gave way takes its own crack's note, the shaken
 * one the note [shook] left; with none, whoever stands on it is only present, and is handed over as such.
 */
internal fun crackedBy(attribution: Attribution, at: WorldBlock, gone: Boolean, standingOn: () -> Attributed?): Attributed? {
    val by = attribution.crackerAt(at, gone) ?: standingOn() ?: return null
    if (!gone) by.noted()?.let { attribution.cracked(at, it) }
    return by
}

// How far over a block's top face feet still stand on it.
private const val FOOT_REACH = 0.1

/**
 * Brittle ice that gave way cracks the brittle ice on its faces right after, in the same tick. Each is noted on
 * whoever wore this one through; with nobody to answer for it, a crack noted there before goes, as a wild mob's
 * crack takes it, so ice put back by a rollback or worn by others does not lend the old cracker on.
 */
internal fun shook(attribution: Attribution, by: Attributed?, around: List<WorldBlock>) {
    val actor = by.noted()
    for (at in around) attribution.cracked(at, actor)
}

// Dynamite primed by these is filed by the capture of what primed it.
private val PRIMED_ELSEWHERE = setOf(
    TNTPrimeEvent.PrimeCause.EXPLOSION,
    TNTPrimeEvent.PrimeCause.FIRE,
    TNTPrimeEvent.PrimeCause.BLOCK_BREAK,
)

// Between dynamite primed and the entity it becomes there is one call; a note older than this was for an
// entity that never came.
private const val PRIMING_MILLIS = 1_000L

// How long after stepping through a portal a player can still be who the far side was built for: the
// journey loads the chunks there first.
private const val TRAVEL_MILLIS = 30_000L

// The largest portal the game builds is 21 by 21.
private const val PORTAL_MAX_BLOCKS = 21 * 21

/**
 * Who built a golem or a wither: whoever put down a block of the pattern, or else whoever set going the
 * dispenser beside it, whose pumpkin or skull the pattern took in the same call it was put down.
 */
internal fun builderOf(placers: List<Attributed?>, positions: List<WorldBlock>, energy: Energy): Attributed? =
    placers.firstNotNullOfOrNull { it } ?: energy.near(positions)?.inferred()

/**
 * Files every change to a block that no player signed, in both planes, reading back on the owning region
 * what the event cannot settle. A piston or gravity moves a block: two rows and one transfer, since one row
 * saying a position became air would duplicate the block when the journal is played backwards.
 */
class BlockDestructionListener(
    private val plugin: Plugin,
    private val logs: BlockLogs,
    private val attribution: Attribution,
    private val codec: ItemFormCodec,
    private val origins: SpawnOrigins,
    private val entities: EntityOrigins,
    private val placed: PlacedForms,
    private val owners: RocksItemLog,
    private val sink: (List<Transfer>) -> Unit,
    private val energy: Energy = Energy(),
    private val touches: HandTouches = HandTouches(),
    private val pistonCycles: PistonCycles = PistonCycles(),
    // Shared with the world logs, which tell it every row they accept.
    private val readBacks: ReadBacks,
    private val later: (Location, () -> Unit) -> Unit,
) : Listener {

    internal val growing = GrowClaims()

    // The shaped neighbours waiting for their read, one per position and tick: the first look is the
    // state the tick found, and the next change beside it in that tick would only see it half rewritten.
    // A capture that files the position before the read takes the look over.
    private class ShapeWatch(val before: BlockData, val by: Attributed, val timestamp: Long)
    private val shapeWatches = ConcurrentHashMap<WorldBlock, ShapeWatch>()

    // Who stands behind dynamite just primed, on its position until the entity appears there.
    private val priming = ConcurrentHashMap<WorldBlock, Pair<Attributed, Long>>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        val source = event.entity
        // A wind charge or a mace's burst opens doors and gates and puts out candles without breaking
        // anything, and nothing else says so.
        if (event.explosionResult == ExplosionResult.TRIGGER_BLOCK) {
            val touched = withOtherHalves(event.blockList()).toList()
            // A mace's burst is raised with the player who swung it as the source.
            val by = (source as? Player)?.witnessed() ?: whoSetOff(source)
            return readBack(touched, by, explosionCause(source.type))
        }
        if (event.explosionResult !in DESTROYING) return
        explode(event.blockList(), explosionCause(source.type), by = whoSetOff(source))
    }

    /**
     * The block that went off is already air here, so its type comes from the state the event carries
     * and its own row has to be written by hand: neither half of a bed nor a respawn anchor raises an
     * event of its own on the way out.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        if (event.explosionResult !in DESTROYING) return
        val data = event.explodedBlockState.blockData
        val standing = data.asString
        val cause = explosionCause(standing)
        val at = event.block
        // The other half of a bed is where the player clicked, so it is the half that carries both
        // the placement note and the form the position took over.
        val partner = otherBedHalf(data)?.let { half -> partnerFace(data)?.let { at.getRelative(it) to half } }
        // A bed in the Nether and a charged anchor outside it go off under a player's click, and that
        // player set them off; who put the block down is asked only when nobody clicked.
        val by = touches.toucher(positionOf(at))
            ?: partner?.let { (block, _) -> touches.toucher(positionOf(block)) }
            ?: attribution.placerOrJournal(positionOf(at), standing)
            ?: partner?.let { (block, half) -> attribution.placerOrJournal(positionOf(block), half.asString) }
        val gone = ArrayList<Site>(2)
        for ((block, was) in listOfNotNull(at to data, partner)) {
            val now = block.blockData.asString
            if (wentAway(was.asString, now)) gone += Site(block, was, now)
        }
        explode(event.blockList(), cause, by, gone)
    }

    // The root of every fire chain: without a note here the burning and the spreading that follow
    // have no culprit to carry forward. The fire itself, or the candle or campfire lit, is read back
    // like any other touch; a dispenser's flint is the dispenser's read.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onIgnite(event: BlockIgniteEvent) {
        val block = event.block as CraftBlock
        // Over soul sand and soul soil the fire that goes down is soul fire, and a note has to name
        // what is standing there: every reader of one compares by block, so a note calling it plain
        // fire answers nothing and the whole chain off it burns unattributed.
        val lit = BaseFireBlock.getState(block.level, block.position).asBlockData().asString
        val player = event.player
        // A fire charge out of a dispenser somebody pressed, a burning arrow, a channeling trident's bolt: the
        // fire answers to whoever stands behind what lit it, and the whole chain off it with it.
        val entity = event.ignitingEntity
        when {
            player != null -> {
                attribution.placed(positionOf(block), lit, player.uniqueId)
                readBack(listOf(block), player.witnessed())
            }
            entity != null -> litByEntity(block, lit, entity)
            // Lava sets fire on a random tick, and nothing else announces the fire it puts down.
            event.cause == BlockIgniteEvent.IgniteCause.LAVA ->
                lavaLit(block, lit, event.ignitingBlock?.let { pouredBy(listOf(it)) })
        }
    }

    private fun litByEntity(block: CraftBlock, lit: String, entity: Entity) {
        // A fireball's fire is filed even when nobody stands behind the shot: it is where a burnt
        // building starts, and a lookup has to show it came out of the sky.
        val fireball = entity is Fireball
        val by = behindChange(entity) ?: if (fireball) null else return
        by.noted()?.let { attribution.placed(positionOf(block), lit, it) }
        readBack(listOf(block), by?.inferred(), if (fireball) Cause.BLK_FIREBALL else Cause.BLK_FIRE_SPREAD)
    }

    // As a fire that spread, it may take the air a block burnt away in this very tick left: the burn's read-back files
    // the block to fire, and a row of the fire's own would make it drop the block. That read notes the place on whoever burnt
    // the block, and the fire there is this one: it is noted again after it.
    internal fun lavaLit(block: Block, lit: String, by: Attributed?) {
        val at = positionOf(block)
        val burnt = readBacks.pending(at)
        by.noted()?.let {
            attribution.placed(at, lit, it)
            if (burnt && plugin.isEnabled) onRegionOf(block) { attribution.placed(at, lit, it) }
        }
        if (!burnt) changed(block, block.blockData, lit, Cause.BLK_FIRE_SPREAD, by)
    }

    // The same for the other chain: emptying a bucket raises no placement, so the water it puts down
    // would otherwise flow away from a position nobody was ever noted at.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        val block = event.block as CraftBlock
        readBack(listOf(block), event.player.witnessed(), Cause.BLK_BUCKET)
        val placed = bucketPlaced(event.bucket, block.blockState) ?: return
        attribution.placed(positionOf(block), placed, event.player.uniqueId)
    }

    // A source taken up, a waterlogged block drained, powder snow scooped.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) {
        takenUp(event.block as CraftBlock)
        readBack(listOf(event.block), event.player.witnessed(), Cause.BLK_BUCKET)
    }

    /**
     * A source taken up leaves what it fed running down for seconds, and lava running down sets fire. Who
     * poured it answers for that, not who took it up: an owner scooping up a griefer's lava does not take
     * the fire on. The run is noted as it stands, while the source is still there to name the pourer.
     */
    private fun takenUp(source: CraftBlock) {
        val state = source.blockState
        if (state.block !is LiquidBlock || !state.fluidState.isSource) return
        val by = pouredBy(listOf(source)).culprit() ?: return
        val world = source.world
        val run = ranFrom(source.position, source.level::getBlockState) { Bukkit.isOwnedByCurrentRegion(world, it.x shr 4, it.z shr 4) }
        for ((at, ran) in run) attribution.placed(WorldBlock(world.uid, at.x, at.y, at.z), ran.asBlockData().asString, by)
    }

    /**
     * Whatever a dispenser does to the block in front of it. The behaviour runs after the event, so the
     * position is read back; who set the dispenser off is who the energy around it names. What it throws and
     * the entities it places are the item plane's.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDispensed(event: BlockDispenseEvent) {
        val block = event.block
        val facing = (block.blockData as? Directional)?.facing ?: return
        readBack(listOf(block.getRelative(facing)), energyAt(block, energy), Cause.BLK_DISPENSER)
    }

    /**
     * What a burning block leaves is decided by a roll the server makes after the event: the position
     * becomes either fire of a fresh age or whatever the block was standing in. Both are honest
     * outcomes and neither is knowable here, so the position is read back.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBurn(event: BlockBurnEvent) {
        val block = event.block as CraftBlock
        val by = event.ignitingBlock?.let(::fireStartedBy)
        // What the block leaves may be fire, and that fire may leap on before its row reaches the journal:
        // it is noted at once, as a fire that spread is. Left as air, the position never matches the note.
        by.noted()?.let {
            val fire = BaseFireBlock.getState(block.level, block.position).asBlockData().asString
            attribution.placed(positionOf(block), fire, it)
        }
        defer(block, block.blockData, Cause.BLK_FIRE_BURN, by)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSpread(event: BlockSpreadEvent) {
        val block = event.block
        if (capturing(block)) return
        val at = positionOf(block)
        val after = event.newState.blockData.asString
        // Fire leaps up to four blocks up and across the diagonal, past every neighbour's note, and the
        // fire it leapt from is on the event. The find is written forward onto this position, as the
        // carry does, so an arbitrarily long chain stays attributed while no note covers more than a step.
        val leapt = if (blockNameOf(after) in FIRES) fireStartedBy(event.source) else null
        leapt.noted()?.let { attribution.placed(at, after, it) }
        // A block burnt away in this very tick, with fire leaping straight into the air it left: the burn's
        // read-back files the block to fire. A row of the spread's own here would settle the position and
        // the read-back would drop the block, which a rollback then never puts back.
        if (blockNameOf(after) in FIRES && readBacks.pending(at)) return
        val cause = spreadCause(after)
        // Sculk spreads off a catalyst's bloom, and the bloom off a death somebody stands behind.
        val bloomed = if (cause == Cause.BLK_SCULK) attribution.killerNear(at, SCULK_REACH) else null
        changed(block, block.blockData, after, cause, leapt ?: bloomed ?: attribution.carriedTo(at, after))
        // A bamboo shoot turns into bamboo by its shape once the stalk above it is there, with no event of
        // its own; read back, so its row says what stands there and a rollback can take the planting away.
        val source = event.source
        if (source.type == Material.BAMBOO_SAPLING) defer(source, source.blockData, Cause.BLK_GROW, null, expectsDrops = false)
    }

    /**
     * Who set the fire burning here: it outlives its note, so the journal row is asked and a find noted again.
     * The event's fire may be out already (one that lost its footing goes out at the top of its tick but still
     * burns); it was plain fire either way, so that is asked about, not what stands there now.
     */
    private fun fireStartedBy(fire: Block): Attributed? = attribution.placerOrJournal(positionOf(fire), FIRE, FIRING_CAUSES, renote = true)

    /**
     * Ice under a snow golem and ice under a frost walker arrive here too: `EntityBlockFormEvent`
     * declares no handler list of its own and is therefore delivered to this one. Registering a
     * second handler for it would call this one twice for every such change.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onForm(event: BlockFormEvent) {
        val block = event.block
        if (capturing(block)) return
        val before = block.blockData
        val entity = (event as? EntityBlockFormEvent)?.entity
        val cause = entity?.let { entityFormCause(it.type) } ?: formCause(before.asString)
        // Frost walker freezes the water under the player wearing it, and that player is who froze it; a
        // snow golem's trail is whoever built the golem. Stone out of a liquid and concrete out of
        // its powder are whoever let the liquid run.
        val by = when {
            entity is Player -> entity.witnessed()
            entity != null -> entities.summonerOf(entity)
            cause == Cause.BLK_LIQUID_FORM || Tag.CONCRETE_POWDERS.isTagged(before.material) -> formedBy(block, before.asString)
            else -> null
        }
        changed(block, before, event.newState.blockData.asString, cause, by)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFade(event: BlockFadeEvent) {
        val block = event.block
        if (capturing(block)) return
        // Fire a burning block left where it cannot stand goes out the moment it is set, before the burn's
        // read-back comes round. That read-back files the burn, plank to air, on whoever lit it; a row of
        // the fade's own here would make it take the change as filed and leave the plank unaccounted for.
        if (blockNameOf(block.blockData.asString) in FIRES && readBacks.pending(positionOf(block))) return
        val by = if (block.type == Material.BRITTLE_ICE) brittleIceFaded(block, event.newState.type.isAir) else null
        changed(block, block.blockData, event.newState.blockData.asString, Cause.BLK_FADE, by)
    }

    // Only the step on the last crack has anybody standing on the ice, and only that block shakes its faces: ice that
    // gave way from being shaken does not shake on.
    private fun brittleIceFaded(block: Block, gone: Boolean): Attributed? {
        val standers = if (gone) livingOn(block) else emptyList()
        val player = standers.firstOrNull { it is Player }?.let { Attributed(it.uniqueId, Confidence.NEARBY) }
        val by = crackedBy(attribution, positionOf(block), gone) { player }
        if (standers.isNotEmpty()) {
            val around = SIX_FACES.map(block::getRelative).filter { it.type == Material.BRITTLE_ICE }
            shook(attribution, by, around.map(::positionOf))
        }
        return by
    }

    // What stands on this block's top face, edge included; not what stands a level higher beside it.
    private fun livingOn(block: Block): List<Entity> {
        val top = block.y + 1.0
        val face = BoundingBox(block.x.toDouble(), top, block.z.toDouble(), block.x + 1.0, top + FOOT_REACH, block.z + 1.0)
        return block.world.getNearbyEntities(face) {
            it is LivingEntity && it.isOnGround && (it !is Player || it.gameMode != GameMode.SPECTATOR && !it.isFlying)
        }.toList()
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGrow(event: BlockGrowEvent) {
        val block = event.block
        // Bone meal routes a crop through this event and then reports the same position again in the
        // fertilize event, which is the one that knows who spread it.
        if (capturing(block)) return
        changed(block, block.blockData, event.newState.blockData.asString, Cause.BLK_GROW, by = null)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLeafDecay(event: LeavesDecayEvent) {
        val block = event.block
        val before = block.blockData
        changed(block, before, leftBehind(before).asString, Cause.BLK_LEAF_DECAY, attribution.fellerOf(positionOf(block)))
    }

    /**
     * The destination of a flowing liquid. The level arrives after the event, so the row waits for the
     * read-back, but the culprit comes from the source's note, freshest now. The carry runs on every step,
     * destroying or not: a step into air that wrote no note leaves the next step nothing to find.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFromTo(event: BlockFromToEvent) {
        val to = event.toBlock
        val from = event.block
        // A dragon egg struck or used jumps elsewhere, and this is its only announcement. It is a move:
        // the egg leaves one position and arrives in the other, and the item it stands for goes along.
        if (from.type == Material.DRAGON_EGG) return eggJumped(from, to)
        val by = attribution.carriedTo(positionOf(to), liquidOf((from as CraftBlock).blockState))
        if (!liquidDestroys((to as CraftBlock).blockState)) {
            // Only a flow somebody let out: the world's own springs are no story to tell.
            if (to.type.isAir && by != null && by.culprit() != null) flowed(to, by)
            return
        }
        defer(to, to.blockData, Cause.BLK_LIQUID_DESTROY, by ?: pouredBy(listOf(from)))
    }

    /**
     * Where a liquid somebody let out ran into air: the level it came to, a tick on, and nothing else. No
     * read-back of the full kind — no journal seek, no removal noted, no item plane — since a pour runs
     * into dozens of places a second and none of it is a block anybody owned.
     */
    private fun flowed(to: Block, by: Attributed) {
        if (!plugin.isEnabled) return
        val log = logs.get(to.world.uid) ?: return
        val timestamp = System.currentTimeMillis()
        onRegionOf(to) {
            val now = to.blockData
            if (!isLiquid(now.material)) return@onRegionOf
            log.submit(BlockChange(to.x, to.y, to.z, AIR, now.asString, Cause.BLK_LIQUID_FLOW, timestamp, by.confidence, actor = by.actor))
        }
    }

    // Who hardened this. While a command runs it is the command's: the liquid it set down has no row yet.
    internal fun formedBy(block: Block, before: String): Attributed? {
        val command = CommandBirths.behind(block.world.uid, block.x, block.z) ?: return metBy(block, before)
        return command.actor?.let(::Attributed)
    }

    /**
     * Who let the liquid run that turned into stone here, or hardened the concrete powder: the last to put
     * anything down here, the block or one of the liquids that met, and then the bucket behind
     * them. A lava cast is somebody's wall, and a rollback of them has to take it down with their lava.
     */
    private fun metBy(block: Block, before: String): Attributed? {
        val liquids = (listOf(block) + SIX_FACES.map(block::getRelative)).filter { isLiquid(it.type) }
        return attribution.latestPlacer(liquids.map { positionOf(it) to it.blockData.asString } + (positionOf(block) to before))
            ?: pouredBy(liquids)
    }

    /**
     * Who poured one of the liquids acting now. Lava runs on long after its bucket's note ran out, but the source
     * still has the bucket's row. One pass over the journal for them all, only where a row is about to be written anyway.
     */
    private fun pouredBy(liquids: List<Block>): Attributed? {
        val states = liquids.associateWith { liquidOf((it as CraftBlock).blockState) }
        states.firstNotNullOfOrNull { (liquid, standing) -> attribution.placerAt(positionOf(liquid), standing) }?.let { return it }
        val pours = states.asSequence().flatMap { (liquid, standing) ->
            val at = positionOf(liquid)
            // Its own flow row first: lava that ran far from its bucket is past any walk back to the source.
            sequenceOf(Pour(at, standing, FLOWING_CAUSES)) + sequence {
                for (source in sourcesOf(liquid)) {
                    if (source != liquid) yield(Pour(at, standing, POURING_CAUSES, positionOf(source), source.blockData.asString))
                }
            }
        }
        return liquids.firstOrNull()?.let { attribution.journalPourer(it.world.uid, pours) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        val entity = event.entity
        // A falling block is the one entity here that moves a block rather than changing one, and both
        // ends of that movement arrive on this same event.
        if (entity is FallingBlock) return fell(event, entity)
        val block = event.block
        // A hoe, a shovel, an axe, a honeycomb, an eye of ender, a trampled field: the server names the
        // player here, while the block is still the old one.
        if (entity is Player) {
            val after = event.blockData.asString
            if (!handMade(block.blockData.asString, after)) return
            val by = entity.witnessed()
            // Brittle ice cracked underfoot gives way at the last crack with no name on it: see crackedBy.
            if (block.type == Material.BRITTLE_ICE) attribution.cracked(positionOf(block), entity.uniqueId)
            // A hoe on rooted dirt knocks the hanging roots out of it.
            if (block.type == Material.ROOTED_DIRT) {
                codec.encodeOrNull(org.bukkit.inventory.ItemStack(Material.HANGING_ROOTS))?.also { roots ->
                    origins.expect(Void, Cause.BLOCK_INTERACT_DROP, roots.key, spotOf(block.location), 1, entity.uniqueId)
                }
            }
            // A double copper chest waxed or scraped on one half reshapes the other with no event.
            chestPartnerOf(block)?.let { readBack(listOf(it), by) }
            return changed(block, block.blockData, after, Cause.BLK_PLAYER_USE, by)
        }
        // A burning arrow into dynamite primes it next, and the priming files the block on the shooter.
        if (block.type == Material.TNT) return
        val cause = entityBlockCause(entity.type) ?: return
        // A mob dying under weaving leaves cobwebs: whoever killed it put them there, as far as anything can say.
        val killer = (entity as? LivingEntity)?.takeIf { it.isDead }?.killer?.let { Attributed(it.uniqueId) }
        val by = behindChange(entity) ?: killer
        if (block.type == Material.BRITTLE_ICE) attribution.cracked(positionOf(block), by.noted())
        changed(block, block.blockData, event.blockData.asString, cause, by)
    }

    /**
     * The net under every hand change that raises no event of its own (door, repeater, candle, composter):
     * read back next tick, what no capture filed goes on the player. Not behind the cancellation (the item in
     * hand may still change it); a touch refused both ways is not read, nor are piston parts (a clock may
     * move them under the hand).
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onTouch(event: PlayerInteractEvent) {
        if (event.action == Action.LEFT_CLICK_AIR || event.action == Action.RIGHT_CLICK_AIR) return
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return
        val clicked = event.clickedBlock ?: return
        readBack(withOtherHalves(clicked).filter { it.type !in PISTON_PARTS }, event.player.witnessed())
    }

    /**
     * Queues the positions for the read at the start of the next tick. The server writes every one of
     * them from this thread, so this region owns them all now; a split before the next tick can hand
     * some to another region, and those are read again there.
     */
    private fun readBack(blocks: List<Block>, by: Attributed?, cause: Cause = Cause.BLK_PLAYER_USE) {
        if (!plugin.isEnabled) return
        val touched = blocks
            .filter { !commanded(it) && touches.touch(positionOf(it), cause, by) }
            .map {
                val data = it.blockData
                Site(it, data, data.asString)
            }
        val first = touched.firstOrNull()?.block ?: return
        val marks = touched.associate { it.at to markOf(it.block) }
        val timestamp = System.currentTimeMillis()
        onRegionOf(first) {
            val (mine, moved) = touched.partition { plugin.server.isOwnedByCurrentRegion(it.block) }
            compare(mine, marks, by, timestamp)
            for (part in moved.groupBy { (it.block.x shr 4) to (it.block.z shr 4) }.values) {
                onRegionOf(part.first().block) { compare(part, marks, by, timestamp) }
            }
        }
    }

    private fun compare(touched: List<Site>, marks: Map<WorldBlock, ByteArray?>, by: Attributed?, timestamp: Long) {
        val first = touched.firstOrNull()?.block ?: return
        val log = logs.get(first.world.uid) ?: return
        val retouched = ArrayList<BlockChange>()
        val changed = touched.mapNotNull { site ->
            val filedAs = touches.take(site.at) ?: return@mapNotNull null
            val data = site.block.blockData
            val now = data.asString
            if (!handMade(site.beforeState, now)) {
                // The block is the same and only what its entity holds changed: a sign dyed or
                // waxed, a spawner given an egg.
                val was = marks[site.at]
                if (was != null && !was.contentEquals(markOf(site.block) ?: was)) {
                    val same = Site(site.block, data, now, site.payload)
                    retouched += row(same, filedAs, by, timestamp, payloadAfter = payloadAt(site.block))
                }
                return@mapNotNull null
            }
            filedAs to Site(site.block, site.before, now, site.payload)
        }
        if (retouched.isNotEmpty()) log.submit(retouched)
        for ((filedAs, sites) in changed.groupBy({ it.first }, { it.second })) {
            file(log, sites, Deed(filedAs, by, timestamp))
        }
    }

    // What a hand can change in a block entity without changing the block: the text side of a sign,
    // and what a spawner spawns. A spawner's whole tag also counts down its timer every tick, so for
    // one of those only the kind it spawns is compared.
    private fun markOf(block: Block): ByteArray? = when (val state = block.getState(false)) {
        is Sign -> payloadAt(block)
        is CreatureSpawner -> (state.spawnedType?.name ?: "").toByteArray()
        is TrialSpawner -> listOf(state.normalConfiguration.spawnedType, state.ominousConfiguration.spawnedType)
            .joinToString { it?.name ?: "" }.toByteArray()
        else -> null
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) = piston(event.block, event.blocks, Cause.BLK_PISTON_EXTEND, extending = true)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) = piston(event.block, event.blocks, Cause.BLK_PISTON_RETRACT, extending = false)

    /**
     * A flight that ended in anything but a landing: what the position held leaves it here instead of being
     * handed on. A block that breaks on a torch drops itself inside the same call, so the drop is expected out
     * of the position, and only what no drop took by the next tick is written off.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onEntityRemove(event: EntityRemoveEvent) {
        val entity = event.entity
        if (entity !is FallingBlock) return
        // A chunk going out of memory is not an end: the block goes into the region file still on its
        // way down and comes back under the same name to land, so a loss written here is a loss that
        // never happened and the landing behind it credits a position nothing was ever taken for.
        if (event.cause == EntityRemoveEvent.Cause.UNLOAD) return
        flightOf(entity)?.let { endedShort(entity, it) }
    }

    private fun endedShort(entity: FallingBlock, flight: Falling) {
        val form = flight.form ?: return
        val timestamp = System.currentTimeMillis()
        val at = entity.location
        // It drops the block it is by now, with no name and an anvil as chipped as the fall left it.
        val shell = shellForm(entity.blockData.asString) ?: form
        val dropped = origins.expect(flight.from, Cause.BLK_FALL_START, ItemKey(shell, null), spotOf(at), 1, flight.by.culprit())
        later(at) {
            if (dropped() < 1) {
                sink(listOf(moved(flight.from, Void, form, Cause.BLK_FALL_START, flight.by, timestamp)))
            } else if (!shell.contentEquals(form)) {
                sink(tookOver(flight.from, form, shell, Cause.BLK_FALL_START, flight.by, timestamp))
            }
        }
    }

    // What the entity carries itself is taken off it here, or its removal behind the landing would land it again.
    private fun flightOf(entity: FallingBlock): Falling? {
        val carried = takeCarriedFall(entity)
        return attribution.landed(entity.uniqueId) ?: carried
    }

    /**
     * A tree, whichever path grew it; only one nobody fertilized is filed from here ([GrowClaims]). The
     * snapshots are read into sites now: the block behind them holds the old state only while the placement
     * waits on its event.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onStructureGrow(event: StructureGrowEvent) {
        val blocks = event.blocks
        val sites = sitesOf(blocks)
        val timestamp = System.currentTimeMillis()
        // A tree that grew on its own is whoever planted it: the sapling still stands while the event runs,
        // and it was planted hours before, long past any note, so the journal is asked once per tree.
        val by = event.player?.witnessed()
            ?: event.location.block.let { attribution.planterAt(positionOf(it), it.blockData.asString) }
        // Settled on the global region, a tick later; filing reads the world, so it goes to the tree's own.
        val at = blocks.firstOrNull()?.location
        growing.claim(blocks) {
            if (at != null && plugin.isEnabled) {
                plugin.server.regionScheduler.execute(
                    plugin,
                    at,
                ) { grew(sites, Cause.BLK_GROW, by, timestamp) }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFertilize(event: BlockFertilizeEvent) {
        val blocks = event.blocks
        growing.claims(blocks)
        grew(sitesOf(blocks), Cause.BLK_BONEMEAL, event.player?.witnessed())
    }

    /** Belongs on the per-tick task: [GrowClaims] counts its ticks by the calls of this. */
    fun settle() {
        growing.settle()
        readBacks.sweep()
        // A move still held when the plugin goes down is lost, and the journal ends half a round off for
        // that piston: filing it needs the region, and onDisable has none.
        for (base in pistonCycles.quiet()) {
            val world = plugin.server.getWorld(base.world) ?: continue
            plugin.server.regionScheduler.execute(plugin, world, base.x shr 4, base.z shr 4) {
                pistonCycles.takeQuiet(base).forEach { it() }
            }
        }
        val now = System.currentTimeMillis()
        // A read whose task never ran, its chunk gone first.
        val unread = now - TOUCH_STALE_MILLIS
        shapeWatches.values.removeIf { it.timestamp < unread }
        val stale = now - PRIMING_MILLIS
        priming.values.removeIf { it.second < stale }
    }

    /**
     * A block whose support went. Raised for every neighbour update, so the server's own can-it-stand question
     * bounds it and the read-back settles whether the block really goes: a torch that survived its physics
     * tick must not be journalled as broken, nor the item plane lose a torch nobody dropped.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPhysics(event: BlockPhysicsEvent) {
        val block = event.block as CraftBlock
        // Raised about the block itself once it is set and before its neighbours are told, which is the last
        // moment they still stand as they were.
        if (event.sourceBlock == block) watchShapes(block)
        // Every retract passes through here too, and the ones that did raise their event have filed
        // this same change already; the read-back refuses the second row.
        val base = retractingBase(block)
        when {
            base != null -> piston(base, emptyList(), Cause.BLK_PISTON_RETRACT, extending = false)
            // A portal stands as long as its frame does, which is a shape rule and not a survival one, and
            // the whole sheet goes at once when the frame is broken.
            block.type == Material.NETHER_PORTAL -> portalShaken(block)
            else -> fadeIfUnsupported(block)
        }
    }

    private fun fadeIfUnsupported(block: CraftBlock) {
        val state = block.blockState
        if (state.isAir || !givesWay(state, block.level, block.position)) return
        // The cause dictionary has no entry of its own for a block that could no longer stand where it
        // stood, and this is the one that says the world took the block away by its own rules.
        // Most of what gives way under physics is destroyed through `Level.destroyBlock`, and its drops are
        // expected where that raises its own event.
        defer(block, block.blockData, Cause.BLK_FADE, underminerOf(block), expectsDrops = goesUnannounced(state.block))
    }

    // Whoever took away what held this block. What falls while a command runs is the command's: its own row is filed only
    // once it is through, and a console's names nobody rather than whoever dug there before.
    private fun underminerOf(block: Block): Attributed? {
        val command = CommandBirths.behind(block.world.uid, block.x, block.z)
            ?: return crowderOf(block) ?: attribution.supportRemoverAt(positionOf(block))
        return command.actor?.let(::Attributed)
    }

    // A cactus goes for what is put beside it as well as for the sand taken from under it.
    private fun crowderOf(block: Block): Attributed? {
        if (block.type != Material.CACTUS) return null
        return SIX_FACES.filter { it.modY == 0 }.mapNotNull(block::getRelative)
            .filter { it.type.isSolid || it.type == Material.LAVA }
            .firstNotNullOfOrNull { attribution.placerAt(positionOf(it), it) }
    }

    /**
     * What a change here does to the blocks beside it: the sides bars or a fence join, a stair's corner, a
     * wall's height. The server rewrites them with no event, so the neighbours are read now and again a tick
     * later, and each that changed gets a row on whoever changed this block.
     */
    private fun watchShapes(block: CraftBlock) {
        val at = positionOf(block)
        // Only a change somebody is noted for. A world changing by itself is nobody's to roll back, and grass
        // under every snowfall would fill the journal; a radius rollback that needs more widens this.
        val by = attribution.removerAt(at) ?: attribution.placerAt(at, block) ?: return
        if (!plugin.isEnabled || commanded(block)) return
        val log = logs.get(block.world.uid) ?: return
        val timestamp = System.currentTimeMillis()
        // And the shaped blocks beside those: the wall under a wall that lost its neighbour grows low with it,
        // a change of a change with no event of its own, and was put back tall under a wall put back low.
        val shaped = SIX_FACES.map { block.getRelative(it) }.filter { Bukkit.isOwnedByCurrentRegion(it) && shapedNow(it) }
        val watched = LinkedHashSet<Block>(shaped)
        for (near in shaped) for (face in SIX_FACES) {
            val next = near.getRelative(face)
            if (next != block && Bukkit.isOwnedByCurrentRegion(next) && shapedNow(next)) watched += next
        }
        watched += watched.flatMap { wallsUnder(it) }
        for (near in watched) {
            val before = near.blockData
            val there = positionOf(near)
            // The first watch stays until its own task reads it: one replaced under a long tick would lose the
            // first change's row, and the next would start from a state already half rewritten.
            val watch = ShapeWatch(before, by, timestamp)
            if (shapeWatches.putIfAbsent(there, watch) != null) continue
            onRegionOf(near) {
                if (!shapeWatches.remove(there, watch)) return@onRegionOf
                val now = near.blockData.asString
                if (!reshaped(before.asString, now) || readBacks.settled(there)) return@onRegionOf
                log.submit(row(Site(near, before, now, payload = null), Cause.BLK_SHAPE, by, timestamp))
            }
        }
    }

    private fun shapedNow(block: Block) = block.type.key.toString().let { it in CLINGING || shapeKeysOf(it).isNotEmpty() }

    /**
     * A shaped block filed by a capture while what a change beside it made of it still waits for its read:
     * that goes first, up to the state the capture found.
     */
    private fun shapeFirst(log: BlockLog, at: WorldBlock, block: Block, found: BlockData) {
        val watch = shapeWatches.remove(at) ?: return
        if (!reshaped(watch.before.asString, found.asString)) return
        log.submit(row(Site(block, watch.before, found.asString, payload = null), Cause.BLK_SHAPE, watch.by, watch.timestamp))
    }

    private fun onRegionOf(block: Block, task: Runnable) = plugin.server.regionScheduler.execute(plugin, block.location, task)

    private fun commanded(block: Block) = CommandBirths.writing(block.world.uid, block.x, block.y, block.z)

    // Every portal block joined to this one, read back: those the broken frame took with it are filed
    // on whoever broke the frame. The walk stays on the region that owns this block.
    private fun portalShaken(block: Block) {
        val by = underminerOf(block)
        val sheet = flood(block, cap = PORTAL_MAX_BLOCKS, withStart = true) {
            it.type == Material.NETHER_PORTAL && Bukkit.isOwnedByCurrentRegion(it)
        }
        for (part in sheet) defer(part, part.blockData, Cause.BLK_PORTAL_DESTROY, by, expectsDrops = false)
    }

    /**
     * Dynamite set off in place. The block goes into the primed entity in the same call, so the row is written
     * here, not read back (an explosion, a fire or a hand filed it through their own capture already). The row
     * takes away the journal's answer to who put it there, so a note is left naming whoever lit it, else who
     * put it down.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPrime(event: TNTPrimeEvent) {
        val block = event.block
        val at = positionOf(block)
        if (event.cause in PRIMED_ELSEWHERE) {
            // Primed by a fire or a blast, the entity gets no owner from the server, and where it goes off,
            // thrown about by the blasts beside it, nobody put dynamite down: a whole chain lit from one fire
            // went off as nobody's. Who set off what primed it is known now, and goes to the entity.
            val by = when (event.cause) {
                TNTPrimeEvent.PrimeCause.EXPLOSION -> event.primingEntity?.let(::whoSetOff)
                TNTPrimeEvent.PrimeCause.FIRE -> event.primingBlock?.let(::fireStartedBy)
                else -> null
            } ?: attribution.placerOrJournal(at, TNT)
            if (by != null) priming[at] = by.inferred() to System.currentTimeMillis()
            return
        }
        val log = logs.get(block.world.uid) ?: return
        val who = (event.primingEntity?.let(::firedBy) as? Player)?.witnessed()
            ?: event.primingBlock?.let { energyAt(it, energy) }
            ?: energyAt(block, energy)
            ?: attribution.placerOrJournal(at, TNT)
        val standing = block.blockData
        file(log, listOf(Site(block, standing, AIR)), Deed(Cause.BLK_TNT, who, expectsDrops = false))
        who?.noted()?.let { attribution.placed(at, standing.asString, it) }
        // The entity carries it too: dynamite lit by a redstone block in the air fell and went off where
        // nobody had put any, and the whole crater was nobody's.
        who?.let { priming[at] = it to System.currentTimeMillis() }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTntSpawn(event: EntitySpawnEvent) {
        val tnt = event.entity as? TNTPrimed ?: return
        val (by, at) = priming.remove(positionOf(tnt.location.block)) ?: return
        if (tnt.source is Player || System.currentTimeMillis() - at > PRIMING_MILLIS) return
        entities.appeared(tnt.uniqueId, by.actor, by.confidence)
    }

    // A sponge drinking the water around it: the water and the plants in it go, and the sponge turns
    // wet a moment later. Whoever put the sponge down is who the note over it names.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSponge(event: SpongeAbsorbEvent) {
        val sponge = event.block
        val by = attribution.placerAt(positionOf(sponge), sponge)
        readBack(listOf(sponge) + event.blocks.map { it.block }, by, Cause.BLK_SPONGE)
    }

    // An anvil worn by a use at it, or broken by one: the wear is set right after the event.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onAnvilWorn(event: AnvilDamagedEvent) {
        val block = event.inventory.location?.block ?: return
        readBack(listOf(block), event.view.player.witnessed())
    }

    /**
     * A golem or a wither built: the pumpkin or the last skull completes the pattern and the server
     * clears it with no physics and no event but this one, raised just before. Whoever put the last
     * block down is who the note over it names; a copper golem leaves a copper chest behind.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onConstruct(event: EntityConstructEvent) {
        val blocks = event.blocks
        if (blocks.isEmpty()) return
        val placers = blocks.map { attribution.placerAt(positionOf(it), it) }
        readBack(blocks, builderOf(placers, blocks.map(::positionOf), energy), Cause.BLK_FORM)
    }

    private fun eggJumped(from: Block, to: Block) {
        val log = logs.get(from.world.uid) ?: return
        val egg = from.blockData
        val by = touches.toucher(positionOf(from))
        val left = Site(from, egg, leftBehind(egg).asString, went = positionOf(to))
        val arrived = Site(to, to.blockData, egg.asString, payload = null)
        file(log, listOf(left), Deed(Cause.BLK_PLAYER_USE, by, expectsDrops = false), carried = listOf(arrived))
        // It may come out in the air, and falls from there.
        by?.let { attribution.placed(positionOf(to), egg.asString, it.actor) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEggFormed(event: DragonEggFormEvent) = readBack(listOf(event.block), null, Cause.BLK_FORM)

    private val travellers = ConcurrentHashMap<UUID, Pair<UUID, Long>>()

    // Canvas takes an entity through a portal on a path of its own, and this is the one event on it.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPortalAsync(event: EntityPortalAsyncEvent) {
        val player = event.entity as? Player ?: return
        travellers[event.to.uid] = player.uniqueId to System.currentTimeMillis()
    }

    /**
     * A portal lit or built on the far side of a journey. The event hands over new states while the world still
     * stands as it was, so both sides are read here; the frame a lit portal hands back unchanged is no change.
     * What the traveller's portal overwrites is filed as taken away by it. A plant where the portal goes breaks
     * off and drops, finds its position already filed and leaves the drop to this capture, so expect it here.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPortalCreate(event: PortalCreateEvent) {
        val log = logs.get(event.world.uid) ?: return
        // Canvas builds the far side of a journey with no traveller on the event; the player who last
        // stepped through a portal towards this world is who it was built for.
        val by = (event.entity as? Player)?.witnessed()
            ?: travellers[event.world.uid]?.takeIf { System.currentTimeMillis() - it.second <= TRAVEL_MILLIS }
                ?.let { Attributed(it.first) }
        val sites = event.blocks.mapNotNull { state ->
            val block = state.block
            val before = block.blockData
            val after = state.blockData.asString
            if (before.asString == after) null else Site(block, before, after)
        }
        if (sites.isNotEmpty()) file(log, sites, Deed(Cause.BLK_PORTAL_CREATE, by))
    }

    /**
     * A block the server means to destroy rather than set to air: a cactus or sugar cane removes itself from a
     * scheduled tick, after the tick's read-back found it standing, raising none of the events above. What a
     * capture of its own already filed is refused by the read-back: a position already waiting takes no second
     * row, nor one whose newest row already runs between these two states.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDestroy(event: BlockDestroyEvent) {
        val block = event.block
        if (commanded(block)) return
        val by = underminerOf(block)
        // The drops follow inside this call, while the support's read-back may still hold the position.
        val drops = !readBacks.settled(positionOf(block))
        defer(block, block.blockData, Cause.BLK_FADE, by, expectsDrops = false)
        if (drops) dropsOf(block, Cause.BLK_FADE, by)
    }

    // Everything an explosion took away, plus the positions the exploding block itself vacated before
    // the event was raised. One submit, so every position of one explosion shares an event id.
    private fun explode(blocks: List<Block>, cause: Cause, by: Attributed?, extra: List<Site> = emptyList()) {
        val hit = withOtherHalves(blocks)
        val world = hit.firstOrNull()?.world?.uid ?: extra.firstOrNull()?.at?.world ?: return
        val log = logs.get(world) ?: return
        // An explosion writes plain air over every position it clears, whatever the block was standing
        // in, so the after side is not derived from the fluid the way a break's is.
        val sites = hit.map { block -> cargoOf(block)?.let { Site(block, it, AIR, payload = null) } ?: Site(block, block.blockData, AIR) }
        file(log, sites + extra, Deed(cause, by, dropReach = craterReach(hit)))
    }

    private fun sitesOf(blocks: List<BlockState>) = blocks.map { snapshot ->
        val block = snapshot.block
        Site(block, block.blockData, snapshot.blockData.asString)
    }

    private fun grew(sites: List<Site>, cause: Cause, by: Attributed?, timestamp: Long = System.currentTimeMillis()) {
        val log = sites.firstOrNull()?.let { logs.get(it.at.world) } ?: return
        file(log, sites, Deed(cause, by, timestamp))
    }

    private fun changed(block: Block, before: BlockData, after: String, cause: Cause, by: Attributed?) {
        val log = logs.get(block.world.uid) ?: return
        file(log, listOf(Site(block, before, after)), Deed(cause, by))
    }

    /**
     * Everything is read while the event runs: the piston raises it before touching anything, and a tick later
     * every emptied position is air. Whoever fired it is who the energy around it names; nobody else is asked,
     * since the player who last touched the piston is not behind every block the redstone shifts afterwards.
     */
    private fun piston(base: Block, moving: List<Block>, cause: Cause, extending: Boolean) {
        val world = base.world.uid
        if (logs.get(world) == null) return
        val data = base.blockData
        // A retracting sticky piston is already the moving block here, and that block carries the
        // facing and the stickiness of the piston it stands for.
        val notch = (data as? Directional)?.facing?.let(CraftBlock::blockFaceToNotch) ?: return
        val facing = CraftBlock.notchToBlockFace(notch)
        val sticky = base.type == Material.STICKY_PISTON ||
            (data as? TechnicalPiston)?.type == TechnicalPiston.Type.STICKY
        val step = if (extending) facing else facing.oppositeFace
        // A move that breaks something is filed every time: the same block is not there to break twice.
        val breaks = moving.any { pistonDestroys(it.blockData) }
        val (emptied, filled) = pistonSites(moving, step)
        val head = base.getRelative(facing)
        if (extending) {
            filled += Site(head, AIR_DATA, pistonHead(notch, sticky).asString, payload = null)
        } else {
            // A retract that pulls a block takes its own head away before it says anything, and that
            // position is spoken for by what arrives in it; one that pulls nothing loses it here.
            val standing = head.blockData
            if (standing is PistonHead) emptied += Site(head, standing, AIR)
        }
        filled += Site(
            base,
            pistonBase(notch, sticky, extended = !extending),
            pistonBase(notch, sticky, extended = extending).asString,
            payload = null,
        )
        val by = energyAt(base, energy)
        val at = positionOf(base)
        by?.let { energy.note(at, it) }
        val timestamp = System.currentTimeMillis()
        val idle = moving.isEmpty()
        val move = if (breaks) null else pistonMove(cause, emptied + filled, by)
        val writes = pistonCycles.move(at, extending, idle, move) {
            logs.get(world)?.let { file(it, emptied, Deed(cause, by, timestamp), carried = filled) }
        }
        for (write in writes) write()
    }

    /**
     * A falling block, which is a movement with a flight in the middle of it. The two ends are separate
     * events and no positional state survives between them, so what the position it left is holding
     * travels under the entity's own id and is handed over where it lands.
     */
    private fun fell(event: EntityChangeBlockEvent, entity: FallingBlock) {
        val block = event.block
        val log = logs.get(block.world.uid) ?: return
        val carried = entity.blockData.asString
        val becomes = event.blockData.asString
        // Which half of the fall this is. A block breaking loose leaves behind whatever it was standing in;
        // a block landing puts down the very state it has been carrying, so the two halves are told apart
        // by what the position is about to become rather than by anything about the entity.
        if (carried != becomes) brokeLoose(log, block, entity, carried, becomes) else touchedDown(log, block, entity, carried)
    }

    private fun brokeLoose(log: BlockLog, block: Block, entity: FallingBlock, carried: String, becomes: String) {
        val at = positionOf(block)
        val timestamp = System.currentTimeMillis()
        // Who took away what was holding it up, worked out here and kept under the entity: by the
        // time it lands, the position it left holds whatever has moved in behind it.
        val by = attribution.droppedBy(at, carried)
        val falling = Falling(at, carried, by, takeHeldForm(at, carried))
        attribution.tookOff(entity.uniqueId, falling)
        carryFall(entity, falling)
        val site = Site(block, block.blockData, becomes)
        file(log, emptyList(), Deed(Cause.BLK_FALL_START, by, timestamp), carried = listOf(site))
        // A column comes down one block at a time, and each take-off is what the block above it
        // finds: without a note here the chain would be attributed at its first step only.
        noteRemoval(at, carried, becomes, by.noted())
    }

    private fun touchedDown(log: BlockLog, block: Block, entity: FallingBlock, carried: String) {
        val at = positionOf(block)
        val timestamp = System.currentTimeMillis()
        val flight = flightOf(entity)
        val by = flight?.by
        val was = block.blockData
        val left = leftBehind(was)
        // Two rows in one position: whatever the landing replaced gives way, and the block that came
        // down arrives over it. A landing in air writes only the second, the first changing nothing.
        file(
            log,
            listOf(Site(block, was, left.asString)),
            Deed(Cause.BLK_FALL_LAND, by, timestamp),
            carried = listOf(Site(block, left, carried, payload = null)),
        )
        // It was put here: powder that hardens in somebody's old pool is on whoever dropped it.
        by.noted()?.let { attribution.placed(at, carried, it) }
        // A flight nobody watched take off — one a plugin dropped, one already in the air when this was
        // enabled — hands over nothing, and the position it came from is not this event's to name.
        val flown = flight ?: return
        val form = flown.form ?: return
        // An anvil chips on the way down, and what lands is another item than what took off.
        val arrived = shellForm(carried)?.takeIf { itemTypeIdOf(it) != itemTypeIdOf(form) }
        placed.setFormAt(at, arrived ?: form)
        val turned = arrived?.let { tookOver(at, form, it, Cause.BLK_FALL_LAND, by, timestamp) }.orEmpty()
        sink(listOf(moved(flown.from, at, form, Cause.BLK_FALL_LAND, by, timestamp)) + turned)
    }

    // What a position was holding, taken away from it as the block leaves: the block is not there any
    // more, and a note left behind would be given back to whatever stands there next. Read at the
    // moment of leaving and not later, or a block that moves in while this one is away has its own
    // note read and cleared instead.
    private fun takeHeldForm(at: WorldBlock, state: String): ByteArray? {
        val remembered = placed.takeFormAt(at)
        return gaveBack(remembered, shellForm(state))
    }

    /**
     * Every position of one change: one submit (shared event id) and one round trip to the placed-form table.
     * A wither clears thousands of positions in one event, and a read and a delete apiece would be thousands
     * of JNI trips on the thread ticking the region.
     */
    private fun file(
        log: BlockLog,
        sites: List<Site>,
        deed: Deed,
        // Positions of the same event whose item side belongs to somebody else: what arrives in a
        // position is spoken for at the other end of the movement that brought it, and what leaves in
        // the hands of a falling block is spoken for where the block lands.
        carried: List<Site> = emptyList(),
    ) {
        val gone = fileRows(log, sites, deed, carried)
        if (gone.isEmpty()) return
        awaitDrops(gone, deed)
        noteGone(gone, deed.by.noted())
        handOverForms(gone, deed)
    }

    // Returns the positions among `sites` whose block went away: theirs is the item side of the change.
    private fun fileRows(log: BlockLog, sites: List<Site>, deed: Deed, carried: List<Site>): List<Site> {
        val real = sites.filter { unfiled(it) && !commanded(it.block) }
        val rows = real + carried.filter { unfiled(it) && !commanded(it.block) }
        for (site in rows) shapeFirst(log, site.at, site.block, site.before)
        log.submit(rows.map { row(it, deed.cause, deed.by, deed.timestamp) })
        for (site in rows) readBacks.filed(site.at, site.beforeState, site.after)
        return real.filter { wentAway(it.beforeState, it.after) }
    }

    // A block that moved carries itself to the position it arrived in and drops nothing on the way,
    // and a position that was empty broke nothing: what stands there now arrived, and packing it
    // up as though it had been broken would empty a shulker box a dispenser has just put down.
    private fun awaitDrops(gone: List<Site>, deed: Deed) {
        for (site in gone) {
            if (site.went != null || !deed.expectsDrops || emptied(site.beforeState)) continue
            dropsOf(site.block, deed.cause, deed.by, packBox(site, deed.by, deed.timestamp), deed.dropReach)
        }
    }

    private fun noteGone(gone: List<Site>, actor: UUID?) {
        for (site in gone) {
            noteRemoval(site.at, site.beforeState, site.after, actor)
            actor?.let { attribution.felledBy(site.block, it) }
        }
    }

    // The note saying what a position took over is cleared wherever the block it was written about
    // stopped standing there: left behind, it answers for a block that is not the one there.
    // A position that was empty released nothing, and a form noted there now belongs to whatever
    // was just put in it: a dispenser's shulker box notes its form in the same tick this runs.
    private fun handOverForms(gone: List<Site>, deed: Deed) {
        val releasing = gone.filter { !emptied(it.beforeState) }
        if (releasing.isEmpty()) return
        val positions = releasing.map { it.at }
        val remembered = placed.takeFormsAt(positions)
        val transaction = releasing.flatMap { released(it, remembered[it.at], deed.cause, deed.by, deed.timestamp) }
        if (transaction.isEmpty()) return
        // A position that took another block on is holding that one now, and that is what a break
        // there has to give back, so the note follows the position rather than staying cleared.
        for (posting in transaction) {
            val at = posting.to as? WorldBlock ?: continue
            placed.setFormAt(at, posting.form)
        }
        sink(transaction)
    }

    /**
     * A shulker box a piston or an explosion breaks keeps its contents inside the item. They are filed into
     * the box's own name as a hand's break files them, or they stay booked to an empty position and come back
     * as births nobody explains.
     */
    private fun packBox(site: Site, by: Attributed?, timestamp: Long): UUID? {
        val box = site.block.getState(false) as? ShulkerBox ?: return null
        val packed = ArrayList<Transfer>()
        val owner = packShulker(owners, site.block, box) { slot, owner, item ->
            val encoded = codec.encode(item)
            packed += Transfer(
                cause = Cause.CONTAINER_BREAK_PACK,
                from = containerAt(site.block, slot),
                to = Nested(owner, slot),
                key = encoded.key,
                qty = encoded.count,
                timestamp = timestamp,
                actor = by.culprit(),
            )
        }
        if (packed.isNotEmpty()) sink(packed)
        return owner
    }

    // A change worth a row: one that changes something, and one the journal has not already been told
    // about this tick. Two captures reach one position — a piston clears the position it moved a block
    // out of and the physics behind it reads the same air — and the second row would declare as old
    // what the first had just made new.
    private fun unfiled(site: Site): Boolean {
        val before = site.beforeState
        return handMade(before, site.after) && !readBacks.wasFiled(site.at, before, site.after)
    }

    private fun row(site: Site, cause: Cause, by: Attributed?, timestamp: Long, payloadAfter: ByteArray? = null) = BlockChange(
        x = site.at.x,
        y = site.at.y,
        z = site.at.z,
        before = site.beforeState,
        after = site.after,
        cause = cause,
        timestamp = timestamp,
        confidence = by?.confidence ?: Confidence.FACT,
        // The row is written whether or not anybody can be named: an unfound culprit is no reason to
        // leave a hole in the history of the position.
        actor = by?.actor,
        payloadBefore = site.payload,
        payloadAfter = payloadAfter,
    )

    // What the position owes: handed to the position the block moved to where it moved, written off
    // where it emptied, and exchanged for the block that stands there now where that block has an item
    // form of its own. Refused either way where the position is one half of a block whose form was
    // remembered in the other.
    internal fun released(site: Site, remembered: ByteArray?, cause: Cause, by: Attributed?, timestamp: Long): List<Transfer> {
        val held = heldForm(remembered, codec.shellOf(site.before), partnerFace(site.before) != null)
            ?: return emptyList()
        site.went?.let { return listOf(moved(site.at, it, held, cause, by, timestamp)) }
        if (emptied(site.after)) return listOf(moved(site.at, Void, held, cause, by, timestamp))
        val taken = shellForm(site.after) ?: return emptyList()
        // A vine tip that turned into stem under the next one is the same vine: taken over by itself it
        // would be a mutation of nothing, and the name it was put down under has to stay with it.
        if (itemTypeIdOf(held) == itemTypeIdOf(taken)) {
            remembered?.let { placed.setFormAt(site.at, it) }
            return emptyList()
        }
        return tookOver(site.at, held, taken, cause, by, timestamp)
    }

    // The state the position ends up in is taken from what was observed rather than derived: fire
    // spreading leaves fire standing there, and a note naming air would break the chain at its first step. One that
    // names nobody is kept too, or what falls next would be on whoever dug there before, or put it up. Not where nothing
    // stood: water run into the hole did not take away what had been dug out of it.
    private fun noteRemoval(at: WorldBlock, before: String, after: String, actor: UUID?) {
        if (actor != null || !emptied(before)) attribution.removed(at, actor)
        actor?.let { attribution.placed(at, after, it) }
    }

    /**
     * The drops of a block broken by something other than a hand, expected under its position; a couple of
     * ticks on, once they have spawned, the position says which items they were. A rollback
     * that puts the block back takes those back from whoever picked them up.
     */
    private fun dropsOf(block: Block, cause: Cause, by: Attributed?, boxOwner: UUID? = null, reach: Double = SPAWN_REACH) {
        val at = positionOf(block)
        // After the block's own row was read: a rollback puts it back with its loot still to be rolled.
        rolledAhead(block, codec, by.culprit(), sink)?.shut(standing = null)
        expectDrops(origins, codec, block, cause, by.culprit(), boxOwner, reach, tag = at)
        if (!plugin.isEnabled) return
        plugin.server.regionScheduler.runDelayed(plugin, block.location, {
            val drops = origins.droppedFor(at)
            if (drops.isEmpty()) return@runDelayed
            logs.get(block.world.uid)?.submit(
                EntityChange(
                    at.x, at.y, at.z, EntityKind.DROPPED, cause, "minecraft:item", drops.first(),
                    confidence = by?.confidence ?: Confidence.FACT, actor = by.culprit(), drops = drops,
                ),
            )
        }, DROPS_SETTLE_TICKS)
    }

    // The read has to happen on the region that owns the block, and this is queued rather than run
    // inline, so it lands at the start of that region's next tick with the tick that raised the event
    // already finished.
    private fun defer(block: Block, before: BlockData, cause: Cause, by: Attributed?, expectsDrops: Boolean = true) {
        // A task queued against a plugin already on its way down is refused outright, and an event can
        // still reach a handler while the server is taking the plugin apart.
        if (!plugin.isEnabled || commanded(block)) return
        val at = positionOf(block)
        if (!readBacks.claim(at)) return
        logs.get(block.world.uid)?.let { shapeFirst(it, at, block, before) }
        // The time of the event, not of the read: the change happened in the tick that raised it, and
        // a position whose rows are out of order stops answering what stands in it.
        val timestamp = System.currentTimeMillis()
        val payload = payloadAt(block)
        // Here and not in the read-back: the items are already in the world by then, and a note that
        // arrives after the spawn it explains is a note nobody can claim.
        if (expectsDrops) dropsOf(block, cause, by)
        // The log is still standing here, and by the read-back it is not.
        by.noted()?.let {
            attribution.givingWay(block, it)
            attribution.felledBy(block, it)
        }
        onRegionOf(block) {
            readBacks.done(at)
            val now = block.blockData.asString
            if (!wentAway(before.asString, now)) return@onRegionOf
            val log = logs.get(block.world.uid) ?: return@onRegionOf
            if (alreadyFiled(at, before.asString, now)) return@onRegionOf
            val site = Site(block, before, now, payload)
            log.submit(row(site, cause, by, timestamp))
            noteRemoval(at, before.asString, now, by.noted())
            // A tick has passed, and a position something has since been put into is no longer this
            // read's to speak for: the note standing there was written by whoever filled it, and
            // clearing it would cost that block its form when it is broken in turn.
            if (!emptied(now)) return@onRegionOf
            val remembered = placed.takeFormAt(at)
            released(site, remembered, cause, by, timestamp).takeIf { it.isNotEmpty() }?.let { sink(it) }
        }
    }

    /**
     * A block an explosion takes also gets a physics update for that removal, and its own break wrote the row
     * a moment earlier: a newest row already running from this state to that one is this same change.
     */
    private fun alreadyFiled(at: WorldBlock, before: String, after: String): Boolean =
        readBacks.settled(at) || readBacks.rowFiled(at, before, after)

    // Who stands behind an entity that changed a block: the shooter of an arrow, a trident or a thrown
    // potion, whoever steers a boat, whoever a bolt answers to, and otherwise whoever brought the entity
    // into the world.
    private fun behindChange(entity: Entity): Attributed? {
        litBy(entity)?.let { return it.witnessed() }
        (entity as? LightningStrike)?.let { return boltBy(it, entities::summonerOf) }
        (entity as? Vehicle)?.passengers?.firstOrNull { it is Player }?.let { return it.witnessed() }
        return entities.summonerOf(firedBy(entity))
    }

    private fun chestPartnerOf(block: Block): Block? {
        val craft = block as CraftBlock
        val at = connectedChestPos(craft.position, craft.blockState) ?: return null
        return block.world.getBlockAt(at.x, at.y, at.z)
    }

    private fun whoSetOff(source: Entity): Attributed? {
        litBy(source)?.let { return it.witnessed() }
        // Where the dynamite came from, noted when it was primed; a wither nobody lit was still built by
        // somebody, and the explosion it opens with is the first thing it does.
        entities.summonerOf(firedBy(source))?.let { return it }
        // Only a block that stood somewhere can be asked about, and of the entities that explode only
        // dynamite was one. A guess by where it went off, which a blast beside it may have thrown it from.
        if (source.type == EntityType.TNT) {
            attribution.placerOrJournal(positionOf(source.location.block), TNT)?.let { return it }
        }
        return aggroOf(source)
    }

    private fun shellForm(state: String) = codec.shellOf(blockBehind(state))

    // A change the server is capturing rather than applying is one it will report again, in full, in
    // the event that closes the capture.
    private fun capturing(block: Block) = (block.world as CraftWorld).handle.currentWorldData?.captureBlockStates == true

    internal companion object {
        const val TNT = "minecraft:tnt"
    }
}
