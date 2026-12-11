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
private val FILES = targetFiles("base-1", "change-1", bases = setOf("base-1"))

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
    rig.ledger().remember(SUBJECT, DATASET, FILES)

    assertTrue(rig.ledger().isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `nothing is remembered before a join ended update required`() = runTest {
    assertFalse(rig().ledger().isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `change files the newer device adds next to the recorded ones keep the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, FILES) }

    val later = targetFiles("base-1", "change-1", "change-2", bases = setOf("base-1"))

    assertTrue(ledger.isRemembered(SUBJECT, DATASET, later))
  }

  @Test
  fun `a new base next to the recorded files drops the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, FILES) }

    val compacted = targetFiles("base-1", "change-1", "base-2", bases = setOf("base-1", "base-2"))

    assertFalse(ledger.isRemembered(SUBJECT, DATASET, compacted))
    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES), "A dropped entry stays dropped")
  }

  @Test
  fun `a recorded file that is no longer listed drops the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, FILES) }

    val replaced = targetFiles("base-2", "change-1", bases = setOf("base-2"))

    assertFalse(ledger.isRemembered(SUBJECT, DATASET, replaced))
    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES), "A dropped entry stays dropped")
  }

  @Test
  fun `another account never sees the stuck state of the first one`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, FILES) }

    assertFalse(ledger.isRemembered(OTHER_SUBJECT, DATASET, FILES))
    assertTrue(ledger.isRemembered(SUBJECT, DATASET, FILES), "The first account keeps its own")
  }

  @Test
  fun `a different dataset in Drive is not hidden and drops the entry`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, FILES) }

    assertFalse(ledger.isRemembered(SUBJECT, OTHER_DATASET, FILES))
    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `an app that supports a newer schema inspects the dataset again`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DATASET, FILES)

    val updated = rig.ledger(supportedSchema = SyncCodec.CURRENT_SCHEMA_VERSION + 1)

    assertFalse(updated.isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `the same version name under another build inspects the dataset again`() = runTest {
    val rig = rig()
    rig.ledger("1.0+1+100").remember(SUBJECT, DATASET, FILES)

    assertTrue(rig.ledger("1.0+1+100").isRemembered(SUBJECT, DATASET, FILES))
    assertFalse(rig.ledger("1.0+1+200").isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `an entry with no recorded file never matches`() = runTest {
    val ledger = rig().ledger().apply { remember(SUBJECT, DATASET, targetFiles()) }

    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES))
  }

  @Test
  fun `a malformed stored value is never a match and is dropped`() = runTest {
    val rig = rig()
    val ledger = rig.ledger()
    for (raw in listOf("", "garbage", "{}", "{\"s\":\"x\"}", "1#0a0a0a0a-0a0a")) {
      rig.write(SUBJECT, raw)

      assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES), raw)
      assertFalse(rig.has(SUBJECT), raw)
    }
    ledger.remember(SUBJECT, DATASET, FILES)
    assertTrue(ledger.isRemembered(SUBJECT, DATASET, FILES), "A good entry is written over it")
  }

  @Test
  fun `forgetting clears one account only`() = runTest {
    val ledger =
        rig().ledger().apply {
          remember(SUBJECT, DATASET, FILES)
          remember(OTHER_SUBJECT, DATASET, FILES)
        }

    ledger.forget(SUBJECT)

    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES))
    assertTrue(ledger.isRemembered(OTHER_SUBJECT, DATASET, FILES))
  }

  @Test
  fun `forgetting all but the linked account removes every other entry`() = runTest {
    val rig = rig()
    val ledger = rig.ledger()
    for (subject in listOf(SUBJECT, OTHER_SUBJECT, "subject-C")) {
      ledger.remember(subject, DATASET, FILES)
    }

    ledger.forgetExcept(SUBJECT)
    ledger.forgetExcept(SUBJECT)

    assertTrue(rig.has(SUBJECT))
    assertFalse(rig.has(OTHER_SUBJECT))
    assertFalse(rig.has("subject-C"))
  }

  @Test
  fun `a guest or undecided link keeps no entry`() = runTest {
    val rig = rig()
    rig.ledger().apply {
      remember(SUBJECT, DATASET, FILES)
      remember(OTHER_SUBJECT, DATASET, FILES)
    }

    rig.ledger().forgetExcept(null)

    assertFalse(rig.has(SUBJECT))
    assertFalse(rig.has(OTHER_SUBJECT))
  }

  @Test
  fun `a build that cannot be read records and matches nothing and never throws`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT, DATASET, FILES)
    val failures = RecordingDataFailures()
    val blind = rig.ledger(build = { error("no app info") }, failures = failures)

    blind.remember(OTHER_SUBJECT, DATASET, FILES)
    assertFalse(blind.isRemembered(SUBJECT, DATASET, FILES))

    assertFalse(rig.has(OTHER_SUBJECT), "Nothing is recorded")
    assertEquals(
        setOf(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER),
        failures.failures.map { it.first }.toSet(),
    )
  }

  @Test
  fun `a ledger that cannot be read hides nothing and says so`() = runTest {
    val failures = RecordingDataFailures()
    val ledger = DeviceUpdateRequiredLedger(UnavailableStore, { BUILD_ID }, failures = failures)

    assertFalse(ledger.isRemembered(SUBJECT, DATASET, FILES))
    ledger.remember(SUBJECT, DATASET, FILES)
    ledger.forget(SUBJECT)
    ledger.forgetExcept(null)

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
