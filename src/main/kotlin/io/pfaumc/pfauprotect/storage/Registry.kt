package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.model.idIndex
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// The highest number that fits the two bytes most of them are stored in.
private const val TWO_BYTES = 0xFFFF

enum class RegistryNamespace(val id: Int, val maxId: Int = TWO_BYTES) {
    ITEM_TYPE(id = 0),
    ENTITY_TYPE(id = 1),
    ENCHANTMENT(id = 2),
    DATA_COMPONENT_TYPE(id = 3),
    POTION(id = 4),

    // One short of the two bytes a world number is stored in. A scan for a world nobody registered
    // has to find nothing, and it says so by putting -1 through those two bytes, which lands on
    // 0xFFFF; handing that number to a real world would point such a scan at that world's rows.
    WORLD(id = 5, maxId = TWO_BYTES - 1),
    PLAYER(id = 6, maxId = Int.MAX_VALUE),

    // Keyed by the whole `blockData.asString`, not by the vanilla state number: the numbers are
    // renumbered from one game version to the next while the string survives the update, and the
    // string is itself what `Bukkit.createBlockData` takes to put the state back.
    BLOCK_STATE(id = 7),

    // Keyed by the name of the InventoryType constant, not by its ordinal: a new type added anywhere
    // but the end renumbers every constant after it, and rows already on disk would then quietly name
    // a different menu than the one they were written for.
    MENU_TYPE(id = 8),

    // What killed a mob, by the damage type's registry key: drowned, dried out, fell, crammed.
    DAMAGE_TYPE(id = 9),
    ;

    internal val usesUuid: Boolean get() = this == WORLD || this == PLAYER

    companion object {
        val byId = idIndex(entries) { it.id }
    }
}

// Numbers are never reused, so a namespace only fills and must be widened before it does; this is the
// fill level at which that is reported, early enough to act on.
internal const val REGISTRY_HIGH_WATER = 0.8

class RegistryRow(val ns: RegistryNamespace, val keyBytes: ByteArray, val id: Int)

interface RegistryStore {
    fun loadAll(): List<RegistryRow>

    // The next number of the namespace, held in memory only; `persist` is what makes it stick.
    fun nextId(ns: RegistryNamespace): Int

    // The rows and the counters past them, durable before this returns.
    fun persist(rows: List<RegistryRow>)
}

// Lookups run on any thread. Minting does not: it is a read-modify-write of a persisted counter, and
// two threads reaching a key neither has seen would hand out one number twice and file two different
// things under it, so every mint goes through one lock.
class Registries(private val store: RegistryStore) : IdResolver, IdLookup {
    private val ids = RegistryNamespace.entries.associateWith { ConcurrentHashMap<String, Int>() }
    private val keys = RegistryNamespace.entries.associateWith { ConcurrentHashMap<Int, String>() }

    // The uuid namespaces again, by UUID: every row names a player or a world, and going through the
    // string would format or parse one per row.
    private val idsByUuid = RegistryNamespace.entries.filter { it.usesUuid }.associateWith { ConcurrentHashMap<UUID, Int>() }
    private val uuidsById = RegistryNamespace.entries.filter { it.usesUuid }.associateWith { ConcurrentHashMap<Int, UUID>() }

    fun load() {
        for (row in store.loadAll()) remember(row.ns, decodeKey(row.ns, row.keyBytes), row.id)
    }

    fun idForKey(ns: RegistryNamespace, key: String): Int = ids.getValue(ns)[key] ?: assign(ns, key)

    fun lookupKey(ns: RegistryNamespace, key: String): Int? = ids.getValue(ns)[key]

    fun keyOf(ns: RegistryNamespace, id: Int): String? = keys.getValue(ns)[id]

    // A walk of every number handed out, for the few a name stands for: every state of one block.
    fun idsWhere(ns: RegistryNamespace, keep: (String) -> Boolean): List<Int> = keys.getValue(ns).filterValues(keep).keys.toList()

