package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class EraseMarkerTest {

  private val own = DatasetId.parse("ds-own")!!
  private val other = DatasetId.parse("ds-other")!!

  private fun marker(ids: Set<DatasetId>, id: String = "marker1") =
      SyncFile.EraseMarker(id, ids.toSet(), Instant.fromEpochMilliseconds(1_000), "Pixel 8")

  private fun corrupt(id: String = "marker2") = SyncFile.UnreadableMarker(id, "invalid:ids")

  private fun base(id: String, dataset: DatasetId = own) =
      SyncFile.Recognized(
          fileId = id,
          kind = SyncFileKind.Base,
          datasetId = dataset,
          node = "node",
          formatVersion = SYNC_FILE_FORMAT_VERSION,
          sha256 = "sha",
          contentHash = "hash",
          manifestSha256 = "manifest",
          supersedes = emptyList(),
          size = 100,
          md5Checksum = null,
          sha256Checksum = null,
      )

  private fun input(files: List<SyncFile>) =
      ListingInput(
          files = files,
          datasetId = own,
          applied = emptySet(),
          quarantined = emptyMap(),
          knownManifests = emptyMap(),
          lastKnownBases = emptySet(),
          stagedFileId = null,
          maxFormatVersion = SYNC_FILE_FORMAT_VERSION,
      )

  @Test
  fun aDeviceNameLosesItsControlCharactersAndPadding() {
    assertEquals("Pixel 8", sanitizeDeviceName("Pi\u0000xel\n 8\t"))
    assertEquals("Moto G", sanitizeDeviceName("   Moto G   "))
  }

  @Test
  fun aBlankOrMissingDeviceNameIsNull() {
    assertNull(sanitizeDeviceName(null))
    assertNull(sanitizeDeviceName(""))
    assertNull(sanitizeDeviceName("  \u0000\n\t "))
  }

  @Test
  fun aDeviceNameIsCutAtFortyCharacters() {
    val forty = "a".repeat(40)
    assertEquals(forty, sanitizeDeviceName(forty))
    assertEquals(forty, sanitizeDeviceName(forty + "b"))
  }

  @Test
  fun aMultiByteNameIsCutAtTheByteLimitWithoutSplittingACodePoint() {
    assertEquals("日".repeat(33), sanitizeDeviceName("日".repeat(40)))

    val emoji = "😀"
    val cut = sanitizeDeviceName("a" + emoji.repeat(30))
    assertEquals("a" + emoji.repeat(24), cut)
    assertTrue(cut!!.encodeToByteArray().size <= MAX_DEVICE_BYTES)
  }

  @Test
  fun aMalformedSurrogateIsDropped() {
    assertEquals("abcd", sanitizeDeviceName("ab\uD800cd"))
    assertEquals("abcd", sanitizeDeviceName("ab\uDC00cd"))
    assertEquals("ab", sanitizeDeviceName("ab\uD800"))
  }

  @Test
  fun trailingSpacesLeftByTheCutAreTrimmed() {
    assertEquals("a".repeat(39), sanitizeDeviceName("a".repeat(39) + " b"))
  }

  @Test
  fun aListingOfOnlyMarkersJoinsNothing() {
    assertEquals(JoinTarget.Empty, joinTarget(emptyList(), SYNC_FILE_FORMAT_VERSION))
    assertEquals(
        JoinTarget.Empty,
        joinTarget(listOf(marker(setOf(own)), corrupt()), SYNC_FILE_FORMAT_VERSION),
    )
  }

  @Test
  fun aMarkerNextToABaseJoinsTheBasesDataset() {
    val files = listOf(marker(setOf(own)), corrupt(), base("b1", other))
    assertEquals(JoinTarget.Dataset(other), joinTarget(files, SYNC_FILE_FORMAT_VERSION))
  }

  @Test
  fun aMarkerOfANewerFormatStillRequiresAnUpdate() {
    val newer = SyncFile.Unrecognized("m", ERASE_MARKER_KIND, formatVersion = 2)
    assertTrue(newer.requiresNewerApp(SYNC_FILE_FORMAT_VERSION))
    assertEquals(JoinTarget.UpdateRequired, joinTarget(listOf(newer), SYNC_FILE_FORMAT_VERSION))
  }

  @Test
  fun neitherMarkerVariantIsANewerAppAnUnreadableBaseOrAnUnreadableChange() {
    val markers = listOf(marker(setOf(own)), corrupt())
    markers.forEach { assertFalse(it.requiresNewerApp(SYNC_FILE_FORMAT_VERSION)) }

    val decision = analyze(input(listOf(base("b1")) + markers))

    val ready = assertIs<ListingDecision.Ready>(decision)
    assertEquals(emptyList(), ready.unreadableChanges)
    assertEquals(listOf("b1"), ready.datasetFiles)
    assertEquals(emptyList(), ready.toApply.filterNot { it.fileId == "b1" })
  }

  @Test
  fun markersDoNotBlockAnalysisOfAListingWithoutBases() {
    val decision = analyze(input(listOf(marker(setOf(own)), corrupt())))

    assertIs<ListingDecision.NeedsFirstBase>(decision)
  }

  @Test
  fun theToStringOfEveryMarkerTypeOmitsTheDeviceAndTheIds() {
    val data = EraseMarkerData(setOf(own), Instant.fromEpochMilliseconds(1), "Pixel 8")
    val file = marker(setOf(own))
    listOf(data.toString(), file.toString()).forEach {
      assertFalse("Pixel" in it, it)
      assertFalse("ds-own" in it, it)
    }
    assertFalse("ds-own" in corrupt().toString())
  }
}
