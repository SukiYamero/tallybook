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
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.SessionLifecycleListener
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.di.datasetScopeModule
import java.io.File
import java.nio.file.Files
import java.sql.Driver
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class DatasetSessionShellHostTest {
  @Test
  fun `an epoch bump clears the session ViewModel and drops its saved state`() = runTest {
    withShellSuite {
      openGuest()
      val first = attach()
      val viewModel = first.viewModel
      viewModel.handle["draft"] = "unsent"

      bumpEpoch()

      assertTrue(viewModel.cleared)
      val next = first.viewModel
      assertNotSame(viewModel, next)
      assertNull(next.handle.get<String>("draft"))
      assertFalse(next.cleared)
    }
  }

  @Test
  fun `Activity recreation keeps the session ViewModel and its saved state`() = runTest {
    withShellSuite {
      openGuest()
      val first = attach()
      val viewModel = first.viewModel
      viewModel.handle["draft"] = "unsent"

      val next = recreate(first)

      assertSame(viewModel, next.viewModel)
      assertEquals("unsent", next.viewModel.handle.get<String>("draft"))
      assertFalse(viewModel.cleared)
    }
  }

  @Test
  fun `a close disposes the composed shell before the scope is closed`() = runTest {
    withShellSuite {
      val session = openGuest()
      val host = attach()
      val viewModel = host.viewModel
      assertEquals(1, host.resolutions)

      val closing = scope.launch { controller.close() }
      settle()

      assertEquals(ActiveDataset.None, controller.active.value)
      assertTrue(host.showsLoading)
      assertTrue(viewModel.cleared)
      assertTrue(closing.isCompleted)
      assertTrue(session.scope.closed)
      assertEquals(1, host.resolutions)
    }
  }

  @Test
  fun `a shell composed from a stale session after the close resolves nothing from its scope`() =
      runTest {
        withShellSuite {
          val session = openGuest()
          controller.close()
          assertTrue(session.scope.closed)

          val host = attachStale(session)

          assertTrue(host.showsLoading)
          assertEquals(0, host.resolutions)
          assertNull(host.viewModelOrNull)
        }
      }

  @Test
  fun `a shell composed while a close waits is refused and never holds the close`() = runTest {
    withShellSuite {
      val session = openGuest()
      assertTrue(controller.attachShell(session.key))
      val closing = scope.launch { controller.close() }
      settle()
      assertIs<ActiveDataset.Closing>(controller.active.value)

      val host = attachStale(session)
      assertTrue(host.showsLoading)
      assertEquals(0, host.resolutions)

      controller.releaseShell(session.key)
      settle()

      assertTrue(closing.isCompleted)
      assertTrue(session.scope.closed)
    }
  }

  @Test
  fun `the foreground and background callbacks follow the Activity lifecycle`() = runTest {
    withShellSuite {
      openGuest()
      attach()
      assertEquals(listOf("foreground"), listenerEvents)

      activity.pause()
      settle()
      assertEquals(listOf("foreground"), listenerEvents)

      activity.stop()
      settle()
      assertEquals(listOf("foreground", "background"), listenerEvents)

      activity.start().resume()
      settle()
      assertEquals(listOf("foreground", "background", "foreground"), listenerEvents)
    }
  }
}