    /** Knows each name as what [renamed] makes of it, under the number it has; the old name still finds it. */
    fun rename(ns: RegistryNamespace, renamed: (Int, String) -> String?) {
        for ((id, was) in keys.getValue(ns).toSortedMap()) {
            val now = renamed(id, was)?.takeUnless { it == was } ?: continue
            ids.getValue(ns).putIfAbsent(now, id)
            keys.getValue(ns)[id] = now
        }
    }

    fun lookupUuid(ns: RegistryNamespace, uuid: UUID): Int? = idsByUuid[ns]?.get(uuid)

    fun size(ns: RegistryNamespace): Int = keys.getValue(ns).size

    fun fillWarnings(): List<String> = fillPhrases().map { it.en }

    fun fillPhrases(): List<Phrase> = RegistryNamespace.entries.mapNotNull { ns ->
        val used = size(ns)
        val name = ns.name.lowercase()
        if (used < ns.maxId * REGISTRY_HIGH_WATER) {
            null
        } else {
            Phrase(
                "registry $name has handed out $used of its ${ns.maxId} numbers and " +
                    "reuses none of them: a wider field has to be in place before the last one is gone",
                "реестр $name выдал $used из ${ns.maxId} номеров и не переиспользует их: " +
                    "поле надо расширить до того, как кончится последний",
            )
        }
    }

    override fun id(ns: RegistryNamespace, uuid: UUID) = idsByUuid[ns]?.get(uuid) ?: idForKey(ns, uuid.toString())

    override fun uuid(ns: RegistryNamespace, id: Int): UUID? = uuidsById[ns]?.get(id)

    /** Item forms that became the same item as another with a game update, and the number of that one. */
    @Volatile
    internal var mergedForms: Map<Long, Long> = emptyMap()

    override fun form(id: Long): Long = mergedForms[id] ?: id

    // The numbers handed out and not yet written, seen only by the thread holding the lock: every other
    // thread misses them in `ids` and waits in `assign` until they are on disk.
    private val minted = LinkedHashMap<Pair<RegistryNamespace, String>, Int>()
    private var batching = false

    /**
     * Mints whatever `body` asks for in one synced write instead of one apiece, which is what a fill of
     * thousands of keys needs. The lock is held throughout, so nothing else mints meanwhile. What was
     * minted is written even when `body` fails: every number in it is whole.
     */
    @Synchronized
    fun <T> batched(body: () -> T): T {
        batching = true
        return try {
            body()
        } finally {
            batching = false
            publish()
        }
    }

    // Forgotten before the write: numbers a failed write left behind would go out with a later one's.
    private fun publish() {
        if (minted.isEmpty()) return
        val fresh = minted.toMap()
        minted.clear()
        store.persist(fresh.map { (name, id) -> RegistryRow(name.first, keyBytes(name.first, name.second), id) })
        for ((name, id) in fresh) remember(name.first, name.second, id)
    }

    @Synchronized
    private fun assign(ns: RegistryNamespace, key: String): Int {
        (ids.getValue(ns)[key] ?: minted[ns to key])?.let { return it }
        // Before a number is spent: the refusal would otherwise push every later attempt further out of range.
        check(size(ns) <= ns.maxId) { "registry $ns is full: ${size(ns)} ids used, max ${ns.maxId}" }
        val id = store.nextId(ns)
        check(id in 0..ns.maxId) { "registry $ns is full: id $id exceeds max ${ns.maxId}, size ${size(ns)}" }
        minted[ns to key] = id
        if (!batching) publish()
        return id
    }

    private fun remember(ns: RegistryNamespace, key: String, id: Int) {
        ids.getValue(ns)[key] = id
        keys.getValue(ns)[id] = key
        if (ns.usesUuid) {
            val uuid = UUID.fromString(key)
            idsByUuid.getValue(ns)[uuid] = id
            uuidsById.getValue(ns)[id] = uuid
        }
    }

    private fun keyBytes(ns: RegistryNamespace, key: String): ByteArray =
        if (ns.usesUuid) ByteWriter(UUID_SIZE).uuid(UUID.fromString(key)).toByteArray() else key.toByteArray()

    private fun decodeKey(ns: RegistryNamespace, keyBytes: ByteArray): String =
        if (ns.usesUuid) ByteReader(keyBytes).uuid().toString() else String(keyBytes)
}
