package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.DatasetId

/**
 * Source of the IDs of new Google datasets. Production draws random ones; the simulation supplies
 * an ordered sequence so a replay is byte-identical and it decides which of two racing datasets has
 * the lower ID.
 */
internal fun interface DatasetIdFactory {
  fun next(): DatasetId

  companion object {
    val Random = DatasetIdFactory { DatasetId.random() }
  }
}
