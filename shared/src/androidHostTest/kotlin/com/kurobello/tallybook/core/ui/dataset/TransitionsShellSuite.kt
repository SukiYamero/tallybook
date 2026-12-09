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
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.TransitionsFixture
import com.kurobello.tallybook.core.model.dataset.Dataset
import java.io.File
import java.nio.file.Files
import java.sql.Driver
import java.sql.DriverManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

internal suspend fun TestScope.withSuite(block: suspend TransitionsShellSuite.() -> Unit) {
  val suite = TransitionsShellSuite(this)
  try {
    suite.block()
  } finally {
    suite.close()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class TransitionsShellSuite(val scope: TestScope) {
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
internal class TransitionsShellHost(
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

internal class PausableFrameClock : MonotonicFrameClock {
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
