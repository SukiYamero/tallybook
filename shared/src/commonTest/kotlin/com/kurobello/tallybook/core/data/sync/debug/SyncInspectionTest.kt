package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.feature.synctools.ui.driveSummary
import com.kurobello.tallybook.feature.synctools.ui.fileRow
import com.kurobello.tallybook.feature.synctools.ui.formatSize
import com.kurobello.tallybook.feature.synctools.ui.localLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val OTHER = checkNotNull(DatasetId.parse("other-dataset"))

private fun recognized(
    id: String,
    kind: SyncFileKind,
    dataset: DatasetId = OWN,
    size: Long? = 100,
): SyncFile.Recognized =
    SyncFile.Recognized(
        fileId = id,
        kind = kind,
        datasetId = dataset,
        node = "node",
        formatVersion = 1,
        sha256 = "0".repeat(64),
        contentHash = null,
        manifestSha256 = null,
        supersedes = emptyList(),
        size = size,
        md5Checksum = null,
        sha256Checksum = null,
    )

private fun ready(
    current: List<String> = emptyList(),
    protection: List<String> = emptyList(),
    uncovered: List<SyncFile.Recognized> = emptyList(),
) =
    ListingDecision.Ready(
        toApply = emptyList(),
        absorbed = emptyList(),
        currentBases = current,
        protectionBases = protection,
        uncoveredChanges = uncovered,
        unreadableChanges = emptyList(),
        datasetFiles = emptyList(),
    )

internal class SyncInspectionTest {

  @Test
  fun everyFileIsDescribedByKindOwnerRoleAndState() {
    val files =
        listOf(
            recognized("drive-id-base-aaaa", SyncFileKind.Base),
            recognized("drive-id-base-bbbb", SyncFileKind.Base),
            recognized("drive-id-chg-cccc", SyncFileKind.Change),
            recognized("drive-id-chg-dddd", SyncFileKind.Change, dataset = OTHER, size = null),
            SyncFile.Unrecognized("drive-id-unk-eeee", "mystery", formatVersion = 9),
            SyncFile.Unreadable("drive-id-bad-ffff", "missing:sha256", SyncFileKind.Change),
        )

    val inspection =
        inspectListing(
            listing = Listing(files, serverTime = null),
            owner = OWN,
            decision =
                ready(
                    current = listOf("drive-id-base-bbbb"),
                    protection = listOf("drive-id-base-aaaa"),
                ),
            applied = setOf("drive-id-base-aaaa", "drive-id-base-bbbb"),
            quarantined = setOf("drive-id-chg-cccc"),
        )

    assertEquals(
        listOf(
            "base | own | protection | applied | 100 B | ...aaaa",
            "base | own | current | applied | 100 B | ...bbbb",
            "change | own | - | quarantined | 100 B | ...cccc",
            "change | other | - | not applied | size unknown | ...dddd",
            "unreadable change | unknown dataset | - | not applied | size unknown | ...ffff",
            "unrecognized | unknown dataset | - | not applied | size unknown | ...eeee",
        ),
        inspection.files.map(::fileRow),
    )
    assertEquals("ready", inspection.decision)
  }

  @Test
  fun noRowCarriesMoreThanTheLastFourCharactersOfAnId() {
    val inspection =
        inspectListing(
            listing = Listing(listOf(recognized("1AbCdEfGhIjKlMnOp", SyncFileKind.Base)), null),
            owner = OWN,
            decision = ready(),
            applied = emptySet(),
            quarantined = emptySet(),
        )

    val rows = inspection.files.map(::fileRow) + driveSummary(inspection)

    assertTrue(rows.none { "KlMn" in it || "1AbC" in it })
    assertTrue(rows.any { "...MnOp" in it })
  }

  @Test
  fun aListingThatIsNotReadyDescribesNoRoleAndNoCounts() {
    val inspection =
        inspectListing(
            listing = Listing(listOf(recognized("aaaa", SyncFileKind.Base)), null),
            owner = OWN,
            decision = ListingDecision.NeedsFirstBase(emptyList(), emptyList()),
            applied = emptySet(),
            quarantined = emptySet(),
        )

    assertEquals("needs_first_base", inspection.decision)
    assertEquals(InspectedRole.Plain, inspection.files.single().role)
    assertEquals(0, inspection.uncoveredChanges)
  }

  @Test
  fun summaryCountsBasesAndChangesPerDataset() {
    val inspection =
        inspectListing(
            listing =
                Listing(
                    listOf(
                        recognized("b1", SyncFileKind.Base),
                        recognized("c1", SyncFileKind.Change),
                        recognized("c2", SyncFileKind.Change),
                        recognized("c3", SyncFileKind.Change, dataset = OTHER),
                    ),
                    null,
                ),
            owner = OWN,
            decision = ready(uncovered = listOf(recognized("c1", SyncFileKind.Change))),
            applied = emptySet(),
            quarantined = emptySet(),
        )

    assertEquals(
        listOf(
            "Listing: 4 files, decision ready",
            "Bases: own 1, other 0",
            "Changes: own 2, other 1",
            "To apply: 0, uncovered changes: 1",
        ),
        driveSummary(inspection),
    )
  }

  @Test
  fun sizesReadInBytesAndKibibytes() {
    assertEquals("0 B", formatSize(0))
    assertEquals("1023 B", formatSize(1023))
    assertEquals("1.0 KiB", formatSize(1024))
    assertEquals("12.5 KiB", formatSize(12 * 1024 + 512))
  }

  @Test
  fun localStateShowsCountsPhasesAndTheLastFourOfTheVerifiedBase() {
    val local =
        LocalSyncSnapshot(
            outbox = 2,
            verifiedBaseSuffix = "ab12",
            stagedKind = SyncFileKind.Base,
            pause = SyncPause.CouldNotVerify,
            compactionPhase = CompactionPhase.Cleaning,
            lastPublishAt = null,
            appliedFiles = 7,
            quarantinedFiles = 1,
            cleanupPending = 3,
        )

    assertEquals(
        listOf(
            "Outbox: 2",
            "Verified base: ...ab12",
            "Staged file: base",
            "Pause: could_not_verify",
            "Compaction phase: cleaning",
            "Last publish: never",
            "Applied files: 7",
            "Quarantined files: 1",
            "Cleanup pending: 3",
        ),
        localLines(local),
    )
  }

  @Test
  fun aDatasetWithoutAStateExplainsWhy() {
    assertEquals(
        listOf("No sync state: the dataset has no association yet"),
        localLines(null),
    )
  }
}
