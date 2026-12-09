package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.CategoriaRepositoryImpl
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.MonedaPrincipalRepositoryImpl
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.FakeLocalAccessRepository
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.maxStoredChangeStamp
import com.kurobello.tallybook.core.data.seedDefaultCuenta
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.simulation.isolatedCopy
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.ResolvedDatabaseFile
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.di.datasetScopeModule
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.koin.dsl.koinApplication
import org.koin.dsl.module

private const val SUBJECT_A = "subject-a"
private const val SUBJECT_B = "subject-b"

private val A_DATASET = Dataset.Google(DatasetId.parse("aaaa0001-aaaa")!!, SUBJECT_A)
private val B_DATASET = Dataset.Google(DatasetId.parse("bbbb0001-bbbb")!!, SUBJECT_B)
private val REGION_MONEDA = Moneda.COP
private val OTHER_MONEDA = Moneda.USD

private object GuestErasureNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/** A real export cache stand-in: [present] is the CSV the share sheet left behind. */
private class ExportCache : LocalArtifacts {
  var present = false
  var failing = false
  var onCleared: (() -> Unit)? = null

  override suspend fun clearExports(): DataOutcome<Unit> {
    onCleared?.invoke()
    if (failing) return DataOutcome.Failure(DataError.Local(IllegalStateException("exports")))
    present = false
    return DataOutcome.Success(Unit)
  }
}

/**
 * The retained store with a hook before the guest claim is released, to take a snapshot or fail the
 * way a dead DataStore would.
 */
private class HookedRetained(private val delegate: FakeRetainedDatasetRepository) :
    RetainedDatasetRepository by delegate {
  var failClearGuest = false
  var onClearGuest: (() -> Unit)? = null

  override suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit> {
    onClearGuest?.invoke()
    return if (failClearGuest) DataOutcome.Failure(DataError.Local(IOException("DataStore")))
    else delegate.clearGuestPendingErase(subject)
  }
}

/**
 * Real files with a hook before the guest file is deleted. With [iosSemantics] the guest delete
 * follows the iOS factory: it throws for a file that is absent although this factory opened it.
 */
private class GuestFiles(
    val delegate: FileDatabaseDriverFactory,
    iosSemantics: Boolean,
) : DatabaseDriverFactory by delegate {
  var onGuestDelete: (() -> Unit)? = null
  private val resolved =
      if (iosSemantics) {
        ResolvedDatabaseFile(FileSystem.SYSTEM) { delegate.fileOf(Dataset.Guest).toOkioPath() }
      } else {
        null
      }

  override fun createDriver(dataset: Dataset): SqlDriver {
    if (dataset == Dataset.Guest) resolved?.markOpened()
    return delegate.createDriver(dataset)
  }

  override fun deleteDatabase(dataset: Dataset) {
    if (dataset == Dataset.Guest) onGuestDelete?.invoke()
    if (dataset == Dataset.Guest && resolved != null) resolved.delete()
    else delegate.deleteDatabase(dataset)
  }
}

/** What a process kill leaves behind: a copy of the files and of the retained store. */
private class KilledGuest(val files: File, val state: RetainedState)

