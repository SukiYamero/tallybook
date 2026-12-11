package com.kurobello.tallybook.core.data.sync.simulation

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDocument
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.di.ScopeQualifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import org.koin.core.qualifier.named

/** Where a planned kill falls inside an erasure. */
internal sealed interface ErasureKill {
  fun arm(device: SimDevice)

  /** The process dies as the erasure reaches the checkpoint of [ErasureSteps] numbered [step]. */
  data class AtStep(val step: Int) : ErasureKill {
    override fun arm(device: SimDevice) = device.arm(KillPlan(ErasureSteps.checkpoint(step), 1))

    override fun toString() = "ErasureStep($step)"
  }

  /** The process dies right before the [nth] [op] the erasure sends to Drive takes effect. */
  data class BeforeDriveCall(val op: DriveOp, val nth: Int) : ErasureKill {
    override fun arm(device: SimDevice) = device.killBeforeDriveCall(op, nth)

    override fun toString() = "$op #$nth"
  }

  companion object {
    /** The process dies right before the [nth] delete the erasure sends to Drive takes effect. */
    fun beforeDelete(nth: Int): ErasureKill = BeforeDriveCall(DriveOp.Delete, nth)
  }
}

/**
 * Persists the local marker and the plan an erase of [account] leaves behind when it dies right
 * after it: the plan names the record's datasets, and its marker is not on Drive yet.
 */
internal suspend fun SimDevice.markPending(
    account: GoogleAccount,
    markerId: String = PLAN_MARKER_ID,
): ErasePlan {
  val record = checkNotNull(retainedRecord(account))
  val plan = ErasePlan(setOfNotNull(record.dataset.id, record.convergedFrom), markerId)
  assertIs<DataOutcome.Success<*>>(
      koin.get<RetainedDatasetRepository>().markGoogleErasePending(account.subject, plan)
  )
  return plan
}

internal const val PLAN_MARKER_ID = "marker-pending"

/** Signs in and waits for the account's own dataset to open. */
internal suspend fun SimDevice.signIn(account: GoogleAccount) {
  linkAccount(account)
  settleUntil("the dataset of ${account.email} opens") { isGoogleOpen }
}

/** The dataset of the files [SimPhone.seedDriveFile] leaves unless told otherwise. */
internal val LEFTOVER_ID: DatasetId = checkNotNull(DatasetId.parse(LEFTOVER_DATASET))

/**
 * Leaves the account's record naming its own dataset and, as a finished convergence does, a former
 * dataset ([formerId], a copy of it) whose file is still to be deleted. Returns the dataset and the
 * former one. The record keeps the dataset Drive's files belong to, so the account can still back
 * up afterwards.
 */
internal suspend fun SimPhone.datasetsAfterConvergence(
    account: GoogleAccount,
    formerId: String,
): List<Dataset.Google> {
  val record = checkNotNull(device.retainedRecord(account))
  val own = record.dataset
  val former = Dataset.Google(datasetId(formerId), account.subject)
  files.databaseFile(own).copyTo(files.databaseFile(former))
  val retained = device.koin.get<RetainedDatasetRepository>()
  listOf(
          retained.convergeTo(own, former),
          retained.clearConvergedFrom(account.subject),
          retained.convergeTo(former, own),
      )
      .forEach { assertIs<DataOutcome.Success<*>>(it) }
  assertEquals(former.id, device.retainedRecord(account)?.convergedFrom)
  return listOf(own, former)
}

/** The guest's gastos on disk, read through a private driver; the guest must not be open. */
internal fun SimDevice.guestMovimientosOnDisk(): Set<String> {
  val factory = FileDatabaseDriverFactory(dataDirectory)
  if (!factory.exists(Dataset.Guest)) return emptySet()
  val driver = factory.createDriver(Dataset.Guest)
  try {
    return TallybookDatabase(driver)
        .selectAllAggregates()
        .map { it.root }
        .filterIsInstance<MovimientoRow>()
        .filter { it.deletedAt == null }
        .mapTo(mutableSetOf()) { it.id }
  } finally {
    driver.close()
  }
}

/** The gastos of the open guest session. */
internal fun SimDevice.openGuestMovimientos(): Set<String> {
  assertEquals(Dataset.Guest, session.dataset)
  return liveMovimientos().keys
}

/** The selection the dataset machinery last settled on. */
internal fun SimDevice.selection(): StartupSelection? =
    (koin.get<DatasetTransitions>().state.value as? TransitionState.Idle)?.selection

/** The account's erasure is unfinished: its dataset stays closed and the guest is what opens. */
internal fun SimDevice.assertErasePending(record: RetainedRecord) {
  assertEquals(
      TransitionState.Idle(StartupSelection.ErasePending(record.dataset)),
      koin.get<DatasetTransitions>().state.value,
  )
  assertFalse(isGoogleOpen, "a Google session is open while the erasure is pending")
  assertEquals(Dataset.Guest, session.dataset)
}

