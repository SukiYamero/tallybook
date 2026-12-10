package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.GUEST_ROW
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

/** The migration lock never traps the person: erasing the account is not a refused path. */
@OptIn(ExperimentalCoroutinesApi::class)
class MigrationLockEraseTest {
  private lateinit var directory: File
  private val beds = mutableListOf<ErasureBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("migration-lock-erase").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ErasureBed::close)
    directory.deleteRecursively()
  }

  @Test
  fun `the erase works online while the lock holds and releases the claim before it signs out`() =
      runTest {
        val bed =
            ErasureBed(
                this,
                directory,
                retainedOf(recordA(claim = GuestClaim.Moved)),
                newFakeDrive(),
            )
        beds += bed
        bed.seed(A_DATASET, A_ROW)
        bed.seed(Dataset.Guest, GUEST_ROW)
        bed.start()
        var claimAtSignOut: RetainedRecord? = null
        bed.fixture.links.signOutResult = {
          claimAtSignOut = bed.fixture.retained.current.claimed
          DataOutcome.Success(Unit)
        }

        assertEquals(
            SignOutResult.Refused(SignOutRefusal.MigrationPending),
            bed.transitions.signOut().await(),
        )
        assertEquals(0, bed.fixture.links.signOutCalls)

        assertEquals(ErasureOutcome.Erased, bed.erase())

        assertEquals(1, bed.fixture.links.signOutCalls)
        assertNull(claimAtSignOut, "the claim was still held when the erase signed out")
        assertNull(bed.recordOf(ACCOUNT_A))
        assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
      }
}
