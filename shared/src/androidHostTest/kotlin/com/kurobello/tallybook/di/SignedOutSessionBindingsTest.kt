package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.GoogleDataErasure
import com.kurobello.tallybook.core.data.dataset.SessionForegroundRelay
import com.kurobello.tallybook.core.data.dataset.SessionLifecycleListener
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncCycle
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.choice.AndroidProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreviewResult
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.WholeCopyChoice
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
import com.kurobello.tallybook.feature.sync.viewmodel.SessionBackupsMissingGateway
import com.kurobello.tallybook.feature.sync.viewmodel.SessionWholeCopyChoiceGateway
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.module

class SignedOutSessionBindingsTest {

  @Test
  fun `a signed-out Google session builds nothing that syncs`() =
      withApplication(overrides = listOf(failIfBuilt)) { application, _ ->
        val session = application.open(google(), DatasetAccess.SignedOut)

        assertEquals(DatasetAccess.SignedOut, session.access)
        assertEquals(DatasetAccess.SignedOut, session.scope.get<DatasetAccess>())
        assertFalse(session.syncsToDrive)
        assertTrue(session.scope.getAll<SessionLifecycleListener>().none { it is SyncCoordinator })
        assertNull(session.scope.backupSourceOrNull())
      }

  @Test
  fun `the gateways report no backup status and refuse the choice for a signed-out session`() =
      withApplication(overrides = listOf(failIfBuilt)) { application, _ ->
        val koin = application.koin
        val datasets = koin.get<ActiveDatasetController>()
        val transitions = koin.get<DatasetTransitions>()
        val choice = SessionWholeCopyChoiceGateway(datasets, transitions)
        val missing = SessionBackupsMissingGateway(datasets, transitions, koin.get())
        application.open(google(), DatasetAccess.SignedOut)

        assertNull(runBlocking { choice.status.first() })
        assertNull(runBlocking { missing.status.first() })
        assertEquals(
            ChoicePreviewResult.Failed(retryable = false),
            runBlocking { choice.preview() },
        )
        assertEquals(ChoiceResult.Failed(retryable = false), runBlocking { choice.keepThisPhone() })
        assertEquals(ChoiceResult.Failed(retryable = false), runBlocking { choice.useDriveCopy() })
        runBlocking { missing.backUpAgain() }
      }

  @Test
  fun `a linked Google session still builds its coordinator and a source for Profile`() =
      withApplication { application, _ ->
        val session = application.open(google(), DatasetAccess.Linked)

        assertTrue(session.syncsToDrive)
        assertEquals(
            1,
            session.scope.getAll<SessionLifecycleListener>().count { it is SyncCoordinator },
        )
        assertNotNull(session.scope.backupSourceOrNull())
        assertNotNull(
            runBlocking {
              SessionBackupsMissingGateway(
                      application.koin.get(),
                      application.koin.get<DatasetTransitions>(),
                      application.koin.get<GoogleDataErasure>(),
                  )
                  .status
                  .first()
            }
        )
      }

  @Test
  fun `a signed-out session edits locally and never touches Google or Drive`() =
      withApplication(overrides = listOf(failIfBuilt)) { application, calls ->
        val session = application.open(google(), DatasetAccess.SignedOut)
        val koin = application.koin
        val state = session.scope.get<SyncStateStore>()
        // A dataset that already synced once, so a coordinator would have a cycle to run.
        runBlocking { state.create("subject-1", AssociationState.Ready) }
        val outboxBefore = runBlocking { state.readTransaction { outboxSize() } }
        val foreground = koin.get<AppForeground>()
        koin.get<SessionForegroundRelay>().start()

        foreground.set(true)
        runBlocking { delay(SETTLE_MS) }
        assertTrue(
            runBlocking { session.scope.get<EtiquetaRepository>().create("tag") }
                is DataOutcome.Success,
            "A signed-out session is fully editable",
        )
        runBlocking { delay(SETTLE_MS) }
        TestNetwork.available.value = false
        TestNetwork.available.value = true
        foreground.set(false)
        runBlocking { delay(SETTLE_MS) }

        assertEquals(emptyList(), calls.snapshot())
        assertEquals(
            outboxBefore + 1,
            runBlocking { state.readTransaction { outboxSize() } },
            "The edit waits in the outbox for the account to sign in again",
        )
      }

