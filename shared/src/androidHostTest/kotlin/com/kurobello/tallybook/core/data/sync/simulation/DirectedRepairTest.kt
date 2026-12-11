package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private val CASH = Cuenta.defaultCashId(Moneda.COP)

/**
 * Scenario 8: each merge repair with two devices, one offline while the other deletes what it uses.
 * Both devices end on the same repaired rows and the repair invariant holds.
 */
class DirectedRepairTest {
  /** Both devices know a shared row; device 1 then goes offline while device 0 changes it. */
  private suspend fun SimWorld.offlineSecond(prepare: suspend () -> Unit = {}): Scene {
    joinedPair()
    val scene = Scene(this)
    prepare()
    scene.advance(1.minutes)
    devices.forEach { run(it) { backUpNow() } }
    devices.forEach { run(it) { backUpNow() } }
    devices[1].setNetwork(false)
    return scene
  }

  private suspend fun Scene.reconnect() {
    val (a, b) = world.devices
    b.setNetwork(true)
    writes.recordAll(world)
    run(b) { backUpNow() }
    run(a) { backUpNow() }
    advance(2.minutes)
  }

  private suspend fun Scene.run(device: SimDevice, block: suspend SimDevice.() -> Unit) =
      world.run(device, block)

  @Test
  fun `a cuenta deleted on one device while the other adds a movimiento and a transferencia to it comes back`() =
      runWorld(2) {
        val (a, b) = devices
        var cuenta = ""
        val scene = offlineSecond { cuenta = a.newCuenta("Nequi") }
        a.deleteCuenta(cuenta)
        scene.writes.recordAll(this)
        run(a) { backUpNow() }
        val gasto = b.gastoOn(cuenta, 1_500)
        val transfer = b.transferencia(CASH, cuenta, 700)
        scene.reconnect()
        settleToIdle("the repair")

        devices.forEach {
          assertEquals(
              true,
              cuentas(it.index)[cuenta],
              "device ${it.index} revived the cuenta, archived",
          )
          assertTrue(gasto in liveMovimientoIds(it.index))
          assertTrue(transfer in liveTransferenciaIds(it.index))
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `a categoria deleted on one device while the other uses and budgets it comes back`() =
      runWorld(2) {
        val (a, b) = devices
        var categoria = ""
        val scene = offlineSecond { categoria = a.newCategoria("Mascotas") }
        a.deleteCategoria(categoria)
        run(a) { backUpNow() }
        val gasto = b.gastoOn(CASH, 2_500, categoriaId = categoria)
        val presupuesto = b.newPresupuesto(categoria, 100_000)
        scene.reconnect()
        settleToIdle("the repair")

        devices.forEach { device ->
          val row =
              aggregates(device.index)
                  .map { it.root }
                  .filterIsInstance<CategoriaRow>()
                  .single { it.id == categoria }
          assertEquals(null, row.deletedAt, "device ${device.index} revived the categoria")
          assertTrue(gasto in liveMovimientoIds(device.index))
          assertEquals(listOf(presupuesto), livePresupuestos(device.index).map { it.id })
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `a tag deleted on one device while the other links it is unlinked on both`() =
      runWorld(2) {
        val (a, b) = devices
        var etiqueta = ""
        val scene = offlineSecond { etiqueta = a.newEtiqueta("viaje") }
        a.deleteEtiqueta(etiqueta)
        run(a) { backUpNow() }
        val gasto = b.gastoOn(CASH, 3_500, etiquetaIds = listOf(etiqueta))
        scene.reconnect()
        settleToIdle("the repair")

        devices.forEach { device ->
          assertTrue(gasto in liveMovimientoIds(device.index))
          assertEquals(emptyList(), etiquetasOf(device.index, gasto), "device ${device.index}")
          val row =
              aggregates(device.index)
                  .map { it.root }
                  .filterIsInstance<EtiquetaRow>()
                  .single { it.id == etiqueta }
          assertTrue(row.deletedAt != null, "the tag stays deleted")
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `the same budget created on both devices ends as one`() =
      runWorld(2) {
        val (a, b) = devices
        var categoria = ""
        val scene = offlineSecond { categoria = a.newCategoria("Mercado") }
        a.newPresupuesto(categoria, 100_000)
        run(a) { backUpNow() }
        b.newPresupuesto(categoria, 200_000)
        scene.reconnect()
        settleToIdle("the repair")

        val held = devices.map { device -> livePresupuestos(device.index).map { it.id } }
        assertEquals(1, held[0].size, "one live budget for the categoria: $held")
        assertEquals(held[0], held[1])
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `the last two cuentas each archived on one device leave an active one`() =
      lastTwoCuentas { device, id ->
        device.archiveCuenta(id)
      }

  @Test
  fun `the last two cuentas, one archived and one deleted, leave an active one`() =
      lastTwoCuentas { device, id ->
        if (device.index == 0) device.archiveCuenta(id) else device.deleteCuenta(id)
      }

  private fun lastTwoCuentas(remove: suspend (SimDevice, String) -> Unit) =
      runWorld(2) {
        val (a, b) = devices
        var other = ""
        val scene = offlineSecond { other = a.newCuenta("Nequi") }
        remove(a, CASH)
        run(a) { backUpNow() }
        remove(b, other)
        scene.reconnect()
        settleToIdle("the repair")

        devices.forEach { device ->
          assertTrue(
              cuentas(device.index).values.any { archived -> !archived },
              "device ${device.index} holds an active cuenta: ${cuentas(device.index)}",
          )
        }
        assertEquals(cuentas(0), cuentas(1))
        // The invariants' own final compaction writes to the default cash cuenta.
        if (cuentas(0).getValue(CASH)) {
          a.unarchiveCuenta(CASH)
          scene.writes.recordAll(this)
          settleToIdle("the person's fix")
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `a join whose guest brings a duplicate budget repairs it before the session opens`() =
      runWorld(2) {
        associateFirst(Association.Seeds)
        val (first, joiner) = devices
        val scene = Scene(this)
        joiner.boot()
        val categorias =
            assertIs<DataOutcome.Success<List<Categoria>>>(
                first.inSession<CategoriaRepository>().getAll()
            )
        val categoria = categorias.data.first { it.id != CATEGORIA_OTROS_ID }.id
        first.newPresupuesto(categoria, 100_000)
        run(first) { backUpNow() }
        joiner.newPresupuesto(categoria, 300_000)
        joiner.linkAccount()
        val offer = joiner.inspect()
        assertIs<AssociationInspection.Join>(offer)
        val joined = joiner.association().join(offer.datasetId)
        assertTrue(joined.await() != null)
        joiner.settleUntil("the joined dataset opens") { joiner.isGoogleOpen }

        assertEquals(
            1,
            livePresupuestos(joiner.index).size,
            "one live budget the moment the session opens",
        )
        joiner.foreground()
        scene.advance(2.minutes)
        settleToIdle("the join")
        assertEquals(livePresupuestos(0).map { it.id }, livePresupuestos(1).map { it.id })
        scene.writes.recordAll(this)
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }
}
