package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.ErasureStep
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

private val GRANT = DriveAccessGrant("seed", GoogleScopes.driveAccess)
private val DATASET_A = checkNotNull(DatasetId.parse("dataset-a"))
private val DATASET_B = checkNotNull(DatasetId.parse("dataset-b"))
private const val FUTURE_FORMAT = 2
private const val BACKOFF_ATTEMPTS = 4

private fun newDrive() = FakeDrive(Random(7)) { Instant.parse("2026-12-08T10:00:00Z") }

private suspend fun FakeDrive.seedBase(
    id: String,
    dataset: DatasetId = DATASET_A,
    supersedes: List<String> = emptyList(),
) = create(GRANT, id, properties(SyncFileKind.Base, dataset, supersedes = supersedes), BYTES)

private suspend fun FakeDrive.seedChange(id: String, dataset: DatasetId = DATASET_A) =
    create(GRANT, id, properties(SyncFileKind.Change, dataset), BYTES)

private suspend fun FakeDrive.seedNewerFormat(id: String) =
    create(GRANT, id, properties(SyncFileKind.Change, DATASET_A, FUTURE_FORMAT), BYTES)

private suspend fun FakeDrive.seedRaw(id: String, kind: String, vararg more: Pair<String, String>) =
    view(0).createRaw(id, mapOf("tallybookKind" to kind, *more), BYTES)

private suspend fun FakeDrive.seedUnreadable(id: String) = seedRaw(id, "change")

private suspend fun FakeDrive.seedAccessCheck(id: String) = seedRaw(id, "access-check")

private suspend fun FakeDrive.seedUnknownKind(id: String) = seedRaw(id, "future-kind")

private fun properties(
    kind: SyncFileKind,
    dataset: DatasetId,
    formatVersion: Int = 1,
    supersedes: List<String> = emptyList(),
) =
    SyncFileProperties(
        kind = kind,
        datasetId = dataset,
        node = "node",
        formatVersion = formatVersion,
        sha256 = "0".repeat(64),
        contentHash = "content".takeIf { kind == SyncFileKind.Base },
        manifestSha256 = "manifest".takeIf { kind == SyncFileKind.Base },
        supersedes = supersedes,
    )

private val BYTES = byteArrayOf(1, 2, 3)

private val FakeDrive.deletedIds: List<String>
  get() = audit.filterIsInstance<DriveEvent.Deleted>().map { it.id }

private val FakeDrive.listCalls: Int
  get() = calls.count { it == "list" }

class DriveErasureTest {
  private val drive = newDrive()
  private val rig = ErasureRig(drive)

