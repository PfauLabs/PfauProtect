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
import io.pfaumc.pfauprotect.model.ENTITY_PLANE_CAUSES
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.LedgerEntry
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

// Every filter but time and position is applied after the read, so the scan has to bring back more
// rows than the caller asked for or filtering would eat into the requested count.
private const val FETCH_FACTOR = 8
internal const val MAX_FETCH = 4096

internal val PLACED_BY_PLAYER = setOf(Cause.BLK_PLAYER_PLACE, Cause.BLK_CREATIVE_PLACE, Cause.BLK_CP_PLACE)

// Spellings and completions come from one table so they cannot drift. The first key is suggested;
// the rest are silent aliases.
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
    // A position of its own, which the page buttons pin so the next page stays about the same place.
    AT("at"),
    // The moment the first page was read, pinned by the page buttons so later rows do not shift pages. Not offered to type.
    ASOF("asof"),
    // Which part of a place the inspector asks about; the page buttons keep it. Not offered to type.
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

// Same one-table rule as Param.
internal enum class Action(val causes: Set<Cause>, vararg val keys: String, val crossing: Crossing? = null) {
    INVENTORY(INVENTORY_CAUSES, "inventory", "inv", "inventories", crossing = Crossing(inward = true, outward = true, containers = true)),
    INVENTORY_ADD(INVENTORY_CAUSES, "+inventory", "+inv", "inventory+", "inv+", "+inventories", crossing = Crossing(inward = true, outward = false, containers = true)),
    INVENTORY_REMOVE(INVENTORY_CAUSES, "-inventory", "-inv", "inventory-", "inv-", "-inventories", crossing = Crossing(inward = false, outward = true, containers = true)),
    ITEM(INVENTORY_CAUSES, "item", "items", crossing = Crossing(inward = true, outward = true, containers = false)),
    ITEM_ADD(INVENTORY_CAUSES, "+item", "+items", "item+", "items+", crossing = Crossing(inward = true, outward = false, containers = false)),
    ITEM_REMOVE(INVENTORY_CAUSES, "-item", "-items", "item-", "items-", crossing = Crossing(inward = false, outward = true, containers = false)),

    CONTAINER(
        setOf(Cause.CONTAINER_ADD, Cause.CONTAINER_REMOVE, Cause.CONTAINER_THROW, Cause.CP_CONTAINER_ADD, Cause.CP_CONTAINER_REMOVE),
        "container", "chest", "transaction", "transactions",
    ),
    ADD(setOf(Cause.CONTAINER_ADD, Cause.CP_CONTAINER_ADD), "+container", "deposit", "deposits", "deposited"),
    REMOVE(setOf(Cause.CONTAINER_REMOVE, Cause.CONTAINER_THROW, Cause.CP_CONTAINER_REMOVE), "-container", "withdraw", "withdraws", "withdrew"),
    LOOT(setOf(Cause.LOOT_GENERATE), "loot", "loot_generate"),

    // One filter over every station: the row's cause already says which bench.
    TRANSFORM(TRANSFORM_CAUSES, "transform", "transforms", "changed"),
    USE(USE_CAUSES, "use", "used", "spent"),
    PROJECTILE(PROJECTILE_CAUSES, "projectile", "projectiles", "shot"),

