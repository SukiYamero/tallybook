package com.kurobello.tallybook.core.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class MonedaPrincipalRepositoryImpl(
    private val database: TallybookDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val changeClock: ChangeClock,
    private val failures: DataFailureReporter = DataFailureReporter.None,
    private val initialStamp: () -> ChangeStamp = { ChangeStamp.SEED },
) : MonedaPrincipalRepository {

  private val queries
    get() = database.datasetPreferenceQueries

  override val monedaPrincipal: Flow<DataOutcome<Moneda?>> =
      queries
          .selectDatasetPreference()
          .asFlow()
          .mapToOneOrNull(dispatcher)
          .map { row -> row?.let { decodeMoneda(it.moneda_principal) } }
          .asLocalDataOutcome(failures, DataOperation.MONEDA_PRINCIPAL_OBSERVE)

  override suspend fun initialize(initial: suspend () -> Moneda): DataOutcome<Unit> {
    val stored =
        runLocalDataOperation(dispatcher, failures, DataOperation.MONEDA_PRINCIPAL_OBSERVE) {
          queries.selectDatasetPreference().executeAsOneOrNull() != null
        }
    return stored.fold(
        onSuccess = { exists ->
          if (exists) {
            DataOutcome.Success(Unit)
          } else {
            val moneda = initial()
            // Ignoring a conflicting row keeps a concurrent initializer from overwriting it.
            runLocalDataOperation<Unit>(
                dispatcher,
                failures,
                DataOperation.MONEDA_PRINCIPAL_INITIALIZE,
            ) {
              queries.insertDatasetPreferenceIfAbsent(moneda.name, initialStamp().value)
            }
          }
        },
        onFailure = { DataOutcome.Failure(it) },
    )
  }

  override suspend fun set(moneda: Moneda): DataOutcome<Unit> =
      runLocalDataOperation(dispatcher, failures, DataOperation.MONEDA_PRINCIPAL_SET) {
        database.transaction {
          val stored = queries.selectDatasetPreference().executeAsOneOrNull()
          when {
            stored == null ->
                queries.insertDatasetPreferenceIfAbsent(moneda.name, changeClock.next().value)
            stored.moneda_principal != moneda.name ->
                queries.updateMonedaPrincipal(moneda.name, changeClock.next().value)
          }
        }
      }
}

// The message omits the stored value: reports carry the operation, never data.
private fun decodeMoneda(code: String): Moneda =
    Moneda.entries.firstOrNull { it.name == code } ?: error("Unknown stored moneda principal")
