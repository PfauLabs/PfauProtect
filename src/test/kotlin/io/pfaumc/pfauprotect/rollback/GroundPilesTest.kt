package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.bookHeld
import io.pfaumc.pfauprotect.capture.item.heldBy
import io.pfaumc.pfauprotect.capture.item.horseSlot
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.testCodec
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.craftbukkit.CraftServer
import org.bukkit.craftbukkit.entity.CraftHorse
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemFrame
import org.bukkit.inventory.EntityEquipment
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.HorseInventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import sun.misc.Unsafe
import java.util.UUID
import java.util.function.Consumer
import java.util.logging.Logger
import kotlin.math.abs
import net.minecraft.world.entity.animal.equine.Horse as NmsHorse
import org.bukkit.entity.Item as BukkitItem
import org.bukkit.inventory.ItemStack as BukkitItemStack

/** What a rollback takes off the ground: piles as they lie, and what commands made of them. */
class GroundPilesTest : TracedLoot() {
    private fun lying(id: UUID, vararg stack: Pair<String, Any?>): org.bukkit.entity.Item {
        @Suppress("UNCHECKED_CAST") // The scheduler's own signature, lost in the stub's array of arguments.
        val scheduler = stub(
            EntityScheduler::class.java,
            mapOf("run" to { a: Array<out Any?> -> (a[1] as Consumer<Any?>).accept(null).let { stub(ScheduledTask::class.java) } }),
        )
        val about = mapOf(
            "getUniqueId" to id,
            "getScheduler" to scheduler,
            "isValid" to true,
            "getLocation" to Location(worldStub(world), 1.5, 64.0, 1.5),
            "getWorld" to worldStub(world),
        )
        return stub(org.bukkit.entity.Item::class.java, about + stack)
    }

