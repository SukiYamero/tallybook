package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private const val LOWER = "0a0a0a0a-0a0a"
private const val HIGHER = "0b0b0b0b-0b0b"
private val ALL_GUEST_ROWS = GUEST_SEED_ROWS + GUEST_USER_ROWS

private class SequenceIds(vararg raw: String) : DatasetIdFactory {
  private val queue = ArrayDeque(raw.map { checkNotNull(DatasetId.parse(it)) })
  var calls = 0
    private set

  override fun next(): DatasetId {
    calls++
    return queue.removeFirst()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AssociationJoinInspectionTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("join-inspection").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `a listing with only the access check file is empty`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null)

    assertIs<AssociationInspection.Offer>(harness.association.inspect())
  }

  @Test
  fun `one dataset in Drive is joined with the guest counts and the email`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)
    val before = harness.guestRows()

    val inspection = harness.association.inspect()

    assertEquals(
        AssociationInspection.Join(
            datasetId = id(LOWER),
            email = "a@example.com",
            guestCounts = AssociationCounts(1, 2, 2),
            tooLarge = false,
        ),
        inspection,
    )
    assertEquals(before, harness.guestRows())
    assertIs<TransitionState.Idle>(harness.transitions.state.value)
  }

  @Test
  fun `a guest with only predefined data has no counts to prompt about`() = runTest {
    val harness = harness().apply { seedGuest(GUEST_SEED_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)

    val inspection = assertIs<AssociationInspection.Join>(harness.association.inspect())

    assertEquals(null, inspection.guestCounts)
    assertEquals(false, inspection.tooLarge)
  }

  @Test
  fun `two datasets in Drive pick the lowest ID in either listing order`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c-high", dataset = HIGHER)
    harness.remote.listedOnly += listedFile("c-low", dataset = LOWER)

    assertEquals(
        id(LOWER),
        assertIs<AssociationInspection.Join>(harness.association.inspect()).datasetId,
    )
  }

  @Test
  fun `a guest that could not be backed up is flagged too large on the join`() = runTest {
    val harness = harness(SyncCodec(maxBytes = 50)).apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)

    assertTrue(assertIs<AssociationInspection.Join>(harness.association.inspect()).tooLarge)
  }

  @Test
  fun `a newer format file means update required and nothing changes`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)
    harness.remote.listedOnly += listedFile("newer", dataset = LOWER, formatVersion = 2)
    val before = harness.guestRows()

    assertEquals(AssociationInspection.UpdateRequired, harness.association.inspect())

    assertEquals(before, harness.guestRows())
  }

  @Test
  fun `an unreadable base means unreadable`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)
    harness.remote.listedOnly += SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base)

    assertEquals(AssociationInspection.Unreadable, harness.association.inspect())
  }

  @Test
  fun `a listing error asks to retry`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)
    harness.remote.failAlways("list", GoogleApiError.Network)

    assertEquals(AssociationInspection.Retry, harness.association.inspect())
  }

  @Test
  fun `a join inspection never prints the email`() {
    val join = AssociationInspection.Join(id(LOWER), "a@example.com", null, tooLarge = false)

    assertTrue("a@example.com" !in join.toString())
  }

  @Test
  fun `move creates the dataset under the factory ID`() = runTest {
    val moved = harness(ids = SequenceIds(HIGHER)).apply { seedGuest(ALL_GUEST_ROWS) }
    assertNotNull(moved.association.move().await())
    assertEquals(id(HIGHER), (moved.fixture.openDataset() as Dataset.Google).id)
  }

  @Test
  fun `seeds only creates the dataset under the factory ID`() = runTest {
    val harness = harness(ids = SequenceIds(LOWER)).apply { seedGuest(GUEST_SEED_ROWS) }
    assertNotNull(harness.association.createFromSeeds().await())

    assertEquals(id(LOWER), (harness.fixture.openDataset() as Dataset.Google).id)
  }

  @Test
  fun `the inspector draws one placeholder ID per inspection and creates nothing`() = runTest {
    val ids = SequenceIds(HIGHER, LOWER)
    val harness = harness(ids = ids).apply { seedGuest(ALL_GUEST_ROWS) }

    harness.association.inspect()

    assertEquals(1, ids.calls)
    assertTrue(directory.listFiles().orEmpty().none { HIGHER in it.name })
    assertNotNull(harness.association.move().await())
    assertEquals(id(LOWER), (harness.fixture.openDataset() as Dataset.Google).id)
  }

  private fun id(raw: String): DatasetId = checkNotNull(DatasetId.parse(raw))

  private fun TestScope.harness(
      codec: SyncCodec = SyncCodec(),
      ids: DatasetIdFactory = DatasetIdFactory.Random,
  ): AssociationHarness {
    val fixture = TransitionsFixture(this, directory).also(fixtures::add)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    return AssociationHarness(fixture, fixture.transitions(backgroundScope), this, codec, ids = ids)
  }
}
