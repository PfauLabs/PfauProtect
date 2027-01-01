package io.pfaumc.pfauprotect.rollback

import io.canvasmc.canvas.event.PlayerPostRespawnAsyncEvent
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler
import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler
import io.papermc.paper.threadedregions.scheduler.RegionScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.captureListener
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.lookupsOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.FormKey
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.stub
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.level.block.Blocks
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.OfflinePlayer
import org.bukkit.Server
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.craftbukkit.block.data.CraftBlockData
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.rocksdb.RocksDBException
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.random.Random
import org.bukkit.inventory.ItemStack as BukkitItemStack

private const val CHEST_OF_BOB = "u:Bob r:3"
private const val ALL_OF_BOB = "u:Bob r:20"
private const val PEARLS_OF_BOB = "$ALL_OF_BOB include:ender_pearl"
private const val HANDS_OF_ALICE = "u:Alice a:item"
private const val HANDS_OF_BOB = "u:Bob a:item"
private val BEYOND = Regex("held only (\\d+) of (\\d+) (.+); the rest is beyond reach")
private const val UNDO = "a:rollback r:20"
private const val AIR = "minecraft:air"
private const val STONE = "minecraft:cobblestone"

// How many games are played, and how many of the last lines the moderator read are in a failure.
private const val GAMES = 400
private const val GAMES_ON_A_FULL_DISK = 12
private const val WORN_GAMES = 100
private const val SPREAD_GAMES = 400

// Found one that was given out of nothing for one that had not landed, and one given anew for one its owner still owed.
private val WORN_RARE = listOf(358, 1941)

// Games past those that once came out wrong where none of the first did. What is changed in how a game is played makes others of them.
private val RARE = listOf(630, 731, 1338, 1358, 2613)
private const val TOLD = 25
private const val MOST_WRONG = 10

// Of so many tasks, one is the last she is dead for.
private const val WAKES_IN = 6

// What goes wrong during one rollback.
private enum class Trouble { NONE, NO_PILES, FEW_PILES, UNLOADED, BLOCK_STAYS, FULL_DISK }

// FULL_DISK has a test of its own: a refused write is tried again a second later.
private val TROUBLES = listOf(Trouble.NO_PILES, Trouble.FEW_PILES, Trouble.FEW_PILES, Trouble.UNLOADED, Trouble.BLOCK_STAYS)

private enum class Goods(val item: Item, val said: String) {
    PEARL(Items.ENDER_PEARL, "Ender Pearl"),
    STONE(Items.COBBLESTONE, "Cobblestone"),

    // Takes the place of the pearls in some of the games: one to a slot, and no two as worn.
    PICK(Items.DIAMOND_PICKAXE, "Diamond Pickaxe"),
}

private val PLAIN = listOf(Goods.PEARL, Goods.STONE)

// How many Carol has of her own.
private const val CAROLS = 5

// So many of an item, and how worn.
private data class Some(val item: Item, val n: Int, val damage: Int? = null) {
    fun stack() = ItemStack(item, n).also { if (damage != null) it.set(DataComponents.DAMAGE, damage) }
}

private fun someOf(stack: ItemStack, n: Int = stack.count) = Some(stack.item, n, stack.get(DataComponents.DAMAGE)?.takeIf { it > 0 })

private fun someOf(stack: BukkitItemStack) = someOf(CraftItemStack.asNMSCopy(stack))

private class Person(val id: UUID, val name: String) {
    lateinit var player: Player
    val slots = arrayOfNulls<BukkitItemStack>(4)
    var online = true
    var dead = false

    // What the ledger has of each slot.
    val booked = HashMap<Int, Some>()

    fun count(goods: Goods) = slots.sumOf { countOf(it, goods) }

    /** Which slot so many went into, or null with no room for them. */
    fun give(some: Some): Int? {
        val had = { slot: Int -> holds(slot)?.takeIf { it.item == some.item }?.n ?: 0 }
        val most = some.item.defaultMaxStackSize
        val slot = slots.indices.firstOrNull { had(it) in 1..most - some.n } ?: slots.indexOfFirst { it == null || it.isEmpty }
        if (slot >= 0) put(slot, some.copy(n = had(slot) + some.n))
        return slot.takeIf { it >= 0 }
    }

    /** Which slot so many came out of, and what, or null where none has them. */
    fun take(goods: Goods, n: Int): Pair<Int, Some>? {
        val slot = slots.indices.firstOrNull { countOf(slots[it], goods) >= n } ?: return null
        val had = checkNotNull(holds(slot))
        put(slot, had.copy(n = had.n - n))
        return slot to had.copy(n = n)
    }

    fun put(slot: Int, some: Some) {
        slots[slot] = if (some.n == 0) null else CraftItemStack.asBukkitCopy(some.stack())
    }

    fun holds(slot: Int): Some? = slots[slot]?.takeIf { !it.isEmpty }?.let(::someOf)
}

private fun countOf(stack: BukkitItemStack?, goods: Goods) = countOf(stack, goods.item)

private fun countOf(stack: BukkitItemStack?, item: Item) =
    if (stack == null || stack.isEmpty || CraftItemStack.asNMSCopy(stack).item != item) 0 else stack.amount

private fun Slots.all() = (0 until size).map(::get)

private fun Slots.count(goods: Goods) = all().sumOf { if (it.item == goods.item) it.count else 0 }

/**
 * Thefts, rollbacks, their undoings and the undoings of those, one after another as a seed has them, through the very code
 * of the plugin: only the world, the players and the threads are stood in for. Nothing may come out of nothing or be lost
 * but what the moderator is told of, and the ledger is to say what is where. `MODEL_SEED` plays one game, `MODEL_SEEDS` as many.
 */
@ExtendWith(Vanilla::class)
class RollbackModelTest : TracedLoot() {
    companion object {
        private val server = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
        private val onRegion = ChunkSystem.onRegion
        private lateinit var now: Game

        @JvmStatic
        @BeforeAll
        fun serve() {
            val asked = "getWorld getPlayer getEntity getAsyncScheduler getGlobalRegionScheduler getRegionScheduler " +
                "isOwnedByCurrentRegion createBlockData getOfflinePlayer getCurrentTick"
            val answers = asked.split(' ').associateWith { name -> { a: Array<out Any?> -> now.answer(name, a) } }
            server.set(null, stub(Server::class.java, answers))
            ChunkSystem.onRegion = { _, _, task -> now.queue("region", task) }
            ChunkSystem.loads = { work -> now.trouble != Trouble.UNLOADED || work.none { (_, chunk) -> chunk.chunkX % 100 == 1 } }
        }

        @JvmStatic
        @AfterAll
        fun noServer() {
            server.set(null, null)
            ChunkSystem.onRegion = onRegion
            ChunkSystem.loads = null
        }
    }

