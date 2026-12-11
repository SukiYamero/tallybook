package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.CuentaRepositoryImpl
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.OLD_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.listingInput
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.oldStamp
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.analyze
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val CONVERGE_STEPS = AssociationSteps.CONVERGE.toList()

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("converge").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `the lower dataset wins whichever device holds it and only the other converges`() = runTest {
    for (aHoldsLower in listOf(true, false)) {
      val remote = AuditedRemote()
      val (lowerIds, higherIds) = fixedId(LOWER_ID) to fixedId(HIGHER_ID)
      val a = bed("a-$aHoldsLower", remote, if (aHoldsLower) lowerIds else higherIds)
      val b = bed("b-$aHoldsLower", remote, if (aHoldsLower) higherIds else lowerIds)
      val (holder, loser) = if (aHoldsLower) a to b else b to a
      holder.associate(winnerRows() + GUEST_SEED_ROWS)
      holder.publishBase("base-holder")
      val loserDataset = loser.associate(loserRows())
      loser.publishBase("base-loser")
      val holderRecord = holder.record
      val holderRows = holder.rowsOf(googleOf(LOWER_ID))
      val loserRowsBefore = loser.rowsOf(loserDataset).movable()

      assertNotNull(holder.convergence.converge(HIGHER_ID).await())
      assertEquals(
          emptyList(),
          holder.reachedSteps.filter { it in CONVERGE_STEPS },
          "The device on the lower dataset never converges",
      )
      assertEquals(holderRecord, holder.record)
      assertEquals(googleOf(LOWER_ID), holder.fixture.openDataset())
      assertEquals(holderRows, holder.rowsOf(googleOf(LOWER_ID)))

      assertNotNull(loser.convergence.converge(LOWER_ID).await())

      val winner = googleOf(LOWER_ID)
      assertEquals(winner, loser.fixture.openDataset())
      assertEquals(RetainedRecord(winner, guestClaim = GuestClaim.Moved), loser.record)
      assertEquals(listOf(LOWER_ID.value), loser.googleFiles())
      assertEquals(CONVERGE_STEPS, loser.reachedSteps.filter { it in CONVERGE_STEPS })
      val expected =
          SyncMerge.merge(
                  holderRows.associateBy { it.key },
                  loserRowsBefore.asSequence(),
              )
              .aggregates
      assertEquals(expected, loser.rowsOf(winner).associateBy { it.key })
      loser.fixture.controller.close()
      holder.fixture.controller.close()
    }
  }

  @Test
  fun `the loser ends on the winner with both sides' rows and the later stamp of a row both edited`() =
      runTest {
        val bed = bed()
        bed.winnerOnDrive()
        val loser = bed.associate(loserRows())
        bed.publishBase(LOSER_BASE)
        val before = bed.rowsOf(loser).movable()

        assertNotNull(bed.convergence.converge(LOWER_ID).await())

        val winner = googleOf(LOWER_ID)
        val rows = bed.rowsOf(winner).associateBy { it.key.id }
        assertEquals("loser", rows.getValue("mov-both").root.descriptionOf())
        assertEquals("winner", rows.getValue("mov-winner-wins").root.descriptionOf())
        assertTrue(before.all { it.key.id in rows } && "mov-winner" in rows && "mov-change" in rows)
        assertEquals(winner, bed.fixture.openDataset())
        assertEquals(RetainedRecord(winner, guestClaim = GuestClaim.Moved), bed.record)
        assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
        assertFalse(bed.fixture.factory.fileOf(loser).exists(), "The loser's file is deleted")
        assertTrue(
            bed.fixture.factory.fileOf(Dataset.Guest).exists(),
            "The guest waits to be erased",
        )
        assertEquals(CONVERGE_STEPS, bed.reachedSteps.filter { it in CONVERGE_STEPS })
        assertEquals(SyncBreadcrumb.Converge, bed.harness.telemetry.crumbs.first())
        assertEquals(emptyList(), bed.failures.failures)
        assertEquals(emptyList(), bed.remote.deleted, "Nothing is deleted from Drive here")
        val state = checkNotNull(bed.syncState(winner))
        assertEquals(AssociationState.Ready, state.association)
        assertTrue(state.hasBase)
        assertEquals(listOf(WINNER_BASE), state.lastKnownBases)
        assertNull(state.verifiedBaseFileId)
      }

  @Test
  fun `three datasets converge into the lowest, whichever one was requested`() = runTest {
    val bed = bed()
    bed.winnerOnDrive()
    winnerWriter(bed.remote, MIDDLE_ID)
        .base("base-middle", listOf(movimientoAggregate("mov-mid", foreignStamp(12))))
    bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)

    assertNotNull(bed.convergence.converge(MIDDLE_ID).await())

    assertEquals(googleOf(LOWER_ID), bed.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
    assertFalse(bed.rowsOf(googleOf(LOWER_ID)).any { it.key.id == "mov-mid" })
  }

  @Test
  fun `rows of the loser stamped by an old installation or a third device are in the first change file`() =
      runTest {
        val bed = bed()
        bed.winnerOnDrive()
        val oldRows =
            listOf(
                movimientoAggregate("mov-old-1", oldStamp(40), descripcion = "old"),
                movimientoAggregate("mov-old-2", oldStamp(41), descripcion = "old"),
            )
        val thirdDevice = movimientoAggregate("mov-third", foreignStamp(45), descripcion = "third")
        bed.associate(loserRows() + oldRows)
        bed.receiveChange("change-third", node = FOREIGN_NODE, thirdDevice)
        bed.publishBase(LOSER_BASE)
        assertTrue(oldRows.all { it.stamp.value.endsWith(OLD_NODE) })

        assertNotNull(bed.convergence.converge(LOWER_ID).await())

        val winner = googleOf(LOWER_ID)
        val outbox = bed.outbox(winner)
        assertTrue(oldRows.all { it.key in outbox }, "An old-node row waits to be published")
        assertTrue(thirdDevice.key in outbox, "A third device's row of the loser waits too")
        val published = bed.publishPending().associateBy { it.key }
        assertTrue((oldRows + thirdDevice).all { published[it.key] == it })
        assertEquals(emptySet(), bed.outbox(winner))
        val held = bed.rowsOf(winner).associateBy { it.key }
        assertTrue((oldRows + thirdDevice).all { held[it.key] == it })
      }

  @Test
  fun `a duplicate presupuesto across the two datasets is repaired before the winner opens`() =
      runTest {
        val bed = bed()
        bed.winnerOnDrive(extra = listOf(budget("bud-winner", foreignStamp(15))))
        bed.associate(loserRows() + budget("bud-loser", ownStamp(20)))
        bed.publishBase(LOSER_BASE)
        var openedWith: List<SyncAggregate>? = null
        bed.harness.atCheckpoint = {
          if (it == SyncCheckpoint.AssociationStep(25)) {
            openedWith = bed.rowsOf(googleOf(LOWER_ID))
          }
        }

        assertNotNull(bed.convergence.converge(LOWER_ID).await())

        val repaired = checkNotNull(openedWith)
        val budgets = repaired.map { it.root }.filterIsInstance<PresupuestoRow>()
        assertEquals(listOf("bud-loser"), budgets.filter { it.deletedAt == null }.map { it.id })
        assertEquals(2, budgets.size)
        assertTrue(
            AggregateKey("presupuesto", "bud-winner") in bed.outbox(googleOf(LOWER_ID)),
            "The repair is published",
        )
      }

  @Test
  fun `the former files are in the applied set and listed as absorbed`() = runTest {
    val bed = bed()
    bed.winnerOnDrive()
    val loser = bed.associate(loserRows())
    bed.receiveChange(
        "change-third",
        FOREIGN_NODE,
        movimientoAggregate("mov-third", foreignStamp(45)),
    )
    bed.publishBase(LOSER_BASE)

    assertNotNull(bed.convergence.converge(LOWER_ID).await())

    val winner = googleOf(LOWER_ID)
    val applied =
        bed.withDatabase(winner) { SyncStateStore(it, Dispatchers.Unconfined).appliedFiles() }
    assertEquals(
        mapOf(
            WINNER_BASE to SyncFileKind.Base,
            WINNER_CHANGE to SyncFileKind.Change,
            LOSER_BASE to SyncFileKind.Base,
            "change-third" to SyncFileKind.Change,
        ),
        applied,
    )
    val decision =
        bed.withDatabase(winner) { database ->
          val state = SyncStateStore(database, Dispatchers.Unconfined)
          analyze(state.listingInput(bed.remote.listedFiles(), winner.id))
        }
    val ready = assertIs<ListingDecision.Ready>(decision)
    assertEquals(setOf(LOSER_BASE, "change-third"), ready.absorbed.map { it.fileId }.toSet())
    assertTrue(ready.absorbed.all { it.datasetId == loser.id })
    assertEquals(listOf(WINNER_BASE), ready.currentBases)
  }

  @Test
  fun `the first cycle of the winner publishes the moved rows in one change file`() = runTest {
    val bed = bed()
    bed.winnerOnDrive()
    bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)
    val winner = googleOf(LOWER_ID)
    assertNotNull(bed.convergence.converge(LOWER_ID).await())
    val waiting = bed.outbox(winner)
    assertTrue(waiting.isNotEmpty())

    val published = bed.publishPending()

    assertEquals(waiting, published.map { it.key }.toSet())
    assertEquals(emptySet(), bed.outbox(winner))
    val state = checkNotNull(bed.syncState(winner))
    assertNull(state.staged)
    assertTrue(state.hasBase)
  }

  @Test
  fun `the guest erase waits for the moved rows to be acknowledged and then erases the guest once`() =
      runTest {
        val bed = bed()
        bed.winnerOnDrive()
        bed.associate(loserRows())
        bed.publishBase(LOSER_BASE)
        assertNotNull(bed.convergence.converge(LOWER_ID).await())
        val guestFile = bed.fixture.factory.fileOf(Dataset.Guest)

        bed.eraser.eraseIfBackedUp()
        assertTrue(guestFile.exists(), "The guest was erased before its rows were published")
        bed.publishPending()
        bed.eraser.eraseIfBackedUp()

        assertFalse(guestFile.exists())
        assertEquals(
            RetainedRecord(googleOf(LOWER_ID), guestClaim = GuestClaim.None),
            bed.record,
        )
      }

  @Test
  fun `a moved cuenta keeps its currency and type locked in the winner`() = runTest {
    val bed = bed()
    bed.winnerOnDrive()
    bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)
    assertNotNull(bed.convergence.converge(LOWER_ID).await())
    val scope = (bed.fixture.controller.active.value as ActiveDataset.Open).session.scope
    val repository =
        CuentaRepositoryImpl(
            database = scope.get(),
            dispatcher = Dispatchers.Unconfined,
            idGenerator = IdGenerator { "unused" },
            clock = Clock.System,
            changeClock = bed.clock,
            locksCurrencyAndType = scope.get<Dataset>() is Dataset.Google,
        )

    assertEquals(
        DataOutcome.Success(CuentaWrite.CurrencyLocked),
        repository.update(
            "cue-a",
            CuentaDraft(
                "cue-a",
                TipoCuenta.EFECTIVO,
                Money(0, Moneda.USD),
                null,
                CategoryTint.EMERALD,
            ),
        ),
    )
  }

  @Test
  fun `a request whose lower dataset is gone does nothing`() = runTest {
    val bed = bed()
    val loser = bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)
    val rows = bed.rowsOf(loser)

    assertNotNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(loser, bed.fixture.openDataset())
    assertEquals(loser, checkNotNull(bed.record).dataset)
    assertEquals(rows, bed.rowsOf(loser))
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
    assertEquals(emptyList(), bed.reachedSteps.filter { it in CONVERGE_STEPS })
    assertEquals(emptyList(), bed.failures.failures)
  }

  @Test
  fun `a request while the guest is open never opens a signed-out account's dataset`() = runTest {
    val bed = bed()
    val other = Dataset.Google(DatasetId.parse("0b0b0b0b-0001")!!, "subject-B")
    val former = DatasetId.parse("0b0b0b0b-0002")!!
    val record = RetainedRecord(other, GuestClaim.None, convergedFrom = former)
    LocalDataBed(bed.directory).writeDatabase(other)
    bed.fixture.retained.set(record)
    assertIs<DataOutcome.Success<*>>(bed.fixture.controller.open(Dataset.Guest))

    assertNotNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(record, bed.fixture.retained.current.recordOf(other.subject))
    assertEquals(emptyList(), bed.failures.failures)
  }

  @Test
  fun `a request that is not lower than the open dataset does nothing`() = runTest {
    val bed = bed()
    bed.winnerOnDrive()
    val loser = bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)

    assertNotNull(bed.convergence.converge(HIGHER_ID).await())
    assertNotNull(bed.convergence.converge(DatasetId.parse("ffffffff-0003")!!).await())

    assertEquals(loser, bed.fixture.openDataset())
    assertEquals(emptyList(), bed.reachedSteps.filter { it in CONVERGE_STEPS })
  }

  @Test
  fun `a stale ready file of an earlier attempt is rebuilt from the loser, which changed since`() =
      runTest {
        val bed = bed()
        bed.winnerOnDrive()
        val loser = bed.associate(loserRows())
        bed.publishBase(LOSER_BASE)
        bed.killAt(25)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        val restarted = bed.restart(killed.files, killed.record)
        beds += restarted
        restarted.start()
        assertEquals(loser, restarted.fixture.openDataset())
        val edited = movimientoAggregate("mov-after-kill", ownStamp(70), descripcion = "after")
        restarted.sessionDatabase().upsertAggregateRaw(edited)

        assertNotNull(restarted.convergence.converge(LOWER_ID).await())

        val held = restarted.rowsOf(googleOf(LOWER_ID)).associateBy { it.key }
        assertEquals(edited, held[edited.key], "A row edited after the kill is not lost")
        assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
      }

  // Helpers.

  private fun budget(id: String, stamp: String): SyncAggregate = presupuestoAggregate(id, stamp)

  private fun SyncRoot.descriptionOf(): String? = (this as MovimientoRow).descripcion

  private fun JoinTestBed.winnerOnDrive(extra: List<SyncAggregate> = emptyList()) {
    winnerWriter(remote).apply {
      base(WINNER_BASE, winnerRows() + extra)
      change(WINNER_CHANGE, movimientoAggregate("mov-change", foreignStamp(30)))
    }
  }

  private fun TestScope.bed(
      name: String = "device",
      remote: AuditedRemote = AuditedRemote(),
      ids: DatasetIdFactory = fixedId(HIGHER_ID),
  ): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = remote, ids = ids).also(beds::add)
  }

  private companion object {
    const val LOSER_BASE = "base-loser"
  }
}
