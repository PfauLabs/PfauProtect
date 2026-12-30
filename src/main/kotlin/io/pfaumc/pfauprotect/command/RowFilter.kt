package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.capture.block.potted
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private const val VANILLA_NAMESPACE = "minecraft"

// What a rollback leaves: earlier rollbacks and a purge's opening balances unless they are named, and always the rows that only
// say what was in a slot when it was first read. Undone, these would empty a chest filled long before.
private val NOT_DONE_THEN = setOf(Cause.ROLLBACK, Cause.PURGE_OPENING, Cause.INVENTORY_LOAD)

// Every item, block and entity by its bare name: an `exclude:` word is read as one of these before it is read as an action.
internal val THING_NAMES: Set<String> by lazy {
    listOf(BuiltInRegistries.ITEM, BuiltInRegistries.BLOCK, BuiltInRegistries.ENTITY_TYPE)
        .flatMapTo(HashSet()) { registry -> registry.keySet().filter { it.namespace == VANILLA_NAMESPACE }.map { it.path } }
}

/** Whether an `exclude:` word names an item, a block or an entity: of this game, or one the ledger has rows of. */
internal fun namesThing(ledger: RocksItemLog, word: String): Boolean {
    val name = normalizeItem(word)
    val id = Identifier.tryParse(name) ?: return false
    return listOf(BuiltInRegistries.ITEM, BuiltInRegistries.BLOCK, BuiltInRegistries.ENTITY_TYPE).any { it.containsKey(id) } ||
        ledger.registries.lookupKey(RegistryNamespace.ITEM_TYPE, name) != null ||
        ledger.registries.idsWhere(RegistryNamespace.BLOCK_STATE) { blockNameOf(it) == name }.isNotEmpty()
}

// The crafting grid is the player's entity slot, which is also a projectile's or a frame's, hence the isPlayer check.
private fun handsOf(holder: Holder, isPlayer: (UUID) -> Boolean): UUID? = when (holder) {
    is PlayerInv -> holder.uuid
    is PlayerEquip -> holder.uuid
    is PlayerCursor -> holder.uuid
    is EntitySlot -> holder.uuid.takeIf(isPlayer)
    else -> null
}

internal fun crosses(entry: LedgerEntry, crossing: Crossing, isPlayer: (UUID) -> Boolean): Boolean {
    if (entry.cause == Cause.BLOCK_PLACE || entry.cause == Cause.PURGE_OPENING || entry.kind == Kind.MUTATE) return false
    val (from, to) = if (entry.qty > 0) entry.counterparty to entry.holder else entry.holder to entry.counterparty
    val mine = handsOf(from, isPlayer)
    val yours = handsOf(to, isPlayer)
    // Items moved into a bundle or shulker inside an inventory never left the hands.
    val nested = from is Nested || to is Nested
    return !nested && crossing.accepts(if (mine != null) to else from) && crossing.goes(mine, yours)
}

internal val BOXED = setOf(
    Cause.CURSOR_PLACE, Cause.CURSOR_TAKE, Cause.CURSOR_SWAP, Cause.QUICK_MOVE, Cause.HOTBAR_SWAP, Cause.OFFHAND_SWAP,
    Cause.COLLECT_ALL, Cause.QUICK_CRAFT_DISTRIBUTE, Cause.CONTAINER_ADD, Cause.CONTAINER_REMOVE,
)

/** Which way a window click took the item between a player's hands and a container: true put in, false out, null otherwise. */
internal fun boxedInto(entry: LedgerEntry): Boolean? {
    if (entry.cause !in BOXED) return null
    val (from, to) = if (entry.qty > 0) entry.counterparty to entry.holder else entry.holder to entry.counterparty
    val (giver, taker) = handsOf(from) { false } to handsOf(to) { false }

    // A cart's, a boat's or a donkey's slots are a container's as well; the hand's own are its crafting grid.
    fun Holder.boxBeside(hand: UUID) = this is Container || this is EntitySlot && uuid != hand
    return when {
        giver != null && to.boxBeside(giver) -> true
        taker != null && from.boxBeside(taker) -> false
        else -> null
    }
}

// Put by hand into a block that keeps it: a shelf, a jukebox, a lectern. Its line says so in words of its own, while the
// taking out is a withdrawal like any other.
internal val KEPT = setOf(Cause.ITEM_INTO_SINGLE_BLOCK, Cause.RECORD_INTO_JUKEBOX, Cause.BOOK_ONTO_LECTERN)

/** [boxedInto] for the filters, with what was put into a block that keeps it. */
internal fun deposited(entry: LedgerEntry): Boolean? {
    val to = if (entry.qty > 0) entry.holder else entry.counterparty
    // Glowstone in an anchor is used up and goes nowhere.
    return if (entry.cause in KEPT && to is Container) true else boxedInto(entry)
}

internal fun playerOf(holder: Holder): UUID? = (holder as? PlayerHolder)?.uuid

