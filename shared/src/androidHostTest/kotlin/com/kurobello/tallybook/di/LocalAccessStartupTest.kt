package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.LocalAccessRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.SessionForegroundRelay
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * The whole app over real files and DataStores, with a Google client and a Drive remote that fail
 * on any call: startup decides from persisted state alone.
 */
class LocalAccessStartupTest {
  private val subject = "subject-A"
  private val dataset = Dataset.Google(DatasetId.parse("dataset-local-a")!!, subject)

  @Test
  fun `a signed-out cold start makes no Google or Drive call whatever the setting and records`() {
    listOf(false, true).forEach { enabled ->
      listOf(false, true).forEach { hasRecord ->
        withDirectory { directory ->
          prepare(directory) { koin ->
            if (hasRecord) createDataset(koin)
            koin.get<AccountLinkRepository>().continueAsGuest()
            koin.get<LocalAccessRepository>().set(enabled)
          }

          boot(directory) { koin, calls ->
            val expected = if (enabled && hasRecord) dataset else Dataset.Guest
            val access =
                if (expected == Dataset.Guest) DatasetAccess.Linked else DatasetAccess.SignedOut
            awaitOpen(koin, expected, access)

            exerciseForeground(koin)

            assertEquals(emptyList(), calls.snapshot(), "enabled=$enabled record=$hasRecord")
          }
        }
      }
    }
  }

  @Test
  fun `a stage-2 device state keeps the guest and the setting then reopens that account`() =
      withDirectory { directory ->
        prepare(directory) { koin ->
          createDataset(koin, retain = false)
          koin.get<AccountLinkRepository>().continueAsGuest()
          koin.get<DataStore<Preferences>>(named(PreferencesFile.DEVICE)).edit {
            it[stringPreferencesKey("retained_dataset_id")] = dataset.id.value
            it[stringPreferencesKey("retained_dataset_subject")] = subject
            it[booleanPreferencesKey("retained_dataset_guest_pending_erase")] = false
          }
        }

        boot(directory) { koin, calls ->
          awaitOpen(koin, Dataset.Guest, DatasetAccess.Linked)

          runBlocking { koin.get<LocalAccessRepository>().set(true) }

          awaitOpen(koin, dataset, DatasetAccess.SignedOut)
          assertEquals(emptyList(), calls.snapshot())
        }
      }

  @Test
  fun `a linked coordinator that outlives a sign-out stored while stopped makes no client call`() =
      withDirectory { directory ->
        prepare(directory) { koin ->
          createDataset(koin)
          koin.get<AccountLinkRepository>().continueAsGuest()
        }

        boot(directory, start = false) { koin, calls ->
          val controller = koin.get<ActiveDatasetController>()
          val session =
              (runBlocking { controller.open(dataset, DatasetAccess.Linked) }
                      as DataOutcome.Success)
                  .data
          val coordinator = session.scope.get<SyncCoordinator>()
          runBlocking {
            session.scope.get<SyncStateStore>().create(subject, AssociationState.Ready)
          }
          koin.get<SessionForegroundRelay>().start()

          exerciseForeground(koin)
          runBlocking {
            withTimeout(WAIT_MS) {
              coordinator.status.first { it != SyncStatus.Pending && it != SyncStatus.BackingUp }
            }
          }

          assertEquals(emptyList(), calls.snapshot())
        }
      }

  private fun createDataset(koin: Koin, retain: Boolean = true) {
    val controller = koin.get<ActiveDatasetController>()
    runBlocking {
      controller.open(dataset, DatasetAccess.SignedOut)
      controller.close()
      if (retain) koin.get<RetainedDatasetRepository>().retain(dataset, guestPendingErase = false)
    }
  }

  private fun exerciseForeground(koin: Koin) {
    val foreground = koin.get<AppForeground>()
    foreground.set(true)
    runBlocking { delay(SETTLE_MS) }
    StartupNetwork.available.value = false
    StartupNetwork.available.value = true
    foreground.set(false)
    runBlocking { delay(SETTLE_MS) }
    foreground.set(true)
    runBlocking { delay(SETTLE_MS) }
  }

  private fun awaitOpen(koin: Koin, expected: Dataset, access: DatasetAccess) {
    runBlocking {
      withTimeout(WAIT_MS) {
        koin.get<ActiveDatasetController>().active.first {
          val session = (it as? ActiveDataset.Open)?.session
          session?.dataset == expected && session.access == access
        }
      }
    }
  }

  private fun prepare(directory: Path, block: suspend (Koin) -> Unit) {
    val application = application(directory, StartupCallLog())
    try {
      runBlocking { block(application.koin) }
      runBlocking { application.koin.get<ActiveDatasetController>().close() }
    } finally {
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
    }
  }

  private fun boot(
      directory: Path,
      start: Boolean = true,
      block: (Koin, StartupCallLog) -> Unit,
  ) {
    val calls = StartupCallLog()
    val application = application(directory, calls)
    try {
      if (start) {
        application.koin.get<AppForeground>().set(true)
        application.koin.get<SessionForegroundRelay>().start()
        application.koin.get<DatasetTransitions>().start()
      }
      block(application.koin, calls)
    } finally {
      runBlocking { application.koin.get<ActiveDatasetController>().close() }
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
    }
  }

  private fun application(directory: Path, calls: StartupCallLog): KoinApplication =
      datasetApplication(
          directory,
          overrides =
              listOf(
                  module {
                    single<GoogleAccessClient> { StartupFailingClient(calls) }
                    single<SyncRemote> { StartupFailingRemote(calls) }
                    single<NetworkMonitor> {
                      object : NetworkMonitor {
                        override val available = StartupNetwork.available
                      }
                    }
                  }
              ),
      )

  private fun withDirectory(block: (Path) -> Unit) {
    val directory = createTempDirectory("tallybook-local-access-")
    try {
      block(directory)
    } finally {
      directory.toFile().deleteRecursively()
    }
  }

  private companion object {
    const val SETTLE_MS = 300L
    const val WAIT_MS = 10_000L
  }
}

private class StartupCallLog {
  private val entries = mutableListOf<String>()

  fun record(call: String): Nothing {
    synchronized(entries) { entries += call }
    throw AssertionError("Unexpected $call")
  }

  fun snapshot(): List<String> = synchronized(entries) { entries.toList() }
}

private class StartupFailingClient(private val log: StartupCallLog) : GoogleAccessClient {
  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = log.record("signIn")

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> = log.record("authorizeDrive")

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      log.record("driveToken")

  override suspend fun invalidate(grant: DriveAccessGrant) = log.record("invalidate")

  override suspend fun signOut(): GoogleAccessResult<Unit> = log.record("signOut")
}

private class StartupFailingRemote(private val log: StartupCallLog) : SyncRemote {
  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> = log.record("list")

  override suspend fun generateIds(
      grant: DriveAccessGrant,
      count: Int,
  ): GoogleApiResult<List<String>> = log.record("generateIds")

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> = log.record("create")

  override suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> =
      log.record("metadata")

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> = log.record("download")

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> =
      log.record("delete")
}

private object StartupNetwork {
  val available = MutableStateFlow(true)
}
