package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StartupSelectionTest {
  private val datasetA = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val datasetB = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")
  private val googleA = AccountLink.Google(GoogleAccount("subject-A", "a@example.com", null))
  private val noSignOut = DataOutcome.Success(null)
  private val googleB = AccountLink.Google(GoogleAccount("subject-B", "b@example.com", null))

  private fun recordOf(dataset: Dataset.Google, claim: GuestClaim = GuestClaim.None) =
      RetainedRecord(dataset, claim)

  private fun store(vararg records: RetainedRecord) =
      DataOutcome.Success(RetainedState(records.toList()))

  private fun select(
      link: AccountLink,
      store: DataOutcome<RetainedState>,
      guestHasUserData: Boolean = false,
      signOutPending: String? = null,
      fileExists: (Dataset.Google) -> Boolean = { true },
  ) =
      selectStartup(
          DataOutcome.Success(link),
          store,
          guestHasUserData,
          DataOutcome.Success(signOutPending),
          fileExists,
      )

  private fun openA(offerMergeGuest: Boolean = false) =
      StartupSelection.OpenGoogle(datasetA, offerMergeGuest)

  // ---- linked ------------------------------------------------------------------------------

  @Test
  fun aLinkedAccountWithItsOwnRecordOpensItLinked() {
    assertEquals(openA(), select(googleA, store(recordOf(datasetA))))
  }

  @Test
  fun aLinkedAccountWithItsOwnRecordIsOfferedTheMergeOnlyWithGuestData() {
    assertEquals(
        openA(offerMergeGuest = true),
        select(googleA, store(recordOf(datasetA)), guestHasUserData = true),
    )
  }

  @Test
  fun aLinkedAccountOpensItsOwnRecordWhateverOtherAccountsHold() {
    val state = store(recordOf(datasetB), recordOf(datasetA))

    assertEquals(openA(), select(googleA, state))
  }

  @Test
  fun aLinkedAccountWithAMovedClaimOfItsOwnIsNotOfferedTheGuestDataAgain() {
    assertEquals(
        openA(offerMergeGuest = false),
        select(googleA, store(recordOf(datasetA, GuestClaim.Moved)), guestHasUserData = true),
    )
  }

  @Test
  fun aLinkedAccountIsOfferedTheGuestDataOnceItsClaimIsReleased() {
    assertEquals(
        openA(offerMergeGuest = true),
        select(googleA, store(recordOf(datasetA, GuestClaim.None)), guestHasUserData = true),
    )
  }

  @Test
  fun aMergeIsAllowedOnlyWhileNoClaimIsHeld() {
    assertTrue(mergeAllowed(null))
    GuestClaim.entries
        .filter { it != GuestClaim.None }
        .forEach { claim -> assertFalse(mergeAllowed(recordOf(datasetA, claim)), "$claim") }
  }

  @Test
  fun aClaimOfAnotherAccountSuppressesTheMergeOffer() {
    GuestClaim.entries
        .filter { it != GuestClaim.None }
        .forEach { claim ->
          val state = store(recordOf(datasetA), recordOf(datasetB, claim))

          assertEquals(openA(offerMergeGuest = false), select(googleA, state, true), "$claim")
        }
  }

  @Test
  fun aLinkedAccountWithoutItsOwnRecordOffersTheAssociationWhateverElseIsStored() {
    listOf(store(), store(recordOf(datasetB)), store(recordOf(datasetB))).forEach { state ->
      listOf(false, true).forEach { guestData ->
        assertEquals(
            StartupSelection.OpenGuest(offerAssociation = true),
            select(googleA, state, guestHasUserData = guestData),
        )
      }
    }
  }

  @Test
  fun aLinkedAccountWhoseFileIsGoneReportsThatDataset() {
    val state = store(recordOf(datasetA), recordOf(datasetB))

    assertEquals(
        StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(datasetA)),
        select(googleA, state, fileExists = { it != datasetA }),
    )
  }

  @Test
  fun anotherAccountMissingFileDoesNotBlockTheLinkedAccount() {
    val state = store(recordOf(datasetA), recordOf(datasetB))

    assertEquals(openA(), select(googleA, state, fileExists = { it != datasetB }))
  }

  // ---- signed out --------------------------------------------------------------------------

  @Test
  fun aSignedOutLinkNeverOpensAGoogleDatasetWhateverIsStored() {
    val states =
        listOf(
            store(),
            store(recordOf(datasetA)),
            store(recordOf(datasetA), recordOf(datasetB, GuestClaim.Moved)),
            store(marked(datasetA)),
        )
    listOf(AccountLink.Undecided, AccountLink.Guest).forEach { link ->
      states.forEach { state ->
        listOf(false, true).forEach { guestData ->
          assertEquals(
              StartupSelection.OpenGuest(offerAssociation = false),
              select(link, state, guestHasUserData = guestData, fileExists = { false }),
          )
        }
      }
    }
  }

  // ---- erase marker and owed sign-out ------------------------------------------------------

  private fun marked(dataset: Dataset.Google) =
      RetainedRecord(dataset, GuestClaim.None, null, ErasePlan(setOf(dataset.id), "marker"))

  @Test
  fun aMarkedRecordOfTheLinkedAccountSelectsErasePendingWhateverElseIsStored() {
    val state = store(marked(datasetA), recordOf(datasetB))

    assertEquals(StartupSelection.ErasePending(datasetA), select(googleA, state, true))
    assertEquals(
        StartupSelection.ErasePending(datasetA),
        select(googleA, state, fileExists = { false }),
    )
  }

  @Test
  fun undecidedNeverSelectsErasePending() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Undecided, store(marked(datasetA))),
    )
  }

  @Test
  fun anotherAccountMarkerNeverBlocksTheLinkedAccount() {
    val state = store(marked(datasetA), recordOf(datasetB))
    val linkedB = AccountLink.Google(GoogleAccount("subject-B", "b@example.com", null))

    assertEquals(
        StartupSelection.OpenGoogle(datasetB, false),
        select(linkedB, state),
    )
  }

  @Test
  fun anotherAccountMarkerLeavesTheAssociationOfferOfALinkedAccountWithoutARecord() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = true),
        select(googleB, store(marked(datasetA))),
    )
  }

  @Test
  fun aRecordWithoutTheMarkerAndWithoutItsFileIsUnchanged() {
    val state = store(recordOf(datasetA))

    assertEquals(
        StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(datasetA)),
        select(googleA, state, fileExists = { false }),
    )
  }

  @Test
  fun anOwedSignOutOfTheLinkedAccountOpensTheGuestAndOffersNothing() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(googleA, store(), signOutPending = "subject-A"),
    )
  }

  @Test
  fun anOwedSignOutOfAnotherAccountDoesNotOverrideTheLinkedOne() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = true),
        select(googleB, store(), signOutPending = "subject-A"),
    )
    assertEquals(
        StartupSelection.OpenGoogle(datasetB, false),
        select(googleB, store(recordOf(datasetB)), signOutPending = "subject-A"),
    )
  }

  @Test
  fun aPendingSignOutReadFailureOpensTheGuestWithTheError() {
    val error = DataError.Local(IllegalStateException())

    val selection =
        selectStartup(
            DataOutcome.Success(googleA),
            store(recordOf(datasetA)),
            false,
            DataOutcome.Failure(error),
        ) {
          true
        }

    assertSame(error, assertIs<StartupSelection.GuestWithError>(selection).reason)
  }

  // ---- failures ----------------------------------------------------------------------------

  @Test
  fun aLinkReadFailureOpensTheGuestWithTheError() {
    val error = DataError.Local(IllegalStateException())
    listOf(store(), store(recordOf(datasetA))).forEach { state ->
      val selection = selectStartup(DataOutcome.Failure(error), state, true, noSignOut) { true }

      assertSame(error, assertIs<StartupSelection.GuestWithError>(selection).reason)
    }
  }

  @Test
  fun aStoreReadFailureOpensTheGuestWithTheStoreErrorForEveryLink() {
    val error = DataError.Local(IllegalStateException())
    listOf(AccountLink.Undecided, AccountLink.Guest, googleA).forEach { link ->
      listOf(false, true).forEach { guestData ->
        val selection = select(link, DataOutcome.Failure(error), guestData)

        assertEquals(
            StartupSelection.GuestWithError(DataError.RetainedStoreUnreadable(error)),
            selection,
        )
      }
    }
  }

  @Test
  fun theLinkFailureWinsWhenBothReadsFail() {
    val linkError = DataError.Local(IllegalStateException())
    val storeError = DataError.Local(IllegalStateException())

    val selection =
        selectStartup(
            DataOutcome.Failure(linkError),
            DataOutcome.Failure(storeError),
            false,
            noSignOut,
        ) {
          true
        }

    assertSame(linkError, assertIs<StartupSelection.GuestWithError>(selection).reason)
  }
}
