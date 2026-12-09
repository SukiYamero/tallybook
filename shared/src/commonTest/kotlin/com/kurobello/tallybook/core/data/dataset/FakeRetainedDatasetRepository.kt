package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeRetainedDatasetRepository(initial: RetainedDatasetRecord? = null) :
    RetainedDatasetRepository {
  val state = MutableStateFlow<DataOutcome<RetainedDatasetRecord?>>(DataOutcome.Success(initial))

  var failClear = false

  override val record: Flow<DataOutcome<RetainedDatasetRecord?>> = state

  override suspend fun retain(
      dataset: Dataset.Google,
      guestPendingErase: Boolean,
  ): DataOutcome<Unit> {
    state.value = DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase))
    return DataOutcome.Success(Unit)
  }

  override suspend fun markGuestPendingErase(): DataOutcome<Unit> {
    val current =
        (state.value as? DataOutcome.Success)?.data
            ?: return DataOutcome.Failure(DataError.InvalidInput("No retained dataset to mark"))
    state.value = DataOutcome.Success(current.copy(guestPendingErase = true))
    return DataOutcome.Success(Unit)
  }

  override suspend fun clearGuestPendingErase(): DataOutcome<Unit> {
    val current = (state.value as? DataOutcome.Success)?.data
    if (current != null) state.value = DataOutcome.Success(current.copy(guestPendingErase = false))
    return DataOutcome.Success(Unit)
  }

  override suspend fun convergeTo(
      from: Dataset.Google,
      to: Dataset.Google,
  ): DataOutcome<Unit> {
    val current =
        (state.value as? DataOutcome.Success)?.data
            ?: return DataOutcome.Failure(DataError.InvalidInput("No retained dataset to converge"))
    return when {
      from.subject != to.subject || from.id == to.id ->
          DataOutcome.Failure(DataError.InvalidInput("Convergence needs one subject"))
      current.dataset.subject != from.subject ->
          DataOutcome.Failure(DataError.RetainedDatasetConflict())
      current.dataset.id == to.id && current.convergedFrom == from.id -> DataOutcome.Success(Unit)
      current.convergedFrom != null || current.dataset.id != from.id ->
          DataOutcome.Failure(DataError.RetainedDatasetConflict())
      else -> {
        state.value = DataOutcome.Success(current.copy(dataset = to, convergedFrom = from.id))
        DataOutcome.Success(Unit)
      }
    }
  }

  override suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit> {
    if (failClear) return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    val current = (state.value as? DataOutcome.Success)?.data ?: return DataOutcome.Success(Unit)
    if (current.dataset.subject != subject) {
      return DataOutcome.Failure(DataError.RetainedDatasetConflict())
    }
    state.value = DataOutcome.Success(current.copy(convergedFrom = null))
    return DataOutcome.Success(Unit)
  }

  override suspend fun clear(): DataOutcome<Unit> {
    state.value = DataOutcome.Success(null)
    return DataOutcome.Success(Unit)
  }
}