    // Bob threw the box he stole on the ground. The chest gets it back full, as its rows say: with those written off as the one
    // lying there goes, the next rollback would give it back empty.
    @Test
    fun `a box taken off the ground keeps what it holds on record`() {
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val box = ItemStack(Items.SHULKER_BOX)
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(ItemStack(Items.DIAMOND, 5))))
        val inside = Nested(NestedItems.own(box), 0)
        val form = codec.encode(box).form
        val thrown = pile()
        log.submit(Transfer(Cause.CONTAINER_NAMED, Void, inside, codec.encode(ItemStack(Items.DIAMOND)).form, null, 5, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), thrown, form, null, 1, T0))
        log.drain()
        val pile = lying(thrown.uuid, "getItemStack" to CraftItemStack.asBukkitCopy(box))
        val tools = toolsOf(codec, entities = mapOf(thrown.uuid to pile))
        Pursuit(tools, Giving(tools), Order(alice, sender = null)).take(listOf(Owed(Lying(thrown.uuid), log.forms.lookup(form)!!, 1)))
        log.drain()

        assertEquals(0, log.holderEntries(thrown, 0, Long.MAX_VALUE).sumOf { it.qty })
        assertEquals(5, log.holderEntries(inside, 0, Long.MAX_VALUE).sumOf { it.qty })
    }

    // Between the read that found Bob's pile and the taking of it, it went into Alice's beside it: what is taken is taken out of
    // that one, and hers stays.
    @Test
    fun `a pile that merged into another before it was taken is taken out of that one`() {
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val form = codec.encode(ItemStack(Items.DIAMOND)).form
        val gone = pile()
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), gone, form, null, 3, T0))
        log.drain()
        var lies = 10
        val into = UUID.randomUUID()
        val pile = lying(
            into,
            "getItemStack" to { _: Array<out Any?> -> stackOf(Items.DIAMOND, lies) },
            "setItemStack" to { a: Array<out Any?> -> null.also { lies = (a[0] as BukkitItemStack).amount } },
        )
        val tools = toolsOf(codec, entities = mapOf(into to pile))
        tools.items.mergedInto.put(gone.uuid, into)
        val missing = ArrayList<Int>()
        val taken = ArrayList<Int>()
        Pursuit(tools, Giving(tools), Order(alice, sender = null), { _, n -> missing += n }) { _, n, _ -> taken += n }
            .take(listOf(Owed(Lying(gone.uuid), log.forms.lookup(form)!!, 3)))
        log.drain()

        assertEquals(Triple(7, listOf(3), emptyList<Int>()), Triple(lies, taken, missing))
        assertEquals(listOf(-3), log.holderEntries(ItemEntityRef(into), 0, Long.MAX_VALUE).map { it.qty })
    }

    @Test
    fun `a pile another plugin made something else of is left lying`() {
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val form = codec.encode(ItemStack(Items.DIAMOND)).form
        val some = pile()
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), some, form, null, 3, T0))
        log.drain()
        // It answers nothing else: it is not to be touched.
        val pile = lying(some.uuid, "getItemStack" to stackOf(Items.EMERALD, 3))
        val tools = toolsOf(codec, "getLogger" to Logger.getAnonymousLogger(), entities = mapOf(some.uuid to pile))
        val missing = ArrayList<Int>()
        Pursuit(tools, Giving(tools), Order(alice, sender = null), { _, n -> missing += n })
            .take(listOf(Owed(Lying(some.uuid), log.forms.lookup(form)!!, 3)))
        log.drain()

        assertEquals(listOf(3), missing)
        assertEquals(3, log.holderEntries(some, 0, Long.MAX_VALUE).sumOf { it.qty })
    }

    // `/data` made Bob's three on the ground ten, and Alice picked four of them up: only what the command made is asked for.
    @Test
    fun `of a pile a command added to only what it added is taken`() {
        val some = pile()
        val at = WorldBlock(world, 1, 64, 1)
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), some, diamond, null, 3, T0))
        log.submit(Transfer(Cause.CMD_DATA_MERGE, Void, some, diamond, null, 7, T0 + 1, actor = charlie, spot = at))
        log.submit(Transfer(Cause.PICKUP, some, PlayerInv(alice, 0), diamond, null, 4, T0 + 2))
        log.drain()
        val birth = log.holderEntries(some, T0 + 1, T0 + 1).single()

        val owed = owedFor(log, Tally().apply { births += birth })
        assertEquals(mapOf<Taker, Int>(Lying(some.uuid) to 6, Carrier(alice) to 1), summed(owed))
        assertEquals(setOf<Holder>(some), owed.flatMap { it.shares.rest }.mapTo(HashSet()) { it.place })
    }

    // Alice had eight of Bob's ten before `/data` made the two left five, which Dave then took: three of his are the command's.
    @Test
    fun `what a command added is not asked of who had theirs before it`() {
        val some = pile()
        val dave = UUID(0, 77)
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), some, diamond, null, 10, T0))
        log.submit(Transfer(Cause.PICKUP, some, PlayerInv(alice, 0), diamond, null, 8, T0 + 1))
        log.submit(commanded(some, diamond, 3, T0 + 2))
        log.submit(Transfer(Cause.PICKUP, some, PlayerInv(dave, 0), diamond, null, 5, T0 + 3))
        log.drain()
        assertEquals(mapOf<Taker, Int>(Carrier(dave) to 3), summed(owedFor(log, Tally().apply { births += commandedOn(some) })))
    }

    // A command made five and another left three of them, which Alice picked up: all three are the commands'.
    @Test
    fun `what one command made and another took is asked of nobody`() {
        val some = pile()
        log.submit(commanded(some, diamond, 5, T0))
        log.submit(commanded(some, diamond, -2, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, some, PlayerInv(alice, 0), diamond, null, 3, T0 + 2))
        log.drain()
        assertEquals(mapOf<Taker, Int>(Carrier(alice) to 3), summed(owedFor(log, Tally().apply { births += commandedOn(some) })))
    }

    // Bob took ten out of the chest and threw them down, and `/data` left four. The chest has its ten back and Bob owes them: the
    // six are not laid down beside that.
    @Test
    fun `what a command took off a pile the thief had thrown is not given back twice`() {
        val some = pile()
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 10, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), some, diamond, null, 10, T0 + 1))
        log.submit(commanded(some, diamond, -6, T0 + 2))
        log.drain()
        val spent = Spent()
        val tally = returned(PlayerInv(bob, 4), 10).apply {
            since = T0
            births += commandedOn(some)
        }
        val owed = owedFor(log, tally, spent).single()
        assertEquals(mapOf<Taker, Int>(Lying(some.uuid) to 4), summed(owed.trail.passed))
        assertEquals(emptyList<Laid>(), Commanded(tally.births).laid(spent, 7))
    }

    // Bob has ten of his own in hand, and pays with those: the six the command took lie there again.
    @Test
    fun `what a command took off a thief's pile lies there again where they pay out of their hands`() {
        val some = pile()
        log.submit(Transfer(Cause.PICKUP, Void, PlayerInv(bob, 5), diamond, null, 10, T0 - 1))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 10, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), some, diamond, null, 10, T0 + 1))
        log.submit(commanded(some, diamond, -6, T0 + 2))
        log.drain()
        val spent = Spent()
        val tally = returned(PlayerInv(bob, 4), 10).apply {
            since = T0
            births += commandedOn(some)
        }
        owedFor(log, tally, spent)
        assertEquals(listOf(6), Commanded(tally.births).laid(spent, 7).map { it.gift.qty })
    }

    // The other four are in a chest, one put there by hand and three by his hopper: Bob answers for the two the command took.
    @Test
    fun `what a command took does not lie there again beside what is in a chest by hand and by hopper`() {
        val some = pile()
        val hopper = Container(world, 501, 64, 500, 0)
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 4), diamond, null, 6, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), his, diamond, null, 1, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 4), hopper, diamond, null, 3, T0 + 2))
        log.submit(Transfer(Cause.HOPPER_PUSH, hopper, his, diamond, null, 3, T0 + 3))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 4), some, diamond, null, 2, T0 + 4))
        log.submit(commanded(some, diamond, -2, T0 + 5))
        log.drain()
        val spent = Spent()
        val tally = returned(PlayerInv(bob, 4), 6).apply {
            since = T0
            births += commandedOn(some)
        }
        owedFor(log, tally, spent)
        assertEquals(emptyList<Int>(), Commanded(tally.births).laid(spent, 7).map { it.gift.qty })
    }

    // `/data` turned Bob's diamonds into dirt, or took some of them and put some back.
    @Test
    fun `what a command took off a pile lies there again with the rollback`() {
        val dirt = byteArrayOf(42)
        fun undone(vararg edits: Pair<ByteArray, Int>, blocks: Boolean = false): Pair<Map<Taker, Int>, List<Int>> {
            val some = pile()
            log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), some, diamond, null, 10, T0))
            edits.forEachIndexed { i, (form, qty) -> log.submit(commanded(some, form, qty, T0 + 1 + i)) }
            log.drain()
            val spent = Spent()
            val tally = Tally().apply { births += commandedOn(some) }
            // The ten fell out of a block that goes back with them.
            if (blocks) tally.piles += Fell(some.uuid, WorldBlock(world, 1, 64, 1))
            val owed = owedFor(log, tally, spent)
            return summed(owed).mapKeys { (taker, _) -> taker } to Commanded(tally.births).laid(spent, 7).map { it.gift.qty }
        }
        val (taken, laid) = undone(diamond to -10, dirt to 10)
        assertEquals(listOf(10) to listOf(10), taken.values.toList() to laid)
        assertEquals(listOf(6), undone(diamond to -6).second)
        assertEquals(emptyMap<Taker, Int>() to emptyList<Int>(), undone(diamond to -6, diamond to 6), "it comes to nothing")
        assertEquals(emptyList<Int>(), undone(diamond to -6, blocks = true).second, "back with the block already")
        assertEquals(emptyList<Int>(), undone(diamond to -6, diamond to 2, blocks = true).second, "all but what was put back")
    }

    private fun commanded(pile: ItemEntityRef, form: ByteArray, qty: Int, at: Long): Transfer {
        val (from, to) = if (qty > 0) Void to pile else pile to Void
        return Transfer(Cause.CMD_DATA_MERGE, from, to, form, null, abs(qty), at, actor = charlie, spot = WorldBlock(world, 1, 64, 1))
    }

    private fun commandedOn(pile: ItemEntityRef) = log.holderEntries(pile, 0, Long.MAX_VALUE).filter { it.commanded }

    // Emptied by a thief each time it was filled, a slot had more through it than fits into one pile.
    @Test
    fun `what others put into an entity is laid down in piles of no more than a stack`() {
        val gems = Gems()
        val fell = ArrayList<Int>()
        val drop = { a: Array<out Any?> ->
            fell += (a[1] as BukkitItemStack).amount
            stub(BukkitItem::class.java, mapOf("getUniqueId" to UUID.randomUUID(), "isInWorld" to true))
        }
        val ground = stub(World::class.java, mapOf("dropItem" to drop))
        val cart = stub(Entity::class.java, mapOf("getUniqueId" to UUID.randomUUID(), "getLocation" to null, "getWorld" to ground))
        val slot = EntitySlot(cart.uniqueId, 3)
        log.submit(Transfer(Cause.HOPPER_PUSH, chest, slot, log.form(gems.id)!!, null, 150, T0))
        log.drain()
        val rows = ArrayList<Transfer>()
        val others = log.holderEntries(slot, 0, Long.MAX_VALUE)
        EntityHold(gems.tools.codec, gems.tools.captures, log::form) { rows += it }.keeping(cart, others, null, null)
        assertEquals(listOf(64, 64, 22), fell)
        assertEquals(fell, rows.map { it.qty })
    }

    // A rollback gave the frame its three back, and somebody added two and took one. Undone, the three go to whoever they were taken from:
    // laid down as well, they would be there twice.
    @Test
    fun `what a rollback put into an entity goes with it when that is undone, and only the rest is laid down`() {
        val gems = Gems()
        val gem = log.form(gems.id)!!
        val fell = ArrayList<Int>()
        val drop = { a: Array<out Any?> ->
            fell += (a[1] as BukkitItemStack).amount
            stub(BukkitItem::class.java, mapOf("getUniqueId" to UUID.randomUUID(), "isInWorld" to true))
        }
        var held: BukkitItemStack? = stackOf(Items.DIAMOND, 4)
        val frame = stub(
            ItemFrame::class.java,
            mapOf(
                "getUniqueId" to UUID.randomUUID(),
                "getLocation" to null,
                "getWorld" to stub(World::class.java, mapOf("dropItem" to drop)),
                "getPersistentDataContainer" to CraftPersistentDataContainer(CraftPersistentDataTypeRegistry()),
                "getItem" to { _: Array<out Any?> -> held },
                "setItem" to { a: Array<out Any?> -> null.also { held = a[0] as BukkitItemStack? } },
            ),
        )
        bookHeld(frame, 0, gem)
        val slot = EntitySlot(frame.uniqueId, 0)
        log.submit(Transfer(Cause.ROLLBACK, Void, slot, gem, null, 3, T0))
        log.submit(Transfer(Cause.HOPPER_PUSH, chest, slot, gem, null, 2, T0 + 1))
        log.submit(Transfer(Cause.HOPPER_PUSH, slot, chest, gem, null, 1, T0 + 2))
        log.drain()
        val (given, others) = log.holderEntries(slot, 0, Long.MAX_VALUE).partition { it.cause == Cause.ROLLBACK }
        val back = EntityRow(1, 64, 1, T0, 1, 0, EntityKind.CREATED, Cause.ROLLBACK, "minecraft:item_frame", frame.uniqueId)
        val tags = EntityTags(null, null, null, emptySet()) { _, _ -> true }
        fun put(since: List<LedgerEntry>) =
            EntityPlan(WorldBlock(world, 1, 64, 1), listOf(back), back, tags, SlotMoves(given, since), null).put
        assertEquals(mapOf(gems.id to 2), put(others.filter { it.qty < 0 }), "one of the three is somebody's by now")

        val hold = EntityHold(gems.tools.codec, gems.tools.captures, log::form) { log.submit(it) }
        hold.layOut(frame, alice, T0 + 5, put(others))
        assertEquals(listOf(1) to 3, fell to held?.amount)
        hold.empty(frame, alice, T0 + 6, given)
        log.drain()
        assertEquals(null, held)
        assertEquals(1, fell.size)
        assertEquals(0, log.holderEntries(slot, 0, Long.MAX_VALUE).sumOf { it.qty })
        assertEquals(given.map { it.ref }.toSet(), log.compensated(given.map { it.ref }).keys, "the next rollback asks for them again")
    }

    // Three of the eight in the bundle on the ground are Bob's loot, and he owes five for two losses.
    @Test
    fun `no more is taken out of a bundle that lies there than the thief has put into it`() {
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val gem = codec.encode(ItemStack(Items.DIAMOND)).form
        val bundle = ItemStack(Items.BUNDLE)
        NestedItems.own(bundle)
        bundle.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(listOf(ItemStack(Items.DIAMOND, 8))))
        log.submit(Transfer(Cause.PICKUP, Void, PlayerInv(bob, 0), gem, null, 5, T0))
        log.drain()
        var lies = CraftItemStack.asBukkitCopy(bundle)
        val fell = pile()
        val pile = lying(
            fell.uuid,
            "getItemStack" to { _: Array<out Any?> -> lies },
            "setItemStack" to { a: Array<out Any?> -> null.also { lies = a[0] as BukkitItemStack } },
        )
        val away = stub(Server::class.java, mapOf("getPlayer" to null))
        val tools = toolsOf(codec, "getLogger" to Logger.getAnonymousLogger(), "getServer" to away, entities = mapOf(fell.uuid to pile))
        val spent = Spent()
        val owed = listOf(4, 1).map { n ->
            val trail = Trail(boxes = listOf(Boxed(Lying(fell.uuid), Room(3, "bundle", spent))))
            Owed(Carrier(bob), log.forms.lookup(gem)!!, n, trail)
        }
        Pursuit(tools, Giving(tools), Order(alice, sender = null)).fromPlayer(carrying(arrayOf(null)), owed)
        assertEquals(5, NestedItems.contents(CraftItemStack.asNMSCopy(lies)).sumOf { it.second.count })
    }

    // Alice's egg made the horse, and somebody saddled it with a click. Its saddle is in its window and among what it wears.
    @Test
    fun `the saddle of a horse that is taken away is laid down once`() {
        val gems = Gems()
        val steed = unsafe.allocateInstance(Steed::class.java) as Steed
        val fell = ArrayList<Int>()
        val drop = { a: Array<out Any?> ->
            fell += (a[1] as BukkitItemStack).amount
            stub(BukkitItem::class.java, mapOf("getUniqueId" to UUID.randomUUID(), "isInWorld" to true))
        }
        steed.ground = stub(World::class.java, mapOf("dropItem" to drop))
        steed.data = CraftPersistentDataContainer(CraftPersistentDataTypeRegistry())
        steed.saddle = stackOf(Items.SADDLE, 1)
        val slot = EntitySlot(steed.uniqueId, horseSlot(0))
        bookHeld(steed, slot.slot, testCodec().encode(ItemStack(Items.SADDLE)).key.form)

        val rows = ArrayList<Transfer>()
        val hold = EntityHold(gems.tools.codec, gems.tools.captures, log::form) { rows += it }
        hold.layOut(steed, alice, T0, emptyMap())
        assertEquals(listOf(1) to listOf<Holder>(slot), fell to rows.map { it.from })
        assertEquals(emptyMap<Int, ByteArray>(), heldBy(steed), "brought back, it wears none")

        steed.saddle = stackOf(Items.SADDLE, 1)
        bookHeld(steed, slot.slot, testCodec().encode(ItemStack(Items.SADDLE)).key.form)
        rows.clear()
        hold.empty(steed, alice, T0 + 1, emptyList())
        assertEquals(listOf(-1), rows.map { if (it.from == slot && it.to == Void) -it.qty else 0 })
    }
}

