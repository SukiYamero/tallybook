package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.effectiveLink
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * What the Sync tools do to the linked account's Drive whether or not a dataset is open: a device
 * whose Drive holds a dataset it cannot join never opens one, and still needs its folder cleared.
 */
internal interface AccountDriveTools {
  /** The subject of the effective Google link; `null` for a guest, an undecided or an owed link. */
  val googleSubject: Flow<String?>

  /**
   * Deletes every Tallybook file of the linked account's folder and counts what is left. It calls
   * Drive only while the effective link is still [expectedSubject]'s: a person confirms a wipe of
   * one account, and the link may have moved to another since.
   */
  suspend fun wipeEveryFile(expectedSubject: String): AllFilesWipe
}

internal const val NO_GOOGLE_LINK = "no_google_link"
internal const val ACCOUNT_CHANGED = "account_changed"

/** Takes no local store: the wipe can only read the link and talk to Drive. */
internal class LinkedAccountDriveTools(
    links: AccountLinkRepository,
    signOutPending: Flow<DataOutcome<String?>>,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
) : AccountDriveTools {
  private val effective = effectiveLink(links.link, signOutPending)

  override val googleSubject: Flow<String?> =
      effective.map { it.googleSubject() }.distinctUntilChanged()

  override suspend fun wipeEveryFile(expectedSubject: String): AllFilesWipe {
    val subject = effective.first().googleSubject()
    val refusal =
        when (subject) {
          null -> NO_GOOGLE_LINK
          expectedSubject -> return wipe(subject)
          else -> ACCOUNT_CHANGED
        }
    return AllFilesWipe(DriveWipe.Failed(refusal, 0), remaining = null)
  }

  // Drive is addressed by the account's subject alone; no dataset ID exists to name.
  private suspend fun wipe(subject: String): AllFilesWipe =
      driveFor(Dataset.Google(DatasetId.random(), subject)).deleteEveryFile()

  private fun DataOutcome<AccountLink>.googleSubject(): String? =
      ((this as? DataOutcome.Success)?.data as? AccountLink.Google)?.account?.subject
}
