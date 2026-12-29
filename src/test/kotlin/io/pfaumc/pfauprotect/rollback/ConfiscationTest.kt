package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.threadedregions.scheduler.AsyncScheduler
import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.OneLedger
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.captureListener
import io.pfaumc.pfauprotect.command.Crossing
import io.pfaumc.pfauprotect.command.crosses
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.owe
import io.pfaumc.pfauprotect.playerStub
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.Exchange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RunNote
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.testCodec
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.item.DyeColor
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.bukkit.Material
import org.bukkit.Server
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.PlayerInventory
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.function.Consumer
import java.util.logging.Logger
import net.kyori.adventure.text.Component as ChatText
import org.bukkit.inventory.ItemStack as BukkitItemStack

internal val charlie = UUID.fromString("00000000-0000-4000-8000-0000000000c3")

/** Loot on its way: a chest it was taken from, and what the ledger says of who has it. */
open class TracedLoot : OneLedger() {
    internal val world = UUID.fromString("00000000-0000-4000-8000-000000000007")
    internal val diamond = byteArrayOf(9)
    internal val stone = byteArrayOf(3)
    internal val chest = Container(world, 1, 64, 1, 0)

    // A chest of the thief's own, far away.
    internal val his = Container(world, 500, 64, 500, 3)
    internal val older = Container(world, 600, 64, 600, 0)

    internal fun returned(lead: Holder, qty: Int) = returned(lead to qty)

    internal fun returned(vararg leads: Pair<Holder, Int>): Tally {
        val id = log.forms.lookup(diamond)!!
        return Tally().apply { leads.mapTo(traces) { (lead, qty) -> Trace(lead, id, qty) } }
    }

    // Summed, so a debt split over several entries counts all of them rather than whichever came last.
    internal fun summed(owed: List<Owed>): Map<Taker, Int> = owed.groupingBy { it.taker }.fold(0) { sum, item -> sum + item.qty }

    internal fun owed(tally: Tally): Map<Taker, Int> = summed(owedFor(log, tally))

    internal fun pile() = ItemEntityRef(UUID.randomUUID())

    internal fun reader(vararg named: UUID, inward: Boolean = true, outward: Boolean = true) =
        HandReader(log, 0..Long.MAX_VALUE, named.toSet(), inward, outward) {
            crosses(it, Crossing(inward, outward, containers = true)) { false }
        }

    internal fun moves(inward: Boolean, outward: Boolean) = reader(alice, inward = inward, outward = outward).movesOf(alice)!!

    internal fun owedBy(moves: List<HandMove>) = moves.flatMap { it.owed }.groupingBy { it.taker }.fold(0) { sum, owed -> sum + owed.qty }

    internal fun owedByForm(moves: List<HandMove>) =
        moves.flatMap { it.owed }.groupingBy { it.taker to it.formId }.fold(0) { sum, owed -> sum + owed.qty }

    internal fun deathOf(vararg drops: ItemEntityRef) = EntityRow(
        0, 64, 0, T0, 1, 0, EntityKind.PLAYER_DIED, Cause.PLAYER_KILLED,
        "minecraft:player", alice, actor = bob, drops = drops.map { it.uuid },
    )

    internal fun stackOf(item: Item, n: Int): BukkitItemStack = CraftItemStack.asBukkitCopy(ItemStack(item, n))

    internal fun toolsOf(codec: ItemFormCodec, vararg plugin: Pair<String, Any?>, entities: Map<UUID, Entity> = emptyMap()): Tools {
        val spawns = Spawns()
        val capture = captureListener(codec, spawns.origins)
        val attribution = Attribution(log.registries, BlockLogs(dir.resolve("blocks"), log))
        val captures = Captures(
            capture,
            WorldItemListener(codec, spawns.coalescer, spawns.origins, capture, attribution),
            MobInventories(codec, spawns.coalescer, NoPlacedForms, {}) { _, _ -> },
        )
        val running = stub(Plugin::class.java, mapOf("isEnabled" to true) + plugin)
        return Tools(running, log, codec, captures, { uuid, then -> then(entities[uuid]) }) {
            log.submit(it)
        }
    }

    // A diamond the ledger knows, and hands to put it into; what is left for another thread is done at once.
    internal inner class Gems {
        private val codec = ItemFormCodec(log.registries, ServerRegistries.access)

        @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
        private val atOnce = stub(
            AsyncScheduler::class.java,
            mapOf(
                "runNow" to { a: Array<out Any?> ->
                    val task = { (a[1] as Consumer<Any?>).accept(null) }
                    held?.add(task) ?: task()
                    null
                },
            ),
        )

        var stopping = false

        /** Where tasks wait to be run, rather than run at once. */
        var held: ArrayDeque<() -> Unit>? = null
        val tools = toolsOf(
            codec,
            "isEnabled" to { _: Array<out Any?> -> !stopping },
            "getLogger" to Logger.getAnonymousLogger(),
            "getServer" to stub(
                Server::class.java,
                mapOf("getAsyncScheduler" to atOnce, "getPlayer" to { a: Array<out Any?> -> online?.takeIf { it.uniqueId == a[0] } }),
            ),
        )
        var online: Player? = null
        val giving = Giving(tools)
        val id = codec.encode(ItemStack(Items.DIAMOND)).form.let { gem ->
            log.submit(Transfer(Cause.PICKUP, Void, PlayerInv(bob, 0), gem, null, 32, T0))
            log.drain()
            log.forms.lookup(gem)!!
        }

        fun give(player: Player, n: Int, order: Order) = giving.toPlayer(player, Gift(id, n), Made(ItemStack(Items.DIAMOND)), order)
    }

    internal fun carrying(
        slots: Array<BukkitItemStack?>,
        crafting: Array<BukkitItemStack?> = emptyArray(),
        answers: Map<String, Any?> = emptyMap(),
    ): Player {
        fun put(all: Array<out Any?>): Any {
            val left = HashMap<Int, BukkitItemStack>()
            for ((i, stack) in (all[0] as Array<*>).withIndex()) {
                val free = slots.indexOf(null)
                if (free < 0) left[i] = stack as BukkitItemStack else slots[free] = stack as BukkitItemStack
            }
            return left
        }
        val inventory = stub(
            PlayerInventory::class.java,
            mapOf(
                "getSize" to slots.size,
                "getItem" to { a: Array<out Any?> -> slots[a[0] as Int] },
                "setItem" to { a: Array<out Any?> -> null.also { slots[a[0] as Int] = a[1] as BukkitItemStack? } },
                "addItem" to ::put,
            ),
        )

        @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
        val scheduler = stub(
            EntityScheduler::class.java,
            mapOf("run" to { a: Array<out Any?> -> stub(ScheduledTask::class.java).also { (a[1] as Consumer<Any?>).accept(it) } }),
        )
        lateinit var player: Player
        val grid = stub(
            Inventory::class.java,
            mapOf(
                "getType" to InventoryType.CRAFTING,
                "getSize" to crafting.size,
                "getHolder" to { _: Array<out Any?> -> player },
                "getItem" to { a: Array<out Any?> -> crafting[a[0] as Int] },
                "setItem" to { a: Array<out Any?> -> null.also { crafting[a[0] as Int] = a[1] as BukkitItemStack? } },
            ),
        )
        val slotType = { a: Array<out Any?> -> if (a[0] == 0) InventoryType.SlotType.RESULT else InventoryType.SlotType.CRAFTING }
        val shut = stub(InventoryView::class.java, mapOf("getTopInventory" to grid, "getSlotType" to slotType))
        player = playerStub(
            bob,
            mapOf(
                "getName" to "Bob",
                "isDead" to false,
                "getPersistentDataContainer" to stub(PersistentDataContainer::class.java, lenient = true),
                "getInventory" to inventory,
                "getEnderChest" to stub(Inventory::class.java, mapOf("getSize" to 0)),
                "getOpenInventory" to shut,
                "getScheduler" to scheduler,
            ) + answers,
        )
        return player
    }
}

