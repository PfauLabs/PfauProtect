package io.pfaumc.pfauprotect.capture.item
import io.papermc.paper.event.entity.EntityEquipmentChangedEvent
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.blockAt
import io.pfaumc.pfauprotect.capture.block.Spot
import io.pfaumc.pfauprotect.captureListener
import io.pfaumc.pfauprotect.disabledPlugin
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.playerStub
import io.pfaumc.pfauprotect.storage.nmsView
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.testCodec
import io.pfaumc.pfauprotect.worldStub
import net.kyori.adventure.text.Component
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.world.CompoundContainer
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.craftbukkit.inventory.CraftInventory
import org.bukkit.craftbukkit.inventory.CraftInventoryDoubleChest
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.damage.DamageSource
import org.bukkit.entity.Horse
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.StonecutterInventory
import org.bukkit.persistence.PersistentDataContainer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import net.minecraft.core.registries.Registries as VanillaRegistries
import net.minecraft.world.item.ItemStack as NmsItemStack
import org.bukkit.inventory.ItemStack as BukkitItemStack

// The pass that diffs a player's window, driven through the listener's own handlers with the window
// stubbed: what the game does between a click and the pass is done by hand to the slots.
@ExtendWith(Vanilla::class)
class ForeignSlotTest {
    private val player = UUID.fromString("00000000-0000-4000-8000-0000000000f1")
    private val world = UUID.fromString("00000000-0000-4000-8000-0000000000f2")

    private val codec by lazy { testCodec() }
    private val written = ArrayList<List<Transfer>>()
    private val unspent = ArrayList<Pair<Intent, Int>>()
    private var cursor: BukkitItemStack? = null
    private val own = arrayOfNulls<BukkitItemStack>(41)
    private var tick = 100
    private val spawns = Spawns()

    private val listener by lazy {
        captureListener(
            codec,
            spawns.origins,
            written::add,
            unspent = { intent, qty -> unspent += intent to qty },
        )
    }

    // A player at the block at 1 2 3 with its window open over their own inventory.
    private fun seated(top: Inventory, type: InventoryType): Pair<Player, InventoryView> {
        lateinit var view: InventoryView
        val clicker = playerStub(
            player,
            mapOf(
                "getName" to "clicker",
                "getTicksLived" to { _: Array<out Any?> -> tick },
                "getOpenInventory" to { _: Array<out Any?> -> view },
                "getInventory" to stub(
                    PlayerInventory::class.java,
                    mapOf(
                        "getSize" to 41,
                        "getStorageContents" to arrayOfNulls<BukkitItemStack>(36),
                        "getItem" to { args: Array<out Any?> -> (args[0] as? Int)?.let(own::get) },
                    ),
                ),
                "getItemOnCursor" to { _: Array<out Any?> -> cursor },
                "getEnderChest" to stub(Inventory::class.java, mapOf("getSize" to 0)),
                "getLocation" to { _: Array<out Any?> -> Location(worldStub(world), 1.5, 2.0, 3.5) },
            ),
        )
        view = stub(
            InventoryView::class.java,
            mapOf(
                "getTopInventory" to top,
                "getPlayer" to clicker,
                "getType" to type,
                "getInventory" to top,
                "convertSlot" to { args: Array<out Any?> -> args[0] },
            ),
        )
        return clicker to view
    }

    private fun atFurnace(slots: Array<BukkitItemStack?> = arrayOfNulls(3)) =
        seated(inventoryStub(slots, InventoryType.FURNACE, Inventory::class.java), InventoryType.FURNACE)

