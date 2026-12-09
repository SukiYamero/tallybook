package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class StartupSelectionTest {
  private val datasetA = Dataset.Google(DatasetId.parse("dataset-a")!!, "subject-A")
  private val datasetB = Dataset.Google(DatasetId.parse("dataset-b")!!, "subject-B")
  private val googleA = AccountLink.Google(GoogleAccount("subject-A", "a@example.com", null))
  private val localAccessOn = DataOutcome.Success(true)
  private val localAccessOff = DataOutcome.Success(false)
  private val noSignOut = DataOutcome.Success(null)
  private val googleB = AccountLink.Google(GoogleAccount("subject-B", "b@example.com", null))

  private fun recordOf(dataset: Dataset.Google, claim: GuestClaim = GuestClaim.None) =
      RetainedRecord(dataset, claim)

  private fun store(vararg records: RetainedRecord, last: Dataset.Google? = null) =
      DataOutcome.Success(RetainedState(records.toList(), last?.subject))

  private fun select(
      link: AccountLink,
      store: DataOutcome<RetainedState>,
      guestHasUserData: Boolean = false,
      localAccess: DataOutcome<Boolean> = localAccessOff,
      signOutPending: String? = null,
      fileExists: (Dataset.Google) -> Boolean = { true },
  ) =
      selectStartup(
          DataOutcome.Success(link),
          store,
          guestHasUserData,
          localAccess,
          DataOutcome.Success(signOutPending),
          fileExists,
      )

  private fun openA(
      offerMergeGuest: Boolean = false,
      access: DatasetAccess = DatasetAccess.Linked,
      guestClaimedByAnother: Boolean = false,
  ) = StartupSelection.OpenGoogle(datasetA, access, offerMergeGuest, guestClaimedByAnother)

  // ---- linked ------------------------------------------------------------------------------

  @Test
  fun `a linked account with its own record opens it linked`() {
    assertEquals(openA(), select(googleA, store(recordOf(datasetA), last = datasetA)))
  }

  @Test
  fun `a linked account with its own record is offered the merge only with guest data`() {
    assertEquals(
        openA(offerMergeGuest = true),
        select(googleA, store(recordOf(datasetA)), guestHasUserData = true),
    )
  }

  @Test
  fun `a linked account opens its own record whatever other accounts hold`() {
    val state = store(recordOf(datasetB), recordOf(datasetA), last = datasetB)

    assertEquals(openA(), select(googleA, state))
  }

  @Test
  fun `a linked account with a moved claim of its own is not offered the guest data again`() {
    assertEquals(
        openA(offerMergeGuest = false),
        select(googleA, store(recordOf(datasetA, GuestClaim.Moved)), guestHasUserData = true),
    )
  }

  @Test
  fun `a linked account with a diverged claim of its own is offered the merge`() {
    assertEquals(
        openA(offerMergeGuest = true),
        select(googleA, store(recordOf(datasetA, GuestClaim.Diverged)), guestHasUserData = true),
    )
  }

  @Test
  fun `a claim of another account suppresses the merge offer`() {
    GuestClaim.entries
        .filter { it != GuestClaim.None }
        .forEach { claim ->
          val state = store(recordOf(datasetA), recordOf(datasetB, claim))

          assertEquals(
              openA(offerMergeGuest = false, guestClaimedByAnother = true),
              select(googleA, state, true),
              "$claim",
          )
        }
  }

  @Test
  fun `another account's claim is explained only while the guest has user data`() {
    val state = store(recordOf(datasetA), recordOf(datasetB, GuestClaim.Diverged))

    assertEquals(openA(), select(googleA, state, guestHasUserData = false))
  }

  @Test
  fun `the explanation never applies to the claimant or without a claim`() {
    listOf(
            store(recordOf(datasetA, GuestClaim.Moved)),
            store(recordOf(datasetA, GuestClaim.Diverged)),
            store(recordOf(datasetA), recordOf(datasetB)),
        )
        .forEach { state ->
          assertEquals(
              false,
              (select(googleA, state, true) as StartupSelection.OpenGoogle).guestClaimedByAnother,
          )
        }
  }

  @Test
  fun `a linked account without its own record offers the association whatever else is stored`() {
    listOf(store(), store(recordOf(datasetB), last = datasetB), store(recordOf(datasetB)))
        .forEach { state ->
          listOf(false, true).forEach { guestData ->
            assertEquals(
                StartupSelection.OpenGuest(offerAssociation = true),
                select(googleA, state, guestHasUserData = guestData, localAccess = localAccessOn),
            )
          }
        }
  }

  @Test
  fun `a linked account whose file is gone reports that dataset`() {
    val state = store(recordOf(datasetA), recordOf(datasetB), last = datasetA)

    assertEquals(
        StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(datasetA)),
        select(googleA, state, fileExists = { it != datasetA }),
    )
  }

  @Test
  fun `another account's missing file does not block the linked account`() {
    val state = store(recordOf(datasetA), recordOf(datasetB))

    assertEquals(openA(), select(googleA, state, fileExists = { it != datasetB }))
  }

  @Test
  fun `the setting is ignored while linked`() {
    val state = store(recordOf(datasetA))
    val broken = DataOutcome.Failure(DataError.Local(IllegalStateException()))

    listOf(localAccessOn, localAccessOff, broken).forEach {
      assertEquals(openA(), select(googleA, state, localAccess = it))
    }
  }

  // ---- signed out --------------------------------------------------------------------------

  @Test
  fun `signed out with the setting on opens the last active account's dataset signed out`() {
    val state = store(recordOf(datasetA), recordOf(datasetB), last = datasetB)

    assertEquals(
        StartupSelection.OpenGoogle(datasetB, DatasetAccess.SignedOut, offerMergeGuest = false),
        select(AccountLink.Guest, state, guestHasUserData = true, localAccess = localAccessOn),
    )
  }

  @Test
  fun `signed out with the setting on and its file gone reports that dataset`() {
    val state = store(recordOf(datasetA), recordOf(datasetB), last = datasetB)

    assertEquals(
        StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(datasetB)),
        select(
            AccountLink.Guest,
            state,
            localAccess = localAccessOn,
            fileExists = { it != datasetB },
        ),
    )
  }

  @Test
  fun `signed out with the setting off opens the guest even when the file is gone`() {
    val state = store(recordOf(datasetA), last = datasetA)

    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Guest, state, localAccess = localAccessOff, fileExists = { false }),
    )
  }

  @Test
  fun `signed out opens the guest when no record is the last active`() {
    listOf(store(), store(recordOf(datasetA)), store(recordOf(datasetA), recordOf(datasetB)))
        .forEach { state ->
          assertEquals(
              StartupSelection.OpenGuest(offerAssociation = false),
              select(AccountLink.Guest, state, localAccess = localAccessOn),
          )
        }
  }

  @Test
  fun `a last active subject without a record opens the guest`() {
    val stale = DataOutcome.Success(RetainedState(listOf(recordOf(datasetB)), datasetA.subject))

    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Guest, stale, localAccess = localAccessOn),
    )
  }

  @Test
  fun `a setting read failure with a dataset that could open reports it`() {
    val error = DataError.Local(IllegalStateException())

    val selection =
        select(
            AccountLink.Guest,
            store(recordOf(datasetA), last = datasetA),
            localAccess = DataOutcome.Failure(error),
        )

    assertSame(error, assertIs<StartupSelection.GuestWithError>(selection).reason)
  }

  @Test
  fun `a setting read failure with nothing that could open leaves the guest`() {
    val error = DataOutcome.Failure(DataError.Local(IllegalStateException()))

    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Guest, store(recordOf(datasetA)), localAccess = error),
    )
  }

  @Test
  fun `undecided opens the guest without offers whatever is stored`() {
    listOf(store(), store(recordOf(datasetA), last = datasetA)).forEach { state ->
      listOf(false, true).forEach { guestData ->
        assertEquals(
            StartupSelection.OpenGuest(offerAssociation = false),
            select(
                AccountLink.Undecided,
                state,
                guestHasUserData = guestData,
                localAccess = localAccessOn,
            ),
        )
      }
    }
  }

  // ---- erase marker and owed sign-out ------------------------------------------------------

  private fun marked(dataset: Dataset.Google) = RetainedRecord(dataset, GuestClaim.None, null, true)

  @Test
  fun `a marked record of the linked account selects erase pending whatever else is stored`() {
    val state = store(marked(datasetA), recordOf(datasetB), last = datasetA)

    assertEquals(StartupSelection.ErasePending(datasetA), select(googleA, state, true))
    assertEquals(
        StartupSelection.ErasePending(datasetA),
        select(googleA, state, fileExists = { false }),
    )
  }

  @Test
  fun `signed out with the setting on and the last record marked selects erase pending`() {
    val state = store(marked(datasetA), last = datasetA)

    assertEquals(
        StartupSelection.ErasePending(datasetA),
        select(AccountLink.Guest, state, localAccess = localAccessOn),
    )
    assertEquals(
        StartupSelection.ErasePending(datasetA),
        select(AccountLink.Guest, state, localAccess = localAccessOn, fileExists = { false }),
    )
  }

  @Test
  fun `signed out with the setting off opens the guest even when the last record is marked`() {
    val state = store(marked(datasetA), last = datasetA)

    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Guest, state, localAccess = localAccessOff),
    )
  }

  @Test
  fun `undecided never selects erase pending`() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(AccountLink.Undecided, store(marked(datasetA), last = datasetA)),
    )
  }

  @Test
  fun `another account's marker never blocks the linked account`() {
    val state = store(marked(datasetA), recordOf(datasetB), last = datasetA)
    val linkedB = AccountLink.Google(GoogleAccount("subject-B", "b@example.com", null))

    assertEquals(
        StartupSelection.OpenGoogle(datasetB, DatasetAccess.Linked, false),
        select(linkedB, state),
    )
  }

  @Test
  fun `another account's marker leaves the association offer of a linked account without a record`() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = true),
        select(googleB, store(marked(datasetA), last = datasetA)),
    )
  }

  @Test
  fun `a record without the marker and without its file is unchanged`() {
    val state = store(recordOf(datasetA), last = datasetA)

    assertEquals(
        StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(datasetA)),
        select(googleA, state, fileExists = { false }),
    )
  }

  @Test
  fun `an owed sign-out of the linked account opens the guest and offers nothing`() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        select(googleA, store(), signOutPending = "subject-A"),
    )
  }

  @Test
  fun `an owed sign-out of another account does not override the linked one`() {
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = true),
        select(googleB, store(), signOutPending = "subject-A"),
    )
    assertEquals(
        StartupSelection.OpenGoogle(datasetB, DatasetAccess.Linked, false),
        select(googleB, store(recordOf(datasetB)), signOutPending = "subject-A"),
    )
  }

  @Test
  fun `a pending sign-out read failure opens the guest with the error`() {
    val error = DataError.Local(IllegalStateException())

    val selection =
        selectStartup(
            DataOutcome.Success(googleA),
            store(recordOf(datasetA)),
            false,
            localAccessOff,
            DataOutcome.Failure(error),
        ) {
          true
        }

    assertSame(error, assertIs<StartupSelection.GuestWithError>(selection).reason)
  }

  // ---- failures ----------------------------------------------------------------------------

  @Test
  fun `a link read failure opens the guest with the error`() {
    val error = DataError.Local(IllegalStateException())
    listOf(store(), store(recordOf(datasetA), last = datasetA)).forEach { state ->
      val selection =
          selectStartup(DataOutcome.Failure(error), state, true, localAccessOn, noSignOut) { true }

      assertSame(error, assertIs<StartupSelection.GuestWithError>(selection).reason)
    }
  }

  @Test
  fun `a store read failure opens the guest with the store error for every link`() {
    val error = DataError.Local(IllegalStateException())
    listOf(AccountLink.Undecided, AccountLink.Guest, googleA).forEach { link ->
      listOf(false, true).forEach { guestData ->
        val selection = select(link, DataOutcome.Failure(error), guestData, localAccessOn)

        assertEquals(
            StartupSelection.GuestWithError(DataError.RetainedStoreUnreadable(error)),
            selection,
        )
      }
    }
  }

  @Test
  fun `the link failure wins when both reads fail`() {
    val linkError = DataError.Local(IllegalStateException())
    val storeError = DataError.Local(IllegalStateException())

    val selection =
        selectStartup(
            DataOutcome.Failure(linkError),
            DataOutcome.Failure(storeError),
            false,
            localAccessOff,
            noSignOut,
        ) {
          true
        }

    assertSame(linkError, assertIs<StartupSelection.GuestWithError>(selection).reason)
  }

  @Test
  fun `the record for a subject never falls back to another account's`() {
    val state = RetainedState(listOf(recordOf(datasetA), recordOf(datasetB)), datasetB.subject)

    assertEquals(datasetA, state.recordFor("subject-A")?.dataset)
    assertEquals(null, state.recordFor("subject-C"))
    assertEquals(null, state.recordFor(null))
    assertEquals(null, RetainedState(listOf(recordOf(datasetB)), null).recordFor("subject-A"))
    assertEquals(datasetB, RetainedState(listOf(recordOf(datasetB)), null).recordFor(null)?.dataset)
  }
}
