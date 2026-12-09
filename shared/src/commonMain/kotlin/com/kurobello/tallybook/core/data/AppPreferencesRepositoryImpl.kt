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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okio.IOException

class AppPreferencesRepositoryImpl(
    private val dataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : AppPreferencesRepository {

  override val preferences: Flow<DataOutcome<AppPreferencesState>> =
      dataStore.data
          .map<Preferences, DataOutcome<AppPreferencesState>> {
            DataOutcome.Success(it.toAppPreferencesState())
          }
          .catch { error ->
            if (error is IOException) {
              failures.onFailure(DataOperation.PREFERENCES_OBSERVE, error)
              emit(DataOutcome.Failure(DataError.Local(error)))
            } else {
              throw error
            }
          }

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

  private fun Preferences.toAppPreferencesState(): AppPreferencesState =
      AppPreferencesState.Ready(
          AppPreferences(
              themeMode =
                  ThemeMode.entries.firstOrNull { it.name == this[THEME_MODE_KEY] }
                      ?: ThemeMode.SYSTEM,
              appLocale = AppLocale.entries.firstOrNull { it.languageTag == this[APP_LOCALE_KEY] },
              errorReportsEnabled = this[ERROR_REPORTS_ENABLED_KEY] ?: true,
          )
      )

  private companion object {
    val THEME_MODE_KEY = stringPreferencesKey("theme_mode")
    val APP_LOCALE_KEY = stringPreferencesKey("app_locale")
    val ERROR_REPORTS_ENABLED_KEY = booleanPreferencesKey("error_reports_enabled")
  }
}

private val LEGACY_MONEDA_PRINCIPAL_KEY = stringPreferencesKey("moneda_principal")

/**
 * The currency an install stored in DataStore before it moved into the dataset, or `null` when none
 * is stored. A stored code this build does not know throws [IOException], so the bootstrapper fails
 * retryably and keeps the key instead of silently replacing the currency with the region's. Only
 * the bootstrapper migration reads it.
 */
internal suspend fun DataStore<Preferences>.legacyMonedaPrincipal(): Moneda? =
    data.first()[LEGACY_MONEDA_PRINCIPAL_KEY]?.let { code ->
      Moneda.entries.firstOrNull { it.name == code }
          ?: throw IOException("Unknown legacy primary currency code")
    }

/** Drops the legacy key so a dataset created later never inherits an old currency. */
internal suspend fun DataStore<Preferences>.removeLegacyMonedaPrincipal() {
  edit { it.remove(LEGACY_MONEDA_PRINCIPAL_KEY) }
}
