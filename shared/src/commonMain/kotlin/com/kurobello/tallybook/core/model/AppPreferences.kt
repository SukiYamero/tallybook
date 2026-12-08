package com.kurobello.tallybook.core.model

data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val appLocale: AppLocale? = null,
    val errorReportsEnabled: Boolean = true,
)

sealed interface AppPreferencesState {
  data class Ready(
      val value: AppPreferences,
  ) : AppPreferencesState
}
