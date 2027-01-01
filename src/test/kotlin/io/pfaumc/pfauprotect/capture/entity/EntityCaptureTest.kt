package io.pfaumc.pfauprotect.capture.entity

import com.google.common.collect.ImmutableList
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.allayFollowing
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.attribution.EntityOrigins
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.Spot
import io.pfaumc.pfauprotect.capture.block.blockStub
import io.pfaumc.pfauprotect.key
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.playerStub
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.RegistryAccess
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.DoubleTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.HangingEntity
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.storage.ValueOutput
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.craftbukkit.CraftServer
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.craftbukkit.entity.CraftHanging
import org.bukkit.craftbukkit.entity.CraftItemFrame
import org.bukkit.craftbukkit.entity.CraftLivingEntity
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry
import org.bukkit.damage.DamageSource
import org.bukkit.entity.Arrow
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Llama
import org.bukkit.entity.LlamaSpit
import org.bukkit.entity.Player
import org.bukkit.entity.Wither
import org.bukkit.event.entity.EntityCombustByBlockEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDamageEvent.DamageCause
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityResurrectEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.inventory.EquipmentSlot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import sun.misc.Unsafe
import java.util.UUID
import net.minecraft.world.entity.Entity as NmsEntity
import net.minecraft.world.entity.EntityType as NmsEntityType
import net.minecraft.world.entity.LivingEntity as NmsLivingEntity
import net.minecraft.world.item.ItemStack as NmsItemStack
import org.bukkit.inventory.ItemStack as BukkitItemStack

@ExtendWith(Vanilla::class)
class EntityCaptureTest : BothPlanes() {
    private val tasks = ArrayList<() -> Unit>()

    private fun runTasks() {
        while (tasks.isNotEmpty()) tasks.removeFirst()()
    }
    private val summoned = EntityOrigins()

    private var clock = now

    // Entities a test puts on another region, where Folia forbids reading them.
    private val elsewhere = HashSet<UUID>()

    private val attribution by lazy { Attribution(shared.registries, logs) }

    private fun capture(spawns: Spawns = Spawns()) = EntityCapture(
        logs, spawns.origins, attribution, summoned,
        later = { _, task -> tasks += task }, laterOn = { _, task, _ -> tasks += task }, offThread = { tasks += it },
        clock = { clock },
        owned = { it.uniqueId !in elsewhere },
    )

    private fun cow(x: Double, health: Float, name: String?, ticks: Int, resting: Boolean = false, touched: Boolean = false): ByteArray {
        val tag = CompoundTag()
        if (touched) tag.put("BukkitValues", CompoundTag().apply { putByte("pfauprotect:touched", 1) })
        tag.putBoolean("EatingHaystack", resting)
        tag.putBoolean("Sitting", resting)
        tag.put(
            "Pos",
            ListTag().apply {
                add(DoubleTag.valueOf(x))
                add(DoubleTag.valueOf(64.0))
                add(DoubleTag.valueOf(0.0))
            },
        )
        tag.putFloat("Health", health)
        tag.putInt("Spigot.ticksLived", ticks)
        if (name != null) tag.putString("CustomName", name)
        return bytesOf(tag)
    }

    // A cow that walked a step, healed and lived another tick is the cow it was. A cow somebody named is not.
    @Test
    fun `only what a hand can change counts as a change`() {
        val before = cow(1.0, 5f, null, 100)
        assertFalse(changedBetween(before, cow(1.7, 10f, null, 101)))
        // A horse stops grazing when it is mounted; that is the horse, not the hand. A pet sits down
        // only for its owner.
        assertFalse(changedBetween(before, cow(1.0, 5f, null, 100, resting = true)))
        assertTrue(changedBetween(before, cow(1.0, 5f, "Burenka", 100)))
        // The plugin's own mark of a hand is not the hand's change.
        assertFalse(changedBetween(before, cow(1.0, 5f, null, 100, touched = true)))
    }

