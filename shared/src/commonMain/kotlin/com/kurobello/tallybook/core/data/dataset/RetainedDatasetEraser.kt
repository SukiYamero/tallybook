package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.flow.first

/** What [RetainedDatasetEraser.eraseLocal] removes of one account's databases. */
enum class LocalEraseScope {
  /** The record's dataset and the former dataset a convergence left. */
  RetainedDataset,

  /**
   * [RetainedDataset] plus every database that no record names and whose own `sync_state` proves it
   * belongs to the account. A file that cannot be proven stays.
   */
  AllGoogleData,
}

/**
 * Removes what one account's data leaves on this phone: its databases, its protected copies, the
 * CSV exports and, when asked, the guest copy; then its record. It never reads, deletes or reorders
 * another account's record, database or copy.
 *
 * It starts no transition: the caller holds one, and a session close completes only when the shell
 * leaves composition, which waits for the next foreground while the Activity is stopped. It must
 * only be started from a person's confirmation, never from a background path.
 */
internal class RetainedDatasetEraser(
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
    private val artifacts: LocalArtifacts,
    private val protectedCopies: ProtectedCopyStore,
    private val gate: ErasureGate,
) {
  /**
   * Erases [subject]'s local data in this order: databases (sidecars first), protected copies, the
   * guest database when [alsoGuestCopy], the exports, then [afterFile], then the record, then the
   * guest session again when it was open. The files go before the record: a kill in between leaves
   * a record whose file is missing, which selection reports and never replaces with a new dataset,
   * while the reverse would leave unrecorded files that nothing attributes to the account.
   *
   * A failing database or copy delete throws and keeps the record, so the caller's transition fails
   * or its erasure stays pending; running it again after any partial state finishes the work. A
   * failing export delete is reported by [artifacts] and does not stop the rest. The guest session
   * is closed before its file is deleted and opened again over a recreated, seed-only file, so no
   * handle keeps showing the deleted rows.
   *
   * A record that carries the erase marker is erased only with [ClearAuthority.ErasureCompleted],
   * and one that carries the erased-elsewhere intent only with [ClearAuthority.ErasedElsewhere];
   * any other [authority] fails with [DataError.ErasePendingException] before anything is deleted.
   * After the clear of either erasure, [subject]'s [ErasureGate] is released: the record is gone,
   * so nothing is left to lock (the repository knows nothing of the gate).
   */
  suspend fun eraseLocal(
      subject: String,
      scope: LocalEraseScope,
      authority: ClearAuthority,
      alsoGuestCopy: Boolean = false,
      afterFile: suspend () -> Unit = {},
  ) {
    val state = retained.state.first().orThrow()
    if (state.recordOf(subject)?.let { authority.refuses(it) } == true) {
      throw DataError.ErasePendingException()
    }
    val owned = ownedDatasets(state, subject, scope)
    val open = datasets.sessionDataset()
    val guestOpen = alsoGuestCopy && open == Dataset.Guest
    if (open != null && (open.id in owned.map { it.id } || guestOpen)) datasets.close()

    owned.forEach { storage.delete(it) }
    protectedCopies.deleteFor(subject, owned.mapTo(mutableSetOf()) { it.id }).orThrow()
    if (alsoGuestCopy) deleteGuestCopy(clearExports = true)
    artifacts.clearExports(ExportOwner.Account(subject))

    afterFile()
    retained.clear(subject, authority).orThrow()
    if (authority != ClearAuthority.LocalErase) gate.release(subject)
    if (guestOpen) {
      datasets
          .ensureOpen(Dataset.Guest)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
    }
  }

  /**
   * Deletes the guest database, even one that cannot be read, when [subject]'s record holds the
   * guest claim, then releases the claim: a moved copy is account data and only a safety copy of
   * the dataset, so an erase of the account must never leave it usable. It needs no network and
   * repeating it is safe: with the claim released it does nothing. The file goes first, so a kill
   * in between leaves a claim over a missing file, which the next run only clears. An open guest
   * session is closed before the delete and opened again over a fresh file. The guest's exports
   * go too only with [clearExports]: the erase of one's own account leaves them.
   */
  suspend fun eraseGuestCopy(subject: String, clearExports: Boolean = false) {
    val record = retained.state.first().orThrow().recordOf(subject)
    if (record?.guestClaim != GuestClaim.Moved) return
    val guestOpen = datasets.sessionDataset() == Dataset.Guest
    if (guestOpen) datasets.close()
    deleteGuestCopy(clearExports)
    retained.clearGuestPendingErase(subject).orThrow()
    if (guestOpen) {
      datasets
          .ensureOpen(Dataset.Guest)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
    }
  }

  // An export of the guest made while it held the account's data came from that data.
  private suspend fun deleteGuestCopy(clearExports: Boolean) {
    storage.delete(Dataset.Guest)
    if (clearExports) artifacts.clearExports(ExportOwner.Guest)
  }

  private suspend fun ownedDatasets(
      state: RetainedState,
      subject: String,
      scope: LocalEraseScope,
  ): List<Dataset.Google> {
    val record = state.recordOf(subject)
    val recorded =
        listOfNotNull(record?.dataset?.id, record?.convergedFrom).map {
          Dataset.Google(it, subject)
        }
    return when (scope) {
      LocalEraseScope.RetainedDataset -> recorded
      LocalEraseScope.AllGoogleData -> recorded + provenOrphans(state, subject)
    }
  }

  // A listing that fails throws: a partial view of the folder must not pass for a complete one.
  private suspend fun provenOrphans(state: RetainedState, subject: String): List<Dataset.Google> =
      storage
          .googleDatasetIds()
          .filterNot(state::names)
          .map { Dataset.Google(it, subject) }
          .filter { storage.readSyncState(it)?.ownerSubject == subject }
}

/** Whether [record]'s erase lock is one this authority may not clear. */
private fun ClearAuthority.refuses(record: RetainedRecord): Boolean =
    when (this) {
      ClearAuthority.LocalErase -> record.eraseLocked
      ClearAuthority.ErasureCompleted,
      ClearAuthority.ErasureCompletedSilently -> record.erasedElsewhere != null
      ClearAuthority.ErasedElsewhere -> record.erasedElsewhere == null
    }

/** The dataset of the open or closing session, `null` when none is. */
internal fun ActiveDatasetController.sessionDataset(): Dataset? =
    when (val current = active.value) {
      ActiveDataset.None -> null
      is ActiveDataset.Open -> current.session.dataset
      is ActiveDataset.Closing -> current.session.dataset
    }
