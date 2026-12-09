package com.kurobello.tallybook.core.data.sync.debug

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.kurobello.tallybook.core.data.dataset.LegacyRetainedKeys
import com.kurobello.tallybook.core.data.dataset.RetainedDocument
import com.kurobello.tallybook.core.model.DataOutcome
import okio.IOException

/** How [DeviceAccountStoreReset.discardIfUnreadable] ended. */
internal enum class StoreReset {
  /** A part that could not be read was removed. */
  Discarded,

  /** Everything read fine, so nothing was changed. */
  Readable,

  /** The device file could not be written. */
  Failed,
}

/**
 * Lets a developer leave the failure state of the device's account store without clearing the app's
 * data: a retained document or owed sign-out that cannot be read makes every read and write fail
 * until it is repaired, and nothing in the product discards it. Only an unreadable part is removed,
 * so a readable store (the only place an erase marker or a record lives) is never touched. The
 * datasets on disk stay; startup recovery then treats them as the unrecorded files they are. Bound
 * only by the debug module.
 */
internal class DeviceAccountStoreReset(private val deviceDataStore: DataStore<Preferences>) {
  suspend fun discardIfUnreadable(): StoreReset {
    var outcome = StoreReset.Readable
    try {
      deviceDataStore.edit { preferences ->
        if (RetainedDocument.read(preferences) is DataOutcome.Failure) {
          preferences.remove(RetainedDocument.KEY)
          LegacyRetainedKeys.removeAll(preferences)
          outcome = StoreReset.Discarded
        }
        if (RetainedDocument.readSignOutPending(preferences) is DataOutcome.Failure) {
          preferences.remove(RetainedDocument.SIGN_OUT_PENDING_KEY)
          outcome = StoreReset.Discarded
        }
      }
    } catch (_: IOException) {
      return StoreReset.Failed
    }
    return outcome
  }
}
