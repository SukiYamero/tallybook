package com.kurobello.tallybook.core.data.auth

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.model.auth.GoogleAccount

/** One Google account stored in preferences under keys that start with [prefix]. */
internal class StoredAccountKeys(prefix: String) {
  private val subjectKey = stringPreferencesKey("${prefix}_subject")
  private val emailKey = stringPreferencesKey("${prefix}_email")
  private val displayNameKey = stringPreferencesKey("${prefix}_display_name")

  fun read(preferences: Preferences): GoogleAccount? {
    val subject = preferences[subjectKey]?.takeIf(String::isNotBlank)
    val email = preferences[emailKey]?.takeIf(String::isNotBlank)
    return if (subject == null || email == null) null
    else GoogleAccount(subject, email, preferences[displayNameKey])
  }

  fun holds(preferences: Preferences, subject: String): Boolean = preferences[subjectKey] == subject

  fun write(preferences: MutablePreferences, account: GoogleAccount) {
    preferences[subjectKey] = account.subject
    preferences[emailKey] = account.email
    val displayName = account.displayName
    if (displayName == null) preferences.remove(displayNameKey)
    else preferences[displayNameKey] = displayName
  }

  fun remove(preferences: MutablePreferences) {
    preferences.remove(subjectKey)
    preferences.remove(emailKey)
    preferences.remove(displayNameKey)
  }
}
