package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp

/**
 * The result of [SyncMerge.merge]: every aggregate after the merge, and the keys whose aggregate
 * differs from the one in `local` (including keys `local` did not hold).
 */
data class MergeResult(
    val aggregates: Map<AggregateKey, SyncAggregate>,
    val changed: Set<AggregateKey>,
)

/**
 * The single merge rule of the sync engine, over whole aggregates. For each key the aggregate with
 * the higher root stamp wins, root fields and child set together, tombstones included, so an edit
 * stamped after a deletion revives the row and a deletion stamped after an edit removes it.
 *
 * Folding aggregates this way is commutative, associative and idempotent, so the result does not
 * depend on how aggregates are grouped into files or on the order files are applied. Equality is
 * judged through [CanonicalContent.hash]: `SEED` aggregates and the localized `nombre` of system
 * categorías are not part of that content, and they are the only places where two merge orders may
 * differ structurally.
 */
object SyncMerge {

  /**
   * Picks the aggregate that survives when [incoming] meets [local] (`null` when the receiver has
   * no such row). Both must share a key.
   * - The higher stamp wins. Stamps embed the writer's node, so two installations never tie and an
   *   equal stamp means the same write.
   * - A `SEED` aggregate never replaces a local one, whatever local holds: `SEED` is the lowest
   *   stamp, so it only loses or equals, and an equal `SEED` keeps the receiver's own row.
   * - Equal non-`SEED` stamps with different content cannot come from correct writers (one clock
   *   issues each stamp once). If a bug or a restored copy produces it anyway, the aggregate with
   *   the greater canonical line wins: a total order over content that every device evaluates the
   *   same way, so all devices still converge.
   * - A system categoría keeps the receiver's `nombre` whichever side wins: each device localizes
   *   it and it never travels meaningfully.
   */
  fun winner(local: SyncAggregate?, incoming: SyncAggregate): SyncAggregate {
    if (local == null) return incoming
    require(local.key == incoming.key) { "Cannot merge ${incoming.key} into ${local.key}" }
    val order = incoming.stamp.compareTo(local.stamp)
    return when {
      order > 0 -> incoming.keepingNombreOf(local)
      order < 0 -> local
      incoming.stamp == ChangeStamp.SEED -> local
      else -> tieBreak(local, incoming)
    }
  }

  /**
   * Folds [incoming], in sequence order, into [local] keyed by [SyncAggregate.key]. Neither input
   * is modified; the result's map is a new one.
   */
  fun merge(
      local: Map<AggregateKey, SyncAggregate>,
      incoming: Sequence<SyncAggregate>,
  ): MergeResult {
    val aggregates = LinkedHashMap(local)
    val touched = mutableSetOf<AggregateKey>()
    for (aggregate in incoming) {
      val current = aggregates[aggregate.key]
      val winner = winner(current, aggregate)
      if (winner != current) {
        aggregates[aggregate.key] = winner
        touched += aggregate.key
      }
    }
    return MergeResult(aggregates, touched.filterTo(mutableSetOf()) { aggregates[it] != local[it] })
  }

  private fun tieBreak(local: SyncAggregate, incoming: SyncAggregate): SyncAggregate {
    val localLine = CanonicalContent.line(local).orEmpty()
    val incomingLine = CanonicalContent.line(incoming).orEmpty()
    return if (incomingLine > localLine) incoming.keepingNombreOf(local) else local
  }

  private fun SyncAggregate.keepingNombreOf(local: SyncAggregate): SyncAggregate {
    val incomingRoot = root
    val localRoot = local.root
    if (incomingRoot !is CategoriaRow || localRoot !is CategoriaRow) return this
    val bothSystem =
        incomingRoot.origen == CategoriaOrigen.SISTEMA.storageKey &&
            localRoot.origen == CategoriaOrigen.SISTEMA.storageKey
    return if (bothSystem && incomingRoot.nombre != localRoot.nombre) {
      copy(root = incomingRoot.copy(nombre = localRoot.nombre))
    } else {
      this
    }
  }
}
