package io.pfaumc.pfauprotect.rollback

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.boxAround
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.hex
import io.pfaumc.pfauprotect.storage.rawEdit
import io.pfaumc.pfauprotect.storage.rawRowsOf
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.world
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.DoubleTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger
import kotlin.math.abs

@ExtendWith(Vanilla::class)
class RollbackEntityTest : PlannedRollbacks() {
    private val diamond = byteArrayOf(9)

    // An allay robbed of its item and then handed another flies off after the thief: the first row is the change,
    // the leading comes after it, and the rollback still brings it home from where the first row found it.
    @Test
    fun `an entity changed and then led away goes back home`() {
        val nbt = bytesOf(CompoundTag())
        fun row(x: Int, kind: EntityKind, cause: Cause, uuid: UUID, at: Long): EntityChange {
            val after = nbt.takeIf { kind == EntityKind.CHANGED }
            return EntityChange(x, 64, 3, kind, cause, "minecraft:allay", uuid, at, actor = alice, before = nbt, after = after)
        }
        val robbed = UUID.randomUUID()
        val renamed = UUID.randomUUID()
        log.submit(listOf(row(6, EntityKind.CHANGED, Cause.ENTITY_CHANGED, robbed, T0)))
        log.submit(listOf(row(6, EntityKind.MOVED, Cause.ENTITY_LED, robbed, T0 + 5)))
        log.submit(listOf(row(7, EntityKind.CHANGED, Cause.ENTITY_CHANGED, renamed, T0)))
        // A rollback that led a tamed horse home and untamed it writes both, and undoing it does both again.
        val undone = UUID.randomUUID()
        log.submit(listOf(EntityKind.MOVED, EntityKind.CHANGED).map { row(8, it, Cause.ROLLBACK, undone, T0) })
        log.drain()

        fun plans(query: LookupQuery): Map<UUID, EntityPlan> {
            val filter = RowFilter(shared, query, listOf(setOf(alice)), rollback = true)
            val planned = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, filter) as Planned
            return planned.chunks.flatMap { it.positions }.flatMap { it.entities }.associateBy { it.uuid }
        }
        val plans = plans(LookupQuery())
        assertEquals(EntityKind.CHANGED, plans.getValue(robbed).oldest.kind)
        assertTrue(plans.getValue(robbed).led)
        assertTrue(plans.getValue(robbed).changed)
        assertFalse(plans.getValue(renamed).led)
        val undoing = plans(LookupQuery(causes = setOf(Cause.ROLLBACK))).getValue(undone)
        assertTrue(undoing.led && undoing.changed)
    }

    // A villager's offers change by themselves when it restocks, so a hand's change leaves them; a command's goes back.
    @Test
    fun `what a command changed goes back, also what otherwise changes by itself`() {
        fun villager(offers: String, health: Float) = bytesOf(
            CompoundTag().apply {
                putString("Offers", offers)
                putFloat("Health", health)
            },
        )
        log.submit(
            EntityChange(
                6, 64, 3, EntityKind.CHANGED, Cause.ENTITY_COMMAND, "minecraft:villager", UUID.randomUUID(), T0,
                actor = alice, before = villager("bread", 20f), after = villager("diamonds", 20f),
            ),
        )
        log.drain()

        val plan = positions(around(rollbackFilter(alice))).flatMap { it.entities }.single()
        assertEquals(setOf("Offers"), plan.commanded)
        val back = restored(nbtOf(villager("diamonds", 12f)), nbtOf(checkNotNull(plan.before)), plan.commanded)
        assertEquals("bread", back.getStringOr("Offers", ""))
        assertEquals(12f, back.getFloatOr("Health", 0f), "nobody's command: as it is now")
    }

    // Alice fills a frame and changes the item; what she left is compared with what hangs there now.
    @Test
    fun `a frame somebody else filled since is left alone`() {
        val frame = UUID.randomUUID()
        fun change(before: String?, after: String?, at: Long) = EntityChange(
            6, 64, 3, EntityKind.CHANGED, Cause.ENTITY_CHANGED, "minecraft:item_frame", frame, at,
            actor = alice, before = holding(before), after = holding(after),
        )
        log.submit(listOf(change(null, "minecraft:dirt", T0)))
        log.submit(listOf(change("minecraft:dirt", "minecraft:emerald", T0 + 5)))
        log.drain()

        val filter = RowFilter(shared, LookupQuery(), listOf(setOf(alice)), rollback = true)
        val planned = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, filter) as Planned
        val left = planned.chunks.flatMap { it.positions }.flatMap { it.entities }.single().left
        assertFalse(refilled(left, holding("minecraft:emerald")))
        assertTrue(refilled(left, holding("minecraft:diamond")), "another's item")
        assertFalse(refilled(left, holding(null)), "hers taken out by another, and nothing of theirs there")
        assertFalse(refilled(null, holding("minecraft:diamond")), "no such payload, or no frame")
    }

    private fun holding(item: String?) =
        bytesOf(CompoundTag().apply { item?.let { put("Item", CompoundTag().apply { putString("id", it) }) } })

    // A hand's turn at an entity: its row, with the item of a frame before and after, and so many diamonds into its slot or out of it.
    private fun did(what: Pair<UUID, String>, who: UUID?, at: Long, vararg moved: Pair<Cause, Int>, by: Cause = Cause.ENTITY_CHANGED) {
        val (on, type) = what
        val framed = "minecraft:diamond".takeIf { type == "item_frame" }
        val came = moved.first().second > 0
        val change = EntityChange(
            6, 64, 3, EntityKind.CHANGED, by, "minecraft:$type", on, at,
            actor = who, before = holding(framed.takeUnless { came }), after = holding(framed.takeIf { came }),
        )
        log.submit(listOf(change))
        log.drain()
        val gem = ItemFormCodec(shared.registries, ServerRegistries.access).encode(ItemStack(Items.DIAMOND)).form
        for ((cause, qty) in moved) {
            val beside = who?.let { PlayerInv(it, 0) } ?: Container(world, 6, 65, 3, 0)
            val (from, to) = listOf(beside, EntitySlot(on, 0)).let { if (qty > 0) it else it.reversed() }
            shared.submit(Transfer(cause, from, to, gem, null, abs(qty), at + 50, actor = who))
        }
        shared.drain()
    }

    // The item's own posting goes by another cause than some of the actions that name the row of what holds it. Alice filled one
    // frame and robbed another, saddled a horse and put two into a cart to take one back; Bob had his own turn at each since.
    @Test
    fun `whatever action an entity is asked for by all that its players did to its slots is undone with it and nothing of others`() {
        val (filled, robbed) = UUID.randomUUID() to UUID.randomUUID()
        val (horse, cart) = UUID.randomUUID() to UUID.randomUUID()
        did(filled to "item_frame", alice, T0, Cause.PLACE_ENTITY_ITEM to 1)
        did(filled to "item_frame", bob, T0 + 1_000, Cause.CONTAINER_REMOVE to -1)
        did(robbed to "item_frame", alice, T0, Cause.CONTAINER_REMOVE to -1)
        did(robbed to "item_frame", bob, T0 + 1_000, Cause.PLACE_ENTITY_ITEM to 1)
        did(horse to "horse", alice, T0, Cause.EQUIP_MOB to 1)
        did(horse to "horse", bob, T0 + 1_000, Cause.CONTAINER_REMOVE to -1)
        did(cart to "chest_minecart", alice, T0, Cause.CONTAINER_ADD to 2, Cause.QUICK_MOVE to -1)
        did(cart to "chest_minecart", bob, T0 + 1_000, Cause.CURSOR_PLACE to 3)

        fun moves(words: String) = positions(around(RowFilter(shared, parseLookupQuery(words), listOf(setOf(alice)), rollback = true)))
            .flatMap { it.entities }.associate { plan -> plan.uuid to with(plan.moves) { undone.map { it.qty } to others.map { it.qty } } }
        val done = mapOf(
            filled to (listOf(1) to listOf(-1)),
            robbed to (listOf(-1) to listOf(1)),
            horse to (listOf(1) to listOf(-1)),
            cart to (listOf(2, -1) to listOf(3)),
        )
        val named = HashMap<UUID, MutableSet<Action>>()
        for (action in Action.entries.filter { it.causes.isNotEmpty() || it.kinds.isNotEmpty() }) {
            for ((entity, moved) in moves("a:${action.keys.first()}")) {
                assertEquals(done[entity], moved, "$action")
                named.getOrPut(entity) { HashSet() } += action
            }
        }
        val whole = setOf(Action.ENTITY)
        val frames = whole + Action.CONTAINER
        assertEquals(mapOf(filled to frames + Action.ADD, robbed to frames + Action.REMOVE, horse to whole, cart to whole), named)
        assertEquals(done, moves("a:entity,container"))
        assertEquals(done.filterKeys { it == filled || it == robbed }, moves("i:item_frame"), "asked for by the frame")
        assertEquals(done.filterKeys { it == cart }, moves("a:entity i:chest_minecart"))
        assertEquals(emptyList<Int>() to listOf(2, -1, 3), moves("a:entity e:diamond")[cart], "what is not to be touched stays, also hers")
    }

    // The console changed two carts, and nobody is known to have put the hopper down that filled one; Alice changed the other by
    // a command and took something out of it by hand.
    @Test
    fun `what a command changed is undone without what a hopper or a hand moved there since`() {
        val (fed, robbed) = UUID.randomUUID() to UUID.randomUUID()
        did(fed to "chest_minecart", null, T0, Cause.HOPPER_PUSH to 1, by = Cause.ENTITY_COMMAND)
        did(robbed to "chest_minecart", alice, T0, Cause.CONTAINER_REMOVE to -1, by = Cause.ENTITY_COMMAND)
        for (words in listOf("a:command", "a:command i:chest_minecart")) {
            val plans = positions(around(RowFilter(shared, parseLookupQuery(words), rollback = true))).flatMap { it.entities }
            assertEquals(setOf(fed, robbed), plans.mapTo(HashSet()) { it.uuid })
            for (plan in plans) assertEquals(0 to 1, plan.moves.undone.size to plan.moves.others.size, words)
        }
    }

    @Test
    fun `a purge's opening balance in an entity's slot is not undone with the entity`() {
        val horse = UUID.randomUUID()
        log.submit(
            listOf(
                EntityChange(
                    3, 64, 3, EntityKind.CHANGED, Cause.ENTITY_CHANGED, "minecraft:horse", horse, T0, actor = alice,
                    before = byteArrayOf(10, 0, 0, 1),
                    after = byteArrayOf(10, 0, 0, 2),
                ),
            ),
        )
        log.drain()
        shared.submit(Transfer(Cause.PURGE_OPENING, Void, EntitySlot(horse, 400), diamond, null, 1, T0 + 5))
        shared.drain()

        val plan = positions(around(rollbackFilter(alice))).flatMap { it.entities }.single()
        assertTrue(plan.slots.isEmpty(), "${plan.slots}")
    }

    // Health is left as it is for a hand's change. Struck after a rename, the wolf gets both back, health as
    // it was before the blow; struck and nothing else, only its health goes back, not what its owner did since.
    @Test
    fun `a struck pet gets back the health it had before the first blow`() {
        fun at(health: Float) = bytesOf(CompoundTag().apply { putFloat("Health", health) })
        val renamed = UUID.randomUUID()
        val struck = UUID.randomUUID()
        log.submit(
            listOf(
                EntityChange(
                    3, 64, 3, EntityKind.CHANGED, Cause.ENTITY_CHANGED, "minecraft:wolf", renamed, T0, actor = alice,
                    before = at(30f),
                    after = at(30f),
                ),
            ),
        )
        log.submit(
            listOf(
                EntityChange(
                    3, 64, 3, EntityKind.CHANGED, Cause.ENTITY_HURT, "minecraft:wolf", renamed, T0 + 5, actor = alice,
                    before = at(40f),
                    after = at(37f),
                ),
            ),
        )
        log.submit(
            listOf(
                EntityChange(
                    4, 64, 3, EntityKind.CHANGED, Cause.ENTITY_HURT, "minecraft:wolf", struck, T0, actor = alice,
                    before = at(20f),
                    after = at(17f),
                ),
            ),
        )
        log.drain()

        val untied = UUID.randomUUID()
        log.submit(
            listOf(
                EntityChange(
                    5, 64, 3, EntityKind.CHANGED, Cause.ENTITY_HURT, "minecraft:cow", untied, T0, actor = alice,
                    before = at(10f),
                    after = at(7f),
                ),
            ),
        )
        log.submit(
            listOf(
                EntityChange(
                    5, 64, 3, EntityKind.MOVED, Cause.ENTITY_UNTIED, "minecraft:cow", untied, T0 + 5, actor = alice,
                    before = at(7f),
                ),
            ),
        )
        log.drain()

        val plans = positions(around(rollbackFilter(alice))).flatMap { it.entities }.associateBy { it.uuid }
        // Struck and then let go from its fence: led back and tied up by the untying, healed by the blow.
        assertEquals(Cause.ENTITY_UNTIED, plans.getValue(untied).oldest.cause)
        assertEquals(10f, plans.getValue(untied).health)
        assertEquals(40f, plans.getValue(renamed).health)
        assertFalse(plans.getValue(renamed).healOnly)
        assertEquals(20f, plans.getValue(struck).health)
        assertTrue(plans.getValue(struck).healOnly)
    }

    // Alice renamed Bob's horse and then killed it, and its saddle fell out. Rolled back, the horse goes
    // back to what it was before she touched it at all, its saddle's way out is undone with it whoever's
    // row that was, and what fell out of it is followed.
    @Test
    fun `an entity goes back to what its oldest row says it was`() {
        val horse = UUID.randomUUID()
        val pile = UUID.randomUUID()
        // What her hand took off it on the way, like wool a pair of shears cut.
        val cut = UUID.randomUUID()
        val untouched = byteArrayOf(10, 0, 0, 1)
        val renamed = byteArrayOf(10, 0, 0, 2)
        log.submit(
            listOf(
                EntityChange(
                    3, 64, 3, EntityKind.CHANGED, Cause.ENTITY_CHANGED, "minecraft:horse", horse, T0, actor = alice,
                    before = untouched, after = renamed,
                    drops = listOf(cut),
                ),
            ),
        )
        log.submit(
            listOf(
                EntityChange(
                    4, 64, 3, EntityKind.REMOVED, Cause.ENTITY_KILLED, "minecraft:horse", horse, T0 + 10, actor = alice, before = renamed,
                    drops = listOf(pile),
                ),
            ),
        )
        log.drain()
        shared.submit(
            Transfer(Cause.CONTAINER_BREAK_DROP, EntitySlot(horse, 400), ItemEntityRef(UUID.randomUUID()), diamond, null, 1, T0 + 10),
        )
        shared.drain()

        val planned = around(rollbackFilter(alice))
        val plan = positions(planned).flatMap { it.entities }.single()
        assertEquals(EntityKind.CHANGED, plan.oldest.kind)
        assertEquals(untouched.toList(), plan.before!!.toList())
        assertEquals(listOf(-1), plan.slots.map { it.qty })
        assertEquals(setOf(cut, pile), plan.drops.toSet())
        assertTrue(plan.removed, "it went within the window, so it is brought back rather than changed back")
        assertEquals(WorldBlock(world, 3, 64, 3), plan.at)
    }

    // Alice sheared a sheep and Bob dyed it; only what Bob did was rolled back. What Alice has of it is still to be asked for.
    @Test
    fun `what was done to an entity before what a rollback took back is not settled with it`() {
        fun sheep(cut: Boolean, color: Int) = bytesOf(
            CompoundTag().apply {
                putBoolean("Sheared", cut)
                putInt("Color", color)
            },
        )
        val (one, both, again) = List(3) { UUID.randomUUID() }
        val wool = UUID.randomUUID()
        fun changed(uuid: UUID, at: Long, tags: Pair<ByteArray, ByteArray>, by: Cause = Cause.ENTITY_CHANGED) = log.submit(
            EntityChange(
                5, 64, 3, EntityKind.CHANGED, by, "minecraft:sheep", uuid, T0 + at, actor = alice, before = tags.first, after = tags.second,
                drops = if (at == 0L) listOf(wool) else emptyList(),
            ),
        )
        for ((uuid, back) in listOf(one to sheep(true, 0), both to sheep(false, 0), again to sheep(true, 0))) {
            changed(uuid, 0, sheep(false, 0) to sheep(true, 0))
            changed(uuid, 1_000, sheep(true, 0) to sheep(true, 5))
            changed(uuid, 2_000, sheep(true, 5) to back, by = Cause.ROLLBACK)
        }
        // That rollback was undone, and is no more: undoing the undoing is what is left to do.
        changed(again, 3_000, sheep(true, 0) to sheep(true, 5), by = Cause.ROLLBACK)
        log.drain()

        val plans = positions(around(rollbackFilter(causes = setOf(Cause.ENTITY_CHANGED, Cause.ROLLBACK)))).flatMap { it.entities }
            .associateBy { it.uuid }
        assertEquals(listOf(listOf(wool), emptyList(), listOf(wool)), listOf(one, both, again).map { plans.getValue(it).drops })
        assertEquals(listOf(null, null, T0 + 3_000), listOf(one, both, again).map { plans.getValue(it).undoes })
    }

    // Alice set a crystal down and blew it up with the next one; Carol set one down that Alice's blast took;
    // Bob's frame went in the same blast. Rolled back by `action:explosion`, which leaves their placings out,
    // the frame comes back and their crystals do not. A stand Bob set down in the window and she blew up is
    // his, and comes back; so does one she set down and Bob dressed in his armour.
    @Test
    fun `an entity its own culprit put there in the window is not brought back by a narrowed rollback`() {
        val carol = UUID.randomUUID()
        val crystal = UUID.randomUUID()
        val carols = UUID.randomUUID()
        val frame = UUID.randomUUID()
        val stand = UUID.randomUUID()
        val dressed = UUID.randomUUID()
        fun created(x: Int, type: String, uuid: UUID, by: UUID) =
            log.submit(listOf(EntityChange(x, 64, 3, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, type, uuid, T0, actor = by)))
        fun blown(x: Int, type: String, uuid: UUID) = log.submit(
            listOf(
                EntityChange(
                    x, 64, 3, EntityKind.REMOVED, Cause.BLK_END_CRYSTAL, type, uuid, T0 + 10, actor = alice,
                    before = byteArrayOf(10, 0, 0, x.toByte()),
                ),
            ),
        )
        created(1, "minecraft:end_crystal", crystal, alice)
        created(2, "minecraft:end_crystal", carols, carol)
        created(4, "minecraft:armor_stand", stand, bob)
        created(5, "minecraft:armor_stand", dressed, alice)
        blown(1, "minecraft:end_crystal", crystal)
        blown(2, "minecraft:end_crystal", carols)
        blown(3, "minecraft:item_frame", frame)
        blown(4, "minecraft:armor_stand", stand)
        blown(5, "minecraft:armor_stand", dressed)
        log.drain()
        // What a crystal is put down from goes into its slot, as the placing books it.
        shared.submit(Transfer(Cause.PLACE_ENTITY_ITEM, PlayerInv(alice, 0), EntitySlot(crystal, 0), diamond, null, 1, T0, actor = alice))
        shared.submit(Transfer(Cause.CONTAINER_ADD, PlayerInv(bob, 0), EntitySlot(dressed, 100), diamond, null, 1, T0 + 5, actor = bob))
        shared.drain()

        fun back(filter: RowFilter) = positions(around(filter)).flatMap { it.entities }.mapTo(HashSet()) { it.uuid }
        assertEquals(setOf(carols, frame, stand, dressed), back(rollbackFilter(causes = Action.EXPLOSION.causes)))
        assertEquals(setOf(frame, stand, dressed), back(rollbackFilter(alice, carol, causes = Action.EXPLOSION.causes)))
        val ofAlice = positions(around(rollbackFilter(alice))).flatMap { it.entities }
        assertEquals(EntityKind.CREATED, ofAlice.single { it.uuid == crystal }.oldest.kind, "unnarrowed, her placing is undone as before")

        // Bob set a stand down and a rollback he ran took it away; undoing that rollback brings it back.
        val undone = UUID.randomUUID()
        created(6, "minecraft:armor_stand", undone, bob)
        log.submit(
            listOf(
                EntityChange(
                    6, 64, 3, EntityKind.REMOVED, Cause.ROLLBACK, "minecraft:armor_stand", undone, T0 + 20, actor = bob,
                    before = byteArrayOf(10, 0, 0, 6),
                ),
            ),
        )
        log.drain()
        assertEquals(setOf(undone), back(rollbackFilter(bob, causes = Action.ROLLBACK.causes)))
    }

    // The saddle that fell out was put back by an earlier rollback; rolled back again, the horse has
    // nothing left in its slots to give back or take away.
    @Test
    fun `an entity slot posting already given back is not planned again`() {
        val horse = UUID.randomUUID()
        log.submit(
            listOf(
                EntityChange(
                    4, 64, 3, EntityKind.REMOVED, Cause.ENTITY_KILLED, "minecraft:horse", horse, T0 + 10, actor = alice,
                    before = byteArrayOf(10, 0, 0, 1),
                ),
            ),
        )
        log.drain()
        val saddle = EntitySlot(horse, 400)
        shared.submit(Transfer(Cause.CONTAINER_BREAK_DROP, saddle, ItemEntityRef(UUID.randomUUID()), diamond, null, 1, T0 + 10))
        shared.drain()
        val fell = shared.holderEntries(saddle, 0, Long.MAX_VALUE).single()
        shared.submit(Transfer(Cause.ROLLBACK, Void, saddle, diamond, null, 1, T0 + 20, reverts = listOf(fell.ref)))
        shared.drain()

        val plan = positions(around(rollbackFilter(alice))).flatMap { it.entities }.single()
        assertEquals(emptyList<Int>(), plan.slots.map { it.qty })

        // Undoing that rollback takes the horse away again, and the saddle it was given back with it.
        log.submit(
            listOf(
                EntityChange(
                    4, 64, 3, EntityKind.CREATED, Cause.ROLLBACK, "minecraft:horse", horse, T0 + 20,
                    after = byteArrayOf(10, 0, 0, 1),
                ),
            ),
        )
        log.drain()
        val undo = positions(around(rollbackFilter(causes = Action.ROLLBACK.causes))).flatMap { it.entities }.single()
        assertEquals(listOf(1), undo.slots.map { it.qty })
    }

    // Its age goes on by itself: put back once, it is no reason to do that again.
    @Test
    fun `an entity a rollback set back is not set back again for what changes by itself`() {
        val cow = UUID.randomUUID()
        fun aged(age: Int) = bytesOf(CompoundTag().apply { putInt("Age", age) })
        fun row(cause: Cause, at: Long, was: Int, now: Int) = log.submit(
            listOf(
                EntityChange(
                    4, 64, 3, EntityKind.CHANGED, cause, "minecraft:cow", cow, at, actor = alice, before = aged(was), after = aged(now),
                ),
            ),
        ).also { log.drain() }
        fun again(asked: RowFilter = rollbackFilter(alice)) = positions(around(asked)).flatMap { it.entities }.single()
        row(Cause.ENTITY_COMMAND, T0, was = 0, now = -6_000)
        assertTrue(again().differs(aged(-5_000)))
        row(Cause.ROLLBACK, T0 + 1_000, was = -5_000, now = 0)
        assertFalse(again().differs(aged(100)))
        assertTrue(again(rollbackFilter(causes = Action.ROLLBACK.causes)).differs(aged(100)), "undone, it is as young as it was")
        // That one undone, the command stands again, and so it does after another.
        row(Cause.ROLLBACK, T0 + 2_000, was = 100, now = -5_000)
        assertTrue(again().differs(aged(-4_900)))
        row(Cause.ROLLBACK, T0 + 3_000, was = -4_900, now = 0)
        assertFalse(again().differs(aged(100)))
        row(Cause.ENTITY_COMMAND, T0 + 4_000, was = 200, now = -6_000)
        assertTrue(again().differs(aged(-5_900)))
    }

    // Alice took a diamond out of the cart, Bob put three in and took one, and somebody's guess found one more. Alice's way
    // out is undone, Bob's things are done to it again; once she breaks it, all that falls out goes with the breaking.
    @Test
    fun `what others put into an entity's slots is kept apart from what is undone`() {
        val cart = UUID.randomUUID()
        val slot = EntitySlot(cart, 0)
        fun inv(who: UUID) = PlayerInv(who, 0)
        fun row(kind: EntityKind, cause: Cause, at: Long) =
            EntityChange(4, 64, 3, kind, cause, "minecraft:chest_minecart", cart, at, actor = alice, before = byteArrayOf(10, 0, 0, 1))
        log.submit(listOf(row(EntityKind.CHANGED, Cause.ENTITY_CHANGED, T0)))
        log.drain()
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, slot, inv(alice), diamond, null, 1, T0 + 5, actor = alice))
        shared.submit(Transfer(Cause.CONTAINER_ADD, inv(bob), slot, diamond, null, 3, T0 + 10, actor = bob))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, slot, inv(bob), diamond, null, 1, T0 + 15, actor = bob))
        shared.submit(Transfer(Cause.INVENTORY_LOAD, Void, slot, diamond, null, 1, T0 + 20))
        shared.drain()
        fun moves() = positions(around(rollbackFilter(alice))).flatMap { it.entities }.single().moves
        assertEquals(listOf(-1, 1), moves().undone.map { it.qty })
        assertEquals(listOf(3, -1), moves().others.map { it.qty })

        log.submit(listOf(row(EntityKind.REMOVED, Cause.ENTITY_BROKEN, T0 + 1_000)))
        log.drain()
        shared.submit(Transfer(Cause.CONTAINER_BREAK_DROP, slot, ItemEntityRef(UUID.randomUUID()), diamond, null, 3, T0 + 1_001))
        shared.drain()
        assertEquals(listOf(-1, 1, -3), moves().undone.map { it.qty })
        assertEquals(listOf(3, -1), moves().others.map { it.qty })

        // Brought back, Bob put two more in, and she broke it again: his are his between the two as well.
        shared.submit(Transfer(Cause.CONTAINER_ADD, inv(bob), slot, diamond, null, 2, T0 + 5_000, actor = bob))
        shared.drain()
        log.submit(listOf(row(EntityKind.REMOVED, Cause.ENTITY_BROKEN, T0 + 9_000)))
        log.drain()
        assertEquals(listOf(3, -1, 2), moves().others.map { it.qty })
    }

    @Test
    fun `an entity's slot posting and its undo rolled back together leave both in`() {
        val horse = UUID.randomUUID()
        val tag = byteArrayOf(10, 0, 0, 1)
        val saddle = EntitySlot(horse, 400)
        log.submit(listOf(EntityChange(4, 64, 3, EntityKind.CREATED, Cause.ROLLBACK, "minecraft:horse", horse, T0, after = tag)))
        log.submit(listOf(EntityChange(4, 64, 3, EntityKind.REMOVED, Cause.ROLLBACK, "minecraft:horse", horse, T0 + 20, before = tag)))
        log.drain()
        shared.submit(Transfer(Cause.ROLLBACK, Void, saddle, diamond, null, 1, T0))
        shared.drain()
        val first = shared.holderEntries(saddle, 0, Long.MAX_VALUE).single()
        shared.submit(Transfer(Cause.ROLLBACK, saddle, Void, diamond, null, 1, T0 + 20, reverts = listOf(first.ref)))
        shared.drain()

        val plan = positions(around(rollbackFilter(causes = Action.ROLLBACK.causes))).flatMap { it.entities }.single()
        assertEquals(listOf(-1, 1), plan.slots.map { it.qty }.sorted())
    }

    @Test
    fun `an entity gone before its turn is not told as taken away`() {
        val total = Tally()
        var ended = 0
        fun start(valid: Boolean, work: (Tally) -> Unit, run: (Array<out Any?>) -> Any?) {
            val scheduler = stub(EntityScheduler::class.java, mapOf("run" to run))
            val entity = stub(Entity::class.java, mapOf("isValid" to valid, "getScheduler" to scheduler, "getUniqueId" to bob))
            val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
            EntityJob(entity, work).start(stub(Plugin::class.java, mapOf("getLogger" to logger)), total) { ended++ }
        }
        val none = { _: Tally -> error("there is nothing to work on") }
        start(valid = false, none) { done(it[1]) }
        start(valid = false, none) { null }
        start(valid = true, none) { a -> stub(ScheduledTask::class.java).also { (a[2] as Runnable).run() } }
        start(valid = true, none) { done(it[1]) }
        start(valid = true, { it.entitiesTaken++ }) { done(it[1]) }

        assertEquals(listOf(3, 1, 1, 5), listOf(total.entitiesGoneSince, total.failed, total.entitiesTaken, ended))
    }

    // A damaged base: what a sign, a frame or a struck wolf held is on record and cannot be read. Taken for nothing on
    // record, the rollback would go ahead by what is left.
    @Test
    fun `a tag on record that cannot be read refuses the rollback`() {
        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        fun tag(n: Int) = bytesOf(CompoundTag().apply { putFloat("Health", n.toFloat()) })
        fun entity(z: Int, type: String, cause: Cause, before: ByteArray, after: ByteArray?) =
            EntityChange(z, 64, z, EntityKind.CHANGED, cause, type, UUID.randomUUID(), T0, actor = alice, before = before, after = after)
        val written = BlockChange(
            1, 64, 1, sign, sign, Cause.BLK_PLAYER_USE, T0, actor = alice, payloadBefore = tag(1), payloadAfter = tag(2),
        )
        log.submit(written)
        log.submit(listOf(entity(2, "minecraft:item_frame", Cause.ENTITY_CHANGED, tag(1), tag(3))))
        log.submit(listOf(entity(3, "minecraft:wolf", Cause.ENTITY_HURT, tag(4), null)))
        drainBoth()
        assertEquals(3, positions(around(rollbackFilter(alice))).size)
        closeAll()
        val stored = rawRowsOf(dir.resolve("items"), "block_payloads").entries.associate { (id, tag) -> tag to HexFormat.of().parseHex(id) }
        rawEdit(dir.resolve("items")) { raw, family ->
            for (n in 2..4) raw.delete(family("block_payloads"), stored.getValue(tag(n).hex()))
        }
        openPlanes()

        for (at in 1..3) {
            val one = boxAround(at, 64, at, 0)
            assertTrue(RollbackReader(shared, logs).around(world, one, 0, Long.MAX_VALUE, rollbackFilter(alice)) is Refused, "$at")
        }
    }

    // The teleport of a frog led into another region was over before its answer was asked for: heard on the thread it
    // left, the frog came home and was not tied to its fence again.
    @Test
    fun `a mob brought home is seated and tied on its own thread`() {
        val waiting = ArrayList<Any?>()
        var touched = 0
        val later = { a: Array<out Any?> -> null.also { waiting += a[1] } }
        val frog = stub(
            Entity::class.java,
            mapOf(
                "teleportAsync" to CompletableFuture.completedFuture(true),
                "getScheduler" to stub(EntityScheduler::class.java, mapOf("run" to later)),
                "getUniqueId" to { _: Array<out Any?> -> UUID.randomUUID().also { touched++ } },
            ),
        )
        val stood = CompoundTag().apply { put("Pos", ListTag().apply { repeat(3) { add(DoubleTag.valueOf(1.5)) } }) }
        var arrived = false
        Home(stood, worldStub(world)).bring(stub(Plugin::class.java), frog) { arrived = it }

        assertTrue(arrived)
        assertEquals(0, touched)
        done(waiting.single())
        assertEquals(1, touched)
    }
}
