package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.model.fold

/**
 * What erasing one account's data would also delete besides its dataset: whether a protected copy
 * tagged with the account exists, and what the guest copy of its moved data is.
 */
data class RetainedFacts(val hasProtectedCopy: Boolean, val guestCopy: GuestCopyState)

/**
 * The one place that says what an erasure of an account's data also deletes, so the preflight and
 * every confirmation show the same facts and none hides a diverged guest copy or a protected copy.
 */
internal class RetainedFactsReader(
    private val protectedCopies: ProtectedCopyStore,
    private val guestEraser: GuestEraser,
) {
  suspend fun read(record: RetainedRecord): RetainedFacts =
      RetainedFacts(
          hasProtectedCopy =
              protectedCopies
                  .hasAny(
                      record.dataset.subject,
                      legacyDatasetIds =
                          listOfNotNull(record.dataset.id, record.convergedFrom).toSet(),
                  )
                  // A listing that fails cannot rule a copy out, and the confirmation must not hide
                  // one.
                  .fold(onSuccess = { it }, onFailure = { true }),
          guestCopy = guestEraser.guestCopyState(record),
      )
}
