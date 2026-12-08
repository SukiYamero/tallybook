package com.kurobello.tallybook.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DataOperationTest {

  @Test
  fun keysAreUniqueAndShaped() {
    val keys = DataOperation.entries.map { it.key }

    assertEquals(keys.size, keys.toSet().size)
    keys.forEach { assertTrue(KEY_SHAPE.matches(it), "Malformed operation key: $it") }
  }

  @Test
  fun criticalSetIsExact() {
    val critical = DataOperation.entries.filter { it.critical }.map { it.key }.toSet()

    assertEquals(
        setOf(
            "movimiento.create",
            "movimiento.createAll",
            "movimiento.update",
            "movimiento.delete",
            "movimiento.restore",
            "transferencia.create",
            "transferencia.update",
            "transferencia.delete",
            "transferencia.restore",
            "recurrencia.confirm",
            "recurrencia.skip",
            "recurrencia.undo",
        ),
        critical,
    )
  }

  @Test
  fun criticalOperationsAreWrites() {
    DataOperation.entries
        .filter { it.critical }
        .forEach { assertEquals(OperationKind.WRITE, it.kind, it.key) }
  }

  private companion object {
    val KEY_SHAPE = Regex("^[a-z][A-Za-z]*\\.[a-z][A-Za-z]*$")
  }
}
