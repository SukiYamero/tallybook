package com.kurobello.tallybook.core.data.platform

/**
 * The name of this device as the account's other devices show it. The name is personal: it is only
 * written to the account's own hidden Drive and never to a log, a report or a `toString`.
 */
interface DeviceModel {
  /** Already passed through `sanitizeDeviceName`; `null` when there is no usable name. */
  fun name(): String?
}
