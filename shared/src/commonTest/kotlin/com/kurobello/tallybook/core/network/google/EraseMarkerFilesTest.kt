package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.MAX_ID_PROPERTIES
import com.kurobello.tallybook.core.model.sync.MAX_MARKER_IDS
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

internal class EraseMarkerFilesTest {

  private fun id(index: Int, length: Int = 36) =
      DatasetId.parse(index.toString().padStart(length, '0'))!!

  private fun ids(count: Int, length: Int = 36) = (1..count).map { id(it, length) }.toSet()

  private fun data(ids: Set<DatasetId>, device: String? = "Pixel 8") =
      EraseMarkerData(ids, ERASED_AT, device)

  private fun parse(properties: Map<String, String>): SyncFile =
      DriveFileDto("m1", properties).toSyncFile(supportedFormatVersion = 1)!!

  private fun valid(count: Int = 3): MutableMap<String, String> =
      data(ids(count)).toDriveProperties().toMutableMap()

  private fun unreadable(properties: Map<String, String>) =
      assertIs<SyncFile.UnreadableMarker>(parse(properties)).reason

  @Test
  fun everyIdSetRoundTripsWithItsInstantAndDevice() {
    listOf(1, 3, 20, 60).forEach { count ->
      val sent = data(ids(count))
      val properties = sent.toDriveProperties()

      val marker = assertIs<SyncFile.EraseMarker>(parse(properties))

      assertEquals(sent.datasetIds, marker.datasetIds, "$count ids")
      assertEquals(ERASED_AT, marker.erasedAt)
      assertEquals("Pixel 8", marker.device)
      assertEquals("m1", marker.fileId)
      assertTrue(properties.size <= 26, "$count ids use ${properties.size} properties")
      properties.forEach { (key, value) ->
        assertTrue((key + value).encodeToByteArray().size <= 124, key)
      }
    }
  }

  @Test
  fun threeIdsOfThirtySixCharactersFitOnePropertyAndFourNeedTwo() {
    assertEquals(1, valid(3).keys.count { it.startsWith("i") && it != "idCount" })
    assertEquals(
        2,
        data(ids(4)).toDriveProperties().keys.count { it.startsWith("i") && it != "idCount" },
    )
  }

  @Test
  fun idsOfSixtyFourCharactersPackAtMostTwentyAndTheTwentyFirstIsRefused() {
    val twenty = ids(MAX_ID_PROPERTIES, length = 64)
    val properties = data(twenty).toDriveProperties()
    assertEquals(
        twenty,
        assertIs<SyncFile.EraseMarker>(parse(properties)).datasetIds,
    )
    assertFailsWith<IllegalArgumentException> {
      data(ids(MAX_ID_PROPERTIES + 1, length = 64)).toDriveProperties()
    }
  }

  @Test
  fun moreThanSixtyIdsOrNoneIsRefusedBeforeAnyRequest() {
    assertFailsWith<IllegalArgumentException> { data(ids(MAX_MARKER_IDS + 1)).toDriveProperties() }
    assertFailsWith<IllegalArgumentException> { data(emptySet()).toDriveProperties() }
  }

  @Test
  fun aMarkerNeverNamesTheGuestOrAZeroInstant() {
    assertFailsWith<IllegalArgumentException> {
      data(setOf(DatasetId.GUEST, id(1))).toDriveProperties()
    }
    assertFailsWith<IllegalArgumentException> {
      EraseMarkerData(ids(1), Instant.fromEpochMilliseconds(0), null).toDriveProperties()
    }
  }

  @Test
  fun theLayoutIsPinnedSoAnyChangeMustBumpTheFormatVersion() {
    val three = data(ids(3)).toDriveProperties()
    assertEquals(
        mapOf(
            "tallybookKind" to "erase-marker",
            "format" to "tallybook.sync",
            "formatVersion" to "1",
            "erasedAt" to "1800000000123",
            "idCount" to "3",
            "i0" to ids(3).joinToString(",") { it.value },
            "device" to "Pixel 8",
        ),
        three,
    )

    val sixty = data(ids(60), device = null).toDriveProperties()
    assertEquals(
        setOf("tallybookKind", "format", "formatVersion", "erasedAt", "idCount") +
            (0 until 20).map { "i$it" },
        sixty.keys,
    )
  }

