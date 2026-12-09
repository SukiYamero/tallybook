package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath

private object RecoveryNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private object RecoveryScope : TransitionScope {
  override fun reportProgress(fraction: Float?) = Unit

  override fun onFailure(cleanup: suspend () -> Unit) = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetRecoveryTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  private val winner = TEST_GOOGLE_DATASET
  private val loser = Dataset.Google(DatasetId.parse("0b0b0b0b-0b0b")!!, winner.subject)

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("dataset-recovery").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `a convergence record with the former file present deletes it with its sidecars`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
    writeGoogle(winner, AssociationState.Ready)
    writeGoogle(loser, AssociationState.Ready)
    val sidecars = listOf("-wal", "-shm", "-journal").map { File("${fileOf(loser)}$it") }
    sidecars.forEach { it.writeText("sidecar") }

    val reporter = world.recover()

    assertFalse(fileOf(loser).exists())
    assertTrue(sidecars.none(File::exists))
    assertTrue(fileOf(winner).exists())
    assertEquals(RetainedRecord(winner, GuestClaim.None, null), world.record)
    assertTrue(reporter.offers.isEmpty())
  }

  @Test
  fun `the former file is deleted whatever state it is in and is never reported`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
    writeGuest()
    writeGoogle(loser, AssociationState.Building, verified = true)

    val reporter = world.recover()

    assertFalse(fileOf(loser).exists())
    assertTrue(reporter.offers.isEmpty())
    assertNull(world.record?.convergedFrom)
  }

  @Test
  fun `a convergence record with the former file already gone only clears the flag`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.Moved, loser.id))
    writeGoogle(winner, AssociationState.Ready)

    world.recover()

    assertEquals(RetainedRecord(winner, GuestClaim.Moved, null), world.record)
    assertTrue(fileOf(winner).exists())
    assertTrue(world.fixture.factory.deleted.isEmpty())
  }

  @Test
  fun `a failed delete keeps the file and the flag for the next start and reports nothing`() =
      runTest {
        val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
        writeGuest()
        writeGoogle(loser, AssociationState.Ready)
        world.fixture.factory.failDeletes = true

        val first = world.recover()

        assertTrue(fileOf(loser).exists())
        assertEquals(loser.id, world.record?.convergedFrom)
        assertTrue(first.offers.isEmpty())

        world.fixture.factory.failDeletes = false
        world.recover()

        assertFalse(fileOf(loser).exists())
        assertNull(world.record?.convergedFrom)
      }

  @Test
  fun `the file of the record's own dataset is never deleted`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.None, winner.id))
    writeGoogle(winner, AssociationState.Ready)

    world.recover()

    assertTrue(fileOf(winner).exists())
    assertTrue(world.fixture.factory.deleted.isEmpty())
    assertEquals(winner.id, world.record?.convergedFrom)
  }

  @Test
  fun `a failed record read deletes nothing`() = runTest {
    val world = world(null)
    writeGuest()
    writeGoogle(loser, AssociationState.Building)
    world.fixture.retained.failReads(DataError.Local(Exception("read")))

    val reporter = world.recover()

    assertTrue(fileOf(loser).exists())
    assertTrue(world.fixture.factory.deleted.isEmpty())
    assertTrue(reporter.offers.isEmpty())
  }

  @Test
  fun `a clear that fails leaves the flag and a second start finishes it`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
    writeGoogle(loser, AssociationState.Ready)
    world.fixture.retained.failClear = true

    world.recover()

    assertFalse(fileOf(loser).exists())
    assertEquals(loser.id, world.record?.convergedFrom)

    world.fixture.retained.failClear = false
    world.recover()

    assertNull(world.record?.convergedFrom)
  }

  @Test
  fun `without a convergence record a ready file is still kept and reported`() = runTest {
    val world = world(RetainedRecord(winner, GuestClaim.None, null))
    writeGuest()
    writeGoogle(loser, AssociationState.Ready)

    val reporter = world.recover()

    assertTrue(fileOf(loser).exists())
    assertEquals(listOf(OrphanKeepReason.NotBuilding), reporter.offers.map { it.first })
  }

  @Test
  fun `another orphan next to the former file is still handled by the orphan rules`() = runTest {
    val other = Dataset.Google(DatasetId.parse("0c0c0c0c-0c0c")!!, winner.subject)
    val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
    writeGuest()
    writeGoogle(loser, AssociationState.Ready)
    writeGoogle(other, AssociationState.Ready)

    val reporter = world.recover()

    assertFalse(fileOf(loser).exists())
    assertTrue(fileOf(other).exists())
    assertEquals(1, reporter.offers.size)
  }

  @Test
  fun `another account's database and its convergence leftover are never discarded or reported`() =
      runTest {
        val other = Dataset.Google(DatasetId.parse("0d0d0d0d-0d0d")!!, "subject-B")
        val otherFormer = Dataset.Google(DatasetId.parse("0e0e0e0e-0e0e")!!, other.subject)
        val world = world(null)
        world.fixture.retained.set(
            RetainedState(
                listOf(
                    RetainedRecord(winner, GuestClaim.None),
                    RetainedRecord(other, GuestClaim.None, otherFormer.id),
                )
            )
        )
        writeGuest()
        writeGoogle(winner, AssociationState.Ready)
        writeGoogle(other, AssociationState.Ready)
        writeGoogle(otherFormer, AssociationState.Ready)

        val reporter = world.recover()

        assertTrue(fileOf(winner).exists())
        assertTrue(fileOf(other).exists())
        assertTrue(fileOf(otherFormer).exists())
        assertTrue(world.fixture.factory.deleted.isEmpty())
        assertTrue(reporter.offers.isEmpty())
        assertEquals(
            otherFormer.id,
            world.fixture.retained.current.recordOf(other.subject)?.convergedFrom,
        )
      }

  @Test
  fun `the linked account's convergence is finished and another account's is left alone`() =
      runTest {
        val other = Dataset.Google(DatasetId.parse("0d0d0d0d-0d0d")!!, "subject-B")
        val otherFormer = Dataset.Google(DatasetId.parse("0e0e0e0e-0e0e")!!, other.subject)
        val world = world(null)
        world.fixture.retained.set(
            RetainedState(
                listOf(
                    RetainedRecord(winner, GuestClaim.None, loser.id),
                    RetainedRecord(other, GuestClaim.None, otherFormer.id),
                )
            )
        )
        writeGuest()
        writeGoogle(winner, AssociationState.Ready)
        writeGoogle(loser, AssociationState.Ready)
        writeGoogle(other, AssociationState.Ready)
        writeGoogle(otherFormer, AssociationState.Ready)

        world.recover()

        assertFalse(fileOf(loser).exists())
        assertTrue(fileOf(otherFormer).exists())
        assertNull(world.fixture.retained.current.recordOf(winner.subject)?.convergedFrom)
        assertEquals(
            otherFormer.id,
            world.fixture.retained.current.recordOf(other.subject)?.convergedFrom,
        )
      }

  @Test
  fun `a signed-out phone finishes no convergence and leaves every former file for its account`() =
      runTest {
        val world = world(RetainedRecord(winner, GuestClaim.None, loser.id))
        world.fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        writeGuest()
        writeGoogle(winner, AssociationState.Ready)
        writeGoogle(loser, AssociationState.Ready)

        world.recover()

        assertTrue(fileOf(loser).exists())
        assertTrue(world.fixture.factory.deleted.isEmpty())
        assertEquals(loser.id, world.record?.convergedFrom)
      }

  @Test
  fun `a record migrated while mid-convergence has its former file deleted by recovery`() =
      runTest {
        val world = world(null)
        writeGuest()
        writeGoogle(winner, AssociationState.Ready)
        writeGoogle(loser, AssociationState.Ready)
        val preferences = Files.createTempDirectory("device-preferences")
        val factory =
            PreferencesDataStoreFactory(
                object : PreferencesPathProvider {
                  override fun path(file: PreferencesFile) =
                      preferences.resolve(file.fileName).toString()
                },
                StandardTestDispatcher(testScheduler),
            )
        try {
          // What a stage-3 build left in the device file: the old keys, killed after the switch.
          val seeding = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
          PreferenceDataStoreFactory.createWithPath(
                  scope = seeding,
                  produceFile = {
                    preferences.resolve(PreferencesFile.DEVICE.fileName).toString().toPath()
                  },
              )
              .edit {
                it[stringPreferencesKey("retained_dataset_id")] = winner.id.value
                it[stringPreferencesKey("retained_dataset_subject")] = winner.subject
                it[booleanPreferencesKey("retained_dataset_guest_pending_erase")] = false
                it[stringPreferencesKey("retained_dataset_converged_from")] = loser.id.value
              }
          seeding.cancel()
          val migrated = RetainedDatasetRepositoryImpl(factory.create(PreferencesFile.DEVICE))

          world.recover(migrated)

          assertFalse(fileOf(loser).exists())
          assertTrue(fileOf(winner).exists())
          assertEquals(
              RetainedRecord(winner, GuestClaim.None),
              (migrated.state.first() as DataOutcome.Success).data.recordOf(winner.subject),
          )
        } finally {
          factory.close()
          preferences.toFile().deleteRecursively()
        }
      }

  // ---- migration of the guest claim ----------------------------------------------------------

  private val other = Dataset.Google(DatasetId.parse("0c0c0c0c-0c0c")!!, "subject-other")

  private fun guestBytes() = fileOf(Dataset.Guest).readBytes()

  @Test
  fun `a claim held by the linked account stays and the guest is untouched`() = runTest {
    val claimed = RetainedRecord(winner, GuestClaim.Moved)
    val world = world(claimed)
    writeGuest()
    writeGoogle(winner, AssociationState.Ready)
    val before = guestBytes()

    world.recover()

    assertEquals(claimed, world.record)
    assertContentEquals(before, guestBytes())
  }

  @Test
  fun `a claim held by another account than the linked one is released and the guest is untouched`() =
      runTest {
        val world = world(RetainedRecord(other, GuestClaim.Moved))
        writeGuest()
        writeGoogle(other, AssociationState.Ready)
        val before = guestBytes()

        world.recover()

        assertEquals(RetainedRecord(other, GuestClaim.None), world.record)
        assertContentEquals(before, guestBytes())
        assertTrue(world.fixture.factory.deleted.isEmpty())
      }

  @Test
  fun `a claim is released whatever the signed-out link is`() = runTest {
    writeGuest()
    writeGoogle(winner, AssociationState.Ready)
    val before = guestBytes()
    listOf(AccountLink.Undecided, AccountLink.Guest).forEach { link ->
      val world = world(RetainedRecord(winner, GuestClaim.Moved))
      world.fixture.links.state.value = DataOutcome.Success(link)

      world.recover()

      assertEquals(RetainedRecord(winner, GuestClaim.None), world.record, "$link")
      assertContentEquals(before, guestBytes(), "$link")
    }
  }

  @Test
  fun `the claim of a record that is not linked is released even while its erase is pending`() =
      runTest {
        val world = world(RetainedRecord(other, GuestClaim.Moved, googleErasePending = true))
        writeGuest()
        val before = guestBytes()

        world.recover()

        assertEquals(
            RetainedRecord(other, GuestClaim.None, googleErasePending = true),
            world.record,
        )
        assertContentEquals(before, guestBytes())
      }

  @Test
  fun `the migration changes nothing a second time`() = runTest {
    val world = world(RetainedRecord(other, GuestClaim.Moved))
    writeGuest()

    world.recover()
    val once = world.fixture.retained.current
    world.recover()

    assertEquals(once, world.fixture.retained.current)
    assertEquals(RetainedRecord(other, GuestClaim.None), world.record)
  }

  @Test
  fun `a link that cannot be read releases no claim`() = runTest {
    val claimed = RetainedRecord(other, GuestClaim.Moved)
    val world = world(claimed)
    world.fixture.links.state.value = DataOutcome.Failure(DataError.Local(Exception("link")))
    writeGuest()

    world.recover()

    assertEquals(claimed, world.record)
  }

  @Test
  fun `a stored diverged claim of the linked account reads as none and the guest is untouched`() =
      runTest {
        val world = world(null)
        writeGuest()
        writeGoogle(winner, AssociationState.Ready)
        val before = guestBytes()
        val preferences = Files.createTempDirectory("device-preferences")
        val factory =
            PreferencesDataStoreFactory(
                object : PreferencesPathProvider {
                  override fun path(file: PreferencesFile) =
                      preferences.resolve(file.fileName).toString()
                },
                StandardTestDispatcher(testScheduler),
            )
        try {
          val seeding = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
          PreferenceDataStoreFactory.createWithPath(
                  scope = seeding,
                  produceFile = {
                    preferences.resolve(PreferencesFile.DEVICE.fileName).toString().toPath()
                  },
              )
              .edit {
                it[stringPreferencesKey("retained_datasets")] =
                    """{"v":2,"records":[{"s":"${winner.subject}","d":"${winner.id.value}","g":"diverged","e":false}]}"""
              }
          seeding.cancel()
          val stored = RetainedDatasetRepositoryImpl(factory.create(PreferencesFile.DEVICE))

          world.recover(stored)
          world.recover(stored)

          assertEquals(
              RetainedRecord(winner, GuestClaim.None),
              (stored.state.first() as DataOutcome.Success).data.recordOf(winner.subject),
          )
          assertContentEquals(before, guestBytes())
        } finally {
          factory.close()
          preferences.toFile().deleteRecursively()
        }
      }

  private class World(val fixture: TransitionsFixture, private val storage: AssociationStorage) {
    val record: RetainedRecord?
      get() = fixture.retained.only

    suspend fun recover(
        retained: RetainedDatasetRepository = fixture.retained
    ): RecordingOrphanReporter =
        RecordingOrphanReporter().also {
          val eraser = GuestEraser(retained, fixture.controller, storage, DataFailureReporter.None)
          DatasetRecovery(
                  retained,
                  storage,
                  eraser,
                  NoOrphanLedger,
                  it,
                  fixture.links,
                  DataFailureReporter.None,
              )
              .recover(RecoveryScope)
        }
  }

  private fun TestScope.world(record: RetainedRecord?): World {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    fixture.retained.set(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val storage =
        AssociationStorage(
            fixture.controller,
            fixture.factory,
            RecoveryNode,
            StandardTestDispatcher(testScheduler),
            DataFailureReporter.None,
        )
    return World(fixture, storage)
  }

  private fun fileOf(dataset: Dataset) = File(directory, "tallybook-${dataset.id}.db")

  private fun writeGuest() = withFile(Dataset.Guest) {}

  private fun writeGoogle(
      dataset: Dataset.Google,
      association: AssociationState,
      verified: Boolean = false,
  ) {
    withFile(dataset) { database ->
      val store = SyncStateStore(database, Dispatchers.Unconfined)
      database.transaction { with(store) { this@transaction.create(dataset.subject, association) } }
      database.syncQueries.deleteAllOutbox()
      if (verified) database.syncQueries.updateVerifiedBase("base-1")
    }
  }

  private fun withFile(dataset: Dataset, block: (TallybookDatabase) -> Unit) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }
}
