package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.occurrenceMovimientoId
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import kotlinx.datetime.LocalDate

/** One write a device made: the aggregate as the device held it, stamped with its own node. */
internal class WriteEntry(
    val device: Int,
    val key: AggregateKey,
    val stamp: ChangeStamp,
    val line: String,
) {
  override fun toString(): String = "d$device ${key.table}:${key.id} @$stamp"
}

/** An occurrence of a recurrencia some device confirmed, which must exist once everywhere. */
internal class ConfirmedOccurrence(
    val recurrenciaId: String,
    val fechaAncla: LocalDate,
    val occurrence: LocalDate,
) {
  val movimientoId: String = occurrenceMovimientoId(recurrenciaId, fechaAncla, occurrence)
}

/**
 * What the devices of a world wrote, kept apart from the code under test so a lost write is seen
 * even when every device agrees. Call [record] after every local step of a device, including a step
 * that only lets time pass: the device's own rows are read back then, and a row whose stamp moved
 * (the clock guard restamps rows written while the clock was wrong, which can lower them) is logged
 * under its new stamp, because the old one no longer exists anywhere and would read as a lost
 * write.
 *
 * Only the latest own write of a key is kept per device: a later write of the same key by anyone
 * has a higher stamp, so the latest is the one a final row must not fall below.
 */
internal class WriteLog {
  private val latest = LinkedHashMap<Pair<Int, AggregateKey>, WriteEntry>()
  private val confirmations = mutableListOf<ConfirmedOccurrence>()

  val entries: List<WriteEntry>
    get() = latest.values.toList()

  val occurrences: List<ConfirmedOccurrence>
    get() = confirmations.toList()

  /**
   * Logs the rows of [device]'s open Google dataset that carry its node. A device a kill fired on
   * and nobody restarted yet has nothing to read: its drivers answer with cancellation.
   */
  fun record(device: SimDevice) {
    if (!device.isBooted || device.killed) return
    if (!device.isGoogleOpen) {
      // What a device wrote into a dataset it left is no promise of the dataset that follows.
      if (device.leftAccount) forget(device.index)
      return
    }
    val own =
        device.inSession<TallybookDatabase>().selectAllAggregates().filter {
          it.stamp.value.endsWith(device.identity.node)
        }
    log(device.index, own)
  }

  fun recordAll(world: SimWorld) = world.devices.forEach(::record)

  /** Forgets what [device] wrote: it left the dataset, whose rows another epoch does not keep. */
  fun forget(device: Int) {
    latest.keys.removeAll { it.first == device }
  }

  /**
   * A new dataset epoch begins after an erase: nothing written or confirmed before it is a promise
   * of the dataset a fresh start creates.
   */
  fun newEpoch() {
    latest.clear()
    confirmations.clear()
  }

  /** Logs [aggregates] as writes of [device], whatever their stamps say. */
  fun log(device: Int, aggregates: Collection<SyncAggregate>) {
    aggregates.forEach { aggregate ->
      val line = CanonicalContent.line(aggregate) ?: return@forEach
      latest[device to aggregate.key] = WriteEntry(device, aggregate.key, aggregate.stamp, line)
    }
  }

  /** Remembers that an occurrence was confirmed, for the occurrence invariant. */
  fun confirmed(recurrenciaId: String, fechaAncla: LocalDate, occurrence: LocalDate) {
    confirmations += ConfirmedOccurrence(recurrenciaId, fechaAncla, occurrence)
  }
}
