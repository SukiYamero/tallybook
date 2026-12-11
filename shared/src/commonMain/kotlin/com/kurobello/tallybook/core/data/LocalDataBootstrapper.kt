package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.andThen
import kotlinx.coroutines.flow.first
import okio.IOException

@Suppress("LongParameterList")
class LocalDataBootstrapper(
    private val monedaPrincipal: MonedaPrincipalRepository,
    private val initialMoneda: suspend () -> Moneda,
    private val removeLegacyMoneda: suspend () -> Unit,
    private val categoriaRepository: CategoriaRepository,
    private val categorySeedProvider: CategorySeedProvider,
    private val cuentaSeedProvider: CuentaSeedProvider,
    private val seedDefaultCuenta: suspend (Cuenta) -> DataOutcome<Unit>,
    private val changeClock: ChangeClock,
    private val storedMaxChangeStamp: suspend () -> DataOutcome<ChangeStamp?>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
    private val stampsSeedRows: Boolean = false,
) {
  /**
   * With [stampsSeedRows] (a Google dataset) the repositories behind [monedaPrincipal] and
   * [seedDefaultCuenta] draw real stamps from [changeClock], which therefore is prepared before
   * they write.
   */
  suspend fun initialize(): DataOutcome<Unit> {
    return prepareBeforeSeeding()
        .andThen { initializeMonedaPrincipal() }
        .andThen { categoriaRepository.ensureSeeded(categorySeedProvider.getCategories()) }
        .andThen { seedPrimaryCash() }
        .andThen { changeClock.prepare(storedMaxChangeStamp) }
  }

  private suspend fun prepareBeforeSeeding(): DataOutcome<Unit> =
      if (stampsSeedRows) changeClock.prepare(storedMaxChangeStamp) else DataOutcome.Success(Unit)

  // The legacy DataStore read is the only part of the initial value that can throw.
  private suspend fun initializeMonedaPrincipal(): DataOutcome<Unit> =
      try {
        monedaPrincipal.initialize(initialMoneda).also {
          if (it is DataOutcome.Success) dropLegacyMoneda()
        }
      } catch (error: IOException) {
        DataOutcome.Failure(DataError.Local(error))
      }

  // Only after the dataset holds the currency, so a failed removal is retried by the next bootstrap
  // without losing the value; it never blocks startup.
  private suspend fun dropLegacyMoneda() {
    try {
      removeLegacyMoneda()
    } catch (error: IOException) {
      failures.onFailure(DataOperation.PREFERENCES_REMOVE_LEGACY_MONEDA_PRINCIPAL, error)
    }
  }

  // The stored primary currency, not the device region: an existing install may differ from it.
  private suspend fun seedPrimaryCash(): DataOutcome<Unit> =
      monedaPrincipal.monedaPrincipal.first().andThen { stored ->
        stored?.let { seedDefaultCuenta(cuentaSeedProvider.defaultCash(it)) }
            ?: DataOutcome.Failure(
                DataError.InvalidInput("The primary currency is missing after initialization")
            )
      }
}

/**
 * The currency a dataset without one starts with: the one this install stored before currencies
 * moved into the dataset, else the one for the device region.
 */
internal fun initialMonedaPrincipal(
    legacyMoneda: suspend () -> Moneda?,
    localeProvider: DeviceLocaleProvider,
): suspend () -> Moneda = {
  legacyMoneda() ?: monedaForRegion(resolveDeviceLocale(localeProvider.currentLanguageTag()).region)
}
