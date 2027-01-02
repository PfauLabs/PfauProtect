package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.HolderType
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import java.util.UUID

// A varint carries seven bits of the number in each byte, and the eighth says another byte follows.
private const val VARINT_BITS = 7
private const val VARINT_MASK = 0x7F
private const val VARINT_MORE = 0x80

// Ten bytes of seven bits are the most a varlong takes.
private const val VARLONG_SHIFT_END = 10 * VARINT_BITS
private const val UINT_MASK = 0xFFFF_FFFFL

internal const val BYTE_MASK = 0xFF
internal const val UUID_SIZE = 2 * Long.SIZE_BYTES

// A plain array rather than a ByteArrayOutputStream: every method of that class is synchronized, and
// a form is written a byte at a time, once per slot, on every inventory pass.
class ByteWriter(initialCapacity: Int = 32) {
    private var buf = ByteArray(maxOf(initialCapacity, 1))
    private var len = 0

    fun byte(v: Int): ByteWriter {
        room(1)
        buf[len++] = v.toByte()
        return this
    }

    fun bytes(v: ByteArray): ByteWriter {
        room(v.size)
        v.copyInto(buf, len)
        len += v.size
        return this
    }

    private fun room(more: Int) {
        if (len + more > buf.size) buf = buf.copyOf(maxOf(len + more, buf.size * 2))
    }

    // Widened unsigned, so a negative still takes five bytes, as it always has on disk.
    fun varInt(v: Int): ByteWriter = varLong(v.toLong() and UINT_MASK)

    fun varLong(v: Long): ByteWriter {
        var rest = v
        while (true) {
            val chunk = (rest and VARINT_MASK.toLong()).toInt()
            rest = rest ushr VARINT_BITS
            if (rest == 0L) return byte(chunk)
            byte(chunk or VARINT_MORE)
        }
    }

    fun zigZagInt(v: Int): ByteWriter = varInt((v shl 1) xor (v shr (Int.SIZE_BITS - 1)))

    fun shortBE(v: Int): ByteWriter = byte((v ushr Byte.SIZE_BITS) and BYTE_MASK).byte(v and BYTE_MASK)

    fun intBE(v: Int): ByteWriter = shortBE(v ushr Short.SIZE_BITS).shortBE(v)

    fun longBE(v: Long): ByteWriter {
        for (shift in Long.SIZE_BITS - Byte.SIZE_BITS downTo 0 step Byte.SIZE_BITS) byte((v ushr shift).toInt() and BYTE_MASK)
        return this
    }

    fun uuid(v: UUID): ByteWriter = longBE(v.mostSignificantBits).longBE(v.leastSignificantBits)

    fun toByteArray(): ByteArray = buf.copyOf(len)
}

// The caller names what to swallow, and Kotlin cannot catch a reified type parameter: catch wide, throw the rest on.
@Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
internal inline fun <reified E : Exception, T> nullOn(read: () -> T): T? = try {
    read()
} catch (failure: Exception) {
    if (failure is E) null else throw failure
}

class ByteReader(private val buf: ByteArray) {
    private var pos = 0

    val remaining: Int get() = buf.size - pos

    fun byte(): Int {
        require(pos < buf.size) { "read past end of buffer at position $pos" }
        return buf[pos++].toInt() and BYTE_MASK
    }

    fun bytes(n: Int): ByteArray {
        require(n in 0..remaining) { "cannot read $n bytes at position $pos, $remaining remaining" }
        val result = buf.copyOfRange(pos, pos + n)
        pos += n
        return result
    }

    fun varInt(): Int = varLong().also { require(it ushr Int.SIZE_BITS == 0L) { "varint wider than 32 bits at position $pos" } }.toInt()

    fun varLong(): Long {
        var result = 0L
        var shift = 0
        while (shift < VARLONG_SHIFT_END) {
            val b = byte()
            result = result or ((b and VARINT_MASK).toLong() shl shift)
            if (b < VARINT_MORE) return result
            shift += VARINT_BITS
        }
        throw IllegalArgumentException("varlong longer than 10 bytes at position $pos")
    }

    fun zigZagInt(): Int {
        val v = varInt()
        return (v ushr 1) xor -(v and 1)
    }

    fun shortBE(): Int = (byte() shl Byte.SIZE_BITS) or byte()

    fun intBE(): Int = (shortBE() shl Short.SIZE_BITS) or shortBE()

    fun longBE(): Long {
        var result = 0L
        repeat(Long.SIZE_BYTES) { result = (result shl Byte.SIZE_BITS) or byte().toLong() }
        return result
    }

