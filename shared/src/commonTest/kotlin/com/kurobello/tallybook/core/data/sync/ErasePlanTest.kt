package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.MAX_ID_PROPERTIES
import com.kurobello.tallybook.core.model.sync.MAX_MARKER_IDS
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Instant

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val FORMER = checkNotNull(DatasetId.parse("former-dataset"))
private const val MARKER_FILE = "marker-file"
private const val LONG_ID_LENGTH = 64
private const val PRIOR_ERASES = 70

private fun id(raw: String) = checkNotNull(DatasetId.parse(raw))

private fun listing(vararg files: SyncFile) = Listing(files.toList(), serverTime = null)

private fun recognized(file: String, dataset: DatasetId) =
    SyncFile.Recognized(
        fileId = file,
        kind = SyncFileKind.Change,
        datasetId = dataset,
        node = "node",
        formatVersion = 1,
        sha256 = "0".repeat(64),
        contentHash = null,
        manifestSha256 = null,
        supersedes = emptyList(),
        size = 1,
        md5Checksum = null,
        sha256Checksum = null,
    )

private fun plan(planning: ErasePlanning): ErasePlan = assertIs<ErasePlan>(planning)

class ErasePlanTest {

  @Test
  fun theOwnIdsAreInThePlanEvenWhenTheListingShowsNothing() {
    val planned = plan(ErasePlan.from(listing(), setOf(OWN, FORMER), MARKER_FILE))

    assertEquals(setOf(OWN, FORMER), planned.frozenIds)
    assertEquals(MARKER_FILE, planned.markerFileId)
  }

  @Test
  fun theIdsOfEveryClassOfFileJoinThePlanButAMarkersOwnIdsDoNot() {
    val listed =
        listing(
            recognized("f1", id("recognized-id")),
            SyncFile.Unreadable(
                "f2",
                "missing:sha256",
                SyncFileKind.Base,
                datasetId = id("unreadable-id"),
            ),
            SyncFile.Unreadable("f3", "missing:datasetId"),
            SyncFile.Unrecognized("f4", "future-kind", 2, datasetId = id("unrecognized-id")),
            SyncFile.Unrecognized("f5", "access-check", null),
            SyncFile.EraseMarker(
                "f6",
                setOf(id("marker-id-a"), id("marker-id-b")),
                Instant.DISTANT_FUTURE,
                null,
            ),
            SyncFile.UnreadableMarker("f7", "invalid:ids"),
        )

    val planned = plan(ErasePlan.from(listed, setOf(OWN), MARKER_FILE))

    assertEquals(
        setOf(OWN, id("recognized-id"), id("unreadable-id"), id("unrecognized-id")),
        planned.frozenIds,
    )
    assertEquals(emptySet(), planned.namedBefore)
  }

  @Test
  fun idsAMarkerAlreadyNamesAreNotNamedAgainButTheirFilesStillGo() {
    val old = id("old-erased")
    val oldWithoutFiles = id("old-clean")
    val listed =
        listing(
            SyncFile.EraseMarker("m1", setOf(old, oldWithoutFiles), Instant.DISTANT_FUTURE, null),
            recognized("stray", old),
            recognized("fresh", id("fresh-id")),
        )

    val planned = plan(ErasePlan.from(listed, setOf(OWN), MARKER_FILE))

    assertEquals(setOf(OWN, id("fresh-id")), planned.frozenIds)
    assertEquals(setOf(old), planned.namedBefore, "only a listed file's dataset needs deleting")
    assertEquals(setOf(OWN, id("fresh-id"), old), planned.deletableIds)
  }

  @Test
  fun anAccountThatErasedSeventyTimesCanErase() {
    val markers =
        List(PRIOR_ERASES) { index ->
          SyncFile.EraseMarker("m-$index", setOf(id("erased-$index")), Instant.DISTANT_FUTURE, null)
        }
    val strays = List(PRIOR_ERASES) { index -> recognized("s-$index", id("erased-$index")) }
    val listed = listing(*(markers + strays + recognized("new", id("new-id"))).toTypedArray())

    val planned = plan(ErasePlan.from(listed, setOf(OWN), MARKER_FILE))

    assertEquals(setOf(OWN, id("new-id")), planned.frozenIds)
    assertEquals(PRIOR_ERASES, planned.namedBefore.size)
  }

  @Test
  fun anOwnIdThatAMarkerAlreadyNamesStillGetsAMarkerOfItsOwn() {
    val listed = listing(SyncFile.EraseMarker("m1", setOf(OWN), Instant.DISTANT_FUTURE, null))

    val planned = plan(ErasePlan.from(listed, setOf(OWN), MARKER_FILE))

    assertEquals(setOf(OWN), planned.frozenIds)
  }

  @Test
  fun theGuestNeverJoinsAPlan() {
    val planned =
        plan(ErasePlan.from(listing(recognized("f1", DatasetId.GUEST)), setOf(OWN), MARKER_FILE))

    assertEquals(setOf(OWN), planned.frozenIds)
  }

  @Test
  fun exactlySixtyIdsMakeAPlanAndSixtyOneAreTooMany() {
    fun idsOf(count: Int) = List(count) { DatasetId.random() }
    val sixty = idsOf(MAX_MARKER_IDS)
    val own = sixty.first()

    val fits =
        ErasePlan.from(
            listing(*sixty.map { recognized("f-$it", it) }.toTypedArray()),
            setOf(own),
            MARKER_FILE,
        )
    val tooMany =
        ErasePlan.from(
            listing(*(sixty + DatasetId.random()).map { recognized("f-$it", it) }.toTypedArray()),
            setOf(own),
            MARKER_FILE,
        )

    assertEquals(MAX_MARKER_IDS, plan(fits).frozenIds.size)
    assertEquals(TooManyDatasets, tooMany)
  }

  @Test
  fun idsThatDoNotPackIntoTheMarkersPropertiesAreTooManyEvenUnderSixty() {
    fun longIds(count: Int) =
        List(count) { id("x".repeat(LONG_ID_LENGTH - 2) + it.toString().padStart(2, '0')) }
    fun planOf(ids: List<DatasetId>) =
        ErasePlan.from(
            listing(*ids.map { recognized("f-$it", it) }.toTypedArray()),
            setOf(ids.first()),
            MARKER_FILE,
        )

    assertEquals(MAX_ID_PROPERTIES, plan(planOf(longIds(MAX_ID_PROPERTIES))).frozenIds.size)
    assertEquals(TooManyDatasets, planOf(longIds(MAX_ID_PROPERTIES + 1)))
  }

  @Test
  fun aPlanNeverShowsItsIdsItsMarkerIDOrTheStampsDevice() {
    val text =
        "${ErasePlan(setOf(OWN), MARKER_FILE)} ${EraseStamp("Pixel 8", Instant.DISTANT_PAST)}"

    assertFalse(OWN.value in text || MARKER_FILE in text || "Pixel" in text, text)
  }
}
