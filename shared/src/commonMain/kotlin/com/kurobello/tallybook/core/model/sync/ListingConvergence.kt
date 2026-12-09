package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

internal fun ListingInput.convergeTo(): ListingDecision? =
    lowerDataset()?.takeIf { it != heldWinner }?.let(ListingDecision::ConvergeTo)

/**
 * The lower dataset whose convergence is held and still listed, to be retried while this dataset
 * goes on with its own files. A lower dataset below the held one is not held: it wins the
 * convergence instead.
 */
internal fun ListingInput.heldConvergence(): DatasetId? =
    lowerDataset()?.takeIf { it == heldWinner }

private fun ListingInput.lowerDataset(): DatasetId? =
    unappliedForeignDatasets().minOrNull()?.takeIf { it < datasetId }
