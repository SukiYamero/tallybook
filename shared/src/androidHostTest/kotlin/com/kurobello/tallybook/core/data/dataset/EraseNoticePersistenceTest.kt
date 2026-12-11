package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasedElsewhereNoticeViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.NoticeUiState
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.IOException

/** The two notices against a file-backed device store, with a restart between the steps. */
@OptIn(ExperimentalCoroutinesApi::class)
class EraseNoticePersistenceTest {
  private val a = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val b = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")

  // ---- the erase-completed notice (keyed by account) -----------------------------------------

  @Test
  fun `a silent clear keeps its notice for that account across a restart`() = runTest {
    withDirectory { directory ->
      boot(directory) { store ->
        val repository = RetainedDatasetRepositoryImpl(store)
        repository.retain(a, false)
        repository.markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
        repository.clear(a.subject, ClearAuthority.ErasureCompletedSilently)
      }

      boot(directory) { store ->
        val repository = RetainedDatasetRepositoryImpl(store)
        assertEquals(DataOutcome.Success(true), repository.eraseCompletedNoticePending(a.subject))
        assertEquals(DataOutcome.Success(false), repository.eraseCompletedNoticePending(b.subject))
      }
    }
  }

  @Test
  fun `acknowledging consumes only the named account and the last one removes the key`() = runTest {
    withDirectory { directory ->
      boot(directory) { store ->
        store.edit { it[NOTICES] = setOf(a.subject, b.subject) }
        val repository = RetainedDatasetRepositoryImpl(store)

        assertEquals(DataOutcome.Success(Unit), repository.acknowledgeEraseCompleted(a.subject))
        assertEquals(setOf(b.subject), store.data.first()[NOTICES])
        assertEquals(
            DataOutcome.Success(false),
            repository.eraseCompletedNoticePending(a.subject),
        )
        assertEquals(
            DataOutcome.Success(true),
            repository.eraseCompletedNoticePending(b.subject),
        )

        repository.acknowledgeEraseCompleted(b.subject)
        assertNull(store.data.first()[NOTICES])
      }
    }
  }

  @Test
  fun `acknowledging an account without a notice succeeds and writes nothing`() = runTest {
    withDirectory { directory ->
      boot(directory) { store ->
        val before = store.data.first()

        val outcome = RetainedDatasetRepositoryImpl(store).acknowledgeEraseCompleted(b.subject)

        assertEquals(DataOutcome.Success(Unit), outcome)
        assertEquals(before, store.data.first())
      }
    }
  }

  @Test
  fun `an unreadable store is a failed read, never no notice`() = runTest {
    val repository = RetainedDatasetRepositoryImpl(UnreadableStore)

    assertIs<DataOutcome.Failure>(repository.eraseCompletedNoticePending(a.subject))
  }

  // ---- the notice for another device's erase (view model over the real repository) ----------

  @Test
  fun `the dialog survives a kill until the person acknowledges`() = runTest {
    withDirectory { directory ->
      boot(directory) { store -> reactAndFinish(store, "Pixel 8") }

      boot(directory) { store ->
        val viewModel = viewModel(store)
        assertEquals(NoticeUiState("Pixel 8"), viewModel.uiState.value)
        viewModel.onUnderstood()
        runCurrent()
        assertNull(viewModel.uiState.value)
      }

      boot(directory) { store -> assertNull(viewModel(store).uiState.value) }
    }
  }

  @Test
  fun `a second reaction before the acknowledge overwrites the name and shows one dialog`() =
      runTest {
        withDirectory { directory ->
          boot(directory) { store ->
            reactAndFinish(store, "Pixel 8")
            reactAndFinish(store, "Galaxy Tab", dataset = b)
          }

          boot(directory) { store ->
            val viewModel = viewModel(store)
            assertEquals(NoticeUiState("Galaxy Tab"), viewModel.uiState.value)
            viewModel.onUnderstood()
            runCurrent()
            assertNull(viewModel.uiState.value)
          }
        }
      }

  @Test
  fun `an unnamed reaction shows the dialog without a name`() = runTest {
    withDirectory { directory ->
      boot(directory) { store ->
        reactAndFinish(store, null)

        assertEquals(NoticeUiState(null), viewModel(store).uiState.value)
      }
    }
  }

  private suspend fun reactAndFinish(
      store: DataStore<Preferences>,
      device: String?,
      dataset: Dataset.Google = a,
  ) {
    val repository = RetainedDatasetRepositoryImpl(store)
    repository.retain(dataset, false)
    repository.markErasedElsewhere(dataset.subject, setOf(dataset.id), device)
    repository.clear(dataset.subject, ClearAuthority.ErasedElsewhere)
  }

  private fun TestScope.viewModel(store: DataStore<Preferences>): ErasedElsewhereNoticeViewModel =
      ErasedElsewhereNoticeViewModel(RetainedDatasetRepositoryImpl(store), backgroundScope).also {
        backgroundScope.launch { it.uiState.collect {} }
        runCurrent()
      }

  private fun createDirectory(): Path = createTempDirectory("tallybook-erase-notice-")

  private suspend fun TestScope.withDirectory(block: suspend (Path) -> Unit) {
    val directory = createDirectory()
    try {
      block(directory)
    } finally {
      directory.toFile().deleteRecursively()
    }
  }

  // One boot is one app process: closing the factory ends it, the file stays.
  private suspend fun TestScope.boot(
      directory: Path,
      block: suspend (DataStore<Preferences>) -> Unit,
  ) {
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      block(factory.create(PreferencesFile.DEVICE))
    } finally {
      factory.close()
    }
  }

  private object UnreadableStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }

  private companion object {
    val NOTICES = stringSetPreferencesKey("retained_erase_completed_notices")
  }
}
