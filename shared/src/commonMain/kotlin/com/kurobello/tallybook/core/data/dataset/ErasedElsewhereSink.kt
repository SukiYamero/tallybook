package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId

/**
 * Where a sync cycle reports that an erase marker names the open dataset. A cycle cannot perform
 * the erase (closing the session joins the cycle), so it only signals; the receiver persists the
 * intent and does the rest. [requested] never blocks and never throws.
 */
fun interface ErasedElsewhereSink {
  /** [namedIds] are the datasets the marker names; [device] is the sanitized name of its writer. */
  fun requested(owner: Dataset.Google, namedIds: Set<DatasetId>, device: String?)

  companion object {
    val None: ErasedElsewhereSink = ErasedElsewhereSink { _, _, _ -> }
  }
}

/** One [ErasedElsewhereSink.requested] call as a value, for receivers that queue or record it. */
data class ErasedElsewhereEvidence(
    val owner: Dataset.Google,
    val namedIds: Set<DatasetId>,
    val device: String?,
) {
  // The ids and the device name identify a person's data and must not reach logs.
  override fun toString(): String = "ErasedElsewhereEvidence(owner=$owner, ids=${namedIds.size})"
}
