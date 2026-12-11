package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.data.sync.sha256Digest
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * The deterministic digest of a dataset's synced content: equal on every device and platform that
 * holds the same data, different as soon as any synced column, aggregate or child differs.
 *
 * The byte stream is [HEADER] followed by one line per non-`SEED` aggregate, in key order:
 * ```
 * {"table":"<root table>","root":<row>,"children":[{"table":"<child table>","row":<row>},...]}\n
 * ```
 *
 * Each `<row>` is a JSON object with the row's columns in declaration order under their stored
 * names, no whitespace, `null` written explicitly and every integer as a plain decimal. Strings are
 * UTF-8; only `"`, `\` and control characters below U+0020 are escaped (as `\"`, `\\` and lowercase
 * `\u00xx`), so the bytes never depend on an encoder's escaping or number formatting. Any change to
 * this form changes every hash and is a `formatVersion` change.
 */
object CanonicalContent {
  private const val HEADER = "tallybook-canonical-v1\n"
  private const val LAST_CONTROL_CHAR = 0x1f
  private const val HEX_RADIX = 16
  private const val ESCAPE_DIGITS = 4

  private val json = Json

  /**
   * SHA-256 hex of [sortedAggregates], which must be strictly ascending by [SyncAggregate.key]. The
   * order is checked while streaming and a violation throws [IllegalArgumentException] instead of
   * being sorted, so a large dataset is never held twice. Aggregates stamped [ChangeStamp.SEED]
   * contribute nothing, and a system categoría contributes every column but `nombre`, which each
   * device localizes.
   */
  fun hash(sortedAggregates: Sequence<SyncAggregate>): String {
    val digest = sha256Digest()
    digest.update(HEADER.encodeToByteArray())
    var previous: AggregateKey? = null
    for (aggregate in sortedAggregates) {
      require(previous == null || previous < aggregate.key) {
        "Aggregates must be strictly ascending by key: ${aggregate.key} follows $previous"
      }
      previous = aggregate.key
      line(aggregate)?.let { digest.update(it.encodeToByteArray()) }
    }
    return digest.hex()
  }

  internal fun line(aggregate: SyncAggregate): String? {
    if (aggregate.stamp == ChangeStamp.SEED) return null
    return buildString {
      append("{\"table\":")
      appendString(aggregate.key.table)
      append(",\"root\":")
      appendElement(rowObject(aggregate.root))
      append(",\"children\":[")
      aggregate.children.forEachIndexed { index, child ->
        if (index > 0) append(',')
        append("{\"table\":")
        appendString(child.key.table)
        append(",\"row\":")
        appendElement(rowObject(child))
        append('}')
      }
      append("]}\n")
    }
  }

  private fun rowObject(row: SyncRow): JsonObject {
    val encoded = encode(row)
    val isSystemCategoria = row is CategoriaRow && row.origen == CategoriaOrigen.SISTEMA.storageKey
    return if (isSystemCategoria) JsonObject(encoded - "nombre") else encoded
  }

  private fun encode(row: SyncRow): JsonObject =
      when (row) {
        is MovimientoRow -> json.encodeToJsonElement(row)
        is MovimientoEtiquetaRow -> json.encodeToJsonElement(row)
        is CategoriaRow -> json.encodeToJsonElement(row)
        is EtiquetaRow -> json.encodeToJsonElement(row)
        is CuentaRow -> json.encodeToJsonElement(row)
        is TransferenciaRow -> json.encodeToJsonElement(row)
        is RecurrenciaRow -> json.encodeToJsonElement(row)
        is RecurrenciaEtiquetaRow -> json.encodeToJsonElement(row)
        is PresupuestoRow -> json.encodeToJsonElement(row)
        is CorreccionFraseRow -> json.encodeToJsonElement(row)
        is DatasetPreferenceRow -> json.encodeToJsonElement(row)
      }.jsonObject

  private fun StringBuilder.appendElement(element: JsonElement) {
    when (element) {
      is JsonNull -> append("null")
      is JsonPrimitive ->
          if (element.isString) appendString(element.content) else append(element.content)
      is JsonObject -> {
        append('{')
        var first = true
        for ((name, value) in element) {
          if (!first) append(',')
          first = false
          appendString(name)
          append(':')
          appendElement(value)
        }
        append('}')
      }
      else -> error("Synced rows are flat, found ${element::class}")
    }
  }

  private fun StringBuilder.appendString(value: String) {
    append('"')
    for (char in value) {
      when {
        char == '"' -> append("\\\"")
        char == '\\' -> append("\\\\")
        char.code <= LAST_CONTROL_CHAR ->
            append("\\u").append(char.code.toString(HEX_RADIX).padStart(ESCAPE_DIGITS, '0'))
        else -> append(char)
      }
    }
    append('"')
  }
}
