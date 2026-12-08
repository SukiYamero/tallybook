package com.kurobello.tallybook.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReportCount
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import okio.IOException

class ProblemReportRepositoryTest {
  private val today = LocalDate(2026, 11, 19)

  @Test
  fun `nothing is stored before the first send`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(null), ProblemReportRepositoryImpl(store).count())
    }
  }

  @Test
  fun `each send adds one to today and survives a recreated repository`() = runTest {
    withDeviceStore { store ->
      val repository = ProblemReportRepositoryImpl(store)

      repository.recordSent(today)
      repository.recordSent(today)

      assertEquals(
          DataOutcome.Success(ProblemReportCount(today, 2)),
          ProblemReportRepositoryImpl(store).count(),
      )
    }
  }

  @Test
  fun `a send on a new day starts the count over`() = runTest {
    withDeviceStore { store ->
      val repository = ProblemReportRepositoryImpl(store)
      repository.recordSent(LocalDate(2026, 11, 18))
      repository.recordSent(LocalDate(2026, 11, 18))

      repository.recordSent(today)

      assertEquals(DataOutcome.Success(ProblemReportCount(today, 1)), repository.count())
    }
  }

  @Test
  fun `a corrupt stored day counts as nothing sent`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("problem_report_date")] = "not-a-date" }
      val repository = ProblemReportRepositoryImpl(store)

      assertEquals(DataOutcome.Success(null), repository.count())
      repository.recordSent(today)
      assertEquals(DataOutcome.Success(ProblemReportCount(today, 1)), repository.count())
    }
  }

  @Test
  fun `the count lives in the device file and leaves the app file untouched`() = runTest {
    val directory = createTempDirectory("tallybook-problem-report-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      factory.create(PreferencesFile.APP).edit { it[stringPreferencesKey("probe")] = "x" }
      val appBytes = directory.resolve(PreferencesFile.APP.fileName).readBytes()

      ProblemReportRepositoryImpl(factory.create(PreferencesFile.DEVICE)).recordSent(today)

      assertEquals(
          appBytes.toList(),
          directory.resolve(PreferencesFile.APP.fileName).readBytes().toList(),
      )
      assertFalse(
          directory.resolve(PreferencesFile.DEVICE.fileName).readBytes().isEmpty(),
          "the device file holds the count",
      )
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  @Test
  fun `storage failures come back as local failures and are reported`() = runTest {
    val reporter = RecordingFailures()
    val repository = ProblemReportRepositoryImpl(FailingStore, reporter)

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(repository.count()).error)
    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(repository.recordSent(today)).error)
    assertEquals(2, reporter.failures)
  }

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-problem-report-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      block(factory.create(PreferencesFile.DEVICE))
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  private class RecordingFailures : DataFailureReporter {
    var failures = 0

    override fun onWrite(operation: DataOperation) = Unit

    override fun onFailure(
        operation: DataOperation,
        cause: Throwable,
    ) {
      failures++
    }
  }

  private object FailingStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("unreadable") }

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences
    ): Preferences = throw IOException("unwritable")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
