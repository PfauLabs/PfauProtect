package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ROLLBACK_PERMISSION
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.TELEPORT_PERMISSION
import io.pfaumc.pfauprotect.UNKNOWN_PLACE
import io.pfaumc.pfauprotect.capture.block.connectedChestPos
import io.pfaumc.pfauprotect.model.BLOCK_CAUSES
import io.pfaumc.pfauprotect.model.COREPROTECT_CAUSES
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.ENTITY_PLANE_CAUSES
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.Box
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.block.CraftBlock
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import java.util.UUID

const val DEFAULT_LIMIT = 10
const val MAX_LIMIT = 200

internal const val GLOBAL_RADIUS = -1
internal const val MILLIS_PER_SECOND = 1000L

// Every filter but time and position runs after the read, so the scan fetches more rows than asked for.
private const val FETCH_FACTOR = 8
internal const val MAX_FETCH = 4096
internal const val GROUPED_READ = 4

const val MAX_PAGE = Int.MAX_VALUE / (MAX_LIMIT * GROUPED_READ * FETCH_FACTOR)

private const val EVENT_FIELDS = 3
private val PAGED_AWAY = setOf("page", "pg", "at", "asof", "part")

internal val PLACED_BY_PLAYER = setOf(Cause.BLK_PLAYER_PLACE, Cause.BLK_CREATIVE_PLACE, Cause.BLK_CP_PLACE)

// One table for spellings and completions: the first key is suggested, the rest are silent aliases.
internal enum class Param(vararg val keys: String) {
    USER("user", "u", "users"),
    PLAYER("player", "p"),
    TIME("time", "t"),
    RADIUS("radius", "r"),
    ACTION("action", "a"),
    INCLUDE("include", "i", "item", "items", "b", "block", "blocks"),
    EXCLUDE("exclude", "e"),
    LIMIT("limit", "l", "rows"),
    PAGE("page", "pg"),
    ROLLEDBACK("rolledback", "undone"),
    AMOUNT("amount", "qty"),
    EVENT("event", "ev"),
    FILTER("filter", "f"),
    AT("at"),

    // ASOF and PART are pinned by the page buttons and never offered for typing.
    ASOF("asof"),
    PART("part"),
    ;

    val canonical: String get() = keys.first()

    companion object {
        private val byKey = entries.flatMap { param -> param.keys.map { it to param } }.toMap()
        val prefixes = entries.filter { it != ASOF && it != PART }.map { "${it.canonical}:" }
        val help = prefixes.joinToString(" ")
        fun of(key: String): Param? = byKey[key]
    }
}

private val DEPOSIT_CAUSES = setOf(Cause.CONTAINER_ADD, Cause.CP_CONTAINER_ADD)
private val WITHDRAW_CAUSES = setOf(Cause.CONTAINER_REMOVE, Cause.CONTAINER_THROW, Cause.CP_CONTAINER_REMOVE)

internal enum class Action(val causes: Set<Cause>, vararg val keys: String, val crossing: Crossing? = null) {
    INVENTORY(INVENTORY_CAUSES, "inventory", "inv", "inventories", crossing = Crossing.INVENTORY_BOTH),
    INVENTORY_ADD(INVENTORY_CAUSES, "+inventory", "+inv", "inventory+", "inv+", "+inventories", crossing = Crossing.INVENTORY_IN),
    INVENTORY_REMOVE(INVENTORY_CAUSES, "-inventory", "-inv", "inventory-", "inv-", "-inventories", crossing = Crossing.INVENTORY_OUT),
    ITEM(INVENTORY_CAUSES, "item", "items", crossing = Crossing.ITEM_BOTH),
    ITEM_ADD(INVENTORY_CAUSES, "+item", "+items", "item+", "items+", crossing = Crossing.ITEM_IN),
    ITEM_REMOVE(INVENTORY_CAUSES, "-item", "-items", "item-", "items-", crossing = Crossing.ITEM_OUT),

