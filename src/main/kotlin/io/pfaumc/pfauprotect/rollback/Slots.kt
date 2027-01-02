package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.capture.block.Standing
import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.block.pagePayload
import io.pfaumc.pfauprotect.capture.block.slotsPayload
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.storage.ItemKey
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.util.ProblemReporter
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.ChiseledBookShelfBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.CampfireBlockEntity
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import net.minecraft.world.level.block.entity.LecternBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.level.storage.TagValueInput
import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs
import net.minecraft.world.Container as NmsContainer
import net.minecraft.world.item.ItemStack as NmsItemStack

// How long a campfire cooks what is put back on it: what every vanilla campfire recipe takes.
private const val CAMPFIRE_COOK_TICKS = 600

/**
 * A block's item slots, as capture reads them and a rollback puts things into them and takes them out. A
 * container is its own; a lectern keeps its book behind a container of its own, which sets the book and the
 * lectern's state together; a campfire keeps its food in a list no container wraps, one item a slot. The
 * item plane books all of them to the block as `Container` slots.
 */
internal interface Slots {
    val size: Int

    /** Those only what lay in them goes back to: a crafter's that go off. */
    val shut: Set<Int> get() = emptySet()
    fun get(slot: Int): NmsItemStack
    fun set(slot: Int, stack: NmsItemStack)
    fun canPlace(slot: Int, stack: NmsItemStack): Boolean
    fun room(stack: NmsItemStack): Int
    fun changed()

    /** How many more of the [stack] a slot takes. The [own] one held it once; any other has to take it. */
    fun roomIn(slot: Int, stack: NmsItemStack, own: Boolean): Int {
        if (!own && slot in shut) return 0
        val here = get(slot)
        val fits = if (here.isEmpty) own || canPlace(slot, stack) else NmsItemStack.isSameItemSameComponents(here, stack)
        return if (fits) maxOf(room(stack) - here.count, 0) else 0
    }
}

internal class ContainerSlots(private val container: NmsContainer, override val shut: Set<Int> = emptySet()) : Slots {
    override val size: Int get() = container.containerSize
    override fun get(slot: Int): NmsItemStack = container.getItem(slot)
    override fun set(slot: Int, stack: NmsItemStack) = container.setItem(slot, stack)
    override fun canPlace(slot: Int, stack: NmsItemStack) = container.canPlaceItem(slot, stack)
    override fun room(stack: NmsItemStack) = minOf(stack.maxStackSize, container.getMaxStackSize(stack))
    override fun changed() = container.setChanged()
}

internal class CampfireSlots(private val campfire: CampfireBlockEntity) : Slots {
    override val size: Int get() = campfire.items.size
    override fun get(slot: Int): NmsItemStack = campfire.items[slot]
    override fun set(slot: Int, stack: NmsItemStack) {
        campfire.items[slot] = stack
        campfire.cookingProgress[slot] = 0
        campfire.cookingTime[slot] = CAMPFIRE_COOK_TICKS
    }
    override fun canPlace(slot: Int, stack: NmsItemStack) = true
    override fun room(stack: NmsItemStack) = 1
    override fun changed() {
        campfire.setChanged()
        campfire.level?.sendBlockUpdated(campfire.blockPos, campfire.blockState, campfire.blockState, Block.UPDATE_ALL)
    }
}

internal fun slotsOf(entity: BlockEntity?, shut: Set<Int> = emptySet()): Slots? = when (entity) {
    is NmsContainer -> ContainerSlots(entity, shut)
    is LecternBlockEntity -> ContainerSlots(entity.bookAccess)
    is CampfireBlockEntity -> CampfireSlots(entity)
    else -> null
}

/**
 * What the chest halves among [put] need to stand as a pair again. Each half is put back from its own rows, and
 * the plan may hold only one of them: a radius that takes in one half, a filter or a later change that keeps the
 * other where it stands, left single by the break. Nothing else reshapes them, in the world or in a preview. A half
 * that names a partner which is no half of it is drawn so and taken apart at the next update. So a single chest it can
 * join becomes its other half, whichever of the two is among [put], and with none it is single itself. Two chests put
 * side by side as singles name no partner and stay as they are.
 */
internal fun pairChests(
    put: Collection<BlockPos>,
    stateAt: (BlockPos) -> BlockState,
    reachable: (BlockPos) -> Boolean,
): Map<BlockPos, BlockState> {
    val fixes = LinkedHashMap<BlockPos, BlockState>()
    fun partnerOf(pos: BlockPos, state: BlockState): BlockPos? {
        val half = state.block is ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
        return if (half) ChestBlock.getConnectedBlockPos(pos, state) else null
    }
    // And the halves beside that name one of them.
    val halves = put + put.flatMap { pos ->
        Direction.Plane.HORIZONTAL.map(pos::relative).filter { reachable(it) && partnerOf(it, stateAt(it)) == pos }
    }
    for (pos in halves) {
        val state = fixes[pos] ?: stateAt(pos)
        val at = partnerOf(pos, state) ?: continue
        if (reachable(at)) {
            val partner = fixes[at] ?: stateAt(at)
            val other = state.getValue(ChestBlock.TYPE).opposite
            when (joiningTypeOf(state, partner)) {
                other -> Unit
                ChestType.SINGLE -> fixes[at] = partner.setValue(ChestBlock.TYPE, other)
                else -> fixes[pos] = state.setValue(ChestBlock.TYPE, ChestType.SINGLE)
            }
        }
    }
    return fixes
}

