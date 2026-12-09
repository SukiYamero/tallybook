package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.asLocalDataOutcome
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import okio.IOException

/**
 * Whether the dataset of the last active Google account stays open and editable after signing out.
 * Device-scoped: erasing any dataset leaves it as it is.
 */
interface LocalAccessRepository {
  /** Absent is `false`; a value that cannot be read is a failure, never `false`. */
  val enabled: Flow<DataOutcome<Boolean>>

  suspend fun set(enabled: Boolean): DataOutcome<Unit>
}

class LocalAccessRepositoryImpl(
    private val deviceDataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : LocalAccessRepository {

  override val enabled: Flow<DataOutcome<Boolean>> =
      deviceDataStore.data
          .map { read(it) }
          // The device file also holds unrelated keys; their writes must not re-emit the setting.
          .distinctUntilChanged()
          .onEach { outcome ->
            (outcome as? DataOutcome.Failure)?.let {
              failures.onFailure(DataOperation.LOCAL_ACCESS_OBSERVE, it.error)
            }
          }
          .asLocalDataOutcome(failures, DataOperation.LOCAL_ACCESS_OBSERVE)
          .map { outcome -> outcome.andThen { it } }

  override suspend fun set(enabled: Boolean): DataOutcome<Unit> =
      try {
        failures.onWrite(DataOperation.LOCAL_ACCESS_SET)
        deviceDataStore.edit { it[KEY] = enabled }
        DataOutcome.Success(Unit)
      } catch (error: IOException) {
        failures.onFailure(DataOperation.LOCAL_ACCESS_SET, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  private fun read(preferences: Preferences): DataOutcome<Boolean> =
      // Raw value, so a wrongly typed key is a failure instead of a ClassCastException.
      when (val raw = preferences.asMap()[KEY]) {
        null -> DataOutcome.Success(false)
        is Boolean -> DataOutcome.Success(raw)
        else -> INVALID
      }

  private companion object {
    val KEY = booleanPreferencesKey("local_access_after_sign_out")

    // One instance, so repeated reads of the same bad value compare equal and do not re-emit.
    val INVALID =
        DataOutcome.Failure(
            DataError.Local(IllegalStateException("The local access setting is invalid"))
        )
  }
}