    CONTAINER(DEPOSIT_CAUSES + WITHDRAW_CAUSES, "container", "chest", "transaction", "transactions"),
    ADD(DEPOSIT_CAUSES, "+container", "deposit", "deposits", "deposited"),
    REMOVE(WITHDRAW_CAUSES, "-container", "withdraw", "withdraws", "withdrew"),
    LOOT(setOf(Cause.LOOT_GENERATE), "loot", "loot_generate"),

    TRANSFORM(TRANSFORM_CAUSES, "transform", "transforms", "changed"),
    USE(USE_CAUSES, "use", "used", "spent"),
    PROJECTILE(PROJECTILE_CAUSES, "projectile", "projectiles", "shot"),

    // A cause is offered only once something writes it: an empty answer from a filter that sounds certain reads as "nothing happened".
    BLOCK(BLOCK_CAUSES, "block", "blocks"),
    BLOCK_PLACE(PLACED_BY_PLAYER, "+block", "placed", "built"),
    BLOCK_BREAK(setOf(Cause.BLK_PLAYER_BREAK, Cause.BLK_CP_BREAK), "-block", "broke", "mined"),
    EXPLOSION(
        setOf(
            Cause.BLK_TNT,
            Cause.BLK_CREEPER,
            Cause.BLK_BED_EXPLOSION,
            Cause.BLK_RESPAWN_ANCHOR,
            Cause.BLK_END_CRYSTAL,
            Cause.BLK_EXPLOSION,
            Cause.BLK_CP_EXPLOSION,
        ),
        "explosion",
        "explosions",
        "tnt",
        "creeper",
    ),
    FIRE(setOf(Cause.BLK_FIRE_BURN, Cause.BLK_FIRE_SPREAD, Cause.BLK_FIREBALL, Cause.BLK_CP_FIRE), "fire", "burn", "burnt"),
    LIQUID(
        setOf(Cause.BLK_LIQUID_DESTROY, Cause.BLK_LIQUID_FORM, Cause.BLK_LIQUID_FLOW, Cause.BLK_BUCKET, Cause.BLK_SPONGE),
        "liquid",
        "water",
        "lava",
        "bucket",
    ),
    PISTON(setOf(Cause.BLK_PISTON_EXTEND, Cause.BLK_PISTON_RETRACT, Cause.BLK_CP_PISTON), "piston", "pistons"),
    GRAVITY(setOf(Cause.BLK_FALL_START, Cause.BLK_FALL_LAND), "gravity", "fall", "falling"),
    NATURE(
        setOf(
            Cause.BLK_GROW,
            Cause.BLK_BONEMEAL,
            Cause.BLK_LEAF_DECAY,
            Cause.BLK_FADE,
            Cause.BLK_FORM,
            Cause.BLK_SCULK,
        ),
        "nature",
        "growth",
        "grow",
        "decay",
    ),
    MOB(
        setOf(
            Cause.BLK_ENDERMAN,
            Cause.BLK_WITHER,
            Cause.BLK_RAVAGER,
            Cause.BLK_SILVERFISH,
            Cause.BLK_SNOWMAN,
            Cause.BLK_FROST_WALKER,
            Cause.BLK_MOB_GRIEF,
        ),
        "mob",
        "mobs",
        "griefing",
    ),
    DISPENSER(setOf(Cause.BLK_DISPENSER), "dispenser", "dispensers"),
    PORTAL(setOf(Cause.BLK_PORTAL_CREATE, Cause.BLK_PORTAL_DESTROY), "portal", "portals"),
    SIGN(setOf(Cause.BLK_SIGN_EDIT, Cause.BLK_CP_SIGN), "sign", "signs", "edit"),
    BOOK(setOf(Cause.BOOK_EDIT, Cause.BOOK_SIGN), "book", "books"),