    // An allay handed an item follows the thief: the one memory of its brain that a hand sets, and a change.
    @Test
    fun `whom an allay follows is a change`() {
        assertFalse(changedBetween(bytesOf(allayFollowing(alice, 1)), bytesOf(allayFollowing(alice, 2))))
        assertTrue(changedBetween(bytesOf(allayFollowing(alice, 1)), bytesOf(allayFollowing(bob, 1))))
        assertTrue(changedBetween(bytesOf(allayFollowing(null, 1)), bytesOf(allayFollowing(bob, 1))))
    }

    // CoreProtect marks an entity on every click: its bookkeeping, not the player's change, and left
    // as it is by a rollback. The slots this plugin booked on the entity still count.
    @Test
    fun `what other plugins keep on an entity is theirs`() {
        fun marked(vararg keys: String) = CompoundTag().apply {
            put("BukkitValues", CompoundTag().apply { for (key in keys) putByte(key, 1) })
        }
        val before = marked("pfauprotect:held_16")
        assertFalse(changedBetween(bytesOf(before), bytesOf(marked("pfauprotect:held_16", "coreprotect:pending_entity_identity"))))
        assertTrue(changedBetween(bytesOf(before), bytesOf(marked("coreprotect:pending_entity_identity"))))

        val back =
            keepingOthersMarks(
                marked("pfauprotect:held_3", "coreprotect:old"),
                marked("pfauprotect:held_16", "coreprotect:pending_entity_identity"),
            )
        assertEquals(setOf("pfauprotect:held_3", "coreprotect:pending_entity_identity"), back.getCompoundOrEmpty("BukkitValues").keySet())
    }

    // A death nobody stands behind: a mob somebody had a hand in always, the place's own mob unless it is
    // one of a farm's crowd, a zombie the night spawned never.
    @Test
    fun `a death with nobody behind it is kept for a mob somebody owns`() {
        assertTrue(worthRecording(touched = true, keepsItsPlace = false, sameKindInChunk = 50))
        assertTrue(worthRecording(touched = false, keepsItsPlace = true, sameKindInChunk = Settings.crowd - 1))
        assertFalse(worthRecording(touched = false, keepsItsPlace = true, sameKindInChunk = Settings.crowd))
        assertFalse(worthRecording(touched = false, keepsItsPlace = false, sameKindInChunk = 1))
    }

    // A frame broken by a hit is heard by its break and by its removal, and a rollback that takes an
    // entity away writes the removal itself: either way the next sighting must not write a second row.
    @Test
    fun `an entity's removal is written once however often it is heard`() {
        val capture = capture()
        val mob = dying(ground, 0f, ::starve)
        summoned.appeared(mob.uniqueId, alice)
        die(capture, mob, heard = 2)
        assertEquals(1, rowsHere().count { it.uuid == mob.uniqueId })

        val takenAway = dying(ground, 0f, ::starve)
        summoned.appeared(takenAway.uniqueId, alice)
        capture.forget(takenAway.uniqueId, gone = true)
        die(capture, takenAway)
        assertEquals(0, rowsHere().count { it.uuid == takenAway.uniqueId })

        // Brought back by a rollback, it dies again under the same id, and that is another death.
        capture.forget(mob.uniqueId, gone = false)
        die(capture, mob)
        assertEquals(2, rowsHere().count { it.uuid == mob.uniqueId })
        // So is one long after, with no rollback of this server's run between.
        val old = UUID.randomUUID()
        assertTrue(capture.firstSighting(old, now))
        assertFalse(capture.firstSighting(old, now + 1))
        assertTrue(capture.firstSighting(old, now + 60_000))
    }

