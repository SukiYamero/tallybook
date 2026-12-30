package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.asLocalDataOutcome
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl.Companion.forgetSuggestionOf
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl.Companion.landAsGuestIfLinkedTo
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okio.IOException

@Suppress("TooManyFunctions")
class RetainedDatasetRepositoryImpl(
    private val deviceDataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : RetainedDatasetRepository {

  override val state: Flow<DataOutcome<RetainedState>> =
      deviceDataStore.data
          .map { RetainedDocument.read(it) }
          // The device file also holds unrelated keys; their writes must not re-emit the state.
          .distinctUntilChanged()
          .asLocalDataOutcome(failures, DataOperation.RETAINED_DATASET_OBSERVE)
          .map { outcome ->
            outcome.andThen { parsed ->
              parsed.also {
                if (it is DataOutcome.Failure) {
                  failures.onFailure(DataOperation.RETAINED_DATASET_OBSERVE, it.error)
                }
              }
            }
          }

  override val signOutPending: Flow<DataOutcome<String?>> =
      deviceDataStore.data
          .map { RetainedDocument.readSignOutPending(it) }
          .distinctUntilChanged()
          .asLocalDataOutcome(failures, DataOperation.RETAINED_DATASET_SIGN_OUT_PENDING_OBSERVE)
          .map { outcome ->
            outcome.andThen { parsed ->
              parsed.also {
                if (it is DataOutcome.Failure) {
                  failures.onFailure(
                      DataOperation.RETAINED_DATASET_SIGN_OUT_PENDING_OBSERVE,
                      it.error,
                  )
                }
              }
            }
          }

  override val guestEraseOwed: Flow<DataOutcome<Boolean>> =
      deviceDataStore.data
          .map { RetainedDocument.readGuestEraseOwed(it) }
          .distinctUntilChanged()
          .asLocalDataOutcome(failures, DataOperation.RETAINED_DATASET_GUEST_ERASE_OWED_OBSERVE)
          .map { outcome ->
            outcome.andThen { parsed ->
              parsed.also {
                if (it is DataOutcome.Failure) {
                  failures.onFailure(
                      DataOperation.RETAINED_DATASET_GUEST_ERASE_OWED_OBSERVE,
                      it.error,
                  )
                }
              }
            }
          }

  override val credentialClearOwed: Flow<DataOutcome<Boolean>> =
      deviceDataStore.data
          .map { RetainedDocument.readCredentialClearOwed(it) }
          .distinctUntilChanged()
          .asLocalDataOutcome(
              failures,
              DataOperation.RETAINED_DATASET_CREDENTIAL_CLEAR_OWED_OBSERVE,
          )
          .map { outcome ->
            outcome.andThen { parsed ->
              parsed.also {
                if (it is DataOutcome.Failure) {
                  failures.onFailure(
                      DataOperation.RETAINED_DATASET_CREDENTIAL_CLEAR_OWED_OBSERVE,
                      it.error,
                  )
                }
              }
            }
          }

  override val erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>> =
      deviceDataStore.data
          .map { RetainedDocument.readErasedElsewhereNotice(it) }
          .distinctUntilChanged()
          .asLocalDataOutcome(
              failures,
              DataOperation.RETAINED_DATASET_ERASED_ELSEWHERE_NOTICE_OBSERVE,
          )
          .map { outcome ->
            outcome.andThen { parsed ->
              parsed.also {
                if (it is DataOutcome.Failure) {
                  failures.onFailure(
                      DataOperation.RETAINED_DATASET_ERASED_ELSEWHERE_NOTICE_OBSERVE,
                      it.error,
                  )
                }
              }
            }
          }

  override suspend fun eraseCompletedNoticePending(subject: String): DataOutcome<Boolean> =
      try {
        RetainedDocument.readEraseCompletedNotices(deviceDataStore.data.first()).map {
          subject in it
        }
      } catch (error: IOException) {
        failures.onFailure(DataOperation.RETAINED_DATASET_ERASE_COMPLETED_NOTICE_READ, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  override fun record(subject: String): Flow<DataOutcome<RetainedRecord?>> =
      state.map { outcome -> outcome.map { it.recordOf(subject) } }.distinctUntilChanged()

  override suspend fun retain(
      dataset: Dataset.Google,
      guestPendingErase: Boolean,
  ): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_RETAIN) {
        it.retaining(dataset, if (guestPendingErase) GuestClaim.Moved else GuestClaim.None)
      }

  override suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_MARK_GUEST_PENDING_ERASE) {
        it.claiming(subject, GuestClaim.Moved)
      }

  override suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_CLEAR_GUEST_PENDING_ERASE) { it.releasingClaim(subject) }

  override suspend fun convergeTo(
      from: Dataset.Google,
      to: Dataset.Google,
  ): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_CONVERGE_TO) { it.convergingTo(from, to) }

  override suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_CLEAR_CONVERGED_FROM) {
        it.clearingConvergedFrom(subject)
      }

  override suspend fun markGoogleErasePending(subject: String, plan: ErasePlan): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_MARK_GOOGLE_ERASE_PENDING) {
        it.markingGoogleErasePending(subject, plan)
      }

  override suspend fun markEraseRoomFreed(subject: String): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_MARK_ERASE_ROOM_FREED) {
        it.markingEraseRoomFreed(subject)
      }

  override suspend fun markErasedElsewhere(
      subject: String,
      namedIds: Set<DatasetId>,
      device: String?,
  ): DataOutcome<ErasedElsewhereMark> {
    var mark = ErasedElsewhereMark.NotApplicable
    return write(DataOperation.RETAINED_DATASET_MARK_ERASED_ELSEWHERE) { state ->
          val after = state.markingErasedElsewhere(subject, namedIds, device)
          mark =
              if (after == null) ErasedElsewhereMark.NotApplicable else ErasedElsewhereMark.Marked
          DataOutcome.Success(after ?: state)
        }
        .map { mark }
  }

  override suspend fun clear(subject: String, authority: ClearAuthority): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_CLEAR) { preferences ->
        var notice: String? = null
        RetainedDocument.edit(preferences) { state ->
              notice = state.recordOf(subject)?.erasedElsewhere?.device.orEmpty()
              state.removing(subject, authority)
            }
            .also { outcome ->
              if (outcome is DataOutcome.Success) {
                recordLanding(preferences, subject, authority, notice.orEmpty())
              }
            }
      }

  // Written in the edit that removed the record, so no state shows the record gone and nothing
  // owed.
  private fun recordLanding(
      preferences: MutablePreferences,
      subject: String,
      authority: ClearAuthority,
      erasedElsewhereDevice: String,
  ) {
    // A local erase keeps the account's Drive data, so only an account erasure drops the
    // suggestion.
    if (authority != ClearAuthority.LocalErase) preferences.forgetSuggestionOf(subject)
    when (authority) {
      ClearAuthority.LocalErase -> Unit
      ClearAuthority.ErasureCompleted ->
          preferences[RetainedDocument.SIGN_OUT_PENDING_KEY] = subject
      ClearAuthority.ErasureCompletedSilently -> {
        preferences.landAsGuestIfLinkedTo(subject)
        val notices = preferences[RetainedDocument.ERASE_COMPLETED_NOTICES_KEY].orEmpty()
        preferences[RetainedDocument.ERASE_COMPLETED_NOTICES_KEY] = notices + subject
        preferences[RetainedDocument.CREDENTIAL_CLEAR_OWED_KEY] = true
      }
      ClearAuthority.ErasedElsewhere -> {
        preferences[RetainedDocument.SIGN_OUT_PENDING_KEY] = subject
        preferences[RetainedDocument.ERASED_ELSEWHERE_NOTICE_KEY] = erasedElsewhereDevice
      }
    }
  }

  override suspend fun acknowledgeErasedElsewhere(): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_ACKNOWLEDGE_ERASED_ELSEWHERE) { preferences ->
        preferences.remove(RetainedDocument.ERASED_ELSEWHERE_NOTICE_KEY)
        DataOutcome.Success(Unit)
      }

  override suspend fun acknowledgeEraseCompleted(subject: String): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_ACKNOWLEDGE_ERASE_COMPLETED) { preferences ->
        val remaining =
            preferences[RetainedDocument.ERASE_COMPLETED_NOTICES_KEY].orEmpty() - subject
        if (remaining.isEmpty()) {
          preferences.remove(RetainedDocument.ERASE_COMPLETED_NOTICES_KEY)
        } else {
          preferences[RetainedDocument.ERASE_COMPLETED_NOTICES_KEY] = remaining
        }
        DataOutcome.Success(Unit)
      }

  override suspend fun clearSignOutPending(): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_CLEAR_SIGN_OUT_PENDING) { preferences ->
        preferences.remove(RetainedDocument.SIGN_OUT_PENDING_KEY)
        DataOutcome.Success(Unit)
      }

  override suspend fun clearCredentialClearOwed(): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_CLEAR_CREDENTIAL_CLEAR_OWED) { preferences ->
        preferences.remove(RetainedDocument.CREDENTIAL_CLEAR_OWED_KEY)
        DataOutcome.Success(Unit)
      }

  override suspend fun setGuestEraseOwed(owed: Boolean): DataOutcome<Unit> =
      writePreferences(DataOperation.RETAINED_DATASET_SET_GUEST_ERASE_OWED) { preferences ->
        if (owed) {
          preferences[RetainedDocument.GUEST_ERASE_OWED_KEY] = true
        } else {
          preferences.remove(RetainedDocument.GUEST_ERASE_OWED_KEY)
        }
        DataOutcome.Success(Unit)
      }

  /** One `edit`: see [RetainedDocument.edit]. */
  private suspend fun write(
      operation: DataOperation,
      change: (RetainedState) -> DataOutcome<RetainedState>,
  ): DataOutcome<Unit> = writePreferences(operation) { RetainedDocument.edit(it, change) }

  private suspend fun writePreferences(
      operation: DataOperation,
      change: (MutablePreferences) -> DataOutcome<Unit>,
  ): DataOutcome<Unit> {
    var outcome: DataOutcome<Unit> = DataOutcome.Success(Unit)
    try {
      failures.onWrite(operation)
      deviceDataStore.edit { preferences -> outcome = change(preferences) }
    } catch (error: IOException) {
      failures.onFailure(operation, error)
      return DataOutcome.Failure(DataError.Local(error))
    }
    // A rejected change is the caller's business; an unreadable or broken store is also reported.
    (outcome as? DataOutcome.Failure)
        ?.error
        ?.takeIf { it is DataError.Local }
        ?.let { failures.onFailure(operation, it) }
    return outcome
  }
}
