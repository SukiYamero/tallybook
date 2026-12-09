package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module

@OptIn(ExperimentalCoroutinesApi::class)
class SessionForegroundRelayTest {
  private val koinApplications = mutableListOf<KoinApplication>()
  private val google = Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, "subject")

  @AfterTest
  fun tearDown() {
    koinApplications.forEach(KoinApplication::close)
  }

  @Test
  fun `a foreground that begins after the session opened reaches its listeners once`() = runTest {
    val rig = rig()
    rig.open(Dataset.Guest)
    rig.relay.start()
    rig.settle()
    assertEquals(emptyList(), rig.events)

    rig.foreground.set(true)
    rig.settle()

    assertEquals(listOf("foreground"), rig.events)
  }

  @Test
  fun `a session opened in the foreground hears it and one opened in the background does not`() =
      runTest {
        val rig = rig()
        rig.relay.start()
        rig.foreground.set(true)
        rig.settle()

        rig.open(Dataset.Guest)
        rig.settle()
        assertEquals(listOf("foreground"), rig.events)

        rig.foreground.set(false)
        rig.settle()
        rig.events.clear()
        rig.open(google)
        rig.settle()
        assertEquals(emptyList(), rig.events)

        rig.foreground.set(true)
        rig.settle()
        assertEquals(listOf("foreground"), rig.events)
      }

  @Test
  fun `leaving the foreground reaches the open session once`() = runTest {
    val rig = rig()
    rig.open(Dataset.Guest)
    rig.relay.start()
    rig.foreground.set(true)
    rig.settle()
    rig.events.clear()

    rig.foreground.set(false)
    rig.settle()

    assertEquals(listOf("background"), rig.events)
  }

  @Test
  fun `a new key on the open session is not a new foreground`() = runTest {
    val rig = rig()
    rig.open(Dataset.Guest)
    rig.relay.start()
    rig.foreground.set(true)
    rig.settle()
    rig.events.clear()

    assertIs<DataOutcome.Success<*>>(rig.controller.bumpEpoch())
    rig.settle()

    assertEquals(emptyList(), rig.events)
  }

  @Test
  fun `starting twice delivers each edge once`() = runTest {
    val rig = rig()
    rig.open(Dataset.Guest)
    rig.relay.start()
    rig.relay.start()

    rig.foreground.set(true)
    rig.settle()

    assertEquals(listOf("foreground"), rig.events)
  }

  @Test
  fun `a session opened after a close hears the foreground that is already on`() = runTest {
    val rig = rig()
    rig.open(Dataset.Guest)
    rig.relay.start()
    rig.foreground.set(true)
    rig.settle()
    rig.events.clear()

    rig.controller.close()
    rig.settle()
    rig.open(google)
    rig.settle()

    assertEquals(listOf("foreground"), rig.events)
  }

  private fun TestScope.rig(): Rig = Rig(this).also { koinApplications += it.application }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class Rig(private val test: TestScope) {
  val events = mutableListOf<String>()
  val foreground = AppForeground()
  val application: KoinApplication = koinApplication {
    modules(
        module {
          scope(datasetScopeQualifier) {
            scoped<SessionLifecycleListener> { Recorder(events) }
            // The controller reads the sync state of a Google dataset before it opens it.
            scoped {
              TallybookDatabase(
                  JdbcSqliteDriver(
                      JdbcSqliteDriver.IN_MEMORY,
                      Properties(),
                      TallybookDatabase.Schema,
                  )
              )
            }
          }
        }
    )
  }
  val controller =
      ActiveDatasetController(application.koin, StandardTestDispatcher(test.testScheduler)) {
        DataOutcome.Success(Unit)
      }
  val relay = SessionForegroundRelay(controller, foreground, test.backgroundScope)

  suspend fun open(dataset: Dataset) {
    assertIs<DataOutcome.Success<*>>(controller.open(dataset, DatasetAccess.Linked))
  }

  fun settle() = test.runCurrent()
}

private class Recorder(private val events: MutableList<String>) : SessionLifecycleListener {
  override fun onForeground() {
    events += "foreground"
  }

  override fun onBackground() {
    events += "background"
  }
}