    // A player who dies of their own arrow or their own dynamite is no grief between players. What fell
    // out of a player killed by another is named on the row, for a rollback of the killer to take back.
    @Test
    fun `a player killed by another is written with their drops and one killed by themselves has no actor`() {
        val spawns = Spawns()
        val capture = capture(spawns)
        fun player(id: UUID, killer: Player? = null) = playerStub(
            id,
            mapOf(
                "getKiller" to killer,
                "getWorld" to ground,
                "getLocation" to { _: Array<out Any?> -> Location(ground, 3.5, 64.0, 3.5) },
            ),
        )
        fun die(victim: Player, dropping: () -> Unit = {}) {
            capture.onPlayerDeath(PlayerDeathEvent(victim, stub(DamageSource::class.java), mutableListOf(), 0, null, false))
            dropping()
            runTasks()
            log.drain()
        }

        die(player(alice, killer = player(alice)))
        // A death with nobody behind it is written too, with no actor.
        val own = rowsHere().single()
        assertEquals(Cause.PLAYER_DIED, own.cause)
        assertNull(own.actor)

        val spot = Spot(world, 3.5, 64.0, 3.5)
        val drop = UUID.randomUUID()
        die(player(alice, killer = player(bob))) {
            spawns.origins.expect(PlayerInv(alice, 0), Cause.DEATH_DROP, key("diamond"), spot, 1, tag = alice)
            spawns.origins.expect(PlayerInv(bob, 0), Cause.DEATH_DROP, key("diamond"), spot, 1, tag = bob)
            assertEquals(1, spawns.origins.claim(drop, spot, key("diamond"), 1))
            assertEquals(1, spawns.origins.claim(UUID.randomUUID(), spot, key("diamond"), 1))
        }
        val row = rowsHere().single { it.actor != null }
        assertEquals(EntityKind.PLAYER_DIED, row.kind)
        assertEquals(alice, row.uuid)
        assertEquals(bob, row.actor)
        assertEquals(Confidence.FACT, row.confidence)
        assertEquals(listOf(drop), row.drops)
    }

    // A totem that took a death Bob dealt is a row on Bob, which is how a rollback of him finds it; one spent
    // on a death nobody dealt is the item plane's alone.
    @Test
    fun `a totem knocked out by another player is written on them`() {
        val capture = capture()
        fun player(id: UUID, killer: Player? = null) = playerStub(
            id,
            mapOf(
                "getKiller" to killer,
                "getLastDamageCause" to null,
                "getWorld" to ground,
                "getLocation" to { _: Array<out Any?> -> Location(ground, 3.5, 64.0, 3.5) },
            ),
        )
        fun pop(victim: Player) {
            capture.onResurrect(EntityResurrectEvent(victim, EquipmentSlot.OFF_HAND))
            runTasks()
            log.drain()
        }

        pop(player(alice))
        assertTrue(rowsHere().isEmpty())

        pop(player(alice, killer = player(bob)))
        val row = rowsHere().single()
        assertEquals(EntityKind.TOTEM_POPPED, row.kind)
        assertEquals(Cause.TOTEM_CONSUME, row.cause)
        assertEquals(alice to bob, row.uuid to row.actor)
    }

    private val ground by lazy {
        stub(
            World::class.java,
            mapOf(
                "getUID" to world,
                "getName" to "world",
                "getBlockAt" to { _: Array<out Any?> -> blockStub(world, 3, 64, 3, Blocks.AIR.defaultBlockState().asBlockData()) },
                "getChunkAt" to { _: Array<out Any?> -> stub(Chunk::class.java, mapOf("getEntities" to emptyArray<Entity>())) },
            ),
        )
    }

    private fun rowsHere() = log.entitiesAt(3, 64, 3, 0, Long.MAX_VALUE, 100).rows

    private fun die(capture: EntityCapture, mob: Dying, heard: Int = 1) {
        repeat(heard) { capture.onDeath(EntityDeathEvent(mob, stub(DamageSource::class.java), mutableListOf())) }
        runTasks()
        log.drain()
    }

    private fun mobDies(damage: (Dying) -> EntityDamageEvent, fell: Float = 0f): EntityRow {
        val capture = capture()
        val mob = dying(ground, fell, damage)
        die(capture, mob)
        return rowsHere().single { it.uuid == mob.uniqueId }
    }