class ConfiscationTest : TracedLoot() {
    // Bob put the loot into a chest of his own far away: what he no longer holds is looked for there,
    // newest first, and a chest he only took from is no stash.
    @Test
    fun `the chests a carrier put the loot into are where the rest is looked for`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), older, diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), his, diamond, null, 5, T0 + 2))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 5), chest, stone, null, 1, T0 + 3))
        log.drain()

        val tally = returned(PlayerInv(bob, 4), 7).apply { since = T0 }
        val owed = owedFor(log, tally).single()
        assertEquals(listOf(Stash(his.copy(slot = 0), 5), Stash(older, 2)), owed.trail.stashes)
        // Written with the debt of an offline player, whose join follows the stashes again from it.
        assertEquals(T0, owed.since)
    }

    // A debt with no window behind it has nothing to follow, and the loot bob hid would stay his.
    @Test
    fun `an offline carrier's debt is followed on join from when its window opened`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), his, diamond, null, 7, T0 + 2))
        log.drain()
        log.owe(bob, log.forms.lookup(diamond)!!, 7, alice, since = T0)

        val owed = trailsOf(log, bob, log.owedBy(bob)).values.single()
        assertEquals(listOf(Stash(his.copy(slot = 0), 7)), owed.trail.stashes)
    }

    // Bob packed the loot into a shulker box and broke it. Left lying, the box is the pile the loot is
    // taken out of; picked up and set down again far away, it is a container like the chests.
    @Test
    fun `the loot packed into a box is followed to where the box is now`() {
        val box = byteArrayOf(41)
        val stood = Container(world, 20, 64, 20, 0)
        val owner = UUID.randomUUID()
        val pile = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 16, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), stood, diamond, null, 16, T0 + 1))
        log.submit(
            listOf(
                Transfer(Cause.BLOCK_DROP, WorldBlock(world, 20, 64, 20), Void, box, null, 1, T0 + 100, actor = bob),
                Transfer(Cause.BLOCK_DROP, Void, pile, box, null, 1, T0 + 100, actor = bob),
            ),
        )
        log.submit(Transfer(Cause.CONTAINER_BREAK_PACK, stood, Nested(owner, 0), diamond, null, 16, T0 + 140))
        log.drain()
        val tally = returned(PlayerInv(bob, 4), 16).apply { since = T0 }

        val lying = owedFor(log, tally).single()
        assertEquals(listOf(Lying(pile.uuid)), lying.trail.boxes.map { it.pile })

        val far = Container(world, 900, 64, 900, 5)
        log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(bob, 7), box, null, 1, T0 + 200))
        log.submit(Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(owner, 0), far, diamond, null, 16, T0 + 300))
        log.drain()
        val setDown = owedFor(log, tally).single()
        // Where the box stood first there is nothing of his any more.
        assertEquals(listOf(Stash(far.copy(slot = 0), 16)), setDown.trail.stashes)
        assertTrue(setDown.trail.boxes.isEmpty())
    }

    // Bob crafted the loot into a block: the block stands for nine diamonds, and is what is looked for once
    // his hands and his chests have none of them.
    @Test
    fun `what a carrier crafted the loot into stands for it`() {
        val block = byteArrayOf(57)
        val table = Container(world, 9, 64, 9, 0)
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 9, T0))
        log.submit(
            (1..9).map { Transfer(Cause.CRAFT_CONSUME, table.copy(slot = it), Void, diamond, null, 1, T0 + 1) } +
                Transfer(Cause.CRAFT_RESULT, Void, PlayerInv(bob, 5), block, null, 1, T0 + 1),
        )
        log.drain()

        val tally = returned(PlayerInv(bob, 4), 9).apply { since = T0 }
        val conversion = owedFor(log, tally).single().trail.conversions.single()
        assertEquals(log.forms.lookup(block), conversion.made)
        assertEquals(listOf(9, 1, 1), listOf(conversion.standsFor(1), conversion.outOf(9), conversion.outOf(3)))
    }

    // Bob took something out of a plugin's window, which keeps no rows of its own: following him reads past
    // it rather than failing the whole rollback.
    @Test
    fun `what a carrier took out of a menu nobody owns does not stop the following`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 9, T0))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, MenuSlot(3, 0), PlayerInv(bob, 6), stone, null, 1, T0 + 1))
        log.drain()

        val tally = returned(PlayerInv(bob, 4), 9).apply { since = T0 }
        assertTrue(owedFor(log, tally).single().trail.conversions.isEmpty())
    }

    // Bob built steps of the loot that the same rollback takes away: those are back already, and only what he
    // set where the rollback does not reach is still owed.
    @Test
    fun `what a carrier set as blocks the rollback takes away is not owed again`() {
        val steps = WorldBlock(world, 3, 64, 3)
        val elsewhere = WorldBlock(world, 300, 64, 300)
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(bob, 4), steps, diamond, null, 1, T0 + 1))
        log.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(bob, 4), elsewhere, diamond, null, 1, T0 + 2))
        log.drain()

        val tally = returned(PlayerInv(bob, 4), 7).apply {
            since = T0
            undone += steps
        }
        assertEquals(mapOf(Carrier(bob) to 6), owed(tally))
        tally.undone += elsewhere
        tally.traces.clear()
        tally.traces += Trace(PlayerInv(bob, 4), log.forms.lookup(diamond)!!, 2)
        assertEquals(emptyMap<Taker, Int>(), owed(tally))
    }

    // A hopper carried what fell out of the broken chest into the one Bob set in its place, which gives way to the first: gone
    // with it, unless what it holds stays there.
    @Test
    fun `what lies in a chest that is put back over another is taken out of it`() {
        val fell = pile()
        log.submit(Transfer(Cause.HOPPER_PULL_GROUND, fell, chest, diamond, null, 10, T0 + 1))
        log.drain()
        val tally = returned(fell, 10).apply { undone += WorldBlock(world, chest.x, chest.y, chest.z) }
        assertEquals(emptyMap<Taker, Int>(), owed(tally))
        tally.kept += WorldBlock(world, chest.x, chest.y, chest.z)
        assertEquals(mapOf<Taker, Int>(Stored(chest.copy(slot = 0)) to 10), owed(tally))
    }

    // Bob carried the diamonds to a chest of his own in the same area, and the rollback took them back
    // out of it. Taking them from his hands as well would take his own diamonds.
    @Test
    fun `what a rollback took out of the taker's own chest is not taken from him again`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.drain()
        val id = log.forms.lookup(diamond)!!
        val tally = returned(PlayerInv(bob, 4), 7).apply { traces += Trace(PlayerInv(bob, 4), id, -5) }

        assertEquals(mapOf(Carrier(bob) to 2), owed(tally))
    }

    // A chest broken open: the pile fell, part of it merged into another pile that Alice picked up, and
    // the rest still lies there. Each part is owed where it is now.
    @Test
    fun `a dropped pile is followed through a merge to the player who picked it up`() {
        val fell = ItemEntityRef(UUID.randomUUID())
        val other = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 10, T0))
        log.submit(Transfer(Cause.ITEM_MERGE, fell, other, diamond, null, 4, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, other, PlayerInv(alice, 0), diamond, null, 4, T0 + 2))
        log.drain()

        assertEquals(mapOf(Lying(fell.uuid) to 6, Carrier(alice) to 4), owed(returned(fell, 10)))
    }

    // Four of ten merged into a pile that was full with them, and one more came to the six after: it cannot have gone with
    // the four, whichever of the two is looked for first.
    @Test
    fun `what came to a pile after part of it went is found lying there`() {
        val (fell, full, late) = List(3) { pile() }
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 10, T0))
        log.submit(Transfer(Cause.ITEM_MERGE, fell, full, diamond, null, 4, T0 + 1))
        log.submit(Transfer(Cause.DISPENSER_EJECT, chest, late, diamond, null, 1, T0 + 2))
        log.submit(Transfer(Cause.ITEM_MERGE, late, fell, diamond, null, 1, T0 + 3))
        log.drain()

        val lying = mapOf(Lying(fell.uuid) to 7, Lying(full.uuid) to 4)
        assertEquals(lying, owed(returned(fell to 10, late to 1)))
        assertEquals(lying, owed(returned(late to 1, fell to 10)))
        assertEquals(mapOf(Lying(fell.uuid) to 1), owed(returned(late, 1)))
    }

    // Ten more came to the pile and Charlie took six; Alice had had two before that. What came last is asked of who took last.
    @Test
    fun `whoever took from a pile before the loot was in it took none of it`() {
        val (mine, loot, late) = List(3) { pile() }
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), mine, diamond, null, 5, T0))
        log.submit(Transfer(Cause.PICKUP, mine, PlayerInv(alice, 0), diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, loot, diamond, null, 10, T0 + 2))
        log.submit(Transfer(Cause.ITEM_MERGE, loot, mine, diamond, null, 10, T0 + 3))
        log.submit(Transfer(Cause.PICKUP, mine, PlayerInv(charlie, 0), diamond, null, 13, T0 + 4))
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, late, diamond, null, 1, T0 + 5))
        log.submit(Transfer(Cause.ITEM_MERGE, late, mine, diamond, null, 1, T0 + 6))
        log.drain()
        val from = owed(returned(loot to 10, late to 1))
        assertEquals(null, from[Carrier(alice)], "$from")
        assertEquals(11, from.values.sum())
    }

    // A cow the rollback brought back dropped beef when it died, and Bob ate none of it yet: the whole
    // pile it was born as is owed by whoever picked it up.
    @Test
    fun `a pile that fell out of what came back is owed whole`() {
        val pile = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.MOB_DROP, Void, pile, diamond, null, 3, T0))
        log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(bob, 2), diamond, null, 3, T0 + 1))
        log.drain()

        assertEquals(mapOf(Carrier(bob) to 3), owed(Tally().apply { piles += Fell(pile.uuid, chest) }))
    }

    // The griefer's hopper under the broken chest swallowed what fell and passed two of the five down into his chest,
    // out of which he took one. Each part is owed where it is.
    @Test
    fun `what a hopper took off the ground is owed by the hopper and by what it fed`() {
        val fell = pile()
        val hopper = Container(world, 1, 63, 1, 2)
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 5, T0))
        log.submit(Transfer(Cause.HOPPER_PULL_GROUND, fell, hopper, diamond, null, 5, T0 + 1))
        log.submit(Transfer(Cause.HOPPER_PUSH, hopper, his, diamond, null, 1, T0 + 2))
        log.submit(Transfer(Cause.HOPPER_PUSH, hopper, his, diamond, null, 1, T0 + 3))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, his, PlayerInv(bob, 0), diamond, null, 1, T0 + 4))
        log.drain()

        val parts = mapOf(Stored(hopper.copy(slot = 0)) to 3, Stored(his.copy(slot = 0)) to 1, Carrier(bob) to 1)
        assertEquals(parts, owed(returned(fell, 5)))
    }

    // The same rollback undoes the hopper's own posting as well: what it took out there is back, and is not owed again.
    @Test
    fun `a hop the rollback undoes at both ends is owed by nobody`() {
        val fell = pile()
        val hopper = Container(world, 1, 63, 1, 2)
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 5, T0))
        log.submit(Transfer(Cause.HOPPER_PULL_GROUND, fell, hopper, diamond, null, 5, T0 + 1))
        log.submit(Transfer(Cause.HOPPER_PUSH, chest.copy(slot = 7), hopper, diamond, null, 2, T0 + 2))
        log.drain()
        val id = log.forms.lookup(diamond)!!
        val pulled = log.holderEntries(hopper, 0, Long.MAX_VALUE).first()

        val tally = returned(fell, 5).apply { traces += Trace(fell, id, -5, Leaving(hopper, pulled.txId)) }
        assertEquals(emptyMap<Taker, Int>(), owed(tally))
        // Drained straight out of the chest, with the hopper outside the radius: two of the seven in it.
        tally.traces += Trace(hopper, id, 2, Leaving(chest.copy(slot = 7), pulled.txId + 1))
        assertEquals(mapOf(Stored(hopper.copy(slot = 0)) to 2), owed(tally))
        tally.traces += Trace(chest.copy(slot = 7), id, -2, Leaving(hopper, pulled.txId + 1))
        assertEquals(emptyMap<Taker, Int>(), owed(tally))
    }

    @Test
    fun `a pile a mob picked up is owed by the mob`() {
        val fell = pile()
        val hand = EntitySlot(UUID.randomUUID(), 1)
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 1, T0))
        log.submit(Transfer(Cause.ITEM_PICKUP_BY_MOB, fell, hand, diamond, null, 1, T0 + 1))
        log.drain()

        assertEquals(mapOf(Stored(hand.copy(slot = 0)) to 1), owed(returned(fell, 1)))
    }

    // Put away with the cursor, with F over the slot, and into a chest cart or a donkey: a stash each.
    @Test
    fun `loot put away with the mouse, out of the off hand or into an entity is looked for there too`() {
        val cart = EntitySlot(UUID.randomUUID(), 4)
        val hands = listOf(PlayerCursor(bob) to his, PlayerEquip(bob, 40) to older, PlayerInv(bob, 0) to cart)
        for ((n, put) in hands.withIndex()) {
            val (hand, stash) = put
            log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, hand, diamond, null, 7, T0 + n))
            log.submit(Transfer(Cause.CONTAINER_ADD, hand, stash, diamond, null, 7, T0 + 10 + n))
        }
        // The crafting grid is the player's own, not a place to put things away.
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerCursor(bob), EntitySlot(bob, 1), diamond, null, 1, T0 + 20))
        log.drain()

        val tally = returned(PlayerInv(bob, 0), 7).apply { since = T0 }
        val stashes = listOf(cart.copy(slot = 0), older, his.copy(slot = 0)).map { Stash(it, 7) }
        assertEquals(stashes, owedFor(log, tally).single().trail.stashes)
    }

    // Bob threw the loot to Charlie, and put some into a chest Charlie emptied: once Bob has none, Charlie has it.
    @Test
    fun `what a thief let go of is looked for with who has it now`() {
        val thrown = pile()
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), thrown, diamond, null, 4, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 3, T0 + 2))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), his, diamond, null, 3, T0 + 3))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, his, PlayerInv(charlie, 1), diamond, null, 3, T0 + 4))
        log.drain()

        val owed = owedFor(log, returned(PlayerInv(bob, 4), 7).apply { since = T0 }).single()
        assertEquals(Carrier(bob) to 7, owed.taker to owed.qty)
        assertEquals(mapOf(Carrier(charlie) to 6, Lying(thrown.uuid) to 1), summed(owed.trail.passed))
    }

    // Bob moved stone about all day before he threw the diamonds to Charlie: more rows than one look into his hands reads.
    @Test
    fun `a long history of other items does not hide who has the loot now`() {
        val thrown = pile()
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        for (n in 1..5_001) log.submit(Transfer(Cause.QUICK_MOVE, PlayerInv(bob, 1), PlayerInv(bob, 2), stone, null, 1, T0 + n))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), thrown, diamond, null, 7, T0 + 6_000))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 7, T0 + 6_001))
        log.drain()

        val owed = owedFor(log, returned(PlayerInv(bob, 4), 7).apply { since = T0 }).single()
        assertEquals(mapOf<Taker, Int>(Carrier(charlie) to 7), summed(owed.trail.passed))
    }

    // Let go of earlier, the chunks would be gone before Bob's own thread came to ask what lies in them.
    @Test
    fun `chunks are held until the last of a taking is through`() {
        val gems = Gems()
        val queued = ArrayDeque<() -> Unit>()

        @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
        val slow = stub(
            EntityScheduler::class.java,
            mapOf(
                "run" to { a: Array<out Any?> ->
                    stub(ScheduledTask::class.java).also { queued += { (a[1] as Consumer<Any?>).accept(it) } }
                },
            ),
        )
        gems.online = carrying(arrayOf(stackOf(Items.DIAMOND, 3)), answers = mapOf("getScheduler" to slow))
        var over = 0
        val order = Order(alice, sender = null, T0 + 1_000, errands = Errands { over++ })
        Pursuit(gems.tools, gems.giving, order).take(listOf(Owed(Carrier(bob), gems.id, 3)))
        order.errands.end()
        assertEquals(0, over)
        while (queued.isNotEmpty()) queued.removeFirst()()
        assertEquals(1, over)
    }

    // Bob has left, and it is a region's own task that finds it out: his debt is filed by a task of its own.
    @Test
    fun `the debt of a thief who left is not written where the rollback runs`() {
        val queued = ArrayList<() -> Unit>()

        @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
        val async = stub(
            AsyncScheduler::class.java,
            mapOf("runNow" to { a: Array<out Any?> -> null.also { queued += { (a[1] as Consumer<Any?>).accept(null) } } }),
        )
        val tools = toolsOf(testCodec(), "getServer" to stub(Server::class.java, mapOf("getAsyncScheduler" to async)))
        val heard = ArrayList<Int>()
        Pursuit(tools, Giving(tools), Order(alice, sender = null)) { _, n, _ -> heard += n }.take(listOf(Owed(Carrier(bob), 5, 3)))

        assertEquals(0 to emptyList<Int>(), log.owedBy(bob).size to heard)
        queued.single()()
        assertEquals(listOf(3) to listOf(3), log.owedBy(bob).map { it.qty } to heard)
    }

    // No item can be made of what the ledger has for this one, as of an item a later build dropped.
    @Test
    fun `what could not be put down again is left for the next rollback`() {
        val gems = Gems()
        val pile = pile()
        val spot = WorldBlock(world, 1, 64, 1)
        log.submit(Transfer(Cause.CMD_DATA_MERGE, pile, Void, stone, null, 6, T0, actor = alice, spot = spot))
        log.drain()
        val out = log.holderEntries(pile, T0, T0)
        HandWork(gems.tools, gems.giving).unmake(out, Commanded(out).laid(Spent(), 7), Order(alice, sender = null, run = 7))
        log.drain()
        assertTrue(log.compensated(out.map { it.ref }).isEmpty())

        // It takes a while to tell: by then this rollback is undone, and the next has marked them anew.
        val refs = out.map { it.ref }
        val late = ArrayDeque<() -> Unit>().also { gems.held = it }
        HandWork(gems.tools, gems.giving).unmake(out, Commanded(out).laid(Spent(), 7), Order(alice, sender = null, run = 7))
        gems.tools.unmark(refs, alice)
        gems.tools.mark(stone, alice, refs)
        while (late.isNotEmpty()) late.removeFirst()()
        log.drain()
        assertEquals(refs.toSet(), log.compensated(refs).keys)
    }

    // Two came to the pile and five went: three are to be put down. Of six a thief made four good, and two are.
    @Test
    fun `what could not be put down leaves the next rollback just as much`() {
        val gems = Gems()
        val spot = WorldBlock(world, 1, 64, 1)
        val work = HandWork(gems.tools, gems.giving)
        val order = Order(alice, sender = null, run = 7)
        val (both, shared) = pile() to pile()
        log.submit(Transfer(Cause.CMD_DATA_MERGE, Void, both, stone, null, 2, T0, actor = alice, spot = spot))
        log.submit(Transfer(Cause.CMD_DATA_MERGE, both, Void, stone, null, 5, T0 + 1, actor = alice, spot = spot))
        log.submit(Transfer(Cause.CMD_DATA_MERGE, shared, Void, stone, null, 6, T0, actor = alice, spot = spot))
        log.drain()
        val rows = log.holderEntries(both, T0, T0 + 1)
        val put = Commanded(rows).laid(Spent(), 7)
        assertEquals(listOf(3), put.map { it.gift.qty })
        work.unmake(rows, put, order)
        val out = log.holderEntries(shared, T0, T0)
        val part = Commanded(out).laid(Spent(out.associate { it.ref to 4 }), 7)
        assertEquals(listOf(2), part.map { it.gift.qty })
        work.unmake(out, part, order)
        log.drain()
        assertTrue(log.compensated(rows.map { it.ref }).isEmpty())
        assertEquals(out.map { it.ref }.toSet(), log.compensated(out.map { it.ref }).keys)
    }

    // Bob took 32 out of a chest and threw 10 to Alice: he has 22, gets those 10 back, and all 32 are taken. The two run
    // side by side, and whichever comes first he is to keep none.
    @Test
    fun `what a player did not have is taken when the same rollback gives it to them`() {
        val gems = Gems()
        for (givenFirst in listOf(true, false)) {
            val order = Order(alice, sender = null, T0 + 1_000)
            val slots = arrayOf(stackOf(Items.DIAMOND, 22), null, null)
            val player = carrying(slots)
            val taken = ArrayList<Int>()
            val steps = listOf(
                { gems.give(player, 10, order) },
                {
                    Pursuit(gems.tools, gems.giving, order) { _, n, _ -> taken += n }
                        .fromPlayer(player, listOf(Owed(Carrier(bob), gems.id, 32)))
                },
            )
            (if (givenFirst) steps else steps.reversed()).forEach { it() }

            assertEquals(0 to 32, slots.sumOf { it?.amount ?: 0 } to taken.sum(), "given first: $givenFirst")
        }
    }

    // Bob threw all 32 to Alice and has no room for them: he gets them on his next join, and is to give them up then.
    @Test
    fun `what a player has no room for is taken when they get it`() {
        val gems = Gems()
        for (givenFirst in listOf(true, false)) {
            val order = Order(alice, sender = null, T0 + 1_000)
            val player = carrying(arrayOf(stackOf(Items.STONE, 64)))
            val steps = listOf(
                { gems.give(player, 32, order) },
                { Pursuit(gems.tools, gems.giving, order).fromPlayer(player, listOf(Owed(Carrier(bob), gems.id, 32))) },
            )
            (if (givenFirst) steps else steps.reversed()).forEach { it() }

            val debts = log.owedBy(bob)
            assertEquals(listOf(-32, 32), debts.map { it.qty }.sorted(), "given first: $givenFirst")
            log.forgive(debts)
        }
    }

    // The game empties his hands when he comes back to life.
    @Test
    fun `the dead get what is theirs once they are alive`() {
        val gems = Gems()
        val slots = arrayOfNulls<BukkitItemStack>(3)
        gems.give(carrying(slots, answers = mapOf("isDead" to true)), 5, Order(alice, sender = null, T0 + 1_000))
        assertEquals(listOf(null, null, null) to listOf(-5), slots.toList() to log.owedBy(bob).map { it.qty })
    }

    // An earlier rollback still has five for Bob, for want of room. Two losses of this one look for them.
    @Test
    fun `what a player is still to get is asked of them once`() {
        val gems = Gems()
        log.owe(bob, Debt(gems.id, -5, alice))
        val order = Order(alice, sender = null, T0 + 1_000)
        val gone = ArrayList<Int>()
        repeat(2) {
            Pursuit(gems.tools, gems.giving, order, gone = { _, n -> gone += n })
                .fromPlayer(carrying(arrayOfNulls(1)), listOf(Owed(Carrier(bob), gems.id, 4)))
        }
        assertEquals(listOf(-5, 1, 4), log.owedBy(bob).map { it.qty }.sorted())
        assertEquals(3, gone.sum(), "and the rest is nowhere")
    }

    // Undoing the rollback that left Bob with none, Alice is to get her ten from him before he has got his 32.
    @Test
    fun `an undone giving back waits for what its player is to get`() {
        val gems = Gems()
        val order = Order(alice, sender = null, T0 + 1_000)
        val slots = arrayOfNulls<BukkitItemStack>(3)
        val player = carrying(slots)
        gems.online = player
        val move = HandMove(alice, back = true, listOf(Owed(Carrier(bob), gems.id, 10)), emptyList(), Origin(undoes = true))
        HandWork(gems.tools, gems.giving).restore(move, PlayerInv(alice, 0), order)
        gems.give(player, 32, order)

        assertEquals(22 to listOf(-10), slots.sumOf { it?.amount ?: 0 } to log.owedBy(alice).map { it.qty })
    }

    // Bob and Alice threw ten each on one pile, Charlie picked ten up and the rest despawned: he has ten of the loot, not
    // ten for each of them. Who needs them first is known only when their own hands have been looked into.
    @Test
    fun `what two thieves threw on one pile is asked for once`() {
        val thrown = pile()
        for (thief in listOf(bob, alice)) {
            log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(thief, 4), diamond, null, 10, T0))
            log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(thief, 4), thrown, diamond, null, 10, T0 + 1))
        }
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 10, T0 + 2))
        log.submit(Transfer(Cause.ITEM_DESPAWN, thrown, Void, diamond, null, 10, T0 + 3))
        log.drain()

        val owed = owedFor(log, returned(PlayerInv(bob, 4) to 10, PlayerInv(alice, 4) to 10).apply { since = T0 })
        val passed = owed.map { it.trail.passed.single() }
        assertEquals(listOf(Carrier(charlie) to 10, Carrier(charlie) to 10), passed.map { it.taker to it.qty })
        val claimed = listOf(passed[1].claim(4), passed[0].claim(10), passed[1].claim(6))
        assertEquals(listOf(4, 6, 0), claimed.map { ways -> ways.sumOf { it.second } })
    }

    // Half of what the two threw was picked up, half still lies there: whichever of them comes to need it first, and in
    // whatever order, the two find all of it between them.
    @Test
    fun `what still lies there does not hide from one thief what another picked up`() {
        val thrown = pile()
        for (thief in listOf(bob, alice)) {
            log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(thief, 4), thrown, diamond, null, 10, T0 + 1))
        }
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 10, T0 + 2))
        log.drain()

        fun found(vararg order: Int): List<Pair<Taker, Int>> {
            val both = returned(PlayerInv(bob, 4) to 10, PlayerInv(alice, 4) to 10).apply { since = T0 }
            val owed = owedFor(log, both)
            return order.flatMap { thief ->
                var left = 10
                owed[thief].trail.passed.map { one -> one.taker to one.claim(left).sumOf { it.second }.also { left -= it } }
            }.filter { it.second > 0 }
        }
        val all = setOf(Lying(thrown.uuid) to 10, Carrier(charlie) to 10)
        assertEquals(all, found(0, 1).toSet())
        assertEquals(all, found(1, 0).toSet())
        assertEquals(10, found(0).sumOf { it.second })
        assertEquals(10, found(1).sumOf { it.second })
    }

    // Bob was offline when Charlie paid for Alice with the ten he had picked up. Bob's join finds none of it at Charlie's,
    // and neither does a rollback of somebody else's theft; once that rollback is undone, both do.
    @Test
    fun `what somebody paid already for one thief is not asked of them for another`() {
        val thrown = pile()
        for (thief in listOf(bob, alice)) {
            log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(thief, 4), thrown, diamond, null, 10, T0 + 1))
        }
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 10, T0 + 2))
        log.submit(Transfer(Cause.ITEM_DESPAWN, thrown, Void, diamond, null, 10, T0 + 3))
        log.drain()
        val id = log.forms.lookup(diamond)!!
        val run = T0 + 1_000
        val tally = returned(PlayerInv(alice, 4), 10).apply { since = T0 }
        val passed = owedFor(log, tally).single().trail.passed.single()
        val paid = Owed(passed.taker, id, 10).answering(Shares(listOf(Share(chest, 10))).along(passed.claim(10)))
        val settled = Order(null, sender = null, run).settle(paid, 10, Party(PlayerInv(charlie, 0), T0))
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, run, notes = settled))
        log.owe(bob, Debt(id, 10, alice, T0, answer = Answer(run, id, listOf(Share(chest, 10)))))
        log.drain()
        fun atJoin() = trailsOf(log, bob, log.owedBy(bob)).values.single().trail.passed
        fun byAnother() = owedFor(log, tally, Spent(log.asked())).single().trail.passed

        assertEquals(emptyList<Owed>(), atJoin() + byAnother())
        log.exchange(Exchange(undone = log.settled(run, chest).associateWith { 10 }))
        assertEquals(listOf(10, 10), (atJoin() + byAnother()).map { it.qty })
    }

    // Bob took three and put them back, and took ten elsewhere: the first chest is square, and answers for nothing.
    @Test
    fun `a place that got as much as it gave up is not among those a debt answers for`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 13, T0))
        log.drain()
        val id = log.forms.lookup(diamond)!!
        val tally = Tally().apply {
            since = T0
            for ((place, qty) in listOf(chest to 3, chest to -3, older to 10)) traces += Trace(PlayerInv(bob, 4), id, qty, Leaving(place))
        }
        val owed = owedFor(log, tally).single()
        val rows = Order(null, sender = null, T0 + 1_000)
            .answered(owed, listOf(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 10, T0 + 1_000)), Party(PlayerInv(bob, 0)))
        assertEquals(listOf(older to 10), rows.flatMap { it.notes }.map { (it as Settlement).share.place to it.share.qty })
    }

    // Before the theft Bob had thrown Charlie diamonds of his own, and Charlie had taken some from the pile the loot
    // fell into later.
    @Test
    fun `what changed hands before the loot was there is not the loot`() {
        val (gift, thrown) = pile() to pile()
        val dave = UUID.randomUUID()
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), gift, diamond, null, 7, T0))
        log.submit(Transfer(Cause.PICKUP, gift, PlayerInv(charlie, 0), diamond, null, 7, T0 + 1))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), thrown, diamond, null, 20, T0 + 2))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 20, T0 + 3))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0 + 10))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), thrown, diamond, null, 7, T0 + 11))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(dave, 0), diamond, null, 7, T0 + 12))
        log.drain()

        val stolen = log.holderEntries(chest, T0 + 10, T0 + 10).single()
        val left = Leaving(chest, stolen.txId, stolen.timestamp)
        val tally = Tally().apply {
            since = T0
            traces += Trace(PlayerInv(bob, 4), stolen.itemFormId, 7, left)
        }
        assertEquals(mapOf<Taker, Int>(Carrier(dave) to 7), summed(owedFor(log, tally).single().trail.passed))
    }

    // Bob owes one from the chest and still has it; the ten Alice lost to him went on to Charlie. Where Bob's one might be
    // looked for is no reason to find Alice's gone.
    @Test
    fun `where a debt may be looked for later is not spent`() {
        val (fell, thrown) = pile() to pile()
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 1, T0))
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 0), fell, diamond, null, 10, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, fell, PlayerInv(bob, 5), diamond, null, 10, T0 + 2))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 5), thrown, diamond, null, 10, T0 + 3))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), diamond, null, 10, T0 + 4))
        log.drain()

        val spent = Spent()
        val owed = owedFor(log, returned(PlayerInv(bob, 4), 1).apply { since = T0 }, spent).single()
        assertEquals(mapOf<Taker, Int>(Carrier(charlie) to 1), summed(owed.trail.passed))
        assertEquals(mapOf<Taker, Int>(Carrier(charlie) to 10), summed(Fallen(log, deathOf(fell), spent = spent).restitution()))
    }

    // Bob packed the loot into a shulker box, broke it and put the box into a chest: the box is looked into there.
    @Test
    fun `a box of loot put away as an item is looked for where it was put`() {
        val name = UUID.randomUUID()
        val box = testCodec().encode(ItemStack(Items.SHULKER_BOX).also { NestedItems.mark(it, name) }).key.form
        val stood = Container(world, 20, 64, 20, 0)
        val fell = pile()
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), stood, diamond, null, 16, T0 + 1))
        log.submit(
            listOf(
                Transfer(Cause.BLOCK_DROP, WorldBlock(world, 20, 64, 20), Void, box, null, 1, T0 + 100, actor = bob),
                Transfer(Cause.BLOCK_DROP, Void, fell, box, null, 1, T0 + 100, actor = bob),
            ),
        )
        log.submit(Transfer(Cause.CONTAINER_BREAK_PACK, stood, Nested(name, 0), diamond, null, 16, T0 + 140))
        log.submit(Transfer(Cause.PICKUP, fell, PlayerInv(bob, 7), box, null, 1, T0 + 200))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 7), his, box, null, 1, T0 + 300))
        log.drain()

        val owed = owedFor(log, returned(PlayerInv(bob, 4), 16).apply { since = T0 }).single()
        assertEquals(listOf(Stash(his.copy(slot = 0), 16, name)), owed.trail.stashes)
    }

    // Three from each slot fell, the piles merged, Bob picked three up and three still lie there: six between the two
    // losses, not six each. The same for what fell out of a killed player.
    @Test
    fun `two losses merged into one pile are owed once between them`() {
        val first = pile()
        val second = pile()
        for ((pile, slot) in listOf(first to 0, second to 1)) {
            log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, slot), pile, diamond, null, 3, T0))
        }
        log.submit(Transfer(Cause.ITEM_MERGE, second, first, diamond, null, 3, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, first, PlayerInv(bob, 0), diamond, null, 3, T0 + 2))
        log.drain()

        val once = mapOf(Lying(first.uuid) to 3, Carrier(bob) to 3)
        assertEquals(once, owed(returned(first to 3, second to 3)))
        assertEquals(once, summed(Fallen(log, deathOf(first, second)).restitution()))
    }

    // The second debt fails: the first is forgiven and never settled again, the second and what follows it stay.
    @Test
    fun `debts settled before one that fails are forgiven`() {
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 7, T0))
        log.drain()
        val id = log.forms.lookup(diamond)!!
        for (qty in 1..3) log.owe(bob, id, qty, alice)
        val settled = ArrayList<Int>()

        assertThrows<IllegalStateException> {
            settleEach(log.owedBy(bob), log::forgive) {
                check(it.qty != 2) { "the region is gone" }
                settled += it.qty
            }
        }
        assertEquals(listOf(1), settled)
        assertEquals(listOf(2, 3), log.owedBy(bob).map { it.qty })
        // One whose item the ledger cannot name is not settled at all.
        log.owe(bob, id + 1000, -1, alice)
        assertEquals(listOf(-1), unnamed(log, log.owedBy(bob)).map { it.qty })
    }

    // The chest's diamonds were dropped and Bob picked them up: the slot posting leads to the pile and the
    // pile is also among what fell out of what came back, and he owes them once.
    @Test
    fun `a pile a slot posting leads to is not owed a second time as a pile`() {
        val fell = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.CONTAINER_BREAK_DROP, chest, fell, diamond, null, 5, T0))
        log.submit(Transfer(Cause.PICKUP, fell, PlayerInv(bob, 0), diamond, null, 5, T0 + 1))
        log.drain()

        val tally = returned(fell, 5).apply { piles += Fell(fell.uuid, chest) }
        assertEquals(mapOf(Carrier(bob) to 5), owed(tally))
    }

    // A break writes the block's item off and the drop's birth in one transaction. Once the block is back,
    // what fell out of it is owed by whoever picked it up — but only if every position the transaction
    // took was put back.
    @Test
    fun `the drops of a break are owed only once every position of it came back`() {
        val here = WorldBlock(world, 2, 64, 2)
        val there = WorldBlock(world, 3, 64, 2)
        val drop = ItemEntityRef(UUID.randomUUID())
        log.submit(
            listOf(
                Transfer(Cause.BLOCK_DROP, here, Void, stone, null, 1, T0, actor = bob),
                Transfer(Cause.BLOCK_DROP, there, Void, stone, null, 1, T0, actor = bob),
                Transfer(Cause.BLOCK_DROP, Void, drop, stone, null, 2, T0, actor = bob),
            ),
        )
        log.submit(Transfer(Cause.PICKUP, drop, PlayerInv(bob, 1), stone, null, 2, T0 + 1))
        log.drain()
        val loss = log.holderEntries(here, 0, Long.MAX_VALUE).single()

        val half = Tally().apply {
            restored += here
            breaks += loss
        }
        assertTrue(owed(half).isEmpty(), "half the break came back")
        // Each position read brings its own loss row of the one transaction.
        val whole = Tally().apply {
            restored += listOf(here, there)
            breaks += listOf(loss, log.holderEntries(there, 0, Long.MAX_VALUE).single())
        }
        assertEquals(mapOf(Carrier(bob) to 2), owed(whole))
    }

    @Test
    fun `what one taker owes of one item more than once is owed as one sum`() {
        val other = Container(world, 2, 64, 1, 0)
        val merged = merged(
            listOf(
                Owed(Carrier(bob), 1, 3, Trail(stashes = listOf(Stash(chest, 2)))),
                Owed(Carrier(bob), 1, 4, Trail(stashes = listOf(Stash(chest, 4), Stash(other, 1)))),
                Owed(Carrier(bob), 2, 5),
                Owed(Carrier(alice), 1, 6),
            ),
        ).associateBy { it.taker to it.formId }

        val sums = mapOf((Carrier(bob) to 1L) to 7, (Carrier(bob) to 2L) to 5, (Carrier(alice) to 1L) to 6)
        assertEquals(sums, merged.mapValues { it.value.qty })
        assertEquals(listOf(Stash(chest, 4), Stash(other, 1)), merged.getValue(Carrier(bob) to 1L).trail.stashes)
    }
}

