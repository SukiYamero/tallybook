package com.kurobello.tallybook.ui.test

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.ui.ErasedElsewhereNoticeContent
import com.kurobello.tallybook.feature.erasure.viewmodel.NoticeUiState
import com.kurobello.tallybook.feature.onboarding.ui.OnboardingContent
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingActions
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erase_completed_body
import tallybook.shared.generated.resources.erased_elsewhere_body
import tallybook.shared.generated.resources.erased_elsewhere_body_unnamed
import tallybook.shared.generated.resources.erased_elsewhere_failed
import tallybook.shared.generated.resources.erased_elsewhere_ok
import tallybook.shared.generated.resources.erased_elsewhere_title
import tallybook.shared.generated.resources.retry

private const val DEVICE = "Pixel 8"

private class RecordingOnboardingActions : OnboardingActions {
  var understood = 0

  override fun onContinueWithGoogle() = Unit

  override fun onAllowDrive() = Unit

  override fun onUseAnotherAccount() = Unit

  override fun onSkip() = Unit

  override fun onBack() = Unit

  override fun onEraseNoticeUnderstood() {
    understood++
  }
}

@OptIn(ExperimentalTestApi::class)
class ErasedElsewhereNoticeHostTest {
  private var title = ""
  private var named = ""
  private var unnamed = ""
  private var ok = ""
  private var failed = ""
  private var retry = ""
  private var completed = ""

  // The text comes from the same resources the host draws, read where resources are available.
  @Composable
  private fun Labels() {
    title = stringResource(Res.string.erased_elsewhere_title)
    named = stringResource(Res.string.erased_elsewhere_body, DEVICE)
    unnamed = stringResource(Res.string.erased_elsewhere_body_unnamed)
    ok = stringResource(Res.string.erased_elsewhere_ok)
    failed = stringResource(Res.string.erased_elsewhere_failed)
    retry = stringResource(Res.string.retry)
    completed = stringResource(Res.string.erase_completed_body)
  }

  private fun ComposeUiTest.show(
      notice: NoticeUiState?,
      onboarding: Boolean = true,
      onUnderstood: () -> Unit = {},
      failures: Flow<Unit> = emptyFlow(),
      onRetry: () -> Unit = {},
  ) = setContent {
    TallybookTheme {
      Labels()
      ErasedElsewhereNoticeContent(notice, onboarding, onUnderstood, failures, onRetry)
    }
  }

  @Test
  fun theNoticeNamesTheOtherDeviceAndConfirmsOnce() = runComposeUiTest {
    var understood = 0
    show(NoticeUiState(DEVICE), onUnderstood = { understood++ })

    onNodeWithText(title).assertExists()
    onNodeWithText(named).assertExists()
    onAllNodes(hasClickAction()).assertCountEquals(1)
    onNodeWithText(ok).performClick()

    runOnIdle { assertEquals(1, understood) }
  }

  @Test
  fun anUnnamedNoticeUsesTheBodyWithoutADevice() = runComposeUiTest {
    show(NoticeUiState(null))

    onNodeWithText(unnamed).assertExists()
    onNodeWithText(named).assertDoesNotExist()
  }

  @Test
  fun noNoticeShowsNoDialog() = runComposeUiTest {
    show(notice = null)

    onNodeWithText(title).assertDoesNotExist()
  }

  @Test
  fun theNoticeNeverShowsOverADataset() = runComposeUiTest {
    show(NoticeUiState(DEVICE), onboarding = false)

    onNodeWithText(title).assertDoesNotExist()
    onNodeWithText(named).assertDoesNotExist()
  }

  @Test
  fun aFailureOffersRetryThatCallsBackOnce() = runComposeUiTest {
    val failures = Channel<Unit>(Channel.BUFFERED)
    var retries = 0
    show(notice = null, failures = failures.receiveAsFlow(), onRetry = { retries++ })

    failures.trySend(Unit)
    waitUntil { onAllNodes(hasText(failed)).fetchSemanticsNodes().isNotEmpty() }
    onNodeWithText(retry).performClick()

    runOnIdle { assertEquals(1, retries) }
    onNodeWithText(failed).assertDoesNotExist()
  }

  @Test
  fun aSecondFailureReplacesTheFirst() = runComposeUiTest {
    val failures = Channel<Unit>(Channel.BUFFERED)
    show(notice = null, failures = failures.receiveAsFlow())

    failures.trySend(Unit)
    failures.trySend(Unit)
    waitUntil { onAllNodes(hasText(failed)).fetchSemanticsNodes().isNotEmpty() }

    onAllNodes(hasText(failed)).assertCountEquals(1)
  }

  @Test
  fun theEraseCompletedNoticeShowsOnTheSignInOfItsAccountAndConfirmsOnce() = runComposeUiTest {
    val actions = RecordingOnboardingActions()
    setContent {
      TallybookTheme {
        Labels()
        OnboardingContent(
            uiState =
                OnboardingUiState.DriveAccess(
                    GoogleAccount("subject-A", "a@example.com", null),
                    eraseNoticePending = true,
                ),
            entry = OnboardingEntry.FirstLaunch,
            actions = actions,
        )
      }
    }

    onNodeWithText(title).assertExists()
    onNodeWithText(completed).assertExists()
    onNodeWithText(ok).performClick()

    runOnIdle { assertEquals(1, actions.understood) }
  }

  @Test
  fun withoutAPendingNoticeTheSignInShowsNoDialog() = runComposeUiTest {
    setContent {
      TallybookTheme {
        Labels()
        OnboardingContent(
            uiState =
                OnboardingUiState.DriveAccess(GoogleAccount("subject-B", "b@example.com", null)),
            entry = OnboardingEntry.FirstLaunch,
            actions = RecordingOnboardingActions(),
        )
      }
    }

    onNodeWithText(completed).assertDoesNotExist()
  }
}