  @Test
  fun theDeviceIsSanitizedOnWriteAndOnRead() {
    assertEquals("Pixel", data(ids(1), "  Pixel\n").toDriveProperties()["device"])
    assertFalse("device" in data(ids(1), "  \n").toDriveProperties())

    val properties = valid() + ("device" to " Pi\u0000xel ")
    assertEquals("Pixel", assertIs<SyncFile.EraseMarker>(parse(properties)).device)
    val noDevice = valid().apply { remove("device") }
    assertNull(assertIs<SyncFile.EraseMarker>(parse(noDevice)).device)
  }

  @Test
  fun aNewerFormatVersionIsUnrecognizedAndKeepsItsKind() {
    val file = assertIs<SyncFile.Unrecognized>(parse(valid() + ("formatVersion" to "2")))
    assertEquals("erase-marker", file.kindValue)
    assertEquals(2, file.formatVersion)
  }

  @Test
  fun aMarkerIsJudgedByTheMarkerFormatVersionNotTheSyncFileOne() {
    val ahead = valid() + ("formatVersion" to "2")
    val aheadOfMarkers =
        DriveFileDto("m1", ahead).toSyncFile(supportedFormatVersion = 5, supportedMarkerVersion = 1)

    assertIs<SyncFile.Unrecognized>(aheadOfMarkers)
    val knownToMarkers =
        DriveFileDto("m1", ahead).toSyncFile(supportedFormatVersion = 1, supportedMarkerVersion = 2)

    assertIs<SyncFile.EraseMarker>(knownToMarkers)
  }

  @Test
  fun aMissingOrInvalidFormatVersionIsUnreadable() {
    listOf(null, "0", "-1", "abc", "").forEach { value ->
      val properties =
          valid().apply {
            if (value == null) remove("formatVersion") else put("formatVersion", value)
          }
      assertEquals("invalid:formatVersion", unreadable(properties), "formatVersion=$value")
    }
  }

  @Test
  fun anInvalidIdCountIsUnreadable() {
    listOf(null, "abc", "0", "-1", "61", "").forEach { value ->
      val properties =
          valid().apply { if (value == null) remove("idCount") else put("idCount", value) }
      assertEquals("invalid:idCount", unreadable(properties), "idCount=$value")
    }
  }

  @Test
  fun chunksThatDoNotAddUpToTheCountAreUnreadable() {
    assertEquals("invalid:idCount", unreadable(valid(3) + ("idCount" to "2")))
    assertEquals("invalid:idCount", unreadable(valid(3) + ("idCount" to "4")))
    val twoIds = valid(2) + ("idCount" to "3")
    assertEquals("invalid:idCount", unreadable(twoIds))
  }

  @Test
  fun aChunkWithAnEmptyElementIsUnreadable() {
    val first = id(1).value
    val second = id(2).value
    listOf("$first,,$second", "$first,$second,", ",$first,$second", "").forEach { chunk ->
      assertEquals(
          "invalid:idCount",
          unreadable(valid() + ("i0" to chunk)),
          "chunk=$chunk",
      )
    }
  }

  @Test
  fun anExtraOrMissingChunkIsUnreadable() {
    assertEquals("invalid:idCount", unreadable(valid(3) + ("i1" to id(9).value)))
    assertEquals("invalid:idCount", unreadable(valid(3) + ("i5" to id(9).value)))
    assertEquals("invalid:idCount", unreadable(valid(3) + ("i20" to id(9).value)))
    val gap = valid(4).apply { put("i2", remove("i1")!!) }
    assertEquals("invalid:idCount", unreadable(gap))
    val noFirst = valid(4).apply { remove("i0") }
    assertEquals("invalid:idCount", unreadable(noFirst))
  }

  @Test
  fun anInvalidTheGuestOrARepeatedIdIsUnreadable() {
    val first = id(1).value
    val second = id(2).value
    mapOf(
            "Not-An-Id,$second,$first" to "bad id",
            "guest,$second,$first" to "guest",
            "$first,$second,$first" to "repeat in a chunk",
            "$first,$second, $first" to "padded id",
        )
        .forEach { (chunk, why) ->
          assertEquals("invalid:ids", unreadable(valid() + ("i0" to chunk)), why)
        }

    val repeatedAcrossChunks = valid(4).apply { put("i1", id(1).value) }
    assertEquals("invalid:ids", unreadable(repeatedAcrossChunks))
  }

