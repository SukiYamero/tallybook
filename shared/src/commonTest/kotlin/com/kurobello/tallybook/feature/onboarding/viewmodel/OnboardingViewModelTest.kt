package com.kurobello.tallybook.feature.onboarding.viewmodel

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.FakeRetainedDatasetRepository
import com.kurobello.tallybook.core.data.platform.FakeNetworkMonitor
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorStrings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.sign_out_blocked_migration
import tallybook.shared.generated.resources.sign_out_blocked_migration_pending

@OptIn(ExperimentalCoroutinesApi::class)
internal class OnboardingViewModelTest {

  @Test
  fun duplicateSignInStartsOneNativeRequest() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val result = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    links.signInResult = { result.await() }
    val viewModel = viewModel(links)

    viewModel.onContinueWithGoogle()
    viewModel.onContinueWithGoogle()
    runCurrent()
    assertEquals(1, links.signInCalls)
    assertTrue(viewModel.uiState.value.isBusy)

    result.complete(GoogleAccessResult.Success(TEST_GOOGLE_ACCOUNT))
    runCurrent()

    assertEquals(
        TEST_GOOGLE_ACCOUNT,
        assertIs<OnboardingUiState.DriveAccess>(viewModel.uiState.value).account,
    )
    assertTrue(links.connectedAccounts.isEmpty(), "Drive waits for an explicit Allow")
  }

  @Test
  fun signInFailureStaysOnWelcomeWithTheError() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.signInResult = { GoogleAccessResult.Failure(GoogleAccessError.ConfigurationMissing) }
    val viewModel = viewModel(links)

    viewModel.onContinueWithGoogle()
    runCurrent()

    assertEquals(
        OnboardingUiState.Welcome(error = GoogleAccessError.ConfigurationMissing),
        viewModel.uiState.value,
    )
  }

  @Test
  fun allowingDriveLinksTheAccountAndFinishes() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val viewModel = viewModel(links)
    viewModel.onAllowDrive()
    runCurrent()
    assertTrue(links.connectedAccounts.isEmpty(), "Drive needs a signed-in account first")

    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    viewModel.onAllowDrive()
    runCurrent()

    assertEquals(listOf(TEST_GOOGLE_ACCOUNT), links.connectedAccounts)
    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
    assertEquals(DataOutcome.Success(AccountLink.Google(TEST_GOOGLE_ACCOUNT)), links.state.value)
  }

  @Test
  fun deniedDriveKeepsTheExplanationWithTheErrorAndNothingLinked() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.PermissionDenied) }
    val viewModel = viewModel(links)

    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    runCurrent()

    assertEquals(
        OnboardingUiState.DriveAccess(
            TEST_GOOGLE_ACCOUNT,
            error = GoogleAccessError.PermissionDenied,
        ),
        viewModel.uiState.value,
    )
    assertEquals(DataOutcome.Success(AccountLink.Undecided), links.state.value)
  }

  @Test
  fun backFromDriveCancelsTheRequestAndReturnsToWelcome() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val pending = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    links.connectResult = { pending.await() }
    val viewModel = viewModel(links)
    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    runCurrent()

    viewModel.onBack()
    pending.complete(GoogleAccessResult.Success(TEST_GOOGLE_ACCOUNT))
    runCurrent()

    assertEquals(OnboardingUiState.Welcome(), viewModel.uiState.value)
    assertEquals(DataOutcome.Success(AccountLink.Undecided), links.state.value)
  }

  @Test
  fun skippingOnFirstLaunchRecordsGuestAndFinishes() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val viewModel = viewModel(links)

    viewModel.onSkip()
    runCurrent()

    assertEquals(1, links.guestCalls)
    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
  }

  @Test
  fun skippingAfterDeniedDriveStillRecordsGuest() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.Cancelled) }
    val viewModel = viewModel(links)
    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    runCurrent()

    viewModel.onSkip()
    runCurrent()

    assertEquals(DataOutcome.Success(AccountLink.Guest), links.state.value)
    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
  }

  @Test
  fun failedGuestChoiceStaysWithAnError() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.guestFails = true
    val viewModel = viewModel(links)

    viewModel.onSkip()
    runCurrent()

    assertEquals(
        OnboardingUiState.Welcome(error = GoogleAccessError.LocalStorage),
        viewModel.uiState.value,
    )
  }

  @Test
  fun skippingFromProfileClosesWithoutTouchingTheLink() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Guest)
    val viewModel = viewModel(links, OnboardingEntry.Profile)

    viewModel.onSkip()
    runCurrent()

    assertEquals(0, links.guestCalls)
    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
  }

  @Test
  fun backOnWelcomeClosesOnlyFromProfile() = runTest {
    val firstLaunch = viewModel(FakeAccountLinkRepository(AccountLink.Undecided))
    firstLaunch.onBack()
    runCurrent()
    assertEquals(OnboardingUiState.Welcome(), firstLaunch.uiState.value)

    val profile = viewModel(FakeAccountLinkRepository(), OnboardingEntry.Profile)
    profile.onBack()
    assertEquals(OnboardingEffect.Finished, profile.effects.first())
  }

  @Test
  fun theEraseCompletedNoticeShowsOnTheSignInOfItsAccountBeforeDriveIsLinked() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    retained.eraseCompletedNotices += TEST_GOOGLE_ACCOUNT.subject
    val viewModel = viewModel(links, retained = retained)

    viewModel.onContinueWithGoogle()
    runCurrent()

    assertEquals(
        OnboardingUiState.DriveAccess(TEST_GOOGLE_ACCOUNT, eraseNoticePending = true),
        viewModel.uiState.value,
    )
    viewModel.onAllowDrive()
    viewModel.onSkip()
    viewModel.onBack()
    runCurrent()
    assertTrue(links.connectedAccounts.isEmpty(), "the notice comes before the association")
    assertEquals(0, links.guestCalls)
    assertTrue(viewModel.uiState.value is OnboardingUiState.DriveAccess)
  }

  @Test
  fun anotherAccountNeverShowsOrConsumesTheNotice() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    retained.eraseCompletedNotices += "subject-A"
    links.signInResult = {
      GoogleAccessResult.Success(GoogleAccount("subject-B", "b@example.com", "B"))
    }
    val viewModel = viewModel(links, retained = retained)

    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    runCurrent()

    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
    assertEquals(setOf("subject-A"), retained.eraseCompletedNotices)
    assertEquals(0, retained.acknowledgeEraseCompletedCalls)
  }

  @Test
  fun understoodConsumesOnlyThatAccountsNoticeOnceAndTheSignInContinues() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    retained.eraseCompletedNotices += setOf(TEST_GOOGLE_ACCOUNT.subject, "subject-B")
    val viewModel = viewModel(links, retained = retained)
    viewModel.onContinueWithGoogle()
    runCurrent()

    viewModel.onEraseNoticeUnderstood()
    viewModel.onEraseNoticeUnderstood()
    runCurrent()

    assertEquals(1, retained.acknowledgeEraseCompletedCalls)
    assertEquals(setOf("subject-B"), retained.eraseCompletedNotices)
    assertEquals(OnboardingUiState.DriveAccess(TEST_GOOGLE_ACCOUNT), viewModel.uiState.value)
    viewModel.onAllowDrive()
    runCurrent()
    assertEquals(listOf(TEST_GOOGLE_ACCOUNT), links.connectedAccounts)
    assertEquals(OnboardingEffect.Finished, viewModel.effects.first())
  }

  @Test
  fun aFailedAcknowledgeKeepsTheNoticeForAnotherTap() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    retained.eraseCompletedNotices += TEST_GOOGLE_ACCOUNT.subject
    val viewModel = viewModel(links, retained = retained)
    viewModel.onContinueWithGoogle()
    runCurrent()

    retained.failEraseNoticeAcknowledge = true
    viewModel.onEraseNoticeUnderstood()
    runCurrent()
    assertEquals(
        OnboardingUiState.DriveAccess(TEST_GOOGLE_ACCOUNT, eraseNoticePending = true),
        viewModel.uiState.value,
    )
    assertEquals(setOf(TEST_GOOGLE_ACCOUNT.subject), retained.eraseCompletedNotices)

    retained.failEraseNoticeAcknowledge = false
    viewModel.onEraseNoticeUnderstood()
    runCurrent()
    assertEquals(2, retained.acknowledgeEraseCompletedCalls)
    assertEquals(OnboardingUiState.DriveAccess(TEST_GOOGLE_ACCOUNT), viewModel.uiState.value)
    assertTrue(retained.eraseCompletedNotices.isEmpty())
  }

  @Test
  fun anUnreadableNoticeStoreStopsTheSignInWithoutSkippingTheNotice() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    retained.eraseCompletedNotices += TEST_GOOGLE_ACCOUNT.subject
    retained.failEraseNoticeRead = true
    val viewModel = viewModel(links, retained = retained)

    viewModel.onContinueWithGoogle()
    runCurrent()

    assertEquals(
        OnboardingUiState.Welcome(error = GoogleAccessError.LocalStorage),
        viewModel.uiState.value,
    )
    assertEquals(setOf(TEST_GOOGLE_ACCOUNT.subject), retained.eraseCompletedNotices)
  }

  @Test
  fun aSwitchRefusedByTheLockWhileOnlineShowsThePendingMessage() = runTest {
    val error = refusedSwitchError(online = true)

    assertEquals(GoogleAccessError.MigrationPending, error)
    assertEquals(
        Res.string.sign_out_blocked_migration_pending,
        googleAccessErrorStrings.getValue(error),
    )
  }

  @Test
  fun aSwitchRefusedByTheLockWhileOfflineShowsTheOfflineMessage() = runTest {
    val error = refusedSwitchError(online = false)

    assertEquals(GoogleAccessError.MigrationPendingOffline, error)
    assertEquals(Res.string.sign_out_blocked_migration, googleAccessErrorStrings.getValue(error))
  }

  @Test
  fun theNetworkIsReadWhenTheSwitchIsRefused() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.MigrationPending) }
    val network = FakeNetworkMonitor(true)
    val viewModel = viewModel(links, network = network)
    viewModel.onContinueWithGoogle()
    runCurrent()
    network.state.value = false

    viewModel.onAllowDrive()
    runCurrent()

    assertEquals(GoogleAccessError.MigrationPendingOffline, viewModel.uiState.value.error)
  }

  @Test
  fun aTransientFirstEmissionOfOfflineDoesNotChooseTheOfflineMessage() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.MigrationPending) }
    val flickering =
        object : NetworkMonitor {
          override val available: Flow<Boolean> = flowOf(false, true)

          override suspend fun currentlyAvailable(): Boolean = true
        }
    val viewModel = viewModel(links, network = flickering)
    viewModel.onContinueWithGoogle()
    runCurrent()

    viewModel.onAllowDrive()
    runCurrent()

    assertEquals(GoogleAccessError.MigrationPending, viewModel.uiState.value.error)
  }

  private suspend fun TestScope.refusedSwitchError(online: Boolean): GoogleAccessError {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.MigrationPending) }
    val viewModel = viewModel(links, network = FakeNetworkMonitor(online))
    viewModel.onContinueWithGoogle()
    runCurrent()
    viewModel.onAllowDrive()
    runCurrent()
    return assertNotNull(viewModel.uiState.value.error)
  }

  private fun TestScope.viewModel(
      links: FakeAccountLinkRepository,
      entry: OnboardingEntry = OnboardingEntry.FirstLaunch,
      retained: FakeRetainedDatasetRepository = FakeRetainedDatasetRepository(),
      network: NetworkMonitor = FakeNetworkMonitor(true),
  ) = OnboardingViewModel(entry, links, retained, network, backgroundScope)
}
