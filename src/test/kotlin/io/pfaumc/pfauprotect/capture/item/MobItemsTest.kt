package io.pfaumc.pfauprotect.capture.item
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.Spawns
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.testCodec
import io.pfaumc.pfauprotect.world
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.core.BlockPos
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.level.storage.loot.BuiltInLootTables
import org.bukkit.Location
import org.bukkit.craftbukkit.inventory.CraftInventory
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry
import org.bukkit.entity.Horse
import org.bukkit.entity.Nautilus
import org.bukkit.entity.Villager
import org.bukkit.entity.minecart.StorageMinecart
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.EntitySpawnEvent
import org.bukkit.inventory.EntityEquipment
import org.bukkit.inventory.HorseInventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import org.bukkit.inventory.EquipmentSlot as BukkitEquipmentSlot
import org.bukkit.inventory.ItemStack as BukkitItemStack

@ExtendWith(Vanilla::class)
class MobItemsTest {
    // A golem dies holding three copper ingots and its loot is one more: the one falls first and is the
    // loot, the three after it are the hand.
    @Test
    fun `a mob's own loot of the form it holds is not taken for what it held`() {
        assertEquals(false, heldDrop(need = 1, holding = 3, later = listOf(3)))
        assertEquals(true, heldDrop(need = 3, holding = 3, later = emptyList()))
        assertEquals(true, heldDrop(need = 1, holding = null, later = listOf(3)))
        assertEquals(true, heldDrop(need = 1, holding = 3, later = listOf(2)))
    }

    // Wolf armour one point from breaking breaks under a hit of one; a fresh piece does not under one
    // of three, and what has no durability never wears through.
    @Test
    fun `gear breaks on the wear that takes its last point`() {
        fun mirror(stack: ItemStack) = CraftItemStack.asBukkitMirror(stack)
        val armor = ItemStack(Items.WOLF_ARMOR)
        assertEquals(false, wornThrough(mirror(armor), 3))
        armor.damageValue = armor.maxDamage - 1
        assertEquals(true, wornThrough(mirror(armor), 1))
        assertEquals(false, wornThrough(mirror(ItemStack(Items.SADDLE)), 100))
    }

    @Test
    fun `a horse window names its slots the way its equipment does`() {
        assertEquals(EquipmentSlot.SADDLE.ordinal, horseSlot(0))
        assertEquals(EquipmentSlot.BODY.ordinal, horseSlot(1))
        assertEquals(17, horseSlot(2))
    }

    // Its window is the saddle and the armour it wears: a pocket besides would book each of them twice.
    @Test
    fun `a nautilus has a window and no pocket`() {
        val nautilus = stub(Nautilus::class.java)
        assertEquals(true to false, hasMountWindow(nautilus) to carriesInventory(nautilus))
        assertEquals(false to true, stub(Villager::class.java).let { hasMountWindow(it) to carriesInventory(it) })
    }

    // The window of a mount and its equipment are the same two slots.
    @Test
    fun `a horse summoned with a saddle wears one`() {
        val spawns = Spawns()
        val codec = testCodec()
        val saddle = CraftItemStack.asBukkitCopy(ItemStack(Items.SADDLE))
        val id = UUID.randomUUID()
        val gear = stub(
            EntityEquipment::class.java,
            mapOf("getItem" to { args: Array<out Any?> -> if (args[0] == BukkitEquipmentSlot.SADDLE) saddle else BukkitItemStack.empty() }),
        )
        lateinit var horse: Horse
        val window = stub(
            HorseInventory::class.java,
            mapOf(
                "getSize" to 2,
                "getItem" to { args: Array<out Any?> -> if (args[0] == 0) saddle else null },
                "getHolder" to { _: Array<out Any?> -> horse },
            ),
        )
        horse = stub(
            Horse::class.java,
            mapOf(
                "getUniqueId" to id,
                "getEntitySpawnReason" to CreatureSpawnEvent.SpawnReason.COMMAND,
                "getEquipment" to gear,
                "canUseEquipmentSlot" to true,
                "getInventory" to window,
                "getPersistentDataContainer" to CraftPersistentDataContainer(CraftPersistentDataTypeRegistry()),
            ),
        )
        val inventories = MobInventories(codec, spawns.coalescer, NoPlacedForms, {}) { _, _ -> }
        MobItemListener(codec, spawns.coalescer, spawns.origins, inventories) { _, _ -> }.onSummoned(EntitySpawnEvent(horse))
        val row = spawns.rows().single()
        assertEquals(listOf(EntitySlot(id, EquipmentSlot.SADDLE.ordinal), 1, Cause.CMD_SUMMON_ITEMS), listOf(row.to, row.qty, row.cause))
    }

