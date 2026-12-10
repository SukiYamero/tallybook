package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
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
      assertTrue(repository(store).current().records.none { it.googleErasePending != null })

      repository(store).clear(a.subject, ClearAuthority.LocalErase)
      repository(store).retain(a, false)

      assertTrue(repository(store).current().records.none { it.googleErasePending != null })
    }
  }

  @Test
  fun `marking one record leaves the other unmarked and is idempotent`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).retain(b, false)

      assertEquals(
          DataOutcome.Success(Unit),
          repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN),
      )
      assertEquals(
          DataOutcome.Success(Unit),
          repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN),
      )

      val state = repository(store).current()
      assertTrue(state.recordOf(a.subject)!!.googleErasePending != null)
      assertFalse(state.recordOf(b.subject)!!.googleErasePending != null)
      assertEquals(2, state.records.size)
    }
  }

  @Test
  fun `marking without a record fails and writes nothing`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(b, false)
      val before = store.data.first()

      val outcome = repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  @Test
  fun `a marked record refuses retain and convergeTo and keeps its state`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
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
      assertFalse(repository(store).current().recordOf(a.subject)!!.googleErasePending != null)
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

      val edits: List<suspend () -> DataOutcome<Unit>> =
          listOf(
              { repository(store).clearConvergedFrom(a.subject) },
              { repository(store).markGuestPendingErase(a.subject) },
              { repository(store).clearGuestPendingErase(a.subject) },
          )
      edits.forEach {
        assertEquals(DataOutcome.Success(Unit), it())
        assertTrue(repository(store).current().recordOf(a.subject)!!.googleErasePending != null)
      }
    }
  }

  // ---- clear authority ---------------------------------------------------------------------

  @Test
  fun `without the marker every authority clears`() = runTest {
    // The reaction's authority clears only a record that carries its own intent.
    (ClearAuthority.entries - ClearAuthority.ErasedElsewhere).forEach { authority ->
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
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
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
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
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
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

      repository(store).clear(a.subject, ClearAuthority.LocalErase)
      repository(store).clear(b.subject, ClearAuthority.LocalErase)

      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
    }
  }

  @Test
  fun `a failed write leaves the record and the owed sign-out unchanged`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
      val before = store.data.first()
      val failing = RetainedDatasetRepositoryImpl(WriteFailingStore(store))

      val outcome = failing.clear(a.subject, ClearAuthority.ErasureCompleted)

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
      assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
      assertTrue(repository(store).current().recordOf(a.subject)!!.googleErasePending != null)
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

  // ---- the persisted plan ------------------------------------------------------------------

  @Test
  fun `the plan is stored with the marker in one edit and read back whole`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      val plan = testErasePlan(setOf(a.id, aFormer.id), markerFileId = "marker-1")

      assertEquals(
          DataOutcome.Success(Unit),
          repository(store).markGoogleErasePending(a.subject, plan),
      )

      val stored = store.data.first()[DOCUMENT]!!
      assertTrue(""""p":{"i":["dataset-a","dataset-f"],"m":"marker-1"}""" in stored, stored)
      assertEquals(plan, repository(store).current().recordOf(a.subject)?.googleErasePending)
    }
  }

  @Test
  fun `a second plan never replaces the frozen one`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      val first = testErasePlan(setOf(a.id), markerFileId = "marker-1")
      repository(store).markGoogleErasePending(a.subject, first)
      val before = store.data.first()

      val outcome =
          repository(store)
              .markGoogleErasePending(a.subject, testErasePlan(setOf(a.id, b.id), "marker-2"))

      assertEquals(DataOutcome.Success(Unit), outcome)
      assertEquals(before, store.data.first())
      assertEquals(first, repository(store).current().recordOf(a.subject)?.googleErasePending)
    }
  }

  @Test
  fun `the earlier-named ids and the room flag are stored in the plan and read back`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      val plan =
          ErasePlan(setOf(a.id), "marker-1", namedBefore = setOf(DatasetId.parse("dataset-x")!!))
      repository(store).markGoogleErasePending(a.subject, plan)

      assertEquals(DataOutcome.Success(Unit), repository(store).markEraseRoomFreed(a.subject))
      assertEquals(DataOutcome.Success(Unit), repository(store).markEraseRoomFreed(a.subject))

      val stored = store.data.first()[DOCUMENT]!!
      assertTrue(""""p":{"i":["dataset-a"],"m":"marker-1","n":["dataset-x"],"f":true}""" in stored)
      assertEquals(
          plan.copy(roomFreed = true),
          repository(store).current().recordOf(a.subject)?.googleErasePending,
      )
    }
  }

  @Test
  fun `a plan stored without the flag reads as room not freed`() = runTest {
    withDeviceStore { store ->
      store.edit {
        it[DOCUMENT] =
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["dataset-a"],"m":"marker-1"}}]}"""
      }

      val plan = repository(store).current().recordOf(a.subject)?.googleErasePending

      assertEquals(ErasePlan(setOf(a.id), "marker-1"), plan)
      assertFalse(plan!!.roomFreed)
    }
  }

  @Test
  fun `room is only marked on a record with a pending erase`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)

      val outcome = repository(store).markEraseRoomFreed(a.subject)

      assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
      assertNull(repository(store).current().recordOf(a.subject)?.googleErasePending)
    }
  }

  @Test
  fun `a marker without its plan, or a plan without its marker, is an invalid store`() = runTest {
    val documents =
        listOf(
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":false,""" +
                """"p":{"i":["dataset-a"],"m":"marker-1"}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":[],"m":"marker-1"}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["guest"],"m":"marker-1"}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["dataset-a","dataset-a"],"m":"marker-1"}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["dataset-a"],"m":" "}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["dataset-a"],"m":"marker-1","n":["dataset-a"]}}]}""",
            """{"v":2,"records":[{"s":"subject-A","d":"dataset-a","g":"absent","e":true,""" +
                """"p":{"i":["dataset-a"],"m":"marker-1","n":["guest"]}}]}""",
        )
    documents.forEach { document ->
      withDeviceStore { store ->
        store.edit { it[DOCUMENT] = document }

        assertIs<DataOutcome.Failure>(repository(store).state.first(), document)
      }
    }
  }

  // ---- the silent completion ---------------------------------------------------------------

  @Test
  fun `clearing a silent completion lands the link as a guest and keeps a notice for the account`() =
      runTest {
        withDeviceStore { store ->
          link(store).connectDrive(GoogleAccount(a.subject, "a@example.com", null))
          repository(store).retain(a, false)
          repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)

          val outcome = repository(store).clear(a.subject, ClearAuthority.ErasureCompletedSilently)

          assertEquals(DataOutcome.Success(Unit), outcome)
          assertNull(repository(store).current().recordOf(a.subject))
          assertEquals(DataOutcome.Success(AccountLink.Guest), link(store).link.first())
          assertEquals(DataOutcome.Success(null), repository(store).signOutPending.first())
          assertEquals(setOf(a.subject), store.data.first()[NOTICES])
        }
      }

  @Test
  fun `a silent completion never signs out a person who moved on to another account`() = runTest {
    withDeviceStore { store ->
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
      val other = GoogleAccount(b.subject, "b@example.com", null)
      link(store).connectDrive(other)

      repository(store).clear(a.subject, ClearAuthority.ErasureCompletedSilently)

      assertEquals(DataOutcome.Success(AccountLink.Google(other)), link(store).link.first())
      assertEquals(setOf(a.subject), store.data.first()[NOTICES])
    }
  }

  @Test
  fun `a refused clear changes neither the link nor the notices`() = runTest {
    withDeviceStore { store ->
      link(store).connectDrive(GoogleAccount(a.subject, "a@example.com", null))
      repository(store).retain(a, false)
      repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
      repository(store).markErasedElsewhere(a.subject, setOf(a.id), null)
      val before = store.data.first()

      val outcome = repository(store).clear(a.subject, ClearAuthority.LocalErase)

      assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(before, store.data.first())
    }
  }

  // ---- support -----------------------------------------------------------------------------

  private suspend fun RetainedDatasetRepository.current(): RetainedState =
      (state.first() as DataOutcome.Success).data

  private fun repository(store: DataStore<Preferences>) = RetainedDatasetRepositoryImpl(store)

  private fun link(store: DataStore<Preferences>) =
      AccountLinkRepositoryImpl(store, LinkClient, { _, _ -> GoogleAccessResult.Success(Unit) })

  private object LinkClient : GoogleAccessClient {
    override val isAvailable = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
        GoogleAccessResult.Failure(GoogleAccessError.Unavailable)

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> =
        GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

    override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
        GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

    override suspend fun invalidate(grant: DriveAccessGrant) = Unit

    override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)
  }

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
    val NOTICES = stringSetPreferencesKey("retained_erase_completed_notices")
  }
}
