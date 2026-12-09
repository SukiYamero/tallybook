package com.kurobello.tallybook.core.data.sync.debug

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.data.dataset.TEST_ERASE_PLAN
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val DOCUMENT = stringPreferencesKey("retained_datasets")
private val SIGN_OUT = stringPreferencesKey("retained_sign_out_pending")
private val OLD_ID = stringPreferencesKey("retained_dataset_id")
private val LINK_MODE = stringPreferencesKey("account_link_mode")
private val DATASET = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")

class DeviceAccountStoreResetTest {
  @Test
  fun `an unreadable document is discarded and the store reads as empty again`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[DOCUMENT] = "{not a document"
        it[LINK_MODE] = "google"
      }
      val repository = RetainedDatasetRepositoryImpl(store)
      assertIs<DataOutcome.Failure>(repository.state.first())

      assertEquals(StoreReset.Discarded, DeviceAccountStoreReset(store).discardIfUnreadable())

      assertEquals(DataOutcome.Success(RetainedState.Empty), repository.state.first())
      assertEquals("google", store.data.first()[LINK_MODE])
    }
  }

  @Test
  fun `an old record that could not be migrated is discarded`() = runTest {
    withDeviceStore { store ->
      store.edit { it[OLD_ID] = "dataset-a" }
      assertIs<DataOutcome.Failure>(RetainedDatasetRepositoryImpl(store).state.first())

      assertEquals(StoreReset.Discarded, DeviceAccountStoreReset(store).discardIfUnreadable())

      assertEquals(
          DataOutcome.Success(RetainedState.Empty),
          RetainedDatasetRepositoryImpl(store).state.first(),
      )
    }
  }

  @Test
  fun `an unreadable owed sign-out is discarded and a readable record stays`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(DATASET, guestPendingErase = false)
      repository.markGoogleErasePending(DATASET.subject, TEST_ERASE_PLAN)
      store.edit { it[SIGN_OUT] = " " }
      assertIs<DataOutcome.Failure>(repository.signOutPending.first())

      assertEquals(StoreReset.Discarded, DeviceAccountStoreReset(store).discardIfUnreadable())

      assertEquals(DataOutcome.Success(null), repository.signOutPending.first())
      val state = (repository.state.first() as DataOutcome.Success).data
      assertEquals(
          listOf(RetainedRecord(DATASET, GuestClaim.None, googleErasePending = TEST_ERASE_PLAN)),
          state.records,
      )
    }
  }

  @Test
  fun `a readable store with a marked record and an owed sign-out is never touched`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(DATASET, guestPendingErase = true)
      repository.markGoogleErasePending(DATASET.subject, TEST_ERASE_PLAN)
      store.edit { it[SIGN_OUT] = "subject-B" }
      val before = store.data.first()

      assertEquals(StoreReset.Readable, DeviceAccountStoreReset(store).discardIfUnreadable())

      assertEquals(before, store.data.first())
    }
  }

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-store-reset-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      block(factory.create(PreferencesFile.DEVICE))
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