// Which half [partner] is, or null for no chest [state] can join.
private fun joiningTypeOf(state: BlockState, partner: BlockState): ChestType? {
    val joins = partner.block is ChestBlock && (state.block as ChestBlock).chestCanConnectTo(partner) &&
        partner.getValue(ChestBlock.FACING) == state.getValue(ChestBlock.FACING)
    return if (joins) partner.getValue(ChestBlock.TYPE) else null
}

/**
 * Puts back (`qty` above zero) or takes out (below zero) one slot posting: in its own slot first, then
 * wherever else in the same block the item fits or is found. Returns how much of it moved; the rest was not there.
 * A posting is given back or not as a whole: one there is no room for is left for the next rollback, or what did not fit
 * would never be.
 */
internal fun putBack(slots: Slots, slot: Int, template: NmsItemStack, qty: Int, same: (NmsItemStack) -> Boolean): Int {
    val order = listOf(slot).filter { it < slots.size } + (0 until slots.size).filter { it != slot }
    if (qty > 0 && order.sumOf { slots.roomIn(it, template, own = it == slot) } < qty) return 0
    var left = abs(qty)
    for (i in order) {
        if (left == 0) break
        left -= if (qty > 0) putIn(slots, i, template, left, own = i == slot) else takeOut(slots, i, left, same)
    }
    slots.changed()
    return abs(qty) - left
}

private fun putIn(slots: Slots, i: Int, template: NmsItemStack, want: Int, own: Boolean): Int {
    val here = slots.get(i)
    val n = minOf(want, slots.roomIn(i, template, own))
    if (n == 0) return 0
    slots.set(i, (if (here.isEmpty) template else here).copyWithCount(here.count + n))
    return n
}

private fun takeOut(slots: Slots, i: Int, want: Int, same: (NmsItemStack) -> Boolean): Int {
    val here = slots.get(i)
    if (here.isEmpty || !same(here)) return 0
    val n = minOf(want, here.count)
    slots.set(i, if (n == here.count) NmsItemStack.EMPTY else here.copyWithCount(here.count - n))
    return n
}

/** The shelf's state with each slot marked occupied exactly when its block entity holds a book there. */
internal fun shelfState(state: BlockState, shelf: NmsContainer): BlockState = ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES.withIndex()
    .fold(state) { acc, (slot, property) -> acc.setValue(property, !shelf.getItem(slot).isEmpty) }

/**
 * What a block with slots keeps through its tag being loaded, before its postings are given back: all it holds, as what is
 * nobody's the postings speak of is somebody else's. Null where it has a table to roll its loot from, or is to have it back:
 * one that [PositionPlan.stayed] had its loot already, and in another put in its place somebody else may keep things.
 */
internal fun leftIn(entity: BlockEntity, tag: ByteArray?, plan: PositionPlan, contents: List<Pair<ItemKey, Int>?>?): List<NmsItemStack>? {
    val slots = slotsOf(entity)?.takeUnless { lootWaits(entity) } ?: return null
    return if (plan.unrolls(tag, contents)) null else List(slots.size) { slots.get(it).copy() }
}

/**
 * What a hand sets a block to that is in no posting and no state: the [page] a lectern lies open at, the slots a crafter
 * has [disabled].
 */
internal data class Setting(val page: Int?, val disabled: List<Int>?) {
    /** A slot of a crafter that holds something stays on, as it does under a player's hand. */
    fun putOn(entity: BlockEntity?, registries: HolderLookup.Provider) = when (entity) {
        is LecternBlockEntity -> page?.let { openAt(entity, it, registries) }
        is CrafterBlockEntity -> disabled?.let { for (slot in 0 until entity.containerSize) entity.setSlotState(slot, slot !in it) }
        else -> null
    }

    fun without(slots: Set<Int>) = if (slots.isEmpty()) this else copy(disabled = disabled.orEmpty() - slots)

    companion object {
        fun of(payload: ByteArray?): Setting? {
            val tag = payload?.let(::nbtOf) ?: return null
            val disabled = tag.getIntArray("disabled_slots").getOrNull()?.toList()
            return Setting(pageOf(payload), disabled).takeUnless { it.page == null && disabled == null }
        }
    }
}

// Put back alone, a page is written as a turn is and a crafter's slots as a switch is: the whole tag would keep a copy of the
// book or the items in the journal.
internal fun Standing.bySetting(): Standing {
    val tag = payload?.let(::nbtOf) ?: return this
    val setting = Setting.of(payload) ?: return this
    return Standing(state, setting.page?.let(::pagePayload) ?: slotsPayload(tag, setting.disabled.orEmpty()), contents)
}

// A turned page's tag names no book: loaded, it would take the one lying there. `openAt` turns the page.
internal fun loads(entity: BlockEntity, tag: CompoundTag, replaced: Boolean): Boolean =
    entity !is LecternBlockEntity || replaced && tag.contains("Book")

/** Opens the book on a lectern at a page through its tag: `setPage` would send out the signal of a page turned by hand. */
internal fun openAt(lectern: LecternBlockEntity, page: Int, registries: HolderLookup.Provider) {
    if (!lectern.hasBook()) return
    val tag = lectern.saveWithFullMetadata(registries).apply { putInt("Page", page) }
    lectern.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registries, tag))
    lectern.setChanged()
}
