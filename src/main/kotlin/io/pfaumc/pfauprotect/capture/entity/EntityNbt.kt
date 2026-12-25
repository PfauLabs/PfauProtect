package io.pfaumc.pfauprotect.capture.entity

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.Tag
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What of an entity's NBT changes by itself from one tick to the next: where it is and how it moves, how
 * hurt or hungry or old it is, what it remembers, the server's own bookkeeping. A player's hand is not
 * behind any of it, so two snapshots differing only here are the same entity, and a rollback putting an
 * entity back keeps these as they are now. What it carries is the item plane's and stays significant.
 */
internal val VOLATILE = setOf(
    "Pos", "Motion", "Rotation", "FallDistance", "fall_distance", "Fire", "fire", "Air", "OnGround",
    "PortalCooldown", "Health", "HurtTime", "HurtByTimestamp", "DeathTime", "AbsorptionAmount", "Brain",
    "InLove", "LoveCause", "Age", "ForcedAge", "TicksFrozen", "active_effects", "attributes", "Leash", "leash",
    "Offers", "Xp", "LastRestock", "RestocksToday", "LastGossipDecay", "Gossips", "FoodLevel", "EatingHaystack",
    "Paper.Origin", "Paper.OriginWorld", "Paper.SpawnReason", "Spigot.ticksLived", "Bukkit.updateLevel",
    "Bukkit.Aware", "WorldUUIDLeast", "WorldUUIDMost",
    // What a mob counts down to by itself: an egg, a scute, the end of a trader's stay, a pollinated crop.
    "EggLayTime", "scute_time", "DespawnDelay", "TicksSincePollination", "CropsGrownSincePollination", "CannotEnterHiveTicks",
    "TimeInOverworld", "DuplicationCooldown", "DarkTicksRemaining", "InWaterTime", "DrownedConversionTime",
    "StrayConversionTime", "MoreCarrotTicks", "Moistness", "LastPoseTick", "life_ticks", "next_weather_age", "AttackTick",
    "StunTick", "RoarTick", "SpellTicks", "SkeletonTrapTime", "anger_end_time",
    // A pet sat down or stood up: only its owner can, so it is never anybody else's doing.
    "Sitting",
    // Getting in or out is where it is, and a player's ride is written as one led away.
    VEHICLE, RIDERS,
)

private const val EQUIPMENT = "equipment"

/** [old] with what [heir] wears, where it wears nothing itself: the game hands it all on before a mob turns. */
internal fun wearing(old: ByteArray, heir: ByteArray): ByteArray {
    val tag = nbtOf(old)
    val worn = nbtOf(heir).get(EQUIPMENT)?.takeIf { tag.getCompoundOrEmpty(EQUIPMENT).isEmpty } ?: return old
    return bytesOf(tag.apply { put(EQUIPMENT, worn) })
}

internal fun nbtOf(bytes: ByteArray): CompoundTag = NbtIo.read(DataInputStream(ByteArrayInputStream(bytes)))

internal fun bytesOf(tag: CompoundTag): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { NbtIo.write(tag, it) }
    return bytes.toByteArray()
}

internal fun significant(tag: CompoundTag): CompoundTag = tag.copy().also { copy ->
    for (key in VOLATILE) copy.remove(key)
    // The plugin's own mark is no hand of a player's, and neither is what other plugins keep on the entity:
    // CoreProtect marks one on every click. The slots this plugin booked go with what it carries.
    (copy.get("BukkitValues") as? CompoundTag)?.let { values ->
        for (key in values.keySet().toList()) if (key == TOUCHED.toString() || !key.startsWith(OWN_KEYS)) values.remove(key)
        if (values.isEmpty) copy.remove("BukkitValues")
    }
}

internal const val OWN_KEYS = "pfauprotect:"

/**
 * The entity as it was, but with the marks other plugins keep on it as they are now: their bookkeeping is
 * not the player's to undo, and taking it back would only lead them astray.
 */
internal fun keepingOthersMarks(before: CompoundTag, now: CompoundTag): CompoundTag {
    val ours = (before.get("BukkitValues") as? CompoundTag)?.copy() ?: CompoundTag()
    for (key in ours.keySet().toList()) if (!key.startsWith(OWN_KEYS)) ours.remove(key)
    (now.get("BukkitValues") as? CompoundTag)?.let { theirs ->
        for (key in theirs.keySet()) if (!key.startsWith(OWN_KEYS)) theirs.get(key)?.let { ours.put(key, it.copy()) }
    }
    return before.copy().also { if (ours.isEmpty) it.remove("BukkitValues") else it.put("BukkitValues", ours) }
}

internal fun changedBetween(before: ByteArray, after: ByteArray): Boolean = changedBetween(nbtOf(before), nbtOf(after))

internal fun changedBetween(was: CompoundTag, now: CompoundTag): Boolean =
    significant(was) != significant(now) || likedOf(was) != likedOf(now)

// Whom an allay brings what it collects to: whoever last handed it an item. The one memory in a brain that a
// hand sets, and an allay given an item flies off after its thief.
internal const val LIKED = "minecraft:liked_player"

internal fun likedOf(tag: CompoundTag): Tag? = tag.getCompoundOrEmpty("Brain").getCompoundOrEmpty("memories").get(LIKED)
