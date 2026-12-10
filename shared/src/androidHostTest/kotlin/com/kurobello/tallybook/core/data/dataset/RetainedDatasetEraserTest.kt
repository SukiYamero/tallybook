package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.export.AndroidExportFiles
import com.kurobello.tallybook.core.data.export.AndroidLocalArtifacts
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopy
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private const val SUBJECT_A = "subject-a"
private const val SUBJECT_B = "subject-b"

private val A_DATASET = Dataset.Google(DatasetId.parse("aaaa0001-aaaa")!!, SUBJECT_A)
private val A_FORMER = Dataset.Google(DatasetId.parse("aaaa0002-aaaa")!!, SUBJECT_A)
private val B_DATASET = Dataset.Google(DatasetId.parse("bbbb0001-bbbb")!!, SUBJECT_B)
private val B_FORMER = Dataset.Google(DatasetId.parse("bbbb0002-bbbb")!!, SUBJECT_B)

private val A_ORPHAN = Dataset.Google(DatasetId.parse("aaaa0003-aaaa")!!, SUBJECT_A)
private val OTHERS_ORPHAN = Dataset.Google(DatasetId.parse("cccc0001-cccc")!!, SUBJECT_A)
private val NO_STATE_ORPHAN = Dataset.Google(DatasetId.parse("cccc0002-cccc")!!, SUBJECT_A)
private val UNREADABLE_ORPHAN = Dataset.Google(DatasetId.parse("cccc0003-cccc")!!, SUBJECT_A)

private val GUEST_ROW = movimientoAggregate("mov-guest", ownStamp(1))

private object EraserNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private class FailingCopies(private val delegate: ProtectedCopyStore) :
    ProtectedCopyStore by delegate {
  var failing = false

  override suspend fun deleteFor(
      subject: String,
      legacyDatasetIds: Set<DatasetId>,
  ): DataOutcome<Unit> =
      if (failing) DataOutcome.Failure(DataError.Local(IOException("copies")))
      else delegate.deleteFor(subject, legacyDatasetIds)
}

@OptIn(ExperimentalCoroutinesApi::class)
private class EraserWorld(
    test: TestScope,
    val bed: LocalDataBed,
    requireGoogleFile: Boolean = true,
) {
  val fixture = TransitionsFixture(test, bed.directory, requireGoogleFile = requireGoogleFile)
  val artifacts = FakeLocalArtifacts()
  val copies = FailingCopies(bed.protectedCopies)
  val gate = ErasureGate()
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  val storage = AssociationStorage(fixture.controller, fixture.factory, EraserNode, dispatcher)
  val eraser =
      RetainedDatasetEraser(fixture.controller, fixture.retained, storage, artifacts, copies, gate)

  val state: RetainedState
    get() = fixture.retained.current
}

