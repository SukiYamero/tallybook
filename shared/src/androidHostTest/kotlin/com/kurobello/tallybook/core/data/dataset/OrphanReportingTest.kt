package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.reporting.OrphanReporter
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.IOException

/**
 * [offers] is every call; [reports] only those handed on. With [dedupe] a repeated exception type
 * is swallowed, as one process of the real reporter does.
 */
internal class RecordingOrphanReporter(private val dedupe: Boolean = false) : OrphanReporter {
  var handsOn = true
  val offers = mutableListOf<Pair<OrphanKeepReason, Throwable>>()
  val reports = mutableListOf<Pair<OrphanKeepReason, Throwable>>()
  private val seen = mutableSetOf<Any>()

  override fun report(reason: OrphanKeepReason, cause: Throwable): Boolean {
    offers += reason to cause
    val handedOn = handsOn && (!dedupe || seen.add(cause::class))
    if (handedOn) reports += reason to cause
    return handedOn
  }
}

/** A ledger that has never seen anything. */
internal object NoOrphanLedger : OrphanReportLedger {
  override suspend fun shouldReport(id: DatasetId, reason: OrphanKeepReason) = true

  override suspend fun markReported(id: DatasetId, reason: OrphanKeepReason) = Unit

  override suspend fun forget(entries: Set<Pair<DatasetId, OrphanKeepReason>>) = Unit

  override suspend fun entries(): Set<Pair<DatasetId, OrphanKeepReason>> = emptySet()
}

private object OrphanTestNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private object OrphanTestScope : TransitionScope {
  override fun reportProgress(fraction: Float?) = Unit

