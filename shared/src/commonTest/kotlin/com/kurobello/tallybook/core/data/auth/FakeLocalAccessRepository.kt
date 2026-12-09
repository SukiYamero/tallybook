package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeLocalAccessRepository(initial: Boolean = false) : LocalAccessRepository {
  val state = MutableStateFlow<DataOutcome<Boolean>>(DataOutcome.Success(initial))

  override val enabled: Flow<DataOutcome<Boolean>> = state

  val writes = mutableListOf<Boolean>()

  /** Replaces the write, e.g. to hold or fail it; the stored value only changes on success. */
  var setResult: suspend (Boolean) -> DataOutcome<Unit> = {
    state.value = DataOutcome.Success(it)
    DataOutcome.Success(Unit)
  }

  override suspend fun set(enabled: Boolean): DataOutcome<Unit> {
    writes += enabled
    return setResult(enabled)
  }

  fun failReads() {
    state.value = DataOutcome.Failure(DataError.Local(IllegalStateException("setting")))
  }
}
