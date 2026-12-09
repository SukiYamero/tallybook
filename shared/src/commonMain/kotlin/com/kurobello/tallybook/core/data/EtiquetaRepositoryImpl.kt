package com.kurobello.tallybook.core.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.kurobello.tallybook.core.database.Etiqueta as DatabaseEtiqueta
import com.kurobello.tallybook.core.database.EtiquetaQueries
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CategoriaRules
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ETIQUETA_DESCRIPCION_MAX
import com.kurobello.tallybook.core.model.Etiqueta
import com.kurobello.tallybook.core.model.EtiquetaWrite
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.text.normalizeOptionalText
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class EtiquetaRepositoryImpl(
    private val database: TallybookDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val idGenerator: IdGenerator,
    private val clock: Clock,
    private val changeClock: ChangeClock,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : EtiquetaRepository {

  private val queries
    get() = database.etiquetaQueries

  override fun observeAll(): Flow<DataOutcome<List<Etiqueta>>> =
      queries
          .selectAllEtiquetas()
          .asFlow()
          .mapToList(dispatcher)
          .map { rows -> rows.toSortedDomain() }
          .asLocalDataOutcome(failures, DataOperation.ETIQUETA_OBSERVE_ALL)

  override suspend fun getAll(): DataOutcome<List<Etiqueta>> =
      runLocalDataOperation(dispatcher, failures, DataOperation.ETIQUETA_GET_ALL) {
        queries.selectAllEtiquetas().executeAsList().toSortedDomain()
      }

  override fun observeMovimientoCounts(moneda: Moneda): Flow<DataOutcome<Map<String, Long>>> =
      queries
          .countMovimientosPorEtiqueta(moneda.name)
          .asFlow()
          .mapToList(dispatcher)
          .map { rows -> rows.associate { it.etiqueta_id to it.movimiento_count } }
          .asLocalDataOutcome(failures, DataOperation.ETIQUETA_OBSERVE_MOVIMIENTO_COUNTS)

  override suspend fun create(nombre: String, descripcion: String?): DataOutcome<EtiquetaWrite> {
    val clean =
        when (val normalized = normalize(nombre, descripcion)) {
          is DataOutcome.Failure -> return normalized
          is DataOutcome.Success -> normalized.data
        }
    return runLocalDataOperation(dispatcher, failures, DataOperation.ETIQUETA_CREATE) {
      database.transactionWithResult {
        val duplicate = queries.findDuplicate(clean.nombre, excludingId = null)
        if (duplicate != null) {
          EtiquetaWrite.Duplicate(duplicate)
        } else {
          val etiqueta =
              Etiqueta(
                  id = idGenerator.next(),
                  nombre = clean.nombre,
                  createdAt = clock.now(),
                  descripcion = clean.descripcion,
              )
          queries.insertEtiqueta(
              etiqueta.id,
              etiqueta.nombre,
              etiqueta.descripcion,
              etiqueta.createdAt.toString(),
              changeClock.next().value,
          )
          EtiquetaWrite.Saved(etiqueta)
        }
      }
    }
  }

  override suspend fun update(
      id: String,
      nombre: String,
      descripcion: String?,
  ): DataOutcome<EtiquetaWrite> {
    val clean =
        when (val normalized = normalize(nombre, descripcion)) {
          is DataOutcome.Failure -> return normalized
          is DataOutcome.Success -> normalized.data
        }
    return runLocalDataOperation(dispatcher, failures, DataOperation.ETIQUETA_UPDATE) {
          database.transactionWithResult {
            val current = queries.selectEtiquetaById(id).executeAsOneOrNull()?.toDomain()
            val renamed =
                current != null &&
                    CategoriaRules.nombreKey(current.nombre) !=
                        CategoriaRules.nombreKey(clean.nombre)
            val duplicate =
                if (renamed) queries.findDuplicate(clean.nombre, excludingId = id) else null
            when {
              current == null -> DataOutcome.Failure(unknownEtiqueta(id))
              duplicate != null -> DataOutcome.Success(EtiquetaWrite.Duplicate(duplicate))
              else -> {
                val updated = current.copy(nombre = clean.nombre, descripcion = clean.descripcion)
                // Any write notifies every etiqueta observer, so unchanged values must not write.
                if (updated != current) {
                  val written =
                      queries.updateEtiqueta(
                          nombre = updated.nombre,
                          descripcion = updated.descripcion,
                          updated_at = changeClock.next().value,
                          id = id,
                      )
                  check(written.value == 1L)
                }
                DataOutcome.Success(EtiquetaWrite.Saved(updated))
              }
            }
          }
        }
        .flatten()
  }

  override suspend fun countMovimientos(id: String): DataOutcome<Long> =
      runLocalDataOperation(dispatcher, failures, DataOperation.ETIQUETA_COUNT_MOVIMIENTOS) {
        queries.countMovimientosForEtiqueta(id).executeAsOne()
      }

  override suspend fun delete(id: String): DataOutcome<Unit> =
      runLocalDataOperation(dispatcher, failures, DataOperation.ETIQUETA_DELETE) {
            database.transactionWithResult {
              if (queries.selectEtiquetaById(id).executeAsOneOrNull() == null) {
                DataOutcome.Failure(unknownEtiqueta(id))
              } else {
                val stamp = changeClock.next().value
                queries.touchMovimientosForEtiqueta(stamp = stamp, etiqueta_id = id)
                queries.deleteLinksForEtiqueta(id)
                queries.touchRecurrenciasForEtiqueta(stamp = stamp, etiqueta_id = id)
                queries.deleteRecurrenciaLinksForEtiqueta(id)
                check(queries.tombstoneEtiqueta(stamp = stamp, id = id).value == 1L)
                DataOutcome.Success(Unit)
              }
            }
          }
          .flatten()
}

private data class EtiquetaFields(val nombre: String, val descripcion: String?)

private fun normalize(nombre: String, descripcion: String?): DataOutcome<EtiquetaFields> {
  val clean = EtiquetaFields(nombre.trim(), descripcion?.normalizeOptionalText())
  val invalid =
      when {
        clean.nombre.isEmpty() -> "Etiqueta nombre must not be blank"
        clean.nombre.length > CategoriaRules.NOMBRE_MAX -> "Etiqueta nombre is too long"
        (clean.descripcion?.length ?: 0) > ETIQUETA_DESCRIPCION_MAX ->
            "Etiqueta descripcion is too long"
        else -> null
      }
  return if (invalid != null) DataOutcome.Failure(DataError.InvalidInput(invalid))
  else DataOutcome.Success(clean)
}

private fun EtiquetaQueries.findDuplicate(nombre: String, excludingId: String?): Etiqueta? {
  val key = CategoriaRules.nombreKey(nombre)
  return selectAllEtiquetas()
      .executeAsList()
      .filter { it.id != excludingId && CategoriaRules.nombreKey(it.nombre) == key }
      .minByOrNull { it.id }
      ?.toDomain()
}

internal fun List<DatabaseEtiqueta>.toSortedDomain(): List<Etiqueta> =
    map { it.toDomain() }
        .sortedWith(compareBy({ CategoriaRules.nombreKey(it.nombre) }, Etiqueta::id))

private fun unknownEtiqueta(id: String) = DataError.InvalidInput("Unknown etiqueta $id")

private fun DatabaseEtiqueta.toDomain(): Etiqueta =
    Etiqueta(
        id = id,
        nombre = nombre,
        createdAt = Instant.parse(created_at),
        descripcion = descripcion,
    )
