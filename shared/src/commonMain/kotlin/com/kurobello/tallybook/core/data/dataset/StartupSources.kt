package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.LocalAccessRepository
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CoroutineDispatcher

/** Reads whether the guest dataset holds user data, whichever dataset is open. */
fun interface GuestUserDataSource {
  suspend fun hasUserData(): DataOutcome<Boolean>
}

/**
 * What startup selection reads besides the account link. [googleFileExists] keeps a retained
 * dataset whose file is gone from opening as a new, empty one. [localAccess] is read only while
 * signed out.
 */
class StartupSources(
    val retained: RetainedDatasetRepository,
    val localAccess: LocalAccessRepository,
    val googleFileExists: (Dataset.Google) -> Boolean = { true },
    val guestUserData: GuestUserDataSource,
)

/** Work that must finish before startup selection opens anything. */
fun interface StartupRecovery {
  suspend fun recover(scope: TransitionScope)

  companion object {
    val None = StartupRecovery {}
  }
}

/**
 * Reads the open guest session's database, or a short-lived private driver when another dataset is
 * open, so a second long-lived connection never holds the guest file next to a session. A guest
 * file that was erased reads as no data and is never recreated by the read.
 */
internal class DatabaseGuestUserDataSource(
    private val datasets: ActiveDatasetController,
    private val driverFactory: DatabaseDriverFactory,
    private val dispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter,
) : GuestUserDataSource {
  override suspend fun hasUserData(): DataOutcome<Boolean> =
      runLocalDataOperation(dispatcher, failures, DataOperation.DATASET_HAS_USER_DATA) {
        val guest =
            (datasets.active.value as? ActiveDataset.Open)?.session?.takeIf {
              it.dataset == Dataset.Guest
            }
        if (guest != null) {
          guest.scope.get<TallybookDatabase>().readHasUserData()
        } else if (!driverFactory.exists(Dataset.Guest)) {
          false
        } else {
          val driver = driverFactory.createDriver(Dataset.Guest)
          try {
            TallybookDatabase(driver).readHasUserData()
          } finally {
            driver.close()
          }
        }
      }

  private fun TallybookDatabase.readHasUserData(): Boolean =
      datasetUserDataQueries.hasUserData().executeAsOne()
}