    fun uuid(): UUID = UUID(longBE(), longBE())

    // Out of the buffer itself: every row decoded has one, and a copy of its bytes cost a quarter of reading its key.
    fun position(): IntArray = Zcode.decode(buf, pos).also { pos += Zcode.SIZE }
}

object Zcode {
    const val SIZE = 9
    const val CHUNK_PREFIX_SIZE = 6

    private const val CHUNK_BIAS = 0x800000
    private const val MIN_CHUNK = -CHUNK_BIAS
    private const val MAX_CHUNK = CHUNK_BIAS - 1
    private const val Y_BIAS = 32768
    const val MIN_Y = -Y_BIAS
    const val MAX_Y = Y_BIAS - 1

    // After the chunk comes one byte of x and z inside it, then two of y.
    private const val CHUNK_BITS = 4
    private const val LOCAL_MASK = (1 shl CHUNK_BITS) - 1
    private const val LOCAL_AT = CHUNK_PREFIX_SIZE
    private const val Y_AT = LOCAL_AT + 1

    // A chunk's code is written highest byte first.
    private const val CHUNK_TOP_SHIFT = (CHUNK_PREFIX_SIZE - 1) * Byte.SIZE_BITS

    // The 48-bit Morton code of a chunk: its z on the even bits, its x on the odd ones.
    private const val EVEN_BITS = 0x5555_5555_5555L
    private const val ODD_BITS = 0xAAAA_AAAA_AAAAL

    fun encode(x: Int, y: Int, z: Int): ByteArray {
        require(y in MIN_Y..MAX_Y) { "y $y outside $MIN_Y..$MAX_Y" }
        val out = ByteArray(SIZE)
        writeChunk(out, x shr CHUNK_BITS, z shr CHUNK_BITS)
        out[LOCAL_AT] = (((x and LOCAL_MASK) shl CHUNK_BITS) or (z and LOCAL_MASK)).toByte()
        val biasedY = y + Y_BIAS
        out[Y_AT] = (biasedY ushr Byte.SIZE_BITS).toByte()
        out[Y_AT + 1] = biasedY.toByte()
        return out
    }

    fun chunkPrefix(chunkX: Int, chunkZ: Int): ByteArray {
        val out = ByteArray(CHUNK_PREFIX_SIZE)
        writeChunk(out, chunkX, chunkZ)
        return out
    }

    fun decode(buf: ByteArray, off: Int = 0): IntArray {
        require(off >= 0 && off + SIZE <= buf.size) { "position needs $SIZE bytes at $off, buffer holds ${buf.size}" }
        var morton = 0L
        for (i in 0 until CHUNK_PREFIX_SIZE) morton = (morton shl Byte.SIZE_BITS) or (buf[off + i].toLong() and BYTE_MASK.toLong())
        val chunkX = java.lang.Long.compress(morton, ODD_BITS).toInt()
        val chunkZ = java.lang.Long.compress(morton, EVEN_BITS).toInt()
        val local = buf[off + LOCAL_AT].toInt() and BYTE_MASK
        val biasedY = ((buf[off + Y_AT].toInt() and BYTE_MASK) shl Byte.SIZE_BITS) or (buf[off + Y_AT + 1].toInt() and BYTE_MASK)
        return intArrayOf(
            ((chunkX - CHUNK_BIAS) shl CHUNK_BITS) or (local ushr CHUNK_BITS),
            biasedY - Y_BIAS,
            ((chunkZ - CHUNK_BIAS) shl CHUNK_BITS) or (local and LOCAL_MASK),
        )
    }

    private fun writeChunk(out: ByteArray, chunkX: Int, chunkZ: Int) {
        require(chunkX in MIN_CHUNK..MAX_CHUNK) { "chunk x $chunkX outside $MIN_CHUNK..$MAX_CHUNK" }
        require(chunkZ in MIN_CHUNK..MAX_CHUNK) { "chunk z $chunkZ outside $MIN_CHUNK..$MAX_CHUNK" }
        val morton = java.lang.Long.expand((chunkX + CHUNK_BIAS).toLong(), ODD_BITS) or
            java.lang.Long.expand((chunkZ + CHUNK_BIAS).toLong(), EVEN_BITS)
        for (i in 0 until CHUNK_PREFIX_SIZE) out[i] = (morton ushr (CHUNK_TOP_SHIFT - Byte.SIZE_BITS * i)).toByte()
    }
}

fun interface IdResolver {
    fun id(ns: RegistryNamespace, uuid: UUID): Int
}

