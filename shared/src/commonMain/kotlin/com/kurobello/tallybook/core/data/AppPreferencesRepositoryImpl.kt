package com.kurobello.tallybook.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okio.IOException

/**
 * The primary currency comes from [monedaPrincipalRepository] so existing consumers keep reading it
 * from here; the bridge goes away once they read that repository directly.
 */
class AppPreferencesRepositoryImpl(
    private val dataStore: DataStore<Preferences>,
    private val monedaPrincipalRepository: MonedaPrincipalRepository,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : AppPreferencesRepository {

  private val deviceDisplay: Flow<DataOutcome<Preferences>> =
      dataStore.data
          .map<Preferences, DataOutcome<Preferences>> { DataOutcome.Success(it) }
          .catch { error ->
            if (error is IOException) {
              failures.onFailure(DataOperation.PREFERENCES_OBSERVE, error)
              emit(DataOutcome.Failure(DataError.Local(error)))
            } else {
              throw error
            }
          }

  override val preferences: Flow<DataOutcome<AppPreferencesState>> =
      combine(deviceDisplay, monedaPrincipalRepository.monedaPrincipal) { display, moneda ->
        display.andThen { stored -> moneda.map { stored.toAppPreferencesState(it) } }
      }

  override suspend fun initialize(monedaPrincipal: Moneda): DataOutcome<Unit> =
      DataOutcome.Success(Unit)

  override suspend fun setMonedaPrincipal(moneda: Moneda): DataOutcome<Unit> =
      monedaPrincipalRepository.set(moneda)

  override suspend fun setThemeMode(themeMode: ThemeMode): DataOutcome<Unit> =
      edit(DataOperation.PREFERENCES_SET_THEME_MODE) { it[THEME_MODE_KEY] = themeMode.name }

  override suspend fun setAppLocale(appLocale: AppLocale?): DataOutcome<Unit> =
      edit(DataOperation.PREFERENCES_SET_APP_LOCALE) {
        if (appLocale == null) it.remove(APP_LOCALE_KEY)
        else it[APP_LOCALE_KEY] = appLocale.languageTag
      }

  override suspend fun setErrorReportsEnabled(enabled: Boolean): DataOutcome<Unit> =
      edit(DataOperation.PREFERENCES_SET_ERROR_REPORTS_ENABLED) {
        it[ERROR_REPORTS_ENABLED_KEY] = enabled
      }

  private suspend fun edit(
      operation: DataOperation,
      transform: (MutablePreferences) -> Unit,
  ): DataOutcome<Unit> =
      try {
        failures.onWrite(operation)
        dataStore.edit(transform)
        DataOutcome.Success(Unit)
      } catch (error: IOException) {
        failures.onFailure(operation, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  private fun Preferences.toAppPreferencesState(monedaPrincipal: Moneda?): AppPreferencesState {
    if (monedaPrincipal == null) return AppPreferencesState.Uninitialized
    return AppPreferencesState.Ready(
        AppPreferences(
            monedaPrincipal = monedaPrincipal,
            // Display values fall back so an unknown one never hides the money preference.
            themeMode =
                ThemeMode.entries.firstOrNull { it.name == this[THEME_MODE_KEY] }
                    ?: ThemeMode.SYSTEM,
            appLocale = AppLocale.entries.firstOrNull { it.languageTag == this[APP_LOCALE_KEY] },
            errorReportsEnabled = this[ERROR_REPORTS_ENABLED_KEY] ?: true,
        )
    )
  }

  private companion object {
    val THEME_MODE_KEY = stringPreferencesKey("theme_mode")
    val APP_LOCALE_KEY = stringPreferencesKey("app_locale")
    val ERROR_REPORTS_ENABLED_KEY = booleanPreferencesKey("error_reports_enabled")
  }
}

private val LEGACY_MONEDA_PRINCIPAL_KEY = stringPreferencesKey("moneda_principal")

/**
 * The currency an install stored in DataStore before it moved into the dataset, or `null` when none
 * (or an unknown code) is stored. Read once by the migration; the key is never written again.
 */
internal suspend fun DataStore<Preferences>.legacyMonedaPrincipal(): Moneda? =
    data.first()[LEGACY_MONEDA_PRINCIPAL_KEY]?.let { code ->
      Moneda.entries.firstOrNull { it.name == code }
    }
