package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetTransitionsTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("transitions").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `a guest starts on the guest dataset and nothing is offered`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
    assertEquals(listOf<Dataset>(Dataset.Guest), fixture.bootstrapped)
  }

  @Test
  fun `a first launch opens the guest dataset while onboarding is shown`() = runTest {
    val fixture = fixture()
    fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
  }

  @Test
  fun `a linked account without a record opens the guest and offers association`() = runTest {
    val fixture = fixture()
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
        transitions.state.value,
    )
  }

  @Test
  fun `a record of the linked account opens its dataset and offers the merge only with guest data`() =
      runTest {
        listOf(true, false).forEach { guestHasData ->
          val fixture = fixture()
          fixture.guestHasUserData = { DataOutcome.Success(guestHasData) }
          fixture.linkGoogleWithRecord()
          val transitions = fixture.transitions(backgroundScope)

          transitions.start()
          runCurrent()

          assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
          assertEquals(
              TransitionState.Idle(
                  StartupSelection.OpenGoogle(
                      TEST_GOOGLE_DATASET,
                      DatasetAccess.Linked,
                      guestHasData,
                  )
              ),
              transitions.state.value,
          )
        }
      }

  @Test
  fun `a failed guest data read counts as no data and never blocks the Google dataset`() = runTest {
    val fixture = fixture()
    fixture.guestHasUserData = { DataOutcome.Failure(DataError.Local(IllegalStateException())) }
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(
            StartupSelection.OpenGoogle(TEST_GOOGLE_DATASET, DatasetAccess.Linked, false)
        ),
        transitions.state.value,
    )
  }

  @Test
  fun `the guest data is read only when the Google dataset is about to open`() = runTest {
    val fixture = fixture()
    var reads = 0
    fixture.guestHasUserData = {
      reads++
      DataOutcome.Success(false)
    }
    fixture.transitions(backgroundScope).start()
    runCurrent()

    assertEquals(0, reads)
  }

  @Test
  fun `a record of another account never blocks and the association is offered`() = runTest {
    val fixture = fixture()
    val other = Dataset.Google(TEST_GOOGLE_DATASET.id, "another-subject")
    fixture.retained.set(RetainedRecord(other, guestClaim = GuestClaim.None))
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
        transitions.state.value,
    )
  }

  @Test
  fun `an unreadable link opens the guest dataset with the error`() = runTest {
    val fixture = fixture()
    val error = DataError.Local(IllegalStateException())
    fixture.links.state.value = DataOutcome.Failure(error)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.GuestWithError(error)),
        transitions.state.value,
    )
  }

  @Test
  fun `retrying the selection reads the inputs again`() = runTest {
    val fixture = fixture()
    var reads = 0
    fixture.guestHasUserData = {
      reads++
      DataOutcome.Success(false)
    }
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(1, reads)

    transitions.retrySelection()
    runCurrent()

    assertEquals(2, reads)
    assertEquals(1, fixture.bootstrapped.size)
  }

  @Test
  fun `retrying an error other than a missing file keeps the record`() = runTest {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true).also(fixtures::add)
    fixture.linkGoogleWithRecord()
    val error = DataError.Local(IllegalStateException())
    fixture.links.state.value = DataOutcome.Failure(error)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    transitions.retrySelection()
    runCurrent()

    assertEquals(
        TransitionState.Idle(StartupSelection.GuestWithError(error)),
        transitions.state.value,
    )
    assertEquals(
        RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None),
        fixture.retained.only,
    )
  }

  @Test
  fun `a failed startup shows Failed and a retry opens the dataset`() = runTest {
    val fixture = fixture(bootstrap = { _, call -> failFirst(call) })
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    val failed = assertIs<TransitionState.Failed>(transitions.state.value)
    assertEquals(TransitionKind.Startup, failed.kind)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    // The guest open was the attempt that failed, so it is not repeated while recovering.
    assertEquals(1, fixture.bootstrapped.size)

    failed.retry()
    failed.retry()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(2, fixture.bootstrapped.size)
    assertIs<TransitionState.Idle>(transitions.state.value)
  }

  @Test
  fun `recovery runs before the selection opens anything`() = runTest {
    val fixture = fixture()
    val events = mutableListOf<String>()
    val recovery = StartupRecovery { events += "recover:${fixture.bootstrapped.size}" }

    fixture.transitions(backgroundScope, recovery).start()
    runCurrent()

    assertEquals(listOf("recover:0"), events)
    assertEquals(Dataset.Guest, fixture.openDataset())
  }

  @Test
  fun `start is idempotent`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    transitions.start()
    runCurrent()
    transitions.start()
    runCurrent()

    assertEquals(1, fixture.bootstrapped.size)
  }

  @Test
  fun `signing out while a Google dataset is open closes it and opens the guest`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
    val seen = recordStates(transitions)

    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertTrue(fixture.factory.driversOf(TEST_GOOGLE_DATASET).single().isClosed)
    assertTrue(TransitionState.Working(TransitionKind.SignOut) in seen)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
  }

  @Test
  fun `signOut through the transitions signs out and the change switches the dataset`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    transitions.signOut()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
  }

  @Test
  fun `a failed sign out reports Failed and keeps the open dataset`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    fixture.links.signOutResult = { DataOutcome.Failure(DataError.Local(IllegalStateException())) }
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    transitions.signOut()
    runCurrent()

    assertEquals(
        TransitionKind.SignOut,
        assertIs<TransitionState.Failed>(transitions.state.value).kind,
    )
    assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
  }

  @Test
  fun `linking without a record offers association without switching anything`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    val seen = recordStates(transitions)

    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    runCurrent()

    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
        transitions.state.value,
    )
    assertFalse(seen.any { it is TransitionState.Working })
    assertEquals(1, fixture.bootstrapped.size)
  }

  @Test
  fun `a record that appears for the linked account opens its dataset`() = runTest {
    val fixture = fixture()
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(Dataset.Guest, fixture.openDataset())
    val seen = recordStates(transitions)

    fixture.retained.retain(TEST_GOOGLE_DATASET, guestPendingErase = true)
    runCurrent()

    assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
    assertTrue(TransitionState.Working(TransitionKind.Switch) in seen)
  }

  @Test
  fun `rapid link changes apply in order and end on the latest`() = runTest {
    val gate = CompletableDeferred<Unit>()
    val fixture =
        fixture(
            bootstrap = { dataset, _ ->
              if (dataset is Dataset.Google) gate.await()
              DataOutcome.Success(Unit)
            }
        )
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    fixture.linkGoogleWithRecord()
    runCurrent()
    assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
    assertEquals(listOf(Dataset.Guest, TEST_GOOGLE_DATASET, Dataset.Guest), fixture.bootstrapped)
  }

  @Test
  fun `transitions run one at a time in the order they were requested`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)
    val events = mutableListOf<String>()
    val firstGate = CompletableDeferred<Unit>()

    val first =
        transitions.runTransition(TransitionKind.Switch) {
          events += "first:start"
          firstGate.await()
          events += "first:end"
          1
        }
    val second =
        transitions.runTransition(TransitionKind.Switch) {
          events += "second:start"
          2
        }
    runCurrent()
    assertEquals(listOf("first:start"), events)

    firstGate.complete(Unit)
    runCurrent()

    assertEquals(listOf("first:start", "first:end", "second:start"), events)
    assertEquals(1, first.await())
    assertEquals(2, second.await())
    assertIs<TransitionState.Idle>(transitions.state.value)
  }

  @Test
  fun `a failure after the session closed runs the cleanups then reopens the guest`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    val events = mutableListOf<String>()

    val result =
        transitions.runTransition(TransitionKind.Switch) {
          onFailure { events += "registered first" }
          onFailure { events += "registered second, active=${fixture.controller.active.value}" }
          fixture.controller.close()
          error("boom")
        }
    runCurrent()

    assertNull(result.await())
    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(listOf("registered second, active=None", "registered first"), events)
    assertEquals(
        TransitionKind.Switch,
        assertIs<TransitionState.Failed>(transitions.state.value).kind,
    )
  }

  @Test
  fun `a failed transition retries the same block once`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)
    var runs = 0

    transitions.runTransition(TransitionKind.Switch) {
      runs++
      check(runs > 1) { "first attempt fails" }
    }
    runCurrent()
    val failed = assertIs<TransitionState.Failed>(transitions.state.value)

    failed.retry()
    failed.retry()
    runCurrent()

    assertEquals(2, runs)
    assertIs<TransitionState.Idle>(transitions.state.value)
  }

  @Test
  fun `progress is published while working and dropped afterwards`() = runTest {
    val fixture = fixture()
    val transitions = fixture.transitions(backgroundScope)
    val gate = CompletableDeferred<Unit>()

    transitions.runTransition(TransitionKind.Switch) {
      reportProgress(0.4f)
      gate.await()
      reportProgress(5f)
    }
    runCurrent()
    assertEquals(TransitionState.Working(TransitionKind.Switch, 0.4f), transitions.state.value)

    gate.complete(Unit)
    runCurrent()
    assertIs<TransitionState.Idle>(transitions.state.value)
  }

  @Test
  fun `nothing starts while the app is in the background and the change applies at the next start`() =
      runTest {
        val fixture = fixture()
        fixture.foreground.set(false)
        fixture.linkGoogleWithRecord()
        val transitions = fixture.transitions(backgroundScope)

        transitions.start()
        runCurrent()
        assertEquals(ActiveDataset.None, fixture.controller.active.value)
        assertEquals(TransitionState.Idle(null), transitions.state.value)

        fixture.foreground.set(true)
        runCurrent()
        assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
      }

  @Test
  fun `a link change seen in the background never closes the open session`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    val session = (fixture.controller.active.value as ActiveDataset.Open).session

    fixture.foreground.set(false)
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    runCurrent()
    assertEquals(ActiveDataset.Open(session), fixture.controller.active.value)
    assertFalse(session.scope.closed)

    fixture.foreground.set(true)
    runCurrent()
    assertEquals(Dataset.Guest, fixture.openDataset())
  }

  private fun TestScope.fixture(
      bootstrap: suspend (Dataset, Int) -> DataOutcome<Unit> = { _, _ -> DataOutcome.Success(Unit) }
  ): TransitionsFixture =
      TransitionsFixture(this, directory, bootstrap = bootstrap).also(fixtures::add)

  private fun failFirst(call: Int): DataOutcome<Unit> =
      if (call == 1) DataOutcome.Failure(DataError.Local(IllegalStateException()))
      else DataOutcome.Success(Unit)

  private fun TestScope.recordStates(transitions: DatasetTransitions): List<TransitionState> {
    val seen = mutableListOf<TransitionState>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      transitions.state.collect { seen += it }
    }
    return seen
  }
}