fun interface IdLookup {
    fun uuid(ns: RegistryNamespace, id: Int): UUID?

    /** The number an item form goes by: two of an older game can be one item on this one. */
    fun form(id: Long): Long = id
}

object EntryCodec {
    const val VERSION = 0

    // Version 1 is version 0 with a spot (world number, position) between the actor and the damage. A
    // row without a spot is still written as version 0, so old and new builds read the same bytes.
    const val SPOT_VERSION = 1

    // Fixed width rather than a varint: the registry caps a world number below 0xFFFF anyway, and a
    // varint would make the length of everything after it depend on how many worlds the server has.
    const val WORLD_NO_SIZE = 2

    // Every key that addresses a position opens with the holder type, a fixed-width world number and
    // the chunk part of the position, so a chunk is a fixed-length prefix and the store can size a
    // prefix extractor for it.
    const val CHUNK_PREFIX_SIZE = 1 + WORLD_NO_SIZE + Zcode.CHUNK_PREFIX_SIZE

    // The identity of a position ends here and the time follows it, so the rows of one position are a
    // single contiguous run of any walk that crosses them.
    const val POSITION_PREFIX_SIZE = 1 + WORLD_NO_SIZE + Zcode.SIZE

    // Postings of one transaction are numbered from zero in the order they are written, which is what
    // keeps two postings on one holder — a stack moved between two slots, both sides of a mutation —
    // in rows of their own.
    const val MAX_ORDINAL = 0xFF

    internal const val VERSION_MASK = 0x07

    // The header byte: the kind in the two top bits, then the low bit of the confidence; flags and version below.
    private const val KIND_SHIFT = 6
    private const val KIND_MASK = 0x03
    private const val CONFIDENCE_SHIFT = 5

    // The upper reserved bit flags an actor.
    private const val ACTOR_FLAG = 0x10

    // The lower reserved bit is the high bit of the confidence, whose low bit sits at 0x20: every row
    // written before a third confidence existed has it clear and reads as it always did.
    private const val CONFIDENCE_HIGH = 0x08

    fun header(kind: Kind, confidence: Confidence, actor: Boolean = false, spot: Boolean = false): Int =
        (kind.id shl KIND_SHIFT) or ((confidence.id and 1) shl CONFIDENCE_SHIFT) or (if (actor) ACTOR_FLAG else 0) or
            (if (confidence.id and 2 != 0) CONFIDENCE_HIGH else 0) or (if (spot) SPOT_VERSION else VERSION)

    fun key(holder: Holder, timestamp: Long, txId: Long, ordinal: Int, ids: IdResolver): ByteArray {
        require(ordinal in 0..MAX_ORDINAL) { "posting ordinal $ordinal does not fit in a byte" }
        val w = ByteWriter(40)
        HolderCodec.writeKeyIdentity(w, holder, ids)
        return w.longBE(timestamp).longBE(txId).byte(ordinal).toByteArray()
    }

    fun holderPrefix(holder: Holder, ids: IdResolver): ByteArray {
        val w = ByteWriter(24)
        HolderCodec.writeKeyIdentity(w, holder, ids)
        return w.toByteArray()
    }

    // The trailing damage varint carries no presence flag, so it is only decodable while nothing can
    // follow it. Adding another field after it would need a new record version with a presence flag
    // in the reserved header bits.
    fun value(entry: LedgerEntry, ids: IdResolver): ByteArray {
        val w = ByteWriter(32)
        w.byte(header(entry.kind, entry.confidence, entry.actor != null, entry.spot != null))
        w.byte(entry.cause.id)
        w.varInt(entry.holder.slot)
        HolderCodec.writeHolder(w, entry.counterparty, ids, withSlot = true)
        w.varLong(entry.itemFormId)
        w.zigZagInt(entry.qty)
        if (entry.actor != null) w.varInt(playerNo(entry.actor, ids))
        if (entry.spot != null) w.writePosition(entry.spot.world, entry.spot.x, entry.spot.y, entry.spot.z, ids)
        if (entry.damage != null) w.varInt(entry.damage)
        return w.toByteArray()
    }

    // Null for anything this build cannot read, a torn or truncated row as much as another layout
    // version. A scan walks rows it did not choose, and one bad row taken as a throw ends the whole
    // pass instead of being counted and stepped over.
    fun decodeOrNull(key: ByteArray, value: ByteArray, names: IdLookup): LedgerEntry? =
        nullOn<Exception, _> { decodeEntry(key, value, names) }

