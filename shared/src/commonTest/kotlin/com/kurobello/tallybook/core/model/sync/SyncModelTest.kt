package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class SyncModelTest {

  private val stamp = ChangeStamp.of(1_767_261_600_000, 1, "0123456789abcdef")

  @Test
  fun aggregateKeysOrderByTableThenId() {
    val keys =
        listOf(
            AggregateKey("movimiento", "b"),
            AggregateKey("cuenta", "z"),
            AggregateKey("movimiento", "a"),
        )

    assertEquals(
        listOf(
            AggregateKey("cuenta", "z"),
            AggregateKey("movimiento", "a"),
            AggregateKey("movimiento", "b"),
        ),
        keys.sorted(),
    )
  }

  @Test
  fun aggregateStampIsTheRootsUpdatedAt() {
    val aggregate = SyncAggregate.of(etiqueta("tag"))

    assertEquals(stamp, aggregate.stamp)
    assertEquals(AggregateKey("etiqueta", "tag"), aggregate.key)
  }

  @Test
  fun aggregateFactorySortsChildrenByKey() {
    val aggregate =
        SyncAggregate.of(
            movimiento("mov"),
            listOf(
                MovimientoEtiquetaRow("mov", "tag-b", 1),
                MovimientoEtiquetaRow("mov", "tag-a", 0),
            ),
        )

    assertEquals(listOf("mov:tag-a", "mov:tag-b"), aggregate.children.map { it.key.id })
  }

  @Test
  fun aggregateRejectsUnsortedForeignOrMismatchedParts() {
    val root = movimiento("mov")
    val a = MovimientoEtiquetaRow("mov", "tag-a", 0)
    val b = MovimientoEtiquetaRow("mov", "tag-b", 1)

    assertFailsWith<IllegalArgumentException> { SyncAggregate(root.key, root, listOf(b, a)) }
    assertFailsWith<IllegalArgumentException> { SyncAggregate(root.key, root, listOf(a, a)) }
    assertFailsWith<IllegalArgumentException> {
      SyncAggregate(root.key, root, listOf(MovimientoEtiquetaRow("other", "tag-a", 0)))
    }
    assertFailsWith<IllegalArgumentException> {
      SyncAggregate(AggregateKey("movimiento", "other"), root)
    }
  }

  @Test
  fun aggregateRejectsAMalformedRootStamp() {
    assertFailsWith<IllegalArgumentException> {
      SyncAggregate.of(etiqueta("tag").copy(updatedAt = "not a stamp"))
    }
  }

  @Test
  fun tablesMarkRootsAndChildren() {
    assertEquals(
        listOf(
            "movimiento",
            "categoria",
            "etiqueta",
            "cuenta",
            "transferencia",
            "recurrencia",
            "presupuesto",
            "correccion_frase",
            "dataset_preference",
        ),
        SyncTables.roots.map { it.name },
    )
    assertEquals(
        mapOf("movimiento_etiqueta" to "movimiento", "recurrencia_etiqueta" to "recurrencia"),
        SyncTables.children.associate { it.name to checkNotNull(it.parent).name },
    )
    assertEquals(SyncTables.Cuenta, SyncTables.byName("cuenta"))
    assertNull(SyncTables.byName("saldo"))
  }

  @Test
  fun fileKindsUseTheirLowercaseNameOnTheWire() {
    assertEquals(listOf("base", "change"), SyncFileKind.entries.map { it.wireName })
    assertEquals(SyncFileKind.Change, SyncFileKind.fromWireName("change"))
    assertNull(SyncFileKind.fromWireName("Base"))
  }

  @Test
  fun defaultCheckpointsDoNothing() = runTest {
    SyncCheckpoints.None.reached(SyncCheckpoint.AssociationStep(2))
  }

  private fun etiqueta(id: String) =
      EtiquetaRow(id, "Viaje", null, "2026-01-01T00:00:00Z", stamp.value, null)

  private fun movimiento(id: String) =
      MovimientoRow(
          id = id,
          tipo = "GASTO",
          montoMinor = 1,
          fecha = "2026-01-01",
          descripcion = null,
          createdAt = "2026-01-01T00:00:00Z",
          titulo = null,
          categoriaId = "cat",
          cuentaId = "cue",
          medioPago = "EFECTIVO",
          recurrenciaId = null,
          updatedAt = stamp.value,
          deletedAt = null,
      )
}
