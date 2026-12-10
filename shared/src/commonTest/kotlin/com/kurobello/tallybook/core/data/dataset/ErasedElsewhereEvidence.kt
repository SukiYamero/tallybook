package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId

/** One [ErasedElsewhereSink.requested] call as a value, for receivers that queue or record it. */
data class ErasedElsewhereEvidence(
    val owner: Dataset.Google,
    val namedIds: Set<DatasetId>,
    val device: String?,
) {
  // The owner, the ids and the device name identify a person's data and must not reach logs.
  override fun toString(): String = "ErasedElsewhereEvidence(ids=${namedIds.size})"
}
