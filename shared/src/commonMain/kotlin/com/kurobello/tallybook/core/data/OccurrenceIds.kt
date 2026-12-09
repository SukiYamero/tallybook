package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.data.sync.sha256Digest
import kotlinx.datetime.LocalDate

private const val OCCURRENCE_ID_PREFIX = "occ-"
private const val OCCURRENCE_ID_HEX_LENGTH = 32

/**
 * The movimiento id of one confirmed occurrence of a recurrencia: every device confirming the same
 * occurrence writes the same row, which is what lets the merge keep one movimiento. [fechaAncla]
 * keeps a re-dated series from colliding with an earlier confirm of the same date.
 *
 * Stable across devices, platforms and releases: changing the input layout, the hash or the length
 * would give one occurrence two ids and break the one-movimiento rule for rows already synced.
 */
internal fun occurrenceMovimientoId(
    recurrenciaId: String,
    fechaAncla: LocalDate,
    occurrence: LocalDate,
): String {
  val digest = sha256Digest()
  digest.update("occ\n$recurrenciaId\n$fechaAncla\n$occurrence".encodeToByteArray())
  return OCCURRENCE_ID_PREFIX + digest.hex().take(OCCURRENCE_ID_HEX_LENGTH)
}
