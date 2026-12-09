package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Whether this dataset holds anything the person created, as opposed to seeded categories and the
 * default cash cuentas. Meant for the guest dataset, so a failure is a [DataOutcome.Failure] and
 * never `false`.
 */
internal suspend fun TallybookDatabase.hasUserData(
    dispatcher: CoroutineDispatcher,
    failures: DataFailureReporter = DataFailureReporter.None,
): DataOutcome<Boolean> =
    runLocalDataOperation(dispatcher, failures, DataOperation.DATASET_HAS_USER_DATA) {
      datasetUserDataQueries.hasUserData().executeAsOne()
    }
