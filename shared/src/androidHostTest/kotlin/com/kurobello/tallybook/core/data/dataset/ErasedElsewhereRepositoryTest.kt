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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.IOException

class ErasedElsewhereRepositoryTest {
  private val a = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val a2 = Dataset.Google(DatasetId.parse("dataset-a2")!!, a.subject)
  private val b = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")

  // ---- the intent ---------------------------------------------------------------------------

  @Test
  fun `marking is one atomic edit of the record`() = runTest {
    withDeviceStore { store ->
      val counting = CountingStore(store)
      val repository = RetainedDatasetRepositoryImpl(counting)
      repository.retain(a, false)
      repository.retain(b, false)
      val before = counting.updates

      val mark = repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")

      assertEquals(DataOutcome.Success(ErasedElsewhereMark.Marked), mark)
      assertEquals(before + 1, counting.updates)
      val state = repository.current()
      assertEquals(ErasedElsewhereIntent("Pixel 8"), state.recordOf(a.subject)?.erasedElsewhere)
      assertNull(state.recordOf(b.subject)?.erasedElsewhere)
    }
  }

  @Test
  fun `a request after the record moved to a new dataset changes nothing`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.convergeTo(a, a2)
      repository.clearConvergedFrom(a.subject)
      val before = store.data.first()

      val stale = repository.markErasedElsewhere(a.subject, setOf(a.id), null)

