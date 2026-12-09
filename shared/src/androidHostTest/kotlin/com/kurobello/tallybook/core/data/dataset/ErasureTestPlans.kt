package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.dataset.DatasetId

/** A plan over [ids]; defaults to the test account's own dataset. */
internal fun testErasePlan(
    ids: Set<DatasetId> = setOf(TEST_GOOGLE_DATASET.id),
    markerFileId: String = "marker-test",
): ErasePlan = ErasePlan(ids, markerFileId)

internal val TEST_ERASE_PLAN: ErasePlan = testErasePlan()

/**
 * The plan of account A in the erasure beds: its own dataset and the datasets its Drive files name.
 */
internal val ERASURE_PLAN_A: ErasePlan =
    testErasePlan(
        ids =
            setOf(TEST_GOOGLE_DATASET.id) +
                listOf("dataset-a", "dataset-b").map { checkNotNull(DatasetId.parse(it)) },
        markerFileId = "marker-a",
    )
