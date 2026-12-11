package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val DATASET = checkNotNull(DatasetId.parse("0a0a0a0a-0a0a"))
private val OTHER_DATASET = checkNotNull(DatasetId.parse("0b0b0b0b-0b0b"))
private const val SUBJECT = "subject-A"
private const val OTHER_SUBJECT = "subject-B"

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateRequiredLedgerTest {
  private lateinit var directory: File
  private val rigs = mutableListOf<UpdateRequiredLedgerRig>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("update-required-ledger").toFile()
  }

  @AfterTest
  fun tearDown() {
    rigs.forEach { it.close() }
    directory.deleteRecursively()
  }

  @Test
  fun `a remembered dataset is found again by a ledger of a new process`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DATASET)

    assertTrue(rig.ledger().isRemembered(SUBJECT, DATASET))
  }

  @Test
  fun `nothing is remembered before a join ended update required`() = runTest {
    assertFalse(rig().ledger().isRemembered(SUBJECT, DATASET))
  }

  @Test
  fun `another account never sees the stuck state of the first one`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET) }

    assertFalse(ledger.isRemembered(OTHER_SUBJECT, DATASET))
    assertTrue(ledger.isRemembered(SUBJECT, DATASET), "The first account keeps its own")
  }

  @Test
  fun `a different dataset in Drive is not hidden and drops the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET) }

    assertFalse(ledger.isRemembered(SUBJECT, OTHER_DATASET))
    assertFalse(ledger.isRemembered(SUBJECT, DATASET), "A dataset that changed is forgotten")
  }

  @Test
  fun `no dataset in Drive drops the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET) }

    assertFalse(ledger.isRemembered(SUBJECT, target = null))
    assertFalse(ledger.isRemembered(SUBJECT, DATASET))
  }

  @Test
  fun `an app that supports a newer schema inspects the dataset again`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DATASET)

    val updated = rig.ledger(supportedSchema = SyncCodec.CURRENT_SCHEMA_VERSION + 1)

    assertFalse(updated.isRemembered(SUBJECT, DATASET))
  }

  @Test
  fun `forgetting clears one account only`() = runTest {
    val ledger =
        rig().ledger().apply {
          remember(SUBJECT, DATASET)
          remember(OTHER_SUBJECT, DATASET)
        }

    ledger.forget(SUBJECT)

    assertFalse(ledger.isRemembered(SUBJECT, DATASET))
    assertTrue(ledger.isRemembered(OTHER_SUBJECT, DATASET))
  }

  @Test
  fun `a ledger that cannot be read hides nothing and says so`() = runTest {
    val failures = RecordingDataFailures()
    val ledger = DeviceUpdateRequiredLedger(UnavailableStore, failures = failures)

    assertFalse(ledger.isRemembered(SUBJECT, DATASET))
    ledger.remember(SUBJECT, DATASET)
    ledger.forget(SUBJECT)

    assertEquals(
        setOf(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER),
        failures.failures.map { it.first }.toSet(),
    )
  }

  private fun TestScope.rig() = UpdateRequiredLedgerRig(directory, this).also(rigs::add)

  private object UnavailableStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw IOException("disk unavailable") }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw IOException("disk unavailable")
  }
}
