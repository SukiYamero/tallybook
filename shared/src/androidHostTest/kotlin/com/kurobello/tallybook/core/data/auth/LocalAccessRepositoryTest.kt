package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.IOException

class LocalAccessRepositoryTest {
  @Test
  fun `the setting is off until the person turns it on`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(false), repository(store).enabled.first())
    }
  }

  @Test
  fun `the setting round trips across a recreated repository`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(Unit), repository(store).set(true))
      assertEquals(DataOutcome.Success(true), repository(store).enabled.first())

      assertEquals(DataOutcome.Success(Unit), repository(store).set(false))
      assertEquals(DataOutcome.Success(false), repository(store).enabled.first())
    }
  }

  @Test
  fun `a value of the wrong type is a failure and never off`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("local_access_after_sign_out")] = "yes" }
      val failures = RecordingFailures()

      val outcome = repository(store, failures).enabled.first()

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(listOf(DataOperation.LOCAL_ACCESS_OBSERVE), failures.reported)
      assertEquals(DataOutcome.Success(Unit), repository(store).set(true))
      assertEquals(DataOutcome.Success(true), repository(store).enabled.first())
    }
  }

  @Test
  fun `a read failure is a failure and never off`() = runTest {
    val broken =
        object : DataStore<Preferences> {
          override val data: Flow<Preferences> = flow { throw IOException("disk") }

          override suspend fun updateData(
              transform: suspend (t: Preferences) -> Preferences
          ): Preferences = throw IOException("disk")
        }
    val failures = RecordingFailures()
    val repository = LocalAccessRepositoryImpl(broken, failures)

    assertIs<DataOutcome.Failure>(repository.enabled.first())
    assertIs<DataOutcome.Failure>(repository.set(true))
    assertEquals(
        listOf(
            DataOperation.LOCAL_ACCESS_OBSERVE,
            DataOperation.LOCAL_ACCESS_SET,
        ),
        failures.reported,
    )
  }

  @Test
  fun `unrelated device writes do not re-emit the setting`() = runTest {
    withDeviceStore { store ->
      val emissions = mutableListOf<DataOutcome<Boolean>>()
      backgroundScope.launch { repository(store).enabled.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it[stringPreferencesKey("unrelated_device_key")] = "value" }
      advanceUntilIdle()

      assertEquals(listOf<DataOutcome<Boolean>>(DataOutcome.Success(false)), emissions)

      repository(store).set(true)
      advanceUntilIdle()

      assertEquals(2, emissions.size)
      assertTrue(emissions.last() == DataOutcome.Success(true))
    }
  }

  private fun repository(
      store: DataStore<Preferences>,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) = LocalAccessRepositoryImpl(store, failures)

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-local-access-")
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
    val reported = mutableListOf<DataOperation>()

    override fun onWrite(operation: DataOperation) = Unit

    override fun onFailure(operation: DataOperation, cause: Throwable) {
      reported += operation
    }
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
