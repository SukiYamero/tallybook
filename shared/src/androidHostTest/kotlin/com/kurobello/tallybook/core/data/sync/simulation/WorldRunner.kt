package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.math.absoluteValue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException

private const val BYTES_RULE_OFF = 1L shl 20
private const val GUEST_MINOR = 1_000L
private const val MAX_JOIN_ATTEMPTS = 3
private const val MAX_ERASE_RUNS = 3
private val SKEW_TOLERANCE = 10.minutes
private val HOLD_LIMIT = 90.seconds
private val RESUME_WAIT = 2.minutes

/** What a world did that the coverage guards look for. */
internal class WorldFacts {
  val kinds = sortedSetOf<String>()
  val repairs = sortedSetOf<RepairKind>()
  val kills = mutableListOf<SyncCheckpoint>()

  /** Foreign changes created inside another device's compaction, watched by invariant 4. */
  var watchedChanges = 0
  var skewBeyondTolerance = false
  var devicesThatCompacted = 0
  var foreignBaseApplied = false

  /** Confirms of an occurrence behind one another device had already confirmed. */
  var staleConfirms = 0

  /** Account erasures that finished and how many a process death interrupted. */
  var erasures = 0
  var erasuresKilled = 0

  /** Devices that erased their data because another device did, and devices signed in again. */
  var reactions = 0
  var freshStarts = 0
  var acknowledged = 0
  var offlineAcrossErase = 0

  fun summary(): String =
      "kinds=${kinds.size} repairs=$repairs kills=$kills watched=$watchedChanges " +
          "skewBeyond10=$skewBeyondTolerance compacted=$devicesThatCompacted " +
          "foreignBase=$foreignBaseApplied staleConfirms=$staleConfirms erasures=$erasures " +
          "erasuresKilled=$erasuresKilled reactions=$reactions freshStarts=$freshStarts " +
          "acknowledged=$acknowledged"
}

/** The steps that touch the open dataset: they have nothing to act on once the device left it. */
private val WorldStep.needsGoogleDataset: Boolean
  get() =
      when (this) {
        is WorldStep.Wait,
        is WorldStep.Offline,
        is WorldStep.ClockOffset,
        is WorldStep.ProcessDeath,
        is WorldStep.ArmKill,
        is WorldStep.FailNext,
        is WorldStep.Chaos,
        is WorldStep.Lag,
        is WorldStep.DriveFull,
        is WorldStep.Thresholds,
        is WorldStep.Join,
        is WorldStep.EraseAccount,
        is WorldStep.FreshStart,
        is WorldStep.GoOffline,
        is WorldStep.GoOnline,
        is WorldStep.AcknowledgeNotice -> false
        else -> true
      }

/** The compaction a held device is in the middle of: its base and where Drive's audit stood. */
private class HeldCompaction(val baseId: String, val fromSeq: Int)

/**
 * Plays one [WorldScenario] in [world]: onboards, plays every step, restarts killed devices, keeps
 * the [WriteLog] up to date after each step, brings the world back to normal and runs the world
 * invariants. All time is the scheduler's, so a seed always plays the same way.
 */
internal class WorldRunner(private val scenario: WorldScenario, private val world: SimWorld) {
  val writes = WriteLog()
  val invariants = WorldInvariants(world, writes)
  val facts = WorldFacts()
  private val actions = WorldActions(world, writes)

  // Reading a device's store lets the scheduler run, so only a world that erases pays for it.
  private val watchesGuests = scenario.steps.any { it is WorldStep.EraseAccount }
  private val probes = WorldProbes(world, actions, writes)
  private val crumbsLogged = IntArray(world.devices.size)
  private val eventsLogged = IntArray(world.devices.size)
  private val lastPause = arrayOfNulls<String>(world.devices.size)

  /** [beforeChecks] lets a test damage the world once it has settled, to see it noticed. */
  suspend fun run(beforeChecks: suspend SimWorld.() -> Unit = {}) {
    world.log.add("setup ${scenario.setup}")
    prepare()
    onboard()
    for ((index, step) in scenario.steps.withIndex()) {
      world.log.add("step #$index $step")
      facts.kinds += step.kind
      try {
        execute(step)
      } catch (error: CancellationException) {
        // A call the killed process never answered: it did not happen as far as the person knows.
        if (world.devices.none { it.killed }) throw error
        world.log.add("  step #$index was in flight when a process died")
      }
      world.devices.forEach { it.restartIfKilled() }
      afterStep()
    }
    quiesce()
    world.beforeChecks()
    invariants.check()
    collect()
    world.log.add("all invariants hold")
  }