/** One app process over [files]: real controller, bootstrap, transitions and the erasure. */
@OptIn(ExperimentalCoroutinesApi::class)
private class GuestPhone(
    private val test: TestScope,
    val files: File,
    state: RetainedState,
    link: AccountLink,
    iosSemantics: Boolean = false,
) {
  val factory = GuestFiles(FileDatabaseDriverFactory(files), iosSemantics)
  val links = FakeAccountLinkRepository(link)
  val fakeRetained = FakeRetainedDatasetRepository().apply { set(state) }
  val retained = HookedRetained(fakeRetained)
  val exports = ExportCache()
  val bed = LocalDataBed(files)
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val application = koinApplication {
    modules(
        module { single<DatabaseDriverFactory> { factory } },
        datasetScopeModule.isolatedCopy(),
    )
  }

  val controller =
      ActiveDatasetController(application.koin, dispatcher) { scope ->
        val database = scope.get<TallybookDatabase>()
        if (scope.get<Dataset>() == Dataset.Guest) bootstrap(database)
        else DataOutcome.Success(Unit)
      }
  private val guestData =
      DatabaseGuestUserDataSource(controller, factory, dispatcher, failures = noFailures)
  val transitions =
      DatasetTransitions(
          datasets = controller,
          accountLinks = links,
          sources =
              StartupSources(
                  retained,
                  FakeLocalAccessRepository(),
                  googleFileExists = { factory.exists(it) },
                  guestUserData = guestData,
              ),
          foreground = AppForeground().apply { set(true) },
          scope = test.backgroundScope,
      )
  private val storage = AssociationStorage(controller, factory, GuestErasureNode, dispatcher)
  val erasure = GuestErasure(transitions, controller, storage, retained, exports)
  val guestEraser = GuestEraser(retained, controller, storage, noFailures)

  val selection: StartupSelection?
    get() = (transitions.state.value as? TransitionState.Idle)?.selection

  val open: Dataset?
    get() = controller.sessionDataset()

  private suspend fun bootstrap(database: TallybookDatabase): DataOutcome<Unit> {
    val clock = TestChangeClock()
    return LocalDataBootstrapper(
            monedaPrincipal = MonedaPrincipalRepositoryImpl(database, dispatcher, clock),
            initialMoneda = { REGION_MONEDA },
            removeLegacyMoneda = {},
            categoriaRepository =
                CategoriaRepositoryImpl(
                    database,
                    dispatcher,
                    IdGenerator { error("Not used by this test") },
                    clock,
                ),
            categorySeedProvider = CategorySeedProvider { it.key },
            cuentaSeedProvider = CuentaSeedProvider(Clock.System) { it.key },
            seedDefaultCuenta = {
              database.seedDefaultCuenta(it, IdGenerator { "cash" }, dispatcher)
            },
            changeClock = clock,
            storedMaxChangeStamp = { database.maxStoredChangeStamp(dispatcher) },
        )
        .initialize()
  }

  fun database(): TallybookDatabase =
      (controller.active.value as ActiveDataset.Open).session.scope.get()

  suspend fun setPrimaryCurrency(moneda: Moneda) {
    MonedaPrincipalRepositoryImpl(database(), dispatcher, TestChangeClock()).set(moneda)
  }

  /** The state a kill at this instant leaves: the files as they are and the store. */
  fun snapshot(into: File): KilledGuest {
    files.copyRecursively(into, overwrite = true)
    return KilledGuest(into, fakeRetained.current)
  }

  fun close() {
    application.close()
    factory.delegate.drivers.forEach { it.close() }
  }
}

private val noFailures =
    object : DataFailureReporter {
      override fun onWrite(operation: DataOperation) = Unit

      override fun onFailure(operation: DataOperation, cause: Throwable) = Unit
    }