@OptIn(ExperimentalCoroutinesApi::class)
class RetainedDatasetEraserTest {
  private lateinit var directory: File
  private lateinit var bed: LocalDataBed
  private val worlds = mutableListOf<EraserWorld>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("eraser").toFile()
    bed = LocalDataBed(directory)
  }

  @AfterTest
  fun tearDown() {
    worlds.forEach { it.fixture.close() }
    directory.deleteRecursively()
  }

  private val recordA = RetainedRecord(A_DATASET, GuestClaim.None, convergedFrom = A_FORMER.id)
  private val recordB = RetainedRecord(B_DATASET, GuestClaim.None, convergedFrom = B_FORMER.id)

  private fun TestScope.world(state: RetainedState): EraserWorld =
      EraserWorld(this, bed).also {
        it.fixture.retained.set(state)
        worlds += it
      }

  private fun TestScope.twoAccounts(): EraserWorld {
    listOf(A_DATASET, A_FORMER, B_DATASET, B_FORMER).forEach { bed.writeDatabase(it) }
    return world(RetainedState(listOf(recordA, recordB)))
  }

  private suspend fun saveCopies() {
    // The second copy of each account was taken on a dataset a convergence replaced later.
    bed.saveCopy(A_DATASET, Instant.parse("2026-03-04T05:06:07Z"))
    bed.saveCopy(A_FORMER, Instant.parse("2026-03-05T05:06:07Z"))
    bed.saveCopy(Dataset.Google(DatasetId.parse("aaaa0009-aaaa")!!, SUBJECT_A))
    bed.saveCopy(B_DATASET, Instant.parse("2026-03-04T05:06:07Z"))
    bed.saveCopy(B_FORMER, Instant.parse("2026-03-05T05:06:07Z"))
  }

  private val accountB = listOf(B_DATASET, B_FORMER)

  @Test
  fun `erasing one account removes its databases, leftover, copies and record and leaves the other untouched`() =
      runTest {
        val world = twoAccounts()
        saveCopies()
        val bBefore = bed.snapshot(SUBJECT_B, accountB)
        // Two databases with three sidecars each, and two copies.
        assertEquals(10, bBefore.size)

        world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

        assertFalse(bed.exists(A_DATASET))
        assertFalse(bed.exists(A_FORMER))
        LocalDataBed.SIDECARS.forEach {
          assertFalse(File(directory, "tallybook-${A_DATASET.id}.db$it").exists())
          assertFalse(File(directory, "tallybook-${A_FORMER.id}.db$it").exists())
        }
        assertTrue(bed.copiesOf(SUBJECT_A).isEmpty())
        assertNull(world.state.recordOf(SUBJECT_A))
        assertEquals(recordB, world.state.recordOf(SUBJECT_B))
        assertEquals(bBefore, bed.snapshot(SUBJECT_B, accountB))
        assertEquals(2, bed.copiesOf(SUBJECT_B).size)
        assertEquals(
            listOf<ExportOwner>(ExportOwner.Account(SUBJECT_A)),
            world.artifacts.clearedOwners,
        )
      }

  @Test
  fun `copies taken on a dataset a convergence replaced are still deleted by their owner tag`() =
      runTest {
        // The record names W now: its `convergedFrom` was cleared after the file went.
        val winner = Dataset.Google(DatasetId.parse("aaaa0010-aaaa")!!, SUBJECT_A)
        bed.writeDatabase(winner)
        bed.writeDatabase(B_DATASET)
        val world =
            world(
                RetainedState(
                    listOf(
                        RetainedRecord(winner, GuestClaim.None),
                        RetainedRecord(B_DATASET, GuestClaim.None),
                    )
                )
            )
        bed.saveCopy(A_DATASET)
        bed.saveCopy(B_DATASET)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
        )

        assertTrue(bed.copiesOf(SUBJECT_A).isEmpty())
        assertEquals(1, bed.copiesOf(SUBJECT_B).size)
        assertTrue(bed.exists(B_DATASET))
      }

  @Test
  fun `the retained scope leaves an orphan the account owns and the all-data scope deletes it`() =
      runTest {
        val world = twoAccounts()
        bed.writeDatabase(A_ORPHAN)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
        )

        assertTrue(bed.exists(A_ORPHAN))
        assertNull(world.state.recordOf(SUBJECT_A))

        world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

        assertFalse(bed.exists(A_ORPHAN))
      }

  @Test
  fun `an orphan is deleted only on proof that the erasing account owns it`() = runTest {
    val world = twoAccounts()
    bed.writeDatabase(A_ORPHAN, sidecars = false)
    bed.writeDatabase(OTHERS_ORPHAN, owner = SUBJECT_B, sidecars = false)
    bed.writeDatabase(NO_STATE_ORPHAN, association = null, sidecars = false)
    bed.databaseFile(UNREADABLE_ORPHAN).writeText("not a database")
    val kept = listOf(OTHERS_ORPHAN, NO_STATE_ORPHAN, UNREADABLE_ORPHAN)
    val before = kept.associateWith { bed.databaseFile(it).readBytes().toList() }

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

    assertFalse(bed.exists(A_ORPHAN))
    kept.forEach { assertEquals(before.getValue(it), bed.databaseFile(it).readBytes().toList()) }
  }

  @Test
  fun `a database another record names as its leftover is never an orphan of the account`() =
      runTest {
        // B's leftover file claims A as its owner: the record that names it wins.
        listOf(A_DATASET, B_DATASET).forEach { bed.writeDatabase(it) }
        bed.writeDatabase(B_FORMER, owner = SUBJECT_A)
        val world = world(RetainedState(listOf(recordA.copy(convergedFrom = null), recordB)))

        world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

        assertTrue(bed.exists(B_FORMER))
        assertEquals(recordB, world.state.recordOf(SUBJECT_B))
      }

  @Test
  fun `an erase of one account never deletes an orphan another account owns`() = runTest {
    val world = twoAccounts()
    bed.writeDatabase(A_ORPHAN, sidecars = false)
    val before = bed.databaseFile(A_ORPHAN).readBytes().toList()

    world.eraser.eraseLocal(SUBJECT_B, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

    assertEquals(before, bed.databaseFile(A_ORPHAN).readBytes().toList())
    assertNotNull(world.state.recordOf(SUBJECT_A))
    assertTrue(bed.exists(A_DATASET))
  }

  @Test
  fun `a pre-tag copy goes with the record that names its dataset and is kept otherwise`() =
      runTest {
        val world = twoAccounts()
        val named =
            File(
                bed.copiesDirectory.apply { mkdirs() },
                "${A_FORMER.id}-20260304T050607.tallybook.gz",
            )
        val foreign = File(bed.copiesDirectory, "${B_FORMER.id}-20260304T050607.tallybook.gz")
        val unknown = File(bed.copiesDirectory, "dddd0001-dddd-20260304T050607.tallybook.gz")
        listOf(named, foreign, unknown).forEach { it.writeText("x") }

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
        )

        assertFalse(named.exists())
        assertTrue(foreign.exists())
        assertTrue(unknown.exists())
      }

  @Test
  fun `the guest copy is deleted only when asked`() = runTest {
    val world = twoAccounts()
    seedGuest(world)
    val before = bed.databaseFile(Dataset.Guest).readBytes().toList()

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.RetainedDataset, ClearAuthority.LocalErase)

    assertEquals(before, bed.databaseFile(Dataset.Guest).readBytes().toList())
    assertTrue(Dataset.Guest !in world.fixture.factory.deleted)
  }

  @Test
  fun `with the guest copy and the guest open it closes, is deleted and opens again as a new epoch`() =
      runTest {
        val world = twoAccounts()
        seedGuest(world)
        val before =
            assertIs<DataOutcome.Success<DatasetSession>>(
                    world.fixture.controller.open(Dataset.Guest)
                )
                .data
        assertEquals(1, rowsOf(before).size)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
            alsoGuestCopy = true,
        )

        val after =
            checkNotNull((world.fixture.controller.active.value as? ActiveDataset.Open)).session
        assertEquals(Dataset.Guest, after.dataset)
        assertNotEquals(before.epoch, after.epoch)
        assertNotEquals(before.key, after.key)
        assertTrue(world.fixture.factory.driversOf(Dataset.Guest).first().isClosed)
        assertTrue(rowsOf(after).isEmpty())
        assertEquals(
            listOf<Dataset>(A_DATASET, A_FORMER, Dataset.Guest),
            world.fixture.factory.deleted,
        )
      }

  @Test
  fun `the guest copy is deleted without a reopen when the guest was not the open session`() =
      runTest {
        val world = twoAccounts()
        seedGuest(world)
        world.fixture.controller.open(A_DATASET)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
            alsoGuestCopy = true,
        )

        assertFalse(bed.exists(Dataset.Guest))
        assertEquals(ActiveDataset.None, world.fixture.controller.active.value)
      }

  @Test
  fun `erasing the guest copy with the account also clears the guest's exports`() = runTest {
    val world = twoAccounts()
    seedGuest(world)

    world.eraser.eraseLocal(
        SUBJECT_A,
        LocalEraseScope.RetainedDataset,
        ClearAuthority.LocalErase,
        alsoGuestCopy = true,
    )

    assertEquals(
        setOf<ExportOwner>(ExportOwner.Guest, ExportOwner.Account(SUBJECT_A)),
        world.artifacts.clearedOwners.toSet(),
    )
  }

  @Test
  fun `releasing a moved guest copy clears the guest's exports only when asked`() = runTest {
    bed.writeDatabase(A_DATASET)
    val world = world(RetainedState(listOf(RetainedRecord(A_DATASET, GuestClaim.Moved))))
    seedGuest(world)

    world.eraser.eraseGuestCopy(SUBJECT_A)
    assertEquals(emptyList(), world.artifacts.clearedOwners)

    world.fixture.retained.set(RetainedState(listOf(RetainedRecord(A_DATASET, GuestClaim.Moved))))
    world.eraser.eraseGuestCopy(SUBJECT_A, clearExports = true)
    world.eraser.eraseGuestCopy(SUBJECT_A, clearExports = true)

    assertEquals(listOf<ExportOwner>(ExportOwner.Guest), world.artifacts.clearedOwners)
  }

  @Test
  fun `the open dataset of the account is closed before its file is deleted`() = runTest {
    val world = twoAccounts()
    val session =
        assertIs<DataOutcome.Success<DatasetSession>>(world.fixture.controller.open(A_DATASET)).data

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.RetainedDataset, ClearAuthority.LocalErase)

    assertTrue(world.fixture.factory.driversOf(A_DATASET).single().isClosed)
    assertEquals(ActiveDataset.None, world.fixture.controller.active.value)
    assertEquals(A_DATASET, session.dataset)
  }

  @Test
  fun `another account's open session is left open`() = runTest {
    val world = twoAccounts()
    world.fixture.controller.open(B_DATASET)

    world.eraser.eraseLocal(
        SUBJECT_A,
        LocalEraseScope.RetainedDataset,
        ClearAuthority.LocalErase,
        alsoGuestCopy = false,
    )

    assertEquals(B_DATASET, world.fixture.openDataset())
  }

  @Test
  fun `running it again after a partial state finishes the work`() = runTest {
    val world = twoAccounts()
    saveCopies()
    val interrupted = IOException("killed between the files and the record")

    assertFailsWith<IOException> {
      world.eraser.eraseLocal(
          SUBJECT_A,
          LocalEraseScope.AllGoogleData,
          ClearAuthority.LocalErase,
          afterFile = { throw interrupted },
      )
    }

    assertFalse(bed.exists(A_DATASET))
    assertTrue(bed.copiesOf(SUBJECT_A).isEmpty())
    assertNotNull(world.state.recordOf(SUBJECT_A))

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)
    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

    assertNull(world.state.recordOf(SUBJECT_A))
    assertEquals(recordB, world.state.recordOf(SUBJECT_B))
  }

  @Test
  fun `a failing database delete throws and keeps the record, and the retry succeeds`() = runTest {
    val world = twoAccounts()
    world.fixture.factory.failDeletes = true

    assertFailsWith<IOException> {
      world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)
    }

    assertNotNull(world.state.recordOf(SUBJECT_A))

    world.fixture.factory.failDeletes = false
    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

    assertNull(world.state.recordOf(SUBJECT_A))
    assertFalse(bed.exists(A_DATASET))
  }

  @Test
  fun `a failing protected copy delete throws and keeps the record, and the retry succeeds`() =
      runTest {
        val world = twoAccounts()
        saveCopies()
        world.copies.failing = true

        assertFailsWith<DataError.Local> {
          world.eraser.eraseLocal(
              SUBJECT_A,
              LocalEraseScope.AllGoogleData,
              ClearAuthority.LocalErase,
          )
        }

        assertNotNull(world.state.recordOf(SUBJECT_A))
        assertEquals(3, bed.copiesOf(SUBJECT_A).size)

        world.copies.failing = false
        world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

        assertNull(world.state.recordOf(SUBJECT_A))
        assertTrue(bed.copiesOf(SUBJECT_A).isEmpty())
      }

  @Test
  fun `erasing one account deletes its export and leaves the guest's and another account's`() =
      runTest {
        val world = twoAccounts()
        val exports = directory.resolve("exports")
        val files = AndroidExportFiles(exports)
        val guestExport = files.write(ExportOwner.Guest, "tallybook-guest.csv", "g")
        val aExport = files.write(ExportOwner.Account(SUBJECT_A), "tallybook-a.csv", "a")
        val bExport = files.write(ExportOwner.Account(SUBJECT_B), "tallybook-b.csv", "b")
        val eraser =
            RetainedDatasetEraser(
                world.fixture.controller,
                world.fixture.retained,
                world.storage,
                AndroidLocalArtifacts(exports, Dispatchers.Unconfined),
                world.copies,
                world.gate,
            )

        eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)

        assertFalse(aExport.exists())
        assertEquals("g", guestExport.readText())
        assertEquals("b", bExport.readText())
      }

  @Test
  fun `a failing export clear does not stop the rest`() = runTest {
    val world = twoAccounts()
    world.artifacts.failing = true

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.RetainedDataset, ClearAuthority.LocalErase)

    assertEquals(1, world.artifacts.clears)
    assertNull(world.state.recordOf(SUBJECT_A))
    assertFalse(bed.exists(A_DATASET))
  }

  @Test
  fun `an erase with no record deletes no database and still clears the copies of the account`() =
      runTest {
        val world = world(RetainedState(listOf(recordB)))
        bed.writeDatabase(B_DATASET)
        bed.saveCopy(A_DATASET)
        bed.saveCopy(B_DATASET)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.RetainedDataset,
            ClearAuthority.LocalErase,
        )

        assertTrue(bed.copiesOf(SUBJECT_A).isEmpty())
        assertEquals(1, bed.copiesOf(SUBJECT_B).size)
        assertTrue(bed.exists(B_DATASET))
        assertEquals(listOf(recordB), world.state.records)
      }

  @Test
  fun `a failed read of the store deletes nothing`() = runTest {
    val world = twoAccounts()
    saveCopies()
    world.fixture.retained.failReads(DataError.Local(IOException("store")))

    assertFailsWith<DataError.Local> {
      world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.AllGoogleData, ClearAuthority.LocalErase)
    }

    assertTrue(bed.exists(A_DATASET))
    assertEquals(3, bed.copiesOf(SUBJECT_A).size)
  }

  @Test
  fun `the copies listing reads back what an erase leaves for another account`() = runTest {
    twoAccounts()
        .eraser
        .eraseLocal(SUBJECT_A, LocalEraseScope.RetainedDataset, ClearAuthority.LocalErase)
    bed.saveCopy(B_DATASET)

    val listed = (bed.protectedCopies.list() as DataOutcome.Success).data

    assertEquals(
        listOf<ProtectedCopy>(
            ProtectedCopy.Owned(
                ProtectedCopyName.ownerTag(SUBJECT_B),
                B_DATASET.id,
                LocalDataBed.AT,
            )
        ),
        listed,
    )
  }

  @Test
  fun `a marked record is erased only with the completed erasure and nothing changes otherwise`() =
      runTest {
        val world = twoAccounts()
        saveCopies()
        val marked = recordA.copy(googleErasePending = TEST_ERASE_PLAN)
        world.fixture.retained.set(RetainedState(listOf(marked, recordB)))
        val before = bed.snapshot(SUBJECT_A, listOf(A_DATASET, A_FORMER))

        assertFailsWith<DataError.ErasePendingException> {
          world.eraser.eraseLocal(
              SUBJECT_A,
              LocalEraseScope.AllGoogleData,
              ClearAuthority.LocalErase,
          )
        }

        assertEquals(before, bed.snapshot(SUBJECT_A, listOf(A_DATASET, A_FORMER)))
        assertEquals(listOf(marked, recordB), world.state.records)
        assertEquals(0, world.artifacts.clears)
        assertTrue(world.fixture.factory.deleted.isEmpty())
      }

  @Test
  fun `the completed erasure removes the marked record, owes the sign-out and releases the gate`() =
      runTest {
        val world = twoAccounts()
        saveCopies()
        world.fixture.retained.set(
            RetainedState(listOf(recordA.copy(googleErasePending = TEST_ERASE_PLAN), recordB))
        )
        world.gate.hold(SUBJECT_A)
        world.gate.hold(SUBJECT_B)
        val bBefore = bed.snapshot(SUBJECT_B, accountB)

        world.eraser.eraseLocal(
            SUBJECT_A,
            LocalEraseScope.AllGoogleData,
            ClearAuthority.ErasureCompleted,
        )

        assertNull(world.state.recordOf(SUBJECT_A))
        assertEquals(recordB, world.state.recordOf(SUBJECT_B))
        assertEquals(SUBJECT_A, world.fixture.retained.signOutOwed)
        assertFalse(world.gate.isHeld(SUBJECT_A))
        assertTrue(world.gate.isHeld(SUBJECT_B))
        assertEquals(bBefore, bed.snapshot(SUBJECT_B, accountB))
      }

  @Test
  fun `a local erase neither releases the gate nor owes a sign-out`() = runTest {
    val world = twoAccounts()
    world.gate.hold(SUBJECT_A)

    world.eraser.eraseLocal(SUBJECT_A, LocalEraseScope.RetainedDataset, ClearAuthority.LocalErase)

    assertTrue(world.gate.isHeld(SUBJECT_A))
    assertNull(world.fixture.retained.signOutOwed)
  }

  private fun seedGuest(world: EraserWorld) {
    val driver = world.fixture.factory.createDriver(Dataset.Guest)
    try {
      TallybookDatabase(driver).upsertAggregateRaw(GUEST_ROW)
    } finally {
      driver.close()
    }
  }

  private fun rowsOf(session: DatasetSession) =
      session.scope.get<TallybookDatabase>().selectAllAggregates()
}
