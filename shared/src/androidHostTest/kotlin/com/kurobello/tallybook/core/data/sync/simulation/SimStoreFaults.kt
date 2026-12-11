package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereMark
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.IOException

/**
 * Failures a test arms on the two device stores whose writes the real DataStore never refuses. They
 * belong to the device, so they outlive a restart like the files do.
 */
internal class SimStoreFaults {
  /** Every erase-marker write fails, leaving the store as it was. */
  var failMarkWrites = false

  /** Runs when an erase-marker write is asked for, before it is attempted: a test may hang here. */
  var beforeMarkWrite: suspend () -> Unit = {}

  /** The next this many sign-outs fail before changing anything. */
  var failSignOuts = 0

  /** Runs once the record carries an erase's local marker or a reaction's intent. */
  var onLocked: (ErasureKind) -> Unit = {}
}

/** The production retained store, except that the erase-marker write can be made to fail. */
internal class FaultyRetainedStore(
    private val delegate: RetainedDatasetRepository,
    private val faults: SimStoreFaults,
) : RetainedDatasetRepository by delegate {
  override suspend fun markGoogleErasePending(subject: String, plan: ErasePlan): DataOutcome<Unit> {
    faults.beforeMarkWrite()
    return if (faults.failMarkWrites) {
      DataOutcome.Failure(DataError.Local(IOException("the marker write failed")))
    } else {
      delegate.markGoogleErasePending(subject, plan).also {
        if (it is DataOutcome.Success) faults.onLocked(ErasureKind.Erase)
      }
    }
  }

  override suspend fun markErasedElsewhere(
      subject: String,
      namedIds: Set<DatasetId>,
      device: String?,
  ): DataOutcome<ErasedElsewhereMark> =
      delegate.markErasedElsewhere(subject, namedIds, device).also {
        if ((it as? DataOutcome.Success)?.data == ErasedElsewhereMark.Marked) {
          faults.onLocked(ErasureKind.Reaction)
        }
      }
}

/**
 * The production link store, except that a sign-out can be made to fail before it changes anything.
 */
internal class FaultyAccountLinks(
    private val delegate: AccountLinkRepository,
    private val faults: SimStoreFaults,
) : AccountLinkRepository by delegate {
  override suspend fun signOut(): DataOutcome<Unit> =
      if (faults.failSignOuts > 0) {
        faults.failSignOuts--
        DataOutcome.Failure(DataError.Local(IOException("the sign-out failed")))
      } else {
        delegate.signOut()
      }
}
