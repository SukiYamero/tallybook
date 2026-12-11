package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant

/** The `tallybookKind` of the Drive file that states which datasets their owner erased. */
const val ERASE_MARKER_KIND = "erase-marker"

/** No earlier layout shipped; any change to the marker's properties must bump this. */
const val ERASE_MARKER_FORMAT_VERSION = 1

const val MAX_MARKER_IDS = 60
const val MAX_ID_PROPERTIES = 20
const val MAX_DEVICE_CHARS = 40
const val MAX_DEVICE_BYTES = 100

/** What an erase marker states. [device] is already sanitized; see [sanitizeDeviceName]. */
data class EraseMarkerData(
    val datasetIds: Set<DatasetId>,
    val erasedAt: Instant,
    val device: String?,
) {
  // The ids and the device name identify a person's data and must not reach logs.
  override fun toString(): String = "EraseMarkerData(ids=${datasetIds.size})"
}

/**
 * Makes a device name safe to store and show: control characters and malformed surrogates are
 * dropped, and the name is cut to [MAX_DEVICE_CHARS] code points and [MAX_DEVICE_BYTES] UTF-8 bytes
 * without splitting a code point. `null` when nothing is left.
 */
fun sanitizeDeviceName(raw: String?): String? {
  val clean = raw?.filterNot(Char::isISOControl)?.trim().orEmpty()
  val units = codePoints(clean).take(MAX_DEVICE_CHARS)
  val withinBytes =
      units
          .runningFold(0) { bytes, unit -> bytes + unit.encodeToByteArray().size }
          .drop(1)
          .count { it <= MAX_DEVICE_BYTES }
  return units.take(withinBytes).joinToString("").trim().takeIf(String::isNotEmpty)
}

/** The code points of [text] as strings; a malformed surrogate is dropped. */
private fun codePoints(text: String): List<String> = buildList {
  var index = 0
  while (index < text.length) {
    val length = codePointLength(text, index)
    if (length == 2 || !text[index].isSurrogate()) add(text.substring(index, index + length))
    index += length
  }
}

private fun codePointLength(text: String, index: Int): Int =
    if (
        text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
    ) {
      2
    } else {
      1
    }