  @Test
  fun `a linked session reacts to the same events, so the silence above is the access`() =
      withApplication { application, _ ->
        val session = application.open(google(), DatasetAccess.Linked)
        val coordinator = session.scope.get<SyncCoordinator>()
        runBlocking {
          session.scope.get<SyncStateStore>().create("subject-1", AssociationState.Ready)
        }
        application.koin.get<SessionForegroundRelay>().start()

        application.koin.get<AppForeground>().set(true)

        runBlocking {
          withTimeout(WAIT_MS) {
            coordinator.status.first { it != SyncStatus.Pending && it != SyncStatus.BackingUp }
          }
        }
      }

  private companion object {
    const val SETTLE_MS = 300L
    const val WAIT_MS = 10_000L

    fun google() = Dataset.Google(DatasetId.random(), "subject-1")

    // Any resolution of these in a signed-out scope is a bug: resolving builds, and a coordinator
    // that exists can run cycles, show a status and hold listeners.
    val failIfBuilt: Module = module {
      single<VerifiedDriveTokens> { error("VerifiedDriveTokens must not be built") }
      scope(datasetScopeQualifier) {
        scoped<SyncCoordinator> { error("SyncCoordinator must not be built") }
        scoped<CycleControl> { error("CycleControl must not be built") }
        scoped<SyncCycle> { error("SyncCycle must not be built") }
        scoped<CycleContext> { error("CycleContext must not be built") }
        scoped<OwnerDrive> { error("OwnerDrive must not be built") }
        scoped<ListingInspector> { error("ListingInspector must not be built") }
        scoped<WholeCopyChoice> { error("WholeCopyChoice must not be built") }
      }
    }
  }
}

/** Records every use; both fakes fail the call too, so a leak cannot pass as a Drive failure. */
private class CallLog {
  private val entries = mutableListOf<String>()

  fun record(call: String): Nothing {
    synchronized(entries) { entries += call }
    throw AssertionError("Unexpected $call")
  }

  fun snapshot(): List<String> = synchronized(entries) { entries.toList() }
}

private class RecordingGoogleAccessClient(private val log: CallLog) : GoogleAccessClient {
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

private class RecordingSyncRemote(private val log: CallLog) : SyncRemote {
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

private fun KoinApplication.open(dataset: Dataset, access: DatasetAccess): DatasetSession =
    when (val outcome = runBlocking { koin.get<ActiveDatasetController>().open(dataset, access) }) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

private fun withApplication(
    overrides: List<Module> = emptyList(),
    block: (KoinApplication, CallLog) -> Unit,
) {
  val directory = createTempDirectory("tallybook-signed-out-")
  val calls = CallLog()
  val application =
      datasetApplication(
          directory,
          overrides =
              listOf(
                  module {
                    single<GoogleAccessClient> { RecordingGoogleAccessClient(calls) }
                    single<SyncRemote> { RecordingSyncRemote(calls) }
                    single<ProtectedCopyStore> {
                      AndroidProtectedCopyStore(
                          directory.resolve(ProtectedCopyName.DIRECTORY).toFile(),
                          Dispatchers.Unconfined,
                      )
                    }
                    single<LocalArtifacts> { FakeLocalArtifacts() }
                    single<NetworkMonitor> {
                      object : NetworkMonitor {
                        override val available = TestNetwork.available
                      }
                    }
                  }
              ) + overrides,
      )
  try {
    block(application, calls)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}

private object TestNetwork {
  val available = MutableStateFlow(true)
}