    // The floor a mob fell from went away while Alice only stood near the piston that pulled it: the
    // journal knows her as a witness, and a witness is not who killed the mob.
    @Test
    fun `a mob killed by a change only witnessed around it names nobody`() {
        log.submit(
            listOf(
                BlockChange(3, 83, 3, "minecraft:stone", "minecraft:air", Cause.BLK_PISTON_RETRACT, now, Confidence.NEARBY, actor = alice),
            ),
        )
        log.drain()

        val row = mobDies(::fall, fell = 20f)
        assertEquals(EntityKind.REMOVED, row.kind)
        assertNull(row.actor)
        assertEquals(Confidence.NEARBY, row.confidence)
    }

    @Test
    fun `a mob that fell off a floor somebody broke a moment ago names them, as a guess`() {
        log.submit(listOf(BlockChange(3, 83, 3, "minecraft:stone", "minecraft:air", Cause.BLK_PLAYER_BREAK, now, actor = bob)))
        log.drain()

        val row = mobDies(::fall, fell = 20f)
        assertEquals(bob, row.actor)
        assertEquals(Confidence.INFERRED, row.confidence)
    }

    // The rose was put under it that very second, where a rollback had changed the place before: its row is on the way still.
    @Test
    fun `a mob that died of a change not written yet names who made it`() {
        fun change(by: UUID, cause: Cause, at: Long) =
            log.submit(listOf(BlockChange(3, 83, 3, "minecraft:stone", "minecraft:air", cause, at, actor = by)))
        change(alice, Cause.ROLLBACK, now - 1_000)
        log.drain()
        val mob = dying(ground, 20f, ::fall)
        capture().onDeath(EntityDeathEvent(mob, stub(DamageSource::class.java), mutableListOf()))
        tasks.removeFirst()()
        change(bob, Cause.BLK_PLAYER_BREAK, now)
        // Whoever tidies up after it is not behind it.
        change(alice, Cause.BLK_PLAYER_PLACE, now + 60_000)
        runTasks()
        log.drain()
        assertEquals(bob, rowsHere().single { it.uuid == mob.uniqueId }.actor)
    }

    @Test
    fun `a frame that fell off its wall names whoever took the wall away`() {
        log.submit(listOf(BlockChange(3, 64, 2, "minecraft:stone", "minecraft:air", Cause.BLK_PLAYER_BREAK, now, actor = bob)))
        log.drain()
        val wall = blockStub(world, 3, 64, 2, Blocks.AIR.defaultBlockState().asBlockData())
        val ground = stub(
            World::class.java,
            mapOf(
                "getUID" to world,
                "getName" to "world",
                "getBlockAt" to { _: Array<out Any?> ->
                    blockStub(world, 3, 64, 3, Blocks.AIR.defaultBlockState().asBlockData(), mapOf(BlockFace.NORTH to wall))
                },
            ),
        )
        val frame = hung(ground, BlockFace.NORTH)

        capture().onHangingBreak(HangingBreakEvent(frame, HangingBreakEvent.RemoveCause.PHYSICS))
        runTasks()
        log.drain()

        val row = rowsHere().single()
        assertEquals(EntityKind.REMOVED, row.kind)
        assertEquals(frame.uniqueId, row.uuid)
        assertEquals(bob, row.actor)
        assertEquals(Confidence.INFERRED, row.confidence)
    }

