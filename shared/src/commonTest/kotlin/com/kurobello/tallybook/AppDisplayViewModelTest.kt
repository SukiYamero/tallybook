package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ThemeMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppDisplayViewModelTest {
  @Test
  fun settingsStayUnresolvedUntilReadAndFallBackToDeviceDefaults() = runTest {
    val preferences = DisplayPreferences()
    val vm = AppDisplayViewModel(preferences, backgroundScope)
    runCurrent()
    assertNull(vm.settings.value)

    preferences.emit(DataOutcome.Success(AppPreferencesState.Ready(AppPreferences())))
    runCurrent()
    assertEquals(AppDisplaySettings(), vm.settings.value)

    preferences.emit(
        DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(ThemeMode.DARK, AppLocale.EN)))
    )
    runCurrent()
    assertEquals(AppDisplaySettings(ThemeMode.DARK, AppLocale.EN), vm.settings.value)

    preferences.emit(DataOutcome.Failure(DataError.Local(IllegalStateException())))
    runCurrent()
    assertEquals(AppDisplaySettings(), vm.settings.value)
  }
}

private class DisplayPreferences : AppPreferencesRepository {
  private val values = MutableSharedFlow<DataOutcome<AppPreferencesState>>()

  override val preferences: Flow<DataOutcome<AppPreferencesState>> = values

  suspend fun emit(value: DataOutcome<AppPreferencesState>) = values.emit(value)

  override suspend fun setThemeMode(themeMode: ThemeMode) = unused()

  override suspend fun setErrorReportsEnabled(enabled: Boolean) = unused()

  override suspend fun setAppLocale(appLocale: AppLocale?) = unused()
}

private fun unused(): Nothing = throw UnsupportedOperationException("Not used by display settings")