    // The two halves of chat, for /pp chat alone: no plane has rows of them.
    GLOBAL(emptySet(), "global"),
    LOCAL(emptySet(), "local"),
    SHAPE(setOf(Cause.BLK_SHAPE), "shape", "shapes", "joined"),
    SWITCH(setOf(Cause.BLK_PLAYER_SWITCH, Cause.BLK_ENTITY_SWITCH), "switch", "switches", "pressed"),
    INTERACT(setOf(Cause.BLK_PLAYER_USE, Cause.BLK_LECTERN_PAGE, Cause.BLK_CRAFTER_SLOT), "interact", "clicked", "toggled"),
    COMMAND(setOf(Cause.BLK_COMMAND, Cause.BLK_PLUGIN, Cause.ENTITY_COMMAND), "command", "commands", "worldedit", "plugin"),

    KILL(
        setOf(
            Cause.ENTITY_KILLED,
            Cause.ENTITY_BROKEN,
            Cause.PLAYER_KILLED,
            Cause.PLAYER_DIED,
            Cause.MOB_TRANSFORM,
            Cause.BUCKET_CAPTURE_MOB,
            Cause.CP_ENTITY_KILLED,
        ),
        "kill",
        "kills",
        "killed",
        "death",
        "deaths",
    ),

    // The totem is taken by its entity row (kinds): a totem spent on a fall writes the same cause in the item plane.
    PVP(setOf(Cause.PLAYER_KILLED), "pvp", "hit", "hits", "fight"),
    SPAWN(
        setOf(Cause.SPAWN_EGG_USE, Cause.MOB_BRED, Cause.BUCKET_RELEASE_MOB, Cause.PLACE_ENTITY_ITEM, Cause.MOB_TRANSFORM),
        "spawn",
        "spawned",
        "bred",
    ),
    ENTITY(ENTITY_CAUSES, "entity", "entities"),
    ENTITY_ADD(emptySet(), "+entity", "+entities"),
    ENTITY_REMOVE(emptySet(), "-entity", "-entities"),
    DROP(
        setOf(
            Cause.DROP_FROM_HAND,
            Cause.DROP_FROM_MENU,
            Cause.DROP_MENU_CLOSE,
            Cause.DROP_ON_DISCONNECT,
            Cause.CONTAINER_THROW,
            Cause.INVENTORY_OVERFLOW_DROP,
            Cause.DEATH_DROP,
        ),
        "drop",
        "drops",
        "dropped",
        "thrown",
    ),
    PICKUP(setOf(Cause.PICKUP, Cause.PROJ_PICKUP, Cause.ITEM_PICKUP_BY_MOB, Cause.ITEM_PICKUP_BY_MOB_INV), "pickup", "picked", "pickups"),
    STEAL(WITHDRAW_CAUSES, "steal", "stolen", "theft"),
    HOPPER(
        setOf(
            Cause.HOPPER_PULL_CONTAINER,
            Cause.HOPPER_PULL_GROUND,
            Cause.HOPPER_PUSH,
            Cause.HOPPER_MINECART_PULL,
            Cause.DROPPER_PUSH,
            Cause.DROPPER_EJECT,
        ),
        "hopper",
        "hoppers",
    ),
    COREPROTECT(COREPROTECT_CAUSES, "coreprotect", "cp"),

    ROLLBACK(setOf(Cause.ROLLBACK), "rollback", "rollbacks", "undo"),
    ;

    /** The entity rows it takes by what became of the entity: a frame an explosion broke is an entity gone. */
    val kinds: Set<EntityKind>
        get() = when (this) {
            ENTITY -> EntityKind.entries.toSet() - EntityKind.DROPPED
            ENTITY_ADD -> setOf(EntityKind.CREATED)
            ENTITY_REMOVE -> setOf(EntityKind.REMOVED, EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED)
            PVP -> setOf(EntityKind.TOTEM_POPPED)
            else -> emptySet()
        }

    val boxed: Set<Boolean>
        get() = when (this) {
            CONTAINER -> setOf(true, false)
            ADD -> setOf(true)
            REMOVE, STEAL -> setOf(false)
            else -> emptySet()
        }

    val reads: Set<Cause>
        get() = if (boxed.isEmpty()) causes else causes + BOXED + (if (true in boxed) KEPT else emptySet())