  @Test
  fun `a stranded access check and an unknown kind are deleted and counted apart`() = runTest {
    drive.seedChange("c1")
    drive.seedAccessCheck("k1")
    drive.seedUnknownKind("x1")

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 2, accessChecks = 1), result)
    assertEquals(emptyMap(), drive.files)
  }

  @Test
  fun `the verification fails while a stranded check file keeps coming back`() = runTest {
    drive.seedChange("c1")
    var created = 0
    rig.onGap = { drive.seedAccessCheck("k-late-${created++}") }

    val result = rig.erase()

    assertEquals(
        DriveErasureResult.Incomplete(
            DriveErasureReason.StillListed,
            deleted = 1,
            remaining = 1,
            accessChecks = 3,
        ),
        result,
    )
  }

  @Test
  fun `a check file of the same run found in the gap is deleted like the rest`() = runTest {
    drive.seedChange("c1")
    var created = false
    rig.onGap = {
      if (!created) drive.seedAccessCheck("k-reauth")
      created = true
    }

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 1, accessChecks = 1), result)
    assertFalse(drive.hasFile("k-reauth"))
  }

  @Test
  fun `bases go first then changes then everything else`() = runTest {
    drive.seedChange("c1")
    drive.seedUnknownKind("x1")
    drive.seedBase("b-old", DATASET_A)
    drive.seedUnreadable("u1")
    drive.seedBase("b-new", DATASET_A, supersedes = listOf("b-old"))
    drive.seedAccessCheck("k1")
    drive.seedChange("c2", DATASET_B)
    drive.seedBase("b-other", DATASET_B)

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 7, accessChecks = 1), result)
    assertEquals(
        listOf("b-new", "b-other", "b-old", "c1", "c2", "x1", "u1", "k1"),
        drive.deletedIds,
    )
  }

  @Test
  fun `a staged ID the listing does not show is deleted by ID`() = runTest {
    drive.seedChange("c1")
    drive.view(0).createLag = LISTING_LAG
    drive.seedChange("staged-1")

    val result = rig.erase(extraIds = setOf("staged-1"))

    assertEquals(DriveErasureResult.Erased(deleted = 1), result)
    assertTrue(drive.deletedIds.contains("staged-1"))
    assertEquals(emptyMap(), drive.files)
  }

  @Test
  fun `a staged ID that is also listed is deleted once`() = runTest {
    drive.seedChange("c1")

    rig.erase(extraIds = setOf("c1"))

    assertEquals(1, drive.calls.count { it == "delete:c1" })
  }

  @Test
  fun `a create that lands after the pass is found by the probe after the gap`() = runTest {
    drive.seedChange("c1")
    drive.view(0).createLag = LISTING_LAG
    var landed = false
    rig.onGap = {
      if (!landed) drive.seedChange("late-staged")
      landed = true
    }

    val result = rig.erase(extraIds = setOf("late-staged"))

    assertEquals(DriveErasureResult.Erased(deleted = 2), result)
    assertEquals(emptyMap(), drive.files)
    assertEquals(2, rig.gaps.size)
    assertTrue(
        drive.calls.lastIndexOf("delete:late-staged") >
            drive.calls.indexOf("create:late-staged:change")
    )
  }

  @Test
  fun `a listing that lags behind a file never makes the result erased early`() = runTest {
    drive.view(0).createLag = LISTING_LAG
    var landed = false
    rig.onGap = {
      if (!landed) drive.seedChange("late-staged")
      landed = true
    }
    val deletedAtClean = mutableListOf<Boolean>()
    rig.atCheckpoint = {
      if (it == ErasureStep(CLEAN)) deletedAtClean += "delete:late-staged" in drive.calls
    }

    val result = rig.erase(extraIds = setOf("late-staged"))

    assertEquals(DriveErasureResult.Erased(deleted = 1), result)
    assertEquals(listOf(true), deletedAtClean)
  }

  @Test
  fun `a deleted file the listing still shows once is ignored without another delete`() = runTest {
    drive.seedBase("b1")
    drive.seedChange("c1")
    drive.seedChange("c2")
    drive.view(0).deleteLag = 1

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 3), result)
    assertEquals(3, drive.calls.count { it.startsWith("delete:") })
  }

  @Test
  fun `a file another device creates between the two verification listings is deleted`() = runTest {
    drive.seedChange("c1")
    var created = false
    rig.onGap = {
      if (!created) drive.seedChange("other-device")
      created = true
    }

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 2), result)
    assertEquals(2, rig.gaps.size)
    assertFalse(drive.hasFile("other-device"))
  }

  @Test
  fun `a file that keeps reappearing for three rounds is still listed`() = runTest {
    drive.seedChange("c1")
    var created = 0
    rig.onGap = { drive.seedChange("again-${created++}") }

    val result = rig.erase()

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.StillListed, deleted = 4, remaining = 1),
        result,
    )
    assertFalse(rig.reached.contains(ErasureStep(CLEAN)))
    assertEquals(3, rig.gaps.size)
  }

  @Test
  fun `a failure at the kth delete stops the pass and a second run finishes it`() = runTest {
    val files = (1..5).map { "c$it" }
    files.forEach { drive.seedChange(it) }
    drive.onCall(DriveOp.Delete, nth = 3) {
      repeat(BACKOFF_ATTEMPTS) {
        drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.Transient))
      }
    }

    val first = rig.erase()

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.Unknown, deleted = 2, remaining = 3),
        first,
    )
    assertEquals(setOf("c3", "c4", "c5"), drive.files.keys)
    assertEquals(files.size, drive.calls.count { it.startsWith("create:") })

    val second = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 3), second)
    assertEquals(emptyMap(), drive.files)
  }

  @Test
  fun `each failure keeps its reason and never creates anything`() = runTest {
    val reasons =
        mapOf(
            List(BACKOFF_ATTEMPTS) { DriveFault.Fail(GoogleApiError.RateLimited) } to
                DriveErasureReason.RateLimited,
            List(2) { DriveFault.Fail(GoogleApiError.Unauthorized) } to
                DriveErasureReason.ConsentRequired,
            listOf(DriveFault.Fail(GoogleApiError.PermissionDenied)) to
                DriveErasureReason.PermissionDenied,
            listOf(DriveFault.Fail(GoogleApiError.Network)) to DriveErasureReason.Offline,
        )
    reasons.forEach { (faults, expected) ->
      val local = newDrive()
      val localRig = ErasureRig(local)
      local.seedChange("c1")
      local.seedChange("c2")
      val seeded = local.calls.count { it.startsWith("create:") }
      local.onCall(DriveOp.Delete, nth = 2) {
        faults.forEach { local.failNext(DriveOp.Delete, it) }
      }

      val result = localRig.erase()

      assertEquals(
          DriveErasureResult.Incomplete(expected, deleted = 1, remaining = 1),
          result,
          "$expected",
      )
      assertEquals(seeded, local.calls.count { it.startsWith("create:") }, "$expected")
      assertEquals(DriveErasureResult.Erased(deleted = 1), localRig.erase(), "$expected")
    }
  }

  @Test
  fun `an offline listing stops before any delete`() = runTest {
    drive.seedChange("c1")
    drive.down = true

    val result = rig.erase()

    assertEquals(DriveErasureResult.Incomplete(DriveErasureReason.Offline, 0, 0), result)
    assertTrue(drive.calls.none { it.startsWith("delete:") })
    assertTrue(drive.hasFile("c1"))
  }

  @Test
  fun `a failed verification listing is incomplete and a second run confirms it`() = runTest {
    drive.seedChange("c1")
    drive.onCall(DriveOp.List, nth = 2) {
      drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))
    }

    val result = rig.erase()

    assertEquals(DriveErasureResult.Incomplete(DriveErasureReason.Offline, 1, 0), result)
    assertFalse(rig.reached.contains(ErasureStep(CLEAN)))
    assertEquals(DriveErasureResult.Erased(deleted = 0), rig.erase())
  }

  @Test
  fun `a failed probe of a staged ID is incomplete`() = runTest {
    drive.seedChange("c1")
    drive.onCall(DriveOp.Metadata, nth = 1) {
      drive.failNext(DriveOp.Metadata, DriveFault.Fail(GoogleApiError.Network))
    }

    val result = rig.erase(extraIds = setOf("staged-1"))

    assertEquals(DriveErasureResult.Incomplete(DriveErasureReason.Offline, 1, 0), result)
  }

  @Test
  fun `a clean drive costs the deletes plus three lists`() = runTest {
    repeat(4) { drive.seedChange("c$it") }

    rig.erase()

    assertEquals(4, drive.calls.count { it.startsWith("delete:") })
    assertEquals(3, drive.listCalls)
    assertEquals(0, drive.calls.count { it.startsWith("metadata:") })
  }

  @Test
  fun `the checkpoints follow the first delete and the confirmed clean result`() = runTest {
    drive.seedChange("c1")
    drive.seedChange("c2")
    val atCheckpoint = mutableListOf<Pair<SyncCheckpoint, List<String>>>()
    rig.atCheckpoint = { atCheckpoint += it to drive.deletedIds.toList() }

    rig.erase()

    assertEquals(
        listOf<Pair<SyncCheckpoint, List<String>>>(
            ErasureStep(FIRST_DELETE) to listOf("c1"),
            ErasureStep(CLEAN) to listOf("c1", "c2"),
        ),
        atCheckpoint,
    )
    assertEquals(listOf(0.5f, 1f, 1f), rig.progress)
  }

  @Test
  fun `an incomplete erasure never reaches the clean checkpoint`() = runTest {
    drive.seedChange("c1")
    drive.down = true

    rig.erase()

    assertEquals(emptyList(), rig.reached)
  }

  @Test
  fun `an empty drive is erased without a delete`() = runTest {
    assertEquals(DriveErasureResult.Erased(deleted = 0), rig.erase())
    assertEquals(listOf<SyncCheckpoint>(ErasureStep(CLEAN)), rig.reached)
  }

  @Test
  fun `an incomplete erasure raises one event with counts and no identifiers`() = runTest {
    val staged = "driveFileId1AbC"
    drive.seedChange(staged)
    drive.seedChange("driveFileId2XyZ")
    drive.onCall(DriveOp.Delete, nth = 2) {
      drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    }

    rig.erase(extraIds = setOf(staged))

    val event = rig.telemetry.events.single()
    assertEquals(SyncEventKey.ERASE_INCOMPLETE, event.key)
    assertEquals(SyncReasonCode.PERMISSION_DENIED, event.reason)
    assertEquals(SyncStep.ERASE_DELETE, event.step)
    assertEquals(
        mapOf(SyncCountKey.FILES to 2, SyncCountKey.DELETED to 1, SyncCountKey.PENDING to 1),
        event.counts,
    )
    val text = rig.telemetry.text()
    listOf(staged, "driveFileId2XyZ", "a@example.com", "subject-A", "secret-token").forEach {
      assertFalse(it in text, "$it leaked into $text")
    }
    assertEquals(
        listOf<SyncBreadcrumb>(
            SyncBreadcrumb.Erase(SyncStep.ERASE_LIST),
            SyncBreadcrumb.Erase(SyncStep.ERASE_DELETE),
        ),
        rig.telemetry.crumbs,
    )
  }

  @Test
  fun `still listed reports its own reason in the verify step`() = runTest {
    drive.seedChange("c1")
    var created = 0
    rig.onGap = { drive.seedChange("again-${created++}") }

    rig.erase()

    val event = rig.telemetry.events.single()
    assertEquals(SyncReasonCode.STILL_LISTED, event.reason)
    assertEquals(SyncStep.ERASE_VERIFY, event.step)
    assertEquals("sync:erase:erase_verify", SyncBreadcrumb.Erase(SyncStep.ERASE_VERIFY).message())
  }

  @Test
  fun `an erased drive raises no event`() = runTest {
    drive.seedChange("c1")

    rig.erase()

    assertEquals(emptyList(), rig.telemetry.events)
  }

  private companion object {
    const val LISTING_LAG = 50
    const val FIRST_DELETE = 3
    const val CLEAN = 4
  }
}