    // A llama's spit at a zombie went into a frame and knocked its map out, with no player anywhere: the frame as
    // it was is still written, or a rollback around it has nothing to hang the map back from.
    @Test
    fun `a frame's item knocked out by a mob's shot is written as the frame was, on nobody`() {
        val frame = framed(ground, "minecraft:filled_map")
        val llama = stub(Llama::class.java, mapOf("getUniqueId" to UUID.randomUUID()))
        val spit = stub(
            LlamaSpit::class.java,
            mapOf("getShooter" to llama, "getType" to EntityType.LLAMA_SPIT, "getUniqueId" to UUID.randomUUID()),
        )
        val capture = capture()

        capture.onFrameHit(EntityDamageByEntityEvent(spit, frame, DamageCause.PROJECTILE, stub(DamageSource::class.java), 1.0))
        (frame.handle as HoldingFrame).holds = null
        // The slot's debit is booked before the frame is read again: the row is dated by the reading before the hit,
        // or a rollback reading the slots from the row's moment misses the debit.
        val hit = clock
        clock += 50
        runTasks()
        log.drain()

        val row = rowsHere().single()
        assertEquals(EntityKind.CHANGED, row.kind)
        assertEquals(frame.uniqueId, row.uuid)
        assertNull(row.actor)
        assertEquals(hit, row.timestamp)
        assertEquals("minecraft:filled_map", nbtOf(shared.payload(row.payloadBefore!!)!!).getCompoundOrEmpty("Item").getStringOr("id", ""))

        // A player's own shot raises the frame change event, which writes the row on them.
        val player = playerStub(alice)
        val arrow = stub(
            Arrow::class.java,
            mapOf("getShooter" to player, "getType" to EntityType.ARROW, "getUniqueId" to UUID.randomUUID()),
        )
        val again = framed(ground, "minecraft:filled_map")
        capture.onFrameHit(EntityDamageByEntityEvent(arrow, again, DamageCause.PROJECTILE, stub(DamageSource::class.java), 1.0))
        assertTrue(tasks.isEmpty())
    }

    // Alice hit it a while ago, and the frame still names her.
    @Test
    fun `a frame a console kills is on nobody and one that vanishes on whoever hit it`() {
        val capture = capture()
        fun gone(by: (Entity) -> Unit): EntityRow {
            val frame = framed(ground, "minecraft:filled_map")
            val hit = EntityDamageByEntityEvent(playerStub(alice), frame, DamageCause.ENTITY_ATTACK, stub(DamageSource::class.java), 1.0)
            frame.lastDamageCause = hit
            by(frame)
            runTasks()
            log.drain()
            return rowsHere().single { it.uuid == frame.uniqueId }
        }
        assertNull(gone { capture.ending(it, null) }.actor)
        assertEquals(alice, gone(capture::vanishing).actor)
    }

    // What a rollback brings the mob back from; its riders are entities of their own, named by UUID
    // alone, and so is what it sat in, for the rollback to seat them again.
    @Test
    fun `a removed mob keeps its whole NBT without its passengers`() {
        val cart = UUID.randomUUID()
        val pig = UUID.randomUUID()
        var cow: UUID? = null
        val row = mobDies({ mob ->
            cow = mob.uniqueId
            (mob.handle as Saved).seated(on = savedAs(cart), riders = listOf(savedAs(pig)))
            fall(mob)
        }, fell = 20f)
        val saved = nbtOf(shared.payload(row.payloadBefore!!)!!)
        assertEquals("minecraft:cow", saved.getStringOr("id", ""))
        assertFalse(saved.contains("Passengers"))
        assertEquals(listOf(cow to cart, pig to cow), seatsOf(cow!!, saved))
        // Getting out of the cart is no change of the cow's own.
        assertFalse(
            changedBetween(
                bytesOf(saved),
                bytesOf(
                    saved.copy().apply {
                        remove(VEHICLE)
                        remove(RIDERS)
                    },
                ),
            ),
        )
    }

    @Test
    fun `a mob brought in that dies of nothing anybody did names its summoner and not a witness`() {
        fun diesOf(confidence: Confidence) = mobDies({ mob ->
            summoned.appeared(mob.uniqueId, alice, confidence)
            starve(mob)
        })
        val summoner = diesOf(Confidence.FACT)
        assertEquals(alice, summoner.actor)
        assertEquals(Confidence.INFERRED, summoner.confidence)
        assertNull(diesOf(Confidence.NEARBY).actor)
    }