    /** Whether what anybody takes out of a container is among it, their own included. */
    val withdraws: Boolean
        get() = this != STEAL && causes.any(WITHDRAW_CAUSES::contains) && crossing?.let { it.containers && it.inward } != false

    fun takes(entry: LedgerEntry): Boolean = entry.cause in causes || deposited(entry)?.let { it in boxed } == true

    companion object {
        private val byKey = entries.flatMap { action -> action.keys.map { it to action } }.toMap()
        val names = entries.map { it.keys.first() }
        fun of(key: String): Action? = byKey[key.lowercase()]
    }
}

// `containers` says whether a container counts as the far side (`inventory`) or only the ground, the void and other
// entities (`item`).
internal class Crossing(val inward: Boolean, val outward: Boolean, val containers: Boolean) {
    fun accepts(other: Holder): Boolean = containers || !(other is Container || other is PlayerEnder || other is MenuSlot)

    fun goes(mine: UUID?, yours: UUID?): Boolean = outward && mine != null && yours != mine || inward && yours != null && mine != yours

    companion object {
        val INVENTORY_BOTH = Crossing(inward = true, outward = true, containers = true)
        val INVENTORY_IN = Crossing(inward = true, outward = false, containers = true)
        val INVENTORY_OUT = Crossing(inward = false, outward = true, containers = true)
        val ITEM_BOTH = Crossing(inward = true, outward = true, containers = false)
        val ITEM_IN = Crossing(inward = true, outward = false, containers = false)
        val ITEM_OUT = Crossing(inward = false, outward = true, containers = false)
    }
}

// Building is the block plane's `+block`, and a purge's opening balance stands for what was held before, not for anything done.
private val INVENTORY_CAUSES: Set<Cause> =
    Cause.entries.filter { !it.name.startsWith("BLK_") }.toSet() - Cause.BLOCK_PLACE - Cause.PURGE_OPENING

private val TRANSFORM_CAUSES = setOf(
    Cause.CRAFT_CONSUME, Cause.CRAFT_RESULT, Cause.CRAFT_REMAINDER, Cause.SMELT, Cause.BREW,
    Cause.ANVIL_COMBINE, Cause.GRINDSTONE, Cause.SMITHING_TRANSFORM, Cause.SMITHING_TRIM,
    Cause.ENCHANT_APPLY, Cause.STONECUTTER, Cause.LOOM, Cause.CARTOGRAPHY, Cause.BOOK_SIGN, Cause.MAP_FILL,
    Cause.BUCKET_FILL, Cause.BUCKET_EMPTY, Cause.BUCKET_CAPTURE_MOB, Cause.BUCKET_RELEASE_MOB,
    Cause.BOTTLE_FILL, Cause.BOTTLE_EMPTY, Cause.CAULDRON_WASH, Cause.TRANSMUTE_ON_BREAK,
)

// A totem's cause is the item plane's too, where it is every totem spent; its entity row is taken by kind.
private val ENTITY_CAUSES = ENTITY_PLANE_CAUSES - Cause.TOTEM_CONSUME + setOf(
    Cause.FEED_MOB, Cause.TAME_MOB, Cause.EQUIP_MOB, Cause.SHEAR_MOB, Cause.DYE_MOB,
    Cause.NAME_TAG, Cause.LEASH_ATTACH, Cause.LEASH_DROP, Cause.GIVE_ITEM_TO_MOB, Cause.ARMOR_STAND_SWAP,
)

private val PROJECTILE_CAUSES: Set<Cause> = Cause.entries.filter { it.id in 0x70..0x7F }.toSet() +
    setOf(Cause.CROSSBOW_LOAD, Cause.CROSSBOW_SHOOT)

private val USE_CAUSES = setOf(
    Cause.BONEMEAL_USE,
    Cause.SPAWN_EGG_USE,
    Cause.WAX_APPLY,
    Cause.ITEM_INTO_SINGLE_BLOCK,
    Cause.EYE_INTO_FRAME,
    Cause.ITEM_USED,
    Cause.BEACON_PAYMENT,
)

