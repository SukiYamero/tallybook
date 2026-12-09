package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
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
 * CSV export and, when asked, the guest copy; then its record. It never reads, deletes or reorders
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
   */
  suspend fun eraseLocal(
      subject: String,
      scope: LocalEraseScope,
      alsoGuestCopy: Boolean = false,
      afterFile: suspend () -> Unit = {},
  ) {
    val state = retained.state.first().orThrow()
    val owned = ownedDatasets(state, subject, scope)
    val open = datasets.sessionDataset()
    val guestOpen = alsoGuestCopy && open == Dataset.Guest
    if (open != null && (open.id in owned.map { it.id } || guestOpen)) datasets.close()

    owned.forEach { storage.delete(it) }
    protectedCopies.deleteFor(subject, owned.mapTo(mutableSetOf()) { it.id }).orThrow()
    if (alsoGuestCopy) storage.delete(Dataset.Guest)
    artifacts.clearExports()

    afterFile()
    retained.clear(subject).orThrow()
    if (guestOpen) {
      datasets
          .ensureOpen(Dataset.Guest, DatasetAccess.Linked)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
    }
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

/** The dataset of the open or closing session, `null` when none is. */
internal fun ActiveDatasetController.sessionDataset(): Dataset? =
    when (val current = active.value) {
      ActiveDataset.None -> null
      is ActiveDataset.Open -> current.session.dataset
      is ActiveDataset.Closing -> current.session.dataset
    }
