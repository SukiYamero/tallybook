package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DatabaseGuestUserDataSourceTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val reported = mutableListOf<DataOperation>()
  private val reporter =
      object : DataFailureReporter {
        override fun onWrite(operation: DataOperation) = Unit

        override fun onFailure(operation: DataOperation, cause: Throwable) {
          reported += operation
        }
      }

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("guest-data-source").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `reads the open guest session`() = runTest {
    val fixture = fixture()
    val source = source(fixture)
    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    assertEquals(DataOutcome.Success(false), source.hasUserData())

    fixture.factory.driversOf(Dataset.Guest).single().insertTag()
    assertEquals(DataOutcome.Success(true), source.hasUserData())
    assertEquals(1, fixture.factory.driversOf(Dataset.Guest).size)
  }

  @Test
  fun `reads the guest file through a private driver while another dataset is open`() = runTest {
    val fixture = fixture()
    val source = source(fixture)
    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    fixture.factory.driversOf(Dataset.Guest).single().insertTag()
    fixture.controller.open(TEST_GOOGLE_DATASET, DatasetAccess.Linked)

    assertEquals(DataOutcome.Success(true), source.hasUserData())

    val guestDrivers = fixture.factory.driversOf(Dataset.Guest)
    assertEquals(2, guestDrivers.size)
    assertTrue(guestDrivers.all { it.isClosed })
  }

  @Test
  fun `an erased guest file reads as no data and is not created again`() = runTest {
    val fixture = fixture()
    val source = source(fixture)

    assertEquals(DataOutcome.Success(false), source.hasUserData())
    assertFalse(fixture.factory.exists(Dataset.Guest))

    fixture.controller.open(TEST_GOOGLE_DATASET, DatasetAccess.Linked)
    assertEquals(DataOutcome.Success(false), source.hasUserData())
    assertFalse(fixture.factory.exists(Dataset.Guest))
  }

  @Test
  fun `a failed read is a failure and is reported`() = runTest {
    val fixture = fixture()
    val source = source(fixture)
    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    fixture.factory.driversOf(Dataset.Guest).single().close()

    assertTrue(source.hasUserData() is DataOutcome.Failure)
    assertEquals(listOf(DataOperation.DATASET_HAS_USER_DATA), reported)
  }

  private fun TestScope.fixture(): TransitionsFixture =
      TransitionsFixture(this, directory).also(fixtures::add)

  private fun TestScope.source(fixture: TransitionsFixture) =
      DatabaseGuestUserDataSource(
          datasets = fixture.controller,
          driverFactory = fixture.factory,
          dispatcher = StandardTestDispatcher(testScheduler),
          failures = reporter,
      )

  private fun SqlDriver.insertTag() {
    execute(
        null,
        "INSERT INTO etiqueta(id, nombre, created_at, updated_at) " +
            "VALUES ('e', 'Tag', '0001700000000-0000-0000000000000001', " +
            "'0001700000000-0000-0000000000000001')",
        0,
    )
  }
}