      assertEquals(DataOutcome.Success(ErasedElsewhereMark.NotApplicable), stale)
      assertEquals(before, store.data.first())
      assertEquals(
          DataOutcome.Success(ErasedElsewhereMark.Marked),
          repository.markErasedElsewhere(a.subject, setOf(a.id, a2.id), null),
      )
    }
  }

  @Test
  fun `the former dataset of a convergence in progress is still named by a request`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.convergeTo(a, a2)

      val mark = repository.markErasedElsewhere(a.subject, setOf(a.id), null)

      assertEquals(DataOutcome.Success(ErasedElsewhereMark.Marked), mark)
    }
  }

  @Test
  fun `a marked record and a missing record refuse the request without a write`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
      val before = store.data.first()

      val marked = repository.markErasedElsewhere(a.subject, setOf(a.id), null)
      val missing = repository.markErasedElsewhere(b.subject, setOf(b.id), null)

      assertEquals(DataOutcome.Success(ErasedElsewhereMark.NotApplicable), marked)
      assertEquals(DataOutcome.Success(ErasedElsewhereMark.NotApplicable), missing)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `the same request again is a no-op and a different device keeps the first name`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")
      val before = store.data.first()

      assertEquals(
          DataOutcome.Success(ErasedElsewhereMark.Marked),
          repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8"),
      )
      assertEquals(
          DataOutcome.Success(ErasedElsewhereMark.Marked),
          repository.markErasedElsewhere(a.subject, setOf(a.id), "Galaxy"),
      )

      assertEquals(before, store.data.first())
      assertEquals("Pixel 8", repository.current().recordOf(a.subject)?.erasedElsewhere?.device)
    }
  }

  @Test
  fun `a failed write of the intent changes nothing and is reported`() = runTest {
    withDeviceStore { store ->
      RetainedDatasetRepositoryImpl(store).retain(a, false)
      val before = store.data.first()
      val reporter = RecordingReporter()
      val failing = RetainedDatasetRepositoryImpl(WriteFailingStore(store), reporter)

      val outcome = failing.markErasedElsewhere(a.subject, setOf(a.id), null)

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(listOf(DataOperation.RETAINED_DATASET_MARK_ERASED_ELSEWHERE), reporter.failures)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `the intent and the erase marker are exclusive`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), null)
      val before = store.data.first()

      val marked = repository.markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

      assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(marked).error)
      assertEquals(before, store.data.first())
      store.edit {
        it[DOCUMENT] =
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"x":{}}]}"""
      }
      assertIs<DataOutcome.Failure>(repository.state.first())
    }
  }

  @Test
  fun `a record with the intent refuses retain and convergeTo like a marked one`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), null)
      val before = store.data.first()

      listOf(repository.retain(a, false), repository.convergeTo(a, a2)).forEach {
        assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(it).error)
      }
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `the intent round trips and an old document parses without one`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[DOCUMENT] =
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":false}]}"""
      }
      val repository = RetainedDatasetRepositoryImpl(store)
      assertNull(repository.current().recordOf(a.subject)?.erasedElsewhere)

      repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")
      repository.retain(b, false)

      val stored = store.data.first()[DOCUMENT]!!
      assertTrue("\"x\":{\"n\":\"Pixel 8\"}" in stored, stored)
      assertEquals("Pixel 8", repository.current().recordOf(a.subject)?.erasedElsewhere?.device)
      assertFalse("\"x\"" in stored.substringAfter("subject-B"))
    }
  }

  @Test
  fun `an unnamed intent round trips as no device`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), null)

      assertEquals(
          ErasedElsewhereIntent(null),
          repository.current().recordOf(a.subject)?.erasedElsewhere,
      )
    }
  }

  // ---- the clear ----------------------------------------------------------------------------

  @Test
  fun `clearing for the reaction removes the record and sets the owed sign-out and the notice`() =
      runTest {
        withDeviceStore { store ->
          val repository = RetainedDatasetRepositoryImpl(store)
          repository.retain(a, false)
          repository.retain(b, false)
          repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")

          val cleared = repository.clear(a.subject, ClearAuthority.ErasedElsewhere)

          assertEquals(DataOutcome.Success(Unit), cleared)
          assertNull(repository.current().recordOf(a.subject))
          assertEquals(b, repository.current().recordOf(b.subject)?.dataset)
          assertEquals(DataOutcome.Success(a.subject), repository.signOutPending.first())
          assertEquals(
              DataOutcome.Success<ErasedElsewhereNotice?>(ErasedElsewhereNotice("Pixel 8")),
              repository.erasedElsewhereNotice.first(),
          )
        }
      }

  @Test
  fun `an unnamed device is stored as an empty notice`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), null)

      repository.clear(a.subject, ClearAuthority.ErasedElsewhere)

      assertEquals("", store.data.first()[NOTICE])
      assertEquals(
          DataOutcome.Success<ErasedElsewhereNotice?>(ErasedElsewhereNotice(null)),
          repository.erasedElsewhereNotice.first(),
      )
    }
  }

  @Test
  fun `a failed clear for the reaction leaves the record, the flag and the notice unchanged`() =
      runTest {
        withDeviceStore { store ->
          val repository = RetainedDatasetRepositoryImpl(store)
          repository.retain(a, false)
          repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")
          val before = store.data.first()

          val outcome =
              RetainedDatasetRepositoryImpl(WriteFailingStore(store))
                  .clear(a.subject, ClearAuthority.ErasedElsewhere)

          assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
          assertEquals(before, store.data.first())
          assertEquals(DataOutcome.Success(null), repository.signOutPending.first())
          assertEquals(DataOutcome.Success(null), repository.erasedElsewhereNotice.first())
        }
      }

  @Test
  fun `the reaction clear fails without an intent and every other authority fails with one`() =
      runTest {
        withDeviceStore { store ->
          val repository = RetainedDatasetRepositoryImpl(store)
          repository.retain(a, false)
          repository.retain(b, false)
          repository.markErasedElsewhere(b.subject, setOf(b.id), "Pixel 8")
          val before = store.data.first()

          listOf(
                  repository.clear(a.subject, ClearAuthority.ErasedElsewhere),
                  repository.clear("subject-missing", ClearAuthority.ErasedElsewhere),
                  repository.clear(b.subject, ClearAuthority.LocalErase),
                  repository.clear(b.subject, ClearAuthority.ErasureCompleted),
              )
              .forEach {
                assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(it).error)
              }

          assertEquals(before, store.data.first())
          assertEquals(DataOutcome.Success(null), repository.signOutPending.first())
          assertEquals(DataOutcome.Success(null), repository.erasedElsewhereNotice.first())
        }
      }

  @Test
  fun `the other authorities never set the notice`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.retain(b, false)
      repository.markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

      repository.clear(b.subject, ClearAuthority.LocalErase)
      repository.clear(a.subject, ClearAuthority.ErasureCompleted)

      assertEquals(DataOutcome.Success(a.subject), repository.signOutPending.first())
      assertEquals(DataOutcome.Success(null), repository.erasedElsewhereNotice.first())
      assertFalse(
          "retained_erased_elsewhere_notice" in store.data.first().asMap().keys.map { it.name }
      )
    }
  }

  @Test
  fun `acknowledging clears exactly the notice`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")
      repository.clear(a.subject, ClearAuthority.ErasedElsewhere)
      store.edit { it[intPreferencesKey("unrelated")] = 7 }

      assertEquals(DataOutcome.Success(Unit), repository.acknowledgeErasedElsewhere())

      assertEquals(DataOutcome.Success(null), repository.erasedElsewhereNotice.first())
      assertEquals(DataOutcome.Success(a.subject), repository.signOutPending.first())
      assertEquals(7, store.data.first()[intPreferencesKey("unrelated")])
      assertEquals(DataOutcome.Success(Unit), repository.acknowledgeErasedElsewhere())
    }
  }

  @Test
  fun `a second reaction overwrites the notice`() = runTest {
    withDeviceStore { store ->
      val repository = RetainedDatasetRepositoryImpl(store)
      repository.retain(a, false)
      repository.markErasedElsewhere(a.subject, setOf(a.id), "Pixel 8")
      repository.clear(a.subject, ClearAuthority.ErasedElsewhere)
      repository.retain(b, false)
      repository.markErasedElsewhere(b.subject, setOf(b.id), "Galaxy")

      repository.clear(b.subject, ClearAuthority.ErasedElsewhere)

      assertEquals(
          DataOutcome.Success<ErasedElsewhereNotice?>(ErasedElsewhereNotice("Galaxy")),
          repository.erasedElsewhereNotice.first(),
      )
      assertEquals(DataOutcome.Success(b.subject), repository.signOutPending.first())
    }
  }

  @Test
  fun `an unreadable or wrongly typed notice is a failure never none`() = runTest {
    withDeviceStore { store ->
      assertIs<DataOutcome.Failure>(
          RetainedDatasetRepositoryImpl(FailingStore).erasedElsewhereNotice.first()
      )
      store.edit { it[intPreferencesKey("retained_erased_elsewhere_notice")] = 1 }

      assertIs<DataOutcome.Failure>(
          RetainedDatasetRepositoryImpl(store).erasedElsewhereNotice.first()
      )
    }
  }

  @Test
  fun `the notice lives outside the document and survives its failure`() = runTest {
    withDeviceStore { store ->
      store.edit { it[DOCUMENT] = "garbage" }
      store.edit { it[NOTICE] = "Pixel 8" }

      assertEquals(
          DataOutcome.Success<ErasedElsewhereNotice?>(ErasedElsewhereNotice("Pixel 8")),
          RetainedDatasetRepositoryImpl(store).erasedElsewhereNotice.first(),
      )
    }
  }

  // ---- privacy ------------------------------------------------------------------------------

  @Test
  fun `no printed form carries the device name`() {
    val intent = ErasedElsewhereIntent("Pixel 8 of Maria")
    val notice = ErasedElsewhereNotice("Pixel 8 of Maria")
    val record = RetainedRecord(a, GuestClaim.None, erasedElsewhere = intent)
    val selection = StartupSelection.FinishErasedElsewhere(record)

    listOf(intent.toString(), notice.toString(), record.toString(), selection.toString()).forEach {
      assertFalse("Pixel" in it || "Maria" in it, it)
    }
    assertFalse(a.id.value in selection.toString())
  }

  // ---- support ------------------------------------------------------------------------------

  private suspend fun RetainedDatasetRepository.current(): RetainedState =
      (state.first() as DataOutcome.Success).data

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-erased-elsewhere-")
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
      private set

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
    override val data: Flow<Preferences> =
        kotlinx.coroutines.flow.flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }

  private companion object {
    val DOCUMENT = stringPreferencesKey("retained_datasets")
    val NOTICE = stringPreferencesKey("retained_erased_elsewhere_notice")
  }
}
