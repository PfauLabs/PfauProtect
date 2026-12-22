package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import net.minecraft.core.registries.BuiltInRegistries
import java.util.UUID
import kotlin.math.abs

private const val VANILLA_NAMESPACE = "minecraft"

// Every item, block and entity by its bare name, which an `exclude:` word is read as before it is read as an action.
internal val THING_NAMES: Set<String> by lazy {
    listOf(BuiltInRegistries.ITEM, BuiltInRegistries.BLOCK, BuiltInRegistries.ENTITY_TYPE)
        .flatMapTo(HashSet()) { registry -> registry.keySet().filter { it.namespace == VANILLA_NAMESPACE }.map { it.path } }
}

// The player whose hands a holder is, if it is. The crafting grid is their entity slot, which is also a
// projectile's or a frame's, hence the check; an ender chest or a menu slot is a container, not a hand.
private fun handsOf(holder: Holder, isPlayer: (UUID) -> Boolean): UUID? = when (holder) {
    is PlayerInv -> holder.uuid
    is PlayerEquip -> holder.uuid
    is PlayerCursor -> holder.uuid
    is EntitySlot -> holder.uuid.takeIf(isPlayer)
    else -> null
}

// Whether the row moved the item across a player's hands in a direction [crossing] asks for, from both ends.
internal fun crosses(entry: LedgerEntry, crossing: Crossing, isPlayer: (UUID) -> Boolean): Boolean {
    if (entry.cause == Cause.BLOCK_PLACE || entry.cause == Cause.PURGE_OPENING || entry.kind == Kind.MUTATE) return false
    val (from, to) = if (entry.qty > 0) entry.counterparty to entry.holder else entry.holder to entry.counterparty
    val mine = handsOf(from, isPlayer)
    val yours = handsOf(to, isPlayer)
    // Items moved into a bundle or shulker inside an inventory never left the hands.
    if (from is Nested || to is Nested) return false
    val other = if (mine != null) to else from
    if (!crossing.containers && (other is Container || other is PlayerEnder || other is MenuSlot)) return false
    return crossing.outward && mine != null && yours != mine || crossing.inward && yours != null && mine != yours
}

// The clicks of a window, which `verb` words "moved", and the container causes themselves: what a line between a
// player's hands and a container may be drawn as put in or taken out.
internal val BOXED = setOf(
    Cause.CURSOR_PLACE, Cause.CURSOR_TAKE, Cause.CURSOR_SWAP, Cause.QUICK_MOVE, Cause.HOTBAR_SWAP, Cause.OFFHAND_SWAP,
    Cause.COLLECT_ALL, Cause.QUICK_CRAFT_DISTRIBUTE, Cause.CONTAINER_ADD, Cause.CONTAINER_REMOVE,
)

/** Which way a window click took the item between a player's hands and a container: true put in, false out, null otherwise. */
internal fun boxedInto(entry: LedgerEntry): Boolean? {
    if (entry.cause !in BOXED) return null
    val (from, to) = if (entry.qty > 0) entry.counterparty to entry.holder else entry.holder to entry.counterparty
    return when {
        to is Container && handsOf(from) { false } != null -> true
        from is Container && handsOf(to) { false } != null -> false
        else -> null
    }
}

internal fun playerOf(holder: Holder): UUID? = (holder as? PlayerHolder)?.uuid

// A row names a player in three columns: holding one end, standing at the other, or the actor behind a move.
// Breaking a block writes the breaker only as the actor, so a filter reading the two ends hides exactly those rows.
internal fun namesUser(entry: LedgerEntry, users: Set<UUID>): Boolean =
    playerOf(entry.holder) in users || playerOf(entry.counterparty) in users || entry.actor in users

internal fun normalizeItem(name: String): String =
    if (name.contains(':')) name.lowercase() else "$VANILLA_NAMESPACE:${name.lowercase()}"

internal fun itemKey(ledger: RocksItemLog, itemFormId: Long): String? {
    val form = ledger.form(itemFormId) ?: return null
    return ledger.registries.keyOf(RegistryNamespace.ITEM_TYPE, itemTypeIdOf(form))
}

// The full state string is what the registry keeps, properties and all, which is what makes a row
// restorable; the properties are noise in a list, so only the block itself is shown.
internal fun stateName(ledger: RocksItemLog, id: Int): String = blockNameOf(stateOf(ledger, id))

internal fun stateOf(ledger: RocksItemLog, id: Int): String =
    ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, id) ?: "block state $id"

/**
 * What a query keeps of the rows it read: a lookup and a rollback mean the same rows by the same words. A rollback also reads
 * `user:` as what they did, never as standing near it, and leaves rollback rows (a narrower rollback would undo the first)
 * and purge openings alone unless asked for by name.
 */
