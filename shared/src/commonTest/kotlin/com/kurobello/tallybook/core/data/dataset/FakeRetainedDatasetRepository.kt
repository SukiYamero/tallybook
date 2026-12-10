package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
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

  private val owedSignOut = MutableStateFlow<DataOutcome<String?>>(DataOutcome.Success(null))

  override val state: Flow<DataOutcome<RetainedState>> = store

  override val signOutPending: Flow<DataOutcome<String?>> = owedSignOut

  private val notice =
      MutableStateFlow<DataOutcome<ErasedElsewhereNotice?>>(DataOutcome.Success(null))

  override val erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>> = notice

  /** The pending notice, `null` when none is. */
  var pendingNotice: ErasedElsewhereNotice?
    get() = (notice.value as DataOutcome.Success).data
    set(value) {
      notice.value = DataOutcome.Success(value)
    }

  /** Makes the notice read fail, as an unreadable store does. */
  fun failNoticeRead() {
    notice.value = DataOutcome.Failure(DataError.Local(IllegalStateException("read")))
  }

  /** Counts the calls of [markErasedElsewhere], to tell a merged burst from separate writes. */
  var markErasedElsewhereCalls = 0
    private set

  /** Fails the next [markErasedElsewhere] calls. */
  var failErasedElsewhereMarks = false

  private val owedGuestErase = MutableStateFlow<DataOutcome<Boolean>>(DataOutcome.Success(false))

  override val guestEraseOwed: Flow<DataOutcome<Boolean>> = owedGuestErase

  /** Whether a guest erase is owed. */
  var guestEraseIsOwed: Boolean
    get() = (owedGuestErase.value as DataOutcome.Success).data
    set(value) {
      owedGuestErase.value = DataOutcome.Success(value)
    }

  /** Fails the next [setGuestEraseOwed] calls with `true`. */
  var failOwingGuestErase = false

  override suspend fun setGuestEraseOwed(owed: Boolean): DataOutcome<Unit> {
    if (owed && failOwingGuestErase) {
      return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    }
    guestEraseIsOwed = owed
    return DataOutcome.Success(Unit)
  }

  private val owedCredentialClear =
      MutableStateFlow<DataOutcome<Boolean>>(DataOutcome.Success(false))

  override val credentialClearOwed: Flow<DataOutcome<Boolean>> = owedCredentialClear

  /** Whether a platform credential clear is owed. */
  var credentialClearIsOwed: Boolean
    get() = (owedCredentialClear.value as DataOutcome.Success).data
    set(value) {
      owedCredentialClear.value = DataOutcome.Success(value)
    }

  override suspend fun clearCredentialClearOwed(): DataOutcome<Unit> {
    credentialClearIsOwed = false
    return DataOutcome.Success(Unit)
  }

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

  /** Replaces the whole store with [record] as the only record. */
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

  /** Fails [clearGuestPendingErase], as a store write that does not land. */
  var failClaimRelease = false

  override suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit> {
    if (failClaimRelease)
        return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    return edit { it.releasingClaim(subject) }
  }

  override suspend fun convergeTo(
      from: Dataset.Google,
      to: Dataset.Google,
  ): DataOutcome<Unit> = edit { it.convergingTo(from, to) }

  override suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit> {
    if (failClear) return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    return edit { it.clearingConvergedFrom(subject) }
  }

  override suspend fun markGoogleErasePending(subject: String, plan: ErasePlan): DataOutcome<Unit> =
      edit {
        it.markingGoogleErasePending(subject, plan)
      }

  override suspend fun markEraseRoomFreed(subject: String): DataOutcome<Unit> = edit {
    it.markingEraseRoomFreed(subject)
  }

  override suspend fun markErasedElsewhere(
      subject: String,
      namedIds: Set<DatasetId>,
      device: String?,
  ): DataOutcome<ErasedElsewhereMark> {
    markErasedElsewhereCalls++
    if (failErasedElsewhereMarks) {
      return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    }
    var mark = ErasedElsewhereMark.NotApplicable
    return edit {
          val after = it.markingErasedElsewhere(subject, namedIds, device)
          mark =
              if (after == null) ErasedElsewhereMark.NotApplicable else ErasedElsewhereMark.Marked
          DataOutcome.Success(after ?: it)
        }
        .map { mark }
  }

  /** The subjects whose erase finished silently; the real store keeps them with the link. */
  val eraseCompletedNotices = mutableSetOf<String>()

  var failEraseNoticeRead = false
  var failEraseNoticeAcknowledge = false
  var acknowledgeEraseCompletedCalls = 0

  override suspend fun eraseCompletedNoticePending(subject: String): DataOutcome<Boolean> =
      if (failEraseNoticeRead) {
        DataOutcome.Failure(DataError.Local(IllegalStateException("read")))
      } else {
        DataOutcome.Success(subject in eraseCompletedNotices)
      }

  override suspend fun acknowledgeEraseCompleted(subject: String): DataOutcome<Unit> {
    acknowledgeEraseCompletedCalls++
    if (failEraseNoticeAcknowledge) {
      return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    }
    eraseCompletedNotices -= subject
    return DataOutcome.Success(Unit)
  }

  /** Stands in for the link edit the real store makes in the write that clears a silent erase. */
  var onSilentClear: (subject: String) -> Unit = {}

  override suspend fun clear(subject: String, authority: ClearAuthority): DataOutcome<Unit> {
    val device = current.recordOf(subject)?.erasedElsewhere?.device
    return edit { it.removing(subject, authority) }
        .also {
          if (it is DataOutcome.Success) {
            when (authority) {
              ClearAuthority.LocalErase -> Unit
              ClearAuthority.ErasureCompleted -> signOutOwed = subject
              ClearAuthority.ErasureCompletedSilently -> {
                onSilentClear(subject)
                credentialClearIsOwed = true
                eraseCompletedNotices += subject
              }
              ClearAuthority.ErasedElsewhere -> {
                signOutOwed = subject
                pendingNotice = ErasedElsewhereNotice(device)
              }
            }
          }
        }
  }

  var failAcknowledgeErasedElsewhere = false
  var acknowledgeErasedElsewhereCalls = 0

  override suspend fun acknowledgeErasedElsewhere(): DataOutcome<Unit> {
    acknowledgeErasedElsewhereCalls++
    if (failAcknowledgeErasedElsewhere) {
      return DataOutcome.Failure(DataError.Local(IllegalStateException("write")))
    }
    pendingNotice = null
    return DataOutcome.Success(Unit)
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
        DataOutcome.Success(if (this == null) RetainedState.Empty else RetainedState(listOf(this)))
  }
}
