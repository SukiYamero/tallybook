package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopy
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.WholeCopyChoice
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Scenarios 10 and 11: files the app cannot take. A newer-format file stops every device with
 * "update required" and an unreadable base with the whole-copy choice; neither publishes, compacts
 * or deletes while it stands, and removing the file, or choosing, lets the devices go on.
 */
class DirectedChoiceTest {
  @Test
  fun `a newer-format file pauses both devices and removing it resumes them`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val fromSeq = drive.audit.size

        val poison = scene.plant(a, PoisonKind.NewerFormat)
        devices.forEach { run(it) { backUpNow() } }

        devices.forEach {
          assertEquals(SyncPause.UpdateRequired, it.pauseCode(), "device ${it.index}")
          assertIs<SyncStatus.UpdateRequired>(it.inSession<SyncCoordinator>().status.value)
        }
        val held = scene.add(a, 1_000, 1)
        a.tuning.thresholds = EAGER_THRESHOLDS
        repeat(3) {
          scene.add(a, 2_000L + it, 2 + it)
          run(a) { backUpNow() }
          scene.advance(1.minutes)
        }
        run(b) { backUpNow() }
        assertEquals(
            listOf(poison),
            drive.createdFrom(fromSeq).map { it.id },
            "nothing was published, so nothing was compacted",
        )
        assertEquals(emptyList(), drive.deletedFrom(fromSeq), "nothing was deleted over it")
        assertNull(b.liveMovimientos()[held])

        val wipe = a.poisonFiles().delete(a.stateStore().quarantined())
        assertEquals(DriveWipe.Deleted(1), wipe)
        scene.invariants.markPoison(poison)
        foregroundFor(1.minutes, scene)
        run(a) { backUpNow() }
        run(b) { backUpNow() }

        devices.forEach { assertNull(it.pauseCode(), "device ${it.index} resumed") }
        assertEquals(1_000L, b.liveMovimientos()[held], "what waited is published now")
        scene.compactEachDevice()
        scene.assertOnlyPoisonRemovalsUnproven(setOf(poison))
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `an unreadable base pauses both devices with the choice and removing it resumes them`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val fromSeq = drive.audit.size

        val poison = scene.plant(a, PoisonKind.UnreadableBase)
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach {
          assertEquals(SyncPause.ChoiceRequired, it.pauseCode(), "device ${it.index}")
          assertIs<SyncStatus.ChoiceRequired>(it.inSession<SyncCoordinator>().status.value)
        }
        val held = scene.add(a, 1_000, 1)
        run(a) { backUpNow() }
        assertEquals(listOf(poison), drive.createdFrom(fromSeq).map { it.id })
        assertEquals(emptyList(), drive.deletedFrom(fromSeq))

        assertEquals(DriveWipe.Deleted(1), a.poisonFiles().delete(a.stateStore().quarantined()))
        foregroundFor(1.minutes, scene)
        run(a) { backUpNow() }
        run(b) { backUpNow() }