  override fun onFailure(cleanup: suspend () -> Unit) = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class OrphanReportingTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val closers = mutableListOf<() -> Unit>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("orphan-reporting").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    closers.forEach { it() }
    directory.deleteRecursively()
  }

  @Test
  fun `a ready orphan is reported on the first start and not on five further starts`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()

    val first = world.start()
    val later = List(5) { world.start() }

    assertEquals(listOf(OrphanKeepReason.NotBuilding), first.reports.map { it.first })
    assertTrue(later.all { it.reports.isEmpty() })
    assertTrue(fileOf(ORPHAN_A).exists())
  }

  @Test
  fun `another orphan is reported once and the first is not repeated`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()
    assertEquals(1, world.start().reports.size)

    writeGoogle(ORPHAN_B, AssociationState.Ready)

    assertEquals(1, world.start().reports.size)
    assertEquals(0, world.start().reports.size)
  }

  @Test
  fun `the same id with another reason is reported once more`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()
    assertEquals(listOf(OrphanKeepReason.NotBuilding), world.start().reports.map { it.first })

    fileOf(ORPHAN_A).delete()
    writeGoogle(ORPHAN_A, AssociationState.Building, verified = true)

    assertEquals(
        listOf(OrphanKeepReason.BuildHasProgress),
        world.start().reports.map { it.first },
    )
    assertEquals(0, world.start().reports.size)
  }

  @Test
  fun `a report that was not handed on leaves the orphan offered again`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()

    val dropped = RecordingOrphanReporter().apply { handsOn = false }
    world.start(dropped)
    val again = RecordingOrphanReporter().apply { handsOn = false }
    world.start(again)
    assertEquals(1, dropped.offers.size)
    assertEquals(1, again.offers.size)
    assertEquals(emptySet(), world.ledger.entries())

    assertEquals(1, world.start().reports.size)
    assertEquals(setOf(ORPHAN_A.id to OrphanKeepReason.NotBuilding), world.ledger.entries())
    assertEquals(0, world.start().reports.size)
  }

  @Test
  fun `two orphans with the same reason are reported one per start`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    writeGoogle(ORPHAN_B, AssociationState.Ready)
    val world = world()

    // The same process-wide dedupe `ErrorReporting` applies: one exception type per start.
    val sent = List(4) { world.start(RecordingOrphanReporter(dedupe = true)) }

    assertEquals(listOf(1, 1, 0, 0), sent.map { it.reports.size })
    assertEquals(
        setOf(
            ORPHAN_A.id to OrphanKeepReason.NotBuilding,
            ORPHAN_B.id to OrphanKeepReason.NotBuilding,
        ),
        world.ledger.entries(),
    )
  }

  @Test
  fun `an entry disappears when its file is deleted and a recreated file is reported again`() =
      runTest {
        writeGuest()
        writeGoogle(ORPHAN_A, AssociationState.Ready)
        val world = world()
        assertEquals(1, world.start().reports.size)

        fileOf(ORPHAN_A).delete()
        assertEquals(0, world.start().reports.size)
        assertEquals(emptySet(), world.ledger.entries())

        writeGoogle(ORPHAN_A, AssociationState.Ready)

        assertEquals(1, world.start().reports.size)
      }

  @Test
  fun `a failing exists check prunes nothing`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()
    world.start()
    fileOf(ORPHAN_A).delete()
    val entries = world.ledger.entries()

    world.failExists = true
    world.start()
    assertEquals(entries, world.ledger.entries())

    world.failExists = false
    world.start()
    assertEquals(emptySet(), world.ledger.entries())
  }

  @Test
  fun `a failing listing prunes nothing and recovery does not throw`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()
    world.start()
    fileOf(ORPHAN_A).delete()
    val entries = world.ledger.entries()

    world.failListing = true
    val during = world.start()

    assertTrue(during.reports.isEmpty())
    assertEquals(entries, world.ledger.entries())
  }

  @Test
  fun `a failing ledger reports every start and never throws`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world(FailingStore)

    val starts = List(2) { world.start() }

    assertEquals(listOf(1, 1), starts.map { it.reports.size })
    assertTrue(fileOf(ORPHAN_A).exists())
  }

  @Test
  fun `entries that cannot be parsed are ignored`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    val world = world()
    world.store.seed(stringSetPreferencesKey("reported_orphans"), setOf("garbage", "x#Nope"))

    assertEquals(1, world.start().reports.size)
    assertEquals(setOf(ORPHAN_A.id to OrphanKeepReason.NotBuilding), world.ledger.entries())
  }

  @Test
  fun `every reported throwable carries a fixed message without a dataset id`() = runTest {
    val ids = listOf(ORPHAN_A, ORPHAN_B, ORPHAN_C, ORPHAN_D).map { it.id.value }
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Ready)
    withFile(ORPHAN_B) {}
    writeGoogle(ORPHAN_C, AssociationState.Building, verified = true)
    fileOf(ORPHAN_D).writeText("this is not a database")
    val world = world()

    val withGuest = world.start()
    fileOf(Dataset.Guest).delete()
    val withoutGuest = world.start()

    val reports = withGuest.reports + withoutGuest.reports
    assertEquals(
        setOf(
            OrphanKeepReason.NotBuilding,
            OrphanKeepReason.NoSyncState,
            OrphanKeepReason.BuildHasProgress,
            OrphanKeepReason.Unreadable,
            OrphanKeepReason.NoGuest,
        ),
        reports.map { it.first }.toSet(),
    )
    assertEquals(8, reports.size)
    reports.forEach { (_, cause) ->
      val message = checkNotNull(cause.message)
      assertTrue(message in FIXED_MESSAGES, message)
      ids.forEach { assertFalse(it in message, message) }
    }
    assertEquals(FIXED_MESSAGES, reports.map { checkNotNull(it.second.message) }.toSet())
    assertEquals(5, reports.map { it.second::class }.toSet().size)
  }

  @Test
  fun `an abandoned build is deleted without a report and without touching the ledger`() = runTest {
    writeGuest()
    writeGoogle(ORPHAN_A, AssociationState.Building)
    val world = world()

    val start = world.start()

    assertFalse(fileOf(ORPHAN_A).exists())
    assertTrue(start.reports.isEmpty())
    assertEquals(emptySet(), world.ledger.entries())
  }

  // Helpers.

  private class World(
      val store: DataStore<Preferences>,
      private val fixture: TransitionsFixture,
      private val dispatcher: CoroutineDispatcher,
  ) {
    var failExists = false
    var failListing = false
    val ledger = DeviceOrphanReportLedger(store)

    private val factory: DatabaseDriverFactory =
        object : DatabaseDriverFactory by fixture.factory {
          override fun exists(dataset: Dataset): Boolean {
            if (failExists && dataset is Dataset.Google) throw IOException("stat failed")
            return fixture.factory.exists(dataset)
          }

          override fun googleDatasetIds(): List<DatasetId> {
            if (failListing) throw IOException("list failed")
            return fixture.factory.googleDatasetIds()
          }
        }
    private val storage =
        AssociationStorage(
            fixture.controller,
            factory,
            OrphanTestNode,
            dispatcher,
            DataFailureReporter.None,
        )

    /** One app start: everything is rebuilt over the same files, with a new reporter. */
    suspend fun start(reporter: RecordingOrphanReporter = RecordingOrphanReporter()) =
        reporter.also {
          val eraser =
              GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None)
          DatasetRecovery(
                  fixture.retained,
                  storage,
                  eraser,
                  ledger,
                  it,
                  fixture.links,
                  DataFailureReporter.None,
              )
              .recover(OrphanTestScope)
        }
  }

  private suspend fun TestScope.world(
      store: DataStore<Preferences>? = null,
  ): World {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    fixture.retained.set(null)
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    closers += factory::close
    return World(
        store ?: factory.create(PreferencesFile.DEVICE),
        fixture,
        StandardTestDispatcher(testScheduler),
    )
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

  private fun <T> withFile(dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  private class DirectoryPathProvider(private val directory: File) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = File(directory, file.fileName).path
  }

  private object FailingStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }

  private companion object {
    private fun orphan(id: String) =
        Dataset.Google(DatasetId.parse(id)!!, TEST_GOOGLE_DATASET.subject)

    val ORPHAN_A = orphan("0a0a0a0a-0a0a")
    val ORPHAN_B = orphan("0b0b0b0b-0b0b")
    val ORPHAN_C = orphan("0c0c0c0c-0c0c")
    val ORPHAN_D = orphan("0d0d0d0d-0d0d")

    val FIXED_MESSAGES =
        setOf(
            "Kept a dataset file while the guest database is missing",
            "Kept a dataset file without sync state",
            "Kept a dataset that no record names and is not building",
            "Kept a building dataset that has a verified base or a staged file",
            "Kept a dataset file that could not be read or deleted",
        )
  }
}

private suspend fun <T> DataStore<Preferences>.seed(
    key: Preferences.Key<T>,
    value: T,
) {
  updateData { it.toMutablePreferences().apply { this[key] = value } }
}