  private fun prepare() {
    val setup = scenario.setup
    world.drive.checksums = setup.checksums
    world.devices.forEach {
      it.tuning.thresholds = CompactionThresholds(setup.changeCount, BYTES_RULE_OFF)
    }
  }

  private suspend fun onboard() {
    val setup = scenario.setup
    val race = setup.race
    if (race == null) {
      world.associateFirst(setup.association, setup.guestMovimientos)
      return
    }
    world.associateBoth(race.guestMovimientos)
    race.kill?.let { world[it.device].arm(it.plan) }
    world.foregroundAll()
    world.advance(2.minutes)
    world.foregroundAll()
    world.settleToIdle("the race converges")
  }

  private suspend fun execute(step: WorldStep) {
    val device = world[step.device]
    if (step.needsGoogleDataset && device.leftAccount && !device.isGoogleOpen) {
      return world.log.add("  skipped: device ${device.index} left the account")
    }
    when (step) {
      is WorldStep.Add -> actions.add(device, step)
      is WorldStep.Edit -> actions.edit(device, step)
      is WorldStep.Delete -> actions.delete(device, step)
      is WorldStep.Undo -> actions.undo(device)
      is WorldStep.AddTag -> actions.addTag(device, step)
      is WorldStep.RenameTag -> actions.renameTag(device, step)
      is WorldStep.DeleteTag -> actions.deleteTag(device, step)
      is WorldStep.AddCuenta -> actions.addCuenta(device, step)
      is WorldStep.ArchiveCuenta -> actions.archiveCuenta(device, step)
      is WorldStep.DeleteCuenta -> actions.deleteCuenta(device, step)
      is WorldStep.RefuseCuentaChange -> actions.refuseCuentaChange(device, step)
      is WorldStep.AddPresupuesto -> actions.addPresupuesto(device, step)
      is WorldStep.EditPresupuesto -> actions.editPresupuesto(device, step)
      is WorldStep.DeletePresupuesto -> actions.deletePresupuesto(device, step)
      is WorldStep.SetMonedaPrincipal -> actions.setMoneda(device, step)
      is WorldStep.AddRecurrencia -> actions.addRecurrencia(device, step)
      is WorldStep.ConfirmOccurrence -> if (actions.confirm(device, step)) facts.staleConfirms++
      is WorldStep.Wait -> world.advance(step.duration)
      is WorldStep.Offline -> offline(device, step.duration)
      is WorldStep.ClockOffset -> {
        device.clock.skew = step.offset
        if (step.offset.absoluteValue > SKEW_TOLERANCE) facts.skewBeyondTolerance = true
      }
      is WorldStep.Foreground -> device.foreground()
      is WorldStep.Background -> device.background()
      is WorldStep.BackUpNow -> device.backUpNow()
      is WorldStep.ProcessDeath -> device.restart()
      is WorldStep.ArmKill -> device.arm(step.plan)
      is WorldStep.FailNext -> world.drive.failNext(step.device, step.op, step.fault)
      is WorldStep.Chaos -> device.view.chaosRate = step.rate
      is WorldStep.Lag -> {
        device.view.createLag = step.create
        device.view.deleteLag = step.delete
        if (step.create > 0 || step.delete > 0) invariants.listingLagInjected = true
      }
      is WorldStep.DriveFull -> world.drive.full = step.full
      is WorldStep.Thresholds ->
          device.tuning.thresholds = CompactionThresholds(step.changeCount, BYTES_RULE_OFF)
      is WorldStep.Interleave -> interleave(step)
      is WorldStep.RepairProbe -> repairProbe(step)
      is WorldStep.StaleConfirmProbe -> staleConfirmProbe(step)
      is WorldStep.Join -> join(step)
      is WorldStep.EraseAccount -> eraseAccount(step)
      is WorldStep.FreshStart -> freshStart(device)
      is WorldStep.GoOffline -> device.setNetwork(false)
      is WorldStep.GoOnline -> device.setNetwork(true)
      is WorldStep.AcknowledgeNotice -> acknowledgeNotice(device)
    }
  }

