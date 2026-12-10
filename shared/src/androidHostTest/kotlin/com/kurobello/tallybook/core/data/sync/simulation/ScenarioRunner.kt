package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.EtiquetaWrite
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.MovimientoUpdateResult
import com.kurobello.tallybook.core.model.RestoreResult
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

private val MONEDAS = listOf(Moneda.COP, Moneda.USD, Moneda.MXN, Moneda.CLP)
private val CASH = Cuenta.defaultCashId(Moneda.COP)
private const val BYTES_RULE_OFF = 1L shl 20
private const val QUIESCE_ROUNDS = 14

/**
 * Runs one [Scenario] against the production app graph: sets the device up, plays every step,
 * brings the world back to normal, lets the device settle and checks the invariants. All time is
 * the test scheduler's, so a seed always plays the same way.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScenarioRunner(
    private val scenario: Scenario,
    test: TestScope,
    directory: File,
) {
  private val clock = SimClock(test.testScheduler)
  val log = SimLog(clock::trueNow)
  private val drive = FakeDrive(Random(scenario.seed * 31 + 7), clock::trueNow)
  private val device = SimDevice(test.testScheduler, directory, drive, log, clock)
  private val model = SimModel()
  private val invariants = SimInvariants(drive, model)
  private val undo = ArrayDeque<Movimiento>()
  private var counter = 0
  private val pauses = sortedMapOf<String, Int>()
  private var lastPause: String? = null
  private var crumbsLogged = 0
  private var eventsLogged = 0
  private var eraseCount = 0

  /** [beforeChecks] lets a test damage the world once the device has settled, to see it noticed. */
  suspend fun run(beforeChecks: (FakeDrive) -> Unit = {}) {
    prepare()
    onboard()
    for ((index, step) in scenario.steps.withIndex()) {
      log.add("step #$index $step")
      try {
        execute(step)
      } catch (error: CancellationException) {
        // A call the killed process never answered: it did not happen as far as the person knows.
        if (!device.killed) throw error
        log.add("  step #$index was in flight when the process died")
      }
      device.restartIfKilled()
      afterStep()
    }
    quiesce()
    beforeChecks(drive)
    checkFinal()
  }

  /** Adds Drive's whole history to the log, for the report of a failed seed. */
  fun logDriveHistory() {
    val reader = DriveReader(drive)
    for (event in drive.audit) {
      log.add(
          when (event) {
            is DriveEvent.Created -> {
              val base =
                  if (event.corrupted || !event.isSyncFile) null else reader.envelope(event).base
              val detail = base?.let { " supersedes=${it.supersedes} manifest=${it.manifest}" }
              "drive #${event.seq} @${event.serverTime - SIM_START} + ${event.id} ${event.properties.kind}${detail.orEmpty()}" +
                  if (event.corrupted) " CORRUPTED" else ""
            }
            is DriveEvent.Deleted -> "drive #${event.seq} - ${event.id}"
          }
      )
    }
    log.add("drive now holds ${drive.files.keys}")
  }

  private fun prepare() {
    val setup = scenario.setup
    drive.checksums = setup.checksums
    drive.createLag = setup.createLag
    drive.deleteLag = setup.deleteLag
    drive.sendsDate = setup.sendsDate
    device.tuning.thresholds = CompactionThresholds(setup.changeCount, BYTES_RULE_OFF)
    log.add("setup $setup")
  }

  private suspend fun execute(step: SimStep) {
    when (step) {
      is SimStep.Add -> add(step)
      is SimStep.Edit -> edit(step)
      is SimStep.Delete -> delete(step)
      SimStep.Undo -> undoDelete()
      is SimStep.AddTag -> addTag(step)
      is SimStep.RenameTag -> renameTag(step)
      is SimStep.DeleteTag -> deleteTag(step)
      is SimStep.SetMonedaPrincipal -> setMoneda(step)
      is SimStep.AddCuenta -> addCuenta(step)
      is SimStep.ChangeCuentaMoneda -> changeCuentaMoneda(step)
      is SimStep.Wait -> device.advance(step.duration)
      is SimStep.Offline -> offline(step.duration)
      is SimStep.ClockOffset -> clock.skew = step.offset
      SimStep.Foreground -> device.foreground()
      SimStep.Background -> device.background()
      SimStep.BackUpNow -> device.backUpNow()
      SimStep.ProcessDeath -> {
        log.add("process death")
        device.restart()
      }
      is SimStep.ArmKill -> device.arm(step.plan)
      is SimStep.FailNext -> drive.failNext(step.op, step.fault)
      is SimStep.Chaos -> drive.chaosRate = step.rate
      is SimStep.Lag -> {
        drive.createLag = step.create
        drive.deleteLag = step.delete
      }
      is SimStep.DriveFull -> drive.full = step.full
      is SimStep.Thresholds ->
          device.tuning.thresholds = CompactionThresholds(step.changeCount, BYTES_RULE_OFF)
      SimStep.EraseAndStartFresh -> eraseAndStartFresh()
    }
  }

  /**
   * The person erases the account's data and starts again with the same account. The world is made
   * calm first (no armed kill, no fault, the network up), so the erase completes in one run: the
   * interrupted and failing erases are the directed matrix's. Drive must then hold only the marker
   * (the files of the erased dataset are gone), and the fresh start is a new dataset whose rows the
   * model starts again from, since the erase took every unsent row with it.
   */
  private suspend fun eraseAndStartFresh() {
    device.disarm()
    drive.clearFaults()
    device.setNetwork(true)
    val record = checkNotNull(device.retainedRecord()) { "The device holds no dataset to erase" }
    val outcome = device.erase()
    check(outcome == ErasureOutcome.Erased) { "The erase ended $outcome" }
    drive.account(SIM_ACCOUNT.subject).assertDriveHoldsOnlyMarkers(setOf(record.dataset.id))
    eraseCount++
    undo.clear()
    model.movimientos.clear()
    model.etiquetas.clear()
    model.cuentas.clear()
    model.monedaPrincipal = null
    device.associate(moves = false)
    log.add("erased ${record.dataset.id} and started fresh")
  }

  private suspend fun afterStep() {
    val telemetry = device.telemetry
    val crumbs = telemetry.crumbs.drop(crumbsLogged).map { it.message() }
    val events = telemetry.events.drop(eventsLogged).map { "${it.key}:${it.reason}:${it.step}" }
    crumbsLogged = telemetry.crumbs.size
    eventsLogged = telemetry.events.size
    if (crumbs.isNotEmpty() || events.isNotEmpty()) log.add("  sync: $crumbs events=$events")
    val pause = device.pauseNow()
    pause?.let { pauses.merge(it.substringBefore(' '), 1, Int::plus) }
    if (pause != lastPause) log.add("  pause: $pause")
    lastPause = pause
    invariants.checkStampsNotAhead()
    if (device.failures.failures.isNotEmpty()) {
      fail("The data layer reported ${device.failures.failures}")
    }
  }

  private suspend fun offline(duration: Duration) {
    device.setNetwork(false)
    device.advance(duration)
    device.setNetwork(true)
    device.advance(1.seconds)
  }

  /** The guest holds the data a move carries, written as the person would. */
  suspend fun seedGuest() {
    val setup = scenario.setup
    repeat(setup.guestEtiquetas) { addTag(SimStep.AddTag(900 + it)) }
    repeat(setup.guestMovimientos) { add(SimStep.Add(1_000L * (it + 1), it + 1, it)) }
  }

  suspend fun onboard() {
    device.boot()
    val setup = scenario.setup
    val moves =
        setup.association == Association.Move && setup.guestMovimientos + setup.guestEtiquetas > 0
    if (moves) seedGuest()
    device.associate(moves)
  }

  private fun tagsFor(pick: Int): List<String> {
    val ids = model.etiquetas.keys.toList()
    if (ids.isEmpty()) return emptyList()
    val first = ids[Math.floorMod(pick, ids.size)]
    val second = ids[Math.floorMod(pick / 7, ids.size)]
    return listOfNotNull(first, second.takeIf { it != first && pick % 3 == 0 })
  }

  private suspend fun add(step: SimStep.Add) {
    val id = "m-${++counter}"
    val tags = tagsFor(step.tagPick)
    val movimiento =
        Movimiento(
            id = id,
            tipo = TipoMovimiento.GASTO,
            monto = Money(step.minor, Moneda.COP),
            fecha = LocalDate(2026, 1, step.dayOfMonth),
            categoriaId = CATEGORIA_OTROS_ID,
            titulo = "t-$id",
            descripcion = null,
            createdAt = clock.now(),
            cuentaId = CASH,
            medio = MedioPago.EFECTIVO,
            etiquetaIds = tags,
        )
    expectSuccess("insert $id", device.inSession<MovimientoRepository>().insert(movimiento))
    model.movimientos[id] = SimModel.Mov(step.minor, step.dayOfMonth, "t-$id", tags)
  }

  private suspend fun edit(step: SimStep.Edit) {
    val (id, current) = pickMovimiento(step.pick) ?: return
    val tags = tagsFor(step.tagPick)
    val titulo = "e-${++counter}"
    val changes =
        MovimientoChanges(
            tipo = TipoMovimiento.GASTO,
            monto = Money(step.minor, Moneda.COP),
            fecha = LocalDate(2026, 1, current.dayOfMonth),
            categoriaId = CATEGORIA_OTROS_ID,
            etiquetaIds = tags,
            titulo = titulo,
            descripcion = null,
            cuentaId = CASH,
            medio = MedioPago.EFECTIVO,
        )
    val result =
        expectSuccess("update $id", device.inSession<MovimientoRepository>().update(id, changes))
    check(result == MovimientoUpdateResult.Updated) { "update $id answered $result" }
    model.movimientos[id] = SimModel.Mov(step.minor, current.dayOfMonth, titulo, tags)
  }

  private suspend fun delete(step: SimStep.Delete) {
    val (id, _) = pickMovimiento(step.pick) ?: return
    val captured =
        expectSuccess("delete $id", device.inSession<MovimientoRepository>().deleteAndCapture(id))
    checkNotNull(captured) { "delete $id captured nothing" }
    undo.addLast(captured)
    model.movimientos.remove(id)
  }

  private suspend fun undoDelete() {
    val movimiento = undo.removeLastOrNull() ?: return
    val repository = device.inSession<MovimientoRepository>()
    val result = expectSuccess("restore ${movimiento.id}", repository.restoreDeleted(movimiento))
    log.add("restore ${movimiento.id} -> $result")
    if (result != RestoreResult.Restored && result != RestoreResult.AlreadyPresent) return
    val restored = expectSuccess("read ${movimiento.id}", repository.getById(movimiento.id))
    checkNotNull(restored) { "${movimiento.id} is missing after its restore" }
    val before = model.movimientos[movimiento.id]
    model.movimientos[movimiento.id] =
        SimModel.Mov(
            restored.monto.minorUnits,
            before?.dayOfMonth ?: restored.fecha.day,
            restored.titulo.orEmpty(),
            restored.etiquetaIds,
        )
  }

  private fun pickMovimiento(pick: Int): Pair<String, SimModel.Mov>? {
    val ids = model.movimientos.keys.toList()
    if (ids.isEmpty()) return null
    val id = ids[Math.floorMod(pick, ids.size)]
    return id to model.movimientos.getValue(id)
  }

  private suspend fun addTag(step: SimStep.AddTag) {
    val repository = device.inSession<EtiquetaRepository>()
    val write = expectSuccess("create tag", repository.create("tag-${step.label}-${++counter}"))
    if (write is EtiquetaWrite.Saved) model.etiquetas[write.etiqueta.id] = write.etiqueta.nombre
  }

  private suspend fun renameTag(step: SimStep.RenameTag) {
    val ids = model.etiquetas.keys.toList()
    if (ids.isEmpty()) return
    val id = ids[Math.floorMod(step.pick, ids.size)]
    val repository = device.inSession<EtiquetaRepository>()
    val write =
        expectSuccess(
            "rename tag",
            repository.update(id, "renamed-${step.label}-${++counter}", null),
        )
    if (write is EtiquetaWrite.Saved) model.etiquetas[id] = write.etiqueta.nombre
  }

  private suspend fun deleteTag(step: SimStep.DeleteTag) {
    val ids = model.etiquetas.keys.toList()
    if (ids.isEmpty()) return
    val id = ids[Math.floorMod(step.pick, ids.size)]
    expectSuccess("delete tag", device.inSession<EtiquetaRepository>().delete(id))
    model.etiquetas.remove(id)
    model.movimientos.replaceAll { _, m ->
      SimModel.Mov(m.minor, m.dayOfMonth, m.titulo, m.tags - id)
    }
  }

  private suspend fun setMoneda(step: SimStep.SetMonedaPrincipal) {
    val moneda = MONEDAS[Math.floorMod(step.pick, MONEDAS.size)]
    expectSuccess("set moneda", device.inSession<MonedaPrincipalRepository>().set(moneda))
    model.monedaPrincipal = moneda.name
  }

  private suspend fun addCuenta(step: SimStep.AddCuenta) {
    val moneda = MONEDAS[Math.floorMod(step.monedaPick, MONEDAS.size)]
    val nombre = "cuenta-${++counter}"
    val write =
        expectSuccess(
            "create cuenta",
            device.inSession<CuentaRepository>().create(draft(nombre, moneda)),
        )
    if (write is CuentaWrite.Saved) model.cuentas[write.cuenta.id] = nombre to moneda.name
  }

  private suspend fun changeCuentaMoneda(step: SimStep.ChangeCuentaMoneda) {
    val ids = model.cuentas.keys.toList()
    if (ids.isEmpty()) return
    val id = ids[Math.floorMod(step.pick, ids.size)]
    val (nombre, current) = model.cuentas.getValue(id)
    val moneda = MONEDAS[Math.floorMod(step.monedaPick, MONEDAS.size)]
    val write =
        expectSuccess(
            "change cuenta",
            device.inSession<CuentaRepository>().update(id, draft(nombre, moneda)),
        )
    // The Google dataset locks a cuenta's currency from creation, so the model never changes.
    val locked = write == CuentaWrite.CurrencyLocked
    if (locked != (moneda.name != current) || (!locked && write !is CuentaWrite.Saved)) {
      fail("change cuenta returned $write")
    }
  }

  private fun draft(nombre: String, moneda: Moneda) =
      CuentaDraft(nombre, TipoCuenta.EFECTIVO, Money(0, moneda), null, CategoryTint.BLUE)

  private fun <T> expectSuccess(what: String, outcome: DataOutcome<T>): T =
      when (outcome) {
        is DataOutcome.Success -> outcome.data
        is DataOutcome.Failure -> fail("$what failed locally: ${outcome.error}")
      }

  /**
   * The world turns normal (online, no faults, no lag, the right clock) and the device is asked to
   * back up until a round changes nothing in Drive or in its own bookkeeping.
   */
  private suspend fun quiesce() {
    log.add("quiesce")
    device.disarm()
    drive.clearFaults()
    drive.createLag = 0
    drive.deleteLag = 0
    drive.sendsDate = true
    clock.skew = Duration.ZERO
    device.setNetwork(true)
    device.advance(1.seconds)
    settleToIdle("the first quiescence")
    invariants.checkListingBounded(device.tuning.thresholds.changeCount)
    expectAnotherCompaction()
    settleToIdle("the final compaction")
  }

  /** One more upload with the threshold at one change makes the last compaction certain. */
  private suspend fun expectAnotherCompaction() {
    device.tuning.thresholds = CompactionThresholds(1, BYTES_RULE_OFF)
    add(SimStep.Add(777, 28, 0))
  }

  private suspend fun settleToIdle(what: String) {
    var calm = 0
    repeat(QUIESCE_ROUNDS) { round ->
      val before = drive.audit.size
      device.backUpNow()
      device.advance(10.seconds)
      val idle = device.isIdle() && drive.audit.size == before && !drive.listingLags()
      log.add("quiesce round $round idle=$idle")
      calm = if (idle) calm + 1 else 0
      if (calm == 2) return
    }
    val local = device.inSession<TallybookDatabase>().selectAllAggregates()
    fail(
        "The device never went idle during $what: ${device.describeState()}\n" +
            invariants.divergence(local)
    )
  }

  private suspend fun checkFinal() {
    invariants.checkStampsNotAhead()
    val local = device.inSession<SyncLocalStore>().localHash()
    val hash = expectSuccess("local hash", local)
    invariants.checkMergeEqualsLocal(hash.hash, hash.outboxSize)
    invariants.checkDeletesProven()
    invariants.checkMarkers(eraseCount, device.session.dataset.id)
    if (device.telemetry.crumbs.any { it is SyncBreadcrumb.ErasedElsewhere }) {
      fail("A device that erased its own data reacted to the erase as another device's")
    }
    invariants.checkNoLiveRowLost(device.inSession<TallybookDatabase>().selectAllAggregates())
    invariants.checkAfterFinalCompaction()
    val status =
        device.inSession<com.kurobello.tallybook.core.data.sync.SyncCoordinator>().status.value
    if (status !is SyncStatus.UpToDate && status !is SyncStatus.SomeFilesUnreadable) {
      fail("The device ended $status")
    }
    log.add("all invariants hold")
  }

  /** Drops the process: the Koin definitions are shared between apps until their app closes. */
  fun close() = device.close()

  val kills: List<SyncCheckpoint>
    get() = device.kills

  val compactions: Int
    get() = device.telemetry.crumbs.count { it.message().contains("compaction.verified") }

  val faults: Int
    get() = drive.injected.values.sum()

  /** How many times the scenario erased the account and started fresh. */
  val erases: Int
    get() = eraseCount

  /** Counts of what the scenario made happen, to see that it exercises what it claims. */
  fun summary(): String {
    val bases =
        drive.audit.count {
          it is DriveEvent.Created && it.isSyncFile && it.properties.kind == SyncFileKind.Base
        }
    val deletes = drive.audit.count { it is DriveEvent.Deleted }
    val events = device.telemetry.events.groupingBy { it.key }.eachCount()
    return "boots=${device.boots} kills=$kills erases=$erases creates=${drive.audit.size - deletes} " +
        "bases=$bases deletes=$deletes compactions=$compactions events=$events " +
        "pauses=$pauses faults=${drive.injected}"
  }
}

