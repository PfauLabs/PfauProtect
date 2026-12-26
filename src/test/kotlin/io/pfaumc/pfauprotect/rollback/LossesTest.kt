package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RunNote
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord

/** What a killed player or one whose hands are rolled back lost, and who has it. */
class LossesTest : TracedLoot() {
    // A helmet that fell off the head goes back onto it, a shield out of the off hand back into it.
    @Test
    fun `what fell out of a killed player is known by the slot it fell from`() {
        val helmet = byteArrayOf(41)
        val shield = byteArrayOf(42)
        val head = ItemEntityRef(UUID.randomUUID())
        val hand = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.DEATH_DROP, PlayerEquip(alice, 39), head, helmet, null, 1, T0))
        log.submit(Transfer(Cause.DEATH_DROP, PlayerEquip(alice, 40), hand, shield, null, 1, T0))
        log.drain()

        val worn = mapOf(log.forms.lookup(helmet) to listOf(39), log.forms.lookup(shield) to listOf(40))
        assertEquals(worn, Fallen(log, deathOf(head, hand)).kept().mapValues { it.value.slots })
    }

    // Bob killed Alice. Of what fell out of her, Bob picked one pile up, one burned in lava, and one she
    // picked up again herself. She is owed back the first from Bob and the second out of nothing; the
    // third she has.
    @Test
    fun `a killed player is owed back what others took and what is gone`() {
        val picked = ItemEntityRef(UUID.randomUUID())
        val burned = ItemEntityRef(UUID.randomUUID())
        val regained = ItemEntityRef(UUID.randomUUID())
        for (pile in listOf(picked, burned, regained)) {
            log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 0), pile, diamond, null, 2, T0))
        }
        log.submit(Transfer(Cause.PICKUP, picked, PlayerInv(bob, 1), diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.ITEM_DESTROY_FIRE, burned, Void, diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, regained, PlayerInv(alice, 3), diamond, null, 2, T0 + 1))
        log.drain()
        val death = deathOf(picked, burned, regained)

        val back = Fallen(log, death).restitution().associate { it.taker to it.qty }
        assertEquals(mapOf(Carrier(bob) to 2, Vanished(burned.uuid) to 2), back)

        val births = listOf(picked, burned, regained).flatMap { log.holderEntries(it, 0, Long.MAX_VALUE) }
            .filter { it.cause == Cause.DEATH_DROP }.map { it.ref }
        assertEquals(3, births.size)
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, T0 + 2, reverts = births))
        log.drain()
        assertTrue(Fallen(log, death).restitution().isEmpty())
    }

    // A phantom killed Alice, nobody behind it. `u:alice a:-inventory` gives her the loss back from wherever it is
    // now, as CoreProtect does: Bob's pile from Bob, the burnt one and the bread she ate out of nothing; what she
    // picked up again and took back out of the chest she has. Once given, never again; and `a:+inventory` takes
    // away what she took out of somebody's chest, but neither her own pile nor her own stone.
    @Test
    fun `what crossed a player's hands is undone from where it is now`() {
        val picked = ItemEntityRef(UUID.randomUUID())
        val burned = ItemEntityRef(UUID.randomUUID())
        val regained = ItemEntityRef(UUID.randomUUID())
        val bread = byteArrayOf(5)
        for (pile in listOf(picked, burned, regained)) {
            log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 7), pile, diamond, null, 2, T0))
        }
        log.submit(Transfer(Cause.PICKUP, picked, PlayerInv(bob, 1), diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.ITEM_DESTROY_FIRE, burned, Void, diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.PICKUP, regained, PlayerInv(alice, 3), diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 5), chest, stone, null, 3, T0 + 2))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 5), stone, null, 1, T0 + 3))
        log.submit(Transfer(Cause.CONSUME_FOOD, PlayerInv(alice, 6), Void, bread, null, 1, T0 + 4))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 9, 64, 9, 2), PlayerInv(alice, 8), diamond, null, 4, T0 + 4))
        log.drain()
        val id = { form: ByteArray -> log.forms.lookup(form)!! }

        val out = moves(inward = false, outward = true)
        assertTrue(out.all { it.back })
        assertEquals(
            mapOf(
                (Carrier(bob) to id(diamond)) to 2,
                (Vanished(burned.uuid) to id(diamond)) to 2,
                (Stored(chest) to id(stone)) to 2,
                (Vanished(alice) to id(bread)) to 1,
            ),
            owedByForm(out),
        )
        // Back into the slot it fell out of.
        assertEquals(listOf(7), out.first { it.owed.any { owed -> owed.taker == Carrier(bob) } }.origin.kept[id(diamond)]?.slots)

        log.submit(Transfer(Cause.ROLLBACK, Void, Void, diamond, null, 1, T0 + 5, reverts = out.flatMap { it.marks }))
        log.drain()
        assertTrue(moves(inward = false, outward = true).isEmpty())
        // The rollback of whoever killed her finds the same piles given back.
        assertTrue(Fallen(log, deathOf(picked, burned)).restitution().isEmpty())

        val taken = moves(inward = true, outward = false)
        assertTrue(taken.none { it.back })
        assertEquals(mapOf((Carrier(alice) to id(diamond)) to 4), owedByForm(taken))
    }

    // Renamed on an anvil, the sword is in her hands under its new name; a dyed box, a copied map are there as well. What went
    // in is no loss, and what came out no gain. A furnace is a chest that cooks: its ore is gone, and the ingot taken back.
    @Test
    fun `a hands rollback leaves benches alone both ways`() {
        val anvil = Container(world, 41, 64, 41, 0)
        val renamed = byteArrayOf(8)
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), anvil, diamond, null, 1, T0))
        log.submit(
            listOf(
                Transfer(Cause.ANVIL_COMBINE, anvil, Void, diamond, null, 1, T0 + 1),
                Transfer(Cause.ANVIL_COMBINE, Void, PlayerInv(alice, 0), renamed, null, 1, T0 + 1),
            ),
        )
        log.submit(Transfer(Cause.DYE_ITEM, Void, PlayerInv(alice, 1), stone, null, 1, T0 + 2))
        log.submit(Transfer(Cause.MAP_CLONE, Void, PlayerInv(alice, 2), stone, null, 2, T0 + 3))
        log.drain()
        assertEquals(emptyList<HandMove>(), moves(inward = true, outward = true))

        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), anvil.copy(x = 42), diamond, null, 1, T0 + 4))
        log.submit(Transfer(Cause.SMELT, anvil.copy(x = 42), Void, diamond, null, 1, T0 + 5))
        log.drain()
        assertEquals(1, moves(inward = true, outward = true).single().owed.single().qty)
    }

    // What a hands rollback must not undo: diamonds taken out of Bob's chest and put back, a sword still on a
    // stand, a crafting's inputs (the block is still hers), an earlier rollback's own give. An arrow that
    // despawned comes back out of nothing. With both of them named, what Bob picked up of Alice's drop goes back
    // through her half only, not taken from him twice.
    @Test
    fun `a hands rollback leaves what came back, what still exists and what was made`() {
        val bobs = Container(world, 40, 64, 40, 0)
        val frame = EntitySlot(UUID.randomUUID(), 0)
        val arrow = EntitySlot(UUID.randomUUID(), 0)
        val pile = ItemEntityRef(UUID.randomUUID())
        val sword = byteArrayOf(6)
        val block = byteArrayOf(7)
        log.submit(Transfer(Cause.CONTAINER_REMOVE, bobs, PlayerInv(alice, 0), diamond, null, 4, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), bobs, diamond, null, 4, T0 + 1))
        log.submit(Transfer(Cause.ARMOR_STAND_SWAP, PlayerInv(alice, 1), frame, sword, null, 1, T0 + 2))
        log.submit(Transfer(Cause.CRAFT_CONSUME, PlayerInv(alice, 2), Void, diamond, null, 9, T0 + 3))
        log.submit(Transfer(Cause.CRAFT_RESULT, Void, PlayerInv(alice, 2), block, null, 1, T0 + 3))
        log.submit(Transfer(Cause.ROLLBACK, Void, PlayerInv(alice, 3), stone, null, 5, T0 + 4))
        log.submit(Transfer(Cause.PROJ_SHOT, PlayerInv(alice, 4), arrow, stone, null, 1, T0 + 5))
        log.submit(Transfer(Cause.PROJ_DESPAWN, arrow, Void, stone, null, 1, T0 + 6))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 5), pile, sword, null, 1, T0 + 7))
        log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(bob, 0), sword, null, 1, T0 + 8))
        // A join's load, an admin's /clear and /give: nothing her hands did, neither given back nor taken.
        log.submit(Transfer(Cause.INVENTORY_LOAD, Void, PlayerInv(alice, 6), diamond, null, 20, T0 + 9))
        log.submit(Transfer(Cause.CMD_CLEAR, PlayerInv(alice, 6), Void, diamond, null, 20, T0 + 10))
        log.submit(Transfer(Cause.CMD_GIVE, Void, PlayerInv(alice, 6), diamond, null, 5, T0 + 11))
        log.drain()
        val id = { form: ByteArray -> log.forms.lookup(form)!! }

        val hers = reader(alice, bob).movesOf(alice)!!
        assertEquals(
            setOf(Vanished(arrow.uuid) to id(stone), Carrier(bob) to id(sword)),
            hers.flatMap { it.owed }.map { it.taker to it.formId }.toSet(),
        )
        assertTrue(hers.all { it.back })
        assertTrue(reader(alice, bob).movesOf(bob)!!.isEmpty())
        // Bob alone: what he picked up is taken from him.
        assertEquals(listOf(false), reader(bob).movesOf(bob)!!.map { it.back })
    }

    // Two of Alice's piles merged into one, and Bob picked one diamond out of it: three lie there, not four
    // twice over. Each loss gets its share of what lies there and of Bob's, not all of it.
    @Test
    fun `losses merged into one pile share it`() {
        val first = ItemEntityRef(UUID.randomUUID())
        val second = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), first, diamond, null, 2, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 1), second, diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.ITEM_MERGE, second, first, diamond, null, 2, T0 + 2))
        log.submit(Transfer(Cause.PICKUP, first, PlayerInv(bob, 0), diamond, null, 1, T0 + 3))
        log.drain()

        val owed = moves(inward = false, outward = true)
            .flatMap { it.owed }.groupingBy { it.taker }.fold(0) { sum, owed -> sum + owed.qty }
        assertEquals(mapOf(Lying(first.uuid) to 3, Carrier(bob) to 1), owed)
    }

    // Alice's and Bob's drops merged into one pile of four: a rollback of both shares it between them.
    @Test
    fun `two players' piles merged into one are shared between them`() {
        val hers = ItemEntityRef(UUID.randomUUID())
        val his = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), hers, diamond, null, 2, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), his, diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.ITEM_MERGE, his, hers, diamond, null, 2, T0 + 2))
        log.drain()

        val both = reader(alice, bob, inward = false)
        val owed = listOf(alice, bob).flatMap { both.movesOf(it)!! }
            .flatMap { it.owed }.sumOf { it.qty }
        assertEquals(4, owed)
    }

    // Alice put 3 diamonds into a chest and Bob took 2 out: Bob owes 2, the chest 1. Her dropped stone is in the
    // hopper that swallowed it. Bob's pile merged into hers and she picked the
    // four up: `+inventory` takes Bob's two, not her own.
    @Test
    fun `a hands rollback follows the chest and the hopper, and splits a merged pickup`() {
        val bread = byteArrayOf(5)
        val hopper = Container(world, 3, 64, 3, 0)
        val dropped = ItemEntityRef(UUID.randomUUID())
        val hers = ItemEntityRef(UUID.randomUUID())
        val his = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, diamond, null, 3, T0))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), diamond, null, 2, T0 + 1))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 1), dropped, stone, null, 1, T0 + 2))
        log.submit(Transfer(Cause.HOPPER_PULL_GROUND, dropped, hopper, stone, null, 1, T0 + 3))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 2), hers, bread, null, 2, T0 + 4))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 1), his, bread, null, 2, T0 + 5))
        log.submit(Transfer(Cause.ITEM_MERGE, his, hers, bread, null, 2, T0 + 6))
        log.submit(Transfer(Cause.PICKUP, hers, PlayerInv(alice, 2), bread, null, 4, T0 + 7))
        log.drain()

        assertEquals(mapOf(Carrier(bob) to 2, Stored(chest) to 1, Stored(hopper) to 1), owedBy(moves(inward = false, outward = true)))
        assertEquals(mapOf(Carrier(alice) to 2), owedBy(moves(inward = true, outward = false)))
    }

    // Bob took Alice's diamond out of the chest and put it back, then Charlie took it: Charlie owes it. And her
    // two diamonds merged into Bob's pile, which merged into a third: of the eight she picked up, two were hers.
    @Test
    fun `a returned withdrawal and a chain of merges are followed through`() {
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, diamond, null, 1, T0))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), diamond, null, 1, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 0), chest, diamond, null, 1, T0 + 2))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(charlie, 0), diamond, null, 1, T0 + 3))
        val hers = ItemEntityRef(UUID.randomUUID())
        val his = ItemEntityRef(UUID.randomUUID())
        val third = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 1), hers, stone, null, 2, T0 + 4))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 1), his, stone, null, 2, T0 + 5))
        log.submit(Transfer(Cause.MOB_DROP, Void, third, stone, null, 4, T0 + 6))
        log.submit(Transfer(Cause.ITEM_MERGE, hers, his, stone, null, 2, T0 + 7))
        log.submit(Transfer(Cause.ITEM_MERGE, his, third, stone, null, 4, T0 + 8))
        log.submit(Transfer(Cause.PICKUP, third, PlayerInv(alice, 1), stone, null, 8, T0 + 9))
        log.drain()
        val id = { form: ByteArray -> log.forms.lookup(form)!! }

        val stillCharlie = owedByForm(moves(inward = false, outward = true)).filterKeys { it.second == id(diamond) }
        assertEquals(mapOf((Carrier(charlie) to id(diamond)) to 1), stillCharlie)
        assertEquals(mapOf((Carrier(alice) to id(stone)) to 6), owedByForm(moves(inward = true, outward = false)))
    }

    // Alice picked two out of a pile of hers and Bob's; Bob's two merged on into a mob's two, and she picked those
    // four up as well. Her share went with the first pickup: `+inventory` takes all four of the second.
    @Test
    fun `a share picked up once is not counted again after a merge`() {
        val hers = ItemEntityRef(UUID.randomUUID())
        val his = ItemEntityRef(UUID.randomUUID())
        val mobs = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), hers, stone, null, 2, T0))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), his, stone, null, 2, T0 + 1))
        log.submit(Transfer(Cause.ITEM_MERGE, his, hers, stone, null, 2, T0 + 2))
        log.submit(Transfer(Cause.PICKUP, hers, PlayerInv(alice, 0), stone, null, 2, T0 + 3))
        log.submit(Transfer(Cause.MOB_DROP, Void, mobs, stone, null, 2, T0 + 4))
        log.submit(Transfer(Cause.ITEM_MERGE, hers, mobs, stone, null, 2, T0 + 5))
        log.submit(Transfer(Cause.PICKUP, mobs, PlayerInv(alice, 1), stone, null, 4, T0 + 6))
        log.drain()

        val taken = moves(inward = true, outward = false)
        assertEquals(4, taken.flatMap { it.owed }.sumOf { it.qty })
    }

    // Alice put one diamond into the chest twice and Bob took one: Bob owes one, the chest holds the other. She
    // gave Bob a stone, he dropped it and Charlie picked it up: Charlie owes it. And the bread she picked out of a
    // mob's pile before her own merged into it is not hers.
    @Test
    fun `deposits share a withdrawal, a carrier's drop is followed, a later merge is not counted back`() {
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, diamond, null, 1, T0))
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(alice, 0), chest, diamond, null, 1, T0 + 1))
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), diamond, null, 1, T0 + 2))
        val bobs = ItemEntityRef(UUID.randomUUID())
        log.submit(Transfer(Cause.GIVE_ITEM_TO_MOB, PlayerInv(alice, 1), PlayerInv(bob, 1), stone, null, 1, T0 + 3))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 1), bobs, stone, null, 1, T0 + 4))
        log.submit(Transfer(Cause.PICKUP, bobs, PlayerInv(charlie, 0), stone, null, 1, T0 + 5))
        val mobs = ItemEntityRef(UUID.randomUUID())
        val hers = ItemEntityRef(UUID.randomUUID())
        val bread = byteArrayOf(5)
        log.submit(Transfer(Cause.MOB_DROP, Void, mobs, bread, null, 2, T0 + 6))
        log.submit(Transfer(Cause.PICKUP, mobs, PlayerInv(alice, 2), bread, null, 1, T0 + 7))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 3), hers, bread, null, 2, T0 + 8))
        log.submit(Transfer(Cause.ITEM_MERGE, hers, mobs, bread, null, 2, T0 + 9))
        log.drain()
        val id = { form: ByteArray -> log.forms.lookup(form)!! }

        val out = owedByForm(moves(inward = false, outward = true))
        assertEquals(1, out[Carrier(bob) to id(diamond)])
        assertEquals(1, out[Stored(chest) to id(diamond)])
        assertEquals(1, out[Carrier(charlie) to id(stone)])
        assertEquals(null, out[Carrier(bob) to id(stone)])
        assertEquals(mapOf((Carrier(alice) to id(bread)) to 1), owedByForm(moves(inward = true, outward = false)))
    }

    // Bob knocked out Alice's totem: nothing fell, the totem from her off hand comes back into it out of
    // nothing, and only once.
    @Test
    fun `a totem a player knocked out is given back once`() {
        val totem = byteArrayOf(43)
        log.submit(Transfer(Cause.TOTEM_CONSUME, PlayerEquip(alice, 40), Void, totem, null, 1, T0 + 50))
        log.drain()
        val popped = EntityRow(0, 64, 0, T0, 1, 0, EntityKind.TOTEM_POPPED, Cause.TOTEM_CONSUME, "minecraft:player", alice, actor = bob)
        val fallen = Fallen(log, popped)
        val id = log.forms.lookup(totem)!!

        assertEquals(listOf(Vanished(alice) to 1), fallen.restitution().map { it.taker to it.qty })
        assertEquals(mapOf(id to listOf(40)), fallen.kept().mapValues { it.value.slots })
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, totem, null, 1, T0 + 100, reverts = fallen.births().values.flatten()))
        log.drain()
        assertTrue(Fallen(log, popped).restitution().isEmpty())
    }

    // Two totems knocked out a second apart, a plain one from the off hand and a named one from the hand: each
    // pop is paired with its own spending, the same way however often it is read, so neither gives back the
    // other's totem and a second rollback of the first gives back nothing.
    @Test
    fun `two totems knocked out in a row are each given back their own`() {
        val plain = byteArrayOf(43)
        val named = byteArrayOf(44)
        log.submit(Transfer(Cause.TOTEM_CONSUME, PlayerEquip(alice, 40), Void, plain, null, 1, T0 + 50))
        log.submit(Transfer(Cause.TOTEM_CONSUME, PlayerInv(alice, 0), Void, named, null, 1, T0 + 1050))
        log.drain()
        fun pop(at: Long) = EntityRow(
            0, 64, 0, at, 1, 0, EntityKind.TOTEM_POPPED, Cause.TOTEM_CONSUME, "minecraft:player", alice, actor = bob,
        )
        val first = Fallen(log, pop(T0))
        val second = Fallen(log, pop(T0 + 1000))

        assertEquals(listOf(log.forms.lookup(plain)), first.restitution().map { it.formId })
        assertEquals(listOf(log.forms.lookup(named)), second.restitution().map { it.formId })
        assertEquals(mapOf(log.forms.lookup(named) to listOf(0)), second.kept().mapValues { it.value.slots })
        log.submit(Transfer(Cause.ROLLBACK, Void, Void, plain, null, 1, T0 + 2000, reverts = first.births().values.flatten()))
        log.drain()
        assertTrue(Fallen(log, pop(T0)).restitution().isEmpty())
        assertEquals(1, Fallen(log, pop(T0 + 1000)).restitution().size)
    }

    // Bob, who killed her, put one pile into his chest and threw the other to Charlie.
    @Test
    fun `what a killer put away or threw on is followed there`() {
        val kept = pile()
        val passed = pile()
        val thrown = pile()
        for (pile in listOf(kept, passed)) {
            log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 0), pile, if (pile == kept) diamond else stone, null, 2, T0))
            log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(bob, 1), if (pile == kept) diamond else stone, null, 2, T0 + 1))
        }
        log.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 1), his, diamond, null, 2, T0 + 2))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 1), thrown, stone, null, 2, T0 + 2))
        log.submit(Transfer(Cause.PICKUP, thrown, PlayerInv(charlie, 0), stone, null, 2, T0 + 3))
        log.drain()

        val back = Fallen(log, deathOf(kept, passed)).restitution().associateBy { it.formId }
        val hidden = back.getValue(log.forms.lookup(diamond)!!)
        assertEquals(Carrier(bob) to 2, hidden.taker to hidden.qty)
        assertEquals(listOf(Stash(his.copy(slot = 0), 2)), hidden.trail.stashes)
        // Kept with the debt of a killer who is offline, whose join looks into the chest by it.
        assertTrue(hidden.since > 0)
        val given = back.getValue(log.forms.lookup(stone)!!)
        assertEquals(Carrier(charlie) to 2, given.taker to given.qty)
    }

    // A pile with more rows than are read may have gone anywhere: nothing of the death is given back out of nothing.
    @Test
    fun `a death whose piles did more than is read gives nothing back`() {
        val fell = pile()
        log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 0), fell, diamond, null, 2, T0))
        for (n in 1..ENTITY_ROWS) log.submit(Transfer(Cause.ITEM_MERGE, pile(), fell, diamond, null, 1, T0 + n))
        log.drain()

        val fallen = Fallen(log, deathOf(fell))
        assertTrue(fallen.restitution().isEmpty())
        assertEquals(setOf(log.forms.lookup(diamond)), fallen.cut)
    }

    // Bob moved Alice's stone about all day, more than is read: where it went is not known, but her diamonds he has.
    @Test
    fun `a history cut short keeps back only the items it is of`() {
        val (gems, rubble) = pile() to pile()
        for ((pile, item) in listOf(gems to diamond, rubble to stone)) {
            log.submit(Transfer(Cause.DEATH_DROP, PlayerInv(alice, 0), pile, item, null, 2, T0))
            log.submit(Transfer(Cause.PICKUP, pile, PlayerInv(bob, 1), item, null, 2, T0 + 1))
        }
        for (n in 1..5_001) log.submit(Transfer(Cause.QUICK_MOVE, PlayerInv(bob, 1), PlayerInv(bob, 2), stone, null, 1, T0 + 1 + n))
        log.drain()
        val (diamondId, stoneId) = log.forms.lookup(diamond)!! to log.forms.lookup(stone)!!

        val fallen = Fallen(log, deathOf(gems, rubble))
        val back = fallen.restitution()
        assertEquals(listOf(Triple(Carrier(bob), diamondId, 2)), back.map { Triple(it.taker, it.formId, it.qty) })
        assertEquals(setOf(stoneId), fallen.cut)
        assertEquals(fallen.births().getValue(gems.uuid), fallen.move(back).marks)
        assertEquals(mapOf(diamondId to false, stoneId to true), moves(false, true).associate { it.owed.single().formId to it.unread })
    }

    // Bob carried the pile off and dropped it far away, where it still lies: that chunk is the one to load.
    @Test
    fun `a pile dropped on is known by where it lies`() {
        val near = WorldBlock(world, 0, 64, 0)
        val far = WorldBlock(world, 4000, 64, 4000)
        val hers = pile()
        val thrown = pile()
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(alice, 0), hers, diamond, null, 2, T0, spot = near))
        log.submit(Transfer(Cause.PICKUP, hers, PlayerInv(bob, 0), diamond, null, 2, T0 + 1, spot = near))
        log.submit(Transfer(Cause.DROP_FROM_HAND, PlayerInv(bob, 0), thrown, diamond, null, 2, T0 + 2, spot = far))
        log.drain()

        val lying = moves(inward = false, outward = true).single().owed.single().taker as Lying
        assertEquals(Lying(thrown.uuid), lying)
        assertEquals(far, lying.spot)
    }

    // Whose hands it went through is saved as the server stops, and a debt still to be written then would be lost or paid twice.
    @Test
    fun `what was settled is on record by the time the server has stopped`() {
        val gems = Gems()
        val late = ArrayDeque<() -> Unit>().also { gems.held = it }
        gems.giving.give(bob, Gift(gems.id, 3), Order(alice, sender = null))
        assertTrue(log.owedBy(bob).isEmpty())
        gems.tools.filing.rest()
        assertEquals(listOf(-3), log.owedBy(bob).map { it.qty })
        // Its own turn come after all, it is not owed twice.
        late.forEach { it() }
        assertEquals(1, log.owedBy(bob).size)
    }

    // They are here, and the turn of neither has come: what they are to give up and to get is asked for as they join again.
    @Test
    fun `who the server stops before is asked on the next join`() {
        val gems = Gems()
        gems.held = ArrayDeque()
        val waits = stub(EntityScheduler::class.java, mapOf("run" to stub(ScheduledTask::class.java)))
        gems.online = carrying(arrayOf(null), answers = mapOf("getScheduler" to waits))
        gems.giving.give(bob, Gift(gems.id, 3), Order(alice, sender = null))
        Pursuit(gems.tools, gems.giving, Order(alice, sender = null)).take(listOf(Owed(Carrier(bob), gems.id, 5)))
        assertTrue(log.owedBy(bob).isEmpty())
        gems.stopping = true
        gems.tools.filing.rest()
        assertEquals(setOf(-3, 5), log.owedBy(bob).mapTo(HashSet()) { it.qty })

        // Nor is what is only told of then given to somebody who is still here.
        gems.giving.give(bob, Gift(gems.id, 7), Order(alice, sender = null))
        gems.tools.filing.rest()
        assertTrue(log.owedBy(bob).any { it.qty == -7 })
    }

    // Nine stolen diamonds are a block, taken for them by a rollback and given back by its undoing. Undone in its turn, that asks
    // for the block again: it was made long before Bob got it back.
    @Test
    fun `something made of the loot is found again after it was given back`() {
        val gems = Gems()
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val gem = log.form(gems.id)!!
        val block = codec.encode(ItemStack(Items.DIAMOND_BLOCK)).form
        val inBob = PlayerInv(bob, 0)
        log.submit(Transfer(Cause.CONTAINER_REMOVE, chest, inBob, gem, null, 9, T0 + 1))
        val used = Transfer(Cause.CRAFT_CONSUME, inBob, Void, gem, null, 9, T0 + 2)
        log.submit(listOf(used, Transfer(Cause.CRAFT_RESULT, Void, inBob, block, null, 1, T0 + 2)))
        log.drain()
        val run = T0 + 5_000
        val swap = Swap(log.forms.lookup(block)!!, 1, gems.id, 0, T0 + 1)
        val gift = Gift(swap.tookForm, 1, answer = Answer(run, gems.id, listOf(Share(chest, -9)), swap))
        gems.giving.toPlayer(carrying(arrayOf(null)), gift, Made(ItemStack(Items.DIAMOND_BLOCK)), Order(alice, sender = null, run))
        log.fileRun(RunNote(run, System.currentTimeMillis(), alice))
        log.drain()
        assertEquals(-9, log.settled(run, chest).single().share.qty)

        val undid = Undid(chest, WorldBlock(world, 1, 64, 1), run + 10, gems.id, 9)
        val owed = Undoing(log, listOf(undid), emptyList(), Order(alice, sender = null), Spent()).owed.single()
        assertEquals(Carrier(bob) to 9, owed.taker to owed.qty)
        assertEquals(listOf(swap.tookForm to 1), owed.trail.conversions.map { it.made to it.outOf(9) })
    }

    // Bob never came for his block, and of the nine it was made of the chest has room for five again: he is owed the other four.
    @Test
    fun `of something made of the loot that is owed only what does not go back stays owed`() {
        val gems = Gems()
        val (run, again) = T0 + 5_000 to T0 + 6_000
        log.fileRun(RunNote(run, run + 100, alice))
        val swap = Swap(gems.id + 1, 1, gems.id, 0, T0)
        log.owe(bob, Debt(swap.tookForm, -1, alice, T0, answer = Answer(run, gems.id, listOf(Share(chest, -9)), swap)))
        val undid = Undid(chest, WorldBlock(world, 1, 64, 1), run + 10, gems.id, 5)
        log.exchange(Undoing(log, listOf(undid), emptyList(), Order(alice, sender = null, again), Spent()).exchange())
        log.drain()
        assertEquals(listOf(gems.id to -4), log.owedBy(bob).map { it.formId to it.qty })
        assertEquals(listOf(5 to null), log.settled(again, chest).map { it.share.qty to it.swap })
    }

    // Nothing is put into a world that is saved: whoever asked is told, and the log says what was lost.
    @Test
    fun `what does not lie there when the server stops is told of as lost`() {
        val gems = Gems()
        gems.held = ArrayDeque()
        var failed = 0
        val laid = Laid(WorldBlock(world, 1, 64, 1), Gift(gems.id, 2))
        gems.giving.layDown(laid, Order(alice, sender = null)) { failed++ }
        assertEquals(0, failed)
        gems.stopping = true
        gems.tools.filing.rest()
        assertEquals(1, failed)
        gems.giving.layDown(laid, Order(alice, sender = null)) { failed++ }
        assertEquals(2, failed)
    }

    // A command took six picks off a pile. The rollback of it says that they lie there again only once they do: stopped before
    // that, it left no row of them, and run again it puts down all six. By the log they can be handed out as they were.
    @Test
    fun `what did not get to lie there before a stop is put down by the same rollback run again`() {
        val gems = Gems()
        val codec = ItemFormCodec(log.registries, ServerRegistries.access)
        val pick = codec.encode(ItemStack(Items.DIAMOND_PICKAXE).apply { set(DataComponents.CUSTOM_NAME, Component.literal("Zorro")) }).form
        val pile = pile()
        val spot = WorldBlock(world, 1, 64, 1)
        log.submit(Transfer(Cause.PICKUP, Void, pile, pick, 7, 2, T0))
        log.submit(Transfer(Cause.CMD_DATA_MERGE, pile, Void, pick, 7, 2, T0 + 1, actor = alice, spot = spot))
        log.drain()
        val out = log.holderEntries(pile, T0 + 1, T0 + 1)
        val logged = ArrayList<String>()
        gems.tools.plugin.logger.addHandler(
            object : Handler() {
                override fun publish(record: LogRecord) = Unit.also { logged += record.message }

                override fun flush() = Unit

                override fun close() = Unit
            },
        )
        gems.held = ArrayDeque()
        HandWork(gems.tools, gems.giving).unmake(out, Commanded(out).laid(Spent(), 7), Order(alice, sender = null, run = 7))
        log.drain()
        assertEquals(out.map { it.ref }.toSet(), log.compensated(out.map { it.ref }).keys)
        gems.stopping = true
        gems.tools.filing.rest()
        reopen()

        assertTrue(log.compensated(out.map { it.ref }).isEmpty())
        assertEquals(listOf(2), Commanded(log.holderEntries(pile, T0 + 1, T0 + 1)).laid(Spent(), 8).map { it.gift.qty })
        assertEquals(0, log.holderEntries(pile, 0, Long.MAX_VALUE).sumOf { it.qty })
        assertEquals(emptyList<String>(), log.sweep(100).gaps)
        val said = logged.single { "could not be put down" in it }
        val parts = listOf("1 64 1 in ", "rollback 7", "minecraft:diamond_pickaxe", "Zorro", "\"minecraft:damage\":7")
        for (part in parts) assertTrue(part in said) { said }
        assertEquals(2, said.split("Zorro").size - 1)
    }
}
