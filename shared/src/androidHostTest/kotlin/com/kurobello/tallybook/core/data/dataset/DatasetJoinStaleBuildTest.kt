package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val GUEST_ROWS =
    GUEST_SEED_ROWS +
        GUEST_USER_ROWS +
        movimientoAggregate("mov-secret", ownStamp(9), descripcion = "secret-note")
private val GUEST_USER_KEYS: Set<AggregateKey> =
    (GUEST_USER_ROWS + movimientoAggregate("mov-secret", ownStamp(9))).mapTo(mutableSetOf()) {
      it.key
    }
private val ACCOUNT_A =
    Dataset.Google(DatasetId.parse("5e6f7a8b-9c0d")!!, subject = "account-a-subject")

/**
 * Account B's join build is `ready` and unrecorded (killed between steps 15 and 16), then account A
 * takes the guest data: guest data goes to exactly one account.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatasetJoinStaleBuildTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("join-stale-build").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `a stale build is rebuilt without guest rows once another account took the guest`() =
      runTest {
        val (bed, _) = killedAfterReady()
        bed.accountATakesGuest()
        val guest = bed.rowsOf(Dataset.Guest)

        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

        assertEquals(listOf<Dataset>(DRIVE_DATASET), bed.fixture.factory.deleted)
        val inB = bed.rowsOf(DRIVE_DATASET).mapTo(mutableSetOf()) { it.key }
        val inA = bed.rowsOf(ACCOUNT_A).mapTo(mutableSetOf()) { it.key }
        assertTrue(inB.none { it in GUEST_USER_KEYS }, "B's dataset holds guest rows")
        assertTrue(inB.any { it.id == "mov-drive" })
        assertTrue(inA.containsAll(GUEST_USER_KEYS))
        GUEST_USER_KEYS.forEach { key ->
          assertEquals(1, listOf(inB, inA).count { key in it }, "Copies of ${key.id}")
        }
        assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
        assertEquals(
            RetainedState(
                listOf(
                    RetainedRecord(ACCOUNT_A, GuestClaim.Moved),
                    RetainedRecord(DRIVE_DATASET, GuestClaim.None),
                ),
                lastActive = DRIVE_DATASET.subject,
            ),
            bed.fixture.retained.current,
        )
        assertTrue(bed.outbox(DRIVE_DATASET).none { it in GUEST_USER_KEYS })
        assertEquals(guest, bed.rowsOf(Dataset.Guest))
      }

  @Test
  fun `a stale build is rebuilt when the guest database is gone`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.fixture.factory.fileOf(Dataset.Guest).delete()

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(listOf<Dataset>(DRIVE_DATASET), bed.fixture.factory.deleted)
    assertTrue(bed.rowsOf(DRIVE_DATASET).none { it.key in GUEST_USER_KEYS })
    assertEquals(RetainedRecord(DRIVE_DATASET, GuestClaim.None), bed.record)
  }

  @Test
  fun `a stale build is adopted as before while the guest is still unclaimed`() = runTest {
    val (bed, _) = killedAfterReady()
    val built = bed.rowsOf(DRIVE_DATASET)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertTrue(bed.fixture.factory.deleted.isEmpty())
    assertEquals(built, bed.rowsOf(DRIVE_DATASET))
    assertEquals(RetainedRecord(DRIVE_DATASET, GuestClaim.Moved), bed.record)
  }

  @Test
  fun `a stale build is kept when a record names its dataset`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.accountATakesGuest(convergedFrom = DRIVE_DATASET.id)

    assertKept(bed)
  }

  @Test
  fun `a stale build is kept when another account owns it`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.fixture.factory.fileOf(DRIVE_DATASET).delete()
    bed.withDatabase(DRIVE_DATASET) { database ->
      database.transaction {
        with(SyncStateStore(database, Dispatchers.Unconfined)) {
          this@transaction.create("someone-else", AssociationState.Ready)
        }
      }
    }
    bed.accountATakesGuest()

    assertKept(bed)
  }

  @Test
  fun `a stale build is kept when it has a verified base`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.withDatabase(DRIVE_DATASET) { it.syncQueries.updateVerifiedBase("base-1") }
    bed.accountATakesGuest()

    assertKept(bed)
  }

  @Test
  fun `a stale build is kept when it has a staged file`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.withDatabase(DRIVE_DATASET) {
      it.syncQueries.updateStagedFile("file-2", "base", "sha", "md5", 1)
    }
    bed.accountATakesGuest()

    assertKept(bed)
  }

  @Test
  fun `a stale file that cannot be read is kept`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.accountATakesGuest()
    val file =
        bed.fixture.factory.fileOf(DRIVE_DATASET).apply { writeText("this is not a database") }

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals("this is not a database", file.readText())
    assertTrue(bed.fixture.factory.deleted.isEmpty())
    assertEquals(
        listOf<Class<*>>(JoinFailure.EarlierAttemptKept::class.java),
        bed.failures.failures
            .filter { it.first == DataOperation.DATASET_JOIN }
            .map { it.second::class.java },
    )
  }

  @Test
  fun `a stale build is kept when Drive now names another dataset`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.accountATakesGuest()
    bed.remote.listedOnly += listedFile("lower", dataset = "0000aaaa-0000")
    val before = bed.rowsOf(DRIVE_DATASET)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertTrue(bed.fixture.factory.deleted.isEmpty())
    assertEquals(before, bed.rowsOf(DRIVE_DATASET))
    assertNull(bed.record?.takeIf { it.dataset == DRIVE_DATASET })
  }

  @Test
  fun `startup recovery keeps and reports such a file once`() = runTest {
    val (bed, _) = killedAfterReady()
    bed.accountATakesGuest()

    bed.start()

    assertTrue(bed.fixture.factory.fileOf(DRIVE_DATASET).exists())
    assertTrue(bed.fixture.factory.deleted.isEmpty())
    assertEquals(listOf(OrphanKeepReason.NotBuilding), bed.orphanReports.reports.map { it.first })
  }

  /** A hard kill between steps 15 and 16, restarted: a ready file no record names. */
  private suspend fun TestScope.killedAfterReady(): Pair<JoinTestBed, JoinTestBed.Killed> {
    directory.mkdirs()
    val first = JoinTestBed(this, directory).also(beds::add).apply { drive.standardDataset() }
    first.guest(GUEST_ROWS)
    first.killAt(15)
    assertNull(first.association.join(DRIVE_DATASET.id).await())
    val killed = checkNotNull(first.killed)
    first.fixture.controller.close()
    return first.restart(killed.files, killed.record).also(beds::add) to killed
  }

  /** The join takes the path it takes without the rule: the file is neither deleted nor changed. */
  private suspend fun assertKept(bed: JoinTestBed) {
    val stateBefore = bed.syncState(DRIVE_DATASET)
    val before = bed.rowsOf(DRIVE_DATASET)

    bed.association.join(DRIVE_DATASET.id).await()

    assertTrue(bed.fixture.factory.deleted.isEmpty(), "The file was deleted")
    assertEquals(before, bed.rowsOf(DRIVE_DATASET))
    assertEquals(stateBefore, bed.syncState(DRIVE_DATASET))
  }

  /** What account A's move leaves: its dataset holds the guest rows and its record the claim. */
  private fun JoinTestBed.accountATakesGuest(convergedFrom: DatasetId? = null) {
    withDatabase(ACCOUNT_A) { database -> GUEST_ROWS.forEach { database.upsertAggregateRaw(it) } }
    fixture.retained.set(
        RetainedState(
            listOf(RetainedRecord(ACCOUNT_A, GuestClaim.Moved, convergedFrom)),
            lastActive = null,
        )
    )
  }
}