private suspend fun TestScope.withShellSuite(block: suspend ShellSuite.() -> Unit) {
  val suite = ShellSuite(this)
  try {
    suite.block()
  } finally {
    suite.close()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class ShellSuite(val scope: TestScope) {
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scope.testScheduler)
  private val directory: File = Files.createTempDirectory("shell-host").toFile()
  private val factory = FileDatabaseDriverFactory(directory)

  // DriverManager can already be initialized by tests using a different Robolectric loader.
  private val jdbc =
      Class.forName("org.sqlite.JDBC")
          .asSubclass(Driver::class.java)
          .getDeclaredConstructor()
          .newInstance()
          .also(DriverManager::registerDriver)
  val listenerEvents = mutableListOf<String>()
  private val koin: KoinApplication = koinApplication {
    modules(
        module {
          single<DatabaseDriverFactory> { factory }
          scope(datasetScopeQualifier) {
            scoped<SessionLifecycleListener> { RecordingListener(listenerEvents) }
          }
        },
        datasetScopeModule,
    )
  }
  val controller =
      ActiveDatasetController(koin.koin, dispatcher) { scope ->
        scope.get<TallybookDatabase>()
        DataOutcome.Success(Unit)
      }
  val activity: ActivityController<ComponentActivity> =
      Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val hosts = mutableListOf<ShellHarness>()

  suspend fun openGuest(): DatasetSession =
      assertIs<DataOutcome.Success<DatasetSession>>(controller.open(Dataset.Guest)).data

  suspend fun bumpEpoch() {
    assertIs<DataOutcome.Success<DatasetSession>>(controller.bumpEpoch())
    settle()
  }

  fun attach(): ShellHarness =
      ShellHarness(scope, activity.get(), controller, stale = null).also(::track)

  fun attachStale(session: DatasetSession): ShellHarness =
      ShellHarness(scope, activity.get(), controller, stale = session).also(::track)

  fun recreate(previous: ShellHarness): ShellHarness {
    activity.recreate()
    previous.close()
    settle()
    return attach()
  }

  private fun track(host: ShellHarness) {
    hosts += host
    settle()
  }

  fun settle() {
    repeat(3) {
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
        koin.close()
      } finally {
        try {
          factory.drivers.forEach { it.close() }
        } finally {
          try {
            DriverManager.deregisterDriver(jdbc)
          } finally {
            directory.deleteRecursively()
          }
        }
      }
    }
  }
}

private class RecordingListener(private val events: MutableList<String>) :
    SessionLifecycleListener {
  override fun onForeground() {
    events += "foreground"
  }

  override fun onBackground() {
    events += "background"
  }
}

private class ProbeViewModel(val handle: SavedStateHandle) : ViewModel() {
  var cleared = false
    private set

  override fun onCleared() {
    cleared = true
  }
}

/**
 * Composes the shell like the app does: the key follows the controller's open session, except for
 * [stale], which composes the inner shell around a session that may no longer be open.
 */
private class ShellHarness(
    scope: TestScope,
    activity: ComponentActivity,
    controller: ActiveDatasetController,
    stale: DatasetSession?,
) {
  var viewModelOrNull: ProbeViewModel? = null
    private set

  val viewModel: ProbeViewModel
    get() = checkNotNull(viewModelOrNull)

  var showsLoading = false
    private set

  var resolutions = 0
    private set

  private val clock = ShellFrameClock()
  private val recomposer = Recomposer(scope.coroutineContext + clock)
  private val composition = Composition(ShellApplier(), recomposer)
  private val job: Job = scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }

  init {
    composition.setContent {
      CompositionLocalProvider(
          LocalLifecycleOwner provides activity,
          LocalViewModelStoreOwner provides activity,
          LocalSavedStateRegistryOwner provides activity,
      ) {
        val active by controller.active.collectAsState()
        val loading: @Composable () -> Unit = {
          SideEffect {
            showsLoading = true
            viewModelOrNull = null
          }
        }
        val content: @Composable () -> Unit = {
          val scopeInSession = LocalDatasetScope.current
          scopeInSession.get<TallybookDatabase>()
          val owner = checkNotNull(LocalViewModelStoreOwner.current)
          val probe =
              viewModel<ProbeViewModel>(
                  viewModelStoreOwner = owner,
                  key = "probe",
                  factory =
                      viewModelFactory { initializer { ProbeViewModel(createSavedStateHandle()) } },
              )
          remember { resolutions++ }
          SideEffect {
            showsLoading = false
            viewModelOrNull = probe
          }
        }
        val session = stale ?: (active as? ActiveDataset.Open)?.session
        if (stale != null) {
          OpenSessionShell(controller, stale, loading, content)
        } else if (session != null) {
          DatasetSessionShell(controller, session.key, loading, content)
        } else {
          loading()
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

private class ShellApplier : AbstractApplier<Unit>(Unit) {
  override fun insertTopDown(index: Int, instance: Unit) = Unit

  override fun insertBottomUp(index: Int, instance: Unit) = Unit

  override fun remove(index: Int, count: Int) = Unit

  override fun move(from: Int, to: Int, count: Int) = Unit

  override fun onClear() = Unit
}

private class ShellFrameClock : MonotonicFrameClock {
  override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0)
}
