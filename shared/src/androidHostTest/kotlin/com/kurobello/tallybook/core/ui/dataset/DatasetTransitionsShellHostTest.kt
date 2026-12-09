package com.kurobello.tallybook.core.ui.dataset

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
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_DATASET
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.TransitionsFixture
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import java.io.File
import java.nio.file.Files
import java.sql.Driver
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class DatasetTransitionsShellHostTest {
  @Test
  fun `a switch requested while the frame clock is paused waits for the resume and never fails`() =
      runTest {
        withSuite {
          transitions.start()
          settle()
          assertEquals(Dataset.Guest, fixture.openDataset())
          val host = attach()
          val states = recordStates()

          // Activity.stop: the window recomposer stops producing frames.
          host.clock.pause()
          fixture.linkGoogleWithRecord()
          settle()

          assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
          assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

          scope.testScheduler.advanceTimeBy(24.hours)
          settle()

          assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
          assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

          // Activity.start: the first frame lets the shell leave composition and the close finish.
          host.clock.resume()
          settle()

          assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
          assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)
          assertEquals(
              TransitionState.Idle(StartupSelection.OpenGoogle(TEST_GOOGLE_DATASET, false)),
              transitions.state.value,
          )
          assertFalse(states.any { it is TransitionState.Failed })
        }
      }

  @Test
  fun `a transition survives the disposal of the shell its own close causes`() = runTest {
    withSuite {
      transitions.start()
      settle()
      val host = attach()
      var afterClose = false
      val progress = CompletableDeferred<Unit>()

      val job =
          transitions.runTransition(TransitionKind.Switch) {
            fixture.controller.close()
            afterClose = true
            progress.await()
            fixture.controller.open(TEST_GOOGLE_DATASET)
          }
      settle()

      assertTrue(afterClose)
      assertTrue(host.showsLoading)
      assertTrue(job.isActive)
      assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

      progress.complete(Unit)
      settle()

      assertTrue(job.isCompleted)
      assertFalse(job.isCancelled)
      assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)
      assertIs<TransitionState.Idle>(transitions.state.value)
    }
  }

  @Test
  fun `a sign out while a Google shell is composed closes it and shows the guest shell`() =
      runTest {
        withSuite {
          fixture.linkGoogleWithRecord()
          transitions.start()
          settle()
          val host = attach()
          assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)

          fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
          settle()

          assertEquals(Dataset.Guest, host.shownDataset)
          assertTrue(fixture.factory.driversOf(TEST_GOOGLE_DATASET).single().isClosed)
        }
      }
}

private suspend fun TestScope.withSuite(block: suspend TransitionsShellSuite.() -> Unit) {
  val suite = TransitionsShellSuite(this)
  try {
    suite.block()
  } finally {
    suite.close()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class TransitionsShellSuite(val scope: TestScope) {
  private val directory: File = Files.createTempDirectory("transitions-shell").toFile()

  // DriverManager can already be initialized by tests using a different Robolectric loader.
  private val jdbc =
      Class.forName("org.sqlite.JDBC")
          .asSubclass(Driver::class.java)
          .getDeclaredConstructor()
          .newInstance()
          .also(DriverManager::registerDriver)
  val fixture = TransitionsFixture(scope, directory)
  val transitions: DatasetTransitions = fixture.transitions(scope.backgroundScope)
  private val activity: ActivityController<ComponentActivity> =
      Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val hosts = mutableListOf<TransitionsShellHost>()

  fun attach(): TransitionsShellHost =
      TransitionsShellHost(scope, activity.get(), fixture).also {
        hosts += it
        settle()
      }

  fun recordStates(): List<TransitionState> {
    val seen = mutableListOf<TransitionState>()
    scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
      transitions.state.collect { seen += it }
    }
    return seen
  }

  fun settle() {
    repeat(SETTLE_ROUNDS) {
      Snapshot.sendApplyNotifications()
      scope.runCurrent()
    }
  }

  suspend fun close() {
    try {
      hosts.forEach { it.close() }
      activity.pause().stop().destroy()
      hosts.forEach { it.finish() }
    } finally {
      try {
        fixture.close()
      } finally {
        try {
          DriverManager.deregisterDriver(jdbc)
        } finally {
          directory.deleteRecursively()
        }
      }
    }
  }

  private companion object {
    const val SETTLE_ROUNDS = 5
  }
}

/** Composes the shell the way the app does, on a frame clock the test can pause. */
private class TransitionsShellHost(
    scope: TestScope,
    activity: ComponentActivity,
    fixture: TransitionsFixture,
) {
  var shownDataset: Dataset? = null
    private set

  var showsLoading = false
    private set

  val clock = PausableFrameClock()
  private val recomposer = Recomposer(scope.coroutineContext + clock)
  private val composition = Composition(TransitionsApplier(), recomposer)
  private val job: Job = scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }

  init {
    composition.setContent {
      CompositionLocalProvider(
          LocalLifecycleOwner provides activity,
          LocalViewModelStoreOwner provides activity,
          LocalSavedStateRegistryOwner provides activity,
      ) {
        val active by fixture.controller.active.collectAsState()
        val session = (active as? ActiveDataset.Open)?.session
        val loading: @Composable () -> Unit = {
          SideEffect {
            showsLoading = true
            shownDataset = null
          }
        }
        if (session == null) {
          loading()
        } else {
          DatasetSessionShell(fixture.controller, session.key, loading) {
            val dataset = LocalDatasetScope.current.get<Dataset>()
            SideEffect {
              showsLoading = false
              shownDataset = dataset
            }
          }
        }
      }
    }
  }

  fun close() {
    composition.dispose()
    recomposer.close()
  }

  suspend fun finish() {
    job.join()
  }
}

private class PausableFrameClock : MonotonicFrameClock {
  private val running = MutableStateFlow(true)

  fun pause() {
    running.value = false
  }

  fun resume() {
    running.value = true
  }

  override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
    running.first { it }
    return onFrame(0)
  }
}

private class TransitionsApplier : AbstractApplier<Unit>(Unit) {
  override fun insertTopDown(index: Int, instance: Unit) = Unit

  override fun insertBottomUp(index: Int, instance: Unit) = Unit

  override fun remove(index: Int, count: Int) = Unit

  override fun move(from: Int, to: Int, count: Int) = Unit

  override fun onClear() = Unit
}
