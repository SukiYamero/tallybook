package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.asLocalDataOutcome
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import okio.IOException

class RetainedDatasetRepositoryImpl(
    private val deviceDataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : RetainedDatasetRepository {

  override val record: Flow<DataOutcome<RetainedDatasetRecord?>> =
      deviceDataStore.data
          .map { it.storedRecord() }
          // The device file also holds unrelated keys; their writes must not re-emit the record.
          .distinctUntilChanged()
          .asLocalDataOutcome(failures, DataOperation.RETAINED_DATASET_OBSERVE)
          .map { outcome ->
            outcome.andThen { stored ->
              stored.parse().also { parsed ->
                if (parsed is DataOutcome.Failure) {
                  failures.onFailure(DataOperation.RETAINED_DATASET_OBSERVE, parsed.error)
                }
              }
            }
          }

  override suspend fun retain(
      dataset: Dataset.Google,
      guestPendingErase: Boolean,
  ): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_RETAIN) { preferences ->
        when (val existing = preferences.storedRecord().parse()) {
          is DataOutcome.Failure -> {
            failures.onFailure(DataOperation.RETAINED_DATASET_RETAIN, existing.error)
            existing
          }
          is DataOutcome.Success ->
              when (existing.data?.dataset) {
                null -> {
                  preferences.store(dataset, guestPendingErase)
                  DataOutcome.Success(Unit)
                }
                // A repeated association must not re-arm a flag that was already cleared.
                dataset -> DataOutcome.Success(Unit)
                else -> DataOutcome.Failure(DataError.RetainedDatasetConflict())
              }
        }
      }

  override suspend fun markGuestPendingErase(): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_MARK_GUEST_PENDING_ERASE) { preferences ->
        when (val existing = preferences.storedRecord().parse()) {
          is DataOutcome.Failure -> {
            failures.onFailure(
                DataOperation.RETAINED_DATASET_MARK_GUEST_PENDING_ERASE,
                existing.error,
            )
            existing
          }
          is DataOutcome.Success ->
              if (existing.data == null) {
                DataOutcome.Failure(DataError.InvalidInput("No retained dataset to mark"))
              } else {
                preferences[PENDING_ERASE_KEY] = true
                DataOutcome.Success(Unit)
              }
        }
      }

  override suspend fun clearGuestPendingErase(): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_CLEAR_GUEST_PENDING_ERASE) { preferences ->
        if (preferences.contains(PENDING_ERASE_KEY)) preferences[PENDING_ERASE_KEY] = false
        DataOutcome.Success(Unit)
      }

  override suspend fun clear(): DataOutcome<Unit> =
      write(DataOperation.RETAINED_DATASET_CLEAR) { preferences ->
        preferences.remove(ID_KEY)
        preferences.remove(SUBJECT_KEY)
        preferences.remove(PENDING_ERASE_KEY)
        DataOutcome.Success(Unit)
      }

  /** [transform] must leave [MutablePreferences] untouched when it returns a failure. */
  private suspend fun write(
      operation: DataOperation,
      transform: (MutablePreferences) -> DataOutcome<Unit>,
  ): DataOutcome<Unit> {
    var outcome: DataOutcome<Unit> = DataOutcome.Success(Unit)
    try {
      failures.onWrite(operation)
      deviceDataStore.edit { outcome = transform(it) }
    } catch (error: IOException) {
      failures.onFailure(operation, error)
      return DataOutcome.Failure(DataError.Local(error))
    }
    return outcome
  }

  // Raw values, so a wrongly typed key reads as invalid instead of throwing a ClassCastException.
  private data class StoredRecord(val id: Any?, val subject: Any?, val pendingErase: Any?)

  private class InvalidRecordException : IllegalStateException("Retained dataset record is invalid")

  private companion object {
    val ID_KEY = stringPreferencesKey("retained_dataset_id")
    val SUBJECT_KEY = stringPreferencesKey("retained_dataset_subject")
    val PENDING_ERASE_KEY = booleanPreferencesKey("retained_dataset_guest_pending_erase")

    fun Preferences.storedRecord(): StoredRecord =
        asMap().let { StoredRecord(it[ID_KEY], it[SUBJECT_KEY], it[PENDING_ERASE_KEY]) }

    fun StoredRecord.parse(): DataOutcome<RetainedDatasetRecord?> {
      if (id == null && subject == null && pendingErase == null) return DataOutcome.Success(null)
      val datasetId = (id as? String)?.let(DatasetId::parse)?.takeIf { it != DatasetId.GUEST }
      val owner = (subject as? String)?.takeIf(String::isNotBlank)
      val flag = pendingErase as? Boolean
      return if (datasetId == null || owner == null || flag == null) {
        DataOutcome.Failure(DataError.Local(InvalidRecordException()))
      } else {
        DataOutcome.Success(RetainedDatasetRecord(Dataset.Google(datasetId, owner), flag))
      }
    }

    fun MutablePreferences.store(dataset: Dataset.Google, guestPendingErase: Boolean) {
      this[ID_KEY] = dataset.id.value
      this[SUBJECT_KEY] = dataset.subject
      this[PENDING_ERASE_KEY] = guestPendingErase
    }
  }
}
