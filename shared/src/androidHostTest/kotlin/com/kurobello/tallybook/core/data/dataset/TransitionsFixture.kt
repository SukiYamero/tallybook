package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.sync.simulation.isolatedCopy
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.di.datasetScopeModule
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module

internal val TEST_GOOGLE_DATASET =
    Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, TEST_GOOGLE_ACCOUNT.subject)

internal val TEST_GOOGLE_LINK = AccountLink.Google(TEST_GOOGLE_ACCOUNT)

/** A real controller over file-backed test drivers, with fakes for every storage input. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TransitionsFixture(
    scope: TestScope,
    directory: File,
    googleAvailable: Boolean = true,
    private val requireGoogleFile: Boolean = false,
    private val bootstrap: suspend (dataset: Dataset, call: Int) -> DataOutcome<Unit> = { _, _ ->
      DataOutcome.Success(Unit)
    },
) {
  val factory = FileDatabaseDriverFactory(directory)
  val bootstrapped = mutableListOf<Dataset>()
  val links = FakeAccountLinkRepository(googleAvailable = googleAvailable)
  val retained =
      FakeRetainedDatasetRepository().also { store ->
        // The real store lands the link in the write that clears a silent erase.
        store.onSilentClear = { subject ->
          val link = (links.state.value as? DataOutcome.Success)?.data
          if (link is AccountLink.Google && link.account.subject == subject) {
            links.state.value = DataOutcome.Success(AccountLink.Guest)
          }
        }
      }
  val foreground = AppForeground().apply { set(true) }
  var guestHasUserData: suspend () -> DataOutcome<Boolean> = { DataOutcome.Success(false) }

  private val application: KoinApplication = koinApplication {
    modules(
        module { single<DatabaseDriverFactory> { factory } },
        datasetScopeModule.isolatedCopy(),
    )
  }

  val gate = ErasureGate()

  val controller =
      ActiveDatasetController(
          application.koin,
          StandardTestDispatcher(scope.testScheduler),
          ErasureOpenPolicy(retained, gate),
      ) { session ->
        session.get<TallybookDatabase>()
        bootstrapped += session.get<Dataset>()
        bootstrap(session.get<Dataset>(), bootstrapped.size)
      }

  fun transitions(
      scope: CoroutineScope,
      recovery: StartupRecovery = StartupRecovery.None,
      erasedElsewhere: ErasedElsewhereFinisher? = null,
      stuckJoins: UpdateRequiredLedger = UpdateRequiredLedger.None,
  ): DatasetTransitions =
      DatasetTransitions(
          datasets = controller,
          accountLinks = links,
          sources =
              StartupSources(
                  retained,
                  googleFileExists = { !requireGoogleFile || factory.exists(it) },
              ) {
                guestHasUserData()
              },
          foreground = foreground,
          scope = scope,
          recovery = recovery,
          erasedElsewhere = erasedElsewhere,
          stuckJoins = stuckJoins,
      )

  fun linkGoogleWithRecord() {
    retained.set(RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None))
    links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
  }

  fun openDataset(): Dataset? = (controller.active.value as? ActiveDataset.Open)?.session?.dataset

  fun close() {
    application.close()
    factory.drivers.forEach { it.close() }
  }
}
