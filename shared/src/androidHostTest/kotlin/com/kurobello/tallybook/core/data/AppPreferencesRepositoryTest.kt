package com.kurobello.tallybook.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class AppPreferencesRepositoryTest {

  @Test
  fun `preferences emit uninitialized until the currency is stored`() = runTest {
    withRepository { _, repository, _, _ ->
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Uninitialized),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `preferences emit the currency stored in the dataset`() = runTest {
    withRepository { _, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.COP))),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `initialize no longer stores a currency`() = runTest {
    withRepository { _, repository, monedas, _ ->
      assertEquals(DataOutcome.Success(Unit), repository.initialize(Moneda.COP))

      assertEquals(DataOutcome.Success(null), monedas.monedaPrincipal.first())
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Uninitialized),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `set moneda principal writes the dataset under a new stamp and not the DataStore`() =
      runTest {
        withRepository { dataStore, repository, monedas, database ->
          monedas.initialize { Moneda.COP }

          assertEquals(DataOutcome.Success(Unit), repository.setMonedaPrincipal(Moneda.USD))

          assertEquals(DataOutcome.Success(Moneda.USD), monedas.monedaPrincipal.first())
          assertEquals(
              DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.USD))),
              repository.preferences.first(),
          )
          assertNotEquals(
              ChangeStamp.SEED.value,
              database.datasetPreferenceQueries.selectDatasetPreference().executeAsOne().updated_at,
          )
          assertEquals(null, dataStore.legacyMonedaPrincipal())
        }
      }

  @Test
  fun `a DataStore-only change does not change the currency`() = runTest {
    withRepository { dataStore, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }

      dataStore.edit { it[LEGACY_KEY] = Moneda.USD.name }

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.COP))),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `a later dataset currency change reaches the preferences`() = runTest {
    withRepository { _, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }
      monedas.set(Moneda.MXN)

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.MXN))),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `preferences map a real storage read failure to a local error`() = runTest {
    val directory = createTempDirectory("tallybook-preferences-")
    Files.createDirectory(directory.resolve(PreferencesFile.APP.fileName))
    withRepository(directory) { _, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }

      val failure = assertIs<DataOutcome.Failure>(repository.preferences.first())
      assertIs<DataError.Local>(failure.error)
    }
  }

  @Test
  fun `preferences map an unknown stored currency to a local error`() = runTest {
    withRepository { _, repository, _, database ->
      database.datasetPreferenceQueries.insertDatasetPreferenceIfAbsent(
          "UNKNOWN",
          ChangeStamp.SEED.value,
      )

      val failure = assertIs<DataOutcome.Failure>(repository.preferences.first())
      assertIs<DataError.Local>(failure.error)
    }
  }

  @Test
  fun `theme and app locale round trip and a null locale follows the device again`() = runTest {
    withRepository { _, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }

      assertEquals(DataOutcome.Success(Unit), repository.setThemeMode(ThemeMode.DARK))
      assertEquals(DataOutcome.Success(Unit), repository.setAppLocale(AppLocale.ES_AR))
      assertEquals(
          DataOutcome.Success(
              AppPreferencesState.Ready(AppPreferences(Moneda.COP, ThemeMode.DARK, AppLocale.ES_AR))
          ),
          repository.preferences.first(),
      )
      repository.setAppLocale(null)
      assertEquals(
          DataOutcome.Success(
              AppPreferencesState.Ready(AppPreferences(Moneda.COP, ThemeMode.DARK, null))
          ),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `error reports default to enabled and the choice round trips`() = runTest {
    withRepository { _, repository, monedas, _ ->
      suspend fun enabled() =
          (repository.preferences.first() as DataOutcome.Success)
              .data
              .let { it as AppPreferencesState.Ready }
              .value
              .errorReportsEnabled

      monedas.initialize { Moneda.COP }
      assertEquals(true, enabled())
      assertEquals(DataOutcome.Success(Unit), repository.setErrorReportsEnabled(false))
      assertEquals(false, enabled())
      repository.setErrorReportsEnabled(true)
      assertEquals(true, enabled())
    }
  }

  @Test
  fun `unknown display values fall back without hiding the currency`() = runTest {
    withRepository { dataStore, repository, monedas, _ ->
      monedas.initialize { Moneda.COP }
      dataStore.edit {
        it[stringPreferencesKey("theme_mode")] = "SEPIA"
        it[stringPreferencesKey("app_locale")] = "fr-FR"
      }

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.COP))),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `the legacy currency is read from the DataStore only when it holds a known code`() = runTest {
    withRepository { dataStore, _, _, _ ->
      assertEquals(null, dataStore.legacyMonedaPrincipal())

      dataStore.edit { it[LEGACY_KEY] = Moneda.ARS.name }
      assertEquals(Moneda.ARS, dataStore.legacyMonedaPrincipal())

      dataStore.edit { it[LEGACY_KEY] = "UNKNOWN" }
      assertEquals(null, dataStore.legacyMonedaPrincipal())
    }
  }

  private suspend fun TestScope.withRepository(
      directory: Path = createTempDirectory("tallybook-preferences-"),
      block:
          suspend (
              DataStore<Preferences>,
              AppPreferencesRepositoryImpl,
              MonedaPrincipalRepository,
              TallybookDatabase,
          ) -> Unit,
  ) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val factory =
        PreferencesDataStoreFactory(TestPreferencesPathProvider(directory.toString()), dispatcher)
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      val monedas = MonedaPrincipalRepositoryImpl(database, dispatcher, TestChangeClock())
      val dataStore = factory.create()
      try {
        block(dataStore, AppPreferencesRepositoryImpl(dataStore, monedas), monedas, database)
      } finally {
        factory.close()
        directory.toFile().deleteRecursively()
      }
    }
  }

  private companion object {
    val LEGACY_KEY = stringPreferencesKey("moneda_principal")
  }
}

private class TestPreferencesPathProvider(
    private val directory: String,
) : PreferencesPathProvider {
  override fun path(file: PreferencesFile): String = "$directory/${file.fileName}"
}
