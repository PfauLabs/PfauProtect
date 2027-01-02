package io.pfaumc.pfauprotect.command

import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.type.DialogType
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.contentsLink
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.rollback.Setting
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.`object`.ObjectContents
import net.minecraft.core.HolderLookup
import net.minecraft.server.MinecraftServer
import net.minecraft.util.ProblemReporter
import net.minecraft.world.ItemStackWithSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.storage.TagValueInput
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin

/** What a container held, as one payload of a block or an entity kept it: its type, its shape, its filled slots. */
internal class Stored(val id: String, val columns: Int, val cells: Int, val items: Map<Int, ItemStack>)

private const val ROW = 9
private val CHEST = ROW to 27

// The shape of each container whose size is known: columns and slots. The id is the block entity's or the
// entity's, so every colour of shulker box is one "shulker_box" and a copper chest is a "chest".
private val SHAPES = mapOf(
    "minecraft:chest" to CHEST, "minecraft:trapped_chest" to CHEST, "minecraft:barrel" to CHEST,
    "minecraft:shulker_box" to CHEST, "minecraft:chest_minecart" to CHEST,
    "minecraft:hopper" to (5 to 5), "minecraft:hopper_minecart" to (5 to 5), "minecraft:brewing_stand" to (5 to 5),
    "minecraft:dispenser" to (3 to 9), "minecraft:dropper" to (3 to 9), "minecraft:crafter" to (3 to 9),
    "minecraft:furnace" to (3 to 3), "minecraft:blast_furnace" to (3 to 3), "minecraft:smoker" to (3 to 3),
    "minecraft:campfire" to (4 to 4), "minecraft:chiseled_bookshelf" to (3 to 6), "minecraft:shelf" to (3 to 3),
    "minecraft:decorated_pot" to (1 to 1),
)

// Every wood's chest boat is an entity type of its own, all of them a chest.
private fun shapeOf(id: String) = SHAPES[id] ?: CHEST.takeIf { id.endsWith("_chest_boat") || id.endsWith("_chest_raft") }

/** Whether a payload holds any item worth a window: an emptied chest is still a payload, with nothing in it. */
internal fun holdsItems(bytes: ByteArray): Boolean =
    runCatching { nbtOf(bytes).let { it.getListOrEmpty("Items").isNotEmpty() || holdsPotItem(it) } }.getOrDefault(false)

/**
 * The slots of a payload, null when it holds nothing. Read the way the game loads a container, so a slot
 * a later version wrote and this one cannot read is left empty rather than failing the window.
 */
internal fun contentsOf(bytes: ByteArray, registries: HolderLookup.Provider): Stored? {
    val tag = runCatching { nbtOf(bytes) }.getOrNull() ?: return null
    val input = TagValueInput.create(ProblemReporter.DISCARDING, registries, tag)
    val items = input.listOrEmpty("Items", ItemStackWithSlot.CODEC)
        .filter { !it.stack().isEmpty }
        .associate { it.slot() to it.stack() }
        .ifEmpty { potItem(tag, input) }
    if (items.isEmpty()) return null
    val id = tag.getStringOr("id", "")
    // A donkey's chest, whose size goes with its strength, or anything not in the table: rows of nine, as
    // many as its last filled slot needs. A known one is never cut short by a slot beyond it either.
    val (columns, size) = shapeOf(id) ?: (ROW to 0)
    val cells = maxOf(size, (items.keys.max() / columns + 1) * columns)
    return Stored(id, columns, cells, items)
}

/**
 * The flat picture a dialog can draw an item with: a sprite of the client's own atlases, from a table
 * read off the client jar (`scripts/item-sprites.py`). An item drawn by code (a chest, a banner, a head)
 * has none there and is named instead.
 */
internal object ItemSprites {
    private val table: Map<String, Pair<String, String>> by lazy {
        val text = ItemSprites::class.java.getResourceAsStream("/item-sprites.txt")?.bufferedReader()?.use { it.readText() } ?: ""
        text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
            val (item, atlas, sprite) = line.split(' ')
            item to (atlas to sprite)
        }
    }

    /** Atlas and sprite of the item `minecraft:<path>`, or null. */
    fun of(key: String): Pair<String, String>? = table[key.removePrefix("minecraft:")]
}

private const val CELL_WIDTH = 34
private const val CARD_WIDTH = 160

/** A cell's face: the sprite, or the item's name when it has no sprite, and how many. */
private fun face(stack: ItemStack): Component {
    val picture = ItemSprites.of(keyOf(stack.item))
        ?.let { (atlas, sprite) -> Component.`object`(ObjectContents.sprite(Key.key(atlas), Key.key(sprite))) }
        ?: CraftItemStack.asBukkitCopy(stack).effectiveName()
    val count = if (stack.count > 1) Ui.text(" ${stack.count}") else Component.empty()
    return Component.text().append(picture).append(count).build()
}

private fun name(stack: ItemStack): Component =
    Component.text().append(CraftItemStack.asBukkitCopy(stack).effectiveName()).append(Ui.text(" ×${stack.count}", Ui.MUTED)).build()

private fun heading(contents: Stored): Component =
    Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(Ui.any(contents.id).color(Ui.THING)).build()

/**
 * What a container held, as a grid of its slots, for the click on a lookup line. A cell opens that one
 * item, drawn by the game itself with its whole tooltip; an empty one opens the grid again, as a button
 * without an action would close it.
 */