    // A cause is only worth offering as a filter once something actually writes it: an empty answer
    // from a filter that sounds certain reads as "nothing happened there".
    BLOCK(BLOCK_CAUSES, "block", "blocks"),
    BLOCK_PLACE(PLACED_BY_PLAYER, "+block", "placed", "built"),
    BLOCK_BREAK(setOf(Cause.BLK_PLAYER_BREAK, Cause.BLK_CP_BREAK), "-block", "broke", "mined"),
    EXPLOSION(
        setOf(
            Cause.BLK_TNT, Cause.BLK_CREEPER, Cause.BLK_BED_EXPLOSION,
            Cause.BLK_RESPAWN_ANCHOR, Cause.BLK_END_CRYSTAL, Cause.BLK_EXPLOSION, Cause.BLK_CP_EXPLOSION,
        ),
        "explosion", "explosions", "tnt", "creeper",
    ),
    FIRE(setOf(Cause.BLK_FIRE_BURN, Cause.BLK_FIRE_SPREAD, Cause.BLK_FIREBALL, Cause.BLK_CP_FIRE), "fire", "burn", "burnt"),
    LIQUID(
        setOf(Cause.BLK_LIQUID_DESTROY, Cause.BLK_LIQUID_FORM, Cause.BLK_LIQUID_FLOW, Cause.BLK_BUCKET, Cause.BLK_SPONGE),
        "liquid", "water", "lava", "bucket",
    ),
    PISTON(setOf(Cause.BLK_PISTON_EXTEND, Cause.BLK_PISTON_RETRACT, Cause.BLK_CP_PISTON), "piston", "pistons"),
    GRAVITY(setOf(Cause.BLK_FALL_START, Cause.BLK_FALL_LAND), "gravity", "fall", "falling"),
    NATURE(
        setOf(
            Cause.BLK_GROW, Cause.BLK_BONEMEAL, Cause.BLK_LEAF_DECAY,
            Cause.BLK_FADE, Cause.BLK_FORM, Cause.BLK_SCULK,
        ),
        "nature", "growth", "grow", "decay",
    ),
    MOB(
        setOf(
            Cause.BLK_ENDERMAN, Cause.BLK_WITHER, Cause.BLK_RAVAGER, Cause.BLK_SILVERFISH,
            Cause.BLK_SNOWMAN, Cause.BLK_FROST_WALKER, Cause.BLK_MOB_GRIEF,
        ),
        "mob", "mobs", "griefing",
    ),
    DISPENSER(setOf(Cause.BLK_DISPENSER), "dispenser", "dispensers"),
    PORTAL(setOf(Cause.BLK_PORTAL_CREATE, Cause.BLK_PORTAL_DESTROY), "portal", "portals"),
    SIGN(setOf(Cause.BLK_SIGN_EDIT, Cause.BLK_CP_SIGN), "sign", "signs", "edit"),
    // A book written in or signed: its item rows in a lookup, and in /pp chat what was written.
    BOOK(setOf(Cause.BOOK_EDIT, Cause.BOOK_SIGN), "book", "books"),
    // The two halves of chat, for /pp chat alone: no plane has rows of them.
    GLOBAL(emptySet(), "global"),
    LOCAL(emptySet(), "local"),
    SHAPE(setOf(Cause.BLK_SHAPE), "shape", "shapes", "joined"),
    SWITCH(setOf(Cause.BLK_PLAYER_SWITCH, Cause.BLK_ENTITY_SWITCH), "switch", "switches", "pressed"),
    INTERACT(setOf(Cause.BLK_PLAYER_USE), "interact", "clicked", "toggled"),
    COMMAND(setOf(Cause.BLK_COMMAND, Cause.BLK_PLUGIN), "command", "commands", "worldedit", "plugin"),

    // The entity plane: what died, what a player brought into the world, and everything done to an entity.
    KILL(
        setOf(
            Cause.ENTITY_KILLED, Cause.ENTITY_BROKEN, Cause.PLAYER_KILLED, Cause.PLAYER_DIED, Cause.MOB_TRANSFORM, Cause.BUCKET_CAPTURE_MOB,
            Cause.CP_ENTITY_KILLED,
        ),
        "kill", "kills", "killed", "death", "deaths",
    ),
    // A fight between players: the kill and the totem it cost in a lookup, and in /pp chat every hit that led to it.
    // The totem by its entity row: a totem spent on a fall writes the same cause in the item plane.
    PVP(setOf(Cause.PLAYER_KILLED), "pvp", "hit", "hits", "fight"),
    SPAWN(
        setOf(Cause.SPAWN_EGG_USE, Cause.MOB_BRED, Cause.BUCKET_RELEASE_MOB, Cause.PLACE_ENTITY_ITEM, Cause.MOB_TRANSFORM),
        "spawn", "spawned", "bred",
    ),
    ENTITY(ENTITY_CAUSES, "entity", "entities"),
    ENTITY_ADD(emptySet(), "+entity", "+entities"),
    ENTITY_REMOVE(emptySet(), "-entity", "-entities"),
    DROP(
        setOf(
            Cause.DROP_FROM_HAND, Cause.DROP_FROM_MENU, Cause.DROP_MENU_CLOSE, Cause.DROP_ON_DISCONNECT, Cause.CONTAINER_THROW,
            Cause.INVENTORY_OVERFLOW_DROP, Cause.DEATH_DROP,
        ),
        "drop", "drops", "dropped", "thrown",
    ),
    PICKUP(setOf(Cause.PICKUP, Cause.PROJ_PICKUP, Cause.ITEM_PICKUP_BY_MOB, Cause.ITEM_PICKUP_BY_MOB_INV), "pickup", "picked", "pickups"),
    STEAL(setOf(Cause.CONTAINER_REMOVE, Cause.CONTAINER_THROW, Cause.CP_CONTAINER_REMOVE), "steal", "stolen", "theft"),
    HOPPER(
        setOf(
            Cause.HOPPER_PULL_CONTAINER, Cause.HOPPER_PULL_GROUND, Cause.HOPPER_PUSH, Cause.HOPPER_MINECART_PULL,
            Cause.DROPPER_PUSH, Cause.DROPPER_EJECT,
        ),
        "hopper", "hoppers",
    ),