        devices.forEach { assertNull(it.pauseCode(), "device ${it.index} resumed") }
        assertEquals(1_000L, b.liveMovimientos()[held])
        scene.compactEachDevice()
        scene.assertOnlyPoisonRemovalsUnproven(setOf(poison))
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `one device keeps its copy and the other uses Drive's, ending on the same rows`() =
      runWorld(2) {
        associateFirst(Association.Move, guestMovimientos = 2)
        join(1, guestMovimientos = 1)
        settleToIdle("the join")
        devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
        val scene = Scene(this)
        scene.writes.recordAll(this)
        val (a, b) = devices
        val firstBase = drive.currentBases().single()
        val atPlanting = drive.audit.size

        val poison = scene.plantUnreadableBase(a, supersedes = listOf(firstBase))
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { assertEquals(SyncPause.ChoiceRequired, it.pauseCode()) }

        val kept = scene.add(a, 4_000, 4)
        val replaced = b.insertMovimiento(5_000, 5)
        val epochBefore = b.session.epoch

        assertEquals(ChoiceResult.Done, a.inSession<WholeCopyChoice>().keepThisPhone())
        advance(1.minutes)
        assertNull(a.pauseCode())
        assertEquals(QuarantineReason.Declined, a.quarantineOf(poison))
        assertTrue(drive.hasFile(poison), "no Drive file is deleted by either choice")

        assertEquals(ChoiceResult.Done, b.inSession<WholeCopyChoice>().useDriveCopy())
        advance(1.minutes)
        assertNotEquals(epochBefore, b.session.epoch, "the epoch was bumped")
        assertNull(b.pauseCode())
        assertEquals(1, protectedCopiesOf(b).size, "this phone's copy stays inside the app")
        assertNull(b.liveMovimientos()[replaced], "the rows were replaced by the readable fold")
        assertTrue(drive.hasFile(poison))

        a.tuning.thresholds = EAGER_THRESHOLDS
        repeat(3) {
          scene.add(a, 6_000L + it, 6 + it)
          run(a) { backUpNow() }
          scene.advance(1.minutes)
        }
        val compaction = drive.baseOf(a.index, atPlanting, excluding = setOf(poison))
        assertTrue(
            firstBase in compaction.properties.supersedes,
            "the declined base's claim leaves the first base current: it is superseded by the real one",
        )
        assertTrue(poison !in drive.manifestOf(compaction))
        run(b) { backUpNow() }
        advance(1.minutes)

        assertTrue(drive.hasFile(poison), "the unreadable file is still on Drive")
        assertTrue(b.liveMovimientos().keys.containsAll(a.liveMovimientos().keys))
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `keeping this phone's copy publishes the first base when the unreadable one was the only base`() =
      runWorld(2) {
        val scene = Scene(this)
        val a = devices.first()
        a.boot()
        a.insertMovimiento(1_000, 1)
        a.linkAccount()
        assertIs<AssociationInspection.Offer>(a.inspect())
        assertTrue(a.association().move().await() != null)
        a.settleUntil("the dataset opens") { a.isGoogleOpen }
        assertTrue(drive.files.isEmpty(), "nothing has been uploaded yet")

        val poison = scene.plantUnreadableBase(a)
        a.foreground()
        advance(1.minutes)
        assertEquals(SyncPause.ChoiceRequired, a.pauseCode())
        assertEquals(setOf(poison), drive.files.keys, "no base of its own could be published")

        assertEquals(ChoiceResult.Done, a.inSession<WholeCopyChoice>().keepThisPhone())
        advance(1.minutes)

        assertNull(a.pauseCode())
        assertEquals(1, (drive.currentBases() - poison).size, "the first base was published")
        assertTrue(drive.hasFile(poison), "and the unreadable file is still there")
        a.tuning.thresholds = EAGER_THRESHOLDS
        repeat(3) {
          scene.editAndSync(a, 2_000L + it, 2 + it)
          scene.advance(1.minutes)
        }
        assertTrue(drive.deletedFrom(0).isNotEmpty(), "a compaction ran, so it is not blocked")
        scene.check()
        checkNoFailures()
      }

  /**
   * The listing rules put an unreadable base before the missing-bases check, so the devices ask for
   * the choice and never probe the lost first base. Keeping this phone declines the unreadable
   * file; only then is no base listed while one was applied, and two cycles of 404s on it pause the
   * device with Backups missing, whose "back up again" publishes a new first base.
   */
  @Test
  fun `a lost first base behind an unreadable one asks the choice, then backs up again`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val firstBase = drive.currentBases().single()
        scene.editAndSync(a, 1_000, 1)
        scene.editAndSync(b, 2_000, 2)
        devices.forEach { run(it) { backUpNow() } }
        scene.writes.recordAll(this)
        drive.lose(firstBase)
        val poison = scene.plantUnreadableBase(a)
        val fromSeq = drive.audit.size

        devices.forEach { run(it) { backUpNow() } }
        devices.forEach {
          assertEquals(SyncPause.ChoiceRequired, it.pauseCode(), "device ${it.index}")
          assertTrue("metadata:$firstBase" !in it.view.calls, "the lost base is not probed yet")
        }
        val held = scene.add(a, 3_000, 3)
        run(a) { backUpNow() }
        assertEquals(emptyList(), drive.createdFrom(fromSeq), "nothing publishes meanwhile")

        assertEquals(ChoiceResult.Done, a.inSession<WholeCopyChoice>().keepThisPhone())
        repeat(2) { run(a) { backUpNow() } }
        assertEquals(SyncPause.BackupsMissing, a.pauseCode(), "two cycles of 404s on the lost base")
        assertTrue("metadata:$firstBase" in a.view.calls)
        assertEquals(emptyList(), drive.createdFrom(fromSeq), "still nothing published")

        a.inSession<SyncCoordinator>().backUpAgain()
        advance(1.minutes)
        assertNull(a.pauseCode())
        val newBase = drive.createdFrom(fromSeq).single { it.properties.kind == SyncFileKind.Base }
        assertEquals(a.index, newBase.device)

        assertEquals(ChoiceResult.Done, b.inSession<WholeCopyChoice>().keepThisPhone())
        advance(1.minutes)
        run(b) { backUpNow() }
        assertNull(b.pauseCode())
        assertEquals(3_000L, b.liveMovimientos()[held], "the new base reaches the other device")
        assertTrue(drive.hasFile(poison), "no choice deletes the unreadable file")
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  /** With no readable file left, Drive's copy cannot replace anything: only keeping works. */
  @Test
  fun `a Drive holding nothing readable refuses the Drive copy and accepts this phone's`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        scene.editAndSync(a, 1_000, 1)
        devices.forEach { run(it) { backUpNow() } }
        scene.writes.recordAll(this)
        drive.loseCurrentFiles()
        val poison = scene.plantUnreadableBase(a)
        val fromSeq = drive.audit.size

        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { assertEquals(SyncPause.ChoiceRequired, it.pauseCode()) }
        val before = b.liveMovimientos()
        assertEquals(ChoiceResult.DriveUnreadable, b.inSession<WholeCopyChoice>().useDriveCopy())
        assertEquals(before, b.liveMovimientos(), "nothing was replaced")
        assertEquals(SyncPause.ChoiceRequired, b.pauseCode())

        devices.forEach {
          assertEquals(ChoiceResult.Done, it.inSession<WholeCopyChoice>().keepThisPhone())
          repeat(2) { _ -> run(it) { backUpNow() } }
          assertEquals(SyncPause.BackupsMissing, it.pauseCode(), "device ${it.index}")
        }
        a.inSession<SyncCoordinator>().backUpAgain()
        advance(1.minutes)
        run(b) { backUpNow() }
        advance(1.minutes)
        assertNull(a.pauseCode())
        assertEquals(
            1,
            drive.createdFrom(fromSeq).count { it.properties.kind == SyncFileKind.Base },
        )
        assertTrue(drive.hasFile(poison))
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  private suspend fun SimWorld.foregroundFor(duration: Duration, scene: Scene) {
    foregroundAll()
    scene.advance(duration)
  }

  private suspend fun protectedCopiesOf(device: SimDevice): List<ProtectedCopy> =
      (device.koin.get<ProtectedCopyStore>().list() as DataOutcome.Success).data
}