/** What one scenario did and how it ended; [failure] is `null` when every invariant held. */
internal class Playthrough(
    val scenario: Scenario,
    val failure: Throwable?,
    val log: String,
    val summary: String,
    val kills: List<SyncCheckpoint>,
    val compactions: Int,
    val faults: Int,
    val erases: Int,
) {
  /** Everything needed to understand and replay a failed seed. */
  fun report(): String =
      "FAILED seed=${scenario.seed} $scenario\n$failure\n" +
          "replay: ./gradlew :shared:testAndroidHostTest --tests '*SyncSimulationTest*' " +
          "-Ptallybook.simSeed=${scenario.seed}\n$log"
}

/** Plays [scenario] in its own virtual time and directory, and never throws. */
@Suppress("TooGenericExceptionCaught")
internal fun play(
    scenario: Scenario,
    beforeChecks: (FakeDrive) -> Unit = {},
): Playthrough {
  val directory = Files.createTempDirectory("tallybook-sim-${scenario.seed}").toFile()
  var runner: ScenarioRunner? = null
  var failure: Throwable? = null
  try {
    runTest(timeout = PLAY_TIMEOUT) {
      val running = ScenarioRunner(scenario, this, directory)
      runner = running
      running.run(beforeChecks)
    }
  } catch (error: Throwable) {
    failure = error
    runner?.logDriveHistory()
  } finally {
    runner?.close()
    directory.deleteRecursively()
  }
  val played = checkNotNull(runner) { "The scenario never started" }
  return Playthrough(
      scenario,
      failure,
      played.log.text(),
      played.summary(),
      played.kills,
      played.compactions,
      played.faults,
      played.erases,
  )
}

private val PLAY_TIMEOUT = 2.minutes