@OptIn(ExperimentalCoroutinesApi::class)
class GuestErasureTest {
  private lateinit var directory: File
  private val phones = mutableListOf<GuestPhone>()
  private val scratch = mutableListOf<File>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("guest-erasure").toFile()
  }

  @AfterTest
  fun tearDown() {
    phones.forEach(GuestPhone::close)
    directory.deleteRecursively()
    scratch.forEach { it.deleteRecursively() }
  }

  private val recordA = RetainedRecord(A_DATASET, GuestClaim.None)
  private val recordB = RetainedRecord(B_DATASET, GuestClaim.None)

  private fun state(vararg records: RetainedRecord) =
      RetainedState(records.toList(), lastActive = records.firstOrNull()?.dataset?.subject)

  private fun TestScope.start(
      state: RetainedState = RetainedState.Empty,
      files: File = directory,
      link: AccountLink = AccountLink.Guest,
      iosSemantics: Boolean = false,
  ): GuestPhone {
    val phone = GuestPhone(this, files, state, link, iosSemantics)
    phones += phone
    phone.transitions.start()
    runCurrent()
    return phone
  }

  /** Fills the open guest the way a person does, and leaves a CSV in the export cache. */
  private suspend fun fillGuest(phone: GuestPhone) {
    val database = phone.database()
    database.upsertAggregateRaw(movimientoAggregate("mov-guest", ownStamp(1)))
    val driver =
        (phone.controller.active.value as ActiveDataset.Open).session.scope.get<SqlDriver>()
    driver.execute(
        null,
        "INSERT INTO etiqueta(id, nombre, created_at, updated_at) " +
            "VALUES ('e', 'Tag', '0001700000000-0000-0000000000000001', " +
            "'0001700000000-0000-0000000000000001')",
        0,
    )
    driver.execute(
        null,
        "INSERT INTO correccion_frase(id, origen, palabras, campo, created_at, updated_at) " +
            "VALUES ('c', 'usuario', 'cafe', 'categoria', " +
            "'0001700000000-0000-0000000000000001', '0001700000000-0000-0000000000000001')",
        0,
    )
    phone.setPrimaryCurrency(OTHER_MONEDA)
    phone.exports.present = true
    assertEquals(DataOutcome.Success(true), phone.hasUserData())
  }

  private suspend fun GuestPhone.hasUserData(): DataOutcome<Boolean> =
      database().hasUserData(Dispatchers.Unconfined)

  /** The open guest is bootstrapped and holds only its seeds. */
  private suspend fun assertFreshGuest(phone: GuestPhone) {
    assertEquals(Dataset.Guest, phone.open)
    val database = phone.database()
    assertEquals(DataOutcome.Success(false), phone.hasUserData())
    assertEquals(
        REGION_MONEDA.name,
        database.datasetPreferenceQueries.selectDatasetPreference().executeAsOne().moneda_principal,
    )
    assertEquals(1L, database.cuentaQueries.countLiveCuentas().executeAsOne())
    assertTrue(database.categoriaQueries.selectAllCategorias().executeAsList().isNotEmpty())
  }

  private fun guestFileExists(phone: GuestPhone) = phone.factory.exists(Dataset.Guest)

  @Test
  fun `the guest data, its currency and the export cache are erased and a fresh guest opens`() =
      runTest {
        bedWithGoogle(recordA, recordB)
        // A is linked without a record of its own, so the guest is the open session.
        val phone = start(state(recordB.copy(guestClaim = GuestClaim.Moved)), link = googleLink())
        assertEquals(Dataset.Guest, phone.open)
        fillGuest(phone)
        val before = (phone.controller.active.value as ActiveDataset.Open).session
        val bBefore = phone.bed.snapshot(SUBJECT_B, listOf(B_DATASET))
        val aBefore = phone.bed.snapshot(SUBJECT_A, listOf(A_DATASET))
        val link = phone.links.state.value

        assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

        assertFreshGuest(phone)
        val after = (phone.controller.active.value as ActiveDataset.Open).session
        assertNotEquals(before.epoch, after.epoch)
        assertFalse(phone.exports.present)
        assertEquals(recordB, phone.fakeRetained.current.recordOf(SUBJECT_B))
        assertNull(phone.fakeRetained.current.recordOf(SUBJECT_A))
        assertEquals(aBefore, phone.bed.snapshot(SUBJECT_A, listOf(A_DATASET)))
        assertEquals(bBefore, phone.bed.snapshot(SUBJECT_B, listOf(B_DATASET)))
        assertEquals(link, phone.links.state.value)
        assertEquals(listOf<Dataset>(Dataset.Guest), phone.factory.delegate.deleted)
      }

  @Test
  fun `the erase needs no account link and no Google record`() = runTest {
    val phone = start()
    fillGuest(phone)

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

    assertFreshGuest(phone)
    assertFalse(phone.exports.present)
    assertEquals(RetainedState.Empty, phone.fakeRetained.current)
  }

  @Test
  fun `an erase while a Google dataset hides behind the guest leaves it and its record`() =
      runTest {
        bedWithGoogle(recordA)
        val phone = start(state(recordA))
        assertEquals(Dataset.Guest, phone.open)
        fillGuest(phone)
        val aBefore = phone.bed.snapshot(SUBJECT_A, listOf(A_DATASET))

        assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

        assertFreshGuest(phone)
        assertEquals(state(recordA), phone.fakeRetained.current)
        assertEquals(aBefore, phone.bed.snapshot(SUBJECT_A, listOf(A_DATASET)))
      }

  @Test
  fun `an open Google session stays open on the same epoch while the guest file goes`() = runTest {
    bedWithGoogle(recordA)
    val phone = start(state(recordA.copy(guestClaim = GuestClaim.Moved)), link = googleLink())
    assertEquals(A_DATASET, phone.open)
    // Written by a previous guest session, closed since.
    phone.controller.open(Dataset.Guest, DatasetAccess.Linked)
    fillGuest(phone)
    phone.controller.open(A_DATASET, DatasetAccess.Linked)
    val open = (phone.controller.active.value as ActiveDataset.Open).session
    assertTrue(guestFileExists(phone))

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

    assertEquals(open, (phone.controller.active.value as ActiveDataset.Open).session)
    assertFalse(guestFileExists(phone))
    assertFalse(phone.exports.present)
    assertEquals(GuestClaim.None, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)
    assertFalse(phone.factory.delegate.driversOf(A_DATASET).last().isClosed)
  }

  @Test
  fun `a failing export clear never blocks the erase`() = runTest {
    val phone = start()
    fillGuest(phone)
    phone.exports.failing = true

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

    assertFreshGuest(phone)
    assertIs<TransitionState.Idle>(phone.transitions.state.value)
  }

  @Test
  fun `a diverged claim is released too, because the guest copy it covered is gone`() = runTest {
    bedWithGoogle(recordA)
    val phone = start(state(recordA.copy(guestClaim = GuestClaim.Diverged)))
    fillGuest(phone)

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

    assertEquals(GuestClaim.None, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)
    assertNull(phone.fakeRetained.current.claimed)
  }

  @Test
  fun `a moved guest whose Google dataset has no base yet is erased and the later check is a no-op`() =
      runTest {
        bedWithGoogle(recordA)
        val phone = start(state(recordA.copy(guestClaim = GuestClaim.Moved)))
        fillGuest(phone)
        assertTrue(phone.guestEraser.hasPendingErase())

        assertNotNull(phone.erasure.erase().also { runCurrent() }.await())
        val deleted = phone.factory.delegate.deleted.size

        assertFalse(phone.guestEraser.hasPendingErase())
        phone.guestEraser.eraseIfBackedUp()
        assertEquals(deleted, phone.factory.delegate.deleted.size)
        assertEquals(Dataset.Guest, phone.open)
        assertEquals(DataOutcome.Success(false), phone.hasUserData())
      }

  @Test
  fun `after the erase the next selection no longer sees guest data`() = runTest {
    bedWithGoogle(recordA)
    val phone = start(state(recordA), link = googleLink())
    assertEquals(A_DATASET, phone.open)
    phone.controller.open(Dataset.Guest, DatasetAccess.Linked)
    fillGuest(phone)
    phone.controller.open(A_DATASET, DatasetAccess.Linked)
    phone.transitions.retrySelection()
    runCurrent()
    assertEquals(true, (phone.selection as StartupSelection.OpenGoogle).offerMergeGuest)

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())
    phone.transitions.retrySelection()
    runCurrent()

    assertEquals(false, (phone.selection as StartupSelection.OpenGoogle).offerMergeGuest)
  }

  // ---- kills -------------------------------------------------------------------------------

  /** Runs the erase on a phone that is killed at the instant [kill] reports, then restarts. */
  private suspend fun TestScope.killedAt(
      kill: (GuestPhone, () -> Unit) -> Unit,
      claim: GuestClaim = GuestClaim.Moved,
  ): KilledGuest {
    bedWithGoogle(recordA)
    val phone = start(state(recordA.copy(guestClaim = claim)))
    fillGuest(phone)
    val killed = File(Files.createTempDirectory("guest-erasure-kill").toFile(), "files")
    scratch += killed.parentFile
    var snapshot: KilledGuest? = null
    kill(phone) { snapshot = phone.snapshot(killed) }
    phone.erasure.erase().also { runCurrent() }.await()
    return checkNotNull(snapshot)
  }

  private suspend fun TestScope.restartedAndErasedAgain(
      killed: KilledGuest,
      hasDataAfterKill: Boolean,
  ) {
    val restarted = start(killed.state, killed.files)
    assertEquals(Dataset.Guest, restarted.open)
    if (hasDataAfterKill) {
      assertEquals(DataOutcome.Success(true), restarted.hasUserData())
    } else {
      assertFreshGuest(restarted)
    }

    assertNotNull(restarted.erasure.erase().also { runCurrent() }.await())
    assertFreshGuest(restarted)
    assertNull(restarted.fakeRetained.current.claimed)
    assertNotNull(restarted.erasure.erase().also { runCurrent() }.await())
    assertFreshGuest(restarted)
  }

  @Test
  fun `a kill after the close and before the delete changes nothing and a restart can erase`() =
      runTest {
        val killed = killedAt({ phone, take -> phone.factory.onGuestDelete = take })
        restartedAndErasedAgain(killed, hasDataAfterKill = true)
      }

  @Test
  fun `a kill after the delete restarts on a bootstrapped empty guest with the claim still set`() =
      runTest {
        val killed = killedAt({ phone, take -> phone.retained.onClearGuest = take })
        assertEquals(GuestClaim.Moved, killed.state.recordOf(SUBJECT_A)?.guestClaim)
        restartedAndErasedAgain(killed, hasDataAfterKill = false)
      }

  @Test
  fun `a kill after the claim is released restarts on a bootstrapped empty guest`() = runTest {
    val killed = killedAt({ phone, take -> phone.exports.onCleared = take })
    assertEquals(GuestClaim.None, killed.state.recordOf(SUBJECT_A)?.guestClaim)
    restartedAndErasedAgain(killed, hasDataAfterKill = false)
  }

  // ---- failures and retry ------------------------------------------------------------------

  @Test
  fun `a failing claim release reopens the guest and its retry finishes`() = runTest {
    bedWithGoogle(recordA)
    val phone = start(state(recordA.copy(guestClaim = GuestClaim.Moved)))
    fillGuest(phone)
    phone.retained.failClearGuest = true

    assertNull(phone.erasure.erase().also { runCurrent() }.await())

    val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
    assertEquals(TransitionKind.EraseGuest, failed.kind)
    assertFreshGuest(phone)
    assertEquals(GuestClaim.Moved, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)

    phone.retained.failClearGuest = false
    failed.retry()
    runCurrent()

    assertIs<TransitionState.Idle>(phone.transitions.state.value)
    assertFreshGuest(phone)
    assertEquals(GuestClaim.None, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)
  }

  @Test
  fun `with the iOS delete semantics a retry after the claim release failed deletes again`() =
      runTest {
        bedWithGoogle(recordA)
        val phone = start(state(recordA.copy(guestClaim = GuestClaim.Moved)), iosSemantics = true)
        fillGuest(phone)
        phone.retained.failClearGuest = true

        assertNull(phone.erasure.erase().also { runCurrent() }.await())
        val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)

        phone.retained.failClearGuest = false
        failed.retry()
        runCurrent()

        assertIs<TransitionState.Idle>(phone.transitions.state.value)
        assertFreshGuest(phone)
        assertEquals(GuestClaim.None, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)
      }

  @Test
  fun `with the iOS delete semantics a retry that finds the file absent succeeds`() = runTest {
    bedWithGoogle(recordA)
    val phone =
        start(
            state(recordA.copy(guestClaim = GuestClaim.Moved)),
            link = googleLink(),
            iosSemantics = true,
        )
    phone.controller.open(Dataset.Guest, DatasetAccess.Linked)
    fillGuest(phone)
    // The guest is not the open session, so no reopen puts the file back between the two deletes.
    phone.controller.open(A_DATASET, DatasetAccess.Linked)
    phone.retained.failClearGuest = true

    assertNull(phone.erasure.erase().also { runCurrent() }.await())
    val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
    assertFalse(guestFileExists(phone))
    assertEquals(A_DATASET, phone.open)

    phone.retained.failClearGuest = false
    failed.retry()
    runCurrent()

    assertIs<TransitionState.Idle>(phone.transitions.state.value)
    assertEquals(A_DATASET, phone.open)
    assertEquals(GuestClaim.None, phone.fakeRetained.current.recordOf(SUBJECT_A)?.guestClaim)
  }

  @Test
  fun `a failing file delete changes nothing and the retry erases`() = runTest {
    val phone = start()
    fillGuest(phone)
    phone.factory.delegate.failDeletes = true

    assertNull(phone.erasure.erase().also { runCurrent() }.await())

    val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
    assertEquals(Dataset.Guest, phone.open)
    assertEquals(DataOutcome.Success(true), phone.hasUserData())
    assertTrue(phone.exports.present)

    phone.factory.delegate.failDeletes = false
    failed.retry()
    runCurrent()

    assertFreshGuest(phone)
    assertFalse(phone.exports.present)
  }

  // ---- helpers -----------------------------------------------------------------------------

  private fun googleLink() = AccountLink.Google(GoogleAccount(SUBJECT_A, "a@example.com", "A"))

  private fun bedWithGoogle(vararg records: RetainedRecord) {
    records.forEach { LocalDataBed(directory).writeDatabase(it.dataset) }
  }
}
