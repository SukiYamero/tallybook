package com.kurobello.tallybook.core.model.sync

/**
 * Identifies one row of a synced table. Ordering is by table, then id, which is the canonical order
 * of folded content; for the ASCII ids this app generates it equals SQLite's BINARY `ORDER BY id`.
 */
data class AggregateKey(val table: String, val id: String) : Comparable<AggregateKey> {

  override fun compareTo(other: AggregateKey): Int =
      compareValuesBy(this, other, AggregateKey::table, AggregateKey::id)
}