internal class RowFilter(
    private val ledger: RocksItemLog,
    query: LookupQuery,
    // `user:`, a group for each of its `,` elements: a row is kept when it names every player of one.
    private val users: List<Set<UUID>> = emptyList(),
    // Which of `exclude:`'s words are players, by the word lowercased.
    excludedPlayers: Map<String, UUID> = emptyMap(),
    private val rollback: Boolean = false,
    // Whether a uuid is a player: the crafting grid is an entity slot, like a frame's or a projectile's.
    private val isPlayer: (UUID) -> Boolean = { false },
) {
    internal val namesUsers: Boolean get() = users.isNotEmpty()
    internal fun names(player: UUID): Boolean = users.any { player in it }
    private val causes = query.causes
    private val kinds = query.kinds
    private val all = query.all
    private val amount = query.amount
    internal val event = query.event?.id
    // Read only when some group joins actions with `&`, names a crossing or counts clicks one way, which a cause
    // cannot tell: otherwise `causes` and `kinds` already say it all.
    private val actions = query.actions.map { group -> allOf(group).mapNotNull { Action.of(it) } }
        .takeIf { groups -> groups.any { it.size > 1 || it.any { action -> action.crossing != null || action.boxed.isNotEmpty() } } }
    private val included = query.included.map { group -> allOf(group).map(::normalizeItem) }
    private val excluded = query.excluded.map { group ->
        allOf(group).map { word ->
            val player = excludedPlayers[word.lowercase()]
            Word(player, normalizeItem(word), Action.of(word).takeIf { player == null && word.lowercase() !in THING_NAMES })
        }
    }
    // Nothing but `about` narrows a row: most reads ask nothing of it, and it is asked of every row they walk.
    private val plain = users.isEmpty() && actions == null && included.isEmpty() && excluded.isEmpty()

    // A word of `exclude:`: a player when one goes by it, else an item or block, and an action only when it names neither:
    // `e:tnt` must not drop every explosion from a rollback, `e:explosion` asks for that by a name nothing else has.
    private class Word(val player: UUID?, val item: String, val action: Action?)

    // A row as the word lists read it. `names` is asked about one player of a group with the group beside it,
    // which an entity row needs: it names the entity only beside the one who did it.
    private class Seen(val items: Set<String?>, val acts: (Action) -> Boolean, val names: (UUID, Collection<UUID>) -> Boolean)

    fun keeps(entry: LedgerEntry): Boolean {
        if (!caused(entry.cause)) return false
        if (amount != null && abs(entry.qty) !in amount) return false
        if (plain) return true
        val acts = { action: Action -> action.crossing?.let { crosses(entry, it, isPlayer) } ?: action.takes(entry) }
        return about(Seen(setOf(itemKey(ledger, entry.itemFormId)), acts) { player, _ -> namesUser(entry, setOf(player)) })
    }

    // `u:A&B` is what A did to B, a kill above all; `u:B` alone stays what B did.
    fun keeps(row: EntityRow): Boolean {
        // A rollback's own rows stay `action:rollback`'s alone, whatever they did to an entity.
        val countsKind = row.cause != Cause.ROLLBACK && row.cause != Cause.PURGE_OPENING
        if (!keepsActed(row.cause, row.eventId, row.confidence, row.kind in kinds && countsKind)) return false
        if (plain) return true
        return about(Seen(setOf(row.type), { it.crossing == null && (row.cause in it.causes || countsKind && row.kind in it.kinds) }) { player, group ->
            player == row.actor || player == row.uuid && row.actor in group
        })
    }

    // A row names a block rather than an item, so the filter is about either state it ran between; naming an item no block
    // is made of hides the whole plane, which is what a reader asking for one item wants.
    fun keeps(row: BlockRow): Boolean {
        if (!keepsActed(row.cause, row.eventId, row.confidence)) return false
        if (plain) return true
        val named = setOf(stateName(ledger, row.stateBefore), stateName(ledger, row.stateAfter))
        return about(Seen(named, { it.crossing == null && row.cause in it.causes }) { player, _ -> player == row.actor }, shape = row.cause == Cause.BLK_SHAPE)
    }

    private fun keepsActed(cause: Cause, eventId: Long, confidence: Confidence, kind: Boolean = false): Boolean {
        if (!(kind || caused(cause)) || amount != null || event != null && eventId != event) return false
        return users.isEmpty() || !(rollback && confidence == Confidence.NEARBY)
    }

    // A group of each list holds when all of its words do. The shape rows a rollback takes along are not
    // asked about `&` of actions: they ride with whatever went back beside them.
    private fun about(seen: Seen, shape: Boolean = false): Boolean {
        if (users.isNotEmpty() && users.none { group -> group.all { seen.names(it, group) } }) return false
        if (actions != null && !(rollback && shape) && actions.none { group -> group.all(seen.acts) }) return false
        if (included.isNotEmpty() && included.none { group -> group.all { it in seen.items } }) return false
        return excluded.none { group ->
            val players = group.mapNotNull { it.player }
            group.all { word ->
                word.player?.let { seen.names(it, players) } == true || word.item in seen.items || word.action?.let(seen.acts) == true
            }
        }
    }

    // A neighbour's shape goes back with what went back beside it, so a narrowed rollback takes the shape rows too; undoing a
    // rollback leaves them, since it wrote none. A lookup shows them only when asked: there is one for every fence beside a changed block.
    private fun caused(cause: Cause): Boolean {
        if (cause == Cause.BLK_SHAPE) {
            return if (rollback) causes?.contains(Cause.ROLLBACK) != true else all || causes?.contains(cause) == true
        }
        return causes?.contains(cause) ?: (!rollback || cause != Cause.ROLLBACK && cause != Cause.PURGE_OPENING)
    }
}
