package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_B
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.GUEST_ROW
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private object LockNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private val REFUSED = SignOutResult.Refused(SignOutRefusal.MigrationPending)
private val UNREADABLE = SignOutResult.Refused(SignOutRefusal.StorageUnreadable)

/**
 * The guest migration lock: while the linked account holds a `Moved` claim the guest copy is a
 * safety copy of its data, so the person cannot sign out, and every path that could open the guest
 * keeps it unusable or loses nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MigrationLockTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("migration-lock").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  private class World(val fixture: TransitionsFixture, val transitions: DatasetTransitions)

  private fun TestScope.world(
      state: RetainedState,
      link: AccountLink = TEST_GOOGLE_LINK,
      googleFile: Boolean = true,
      guestRow: SyncAggregate = GUEST_ROW,
  ): World {
    if (googleFile) write(A_DATASET, A_ROW)
    write(Dataset.Guest, guestRow)
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    fixture.retained.set(state)
    fixture.links.state.value = DataOutcome.Success(link)
    return World(fixture, fixture.transitions(backgroundScope))
  }

  private fun claimed() = RetainedState(listOf(RetainedRecord(A_DATASET, GuestClaim.Moved)))

  private fun unclaimed() = RetainedState(listOf(RetainedRecord(A_DATASET, GuestClaim.None)))

  @Test
  fun `a moved claim on the linked record refuses the sign-out and changes nothing`() = runTest {
    val world = world(claimed())
    world.transitions.start()
    runCurrent()
    val guestBytes = guestBytes()
    val selection = world.transitions.state.value

    val result = world.transitions.signOut().await()

    assertEquals(REFUSED, result)
    assertEquals(0, world.fixture.links.signOutCalls)
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), world.fixture.links.state.value)
    assertEquals(claimed(), world.fixture.retained.current)
    assertEquals(A_DATASET, world.fixture.openDataset())
    assertEquals(selection, world.transitions.state.value)
    assertContentEquals(guestBytes, guestBytes())
    assertEquals(listOf(GUEST_ROW), rowsOf(Dataset.Guest))
    assertEquals(listOf(A_ROW), rowsOf(A_DATASET))
  }

  @Test
  fun `a refusal publishes no progress`() = runTest {
    val world = world(claimed())
    world.transitions.start()
    runCurrent()
    val seen = mutableListOf<TransitionState>()
    backgroundScope.launch { world.transitions.state.collect { seen += it } }
    runCurrent()
    val before = seen.size

    world.transitions.signOut().await()
    runCurrent()

    assertEquals(before, seen.size)
    assertTrue(seen.none { it is TransitionState.Working })
  }

  @Test
  fun `no claim or no record signs out as before`() = runTest {
    listOf(unclaimed(), RetainedState.Empty).forEach { state ->
      val world = world(state)
      world.transitions.start()
      runCurrent()

      assertEquals(SignOutResult.SignedOut, world.transitions.signOut().await())
      runCurrent()

      assertEquals(1, world.fixture.links.signOutCalls)
      assertEquals(DataOutcome.Success(AccountLink.Undecided), world.fixture.links.state.value)
      assertEquals(Dataset.Guest, world.fixture.openDataset())
      fixtures.removeAt(fixtures.lastIndex).close()
      directory.listFiles()?.forEach { it.deleteRecursively() }
    }
  }

  @Test
  fun `a guest or undecided link never reads the retained store and signs out`() = runTest {
    listOf(AccountLink.Guest, AccountLink.Undecided).forEach { link ->
      val world = world(claimed(), link = link)
      world.fixture.retained.failReads(DataError.Local(IllegalStateException("unreadable")))

      assertEquals(SignOutResult.SignedOut, world.transitions.signOut().await())
      fixtures.removeAt(fixtures.lastIndex).close()
      directory.listFiles()?.forEach { it.deleteRecursively() }
    }
  }

  @Test
  fun `an unreadable retained store refuses the sign-out as a storage fault`() = runTest {
    val world = world(claimed())
    world.fixture.retained.failReads(DataError.Local(IllegalStateException("store")))

    assertEquals(UNREADABLE, world.transitions.signOut().await())
    assertEquals(0, world.fixture.links.signOutCalls)
  }

  @Test
  fun `an unreadable link refuses the sign-out as a storage fault`() = runTest {
    val world = world(claimed())
    world.fixture.links.state.value =
        DataOutcome.Failure(DataError.Local(IllegalStateException("link")))

    assertEquals(UNREADABLE, world.transitions.signOut().await())
    assertEquals(0, world.fixture.links.signOutCalls)
  }

  @Test
  fun `a claim held by a record that is not the linked one does not block`() = runTest {
    val other = RetainedRecord(B_DATASET, GuestClaim.Moved)
    val world = world(RetainedState(listOf(RetainedRecord(A_DATASET, GuestClaim.None), other)))
    world.transitions.start()
    runCurrent()

    assertEquals(SignOutResult.SignedOut, world.transitions.signOut().await())
    runCurrent()

    assertEquals(other, world.fixture.retained.current.recordOf(ACCOUNT_B.subject))
    assertEquals(DataOutcome.Success(AccountLink.Undecided), world.fixture.links.state.value)
  }

  @Test
  fun `the lock does not depend on the network, only on the claim`() = runTest {
    val world = world(claimed())
    world.transitions.start()
    runCurrent()

    // signOut() takes no connectivity input: the same claim refuses on every attempt.
    repeat(3) { assertEquals(REFUSED, world.transitions.signOut().await()) }
    assertEquals(0, world.fixture.links.signOutCalls)
  }

  @Test
  fun `the retry of a failed sign-out checks the lock again`() = runTest {
    val world = world(unclaimed())
    world.fixture.links.signOutResult = {
      DataOutcome.Failure(DataError.Local(IllegalStateException("first attempt")))
    }
    world.transitions.start()
    runCurrent()

    assertNull(world.transitions.signOut().await())
    val failed = assertIs<TransitionState.Failed>(world.transitions.state.value)
    assertEquals(TransitionKind.SignOut, failed.kind)
    assertEquals(1, world.fixture.links.signOutCalls)

    // The claim appears while the failure screen is up; the next attempt would now succeed.
    world.fixture.retained.set(claimed())
    world.fixture.links.signOutResult = { DataOutcome.Success(Unit) }
    failed.retry()
    runCurrent()

    assertEquals(1, world.fixture.links.signOutCalls)
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), world.fixture.links.state.value)
    assertEquals(claimed(), world.fixture.retained.current)
    assertIs<TransitionState.Idle>(world.transitions.state.value)
  }

  @Test
  fun `a verified first base clears the claim and the next sign-out succeeds`() = runTest {
    val world = world(claimed(), guestRow = A_ROW)
    val storage =
        AssociationStorage(
            world.fixture.controller,
            world.fixture.factory,
            LockNode,
            StandardTestDispatcher(testScheduler),
        )
    val eraser =
        GuestEraser(
            world.fixture.retained,
            world.fixture.controller,
            storage,
            DataFailureReporter.None,
        )
    world.transitions.start()
    runCurrent()
    assertEquals(REFUSED, world.transitions.signOut().await())

    val open = world.fixture.controller.active.value as ActiveDataset.Open
    open.session.scope.get<TallybookDatabase>().syncQueries.apply {
      updateVerifiedBase("base-1")
      deleteAllOutbox()
    }
    world.transitions.exclusively { eraser.eraseIfBackedUp() }

    assertEquals(GuestClaim.None, world.fixture.retained.only?.guestClaim)
    assertFalse(world.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(SignOutResult.SignedOut, world.transitions.signOut().await())
    runCurrent()
    assertEquals(DataOutcome.Success(AccountLink.Undecided), world.fixture.links.state.value)
    assertEquals(Dataset.Guest, world.fixture.openDataset())
  }

  // ---- redesign section 6: every path that opens the guest while a claim exists ---------------

  @Test
  fun `startup after a kill with a claim opens the account and never the guest`() = runTest {
    val world = world(claimed())

    world.transitions.start()
    runCurrent()

    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGoogle(A_DATASET, offerMergeGuest = false)),
        world.transitions.state.value,
    )
    assertEquals(A_DATASET, world.fixture.openDataset())
    assertEquals(listOf<Dataset>(A_DATASET), world.fixture.bootstrapped)
    assertEquals(claimed(), world.fixture.retained.current)
  }

  @Test
  fun `a missing account file opens the guest copy and retrying releases the claim`() = runTest {
    val world = world(claimed(), googleFile = false)
    world.transitions.start()
    runCurrent()
    val guestBytes = guestBytes()

    assertEquals(Dataset.Guest, world.fixture.openDataset())
    val shown = assertIs<TransitionState.Idle>(world.transitions.state.value).selection
    assertIs<StartupSelection.GuestWithError>(shown)

    world.transitions.retrySelection()
    runCurrent()

    assertNull(world.fixture.retained.current.recordOf(A_DATASET.subject))
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), world.fixture.links.state.value)
    assertContentEquals(guestBytes, guestBytes())
    assertEquals(listOf(GUEST_ROW), rowsOf(Dataset.Guest))
  }

  @Test
  fun `a failed transition reopens the guest behind the blocking failure screen and keeps the lock`() =
      runTest {
        val world = world(claimed())
        world.transitions.start()
        runCurrent()

        val result =
            world.transitions.runTransition(TransitionKind.Switch) {
              world.fixture.controller.close()
              error("boom")
            }
        runCurrent()

        assertNull(result.await())
        assertEquals(Dataset.Guest, world.fixture.openDataset())
        assertEquals(
            TransitionKind.Switch,
            assertIs<TransitionState.Failed>(world.transitions.state.value).kind,
        )
        assertEquals(claimed(), world.fixture.retained.current)
        assertEquals(REFUSED, world.transitions.signOut().await())
        assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), world.fixture.links.state.value)
      }

  @Test
  fun `the welcome screen with its guest option is unreachable while a claim is held`() = runTest {
    val world = world(claimed())
    val startup =
        AppStartupViewModel(world.fixture.controller, world.fixture.links, backgroundScope)
    world.transitions.start()
    runCurrent()

    world.transitions.signOut().await()
    runCurrent()

    assertNotEquals(AppStartupUiState.Onboarding, startup.uiState.value)
    assertIs<AppStartupUiState.Ready>(startup.uiState.value)
    assertEquals(0, world.fixture.links.guestCalls)
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), world.fixture.links.state.value)
  }

  private fun guestBytes(): ByteArray =
      Files.readAllBytes(File(directory, "tallybook-${Dataset.Guest.id}.db").toPath())

  private fun rowsOf(dataset: Dataset): List<SyncAggregate> {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return TallybookDatabase(driver).selectAllAggregates()
    } finally {
      driver.close()
    }
  }

  private fun write(dataset: Dataset, row: SyncAggregate) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      val database = TallybookDatabase(driver)
      val store = SyncStateStore(database, Dispatchers.Unconfined)
      if (dataset is Dataset.Google && store.current() == null) {
        database.transaction {
          with(store) { this@transaction.create(dataset.subject, AssociationState.Ready) }
        }
        database.syncQueries.deleteAllOutbox()
      }
      database.upsertAggregateRaw(row)
    } finally {
      driver.close()
    }
  }
}
