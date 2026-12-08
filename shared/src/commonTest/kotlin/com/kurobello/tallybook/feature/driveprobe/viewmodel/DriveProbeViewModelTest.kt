package com.kurobello.tallybook.feature.driveprobe.viewmodel

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.network.google.DriveProbeReport
import com.kurobello.tallybook.core.network.google.DriveProbeRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
internal class DriveProbeViewModelTest {
  private val report = DriveProbeReport(results = emptyList(), leftoverFiles = 0)

  @Test
  fun guestCannotRunTheProbe() = runTest {
    val runs = mutableListOf<GoogleAccount>()
    val viewModel =
        viewModel(FakeAccountLinkRepository(AccountLink.Guest)) {
          runs += it
          GoogleAccessResult.Success(report)
        }
    runCurrent()

    viewModel.onRun()
    runCurrent()

    assertFalse(viewModel.uiState.value.canRun)
    assertTrue(runs.isEmpty())
  }

  @Test
  fun linkedAccountRunsOnceAndShowsTheReport() = runTest {
    val runs = mutableListOf<GoogleAccount>()
    val gate = CompletableDeferred<Unit>()
    val viewModel =
        viewModel(FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))) {
          runs += it
          gate.await()
          GoogleAccessResult.Success(report)
        }
    runCurrent()

    viewModel.onRun()
    viewModel.onRun()
    runCurrent()
    assertTrue(viewModel.uiState.value.isRunning)
    gate.complete(Unit)
    runCurrent()

    assertEquals(listOf(TEST_GOOGLE_ACCOUNT), runs)
    assertEquals(report, viewModel.uiState.value.report)
    assertFalse(viewModel.uiState.value.isRunning)
  }

  @Test
  fun failedAuthorizationIsShownAndAllowsRetry() = runTest {
    val viewModel =
        viewModel(FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))) {
          GoogleAccessResult.Failure(GoogleAccessError.Cancelled)
        }
    runCurrent()

    viewModel.onRun()
    runCurrent()

    assertEquals(GoogleAccessError.Cancelled, viewModel.uiState.value.error)
    assertTrue(viewModel.uiState.value.canRun)
  }

  private fun TestScope.viewModel(
      links: FakeAccountLinkRepository,
      runner: suspend (GoogleAccount) -> GoogleAccessResult<DriveProbeReport>,
  ) = DriveProbeViewModel(links, DriveProbeRunner { runner(it) }, backgroundScope)
}
