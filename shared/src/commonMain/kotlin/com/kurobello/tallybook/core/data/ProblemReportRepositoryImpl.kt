package com.kurobello.tallybook.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReportCount
import kotlinx.coroutines.flow.first
import kotlinx.datetime.LocalDate
import okio.IOException

class ProblemReportRepositoryImpl(
    private val deviceDataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : ProblemReportRepository {

  override suspend fun count(): DataOutcome<ProblemReportCount?> =
      try {
        DataOutcome.Success(deviceDataStore.data.first().toCount())
      } catch (error: IOException) {
        failures.onFailure(DataOperation.PROBLEM_REPORT_COUNT, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  override suspend fun recordSent(today: LocalDate): DataOutcome<Unit> =
      try {
        failures.onWrite(DataOperation.PROBLEM_REPORT_RECORD)
        deviceDataStore.edit { preferences ->
          val sent = preferences.toCount()?.takeIf { it.date == today }?.count ?: 0
          preferences[DATE_KEY] = today.toString()
          preferences[COUNT_KEY] = sent + 1
        }
        DataOutcome.Success(Unit)
      } catch (error: IOException) {
        failures.onFailure(DataOperation.PROBLEM_REPORT_RECORD, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  // An unreadable stored day counts as nothing sent: the limit is a courtesy, not a security
  // boundary, so a corrupt value must not lock the person out.
  private fun Preferences.toCount(): ProblemReportCount? {
    val date = this[DATE_KEY]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val count = this[COUNT_KEY]
    return if (date == null || count == null) null else ProblemReportCount(date, count)
  }

  private companion object {
    val DATE_KEY = stringPreferencesKey("problem_report_date")
    val COUNT_KEY = intPreferencesKey("problem_report_count")
  }
}
