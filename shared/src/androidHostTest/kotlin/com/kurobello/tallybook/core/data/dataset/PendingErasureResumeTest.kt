package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_B
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ORPHAN
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.GUEST_ROW
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.data.sync.dataFileIds
import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val SUBJECT = ACCOUNT_A.subject
private const val QUIET_ROUNDS = 10
private const val QUIET_PAUSE_MS = 10L

/**
 * The erasure that finishes by itself: after a kill, after an offline wait, and after a failure,
 * through the real controller, files, startup recovery and a fake Drive. The kills are failures at
 * the checkpoint (the process dies there and the records and files are what the failure leaves);
 * real process deaths are the simulation matrix's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingErasureResumeTest {
  private val directories = mutableListOf<File>()
  private val beds = mutableListOf<ErasureBed>()

  @BeforeTest
  fun setUp() {
    directories.clear()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ErasureBed::close)
    directories.forEach { it.deleteRecursively() }
  }

  private fun newDirectory(): File =
      Files.createTempDirectory("pending-erasure").toFile().also { directories += it }

  private fun TestScope.bed(
      drive: FakeDrive,
      claim: GuestClaim = GuestClaim.None,
      marked: Boolean = false,
      linkedAs: AccountLink = AccountLink.Google(ACCOUNT_A),
      online: Boolean = true,
      start: Boolean = true,
  ): ErasureBed {
    val record =
        recordA(claim = claim, former = A_FORMER, marked = ERASURE_PLAN_A.takeIf { marked })
    val bed =
        ErasureBed(this, newDirectory(), retainedOf(record, recordB()), drive, withRecovery = true)
    beds += bed
    bed.seed(A_DATASET, A_ROW)
    bed.files.writeDatabase(A_FORMER)
    bed.files.writeDatabase(A_ORPHAN)
    bed.seed(B_DATASET, B_ROW)
    bed.seed(Dataset.Guest, GUEST_ROW)
    bed.fixture.links.state.value = DataOutcome.Success(linkedAs)
    bed.network.available.value = online
    if (start) bed.start()
    return bed
  }

  // Collected unconfined, so a state that lasts one dispatch is still seen.
  private fun TestScope.statesOf(bed: ErasureBed): List<TransitionState> =
      mutableListOf<TransitionState>().also { seen ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
          bed.transitions.state.collect { seen += it }
        }
      }

  private fun TestScope.failuresOf(bed: ErasureBed): List<Unit> =
      mutableListOf<Unit>().also { seen ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
          bed.resumer.failures.collect { seen += it }
        }
      }

  // Lets the Drive fake's own threads answer, so a call that a bug would still make has come back.
  private suspend fun TestScope.settleQuietly() {
    repeat(QUIET_ROUNDS) {
      runCurrent()
      withContext(Dispatchers.Default) { delay(QUIET_PAUSE_MS) }
    }
  }

  // Counts the runs, not the progress updates inside one.
  private fun List<TransitionState>.workingRuns(): Int =
      zipWithNext().count { (before, after) ->
        before !is TransitionState.Working && after is TransitionState.Working
      } + if (firstOrNull() is TransitionState.Working) 1 else 0

  private suspend fun FakeDrive.seedAccountFiles() {
    seedFile("base-1", SyncFileKind.Base)
    seedFile("change-1", SyncFileKind.Change)
    seedFile("base-b", SyncFileKind.Base, dataset = "dataset-b")
  }

  private fun ErasureBed.assertErased(drive: FakeDrive, message: String = "") {
    assertTrue(
        drive.dataFileIds.isEmpty(),
        "$message Tallybook files are left: ${drive.dataFileIds}",
    )
    assertEquals(1, drive.createdMarkerIds.size, "$message the erase marker was duplicated")
    assertFalse(files.exists(A_DATASET), message)
    assertFalse(files.exists(A_FORMER), message)
    assertFalse(files.exists(A_ORPHAN), message)
    assertTrue(files.copiesOf(SUBJECT).isEmpty(), message)
    assertNull(recordOf(ACCOUNT_A), message)
    assertTrue(files.exists(B_DATASET) && recordOf(ACCOUNT_B) != null, "$message B was touched")
  }

  // ---- resuming after a kill ---------------------------------------------------------------

  @Test
  fun `a run killed after each checkpoint finishes through the resumer with no re-authentication`() =
      runTest {
        listOf(
                ErasureSteps.Persisted,
                ErasureSteps.SessionClosed,
                ErasureSteps.GuestCopyErased,
                ErasureSteps.DriveMarker,
                ErasureSteps.FirstDelete,
                ErasureSteps.DriveClean,
                ErasureSteps.LocalFiles,
            )
            .forEach { step ->
              val drive = newFakeDrive().also { it.seedAccountFiles() }
              val bed = bed(drive, claim = GuestClaim.Moved)
              bed.files.saveCopy(A_DATASET, Instant.parse("2026-03-04T05:06:07Z"))
              var killed = false
              bed.atCheckpoint = {
                if (it == ErasureSteps.checkpoint(step) && !killed) {
                  killed = true
                  throw IOException("killed")
                }
              }

              assertNull(bed.erase(), "step $step: the run was not interrupted")
              assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending, "step $step")
              bed.resumer.start()
              bed.settleUntil("step $step: the resume ended") { bed.recordOf(ACCOUNT_A) == null }

              bed.assertErased(drive, "step $step:")
              assertTrue(bed.ownerProofs.isEmpty(), "step $step: a happy resume asked the person")
              assertNull(bed.fixture.retained.signOutOwed, "step $step")
              assertEquals(
                  DataOutcome.Success(AccountLink.Undecided),
                  bed.fixture.links.state.value,
                  "step $step: the resume ends on the welcome screen",
              )
              assertTrue(bed.fixture.retained.eraseCompletedNotices.isEmpty(), "step $step")
              assertFalse(bed.gate.isHeld(SUBJECT), "step $step")
            }
      }

  @Test
  fun `a marked account that is linked resumes when the app starts online`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, claim = GuestClaim.Moved, marked = true)
    assertEquals(StartupSelection.ErasePending(A_DATASET), bed.selection)
    val states = statesOf(bed)

    bed.resumer.start()
    bed.settleUntil("the resume ended") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
    assertTrue(
        states.any {
          it is TransitionState.Working && it.kind == TransitionKind.EraseGoogleAccount
        },
        "the online resume shows its working text",
    )
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
    assertTrue(bed.ownerProofs.isEmpty())
  }

  @Test
  fun `a marked account that is not linked waits for its own sign-in`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true, linkedAs = AccountLink.Google(ACCOUNT_B))
    val callsBefore = drive.calls.size

    bed.resumer.start()
    runCurrent()
    bed.network.available.value = false
    bed.network.available.value = true
    runCurrent()

    assertEquals(
        callsBefore,
        drive.calls.size,
        "Drive was called for an account that is not linked",
    )
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertTrue(bed.files.exists(A_DATASET))
    assertEquals(B_DATASET, bed.fixture.openDataset(), "B works meanwhile")

    bed.fixture.links.state.value = linkOf(ACCOUNT_A)
    bed.settleUntil("A's sign-in finished its erase") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
  }

  @Test
  fun `nothing runs while the app is in the background`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    bed.fixture.foreground.set(false)
    val callsBefore = drive.calls.size

    bed.resumer.start()
    runCurrent()

    assertEquals(callsBefore, drive.calls.size)
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)

    bed.fixture.foreground.set(true)
    bed.settleUntil("the foreground finished the erase") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
  }

  // ---- the offline wait and the silent completion ------------------------------------------

  @Test
  fun `restarted offline the guest is usable and claim-free, then the erase completes silently`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive, claim = GuestClaim.Moved, marked = true, online = false)
        // Recovery deleted the moved copy with no network, so the guest that opened is claim-free.
        assertEquals(StartupSelection.ErasePending(A_DATASET), bed.selection)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(GuestClaim.None, bed.recordOf(ACCOUNT_A)?.guestClaim)
        assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
        val states = statesOf(bed)
        val callsBefore = drive.calls.size

        bed.resumer.start()
        runCurrent()
        bed.offlineSettled()

        assertEquals(callsBefore, drive.calls.size, "Drive was called while offline")
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        val epoch = bed.epoch
        bed.seed(Dataset.Guest, GUEST_ROW)
        assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest))

        bed.network.available.value = true
        bed.settleUntil("the silent completion ended") { bed.recordOf(ACCOUNT_A) == null }

        bed.assertErased(drive)
        assertTrue(
            states.none { it is TransitionState.Working },
            "the silent completion drew progress: $states",
        )
        assertEquals(epoch, bed.epoch, "the open guest session was closed or reopened")
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest), "a guest edit was lost")
        assertEquals(DataOutcome.Success(AccountLink.Guest), bed.fixture.links.state.value)
        assertEquals(setOf(SUBJECT), bed.fixture.retained.eraseCompletedNotices)
        assertNull(bed.fixture.retained.signOutOwed)
        assertEquals(0, bed.fixture.links.signOutCalls)
        assertEquals(1, bed.fixture.links.clearCredentialsCalls)
        assertFalse(bed.fixture.retained.credentialClearIsOwed)
        assertTrue(bed.ownerProofs.isEmpty())
        assertEquals(StartupSelection.OpenGuest(offerAssociation = false), bed.selection)
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
      }

  @Test
  fun `a connection that drops during an online resume makes the next one silent`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))
    val failures = failuresOf(bed)
    val states = statesOf(bed)

    bed.resumer.start()
    runCurrent()
    bed.settleUntil("the resume gave up") {
      states.any { it is TransitionState.Working } && states.last() is TransitionState.Idle
    }
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertTrue(failures.isEmpty(), "a dropped connection is not a failure to announce")
    val workingBefore = states.count { it is TransitionState.Working }

    bed.network.available.value = false
    runCurrent()
    bed.network.available.value = true
    bed.settleUntil("the resume ended") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
    assertEquals(workingBefore, states.count { it is TransitionState.Working }, "$states")
    assertEquals(DataOutcome.Success(AccountLink.Guest), bed.fixture.links.state.value)
  }

  @Test
  fun `a failure that is not the network shows nothing while in guest and retries at the foreground`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive, marked = true, online = false)
        val failures = failuresOf(bed)
        val states = statesOf(bed)
        bed.resumer.start()
        runCurrent()
        bed.offlineSettled()
        drive.onCall(DriveOp.Delete, 1) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        bed.network.available.value = true
        bed.settleUntil("the first silent try failed") {
          bed.telemetry.events.any { it.key == SyncEventKey.ERASE_INCOMPLETE }
        }
        runCurrent()

        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending, "the intent must stay")
        assertTrue(failures.isEmpty(), "a silent failure was announced")
        assertTrue(states.none { it is TransitionState.Working }, "$states")
        assertEquals(Dataset.Guest, bed.fixture.openDataset())

        bed.fixture.foreground.set(false)
        runCurrent()
        bed.fixture.foreground.set(true)
        bed.settleUntil("the next foreground finished it") { bed.recordOf(ACCOUNT_A) == null }

        bed.assertErased(drive)
        assertTrue(failures.isEmpty())
      }

  @Test
  fun `a silent completion killed halfway is resumed at the next start`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true, online = false)
    bed.resumer.start()
    runCurrent()
    bed.offlineSettled()
    var killed = false
    bed.atCheckpoint = {
      if (it == ErasureSteps.checkpoint(ErasureSteps.LocalFiles) && !killed) {
        killed = true
        throw IOException("killed")
      }
    }

    bed.network.available.value = true
    bed.settleUntil("the silent run was killed") { killed }
    runCurrent()

    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertFalse(bed.files.exists(A_DATASET), "the kill came after the files went")

    // The next start: a new process has no memory of the wait, so the person sees the progress.
    PendingErasureResumer(
            erasure = bed.erasure,
            transitions = bed.transitions,
            retained = bed.retained,
            accountLinks = bed.fixture.links,
            network = bed.network,
            foreground = bed.fixture.foreground,
            scope = backgroundScope,
            clock = SchedulerClock(testScheduler),
        )
        .start()
    bed.settleUntil("the next start finished it") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
  }

  // ---- failures on the way -----------------------------------------------------------------

  @Test
  fun `a missing consent is announced and the retry asks the person once`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    val failures = failuresOf(bed)
    // The automatic resume and then the retry's own silent check both find the consent missing.
    repeat(2) {
      bed.driveClient.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    }

    bed.resumer.start()
    bed.settleUntil("the failure was announced") { failures.size == 1 }

    assertTrue(bed.ownerProofs.isEmpty(), "the automatic resume must never ask the person")
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })

    bed.resumer.retry()
    bed.settleUntil("the retry ended") { bed.recordOf(ACCOUNT_A) == null }

    assertEquals(listOf(A_DATASET), bed.ownerProofs)
    bed.assertErased(drive)
    assertEquals(1, failures.size)
  }

  @Test
  fun `a retry after the erase already completed does nothing and announces nothing`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    val failures = failuresOf(bed)
    bed.resumer.start()
    bed.settleUntil("the erase completed") { bed.recordOf(ACCOUNT_A) == null }
    bed.settleUntil("the welcome screen") {
      bed.fixture.links.state.value == DataOutcome.Success(AccountLink.Undecided)
    }
    val states = statesOf(bed)
    val deletes = drive.audit.count { it is DriveEvent.Deleted }

    bed.resumer.retry()
    settleQuietly()

    assertTrue(failures.isEmpty(), "the retry announced a failure again")
    assertEquals(0, states.workingRuns(), "the retry started a transition")
    assertEquals(deletes, drive.audit.count { it is DriveEvent.Deleted })
    assertTrue(bed.ownerProofs.isEmpty())
  }

  @Test
  fun `a retry while another account is linked has nothing pending for it`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true, linkedAs = AccountLink.Google(ACCOUNT_B))
    val failures = failuresOf(bed)

    bed.resumer.retry()
    settleQuietly()

    assertTrue(failures.isEmpty())
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
  }

  @Test
  fun `a retry refused because a reaction owns the account announces nothing`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    val failures = failuresOf(bed)
    // The record schema forbids both locks together, so the state is forced in.
    bed.fixture.retained.set(
        retainedOf(
            RetainedRecord(
                A_DATASET,
                GuestClaim.None,
                null,
                ERASURE_PLAN_A,
                ErasedElsewhereIntent("Pixel 8"),
            )
        )
    )

    bed.resumer.retry()
    settleQuietly()

    assertTrue(failures.isEmpty(), "a refusal with no message was announced")
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
  }

  @Test
  fun `the wrong account at the retry is refused and nothing changes`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    val failures = failuresOf(bed)
    repeat(2) {
      bed.driveClient.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    }
    bed.ownerProofResult = GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch)
    bed.resumer.start()
    bed.settleUntil("the failure was announced") { failures.size == 1 }
    val filesBefore = drive.files.keys.toSet()
    val recordBefore = bed.recordOf(ACCOUNT_A)

    bed.resumer.retry()
    bed.settleUntil("the refusal was announced") { failures.size == 2 }

    assertEquals(1, bed.ownerProofs.size)
    assertEquals(recordBefore, bed.recordOf(ACCOUNT_A))
    assertEquals(filesBefore, drive.files.keys.toSet())
    assertTrue(bed.files.exists(A_DATASET))
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
  }

  @Test
  fun `a failed delete keeps the marker and the next network event finishes it`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true)
    val failures = failuresOf(bed)
    drive.onCall(DriveOp.Delete, 2) {
      drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    }

    bed.resumer.start()
    bed.settleUntil("the failure was announced") { failures.size == 1 }

    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
    assertEquals(1, drive.createdMarkerIds.size)
    assertIs<TransitionState.Idle>(bed.transitions.state.value)

    bed.network.available.value = false
    runCurrent()
    bed.network.available.value = true
    bed.settleUntil("the network event finished it") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
  }

  // ---- a first run that ends incomplete ----------------------------------------------------

  @Test
  fun `a first run that ends incomplete online resumes at once and ends on the welcome screen`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive)
        val failures = failuresOf(bed)
        val states = statesOf(bed)
        bed.resumer.start()
        drive.onCall(DriveOp.Delete, 2) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        val outcome = bed.erase()

        assertIs<ErasureOutcome.Incomplete>(outcome)
        bed.settleUntil("the automatic resume ended") { bed.recordOf(ACCOUNT_A) == null }
        bed.assertErased(drive)
        assertEquals(2, states.workingRuns(), "the resume did not draw its own progress: $states")
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertTrue(bed.ownerProofs.isEmpty())
        assertTrue(failures.isEmpty())
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
      }

  @Test
  fun `a resume that fails again after a first run is announced once and does not loop`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive)
        val failures = failuresOf(bed)
        val states = statesOf(bed)
        bed.resumer.start()
        drive.onCall(DriveOp.Delete, 2) {
          repeat(2) {
            drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
          }
        }

        assertIs<ErasureOutcome.Incomplete>(bed.erase())
        bed.settleUntil("the failed resume was announced") { failures.size == 1 }
        settleQuietly()
        val callsAfter = drive.calls.size

        settleQuietly()

        assertEquals(1, failures.size, "the failure was announced more than once")
        assertEquals(callsAfter, drive.calls.size, "the resume kept calling Drive")
        assertEquals(2, states.workingRuns(), "$states")
        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)

        bed.fixture.foreground.set(false)
        runCurrent()
        bed.fixture.foreground.set(true)
        bed.settleUntil("the next foreground finished it") { bed.recordOf(ACCOUNT_A) == null }

        bed.assertErased(drive)
        assertEquals(1, failures.size)
      }

  @Test
  fun `a first run that ends incomplete offline waits for the network`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive)
    val failures = failuresOf(bed)
    val states = statesOf(bed)
    bed.resumer.start()
    drive.onCall(DriveOp.Delete, 2) {
      drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.Network))
      bed.network.available.value = false
    }

    val outcome = bed.erase()
    settleQuietly()
    bed.offlineSettled()
    val callsAfter = drive.calls.size

    assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.Offline), outcome)
    assertEquals(callsAfter, drive.calls.size, "Drive was called while offline")
    assertEquals(1, states.workingRuns(), "$states")
    assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)

    bed.network.available.value = true
    bed.settleUntil("the network finished the erase") { bed.recordOf(ACCOUNT_A) == null }

    bed.assertErased(drive)
    assertEquals(1, states.workingRuns(), "the silent completion drew progress: $states")
    assertTrue(failures.isEmpty())
  }

  @Test
  fun `a network report of offline that lasts less than the settle window is not an offline wait`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive, marked = true, online = false)
        val states = statesOf(bed)
        bed.resumer.start()
        runCurrent()

        bed.network.available.value = true
        bed.settleUntil("the resume ended") { bed.recordOf(ACCOUNT_A) == null }

        bed.assertErased(drive)
        assertTrue(
            states.any {
              it is TransitionState.Working && it.kind == TransitionKind.EraseGoogleAccount
            },
            "the reopen after a flicker must block and show its progress: $states",
        )
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
      }

  @Test
  fun `a silent resume that fails for a reason other than the network makes the next attempt visible`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive, marked = true, online = false)
        val failures = failuresOf(bed)
        val states = statesOf(bed)
        bed.resumer.start()
        runCurrent()
        bed.offlineSettled()
        drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        bed.network.available.value = true
        bed.settleUntil("the silent try failed") {
          bed.telemetry.events.any { it.key == SyncEventKey.ERASE_INCOMPLETE }
        }
        runCurrent()
        assertTrue(states.none { it is TransitionState.Working }, "$states")
        assertTrue(failures.isEmpty())

        drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        bed.fixture.foreground.set(false)
        runCurrent()
        bed.fixture.foreground.set(true)
        bed.settleUntil("the visible try failed") { failures.size == 1 }

        assertTrue(
            states.any {
              it is TransitionState.Working && it.kind == TransitionKind.EraseGoogleAccount
            },
            "the next attempt did not take the visible path: $states",
        )
        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
      }

  @Test
  fun `a retry queued before a foreground attempt settles how that attempt ends`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(drive, marked = true, online = false)
    val failures = failuresOf(bed)
    val states = statesOf(bed)
    // A run starts at its Persisted checkpoint and ends at SignedOut or with an incomplete report.
    var started = 0
    var mostInFlight = 0
    bed.atCheckpoint = {
      if (it == ErasureSteps.checkpoint(ErasureSteps.Persisted)) {
        val ended =
            bed.reached.count { reached ->
              reached == ErasureSteps.checkpoint(ErasureSteps.SignedOut)
            } + bed.telemetry.events.count { event -> event.key == SyncEventKey.ERASE_INCOMPLETE }
        started++
        mostInFlight = maxOf(mostInFlight, started - ended)
      }
    }
    bed.resumer.start()
    runCurrent()
    bed.offlineSettled()
    drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))
    bed.network.available.value = true
    bed.settleUntil("the silent try ended offline") {
      bed.telemetry.events.any { it.key == SyncEventKey.ERASE_INCOMPLETE }
    }
    runCurrent()
    assertTrue(states.none { it is TransitionState.Working }, "$states")

    // Another transition holds the lock, so the retry and the next foreground attempt both queue.
    val release = CompletableDeferred<Unit>()
    backgroundScope.launch { bed.transitions.exclusively { release.await() } }
    runCurrent()
    bed.resumer.retry()
    runCurrent()
    bed.fixture.foreground.set(false)
    runCurrent()
    bed.fixture.foreground.set(true)
    runCurrent()
    drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    release.complete(Unit)
    bed.settleUntil("both attempts ended") { bed.recordOf(ACCOUNT_A) == null }
    settleQuietly()

    assertEquals(3, started, "silent, retry and the next foreground attempt each ran once")
    assertEquals(1, mostInFlight, "two resumes were in flight at once")
    assertEquals(1, failures.size, "the retry's failure was announced once")
    assertEquals(
        2,
        states.workingRuns(),
        "the failure of the retry ends the silence, so the next attempt is visible: $states",
    )
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
    bed.assertErased(drive)
  }

  @Test
  fun `a resumed erase whose moved copy cannot be deleted opens no guest and the next run finishes`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(drive, claim = GuestClaim.Moved, marked = true, start = false)
        bed.faults.failing = { it == Dataset.Guest }

        assertNull(bed.erase())

        assertNull(bed.fixture.openDataset(), "the moved copy opened as a guest")
        assertEquals(GuestClaim.Moved, bed.recordOf(ACCOUNT_A)?.guestClaim)
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })

        bed.faults.failing = { false }
        assertEquals(ErasureOutcome.Erased, bed.erase())

        bed.assertErased(drive)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
        assertNull(bed.fixture.retained.current.claimed)
      }

  // ---- the guest copy ----------------------------------------------------------------------

  @Test
  fun `startup recovery deletes the moved guest copy of a pending erase with no network`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val seededCalls = drive.calls.size
        val bed = bed(drive, claim = GuestClaim.Moved, marked = true, online = false)

        assertEquals(GuestClaim.None, bed.recordOf(ACCOUNT_A)?.guestClaim)
        assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(seededCalls, drive.calls.size, "recovery called Drive: ${drive.calls}")

        // A second start finds nothing left to do.
        val record = bed.recordOf(ACCOUNT_A)
        bed.transitions.retrySelection()
        runCurrent()
        assertEquals(record, bed.recordOf(ACCOUNT_A))
      }

  @Test
  fun `recovery deletes the moved guest copy of a pending erase whose account is not linked`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed =
            bed(
                drive,
                claim = GuestClaim.Moved,
                marked = true,
                linkedAs = AccountLink.Google(ACCOUNT_B),
            )

        // The copy is account data whoever is signed in, and the erase waits for A's sign-in.
        assertEquals(GuestClaim.None, bed.recordOf(ACCOUNT_A)?.guestClaim)
        assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
        assertTrue(bed.files.exists(A_DATASET), "the account's own dataset waits for its erase")
      }
}
