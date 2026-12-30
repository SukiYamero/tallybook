package com.kurobello.tallybook.feature.onboarding.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.FakeRetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.unwatchedDriveNotice
import com.kurobello.tallybook.core.data.platform.FakeNetworkMonitor
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingUiState
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

private const val SETTLE_ROUNDS = 5

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OnboardingViewModelScopeHostTest {
  @BeforeTest
  fun setMain() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
  }

  @AfterTest
  fun resetMain() {
    Dispatchers.resetMain()
  }

  @Test
  fun `the welcome screen works again after a sign-in and a sign-out in one process`() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val retained = FakeRetainedDatasetRepository()
    val network = FakeNetworkMonitor()
    val koin = koinApplication {
      modules(
          module {
            viewModel { parameters ->
              OnboardingViewModel(
                  parameters.get(),
                  links,
                  retained,
                  network,
                  unwatchedDriveNotice(),
              )
            }
          }
      )
    }
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val clock = ImmediateFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val composition = Composition(UnitApplier(), recomposer)
    val recomposerJob = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    val appearances = mutableListOf<OnboardingViewModel>()
    try {
      composition.setContent {
        KoinIsolatedContext(koin) {
          CompositionLocalProvider(
              LocalLifecycleOwner provides activity.get(),
              LocalViewModelStoreOwner provides activity.get(),
              LocalSavedStateRegistryOwner provides activity.get(),
          ) {
            WelcomeWhileUndecided(links, appearances)
          }
        }
      }
      // State read by the composition lands one round after the flow that sets it.
      fun settle() =
          repeat(SETTLE_ROUNDS) {
            Snapshot.sendApplyNotifications()
            runCurrent()
          }
      settle()
      val first = appearances.single()

      first.onContinueWithGoogle()
      settle()
      first.onAllowDrive()
      settle()
      assertEquals(
          DataOutcome.Success(AccountLink.Google(links.connectedAccounts.single())),
          links.state.value,
      )
      links.signOut()
      settle()

      val second = appearances.last()
      assertNotSame(first, second, "the welcome screen came back on the view model that finished")
      second.onContinueWithGoogle()
      settle()
      assertEquals(2, links.signInCalls)
      assertIs<OnboardingUiState.DriveAccess>(second.uiState.value)
    } finally {
      composition.dispose()
      recomposer.close()
      recomposerJob.cancel()
      activity.pause().stop().destroy()
    }
  }
}

// The route is on screen only while no choice was made, as the app shows it.
@Composable
private fun WelcomeWhileUndecided(
    links: FakeAccountLinkRepository,
    appearances: MutableList<OnboardingViewModel>,
) {
  val link by links.state.collectAsState()
  if ((link as DataOutcome.Success).data == AccountLink.Undecided) {
    val viewModel = rememberOnboardingViewModel(OnboardingEntry.FirstLaunch)
    SideEffect { if (appearances.lastOrNull() !== viewModel) appearances += viewModel }
  }
}

private class UnitApplier : AbstractApplier<Unit>(Unit) {
  override fun insertTopDown(index: Int, instance: Unit) = Unit

  override fun insertBottomUp(index: Int, instance: Unit) = Unit

  override fun remove(index: Int, count: Int) = Unit

  override fun move(from: Int, to: Int, count: Int) = Unit

  override fun onClear() = Unit
}

private class ImmediateFrameClock : MonotonicFrameClock {
  override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0L)
}
