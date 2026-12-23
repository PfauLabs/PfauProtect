package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.HolderRef
import io.pfaumc.pfauprotect.api.LookupPage
import io.pfaumc.pfauprotect.api.LookupRow
import io.pfaumc.pfauprotect.api.PlayerRef
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID

private const val PLAYER_TYPE = "minecraft:player"

internal class LookupRows(
    private val ledger: RocksItemLog,
    private val view: LookupView,
    private val knownName: (UUID) -> String?,
    private val entryLines: (List<LedgerEntry>) -> List<Line>,
) {
    /** A page of [found] as the API's rows, folded and cut as a player's page is. */
    fun pageOf(found: Found, query: LookupQuery): LookupPage {
        val page = paged(found.lines, query.copy(reach = found.reach))
        // A caller reads rows, not hovers: what a block line took into its hover follows it as rows again.
        val rows = page.runs.flatMap { run ->
            listOf(rowOf(run, query.hide)) + entryLines(told(run.twins)).map { rowOf(Folded(it, 1, it.amount, it.timestamp), query.hide) }
        }
        return LookupPage(rows, query.page, page.more, found.complete, listOfNotNull(found.note))
    }

    private fun rowOf(run: Folded, hide: Boolean): LookupRow {
        val line = run.first
        val actor = line.who?.takeIf { it != LIGHTNING }?.let(::playerRef)
        val actorKind = when (line.who) {
            null -> "none"
            LIGHTNING -> "lightning"
            else -> "player"
        }
        val place = line.places.firstOrNull()
        val row = LookupRow(
            time = line.timestamp, actor = actor, actorKind = actorKind, action = "changed", cause = line.cause.name.lowercase(),
            confidence = "fact", world = place?.takeIf { !hide }?.let { Ui.worldName(it.world) }, x = place?.x?.takeIf { !hide }, y = place?.y?.takeIf { !hide }, z = place?.z?.takeIf { !hide },
            thing = null, thingAfter = null, name = null, amount = run.amount, from = null, to = null, container = null, slot = null,
            via = null, rolledBack = line.undone, repeats = run.rows, event = line.event?.takeIf { run.rows == 1 }?.text(hide),
            place = place?.takeIf { hide }?.let { Places.text(it.world, it.x, it.y, it.z) },
        )
        return when (val source = line.source) {
            is LedgerEntry -> {
                val (from, to) = if (source.qty > 0) source.counterparty to source.holder else source.holder to source.counterparty
                val container = (from as? Container) ?: (to as? Container)
                row.copy(
                    action = if (source.kind == Kind.MUTATE) "changed" else if (source.qty > 0) "added" else "removed",
                    confidence = source.confidence.name.lowercase(), thing = itemKey(ledger, source.itemFormId),
                    name = view.customName(source.itemFormId), from = holderRef(from, hide), to = holderRef(to, hide),
                    container = container?.let { holderRef(it, hide) }, slot = container?.slot,
                )
            }
            is BlockRow -> {
                val change = view.blockChange(source)
                val pressed = if (source.cause == Cause.BLK_ENTITY_SWITCH) source.payloadAfter?.let(view::pressedBy) else null
                row.copy(action = actionOf(change.sign), confidence = source.confidence.name.lowercase(), thing = change.from, thingAfter = change.to, via = pressed?.first)
            }
            is EntityRow -> {
                val sign = source.kind.sign
                row.copy(
                    action = actionOf(sign), confidence = source.confidence.name.lowercase(), thing = source.type,
                    // Only a player's uuid is asked for a name: a mob's is looked up on disk and never found.
                    to = HolderRef("entity", if (source.type == PLAYER_TYPE) playerRef(source.uuid) else PlayerRef(source.uuid, null)),
                    via = source.via ?: source.death,
                )
            }
            else -> row
        }
    }

    private fun actionOf(sign: String) = when (sign) {
        "+" -> "added"
        "-" -> "removed"
        else -> "changed"
    }

    private fun playerRef(uuid: UUID) = PlayerRef(uuid, knownName(uuid))

    private fun holderRef(holder: Holder, hide: Boolean): HolderRef = when (holder) {
        is PlayerInv -> HolderRef("inventory", playerRef(holder.uuid), slot = holder.slot)
        is PlayerEquip -> HolderRef("equipment", playerRef(holder.uuid), slot = holder.slot)
        is PlayerCursor -> HolderRef("cursor", playerRef(holder.uuid))
        is PlayerEnder -> HolderRef("ender_chest", playerRef(holder.uuid), slot = holder.slot)
        is CreativeStash -> HolderRef("creative_stash", playerRef(holder.uuid), slot = holder.slot)
        is MenuSlot -> HolderRef("menu", slot = holder.slot)
        is Container -> if (hide) HolderRef("container", slot = holder.slot, place = Places.text(holder.world, holder.x, holder.y, holder.z)) else HolderRef("container", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z, holder.slot)
        is WorldBlock -> if (hide) HolderRef("block", place = Places.text(holder.world, holder.x, holder.y, holder.z)) else HolderRef("block", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z)
        is EntitySlot -> HolderRef(if (knownName(holder.uuid) != null) "crafting" else "entity", playerRef(holder.uuid), slot = holder.slot)
        is ItemEntityRef -> HolderRef("ground", PlayerRef(holder.uuid, null))
        is Nested -> HolderRef("nested", slot = holder.index)
        Void -> HolderRef("void")
    }
}