/** What Bob took out of the chest and where it went from him. */
open class LootMoves : TracedLoot() {
    internal val inBob = PlayerInv(bob, 4)
    internal val id by lazy { log.forms.lookup(diamond)!! }

    internal fun follow(qty: Int): Trail {
        log.drain()
        return owedFor(log, returned(inBob, qty).apply { since = T0 }).single().trail
    }

    internal fun move(from: Holder, to: Holder, qty: Int, at: Long, cause: Cause = Cause.CONTAINER_ADD) =
        move(diamond, from to to, qty, at, cause)

    internal fun move(form: ByteArray, ends: Pair<Holder, Holder>, qty: Int, at: Long, cause: Cause = Cause.CONTAINER_ADD) =
        log.submit(Transfer(cause, ends.first, ends.second, form, null, qty, T0 + at))
}

/** Where what a thief put away is looked for, and how much of it is theirs. */
class PutAwayTest : LootMoves() {
    // What a bundle is named by is read off an item, and that needs the game's registries.
    init {
        testCodec()
    }

    private fun craft(at: Long, from: Pair<ByteArray, Int>, to: ByteArray, vararg made: Int) = log.submit(
        listOf(Transfer(Cause.CRAFT_CONSUME, EntitySlot(bob, 1), Void, from.first, null, from.second, T0 + at)) +
            made.mapIndexed { slot, qty -> Transfer(Cause.CRAFT_RESULT, Void, PlayerInv(bob, 10 + slot), to, null, qty, T0 + at) },
    )

