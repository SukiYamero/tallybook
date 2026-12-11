package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereNotice
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleDataErasure
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.dataset.SignOutRefusal
import com.kurobello.tallybook.core.data.dataset.SignOutResult
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first

/**
 * What the account's other devices live through when one device erases its data, on the
 * multi-device world (single-account: the devices share one account and one Drive). Each test is a
 * named scenario of the stage-4 spec; the seeded walk with erasures in it is `WorldSimulationTest`,
 * and the erasure's own matrix on one device is `ErasureCrashMatrixTest`.
 */
class ErasureWorldTest {
  /**
   * The others find the marker at their foreground, persist the intent, erase their own data for
   * the account and land on the welcome screen with the notice that names A's device. No file is
   * created after the marker; the guest each of them keeps is exactly what it was.
   */
  @Test
  fun `EraseThenOthersReact the others erase their own data and land on the welcome screen`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(b.retainedDataset())
        val guestB = b.holdGuestRows(2)
        val guestC = c.holdGuestRows(1)
        listOf(b, c).forEach { scene.invariants.guest.baseline(it) }
        scene.writes.recordAll(this)
        val fromSeq = drive.audit.size

        assertEquals(ErasureOutcome.Erased, a.erase())
        foregroundAndWait(b, c)

        a.assertWelcome()
        listOf(b, c).forEach {
          it.assertReacted(dataset, "Sim Phone", guestHasData = true)
          assertEquals(1, it.reactions(), "device ${it.index} reacted once")
          scene.invariants.guest.verify(it)
        }
        assertEquals(guestB, b.openGuestMovimientos())
        assertEquals(guestC, c.openGuestMovimientos())
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a sync file was created after the marker")
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        listOf(b, c).forEach { it.acknowledgeNotice() }
        assertNull(b.erasedElsewhereNotice())
        assertNull(c.erasedElsewhereNotice())
        scene.check()
        checkNoFailures()
      }

  /**
   * B is killed at each step of its reaction (and before the session closes): the restart finishes
   * it with no Drive request, never reports a missing dataset file, keeps the notice until
   * "Entendido" and ends on the welcome screen.
   */
  @Test
  fun `ReactionKilledAtEveryStep every restart finishes the reaction with zero Drive requests`() =
      listOf(
              null,
              ErasureSteps.SessionClosed,
              ErasureSteps.LocalFiles,
              ErasureSteps.RecordCleared,
              ErasureSteps.SignedOut,
          )
          .forEachIndexed { index, step ->
            runWorld(2, seed = 20L + index) { reactionKilledAfter(step) }
          }

  private suspend fun SimWorld.reactionKilledAfter(step: Int?) {
    convergedPair()
    val scene = Scene(this)
    val (a, b) = devices
    val dataset = checkNotNull(b.retainedDataset())
    val guest = b.holdGuestRows(2)
    scene.invariants.guest.baseline(b)
    assertEquals(ErasureOutcome.Erased, a.erase())
    val point = step?.let { ErasureSteps.checkpoint(it) }
    val held = point?.let { b.suspendAt(it, 1) }
    point?.let { b.arm(KillPlan(it, 1)) }
    if (point == null) b.koin.get<AppForeground>().set(false)

    if (held != null) {
      b.foreground()
      b.advanceUntilHeld(held)
    } else {
      b.backUpNow()
      assertTrue(b.isGoogleOpen, "the session closed in the background")
      assertNotNull(b.retainedRecord()?.erasedElsewhere, "the intent was not persisted")
    }
    val calls = b.view.calls.size
    held?.release()
    if (held == null) b.restart()
    b.advance(10.minutes)

    assertEquals(calls, b.view.calls.size, "step $step: the reaction sent a Drive request")
    assertEquals(if (held != null) listOf(point) else emptyList(), b.kills, "step $step")
    assertEquals(2, b.boots, "step $step: one restart")
    b.assertReacted(dataset, "Sim Phone", guestHasData = true)
    assertEquals(guest, b.openGuestMovimientos(), "step $step: the guest changed")
    scene.invariants.guest.verify(b)
    b.restart()
    b.advance(1.minutes)
    assertEquals(ErasedElsewhereNotice("Sim Phone"), b.erasedElsewhereNotice(), "step $step")
    b.acknowledgeNotice()
    assertNull(b.erasedElsewhereNotice())
    b.assertWelcome(guestHasData = true)
    scene.check()
    checkNoFailures()
  }

  /** The edits C never sent are not published by the reaction and are gone with its dataset. */
  @Test
  fun `EraseWithUnsentEdits the device reacts, the edits are not published and are gone`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(c.retainedDataset())
        c.setNetwork(false)
        val unsent = listOf(scene.add(c, 5_000, 6), scene.add(c, 5_001, 7))
        c.advance(2.minutes)
        assertTrue(c.stateStore().outboxSize() > 0, "the edits were published offline")
        assertEquals(ErasureOutcome.Erased, a.erase())
        c.setNetwork(true)
        val fromSeq = drive.audit.size

        foregroundAndWait(c, b)

        c.assertReacted(dataset, "Sim Phone")
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "an unsent edit was published")
        assertTrue(DriveReader(drive).mergedContent().isEmpty(), "Drive holds rows")
        assertFalse(LocalDataBed(c.dataDirectory).exists(dataset), "the edits are still on C")
        assertTrue(unsent.none { it in c.openGuestMovimientos() }, "the edits reached the guest")
        scene.check()
        checkNoFailures()
      }

  /**
   * A is killed at each step of its erasure and before each delete, as a real process death. In one
   * run its phone restarts offline and the others look before it can resume: from the marker on
   * they react by themselves and sweep what the erasure had not deleted yet (both of them deleting
   * is fine), and when A is back it finishes by itself. In the other the phone restarts online and
   * resumes at once. Either way Drive ends with the one marker, and A made no sync file.
   */
  @Test
  fun `EraseInterrupted a kill at every step and every delete is finished and the others react`() {
    val seeded =
        runWorld(3) {
          convergedTrio()
          drive.files.size
        }
    val kills =
        ErasureSteps.All.map<Int, ErasureKill> { ErasureKill.AtStep(it) } +
            (1..seeded).map { ErasureKill.beforeDelete(it) }

    kills.forEachIndexed { index, kill ->
      listOf(true, false).forEach { offline ->
        runWorld(3, seed = 10L + index) { erasureKilledAt(kill, offline) }
      }
    }
  }

  private suspend fun SimWorld.erasureKilledAt(kill: ErasureKill, offline: Boolean) {
    convergedTrio()
    val scene = Scene(this)
    val (a, b, c) = devices
    a.accessCheck = AccessCheck.CreatesAndDeletes
    val record = checkNotNull(a.retainedRecord())
    LocalDataBed(a.dataDirectory).saveCopy(record.dataset)
    val guestBefore = a.guestMovimientosOnDisk()
    scene.writes.recordAll(this)
    val fromSeq = drive.audit.size
    a.offlineAtDeath = offline

    val killed = a.erase(afterReauthentication = { kill.arm(a) })

    assertNull(killed, "$kill: the erasure was not interrupted")
    assertEquals(2, a.boots, "$kill: the process restarted once")
    val marker = markerCount() > 0
    foregroundAndWait(b, c)
    if (marker && offline) {
      listOf(b, c).forEach {
        assertEquals(1, it.reactions(), "$kill: device ${it.index} did not react")
        assertFalse(it.isGoogleOpen, "$kill: device ${it.index} still holds the dataset")
      }
      assertTrue(
          drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).isEmpty(),
          "$kill: the others left strays: ${drive.files.keys}",
      )
    } else if (!marker) {
      listOf(b, c).forEach { assertEquals(0, it.reactions(), "$kill: ${it.index} reacted early") }
    }

    a.setNetwork(true)
    a.advance(10.minutes)
    foregroundAndWait(b, c)

    assertNull(a.retainedRecord(), "$kill: the record is left")
    val bed = LocalDataBed(a.dataDirectory)
    assertFalse(bed.exists(record.dataset), "$kill: the dataset is left")
    assertTrue(bed.copiesOf(record.dataset.subject).isEmpty(), "$kill: a protected copy is left")
    assertEquals(1, markerCount(), "$kill: the erase wrote more than one marker")
    assertDriveHoldsOnlyMarkers(setOf(record.dataset.id))
    assertTrue(syncFilesSince(fromSeq).isEmpty(), "$kill: a sync file was created")
    assertEquals(guestBefore, a.guestMovimientosOnDisk(), "$kill: the guest data changed")
    listOf(b, c).forEach { it.assertReacted(record.dataset, "Sim Phone") }
    scene.check()
    checkNoFailures()
  }

  /**
   * B lists with no marker, A erases completely, and B's create is accepted after A's last listing:
   * B's re-list after the upload sees the marker, B deletes its own file and reacts.
   */
  @Test
  fun `EraseRaceUpload a create accepted after the erase is deleted by its own device`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(b.retainedDataset())
        val held = scene.holdPublish(b, 7_000)
        val fromSeq = drive.audit.size

        assertEquals(ErasureOutcome.Erased, a.erase())
        held.gate.release()
        advance(2.minutes)
        c.foreground()
        advance(2.minutes)

        val landed = createdBy(b.index, fromSeq)
        val marker = drive.audit.filterIsInstance<DriveEvent.Created>().single { it.isMarker }
        assertTrue(landed.seq > marker.seq, "the create did not land after the marker")
        val deleted =
            drive.audit.filterIsInstance<DriveEvent.Deleted>().single { it.id == landed.id }
        assertEquals(b.index, deleted.device, "B did not delete its own file")
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        b.assertReacted(dataset, "Sim Phone")
        scene.check()
        checkNoFailures()
      }

  /**
   * The same race when B's re-list cannot see the marker (a listing that lags): the stray stays
   * hidden from every consumer, and the next device that lists, C here, deletes it.
   */
  @Test
  fun `EraseRaceUpload a stray the re-list missed stays hidden until another device lists`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(b.retainedDataset())
        val held = scene.holdPublish(b, 7_000)
        val fromSeq = drive.audit.size
        b.view.createLag = 1

        assertEquals(ErasureOutcome.Erased, a.erase())
        held.gate.release()
        b.advance(30.seconds)

        val stray = createdBy(b.index, fromSeq).id
        assertEquals(
            setOf(stray),
            drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).keys,
        )
        assertEquals(0, b.reactions(), "the lagging listing showed B the marker")
        c.foreground()
        advance(5.minutes)

        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        assertTrue(c.strayReports() > 0, "nobody reported removing the stray")
        assertEquals(0, b.reactions(), "B had not listed again")
        b.foreground()
        advance(5.minutes)
        listOf(b, c).forEach { it.assertReacted(dataset, "Sim Phone") }
        scene.check()
        checkNoFailures()
      }

  /**
   * The residual the design states: B's create was on the wire when A finished, B died before it
   * listed again and nobody else lists. The file stays, hidden from every consumer; A's result
   * stays `Erased`; the first device that lists afterwards removes it.
   */
  @Test
  fun `EraseRaceUpload the residual stray stays hidden and the next device removes it`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(b.retainedDataset())
        val onTheWire = b.view.holdNextCreate()
        scene.add(b, 7_000, 4)
        val fromSeq = drive.audit.size
        val publish = launch(b) { backUpNow() }
        advanceUntil("the create is on the wire") { onTheWire.isSent }

        val outcome = a.erase()
        b.kill()
        advance(1.seconds)
        onTheWire.release()
        advance(2.minutes)

        assertEquals(ErasureOutcome.Erased, outcome)
        val stray = createdBy(b.index, fromSeq).id
        assertTrue(drive.hasFile(stray), "the stray is not on Drive")
        assertEquals(
            setOf(stray),
            drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).keys,
        )
        a.linkAccount()
        assertEquals(AssociationInspection.SeedsOnly, a.inspect(), "the stray is not hidden")
        scene.invariants.markResidual(stray)

        c.foreground()
        advance(5.minutes)

        assertFalse(drive.hasFile(stray), "the next device did not remove it")
        assertTrue(c.strayReports() > 0, "the removal was not reported")
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        publish.cancel()
        scene.check()
        checkNoFailures()
      }

  /**
   * The required flow. A erases and starts fresh with the same account, creating a new dataset; B
   * (the old dataset, offline during all that) opens later, reacts, shows the notice and lands on
   * the welcome screen; B signs in and is offered, and joins, the new dataset. The old marker never
   * touches the new dataset. With the new ID lower than B's old one, B would have converged into it
   * without the marker check and resurrected its erased rows. B's guest, which holds rows of its
   * own, is byte-identical until the join, which takes those rows into the new dataset by design.
   */
  @Test
  fun `EraseOldMarkerNewDataset the new dataset has a lower ID than the old one`() =
      oldMarkerNewDataset(oldId = HIGHER_DATASET, newId = LOWER_DATASET)

  @Test
  fun `EraseOldMarkerNewDataset the new dataset has a higher ID than the old one`() =
      oldMarkerNewDataset(oldId = LOWER_DATASET, newId = HIGHER_DATASET)

  private fun oldMarkerNewDataset(oldId: String, newId: String) =
      runWorld(2, datasetIds = listOf(listOf(oldId, newId), emptyList())) {
        convergedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val old = checkNotNull(b.retainedDataset())
        assertEquals(datasetId(oldId), old.id)
        val guest = b.holdGuestRows(2)
        scene.invariants.guest.baseline(b)
        val oldRows = b.liveMovimientos().keys
        scene.writes.recordAll(this)
        b.setNetwork(false)

        assertEquals(ErasureOutcome.Erased, a.erase())
        assertEquals(StartedOver.Created(datasetId(newId)), a.startOver())
        scene.newEpoch()
        val fresh = scene.add(a, 7_000, 3)
        a.backUpNow()
        a.advance(1.minutes)
        assertTrue(drive.propertiesById.values.all { it.datasetId == datasetId(newId) })
        assertTrue(drive.propertiesById.isNotEmpty(), "the new dataset has no file on Drive")

        b.setNetwork(true)
        foregroundAndWait(b)

        b.assertReacted(old, "Sim Phone", guestHasData = true)
        assertEquals(guest, b.openGuestMovimientos())
        scene.invariants.guest.verify(b)
        b.acknowledgeNotice()
        b.assertWelcome(guestHasData = true)
        assertEquals(StartedOver.Joined(datasetId(newId)), b.startOver())
        settleToIdle("the new epoch converges")
        scene.writes.recordAll(this)

        val content =
            DriveReader(drive).mergedContent().map { it.root }.filterIsInstance<MovimientoRow>()
        val newRows = content.mapTo(mutableSetOf()) { it.id }
        assertTrue(fresh in newRows, "A's new row is not in the new dataset")
        assertTrue(guest.all { it in newRows }, "B's guest rows were lost by the join")
        assertTrue(oldRows.none { it in newRows }, "an erased row reached the new dataset")
        assertTrue(oldRows.none { it in b.liveMovimientos() }, "B holds an erased row")
        assertEquals(newRows, b.liveMovimientos().keys, "B and Drive disagree")
        assertEquals(1, b.reactions(), "the old marker made B react again")
        assertEquals(0, a.reactions(), "the old marker made A react")
        assertEquals(0, a.strayReports() + b.strayReports(), "a file of the new dataset was swept")
        assertEquals(1, markerCount())
        scene.check()
        checkNoFailures()
      }

  /**
   * C is offline across the erasure and a fresh start; online later it reacts instead of converging
   * into the new dataset, its offline edits are lost and no row of its old dataset reaches the new
   * one.
   */
  @Test
  fun `EraseOfflineReturns the device reacts and nothing of its old dataset reaches the new one`() =
      runWorld(
          3,
          datasetIds = listOf(listOf(HIGHER_DATASET, LOWER_DATASET), emptyList(), emptyList()),
      ) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val old = checkNotNull(c.retainedDataset())
        val oldRows = c.liveMovimientos().keys
        c.setNetwork(false)
        val offlineEdit = scene.add(c, 5_000, 6)
        c.advance(2.minutes)
        scene.writes.recordAll(this)

        assertEquals(ErasureOutcome.Erased, a.erase())
        assertEquals(StartedOver.Created(datasetId(LOWER_DATASET)), a.startOver())
        scene.newEpoch()
        a.backUpNow()
        c.setNetwork(true)
        foregroundAndWait(c, b)

        c.assertReacted(old, "Sim Phone")
        assertEquals(1, c.reactions())
        val rows =
            DriveReader(drive).mergedContent().map { it.root }.filterIsInstance<MovimientoRow>()
        val newRows = rows.mapTo(mutableSetOf()) { it.id }
        assertTrue(offlineEdit !in newRows, "the offline edit reached the new dataset")
        assertTrue(oldRows.none { it in newRows }, "an old row reached the new dataset")
        scene.check()
        checkNoFailures()
      }

  /**
   * B's cycle queued a convergence into the lower dataset while the app was in the background. A
   * marker that names B's own dataset (written by a device that never saw the lower one) lands
   * before the app returns, so the convergence runs before any cycle lists again. It finds the
   * marker, merges nothing into the lower dataset and B reacts, as a cycle that had listed first.
   */
  @Test
  fun `EraseBeforeConvergence a convergence that finds a marker for its loser reacts and merges nothing`() =
      runWorld(2, datasetIds = listOf(listOf(LOWER_DATASET), listOf(HIGHER_DATASET))) {
        val scene = Scene(this)
        val (winner, loser) = devices
        raceToCreate(heldAtRetain = 0)
        val old = checkNotNull(loser.retainedDataset())
        assertEquals(datasetId(HIGHER_DATASET), old.id)
        val loserRows = loser.liveMovimientos().keys
        val winnerRows = winner.liveMovimientos().keys
        val appForeground = loser.koin.get<AppForeground>()
        loser.background()
        appForeground.set(false)
        run(loser) { backUpNow() }
        run(winner) { backUpNow() }
        scene.advance(1.minutes)
        loser.backUpNow()
        assertEquals(old.id, loser.session.dataset.id, "the convergence waits for the foreground")
        scene.writes.recordAll(this)
        drive
            .view(winner.index)
            .createRaw(
                "marker-of-loser",
                markerProperties(setOf(old.id)),
                byteArrayOf(1),
                erased = setOf(old.id),
            )

        appForeground.set(true)
        loser.foreground()
        loser.advance(5.minutes)

        loser.assertReacted(old, "Planted", guestHasData = false)
        assertEquals(1, loser.reactions())
        assertEquals(
            winnerRows,
            winner.liveMovimientos().keys,
            "a row of the erased dataset arrived",
        )
        val onDrive =
            DriveReader(drive).mergedContent().map { it.root }.filterIsInstance<MovimientoRow>()
        assertTrue(
            onDrive.none { it.id in loserRows },
            "a row of the erased dataset reached Drive",
        )
        scene.left(loser)
        scene.check()
        checkNoFailures()
      }

  /**
   * Drive holds files of two datasets (a convergence's leftover), an unreadable base of a third and
   * a stray file of a newer format that names a dataset: the plan names all four, and after the
   * erase only markers remain. A dataset created while the erase waits is never named, so the
   * resumed erase leaves it alone, and the unreadable base of an erased dataset does not stop a
   * device from joining it.
   */
  @Test
  fun `EraseLeavesNoOtherDataset the plan names every dataset and a new one is left alone`() =
      runWorld(
          3,
          datasetIds = listOf(listOf(LOWER_DATASET), listOf(HIGHER_DATASET), listOf(THIRD_DATASET)),
      ) {
        val scene = Scene(this)
        val (winner, loser, newcomer) = devices
        associateBoth(guestMovimientos = 1)
        loser.backUpNow()
        winner.backUpNow()
        drive
            .view(newcomer.index)
            .createRaw("stray-newer", newerFormatBase("future-dataset"), byteArrayOf(1))
        drive
            .view(newcomer.index)
            .createRaw("unreadable-base", unreadableBase("unreadable-third"), byteArrayOf(2))
        val named =
            setOf(LOWER_DATASET, HIGHER_DATASET, "future-dataset", "unreadable-third")
                .map(::datasetId)
                .toSet()
        val loserDataset = checkNotNull(loser.retainedDataset())
        winner.offlineAtDeath = true

        assertNull(
            winner.erase(
                afterReauthentication = { ErasureKill.AtStep(ErasureSteps.DriveMarker).arm(winner) }
            )
        )

        val plan = checkNotNull(winner.retainedRecord()?.googleErasePending)
        assertEquals(named, plan.frozenIds, "the plan does not name every dataset")
        newcomer.boot()
        newcomer.linkAccount()
        assertEquals(
            AssociationInspection.SeedsOnly,
            newcomer.inspect(),
            "the erased files are visible",
        )
        check(newcomer.association().createFromSeeds().await() != null) { "the creation failed" }
        newcomer.settleUntil("the new dataset opens") { newcomer.isGoogleOpen }
        newcomer.foreground()
        newcomer.insertMovimiento(1_000, 2)
        newcomer.backUpNow()
        val fresh = newcomer.session.dataset.id
        assertEquals(datasetId(THIRD_DATASET), fresh)
        val freshFiles = drive.propertiesById.filterValues { it.datasetId == fresh }.keys
        assertTrue(freshFiles.isNotEmpty())

        winner.setNetwork(true)
        winner.advance(10.minutes)
        loser.foreground()
        advance(5.minutes)

        assertNull(winner.retainedRecord(), "the erase did not finish")
        assertEquals(1, markerCount())
        assertEquals(
            freshFiles,
            drive.propertiesById.keys,
            "the resumed erase touched the new dataset",
        )
        assertEquals(
            named,
            drive.account(SIM_ACCOUNT.subject).markers().flatMapTo(mutableSetOf()) {
              assertIs<SyncFile.EraseMarker>(it).datasetIds
            },
        )
        loser.assertReacted(loserDataset, "Sim Phone")
        drive
            .view(newcomer.index)
            .createRaw("late-unreadable", unreadableBase(HIGHER_DATASET), byteArrayOf(3))
        scene.invariants.markInFlight("late-unreadable")
        assertEquals(StartedOver.Joined(fresh), loser.startOver())
        assertNull(loser.pauseCode(), "an unreadable file of an erased dataset stopped the join")
        scene.check()
        checkNoFailures()
      }

  /**
   * The person taps Borrar and presses Home between the local marker and the session close: the
   * open coordinator creates nothing, and the other device is unaffected until the Drive marker
   * exists.
   */
  @Test
  fun `EraseBackgroundWindow the open session publishes nothing and the other device is unaffected`() =
      runWorld(2) {
        convergedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val dataset = checkNotNull(b.retainedDataset())
        val dirty = listOf(scene.add(a, 2_000, 2), scene.add(a, 2_001, 3))
        val fromSeq = drive.audit.size
        val held = a.suspendAt(ErasureSteps.checkpoint(ErasureSteps.Persisted), 1)
        val outcomes = mutableListOf<ErasureOutcome?>()
        val run = launch(a) { outcomes += erase() }

        a.advanceUntilHeld(held)
        assertTrue(a.koin.get<ErasureGate>().isHeld(SIM_ACCOUNT.subject))
        assertTrue(a.isGoogleOpen, "the session closes after the local marker")
        a.background()
        a.foreground()
        a.koin.get<AppForeground>().set(false)
        a.koin.get<AppForeground>().set(true)
        a.setNetwork(false)
        a.setNetwork(true)
        a.advance(5.minutes)

        assertTrue(syncFilesSince(fromSeq, a.index).isEmpty(), "A published inside the window")
        assertTrue(dirty.all { it in a.liveMovimientos() }, "A's rows left the phone")
        val upload = scene.upload(b, 6_000, 4)
        b.foreground()
        b.advance(5.minutes)
        assertEquals(0, b.reactions(), "B reacted before the Drive marker existed")
        assertNull(b.pauseCode())
        assertTrue(drive.hasFile(upload.file), "the other device could not publish")
        assertEquals(0, markerCount(), "the Drive marker was written inside the window")

        held.release()
        advance(10.minutes)
        run.join()
        foregroundAndWait(b)

        assertEquals(listOf<ErasureOutcome?>(ErasureOutcome.Erased), outcomes)
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        assertTrue(syncFilesSince(fromSeq, a.index).isEmpty(), "A created a sync file")
        a.assertWelcome()
        b.assertReacted(dataset, "Sim Phone")
        scene.check()
        checkNoFailures()
      }

  /**
   * A marker that cannot be read erases nothing and is never silent. With a live dataset there is
   * no reaction, no pause and one report per process; with the dataset's bases gone as well it is
   * the D3 choice, never an erase. A marker of a newer format pauses with "Update required" and no
   * sweep or erasure deletes it.
   */
  @Test
  fun `CorruptMarker a live dataset keeps syncing and reports once, never erases`() =
      runWorld(2) {
        convergedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val dataset = checkNotNull(b.retainedDataset())
        drive
            .view(a.index)
            .createRaw("corrupt-marker", corruptMarkerProperties(setOf(dataset.id)), byteArrayOf(1))

        repeat(3) {
          a.backUpNow()
          b.backUpNow()
        }
        scene.upload(a, 8_000, 5)
        b.backUpNow()

        listOf(a, b).forEach {
          assertEquals(0, it.reactions(), "device ${it.index} reacted to a corrupt marker")
          assertNull(it.pauseCode(), "device ${it.index} paused")
          assertEquals(1, it.unreadableMarkerReports(), "device ${it.index} reports once")
          assertTrue(it.isGoogleOpen)
        }
        assertTrue(drive.hasFile("corrupt-marker"))
        scene.check()
        checkNoFailures()
      }

  @Test
  fun `CorruptMarker with the bases gone it is the D3 choice and never an erase`() =
      runWorld(2) {
        convergedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val dataset = checkNotNull(b.retainedDataset())
        drive
            .view(a.index)
            .createRaw("corrupt-marker", corruptMarkerProperties(setOf(dataset.id)), byteArrayOf(1))
        drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).keys.toList().forEach {
          drive.lose(it)
        }
        scene.writes.recordAll(this)
        listOf(a, b).forEach { it.learnsItsBackupsAreMissing() }
        pausedByDesign += listOf(a.index, b.index)

        listOf(a, b).forEach {
          assertEquals(0, it.reactions())
          assertTrue(it.isGoogleOpen, "device ${it.index} erased its data")
          assertEquals(SyncPause.BackupsMissing, it.pauseCode())
        }
        assertTrue(drive.hasFile("corrupt-marker"))
        checkNoFailures()
      }

  @Test
  fun `CorruptMarker a marker of a newer format pauses with update required and is never deleted`() =
      runWorld(2) {
        convergedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val dataset = checkNotNull(b.retainedDataset())
        drive
            .view(a.index)
            .createRaw("newer-marker", newerMarkerProperties(setOf(dataset.id)), byteArrayOf(1))

        b.backUpNow()
        b.backUpNow()

        assertEquals(SyncPause.UpdateRequired, b.pauseCode())
        assertEquals(0, b.reactions(), "a marker nobody can read made B react")
        assertTrue(drive.hasFile("newer-marker"))
        assertEquals(ErasureOutcome.Erased, a.erase())
        a.advance(10.minutes)
        assertTrue(drive.hasFile("newer-marker"), "an erasure deleted a marker it cannot read")
        assertTrue(drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).isEmpty())
        assertNull(
            drive.audit.filterIsInstance<DriveEvent.Deleted>().firstOrNull {
              it.id == "newer-marker"
            }
        )
        checkNoFailures()
      }

  /**
   * Backups that vanish without any marker are not an erase: both devices reach D3 on their second
   * cycle, never react, never upload on their own, and "Volver a respaldar" works as before. D3's
   * erase never refuses and deletes the guest copy of moved data.
   */
  @Test
  fun `BackupsVanishWithoutMarker the others reach D3, back up again or erase locally`() =
      runWorld(3) {
        associateFirst(Association.Move, guestMovimientos = 2)
        join(1)
        val moved = joinKeepingClaim(2, guestMovimientos = 2)
        val (a, b, c) = devices
        val dataset = checkNotNull(c.retainedDataset())
        val rows = b.liveMovimientos()
        val fromSeq = drive.audit.size
        drive.account(SIM_ACCOUNT.subject).files(excludingMarkers = true).keys.toList().forEach {
          drive.lose(it)
        }
        c.setNetwork(true)

        listOf(a, b, c).forEach { it.learnsItsBackupsAreMissing() }
        pausedByDesign += listOf(a.index, b.index, c.index)

        listOf(a, b, c).forEach {
          assertEquals(0, it.reactions(), "device ${it.index} reacted without a marker")
          assertTrue(it.inSession<SyncCoordinator>().status.value != SyncStatus.ErasedElsewhere)
        }
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a device uploaded on its own")
        assertEquals(rows, b.liveMovimientos())

        b.backsUpAgain()
        assertNull(b.pauseCode())
        assertEquals(1, syncFilesSince(fromSeq).count { it.properties.kind == SyncFileKind.Base })

        assertIs<Unit>(c.koin.get<GoogleDataErasure>().erase().await())
        c.advance(1.minutes)
        assertNull(c.retainedRecord(), "D3's erase refused")
        assertFalse(LocalDataBed(c.dataDirectory).exists(dataset))
        assertEquals(emptySet(), c.openGuestMovimientos().intersect(moved), "the moved copy stayed")
        assertNull(c.claimNow())
        checkNoFailures()
      }

  /**
   * A device paused `TooLarge` or `CouldNotVerify` reacts at foreground; without a marker it keeps
   * its pause.
   */
  @Test
  fun `PausedDeviceReacts a held pause reacts to a marker and otherwise writes nothing`() =
      runWorld(3) {
        convergedTrio()
        val scene = Scene(this)
        val (a, b, c) = devices
        val dataset = checkNotNull(c.retainedDataset())
        b.stateStore().pause(SyncPause.TooLarge)
        c.stateStore().pause(SyncPause.CouldNotVerify)
        advance(6.minutes)
        val fromSeq = drive.audit.size

        listOf(b, c).forEach { it.foreground() }
        advance(1.minutes)

        assertEquals(SyncPause.TooLarge, b.pauseCode())
        assertEquals(SyncPause.CouldNotVerify, c.pauseCode())
        assertEquals(emptyList(), drive.audit.drop(fromSeq), "a paused device wrote to Drive")
        pausedByDesign += listOf(b.index, c.index)

        assertEquals(ErasureOutcome.Erased, a.erase())
        advance(6.minutes)
        listOf(b, c).forEach { it.foreground() }
        advance(5.minutes)

        listOf(b, c).forEach {
          assertEquals(1, it.reactions(), "device ${it.index}")
          it.assertReacted(dataset, "Sim Phone")
        }
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        pausedByDesign.clear()
        scene.check()
        checkNoFailures()
      }

  /**
   * The migration lock: while A holds the first base, sign-out and an account switch are refused,
   * online and offline. When the first base verifies the claim and the guest copy go and sign-out
   * works.
   */
  @Test
  fun `GuestLock sign-out and a switch are refused until the first base verifies`() =
      runWorld(2) {
        val a = devices.first()
        a.boot()
        val moved = List(2) { a.insertMovimiento(1_000L * (it + 1), it + 1) }.toSet()
        val held = a.suspendAt(SyncCheckpoint.AfterCreate, 1)
        a.associate(moves = true)
        a.advanceUntilHeld(held)
        assertEquals(GuestClaim.Moved, a.claimNow())

        listOf(true, false).forEach { online ->
          a.setNetwork(online)
          assertEquals(
              SignOutResult.Refused(SignOutRefusal.MigrationPending),
              a.koin.get<DatasetTransitions>().signOut().await(),
              "online=$online",
          )
          val switched = a.koin.get<AccountLinkRepository>().connectDrive(SIM_ACCOUNT_B)
          assertEquals(
              GoogleAccessError.MigrationPending,
              assertIs<GoogleAccessResult.Failure>(switched).error,
              "online=$online",
          )
        }
        a.setNetwork(true)
        assertTrue(a.isGoogleOpen)

        held.release()
        settleToIdle("the first base verifies")

        assertEquals(GuestClaim.None, a.claimNow())
        assertEquals(
            emptySet(),
            a.guestMovimientosOnDisk().intersect(moved),
            "the guest copy stayed",
        )
        assertEquals(SignOutResult.SignedOut, a.koin.get<DatasetTransitions>().signOut().await())
        a.advance(1.minutes)
        a.assertWelcome()
        checkNoFailures()
      }

  /** The erase of A while its claim is held deletes the guest copy first and completes. */
  @Test
  fun `GuestLock the erase while the claim is held deletes the guest copy and completes`() =
      runWorld(2) {
        val a = devices.first()
        a.boot()
        repeat(2) { a.insertMovimiento(1_000L * (it + 1), it + 1) }
        val held = a.suspendAt(SyncCheckpoint.AfterCreate, 1)
        a.associate(moves = true)
        a.advanceUntilHeld(held)
        val dataset = checkNotNull(a.retainedDataset())
        assertEquals(GuestClaim.Moved, a.claimNow())

        assertEquals(ErasureOutcome.Erased, a.erase())
        a.advance(10.minutes)

        a.assertWelcome()
        assertEquals(emptySet(), a.guestMovimientosOnDisk(), "the guest copy stayed")
        assertDriveHoldsOnlyMarkers(setOf(dataset.id))
        checkNoFailures()
      }

  /** A device that reacts while it holds a `Moved` claim deletes the guest copy with its data. */
  @Test
  fun `GuestLock a device that reacts with a moved claim deletes the guest copy`() =
      runWorld(2) {
        associateFirst(Association.Move, guestMovimientos = 2)
        val scene = Scene(this)
        val (a, b) = devices
        val moved = joinKeepingClaim(1, guestMovimientos = 2)
        val dataset = checkNotNull(b.retainedDataset())
        assertEquals(GuestClaim.Moved, b.claimNow())

        assertEquals(ErasureOutcome.Erased, a.erase())
        b.setNetwork(true)
        foregroundAndWait(b)

        b.assertReacted(dataset, "Sim Phone")
        assertEquals(emptySet(), b.openGuestMovimientos().intersect(moved), "the copy stayed")
        assertNull(b.claimNow())
        scene.check()
        checkNoFailures()
      }

  private suspend fun SimDevice.claimNow(): GuestClaim? = retainedRecord()?.guestClaim

  /**
   * The seeds of the multi-device walk that carry an erasure keep every invariant; they are played
   * here by number so the erasure cases run whatever `-Ptallybook.simWorldSeeds` says.
   */
  @Test
  fun `the walk's erasure seeds keep every invariant`() {
    val played = erasureSeeds().take(WALK_SEEDS).map { playWorld(WorldScenario.generate(it)) }

    assertEquals(WALK_SEEDS, played.size)
    played.forEach {
      assertEquals(null, it.failure, it.report())
      assertEquals(1, it.facts.erasures, "seed ${it.scenario.seed}")
    }
    assertTrue(played.any { it.facts.erasuresKilled > 0 }, "no erasure was killed")
    assertTrue(played.any { it.facts.reactions > 0 }, "nobody reacted")
    assertTrue(played.any { it.facts.freshStarts > 0 }, "nobody signed in again")
    assertTrue(played.any { it.scenario.setup.deviceCount == 3 }, "no three-device world")
  }

  @Test
  fun `an erasure seed replays byte for byte`() {
    val seed = erasureSeeds().first()
    val first = playWorld(WorldScenario.generate(seed))
    val again = playWorld(WorldScenario.generate(seed))

    assertEquals(null, first.failure, first.report())
    assertEquals(first.log, again.log)
    assertEquals(first.driveHistory, again.driveHistory)
    assertEquals(first.hashes, again.hashes)
    assertEquals(first.facts.summary(), again.facts.summary())
  }

  @Test
  fun `an erasure is generated once, after every join, with its follow-up on other steps`() {
    val scenarios =
        (1L..GENERATED_SEEDS)
            .map { WorldScenario.generate(it) }
            .filter { s -> s.steps.any { it is WorldStep.EraseAccount } }

    assertTrue(scenarios.size in MIN_ERASURE_SEEDS..GENERATED_SEEDS.toInt() / 2, "$scenarios")
    scenarios.forEach { scenario ->
      val steps = scenario.steps
      val erase = steps.single { it is WorldStep.EraseAccount } as WorldStep.EraseAccount
      val eraseAt = steps.indexOf(erase)
      val lastJoin = steps.indexOfLast { it is WorldStep.Join }
      assertTrue(eraseAt > lastJoin, "seed ${scenario.seed}: erased before everyone joined")
      val ack = steps.filterIsInstance<WorldStep.AcknowledgeNotice>().single()
      assertTrue(steps.indexOf(ack) > eraseAt, "seed ${scenario.seed}: acknowledged first")
      assertTrue(ack.device != erase.device, "seed ${scenario.seed}: the erasing device acked")
    }
  }

  private fun erasureSeeds(): List<Long> =
      (1L..SEARCHED_SEEDS).filter { seed ->
        WorldScenario.generate(seed).steps.any { it is WorldStep.EraseAccount }
      }

  private companion object {
    const val WALK_SEEDS = 6
    const val SEARCHED_SEEDS = 80L
    const val GENERATED_SEEDS = 60L
    const val MIN_ERASURE_SEEDS = 6
  }
}
