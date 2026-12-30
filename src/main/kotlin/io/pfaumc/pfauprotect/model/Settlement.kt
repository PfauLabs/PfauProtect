package io.pfaumc.pfauprotect.model

import java.util.UUID

/** Written down beside what a rollback does, in one write with it, for undoing that rollback. */
sealed interface UndoNote {
    /** When the rollback began, by which its rows find it. */
    val run: Long
}

/**
 * Where a rollback put something back and how many of it: a chest as its slot 0, a block, an entity as its slot 0, or a
 * player's hands, the slot then being the number of the giving back within the rollback. Below zero, an undoing took
 * that many out again. `got` is the posting by which whoever answers for it came by it, out of a pile or a chest: what one
 * rollback asks for along it, no other asks for again.
 */
class Share(val place: Holder, val qty: Int, val got: PostingRef? = null) {
    fun of(n: Int) = Share(place, n, got)
}

/**
 * Who paid for a [Share], or, below zero, got it back. `source` is the chest or the entity it was in, `ref` its posting out of
 * there, known once it is written: undoing the rollback there gives it back by itself. For a pile it is where that lay,
 * and for one put down again `ref` is the posting that had taken it off the ground.
 * `since` is when they are followed from, `at` when it last was as it was taken, a box with all it held, and `worn` how worn
 * each was by then, see [Kept].
 */
class Party(
    val who: Holder,
    val since: Long = 0,
    val at: Long = 0,
    val source: Holder? = null,
    val ref: PostingRef? = null,
    val worn: List<Int> = emptyList(),
) {
    fun wearing(worn: List<Int>) = Party(who, since, at, source, ref, worn)
}

/**
 * How an item was with whoever had it, one after another: the slots it was in, and the damage of each, none for one that is
 * new or does not wear. A form does not tell the wear, and given back by its form alone each would come back repaired.
 */
class Kept(val slots: List<Int> = emptyList(), val worn: List<Int> = emptyList()) {
    /** What is left of it once the first [n] are given. */
    fun after(n: Int) = if (worn.isEmpty()) this else Kept(slots, worn.drop(maxOf(n, 0)))
}

/** What rows of one form tell of the wear, each of them of one item where there is any. */
fun wornOf(damages: List<Int?>): List<Int> = if (damages.all { it == null || it == 0 }) emptyList() else damages.map { it ?: 0 }

/**
 * What was taken in place of the item itself, and what was given for it: a block made of nine for nine, a bucket for a bucket.
 * `since` is when whoever made it had the item: with that made before it was given back to them, it is followed from there.
 */
class Swap(val tookForm: Long, val tookQty: Int, val gaveForm: Long, val gaveQty: Int, val since: Long = 0)

/** That [party] answers for so many of [formId] at a place. `key` is where it is kept, null until it is. */
class Settlement(
    override val run: Long,
    val formId: Long,
    val share: Share,
    val party: Party,
    val swap: Swap? = null,
    val key: ByteArray? = null,
) : UndoNote {
    // Read twice, by its run and by where it came out of, it is the one on record.
    override fun equals(other: Any?) = this === other || key != null && other is Settlement && key.contentEquals(other.key)

    override fun hashCode() = key?.contentHashCode() ?: System.identityHashCode(this)
}

/**
 * That a rollback gave [player] back what they had lost, or took away what had come to them, which no row at a place
 * tells; or undid what a command had made or taken, [hands] then being the pile it was done to. [spot] is where it happened, [mark] a
 * posting given back by it for as long as it stands, [txId] the transaction that says so, which is what undoing it marks.
 */
class HandNote(
    override val run: Long,
    val hands: Holder,
    val back: Boolean,
    val spot: WorldBlock?,
    val mark: PostingRef,
    val txId: Long = 0,
) : UndoNote {
    val player: UUID get() = (hands as PlayerInv).uuid
}