    // A command kills with no blow and no killer: whoever typed it is told ahead, and only for a death by it.
    @Test
    fun `a mob a kill command takes is written on whoever typed it`() {
        fun diesOf(cause: DamageCause, by: UUID? = alice, hitter: Player? = null) = capture().let { capture ->
            val mob = dying(ground, 0f) { EntityDamageEvent(it, cause, stub(DamageSource::class.java), 1.0) }
            mob.hitter = hitter
            capture.touch(mob)
            // Named in one it lived through before that, which a console's has nothing to do with.
            capture.ending(mob, alice)
            capture.ending(mob, by)
            die(capture, mob)
            rowsHere().single { it.uuid == mob.uniqueId }
        }
        assertEquals(alice, diesOf(DamageCause.KILL).actor)
        assertNull(diesOf(DamageCause.FALL).actor)
        // The game still names whoever hit it last, who did not kill it.
        val hitter = playerStub(UUID.randomUUID())
        assertEquals(alice, diesOf(DamageCause.KILL, hitter = hitter).actor)
        assertNull(diesOf(DamageCause.KILL, by = null, hitter = hitter).actor)
    }

    // Another plugin may kill by itself what burns, and may refuse a command's kill.
    @Test
    fun `whoever set a mob alight is behind its burning and not behind a kill`() {
        val lava = Blocks.LAVA.defaultBlockState().asBlockData()
        attribution.placed(WorldBlock(world, 3, 64, 3), lava.asString, alice)
        fun diesOf(cause: DamageCause, by: UUID? = null) = capture().let { capture ->
            val mob = dying(ground, 0f) { EntityDamageEvent(it, cause, stub(DamageSource::class.java), 1.0) }
            capture.touch(mob)
            capture.onCombust(EntityCombustByBlockEvent(blockStub(world, 3, 64, 3, lava), mob, 15f))
            by?.let { capture.ending(mob, it) }
            die(capture, mob)
            rowsHere().single { it.uuid == mob.uniqueId }.actor
        }
        assertNull(diesOf(DamageCause.KILL))
        assertEquals(alice, diesOf(DamageCause.FIRE_TICK, by = UUID.randomUUID()))
    }

    @Test
    fun `a kill command another plugin refused is not behind a later death`() {
        val capture = capture()
        val mob = dying(ground, 0f) { EntityDamageEvent(it, DamageCause.MAGIC, stub(DamageSource::class.java), 1.0) }
        capture.touch(mob)
        capture.ending(mob, alice)
        die(capture, mob)
        // A rollback brings it back.
        capture.forget(mob.uniqueId, gone = false)
        mob.damage = EntityDamageEvent(mob, DamageCause.KILL, stub(DamageSource::class.java), 1.0)
        die(capture, mob)
        assertEquals(listOf(null, null), rowsHere().filter { it.uuid == mob.uniqueId }.map { it.actor })
    }

    // The game hands a mob's things to what it turns into before it says so: the one brought back has to wear them.
    @Test
    fun `a mob that turned is written with what it wore`() {
        fun wears(item: String?) = CompoundTag().apply {
            putString("id", "minecraft:zombie")
            if (item != null) put("equipment", CompoundTag().apply { putString("mainhand", item) })
        }
        val sword = wears("minecraft:diamond_sword")
        assertEquals(sword, nbtOf(wearing(bytesOf(wears(null)), bytesOf(sword))))
        // One that kept its own, and one whose heir has nothing.
        val shovel = wears("minecraft:iron_shovel")
        assertEquals(shovel, nbtOf(wearing(bytesOf(shovel), bytesOf(sword))))
        assertEquals(wears(null), nbtOf(wearing(bytesOf(wears(null)), bytesOf(wears(null)))))
    }

