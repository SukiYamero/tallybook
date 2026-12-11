package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.sync.SyncCodec
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

internal const val APP_VERSION = "1.0.0"

/**
 * The device DataStore a [DeviceUpdateRequiredLedger] lives in. [ledger] builds a new ledger over
 * the same file, as a new process does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class UpdateRequiredLedgerRig(directory: File, scope: TestScope) {
  private val factory =
      PreferencesDataStoreFactory(
          object : PreferencesPathProvider {
            override fun path(file: PreferencesFile): String = File(directory, file.fileName).path
          },
          StandardTestDispatcher(scope.testScheduler),
      )

  val store = factory.create(PreferencesFile.DEVICE)

  fun ledger(
      appVersion: String = APP_VERSION,
      supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = DeviceUpdateRequiredLedger(store, { appVersion }, supportedSchema, failures)

  /** Stores [raw] as the entry of [subject], as an older or damaged build might have left it. */
  suspend fun write(subject: String, raw: String) {
    store.edit { it[stringPreferencesKey("update_required_join_$subject")] = raw }
  }

  /** Whether any entry is stored for [subject], valid or not. */
  suspend fun has(subject: String): Boolean =
      store.data.first()[stringPreferencesKey("update_required_join_$subject")] != null

  fun close() = factory.close()
}
