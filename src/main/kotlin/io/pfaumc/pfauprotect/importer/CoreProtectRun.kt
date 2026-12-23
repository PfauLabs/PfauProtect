package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.storage.BlockLog
import java.util.UUID

/** CoreProtect's id maps, each read whole: its tables name users, worlds, materials, block properties and entities by number. */
internal class CpMaps(
    val users: Map<Int, CpUser>,
    val worlds: Map<Int, String>,
    // A number whose name is missing reads as an unknown block or entity, and costs its rows alone.
    val materials: Map<Int, String?>,
    val properties: Map<Int, String?>,
    val entities: Map<Int, String?>,
) {
    companion object {
        fun read(source: CoreProtectSource) = CpMaps(
            users = source.all("co_user", "id, user, uuid") { row ->
                RowReader(row).let { it.int() to CpUser(it.name(), it.string()?.let(::uuidOrNull)) }
            },
            worlds = source.all("co_world", "id, world") { row -> RowReader(row).let { it.int() to it.name() } },
            materials = names(source, "co_material_map", "material"),
            properties = names(source, "co_blockdata_map", "data"),
            entities = names(source, "co_entity_map", "entity"),
        )

        private fun names(source: CoreProtectSource, table: String, column: String): Map<Int, String?> =
            source.all(table, "id, $column") { row -> RowReader(row).let { it.int() to it.string() } }

        private fun uuidOrNull(text: String): UUID? = runCatching { UUID.fromString(text) }.getOrNull()
    }
}

/** What one run reads through and writes to; built once, after the database passed its checks. */
internal class CoreProtectRun(
    val source: CoreProtectSource,
    val maps: CpMaps,
    val origin: Long,
    val counts: ImportCounts,
    val journals: ImportJournals,
    val game: ImportGame,
) {
    val states = CoreProtectStates(maps, counts)

    /**
     * The world of a CoreProtect world id, null for an id `co_world` does not know. A world loaded at the start and
     * gone since fails the import: its rows would be passed over while the mark moved past them for good.
     */
    fun worldAt(wid: Int): UUID? {
        val name = maps.worlds[wid] ?: return null
        return checkNotNull(journals.worldOf(name)) { "world $name was unloaded during the import" }
    }

    fun logAt(world: UUID): BlockLog = checkNotNull(journals.logOf(world)) { "world $world was unloaded during the import" }

    fun player(id: Int): UUID? = maps.users[id]?.actor
}
