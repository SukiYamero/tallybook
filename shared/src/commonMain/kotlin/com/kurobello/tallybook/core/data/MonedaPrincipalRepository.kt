package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import kotlinx.coroutines.flow.Flow

/** The primary currency of the open dataset, stored and stamped inside the dataset's database. */
interface MonedaPrincipalRepository {

  /** `null` until [initialize] or [set] has stored a value. */
  val monedaPrincipal: Flow<DataOutcome<Moneda?>>

  /**
   * Stores [initial] under the repository's initial stamp (`SEED` for a guest dataset) unless a
   * value already exists, in which case [initial] is not called and the stored value is kept.
   */
  suspend fun initialize(initial: suspend () -> Moneda): DataOutcome<Unit>

  /** Stores [moneda] under a new stamp; the value already stored writes nothing. */
  suspend fun set(moneda: Moneda): DataOutcome<Unit>
}
