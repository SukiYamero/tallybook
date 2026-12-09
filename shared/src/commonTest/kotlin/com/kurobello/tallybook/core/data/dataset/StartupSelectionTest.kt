package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class StartupSelectionTest {
  private val datasetA = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val datasetB = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")
  private val googleA = AccountLink.Google(GoogleAccount("subject-A", "a@example.com", null))
  private val noRecord = DataOutcome.Success<RetainedDatasetRecord?>(null)

  private fun record(dataset: Dataset.Google) =
      DataOutcome.Success<RetainedDatasetRecord?>(RetainedDatasetRecord(dataset, false))

  private fun select(
      link: AccountLink,
      retained: DataOutcome<RetainedDatasetRecord?>,
      guestHasUserData: Boolean = false,
  ) = selectStartup(DataOutcome.Success(link), retained, guestHasUserData)

  @Test
  fun googleWithItsOwnRecordOpensGoogle() {
    assertEquals(
        StartupSelection.OpenGoogle(datasetA, offerMergeGuest = false),
        select(googleA, record(datasetA)),
    )
  }

  @Test
  fun googleWithItsOwnRecordOffersMergeWhenGuestHoldsUserData() {
    assertEquals(
        StartupSelection.OpenGoogle(datasetA, offerMergeGuest = true),
        select(googleA, record(datasetA), guestHasUserData = true),
    )
  }

  @Test
  fun googleWithAPendingEraseDoesNotOfferToMoveTheGuestDataAgain() {
    val pending = DataOutcome.Success<RetainedDatasetRecord?>(RetainedDatasetRecord(datasetA, true))

    assertEquals(
        StartupSelection.OpenGoogle(datasetA, offerMergeGuest = false),
        select(googleA, pending, guestHasUserData = true),
    )
  }

  @Test
  fun googleWithAnotherSubjectsRecordIsBlockedWhateverTheGuestHolds() {
    listOf(false, true).forEach { guestData ->
      assertEquals(
          StartupSelection.Blocked(datasetB),
          select(googleA, record(datasetB), guestHasUserData = guestData),
      )
    }
  }

  @Test
  fun googleWithoutRecordOpensGuestWithAssociationOffer() {
    listOf(false, true).forEach { guestData ->
      assertEquals(
          StartupSelection.OpenGuest(offerAssociation = true),
          select(googleA, noRecord, guestHasUserData = guestData),
      )
    }
  }

  @Test
  fun guestAndUndecidedOpenGuestWithoutOfferWhateverIsRetained() {
    listOf(AccountLink.Guest, AccountLink.Undecided).forEach { link ->
      listOf(noRecord, record(datasetA)).forEach { retained ->
        listOf(false, true).forEach { guestData ->
          assertEquals(
              StartupSelection.OpenGuest(offerAssociation = false),
              select(link, retained, guestData),
          )
        }
      }
    }
  }

  @Test
  fun aLinkReadFailureOpensGuestWithTheError() {
    val error = DataError.Local(IllegalStateException())
    listOf(noRecord, record(datasetA)).forEach { retained ->
      val selection = selectStartup(DataOutcome.Failure(error), retained, guestHasUserData = true)

      assertSame(error, (selection as StartupSelection.GuestWithError).reason)
    }
  }

  @Test
  fun aRecordReadFailureOpensGuestWithTheErrorForEveryLink() {
    val error = DataError.Local(IllegalStateException())
    listOf(AccountLink.Undecided, AccountLink.Guest, googleA).forEach { link ->
      listOf(false, true).forEach { guestData ->
        val selection =
            selectStartup(DataOutcome.Success(link), DataOutcome.Failure(error), guestData)

        assertSame(error, (selection as StartupSelection.GuestWithError).reason)
      }
    }
  }

  @Test
  fun theLinkFailureWinsWhenBothReadsFail() {
    val linkError = DataError.Local(IllegalStateException())
    val recordError = DataError.Local(IllegalStateException())

    val selection =
        selectStartup(DataOutcome.Failure(linkError), DataOutcome.Failure(recordError), false)

    assertSame(linkError, (selection as StartupSelection.GuestWithError).reason)
  }
}