    // A furnace fills its result slot on its own listener, under the baseline of whoever has it open.
    // Taking the ingots out has to read as taking them out of the furnace, not as ingots from nowhere
    // and a furnace that still holds them.
    @Test
    fun `taking what the furnace made is a removal from the furnace`() {
        val furnace = arrayOfNulls<BukkitItemStack>(3)
        val (clicker, view) = atFurnace(furnace)

        listener.onOpen(InventoryOpenEvent(view))
        furnace[2] = BukkitItemStack(Material.IRON_INGOT, 4)
        listener.onClick(
            InventoryClickEvent(view, InventoryType.SlotType.RESULT, 2, ClickType.LEFT, InventoryAction.PICKUP_ALL),
        )
        // What the game does once the click is let through; the pass follows on the next tick.
        furnace[2] = null
        cursor = BukkitItemStack(Material.IRON_INGOT, 4)
        listener.recompute(clicker)

        assertEquals(
            listOf(listOf(Container(world, 1, 2, 3, 2), PlayerCursor(player), 4, Cause.CONTAINER_REMOVE, Confidence.FACT)),
            written.flatten().map { listOf(it.from, it.to, it.qty, it.cause, it.confidence) },
        )
    }

    // A player who was online before the plugin came up has no window seen yet. The event that left a
    // reason for the pass relies on it to write the row, and has to hear that it did not.
    @Test
    fun `a pass with no window seen yet hands its reasons back once and does not drop them`() {
        val (clicker, view) = atFurnace()
        val drop = Intent(Cause.DROP_FROM_MENU, to = ItemEntityRef(UUID.randomUUID()), qty = 5)
        listener.intend(clicker, drop)
        listener.intend(clicker, Intent(Cause.CURSOR_TAKE))

        listener.recompute(clicker)
        listener.onOpen(InventoryOpenEvent(view))
        listener.recompute(clicker)

        assertEquals(listOf(drop to 5), unspent)
        assertEquals(emptyList<List<Transfer>>(), written)
    }

    // Ctrl+Q over a chest's slot throws straight out of the chest. The row names that slot and the one who
    // threw, rather than nothing at all and a chest the reconcile later finds short by an unnamed amount.
    @Test
    fun `a drop key over a chest's slot throws out of that slot`() {
        val chest = arrayOfNulls<BukkitItemStack>(27)
        chest[4] = BukkitItemStack(Material.IRON_BLOCK, 64)
        val (clicker, view) = seated(inventoryStub(chest, InventoryType.CHEST, Inventory::class.java), InventoryType.CHEST)
        listener.onOpen(InventoryOpenEvent(view))

        listener.onClick(
            InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, 4, ClickType.CONTROL_DROP, InventoryAction.DROP_ALL_SLOT),
        )
        // The slot is already empty when the drop event fires.
        chest[4] = null
        val thrown = UUID.randomUUID()
        val item = stub(Item::class.java, mapOf("getUniqueId" to thrown, "getItemStack" to BukkitItemStack(Material.IRON_BLOCK, 64)))
        listener.onDropItem(PlayerDropItemEvent(clicker, item))
        listener.recompute(clicker)

