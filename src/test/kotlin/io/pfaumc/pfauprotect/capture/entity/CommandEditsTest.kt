package io.pfaumc.pfauprotect.capture.entity

import com.google.common.collect.ImmutableList
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.bookHeld
import io.pfaumc.pfauprotect.capture.item.heldBy
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.core.RegistryAccess
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.item.Items
import net.minecraft.world.level.storage.ValueOutput
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.craftbukkit.CraftServer
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.craftbukkit.entity.CraftItemFrame
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry
import org.bukkit.entity.EntityType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import sun.misc.Unsafe
import java.util.UUID
import net.minecraft.world.entity.Entity as NmsEntity
import net.minecraft.world.item.ItemStack as NmsItemStack
import org.bukkit.inventory.ItemStack as BukkitItemStack

private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

// A frame whose saved NBT holds whatever [holds] names.
private class Frame(type: net.minecraft.world.entity.EntityType<out ItemFrame>, level: net.minecraft.world.level.Level) :
    ItemFrame(type, level) {
    var holds: String? = null
    var count = 1
    var air = 0
    var fixed = false

    override fun registryAccess(): RegistryAccess = ServerRegistries.access

    override fun saveAsPassenger(
        output: ValueOutput,
        includeAll: Boolean,
        includeNonSaveable: Boolean,
        forceSerialization: Boolean,
    ): Boolean {
        output.putString("id", "minecraft:item_frame")
        output.putInt("Air", air)
        output.putBoolean("Fixed", fixed)
        holds?.let { output.child("Item").putString("id", it) }
        return true
    }
}

private class Seen(server: CraftServer, handle: ItemFrame) : CraftItemFrame(server, handle) {
    lateinit var id: UUID
    lateinit var ground: World
    lateinit var saved: Frame
    lateinit var data: CraftPersistentDataContainer

    override fun getHandle(): ItemFrame = saved
    override fun getUniqueId(): UUID = id
    override fun getWorld(): World = ground
    override fun getLocation(): Location = Location(ground, 3.5, 64.0, 3.5)
    override fun getItem(): BukkitItemStack =
        saved.holds?.let { CraftItemStack.asBukkitCopy(NmsItemStack(Items.ELYTRA, saved.count)) } ?: BukkitItemStack.empty()
    override fun getPersistentDataContainer() = data
}

@ExtendWith(Vanilla::class)
class CommandEditsTest : BothPlanes() {
    private val sunk = ArrayList<Transfer>()
    private val codec by lazy { ItemFormCodec(shared.registries, ServerRegistries.access) }

    private fun edits() = CommandEdits(
        logs,
        codec,
        MobInventories(codec, Spawns().coalescer, NoPlacedForms, {}) { _, _ -> },
        sunk::addAll,
        currentTick = { tick },
    ) {}

    private var tick = 0

    private fun frame(holds: String?): Seen {
        val seen = unsafe.allocateInstance(Seen::class.java) as Seen
        CraftEntity::class.java.getDeclaredField("entityType").apply { isAccessible = true }.set(seen, EntityType.ITEM_FRAME)
        seen.id = UUID.randomUUID()
        seen.ground = worldStub(world)
        seen.data = CraftPersistentDataContainer(CraftPersistentDataTypeRegistry())
        seen.saved = (unsafe.allocateInstance(Frame::class.java) as Frame).also {
            it.passengers = ImmutableList.of()
            it.holds = holds
            it.count = 1
        }
        NmsEntity::class.java.getDeclaredField("bukkitEntity").apply { isAccessible = true }.set(seen.saved, seen)
        return seen
    }

    private fun book(frame: Seen) = bookHeld(frame, 0, checkNotNull(codec.encodeOrNull(frame.item)).form)

    private fun commanded(frame: Seen, command: () -> Unit) {
        sunk.clear()
        val file = edits().reading(frame.saved, Cause.CMD_DATA_MERGE, alice)
        command()
        file()
        log.drain()
    }

    private fun rowsOf(frame: Seen) = log.entitiesAt(3, 64, 3, 0, Long.MAX_VALUE, 100).rows.filter { it.uuid == frame.id }

    @Test
    fun `what a command takes out of a frame and puts in is booked under it beside a row of the frame`() {
        val frame = frame("minecraft:elytra")
        book(frame)
        commanded(frame) { frame.saved.holds = null }
        val slot = EntitySlot(frame.id, 0)
        val taken = sunk.single()
        assertEquals(listOf(Cause.CMD_DATA_MERGE, slot, Void, alice), listOf(taken.cause, taken.from, taken.to, taken.actor))
        assertEquals(WorldBlock(world, 3, 64, 3), taken.spot, "a slot has no place, and a radius has to find the row")
        assertTrue(heldBy(frame).isEmpty())
        val row = rowsOf(frame).single()
        assertEquals(listOf(EntityKind.CHANGED, Cause.ENTITY_COMMAND, alice), listOf(row.kind, row.cause, row.actor))
        assertTrue(row.payloadBefore != null && row.payloadAfter != null)
        assertTrue(row.timestamp <= taken.timestamp, "the slots are read from the row on")

        commanded(frame) { frame.saved.holds = "minecraft:elytra" }
        val put = sunk.single()
        assertEquals(listOf(Cause.CMD_DATA_MERGE, Void, slot), listOf(put.cause, put.from, put.to))
        assertEquals(setOf(0), heldBy(frame).keys)
    }

    // One of several targets hears the answer ticks after it was read, and what ticked on in it by then is nobody's doing.
    @Test
    fun `an entity that only ticked on until the answer is not filed as changed`() {
        val frame = frame(null)
        commanded(frame) {
            frame.saved.air = 5
            tick++
        }
        assertTrue(rowsOf(frame).isEmpty())
        commanded(frame) { frame.saved.air = 9 }
        assertEquals(1, rowsOf(frame).size, "within the tick it is the command's")
        commanded(frame) {
            frame.saved.fixed = true
            tick++
        }
        assertEquals(2, rowsOf(frame).size)
    }

    // An elytra an end ship generated the frame with was never put there as far as the ledger knows.
    @Test
    fun `what the ledger never had in a slot is not taken out of it, and nothing changed is nothing filed`() {
        val frame = frame("minecraft:elytra")
        commanded(frame) {}
        assertTrue(sunk.isEmpty() && rowsOf(frame).isEmpty())
        commanded(frame) { frame.saved.holds = null }
        assertTrue(sunk.isEmpty(), "$sunk")
        assertEquals(1, rowsOf(frame).size)
    }

    // Added to, the whole stack is on the ledger from there on, and all of it is written off when it goes.
    @Test
    fun `what lay in a slot unfiled is filed as found when a command adds to it`() {
        val frame = frame("minecraft:elytra")
        commanded(frame) { frame.saved.count = 3 }
        assertEquals(mapOf(Cause.ITEM_SPAWN to 1, Cause.CMD_DATA_MERGE to 2), sunk.associate { it.cause to it.qty })
        // Only what was added is the author's to have undone.
        assertEquals(mapOf(Cause.ITEM_SPAWN to null, Cause.CMD_DATA_MERGE to alice), sunk.associate { it.cause to it.actor })
        commanded(frame) { frame.saved.holds = null }
        assertEquals(listOf(3), sunk.map { it.qty })
    }
}
