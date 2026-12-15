package io.pfaumc.pfauprotect.check

import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ownHolders
import io.pfaumc.pfauprotect.storage.FormKey
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import java.util.UUID
import kotlin.math.abs

// `slots` is where the difference sits, live minus booked, for every slot where the two disagree on the form.
data class Mismatch(val form: ByteArray, val ledger: Int, val actual: Int, val slots: Map<Holder, Int> = emptyMap()) {
    val difference: Int get() = actual - ledger
}

// Finds paths the capture never saw, which the transaction invariant cannot: what a player holds has
// to equal their ledger balance. Counted by form rather than item key, because a tool's wear changes
// with every swing and is not identity.
class Reconciliation(private val ledger: RocksItemLog) {

    // `upTo` is the moment `live` was read. The player goes on playing while the ledger is reached, and a
    // row their next pass writes meanwhile, counted, reads as the reverse of what that pass moved.
    fun compare(player: UUID, live: Map<Holder, Map<FormKey, Int>>, upTo: Long = Long.MAX_VALUE): List<Mismatch> {
        val booked = ledger.slotBalances(ownHolders(player, craftingGrid = false), upTo)
        val forms = (live.values + booked.values).flatMapTo(HashSet()) { it.keys }
        return forms.mapNotNull { form ->
            val recorded = booked.values.sumOf { it[form] ?: 0 }
            val actual = live.values.sumOf { it[form] ?: 0 }
            if (recorded == actual) return@mapNotNull null
            val slots = (live.keys + booked.keys)
                .associateWith { (live[it]?.get(form) ?: 0) - (booked[it]?.get(form) ?: 0) }
                .filterValues { it != 0 }
            Mismatch(form.form, recorded, actual, slots)
        }.sortedByDescending { abs(it.difference) }
    }

    fun name(form: ByteArray): String = ledger.registries.keyOf(RegistryNamespace.ITEM_TYPE, itemTypeIdOf(form)) ?: "item form"
}
