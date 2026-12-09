package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

private val ERASED = checkNotNull(DatasetId.parse("erased-one"))
private val ERASED_TOO = checkNotNull(DatasetId.parse("erased-two"))
private val KEPT = checkNotNull(DatasetId.parse("kept-one"))
private val SERVER_TIME = Instant.fromEpochMilliseconds(1_767_261_600_000)

private fun recognized(
    id: String,
    dataset: DatasetId,
    kind: SyncFileKind = SyncFileKind.Change,
    supersedes: List<String> = emptyList(),
) =
    SyncFile.Recognized(
        fileId = id,
        kind = kind,
        datasetId = dataset,
        node = "node",
        formatVersion = 1,
        sha256 = "0".repeat(64),
        contentHash = "1".repeat(64).takeIf { kind == SyncFileKind.Base },
        manifestSha256 = "2".repeat(64).takeIf { kind == SyncFileKind.Base },
        supersedes = supersedes,
        size = 10,
        md5Checksum = null,
        sha256Checksum = null,
    )

private fun marker(id: String, at: Long, named: Set<DatasetId>, device: String? = null) =
    SyncFile.EraseMarker(id, named, Instant.fromEpochMilliseconds(at), device)

private fun listing(vararg files: SyncFile) = Listing(files.toList(), SERVER_TIME)

internal class ErasureViewTest {

  @Test
  fun aListingWithoutMarkersComesBackIdentical() {
    val raw =
        listing(
            recognized("base", ERASED, SyncFileKind.Base),
            SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base, datasetId = ERASED),
            SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, formatVersion = null),
        )

    assertSame(raw, raw.hidingErased())
    assertEquals(ErasureView.Empty, raw.hidingErased().erasure)
  }

  @Test
  fun aMarkerHidesEveryClassOfFileOfTheDatasetsItNamesAndItself() {
    val hiddenFiles =
        listOf(
            recognized("base", ERASED, SyncFileKind.Base),
            recognized("change", ERASED),
            recognized("protection", ERASED, SyncFileKind.Base, supersedes = listOf("old")),
            recognized("superseded", ERASED, SyncFileKind.Base),
            SyncFile.Unreadable(
                "unreadable",
                "missing:sha256",
                SyncFileKind.Base,
                datasetId = ERASED,
            ),
            SyncFile.Unrecognized("newer", "change", formatVersion = 9, datasetId = ERASED),
        )
    val stays =
        listOf(
            recognized("other", KEPT, SyncFileKind.Base),
            SyncFile.Unreadable("nameless", "invalid:datasetId", SyncFileKind.Base),
            SyncFile.Unrecognized("unknown", "snapshot", formatVersion = null),
            SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, formatVersion = null),
            SyncFile.Unreadable(
                "other-bad",
                "missing:sha256",
                SyncFileKind.Change,
                datasetId = KEPT,
            ),
        )
    val erase = marker("m1", 10, setOf(ERASED))

    val result = Listing(stays + hiddenFiles + erase, SERVER_TIME).hidingErased()

    assertEquals(stays, result.files)
    assertEquals(SERVER_TIME, result.serverTime)
    assertEquals(hiddenFiles, result.erasure.strays)
    assertEquals(listOf(erase), result.erasure.markers)
    assertEquals(setOf(ERASED), result.erasure.erasedIds)
    assertTrue(result.erasure.names(ERASED))
    assertFalse(result.erasure.names(KEPT))
  }

  @Test
  fun aSecondMarkerHidesItsOwnDatasets() {
    val result =
        listing(
                marker("m1", 10, setOf(ERASED)),
                marker("m2", 20, setOf(ERASED_TOO, KEPT)),
                recognized("a", ERASED),
                recognized("b", ERASED_TOO),
                recognized("c", KEPT),
                recognized("d", checkNotNull(DatasetId.parse("untouched"))),
            )
            .hidingErased()

    assertEquals(listOf("d"), result.files.map { it.fileId })
    assertEquals(setOf("a", "b", "c"), result.erasure.strays.map { it.fileId }.toSet())
    assertEquals(setOf(ERASED, ERASED_TOO, KEPT), result.erasure.erasedIds)
  }

  @Test
  fun aCorruptMarkerHidesNothingAndIsKeptApartForTheCount() {
    val corrupt = SyncFile.UnreadableMarker("bad", "invalid:idCount")
    val result = listing(corrupt, recognized("a", ERASED), recognized("b", KEPT)).hidingErased()

    assertEquals(listOf("a", "b"), result.files.map { it.fileId })
    assertTrue(result.erasure.erasedIds.isEmpty())
    assertEquals(listOf(corrupt), result.erasure.unreadableMarkers)
    assertTrue(result.erasure.strays.isEmpty())
  }

  @Test
  fun aNewerFormatMarkerStaysSoTheDeviceStillAsksForAnUpdate() {
    val newer = SyncFile.Unrecognized("m-new", "erase-marker", formatVersion = 9)

    assertEquals(listOf(newer), listing(newer).hidingErased().files)
  }

  @Test
  fun hidingAnAlreadyHiddenListingKeepsWhatWasHidden() {
    val once = listing(marker("m1", 10, setOf(ERASED)), recognized("a", ERASED)).hidingErased()

    assertSame(once, once.hidingErased())
    assertEquals(1, once.erasure.strays.size)
  }

  @Test
  fun theDeviceIsTheNewestMarkersAndTiesGoToTheSmallestFileId() {
    val view =
        listing(
                marker("m-old", 10, setOf(ERASED), device = "Old phone"),
                marker("m-b", 30, setOf(ERASED), device = "Tablet B"),
                marker("m-a", 30, setOf(ERASED), device = "Tablet A"),
                marker("m-other", 99, setOf(KEPT), device = "Elsewhere"),
                marker("m-nameless", 50, setOf(ERASED_TOO)),
            )
            .hidingErased()
            .erasure

    assertEquals("Tablet A", view.deviceFor(ERASED))
    assertEquals("Elsewhere", view.deviceFor(KEPT))
    assertEquals(null, view.deviceFor(ERASED_TOO))
    assertEquals(null, view.deviceFor(checkNotNull(DatasetId.parse("never-named"))))
  }

  @Test
  fun toStringCarriesNeitherIdsNorDeviceNames() {
    val hidden =
        listing(
                marker("m1", 10, setOf(ERASED), device = "Diego's phone"),
                recognized("secret-file", ERASED),
            )
            .hidingErased()

    val text = hidden.toString() + hidden.erasure.toString() + hidden.erasure.markers.toString()

    assertFalse("erased-one" in text)
    assertFalse("Diego" in text)
    assertFalse("secret-file" in hidden.toString())
    assertFalse("m1" in hidden.toString())
  }
}