private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

private class Steed(server: CraftServer, handle: NmsHorse) : CraftHorse(server, handle) {
    lateinit var ground: World
    lateinit var data: CraftPersistentDataContainer
    var saddle: BukkitItemStack? = null

    override fun getHandle(): NmsHorse = unsafe.allocateInstance(NmsHorse::class.java) as NmsHorse
    override fun getUniqueId(): UUID = UUID(5, 5)
    override fun getWorld(): World = ground
    override fun getLocation(): Location = Location(ground, 1.5, 64.0, 1.5)
    override fun getPersistentDataContainer() = data
    override fun canUseEquipmentSlot(slot: EquipmentSlot) = slot == EquipmentSlot.SADDLE

    private fun <T : Any> wearing(type: Class<T>, more: Map<String, Any?>): T = stub(
        type,
        mapOf(
            "getItem" to { a: Array<out Any?> -> saddle.takeIf { a[0] == 0 || a[0] == EquipmentSlot.SADDLE } },
            "setItem" to { a: Array<out Any?> -> null.also { saddle = a[1] as BukkitItemStack? } },
        ) + more,
    )

    override fun getInventory() = wearing(HorseInventory::class.java, mapOf("getSize" to 2, "getHolder" to this))
    override fun getEquipment() = wearing(EntityEquipment::class.java, emptyMap())
}
