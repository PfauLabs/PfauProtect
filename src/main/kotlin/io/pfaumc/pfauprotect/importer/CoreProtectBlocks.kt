package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.WorldChange
import java.util.UUID

private const val BLOCK_TAG = 0

// What the world does by itself: neither a rollback nor an investigation asks for it, and it is half the table.
private val NATURE = setOf(
    "#water", "#lava", "#flow", "#vine", "#bamboo", "#decay", "#amethyst", "#dryout", "#bonemeal", "#tree",
    "#mushroom", "#chorus", "#sculk_catalyst", "#turtle",
)
private val EXPLOSIONS = setOf(
    "#tnt", "#creeper", "#bed", "#explosion", "#end_crystal", "#respawn_anchor", "#wither", "#wither_effect",
    "#enderdragon", "#ghast", "#primedtnt", "#windcharge", "#breezewindcharge",
)
private val FIRES = setOf("#fire", "#lightning")

private fun eventsOf(rows: List<CpBlock>): List<List<CpBlock>> {
    val events = ArrayList<MutableList<CpBlock>>()
    for (row in rows) {
        val open = events.lastOrNull()
        if (open != null && open.first().sameEvent(row)) open.add(row) else events.add(mutableListOf(row))
    }
    return events
}

private fun causeOf(user: CpUser, action: Int): Cause = when {
    !user.agent -> if (action == CpAction.PLACE) Cause.BLK_CP_PLACE else Cause.BLK_CP_BREAK
    user.name == "#piston" -> Cause.BLK_CP_PISTON
    user.name in EXPLOSIONS -> Cause.BLK_CP_EXPLOSION
    user.name in FIRES -> Cause.BLK_CP_FIRE
    else -> Cause.BLK_CP_OTHER
}

/** Blocks and kills of `co_block`, one event of the journal to a user's rows of a second in a world. */
internal class CoreProtectBlocks(private val run: CoreProtectRun, private val signs: CoreProtectSigns) {
    private val counts = run.counts

    /** What is built of one event's rows, and the break a placement may be the other half of. */
    private class Event {
        val changes = ArrayList<WorldChange>()
        var lastBreak: CpBlock? = null
    }

    /** Answers the rowid up to which [rows] were taken, or [CoreProtectImport.MORE] when the page holds one event only. */
    fun write(rows: List<CpBlock>, last: Boolean): Long? {
        val events = eventsOf(rows)
        // The page may have cut the last event; read again from its start, and a page that holds nothing else again larger.
        if (!last && events.size == 1) return CoreProtectImport.MORE
        val done = if (last) events else events.dropLast(1)
        store(done)
        return done.lastOrNull()?.last()?.rowid
    }

    private fun store(events: List<List<CpBlock>>) {
        val byWorld = HashMap<UUID, MutableList<Pair<Long, List<WorldChange>>>>()
        for (event in events) {
            val first = event.first()
            val world = run.worldAt(first.wid)
            if (world == null) {
                counts.add("co_block unknown world", event.size.toLong())
                continue
            }
            val changes = changesOf(event)
            if (changes.isNotEmpty()) {
                byWorld.getOrPut(world) { ArrayList() } += CoreProtectImport.idOf(BLOCK_TAG, first.time, first.rowid) to changes
            }
        }
        for ((world, filed) in byWorld) {
            val dropped = run.logAt(world).importEvents(filed)
            val written = filed.flatMap { it.second }
            counts.add("co_block not written", dropped.size.toLong())
            counts.add("blocks", (written.count { it is BlockChange } - dropped.count { it is BlockChange }).toLong())
            counts.add("kills", (written.count { it is EntityChange } - dropped.count { it is EntityChange }).toLong())
        }
    }

    private fun changesOf(rows: List<CpBlock>): List<WorldChange> {
        val event = Event()
        for (row in rows) {
            val user = run.maps.users[row.user]
            if (user == null || !user.known) {
                counts.add("co_block unknown user")
            } else {
                if (row.rolledBack != 0) counts.add("co_block rolled back in CoreProtect")
                add(row, user, event)
            }
        }
        return event.changes
    }

    private fun add(row: CpBlock, user: CpUser, event: Event) {
        when (row.action) {
            CpAction.KILL -> kill(row, user)?.let {
                event.changes += it
                event.lastBreak = null
            }
            CpAction.BREAK, CpAction.PLACE -> placeOrBreak(row, user, event)
            else -> {
                counts.add("co_block clicks")
                event.lastBreak = null
            }
        }
    }

    private fun kill(row: CpBlock, user: CpUser): EntityChange? {
        val type = run.maps.entities[row.type]
        if (type == null) counts.add("co_block unknown entity")
        return type?.let {
            EntityChange(
                row.x, row.y, row.z, EntityKind.REMOVED, Cause.CP_ENTITY_KILLED, "minecraft:$it",
                UUID.nameUUIDFromBytes("coreprotect kill ${row.rowid}".toByteArray()),
                timestamp = row.millis, actor = user.actor,
            )
        }
    }

    private fun placeOrBreak(row: CpBlock, user: CpUser, event: Event) {
        val state = visibleState(row, user)
        if (state != null) {
            val previous = event.changes.lastOrNull() as? BlockChange
            val replaced = event.lastBreak?.takeIf { row.action == CpAction.PLACE && it.samePlace(row) }
            if (replaced != null && previous != null && previous.after != null) {
                // CoreProtect files a replace as a break and a place of the same second; this journal, as one row.
                event.changes[event.changes.lastIndex] = previous.copy(after = state, cause = causeOf(user, CpAction.PLACE))
                event.lastBreak = null
            } else {
                event.changes += blockChange(row, user, state)
                event.lastBreak = row.takeIf { it.action == CpAction.BREAK }
            }
        }
    }

    /** The state a row names, null for a row to leave out: what the world did by itself, or a block this game does not know. */
    private fun visibleState(row: CpBlock, user: CpUser): String? {
        if (user.name in NATURE) {
            counts.add("co_block nature")
            return null
        }
        val state = run.states.stateOf(row.type, row.blockdata)
        if (state == null) counts.add("co_block unknown block")
        return state
    }

    private fun blockChange(row: CpBlock, user: CpUser, state: String): BlockChange {
        val cause = causeOf(user, row.action)
        return if (row.action == CpAction.BREAK) {
            BlockChange(
                row.x, row.y, row.z, state, run.states.leftBehind(state), cause,
                timestamp = row.millis, actor = user.actor,
                payloadBefore = if (CoreProtectStates.isSign(state)) signs.brokenText(row, state) else null,
            )
        } else {
            BlockChange(row.x, row.y, row.z, CoreProtectStates.AIR, state, cause, timestamp = row.millis, actor = user.actor)
        }
    }
}