enum class Part(val word: String?) { ALL(null), BLOCK("block"), CONTENTS("contents") }

/** How far around an event, and how long either side of it, one is read. */
internal const val EVENT_RADIUS = 8
internal const val EVENT_MILLIS = 1_000L

data class LookupQuery(
    val users: List<String> = emptyList(),
    // Whose own slots to read rather than where; `users` narrows the rows of a place.
    val players: List<String> = emptyList(),
    val included: List<String> = emptyList(),
    val excluded: List<String> = emptyList(),
    val causes: Set<Cause>? = null,
    // Entity rows `action:` takes by kind on top of `causes`, which is then never null.
    val kinds: Set<EntityKind> = emptySet(),
    val actions: List<String> = emptyList(),
    val secondsBack: Long? = null,
    // The near end of `time:2h-1h`: how long ago the span stops. Null is now.
    val secondsUntil: Long? = null,
    // Absolute ends win over the seconds, so a later page (with `asOf` moved) covers the same window.
    val fromMillis: Long? = null,
    val untilMillis: Long? = null,
    // The moment the span in the words was counted from, where it was counted for good.
    val countedAt: Long? = null,
    val radius: Int? = null,
    val rows: Int? = null,
    val page: Int = 1,
    val rolledBack: Boolean? = null,
    val amount: IntRange? = null,
    val steal: Boolean = false,
    val count: Boolean = false,
    val event: EventRef? = null,
    val filter: String? = null,
    val all: Boolean = false,
    val at: Triple<Int, Int, Int>? = null,
    // The world a token in `at:` named; a typed position has none and is read in the command's world.
    val atWorld: UUID? = null,
    val words: String = "",
    // The asker's permissions and choices, read on their thread: the answer is written off it.
    val teleports: Boolean = false,
    val hide: Boolean = false,
    val rollbacks: Boolean = false,
    val dialog: Boolean = false,
    // What "now" is for this answer: set with the first page, pinned by the page buttons.
    val asOf: Long? = null,
    val part: Part = Part.ALL,
    // Set by the inspector's click: pages go to chat through /pp i, and an arrow of an older click is refused.
    val click: Long? = null,
    // Rows read per page line; null is 4 where runs fold, 1 under `all`. A lookup of one place raises it while the page is short.
    val reach: Int? = null,
    // Which withdrawals were thefts, for all the reads of one lookup: whose a donkey is takes a walk through its taker's rows.
    val stolen: ((LedgerEntry) -> Boolean)? = null,
    // Whether `radius` is global only because `user:` came without `r:`, which a tool about one place turns back into its place.
    val impliedGlobal: Boolean = false,
) {
    val global: Boolean get() = radius == GLOBAL_RADIUS

    val crosses: Boolean
        get() = (actions + excluded).any { group -> allOf(group).any { Action.of(it)?.crossing != null } }

    val handsOnly: Boolean
        get() = actions.all { group -> allOf(group).all { Action.of(it)?.crossing != null } } &&
            excluded.none { group -> allOf(group).any { Action.of(it)?.crossing != null } }

    val limit: Int get() = rows ?: DEFAULT_LIMIT

    val hasFrom: Boolean get() = secondsBack != null || fromMillis != null

    val hasUntil: Boolean get() = secondsUntil != null || untilMillis != null

    fun fromTs(now: Long = asOf ?: System.currentTimeMillis()): Long = fromMillis ?: secondsBack?.let { now - it * MILLIS_PER_SECOND } ?: 0

    // Pinned, the moment itself is left out: a row of that millisecond may land after the first page was read.
    fun toTs(now: Long = asOf ?: System.currentTimeMillis()): Long =
        // A typed end still ahead (`t:03.11` on that day) stops at the pin too, or later pages would shift.
        untilMillis?.let { until -> asOf?.let { minOf(until, it - 1) } ?: until }
            ?: secondsUntil?.let { now - it * MILLIS_PER_SECOND } ?: asOf?.minus(1) ?: Long.MAX_VALUE

    /** The same with its span counted back from [now] for good, however much later it is read. An end left open stays open. */
    internal fun spanFrom(now: Long) = copy(
        fromMillis = fromTs(now).takeIf { hasFrom },
        untilMillis = toTs(now).takeIf { hasUntil },
        countedAt = now.takeIf { hasFrom || hasUntil },
    )

    /** Whether its words say its span: one given as two moments beside them they do not. */
    internal val spanInWords: Boolean
        get() = !hasFrom && !hasUntil || words.split(' ').any { it.substringBefore(':', "").lowercase() in Param.TIME.keys }

    // Every page before it is read too, and folded runs eat rows, so a folded page reads further.
    val wanted: Int get() = limit * page * (reach ?: if (all || count) 1 else GROUPED_READ)

    internal val fetch: Int get() = minOf(wanted * FETCH_FACTOR, MAX_FETCH)

    internal fun withSpan(span: TimeSpan) =
        copy(secondsBack = span.secondsBack, secondsUntil = span.secondsUntil, fromMillis = span.fromMillis, untilMillis = span.untilMillis)

    // One event is asked for as a rollback of it reads it: around where it happened, a second either side.
    internal fun aroundEvent(): LookupQuery {
        if (event == null) return this
        val from = maxOf(fromTs(), event.at - EVENT_MILLIS)
        val until = minOf(toTs(), event.at + EVENT_MILLIS)
        return copy(radius = radius?.takeUnless { global } ?: EVENT_RADIUS, fromMillis = from, untilMillis = until)
    }

    // CoreProtect reads `u:Name` without `r:` as everywhere; read as the one block in sight it answers "nothing recorded"
    // and the plugin looks broken. `player:` takes no radius, and `event:` is one row already.
    internal fun userEverywhere(): LookupQuery {
        val named = users.isNotEmpty() && players.isEmpty()
        return if (!named || radius != null || event != null) this else copy(radius = GLOBAL_RADIUS, impliedGlobal = true)
    }

    fun pageCommand(target: LookupTarget, page: Int): String? {
        // The inspector's place is the one its reader clicked: a place in the command would be a lookup anywhere for
        // whoever may only inspect.
        if (click != null) return "/pp i page $page $click"
        // x,y,z carries no world, and the reader may be in another by the click, so the place is pinned by a token. One that
        // cannot be made has no button where the token was due: coordinates would end up in the chat log, or the page would be
        // of the world the reader stands in.
        val due = Settings.hideCoordinates || hide || atWorld != null || event?.world != null
        val token = Places.text(target.world, target.x, target.y, target.z)
        return when {
            token != UNKNOWN_PLACE -> pageCommand("l", page, "at:$token")
            due -> null
            else -> pageCommand("l", page, "at:${target.x},${target.y},${target.z}")
        }
    }

    fun pageCommand(subcommand: String, page: Int, vararg pinned: String): String {
        // A bare word is a player, even one named `page`.
        val kept = words.split(' ').filter { it.isNotBlank() && it.substringBefore(':', "").lowercase() !in PAGED_AWAY }
        val pins = listOfNotNull((asOf ?: countedAt)?.let { "asof:$it" }, part.word?.let { "part:$it" })
        return (listOf("/pp", subcommand) + kept + pinned + pins + "page:$page").joinToString(" ")
    }
}

