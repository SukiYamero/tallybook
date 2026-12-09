package com.kurobello.tallybook.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.IOException

class AppPreferencesRepositoryTest {

  @Test
  fun `an empty store emits the device defaults`() = runTest {
    withRepository { _, repository ->
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences())),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `preferences map a real storage read failure to a local error`() = runTest {
    val directory = createTempDirectory("tallybook-preferences-")
    Files.createDirectory(directory.resolve(PreferencesFile.APP.fileName))
    withRepository(directory) { _, repository ->
      val failure = assertIs<DataOutcome.Failure>(repository.preferences.first())
      assertIs<DataError.Local>(failure.error)
    }
  }

  @Test
  fun `theme and app locale round trip and a null locale follows the device again`() = runTest {
    withRepository { _, repository ->
      assertEquals(DataOutcome.Success(Unit), repository.setThemeMode(ThemeMode.DARK))
      assertEquals(DataOutcome.Success(Unit), repository.setAppLocale(AppLocale.ES_AR))
      assertEquals(
          DataOutcome.Success(
              AppPreferencesState.Ready(AppPreferences(ThemeMode.DARK, AppLocale.ES_AR))
          ),
          repository.preferences.first(),
      )
      repository.setAppLocale(null)
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(ThemeMode.DARK, null))),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `error reports default to enabled and the choice round trips`() = runTest {
    withRepository { _, repository ->
      suspend fun enabled() =
          (repository.preferences.first() as DataOutcome.Success)
              .data
              .let { it as AppPreferencesState.Ready }
              .value
              .errorReportsEnabled

      assertEquals(true, enabled())
      assertEquals(DataOutcome.Success(Unit), repository.setErrorReportsEnabled(false))
      assertEquals(false, enabled())
      repository.setErrorReportsEnabled(true)
      assertEquals(true, enabled())
    }
  }

  @Test
  fun `unknown stored values fall back to the defaults`() = runTest {
    withRepository { dataStore, repository ->
      dataStore.edit {
        it[stringPreferencesKey("theme_mode")] = "SEPIA"
        it[stringPreferencesKey("app_locale")] = "fr-FR"
      }

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences())),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `a legacy currency left in the DataStore does not reach the preferences`() = runTest {
    withRepository { dataStore, repository ->
      dataStore.edit { it[LEGACY_KEY] = Moneda.USD.name }

      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences())),
          repository.preferences.first(),
      )
    }
  }

  @Test
  fun `the legacy currency is absent, known, or an unreadable code`() = runTest {
    withRepository { dataStore, _ ->
      assertEquals(null, dataStore.legacyMonedaPrincipal())

      dataStore.edit { it[LEGACY_KEY] = Moneda.ARS.name }
      assertEquals(Moneda.ARS, dataStore.legacyMonedaPrincipal())
    }
  }

  @Test
  fun `an unknown legacy code fails and keeps the key`() = runTest {
    withRepository { dataStore, _ ->
      dataStore.edit { it[LEGACY_KEY] = "UNKNOWN" }

      assertFailsWith<IOException> { dataStore.legacyMonedaPrincipal() }

      assertEquals("UNKNOWN", dataStore.data.first()[LEGACY_KEY])
    }
  }

  @Test
  fun `removing the legacy currency leaves the device preferences untouched`() = runTest {
    withRepository { dataStore, repository ->
      repository.setThemeMode(ThemeMode.DARK)
      dataStore.edit { it[LEGACY_KEY] = Moneda.ARS.name }

      dataStore.removeLegacyMonedaPrincipal()

      assertEquals(null, dataStore.legacyMonedaPrincipal())
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(ThemeMode.DARK))),
          repository.preferences.first(),
      )
    }
  }

  private suspend fun TestScope.withRepository(
      directory: Path = createTempDirectory("tallybook-preferences-"),
      block: suspend (DataStore<Preferences>, AppPreferencesRepositoryImpl) -> Unit,
  ) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val factory =
        PreferencesDataStoreFactory(TestPreferencesPathProvider(directory.toString()), dispatcher)
    val dataStore = factory.create()
    try {
      block(dataStore, AppPreferencesRepositoryImpl(dataStore))
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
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
