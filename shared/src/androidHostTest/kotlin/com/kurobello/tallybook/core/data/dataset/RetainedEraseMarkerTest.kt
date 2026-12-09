package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.model.DataError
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.IOException

class RetainedEraseMarkerTest {
  private val a = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val aFormer = Dataset.Google(DatasetId.parse("dataset-f")!!, a.subject)
  private val b = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")

  // ---- marker ------------------------------------------------------------------------------

  @Test
  fun `every record is unmarked by default`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[DOCUMENT] =
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":false},""" +
                """{"s":"subject-B","d":"dataset-b","g":"absent","e":false}],"last":"subject-B"}"""
      }
      assertTrue(repository(store).current().records.none { it.googleErasePending })

      repository(store).clear(a.subject, ClearAuthority.LocalErase)
      repository(store).retain(a, false)

      assertTrue(repository(store).current().records.none { it.googleErasePending })
    }
  }

  @Test
  fun `marking one record leaves the other unmarked and is idempotent`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).retain(b, false)

      assertEquals(DataOutcome.Success(Unit), repository(store).markGoogleErasePending(a.subject))
      assertEquals(DataOutcome.Success(Unit), repository(store).markGoogleErasePending(a.subject))

      val state = repository(store).current()
      assertTrue(state.recordOf(a.subject)!!.googleErasePending)
      assertFalse(state.recordOf(b.subject)!!.googleErasePending)
      assertEquals(2, state.records.size)
    }
  }

  @Test
  fun `marking without a record fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(b, false)
      val before = store.data.first()

      val outcome = repository(store).markGoogleErasePending(a.subject)

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `a marked record refuses retain and convergeTo and keeps its state`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject)
      val before = store.data.first()

      listOf(
              repository(store).retain(a, false),
              repository(store).retain(a, true),
              repository(store).convergeTo(a, aFormer),
          )
          .forEach {
            assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(it).error)
          }

      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `convergeTo clearConvergedFrom and the flag edits preserve the marker`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).retain(b, false)
      repository(store).convergeTo(a, aFormer)
      assertFalse(repository(store).current().recordOf(a.subject)!!.googleErasePending)
      repository(store).markGoogleErasePending(a.subject)

      val edits: List<suspend () -> DataOutcome<Unit>> =
          listOf(
              { repository(store).clearConvergedFrom(a.subject) },
              { repository(store).markGuestPendingErase(a.subject) },
              { repository(store).markGuestDiverged(a.subject) },
              { repository(store).clearGuestPendingErase(a.subject) },
              { repository(store).setLastActive(b.subject) },
              { repository(store).setLastActive(null) },
          )
      edits.forEach {
        assertEquals(DataOutcome.Success(Unit), it())
        assertTrue(repository(store).current().recordOf(a.subject)!!.googleErasePending)
      }
    }
  }

  // ---- clear authority ---------------------------------------------------------------------

  @Test
  fun `without the marker every authority clears`() = runTest {
    ClearAuthority.entries.forEach { authority ->
      withDeviceStore { store ->
        repository(store).retain(a, false)

        assertEquals(DataOutcome.Success(Unit), repository(store).clear(a.subject, authority))

        assertNull(repository(store).current().recordOf(a.subject))
      }
    }
  }

  @Test
  fun `a marked record is cleared only by the completed erasure`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).retain(b, false)
      repository(store).markGoogleErasePending(a.subject)
      val before = store.data.first()

      val refused = repository(store).clear(a.subject, ClearAuthority.LocalErase)

      assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(refused).error)
      assertEquals(before, store.data.first())

      assertEquals(
          DataOutcome.Success(Unit),
          repository(store).clear(a.subject, ClearAuthority.ErasureCompleted),
      )
      val state = repository(store).current()
      assertNull(state.recordOf(a.subject))
      assertEquals(listOf(RetainedRecord(b, GuestClaim.None)), state.records)
    }
  }

  @Test
  fun `clearing for the completed erasure records the owed sign-out in the same write`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject)
      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())

      repository(store).clear(a.subject, ClearAuthority.ErasureCompleted)

      assertEquals(DataOutcome.Success(a.subject), repository(store).signOutPending.first())
      assertNull(repository(store).current().recordOf(a.subject))
    }
  }

  @Test
  fun `a refused clear and a local clear never set the owed sign-out`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).retain(b, false)
      repository(store).markGoogleErasePending(a.subject)

      repository(store).clear(a.subject, ClearAuthority.LocalErase)
      repository(store).clear(b.subject, ClearAuthority.LocalErase)

      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
    }
  }

  @Test
  fun `a failed write leaves the record and the owed sign-out unchanged`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject)
      val before = store.data.first()
      val failing = RetainedDatasetRepositoryImpl(WriteFailingStore(store))

      val outcome = failing.clear(a.subject, ClearAuthority.ErasureCompleted)

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
      assertTrue(repository(store).current().recordOf(a.subject)!!.googleErasePending)
    }
  }

  @Test
  fun `clearing the owed sign-out succeeds with or without one and keeps other keys`() = runTest {
    withDeviceStore { store ->
      store.edit { it[intPreferencesKey("unrelated")] = 7 }
      repository(store).retain(a, false)
      assertEquals(DataOutcome.Success(Unit), repository(store).clearSignOutPending())
      repository(store).clear(a.subject, ClearAuthority.ErasureCompleted)

      assertEquals(DataOutcome.Success(Unit), repository(store).clearSignOutPending())

      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
      assertEquals(7, store.data.first()[intPreferencesKey("unrelated")])
    }
  }

  @Test
  fun `an unreadable or invalid owed sign-out is a failure never none`() = runTest {
    withDeviceStore { store ->
      assertIs<DataOutcome.Failure>(
          RetainedDatasetRepositoryImpl(FailingStore).signOutPending.first()
      )

      store.edit { it[stringPreferencesKey("retained_sign_out_pending")] = " " }
      assertIs<DataOutcome.Failure>(repository(store).signOutPending.first())
    }
    withDeviceStore { store ->
      store.edit { it[intPreferencesKey("retained_sign_out_pending")] = 1 }

      assertIs<DataOutcome.Failure>(repository(store).signOutPending.first())
    }
  }

  @Test
  fun `the owed sign-out lives outside the document and survives its failure`() = runTest {
    withDeviceStore { store ->
      store.edit { it[DOCUMENT] = "garbage" }
      store.edit { it[stringPreferencesKey("retained_sign_out_pending")] = a.subject }

      assertEquals(DataOutcome.Success(a.subject), repository(store).signOutPending.first())
      assertIs<DataOutcome.Failure>(repository(store).state.first())
    }
  }

  // ---- support -----------------------------------------------------------------------------

  private suspend fun RetainedDatasetRepository.current(): RetainedState =
      (state.first() as DataOutcome.Success).data

  private fun repository(store: DataStore<Preferences>) = RetainedDatasetRepositoryImpl(store)

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-erase-marker-")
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
