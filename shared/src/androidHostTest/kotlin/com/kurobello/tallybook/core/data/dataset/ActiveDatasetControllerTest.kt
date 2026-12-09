package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.database.ClosableSqlDriver
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.koin.core.KoinApplication
import org.koin.core.error.ClosedScopeException
import org.koin.core.scope.Scope
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.dsl.onClose

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveDatasetControllerTest {
  private lateinit var directory: File
  private val koinApplications = mutableListOf<KoinApplication>()
  private val factories = mutableListOf<FileDatabaseDriverFactory>()

  private val google = Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, "subject")

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("dataset-controller").toFile()
  }

  @AfterTest
  fun tearDown() {
    koinApplications.forEach(KoinApplication::close)
    factories.forEach { factory -> factory.drivers.forEach(SqlDriver::close) }
    directory.deleteRecursively()
  }

  @Test
  fun `a second dataset opens empty and the first driver is closed`() = runTest {
    val fixture = fixture()

    val guest = fixture.openSession(Dataset.Guest)
    assertIs<DataOutcome.Success<Unit>>(fixture.repository(guest).add("guest-row"))
    assertEquals(listOf("guest-row"), fixture.repository(guest).ids())

    val googleSession = fixture.openSession(google)

    assertEquals(emptyList(), fixture.repository(googleSession).ids())
    assertTrue(fixture.factory.driversOf(Dataset.Guest).single().isClosed)
    assertFalse(fixture.factory.driversOf(google).single().isClosed)
    assertIs<ActiveDataset.Open>(fixture.controller.active.value)
    assertSame(googleSession, (fixture.controller.active.value as ActiveDataset.Open).session)
    assertNotEquals(guest.key, googleSession.key)
  }

  @Test
  fun `a job outside the session writing after the switch fails and never reaches the next dataset`() =
      runTest {
        val fixture = fixture()
        val guest = fixture.openSession(Dataset.Guest)
        val staleRepository = fixture.repository(guest)
        val gate = CompletableDeferred<Unit>()
        val lateWrite = async {
          gate.await()
          staleRepository.add("late")
        }
        runCurrent()

        val googleSession = fixture.openSession(google)
        gate.complete(Unit)
        runCurrent()

        val failure = assertIs<DataOutcome.Failure>(lateWrite.await())
        assertIs<DataError.Local>(failure.error)
        assertEquals(emptyList(), fixture.repository(googleSession).ids())
        assertEquals(emptyList(), fixture.idsOnDisk(Dataset.Guest))
        assertEquals(emptyList(), fixture.idsOnDisk(google))
      }

  @Test
  fun `a session job suspended before the switch is cancelled and never writes`() = runTest {
    val fixture = fixture()
    val guest = fixture.openSession(Dataset.Guest)
    val repository = fixture.repository(guest)
    val gate = CompletableDeferred<Unit>()
    var wrote = false
    val job =
        guest.jobs.launch {
          gate.await()
          repository.add("late")
          wrote = true
        }
    runCurrent()

    val googleSession = fixture.openSession(google)
    gate.complete(Unit)
    runCurrent()

    assertTrue(job.isCancelled)
    assertFalse(wrote)
    assertFalse(guest.jobs.coroutineContext[Job]!!.isActive)
    assertEquals(emptyList(), fixture.repository(googleSession).ids())
  }

  @Test
  fun `a scope resolved after the close is rejected`() = runTest {
    val fixture = fixture()
    val guest = fixture.openSession(Dataset.Guest)

    fixture.controller.close()

    assertTrue(guest.scope.closed)
    assertFailsWith<ClosedScopeException> { guest.scope.get<NoteRepository>() }
  }

  @Test
  fun `close waits for an attached shell and proceeds on release`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(session.key)

    val closing = launch { fixture.controller.close() }
    runCurrent()

    assertEquals(ActiveDataset.Closing(session), fixture.controller.active.value)
    assertTrue(closing.isActive)
    assertFalse(fixture.factory.drivers.single().isClosed)
    assertTrue(session.jobs.coroutineContext[Job]!!.isActive)

    fixture.controller.releaseShell(session.key)
    runCurrent()

    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(closing.isCompleted)
    assertTrue(fixture.factory.drivers.single().isClosed)
    assertFalse(session.jobs.coroutineContext[Job]!!.isActive)
  }

  @Test
  fun `recreating the shell while open does not close the session`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(session.key)

    fixture.controller.releaseShell(session.key)
    fixture.controller.attachShell(session.key)
    runCurrent()

    assertEquals(ActiveDataset.Open(session), fixture.controller.active.value)
    assertFalse(fixture.factory.drivers.single().isClosed)
    assertEquals(DataOutcome.Success(Unit), fixture.repository(session).add("still-open"))

    val closing = launch { fixture.controller.close() }
    runCurrent()
    assertTrue(closing.isActive)
    fixture.controller.releaseShell(session.key)
    runCurrent()
    assertTrue(closing.isCompleted)
  }

  @Test
  fun `attaching to a session that is not open is refused and leaves nothing to release`() =
      runTest {
        val fixture = fixture()
        val session = fixture.openSession(Dataset.Guest)
        val unknown = SessionKey(DatasetId.GUEST, session.epoch + 100)

        assertFalse(fixture.controller.attachShell(unknown))
        val bumped =
            assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
        assertFalse(fixture.controller.attachShell(session.key))
        assertTrue(fixture.controller.attachShell(bumped.key))
        fixture.controller.releaseShell(bumped.key)

        val closing = launch { fixture.controller.close() }
        runCurrent()

        assertTrue(closing.isCompleted)
        assertFalse(fixture.controller.attachShell(bumped.key))
      }

  @Test
  fun `a shell that arrives while the close is waiting is refused and the close still completes`() =
      runTest {
        val fixture = fixture()
        val session = fixture.openSession(Dataset.Guest)
        assertTrue(fixture.controller.attachShell(session.key))
        val closing = launch { fixture.controller.close() }
        runCurrent()
        assertIs<ActiveDataset.Closing>(fixture.controller.active.value)

        assertFalse(fixture.controller.attachShell(session.key))
        fixture.controller.releaseShell(session.key)
        runCurrent()

        assertTrue(closing.isCompleted)
        assertEquals(ActiveDataset.None, fixture.controller.active.value)
      }

  @Test
  fun `close with no attached shell proceeds at once`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)

    val closing = launch { fixture.controller.close() }
    runCurrent()

    assertTrue(closing.isCompleted)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.single().isClosed)
    assertTrue(session.scope.closed)
  }

  @Test
  fun `close on a controller without a session does nothing`() = runTest {
    val fixture = fixture()

    fixture.controller.close()

    assertEquals(ActiveDataset.None, fixture.controller.active.value)
  }

  @Test
  fun `two attached hosts need both releases`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(session.key)
    fixture.controller.attachShell(session.key)

    val closing = launch { fixture.controller.close() }
    runCurrent()
    fixture.controller.releaseShell(session.key)
    runCurrent()

    assertTrue(closing.isActive)
    assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
    assertFalse(fixture.factory.drivers.single().isClosed)

    fixture.controller.releaseShell(session.key)
    runCurrent()

    assertTrue(closing.isCompleted)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
  }

  @Test
  fun `a cancelled close leaves closing and the next open completes it first`() = runTest {
    val fixture = fixture()
    val guest = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(guest.key)
    val closing = launch { fixture.controller.close() }
    runCurrent()

    closing.cancel()
    runCurrent()

    assertEquals(ActiveDataset.Closing(guest), fixture.controller.active.value)
    assertFalse(fixture.factory.drivers.single().isClosed)

    val reopening = async { fixture.controller.open(google, DatasetAccess.Linked) }
    runCurrent()
    assertTrue(reopening.isActive)
    assertEquals(ActiveDataset.Closing(guest), fixture.controller.active.value)

    fixture.controller.releaseShell(guest.key)
    runCurrent()

    val googleSession = assertIs<DataOutcome.Success<DatasetSession>>(reopening.await()).data
    assertTrue(fixture.factory.driversOf(Dataset.Guest).single().isClosed)
    assertEquals(ActiveDataset.Open(googleSession), fixture.controller.active.value)
  }

  @Test
  fun `a cancelled close is resumed by the next close`() = runTest {
    val fixture = fixture()
    val guest = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(guest.key)
    val first = launch { fixture.controller.close() }
    runCurrent()
    first.cancel()
    runCurrent()

    val second = launch { fixture.controller.close() }
    runCurrent()
    assertTrue(second.isActive)
    fixture.controller.releaseShell(guest.key)
    runCurrent()

    assertTrue(second.isCompleted)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.single().isClosed)
  }

  @Test
  fun `releases never go below zero and unknown keys are ignored`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    val unknown = SessionKey(DatasetId.GUEST, session.epoch + 100)

    fixture.controller.releaseShell(unknown)
    fixture.controller.releaseShell(session.key)
    fixture.controller.releaseShell(session.key)
    fixture.controller.attachShell(session.key)

    val closing = launch { fixture.controller.close() }
    runCurrent()
    assertTrue(closing.isActive)

    fixture.controller.releaseShell(unknown)
    runCurrent()
    assertTrue(closing.isActive)

    fixture.controller.releaseShell(session.key)
    runCurrent()
    assertTrue(closing.isCompleted)
  }

  @Test
  fun `a bumped epoch keeps the driver and the data under a new key`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.repository(session).add("kept")
    fixture.controller.attachShell(session.key)

    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data

    assertEquals(session.dataset, bumped.dataset)
    assertNotEquals(session.key, bumped.key)
    assertTrue(bumped.epoch > session.epoch)
    assertSame(session.scope, bumped.scope)
    assertSame(session.jobs, bumped.jobs)
    assertEquals(ActiveDataset.Open(bumped), fixture.controller.active.value)
    assertEquals(1, fixture.factory.drivers.size)
    assertFalse(fixture.factory.drivers.single().isClosed)
    assertEquals(listOf("kept"), fixture.repository(bumped).ids())

    fixture.controller.releaseShell(session.key)
    fixture.controller.attachShell(bumped.key)
    val closing = launch { fixture.controller.close() }
    runCurrent()
    assertTrue(closing.isActive)
    fixture.controller.releaseShell(bumped.key)
    runCurrent()
    assertTrue(closing.isCompleted)
  }

  @Test
  fun `closing after a bump waits for the superseded key too`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(session.key)
    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    fixture.controller.attachShell(bumped.key)

    val closing = launch { fixture.controller.close() }
    runCurrent()
    fixture.controller.releaseShell(bumped.key)
    runCurrent()

    assertTrue(closing.isActive)
    assertFalse(fixture.factory.drivers.single().isClosed)
    assertTrue(session.jobs.coroutineContext[Job]!!.isActive)

    fixture.controller.releaseShell(session.key)
    runCurrent()

    assertTrue(closing.isCompleted)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.single().isClosed)
  }

  @Test
  fun `ensureOpen opens a dataset once for concurrent callers and then reuses it`() = runTest {
    val fixture = fixture()
    val first = async { fixture.controller.ensureOpen(Dataset.Guest, DatasetAccess.Linked) }
    val second = async { fixture.controller.ensureOpen(Dataset.Guest, DatasetAccess.Linked) }
    runCurrent()

    val firstSession = assertIs<DataOutcome.Success<DatasetSession>>(first.await()).data
    val secondSession = assertIs<DataOutcome.Success<DatasetSession>>(second.await()).data
    assertSame(firstSession, secondSession)
    assertEquals(1, fixture.factory.drivers.size)

    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    val reused =
        assertIs<DataOutcome.Success<DatasetSession>>(
            fixture.controller.ensureOpen(Dataset.Guest, DatasetAccess.Linked)
        )
    assertSame(bumped, reused.data)
    assertEquals(1, fixture.factory.drivers.size)
  }

  @Test
  fun `ensureOpen switches when another dataset is open`() = runTest {
    val fixture = fixture()
    fixture.openSession(Dataset.Guest)

    val outcome = fixture.controller.ensureOpen(google, DatasetAccess.Linked)

    assertEquals(google, assertIs<DataOutcome.Success<DatasetSession>>(outcome).data.dataset)
    assertTrue(fixture.factory.driversOf(Dataset.Guest).single().isClosed)
  }

  @Test
  fun `a session keeps its access through a bump and declares it in its scope`() = runTest {
    val fixture = fixture()
    val session =
        assertIs<DataOutcome.Success<DatasetSession>>(
                fixture.controller.open(google, DatasetAccess.SignedOut)
            )
            .data

    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data

    assertEquals(DatasetAccess.SignedOut, session.access)
    assertEquals(DatasetAccess.SignedOut, bumped.access)
    assertEquals(DatasetAccess.SignedOut, bumped.scope.get<DatasetAccess>())
  }

  @Test
  fun `ensureOpen with the same dataset and access returns the same session`() = runTest {
    val fixture = fixture()
    val first =
        assertIs<DataOutcome.Success<DatasetSession>>(
                fixture.controller.ensureOpen(google, DatasetAccess.SignedOut)
            )
            .data

    val second =
        assertIs<DataOutcome.Success<DatasetSession>>(
                fixture.controller.ensureOpen(google, DatasetAccess.SignedOut)
            )
            .data

    assertSame(first, second)
    assertEquals(1, fixture.factory.driversOf(google).size)
  }

  @Test
  fun `ensureOpen with another access reopens the same database under a new epoch`() = runTest {
    val fixture = fixture()
    val linked = fixture.openSession(google)
    assertIs<DataOutcome.Success<Unit>>(fixture.repository(linked).add("row"))

    val signedOut =
        assertIs<DataOutcome.Success<DatasetSession>>(
                fixture.controller.ensureOpen(google, DatasetAccess.SignedOut)
            )
            .data

    assertEquals(DatasetAccess.SignedOut, signedOut.access)
    assertNotEquals(linked.key, signedOut.key)
    assertTrue(linked.scope.closed)
    assertEquals(listOf("row"), fixture.repository(signedOut).ids())
    assertEquals(2, fixture.factory.driversOf(google).size)
    assertTrue(fixture.factory.driversOf(google).first().isClosed)
  }

  @Test
  fun `the guest cannot be opened signed out and the previous session stays untouched`() = runTest {
    val fixture = fixture()
    val open = fixture.openSession(google)

    val opened = fixture.controller.open(Dataset.Guest, DatasetAccess.SignedOut)
    val ensured = fixture.controller.ensureOpen(Dataset.Guest, DatasetAccess.SignedOut)

    assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(opened).error)
    assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(ensured).error)
    assertEquals(ActiveDataset.Open(open), fixture.controller.active.value)
    assertFalse(open.scope.closed)
    assertTrue(fixture.factory.driversOf(Dataset.Guest).isEmpty())
  }

  @Test
  fun `a driver that fails to close still ends the close at none`() = runTest {
    val fixture = fixture(closeFailure = IllegalStateException("driver close"))
    val session = fixture.openSession(Dataset.Guest)

    fixture.controller.close()

    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.single().isClosed)
    assertTrue(session.jobs.coroutineContext[Job]!!.isCompleted)
  }

  @Test
  fun `a driver that fails to close does not stop the next open from succeeding`() = runTest {
    val fixture = fixture(closeFailure = IllegalStateException("driver close"))
    fixture.openSession(Dataset.Guest)

    val outcome = fixture.controller.open(google, DatasetAccess.Linked)

    val session = assertIs<DataOutcome.Success<DatasetSession>>(outcome).data
    assertEquals(ActiveDataset.Open(session), fixture.controller.active.value)
  }

  @Test
  fun `bumping without an open session fails`() = runTest {
    val fixture = fixture()

    val outcome = fixture.controller.bumpEpoch()

    assertIs<DataError.InvalidInput>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
  }

  @Test
  fun `bumping while closing fails and leaves the close pending`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    fixture.controller.attachShell(session.key)
    val closing = launch { fixture.controller.close() }
    runCurrent()
    closing.cancel()
    runCurrent()

    val outcome = fixture.controller.bumpEpoch()

    assertIs<DataOutcome.Failure>(outcome)
    assertEquals(ActiveDataset.Closing(session), fixture.controller.active.value)
  }

  @Test
  fun `epochs never repeat when the same dataset reopens`() = runTest {
    val fixture = fixture()

    val first = fixture.openSession(Dataset.Guest)
    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    val reopened = fixture.openSession(Dataset.Guest)

    assertEquals(3, setOf(first.key, bumped.key, reopened.key).size)
    assertTrue(first.epoch < bumped.epoch && bumped.epoch < reopened.epoch)
    assertEquals(2, fixture.factory.driversOf(Dataset.Guest).size)
  }

  @Test
  fun `a failed bootstrap leaves none and no open driver`() = runTest {
    val failure = DataError.Local(IllegalStateException("bootstrap"))
    val fixture = fixture(bootstrap = { DataOutcome.Failure(failure) })

    val outcome = fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    assertEquals(DataOutcome.Failure(failure), outcome)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.isNotEmpty())
    assertTrue(fixture.factory.drivers.all(ClosableSqlDriver::isClosed))
  }

  @Test
  fun `a bootstrap that throws becomes a local failure with the scope closed`() = runTest {
    val fixture = fixture(bootstrap = { error("driver unavailable") })

    val outcome = fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
  }

  @Test
  fun `a failed bootstrap after a switch leaves the previous session closed`() = runTest {
    var failNext = false
    val fixture =
        fixture(
            bootstrap = {
              if (failNext) DataOutcome.Failure(DataError.InvalidInput("no"))
              else DataOutcome.Success(Unit)
            }
        )
    fixture.openSession(Dataset.Guest)
    failNext = true

    val outcome = fixture.controller.open(google, DatasetAccess.Linked)

    assertIs<DataOutcome.Failure>(outcome)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.all(ClosableSqlDriver::isClosed))
  }

  @Test
  fun `a cancelled open closes its half open scope and leaves none`() = runTest {
    val started = CompletableDeferred<Unit>()
    val fixture =
        fixture(
            bootstrap = { scope ->
              scope.get<TallybookDatabase>()
              started.complete(Unit)
              CompletableDeferred<Unit>().await()
              DataOutcome.Success(Unit)
            }
        )
    val opening = launch { fixture.controller.open(Dataset.Guest, DatasetAccess.Linked) }
    runCurrent()
    assertTrue(started.isCompleted)

    opening.cancel()
    runCurrent()

    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertTrue(fixture.factory.drivers.single().isClosed)
  }

  @Test
  fun `the bootstrap receives the scope that declares the dataset and becomes the session scope`() =
      runTest {
        var seen: Scope? = null
        val fixture =
            fixture(
                bootstrap = { scope ->
                  seen = scope
                  assertEquals(Dataset.Guest, scope.get<Dataset>())
                  DataOutcome.Success(Unit)
                }
            )

        val session = fixture.openSession(Dataset.Guest)

        assertSame(session.scope, seen)
      }

  @Test
  fun `concurrent opens serialize and the last one wins`() = runTest {
    val events = mutableListOf<String>()
    val gate = CompletableDeferred<Unit>()
    val fixture =
        fixture(
            bootstrap = { scope ->
              val dataset = scope.get<Dataset>()
              events += "start ${dataset.id}"
              if (dataset == Dataset.Guest) gate.await()
              events += "end ${dataset.id}"
              DataOutcome.Success(Unit)
            }
        )
    val first = async { fixture.controller.open(Dataset.Guest, DatasetAccess.Linked) }
    runCurrent()
    val second = async { fixture.controller.open(google, DatasetAccess.Linked) }
    runCurrent()

    assertEquals(listOf("start guest"), events)
    assertTrue(fixture.factory.drivers.none(ClosableSqlDriver::isClosed))

    gate.complete(Unit)
    runCurrent()

    assertEquals(
        listOf("start guest", "end guest", "start ${google.id}", "end ${google.id}"),
        events,
    )
    val firstSession = assertIs<DataOutcome.Success<DatasetSession>>(first.await()).data
    val secondSession = assertIs<DataOutcome.Success<DatasetSession>>(second.await()).data
    assertTrue(firstSession.epoch < secondSession.epoch)
    assertEquals(ActiveDataset.Open(secondSession), fixture.controller.active.value)
    assertTrue(fixture.factory.driversOf(Dataset.Guest).single().isClosed)
    assertFalse(fixture.factory.driversOf(google).single().isClosed)
  }

  @Test
  fun `a switch while a shell is attached waits for it before opening the next dataset`() =
      runTest {
        val fixture = fixture()
        val guest = fixture.openSession(Dataset.Guest)
        fixture.controller.attachShell(guest.key)

        val switching = async { fixture.controller.open(google, DatasetAccess.Linked) }
        runCurrent()

        assertTrue(fixture.factory.driversOf(google).isEmpty())
        fixture.controller.releaseShell(guest.key)
        runCurrent()

        assertIs<DataOutcome.Success<DatasetSession>>(switching.await())
        assertEquals(1, fixture.factory.driversOf(google).size)
      }

  @Test
  fun `lifecycle callbacks reach every scoped listener and survive a bump`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)

    session.onForeground()
    session.onBackground()
    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    bumped.onForeground()

    assertEquals(listOf("open", "foreground", "background", "foreground"), fixture.listenerEvents)
  }

  @Test
  fun `onOpen runs once after the session is published open and a bump does not repeat it`() =
      runTest {
        val fixture = fixture()

        val session = fixture.openSession(Dataset.Guest)
        val bumped =
            assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data

        assertEquals(listOf("open"), fixture.listenerEvents)
        assertEquals(
            listOf<ActiveDataset>(ActiveDataset.Open(session)),
            fixture.stateAtOpen,
        )
        assertEquals(bumped.epoch, fixture.controller.openEpoch(session.scope))
      }

  @Test
  fun `a failed bootstrap never calls onOpen`() = runTest {
    val fixture = fixture(bootstrap = { DataOutcome.Failure(DataError.InvalidInput("no")) })

    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    assertEquals(emptyList(), fixture.listenerEvents)
  }

  @Test
  fun `the session jobs scope is declared in the scope and cancelled with the session`() = runTest {
    val fixture = fixture()
    val session = fixture.openSession(Dataset.Guest)
    val jobs = session.scope.get<CoroutineScope>(sessionJobsQualifier)

    assertSame(session.jobs, jobs)
    fixture.controller.close()

    assertFalse(jobs.isActive)
    assertNull(fixture.controller.openEpoch(session.scope))
  }

  @Test
  fun `a building google dataset is refused before the bootstrap and leaves nothing open`() =
      runTest {
        writeSyncState(AssociationState.Building)
        var bootstrapped = false
        val fixture =
            fixture(
                bootstrap = {
                  bootstrapped = true
                  DataOutcome.Success(Unit)
                }
            )

        val outcome = fixture.controller.open(google, DatasetAccess.Linked)

        assertIs<DataError.DatasetBuilding>(assertIs<DataOutcome.Failure>(outcome).error)
        assertFalse(bootstrapped)
        assertEquals(ActiveDataset.None, fixture.controller.active.value)
        assertEquals(emptyList(), fixture.listenerEvents)
        assertTrue(fixture.factory.drivers.all(ClosableSqlDriver::isClosed))
        assertEquals(AssociationState.Building, readAssociation())
      }

  @Test
  fun `ensureOpen refuses a building google dataset and closes the open guest`() = runTest {
    writeSyncState(AssociationState.Building)
    val fixture = fixture()
    fixture.openSession(Dataset.Guest)

    val outcome = fixture.controller.ensureOpen(google, DatasetAccess.Linked)

    assertIs<DataError.DatasetBuilding>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
  }

  @Test
  fun `a ready google dataset opens`() = runTest {
    writeSyncState(AssociationState.Ready)
    val fixture = fixture()

    val session = fixture.openSession(google)

    assertEquals(google, session.dataset)
    assertIs<ActiveDataset.Open>(fixture.controller.active.value)
  }

  @Test
  fun `a google dataset without a sync state row opens`() = runTest {
    val fixture = fixture()

    val session = fixture.openSession(google)

    assertEquals(google, session.dataset)
  }

  @Test
  fun `the guest dataset opens whatever the sync state says`() = runTest {
    val fixture = fixture()

    assertIs<DataOutcome.Success<DatasetSession>>(
        fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    )
  }

  private fun writeSyncState(association: AssociationState) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(google)
    try {
      val database = TallybookDatabase(driver)
      val store = SyncStateStore(database, Dispatchers.Unconfined)
      database.transaction { with(store) { this@transaction.create("subject", association) } }
    } finally {
      driver.close()
    }
  }

  private fun readAssociation(): AssociationState? {
    val driver = FileDatabaseDriverFactory(directory).createDriver(google)
    try {
      return SyncStateStore(TallybookDatabase(driver), Dispatchers.Unconfined)
          .current()
          ?.association
    } finally {
      driver.close()
    }
  }

  private fun TestScope.fixture(
      closeFailure: Throwable? = null,
      bootstrap: suspend (Scope) -> DataOutcome<Unit> = { DataOutcome.Success(Unit) },
  ): Fixture = Fixture(StandardTestDispatcher(testScheduler), bootstrap, closeFailure)

  private inner class Fixture(
      val dispatcher: CoroutineDispatcher,
      bootstrap: suspend (Scope) -> DataOutcome<Unit>,
      private var closeFailure: Throwable?,
  ) {
    val factory = FileDatabaseDriverFactory(directory).also(factories::add)
    val listenerEvents = mutableListOf<String>()
    val stateAtOpen = mutableListOf<ActiveDataset>()
    private val application =
        koinApplication {
              modules(
                  module {
                    single<DatabaseDriverFactory> { factory }
                    single<CoroutineDispatcher> { dispatcher }
                    scope(datasetScopeQualifier) {
                      scoped<SqlDriver> {
                        get<DatabaseDriverFactory>().createDriver(get<Dataset>())
                      } onClose
                          {
                            it?.close()
                            closeFailure?.let { failure ->
                              closeFailure = null
                              throw failure
                            }
                          }
                      scoped { TallybookDatabase(get()) }
                      scoped { NoteRepository(get(), get()) }
                      scoped<SessionLifecycleListener> {
                        RecordingListener(listenerEvents) { stateAtOpen += controller.active.value }
                      }
                    }
                  }
              )
            }
            .also(koinApplications::add)
    // Like the real bootstrapper, opening the database is part of the bootstrap.
    val controller: ActiveDatasetController =
        ActiveDatasetController(application.koin, dispatcher) { scope ->
          scope.get<TallybookDatabase>()
          bootstrap(scope)
        }

    suspend fun openSession(dataset: Dataset): DatasetSession =
        assertIs<DataOutcome.Success<DatasetSession>>(
                controller.open(dataset, DatasetAccess.Linked)
            )
            .data

    fun repository(session: DatasetSession): NoteRepository = session.scope.get()

    fun idsOnDisk(dataset: Dataset): List<String> {
      val reader = FileDatabaseDriverFactory(directory)
      return reader.createDriver(dataset).use { driver ->
        TallybookDatabase(driver).etiquetaQueries.selectAllEtiquetas().executeAsList().map { it.id }
      }
    }
  }
}

private class RecordingListener(
    private val events: MutableList<String>,
    private val opened: () -> Unit = {},
) : SessionLifecycleListener {
  override fun onOpen() {
    events += "open"
    opened()
  }

  override fun onForeground() {
    events += "foreground"
  }

  override fun onBackground() {
    events += "background"
  }
}

internal class NoteRepository(
    private val database: TallybookDatabase,
    private val dispatcher: CoroutineDispatcher,
) {
  suspend fun add(id: String): DataOutcome<Unit> =
      withContext(dispatcher) {
        try {
          database.etiquetaQueries.insertEtiqueta(id, "note", null, STAMP, STAMP)
          DataOutcome.Success(Unit)
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          DataOutcome.Failure(DataError.Local(error))
        }
      }

  suspend fun ids(): List<String> =
      withContext(dispatcher) {
        database.etiquetaQueries.selectAllEtiquetas().executeAsList().map { it.id }
      }

  private companion object {
    const val STAMP = "0000000000001-0000-0000000000000000"
  }
}
