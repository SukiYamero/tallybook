package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

/** Datasets of the listed files of other datasets this database has not applied. */
internal fun ListingInput.unappliedForeignDatasets(): List<DatasetId> =
    files
        .filterIsInstance<SyncFile.Recognized>()
        .filter { it.datasetId != datasetId && it.fileId !in applied }
        .map { it.datasetId }

/** Listed, unquarantined files of other datasets whose rows this database holds. */
internal fun ListingInput.absorbed(): List<SyncFile.Recognized> =
    files
        .filterIsInstance<SyncFile.Recognized>()
        .filter { it.datasetId != datasetId && it.fileId in applied && it.fileId !in quarantined }
        .sortedBy { it.fileId }
