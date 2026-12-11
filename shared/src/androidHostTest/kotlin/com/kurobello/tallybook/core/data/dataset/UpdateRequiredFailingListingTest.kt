package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val SUBJECT = DRIVE_DATASET.subject
private const val LATE_CHANGE = "change-late"

/**
 * The files a stuck join remembers are those of the listing whose apply found them unreadable,
 * which is a later one than the listing the target was chosen from when the newer device wrote in
 * between.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateRequiredFailingListingTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val rigs = mutableListOf<UpdateRequiredLedgerRig>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("update-required-failing-listing").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    rigs.forEach { it.close() }
    directory.deleteRecursively()
  }

  @Test
  fun `a join remembers the files of the listing that failed, not of the first one`() = runTest {
    val rig = UpdateRequiredLedgerRig(directory, this).also(rigs::add)
    val ledger = rig.ledger()
    val bed =
        bed(ledger).apply {
          newerAppWriter(remote).newerSchemaDataset()
          guest(GUEST_SEED_ROWS + GUEST_USER_ROWS)
        }
    var lists = 0
    bed.remote.onList = {
      if (++lists == 2) {
        newerAppWriter(bed.remote)
            .newerSchemaChange(LATE_CHANGE, movimientoAggregate("mov-late", foreignStamp(40)))
      }
    }

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    val first = targetFiles(DRIVE_BASE, bases = setOf(DRIVE_BASE))
    val failing = targetFiles(DRIVE_BASE, LATE_CHANGE, bases = setOf(DRIVE_BASE))
    assertEquals(2, lists)
    assertTrue(rig.has(SUBJECT))
    assertTrue(ledger.isRemembered(SUBJECT, DRIVE_DATASET.id, failing))
    assertFalse(
        ledger.isRemembered(SUBJECT, DRIVE_DATASET.id, first),
        "the entry names only the first listing's files",
    )
  }

  private fun TestScope.bed(ledger: UpdateRequiredLedger): JoinTestBed =
      JoinTestBed(this, directory, stuckJoins = ledger).also(beds::add)
}