// Breaking a block writes the breaker only as the actor, so a filter reading the two ends alone hides exactly those rows.
internal fun namesUser(entry: LedgerEntry, users: Set<UUID>): Boolean =
    playerOf(entry.holder) in users || playerOf(entry.counterparty) in users || entry.actor in users

internal fun normalizeItem(name: String): String = if (name.contains(':')) name.lowercase() else "$VANILLA_NAMESPACE:${name.lowercase()}"

internal fun itemKey(ledger: RocksItemLog, itemFormId: Long): String? {
    val form = ledger.form(itemFormId) ?: return null
    return ledger.registries.keyOf(RegistryNamespace.ITEM_TYPE, itemTypeIdOf(form))
}

// Only the block itself is shown: the properties the registry keeps are what restores a row, and noise in a list.
internal fun stateName(ledger: RocksItemLog, id: Int): String = blockNameOf(stateOf(ledger, id))

internal fun stateOf(ledger: RocksItemLog, id: Int): String =
    ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, id) ?: "block state $id"

/** What a filter asks of others: whether an id is a player's, and who hung the frame of a row, null where no row tells. */
internal class Known(val isPlayer: (UUID) -> Boolean = { false }, private val hungBy: (EntityRow) -> UUID? = { null }) {
    // A frame's story is walked once, however often its item went.
    private val hung = ConcurrentHashMap<UUID, Optional<UUID>>()

    /** Out of a frame somebody else had hung. One nobody is known to have hung may be the taker's own. */
    fun stolen(row: EntityRow): Boolean = row.actor != null &&
        hung.computeIfAbsent(row.uuid) { Optional.ofNullable(hungBy(row)) }.map { it != row.actor }.orElse(false)
}

