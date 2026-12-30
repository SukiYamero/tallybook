package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.platform.FakeNetworkMonitor
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import com.kurobello.tallybook.feature.association.viewmodel.DatasetAssociationGateway
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val SIGN_OUT_FAILS: suspend () -> DataOutcome<Unit> = {
  DataOutcome.Failure(DataError.Local(IOException("link")))
}

private object WindowNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/**
 * Everything the window could touch while the app is still linked to an account whose erasure
 * finished but whose sign-out is owed: the screen, the association offer, every dataset-creating
 * path and any Drive or token call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class Probe(
    private val test: TestScope,
    private val fixture: TransitionsFixture,
    private val transitions: DatasetTransitions,
) {
  private val harness = AssociationHarness(fixture, transitions, test)
  private val opensOfA = fixture.bootstrapped.count { it == A_DATASET }

  val startup =
      AppStartupViewModel(
          fixture.controller,
          fixture.links,
          test.backgroundScope,
          signOutPending = fixture.retained.signOutPending,
      )
  val offers =
      AssociationViewModel(
          gateway = DatasetAssociationGateway(transitions, harness.association),
          foreground = fixture.foreground,
          scope = test.backgroundScope,
      )

  suspend fun assertInert() {
    test.runCurrent()
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), fixture.links.state.value)
    assertEquals(A_DATASET.subject, fixture.retained.signOutOwed)

    // (a) selection: the guest opens, never the account's dataset.
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
    assertEquals(Dataset.Guest, fixture.openDataset())
    // (e) the screen is the welcome screen.
    assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
    // (b) no automatic sheet and no entry in Profile.
    assertFalse(offers.offerAvailable.value)
    assertNull(offers.uiState.value.sheet)
    offers.onOpenOffer()
    test.runCurrent()
    assertNull(offers.uiState.value.sheet)
    // (d) no Drive or token call: the inspection reads nothing.
    assertEquals(AssociationInspection.Retry, harness.association.inspect())
    // (c) no dataset is created, joined or merged for the account.
    harness.association.createFromSeeds().settle()
    harness.association.move().settle()
    harness.association.join(DatasetId.parse("0a1b2c3d-0009")!!).settle()
    harness.association.mergeGuestInto(A_DATASET).settle()

    assertEquals(emptyList(), harness.remote.log)
    assertEquals(0, harness.client.issued)
    assertNull(fixture.retained.current.recordOf(A_DATASET.subject))
    assertFalse(fixture.factory.exists(A_DATASET))
    assertEquals(opensOfA, fixture.bootstrapped.count { it == A_DATASET })
    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), fixture.links.state.value)
    assertEquals(A_DATASET.subject, fixture.retained.signOutOwed)
  }

  private suspend fun <T> kotlinx.coroutines.Deferred<T?>.settle() {
    test.runCurrent()
    assertNull(await())
  }
}

/**
 * The window between a finished Google erasure and its sign-out: the link is still the erased
 * account's, so nothing may treat the person as signed in to it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwedSignOutWindowTest {
  private lateinit var directory: File
  private val beds = mutableListOf<ErasureBed>()
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("owed-sign-out").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ErasureBed::close)
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `after an erasure whose sign-out failed the window is inert without a restart`() = runTest {
    val drive = newFakeDrive().also { it.seedFile("base-1", SyncFileKind.Base) }
    val bed = ErasureBed(this, directory, retainedOf(recordA()), drive).also(beds::add)
    bed.seed(A_DATASET, A_ROW)
    bed.start()
    bed.fixture.links.signOutResult = SIGN_OUT_FAILS

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertNull(bed.recordOf(ACCOUNT_A))
    Probe(this, bed.fixture, bed.transitions).assertInert()
  }

  @Test
  fun `after a restart that cannot finish the owed sign-out the window is inert`() = runTest {
    val restarted = restartedInWindow()

    restarted.transitions.start()
    runCurrent()

    // Recovery tried to sign out, failed and kept the flag for the next start.
    assertEquals(1, restarted.fixture.links.signOutCalls)
    Probe(this, restarted.fixture, restarted.transitions).assertInert()
  }

  @Test
  fun `welcome to guest clears the owed flag and ends the window`() = runTest {
    val restarted = restartedInWindow()
    restarted.transitions.start()
    runCurrent()
    val startup =
        AppStartupViewModel(
            restarted.fixture.controller,
            restarted.fixture.links,
            backgroundScope,
            signOutPending = restarted.fixture.retained.signOutPending,
        )
    runCurrent()
    assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
    val signOutsBefore = restarted.fixture.links.signOutCalls

    OnboardingViewModel(
            OnboardingEntry.FirstLaunch,
            restarted.fixture.links,
            restarted.fixture.retained,
            FakeNetworkMonitor(),
            unwatchedDriveNotice(),
            backgroundScope,
        )
        .onSkip()
    runCurrent()

    assertEquals(DataOutcome.Success(AccountLink.Guest), restarted.fixture.links.state.value)
    assertNull(restarted.fixture.retained.signOutOwed)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        restarted.transitions.state.value,
    )
    assertTrue(startup.uiState.value is AppStartupUiState.Ready)
    assertEquals(signOutsBefore, restarted.fixture.links.signOutCalls)
  }

  /** The state a kill leaves after the erasure's clear and before its sign-out. */
  private fun TestScope.restartedInWindow(): Restarted {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true).also(fixtures::add)
    fixture.retained.set(RetainedState.Empty)
    fixture.retained.signOutOwed = A_DATASET.subject
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    fixture.links.signOutResult = SIGN_OUT_FAILS
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    val storage = AssociationStorage(fixture.controller, fixture.factory, WindowNode, dispatcher)
    val recovery =
        DatasetRecovery(
            fixture.retained,
            storage,
            GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None),
            NoOrphanLedger,
            RecordingOrphanReporter(),
            fixture.links,
            DataFailureReporter.None,
        )
    return Restarted(fixture, fixture.transitions(backgroundScope, recovery))
  }

  private class Restarted(val fixture: TransitionsFixture, val transitions: DatasetTransitions)
}