fun LookupQuery.targetOr(fallback: LookupTarget): LookupTarget {
    fun target(world: UUID, x: Int, y: Int, z: Int) = LookupTarget(world, x, y, z, placeText(world, x, y, z, hide))
    val typed = at
    // An event stands where it says, not where the reader does.
    val named = event?.takeIf { typed == null }
    return when {
        typed != null -> target(atWorld ?: fallback.world, typed.first, typed.second, typed.third)
        named != null -> target(named.world ?: fallback.world, named.x, named.y, named.z)
        !hide -> fallback
        // The label of a looked-at block or a standing place carries the real position; the token says the same.
        else -> fallback.copy(
            label = fallback.block?.let { "${it.substringAfter(':')} at " }.orEmpty() +
                Places.text(fallback.world, fallback.x, fallback.y, fallback.z),
        )
    }
}

internal fun placeText(world: UUID, x: Int, y: Int, z: Int, hide: Boolean) = if (hide) Places.text(world, x, y, z) else "$x $y $z"

// `world` is set where the event is read from a row or named by a token; a typed x,y,z leaves it to the command's world.
data class EventRef(val id: Long, val x: Int, val y: Int, val z: Int, val at: Long, val world: UUID? = null) {
    override fun toString() = "event:$id@$x,$y,$z@$at"