internal fun showContents(player: Player, payload: Long, contents: Stored) {
    val grid = contentsLink(payload)
    val cells = (0 until contents.cells).map { slot ->
        val stack = contents.items[slot]
        if (stack == null) {
            ActionButton.create(Component.empty(), null, CELL_WIDTH, DialogAction.staticAction(ClickEvent.runCommand(grid)))
        } else {
            ActionButton.create(face(stack), name(stack), CELL_WIDTH, DialogAction.staticAction(ClickEvent.runCommand("$grid $slot")))
        }
    }
    val close = ActionButton.create(Ui.text(Texts.close), null, CELL_WIDTH * 3, null)
    val base = DialogBase.builder(heading(contents)).build()
    val type = DialogType.multiAction(cells).exitAction(close).columns(contents.columns).build()
    player.showDialog(Dialog.create { it.empty().base(base).type(type) })
}

/** One item of a container: the game's own picture of it, its tooltip on the hover, and the way back to the grid. */
internal fun showItem(player: Player, payload: Long, contents: Stored, slot: Int) {
    val stack = contents.items[slot] ?: return showContents(player, payload, contents)
    val about = DialogBody.plainMessage(
        Component.text().append(name(stack)).append(Ui.text(" · ${tr("slot", "слот")} $slot", Ui.MUTED)).build(),
        CARD_WIDTH,
    )
    val item = DialogBody.item(CraftItemStack.asBukkitCopy(stack)).description(about).showDecorations(true).showTooltip(true).build()
    val base = DialogBase.builder(heading(contents)).body(listOf(item)).build()
    val back = ActionButton.create(
        Ui.text(tr("Back", "Назад")),
        null,
        100,
        DialogAction.staticAction(ClickEvent.runCommand(contentsLink(payload))),
    )
    val close = ActionButton.create(Ui.text(Texts.close), null, 100, null)
    // Escape runs the second button of a confirmation, which is Close.
    player.showDialog(Dialog.create { it.empty().base(base).type(DialogType.confirmation(back, close)) })
}

/** `/pp contents <payload> [slot]`: the payload is read off the player's thread, as every lookup is. */
internal fun Plugin.openContents(player: Player, ledger: RocksItemLog, payload: Long, slot: Int?) {
    offThread(player, "contents of payload $payload failed", Texts.lookupFailed) {
        val contents = ledger.payload(payload)?.let { contentsOf(it, MinecraftServer.getServer().registryAccess()) }
        when {
            contents == null -> player.say(tr("Nothing was inside.", "Внутри ничего не было."))
            slot == null -> showContents(player, payload, contents)
            else -> showItem(player, payload, contents, slot)
        }
    }
}

/**
 * Whether an item was put into a frame (true) or taken out of it (false); null for any other row and for an item turned.
 * Told by the frame's own row: only it knows the place, the item's row names no more than the frame. What a rollback
 * did to a frame is nobody's putting in.
 */
internal fun framed(ledger: RocksItemLog, row: EntityRow): Boolean? = if (row.isFrame) Framed(ledger, row).putIn else null

/** What a frame held on either side of a row of its own: empty where nothing, null where none can tell. */
internal class Framed(private val ledger: RocksItemLog, private val row: EntityRow) {
    private val before = held(row.payloadBefore)
    private val after = held(row.payloadAfter)

    /** The items by name. */
    val names: List<String> get() = listOfNotNull(before, after).filter { it.isNotEmpty() }

    /** [framed]. */
    val putIn: Boolean? get() {
        val byHand = row.kind == EntityKind.CHANGED && row.cause != Cause.ROLLBACK
        return after?.isNotEmpty().takeIf { byHand && before != null && before.isEmpty() == it }
    }

    // A payload another game version wrote may not read, and the row is then a change like any other.
    private fun held(payload: Long?): String? = payload?.let(ledger::payload)?.let { bytes ->
        val tag = runCatching { nbtOf(bytes) }.getOrNull()
        if (tag == null || "Item" in tag) tag?.getCompoundOrEmpty("Item")?.getStringOr("id", "?") else ""
    }
}

/** The slots of a crafter a row of its own switched. */
internal class SwitchedSlots(private val ledger: RocksItemLog, private val row: BlockRow) {
    /** Which went off and on, and of a folded run of [rows] which are off after it; null for any other row. */
    fun told(rows: Int): String? {
        val before = off(row.payloadBefore) ?: return null
        val after = off(row.payloadAfter) ?: return null
        if (rows > 1 && after.isEmpty()) return tr("all slots on", "все слоты включены")
        val off = (if (rows > 1) after else after - before.toSet()).joinToString()
        val on = (if (rows > 1) emptyList() else before - after.toSet()).joinToString()
        return listOfNotNull(
            tr("slots off: $off", "слоты выкл.: $off").takeIf { off.isNotEmpty() },
            tr("slots on: $on", "слоты вкл.: $on").takeIf { on.isNotEmpty() },
        ).joinToString("; ").ifEmpty { null }
    }

    // The tag of a whole crafter names its block too: that is a crafter broken or put down, not its slots switched. One
    // another game version wrote may not read.
    private fun off(payload: Long?): List<Int>? = payload?.let(ledger::payload)?.let { bytes ->
        runCatching { Setting.of(bytes)?.disabled.takeUnless { "id" in nbtOf(bytes) } }.getOrNull()
    }
}

/** `+` or `-` for a frame filled or emptied, whatever became of the entity for any other. */
internal fun signOf(ledger: RocksItemLog, row: EntityRow): String = when (framed(ledger, row)) {
    true -> "+"
    false -> "-"
    null -> row.kind.sign
}
