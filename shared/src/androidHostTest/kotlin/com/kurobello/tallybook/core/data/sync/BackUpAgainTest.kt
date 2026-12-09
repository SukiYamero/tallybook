package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private class IgnoredFailures : DataFailureReporter {
  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) = Unit
}

/** The D3 "Volver a respaldar" path through the real coordinator, cycle and file-backed store. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackUpAgainTest {

  @Test
  fun `Volver a respaldar uploads exactly one base and names only files this database applied`() =
      driveGone { h, coordinator ->
        val appliedBefore = h.stateStore.appliedFiles()
        val oldBase = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        val oldChange = appliedBefore.filterValues { it == SyncFileKind.Change }.keys.single()
        // Drive lost the base only: the change file it covered is still listed.
        h.audited.stored.remove(oldBase)
        h.stateStore.pause(SyncPause.BackupsMissing)
        val listed = h.audited.stored.keys.toSet()
        h.audited.log.clear()

        val status = coordinator.backUpAgain()

        assertIs<SyncStatus.UpToDate>(status)
        assertEquals(1, h.audited.count("create"))
        val created = (h.audited.stored - listed).values.single()
        assertEquals(SyncFileKind.Base, created.properties.kind)
        val state = checkNotNull(h.stateStore.read())
        val newBase = checkNotNull(state.verifiedBaseFileId)
        assertNotEquals(oldBase, newBase)
        assertNull(state.pause)
        assertEquals(0, state.missingStreak)
        assertEquals(setOf(oldChange), h.stateStore.baseManifest(newBase))
        assertEquals(appliedBefore.keys, h.stateStore.appliedFiles().keys - newBase)
      }

  @Test
  fun `Volver a respaldar uploads nothing before the base`() = driveGone { h, coordinator ->
    h.audited.stored.clear()
    h.audited.log.clear()
    h.stateStore.pause(SyncPause.BackupsMissing)
    var firstCreate: SyncFileKind? = null
    h.audited.onCreate = {
      if (firstCreate == null) firstCreate = h.stateStore.read()?.staged?.kind
    }

    coordinator.backUpAgain()

    assertEquals(SyncFileKind.Base, firstCreate)
    assertEquals(1, h.audited.count("create"))
  }

  /** A published base and a change file, then a coordinator that reads the same dataset. */
  private fun driveGone(block: suspend TestScope.(CycleHarness, SyncCoordinator) -> Unit) =
      withCycle { h ->
        runTest {
          val jobs = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
          val session = SyncSession(jobs, "subject-A", ErasureGate()) { 1L }
          session.pin()
          h.sessionGuard = session::isCurrent
          h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
          // The first token check crosses to the HTTP engine's real threads, which virtual time
          // cannot wait for; running a cycle outside the coordinator caches the verified token.
          assertIs<SyncStatus.UpToDate>(h.run())
          h.fixture.write(movimientoAggregate("mov-2", ownStamp(2)))
          assertIs<SyncStatus.UpToDate>(h.run())
          val coordinator =
              SyncCoordinator(
                  cycle = h.cycle(),
                  stateStore = h.stateStore,
                  sources = SyncSources(MutableStateFlow(true), h.stateStore.changes()),
                  session = session,
                  clock = h.wall,
                  reporting = SyncReporting(h.telemetry, IgnoredFailures()),
              )
          coordinator.onOpen()
          runCurrent()
          try {
            block(h, coordinator)
          } finally {
            jobs.cancel()
          }
        }
      }
}