    fun text(token: Boolean): String? =
        if (!token) toString() else world?.let { Places.text(it, x, y, z) }?.takeIf { it != UNKNOWN_PLACE }?.let { "event:$id@$it@$at" }

    fun elsewhere(commandWorld: UUID): Boolean = world != null && world != commandWorld

    companion object {
        fun parse(value: String): EventRef? {
            val parts = value.split('@').takeIf { it.size == EVENT_FIELDS } ?: return null
            val spot = positionOrNull(parts[1])
            val id = parts[0].toLongOrNull()
            val at = parts[2].toLongOrNull()
            return if (spot == null || id == null || at == null) null else EventRef(id, spot.x, spot.y, spot.z, at, spot.world)
        }
    }
}

// `block` is what stood there when asked, for the header to name it. `twin` is the other half of a double chest standing
// there: each slot is filed under the half it belongs to, so the contents of one half are half the chest's.
data class LookupTarget(
    val world: UUID,
    val x: Int,
    val y: Int,
    val z: Int,
    val label: String,
    val block: String? = null,
    val twin: WorldBlock? = null,
) {
    internal fun box(radius: Int) = Box(x - radius, x + radius, y - radius, y + radius, z - radius, z + radius)
}

fun lookupTargetAt(block: Block) = LookupTarget(
    block.world.uid,
    block.x,
    block.y,
    block.z,
    "${block.type.name.lowercase()} at ${block.x} ${block.y} ${block.z}",
    block.type.key.toString(),
    chestTwinOf(block),
)

/** The other half of the double chest [block] is, read on its region thread; null for anything else. */
fun chestTwinOf(block: Block): WorldBlock? {
    val craft = block as? CraftBlock ?: return null
    val at = connectedChestPos(craft.position, craft.blockState) ?: return null
    return WorldBlock(block.world.uid, at.x, at.y, at.z)
}

// Where the command was run from, not what it was pointed at: a console or command block has no line of sight.
fun lookupTargetAt(at: Location) = LookupTarget(at.world.uid, at.blockX, at.blockY, at.blockZ, "${at.blockX} ${at.blockY} ${at.blockZ}")

// Read on the asker's thread, not in the lookup off it. ⌖ stays clickable in any mode: /pp tp itself refuses outside spectator.
internal fun mayTeleport(sender: CommandSender) = sender.hasPermission(TELEPORT_PERMISSION)

internal fun canTeleport(sender: CommandSender) = sender is Player && mayTeleport(sender)

internal val DIALOG_KEY = NamespacedKey("pfauprotect", "dialog")

internal fun readsInDialog(sender: CommandSender): Boolean =
    sender is Player && (sender.persistentDataContainer.get(DIALOG_KEY, PersistentDataType.BOOLEAN) ?: Settings.dialogPages)

internal val ROWS_KEY = NamespacedKey("pfauprotect", "rows")

internal fun pageRows(sender: CommandSender): Int =
    (sender as? Player)?.persistentDataContainer?.get(ROWS_KEY, PersistentDataType.INTEGER) ?: Settings.pageRows

internal fun LookupQuery.askedBy(sender: CommandSender): LookupQuery = copy(
    teleports = canTeleport(sender),
    hide = Places.hidden(sender),
    rollbacks = sender is Player && sender.hasPermission(ROLLBACK_PERMISSION),
    dialog = click == null && readsInDialog(sender),
    rows = rows ?: pageRows(sender).takeIf { click == null },
    asOf = asOf ?: System.currentTimeMillis(),
)