  /**
   * The person confirms Borrar on a settled world (the fresh authentication needs the network) and
   * the erasure runs: a process death inside it is finished by the phone's own resumer after the
   * restart, and an erasure that ends incomplete is run again by the person. Afterwards the device
   * is signed out over its guest, and the other devices find the marker at their next listing. A
   * device that was offline across it stays offline until a step brings it back.
   */
  private suspend fun eraseAccount(step: WorldStep.EraseAccount) {
    val device = world[step.device]
    if (!(device.isBooted && device.isGoogleOpen)) {
      return world.log.add("  skipped: device ${device.index} holds nothing to erase")
    }
    val offline = world.devices.filter { it.isBooted && !it.network.available.value }
    world.settleToIdle("before device ${device.index} erases") { writes.recordAll(world) }
    offline.forEach { it.setNetwork(false) }
    facts.offlineAcrossErase += offline.size
    val outcome = device.erase(afterReauthentication = { step.kill?.arm(device) })
    if (outcome == null) facts.erasuresKilled++
    device.disarm()
    var runs = 0
    while (device.retainedRecord()?.googleErasePending != null) {
      check(runs++ < MAX_ERASE_RUNS) { "The erasure of device ${device.index} never finished" }
      device.advance(RESUME_WAIT)
      if (device.retainedRecord()?.googleErasePending != null) device.erase()
    }
    facts.erasures++
  }

  /**
   * The person signs the device in again with the account after it left it: from a settled world,
   * it joins the dataset Drive holds or, when Drive holds only markers, starts a new one.
   */
  private suspend fun freshStart(device: SimDevice) {
    if (!device.isBooted || device.isGoogleOpen) return world.log.add("  skipped: not signed out")
    world.settleToIdle("before device ${device.index} starts fresh") { writes.recordAll(world) }
    if (device.retainedRecord() != null || device.isGoogleOpen) {
      return world.log.add("  skipped: device ${device.index} still holds the account")
    }
    if (device.startOver() is StartedOver.Created) writes.newEpoch()
    facts.freshStarts++
  }

  private suspend fun acknowledgeNotice(device: SimDevice) {
    if (!device.isBooted || device.erasedElsewhereNotice() == null) {
      return world.log.add("  skipped: nothing to acknowledge")
    }
    device.acknowledgeNotice()
    facts.acknowledged++
  }

  /**
   * A probe leaves the world settled, which is when the repaired state must already hold: this
   * checks it there, not only at the end, where a later random step may have hidden a repair that
   * did not happen.
   */
  private suspend fun repairProbe(step: WorldStep.RepairProbe) {
    if (!takesPart(step.device, step.other)) return skipForErasure(step)
    if (play { probes.run(step) }) facts.repairs += step.repair
    checkSettled(Invariant.Repairs, Invariant.Convergence)
  }

  /** Like a repair probe, the stale confirm must already be reconciled where it settles. */
  private suspend fun staleConfirmProbe(step: WorldStep.StaleConfirmProbe) {
    if (!takesPart(step.device, step.other)) return skipForErasure(step)
    if (play { probes.staleConfirm(step) }) facts.staleConfirms++
    checkSettled(Invariant.Occurrences, Invariant.Convergence)
  }

  /**
   * Whether the composite steps may play between [devices]: each is covered by the shared checks,
   * and, once an account was erased, Drive holds a dataset again for them to share.
   */
  private fun takesPart(vararg devices: Int): Boolean {
    if (!world.erased) return true
    val participating = world.participants().map { it.index }
    return devices.all { it in participating } && world.driveHoldsBase()
  }

  private fun skipForErasure(step: WorldStep) =
      world.log.add("  skipped: ${step.kind} needs devices an erasure left out")

  private suspend fun play(probe: suspend () -> Boolean): Boolean {
    val hit =
        try {
          probe()
        } catch (error: CancellationException) {
          if (world.devices.none { it.killed }) throw error
          world.log.add("  the probe was cut short by a kill")
          false
        }
    probes.restore()
    return hit
  }

  private fun checkSettled(vararg checked: Invariant) {
    writes.recordAll(world)
    val broken = invariants.violations().filter { it.invariant in checked }
    if (broken.isNotEmpty()) fail(invariants.report(broken))
  }

  private suspend fun offline(device: SimDevice, duration: Duration) {
    device.setNetwork(false)
    world.advance(duration)
    device.setNetwork(true)
    world.advance(1.seconds)
  }

