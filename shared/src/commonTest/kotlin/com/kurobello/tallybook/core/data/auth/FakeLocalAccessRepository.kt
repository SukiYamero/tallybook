package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeLocalAccessRepository(initial: Boolean = false) : LocalAccessRepository {
  val state = MutableStateFlow<DataOutcome<Boolean>>(DataOutcome.Success(initial))

  override val enabled: Flow<DataOutcome<Boolean>> = state

  override suspend fun set(enabled: Boolean): DataOutcome<Unit> {
    state.value = DataOutcome.Success(enabled)
    return DataOutcome.Success(Unit)
  }

  fun failReads() {
    state.value = DataOutcome.Failure(DataError.Local(IllegalStateException("setting")))
  }
}