    // Rows brought over from CoreProtect, older than the plugin: to see only them, or with `e:` to leave them out.
    COREPROTECT(COREPROTECT_CAUSES, "coreprotect", "cp"),

    // What a rollback did, in both planes. Naming it is also the only way to roll a rollback back.
    ROLLBACK(setOf(Cause.ROLLBACK), "rollback", "rollbacks", "undo"),
    ;

    /**
     * The entity rows it takes by what became of the entity, whatever the cause: a frame an explosion broke and one
     * that fell with its wall are both an entity gone.
     */
    val kinds: Set<EntityKind>
        get() = when (this) {
            ENTITY -> EntityKind.entries.toSet() - EntityKind.DROPPED
            ENTITY_ADD -> setOf(EntityKind.CREATED)
            ENTITY_REMOVE -> setOf(EntityKind.REMOVED, EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED)
            PVP -> setOf(EntityKind.TOTEM_POPPED)
            else -> emptySet()
        }

    /** Which ways a click in a window counts for it ([boxedInto]: true put in, false taken out). */
    val boxed: Set<Boolean>
        get() = when (this) {
            CONTAINER -> setOf(true, false)
            ADD -> setOf(true)
            REMOVE, STEAL -> setOf(false)
            else -> emptySet()
        }

    /** The causes a query reads for it: its own, and every click where clicks count. */
    val reads: Set<Cause>
        get() = if (boxed.isEmpty()) causes else causes + BOXED

    /** Whether it takes this item row: by its cause, or as a click that went the way it asks. */
    fun takes(entry: LedgerEntry): Boolean = entry.cause in causes || boxedInto(entry)?.let { it in boxed } == true

    companion object {
        private val byKey = entries.flatMap { action -> action.keys.map { it to action } }.toMap()
        val names = entries.map { it.keys.first() }
        fun of(key: String): Action? = byKey[key.lowercase()]
    }
}

// A direction across a player's hands: `inward` into them, `outward` out of them; `containers` whether a container
// counts as the other side (`inventory`) or only the ground, the void and other entities (`item`).
internal class Crossing(val inward: Boolean, val outward: Boolean, val containers: Boolean)

// Everything but the block plane's causes: building is the block plane's `+block`, and a purge's opening
// balance stands for what was held before, not for anything done.
private val INVENTORY_CAUSES: Set<Cause> =
    Cause.entries.filter { !it.name.startsWith("BLK_") }.toSet() - Cause.BLOCK_PLACE - Cause.PURGE_OPENING

private val TRANSFORM_CAUSES = setOf(
    Cause.CRAFT_CONSUME, Cause.CRAFT_RESULT, Cause.CRAFT_REMAINDER, Cause.SMELT, Cause.BREW,
    Cause.ANVIL_COMBINE, Cause.GRINDSTONE, Cause.SMITHING_TRANSFORM, Cause.SMITHING_TRIM,
    Cause.ENCHANT_APPLY, Cause.STONECUTTER, Cause.LOOM, Cause.CARTOGRAPHY, Cause.BOOK_SIGN, Cause.MAP_FILL,
    Cause.BUCKET_FILL, Cause.BUCKET_EMPTY, Cause.BUCKET_CAPTURE_MOB, Cause.BUCKET_RELEASE_MOB,
    Cause.BOTTLE_FILL, Cause.BOTTLE_EMPTY, Cause.CAULDRON_WASH, Cause.TRANSMUTE_ON_BREAK,
)

