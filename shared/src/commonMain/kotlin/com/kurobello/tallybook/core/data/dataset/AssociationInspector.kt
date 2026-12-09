package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.map
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.JoinTarget
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.joinTarget
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** [offerable]: the guest has user data and nobody else claimed it. */
private class GuestData(val offerable: Boolean, val claimedByAnother: Boolean)

/** Reads Drive and the guest data to decide what linking offers; changes nothing. */
@Suppress("LongParameterList")
internal class AssociationInspector(
    private val accountLinks: AccountLinkRepository,
    private val retained: RetainedDatasetRepository,
    private val guestUserData: GuestUserDataSource,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val storage: AssociationStorage,
    private val sizeCheck: BaseSizeCheck,
    private val ids: DatasetIdFactory = DatasetIdFactory.Random,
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
    val store = retained.state.first()
    return if (account == null || store !is DataOutcome.Success) {
      AssociationInspection.Retry
    } else {
      // Guest data claimed by another account is theirs to pass on, so it is not offered here.
      val guestClaimed = store.data.claimed?.let { it.dataset.subject != account.subject } == true
      // Only the subject matters to Drive; the dataset ID of an owner that does not exist yet is
      // a placeholder.
      val owner = Dataset.Google(ids.next(), account.subject)
      when (val target = joinTargetOf(owner)) {
        null -> AssociationInspection.Retry
        JoinTarget.Empty -> inspectGuest(owner, account.email, guestClaimed)
        JoinTarget.UpdateRequired -> AssociationInspection.UpdateRequired
        JoinTarget.Unreadable -> AssociationInspection.Unreadable
        is JoinTarget.Dataset ->
            inspectJoin(Dataset.Google(target.id, owner.subject), account.email, guestClaimed)
      }
    }
  }

  private suspend fun guestData(guestClaimed: Boolean): DataOutcome<GuestData> =
      guestUserData.hasUserData().map { hasData ->
        GuestData(offerable = hasData && !guestClaimed, claimedByAnother = hasData && guestClaimed)
      }

  private suspend fun inspectGuest(
      owner: Dataset.Google,
      email: String,
      guestClaimed: Boolean,
  ): AssociationInspection =
      when (val guest = guestData(guestClaimed)) {
        is DataOutcome.Failure -> AssociationInspection.Retry
        is DataOutcome.Success ->
            if (guest.data.offerable) {
              offer(owner, email)
            } else {
              AssociationInspection.SeedsOnly(guest.data.claimedByAnother)
            }
      }

  private suspend fun offer(owner: Dataset.Google, email: String): AssociationInspection =
      sizedGuest(owner) { counts, tooLarge -> AssociationInspection.Offer(counts, email, tooLarge) }

  private suspend fun inspectJoin(
      target: Dataset.Google,
      email: String,
      guestClaimed: Boolean,
  ): AssociationInspection =
      when (val guest = guestData(guestClaimed)) {
        is DataOutcome.Failure -> AssociationInspection.Retry
        is DataOutcome.Success ->
            if (guest.data.offerable) {
              sizedGuest(target) { counts, tooLarge ->
                AssociationInspection.Join(target.id, email, counts, tooLarge)
              }
            } else {
              AssociationInspection.Join(
                  target.id,
                  email,
                  guestCounts = null,
                  tooLarge = false,
                  guestClaimedByAnother = guest.data.claimedByAnother,
              )
            }
      }

  private suspend fun sizedGuest(
      owner: Dataset.Google,
      result: (AssociationCounts, tooLarge: Boolean) -> AssociationInspection,
  ): AssociationInspection =
      storage
          .captureGuest()
          .fold(
              onSuccess = { aggregates ->
                sizeCheck
                    .fits(owner, aggregates)
                    .fold(
                        onSuccess = { fits -> result(countsOf(aggregates), !fits) },
                        onFailure = { AssociationInspection.Retry },
                    )
              },
              onFailure = { AssociationInspection.Retry },
          )

  /** `null` when the listing could not be read. */
  private suspend fun joinTargetOf(owner: Dataset.Google): JoinTarget? =
      when (val call = driveFor(owner).call { list(it) }) {
        is DriveCall.NoToken -> null
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Failure -> null
              is GoogleApiResult.Success -> joinTarget(result.value.files, SYNC_FILE_FORMAT_VERSION)
            }
      }
}