// A rollback reads `user:` as what they did, never as standing near it, and leaves alone the rows of [NOT_DONE_THEN]: of its
// own kind, as a narrower rollback would undo the first.
internal class RowFilter(
    private val ledger: RocksItemLog,
    query: LookupQuery,
    // `user:`, a group for each of its `,` elements: a row is kept when it names every player of one.
    private val users: List<Set<UUID>> = emptyList(),
    excludedPlayers: Map<String, UUID> = emptyMap(),
    private val rollback: Boolean = false,
    private val known: Known = Known(),
) {
    internal val namesUsers: Boolean get() = users.isNotEmpty()
    internal fun names(player: UUID): Boolean = users.any { player in it }
    internal val players: Set<UUID> get() = users.flatMapTo(HashSet()) { it }
    private val causes = query.causes
    private val kinds = query.kinds
    private val all = query.all
    private val amount = query.amount
    internal val event = query.event?.id

    /** Whether earlier rollbacks are asked for by name, to be undone in their turn. */
    internal val keepsRollbacks: Boolean get() = causes?.contains(Cause.ROLLBACK) ?: !rollback

    // Needed only when a group joins actions with `&` or names a crossing or a click direction; otherwise `causes` and `kinds` say it all.
    private val actions = query.actions.map { group -> allOf(group).mapNotNull { Action.of(it) } }
        .takeIf { groups -> groups.any { it.size > 1 || it.any { action -> action.crossing != null || action.boxed.isNotEmpty() } } }
    private val included = query.included.map { group -> allOf(group).map(::normalizeItem) }
    private val excluded = query.excluded.map { group ->
        allOf(group).map { word ->
            val player = excludedPlayers[word.lowercase()]
            Word(player, normalizeItem(word), Action.of(word).takeIf { player == null && word.lowercase() !in THING_NAMES })
        }
    }

    // Only `about` narrows a row beyond its cause: most reads ask nothing more of it, and it is asked of every row they walk.
    private val plain = users.isEmpty() && actions == null && included.isEmpty() && excluded.isEmpty()

    // A word of `exclude:`: a player when one goes by it, else an item or block, and an action only when it names neither:
    // `e:tnt` must not drop every explosion from a rollback, `e:explosion` asks for that by a name nothing else has.
    private class Word(val player: UUID?, val item: String, val action: Action?)

    // `names` gets the whole group too: an entity row names the entity only beside the one who did it.
    private class Seen(val items: Set<String?>, val acts: (Action) -> Boolean, val names: (UUID, Collection<UUID>) -> Boolean)

    /** [withRow]: it goes with the row of its entity, which is what `action:` and `include:` were asked of. */
    fun keeps(entry: LedgerEntry, withRow: Boolean = false): Boolean {
        if (!withRow && !caused(entry.cause)) return false
        if (amount != null && abs(entry.qty) !in amount) return false
        if (plain) return true
        val acts = { action: Action -> action.crossing?.let { crosses(entry, it, known.isPlayer) } ?: action.takes(entry) }
        val seen = Seen(setOf(itemKey(ledger, entry.itemFormId)), acts) { player, _ -> namesUser(entry, setOf(player)) }
        return about(seen, withRow = withRow)
    }

    // `u:A&B` is what A did to B, a kill above all; `u:B` alone stays what B did.
    fun keeps(row: EntityRow): Boolean {
        // A rollback's own rows stay `action:rollback`'s alone, whatever they did to an entity.
        val countsKind = row.cause != Cause.ROLLBACK && row.cause != Cause.PURGE_OPENING
        val frame = if (plain || !row.isFrame) null else Framed(ledger, row)
        val boxes = { action: Action -> boxes(action, frame?.putIn) { known.stolen(row) } }
        val ofKind = { action: Action -> countsKind && row.kind in action.kinds || boxes(action) }
        val acts = { action: Action -> action.crossing == null && (row.cause in action.causes || ofKind(action)) }
        val names = { player: UUID, group: Collection<UUID> -> player == row.actor || player == row.uuid && row.actor in group }
        return keepsActed(row.cause, row.eventId, row.confidence, row.kind in kinds && countsKind || asked(boxes)) &&
            (plain || about(Seen(setOf(row.type) + frame?.names.orEmpty(), acts, names)))
    }

    // A row names a block rather than an item, so the filter is about either state; naming an item no block is made of hides the plane.
    fun keeps(row: BlockRow): Boolean {
        val (planted, taken) = pottedIn(row) ?: (null to null)
        val boxes = { action: Action -> boxes(action, planted?.let { it != Blocks.AIR }) }
        val kept = keepsActed(row.cause, row.eventId, row.confidence, asked(boxes))
        if (plain || !kept) return kept
        val plants = listOfNotNull(planted, taken).filter { it != Blocks.AIR }.map { keyOf(it.asItem()) }
        val named = setOf(stateName(ledger, row.stateBefore), stateName(ledger, row.stateAfter)) + plants
        val acts = { action: Action -> action.crossing == null && (row.cause in action.causes || boxes(action)) }
        val seen = Seen(named, acts) { player, _ -> player == row.actor }
        return about(seen, shape = row.cause == Cause.BLK_SHAPE)
    }

    // A rollback's own rows are nobody's planting.
    private fun pottedIn(row: BlockRow): Pair<Block, Block>? =
        if (plain || row.cause == Cause.ROLLBACK) null else potted(stateOf(ledger, row.stateBefore), stateOf(ledger, row.stateAfter))

    // Theft is told by who put the container down, which a pot's row does not say.
    private fun boxes(action: Action, framed: Boolean?, stolen: () -> Boolean = { false }) =
        framed != null && framed in action.boxed && (action != Action.STEAL || stolen())

    private fun asked(of: (Action) -> Boolean) = actions?.any { it.any(of) } == true

    private fun keepsActed(cause: Cause, eventId: Long, confidence: Confidence, kind: Boolean = false): Boolean {
        val asked = (kind || caused(cause)) && amount == null && (event == null || eventId == event)
        return asked && (users.isEmpty() || !(rollback && confidence == Confidence.NEARBY))
    }

    // The shape rows a rollback takes along are not asked about `&` of actions: they ride with whatever went back beside them.
    private fun about(seen: Seen, shape: Boolean = false, withRow: Boolean = false): Boolean =
        (users.isEmpty() || users.any { group -> group.all { seen.names(it, group) } }) &&
            (actions == null || withRow || rollback && shape || actions.any { group -> group.all(seen.acts) }) &&
            (included.isEmpty() || withRow || included.any { group -> group.all { it in seen.items } }) &&
            excluded.none { group ->
                val players = group.mapNotNull { it.player }
                group.all { word ->
                    word.player?.let { seen.names(it, players) } == true || word.item in seen.items || word.action?.let(seen.acts) == true
                }
            }

    /** Whether what a rollback run [by] somebody moved, items of these [forms], is asked for; null where only some of it is. */
    internal fun keepsMoved(by: UUID?, forms: Set<Long>): Boolean? {
        val theirs = { word: Word -> by != null && word.player == by }
        if (forms.isEmpty()) return included.isEmpty() && excluded.none { it.all(theirs) }
        val kept = forms.map { itemKey(ledger, it) }.count { item ->
            (included.isEmpty() || included.any { group -> group.all { it == item } }) &&
                excluded.none { group -> group.all { it.item == item || theirs(it) } }
        }
        return if (kept == 0) false else true.takeIf { kept == forms.size }
    }

    // A neighbour's shape goes back with what went back beside it, so a narrowed rollback takes the shape rows too; undoing a
    // rollback leaves them, since it wrote none. A lookup shows them only when asked: there is one for every fence beside a changed block.
    private fun caused(cause: Cause): Boolean {
        if (cause == Cause.BLK_SHAPE) {
            return if (rollback) causes?.contains(Cause.ROLLBACK) != true else all || causes?.contains(cause) == true
        }
        return causes?.contains(cause) ?: (!rollback || cause !in NOT_DONE_THEN)
    }
}
