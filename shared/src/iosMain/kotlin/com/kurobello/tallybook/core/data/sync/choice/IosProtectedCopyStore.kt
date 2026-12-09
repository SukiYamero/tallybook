package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant

/** iOS stays guest-only, so a whole-copy replacement never runs there: saving always fails. */
class IosProtectedCopyStore : ProtectedCopyStore {
  override suspend fun save(
      owner: Dataset.Google,
      bytes: ByteArray,
      at: Instant,
  ): DataOutcome<ProtectedCopy.Owned> =
      DataOutcome.Failure(DataError.InvalidInput("Protected copies are not supported on iOS"))

  override suspend fun list(): DataOutcome<List<ProtectedCopy>> = DataOutcome.Success(emptyList())

  override suspend fun deleteFor(
      subject: String,
      legacyDatasetIds: Set<DatasetId>,
  ): DataOutcome<Unit> = DataOutcome.Success(Unit)

  override suspend fun hasAny(
      subject: String,
      legacyDatasetIds: Set<DatasetId>,
  ): DataOutcome<Boolean> = DataOutcome.Success(false)
}
