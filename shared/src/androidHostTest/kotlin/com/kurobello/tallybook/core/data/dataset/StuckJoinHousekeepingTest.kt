package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val SUBJECT = DRIVE_DATASET.subject
private val FILES = targetFiles("base-old", bases = setOf("base-old"))
private val GUEST_WITH_DATA = GUEST_SEED_ROWS + GUEST_USER_ROWS

/**
 * Where else an entry of the linked account is dropped or never written: a join whose account is
 * gone, an inspection that finds Drive empty, and a dataset created or moved for the account.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StuckJoinHousekeepingTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val rigs = mutableListOf<UpdateRequiredLedgerRig>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("stuck-join-housekeeping").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    rigs.forEach { it.close() }
    directory.deleteRecursively()
  }

  @Test
  fun `a join refused after the link left the account writes no entry`() = runTest {
    val rig = rig()
    val bed = bed(rig).apply { newerAppWriter(remote).newerSchemaDataset() }
    bed.guest(GUEST_WITH_DATA)
    // The link moves once the join holds its token, as a sign-out in another window could.
    bed.remote.onDownload = {
      bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    }
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertFalse(rig.has(SUBJECT))
  }

  @Test
  fun `a join refused while the account is linked writes the entry`() = runTest {
    val rig = rig()
    val bed = bed(rig).apply { newerAppWriter(remote).newerSchemaDataset() }
    bed.guest(GUEST_WITH_DATA)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertTrue(rig.has(SUBJECT))
  }

  @Test
  fun `an inspection that finds Drive empty drops the entry`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DRIVE_DATASET.id, FILES)
    val bed = bed(rig)
    bed.guest(GUEST_WITH_DATA)

    assertIs<AssociationInspection.Offer>(bed.association.inspect())

    assertFalse(rig.has(SUBJECT))
  }

  @Test
  fun `creating the dataset of the account drops the entry`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DRIVE_DATASET.id, FILES)
    val bed = bed(rig)
    bed.guest(GUEST_SEED_ROWS)

    assertNotNull(bed.association.createFromSeeds().await())

    assertFalse(rig.has(SUBJECT))
  }

  @Test
  fun `moving the guest data into the account drops the entry`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DRIVE_DATASET.id, FILES)
    val bed = bed(rig)
    bed.guest(GUEST_WITH_DATA)

    assertNotNull(bed.association.move().await())

    assertFalse(rig.has(SUBJECT))
  }

  private fun TestScope.bed(rig: UpdateRequiredLedgerRig): JoinTestBed =
      JoinTestBed(this, directory, stuckJoins = rig.ledger()).also(beds::add)

  private fun TestScope.rig(): UpdateRequiredLedgerRig =
      rigs.firstOrNull() ?: UpdateRequiredLedgerRig(directory, this).also(rigs::add)
}
