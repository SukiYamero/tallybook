package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp

/**
 * A root row plus the child rows it owns. The root's stamp versions the whole aggregate, because
 * the repositories bump it on any child change.
 */
data class SyncAggregate(
    val key: AggregateKey,
    val root: SyncRoot,
    val children: List<SyncChild> = emptyList(),
) {
  init {
    require(key == root.key) { "Aggregate key ${key.table} does not match its root" }
    require(children.all { it.parentId == key.id }) { "Aggregate ${key.table} has a foreign child" }
    require(children.zipWithNext().all { (a, b) -> a.key < b.key }) {
      "Children of ${key.table} must be sorted by key and unique"
    }
  }

  val stamp: ChangeStamp = ChangeStamp.parse(root.updatedAt)

  companion object {
    /** Builds the aggregate of [root], sorting [children] by key. */
    fun of(root: SyncRoot, children: List<SyncChild> = emptyList()): SyncAggregate =
        SyncAggregate(root.key, root, children.sortedBy { it.key })
  }
}
