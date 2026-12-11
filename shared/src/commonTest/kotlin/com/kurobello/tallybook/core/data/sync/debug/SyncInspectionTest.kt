package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.feature.synctools.ui.driveSummary
import com.kurobello.tallybook.feature.synctools.ui.fileRow
import com.kurobello.tallybook.feature.synctools.ui.formatSize
import com.kurobello.tallybook.feature.synctools.ui.localLines
import com.kurobello.tallybook.feature.synctools.ui.readoutLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val OTHER = checkNotNull(DatasetId.parse("other-dataset"))
private const val THIS_NODE = "aaaaaaaaaaaaaaaa"
private const val OTHER_NODE = "bbbbbbbbbbbbbbbb"

private fun recognized(
    id: String,
    kind: SyncFileKind,
    dataset: DatasetId = OWN,
    size: Long? = 100,
    node: String = THIS_NODE,
): SyncFile.Recognized =
    SyncFile.Recognized(
        fileId = id,
        kind = kind,
        datasetId = dataset,
        node = node,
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
    absorbed: List<SyncFile.Recognized> = emptyList(),
) =
    ListingDecision.Ready(
        toApply = emptyList(),
        absorbed = absorbed,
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
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision =
                ready(
                    current = listOf("drive-id-base-bbbb"),
                    protection = listOf("drive-id-base-aaaa"),
                ),
            applied = setOf("drive-id-base-aaaa", "drive-id-base-bbbb"),
            quarantined = mapOf("drive-id-chg-cccc" to QuarantineReason.FutureStamp),
        )

    assertEquals(
        listOf(
            "base | own dataset | own node | protection | applied | 100 B | ...aaaa",
            "base | own dataset | own node | current | applied | 100 B | ...bbbb",
            "change | own dataset | own node | - | quarantined (future_stamp) | 100 B | ...cccc",
            "change | other dataset | own node | - | not applied | size unknown | ...dddd",
            "unreadable change | unknown dataset | unknown node | - | not applied | " +
                "size unknown | ...ffff",
            "unrecognized | unknown dataset | unknown node | - | not applied | " +
                "size unknown | ...eeee",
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
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(),
            applied = emptySet(),
            quarantined = emptyMap(),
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
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ListingDecision.NeedsFirstBase(emptyList(), emptyList()),
            applied = emptySet(),
            quarantined = emptyMap(),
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
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(uncovered = listOf(recognized("c1", SyncFileKind.Change))),
            applied = emptySet(),
            quarantined = emptyMap(),
        )

    assertEquals(
        listOf(
            "Listing: 4 files, decision ready",
            "Bases: own 1, other 0",
            "Changes: own 2, other 1",
            "To apply: 0, uncovered changes: 1",
            "Applied foreign files: 0",
            "Former-dataset files pending cleanup: 0",
            "Poison files: 0",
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
            hashPrefix = "0123456789ab",
            rows = RowCounts(movimiento = 4, cuenta = 2, categoria = 11, etiqueta = 3),
            outbox = 2,
            verifiedBaseSuffix = "ab12",
            stagedKind = SyncFileKind.Base,
            pause = SyncPause.CouldNotVerify,
            compactionPhase = CompactionPhase.Cleaning,
            lastPublishAt = null,
            appliedFiles = 7,
            quarantinedByReason = mapOf("future_stamp" to 1, "decode_failed" to 2),
            cleanupPending = 3,
        )

    assertEquals(
        listOf(
            "Canonical hash: 0123456789ab",
            "Rows: movimiento 4, cuenta 2, categoria 11, etiqueta 3",
            "Outbox: 2",
        ),
        readoutLines(local),
    )
    assertEquals(
        listOf(
            "Verified base: ...ab12",
            "Staged file: base",
            "Pause: could_not_verify",
            "Compaction phase: cleaning",
            "Last publish: never",
            "Applied files: 7",
            "Quarantined files: 3, decode_failed 2, future_stamp 1",
            "Cleanup pending: 3",
        ),
        localLines(local),
    )
  }

  @Test
  fun aFileIsOwnOrForeignByItsNodeNotByItsDataset() {
    val inspection =
        inspectListing(
            listing =
                Listing(
                    listOf(
                        recognized("c-own", SyncFileKind.Change),
                        recognized("c-foreign", SyncFileKind.Change, node = OTHER_NODE),
                        recognized(
                            "c-other-ds",
                            SyncFileKind.Change,
                            dataset = OTHER,
                            node = OTHER_NODE,
                        ),
                    ),
                    null,
                ),
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(),
            applied = setOf("c-own", "c-foreign"),
            quarantined = emptyMap(),
        )

    assertEquals(
        listOf(
            InspectedOwner.Own to InspectedNode.Own,
            InspectedOwner.Own to InspectedNode.Foreign,
            InspectedOwner.Other to InspectedNode.Foreign,
        ),
        inspection.files.sortedBy { it.idSuffix }.map { it.owner to it.node },
    )
    assertEquals(1, inspection.appliedForeign)
  }

  @Test
  fun anUnreadableInstallationNodeLeavesEveryNodeUnknown() {
    val inspection =
        inspectListing(
            listing = Listing(listOf(recognized("c-1", SyncFileKind.Change)), null),
            installation = InspectedInstallation(OWN, null),
            decision = ready(),
            applied = emptySet(),
            quarantined = emptyMap(),
        )

    assertEquals(InspectedNode.Unknown, inspection.files.single().node)
  }

  @Test
  fun absorbedFilesGetTheAbsorbedRoleAndAreCountedAsPendingCleanup() {
    val former = recognized("fmr-1", SyncFileKind.Base, dataset = OTHER, node = OTHER_NODE)
    val inspection =
        inspectListing(
            listing = Listing(listOf(former, recognized("chg-1", SyncFileKind.Change)), null),
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(absorbed = listOf(former)),
            applied = setOf("fmr-1"),
            quarantined = emptyMap(),
        )

    assertEquals(
        InspectedRole.Absorbed,
        inspection.files.single { it.idSuffix == "mr-1" }.role,
    )
    assertEquals(1, inspection.absorbedFiles)
    assertTrue("Former-dataset files pending cleanup: 1" in driveSummary(inspection))
    assertTrue(fileRow(inspection.files.single { it.idSuffix == "mr-1" }).contains("| absorbed |"))
  }

  @Test
  fun quarantinedAndDeclinedFilesAreToldApart() {
    val files =
        listOf(
            recognized("decl", SyncFileKind.Change),
            recognized("qrnt", SyncFileKind.Change),
        )
    val inspection =
        inspectListing(
            listing = Listing(files, null),
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(),
            applied = emptySet(),
            quarantined =
                mapOf(
                    "decl" to QuarantineReason.Declined,
                    "qrnt" to QuarantineReason.WrongOwner,
                ),
        )

    assertEquals(
        listOf("declined", "quarantined (wrong_owner)"),
        inspection.files.sortedBy { it.idSuffix }.map { fileRow(it).split(" | ")[4] },
    )
  }

  @Test
  fun theInspectionCountsExactlyTheMarkedPoisonFilesTheDeleteActionWouldRemove() {
    val files =
        listOf(
            recognized("good-chg", SyncFileKind.Change),
            recognized("good-base", SyncFileKind.Base),
            recognized("quar-chg", SyncFileKind.Change),
            recognized("tiny-chg", SyncFileKind.Change),
            SyncFile.Unrecognized("newer-fmt", "change", formatVersion = 2),
            SyncFile.Unreadable("bad-base", "missing:sha256", SyncFileKind.Base),
            SyncFile.Unrecognized("planted-fmt", "change", formatVersion = 2, debugPoison = true),
            SyncFile.Unreadable("planted-base", "missing:sha256", SyncFileKind.Base, true),
            recognized("planted-chg", SyncFileKind.Change).copy(debugPoison = true),
        )
    val inspection =
        inspectListing(
            listing = Listing(files, null),
            installation = InspectedInstallation(OWN, THIS_NODE),
            decision = ready(),
            applied = emptySet(),
            quarantined =
                mapOf(
                    "quar-chg" to QuarantineReason.FutureStamp,
                    "tiny-chg" to QuarantineReason.TooLarge,
                ),
        )

    assertEquals(3, inspection.poisonFiles)
    assertTrue("Poison files: 3" in driveSummary(inspection))
  }

  @Test
  fun aDatasetWithoutAStateExplainsWhy() {
    assertEquals(
        listOf("No sync state: the dataset has no association yet"),
        localLines(null),
    )
  }
}