    // Bob holds the loot in his crafting grid as the rollback runs, over the block that is to come of it: his passes write
    // nothing of the grid off, and shut, it would fall back into his hands.
    @Test
    fun `loot is taken out of a grid that stands open`() {
        val gems = Gems()
        val grid = arrayOf(stackOf(Items.DIAMOND, 1), stackOf(Items.DIAMOND, 20), null)
        val taken = ArrayList<Int>()
        val player = carrying(arrayOf(stackOf(Items.DIAMOND, 5)), grid)
        Pursuit(gems.tools, gems.giving, Order(alice, sender = null, T0 + 1_000)) { _, n, _ -> taken += n }
            .fromPlayer(player, listOf(Owed(Carrier(bob), gems.id, 12)))

        assertEquals(listOf(12), taken)
        assertEquals(listOf(1, 13, null), grid.map { it?.amount })
        log.drain()
        assertEquals(listOf(-7), log.holderEntries(EntitySlot(bob, 0), 0, Long.MAX_VALUE).map { it.qty })
    }

    // The nine stolen diamonds are a block by now, and a second block in Bob's hands is his own.
    @Test
    fun `what was made of the loot is taken in its place and the taking ends once`() {
        val gems = Gems()
        val order = Order(alice, sender = null, T0 + 1_000)
        val block = ItemFormCodec(log.registries, ServerRegistries.access).encode(ItemStack(Items.DIAMOND_BLOCK)).form
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, PlayerInv(bob, 0), block, null, 2, T0))
        log.drain()
        val slots = arrayOf(stackOf(Items.DIAMOND_BLOCK, 2), null)
        gems.online = carrying(slots)
        var ended = 0
        val taken = ArrayList<Int>()
        val trail = Trail(conversions = listOf(Conversion(log.forms.lookup(block)!!, 9, 1)))
        val owed = listOf(Owed(Carrier(bob), gems.id, 7, trail).at(chest))
        Pursuit(gems.tools, gems.giving, order, ended = { ended++ }) { _, n, _ -> taken += n }.fromPlayer(gems.online!!, owed)

        assertEquals(listOf(7) to 1, taken to ended)
        assertEquals(listOf(Material.DIAMOND_BLOCK to 1, Material.DIAMOND to 2), slots.map { it?.type to it?.amount })
        log.drain()
        val swap = log.settled(order.run, chest).single().swap!!
        assertEquals(listOf(1, 2), listOf(swap.tookQty, swap.gaveQty))
    }

    // Of the 32 he took Bob put five back, and into the common chest ten and took ten out again: what lies in either is others'.
    @Test
    fun `a chest gives up no more than the thief left in it`() {
        move(chest, inBob, 32, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, chest, 5, 1)
        move(inBob, older, 10, 2)
        move(older, inBob, 10, 3, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 12, 4)
        move(his, inBob, 4, 5, cause = Cause.CONTAINER_REMOVE)
        assertEquals(listOf(Stash(his.copy(slot = 0), 8)), follow(27).stashes)
    }

    // Ten of the loot went into the common chest and Charlie had them out: the ten Dave put in after are Dave's.
    @Test
    fun `a chest others emptied since holds none of the thief's`() {
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 10, 1)
        move(his, PlayerInv(charlie, 0), 10, 2, cause = Cause.CONTAINER_REMOVE)
        move(PlayerInv(alice, 0), his, 10, 3)
        assertEquals(emptyList<Stash>(), follow(10).stashes)
    }

    // Charlie took the stack up and laid it into another slot of the chest.
    @Test
    fun `loot moved about in a chest by others is still the thief's`() {
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 10, 1)
        move(his, PlayerCursor(charlie), 10, 2, cause = Cause.CURSOR_TAKE)
        move(PlayerCursor(charlie), his.copy(slot = 9), 10, 3, cause = Cause.CURSOR_PLACE)
        assertEquals(listOf(Stash(his.copy(slot = 0), 10)), follow(10).stashes)
    }

    // Taken out by a rollback and laid back by the undoing of it, the loot is there for a rollback made anew.
    @Test
    fun `what an undoing laid back into a chest is taken out of it again`() {
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 10, 1)
        val paid = Settlement(T0 + 5, 0, Share(chest, 10), Party(inBob, source = his.copy(slot = 0)))
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 10, T0 + 5, notes = listOf(paid)))
        log.drain()
        val out = log.holderEntries(his, T0 + 5, T0 + 5).single()
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 10, T0 + 9, reverts = listOf(out.ref)))
        assertEquals(listOf(Stash(his.copy(slot = 0), 10)), follow(10).stashes)
    }

    // Three of the four in the chest were Bob's loot. A rollback took them out, and undone gave them into his hands.
    @Test
    fun `what an undoing gave into the thief's hands is not in the chest any more`() {
        move(chest, inBob, 3, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 3, 1)
        move(PlayerInv(charlie, 0), his, 1, 2)
        assertEquals(3, follow(3).stashes.single().most)
        val paid = Settlement(T0 + 10, id, Share(chest, 3), Party(PlayerInv(bob, 0), T0, T0 + 9, source = his.copy(slot = 0)))
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 3, T0 + 10, notes = listOf(paid)))
        log.drain()
        assertEquals(emptyList<Stash>(), follow(3).stashes)
        val out = log.holderEntries(his, 0, Long.MAX_VALUE).single { it.qty < 0 }.ref
        log.exchange(Exchange(undone = log.settled(T0 + 10, chest).associateWith { 3 }))
        log.submit(Transfer(Cause.ROLLBACK, Void, inBob, diamond, null, 3, T0 + 20, reverts = listOf(out)))
        assertEquals(emptyList<Stash>(), follow(3).stashes)
    }

    // One was taken out of the chest for Bob, laid back, and taken again as that was undone: whose it was, nothing says any more.
    @Test
    fun `what is taken again as an undoing is undone is not in the chest`() {
        move(chest, inBob, 3, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 3, 1)
        move(PlayerInv(charlie, 0), his, 2, 2)
        fun last() = log.drain().let { log.holderEntries(his, 0, Long.MAX_VALUE).last().ref }
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 1, T0 + 10))
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 1, T0 + 20, reverts = listOf(last())))
        assertEquals(3, follow(3).stashes.single().most)
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 1, T0 + 30, reverts = listOf(last())))
        assertEquals(2, follow(3).stashes.single().most)
    }

    // Bob's chest was broken with the loot in it, and somebody set another one there: what is in that is theirs.
    @Test
    fun `a chest set where the thief's was broken is not looked into`() {
        move(chest, inBob, 7, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 7, 1)
        move(his, pile(), 7, 2, cause = Cause.CONTAINER_BREAK_DROP)
        move(PlayerInv(alice, 0), his, 20, 3)
        assertEquals(emptyList<Stash>(), follow(7).stashes)
    }

    // An earlier rollback has had the seven out of Bob's chest already, and with a second theft he owes seven more.
    @Test
    fun `what a rollback took out of a chest is not in it to be taken again`() {
        move(chest, inBob, 14, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 7, 1)
        val party = Party(inBob, source = his.copy(slot = 0))
        val paid = Settlement(T0 + 5, 0, Share(chest, 7), party)
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 7, T0 + 5, notes = listOf(paid)))
        assertEquals(emptyList<Stash>(), follow(7).stashes)
    }

    // The bundle goes into Bob's chest, to Charlie or on the ground as one item, and no row says what is in it.
    @Test
    fun `loot in a bundle is looked for in that bundle wherever it went`() {
        val name = UUID.randomUUID()
        val bundle = testCodec().encode(ItemStack(Items.BUNDLE).also { NestedItems.mark(it, name) }).key.form
        assertEquals(name, NestedItems.ownerIn(bundle))
        assertEquals(null, NestedItems.ownerIn(diamond))
        // The tag's words typed on an anvil name nobody's bundle, nor hide the name of one that has it.
        val typed = ItemStack(Items.BUNDLE)
        typed.set(DataComponents.CUSTOM_NAME, Component.literal("pfauprotect_owner and sixteen more"))
        assertEquals(null, NestedItems.ownerIn(testCodec().encode(typed).key.form))
        NestedItems.mark(typed, name)
        assertEquals(name, NestedItems.ownerIn(testCodec().encode(typed).key.form))
        move(chest, inBob, 7, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, Nested(name, 0), 7, 1, cause = Cause.BUNDLE_INSERT)
        assertEquals(emptyList<Stash>(), follow(7).stashes, "in his hands still")

        move(bundle, PlayerInv(bob, 5) to his, 1, 2)
        assertEquals(listOf(Stash(his.copy(slot = 0), 7, name)), follow(7).stashes)

        val fell = pile()
        move(bundle, his to PlayerInv(bob, 5), 1, 3, Cause.CONTAINER_REMOVE)
        move(bundle, PlayerInv(bob, 5) to fell, 1, 4, Cause.DROP_FROM_HAND)
        assertEquals(listOf(Lying(fell.uuid)), follow(7).boxes.map { it.pile })

        move(bundle, fell to PlayerInv(charlie, 0), 1, 5, Cause.PICKUP)
        move(bundle, PlayerInv(charlie, 0) to older, 1, 6)
        assertEquals(listOf(Stash(older, 7, name)), follow(7).stashes)
    }

    // Bob paid for five that were in a cart; it stands over a hopper line since, and three of them are gone with it.
    @Test
    fun `what left a cart after a long history is not given back with it`() {
        val cart = EntitySlot(UUID.randomUUID(), 0)
        val (first, second) = T0 + 10_000 to T0 + 20_000
        move(chest, inBob, 5, 0, cause = Cause.CONTAINER_REMOVE)
        log.drain()
        log.fileRun(RunNote(first, first + 100, alice))
        val paid = Settlement(first, id, Share(cart, 5), Party(PlayerInv(bob, 0), T0))
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, first + 50, notes = listOf(paid)))
        for (i in 0 until 600L) {
            move(his, cart, 1, 10_200 + i, Cause.HOPPER_PUSH)
            move(cart, his, 1, 10_200 + i, Cause.HOPPER_PULL_CONTAINER)
        }
        move(cart, his, 3, 10_900, Cause.HOPPER_PULL_CONTAINER)
        log.drain()
        val undid = listOf(Undid(cart, WorldBlock(world, 1, 64, 1), first + 10))
        val undoing = Undoing(log, undid, emptyList(), Order(alice, sender = null, second), Spent(), hands = false)
        assertEquals(listOf(bob to -2), undoing.owing.map { (who, debt) -> who to debt.qty })
    }

    // Six shulker boxes with some of it in each, every one broken and set down again elsewhere.
    @Test
    fun `loot is followed into every box it was put into however many they are`() {
        move(chest, inBob, 6, 0, cause = Cause.CONTAINER_REMOVE)
        val far = List(6) { Container(world, 900 + it, 64, 0, 0) }
        for ((i, stands) in far.withIndex()) {
            val (stood, box) = Container(world, 700 + i, 64, 0, 0) to Nested(UUID.randomUUID(), 0)
            move(inBob, stood, 1, 10L + i)
            move(stood, box, 1, 20L + i, Cause.CONTAINER_BREAK_PACK)
            move(box, stands, 1, 30L + i, Cause.CONTAINER_PLACE_UNPACK)
        }
        assertEquals(far.toSet(), follow(6).stashes.mapTo(HashSet()) { it.at })
    }

    // Bob put five into the bundle and two later on. What others have in it besides is theirs: all the losses that lead there,
    // each counting from when it was, take no more than seven of it between them, and nor does the next rollback.
    @Test
    fun `what is in a bundle is asked for once over all the losses and all the rollbacks`() {
        val name = UUID.randomUUID()
        val bundle = testCodec().encode(ItemStack(Items.BUNDLE).also { NestedItems.mark(it, name) }).key.form
        for ((at, qty) in listOf(0L to 5, 50L to 2)) {
            move(chest, inBob, qty, at, cause = Cause.CONTAINER_REMOVE)
            move(inBob, Nested(name, 0), qty, at + 1, cause = Cause.BUNDLE_INSERT)
        }
        move(PlayerInv(alice, 1), Nested(name, 0), 10, 55, cause = Cause.BUNDLE_INSERT)
        val fell = pile()
        move(bundle, PlayerInv(bob, 5) to his, 1, 60)
        log.drain()
        fun trails(asked: Map<out Any, Int> = emptyMap()): List<Trail> {
            val trails = Trails(log, Tracer(Histories(log, T0), Spent(asked)))
            return listOf(5 to T0, 6 to T0, 2 to T0 + 40).map { (qty, since) -> trails.pursue(bob, id, qty, since).trail }
        }
        val put = trails().map { it.stashes.single() }
        assertEquals(listOf(7, 7, 2), put.map { it.most })
        assertEquals(listOf(5, 2, 0), put.map { it.claim(5) })
        // What was not found there after all is the others' to look for.
        put[0].unused(4)
        assertEquals(listOf(2, 2), listOf(put[2].claim(6), put[1].claim(6)))

        move(bundle, his to PlayerInv(bob, 5), 1, 70, Cause.CONTAINER_REMOVE)
        move(bundle, PlayerInv(bob, 5) to fell, 1, 71, Cause.DROP_FROM_HAND)
        log.drain()
        assertEquals(listOf(5, 2, 0), trails().map { it.boxes.single().room.claim(5) })

        move(bundle, fell to PlayerInv(charlie, 0), 1, 72, Cause.PICKUP)
        log.drain()
        val passed = trails().map { it.passed.single() }
        val asked = passed[0].claim(5) + passed[2].claim(5)
        assertEquals(listOf(5, 2), asked.map { it.second })
        // On record with what was asked for, it is known to the rollback after this one.
        val ref = asked.map { it.first!! }.distinct().single()
        fun next(asked: Map<out Any, Int>) = trails(asked).flatMap { it.passed }.map { one -> one.claim(5).sumOf { it.second } }
        assertEquals(listOf(2, 0, 0), next(mapOf(ref to 5)))
        // What Bob puts in after that is more to look for, and leaves what was asked for asked.
        move(inBob, Nested(name, 0), 3, 74, cause = Cause.BUNDLE_INSERT)
        log.drain()
        assertEquals(listOf(5, 0, 0), next(mapOf(ref to 5)))

        fun paid(by: UUID, n: Int, at: Long, got: PostingRef? = null) {
            val settled = Settlement(T0 + at, id, Share(chest, n, got), Party(PlayerInv(by, 0), T0, T0 + at - 1, source = his))
            log.submit(Transfer(Cause.ROLLBACK, Nested(name, 0), Void, diamond, null, n, T0 + at, notes = listOf(settled)))
            log.drain()
        }
        // Paid out of the bundle itself, it is off only once; what another paid out of it for a loss of their own is not Bob's.
        paid(charlie, 5, 80, ref)
        paid(alice, 4, 81)
        assertEquals(listOf(5, 0, 0), next(log.asked()))
        paid(bob, 3, 82)
        assertEquals(listOf(2, 0, 0), next(log.asked()))
        // Out of hands: Charlie had the bundle in his, and Alice, who paid that very moment, never did.
        fun paidByHand(by: UUID, at: Long) {
            val settled = Settlement(T0 + at, id, Share(chest, 1), Party(PlayerInv(by, 0), T0, T0 + at - 1))
            log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, T0 + at, notes = listOf(settled)))
            move(Nested(name, 0), Void, 1, at, cause = Cause.ROLLBACK)
            log.drain()
        }
        paidByHand(charlie, 83)
        assertEquals(listOf(2, 0, 0), next(log.asked()))
        paidByHand(alice, 9_000)
        assertEquals(listOf(1, 0, 0), next(log.asked()))
        // The three Bob paid out of it come back into his hands, and are not in it for that.
        val out = log.holderEntries(Nested(name, 0), T0 + 82, T0 + 82).single().ref
        log.submit(Transfer(Cause.ROLLBACK, Void, PlayerInv(bob, 9), diamond, null, 3, T0 + 9_500, reverts = listOf(out)))
        log.drain()
        assertEquals(listOf(1, 0, 0), next(log.asked()))
        // Nor did Alice pay out of it for having it now, by whatever way.
        move(bundle, Void to PlayerInv(alice, 0), 1, 9_600)
        log.drain()
        assertEquals(listOf(1, 0, 0), next(log.asked()))
    }

    // Charlie had Bob's one out before the box was broken with Alice's in it. What he puts later where another box stands by then was
    // not in this one.
    @Test
    fun `what is put back after a box was broken was not in it`() {
        val (stood, box) = Container(world, 700, 64, 0, 0) to Nested(UUID.randomUUID(), 0)
        move(chest, inBob, 1, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, stood, 1, 1)
        move(stood, PlayerInv(charlie, 0), 1, 2, Cause.CONTAINER_REMOVE)
        move(PlayerInv(alice, 0), stood, 1, 3)
        broken(stood, box, 1, 10)
        assertEquals(0, follow(1).boxes.size)
        move(PlayerInv(charlie, 0), stood, 1, 20)
        assertEquals(0, follow(1).boxes.size)
    }

    private fun broken(stood: Container, box: Nested, qty: Int, time: Long) {
        val fall = listOf(WorldBlock(world, stood.x, stood.y, stood.z) to Void, Void to pile())
        log.submit(fall.map { (from, to) -> Transfer(Cause.BLOCK_DROP, from, to, byteArrayOf(9), null, 1, T0 + time) })
        move(stood, box, qty, time, Cause.CONTAINER_BREAK_PACK)
    }

    // Bob put six into a shulker box with four of somebody else's, in a base where other things come and go without end.
    @Test
    fun `no more is asked for of a box than the thief put into it`() {
        val (stood, box) = Container(world, 700, 64, 0, 0) to Nested(UUID.randomUUID(), 0)
        repeat(4_200) {
            move(stone, Void to stood.copy(slot = 5), 1, 0)
            move(stone, stood.copy(slot = 5) to Void, 1, 1)
        }
        move(chest, inBob, 6, 0, cause = Cause.CONTAINER_REMOVE)
        move(PlayerInv(charlie, 0), stood, 4, 5)
        move(inBob, stood, 6, 10)
        broken(stood, box, 10, 20)
        assertEquals(6, follow(6).boxes.single().room.most)

        move(box, Void, 2, 30, cause = Cause.ROLLBACK)
        assertEquals(4, follow(6).boxes.single().room.most)
        // Set down where it was, and broken and set down there again, it has as many of his in it as before.
        fun again(time: Long) {
            move(box, stood, 8, time, Cause.CONTAINER_PLACE_UNPACK)
            log.drain()
            assertEquals(4, follow(6).stashes.single().most)
            broken(stood, box, 8, time + 5)
            assertEquals(4, follow(6).boxes.single().room.most)
        }
        again(40)
        again(50)
    }

    // Bob broke the box he had put three into, and put it into his chest; Charlie took it from there, and threw it away.
    @Test
    fun `a box is looked for past everybody who had it`() {
        val (stood, box) = Container(world, 720, 64, 0, 0) to Nested(UUID.randomUUID(), 0)
        val shell = testCodec().encode(ItemStack(Items.SHULKER_BOX).also { NestedItems.mark(it, box.ownerId) }).key.form
        val (fell, lies) = pile() to pile()
        move(chest, inBob, 3, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, stood, 3, 1)
        val fall = listOf(WorldBlock(world, 720, 64, 0) to Void, Void to fell)
        log.submit(fall.map { (from, to) -> Transfer(Cause.BLOCK_DROP, from, to, shell, null, 1, T0 + 10) })
        move(stood, box, 3, 10, Cause.CONTAINER_BREAK_PACK)
        move(shell, fell to PlayerInv(bob, 5), 1, 11, Cause.PICKUP)
        move(shell, PlayerInv(bob, 5) to his, 1, 12)
        move(shell, his to PlayerInv(charlie, 0), 1, 13, Cause.CONTAINER_REMOVE)
        val had = follow(3).passed.single()
        assertEquals(Triple(Carrier(charlie), 3, box.ownerId), Triple(had.taker, had.qty, had.trail.inside))

        move(shell, PlayerInv(charlie, 0) to lies, 1, 14, Cause.DROP_FROM_HAND)
        assertEquals(lies.uuid, follow(3).boxes.single().pile.entity)
    }

    // Bob gave the bundle to Charlie, who had two of their own in it, and took five out: three of Bob's four, and one is left. Alice
    // had something of hers out of it before that.
    @Test
    fun `what somebody took out of a bundle is asked of their hands`() {
        val name = UUID.randomUUID()
        val bundle = testCodec().encode(ItemStack(Items.BUNDLE).also { NestedItems.mark(it, name) }).key.form
        val fell = pile()
        move(Nested(name, 0), PlayerInv(alice, 1), 3, 0, cause = Cause.BUNDLE_EXTRACT)
        move(Void, Nested(name, 0), 3, 0, cause = Cause.BUNDLE_INSERT)
        move(chest, inBob, 4, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, Nested(name, 0), 4, 1, cause = Cause.BUNDLE_INSERT)
        move(bundle, PlayerInv(bob, 5) to fell, 1, 2, Cause.DROP_FROM_HAND)
        move(bundle, fell to PlayerInv(charlie, 0), 1, 3, Cause.PICKUP)
        move(PlayerInv(charlie, 1), Nested(name, 0), 2, 4, cause = Cause.BUNDLE_INSERT)
        move(Nested(name, 0), PlayerInv(charlie, 1), 5, 5, cause = Cause.BUNDLE_EXTRACT)
        assertEquals(listOf(name to 1, null to 3), follow(4).passed.map { it.trail.inside to it.qty })

        // Dave took the last one out and put it into his chest. What Charlie paid is not asked of them again, and Dave's is.
        val (dave, chestOfDave) = UUID(0, 77) to Container(world, 730, 64, 0, 0)
        move(Nested(name, 0), PlayerInv(dave, 1), 1, 6, cause = Cause.BUNDLE_EXTRACT)
        move(PlayerInv(dave, 1), chestOfDave, 1, 7)
        val (charlies, daves) = follow(4).passed.partition { it.taker == Carrier(charlie) }.toList().map { it.single() }
        assertEquals(listOf(chestOfDave), daves.trail.stashes.map { it.at })
        paid(charlie, charlies.claim(3).single(), 8)
        assertEquals(listOf(Carrier(dave) to 1), asked(bob, 1).map { it.taker to it.claim(1).sumOf { (_, n) -> n } })
    }

    private fun asked(who: UUID, n: Int): List<Owed> {
        log.drain()
        return Trails(log, Tracer(Histories(log, T0), Spent(log.asked()))).pursue(who, id, n, T0).trail.passed
    }

    private fun paid(by: UUID, way: Pair<PostingRef?, Int>, at: Long) {
        val settled = Settlement(T0 + at, id, Share(chest, way.second, way.first), Party(PlayerInv(by, 0), T0, T0 + at - 1))
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, way.second, T0 + at, notes = listOf(settled)))
        log.drain()
    }

    // Bob and Alice put three each into one bundle and Charlie took all six out. Out of another of Bob's they paid three while
    // they had it, and took the last two out after that.
    @Test
    fun `who paid for one loss out of a bundle answers for the rest of what they took`() {
        val (shared, other) = Nested(UUID.randomUUID(), 0) to Nested(UUID.randomUUID(), 0)
        for ((at, thief) in listOf(bob, alice).withIndex()) {
            move(chest, PlayerInv(thief, 1), 3, 0, cause = Cause.CONTAINER_REMOVE)
            move(PlayerInv(thief, 1), shared, 3, at + 1L, cause = Cause.BUNDLE_INSERT)
        }
        move(shared, PlayerInv(charlie, 1), 6, 3, cause = Cause.BUNDLE_EXTRACT)
        paid(charlie, asked(bob, 3).flatMap { it.claim(3) }.single(), 4)
        assertEquals(listOf(0, 3), listOf(bob, alice).map { who -> asked(who, 3).flatMap { it.claim(3) }.sumOf { it.second } })

        val dave = UUID(0, 77)
        move(chest, PlayerInv(dave, 1), 5, 0, cause = Cause.CONTAINER_REMOVE)
        move(PlayerInv(dave, 1), other, 5, 10, cause = Cause.BUNDLE_INSERT)
        val bundle = testCodec().encode(ItemStack(Items.BUNDLE).also { NestedItems.mark(it, other.ownerId) }).key.form
        move(bundle, Void to PlayerInv(charlie, 0), 1, 11, Cause.PICKUP)
        log.drain()
        val put = log.holderEntries(other, T0, T0 + 10).single().ref
        move(other, Void, 3, 21, cause = Cause.ROLLBACK)
        paid(charlie, put to 3, 21)
        move(other, PlayerInv(charlie, 1), 2, 9_000, cause = Cause.BUNDLE_EXTRACT)
        assertEquals(2, asked(dave, 2).flatMap { it.claim(2) }.sumOf { it.second })
    }

    // Charlie took both thieves' loot out, answered for it, one time in hand and one still owing, and put as many of their own in.
    @Test
    fun `what was asked for out of a bundle stays asked for whoever has it no more`() {
        val paidFor = listOf(bob, alice).mapIndexed { at, thief ->
            val bundle = Nested(UUID.randomUUID(), 0)
            move(chest, PlayerInv(thief, 1), 4, 0, cause = Cause.CONTAINER_REMOVE)
            move(PlayerInv(thief, 1), bundle, 4, at + 1L, cause = Cause.BUNDLE_INSERT)
            move(bundle, PlayerInv(charlie, 1), 4, 3, cause = Cause.BUNDLE_EXTRACT)
            val way = asked(thief, 4).flatMap { it.claim(4) }.single()
            if (thief == bob) {
                paid(charlie, way, 4)
            } else {
                log.owe(charlie, Debt(id, 4, null, T0, answer = Answer(T0 + 5, id, listOf(Share(chest, 4, way.first)))))
            }
            move(PlayerInv(charlie, 1), bundle, 4, 6, cause = Cause.BUNDLE_INSERT)
            asked(thief, 4).flatMap { it.claim(4) }.sumOf { it.second }
        }
        assertEquals(listOf(0, 0), paidFor)
    }

    // Bob has none in his hands, and the box he had put them into is gone from where it lay: they are given out of nothing.
    @Test
    fun `what was looked for on and not found is said to be beyond reach`() {
        val gems = Gems()
        val said = ArrayList<String>()
        val hear = { a: Array<out Any?> -> said += PlainTextComponentSerializer.plainText().serialize(a[0] as ChatText) }
        val sender = stub(CommandSender::class.java, mapOf("sendMessage" to hear))
        val gone = ArrayList<Int>()
        val lost = Trail(boxes = listOf(Boxed(Lying(UUID.randomUUID()), Room(4, "box", Spent(), 4))))
        Pursuit(gems.tools, gems.giving, Order(alice, sender, T0 + 1_000), gone = { _, n -> gone += n })
            .fromPlayer(carrying(arrayOfNulls(1)), listOf(Owed(Carrier(bob), gems.id, 4, lost)))
        assertEquals(listOf(4), gone)
        assertTrue("  4 Diamond are beyond reach." in said) { "$said" }
    }

    // More went through a bundle at a base before that than one read takes.
    @Test
    fun `loot is found in a bundle however much went through it before`() {
        val name = UUID.randomUUID()
        val bundle = testCodec().encode(ItemStack(Items.BUNDLE).also { NestedItems.mark(it, name) }).key.form
        repeat(2_100) {
            move(PlayerInv(charlie, 0), Nested(name, 0), 1, 0, Cause.BUNDLE_INSERT)
            move(Nested(name, 0), PlayerInv(charlie, 0), 1, 0, Cause.BUNDLE_INSERT)
        }
        move(chest, inBob, 5, 10, cause = Cause.CONTAINER_REMOVE)
        move(inBob, Nested(name, 0), 5, 11, cause = Cause.BUNDLE_INSERT)
        move(bundle, PlayerInv(bob, 5) to pile(), 1, 12, Cause.DROP_FROM_HAND)
        assertEquals(5, follow(5).boxes.single().room.most)
    }

    // Two of the five in the chest are Charlie's, and were taken for a loss of his. Undone, he has them; Bob's three are there.
    @Test
    fun `what was taken for somebody else and given back into their hands is not off the thief's`() {
        move(chest, inBob, 3, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 3, 1)
        move(PlayerInv(charlie, 0), his, 2, 2)
        log.drain()
        val paid = Settlement(T0 + 10, id, Share(chest, 2), Party(PlayerInv(charlie, 0), T0, T0 + 9, source = his.copy(slot = 0)))
        log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 2, T0 + 10, notes = listOf(paid)))
        assertEquals(3, follow(3).stashes.single().most)
        val out = log.holderEntries(his, 0, Long.MAX_VALUE).single { it.qty < 0 }.ref
        log.exchange(Exchange(undone = log.settled(T0 + 10, chest).associateWith { 2 }))
        log.submit(Transfer(Cause.ROLLBACK, Void, PlayerInv(charlie, 0), diamond, null, 2, T0 + 20, reverts = listOf(out)))
        assertEquals(3, follow(3).stashes.single().most)
        assertEquals(emptyList<Settlement>(), log.settled(T0 + 10, chest), "there is nothing left of it to undo")
    }

    // A block taken apart is nine diamonds, here in two slots, and they stand for it wherever Bob put them.
    @Test
    fun `what was made of the loot stands for it where it is now`() {
        val block = byteArrayOf(57)
        move(block, chest to inBob, 3, 0, Cause.CONTAINER_REMOVE)
        craft(1, block to 3, diamond, 20, 7)
        move(PlayerInv(bob, 10), his, 20, 2)
        log.drain()

        val stolen = Tally().apply { traces += Trace(inBob, log.forms.lookup(block)!!, 3) }.apply { since = T0 }
        val made = owedFor(log, stolen).single().trail.conversions.single()
        assertEquals(id, made.made)
        assertEquals(listOf(27, 9, 1, 3), listOf(made.outOf(3), made.outOf(1), made.standsFor(5), made.standsFor(27)))
        assertEquals(listOf(Stash(his.copy(slot = 0), 20)), made.trail.stashes)
        // Made into a block again, they are looked for as the block was to begin with.
        craft(3, diamond to 9, block, 1)
        log.drain()
        assertTrue(owedFor(log, stolen).single().trail.conversions.single().trail.conversions.isEmpty())
    }

    // Of 64 stolen blocks he took three apart, in two goes, and lost the rest: past those 27 the diamonds he has are his own.
    @Test
    fun `no more is taken of what was made of the loot than was made`() {
        val block = byteArrayOf(57)
        move(block, chest to inBob, 64, 0, Cause.CONTAINER_REMOVE)
        craft(1, block to 1, diamond, 9)
        craft(2, block to 2, diamond, 18)
        log.drain()
        val stolen = Tally().apply { traces += Trace(inBob, log.forms.lookup(block)!!, 64) }.apply { since = T0 }
        val made = owedFor(log, stolen).single().trail.conversions.single()
        assertEquals(listOf(27, 27, 9, 3), listOf(made.outOf(64), made.outOf(3), made.outOf(1), made.standsFor(27)))
    }

    // A furnace files each smelting apart, and he took all the ingots out in one go.
    @Test
    fun `everything smelted of the loot is counted`() {
        val (ore, ingot) = byteArrayOf(57) to byteArrayOf(58)
        val furnace = Container(world, 9, 64, 9, 0)
        move(ore, chest to inBob, 64, 0, Cause.CONTAINER_REMOVE)
        move(ore, inBob to furnace, 64, 1)
        for (n in 1L..64) {
            log.submit(
                listOf(
                    Transfer(Cause.SMELT, furnace, Void, ore, null, 1, T0 + 1 + n),
                    Transfer(Cause.SMELT, Void, furnace.copy(slot = 2), ingot, null, 1, T0 + 1 + n),
                ),
            )
        }
        move(ingot, furnace.copy(slot = 2) to inBob, 64, 100, Cause.CONTAINER_REMOVE)
        log.drain()
        val stolen = Tally().apply { traces += Trace(inBob, log.forms.lookup(ore)!!, 64) }.apply { since = T0 }
        assertEquals(64, owedFor(log, stolen).single().trail.conversions.single().outOf(64))
    }

    // Bob dyed the stolen box: it bears its name still, and is no dye's worth.
    @Test
    fun `an item changed stands for itself and not for what changed it`() {
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val name = UUID.randomUUID()
        val (plain, red) = listOf(Items.SHULKER_BOX, Items.DYED_SHULKER_BOX.pick(DyeColor.RED))
            .map { box -> codec.encode(ItemStack(box).also { NestedItems.mark(it, name) }).key.form }
        val dye = codec.encode(ItemStack(Items.DYE.pick(DyeColor.RED))).key.form
        move(plain, chest to inBob, 1, 0, Cause.CONTAINER_REMOVE)
        move(dye, chest to PlayerInv(bob, 5), 1, 0, Cause.CONTAINER_REMOVE)
        log.submit(
            listOf(plain, dye).map { Transfer(Cause.DYE_ITEM, EntitySlot(bob, 1), Void, it, null, 1, T0 + 1) } +
                Transfer(Cause.DYE_ITEM, Void, PlayerInv(bob, 6), red, null, 1, T0 + 1),
        )
        log.drain()
        fun madeOf(form: ByteArray) = Trails(log, Tracer(Histories(log, T0))).follow(bob, log.forms.lookup(form)!!, 1, T0)
            .trail.conversions.map { it.made }
        assertEquals(listOf(log.forms.lookup(red)!!), madeOf(plain))
        assertEquals(emptyList<Long>(), madeOf(dye))

        // A box nobody ever set down bears no name, and a book is a book with a charm on it.
        val lapis = codec.encode(ItemStack(Items.LAPIS_LAZULI)).key.form
        val pairs = listOf(
            Triple(Cause.DYE_ITEM, Items.SHULKER_BOX, Items.DYED_SHULKER_BOX.pick(DyeColor.RED)),
            Triple(Cause.ENCHANT_APPLY, Items.BOOK, Items.ENCHANTED_BOOK),
        )
        for ((cause, from, into) in pairs) {
            val (was, now) = listOf(from, into).map { codec.encode(ItemStack(it)).key.form }
            log.submit(
                listOf(was, lapis).map { Transfer(cause, EntitySlot(bob, 1), Void, it, null, 1, T0 + 3) } +
                    Transfer(cause, Void, PlayerInv(bob, 6), now, null, 1, T0 + 3),
            )
            log.drain()
            assertEquals(listOf(log.forms.lookup(now)!!), madeOf(was), "$from")
        }
    }
}

