package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.JoinTarget
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.joinTarget
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Reads Drive and the guest data to decide what linking offers. The only thing it writes is the
 * drop of a stuck-join entry that no longer holds. [inspect] with `ignoreStuck` is the person's own
 * request to try again: it offers a dataset a stuck-join entry would have hidden.
 */
@Suppress("LongParameterList")
internal class AssociationInspector(
    private val accountLinks: AccountLinkRepository,
    private val retained: RetainedDatasetRepository,
    private val guestUserData: GuestUserDataSource,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val storage: AssociationStorage,
    private val sizeCheck: BaseSizeCheck,
    private val stuckJoins: UpdateRequiredLedger,
    private val ids: DatasetIdFactory = DatasetIdFactory.Random,
) {
  // Not a failure transition: a thrown error would publish a blocking Failed state for a read.
  @Suppress("TooGenericExceptionCaught")
  suspend fun inspect(ignoreStuck: Boolean = false): AssociationInspection =
      try {
        decide(ignoreStuck)
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        AssociationInspection.Retry
      }

  private suspend fun decide(ignoreStuck: Boolean): AssociationInspection {
    val account =
        ((effectiveLink(accountLinks.link, retained.signOutPending).first() as? DataOutcome.Success)
                ?.data as? AccountLink.Google)
            ?.account
    val store = retained.state.first()
    return if (account == null || store !is DataOutcome.Success) {
      AssociationInspection.Retry
    } else {
      // Guest data claimed by another account is theirs to pass on, so it is not offered here.
      val guestClaimed = store.data.claimed?.let { it.dataset.subject != account.subject } == true
      // Only the subject matters to Drive; the dataset ID of an owner that does not exist yet is
      // a placeholder.
      val owner = Dataset.Google(ids.next(), account.subject)
      val listed = listedFilesOf(owner)
      when (val target = listed?.let { joinTarget(it, SYNC_FILE_FORMAT_VERSION) }) {
        null -> AssociationInspection.Retry
        JoinTarget.Empty -> {
          stuckJoins.forget(account.subject)
          inspectGuest(owner, account.email, guestClaimed)
        }
        JoinTarget.UpdateRequired -> AssociationInspection.UpdateRequired
        JoinTarget.Unreadable -> AssociationInspection.Unreadable
        is JoinTarget.Dataset ->
            if (
                !ignoreStuck &&
                    stuckJoins.isRemembered(account.subject, target.id, listed.filesOf(target.id))
            ) {
              AssociationInspection.UpdateRequired
            } else {
              inspectJoin(Dataset.Google(target.id, owner.subject), account.email, guestClaimed)
            }
      }
    }
  }

  private suspend fun offerableGuestData(guestClaimed: Boolean): DataOutcome<Boolean> =
      if (guestClaimed) DataOutcome.Success(false) else guestUserData.hasUserData()

  private suspend fun inspectGuest(
      owner: Dataset.Google,
      email: String,
      guestClaimed: Boolean,
  ): AssociationInspection =
      when (val hasData = offerableGuestData(guestClaimed)) {
        is DataOutcome.Failure -> AssociationInspection.Retry
        is DataOutcome.Success ->
            if (hasData.data) offer(owner, email) else AssociationInspection.SeedsOnly
      }

  private suspend fun offer(owner: Dataset.Google, email: String): AssociationInspection =
      sizedGuest(owner) { counts, tooLarge -> AssociationInspection.Offer(counts, email, tooLarge) }

  private suspend fun inspectJoin(
      target: Dataset.Google,
      email: String,
      guestClaimed: Boolean,
  ): AssociationInspection =
      when (val hasData = offerableGuestData(guestClaimed)) {
        is DataOutcome.Failure -> AssociationInspection.Retry
        is DataOutcome.Success ->
            if (hasData.data) {
              sizedGuest(target) { counts, tooLarge ->
                AssociationInspection.Join(target.id, email, counts, tooLarge)
              }
            } else {
              AssociationInspection.Join(target.id, email, guestCounts = null, tooLarge = false)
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
  private suspend fun listedFilesOf(owner: Dataset.Google): List<SyncFile>? =
      when (val call = driveFor(owner).listing()) {
        is DriveCall.NoToken -> null
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Failure -> null
              is GoogleApiResult.Success -> result.value.files
            }
      }
}