// Everything the entity plane writes, and what a player's hand does to a mob in the item plane. A totem's
// cause is the item plane's too, where it is every totem spent; its entity row is taken by kind.
private val ENTITY_CAUSES = ENTITY_PLANE_CAUSES - Cause.TOTEM_CONSUME + setOf(
    Cause.FEED_MOB, Cause.TAME_MOB, Cause.EQUIP_MOB, Cause.SHEAR_MOB, Cause.DYE_MOB,
    Cause.NAME_TAG, Cause.LEASH_ATTACH, Cause.LEASH_DROP, Cause.GIVE_ITEM_TO_MOB, Cause.ARMOR_STAND_SWAP,
)

private val PROJECTILE_CAUSES: Set<Cause> = Cause.entries.filter { it.id in 0x70..0x7F }.toSet() +
    setOf(Cause.CROSSBOW_LOAD, Cause.CROSSBOW_SHOOT)

// An item spent by using it on something, rather than by eating it or building with it.
private val USE_CAUSES = setOf(
    Cause.BONEMEAL_USE, Cause.SPAWN_EGG_USE, Cause.WAX_APPLY, Cause.ITEM_INTO_SINGLE_BLOCK,
    Cause.EYE_INTO_FRAME, Cause.ITEM_USED, Cause.BEACON_PAYMENT,
)

enum class Part(val word: String?) { ALL(null), BLOCK("block"), CONTENTS("contents") }

data class LookupQuery(
    val users: List<String> = emptyList(),
    // Whose own slots to read rather than where; `users` narrows the rows of a place.
    val players: List<String> = emptyList(),
    val included: List<String> = emptyList(),
    val excluded: List<String> = emptyList(),
    val causes: Set<Cause>? = null,
    // Entity rows `action:` takes by their kind on top of `causes`, which is then never null.
    val kinds: Set<EntityKind> = emptySet(),
    // The words `action:` was given, for the `&` between them: `causes` and `kinds` take every one of them.
    val actions: List<String> = emptyList(),
    val secondsBack: Long? = null,
    // The near end of a span, `time:2h-1h`: how long ago it stops. Null is now.
    val secondsUntil: Long? = null,
    // Absolute ends for a clock time or a date, so a later page (with `asOf` moved) covers the same window. They win over the seconds.
    val fromMillis: Long? = null,
    val untilMillis: Long? = null,
    val radius: Int? = null,
    // The `limit:` said, else the reader's own page size, filled in where they asked; null is the default.
    val rows: Int? = null,
    val page: Int = 1,
    // Only rows a rollback has since undone, or only rows it has not; null for both.
    val rolledBack: Boolean? = null,
    val amount: IntRange? = null,
    val steal: Boolean = false,
    val count: Boolean = false,
    // One event and nothing else: a click on a lookup line fills it in.
    val event: EventRef? = null,
    // Text a chat line or a command has to hold, for /pp chat.
    val filter: String? = null,
    val all: Boolean = false,
    val at: Triple<Int, Int, Int>? = null,
    // The world a token in `at:` named; a typed position has none and is read in the world the command runs in.
    val atWorld: UUID? = null,
    // The words it was asked with, which the page buttons ask again.
    val words: String = "",
    // The asker's permissions and choices, read where they asked as the answer is written off them: ⌖ may run /pp tp,
    // places are tokens, ↶ may run /pp rollback, the page opens in a dialog.
    val teleports: Boolean = false,
    val hide: Boolean = false,
    val rollbacks: Boolean = false,
    val dialog: Boolean = false,
    // What "now" is for this answer: set when the first page is asked for, pinned by the page buttons.
    val asOf: Long? = null,
    // Of a single place; a radius or a player ignores it.
    val part: Part = Part.ALL,
    // Asked by the inspector's click: every page in chat, paged through /pp i, and the click it answers so an
    // arrow of an older one is refused; null for any other question.
    val click: Long? = null,
    // Rows read per page line, null for the usual (4 where runs fold, 1 under `all`); a lookup of one place or area
    // raises it while the page is short.
    val reach: Int? = null,
    // Whether `radius` is global only because `user:` came without `r:`, which a tool about one place turns back into its place.
    val impliedGlobal: Boolean = false,
) {
    val global: Boolean get() = radius == GLOBAL_RADIUS

    // Whether any action asked for is a direction across a player's hands, which has no block to roll back.
    val crosses: Boolean
        get() = (actions + excluded).any { group -> allOf(group).any { Action.of(it)?.crossing != null } }

    // Every action a crossing and none left out: what a rollback of a player's hands takes.
    val handsOnly: Boolean
        get() = actions.all { group -> allOf(group).all { Action.of(it)?.crossing != null } } &&
            excluded.none { group -> allOf(group).any { Action.of(it)?.crossing != null } }

    val limit: Int get() = rows ?: DEFAULT_LIMIT

    val hasFrom: Boolean get() = secondsBack != null || fromMillis != null

    val hasUntil: Boolean get() = secondsUntil != null || untilMillis != null

    fun fromTs(now: Long = asOf ?: System.currentTimeMillis()): Long = fromMillis ?: secondsBack?.let { now - it * 1000 } ?: 0

    // Pinned, the moment itself is left out: a row of that millisecond may land after the first page was read.
    fun toTs(now: Long = asOf ?: System.currentTimeMillis()): Long =
        // A typed end still ahead (`t:03.11` on that day) stops at the pin too, or later pages would shift.
        untilMillis?.let { until -> asOf?.let { minOf(until, it - 1) } ?: until }
            ?: secondsUntil?.let { now - it * 1000 } ?: asOf?.minus(1) ?: Long.MAX_VALUE

    // Rows a page needs read: every page before it as well, newest first; folded runs eat rows, so a folded page reads further.
    val wanted: Int get() = limit * page * (reach ?: if (all || count) 1 else GROUPED_READ)

    // How far a read goes so that the filters applied after it still leave `wanted` rows.
    internal val fetch: Int get() = minOf(wanted * FETCH_FACTOR, MAX_FETCH)

    /** The same question about the same place, at another page. */
    fun pageCommand(target: LookupTarget, page: Int): String? {
        // The inspector's place is the one its reader clicked: a place in the command would be a lookup anywhere for
        // whoever may only inspect.
        if (click != null) return "/pp i page $page $click"
        // x,y,z carries no world, so a place in another world than the sender's is pinned by a token. A token that cannot be
        // made has no button: coordinates would end up in the chat log, and a button without the pin reads where the reader stands.
        return when (val token = Places.forCommand(target.world, target.x, target.y, target.z, hide || atWorld != null || event?.world != null)) {
            null -> pageCommand("l", page, "at:${target.x},${target.y},${target.z}")
            UNKNOWN_PLACE -> null
            else -> pageCommand("l", page, "at:$token")
        }
    }

    /** The same question to `/pp [subcommand]` at another page, with the words that pin what it is about. */
    fun pageCommand(subcommand: String, page: Int, vararg pinned: String): String {
        // A bare word is a player, even one named `page`.
        val kept = words.split(' ').filter { it.isNotBlank() && it.substringBefore(':', "").lowercase() !in PAGED_AWAY }
        return (listOf("/pp", subcommand) + kept + pinned + listOfNotNull(asOf?.let { "asof:$it" }, part.word?.let { "part:$it" }) + "page:$page").joinToString(" ")
    }
}

