package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.sync.DATASET_A
import com.kurobello.tallybook.core.data.sync.DATASET_B
import com.kurobello.tallybook.core.data.sync.DATASET_NEW
import com.kurobello.tallybook.core.data.sync.DATASET_OLD
import com.kurobello.tallybook.core.data.sync.ErasureRig
import com.kurobello.tallybook.core.data.sync.deletedIds
import com.kurobello.tallybook.core.data.sync.newErasureDrive
import com.kurobello.tallybook.core.data.sync.seedAccessCheck
import com.kurobello.tallybook.core.data.sync.seedBase
import com.kurobello.tallybook.core.data.sync.seedChange
import com.kurobello.tallybook.core.data.sync.seedFutureMarker
import com.kurobello.tallybook.core.data.sync.seedMarker
import com.kurobello.tallybook.core.data.sync.seedUnknownKind
import com.kurobello.tallybook.core.data.sync.seedUnreadable
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

private const val SEEDED_FILES = 9

class AccountDriveToolsTest {
  private val drive = newErasureDrive()
  private val rig = ErasureRig(drive)
  private val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
  private val tools = LinkedAccountDriveTools(links) { rig.ownerDrive }

  private suspend fun seedEverything() {
    drive.seedBase("a-base", DATASET_A)
    drive.seedChange("a-change", DATASET_A)
    drive.seedBase("b-base", DATASET_B)
    drive.seedChange("b-change", DATASET_B)
    drive.seedMarker("marker", setOf(DATASET_OLD))
    drive.seedFutureMarker("future-marker", DATASET_NEW)
    drive.seedUnreadable("unreadable")
    drive.seedUnknownKind("unknown")
    drive.seedAccessCheck("access-check")
  }

  @Test
  fun `every file of every dataset, marker and stray is deleted and nothing is left`() = runTest {
    seedEverything()
    assertEquals(SEEDED_FILES, drive.files.size)

    val result = tools.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Deleted(SEEDED_FILES), remaining = 0), result)
    assertEquals(emptySet(), drive.files.keys)
  }

  @Test
  fun `an empty folder wipes to zero`() = runTest {
    assertEquals(AllFilesWipe(DriveWipe.Deleted(0), remaining = 0), tools.wipeEveryFile())
  }

  @Test
  fun `a failure midway stops there and reports what was deleted and what is left`() = runTest {
    seedEverything()
    drive.onCall(DriveOp.Delete, nth = 3) {
      drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    }

    val result = tools.wipeEveryFile()

    assertEquals(
        AllFilesWipe(DriveWipe.Failed("failed", deleted = 2), remaining = SEEDED_FILES - 2),
        result,
    )
    assertEquals(2, drive.deletedIds.size)
    assertEquals(SEEDED_FILES - 2, drive.files.size)
  }

  @Test
  fun `a listing that cannot be read deletes nothing and counts nothing`() = runTest {
    seedEverything()
    drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))

    val result = tools.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Failed("offline", deleted = 0), remaining = null), result)
    assertEquals(SEEDED_FILES, drive.files.size)
  }

  @Test
  fun `a second listing that cannot be read still reports the deletion`() = runTest {
    seedEverything()
    drive.onCall(DriveOp.List, nth = 2) {
      drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))
    }

    val result = tools.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Deleted(SEEDED_FILES), remaining = null), result)
    assertEquals(emptySet(), drive.files.keys)
  }

  @Test
  fun `a file that reappears after the deletes is counted as left`() = runTest {
    seedEverything()
    drive.onCall(DriveOp.List, nth = 2) { drive.seedChange("late", DATASET_A) }

    val result = tools.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Deleted(SEEDED_FILES), remaining = 1), result)
  }

  @Test
  fun `a folder of another account than the link's is never touched`() = runTest {
    seedEverything()
    val otherAccountRig = ErasureRig(drive, userInfoSubject = "someone-else")

    val result = LinkedAccountDriveTools(links) { otherAccountRig.ownerDrive }.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Failed("failed", deleted = 0), remaining = null), result)
    assertEquals(SEEDED_FILES, drive.files.size)
  }

  @Test
  fun `a guest link reaches no Drive and leaves the link as it was`() = runTest {
    seedEverything()
    links.state.value = DataOutcome.Success(AccountLink.Guest)

    val result = tools.wipeEveryFile()

    assertEquals(AllFilesWipe(DriveWipe.Failed(NO_GOOGLE_LINK, 0), remaining = null), result)
    assertEquals(SEEDED_FILES, drive.files.size)
    assertEquals(emptyList(), drive.calls.filterNot { it.startsWith("create:") })
    assertEquals(DataOutcome.Success(AccountLink.Guest), links.state.value)
  }

  @Test
  fun `the wipe changes nothing on the phone`() = runTest {
    seedEverything()
    val before = links.state.value

    tools.wipeEveryFile()

    assertEquals(before, links.state.value)
    assertEquals(0, links.signOutCalls)
    assertEquals(0, links.guestCalls)
    assertEquals(0, links.clearCredentialsCalls)
    assertEquals(0, links.connectedAccounts.size)
  }

  @Test
  fun `the link flag follows the stored link`() = runTest {
    val seen = mutableListOf<Boolean>()
    val job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
          tools.googleLinked.toList(seen)
        }

    links.state.value = DataOutcome.Success(AccountLink.Guest)
    links.state.value = DataOutcome.Success(AccountLink.Undecided)
    links.state.value = DataOutcome.Success(AccountLink.Google(TEST_GOOGLE_ACCOUNT))

    assertEquals(listOf(true, false, true), seen)
    job.cancel()
  }
}
