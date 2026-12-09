package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.dataFileIds
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.MovimientoRow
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

  /** The process dies right before the [nth] delete the erasure sends to Drive takes effect. */
  data class BeforeDriveDelete(val nth: Int) : ErasureKill {
    override fun arm(device: SimDevice) = device.killBeforeDriveCall(DriveOp.Delete, nth)

    override fun toString() = "delete #$nth"
  }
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
 * The welcome screen over a clean guest: the link is cleared, nothing is owed, the selection offers
 * nothing and the app asks again how it is used.
 */
internal suspend fun SimDevice.assertWelcome() {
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
  assertEquals(DataOutcome.Success(false), koin.get<GuestUserDataSource>().hasUserData())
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
 * What a finished erasure of [account] leaves: its Drive holds no Tallybook file at all, nothing of
 * it remains on the phone (recorded dataset, former dataset, protected copies, record and marker),
 * and the phone is on the welcome screen.
 */
internal suspend fun SimPhone.assertErased(account: GoogleAccount, record: RetainedRecord) {
  val folder = drive.account(account.subject)
  assertTrue(
      folder.dataFileIds.isEmpty(),
      "Tallybook files are left on Drive: ${folder.dataFileIds}",
  )
  assertFalse(files.exists(record.dataset), "the dataset file is left")
  record.convergedFrom?.let {
    assertFalse(files.exists(Dataset.Google(it, account.subject)), "the former dataset is left")
  }
  assertTrue(files.copiesOf(account.subject).isEmpty(), "a protected copy is left")
  assertNull(records().recordOf(account.subject))
  device.assertWelcome()
}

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
