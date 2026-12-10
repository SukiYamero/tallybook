package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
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
  /** Whether the stored link is a Google account; a guest or undecided link has no Drive. */
  val googleLinked: Flow<Boolean>

  /** Deletes every file of the linked account's folder and counts what is left. */
  suspend fun wipeEveryFile(): AllFilesWipe
}

internal const val NO_GOOGLE_LINK = "no_google_link"

internal class LinkedAccountDriveTools(
    private val links: AccountLinkRepository,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
) : AccountDriveTools {
  override val googleLinked: Flow<Boolean> =
      links.link.map { it.googleSubject() != null }.distinctUntilChanged()

  override suspend fun wipeEveryFile(): AllFilesWipe {
    val subject =
        links.link.first().googleSubject()
            ?: return AllFilesWipe(DriveWipe.Failed(NO_GOOGLE_LINK, 0), remaining = null)
    // Drive is addressed by the account's subject alone; no dataset ID exists to name.
    return driveFor(Dataset.Google(DatasetId.random(), subject)).deleteEveryFile()
  }

  private fun DataOutcome<AccountLink>.googleSubject(): String? =
      ((this as? DataOutcome.Success)?.data as? AccountLink.Google)?.account?.subject
}
