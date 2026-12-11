package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RetainedDatasetRepositoryTest {
  private val a = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val aFormer = Dataset.Google(DatasetId.parse("dataset-f")!!, a.subject)
  private val b = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")

  // ---- store -------------------------------------------------------------------------------

  @Test
  fun `an absent store reads as no records`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(RetainedState.Empty), repository(store).state.first())
      assertEquals(DataOutcome.Success(null), repository(store).record(a.subject).first())
    }
  }

  @Test
  fun `two retained records survive a recreated repository and are read by subject`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).retain(a, false))
      assertEquals(DataOutcome.Success(Unit), repository(store).retain(b, false))

      assertEquals(
          DataOutcome.Success(
              RetainedState(
                  listOf(
                      RetainedRecord(a, GuestClaim.None),
                      RetainedRecord(b, GuestClaim.None),
                  )
              )
          ),
          repository(store).state.first(),
      )
      assertEquals(
          DataOutcome.Success<RetainedRecord?>(RetainedRecord(a, GuestClaim.None)),
          repository(store).record(a.subject).first(),
      )
    }
  }

  @Test
  fun `the document is one versioned string under one key`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, true)

      val stored = store.data.first().asMap().mapKeys { it.key.name }
      assertEquals(setOf("retained_datasets"), stored.keys)
      assertEquals(
          """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"moved","e":false}]}""",
          stored.getValue("retained_datasets"),
      )
    }
  }

  @Test
  fun `every invariant is rejected on read`() = runTest {
    val record = """{"s":"subject-A","d":"dataset-a","g":"absent","e":false}"""
    val invalid =
        mapOf(
            "garbage" to "not json",
            "unknown version" to """{"v":3,"records":[]}""",
            "unknown field" to """{"v":2,"records":[],"extra":1}""",
            "duplicate subject" to
                """{"v":2,"records":[$record,{"s":"subject-A","d":"dataset-b","g":"absent","e":false}]}""",
            "duplicate dataset" to
                """{"v":2,"records":[$record,{"s":"subject-B","d":"dataset-a","g":"absent","e":false}]}""",
            "converged from the own dataset" to
                """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","c":"dataset-a","e":false}]}""",
            "converged from another dataset" to
                """{"v":2,"records":[$record,{"s":"subject-B","d":"dataset-b","g":"absent","c":"dataset-a","e":false}]}""",
            "two claims" to
                """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"moved","e":false},{"s":"subject-B","d":"dataset-b","g":"moved","e":false}]}""",
            "invalid dataset ID" to
                """{"v":2,"records":[{"s":"subject-A","d":"NOT VALID","g":"absent","e":false}]}""",
            "guest dataset ID" to
                """{"v":2,"records":[{"s":"subject-A","d":"guest","g":"absent","e":false}]}""",
            "blank subject" to
                """{"v":2,"records":[{"s":" ","d":"dataset-a","g":"absent","e":false}]}""",
            "invalid former ID" to
                """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","c":"guest","e":false}]}""",
            "unknown claim" to
                """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"other","e":false}]}""",
        )
    invalid.forEach { (name, document) ->
      withDeviceStore { store ->
        store.edit { it[DOCUMENT] = document }

        val outcome = repository(store).state.first()

        assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error, name)
      }
    }
  }

  @Test
  fun `a wrongly typed document is a failure`() = runTest {
    withDeviceStore { store ->
      store.edit { it[intPreferencesKey("retained_datasets")] = 7 }

      assertIs<DataOutcome.Failure>(repository(store).state.first())
    }
  }

  @Test
  fun `a state that breaks an invariant reports it`() {
    val first = RetainedRecord(a, GuestClaim.None)
    val second = RetainedRecord(b, GuestClaim.None)
    val sameSubject = RetainedRecord(Dataset.Google(b.id, a.subject), GuestClaim.None)
    val reusedId = RetainedRecord(Dataset.Google(a.id, b.subject), GuestClaim.None)
    val reusedFormer = RetainedRecord(b, GuestClaim.None, convergedFrom = a.id)
    val claimedA = RetainedRecord(a, GuestClaim.Moved)
    val claimedB = RetainedRecord(b, GuestClaim.Moved)
    val invalid =
        listOf(
            RetainedState(listOf(first, sameSubject)),
            RetainedState(listOf(first, reusedId)),
            RetainedState(listOf(first, reusedFormer)),
            RetainedState(listOf(claimedA, claimedB)),
        )
    invalid.forEach { assertNotNull(it.violation()) }
    assertNull(RetainedState(listOf(claimedA, second)).violation())
  }

  @Test
  fun `an operation on an invalid store fails and leaves the document`() = runTest {
    withDeviceStore { store ->
      val garbage = """{"v":2,"records":[{"s":"subject-A"}]}"""
      store.edit { it[DOCUMENT] = garbage }
      val repository = repository(store)

      listOf(
              repository.retain(b, false),
              repository.markGuestPendingErase(a.subject),
              repository.clearGuestPendingErase(a.subject),
              repository.convergeTo(a, aFormer),
              repository.clearConvergedFrom(a.subject),
              repository.clear(a.subject, ClearAuthority.LocalErase),
          )
          .forEach { assertIs<DataOutcome.Failure>(it) }

      assertEquals(garbage, store.data.first()[DOCUMENT])
    }
  }

  @Test
  fun `unrelated device writes do not re-emit the state`() = runTest {
    withDeviceStore { store ->
      val emissions = mutableListOf<DataOutcome<RetainedState>>()
      backgroundScope.launch { repository(store).state.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it[stringPreferencesKey("unrelated_device_key")] = "value" }
      advanceUntilIdle()

      assertEquals(
          listOf<DataOutcome<RetainedState>>(DataOutcome.Success(RetainedState.Empty)),
          emissions,
      )
    }
  }

  @Test
  fun `the observer keeps running after an invalid document is repaired`() = runTest {
    withDeviceStore { store ->
      store.edit { it[DOCUMENT] = "garbage" }
      val emissions = mutableListOf<DataOutcome<RetainedState>>()
      backgroundScope.launch { repository(store).state.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it.clear() }
      advanceUntilIdle()

      assertIs<DataOutcome.Failure>(emissions.first())
      assertEquals(DataOutcome.Success(RetainedState.Empty), emissions.last())
    }
  }

  @Test
  fun `a read failure is a reported failure and never an empty store`() = runTest {
    val reporter = RecordingReporter()
    val repository = RetainedDatasetRepositoryImpl(FailingStore, reporter)

    val outcome = repository.state.first()

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(listOf(DataOperation.RETAINED_DATASET_OBSERVE), reporter.failures)
  }

  @Test
  fun `an invalid document is reported once per read`() = runTest {
    withDeviceStore { store ->
      val reporter = RecordingReporter()
      store.edit { it[DOCUMENT] = "garbage" }

      repository(store, reporter).state.first()

      assertEquals(listOf(DataOperation.RETAINED_DATASET_OBSERVE), reporter.failures)
    }
  }

  @Test
  fun `write failures are reported as local errors and leave the previous document`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, true)
      val before = store.data.first()
      val reporter = RecordingReporter()
      val failing = RetainedDatasetRepositoryImpl(WriteFailingStore(store), reporter)

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(failing.retain(b, false)).error)
      assertIs<DataOutcome.Failure>(failing.markGuestPendingErase(a.subject))
      assertIs<DataOutcome.Failure>(failing.clearGuestPendingErase(a.subject))
      assertIs<DataOutcome.Failure>(failing.convergeTo(a, aFormer))
      assertIs<DataOutcome.Failure>(failing.clearConvergedFrom(a.subject))
      assertIs<DataOutcome.Failure>(failing.clear(a.subject, ClearAuthority.LocalErase))

      assertEquals(
          listOf(
              DataOperation.RETAINED_DATASET_RETAIN,
              DataOperation.RETAINED_DATASET_MARK_GUEST_PENDING_ERASE,
              DataOperation.RETAINED_DATASET_CLEAR_GUEST_PENDING_ERASE,
              DataOperation.RETAINED_DATASET_CONVERGE_TO,
              DataOperation.RETAINED_DATASET_CLEAR_CONVERGED_FROM,
              DataOperation.RETAINED_DATASET_CLEAR,
          ),
          reporter.failures,
      )
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `every operation is a single edit`() = runTest {
    withDeviceStore { store ->
      val counting = CountingStore(store)
      val repository = RetainedDatasetRepositoryImpl(counting)
      val operations: List<suspend () -> DataOutcome<Unit>> =
          listOf(
              { repository.retain(a, false) },
              { repository.markGuestPendingErase(a.subject) },
              { repository.clearGuestPendingErase(a.subject) },
              { repository.convergeTo(a, aFormer) },
              { repository.clearConvergedFrom(a.subject) },
              { repository.retain(b, false) },
              { repository.clear(b.subject, ClearAuthority.LocalErase) },
          )

      operations.forEach { operation ->
        val before = counting.updates

        assertEquals(DataOutcome.Success(Unit), operation())

        assertEquals(before + 1, counting.updates)
      }
    }
  }

  @Test
  fun `the store lives in the device file only`() = runTest {
    val directory = createTempDirectory("tallybook-retained-dataset-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      repository(factory.create(PreferencesFile.DEVICE)).retain(a, false)

      assertTrue(factory.create(PreferencesFile.APP).data.first().asMap().isEmpty())
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  @Test
  fun `clear leaves unrelated device keys alone and an emptied store drops its key`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("account_link_mode")] = "guest" }
      val repository = repository(store)
      repository.retain(a, false)

      repository.clear(a.subject, ClearAuthority.LocalErase)

      assertEquals(
          mapOf("account_link_mode" to "guest"),
          store.data.first().asMap().mapKeys { it.key.name },
      )
    }
  }

  // ---- retain ------------------------------------------------------------------------------

  @Test
  fun `retaining the same subject and id again leaves the flags alone`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, false)
      repository.markGuestPendingErase(a.subject)
      repository.convergeTo(aFormer, a)
      val before = store.data.first()

      assertEquals(DataOutcome.Success(Unit), repository.retain(a, true))

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `a repeated retain of a stored dataset writes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, false)
      repository.retain(b, false)
      val before = store.data.first()

      assertEquals(DataOutcome.Success(Unit), repository.retain(a, false))
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `the same subject with another id is refused`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, false)
      val before = store.data.first()

      val outcome = repository.retain(Dataset.Google(b.id, a.subject), false)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `an id that another record uses is refused as a dataset and as a former dataset`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, false)
      repository.convergeTo(a, aFormer)
      val before = store.data.first()

      val ofDataset = repository.retain(Dataset.Google(aFormer.id, b.subject), false)
      val ofFormer = repository.retain(Dataset.Google(a.id, b.subject), false)

      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(ofDataset).error)
      assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(ofFormer).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `a claim held by another subject refuses every way of claiming and clearing it allows it`() =
      runTest {
        withDeviceStore { store ->
          val repository = repository(store)
          repository.retain(a, true)
          repository.retain(b, false)
          val before = store.data.first()

          assertConflict(
              repository.retain(Dataset.Google(DatasetId.parse("dataset-c")!!, "subject-C"), true)
          )
          assertConflict(repository.markGuestPendingErase(b.subject))
          assertEquals(before, store.data.first())

          assertEquals(DataOutcome.Success(Unit), repository.clearGuestPendingErase(a.subject))
          assertEquals(DataOutcome.Success(Unit), repository.markGuestPendingErase(b.subject))
          assertEquals(GuestClaim.Moved, repository.current().recordOf(b.subject)?.guestClaim)
          assertEquals(GuestClaim.None, repository.current().recordOf(a.subject)?.guestClaim)
        }
      }

  @Test
  fun `a record without the claim is retained while another subject holds it`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, true)

      assertEquals(DataOutcome.Success(Unit), repository.retain(b, false))

      assertEquals(GuestClaim.Moved, repository.current().recordOf(a.subject)?.guestClaim)
    }
  }

  // ---- claim -------------------------------------------------------------------------------

  @Test
  fun `the claim round trips as moved and none`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, false)

      repository.markGuestPendingErase(a.subject)
      assertEquals(GuestClaim.Moved, repository.current().recordOf(a.subject)?.guestClaim)
      repository.clearGuestPendingErase(a.subject)
      assertEquals(GuestClaim.None, repository.current().recordOf(a.subject)?.guestClaim)
    }
  }

  @Test
  fun `releasing a claim is one edit that changes nothing else`() = runTest {
    withDeviceStore { store ->
      val counting = CountingStore(store)
      val repository = RetainedDatasetRepositoryImpl(counting)
      repository.retain(aFormer, true)
      repository.convergeTo(aFormer, a)
      repository.markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
      repository.retain(b, false)
      val before = repository.current()
      val updates = counting.updates

      assertEquals(DataOutcome.Success(Unit), repository.clearGuestPendingErase(a.subject))

      assertEquals(updates + 1, counting.updates)
      val after = repository.current()
      assertEquals(
          before.recordOf(a.subject)?.copy(guestClaim = GuestClaim.None),
          after.recordOf(a.subject),
      )
      assertEquals(before.recordOf(b.subject), after.recordOf(b.subject))
      assertEquals(before.records.size, after.records.size)
    }
  }

  @Test
  fun `marking a claim without a record fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)

      assertIs<DataError.InvalidInput>(
          assertIs<DataOutcome.Failure>(repository.markGuestPendingErase(a.subject)).error
      )
      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  @Test
  fun `clearing a claim without a record writes nothing`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).clearGuestPendingErase(a.subject))

      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  // ---- convergence -------------------------------------------------------------------------

  @Test
  fun `convergeTo replaces the dataset and records the former one, keeping the flags`() = runTest {
    GuestClaim.entries.forEach { claim ->
      withDeviceStore { store ->
        val repository = repository(store)
        repository.retain(aFormer, false)
        if (claim == GuestClaim.Moved) repository.markGuestPendingErase(a.subject)

        assertEquals(DataOutcome.Success(Unit), repository.convergeTo(aFormer, a))

        assertEquals(
            RetainedRecord(a, claim, convergedFrom = aFormer.id),
            repository.current().recordOf(a.subject),
        )
      }
    }
  }

  @Test
  fun `convergeTo again after it took effect is a no-op`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, true)
      repository.convergeTo(aFormer, a)
      val before = store.data.first()

      assertEquals(DataOutcome.Success(Unit), repository.convergeTo(aFormer, a))

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `convergeTo touches only its subject`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, false)
      repository.retain(b, false)
      val untouched = repository.current().recordOf(b.subject)

      assertEquals(DataOutcome.Success(Unit), repository.convergeTo(aFormer, a))

      assertEquals(untouched, repository.current().recordOf(b.subject))
      assertEquals(a, repository.current().recordOf(a.subject)?.dataset)
    }
  }

  @Test
  fun `convergeTo refuses a target that another record uses`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, false)
      repository.retain(Dataset.Google(a.id, b.subject), false)
      val before = store.data.first()

      assertConflict(repository.convergeTo(aFormer, a))

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `convergeTo fails and writes nothing for a record that does not fit`() = runTest {
    val third = Dataset.Google(DatasetId.parse("dataset-c")!!, a.subject)
    val cases =
        listOf(
            // Names neither dataset.
            Triple(third, aFormer, a) to DataError.RetainedDatasetConflict::class,
            // Already names the target, but converged from another dataset.
            Triple(a, third, a) to DataError.RetainedDatasetConflict::class,
            // The pair itself spans two subjects.
            Triple(aFormer, aFormer, b) to DataError.InvalidInput::class,
            // Converging a dataset onto itself.
            Triple(aFormer, aFormer, aFormer) to DataError.InvalidInput::class,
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
  fun `convergeTo without a record of that subject fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(b, false)
      val before = store.data.first()

      val outcome = repository.convergeTo(aFormer, a)

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `convergeTo refuses to forget a former dataset whose cleanup is pending`() = runTest {
    val third = Dataset.Google(DatasetId.parse("dataset-c")!!, a.subject)
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, false)
      repository.convergeTo(aFormer, a)
      val before = store.data.first()

      assertConflict(repository.convergeTo(a, third))

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `clearConvergedFrom clears only that field of that subject`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(aFormer, true)
      repository.convergeTo(aFormer, a)
      repository.retain(b, false)
      val untouched = repository.current().recordOf(b.subject)

      assertEquals(DataOutcome.Success(Unit), repository.clearConvergedFrom(a.subject))

      assertEquals(RetainedRecord(a, GuestClaim.Moved), repository.current().recordOf(a.subject))
      assertEquals(untouched, repository.current().recordOf(b.subject))
      assertEquals(DataOutcome.Success(Unit), repository.clearConvergedFrom(a.subject))
    }
  }

  @Test
  fun `clearConvergedFrom without a record writes nothing`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).clearConvergedFrom(a.subject))

      assertTrue(store.data.first().asMap().isEmpty())
    }
  }

  // ---- clear -------------------------------------------------------------------------------

  @Test
  fun `clear removes that record only`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, true)
      repository.retain(b, false)
      val untouched = repository.current().recordOf(b.subject)

      assertEquals(
          DataOutcome.Success(Unit),
          repository.clear(a.subject, ClearAuthority.LocalErase),
      )

      assertEquals(listOf(untouched), repository.current().records)

      repository.clear(b.subject, ClearAuthority.LocalErase)
      assertEquals(RetainedState.Empty, repository.current())
    }
  }

  @Test
  fun `clear of an unknown subject writes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, false)
      val before = store.data.first()

      assertEquals(
          DataOutcome.Success(Unit),
          repository.clear(b.subject, ClearAuthority.LocalErase),
      )

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `a cleared slot can be retained again by another subject`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.retain(a, true)
      repository.clear(a.subject, ClearAuthority.LocalErase)

      assertEquals(DataOutcome.Success(Unit), repository.retain(b, true))
    }
  }

  // ---- erase marker ------------------------------------------------------------------------

  @Test
  fun `a document with the erase marker round trips`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[DOCUMENT] =
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["0a1b2c3d-4e5f"],"m":"marker-test"}}]}"""
      }

      assertEquals(
          RetainedRecord(a, GuestClaim.None, googleErasePending = TEST_ERASE_PLAN),
          repository(store).current().recordOf(a.subject),
      )
      assertTrue(repository(store).current().recordOf(a.subject)?.googleErasePending != null)
    }
  }

  // ---- support -----------------------------------------------------------------------------

  private fun assertConflict(outcome: DataOutcome<Unit>) {
    assertIs<DataError.RetainedDatasetConflict>(assertIs<DataOutcome.Failure>(outcome).error)
  }

  private suspend fun RetainedDatasetRepository.current(): RetainedState =
      (state.first() as DataOutcome.Success).data

  private fun Preferences.keyNames(): Set<String> = asMap().keys.map { it.name }.toSet()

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

  private class WriteFailingStore(private val delegate: DataStore<Preferences>) :
      DataStore<Preferences> {
    override val data: Flow<Preferences> = delegate.data

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private object FailingStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }

  private companion object {
    val DOCUMENT = stringPreferencesKey("retained_datasets")
  }
}