    // Prod: a mob's last damage named an arrow already gone, Folia threw on reading its shooter and the
    // mob's row was lost. The death is still written, on nobody.
    @Test
    fun `a mob whose last blow came from a shot gone off its region is written on nobody`() {
        val arrow = offRegion(Arrow::class.java, "getType" to EntityType.ARROW, "getShooter" to folia)
        val row = killedBy(arrow)
        assertEquals(Cause.ENTITY_KILLED, row.cause)
        assertNull(row.actor)

        // A spit whose llama stands on another region: the llama's owner cannot be read there.
        val llama = offRegion(Llama::class.java, "getOwner" to folia)
        val spit = stub(
            LlamaSpit::class.java,
            mapOf("getShooter" to llama, "getType" to EntityType.LLAMA_SPIT, "getUniqueId" to UUID.randomUUID()),
        )
        assertNull(killedBy(spit).actor)

        // A player who has walked off to another region is still named: their id is safe to read anywhere.
        val player = playerStub(alice)
        elsewhere += alice
        assertEquals(alice, killedBy(player).actor)
    }

    private val folia = { _: Array<out Any?> -> throw IllegalStateException("Accessing entity state off owning region's thread") }

    private fun <T : Entity> offRegion(type: Class<T>, vararg answers: Pair<String, Any?>): T =
        stub(type, mapOf("getUniqueId" to UUID.randomUUID(), *answers)).also { elsewhere += it.uniqueId }

    private fun killedBy(damager: Entity) =
        mobDies({ EntityDamageByEntityEvent(damager, it, DamageCause.ENTITY_ATTACK, stub(DamageSource::class.java), 1.0) })

    @Test
    fun `a mob killed by a wither names whoever built the wither`() {
        val wither = stub(Wither::class.java, mapOf("getUniqueId" to UUID.randomUUID(), "getType" to EntityType.WITHER))
        summoned.appeared(wither.uniqueId, alice)
        val row = mobDies({ EntityDamageByEntityEvent(wither, it, DamageCause.ENTITY_EXPLOSION, stub(DamageSource::class.java), 1.0) })
        assertEquals(Cause.BLK_WITHER, row.cause)
        assertEquals(alice, row.actor)
        assertEquals(Confidence.INFERRED, row.confidence)
    }
}

// The capture saves a dying mob's NBT through its CraftEntity, and a real one needs a running server.
// These shells are made without their constructors and answer only what a death reads.
private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

private class Saved(type: NmsEntityType<out ArmorStand>, level: Level) : ArmorStand(type, level) {
    override fun registryAccess(): RegistryAccess = ServerRegistries.access

    override fun saveAsPassenger(
        output: ValueOutput,
        includeAll: Boolean,
        includeNonSaveable: Boolean,
        forceSerialization: Boolean,
    ): Boolean {
        output.putString("id", "minecraft:cow")
        output.child("Passengers").putString("id", "minecraft:pig")
        return true
    }

    // Made without a constructor, so nothing of its own is set until a test sets it.
    private var on: NmsEntity? = null

    override fun getVehicle(): NmsEntity? = on

    fun seated(on: NmsEntity? = null, riders: List<NmsEntity> = emptyList()) = apply {
        this.on = on
        passengers = ImmutableList.copyOf(riders)
    }

    fun named(id: UUID) = apply { uuid = id }
}

private fun savedAs(id: UUID) = (unsafe.allocateInstance(Saved::class.java) as Saved).named(id).seated()

private class Dying(server: CraftServer, handle: NmsLivingEntity) : CraftLivingEntity(server, handle) {
    lateinit var id: UUID
    lateinit var ground: World
    lateinit var saved: NmsLivingEntity
    lateinit var damage: EntityDamageEvent
    var fell = 0f
    var hitter: Player? = null

    override fun getHandle(): NmsLivingEntity = saved
    override fun getUniqueId(): UUID = id
    override fun getWorld(): World = ground
    override fun getLocation(): Location = Location(ground, 3.5, 64.0, 3.5)
    override fun getFallDistance(): Float = fell
    override fun getLastDamageCause(): EntityDamageEvent = damage
    override fun getKiller(): Player? = hitter
    override fun getPersistentDataContainer() = CraftPersistentDataContainer(CraftPersistentDataTypeRegistry())
}

private class SavedFrame(type: NmsEntityType<out ItemFrame>, level: Level) : ItemFrame(type, level) {
    override fun registryAccess(): RegistryAccess = ServerRegistries.access

