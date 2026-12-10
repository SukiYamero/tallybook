package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CancellationException

/**
 * Watches the guest file of every device across an erase or a reaction. While a device holds a
 * healthy dataset whose claim on the guest is `None`, the guest file is the person's own and
 * [observe] remembers its bytes; the first time the device is seen without the account after that
 * (it erased, or it reacted to another device's erase), the file must be what it was. A `Moved`
 * copy is the account's data, deleted by every erasure on purpose, so it is never a baseline.
 */
internal class GuestWatch {
  private val baselines = mutableMapOf<Int, List<Byte>?>()
  private val changed = mutableListOf<String>()

  /** Flagged changes, one text each. */
  val changes: List<String>
    get() = changed.toList()

  /** Remembers or checks the guest file of [device]; call it after every step of a world. */
  suspend fun observe(device: SimDevice) {
    if (!device.isBooted || device.killed) return
    // Reading the store lets the scheduler run, and a kill armed on the device may fire meanwhile.
    val record =
        try {
          device.retainedRecord()
        } catch (error: CancellationException) {
          if (!device.killed) throw error
          return
        }
    when {
      record != null &&
          record.guestClaim == GuestClaim.None &&
          record.erasedElsewhere == null &&
          record.googleErasePending == null -> baselines[device.index] = device.guestBytes()
      record == null && device.leftAccount && device.index in baselines -> verify(device)
    }
  }

  /** Remembers the guest file of [device] as it is now, whatever its record says. */
  fun baseline(device: SimDevice) {
    baselines[device.index] = device.guestBytes()
  }

  /**
   * Flags the device if its guest file is not the remembered one; the baseline is then spent. A
   * phone that had no guest file gets a fresh seeded one when the guest first opens, which touches
   * no data of the person, so only a baseline with a file is judged.
   */
  fun verify(device: SimDevice) {
    val before = baselines.remove(device.index) ?: return
    val after = device.guestBytes()
    if (before != after) {
      changed += "device ${device.index}'s guest file changed across its erase or reaction"
    }
  }
}

/** The bytes of the guest file at rest, `null` when there is none. */
internal fun SimDevice.guestBytes(): List<Byte>? =
    LocalDataBed(dataDirectory)
        .databaseFile(Dataset.Guest)
        .takeIf { it.exists() }
        ?.readBytes()
        ?.toList()
