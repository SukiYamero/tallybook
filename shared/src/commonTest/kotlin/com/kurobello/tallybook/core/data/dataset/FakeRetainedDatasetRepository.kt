package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** In-memory store that applies the same state transitions as the DataStore-backed repository. */
internal class FakeRetainedDatasetRepository(initial: RetainedRecord? = null) :
    RetainedDatasetRepository {
  private val store = MutableStateFlow<DataOutcome<RetainedState>>(initial.asState())

  var failClear = false
  var failSetLastActive = false

  /** How many times [setLastActive] was asked to write. */
  var setLastActiveCalls = 0
    private set

  private val owedSignOut = MutableStateFlow<DataOutcome<String?>>(DataOutcome.Success(null))

  override val state: Flow<DataOutcome<RetainedState>> = store

  override val signOutPending: Flow<DataOutcome<String?>> = owedSignOut

  /** The subject whose sign-out is owed. */
  var signOutOwed: String?
    get() = (owedSignOut.value as DataOutcome.Success).data
    set(value) {
      owedSignOut.value = DataOutcome.Success(value)
    }

  fun failSignOutPendingReads(error: DataError) {
    owedSignOut.value = DataOutcome.Failure(error)
  }

  /** The only record, for tests of one account. */
  val only: RetainedRecord?
    get() = (store.value as DataOutcome.Success).data.records.singleOrNull()

  val current: RetainedState
    get() = (store.value as DataOutcome.Success).data

  /** Replaces the whole store with [record] as the only (and last active) record. */
  fun set(record: RetainedRecord?) {
    store.value = record.asState()
  }

  fun set(state: RetainedState) {
    store.value = DataOutcome.Success(state)
  }

  fun failReads(error: DataError) {
    store.value = DataOutcome.Failure(error)
  }

  override fun record(subject: String): Flow<DataOutcome<RetainedRecord?>> =
      state.map { outcome -> outcome.map { it.recordOf(subject) } }.distinctUntilChanged()

  override suspend fun retain(
      dataset: Dataset.Google,
      guestPendingErase: Boolean,
  ): DataOutcome<Unit> = edit {
    it.retaining(dataset, if (guestPendingErase) GuestClaim.Moved else GuestClaim.None)
  }

  override suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit> = edit {
    it.claiming(subject, GuestClaim.Moved)
  }

  override suspend fun markGuestDiverged(subject: String): DataOutcome<Unit> = edit {
    it.claiming(subject, GuestClaim.Diverged)
  }

  override suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit> = edit {
    it.releasingClaim(subject)
  }

  override suspend fun convergeTo(
      from: Dataset.Google,
      to: Dataset.Google,
  ): DataOutcome<Unit> = edit { it.convergingTo(from, to) }

  override suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit> {
    if (failClear) return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    return edit { it.clearingConvergedFrom(subject) }
  }

  override suspend fun setLastActive(subject: String?): DataOutcome<Unit> {
    setLastActiveCalls++
    if (failSetLastActive)
        return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    return edit { it.activating(subject) }
  }

  override suspend fun markGoogleErasePending(subject: String): DataOutcome<Unit> = edit {
    it.markingGoogleErasePending(subject)
  }

  override suspend fun clear(subject: String, authority: ClearAuthority): DataOutcome<Unit> =
      edit { it.removing(subject, authority) }
          .also {
            if (it is DataOutcome.Success && authority == ClearAuthority.ErasureCompleted) {
              signOutOwed = subject
            }
          }

  override suspend fun clearSignOutPending(): DataOutcome<Unit> {
    signOutOwed = null
    return DataOutcome.Success(Unit)
  }

  private fun edit(change: (RetainedState) -> DataOutcome<RetainedState>): DataOutcome<Unit> =
      when (val before = store.value) {
        is DataOutcome.Failure -> before
        is DataOutcome.Success ->
            when (val after = change(before.data)) {
              is DataOutcome.Failure -> after
              is DataOutcome.Success -> {
                store.value = after
                DataOutcome.Success(Unit)
              }
            }
      }

  private companion object {
    fun RetainedRecord?.asState(): DataOutcome<RetainedState> =
        DataOutcome.Success(
            if (this == null) RetainedState.Empty
            else RetainedState(listOf(this), lastActive = dataset.subject)
        )
  }
}