  /**
   * The production join, as `SimWorld.join` runs it, from a world that is normal first. A kill
   * fired inside it leaves the device where recovery puts it: if that is not the joined dataset,
   * the person is offered the join again and takes it.
   */
  private suspend fun join(step: WorldStep.Join) {
    world.settleToIdle("before device ${step.device} joins") { writes.recordAll(world) }
    val device = world[step.device]
    device.boot()
    repeat(step.guestMovimientos) { device.insertMovimiento(GUEST_MINOR * (it + 1), it + 1) }
    device.linkAccount()
    var kill = step.kill
    repeat(MAX_JOIN_ATTEMPTS) {
      if (device.isGoogleOpen) return@repeat
      val offer =
          device.inspect() as? AssociationInspection.Join
              ?: fail("Device ${device.index} was offered something else than the join")
      kill?.let {
        device.arm(it)
        kill = null
      }
      val result =
          try {
            device.association().join(offer.datasetId).await()
          } catch (error: CancellationException) {
            if (!device.killed) throw error
            null
          }
      if (device.killed) {
        device.restart()
      } else {
        check(result != null) { "The join of device ${device.index} failed" }
        device.settleUntil("the joined dataset opens") { device.isGoogleOpen }
      }
    }
    check(device.isGoogleOpen) { "Device ${device.index} never joined" }
    device.foreground()
    device.log.add("joined")
    device.settle()
  }

  /**
   * Holds [WorldStep.Interleave.device] at a checkpoint of an upload, lets the other device add a
   * movimiento and upload it, and releases the holder. When the holder was in the middle of a
   * compaction, whatever the other device created meanwhile is registered with the invariants: it
   * is in no manifest the compaction holds, so it must survive that compaction's cleanup.
   */
  private suspend fun interleave(step: WorldStep.Interleave) {
    if (!takesPart(step.device, step.other)) return skipForErasure(step)
    val holder = world[step.device]
    val other = world[step.other]
    val thresholds = holder.tuning.thresholds
    holder.tuning.thresholds = CompactionThresholds(1, BYTES_RULE_OFF)
    val gate = holder.suspendAt(step.point, step.nth)
    actions.cashLike(holder, 0)?.let { actions.insertMovimiento(holder, step.minor, 2, it) }
    world.launch(holder) { backUpNow() }
    var waited = Duration.ZERO
    while (!gate.isHeld && !holder.killed && waited < HOLD_LIMIT) {
      world.advance(1.seconds)
      waited += 1.seconds
    }
    val compaction = if (gate.isHeld) heldCompaction(holder) else null
    val auditAtHold = world.drive.audit.size
    if (gate.isHeld) {
      world.run(other) {
        actions.cashLike(this, 0)?.let { actions.insertMovimiento(this, step.minor + 1, 3, it) }
        backUpNow()
        settle()
      }
    }
    gate.release()
    world.advance(30.seconds)
    holder.tuning.thresholds = thresholds
    if (compaction != null) watchForeignChanges(holder, other, compaction, auditAtHold)
  }

  private fun heldCompaction(holder: SimDevice): HeldCompaction? {
    val state = holder.stateStore().current() ?: return null
    if (state.compactionPhase == CompactionPhase.None) return null
    val staged = state.staged
    val baseId = if (staged?.kind == SyncFileKind.Base) staged.fileId else state.verifiedBaseFileId
    baseId ?: return null
    val created =
        world.drive.audit.filterIsInstance<DriveEvent.Created>().firstOrNull { it.id == baseId }
    return HeldCompaction(baseId, created?.seq ?: world.drive.audit.size)
  }

  /**
   * The base the holder was in the middle of is the first one it created from [compaction]'s point
   * on, or the window would name a later compaction that did list the change.
   */
  private fun watchForeignChanges(
      holder: SimDevice,
      other: SimDevice,
      compaction: HeldCompaction,
      auditAtHold: Int,
  ) {
    val created = world.drive.audit.filterIsInstance<DriveEvent.Created>()
    val base = created.firstOrNull {
      it.seq >= compaction.fromSeq &&
          it.device == holder.index &&
          it.properties.kind == SyncFileKind.Base
    }
    if (base?.id != compaction.baseId) return
    created
        .filter {
          it.seq >= auditAtHold &&
              it.device == other.index &&
              it.properties.kind == SyncFileKind.Change
        }
        .forEach {
          invariants.watchForeignChange(it.id, holder.index, compaction.fromSeq)
          facts.watchedChanges++
        }
  }