    private fun decodeEntry(key: ByteArray, value: ByteArray, names: IdLookup): LedgerEntry? {
        val v = ByteReader(value)
        val header = v.byte()
        val version = header and VERSION_MASK
        if (version != VERSION && version != SPOT_VERSION) return null
        val kindId = (header ushr KIND_SHIFT) and KIND_MASK
        val kind = Kind.byId(kindId) ?: throw IllegalArgumentException("unknown entry kind $kindId")
        val confidenceId = ((header ushr CONFIDENCE_SHIFT) and 0x01) or (if (header and CONFIDENCE_HIGH != 0) 2 else 0)
        val confidence = Confidence.byId(confidenceId)
            ?: throw IllegalArgumentException("unknown confidence $confidenceId")
        val causeId = v.byte()
        val cause = Cause.byId(causeId) ?: Cause.UNKNOWN
        val slot = v.varInt()
        val counterparty = HolderCodec.readHolder(v, names, null)
        val itemFormId = names.form(v.varLong())
        val qty = v.zigZagInt()
        val actor = if (header and ACTOR_FLAG != 0) names.uuid(RegistryNamespace.PLAYER, v.varInt()) else null
        val spot = if (version == SPOT_VERSION) readPosition(v, names) else null
        val damage = if (v.remaining > 0) v.varInt() else null

        val k = ByteReader(key)
        val holder = HolderCodec.readKeyIdentity(k, slot, names)
        return LedgerEntry(
            holder = holder,
            timestamp = k.longBE(),
            txId = k.longBE(),
            ordinal = k.byte(),
            kind = kind,
            cause = cause,
            confidence = confidence,
            counterparty = counterparty,
            itemFormId = itemFormId,
            qty = qty,
            damage = damage,
            actor = actor,
            spot = spot,
        )
    }
}

/**
 * The keys of postings where another row cites them, without what that row already says. Up to schema 9 both kinds of
 * citation held the keys whole; those rows are never rewritten, so both are still read.
 */
internal object PostingKeys {
    // A row of whole keys opens with how many there are, and with none of them it is this one byte alone.
    private const val SHORT = 0

    // A holder's type and, at the longest, a UUID. A whole key has the tail behind at least a type and a player's number.
    private const val LONGEST_IDENTITY = 1 + UUID_SIZE

    /**
     * A transaction's postings: the earliest time of them, then for each its holder and how long after that it was.
     * The transaction is the row's own key, and the ordinals are the places in the list.
     */
    fun pack(keys: List<ByteArray>): ByteArray {
        val earliest = keys.minOfOrNull(::timeOf) ?: 0L
        val w = ByteWriter(keys.sumOf { it.size } + Long.SIZE_BYTES + 2)
        w.byte(SHORT).varInt(keys.size).longBE(earliest)
        for (key in keys) {
            val identity = identityOf(key)
            w.varInt(identity.size).bytes(identity).varLong(timeOf(key) - earliest)
        }
        return w.toByteArray()
    }

    /** The whole keys of the postings of [txId]; null when there are more than [atMost]. */
    fun unpack(txId: Long, packed: ByteArray, atMost: Int = Int.MAX_VALUE): List<ByteArray>? {
        val r = ByteReader(packed)
        val short = packed.size > 1 && packed[0].toInt() == SHORT
        if (short) r.byte()
        val count = r.varInt()
        return when {
            count > atMost -> null
            short -> lengthened(r, count, txId)
            else -> List(count) { r.bytes(r.varInt()) }
        }
    }

    private fun lengthened(r: ByteReader, count: Int, txId: Long): List<ByteArray> {
        val earliest = r.longBE()
        return List(count) { ordinal ->
            val identity = r.bytes(r.varInt())
            ByteWriter(identity.size + ROW_TAIL_SIZE)
                .bytes(identity).longBE(earliest + r.varLong()).longBE(txId).byte(ordinal).toByteArray()
        }
    }

    /** What stands before the tail of [key]. */
    fun identityOf(key: ByteArray): ByteArray = key.copyOf(key.size - ROW_TAIL_SIZE)

    /** The whole key out of [cited], the value of an index entry whose own key has the same [tail]. */
    fun whole(cited: ByteArray, tail: ByteArray): ByteArray = if (cited.size > LONGEST_IDENTITY) cited else cited + tail

    private fun timeOf(key: ByteArray): Long = ByteReader(key.copyOfRange(key.size - ROW_TAIL_SIZE, key.size)).longBE()
}

