package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.IOException

class RetainedDatasetRepositoryTest {
  private val dataset = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val former = Dataset.Google(DatasetId.parse("dataset-f")!!, dataset.subject)
  private val otherSubject = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")

  @Test
  fun `absent keys read as no record`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(null), repository(store).record.first())
    }
  }

  @Test
  fun `a retained dataset survives a recreated repository`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).retain(dataset, true))

      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase = true)),
          repository(store).record.first(),
      )
    }
  }

  @Test
  fun `retain writes the dataset and the flag in one edit`() = runTest {
    withDeviceStore { store ->
      val counting = CountingStore(store)

      repository(counting).retain(dataset, true)

      assertEquals(1, counting.updates)
      val stored = store.data.first().asMap().mapKeys { it.key.name }
      assertEquals(
          mapOf(
              "retained_dataset_id" to "dataset-a",
              "retained_dataset_subject" to "subject-A",
              "retained_dataset_guest_pending_erase" to true,
          ),
          stored,
      )
    }
  }

  @Test
  fun `retaining the same subject and id again is idempotent`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, true)
      repository.clearGuestPendingErase()

      assertEquals(DataOutcome.Success(Unit), repository.retain(dataset, true))

      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase = false)),
          repository.record.first(),
      )
    }
  }

  @Test
  fun `a different subject is refused and leaves the record untouched`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, true)

      val outcome = repository.retain(otherSubject, false)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase = true)),
          repository.record.first(),
      )
    }
  }

  @Test
  fun `the same subject with another id is refused`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, false)

      val outcome = repository.retain(Dataset.Google(otherSubject.id, dataset.subject), false)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
    }
  }

  @Test
  fun `marking the pending erase re-arms a cleared flag and keeps the dataset`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, false)

      assertEquals(DataOutcome.Success(Unit), repository.markGuestPendingErase())

      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase = true)),
          repository.record.first(),
      )
    }
  }

  @Test
  fun `marking the pending erase without a record fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)

      val outcome = repository.markGuestPendingErase()

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(DataOutcome.Success(null), repository.record.first())
    }
  }

  @Test
  fun `clearing the pending erase keeps the dataset`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, true)

      assertEquals(DataOutcome.Success(Unit), repository.clearGuestPendingErase())

      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, guestPendingErase = false)),
          repository.record.first(),
      )
    }
  }

  @Test
  fun `clearing the pending erase without a record writes nothing`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).clearGuestPendingErase())

      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  @Test
  fun `clear removes the record and frees the slot`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(dataset, true)

      assertEquals(DataOutcome.Success(Unit), repository.clear())

      assertEquals(DataOutcome.Success(null), repository.record.first())
      assertEquals(DataOutcome.Success(Unit), repository.retain(otherSubject, false))
    }
  }

  @Test
  fun `clear leaves unrelated device keys alone`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("account_link_mode")] = "guest" }
      val repository = repository(store)
      repository.retain(dataset, false)

      repository.clear()

      assertEquals(
          mapOf("account_link_mode" to "guest"),
          store.data.first().asMap().mapKeys { it.key.name },
      )
    }
  }

  @Test
  fun `an invalid id is a reported failure and never an absent record`() = runTest {
    withDeviceStore { store ->
      val reporter = RecordingReporter()
      seed(store, id = "NOT VALID", subject = "subject-A", pendingErase = false)

      val outcome = repository(store, reporter).record.first()

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(listOf(DataOperation.RETAINED_DATASET_OBSERVE), reporter.failures)
    }
  }

  @Test
  fun `the guest id cannot be a retained id`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "guest", subject = "subject-A", pendingErase = false)

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
  }

  @Test
  fun `a blank subject is a failure`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "dataset-a", subject = "  ", pendingErase = false)

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
  }

  @Test
  fun `a partial record is a failure`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("retained_dataset_id")] = "dataset-a" }

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
  }

  @Test
  fun `a wrongly typed value is a failure`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[intPreferencesKey("retained_dataset_id")] = 7
        it[stringPreferencesKey("retained_dataset_subject")] = "subject-A"
        it[booleanPreferencesKey("retained_dataset_guest_pending_erase")] = false
      }

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
  }

  @Test
  fun `retain refuses to overwrite an invalid record`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "NOT VALID", subject = "subject-X", pendingErase = false)

      val outcome = repository(store).retain(dataset, false)

      assertIs<DataOutcome.Failure>(outcome)
      assertEquals(
          "NOT VALID",
          store.data.first().asMap().mapKeys { it.key.name }.getValue("retained_dataset_id"),
      )
    }
  }

  @Test
  fun `a read failure is a reported failure and never an absent record`() = runTest {
    val reporter = RecordingReporter()
    val repository = RetainedDatasetRepositoryImpl(FailingStore, reporter)

    val outcome = repository.record.first()

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(listOf(DataOperation.RETAINED_DATASET_OBSERVE), reporter.failures)
  }

  @Test
  fun `write failures are reported as local errors`() = runTest {
    val reporter = RecordingReporter()
    val repository = RetainedDatasetRepositoryImpl(FailingStore, reporter)

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(repository.retain(dataset, true)).error)
    assertIs<DataOutcome.Failure>(repository.clearGuestPendingErase())
    assertIs<DataOutcome.Failure>(repository.clear())
    assertEquals(
        listOf(
            DataOperation.RETAINED_DATASET_RETAIN,
            DataOperation.RETAINED_DATASET_CLEAR_GUEST_PENDING_ERASE,
            DataOperation.RETAINED_DATASET_CLEAR,
        ),
        reporter.failures,
    )
  }

  @Test
  fun `unrelated device writes do not re-emit the record`() = runTest {
    withDeviceStore { store ->
      val emissions = mutableListOf<DataOutcome<RetainedDatasetRecord?>>()
      backgroundScope.launch { repository(store).record.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it[stringPreferencesKey("unrelated_device_key")] = "value" }
      advanceUntilIdle()

      assertEquals(
          listOf<DataOutcome<RetainedDatasetRecord?>>(DataOutcome.Success(null)),
          emissions,
      )
    }
  }

  @Test
  fun `the observer keeps running after an invalid record is repaired`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "NOT VALID", subject = "subject-A", pendingErase = false)
      val repository = repository(store)
      val emissions = mutableListOf<DataOutcome<RetainedDatasetRecord?>>()
      backgroundScope.launch { repository.record.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it.clear() }
      advanceUntilIdle()

      assertIs<DataOutcome.Failure>(emissions.first())
      assertEquals(DataOutcome.Success(null), emissions.last())
    }
  }

  @Test
  fun `the record lives in the device file only`() = runTest {
    val directory = createTempDirectory("tallybook-retained-dataset-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      repository(factory.create(PreferencesFile.DEVICE)).retain(dataset, false)

      assertTrue(factory.create(PreferencesFile.APP).data.first().asMap().isEmpty())
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  @Test
  fun `convergeTo replaces the dataset and records the former one in one edit`() = runTest {
    listOf(true, false).forEach { pending ->
      withDeviceStore { store ->
        val repository = repository(store)
        repository.retain(former, pending)
        val counting = CountingStore(store)

        assertEquals(
            DataOutcome.Success(Unit),
            RetainedDatasetRepositoryImpl(counting).convergeTo(former, dataset),
        )

        assertEquals(1, counting.updates)
        assertEquals(
            DataOutcome.Success(RetainedDatasetRecord(dataset, pending, former.id)),
            repository.record.first(),
        )
      }
    }
  }

  @Test
  fun `convergeTo again after it took effect is a no-op`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(former, true)
      repository.convergeTo(former, dataset)
      repository.clearGuestPendingErase()
      val before = store.data.first()

      assertEquals(DataOutcome.Success(Unit), repository.convergeTo(former, dataset))

      assertEquals(before, store.data.first())
      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, false, former.id)),
          repository.record.first(),
      )
    }
  }

  @Test
  fun `convergeTo fails and writes nothing for a record that does not fit`() = runTest {
    val third = Dataset.Google(DatasetId.parse("dataset-c")!!, dataset.subject)
    val foreign = Dataset.Google(DatasetId.parse("dataset-d")!!, otherSubject.subject)
    val cases =
        listOf(
            // Names neither dataset.
            Triple(third, former, dataset) to DataError.RetainedDatasetConflict::class,
            // Another subject than the pair's.
            Triple(foreign, former, dataset) to DataError.RetainedDatasetConflict::class,
            // Already names the target, but converged from another dataset.
            Triple(dataset, third, dataset) to DataError.RetainedDatasetConflict::class,
            // The pair itself spans two subjects.
            Triple(former, former, otherSubject) to DataError.InvalidInput::class,
            // Converging a dataset onto itself.
            Triple(former, former, former) to DataError.InvalidInput::class,
        )
    cases.forEach { (case, expected) ->
      val (stored, from, to) = case
      withDeviceStore { store ->
        val repository = repository(store)
        repository.retain(stored, true)
        val before = store.data.first()

        val outcome = repository.convergeTo(from, to)

        assertEquals(expected, assertIs<DataOutcome.Failure>(outcome).error::class)
        assertEquals(before, store.data.first())
      }
    }
  }

  @Test
  fun `convergeTo without a record fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      val outcome = repository(store).convergeTo(former, dataset)

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  @Test
  fun `convergeTo refuses to forget a former dataset whose cleanup is pending`() = runTest {
    val third = Dataset.Google(DatasetId.parse("dataset-c")!!, dataset.subject)
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(former, false)
      repository.convergeTo(former, dataset)
      val before = store.data.first()

      val outcome = repository.convergeTo(dataset, third)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `convergeTo refuses an invalid record`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "NOT VALID", subject = dataset.subject, pendingErase = false)
      val before = store.data.first()

      assertIs<DataOutcome.Failure>(repository(store).convergeTo(former, dataset))

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `clearConvergedFrom clears only that key`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(former, true)
      repository.convergeTo(former, dataset)

      assertEquals(DataOutcome.Success(Unit), repository.clearConvergedFrom(dataset.subject))

      assertEquals(
          DataOutcome.Success(RetainedDatasetRecord(dataset, true, null)),
          repository.record.first(),
      )
      assertEquals(DataOutcome.Success(Unit), repository.clearConvergedFrom(dataset.subject))
    }
  }

  @Test
  fun `clearConvergedFrom of another subject fails and leaves the record`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(former, false)
      repository.convergeTo(former, dataset)
      val before = store.data.first()

      val outcome = repository.clearConvergedFrom(otherSubject.subject)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `clearConvergedFrom without a record writes nothing`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).clearConvergedFrom("subject-A"))

      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  @Test
  fun `clear removes the convergence marker too`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(former, false)
      repository.convergeTo(former, dataset)

      repository.clear()

      assertTrue(store.data.first().asMap().isEmpty())
      assertEquals(DataOutcome.Success(null), repository.record.first())
    }
  }

  @Test
  fun `a stored converged-from that is not a valid former dataset is an invalid record`() =
      runTest {
        listOf("NOT VALID", "guest", dataset.id.value).forEach { stored ->
          withDeviceStore { store ->
            seed(store, id = "dataset-a", subject = "subject-A", pendingErase = false)
            store.edit { it[stringPreferencesKey("retained_dataset_converged_from")] = stored }

            assertIs<DataError.Local>(
                assertIs<DataOutcome.Failure>(repository(store).record.first()).error
            )
          }
        }
      }

  @Test
  fun `a wrongly typed converged-from and a lone converged-from are invalid records`() = runTest {
    withDeviceStore { store ->
      seed(store, id = "dataset-a", subject = "subject-A", pendingErase = false)
      store.edit { it[intPreferencesKey("retained_dataset_converged_from")] = 7 }

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("retained_dataset_converged_from")] = "dataset-b" }

      assertIs<DataOutcome.Failure>(repository(store).record.first())
    }
  }

  @Test
  fun `convergeTo write failures are reported as local errors`() = runTest {
    val reporter = RecordingReporter()
    val repository = RetainedDatasetRepositoryImpl(FailingStore, reporter)

    assertIs<DataError.Local>(
        assertIs<DataOutcome.Failure>(repository.convergeTo(former, dataset)).error
    )
    assertIs<DataOutcome.Failure>(repository.clearConvergedFrom(dataset.subject))
    assertEquals(
        listOf(
            DataOperation.RETAINED_DATASET_CONVERGE_TO,
            DataOperation.RETAINED_DATASET_CLEAR_CONVERGED_FROM,
        ),
        reporter.failures,
    )
  }

  private suspend fun seed(
      store: DataStore<Preferences>,
      id: String,
      subject: String,
      pendingErase: Boolean,
  ) {
    store.edit {
      it[stringPreferencesKey("retained_dataset_id")] = id
      it[stringPreferencesKey("retained_dataset_subject")] = subject
      it[booleanPreferencesKey("retained_dataset_guest_pending_erase")] = pendingErase
    }
  }

  private fun repository(
      store: DataStore<Preferences>,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = RetainedDatasetRepositoryImpl(store, failures)

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-retained-dataset-")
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

  private class RecordingReporter : DataFailureReporter {
    val failures = mutableListOf<DataOperation>()

    override fun onWrite(operation: DataOperation) = Unit

    override fun onFailure(operation: DataOperation, cause: Throwable) {
      failures += operation
    }
  }

  private class CountingStore(private val delegate: DataStore<Preferences>) :
      DataStore<Preferences> {
    var updates = 0

    override val data: Flow<Preferences> = delegate.data

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
      updates++
      return delegate.updateData(transform)
    }
  }

  private object FailingStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
