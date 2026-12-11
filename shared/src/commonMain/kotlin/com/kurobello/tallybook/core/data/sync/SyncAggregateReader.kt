package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.SyncTable
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** Turns one aggregate line into a validated [SyncAggregate], failing with a typed error. */
internal object SyncAggregateReader {
  private val json = Json
  private val rootFields = setOf("table", "root", "children")
  private val childFields = setOf("table", "row")

  private val integerColumns: Map<String, List<String>> =
      SyncTables.all.associate { it.name to it.serializer.descriptor.integerNames() }

  fun parse(text: String): JsonElement =
      try {
        json.parseToJsonElement(text)
      } catch (_: SerializationException) {
        fail(SyncDecodeError.Malformed)
      }

  fun read(line: String): SyncAggregate {
    val entry = entryOf(parse(line), rootFields)
    val table = tableOf(entry)
    if (!table.isRoot) fail(SyncDecodeError.Malformed)
    val root = decodeRow(table, entry["root"]) as? SyncRoot ?: fail(SyncDecodeError.Malformed)
    val children =
        (entry["children"] as? JsonArray ?: fail(SyncDecodeError.Malformed)).map {
          readChild(table, it)
        }
    for (row in children + root) SyncRowValidation.error(row)?.let(::fail)
    if (children.any { it.parentId != root.key.id }) fail(SyncDecodeError.Malformed)
    if (children.zipWithNext().any { (a, b) -> a.key >= b.key }) fail(SyncDecodeError.KeyOrder)
    return SyncAggregate(root.key, root, children)
  }

  private fun readChild(parent: SyncTable<*>, element: JsonElement): SyncChild {
    val entry = entryOf(element, childFields)
    val table = tableOf(entry)
    if (table.parent != parent) fail(SyncDecodeError.Malformed)
    return decodeRow(table, entry["row"]) as? SyncChild ?: fail(SyncDecodeError.Malformed)
  }

  private fun entryOf(element: JsonElement, fields: Set<String>): JsonObject {
    val entry = element as? JsonObject ?: fail(SyncDecodeError.Malformed)
    if (entry.keys != fields) fail(SyncDecodeError.Malformed)
    return entry
  }

  private fun tableOf(entry: JsonObject): SyncTable<*> =
      (entry["table"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(SyncTables::byName)
          ?: fail(SyncDecodeError.Malformed)

  // Tree decoding reads a quoted number as a number, so integer columns are checked beforehand.
  private fun decodeRow(table: SyncTable<*>, element: JsonElement?): SyncRow {
    val row = element as? JsonObject ?: fail(SyncDecodeError.Malformed)
    if (integerColumns.getValue(table.name).any { (row[it] as? JsonPrimitive)?.isString == true }) {
      fail(SyncDecodeError.Malformed)
    }
    return try {
      json.decodeFromJsonElement(table.serializer, row)
    } catch (_: SerializationException) {
      fail(SyncDecodeError.Malformed)
    }
  }

  private fun SerialDescriptor.integerNames(): List<String> =
      (0 until elementsCount)
          .filter { getElementDescriptor(it).kind == PrimitiveKind.LONG }
          .map { getElementName(it) }
}