    override fun saveAsPassenger(
        output: ValueOutput,
        includeAll: Boolean,
        includeNonSaveable: Boolean,
        forceSerialization: Boolean,
    ): Boolean {
        output.putString("id", "minecraft:item_frame")
        return true
    }
}

// A frame whose saved NBT holds whatever [holds] names, for a test to take the item out between two readings.
private class HoldingFrame(type: NmsEntityType<out ItemFrame>, level: Level) : ItemFrame(type, level) {
    var holds: String? = null

    override fun registryAccess(): RegistryAccess = ServerRegistries.access

    override fun saveAsPassenger(
        output: ValueOutput,
        includeAll: Boolean,
        includeNonSaveable: Boolean,
        forceSerialization: Boolean,
    ): Boolean {
        output.putString("id", "minecraft:item_frame")
        holds?.let { output.child("Item").putString("id", it) }
        return true
    }
}

private class Framed(server: CraftServer, handle: ItemFrame) : CraftItemFrame(server, handle) {
    lateinit var id: UUID
    lateinit var ground: World
    lateinit var saved: HoldingFrame

    override fun getHandle(): ItemFrame = saved
    override fun getUniqueId(): UUID = id
    override fun getWorld(): World = ground
    override fun getLocation(): Location = Location(ground, 3.5, 64.0, 3.5)
    override fun isValid(): Boolean = true
    override fun isFixed(): Boolean = false
    override fun getItem(): BukkitItemStack =
        saved.holds?.let { CraftItemStack.asBukkitCopy(NmsItemStack(Items.FILLED_MAP)) } ?: BukkitItemStack.empty()
    override fun getPersistentDataContainer() = CraftPersistentDataContainer(CraftPersistentDataTypeRegistry())
}

private fun framed(ground: World, holds: String): Framed {
    val frame = shell(Framed::class.java, EntityType.ITEM_FRAME)
    frame.id = UUID.randomUUID()
    frame.ground = ground
    frame.saved = (unsafe.allocateInstance(HoldingFrame::class.java) as HoldingFrame).also {
        it.passengers = ImmutableList.of()
        it.holds = holds
    }
    return frame
}

private class Hung(server: CraftServer, handle: HangingEntity) : CraftHanging(server, handle) {
    lateinit var id: UUID
    lateinit var ground: World
    lateinit var saved: HangingEntity
    lateinit var face: BlockFace

    override fun getHandle(): HangingEntity = saved
    override fun getUniqueId(): UUID = id
    override fun getWorld(): World = ground
    override fun getLocation(): Location = Location(ground, 3.5, 64.0, 3.5)
    override fun getAttachedFace(): BlockFace = face
}

private fun <T : CraftEntity> shell(cls: Class<T>, type: EntityType): T = cls.cast(unsafe.allocateInstance(cls)).also {
    CraftEntity::class.java.getDeclaredField("entityType").apply { isAccessible = true }.set(it, type)
}

private fun hung(ground: World, face: BlockFace): Hung {
    val frame = shell(Hung::class.java, EntityType.ITEM_FRAME)
    frame.id = UUID.randomUUID()
    frame.ground = ground
    frame.face = face
    frame.saved = (unsafe.allocateInstance(SavedFrame::class.java) as SavedFrame).also { it.passengers = ImmutableList.of() }
    return frame
}

private fun dying(ground: World, fell: Float, damage: (Dying) -> EntityDamageEvent): Dying {
    val mob = shell(Dying::class.java, EntityType.COW)
    mob.id = UUID.randomUUID()
    mob.ground = ground
    mob.fell = fell
    mob.saved = (unsafe.allocateInstance(Saved::class.java) as Saved).seated()
    mob.damage = damage(mob)
    return mob
}

private fun fall(mob: Dying) = EntityDamageEvent(mob, DamageCause.FALL, stub(DamageSource::class.java), 20.0)

private fun starve(mob: Dying) = EntityDamageEvent(mob, DamageCause.STARVATION, stub(DamageSource::class.java), 1.0)