internal const val GROUPED_READ = 4

// The furthest page asked for: past it the rows a page needs read, times the fetch factor, no longer fit an Int.
const val MAX_PAGE = Int.MAX_VALUE / (MAX_LIMIT * GROUPED_READ * FETCH_FACTOR)
private val PAGED_AWAY = setOf("page", "pg", "at", "asof", "part")

/** Where a lookup asked with `at:` reads, in the world it was asked from. */
fun LookupQuery.targetOr(fallback: LookupTarget): LookupTarget {
    // An event a token named stands where the token says, not where the reader does.
    val named = event?.takeIf { at == null && it.world != null }
    if (named != null) return LookupTarget(named.world!!, named.x, named.y, named.z, placeText(named.world, named.x, named.y, named.z, hide))
    val (x, y, z) = at ?: return fallback.let { target ->
        // The label of a looked-at block or a standing place carries the real position; the token says the same.
        if (!hide) target else target.copy(label = (target.block?.let { "${it.substringAfter(':')} at " } ?: "") + Places.text(target.world, target.x, target.y, target.z))
    }
    val world = atWorld ?: fallback.world
    return LookupTarget(world, x, y, z, placeText(world, x, y, z, hide))
}

/** A place as a line says it: "x y z", or its token for someone who may not read coordinates. */
internal fun placeText(world: UUID, x: Int, y: Int, z: Int, hide: Boolean) = if (hide) Places.text(world, x, y, z) else "$x $y $z"

/**
 * An event of a world's block plane, with where and when it happened, which is all a rollback of it reads.
 * `world` is set where the event is read from a row or named by a token; a typed x,y,z leaves it to the command's world.
 */