    // The cart's own item and the seventeenth slot of its chest go by one number.
    @Test
    fun `a chest cart summoned with cargo has all of it on record`() {
        val spawns = Spawns()
        val codec = testCodec()
        val id = UUID.randomUUID()
        lateinit var cart: StorageMinecart
        var table: Any? = null
        val gems = ItemStack(Items.DIAMOND, 3)
        val hold = stub(
            ContainerEntity::class.java,
            mapOf(
                "getContainerSize" to 27,
                "getItem" to { args: Array<out Any?> -> if (args[0] == 16) gems else ItemStack.EMPTY },
                "getOwner" to { _: Array<out Any?> -> cart },
                "getContainerLootTable" to { _: Array<out Any?> -> table },
            ),
        )
        cart = stub(
            StorageMinecart::class.java,
            mapOf(
                "getUniqueId" to id,
                "getEntitySpawnReason" to CreatureSpawnEvent.SpawnReason.COMMAND,
                "getPickItemStack" to CraftItemStack.asBukkitCopy(ItemStack(Items.CHEST_MINECART)),
                "getLocation" to { _: Array<out Any?> -> Location(worldStub(world), 3.5, 64.0, 3.5) },
                "getInventory" to CraftInventory(hold),
                "getPersistentDataContainer" to CraftPersistentDataContainer(CraftPersistentDataTypeRegistry()),
            ),
        )
        val inventories = MobInventories(codec, spawns.coalescer, NoPlacedForms, {}) { _, _ -> }
        val listener = MobItemListener(codec, spawns.coalescer, spawns.origins, inventories) { _, _ -> }
        val box = BoundingBox(BlockPos(3, 64, 3))
        val command = CommandBirths.Area(world, box, Cause.CMD_SUMMON_ITEMS, alice, MobItemsTest::class.java.name)
        CommandBirths.await(command)
        try {
            listener.onSummoned(EntitySpawnEvent(cart))
        } finally {
            CommandBirths.written(command)
        }
        // The cart itself is on no record: these rows alone say who called it and where.
        assertEquals(setOf(alice to WorldBlock(world, 3, 64, 3)), spawns.rows().mapTo(HashSet()) { it.actor to it.spot })
        val (own, diamond) = listOf(ItemStack(Items.CHEST_MINECART), gems).map { codec.encode(it).form.toList() }
        val rows = spawns.rows().map { Triple(it.to, it.qty, it.form.toList()) }.sortedBy { it.second }
        assertEquals(listOf(Triple(EntitySlot(id, 16), 1, own), Triple(EntitySlot(id, 16), 3, diamond)), rows)

        // With its loot still to be rolled only the cart itself is there.
        table = BuiltInLootTables.SIMPLE_DUNGEON
        val before = spawns.rows().size
        listener.onSummoned(EntitySpawnEvent(cart))
        assertEquals(listOf(1), spawns.rows().drop(before).map { it.qty })
    }

    // A boat is removed before it drops: its drop still finds the slot, once, and the rest is left to
    // be written off.
    @Test
    fun `a removed entity's drop takes its slot out of what it held when it went`() {
        val gone = mutableMapOf(16 to "oak_boat".toByteArray(), 0 to "chest".toByteArray())
        assertEquals(16, claimHeld(emptyMap(), gone, "oak_boat".toByteArray()))
        assertNull(claimHeld(emptyMap(), gone, "oak_boat".toByteArray()))
        assertEquals(listOf(0), gone.keys.toList())
        assertNull(claimHeld(emptyMap(), null, "oak_boat".toByteArray()))

        val boat = mutableMapOf(16 to "oak_boat".toByteArray())
        assertEquals(2, claimHeld(mapOf(2 to "oak_boat".toByteArray()), boat, "oak_boat".toByteArray()))
        assertEquals(listOf(16), boat.keys.toList())
    }
}