  @Test
  fun aMissingOrNonPositiveErasureTimeIsUnreadable() {
    listOf(null, "0", "-5", "abc", "").forEach { value ->
      val properties =
          valid().apply { if (value == null) remove("erasedAt") else put("erasedAt", value) }
      assertEquals("invalid:erasedAt", unreadable(properties), "erasedAt=$value")
    }
  }

  @Test
  fun reasonCodesNeverCarryAnInputValue() {
    val sentinel = "SECRET-ada@example.com"
    val reasons =
        listOf(
            unreadable(valid() + ("formatVersion" to sentinel)),
            unreadable(valid() + ("idCount" to sentinel)),
            unreadable(valid() + ("i0" to sentinel)),
            unreadable(valid() + ("i1" to sentinel)),
            unreadable(valid() + ("erasedAt" to sentinel)),
        )
    reasons.forEach {
      assertFalse("SECRET" in it || "ada" in it, it)
      assertTrue(Regex("invalid:[A-Za-z]+").matches(it), it)
    }
  }

  @Test
  fun aMarkerCarriesTheDebugPoisonFlagLikeEveryOtherFile() {
    val poisoned = DEBUG_POISON_KEY to "1"
    assertTrue(parse(valid() + poisoned).debugPoison)
    assertTrue(parse(valid() + ("idCount" to "0") + poisoned).debugPoison)
    assertFalse(parse(valid()).debugPoison)
  }

  @Test
  fun anUnreadableBaseWithAValidDatasetIdCarriesIt() {
    val properties = baseProperties() - "sha256"

    val file = assertIs<SyncFile.Unreadable>(parse(properties))

    assertEquals("missing:sha256", file.reason)
    assertEquals(SyncFileKind.Base, file.kind)
    assertEquals(DatasetId.parse("ds-1"), file.datasetId)
  }

  @Test
  fun anUnreadableFileWithABadOrAbsentDatasetIdCarriesNull() {
    val bad =
        assertIs<SyncFile.Unreadable>(
            parse((baseProperties() - "sha256") + ("datasetId" to "Bad Id"))
        )
    assertNull(bad.datasetId)
    val absent = assertIs<SyncFile.Unreadable>(parse(baseProperties() - "sha256" - "datasetId"))
    assertNull(absent.datasetId)
    val invalid = assertIs<SyncFile.Unreadable>(parse(baseProperties() + ("datasetId" to "Bad Id")))
    assertEquals("invalid:datasetId", invalid.reason)
    assertNull(invalid.datasetId)
  }

  @Test
  fun anUnreadableFormatVersionStillNamesItsDataset() {
    val file = assertIs<SyncFile.Unreadable>(parse(baseProperties() + ("formatVersion" to "0")))
    assertEquals("invalid:formatVersion", file.reason)
    assertEquals(DatasetId.parse("ds-1"), file.datasetId)
  }

  @Test
  fun anUnrecognizedFileCarriesTheDatasetItNames() {
    val unknown =
        assertIs<SyncFile.Unrecognized>(
            parse(mapOf("tallybookKind" to "mystery", "datasetId" to "ds-1"))
        )
    assertEquals(DatasetId.parse("ds-1"), unknown.datasetId)

    val newer = assertIs<SyncFile.Unrecognized>(parse(baseProperties() + ("formatVersion" to "2")))
    assertEquals(DatasetId.parse("ds-1"), newer.datasetId)

    val unnamed = assertIs<SyncFile.Unrecognized>(parse(mapOf("tallybookKind" to "mystery")))
    assertNull(unnamed.datasetId)
  }

  private fun baseProperties() =
      mapOf(
          "tallybookKind" to "base",
          "format" to "tallybook.sync",
          "formatVersion" to "1",
          "datasetId" to "ds-1",
          "node" to "node-1",
          "sha256" to "0123456789abcdef",
          "contentHash" to "content-hash",
          "manifestSha256" to "manifest-hash",
      )

  private companion object {
    val ERASED_AT: Instant = Instant.fromEpochMilliseconds(1_800_000_000_123)
  }
}
