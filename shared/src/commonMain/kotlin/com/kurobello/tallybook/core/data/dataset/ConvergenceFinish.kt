package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CancellationException

/**
 * Finishes a convergence that stopped before its former local file was deleted: deletes the file of
 * `convergedFrom`, sidecars first, then clears the flag. The flag is cleared only once the file is
 * confirmed gone, so any failure leaves both for the next finish. The record read already
 * succeeded, and the file named is never the record's own dataset.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun finishConvergence(
    storage: AssociationStorage,
    retained: RetainedDatasetRepository,
    record: RetainedRecord?,
) {
  val formerId = record?.convergedFrom ?: return
  // The DataStore parse already rejects this; the delete below cannot be undone.
  if (formerId == record.dataset.id) return
  val former = Dataset.Google(formerId, record.dataset.subject)
  try {
    if (storage.exists(former)) storage.delete(former)
    if (!storage.exists(former)) retained.clearConvergedFrom(record.dataset.subject)
  } catch (error: CancellationException) {
    throw error
  } catch (_: Exception) {
    // Left for the next finish.
  }
}
