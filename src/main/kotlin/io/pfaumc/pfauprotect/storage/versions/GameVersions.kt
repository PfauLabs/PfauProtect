package io.pfaumc.pfauprotect.storage.versions

import com.mojang.datafixers.DSL
import com.mojang.serialization.Dynamic
import net.minecraft.commands.arguments.blocks.BlockStateParser
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.util.datafix.DataFixers
import net.minecraft.util.datafix.fixes.References
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.logging.Level
import java.util.logging.Logger

private val LOGGER: Logger = Logger.getLogger("PfauProtect")

/**
 * The data version (26.4.1) a ledger without marks is taken to be written on. Releases from before the marks ran on 26.3 and
 * 26.4.1, and between those two the game only filled in default sounds of food and armour.
 */
internal const val UNMARKED_VERSION = 5141

/** From which numbers on the ledger was written on a game of this data [version]. */
internal data class WrittenOn(
    val version: Int,
    val forms: Long = 0,
    val payloads: Long = 0,
    val states: Long = 0,
    val entities: Long = 0,
)

/** Which game version wrote what the ledger keeps, told by its number: numbers only grow. [marks] are oldest first. */
internal class GameVersions(val marks: List<WrittenOn>) {
    /** The version number [id] was written on, null when this game reads it as it is. */
    fun older(id: Long, start: (WrittenOn) -> Long): Int? =
        marks.lastOrNull { start(it) <= id }?.version?.takeIf { it < marks.last().version }

    fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
        val out = DataOutputStream(bytes)
        for (mark in marks) {
            out.writeInt(mark.version)
            for (start in listOf(mark.forms, mark.payloads, mark.states, mark.entities)) out.writeLong(start)
        }
    }.toByteArray()

    companion object {
        fun decode(bytes: ByteArray): List<WrittenOn> = DataInputStream(ByteArrayInputStream(bytes)).run {
            buildList { while (available() > 0) add(WrittenOn(readInt(), readLong(), readLong(), readLong(), readLong())) }
        }
    }
}

/** What an older game wrote, brought to data version [to] by the game's own fixers, as it does with its worlds. */
internal class GameFixes(private val to: Int) {
    fun itemStack(tag: CompoundTag, from: Int): CompoundTag = fixed(References.ITEM_STACK, tag, from)

    /** A block entity or an entity as NBT. What is neither stays as it is: a page turned, a sign's text, a pressed button. */
    fun payload(bytes: ByteArray, from: Int): ByteArray {
        val tag = if (bytes.firstOrNull() == Tag.TAG_COMPOUND) runCatching { read(bytes) }.getOrNull() else null
        if (tag == null || tag.getString("id").isEmpty) return bytes
        val fixed = fixed(if (tag.contains("UUID")) References.ENTITY else References.BLOCK_ENTITY, tag, from)
        return if (fixed == tag) bytes else write(fixed)
    }

    /** A state as `blockData.asString` writes it. One this game has no block for keeps its old name. */
    fun blockState(text: String, from: Int): String {
        val (name, properties) = if (from < STATE_KEYS_LOWERCASE) "Name" to "Properties" else "id" to "properties"
        val was = CompoundTag()
        for (pair in text.substringAfter('[', "").removeSuffix("]").split(',').filter { it.isNotEmpty() }) {
            was.putString(pair.substringBefore('='), pair.substringAfter('='))
        }
        val block = text.substringBefore('[')
        val tag = CompoundTag().apply {
            putString(name, block)
            if (!was.isEmpty) put(properties, was)
        }
        val fixed = fixed(References.BLOCK_STATE, tag, from)
        val now = fixed.getString("id").or { fixed.getString("Name") }.orElse(block)
        val kept = fixed.getCompound("properties").or { fixed.getCompound("Properties") }.orElseGet(::CompoundTag)
        return if (now == block && kept == was) text else known(now, kept) ?: text
    }

    private fun known(block: String, properties: CompoundTag): String? {
        val written = block + properties.keySet().joinToString(",", "[", "]") { "$it=${properties.getStringOr(it, "")}" }
        return runCatching { BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, written, false).blockState() }
            .map(BlockStateParser::serialize).getOrNull()
    }

    fun entityType(name: String, from: Int): String =
        fixed<Tag>(References.ENTITY_NAME, StringTag.valueOf(name), from).asString().orElse(name)

    // One value a fixer fails on is left as it was and costs the rest nothing.
    private inline fun <reified T : Tag> fixed(type: DSL.TypeReference, tag: T, from: Int): T = runCatching {
        DataFixers.getDataFixer().update(type, Dynamic<Tag>(NbtOps.INSTANCE, tag), from, to).value as T
    }.onFailure {
        LOGGER.log(Level.WARNING, "stored game data of data version $from could not be brought to $to", it)
    }.getOrDefault(tag)

    private fun read(bytes: ByteArray) = NbtIo.read(DataInputStream(ByteArrayInputStream(bytes)))

    private fun write(tag: CompoundTag) = ByteArrayOutputStream().also { NbtIo.write(tag, DataOutputStream(it)) }.toByteArray()
}

// The data version that renamed `Name` and `Properties` of a stored block state to `id` and `properties`.
private const val STATE_KEYS_LOWERCASE = 5006
