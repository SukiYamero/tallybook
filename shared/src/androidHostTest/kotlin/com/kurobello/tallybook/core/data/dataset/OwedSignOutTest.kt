package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")

private class Failures : DataFailureReporter {
  val operations = mutableListOf<DataOperation>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    operations += operation
  }
}

class OwedSignOutTest {
  private val retained = FakeRetainedDatasetRepository()
  private val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
  private val failures = Failures()
  private val owed = OwedSignOut(retained, links, failures)

  @Test
  fun `nothing owed signs nobody out`() = runTest {
    assertEquals(OwedSignOutOutcome.NothingOwed, owed.finish())

    assertEquals(0, links.signOutCalls)
    assertEquals(
        AccountLink.Google(TEST_GOOGLE_ACCOUNT),
        (links.state.value as DataOutcome.Success).data,
    )
  }

  @Test
  fun `a link that is still the owing account's is signed out and the flag is cleared`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject

    assertEquals(OwedSignOutOutcome.SignedOut, owed.finish())

    assertEquals(DataOutcome.Success(AccountLink.Undecided), links.state.value)
    assertNull(retained.signOutOwed)
  }

  @Test
  fun `the checkpoint hook runs after the sign-out and before the flag is cleared`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
    val seen = mutableListOf<String>()

    owed.finish {
      seen += "link=${(links.state.value as DataOutcome.Success).data}"
      seen += "flag=${retained.signOutOwed}"
    }

    assertEquals(listOf("link=Undecided", "flag=${TEST_GOOGLE_ACCOUNT.subject}"), seen)
    assertNull(retained.signOutOwed)
  }

  @Test
  fun `a link on another account is never signed out and the stale flag is cleared`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
    links.state.value = DataOutcome.Success(AccountLink.Google(ACCOUNT_B))
    var hooked = false

    val outcome = owed.finish { hooked = true }

    assertEquals(OwedSignOutOutcome.StaleFlagCleared, outcome)
    assertEquals(0, links.signOutCalls)
    assertEquals(false, hooked)
    assertNull(retained.signOutOwed)
    assertEquals(AccountLink.Google(ACCOUNT_B), (links.state.value as DataOutcome.Success).data)
  }

  @Test
  fun `a guest or undecided link makes the flag stale`() = runTest {
    listOf(AccountLink.Guest, AccountLink.Undecided).forEach { link ->
      retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
      links.state.value = DataOutcome.Success(link)

      assertEquals(OwedSignOutOutcome.StaleFlagCleared, owed.finish(), "$link")
      assertNull(retained.signOutOwed)
    }
    assertEquals(0, links.signOutCalls)
  }

  @Test
  fun `a failed sign-out keeps the flag and never throws`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
    links.signOutResult = { DataOutcome.Failure(DataError.Local(IOException("link"))) }
    var hooked = false

    assertEquals(OwedSignOutOutcome.SignOutFailed, owed.finish { hooked = true })

    assertEquals(TEST_GOOGLE_ACCOUNT.subject, retained.signOutOwed)
    assertEquals(false, hooked)
    assertEquals(
        AccountLink.Google(TEST_GOOGLE_ACCOUNT),
        (links.state.value as DataOutcome.Success).data,
    )
  }

  @Test
  fun `a signing out that throws keeps the flag and is reported`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
    links.signOutResult = { throw IllegalStateException("link") }

    assertEquals(OwedSignOutOutcome.SignOutFailed, owed.finish())

    assertEquals(TEST_GOOGLE_ACCOUNT.subject, retained.signOutOwed)
    assertEquals(listOf(DataOperation.ACCOUNT_LINK_CLEAR), failures.operations)
  }

  @Test
  fun `an unreadable flag or link does nothing and keeps the flag`() = runTest {
    retained.failSignOutPendingReads(DataError.Local(IOException("flag")))
    assertEquals(OwedSignOutOutcome.Unreadable, owed.finish())

    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject
    links.state.value = DataOutcome.Failure(DataError.Local(IOException("link")))
    assertEquals(OwedSignOutOutcome.Unreadable, owed.finish())

    assertEquals(0, links.signOutCalls)
    assertEquals(TEST_GOOGLE_ACCOUNT.subject, retained.signOutOwed)
  }

  @Test
  fun `a hook that dies propagates the death and one that fails is contained`() = runTest {
    retained.signOutOwed = TEST_GOOGLE_ACCOUNT.subject

    assertFailsWith<CancellationException> { owed.finish { throw CancellationException("killed") } }
    assertEquals(TEST_GOOGLE_ACCOUNT.subject, retained.signOutOwed)

    links.state.value = DataOutcome.Success(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    assertEquals(OwedSignOutOutcome.SignOutFailed, owed.finish { throw IOException("hook") })
  }
}
