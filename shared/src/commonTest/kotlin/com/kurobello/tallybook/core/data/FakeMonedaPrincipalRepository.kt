package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * In-memory [MonedaPrincipalRepository] that keeps the contract of the real one: a stored value is
 * never replaced by [initialize] and [initialize] only asks for the initial value when none exists.
 * [onInitialize] decides each call's outcome; a failed call stores nothing.
 */
class FakeMonedaPrincipalRepository(
    stored: Moneda? = null,
    private val onInitialize: suspend (call: Int) -> DataOutcome<Unit> = {
      DataOutcome.Success(Unit)
    },
) : MonedaPrincipalRepository {
  private val state = MutableStateFlow(stored)

  var initializeCalls = 0
    private set

  /** Values the caller produced for [initialize], in call order. */
  val initialValues = mutableListOf<Moneda>()

  val stored: Moneda?
    get() = state.value

  override val monedaPrincipal: Flow<DataOutcome<Moneda?>> = state.map { DataOutcome.Success(it) }

  override suspend fun initialize(initial: suspend () -> Moneda): DataOutcome<Unit> {
    initializeCalls += 1
    val outcome = onInitialize(initializeCalls)
    if (outcome is DataOutcome.Success && state.value == null) {
      val moneda = initial()
      initialValues += moneda
      state.value = moneda
    }
    return outcome
  }

  override suspend fun set(moneda: Moneda): DataOutcome<Unit> {
    state.value = moneda
    return DataOutcome.Success(Unit)
  }
}