        assertEquals(
            listOf(listOf(Container(world, 1, 2, 3, 4), ItemEntityRef(thrown), 64, Cause.CONTAINER_THROW, player)),
            written.flatten().map { listOf(it.from, it.to, it.qty, it.cause, it.actor) },
        )
        assertEquals(emptyList<Pair<Intent, Int>>(), unspent)
    }

    // A rollback empties a box lying in a chest the player has open and writes that itself. The same box in the player's own
    // slots is their pass's to write, under the reason the rollback left.
    @Test
    fun `what is taken out of a box is written by the pass only in the player's own slots`() {
        val box = fullBox()
        val owner = NestedItems.own(box)
        val emptied = CraftItemStack.asBukkitMirror(box.copy().apply { set(DataComponents.CONTAINER, ItemContainerContents.EMPTY) })
        val chest = arrayOfNulls<BukkitItemStack>(27)
        val (clicker, view) = seated(inventoryStub(chest, InventoryType.CHEST, Inventory::class.java), InventoryType.CHEST)
        fun taken(slots: Array<BukkitItemStack?>, told: () -> Unit = {}): List<List<Any?>> {
            slots[4] = CraftItemStack.asBukkitMirror(box)
            listener.onOpen(InventoryOpenEvent(view))
            written.clear()
            slots[4] = emptied
            told()
            listener.recompute(clicker)
            slots[4] = null
            return written.flatten().map { listOf(it.from, it.to, it.qty, it.cause) }
        }
        assertEquals(emptyList<Any>(), taken(chest))
        listener.recompute(clicker)
        val diamond = codec.encode(NmsItemStack(Items.DIAMOND)).form
        val rows = taken(own) { listener.intend(clicker, Intent(Cause.ROLLBACK, to = Void, form = diamond, qty = 4)) }
        assertEquals(listOf(listOf(Nested(owner, 0), Void, 4, Cause.ROLLBACK)), rows)
    }

    // The ender chest's slots are the player's own, so a drop key there stays an ordinary drop out of them.
    @Test
    fun `a drop key over the ender chest is a drop out of the player's own slot`() {
        val ender = arrayOfNulls<BukkitItemStack>(27)
        ender[4] = BukkitItemStack(Material.IRON_BLOCK, 64)
        val (clicker, view) = seated(inventoryStub(ender, InventoryType.ENDER_CHEST, Inventory::class.java), InventoryType.ENDER_CHEST)
        listener.onOpen(InventoryOpenEvent(view))

        listener.onClick(
            InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, 4, ClickType.CONTROL_DROP, InventoryAction.DROP_ALL_SLOT),
        )
        ender[4] = null
        val thrown = UUID.randomUUID()
        val item = stub(Item::class.java, mapOf("getUniqueId" to thrown, "getItemStack" to BukkitItemStack(Material.IRON_BLOCK, 64)))
        listener.onDropItem(PlayerDropItemEvent(clicker, item))
        listener.recompute(clicker)

        assertEquals(
            listOf(listOf(PlayerEnder(player, 4), ItemEntityRef(thrown), 64, Cause.DROP_FROM_MENU, player)),
            written.flatten().map { listOf(it.from, it.to, it.qty, it.cause, it.actor) },
        )
    }

    // A box kept in the ender chest since before it was ever seen full gets its name as the window opens,
    // and no reconciliation follows the ender chest's close: unless the change of form is written there,
    // the ledger keeps the box without a name and every later reconcile reports a box lost and one found.
    @Test
    fun `a full box named as the ender chest opens is renamed in its slot`() {
        val box = fullBox()
        val unnamed = codec.encode(box).form
        val ender = arrayOfNulls<BukkitItemStack>(27)
        ender[2] = CraftItemStack.asBukkitMirror(box)
        val (_, view) = seated(inventoryStub(ender, InventoryType.ENDER_CHEST, Inventory::class.java), InventoryType.ENDER_CHEST)
        listener.onOpen(InventoryOpenEvent(view))

        val owner = NestedItems.ownerOf(box)!!
        val slot = PlayerEnder(player, 2)
        val rows = written.flatten()
        assertEquals(
            listOf(listOf(slot, Void, 1), listOf(Void, slot, 1), listOf(Void, Nested(owner, 0), 4)),
            rows.map { listOf(it.from, it.to, it.qty) },
        )
        assertTrue(rows.all { it.cause == Cause.CONTAINER_NAMED })
        assertTrue(rows[0].form.contentEquals(unnamed) && rows[1].form.contentEquals(codec.encode(box).form))
    }

    // The join's reconciliation reads the slots after they were named and books the change itself; naming
    // rows written here too would book the box twice whenever the reconciliation reads the ledger first.
    @Test
    fun `a full box named at the join is left to the join's reconciliation`() {
        val box = fullBox()
        own[0] = CraftItemStack.asBukkitMirror(box)
        listener.onJoin(PlayerJoinEvent(atFurnace().first, Component.empty()))

        assertEquals(
            listOf(listOf(Void, Nested(NestedItems.ownerOf(box)!!, 0), 4)),
            written.flatten().map { listOf(it.from, it.to, it.qty) },
        )
    }

    // The table deals its loot into the slots by itself: which got what is only seen once it has. What lay there is not of it,
    // and what a hopper took along in the same moment is.
    @Test
    fun `loot a chest cart rolled is filed in the slots it fell into`() {
        val cart = UUID.randomUUID()
        val slots = arrayOf(BukkitItemStack(Material.BONE, 3), null, BukkitItemStack(Material.BONE, 4), BukkitItemStack(Material.STONE, 9))
        val generated = listOf(Items.BONE to 5, Items.DIAMOND to 1).map { (item, n) -> Stack(codec.encode(NmsItemStack(item)).key, n) }
        val loot = LootListener(disabledPlugin(), codec, written::add)
        loot.recordLoot(inventoryStub(slots, InventoryType.CHEST, Inventory::class.java), generated, player) { EntitySlot(cart, it) }
        assertEquals(
            listOf(0 to 3, 2 to 2, 0 to 1).map { (slot, n) -> listOf(Void, EntitySlot(cart, slot), n, Cause.LOOT_GENERATE) },
            written.flatten().map { listOf(it.from, it.to, it.qty, it.cause) },
        )

        // With no slot free there was no room for the diamond, and it never was.
        written.clear()
        val full = inventoryStub(arrayOf(BukkitItemStack(Material.BONE, 5)), InventoryType.CHEST, Inventory::class.java)
        loot.recordLoot(full, generated, player) { EntitySlot(cart, it) }
        assertEquals(listOf(0 to 5), written.flatten().map { it.to.slot to it.qty })
    }

    // A box broken under an open window keeps what was in it, and what is read there is nowhere in the world.
    @Test
    fun `a window over a chest that was broken shows a chest that is gone`() {
        val (left, right) = List(2) { ChestBlockEntity(BlockPos(it, 64, 0), Blocks.CHEST.defaultBlockState()) }
        val both = CraftInventoryDoubleChest(CompoundContainer(left, right))
        assertFalse(isGone(both))
        right.setRemoved()
        assertTrue(isGone(both))
        assertFalse(isGone(CraftInventory(left)))
    }

    private fun fullBox() = NmsItemStack(Items.SHULKER_BOX).apply {
        set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(NmsItemStack(Items.DIAMOND, 4))))
    }

    private fun furnaceOpen(): Player {
        val (clicker, view) = atFurnace()
        listener.onOpen(InventoryOpenEvent(view))
        return clicker
    }

    private fun lastCause(clicker: Player, onCursor: Int): Cause {
        written.clear()
        cursor = BukkitItemStack(Material.STONE, onCursor)
        listener.recompute(clicker)
        return written.single().single().cause
    }

    // A command's pass can run before the command has touched the inventory, so its reason waits for
    // a later pass, and once spent it explains nothing more. A change names no end, so nothing marks it
    // used but the pass having gathered anything at all.
    @ParameterizedTest
    @EnumSource(Cause::class, names = ["CMD_GIVE", "CMD_ENCHANT"])
    fun `a command's reason waits for the pass that shows it and is spent there`(cause: Cause) {
        val clicker = furnaceOpen()
        val reason = if (cause == Cause.CMD_ENCHANT) mutation(cause, untilTick = 105) else Intent(cause, from = Void, untilTick = 105)
        listener.intend(clicker, reason)

        listener.recompute(clicker)
        assertEquals(emptyList<List<Transfer>>(), written)

        assertEquals(cause, lastCause(clicker, 3))
        assertEquals(Cause.DIRECT_NEW_ITEM, lastCause(clicker, 5))
    }

    // `/enchant` changes what the player holds: what the furnace they stand at smelts by the same pass is its own.
    @Test
    fun `a command's change leaves the slots of the block alone`() {
        val slots = arrayOfNulls<BukkitItemStack>(3)
        val (clicker, view) = atFurnace(slots)
        listener.onOpen(InventoryOpenEvent(view))
        listener.intend(clicker, mutation(Cause.CMD_ENCHANT, untilTick = 105))
        slots[2] = BukkitItemStack(Material.IRON_INGOT)
        listener.recompute(clicker)

        assertEquals(emptyList<List<Transfer>>(), written)
    }

    @ParameterizedTest
    @CsvSource("105, CMD_GIVE", "106, DIRECT_NEW_ITEM")
    fun `a command's reason waits through its last tick and no further`(lastPass: Int, explained: Cause) {
        val clicker = furnaceOpen()
        listener.intend(clicker, Intent(Cause.CMD_GIVE, from = Void, untilTick = 105))
        listener.recompute(clicker)
        tick = lastPass
        listener.recompute(clicker)

        assertEquals(explained, lastCause(clicker, 3))
    }

    // A click with an empty hand takes off what the mob has on: said on the mob's own tick, right after. What another takes off
    // it later is not the clicker's, whatever the ticks of the region it stands in by then.
    @ParameterizedTest
    @CsvSource("13, CONTAINER_REMOVE", "14, DIRECT_NEW_ITEM")
    fun `what comes off a mob is the clicker's while the mob itself is at that click`(then: Int, explained: Cause) {
        var lived = 10
        val mob = stub(
            Horse::class.java,
            mapOf(
                "getUniqueId" to world,
                "getTicksLived" to { _: Array<out Any?> -> lived },
                "getPersistentDataContainer" to stub(PersistentDataContainer::class.java, mapOf("isEmpty" to true)),
            ),
        )
        val clicker = furnaceOpen()
        val clicks = HolderListener(listener, codec, spawns.origins) { _, _ -> }
        clicks.onInteractEntity(PlayerInteractEntityEvent(clicker, mob, EquipmentSlot.HAND))
        lived = then
        val off = stub(
            EntityEquipmentChangedEvent.EquipmentChange::class.java,
            mapOf("oldItem" to BukkitItemStack(Material.STONE, 3), "newItem" to BukkitItemStack(Material.AIR)),
        )
        clicks.onEquipment(EntityEquipmentChangedEvent(mob, mapOf(EquipmentSlot.SADDLE to off)))

        assertEquals(explained, lastCause(clicker, 3))
    }

    // The death event is the last moment the slot of each dropped stack is known, and the pass after it
    // finds the whole inventory gone: each stack has to be booked once, out of its own slot, and the pass
    // must not write any of it off a second time.
    @Test
    fun `a death books each stack out of its own slot once and the pass adds nothing`() {
        own[0] = BukkitItemStack(Material.STONE, 64)
        own[1] = BukkitItemStack(Material.STONE, 64)
        own[2] = CraftItemStack.asBukkitCopy(
            NmsItemStack(Items.DIAMOND_SWORD).apply {
                enchant(ServerRegistries.access.lookupOrThrow(VanillaRegistries.ENCHANTMENT).getOrThrow(Enchantments.VANISHING_CURSE), 1)
            },
        )
        val clicker = furnaceOpen()
        val drops = mutableListOf(BukkitItemStack(Material.STONE, 64), BukkitItemStack(Material.STONE, 64))

        listener.onDeath(PlayerDeathEvent(clicker, stub(DamageSource::class.java), drops, 0, null, false))
        own.fill(null)
        listener.recompute(clicker)
        val stone = codec.encode(nmsView(drops[0])).key
        val spot = Spot(world, 1.5, 2.0, 3.5)
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        assertEquals(64, spawns.origins.claim(first, spot, stone, 64))
        assertEquals(64, spawns.origins.claim(second, spot, stone, 64))

        val rows = written.flatten()
        assertEquals(1, rows.size, "expected only the vanished sword, got ${rows.map { it.cause to it.from }}")
        val vanished = rows.single()
        assertEquals(
            Triple(Cause.DEATH_DESTROY_VANISHING, PlayerInv(player, 2), Void),
            Triple(vanished.cause, vanished.from, vanished.to),
        )
        assertEquals(1, vanished.qty)
        val dropped = spawns.rows()
        assertEquals(
            setOf(
                Triple(PlayerInv(player, 0), ItemEntityRef(first), 64),
                Triple(PlayerInv(player, 1), ItemEntityRef(second), 64),
            ),
            dropped.map { Triple(it.from, it.to, it.qty) }.toSet(),
        )
        assertEquals(listOf(Cause.DEATH_DROP, Cause.DEATH_DROP), dropped.map { it.cause })
    }

    private fun cutStone(consumed: Boolean): List<Transfer> {
        val cutter = arrayOfNulls<BukkitItemStack>(2)
        cutter[0] = BukkitItemStack(Material.STONE, 1)
        val (clicker, view) = seated(
            inventoryStub(cutter, InventoryType.STONECUTTER, StonecutterInventory::class.java),
            InventoryType.STONECUTTER,
        )

        listener.onOpen(InventoryOpenEvent(view))
        cutter[1] = BukkitItemStack(Material.STONE_SLAB, 2)
        listener.onClick(
            InventoryClickEvent(view, InventoryType.SlotType.RESULT, 1, ClickType.LEFT, InventoryAction.PICKUP_ALL),
        )
        if (consumed) cutter[0] = null
        cutter[1] = null
        cursor = BukkitItemStack(Material.STONE_SLAB, 2)
        listener.recompute(clicker)
        return written.single()
    }

    // A stonecutter hands back the stone it was given as slabs: one item turned into another rather
    // than a loss and a gain nobody can tie together.
    @Test
    fun `taking a stonecutter's result is one transformation of what went in`() {
        val transaction = cutStone(consumed = true)
        assertEquals(
            setOf(Container(world, 1, 2, 3, 0) to Void to 1, Void to PlayerCursor(player) to 2),
            transaction.map { it.from to it.to to it.qty }.toSet(),
        )
        assertEquals(2, transaction.size)
        assertEquals(
            setOf(Triple(Kind.MUTATE, Cause.STONECUTTER, Confidence.FACT)),
            transaction.map { Triple(it.kind, it.cause, it.confidence) }.toSet(),
        )
    }

    // In creative the input stays where it was, so the result has no item it could have changed from.
    @Test
    fun `a station result with nothing consumed is a movement and not a mutation`() {
        val row = cutStone(consumed = false).single()
        assertEquals(Void to PlayerCursor(player), row.from to row.to)
        assertEquals(Kind.TRANSFER, row.kind)
    }

    // A storage block keeps its slots when the window closes, so only a cursor comes back from it; a
    // grid or a station hands back what was left in it.
    @Test
    fun `a closed chest hands back only the cursor, a grid hands back its slots`() {
        assertFalse(returnsOnClose(InventoryType.CHEST.name, cursorEmpty = true))
        assertTrue(returnsOnClose(InventoryType.CHEST.name, cursorEmpty = false))
        assertTrue(returnsOnClose(InventoryType.WORKBENCH.name, cursorEmpty = true))
    }

    // A grid closes holding stone 40, dirt 20, stone 20 and stone 20, with room for 15 stone left: the
    // first stack overflows by 25 and both later ones fall whole.
    @Test
    fun `a drop out of a closing window is booked to the stack it fell from`() {
        val stone = "stone".toByteArray()
        val left = listOf(stone to 40, "dirt".toByteArray() to 20, stone to 20, stone to 20)
        assertEquals(3, closingSlot(left, stone, 20))
        assertEquals(0, closingSlot(left, stone, 25))
        assertEquals(0, closingSlot(left, stone, 64))
        assertEquals(null, closingSlot(left, "gold".toByteArray(), 20))
    }

    private fun <T : Inventory> inventoryStub(slots: Array<BukkitItemStack?>, type: InventoryType, kind: Class<T>): T {
        val block = blockAt(world, 1, 2, 3)
        return stub(
            kind,
            mapOf(
                "getType" to type,
                "getSize" to slots.size,
                "getItem" to { args: Array<out Any?> -> slots[args[0] as Int] },
                "getHolder" to stub(BlockInventoryHolder::class.java, mapOf("getBlock" to block)),
            ),
        )
    }
}