/** Loot that went on from where the thief had put it: through a hopper of theirs into a chest that others use. */
class HopperLootTest : LootMoves() {
    // Bob put one in by hand and four into his hopper, in two goes: three of them came to the same chest, and one is in the hopper.
    @Test
    fun `what came to a chest through a hopper is looked for there beside what was put in by hand`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 6, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 1, 1)
        move(inBob, hopper, 1, 2)
        move(hopper, his, 1, 3, cause = Cause.HOPPER_PUSH)
        move(inBob, hopper, 3, 4)
        move(hopper, his, 2, 5, cause = Cause.HOPPER_PUSH)
        move(PlayerInv(alice, 0), his, 5, 6)
        val trail = follow(6)
        assertEquals(mapOf(hopper to 1, his.copy(slot = 0) to 1), trail.stashes.associate { it.at to it.most })
        assertEquals(mapOf(Stored(his.copy(slot = 0)) to 3), summed(trail.passed))
    }

    // Five of the ten that Bob put into his hopper came back out of it, and five had gone on.
    @Test
    fun `what went on past a hopper is looked for where the rest came back`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, hopper, 10, 1)
        move(hopper, his, 5, 2, cause = Cause.HOPPER_PUSH)
        move(hopper, Void, 5, 3, cause = Cause.ROLLBACK)
        log.drain()
        val tally = returned(inBob, 10).apply {
            since = T0
            traces += Trace(inBob, id, -5, Leaving(hopper))
        }
        assertEquals(mapOf(Stored(his.copy(slot = 0)) to 5), summed(owedFor(log, tally).single().trail.passed))
    }

    // Charlie had the loot out of the chest that Bob's hopper feeds, and what Alice put in after that is hers.
    @Test
    fun `what is put in after the loot was taken out is not the loot`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 5, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, hopper, 5, 1)
        move(hopper, his, 5, 2, cause = Cause.HOPPER_PUSH)
        move(his, PlayerInv(charlie, 0), 5, 3, cause = Cause.CONTAINER_REMOVE)
        move(PlayerInv(alice, 0), his, 5, 4)
        assertEquals(mapOf<Taker, Int>(Carrier(charlie) to 5), summed(follow(5).passed))
    }

    // Of the ten Charlie had five out, and then Alice put in five, which Dave took: the other five are in there still.
    @Test
    fun `whoever took what was put in after the loot answers for none of it`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, hopper, 10, 1)
        move(hopper, his, 10, 2, cause = Cause.HOPPER_PUSH)
        move(his, PlayerInv(charlie, 0), 5, 3, cause = Cause.CONTAINER_REMOVE)
        move(PlayerInv(alice, 0), his, 5, 4)
        move(his, PlayerInv(UUID(0, 0xd), 0), 5, 5, cause = Cause.CONTAINER_REMOVE)
        assertEquals(mapOf(Stored(his.copy(slot = 0)) to 5, Carrier(charlie) to 5), summed(follow(10).passed))
    }

    // What a rollback took out and its undoing laid back is there again, and so is what somebody only moved to another slot.
    @Test
    fun `what came back to a chest behind a hopper is in it`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, hopper, 10, 1)
        move(hopper, his, 10, 2, cause = Cause.HOPPER_PUSH)
        move(his, Void, 5, 3, cause = Cause.ROLLBACK)
        log.drain()
        val out = log.holderEntries(his, T0 + 3, T0 + 3).single { it.qty < 0 }.ref
        log.submit(Transfer(Cause.ROLLBACK, Void, his, diamond, null, 5, T0 + 4, reverts = listOf(out)))
        move(his, PlayerCursor(charlie), 5, 5, cause = Cause.CURSOR_TAKE)
        move(PlayerCursor(charlie), his.copy(slot = 9), 5, 6, cause = Cause.CURSOR_PLACE)
        move(PlayerInv(alice, 0), his, 5, 7)
        move(his, PlayerInv(alice, 0), 5, 8, cause = Cause.CONTAINER_REMOVE)
        val there = Stored(his.copy(slot = 0))
        assertEquals(mapOf<Taker, Int>(there to 10), summed(follow(10).passed))
        move(his, PlayerInv(charlie, 0), 4, 9, cause = Cause.CONTAINER_REMOVE)
        assertEquals(mapOf(there to 6, Carrier(charlie) to 4), summed(follow(10).passed), "whoever had it out and not who had their own")
    }

    // Bob fed the hopper twice, and what the rollback had back out of it is what came last.
    @Test
    fun `what came back out of a hopper is the last that was put in`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(chest, inBob, 10, 0, cause = Cause.CONTAINER_REMOVE)
        move(inBob, hopper, 5, 1)
        move(hopper, his, 5, 2, cause = Cause.HOPPER_PUSH)
        move(inBob, hopper, 5, 3)
        move(hopper, Void, 5, 4, cause = Cause.ROLLBACK)
        log.drain()
        val tally = returned(inBob, 10).apply {
            since = T0
            traces += Trace(inBob, id, -5, Leaving(hopper))
        }
        assertEquals(mapOf<Taker, Int>(Stored(his.copy(slot = 0)) to 5), summed(owedFor(log, tally).single().trail.passed))
    }

    // Five of Bob's went into Alice's chest, and a hopper line had them out and three of them in again: past his five all is hers.
    @Test
    fun `what a hopper had out and in again is asked for once`() {
        val hopper = Container(world, 501, 64, 500, 0)
        move(PlayerInv(alice, 0), his, 5, 0)
        move(chest, inBob, 10, 1, cause = Cause.CONTAINER_REMOVE)
        move(inBob, his, 5, 2)
        move(his, hopper, 5, 3, cause = Cause.HOPPER_PULL_CONTAINER)
        move(hopper, his, 3, 4, cause = Cause.HOPPER_PUSH)
        val trail = follow(10)
        assertEquals(listOf(Stash(his.copy(slot = 0), 5)), trail.stashes)
        assertEquals(emptyMap<Taker, Int>(), summed(trail.passed).filterKeys { it == Stored(his.copy(slot = 0)) })
    }

    // Bob's hopper carried half of the loot on into a chest others use, and the other half is burnt. The rollback has that half
    // back out of the chest already: what Alice put in since is hers, however the loot came to the hopper.
    @Test
    fun `what a rollback has back past a hopper is not taken of others`() {
        val hopper = Container(world, 501, 64, 500, 0)
        val thrown = pile()
        val slot = PlayerInv(bob, 4)
        for (way in listOf(slot, thrown)) {
            val at = T0 + if (way == slot) 0 else 100
            log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, slot, diamond, null, 10, at))
            if (way == thrown) log.submit(Transfer(Cause.DROP_FROM_HAND, slot, thrown, diamond, null, 5, at + 1))
            log.submit(Transfer(Cause.HOPPER_PULL_GROUND, way, hopper, diamond, null, 5, at + 2))
            log.submit(Transfer(Cause.ITEM_DESTROY_FIRE, slot, Void, diamond, null, 5, at + 3))
            log.submit(Transfer(Cause.HOPPER_PUSH, hopper, his, diamond, null, 5, at + 4))
            log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), his, diamond, null, 5, at + 5))
            log.submit(Transfer(Cause.ROLLBACK, his, Void, diamond, null, 5, at + 6))
            log.drain()
            val id = log.forms.lookup(diamond)!!
            val pushed = log.holderEntries(hopper, at, at + 50).last().txId

            val tally = returned(slot, 10).apply {
                since = at
                traces += Trace(way, id, -5, Leaving(hopper))
                traces += Trace(his, id, 5, Leaving(hopper, pushed))
                traces += Trace(hopper, id, -5, Leaving(his, pushed))
            }
            val owed = owedFor(log, tally)
            val asked = owed.map { it.taker } + owed.flatMap { it.trail.all }
                .flatMap { one -> one.passed.map { it.taker } + one.stashes.map { Stored(it.at) } }
            assertTrue(asked.none { it == Stored(his.copy(slot = 0)) }, "$way: $asked")
        }
    }
}
