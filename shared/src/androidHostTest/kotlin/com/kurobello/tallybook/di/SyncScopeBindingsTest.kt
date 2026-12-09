package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereReaction
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereSink
import com.kurobello.tallybook.core.data.dataset.SessionLifecycleListener
import com.kurobello.tallybook.core.data.sync.CycleChecks
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.CycleMaintenance
import com.kurobello.tallybook.core.data.sync.CyclePublisher
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.PublicationPreparer
import com.kurobello.tallybook.core.data.sync.SyncCompactor
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncCycle
import com.kurobello.tallybook.core.data.sync.UploadVerifier
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.io.path.createTempDirectory
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.koin.core.KoinApplication

class SyncScopeBindingsTest {

  @Test
  fun `every sync binding resolves in a Google dataset scope`() = withApplication { application ->
    val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

    syncTypes.forEach { type -> assertNotNull(session.scope.get(type), type.simpleName) }
  }

  @Test
  fun `a Google session starts one coordinator and the compactor is the cycle's hook`() =
      withApplication { application ->
        val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

        val coordinator =
            session.scope
                .getAll<SessionLifecycleListener>()
                .filterIsInstance<SyncCoordinator>()
                .single()

        assertEquals(SyncStatus.Pending, coordinator.status.value)
        assertTrue(session.scope.get<CycleContext>().compaction is SyncCompactor)
        assertSame(session.scope.get<SyncCycle>(), session.scope.get<SyncCycle>())
      }

  @Test
  fun `the cycle reports an erase made elsewhere to the real reaction`() =
      withApplication { application ->
        val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

        val sink = session.scope.get<CycleContext>().erasedElsewhere

        assertIs<ErasedElsewhereReaction>(sink)
        assertSame(application.koin.get<ErasedElsewhereReaction>(), sink)
        assertSame(sink, application.koin.get<ErasedElsewhereSink>())
      }

  @Test
  fun `a guest scope has no coordinator`() = withApplication { application ->
    val session = application.open(Dataset.Guest)

    val listeners = session.scope.getAll<SessionLifecycleListener>()

    assertTrue(listeners.none { it is SyncCoordinator }, listeners.toString())
  }

  @Test
  fun `the cycle context follows the session`() = withApplication { application ->
    val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

    assertFalse(session.scope.get<CycleContext>().sessionIsCurrent(), "No cycle pinned the epoch")
  }
}

private val syncTypes: List<KClass<*>> =
    listOf(
        VerifiedDriveTokens::class,
        UploadVerifier::class,
        OwnerDrive::class,
        CycleContext::class,
        PublicationPreparer::class,
        ListingInspector::class,
        CycleChecks::class,
        CyclePublisher::class,
        CycleMaintenance::class,
        SyncCompactor::class,
        SyncCycle::class,
        SyncCoordinator::class,
    )

private fun KoinApplication.open(dataset: Dataset): DatasetSession =
    when (val outcome = runBlocking { koin.get<ActiveDatasetController>().open(dataset) }) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

private fun withApplication(block: (KoinApplication) -> Unit) {
  val directory = createTempDirectory("tallybook-sync-bindings-")
  val application = datasetApplication(directory)
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}
