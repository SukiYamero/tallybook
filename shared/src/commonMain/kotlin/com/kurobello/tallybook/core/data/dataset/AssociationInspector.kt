package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Reads Drive and the guest data to decide what linking offers; changes nothing. */
internal class AssociationInspector(
    private val accountLinks: AccountLinkRepository,
    private val guestUserData: GuestUserDataSource,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val storage: AssociationStorage,
    private val sizeCheck: BaseSizeCheck,
) {
  // Not a failure transition: a thrown error would publish a blocking Failed state for a read.
  @Suppress("TooGenericExceptionCaught")
  suspend fun inspect(): AssociationInspection =
      try {
        decide()
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        AssociationInspection.Retry
      }

  private suspend fun decide(): AssociationInspection {
    val account =
        ((accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google)?.account
    return if (account == null) {
      AssociationInspection.Retry
    } else {
      // Only the subject matters to Drive; the dataset ID of an owner that does not exist yet is
      // a placeholder.
      val owner = Dataset.Google(DatasetId.random(), account.subject)
      when (hasBackups(owner)) {
        null -> AssociationInspection.Retry
        true -> AssociationInspection.BackupsFound
        false -> inspectGuest(owner, account.email)
      }
    }
  }

  private suspend fun inspectGuest(owner: Dataset.Google, email: String): AssociationInspection =
      when (val hasData = guestUserData.hasUserData()) {
        is DataOutcome.Failure -> AssociationInspection.Retry
        is DataOutcome.Success ->
            if (hasData.data) offer(owner, email) else AssociationInspection.SeedsOnly
      }

  private suspend fun offer(owner: Dataset.Google, email: String): AssociationInspection =
      storage
          .withGuest { storage.capture(it) }
          .fold(
              onSuccess = { aggregates ->
                sizeCheck
                    .fits(owner, aggregates)
                    .fold(
                        onSuccess = { fits ->
                          AssociationInspection.Offer(countsOf(aggregates), email, !fits)
                        },
                        onFailure = { AssociationInspection.Retry },
                    )
              },
              onFailure = { AssociationInspection.Retry },
          )

  /** `null` when the listing could not be read. */
  private suspend fun hasBackups(owner: Dataset.Google): Boolean? =
      when (val call = driveFor(owner).call { list(it) }) {
        is DriveCall.NoToken -> null
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Failure -> null
              is GoogleApiResult.Success -> result.value.files.isNotEmpty()
            }
      }
}
