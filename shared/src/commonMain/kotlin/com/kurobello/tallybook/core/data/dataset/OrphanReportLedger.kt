package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.DatasetId

/** Why [DatasetRecovery] kept a Google dataset file that no record names. */
enum class OrphanKeepReason {
  NoGuest,
  NoSyncState,
  NotBuilding,
  BuildHasProgress,
  Unreadable,
}

/**
 * Remembers on this device which kept orphans were already reported, so one is reported once and
 * not at every start. Nothing here leaves the device, so IDs are safe to store. No member throws.
 */
internal interface OrphanReportLedger {
  /**
   * `true` the first time this orphan is seen for this reason; also `true` when the ledger cannot
   * be read.
   */
  suspend fun shouldReport(id: DatasetId, reason: OrphanKeepReason): Boolean

  suspend fun markReported(id: DatasetId, reason: OrphanKeepReason)

  /** Forgets the given entries (their dataset file is confirmed gone). */
  suspend fun forget(entries: Set<Pair<DatasetId, OrphanKeepReason>>)

  /** Every readable entry; an unreadable ledger reads as empty. */
  suspend fun entries(): Set<Pair<DatasetId, OrphanKeepReason>>
}
