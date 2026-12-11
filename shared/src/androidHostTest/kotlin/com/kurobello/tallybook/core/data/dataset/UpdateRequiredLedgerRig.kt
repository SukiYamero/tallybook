package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.sync.SyncCodec
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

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
      supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = DeviceUpdateRequiredLedger(store, supportedSchema, failures)

  fun close() = factory.close()
}