/**
 * The welcome screen over a clean guest (or, with [guestHasData], over the guest the person kept):
 * the link is cleared, nothing is owed, the selection offers nothing and the app asks again how it
 * is used.
 */
internal suspend fun SimDevice.assertWelcome(guestHasData: Boolean = false) {
  assertEquals(
      DataOutcome.Success(AccountLink.Undecided),
      koin.get<AccountLinkRepository>().link.first(),
  )
  assertEquals(
      DataOutcome.Success(null),
      koin.get<RetainedDatasetRepository>().signOutPending.first(),
  )
  assertEquals(
      TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
      koin.get<DatasetTransitions>().state.value,
  )
  assertFalse(isGoogleOpen)
  assertEquals(Dataset.Guest, session.dataset)
  assertEquals(DataOutcome.Success(guestHasData), koin.get<GuestUserDataSource>().hasUserData())
  val startup =
      AppStartupViewModel(
          koin.get<ActiveDatasetController>(),
          koin.get<AccountLinkRepository>(),
          koin.get<CoroutineScope>(named(ScopeQualifier.APPLICATION)),
      )
  settle()
  assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
}

/**
 * The erasure oracle of a Drive folder: every file left is an erase marker, every marker is
 * readable, and together they name every id of [expectedIds]. No base, change, access-check or
 * unknown file remains, and a folder with no marker at all is as wrong as one with a stray.
 */
internal fun FakeDrive.Account.assertDriveHoldsOnlyMarkers(
    expectedIds: Set<DatasetId>,
    allowedFiles: Set<String> = emptySet(),
) {
  val others = files(excludingMarkers = true).keys - allowedFiles
  assertTrue(others.isEmpty(), "files other than erase markers are left on Drive: $others")
  val markers = markers()
  assertTrue(markers.isNotEmpty(), "Drive holds no erase marker")
  val readable = markers.filterIsInstance<SyncFile.EraseMarker>()
  assertEquals(markers.size, readable.size, "an erase marker is unreadable: $markers")
  val named = readable.flatMapTo(HashSet()) { it.datasetIds }
  assertTrue(named.containsAll(expectedIds), "the markers name $named, not all of $expectedIds")
}

/** The datasets an erasure of [record] covers when nothing else is on Drive. */
internal fun plannedIds(record: RetainedRecord): Set<DatasetId> =
    setOfNotNull(record.dataset.id, record.convergedFrom)

/**
 * The marker discipline of an erasure that ran against [this] folder from audit entry [from] on:
 * the account's one marker was created and read back before the first delete of a data file, no
 * delete ever targeted a marker, and the marker's ids and device are the plan's.
 */
internal fun FakeDrive.Account.assertMarkerFirst(
    from: Int,
    plan: ErasePlan,
    deviceName: String = SIM_DEVICE_NAME,
) {
  val markerIds = markerIds()
  assertEquals(listOf(plan.markerFileId), markerIds, "the folder holds other markers")
  val deletedIds = audit.filterIsInstance<DriveEvent.Deleted>().map { it.id }
  assertTrue(markerIds.none { it in deletedIds }, "a delete targeted the marker")
  val since = audit.drop(from)
  val checks =
      audit
          .filterIsInstance<DriveEvent.Created>()
          .filter { it.tallybookKind == ACCESS_CHECK_KIND }
          .mapTo(HashSet()) { it.id }
  val history = calls.joinToString("\n")
  val created = calls.indexOf("create:${plan.markerFileId}:raw")
  assertTrue(created >= 0, "the marker was never created:\n$history")
  val readBack = calls.drop(created + 1).indexOf("metadata:${plan.markerFileId}")
  assertTrue(readBack >= 0, "the marker was never read back:\n$history")
  val firstDelete = calls.indexOfFirst {
    it.startsWith("delete:") && it.removePrefix("delete:") !in checks
  }
  assertTrue(
      firstDelete == -1 || firstDelete > created + 1 + readBack,
      "a delete was sent before the marker was created and read back:\n$history",
  )
  val marker = markers().single() as SyncFile.EraseMarker
  assertEquals(plan.frozenIds, marker.datasetIds, "the marker names other ids than the plan")
  assertEquals(deviceName, marker.device, "the marker carries another device name")
  assertTrue(
      since.none { it is DriveEvent.Created && it.isMarker && it.id != plan.markerFileId },
      "a second marker was written",
  )
}

/**
 * What a finished erasure of [account] leaves: its Drive holds only erase markers (naming at least
 * [expectedIds]), nothing of it remains on the phone (recorded dataset, former dataset, protected
 * copies, record and marker), and the phone is on the welcome screen.
 */
