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

internal const val BUILD_ID = "1.0.0+1"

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
      build: () -> String = { BUILD_ID },
      supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = DeviceUpdateRequiredLedger(store, build, supportedSchema, failures)

  /** Stores [raw] as the entry of [subject], as an older or damaged build might have left it. */
  suspend fun write(subject: String, raw: String) {
    store.edit { it[stringPreferencesKey("update_required_join_$subject")] = raw }
  }

  fun ledger(
      build: String,
      supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = ledger({ build }, supportedSchema, failures)

  /** Whether any entry is stored for [subject], valid or not. */
  suspend fun has(subject: String): Boolean =
      store.data.first()[stringPreferencesKey("update_required_join_$subject")] != null

  fun close() = factory.close()
}

/** A dataset's files for the ledger: [ids], of which [bases] are bases. */
internal fun targetFiles(vararg ids: String, bases: Set<String> = emptySet()) =
    TargetFiles(ids.toSet(), bases)