data class EventRef(val id: Long, val x: Int, val y: Int, val z: Int, val at: Long, val world: UUID? = null) {
    override fun toString() = "event:$id@$x,$y,$z@$at"

    /** The place as a [token] for someone who may not read coordinates; null when a token is due and cannot be made. */
    fun text(token: Boolean): String? =
        if (!token) toString() else world?.let { Places.text(it, x, y, z) }?.takeIf { it != UNKNOWN_PLACE }?.let { "event:$id@$it@$at" }

    /** Whether a command about this event has to name its world: it is not the one the command runs in. */
    fun elsewhere(commandWorld: UUID): Boolean = world != null && world != commandWorld

    companion object {
        fun parse(value: String): EventRef? {
            val parts = value.split('@')
            if (parts.size != 3) return null
            val spot = positionOrNull(parts[1]) ?: return null
            return EventRef(parts[0].toLongOrNull() ?: return null, spot.x, spot.y, spot.z, parts[2].toLongOrNull() ?: return null, spot.world)
        }
    }
}

// `block` is what stood there when asked, for the header to name it. `twin` is the other half of a double chest
// standing there: each slot is filed under the half it belongs to, so the contents of one half are half the chest's.
data class LookupTarget(
    val world: UUID,
    val x: Int,
    val y: Int,
    val z: Int,
    val label: String,
    val block: String? = null,
    val twin: WorldBlock? = null,
)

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

// Where the command was run from rather than what it was pointed at: the console, a command block and
// `/execute positioned` have a position and no line of sight.
fun lookupTargetAt(at: Location) =
    LookupTarget(at.world.uid, at.blockX, at.blockY, at.blockZ, "${at.blockX} ${at.blockY} ${at.blockZ}")

// CoreProtect reads `u:Name` without `r:` as everywhere; read as the one block in sight it answers "nothing recorded"
// and the plugin looks broken. `player:` takes no radius, and `event:` is one row already.
internal fun LookupQuery.withSpan(span: TimeSpan) =
    copy(secondsBack = span.secondsBack, secondsUntil = span.secondsUntil, fromMillis = span.fromMillis, untilMillis = span.untilMillis)

internal fun LookupQuery.userEverywhere(): LookupQuery {
    val named = users.isNotEmpty() && players.isEmpty()
    if (!named || radius != null || event != null) return this
    return copy(radius = GLOBAL_RADIUS, impliedGlobal = true)
}

internal fun allOf(group: String): List<String> = group.split('&').filter { it.isNotBlank() }

/** The cube of `radius` around where a lookup stands, as both planes read it. */
internal fun LookupTarget.box(radius: Int) = Box(x - radius, x + radius, y - radius, y + radius, z - radius, z + radius)

// A permission is the Bukkit API's, read on the thread that asked rather than in the lookup off it. ⌖ stays
// clickable in any mode: /pp tp itself refuses outside spectator, with its own message.
internal fun mayTeleport(sender: CommandSender) = sender.hasPermission(TELEPORT_PERMISSION)

internal fun canTeleport(sender: CommandSender) = sender is Player && mayTeleport(sender)

internal val DIALOG_KEY = NamespacedKey("pfauprotect", "dialog")

/** Whether [sender] reads pages in a dialog: their own `/pp view`, else the config's. Read on their thread. */
internal fun readsInDialog(sender: CommandSender): Boolean =
    sender is Player && (sender.persistentDataContainer.get(DIALOG_KEY, PersistentDataType.BOOLEAN) ?: Settings.dialogPages)

internal val ROWS_KEY = NamespacedKey("pfauprotect", "rows")

/** How many lines a page of [sender]'s holds when no `limit:` is said: their own `/pp view rows`, else the config's. */
internal fun pageRows(sender: CommandSender): Int =
    (sender as? Player)?.persistentDataContainer?.get(ROWS_KEY, PersistentDataType.INTEGER) ?: Settings.pageRows

/** The query as [sender] asked it: what is read on their thread rather than off it, and when. [LookupQuery.click] is the inspector's. */
internal fun LookupQuery.askedBy(sender: CommandSender): LookupQuery = copy(
    teleports = canTeleport(sender),
    hide = Places.hidden(sender),
    rollbacks = sender is Player && sender.hasPermission(ROLLBACK_PERMISSION),
    dialog = click == null && readsInDialog(sender),
    rows = rows ?: pageRows(sender).takeIf { click == null },
    asOf = asOf ?: System.currentTimeMillis(),
)
