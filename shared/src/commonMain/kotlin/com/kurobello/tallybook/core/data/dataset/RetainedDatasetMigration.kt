package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.core.model.DataOutcome

/**
 * Moves the stage-2/3 single-record keys into the [RetainedDocument]. DataStore applies a migration
 * before the first read or write as one atomic write of the returned preferences, so a kill leaves
 * either the old keys or the finished document, and `cleanUp` has nothing left to do.
 *
 * An old record that is not valid is neither migrated nor removed: the repository then reads the
 * store as a failure and refuses every write, so the record is never silently dropped.
 */
internal class RetainedDatasetMigration : DataMigration<Preferences> {
  override suspend fun shouldMigrate(currentData: Preferences): Boolean =
      LegacyRetainedKeys.anyPresent(currentData)

  override suspend fun migrate(currentData: Preferences): Preferences {
    val migrated = currentData.toMutablePreferences()
    val converted =
        if (currentData.asMap()[RetainedDocument.KEY] == null) {
          val record = LegacyRetainedKeys.readRecord(currentData)
          if (record != null) {
            migrated[RetainedDocument.KEY] =
                RetainedDocument.encode(RetainedState(listOf(record), record.dataset.subject))
          }
          record != null
        } else {
          // The new document wins, but only a readable one may justify dropping the old record.
          RetainedDocument.read(currentData) is DataOutcome.Success
        }
    return if (converted) migrated.also(LegacyRetainedKeys::removeAll) else currentData
  }

  override suspend fun cleanUp() = Unit
}
