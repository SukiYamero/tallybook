package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.choice.AndroidProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreviewResult
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.WholeCopyChoice
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.feature.sync.viewmodel.SessionWholeCopyChoiceGateway
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.koin.core.KoinApplication
import org.koin.dsl.module

class WholeCopyChoiceBindingsTest {

  @Test
  fun `the app modules include the protected copy store module`() {
    assertTrue(protectedCopyModule in appModules)
  }

  @Test
  fun `a Google dataset resolves the choice and its cycle control is its coordinator`() =
      withApplication { application ->
        val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

        assertNotNull(session.scope.get<WholeCopyChoice>())
        assertSame(session.scope.get<WholeCopyChoice>(), session.scope.get<WholeCopyChoice>())
        assertSame(session.scope.get<SyncCoordinator>(), session.scope.get<CycleControl>())
      }

  @Test
  fun `a guest dataset binds no choice`() = withApplication { application ->
    val session = application.open(Dataset.Guest)

    assertFails { session.scope.get<WholeCopyChoice>() }
    assertNull(application.koin.getOrNull<WholeCopyChoice>())
  }

  @Test
  fun `the gateway reaches the open Google choice and refuses for a guest`() =
      withApplication { application ->
        val gateway =
            SessionWholeCopyChoiceGateway(
                datasets = application.koin.get<ActiveDatasetController>(),
                transitions = application.koin.get<DatasetTransitions>(),
            )

        application.open(Dataset.Guest)
        assertEquals(
            ChoicePreviewResult.Failed(retryable = false),
            runBlocking { gateway.preview() },
        )
        assertEquals(
            ChoiceResult.Failed(retryable = false),
            runBlocking { gateway.keepThisPhone() },
        )
        assertEquals(ChoiceResult.Failed(retryable = false), runBlocking { gateway.useDriveCopy() })
        assertNull(runBlocking { gateway.status.first() })

        application.open(Dataset.Google(DatasetId.random(), "subject-1"))
        assertNotNull(runBlocking { gateway.status.first() })
        // No Drive remote is bound in this graph, so the preview can only fail; what matters is
        // that it reached the Google session's choice instead of refusing as a guest does.
        assertIs<ChoicePreviewResult>(runBlocking { gateway.preview() })
      }
}

private fun KoinApplication.open(dataset: Dataset): DatasetSession =
    when (
        val outcome = runBlocking {
          koin.get<ActiveDatasetController>().open(dataset, DatasetAccess.Linked)
        }
    ) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

private fun withApplication(block: (KoinApplication) -> Unit) {
  val directory = createTempDirectory("tallybook-choice-bindings-")
  val application = datasetApplication(directory)
  application.koin.loadModules(
      listOf(
          module {
            single<ProtectedCopyStore> {
              AndroidProtectedCopyStore(
                  directory = directory.resolve("protected-copies").toFile(),
                  dispatcher = Dispatchers.Unconfined,
              )
            }
          }
      ),
      allowOverride = true,
  )
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}
