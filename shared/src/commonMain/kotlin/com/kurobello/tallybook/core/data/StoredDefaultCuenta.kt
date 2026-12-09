package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Inserts [cuenta] with the stamp [stamp] returns (`SEED` unless a dataset syncs) only while no
 * live cuenta exists, so only a fresh install gets one: a migrated or user-created cuenta, in any
 * currency, prevents it. When a tombstone holds the deterministic id, the cuenta takes an id from
 * [idGenerator]: only Undo revives a tombstone.
 */
internal suspend fun TallybookDatabase.seedDefaultCuenta(
    cuenta: Cuenta,
    idGenerator: IdGenerator,
    dispatcher: CoroutineDispatcher,
    failures: DataFailureReporter = DataFailureReporter.None,
    stamp: () -> ChangeStamp = { ChangeStamp.SEED },
): DataOutcome<Unit> =
    runLocalDataOperation(dispatcher, failures, DataOperation.CUENTA_SEED_DEFAULT) {
      transaction {
        if (cuentaQueries.countLiveCuentas().executeAsOne() == 0L) {
          val idTaken = cuentaQueries.countCuentasWithId(cuenta.id).executeAsOne() > 0L
          insertCuentaRow(
              if (idTaken) cuenta.copy(id = idGenerator.next()) else cuenta,
              stamp(),
          )
        }
      }
    }
