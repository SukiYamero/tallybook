package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.StoredFile
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.listingInput
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val OTHER_SUBJECT = "subject-B"
private val WINNER = googleOf(LOWER_ID)
private val LOSER = googleOf(HIGHER_ID)

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceFailureTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("converge-failure").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  // Failure injection at each step of the convergence: the run fails in this process.

  @Test
  fun `a failure after step 21 leaves the loser open`() = runTest { assertFailsBeforeSwitch(21) }

  @Test
  fun `a failure after step 22 leaves the loser open`() = runTest { assertFailsBeforeSwitch(22) }

  @Test
  fun `a failure after step 23 leaves the loser open`() = runTest { assertFailsBeforeSwitch(23) }

  @Test
  fun `a failure after step 24 leaves the loser open`() = runTest { assertFailsBeforeSwitch(24) }

  @Test
  fun `a failure after step 25 leaves the loser open`() = runTest { assertFailsBeforeSwitch(25) }

  @Test
  fun `a failure after step 26 leaves the winner open and a retry deletes the loser's file`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.failAt(26)

        assertNull(bed.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(
            RetainedRecord(WINNER, guestClaim = GuestClaim.Moved, convergedFrom = HIGHER_ID),
            bed.record,
        )
        assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), bed.googleFiles())
        assertFailed(bed)

        retry(bed)

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(RetainedRecord(WINNER, guestClaim = GuestClaim.Moved), bed.record)
        assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
        assertHolds(bed.rowsOf(WINNER), before)
      }

  @Test
  fun `a failure after step 26 is finished by startup recovery after a restart`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    val before = bed.rowsOf(LOSER).movable()
    bed.failAt(26)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    bed.fixture.controller.close()

    val restarted = bed.restart().also(beds::add)
    restarted.start()

    assertEquals(WINNER, restarted.fixture.openDataset())
    assertEquals(RetainedRecord(WINNER, guestClaim = GuestClaim.Moved), restarted.record)
    assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
    assertHolds(restarted.rowsOf(WINNER), before)
  }

  @Test
  fun `a failure after step 27 changes nothing, the loser is gone and the winner is open`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.failAt(27)

        assertNull(bed.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(RetainedRecord(WINNER, guestClaim = GuestClaim.Moved), bed.record)
        assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
        assertHolds(bed.rowsOf(WINNER), before)
      }

  // A process kill: the files and the record as they were at the step, restarted.

  @Test
  fun `a kill before the winner exists or while it is building leaves one dataset`() = runTest {
    for (step in 21..24) {
      val bed = bed("kill-$step").apply { loserOnDrive() }
      val before = bed.rowsOf(LOSER)
      bed.killAt(step)
      assertNull(bed.convergence.converge(LOWER_ID).await())
      val killed = checkNotNull(bed.killed)
      bed.fixture.controller.close()

      val restarted = bed.restart(killed.files, killed.record).also(beds::add)
      restarted.start()

      assertEquals(LOSER, restarted.fixture.openDataset(), "Step $step")
      assertEquals(listOf(HIGHER_ID.value), restarted.googleFiles(), "Step $step")
      assertEquals(before, restarted.rowsOf(LOSER), "Step $step")
      assertRetains(restarted, LOSER)
      restarted.fixture.controller.close()
    }
  }

  @Test
  fun `a kill after the winner is ready keeps the loser open and the next convergence finishes`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.killAt(25)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()

        val restarted = bed.restart(killed.files, killed.record).also(beds::add)
        restarted.start()

        assertEquals(LOSER, restarted.fixture.openDataset())
        assertRetains(restarted, LOSER)
        assertNotNull(restarted.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, restarted.fixture.openDataset())
        assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
        assertHolds(restarted.rowsOf(WINNER), before)
      }

  @Test
  fun `a kill between the record switch and the file delete is finished by recovery`() = runTest {
    for (step in listOf(26, 27)) {
      val bed = bed("kill-$step").apply { loserOnDrive() }
      val before = bed.rowsOf(LOSER).movable()
      bed.killAt(step)
      assertNull(bed.convergence.converge(LOWER_ID).await())
      val killed = checkNotNull(bed.killed)
      bed.fixture.controller.close()

      val restarted = bed.restart(killed.files, killed.record).also(beds::add)
      restarted.start()

      assertEquals(WINNER, restarted.fixture.openDataset(), "Step $step")
      assertEquals(listOf(LOWER_ID.value), restarted.googleFiles(), "Step $step")
      assertEquals(
          RetainedRecord(WINNER, guestClaim = GuestClaim.Moved),
          restarted.record,
          "Step $step",
      )
      assertHolds(restarted.rowsOf(WINNER), before)
      restarted.fixture.controller.close()
    }
  }

  @Test
  fun `a signed-out phone leaves the former file alone and the account's next sign-in finishes it`() =
      runTest {
        val bed = bed("signed-out").apply { loserOnDrive() }
        bed.killAt(26)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()
        val switched = RetainedRecord(WINNER, GuestClaim.Moved, convergedFrom = HIGHER_ID)
        assertEquals(switched, killed.record)

        // A signed-out phone releases the claim at startup; nothing else of the record changes.
        val released = switched.copy(guestClaim = GuestClaim.None)
        val signedOut = bed.restart(killed.files, killed.record).also(beds::add)
        signedOut.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        val winnerRows = signedOut.rowsOf(WINNER)
        val formerRows = signedOut.rowsOf(LOSER)
        val waiting = signedOut.outbox(WINNER)
        val uploads = signedOut.remote.createdLog.toList()
        signedOut.start()

        assertEquals(Dataset.Guest, signedOut.fixture.openDataset())
        assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), signedOut.googleFiles())
        assertEquals(released, signedOut.record)
        assertTrue(signedOut.fixture.factory.deleted.isEmpty())
        assertEquals(emptyList(), signedOut.orphanReports.offers)
        assertEquals(winnerRows, signedOut.rowsOf(WINNER))
        assertEquals(formerRows, signedOut.rowsOf(LOSER))
        assertEquals(waiting, signedOut.outbox(WINNER))

        signedOut.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        runCurrent()

        assertEquals(WINNER, signedOut.fixture.openDataset())
        assertEquals(listOf(LOWER_ID.value), signedOut.googleFiles())
        assertEquals(RetainedRecord(WINNER, GuestClaim.None), signedOut.record)
        assertEquals(winnerRows, signedOut.rowsOf(WINNER))
        assertEquals(waiting, signedOut.outbox(WINNER))
        val heldByWinner =
            listOf("mov-winner", "mov-winner-wins").map { AggregateKey("movimiento", it) }
        assertTrue(
            heldByWinner.none { it in signedOut.outbox(WINNER) },
            "A held row is re-uploaded",
        )
        assertEquals(uploads, signedOut.remote.createdLog)
        assertEquals(emptyList(), signedOut.remote.deleted)
        assertEquals(emptyList(), signedOut.failures.failures)
        val applied =
            signedOut.withDatabase(WINNER) {
              SyncStateStore(it, Dispatchers.Unconfined).appliedFiles()
            }
        assertTrue("base-loser" in applied, "The former file's Drive base stays absorbed")
      }

  @Test
  fun `another account's sign-in leaves the former file and the flag of the signed-out account`() =
      runTest {
        val bed = bed("other-account").apply { loserOnDrive() }
        bed.killAt(26)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()
        val switched = RetainedRecord(WINNER, GuestClaim.Moved, convergedFrom = HIGHER_ID)

        val phone = bed.restart(killed.files, killed.record).also(beds::add)
        phone.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        phone.start()
        val other = Dataset.Google(DatasetId.parse("0d0d0d0d-0d0d")!!, OTHER_SUBJECT)
        phone.rowsOf(other)
        phone.fixture.retained.set(
            RetainedState(listOf(switched, RetainedRecord(other, GuestClaim.None)))
        )

        phone.fixture.links.state.value =
            DataOutcome.Success(
                AccountLink.Google(GoogleAccount(OTHER_SUBJECT, "b@example.com", null))
            )
        runCurrent()

        assertEquals(other, phone.fixture.openDataset())
        assertEquals(switched, phone.fixture.retained.current.recordOf(WINNER.subject))
        assertTrue(HIGHER_ID.value in phone.googleFiles())
        assertTrue(phone.fixture.factory.deleted.isEmpty())
      }

  @Test
  fun `a former file that cannot be deleted at sign-in keeps the flag and the next start finishes it`() =
      runTest {
        val bed = bed("delete-fails").apply { loserOnDrive() }
        bed.killAt(26)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()
        val switched = RetainedRecord(WINNER, GuestClaim.Moved, convergedFrom = HIGHER_ID)

        val phone = bed.restart(killed.files, killed.record).also(beds::add)
        phone.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        phone.start()
        phone.fixture.factory.failDeletes = true
        phone.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        runCurrent()

        assertEquals(WINNER, phone.fixture.openDataset())
        assertIs<TransitionState.Idle>(phone.transitions.state.value)
        assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), phone.googleFiles())
        assertEquals(switched.copy(guestClaim = GuestClaim.None), phone.record)
        phone.fixture.controller.close()

        val next = phone.restart().also(beds::add)
        next.start()

        assertEquals(WINNER, next.fixture.openDataset())
        assertEquals(listOf(LOWER_ID.value), next.googleFiles())
        assertEquals(RetainedRecord(WINNER, GuestClaim.None), next.record)
      }

  // A convergence that cannot finish is visible and never a loop.

  @Test
  fun `an unreadable winner base shows Failed twice, then holds and raises the event on the third`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        bed.corrupt(WINNER_BASE)
        val before = bed.rowsOf(LOSER)

        assertNull(bed.convergence.converge(LOWER_ID).await())
        assertFailed(bed)
        assertEquals(emptyList(), bed.repeated())
        assertEquals(LOSER, bed.fixture.openDataset())

        retry(bed)
        assertFailed(bed)
        assertEquals(emptyList(), bed.repeated())
        retry(bed)

        val events = bed.repeated()
        assertEquals(1, events.size)
        assertEquals(SyncReasonCode.UNKNOWN, events.single().reason)
        assertEquals(mapOf(SyncCountKey.FAILURE_STREAK to 3), events.single().counts)
        assertIs<TransitionState.Idle>(bed.transitions.state.value, "The third failure is held")
        assertEquals(false, bed.convergence.converge(LOWER_ID).await())
        assertEquals(1, bed.repeated().size, "Only the third failure raises it")
        assertEquals(
            List(4) { DataOperation.DATASET_CONVERGE },
            bed.failures.failures.map { it.first },
        )
        assertEquals(LOSER, bed.fixture.openDataset())
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(before, bed.rowsOf(LOSER))
        val text = bed.harness.telemetry.text()
        assertFalse(HIGHER_ID.value in text || LOWER_ID.value in text, text)
      }

  @Test
  fun `after a failed convergence the loser's next listing asks to converge again`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.failOnce("list", GoogleApiError.Network)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(LOSER, bed.fixture.openDataset())
    val decision =
        SyncStateStore(bed.sessionDatabase(), Dispatchers.Unconfined).let { state ->
          analyze(state.listingInput(bed.remote.listedFiles(), HIGHER_ID))
        }
    assertEquals(ListingDecision.ConvergeTo(LOWER_ID), decision)
  }

  @Test
  fun `a failure is reported once with no content`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.failAlways("list", GoogleApiError.Network)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    val (operation, error) = bed.failures.failures.single()
    assertEquals(DataOperation.DATASET_CONVERGE, operation)
    assertIs<PrivateApplyFailure.ListingFailed>(error)
    val text = error.stackTraceToString().substringBefore("\tat ")
    assertFalse(HIGHER_ID.value in text || LOWER_ID.value in text, text)
  }

  @Test
  fun `an earlier winner file with a verified base is never touched and the convergence fails`() =
      runTest {
        assertStaleWinnerKept {
          it.withDatabase(WINNER) { db -> db.syncQueries.updateVerifiedBase("base-kept") }
        }
      }

  @Test
  fun `an earlier winner file with a staged file is never touched and the convergence fails`() =
      runTest {
        assertStaleWinnerKept {
          it.withDatabase(WINNER) { db ->
            db.syncQueries.updateStagedFile("staged-kept", "change", "sha", "md5", 10L)
          }
        }
      }

  @Test
  fun `an earlier winner file of another owner is never touched and the convergence fails`() =
      runTest {
        assertStaleWinnerKept {
          val driver = FileDatabaseDriverFactory(it.directory).createDriver(WINNER)
          try {
            driver.execute(null, "UPDATE sync_state SET owner_subject = 'another-subject'", 0)
          } finally {
            driver.close()
          }
        }
      }

  @Test
  fun `an earlier winner file that cannot be read is never touched and the convergence fails`() =
      runTest {
        assertStaleWinnerKept {
          File(it.directory, "tallybook-${LOWER_ID}.db").writeText("not sqlite")
        }
      }

  @Test
  fun `an earlier winner file that another account's record names is kept and that dataset is intact`() =
      runTest {
        assertStaleWinnerKept(
            named = RetainedRecord(Dataset.Google(WINNER.id, OTHER_SUBJECT), GuestClaim.None)
        ) {}
      }

  @Test
  fun `an earlier winner file that another account's convergedFrom names is kept`() = runTest {
    val otherDataset = Dataset.Google(DatasetId.parse("0d0d0d0d-0d0d")!!, OTHER_SUBJECT)
    assertStaleWinnerKept(
        named = RetainedRecord(otherDataset, GuestClaim.None, convergedFrom = WINNER.id)
    ) {}
  }

  @Test
  fun `startup recovery keeps a stale ready winner file and reports it once`() = runTest {
    val ledger = InMemoryOrphanLedger()
    val bed = bed().apply { loserOnDrive() }
    bed.killAt(25)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    val killed = checkNotNull(bed.killed)
    bed.fixture.controller.close()

    val first = bed.restart(killed.files, killed.record, ledger).also(beds::add)
    first.start()

    assertEquals(LOSER, first.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), first.googleFiles())
    assertEquals(AssociationState.Ready, first.syncState(WINNER)?.association)
    assertEquals(
        listOf(OrphanKeepReason.NotBuilding),
        first.orphanReports.reports.map { it.first },
    )
    val kept = first.rowsOf(WINNER)

    // The first start also erased the backed-up guest, which changes the reason of the same orphan.
    val second = first.restart(ledger = ledger).also(beds::add)
    second.start()

    assertEquals(LOSER, second.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), second.googleFiles())
    assertEquals(kept, second.rowsOf(WINNER))
    assertEquals(listOf(OrphanKeepReason.NoGuest), second.orphanReports.reports.map { it.first })

    val third = second.restart(ledger = ledger).also(beds::add)
    third.start()

    assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), third.googleFiles())
    assertEquals(emptyList(), third.orphanReports.reports)
  }

  // Helpers.

  /** A convergence killed once the winner was ready, then [spoil]ed, that must leave it alone. */
  private suspend fun TestScope.assertStaleWinnerKept(
      named: RetainedRecord? = null,
      spoil: (JoinTestBed) -> Unit,
  ) {
    val bed = bed().apply { loserOnDrive() }
    bed.killAt(25)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    val killed = checkNotNull(bed.killed)
    bed.fixture.controller.close()
    val restarted = bed.restart(killed.files, killed.record).also(beds::add)
    if (named != null) {
      // The ready winner is unrecorded for the loser's account, which the other record cannot be.
      val own = checkNotNull(restarted.record)
      restarted.fixture.retained.set(RetainedState(listOf(own, named)))
    }
    restarted.start()
    spoil(restarted)
    val loserRows = restarted.rowsOf(LOSER)
    val files = File(restarted.directory, "tallybook-${LOWER_ID}.db")
    val before = files.readBytes()

    assertNull(restarted.convergence.converge(LOWER_ID).await())

    assertTrue(before.contentEquals(files.readBytes()), "The earlier winner file was modified")
    assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), restarted.googleFiles())
    assertEquals(LOSER, restarted.fixture.openDataset())
    assertEquals(loserRows, restarted.rowsOf(LOSER))
    assertEquals(
        listOf<Class<*>>(ConvergenceFailure.EarlierAttemptKept::class.java),
        restarted.failures.failures.map { it.second::class.java },
    )
    if (named != null) assertTrue(named in restarted.fixture.retained.current.records)
  }

  private suspend fun TestScope.assertFailsBeforeSwitch(step: Int) {
    val bed = bed().apply { loserOnDrive() }
    val before = bed.rowsOf(LOSER)
    bed.failAt(step)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(RetainedRecord(LOSER, guestClaim = GuestClaim.Moved), bed.record)
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles(), "No file of the winner is left")
    assertEquals(before, bed.rowsOf(LOSER))
    assertFailed(bed)
    bed.fixture.controller.close()

    val restarted = bed.restart().also(beds::add)
    restarted.start()
    assertEquals(LOSER, restarted.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), restarted.googleFiles())
    assertEquals(before, restarted.rowsOf(LOSER))
    assertRetains(restarted, LOSER)
    assertNotNull(restarted.convergence.converge(LOWER_ID).await())
    assertEquals(WINNER, restarted.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
    assertHolds(restarted.rowsOf(WINNER), before.movable())
  }

  /** The record names [dataset] and no former one; the guest erase may have cleared its flag. */
  private fun assertRetains(bed: JoinTestBed, dataset: Dataset.Google) {
    assertEquals(dataset, checkNotNull(bed.record).dataset)
    assertNull(checkNotNull(bed.record).convergedFrom)
  }

  private fun assertFailed(bed: JoinTestBed) {
    val state = assertIs<TransitionState.Failed>(bed.transitions.state.value)
    assertEquals(TransitionKind.Converge, state.kind)
  }

  /** No row of [before] is lost: the winner holds it, or a row that beat it by its stamp. */
  private fun assertHolds(rows: List<SyncAggregate>, before: List<SyncAggregate>) {
    val held = rows.associateBy { it.key }
    before.forEach { row ->
      val now = checkNotNull(held[row.key]) { "A row of the loser is missing" }
      assertTrue(now.stamp >= row.stamp, "A row of the loser went back to an older version")
    }
  }

  // The run suspends on Drive calls that complete on other threads, so it is awaited by state.
  private suspend fun retry(bed: JoinTestBed) {
    assertIs<TransitionState.Failed>(bed.transitions.state.value).retry()
    bed.transitions.state.first { it !is TransitionState.Working }
  }

  private fun JoinTestBed.repeated() =
      harness.telemetry.events.filter { it.key == SyncEventKey.REPEATED_FAILURE }

  private fun JoinTestBed.failAt(step: Int) {
    harness.atCheckpoint = { if (it == AssociationStep(step)) error("injected at step $step") }
  }

  private fun JoinTestBed.corrupt(fileId: String) {
    val file = remote.stored.getValue(fileId)
    val bytes = file.bytes.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
    remote.stored[fileId] = StoredFile(file.properties, bytes)
  }

  private suspend fun JoinTestBed.loserOnDrive() {
    winnerWriter(remote).winnerDataset()
    associate(loserRows())
    publishBase("base-loser")
  }

  private fun TestScope.bed(name: String = "device"): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = AuditedRemote(), ids = fixedId(HIGHER_ID))
        .also(beds::add)
  }
}