internal suspend fun SimPhone.assertErased(
    account: GoogleAccount,
    record: RetainedRecord,
    expectedIds: Set<DatasetId> = plannedIds(record),
    guestHasData: Boolean = false,
) {
  assertAccountGone(account, record, expectedIds)
  device.assertWelcome(guestHasData)
}

/**
 * What an erasure that finished silently, while the person kept using the guest, leaves: the same
 * as [assertErased] except the landing. The link is the guest link, nothing is owed, the open guest
 * session is the one that was open ([guestEpoch]) with its rows, and the account's notice waits for
 * its next sign-in.
 */
internal suspend fun SimPhone.assertErasedSilently(
    account: GoogleAccount,
    record: RetainedRecord,
    guestEpoch: Long,
    guestRows: Set<String>,
    expectedIds: Set<DatasetId> = plannedIds(record),
) {
  assertAccountGone(account, record, expectedIds)
  val d = device
  assertEquals(AccountLink.Guest, d.linkNow())
  assertNull(d.signOutOwed())
  assertEquals(StartupSelection.OpenGuest(offerAssociation = false), d.selection())
  assertFalse(d.isGoogleOpen)
  assertEquals(Dataset.Guest, d.session.dataset)
  assertEquals(guestEpoch, d.session.epoch, "the open guest session was closed or reopened")
  assertEquals(guestRows, d.openGuestMovimientos(), "a guest row was lost or changed")
  assertEquals(setOf(account.subject), d.erasedNotices(), "the notice of the erase is missing")
}

/** Drive, the phone's files and the record hold nothing of [account]. */
internal suspend fun SimPhone.assertAccountGone(
    account: GoogleAccount,
    record: RetainedRecord,
    expectedIds: Set<DatasetId>,
    allowedFiles: Set<String> = emptySet(),
) {
  drive.account(account.subject).assertDriveHoldsOnlyMarkers(expectedIds, allowedFiles)
  assertFalse(files.exists(record.dataset), "the dataset file is left")
  record.convergedFrom?.let {
    assertFalse(files.exists(Dataset.Google(it, account.subject)), "the former dataset is left")
  }
  assertTrue(files.copiesOf(account.subject).isEmpty(), "a protected copy is left")
  assertNull(records().recordOf(account.subject))
}

/** The subjects whose silently completed erase left a notice for their next sign-in. */
internal suspend fun SimDevice.erasedNotices(): Set<String> =
    koin
        .get<DataStore<Preferences>>(named(PreferencesFile.DEVICE))
        .data
        .first()[RetainedDocument.ERASE_COMPLETED_NOTICES_KEY]
        .orEmpty()

/** The gate of [subject] is open: nothing about an erasure still stops its sessions. */
internal fun SimDevice.assertGateReleased(subject: String) {
  assertFalse(koin.get<ErasureGate>().isHeld(subject), "the gate is still held")
}

internal fun assertIsErasePending(outcome: DataOutcome<*>) {
  val failure = assertIs<DataOutcome.Failure>(outcome)
  assertIs<DataError.ErasePendingException>(failure.error)
}

/** The subject whose erasure still owes a sign-out. */
internal suspend fun SimDevice.signOutOwed(): String? =
    (koin.get<RetainedDatasetRepository>().signOutPending.first() as DataOutcome.Success).data

/** The stored link. */
internal suspend fun SimDevice.linkNow(): AccountLink =
    (koin.get<AccountLinkRepository>().link.first() as DataOutcome.Success).data

/** Everything a restart could change about who is signed in and what is on the phone. */
internal suspend fun SimDevice.stateSummary(): String {
  val records = (koin.get<RetainedDatasetRepository>().state.first() as DataOutcome.Success).data
  val databases =
      dataDirectory.listFiles().orEmpty().map { it.name }.filter { it.endsWith(".db") }.sorted()
  val copies = dataDirectory.resolve("protected-copies").list().orEmpty().sorted()
  return listOf(
          "link=${linkNow()}",
          "owed=${signOutOwed()}",
          "records=$records",
          "selection=${selection()}",
          "databases=$databases",
          "copies=$copies",
      )
      .joinToString("\n")
}

/**
 * Fails naming the files that differ, instead of dumping their bytes: [before] and [after] map a
 * file name to its content.
 */
internal fun assertSameFiles(
    before: Map<String, List<Byte>>,
    after: Map<String, List<Byte>>,
    what: String,
) {
  val changed = (before.keys + after.keys).filter { before[it] != after[it] }.sorted()
  assertTrue(
      changed.isEmpty(),
      "$what: " +
          changed.joinToString { name ->
            val state =
                when {
                  name !in after -> "gone"
                  name !in before -> "new"
                  else -> "changed"
                }
            "$name ($state)"
          },
  )
}