    // One ledger and one world for all of the games, each at a place and with players of its own.
    private inner class Game(
        private val seed: Int,
        private val logs: BlockLogs,
        private val troubles: List<Trouble>,
        private val goods: List<Goods> = PLAIN,
        // Whether the loot goes on through a bundle and a chest that others keep theirs in.
        spreads: Boolean = false,
    ) {
        private val random = Random(seed)
        private val west = seed * 1600
        private val chest = Container(world, west + 1, 64, 1, 0)

        // Bob's own, too far from the one he steals from for some of the rollbacks.
        private val stash = Container(world, west + 15, 64, 15, 0)
        private val ground = Ground(world)
        private val codec = ItemFormCodec(log.registries, ServerRegistries.access)

        // By thread: each runs its own in order, and which of them is next is up to the seed.
        private val tasks = TreeMap<String, ArrayDeque<() -> Unit>>()
        var trouble = Trouble.NONE
        private var unwritten = false
        private val steps = ArrayList<String>()
        private val said = ArrayList<String>()
        private val logged = ArrayList<String>()
        private val failures = ArrayList<String>()

        private val spread = if (spreads) Spread() else null

        private val people = listOf("Alice", "Bob", "Carol").mapIndexed { i, name ->
            Person(UUID(seed.toLong(), 2L + i), name).also { it.player = playerOf(it) }
        }
        private val hers = people[0]
        private val thief = people[1]
        private val plugin = pluginOf()
        private val console = consoleOf()
        private val confiscations: Confiscations
        private val rollbacks: Rollbacks
        private var start: Long
        private val total: Map<Goods, Int>

        // Not there and told of, or told to have been given out of nothing.
        private val lost = HashMap<Goods, Int>()
        private val extra = HashMap<Goods, Int>()

        // Set while a rollback stands that the moderator was told has failed halfway.
        private var halfway = false

        // Set once a rollback was undone whose records a purge took: its blocks change, and nothing else does.
        private var unrecorded = false

        // Set once a purge took what was on record of where things went: what is not found by it is in the server log.
        private var purged = false
        private val placed = ArrayList<BlockPos>()

        // Alice's, for Bob to break.
        private val wall = List(3) { BlockPos(west + 1 + it, 64, 2) }

        // What Bob put into his chest, which a rollback of that takes out of it again, and to nobody.
        private val hoarded = HashMap<Goods, Int>()
        private var emptied = false

        // What came into his hands, which a rollback of those takes away, and to nobody.
        private val got = HashMap<Goods, Int>()
        private var stripped = false

        // How much there was of everything right before each rollback, but for what a purge has let go of since.
        private val sums = HashMap<Long, Map<Goods, Int>>()

        // How worn all there are were by then, where nobody owed or was owed anything.
        private val wears = HashMap<Long, List<Int>>()
        private val made = ArrayList<Int>()

        init {
            now = this
            var landed = 0
            ground.turnsAway = { trouble == Trouble.NO_PILES || trouble == Trouble.FEW_PILES && landed++ % 2 == 1 }
            ground.unloaded = { trouble == Trouble.UNLOADED }
            val spawns = Spawns()
            val capture = captureListener(codec, spawns.origins)
            val captures = Captures(
                capture,
                WorldItemListener(codec, spawns.coalescer, spawns.origins, capture, Attribution(log.registries, logs)),
                MobInventories(codec, spawns.coalescer, NoPlacedForms, {}) { _, _ -> },
            )
            val sink = { rows: List<Transfer> -> log.submit(rows).also { unwritten = true } }
            val journal = Journal(log, logs, { true }, {})
            confiscations = Confiscations(plugin, journal, codec, captures, sink)
            val hold = EntityHold(codec, captures, log::form, sink)
            val chunks = ChunkRollback(plugin, codec, logs, log, sink, EntityRollback(plugin, logs, sink, log::form, hold) { _, _ -> })
            val ids = { name: String -> people.firstOrNull { it.name == name }?.id }
            val lookups = lookupsOf(log, logs, codec, ids) { id -> people.firstOrNull { it.id == id }?.name }
            rollbacks = Rollbacks(plugin, journal, lookups, Runner(plugin, log, chunks, confiscations), codec)
            furnish()
            start = tick()
            total = sumOfAll()
        }

        fun answer(name: String, a: Array<out Any?>): Any? = when (name) {
            "getWorld" -> ground.bukkit.takeIf { a[0] == world }
            "getPlayer" -> people.firstOrNull { it.id == a[0] && it.online }?.player
            "getEntity" -> ground.piles[a[0]]?.item
            "getAsyncScheduler" -> stub(AsyncScheduler::class.java, mapOf("runNow" to later("async")))
            "getGlobalRegionScheduler" ->
                stub(GlobalRegionScheduler::class.java, mapOf("execute" to ::runLast, "runDelayed" to stub(ScheduledTask::class.java)))
            "getRegionScheduler" -> stub(RegionScheduler::class.java, mapOf("execute" to ::runOnRegion))
            "isOwnedByCurrentRegion" -> true
            "createBlockData" -> CraftBlockData.fromString(null, a[0] as String)
            "getOfflinePlayer" -> stub(OfflinePlayer::class.java, mapOf("getName" to people.firstOrNull { it.id == a[0] }?.name))
            else -> 0
        }

        private fun runLast(a: Array<out Any?>) = (a.last() as Runnable).run()

        private fun runOnRegion(a: Array<out Any?>) = queue("region") { runLast(a) }

        fun queue(thread: String, task: () -> Unit) {
            tasks.getOrPut(thread, ::ArrayDeque) += task
        }

        private fun later(thread: String) = { a: Array<out Any?> -> stub(ScheduledTask::class.java).also { queue(thread) { done(a[1]) } } }

        private fun playerOf(one: Person): Player {
            val scheduler = stub(EntityScheduler::class.java, mapOf("run" to later(one.name), "runDelayed" to later(one.name)))
            val dead = { _: Array<out Any?> -> one.dead }
            val answers = mapOf("getUniqueId" to one.id, "getName" to one.name, "getScheduler" to scheduler, "isDead" to dead)
            return carrying(one.slots, answers = answers)
        }

        private fun pluginOf(): Plugin {
            val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
            logger.addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    // The neighbours a block is told of are not here.
                    val expected = "settle" in record.message || trouble != Trouble.NONE
                    logged += record.message
                    if (purged || spread != null) beyond(record.message)
                    if (record.thrown != null && !expected) failures += "${record.message}: ${record.thrown.stackTraceToString()}"
                }

                override fun flush() = Unit
                override fun close() = Unit
            })
            val answers = mapOf("isEnabled" to true, "getLogger" to logger, "getServer" to { _: Array<out Any?> -> Bukkit.getServer() })
            return stub(Plugin::class.java, answers)
        }

        private fun consoleOf(): ConsoleCommandSender {
            val hear = { a: Array<out Any?> ->
                said += (a[0] as? Component)?.let(PlainTextComponentSerializer.plainText()::serialize) ?: "${a[0]}"
            }
            return stub(ConsoleCommandSender::class.java, mapOf("getName" to "Console", "hasPermission" to true, "sendMessage" to hear))
        }

        private fun furnish() {
            for ((at, owner) in listOf(chest to hers, stash to thief) + listOfNotNull(spread?.let { it.shared to people[2] })) {
                val pos = BlockPos(at.x, at.y, at.z)
                ground.put(pos, Blocks.CHEST.defaultBlockState())
                filed(pos, AIR to ground.level.getBlockState(pos).asBlockData().asString, owner)
            }
            for (pos in wall) {
                ground.put(pos, Blocks.COBBLESTONE.defaultBlockState())
                filed(pos, AIR to STONE, hers)
                file(Cause.BLOCK_PLACE, Void to placeOf(pos), Some(Goods.STONE.item, 1), hers.id)
            }
            for ((i, some) in listOf(first(16), first(16), Some(Items.COBBLESTONE, 40)).withIndex()) {
                ground.slotsAt(chest).set(i, some.stack())
                file(Cause.INVENTORY_LOAD, Void to chest.copy(slot = i), some)
            }
            for (one in people) {
                one.put(0, first(5))
                one.put(1, Some(Items.COBBLESTONE, 9))
            }
            spread?.furnish()
            pass(Cause.INVENTORY_LOAD)
        }

        // So many pearls, or a pick more worn than any before it.
        private fun first(n: Int) = if (Goods.PICK !in goods) {
            Some(Items.ENDER_PEARL, n)
        } else {
            Some(Goods.PICK.item, 1, (made.size + 1) * 10).also { made += checkNotNull(it.damage) }
        }

        private fun filed(pos: BlockPos, turned: Pair<String, String>, by: Person) {
            val cause = if (turned.second == AIR) Cause.BLK_PLAYER_BREAK else Cause.BLK_PLAYER_PLACE
            val row = BlockChange(pos.x, pos.y, pos.z, turned.first, turned.second, cause, System.currentTimeMillis(), actor = by.id)
            checkNotNull(logs.get(world)).submit(row)
        }

        private fun placeOf(pos: BlockPos) = WorldBlock(world, pos.x, pos.y, pos.z)

        private fun file(cause: Cause, way: Pair<Holder, Holder>, some: Some, by: UUID? = null, spot: WorldBlock? = null) {
            val form = if (some == spread?.shell) spread.form else codec.encode(some.item.defaultInstance).form
            unwritten = true
            val now = System.currentTimeMillis()
            log.submit(Transfer(cause, way.first, way.second, form, some.damage, some.n, now, actor = by, spot = spot))
        }

        // A disk that refused a row is asked for it again a second later.
        private fun drain() {
            val until = System.nanoTime() + 20_000_000_000L
            while (runCatching(log::drain).isFailure) {
                check(trouble == Trouble.FULL_DISK && System.nanoTime() < until) { "not written" }
                Thread.sleep(20)
            }
            unwritten = false
        }

        // A later moment than any so far.
        private fun tick(): Long {
            drain()
            logs.drain()
            val before = System.currentTimeMillis()
            while (System.currentTimeMillis() <= before + 1) Thread.onSpinWait()
            return System.currentTimeMillis()
        }

        // What the slots of the players came to since is filed, as their pass files it.
        private fun pass(cause: Cause) {
            for (one in people) for (slot in one.slots.indices) {
                val (has, had) = one.holds(slot) to one.booked[slot]
                if (has == had) continue
                val at = PlayerInv(one.id, slot)
                if (had != null) file(cause, at to Void, had)
                if (has != null) file(cause, Void to at, has)
                book(one, slot)
            }
            spread?.pass(cause)
        }

        private fun book(one: Person, slot: Int) {
            val has = one.holds(slot)
            if (has == null) one.booked.remove(slot) else one.booked[slot] = has
        }

        // An event of the game knows both ends of what it moved, and the pass has nothing to add.
        private fun moved(cause: Cause, way: Pair<Holder, Holder>, some: Some, who: Person, spot: WorldBlock? = null) {
            file(cause, way, some, who.id, spot)
            for (slot in who.slots.indices) book(who, slot)
        }

        private fun owed(one: Person, goods: Goods): Int {
            val id = log.forms.lookup(codec.encode(goods.item.defaultInstance).form)
            return log.owedBy(one.id).filter { it.formId == id }.sumOf { it.qty }
        }

        // What there is of it anywhere, with what is still to be given, and without what is still to be taken.
        private fun sum(goods: Goods): Int {
            val chests = listOf(chest, stash).sumOf { ground.slotsAt(it).count(goods) }
            val hands = people.sumOf { it.count(goods) - owed(it, goods) }
            val blocks = if (goods == Goods.STONE) ground.states.values.count { it.block == Blocks.COBBLESTONE } else 0
            return (spread?.count(goods) ?: 0) + chests + hands + blocks + ground.piles.values.sumOf { countOf(it.stack, goods) }
        }

        private fun sumOfAll() = goods.associateWith(::sum)

        private fun worn(): List<Int> {
            val lying = people.flatMap { it.slots.toList() } + ground.piles.values.map { it.stack }
            val stacks = listOf(chest, stash).flatMap { ground.slotsAt(it).all() } + lying.filterNotNull().map(CraftItemStack::asNMSCopy)
            return stacks.filter { it.item == Goods.PICK.item }.map { someOf(it).damage ?: 0 }.sorted()
        }

        private fun remember(at: Long) {
            sums[at] = sumOfAll()
            if (log.allOwed().isEmpty()) wears[at] = worn()
        }

        private fun steal(goods: Goods) {
            val slots = ground.slotsAt(chest)
            val i = slots.all().indexOfFirst { it.item == goods.item }
            if (i < 0) return
            val held = slots.get(i).count
            val n = random.nextInt(1, minOf(held, 9) + 1)
            val some = someOf(slots.get(i), n)
            val to = thief.give(some) ?: return
            slots.set(i, slots.get(i).copyWithCount(held - n))
            got.merge(goods, n, Int::plus)
            moved(Cause.CONTAINER_REMOVE, chest.copy(slot = i) to PlayerInv(thief.id, to), some, thief)
            steps += "Bob takes $n $goods from the chest"
        }

        private fun hoard(goods: Goods) {
            val slots = ground.slotsAt(stash)
            val n = minOf(random.nextInt(1, 6), goods.item.defaultMaxStackSize)
            val most = goods.item.defaultMaxStackSize - n
            val i = slots.all().indexOfFirst { it.isEmpty || it.item == goods.item && it.count <= most }
            val (from, some) = thief.take(goods, n) ?: return
            slots.set(i, some.copy(n = slots.get(i).count + n).stack())
            hoarded.merge(goods, n, Int::plus)
            moved(Cause.CONTAINER_ADD, PlayerInv(thief.id, from) to stash.copy(slot = i), some, thief)
            steps += "Bob puts $n $goods into his chest"
        }

        private fun drop(who: Person, goods: Goods) {
            val spot = WorldBlock(world, west + if (random.nextInt(4) == 0) 18 else 3, 64, 3)
            val n = minOf(random.nextInt(1, 9), goods.item.defaultMaxStackSize)
            val (from, some) = who.take(goods, n) ?: return
            val at = Location(ground.bukkit, spot.x + 0.5, 64.5, 3.5)
            val pile = ground.lay(at, CraftItemStack.asBukkitCopy(some.stack()))
            moved(Cause.DROP_FROM_HAND, PlayerInv(who.id, from) to ItemEntityRef(pile.id), some, who, spot)
            steps += "${who.name} drops $n $goods"
        }

        private fun pick(who: Person) {
            val pile = ground.piles.values.filter { pile -> goods.any { countOf(pile.stack, it) > 0 } }.randomOrNull(random) ?: return
            val goods = this.goods.single { countOf(pile.stack, it) > 0 }
            val n = pile.stack.amount
            val some = someOf(pile.stack)
            val to = who.give(some) ?: return
            ground.piles.remove(pile.id)
            if (who == thief) got.merge(goods, n, Int::plus)
            moved(Cause.PICKUP, ItemEntityRef(pile.id) to PlayerInv(who.id, to), some, who, spotOf(pile))
            steps += "${who.name} picks up $n $goods"
        }

        private fun spotOf(pile: Pile) = pile.item.location.let { WorldBlock(world, it.blockX, it.blockY, it.blockZ) }

        private fun place() {
            // Never twice in one place: one that a rollback took away is to be counted.
            val pos = BlockPos(west + 5 + placed.size, 64, 5)
            val from = thief.take(Goods.STONE, 1)?.first ?: return
            placed += pos
            ground.put(pos, Blocks.COBBLESTONE.defaultBlockState())
            filed(pos, AIR to STONE, thief)
            moved(Cause.BLOCK_PLACE, PlayerInv(thief.id, from) to placeOf(pos), Some(Goods.STONE.item, 1), thief)
            steps += "Bob sets a block"
        }

        private fun mine() {
            val pos = (wall + placed).filterNot { ground.level.getBlockState(it).isAir }.randomOrNull(random) ?: return
            ground.put(pos, Blocks.AIR.defaultBlockState())
            filed(pos, STONE to AIR, thief)
            val pile = ground.lay(Location(ground.bukkit, pos.x + 0.5, 64.5, pos.z + 0.5), stackOf(Goods.STONE.item, 1))
            val form = codec.encode(Goods.STONE.item.defaultInstance).form
            unwritten = true
            log.submit(
                listOf(placeOf(pos) to Void, Void to ItemEntityRef(pile.id)).map { (from, to) ->
                    Transfer(Cause.BLOCK_DROP, from, to, form, null, 1, System.currentTimeMillis(), actor = thief.id)
                },
            )
            steps += "Bob breaks the block at ${pos.x - west}"
        }

        private fun connect(who: Person) {
            who.online = !who.online
            steps += "${who.name} ${if (who.online) "joins" else "leaves"}"
            // Now and then nothing loads: what they owe waits for the next time.
            if (said.size % 4 == 0 && Trouble.UNLOADED in troubles) trouble = Trouble.UNLOADED
            if (who.online) confiscations.onJoin(PlayerJoinEvent(who.player, Component.empty()))
            settle()
            trouble = Trouble.NONE
        }

        private fun purge() {
            steps += "/pp purge"
            purged = true
            sums.clear()
            wears.clear()
            // What is older is not rolled back any more: the newest row of a block stays, and nothing of what fell out of it.
            val until = tick()
            start = until
            log.purgeBefore(until, dryRun = false)
            checkNotNull(logs.get(world)).purgeBefore(until, dryRun = false)
        }

        // Whether there was anything to do.
        private fun rollback(words: String, since: Long): Boolean {
            steps += "/pp rollback $words"
            emptied = emptied || words == ALL_OF_BOB || words == PEARLS_OF_BOB
            stripped = stripped || words == HANDS_OF_BOB
            val query = parseLookupQuery("$words t:1h").copy(secondsBack = null, fromMillis = since)
            val runs = log.runs().size
            rollbacks.preview(console, LookupTarget(world, west + 1, 64, 1, "here"), query)
            settle()
            val first = said.size
            if (trouble == Trouble.FULL_DISK) refuseOne()
            // In some of the games she looks at the death screen all the while, or for some of it.
            hers.dead = hers.online && seed % 5 >= 3
            applyOverHer()
            if (trouble == Trouble.FULL_DISK) {
                log.beforeWrite = {}
                // Written after all that was refused before it.
                file(Cause.INVENTORY_LOAD, Void to Void, Some(Items.ENDER_PEARL, 1))
            }
            drain()
            said.drop(first).forEach(::told)
            return log.runs().size > runs
        }

        // She comes back to life somewhere in the middle of it, or only when all is done.
        private fun applyOverHer() {
            val had = goods.map(hers::count)
            val died = hers.dead
            var wakes = died && seed % 5 == 3
            rollbacks.applyPreview(console)
            settle {
                if (wakes && random.nextInt(WAKES_IN) == 0) {
                    wakes = false
                    revive(had)
                }
            }
            if (hers.dead) {
                revive(had)
                settle()
            }
            if (died && trouble != Trouble.FULL_DISK && stillWaits()) failures += "she is alive and still waits"
        }

        private fun stillWaits() = hers.slots.any { it == null || it.isEmpty } && log.owedBy(hers.id).any { it.qty < 0 }

        // What she was given since would be gone with it.
        private fun revive(had: List<Int>) {
            for ((goods, n) in goods.zip(had)) if (hers.count(goods) > n) failures += "the dead are given $goods"
            hers.dead = false
            val at = Location(ground.bukkit, west.toDouble(), 64.0, 0.0)
            confiscations.onRespawn(PlayerPostRespawnAsyncEvent(hers.player, at, false, false, false, RespawnReason.DEATH))
        }

        private fun refuseOne() {
            val left = AtomicInteger(random.nextInt(8))
            log.beforeWrite = { if (left.getAndDecrement() == 0) throw RocksDBException("No space left on device") }
        }

        private fun told(line: String) {
            unrecorded = unrecorded || "an undone rollback has no records" in line
            halfway = halfway || line.startsWith("Taking back what the rollback gave back failed")
            for (goods in this.goods) {
                val n = Regex("^\\s*(\\d+) ${goods.said} (.*)").find(line)?.groupValues ?: continue
                if (n[2].startsWith("are beyond") || n[2].startsWith("were lying")) extra.merge(goods, n[1].toInt(), Int::plus)
                if (n[2].startsWith("could not be put down")) lost.merge(goods, n[1].toInt(), Int::plus)
            }
            if (spread != null) beyond(line)
        }

        // What somebody has no more, and neither has who they let it go to, is given out of nothing.
        private fun beyond(line: String) {
            val (has, of, item) = BEYOND.find(line)?.destructured ?: return
            extra.merge(goods.single { item == it.said || item == "${it.item}" }, of.toInt() - has.toInt(), Int::plus)
        }

        private fun settle(each: () -> Unit = {}) {
            var ran = 0
            while (true) {
                val thread = tasks.filterValues { it.isNotEmpty() }.keys.randomOrNull(random) ?: return
                tasks.getValue(thread).removeFirst()()
                pass(Cause.ROLLBACK)
                if (unwritten) drain()
                each()
                check(ran++ < 5_000) { "it goes on for ever" }
            }
        }

        private fun picture(): List<String> = goods.flatMap { goods ->
            val hands = people.map { "${it.name} ${it.count(goods) + (spread?.with(it, goods) ?: 0)} owes ${owed(it, goods)}" }
            val lying = ground.piles.values.sumOf { countOf(it.stack, goods) }
            val stored = "chest ${ground.slotsAt(chest).count(goods)}, Bob's ${ground.slotsAt(stash).count(goods)}"
            val common = spread?.let { "shared ${ground.slotsAt(it.shared).count(goods)}" }
            listOf("$goods: $stored, ground $lying") + hands + listOfNotNull(common)
        } + "blocks ${ground.states.filterValues { it.block == Blocks.COBBLESTONE }.keys.map { it.x - west }.sorted()}"

        private fun story() =
            (listOf("") + steps + picture() + said.takeLast(TOLD) + logged.takeLast(TOLD) + spread?.filed().orEmpty()).joinToString("\n")

        // What was eaten is given out of nothing. Of loot that is still with somebody nothing is beyond reach: but for what an undoing
        // gave into other hands, and what Bob put away before he got what he is asked for.
        private fun outOfNothing(goods: Goods): Int {
            val none = spread != null && steps.none { UNDO in it || HANDS_OF_ALICE in it }
            return if (none) 0 else extra[goods] ?: 0
        }

        private fun check() {
            pass(Cause.ROLLBACK)
            tick()
            assertEquals(emptyList<String>(), failures, ::story)
            for (goods in this.goods) {
                val blocks = if (goods == Goods.STONE) blocksGone() else 0
                val taken = (if (emptied) hoarded[goods] ?: 0 else 0) + if (stripped) got[goods] ?: 0 else 0
                val gone = blocks + (lost[goods] ?: 0) + taken
                val bounds = total.getValue(goods) - gone..total.getValue(goods) + outOfNothing(goods) + if (unrecorded) blocks else 0
                assertTrue(halfway || sum(goods) in bounds) { "$goods: ${sum(goods)} and not $bounds${story()}" }
            }
            assertEquals(emptyList<Int>(), worn().filter { it !in made }) { "nobody made one as worn as that${story()}" }
            spread?.check()
            val places = (listOf(chest, stash) + spread?.places().orEmpty())
                .flatMap { at -> ground.slotsAt(at).all().mapIndexed { i, stack -> at.copy(slot = i) to stack } }
            val lying = ground.piles.values.map { ItemEntityRef(it.id) to CraftItemStack.asNMSCopy(it.stack) }
            for ((at, stack) in places + lying) {
                val booked = log.slotBalances(listOf(at), Long.MAX_VALUE)[at].orEmpty().filterValues { it != 0 }
                val has = if (stack.isEmpty) emptyMap() else mapOf(FormKey(codec.encode(stack).form) to stack.count)
                assertEquals(has, booked) { "$at holds $stack${story()}" }
            }
        }

        // A block taken away again is nobody's.
        private fun blocksGone() = if (unrecorded) (placed + wall).size else placed.count { ground.level.getBlockState(it).isAir }

        /**
         * Carol has pearls of her own, and keeps some where Bob puts what he took of Alice's: in a chest they share, and in a
         * bundle he gives her. Bob has none but Alice's. Whatever is rolled back, all that is Carol's is still there.
         * In a third of the games it is a shulker box and no bundle: it is put into where it stands, and broken to be passed on.
         */
        private inner class Spread {
            val shared = Container(world, west + 9, 64, 9, 0)

            // Bob's, and it feeds the shared chest.
            private val hopper = Container(world, west + 9, 64, 10, 0)
            private val name = UUID(seed.toLong(), 8)
            private val boxed = seed % 3 == 0
            val shell = Some(if (boxed) Items.SHULKER_BOX else Items.BUNDLE, 1)
            val form = codec.encode(named()).form
            private var booked = emptyMap<Int, Int>()
            private var alices = 0

            // Of Carol's own; Bob takes nothing out from where there is any of it.
            private var inBundle = false
            private val times = ArrayList<Long>()

            // Where the box is set down, one and the same place now and then, and where it stands now.
            private val spots = List(2) { Container(world, west + 9, 64, 5 + 2 * it, 0) }
            private var stands: Container? = null

            private fun named() = ItemStack(shell.item).also { NestedItems.mark(it, name) }

            fun places() = listOfNotNull(shared, hopper, stands)

            private fun bundle(): ItemStack = checkNotNull(
                (people.flatMap { it.slots.toList() } + ground.piles.values.map { it.stack }).filterNotNull().map(CraftItemStack::asNMSCopy)
                    .plus(ground.slotsAt(shared).all()).firstOrNull { it.item == shell.item },
            ) { "the bundle is gone${story()}" }

            private fun contents(): List<Pair<Int, ItemStack>> = stands?.let { at ->
                ground.slotsAt(at).all().withIndex().filter { !it.value.isEmpty }.map { it.index to it.value }
            } ?: NestedItems.contents(bundle())

            private fun inside(): Int = contents().sumOf { it.second.count }

            private fun slotOf(who: Person) = who.slots.indexOfFirst { countOf(it, shell.item) > 0 }

            // In some of the games nearly all goes through the bundle, and Bob eats the rest.
            private val bundled = seed % 2 == 0

            fun furnish() {
                ground.put(BlockPos(hopper.x, hopper.y, hopper.z), Blocks.HOPPER.defaultBlockState())
                holder = thief
                thief.slots[0] = null
                thief.slots[2] = CraftItemStack.asBukkitCopy(named())
                alices = ground.slotsAt(chest).count(Goods.PEARL) + people[0].count(Goods.PEARL)
            }

            // What came to be in the bundle in somebody's hands is filed by their pass, and elsewhere by whoever did it.
            fun pass(cause: Cause) {
                val now = contents().associate { (i, stack) -> i to stack.count }
                if (people.any { slotOf(it) >= 0 }) {
                    for (i in now.keys + booked.keys) {
                        val more = (now[i] ?: 0) - (booked[i] ?: 0)
                        val way = if (more < 0) Nested(name, i) to Void else Void to Nested(name, i)
                        if (more != 0) file(cause, way, Some(Goods.PEARL.item, abs(more)))
                    }
                }
                booked = now
            }

            fun count(goods: Goods): Int {
                if (goods != Goods.PEARL) return 0
                return listOf(shared, hopper).sumOf { ground.slotsAt(it).count(goods) } + inside()
            }

            // What was taken out of the bundle comes back into the hands of who had it last, or where it only lies, of who owed it.
            private lateinit var holder: Person

            fun with(who: Person, goods: Goods): Int {
                val lies = ground.piles.values.any { countOf(it.stack, shell.item) > 0 }
                return if (goods == Goods.PEARL && who == (if (lies) thief else holder)) inside() else 0
            }

            fun check() {
                val (alice, carol) = listOf(people[0], people[2]).map { it.count(Goods.PEARL) - owed(it, Goods.PEARL) }
                val theirs = carol + count(Goods.PEARL) - ground.slotsAt(hopper).count(Goods.PEARL)
                assertTrue(theirs >= CAROLS) { "Carol has had $CAROLS, and $theirs are left${story()}" }
                val has = alice + ground.slotsAt(chest).count(Goods.PEARL)
                assertTrue(has <= alices) { "Alice has had $alices, and has $has${story()}" }
                // All of its slots: they are read by its name.
                val filed = log.slotBalances(listOf(Nested(name, 0)), Long.MAX_VALUE).values.sumOf { it.values.sum() }
                assertEquals(if (stands == null) inside() else 0, filed) { "in the bundle${story()}" }
            }

            // What went through the two places, and by what it was given back.
            fun filed(): String = (spots + shared + hopper + Nested(name, 0)).flatMap { at ->
                val pearl = codec.encode(Goods.PEARL.item.defaultInstance).form
                val rows = log.holderEntries(at, 0, Long.MAX_VALUE).filter { log.form(it.itemFormId).contentEquals(pearl) }
                val back = log.compensated(rows.map { it.ref })
                rows.map { "${it.txId} ${it.qty} ${it.cause} ${it.counterparty} back by ${back[it.ref]}" }
            }.joinToString("\n")

            private fun put(who: Person) {
                if (boxed) return putIntoTheBox(who)
                val slot = slotOf(who)
                val n = random.nextInt(1, 6)
                val had = inside()
                if (slot < 0 || had + n > Goods.PEARL.item.defaultMaxStackSize) return
                val bundle = CraftItemStack.asNMSCopy(who.slots[slot])
                val from = who.take(Goods.PEARL, n)?.first ?: return
                bundle.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(listOf(ItemStack(Goods.PEARL.item, had + n))))
                who.slots[slot] = CraftItemStack.asBukkitCopy(bundle)
                booked = mapOf(0 to had + n)
                inBundle = inBundle || who != thief
                moved(Cause.BUNDLE_INSERT, PlayerInv(who.id, from) to Nested(name, 0), Some(Goods.PEARL.item, n), who)
                steps += "${who.name} puts $n into the bundle"
            }

            private fun share(who: Person) {
                if (who == thief && random.nextInt(3) == 0) feed() else putAt(shared, who)
            }

            private fun unshare(who: Person) {
                val slots = ground.slotsAt(shared)
                val i = slots.all().indexOfFirst { it.item == Goods.PEARL.item }
                if (i < 0) return
                val some = Some(Goods.PEARL.item, random.nextInt(1, slots.get(i).count + 1))
                val to = who.give(some) ?: return
                slots.set(i, slots.get(i).copyWithCount(slots.get(i).count - some.n))
                moved(Cause.CONTAINER_REMOVE, shared.copy(slot = i) to PlayerInv(who.id, to), some, who)
                steps += "${who.name} takes ${some.n} out of the shared chest"
            }

            // Not all that he puts into the hopper need have gone on by now.
            private fun feed() {
                if (!putAt(hopper, thief)) return
                val from = ground.slotsAt(hopper)
                val to = ground.slotsAt(shared)
                repeat(random.nextInt(1, 6)) {
                    val i = from.all().indexOfFirst { stack -> stack.item == Goods.PEARL.item }
                    val k = to.all().indexOfFirst { stack ->
                        stack.isEmpty || stack.item == Goods.PEARL.item && stack.count < stack.maxStackSize
                    }
                    if (i < 0) return
                    val one = Some(Goods.PEARL.item, 1)
                    from.set(i, from.get(i).copyWithCount(from.get(i).count - 1))
                    to.set(k, one.copy(n = to.get(k).count + 1).stack())
                    file(Cause.HOPPER_PUSH, hopper.copy(slot = i) to shared.copy(slot = k), one, thief.id)
                }
            }

            private fun putAt(at: Container, who: Person): Boolean {
                val slots = ground.slotsAt(at)
                val n = random.nextInt(1, 6)
                val i = slots.all().indexOfFirst { it.isEmpty || it.item == Goods.PEARL.item && it.count + n <= it.maxStackSize }
                val (from, some) = who.take(Goods.PEARL, n) ?: return false
                slots.set(i, some.copy(n = slots.get(i).count + n).stack())
                if (who == thief) hoarded.merge(Goods.PEARL, n, Int::plus)
                moved(Cause.CONTAINER_ADD, PlayerInv(who.id, from) to at.copy(slot = i), some, who)
                steps += "${who.name} puts $n into the ${if (at == shared) "shared chest" else if (at == hopper) "hopper" else "box"}"
                return true
            }

            private fun putIntoTheBox(who: Person) {
                if (stands == null) setDown(who)
                if (stands?.let { putAt(it, who) } == true) inBundle = inBundle || who != thief
            }

            private fun setDown(who: Person) {
                val from = slotOf(who)
                if (from < 0) return
                holder = who
                // Never in one and the same moment as it was broken.
                tick()
                val held = contents()
                val at = spots.random(random)
                val pos = BlockPos(at.x, at.y, at.z)
                who.slots[from] = null
                ground.put(pos, Blocks.SHULKER_BOX.defaultBlockState())
                stands = at
                log.setOwnerAt(world, at.x, at.y, at.z, name)
                moved(Cause.BLOCK_PLACE, PlayerInv(who.id, from) to placeOf(pos), shell, who)
                for ((i, stack) in held) {
                    ground.slotsAt(at).set(i, stack)
                    file(Cause.CONTAINER_PLACE_UNPACK, Nested(name, i) to at.copy(slot = i), someOf(stack), who.id)
                }
                booked = contents().associate { (i, stack) -> i to stack.count }
                steps += "${who.name} sets the box down at ${at.z}"
            }

            // It falls with all there is in it, and lies there.
            private fun breakUp(at: Container, who: Person) {
                tick()
                val (held, pos) = contents() to BlockPos(at.x, at.y, at.z)
                val box = named().also { it.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(ground.slotsAt(at).all())) }
                val pile = ground.lay(Location(ground.bukkit, at.x + 0.5, 64.5, at.z + 0.5), CraftItemStack.asBukkitCopy(box))
                val now = System.currentTimeMillis()
                val fall = listOf(placeOf(pos) to Void, Void to ItemEntityRef(pile.id))
                log.submit(fall.map { (from, to) -> Transfer(Cause.BLOCK_DROP, from, to, form, null, 1, now, actor = who.id) })
                for ((i, stack) in held) file(Cause.CONTAINER_BREAK_PACK, at.copy(slot = i) to Nested(name, i), someOf(stack), who.id)
                stands = null
                booked = held.associate { (i, stack) -> i to stack.count }
                ground.put(pos, Blocks.AIR.defaultBlockState())
                log.clearOwnerAt(world, at.x, at.y, at.z)
                steps += "${who.name} breaks the box at ${at.z}"
            }

            private fun takeOut(who: Person) {
                val at = stands
                val slot = slotOf(who)
                val within = (if (boxed) at != null else slot >= 0) && who.slots.any { it == null || it.isEmpty }
                if (!within || who == thief && inBundle) return
                val (i, stack) = contents().randomOrNull(random) ?: return
                val some = Some(Goods.PEARL.item, random.nextInt(1, stack.count + 1))
                val to = checkNotNull(who.give(some))
                val left = stack.copyWithCount(stack.count - some.n)
                if (at != null) {
                    ground.slotsAt(at).set(i, left)
                    moved(Cause.CONTAINER_REMOVE, at.copy(slot = i) to PlayerInv(who.id, to), some, who)
                } else {
                    val bundle = CraftItemStack.asNMSCopy(who.slots[slot])
                    bundle.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(listOf(left).filterNot { it.isEmpty }))
                    who.slots[slot] = CraftItemStack.asBukkitCopy(bundle)
                    booked = contents().associate { (i, stack) -> i to stack.count }
                    moved(Cause.BUNDLE_EXTRACT, Nested(name, i) to PlayerInv(who.id, to), some, who)
                }
                steps += "${who.name} takes ${some.n} out of the ${if (at == null) "bundle" else "box"}"
            }

            private fun eat() {
                val n = random.nextInt(1, 4)
                val (from, some) = thief.take(Goods.PEARL, n) ?: return
                lost.merge(Goods.PEARL, n, Int::plus)
                // Nor does undoing what was done before that bring it back.
                sums.replaceAll { _, had -> had.mapValues { it.value - n } }
                moved(Cause.CONSUME_FOOD, PlayerInv(thief.id, from) to Void, some, thief)
                steps += "Bob eats $n"
            }

            // On into the chest or onto the ground, by whoever has it.
            private fun letGo(who: Person) {
                stands?.let { return breakUp(it, who) }
                val from = slotOf(who)
                if (from < 0) return
                holder = who
                val stack = checkNotNull(who.slots[from])
                who.slots[from] = null
                if (random.nextBoolean()) {
                    val spot = WorldBlock(world, west + 3, 64, 3)
                    val pile = ground.lay(Location(ground.bukkit, spot.x + 0.5, 64.5, 3.5), stack)
                    moved(Cause.DROP_FROM_HAND, PlayerInv(who.id, from) to ItemEntityRef(pile.id), shell, who, spot)
                } else {
                    val i = ground.slotsAt(shared).all().indexOfFirst { it.isEmpty }
                    ground.slotsAt(shared).set(i, CraftItemStack.asNMSCopy(stack))
                    moved(Cause.CONTAINER_ADD, PlayerInv(who.id, from) to shared.copy(slot = i), shell, who)
                }
                steps += "${who.name} lets go of the bundle"
            }

            private fun take(who: Person) {
                val to = who.slots.indexOfFirst { it == null || it.isEmpty }
                val held = people.any { slotOf(it) >= 0 }
                if (to < 0 || held) return
                stands?.let { breakUp(it, who) }
                holder = who
                val pile = ground.piles.values.firstOrNull { countOf(it.stack, shell.item) > 0 }
                if (pile != null) {
                    ground.piles.remove(pile.id)
                    who.slots[to] = pile.stack
                    moved(Cause.PICKUP, ItemEntityRef(pile.id) to PlayerInv(who.id, to), shell, who, spotOf(pile))
                } else {
                    val slots = ground.slotsAt(shared)
                    val i = slots.all().indexOfFirst { it.item == shell.item }
                    who.slots[to] = CraftItemStack.asBukkitCopy(slots.get(i))
                    slots.set(i, ItemStack.EMPTY)
                    moved(Cause.CONTAINER_REMOVE, shared.copy(slot = i) to PlayerInv(who.id, to), shell, who)
                }
                steps += "${who.name} takes the bundle"
            }

            private fun act() {
                val who = people[random.nextInt(3)]
                if (!who.online) return
                when (who) {
                    people[0] -> drop(who, Goods.PEARL)
                    thief -> when (if (bundled) listOf(0, 0, 0, 4, 4, 6, 6, 6).random(random) else random.nextInt(9)) {
                        0, 1 -> steal(Goods.PEARL)
                        2, 3 -> pick(who)
                        4 -> eat()
                        5 -> drop(who, Goods.PEARL)
                        else -> passOn(who)
                    }
                    else -> when (random.nextInt(6)) {
                        0 -> pick(who)
                        1 -> unshare(who)
                        else -> passOn(who)
                    }
                }
            }

            private fun passOn(who: Person) = when (if (bundled) listOf(0, 0, 0, 2, 3, 4, 5).random(random) else random.nextInt(6)) {
                0 -> put(who)
                1 -> share(who)
                2 -> letGo(who)
                5 -> takeOut(who)
                else -> take(who)
            }

            // What it takes to look twice for the loot of one place: two thefts that went into the bundle, or into the chest, what
            // else was stolen eaten, and Carol's own beside it.
            private fun course() {
                val put = if (seed % 4 == 0) ::share else ::put
                repeat(2) {
                    times += tick()
                    steal(Goods.PEARL)
                    if (boxed && random.nextBoolean()) again(thief)
                    put.invoke(thief)
                    repeat(9) { eat() }
                }
                letGo(thief)
                take(people[2])
                repeat(2) {
                    if (boxed && random.nextBoolean()) again(people[2])
                    put.invoke(people[2])
                }
                if (random.nextBoolean()) letGo(people[2])
                this@Game.check()
            }

            // Broken and taken up, to be set down anew.
            private fun again(who: Person) {
                if (stands == null) setDown(who)
                take(who)
            }

            private fun acts(n: Int) = repeat(n) {
                if (random.nextInt(3) == 0) times += tick()
                act()
                this@Game.check()
            }

            private fun turn(last: Long): Long {
                val since = if (random.nextBoolean()) start else times.randomOrNull(random) ?: start
                return when (if (bundled) listOf(0, 3, 3, 3, 4, 5, 6, 7).random(random) else random.nextInt(8)) {
                    0, 1 -> rolledBack(HANDS_OF_ALICE, since, last, Trouble.NONE)
                    // The box is not among what it asks for, and where it stood it would be undone without it.
                    2 -> rolledBack(if (boxed) HANDS_OF_ALICE else PEARLS_OF_BOB, since, last, Trouble.NONE)
                    3 -> rolledBack(CHEST_OF_BOB, since, last, Trouble.NONE)
                    4 -> if (last > start) rolledBack(UNDO, last, last, Trouble.NONE) else last
                    5, 6 -> last.also { connect(people[random.nextInt(3)]) }
                    else -> last.also { acts(3) }
                }
            }

            fun play() {
                if (bundled) course() else acts(random.nextInt(6, 16))
                var last = start
                repeat(random.nextInt(2, 8)) {
                    // All that he carries answers for what he took, whoever's it was before.
                    if (inBundle && slotOf(thief) >= 0) letGo(thief)
                    last = turn(last)
                    this@Game.check()
                }
                for (one in people) if (!one.online) connect(one)
                this@Game.check()
            }
        }

        // What players do, whoever of them is there.
        private fun act() {
            val goods = this.goods.random(random)
            when (random.nextInt(14)) {
                0 -> pick(people[2])
                1, 2, 3 -> if (hers.online) drop(hers, goods)
                else -> if (thief.online) grief(goods)
            }
        }

        private fun grief(goods: Goods) = when (random.nextInt(10)) {
            0, 1, 2 -> steal(goods)
            3 -> hoard(goods)
            4 -> drop(thief, goods)
            5 -> place()
            6, 7 -> mine()
            else -> pick(thief)
        }

        fun play() {
            if (spread != null) return spread.play()
            repeat(random.nextInt(2, 6)) {
                act()
                check()
            }
            var last = rolledBack(listOf(CHEST_OF_BOB, HANDS_OF_ALICE, HANDS_OF_BOB).random(random), start, start)
            repeat(random.nextInt(1, 7)) {
                when (random.nextInt(20)) {
                    0, 1 -> last = rolledBack(if (random.nextBoolean()) ALL_OF_BOB else CHEST_OF_BOB, start, last)
                    2 -> last = rolledBack(if (random.nextBoolean()) HANDS_OF_ALICE else HANDS_OF_BOB, start, last)
                    in 3..9 -> last = rolledBack(UNDO, last, last)
                    10 -> connect(thief)
                    11, 12 -> connect(hers)
                    13 -> purge()
                    14, 15 -> last = undoneScattered(last)
                    else -> act()
                }
                check()
            }
            for (one in people) if (!one.online) connect(one)
            check()
        }

        private fun previewed(words: String = CHEST_OF_BOB): String? {
            tick()
            val first = said.size
            val query = parseLookupQuery("$words t:1h").copy(secondsBack = null, fromMillis = start)
            rollbacks.preview(console, LookupTarget(world, west + 1, 64, 1, "here"), query)
            settle()
            assertEquals(emptyList<String>(), failures, ::story)
            return said.drop(first).filter { "would take back" in it }.joinToString("\n").ifEmpty { null }
        }

        // What Bob hid is not in his chest any more, by whatever took it: he is asked for all of it.
        fun previewWhereTheLootWentOn() {
            repeat(3) { steal(Goods.PEARL) }
            hoard(Goods.PEARL)
            val hidden = ground.slotsAt(stash)
            val before = previewed(ALL_OF_BOB)
            for (i in 0 until hidden.size) hidden.set(i, ItemStack.EMPTY)
            assertNotEquals(before, previewed(ALL_OF_BOB), ::story)
        }

        fun undoneOverWhatDidNotLand() {
            fun drops() {
                val at = Location(ground.bukkit, west + 3.5, 64.5, 3.5)
                val pile = ground.lay(at, stackOf(Goods.STONE.item, 6))
                val way = PlayerInv(hers.id, checkNotNull(hers.take(Goods.STONE, 6)).first) to ItemEntityRef(pile.id)
                moved(Cause.DROP_FROM_HAND, way, Some(Goods.STONE.item, 6), hers, WorldBlock(world, west + 3, 64, 3))
            }

            fun run(words: String, since: Long, wrong: Trouble = Trouble.NONE): Long {
                val before = tick()
                trouble = wrong
                rollback(words, since)
                trouble = Trouble.NONE
                return before
            }
            drops()
            val one = run(HANDS_OF_ALICE, start)
            drops()
            pick(people[2])
            val two = run(UNDO, one, Trouble.FEW_PILES)
            assertEquals(3, lost[Goods.STONE], ::story)
            val was = picture()
            run(UNDO, run(UNDO, two))
            assertEquals(was, picture(), ::story)
        }

        // An undoing took the debt away from the join, and then came to nothing.
        fun joinedWhileTheDebtWasHeld() {
            log.owe(thief.id, Debt(checkNotNull(log.forms.lookup(codec.encode(Items.ENDER_PEARL.defaultInstance).form)), 5, null))
            val order = Order(null, sender = null, tick())
            order.holding += log.owedBy(thief.id).onEach { assertTrue(log.claim(it)) }
            confiscations.onJoin(PlayerJoinEvent(thief.player, Component.empty()))
            settle()
            assertEquals(5, thief.count(Goods.PEARL))
            confiscations.letGo(order)
            settle()
            assertEquals(0 to 0, thief.count(Goods.PEARL) to log.owedBy(thief.id).size)
        }

        // Another may undo it as soon as it is through itself, with what it takes still to come out of the chest it went to.
        fun undoingWaitsForWhatIsStillTaken(): Boolean {
            repeat(3) { steal(Goods.PEARL) }
            repeat(3) { hoard(Goods.PEARL) }
            val query = parseLookupQuery("$CHEST_OF_BOB t:1h").copy(secondsBack = null, fromMillis = start)
            rollbacks.preview(console, LookupTarget(world, west + 1, 64, 1, "here"), query)
            settle()
            rollbacks.applyPreview(console)
            // How much is on record as paid, and whether an undoing would wait for more, once one may begin.
            val seen = ArrayList<Pair<Int, Boolean>>()
            settle {
                val run = log.runs().last().start
                if (rollbacks.runningSince() == null) seen += log.settled(run, chest).sumOf { it.share.qty } to log.chases.any(listOf(run))
            }
            val all = seen.last().first
            assertTrue(all > 0 && seen.none { (paid, waits) -> paid < all && !waits }) { "$seen" }
            assertTrue(!seen.last().second) { "it is never through" }
            return seen.first().first < all
        }

        fun previewDroppedWhileItIsRead() {
            steal(Goods.PEARL)
            tick()
            val query = parseLookupQuery("$CHEST_OF_BOB t:1h").copy(secondsBack = null, fromMillis = start)
            rollbacks.preview(console, LookupTarget(world, west + 1, 64, 1, "here"), query)
            rollbacks.cancelPreview(console)
            settle()
            assertEquals(listOf("Rollback preview dropped."), said, ::story)
        }

        // What was asked for instead cannot be read, and the one before is not what is applied then.
        fun previewThenARefusedOne() {
            steal(Goods.PEARL)
            assertTrue("Bob" in previewed().orEmpty(), ::story)
            rollbacks.preview(console, LookupTarget(world, west + 1, 64, 1, "here"), parseLookupQuery("r:5"))
            said.clear()
            rollbacks.applyPreview(console)
            assertTrue(said.single().startsWith("Nothing to apply"), ::story)
        }

        fun previewWhereTheChestIsGone() {
            steal(Goods.PEARL)
            assertTrue("Bob" in previewed().orEmpty(), ::story)
            val pos = BlockPos(chest.x, chest.y, chest.z)
            val stood = ground.level.getBlockState(pos).asBlockData().asString
            ground.put(pos, Blocks.COBBLESTONE.defaultBlockState())
            filed(pos, stood to STONE, people[2])
            assertEquals(null, previewed(), ::story)
        }

        // Its saddle is told of by its slot, and wool by its death alone.
        fun previewOfAHorseKilled(saddle: Boolean) {
            val horse = UUID(seed.toLong(), 9)
            val pile = ground.lay(Location(ground.bukkit, west + 2.5, 64.5, 2.5), stackOf(Items.ENDER_PEARL, 1))
            val now = System.currentTimeMillis()
            val gone = EntityChange(
                west + 2, 64, 2, EntityKind.REMOVED, Cause.ENTITY_KILLED, "minecraft:horse", horse, now, actor = thief.id,
                before = bytesOf(CompoundTag()), drops = if (saddle) emptyList() else listOf(pile.id),
            )
            checkNotNull(logs.get(world)).submit(listOf(gone))
            val fell = (if (saddle) EntitySlot(horse, 400) else Void) to ItemEntityRef(pile.id)
            file(if (saddle) Cause.CONTAINER_BREAK_DROP else Cause.MOB_DROP, fell, Some(Items.ENDER_PEARL, 1), thief.id)
            tick()
            pick(thief)
            assertTrue("Bob" in previewed().orEmpty(), ::story)
        }

        // What Alice got back she lets go of again, some of it, and is then to give up from more places than one, maybe once
        // she is there again; not all of it lands.
        private fun undoneScattered(last: Long): Long {
            val got = rolledBack(HANDS_OF_ALICE, start, last, Trouble.NONE)
            if (hers.online) for (goods in this.goods) drop(hers, goods)
            if (random.nextBoolean()) pick(people.drop(1).filter { it.online }.random(random))
            if (random.nextInt(3) == 0) connect(hers)
            val undone = rolledBack(UNDO, got, got, listOf(Trouble.NONE, Trouble.FEW_PILES).filter { it in troubles }.randomOrNull(random))
            return if (random.nextInt(3) == 0) undone else rolledBack(UNDO, undone, undone, Trouble.NONE)
        }

        // The moment before the last rollback that did anything: undone is what came after it. With something going wrong now
        // and then; what went smoothly is run once more or undone at once.
        private fun rolledBack(words: String, since: Long, last: Long, wrong: Trouble? = null): Long {
            val before = tick()
            remember(before)
            val (was, talk) = picture() to said.size
            trouble = wrong ?: if (random.nextBoolean()) Trouble.NONE else troubles.random(random)
            if (trouble != Trouble.NONE) steps += "with $trouble:"
            ground.stays = (wall + placed).randomOrNull(random).takeIf { trouble == Trouble.BLOCK_STAYS }
            val ran = rollback(words, since)
            val smooth = trouble == Trouble.NONE && said.drop(talk).none { "beyond" in it || "gone since" in it }
            trouble = Trouble.NONE
            ground.stays = null
            if (smooth && ran && words == UNDO) undone(since)
            check()
            return if (!ran) last else if (smooth) againOrBack(words, since, before, was) else before
        }

        // Whatever went wrong with what is undone, all of it is there again.
        private fun undone(since: Long) {
            sums[since]?.let { assertEquals(it, sumOfAll()) { "not all is back${story()}" } }
            if (log.allOwed().isEmpty()) wears[since]?.let { assertEquals(it, worn()) { "not as worn as they were${story()}" } }
            halfway = false
        }

        // Run once more it is to change nothing, and undone at once to leave all as it [was].
        private fun againOrBack(words: String, since: Long, before: Long, was: List<String>): Long {
            val then = picture()
            val owing = { of: List<String> -> of.any { "owes" in it && !it.endsWith(" 0") } }
            val now = tick()
            remember(now)
            return when (random.nextInt(9)) {
                0, 1 -> {
                    val anew = rollback(words, since)
                    assertEquals(then, picture()) { "run once more it changes something${story()}" }
                    if (anew) now else before
                }
                2, 3 -> {
                    if (owing(then) || people.any { !it.online }) return before
                    rollback(UNDO, before)
                    // What waited for room before that may have come since.
                    if (!owing(picture()) && !owing(was)) assertEquals(was, picture()) { "undone it is not as it was${story()}" }
                    now
                }
                else -> before
            }
        }
    }

    private fun played(seed: Int, how: Game.() -> Unit) = BlockLogs(dir.resolve("blocks"), log).use { logs ->
        logs.open(world)
        Game(seed, logs, emptyList()).how()
    }

    // Alice is to give up six and has three, Carol pays the rest, and that does not land.
    @Test
    fun `what another paid and did not land is nobody's however often it is undone`() = played(1) { undoneOverWhatDidNotLand() }

    @Test
    fun `who joined while an undoing held their debt is asked once it lets go of it`() = played(1) { joinedWhileTheDebtWasHeld() }

    @Test
    fun `an undoing waits for what the rollback is still taking`() {
        var late = 0
        for (seed in 1..5) played(seed) { if (undoingWaitsForWhatIsStillTaken()) late++ }
        assertTrue(late > 0, "each of them was through with the taking before it let go")
    }

    @Test
    fun `a preview dropped while it is read is not told`() = played(1) { previewDroppedWhileItIsRead() }

    @Test
    fun `a preview refused for its words takes the one before it along`() = played(1) { previewThenARefusedOne() }

    @Test
    fun `a preview does not count on what is not in the chest any more`() = played(1) { previewWhereTheLootWentOn() }

    // Carol has built a wall where it stood: nothing is put back there, so nothing is taken for it.
    @Test
    fun `a preview asks nobody for what has nowhere to go back to`() = played(1) { previewWhereTheChestIsGone() }

    @Test
    fun `a preview tells who has what fell out of an entity it brings back`() {
        for (saddle in listOf(true, false)) played(if (saddle) 1 else 2) { previewOfAHorseKilled(saddle) }
    }

    private fun play(seeds: Iterable<Int>, troubles: List<Trouble>, goods: List<Goods> = PLAIN, spreads: Boolean = false) {
        BlockLogs(dir.resolve("blocks"), log).use { logs ->
            logs.open(world)
            val one = System.getenv("MODEL_SEED")?.toInt()
            val wrong = (if (one == null) seeds else listOf(one)).asSequence().mapNotNull { seed ->
                runCatching { Game(seed, logs, troubles, goods, spreads).play() }.exceptionOrNull()?.let { seed to it }
            }.take(MOST_WRONG).toList()
            // One is told in full, and the others by their numbers.
            val (seed, failure) = wrong.firstOrNull() ?: return
            throw AssertionError("MODEL_SEED=$seed of ${wrong.map { it.first }}: ${failure.message}", failure)
        }
    }

    @Test
    fun `nothing is made and nothing is lost by rollbacks and their undoing`() =
        play((1..(System.getenv("MODEL_SEEDS")?.toInt() ?: GAMES)).toSet() + RARE, TROUBLES)

    // Bob takes Alice's in several goes and it goes on through a bundle, a chest others use, the ground and Carol.
    @Test
    fun `nobody gives up more than came to them of what was stolen`() =
        play(1..(System.getenv("MODEL_SEEDS")?.toInt() ?: SPREAD_GAMES), emptyList(), listOf(Goods.PEARL), spreads = true)

    @Test
    fun `nothing worn comes back repaired`() =
        play((1..(System.getenv("MODEL_SEEDS")?.toInt() ?: WORN_GAMES)).toSet() + WORN_RARE, TROUBLES, listOf(Goods.PICK, Goods.STONE))

    @Test
    fun `nor where the disk refuses a write halfway`() = play(1..GAMES_ON_A_FULL_DISK, listOf(Trouble.FULL_DISK))
}