  private suspend fun afterStep() {
    writes.recordAll(world)
    world.checkNoFailures()
    world.devices.forEach { device ->
      if (!device.isBooted) return@forEach
      val telemetry = device.telemetry
      val crumbs = telemetry.crumbs.drop(crumbsLogged[device.index]).map { it.message() }
      val events =
          telemetry.events.drop(eventsLogged[device.index]).map {
            "${it.key}:${it.reason}:${it.step}"
          }
      crumbsLogged[device.index] = telemetry.crumbs.size
      eventsLogged[device.index] = telemetry.events.size
      if (crumbs.isNotEmpty() || events.isNotEmpty()) {
        device.log.add("  sync: $crumbs events=$events")
      }
      val pause = device.pauseNow()
      if (pause != lastPause[device.index]) device.log.add("  pause: $pause")
      lastPause[device.index] = pause
      noteForeignBases(device)
    }
    if (watchesGuests) {
      world.devices.forEach { invariants.guest.observe(it) }
      world.restartKilled()
    }
  }

  private fun noteForeignBases(device: SimDevice) {
    if (!device.isGoogleOpen || facts.foreignBaseApplied) return
    val applied = device.stateStore().appliedFiles().filterValues { it == SyncFileKind.Base }.keys
    facts.foreignBaseApplied =
        world.drive.audit.filterIsInstance<DriveEvent.Created>().any {
          it.id in applied && it.device != device.index
        }
  }

  private suspend fun quiesce() {
    world.log.add("quiesce")
    world.devices.forEach {
      it.disarm()
      it.restartIfKilled()
    }
    world.settleToIdle("the quiescence") { writes.recordAll(world) }
  }

  private fun collect() {
    world.devices.forEach {
      facts.reactions += it.erasureWindows.count { window -> window.kind == ErasureKind.Reaction }
      facts.kills += it.kills
      if (it.telemetry.crumbs.any { crumb -> crumb.message().contains("compaction.verified") }) {
        facts.devicesThatCompacted++
      }
    }
    world.participants().forEach { device ->
      val status = device.inSession<SyncCoordinator>().status.value
      if (status !is SyncStatus.UpToDate && status !is SyncStatus.SomeFilesUnreadable) {
        fail("Device ${device.index} ended $status")
      }
    }
  }
}

/** What a played world did and how it ended; [failure] is `null` when every invariant held. */
internal class WorldPlaythrough(
    val scenario: WorldScenario,
    val failure: Throwable?,
    val log: String,
    val driveHistory: String,
    val datasetIds: List<List<String>>,
    val hashes: List<String>,
    val facts: WorldFacts,
) {
  /** Everything needed to understand and replay a failed seed. */
  fun report(): String =
      "FAILED seed=${scenario.seed} $scenario\n$failure\n" +
          "replay: ./gradlew :shared:testAndroidHostTest --tests '*WorldSimulationTest*' " +
          "-Ptallybook.simWorldSeed=${scenario.seed}\n" +
          "steps:\n${scenario.listing()}\n" +
          "Drive history:\n$driveHistory\nlog:\n$log"
}

private class WorldTrace(
    val log: String,
    val driveHistory: String,
    val datasetIds: List<List<String>>,
    val hashes: List<String>,
)

/** Plays [scenario] in its own virtual time and directory, and never throws. */
@Suppress("TooGenericExceptionCaught")
internal fun playWorld(
    scenario: WorldScenario,
    beforeChecks: suspend SimWorld.() -> Unit = {},
): WorldPlaythrough {
  var failure: Throwable? = null
  var facts = WorldFacts()
  val trace =
      runWorld(
          scenario.setup.deviceCount,
          datasetIds = scenario.setup.race?.datasetIds.orEmpty(),
          seed = scenario.seed,
      ) {
        val runner = WorldRunner(scenario, this)
        facts = runner.facts
        try {
          runner.run(beforeChecks)
        } catch (error: Throwable) {
          failure = error
        }
        WorldTrace(
            log.text(),
            driveHistory(),
            devices.map { device -> device.datasetIds.issued.map { it.value } },
            if (failure == null) localHashes() else emptyList(),
        )
      }
  return WorldPlaythrough(
      scenario,
      failure,
      trace.log,
      trace.driveHistory,
      trace.datasetIds,
      trace.hashes,
      facts,
  )
}