// A holder as bytes. The key and the value write the same holder in the same layout; they differ only in the slot,
// which the key leaves out because it lives in the value of the row it belongs to.
private object HolderCodec {
    fun writeHolder(w: ByteWriter, holder: Holder, ids: IdResolver, withSlot: Boolean) {
        w.byte(holder.typeId)
        when (holder) {
            is PlayerHolder -> w.varInt(playerNo(holder.uuid, ids))
            is MenuSlot -> w.varInt(holder.menuType)
            is Container -> w.writePosition(holder.world, holder.x, holder.y, holder.z, ids)
            is WorldBlock -> w.writePosition(holder.world, holder.x, holder.y, holder.z, ids)
            is EntitySlot -> w.uuid(holder.uuid)
            is ItemEntityRef -> w.uuid(holder.uuid)
            is Nested -> w.uuid(holder.ownerId)
            Void -> Unit
        }
        if (withSlot && holder.carriesSlot) w.varInt(holder.slot)
    }

    fun writeKeyIdentity(w: ByteWriter, holder: Holder, ids: IdResolver) {
        require(holder.addressable) { "holder type ${holder.typeId} produces no ledger rows of its own" }
        writeHolder(w, holder, ids, withSlot = false)
    }

    // `keySlot` is the slot read out of the value for a key, and null for a counterparty, which
    // carries its own slot after the identity bytes.
    fun readHolder(r: ByteReader, names: IdLookup, keySlot: Int?): Holder {
        val typeId = r.byte()
        fun slot() = keySlot ?: r.varInt()
        return when (typeId) {
            HolderType.MENU_SLOT -> MenuSlot(r.varInt(), slot())
            HolderType.CONTAINER -> readPosition(r, names).let { Container(it.world, it.x, it.y, it.z, slot()) }

            HolderType.ENTITY_SLOT -> EntitySlot(r.uuid(), slot())
            HolderType.ITEM_ENTITY -> ItemEntityRef(r.uuid())
            HolderType.NESTED -> Nested(r.uuid(), slot())
            HolderType.VOID -> Void
            HolderType.WORLD_BLOCK -> readPosition(r, names)

            else -> readPlayerHolder(typeId, r, names, keySlot)
        }
    }

    // The holders that lead with a player's number; a type that is not one of them is no holder at all.
    private fun readPlayerHolder(typeId: Int, r: ByteReader, names: IdLookup, keySlot: Int?): Holder {
        fun slot() = keySlot ?: r.varInt()
        return when (typeId) {
            HolderType.PLAYER_INV -> PlayerInv(playerUuid(r, names), slot())
            HolderType.PLAYER_EQUIP -> PlayerEquip(playerUuid(r, names), slot())
            HolderType.PLAYER_CURSOR -> PlayerCursor(playerUuid(r, names))
            HolderType.PLAYER_ENDER -> PlayerEnder(playerUuid(r, names), slot())
            HolderType.CREATIVE_STASH -> CreativeStash(playerUuid(r, names), slot())
            else -> throw IllegalArgumentException("unknown holder type $typeId")
        }
    }

    fun readKeyIdentity(k: ByteReader, slot: Int, names: IdLookup): Holder = readHolder(k, names, slot).also {
        require(it.addressable) { "holder type ${it.typeId} produces no ledger rows of its own" }
    }
}

/** The holder with its slot, as a posting names its other end. */
internal fun ByteWriter.holder(holder: Holder, ids: IdResolver): ByteWriter =
    also { HolderCodec.writeHolder(it, holder, ids, withSlot = true) }

internal fun ByteReader.holder(names: IdLookup): Holder = HolderCodec.readHolder(this, names, null)

private fun ByteWriter.writePosition(world: UUID, x: Int, y: Int, z: Int, ids: IdResolver) {
    shortBE(ids.id(RegistryNamespace.WORLD, world))
    bytes(Zcode.encode(x, y, z))
}

private fun readPosition(r: ByteReader, names: IdLookup): WorldBlock {
    val world = worldUuid(r, names)
    val pos = r.position()
    return WorldBlock(world, pos[0], pos[1], pos[2])
}

private fun playerNo(uuid: UUID, ids: IdResolver): Int = ids.id(RegistryNamespace.PLAYER, uuid)

private fun playerUuid(r: ByteReader, names: IdLookup): UUID {
    val no = r.varInt()
    return names.uuid(RegistryNamespace.PLAYER, no) ?: throw IllegalArgumentException("unknown player number $no")
}

private fun worldUuid(r: ByteReader, names: IdLookup): UUID {
    val no = r.shortBE()
    return names.uuid(RegistryNamespace.WORLD, no) ?: throw IllegalArgumentException("unknown world number $no")
}
