package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.CuentaRepositoryImpl
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SEED_STAMP
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.cuentaAggregate
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.oldStamp
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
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

private val ALL_GUEST_ROWS = GUEST_SEED_ROWS + GUEST_USER_ROWS
private val SYSTEM_CATEGORIA = AggregateKey("categoria", "cat-system")
private val PREFERENCE = AggregateKey("dataset_preference", "1")

// The winner of the duplicate presupuesto by the stamp of the guest's one: higher than the
// account's (foreignStamp(15)) or lower.
private val BUDGET_GUEST_STAMPS = mapOf("bud-guest" to ownStamp(20), "bud-drive" to ownStamp(2))

// Past the 15-minute receive bound of the fake Drive's server time.
private fun futureStamp(): String =
    ChangeStamp.of(ChangeStamp.parse(foreignStamp(0)).epochMillis + 40 * 60_000, 0, FOREIGN_NODE)
        .value

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetJoinTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("join").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `join applies every Drive file and merges the guest rows stamped`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(ALL_GUEST_ROWS)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    val joined = bed.rowsOf(DRIVE_DATASET).associateBy { it.key }
    val driveKeys =
        setOf(
            AggregateKey("movimiento", "mov-drive"),
            AggregateKey("movimiento", "mov-both"),
            AggregateKey("movimiento", "mov-change"),
            AggregateKey("cuenta", "cue-drive"),
            PREFERENCE,
        )
    val guestKeys = guest.map { it.key }.filterNot { it == SYSTEM_CATEGORIA }.toSet()
    assertEquals(driveKeys + guestKeys, joined.keys)
    guest.filter { it.stamp != ChangeStamp.SEED }.forEach { assertEquals(it, joined[it.key]) }
    assertTrue(joined.values.none { it.stamp == ChangeStamp.SEED }, "A row kept SEED")
    assertEquals(
        "USD",
        assertIs<DatasetPreferenceRow>(joined.getValue(PREFERENCE).root).monedaPrincipal,
    )
    assertEquals(
        mapOf(DRIVE_BASE to SyncFileKind.Base, DRIVE_CHANGE to SyncFileKind.Change),
        bed.withDatabase(DRIVE_DATASET) {
          SyncStateStore(it, Dispatchers.Unconfined).appliedFiles()
        },
    )
    assertEquals(
        guestKeys - PREFERENCE,
        bed.outbox(DRIVE_DATASET),
        "Only the rows the guest brought wait to be published",
    )

    val state = checkNotNull(bed.syncState(DRIVE_DATASET))
    assertEquals(AssociationState.Ready, state.association)
    assertEquals(AssociationCounts(1, 2, 2), state.associationCounts)
    assertNull(state.verifiedBaseFileId)
    assertEquals(listOf(DRIVE_BASE), state.lastKnownBases)
    assertTrue(state.hasBase)
    assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
    assertEquals(RetainedRecord(DRIVE_DATASET, guestClaim = GuestClaim.Moved), bed.record)
    assertEquals(guest, bed.harness.guestRows())
    assertEquals((11..17).toList(), bed.reachedSteps)
    assertEquals(SyncBreadcrumb.Join, bed.harness.telemetry.crumbs.first())
    assertEquals(emptyList(), bed.failures.failures)
  }

  @Test
  fun `a row the guest edited later than the account wins and an earlier one loses`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    bed.guest(
        GUEST_USER_ROWS +
            listOf(
                movimientoAggregate("mov-both", ownStamp(25), descripcion = "guest"),
                movimientoAggregate("mov-drive", ownStamp(3), descripcion = "guest"),
            )
    )

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    val joined = bed.rowsOf(DRIVE_DATASET).associateBy { it.key.id }
    assertEquals("guest", (joined.getValue("mov-both").root as MovimientoRow).descripcion)
    assertEquals(null, (joined.getValue("mov-drive").root as MovimientoRow).descripcion)
    assertEquals(ownStamp(25), joined.getValue("mov-both").root.updatedAt)
    assertEquals(foreignStamp(10), joined.getValue("mov-drive").root.updatedAt)
    val outbox = bed.outbox(DRIVE_DATASET).map { it.id }
    assertTrue("mov-both" in outbox)
    assertFalse("mov-drive" in outbox, "A row that lost is already on Drive")
  }

  @Test
  fun `the primary currency of the later stamp wins in both directions`() = runTest {
    val guestStamps = mapOf("EUR" to ownStamp(50), "USD" to ownStamp(2))
    eachBed(guestStamps.keys.toList()) { expected, bed ->
      bed.drive.standardDataset()
      bed.guest(GUEST_USER_ROWS + preferenceAggregate("EUR", guestStamps.getValue(expected)))

      assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

      val preference = bed.rowsOf(DRIVE_DATASET).single { it.key == PREFERENCE }
      assertEquals(expected, assertIs<DatasetPreferenceRow>(preference.root).monedaPrincipal)
    }
  }

  @Test
  fun `a guest default cash cuenta the dataset already holds is dropped and another one kept`() =
      runTest {
        val bed =
            bed().apply {
              drive.standardDataset(
                  extra = listOf(cuentaAggregate("cuenta_efectivo_cop", foreignStamp(12)))
              )
            }
        bed.guest(ALL_GUEST_ROWS + cuentaAggregate("cuenta_efectivo_usd", SEED_STAMP))

        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

        val joined = bed.rowsOf(DRIVE_DATASET).associateBy { it.key.id }
        assertEquals(foreignStamp(12), joined.getValue("cuenta_efectivo_cop").root.updatedAt)
        assertFalse(AggregateKey("cuenta", "cuenta_efectivo_cop") in bed.outbox(DRIVE_DATASET))
        assertTrue(joined.getValue("cuenta_efectivo_usd").stamp != ChangeStamp.SEED)
        assertTrue(AggregateKey("cuenta", "cuenta_efectivo_usd") in bed.outbox(DRIVE_DATASET))
      }

  @Test
  fun `the guest file stays until the first change file is acknowledged and is then erased once`() =
      runTest {
        val bed = bed().apply { drive.standardDataset() }
        bed.guest(ALL_GUEST_ROWS)
        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
        val guestFile = bed.fixture.factory.fileOf(Dataset.Guest)

        bed.eraser.eraseIfBackedUp()

        assertTrue(guestFile.exists(), "The moved rows are not acknowledged yet")
        assertEquals(GuestClaim.Moved, checkNotNull(bed.record).guestClaim)

        val published = bed.publishPending()
        assertEquals(bed.outbox(DRIVE_DATASET), emptySet())
        assertTrue(published.isNotEmpty())
        bed.eraser.eraseIfBackedUp()
        bed.eraser.eraseIfBackedUp()

        assertFalse(guestFile.exists())
        assertEquals(listOf<Dataset>(Dataset.Guest), bed.fixture.factory.deleted)
        assertEquals(RetainedRecord(DRIVE_DATASET, guestClaim = GuestClaim.None), bed.record)
        assertNull(bed.syncState(DRIVE_DATASET)?.verifiedBaseFileId)
      }

  @Test
  fun `a guest with only predefined data joins directly and arms no erase`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_SEED_ROWS)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    val joined = bed.rowsOf(DRIVE_DATASET).map { it.key.id }.toSet()
    assertEquals(setOf("mov-drive", "mov-both", "mov-change", "cue-drive", "1"), joined)
    assertEquals(emptySet(), bed.outbox(DRIVE_DATASET))
    assertEquals(AssociationCounts(0, 0, 0), bed.syncState(DRIVE_DATASET)?.associationCounts)
    assertEquals(RetainedRecord(DRIVE_DATASET, guestClaim = GuestClaim.None), bed.record)
    assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
  }

  @Test
  fun `a join after a local erase downloads the own earlier files and republishes nothing`() =
      runTest {
        val bed = bed()
        val earlier =
            ForeignWriter(
                bed.remote,
                datasetId = DRIVE_DATASET.id,
                ownerSubject = DRIVE_DATASET.subject,
                node = OWN_NODE,
            )
        earlier.base("own-base", listOf(movimientoAggregate("mov-own-1", ownStamp(300_000))))
        earlier.change("own-change", movimientoAggregate("mov-own-2", ownStamp(301_000)))

        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

        assertEquals(
            setOf("mov-own-1", "mov-own-2"),
            bed.rowsOf(DRIVE_DATASET).map { it.key.id }.toSet(),
        )
        assertEquals(listOf("own-base", "own-change"), bed.remote.downloaded)
        assertEquals(emptySet(), bed.outbox(DRIVE_DATASET))
        assertTrue(bed.clock.next() > ChangeStamp.parse(ownStamp(301_000)))
        assertEquals(RetainedRecord(DRIVE_DATASET, guestClaim = GuestClaim.None), bed.record)
        val state = SyncStateStore(bed.sessionDatabase(), Dispatchers.Unconfined)
        val local = SyncLocalStore(bed.sessionDatabase(), state, Dispatchers.Unconfined, OWN_NODE)
        assertNull((local.captureChanges() as DataOutcome.Success).data)
      }

  @Test
  fun `guest rows stamped by an old installation are published and the guest waits for them`() =
      runTest {
        val bed = bed().apply { drive.standardDataset() }
        val oldRows =
            listOf(
                movimientoAggregate("mov-old-1", oldStamp(40), descripcion = "guest"),
                movimientoAggregate("mov-old-2", oldStamp(41), descripcion = "guest"),
            )
        bed.guest(GUEST_SEED_ROWS + oldRows)
        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
        val guestFile = bed.fixture.factory.fileOf(Dataset.Guest)

        bed.eraser.eraseIfBackedUp()
        assertTrue(guestFile.exists(), "The guest was erased before its rows were published")

        val published = bed.publishPending()
        assertEquals(oldRows, published.filter { it.key in oldRows.map { row -> row.key } })
        assertEquals(emptySet(), bed.outbox(DRIVE_DATASET))
        bed.eraser.eraseIfBackedUp()
        assertFalse(guestFile.exists())
        assertEquals(
            oldRows,
            bed.rowsOf(DRIVE_DATASET)
                .filter { it.key.id.startsWith("mov-old") }
                .sortedBy { it.key },
        )
      }

  @Test
  fun `the same old-node rows merged into an open dataset wait for the acknowledgement too`() =
      runTest {
        val bed = bed()
        bed.openDataset()
        val oldRows = listOf(movimientoAggregate("mov-old-1", oldStamp(40), descripcion = "guest"))
        bed.harness.seedGuest(GUEST_SEED_ROWS + oldRows)

        assertNotNull(bed.association.mergeGuestInto(DRIVE_DATASET).await())

        val guestFile = bed.fixture.factory.fileOf(Dataset.Guest)
        bed.eraser.eraseIfBackedUp()
        assertTrue(guestFile.exists())
        assertTrue(oldRows.single().key in bed.outbox(DRIVE_DATASET))
        assertEquals(oldRows, bed.publishPending().filter { it.key == oldRows.single().key })
        bed.eraser.eraseIfBackedUp()
        assertFalse(guestFile.exists())
      }

  @Test
  fun `a duplicate presupuesto the guest brings is repaired before the session opens`() = runTest {
    eachBed(BUDGET_GUEST_STAMPS.keys.toList()) { winner, bed ->
      bed.drive.standardDataset(extra = listOf(presupuestoAggregate("bud-drive", foreignStamp(15))))
      bed.guest(
          GUEST_SEED_ROWS + presupuestoAggregate("bud-guest", BUDGET_GUEST_STAMPS.getValue(winner))
      )

      assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

      assertLiveBudget(bed.rowsOf(DRIVE_DATASET), winner)
      val loser = listOf("bud-drive", "bud-guest").single { it != winner }
      assertTrue(AggregateKey("presupuesto", loser) in bed.outbox(DRIVE_DATASET))
    }
  }

  @Test
  fun `a guest movimiento on a cuenta the account deleted revives it archived`() = runTest {
    val bed = bed()
    bed.drive.standardDataset(extra = listOf(deletedCuentaAggregate("cue-gone", foreignStamp(30))))
    bed.guest(GUEST_SEED_ROWS + movimientoOn("mov-g", ownStamp(2), "cue-gone"))

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertRevivedArchived(bed.rowsOf(DRIVE_DATASET))
    assertTrue(AggregateKey("cuenta", "cue-gone") in bed.outbox(DRIVE_DATASET))
  }

  @Test
  fun `a duplicate presupuesto merged into an open dataset is repaired too`() = runTest {
    eachBed(BUDGET_GUEST_STAMPS.keys.toList()) { winner, bed ->
      val google = bed.openDataset()
      google.upsertAggregateRaw(presupuestoAggregate("bud-drive", foreignStamp(15)))
      google.syncQueries.deleteAllOutbox()
      bed.harness.seedGuest(
          GUEST_SEED_ROWS + presupuestoAggregate("bud-guest", BUDGET_GUEST_STAMPS.getValue(winner))
      )

      assertNotNull(bed.association.mergeGuestInto(DRIVE_DATASET).await())

      assertLiveBudget(bed.rowsOf(DRIVE_DATASET), winner)
    }
  }

  @Test
  fun `a guest movimiento on a cuenta deleted in an open dataset revives it archived`() = runTest {
    val bed = bed()
    val google = bed.openDataset()
    google.upsertAggregateRaw(deletedCuentaAggregate("cue-gone", foreignStamp(30)))
    google.syncQueries.deleteAllOutbox()
    bed.harness.seedGuest(GUEST_SEED_ROWS + movimientoOn("mov-g", ownStamp(2), "cue-gone"))

    assertNotNull(bed.association.mergeGuestInto(DRIVE_DATASET).await())

    assertRevivedArchived(bed.rowsOf(DRIVE_DATASET))
  }

  @Test
  fun `a file that vanishes between the listing and the download is listed again`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    bed.guest(GUEST_USER_ROWS)
    bed.remote.failOnce("download", GoogleApiError.NotFound)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(3, bed.remote.count("list"), "The target check, the apply and the relist")
    assertTrue(bed.rowsOf(DRIVE_DATASET).any { it.key.id == "mov-change" })
  }

  @Test
  fun `a file stamped beyond the receive bound waits in quarantine and the join completes`() =
      runTest {
        val bed = bed()
        bed.drive.standardDataset(
            changeRows = listOf(movimientoAggregate("mov-future", futureStamp()))
        )
        bed.guest(GUEST_USER_ROWS)

        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

        assertFalse(bed.rowsOf(DRIVE_DATASET).any { it.key.id == "mov-future" })
        val quarantined =
            bed.withDatabase(DRIVE_DATASET) {
              SyncStateStore(it, Dispatchers.Unconfined).quarantinedStamps()
            }
        assertEquals(setOf(DRIVE_CHANGE), quarantined.keys)
      }

  @Test
  fun `a dataset with no base keeps the guest even after its change file is acknowledged`() =
      runTest {
        val bed = bed()
        bed.drive.change("only-change", movimientoAggregate("mov-change", foreignStamp(30)))
        bed.guest(GUEST_USER_ROWS)
        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
        assertFalse(checkNotNull(bed.syncState(DRIVE_DATASET)).hasBase)

        bed.publishPending()
        bed.eraser.eraseIfBackedUp()

        assertTrue(bed.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(GuestClaim.Moved, checkNotNull(bed.record).guestClaim)
      }

  @Test
  fun `the joined dataset locks the currency and type of its cuentas`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    bed.guest(GUEST_SEED_ROWS)
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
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
            "cue-drive",
            CuentaDraft(
                "cue-drive",
                TipoCuenta.EFECTIVO,
                Money(0, Moneda.USD),
                null,
                CategoryTint.EMERALD,
            ),
        ),
    )
  }

  private fun assertLiveBudget(rows: List<SyncAggregate>, winner: String) {
    val budgets = rows.map { it.root }.filterIsInstance<PresupuestoRow>()
    assertEquals(listOf(winner), budgets.filter { it.deletedAt == null }.map { it.id })
    assertEquals(2, budgets.size)
    val live = budgets.single { it.deletedAt == null }
    assertTrue(budgets.filter { it.deletedAt != null }.all { it.updatedAt > live.updatedAt })
  }

  private fun assertRevivedArchived(rows: List<SyncAggregate>) {
    val cuenta = rows.map { it.root }.filterIsInstance<CuentaRow>().single { it.id == "cue-gone" }
    assertNull(cuenta.deletedAt)
    assertEquals(1L, cuenta.archivada)
    assertTrue(cuenta.updatedAt > foreignStamp(30))
  }

  // Koin scope IDs repeat across beds, so a bed's session must be closed before the next one opens.
  private suspend fun TestScope.eachBed(
      names: List<String>,
      block: suspend (name: String, bed: JoinTestBed) -> Unit,
  ) {
    for (name in names) {
      val bed = bed(File(directory, name))
      block(name, bed)
      bed.fixture.controller.close()
    }
  }

  private fun TestScope.bed(files: File = directory): JoinTestBed {
    files.mkdirs()
    return JoinTestBed(this, files).also(beds::add)
  }

  private suspend fun JoinTestBed.openDataset() = run {
    fixture.retained.retain(DRIVE_DATASET, guestPendingErase = false)
    val session =
        (fixture.controller.open(DRIVE_DATASET, DatasetAccess.Linked) as DataOutcome.Success).data
    val database = session.scope.get<TallybookDatabase>()
    SyncStateStore(database, Dispatchers.Unconfined).run {
      create(DRIVE_DATASET.subject, AssociationState.Ready)
      recordListing(listOf("base-listed"))
    }
    database.syncQueries.deleteAllOutbox()
    database
  }
}
