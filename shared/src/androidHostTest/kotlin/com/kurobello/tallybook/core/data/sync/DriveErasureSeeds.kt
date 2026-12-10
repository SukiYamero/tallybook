package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.random.Random
import kotlin.time.Instant

private val ERASE_GRANT = DriveAccessGrant("seed", GoogleScopes.driveAccess)
private val SEED_BYTES = byteArrayOf(1, 2, 3)
private const val FUTURE_FORMAT = 2

internal val DATASET_NEW = checkNotNull(DatasetId.parse("dataset-new"))
internal val DATASET_OLD = checkNotNull(DatasetId.parse("dataset-old"))

internal fun newErasureDrive() = FakeDrive(Random(7)) { Instant.parse("2026-12-08T10:00:00Z") }

internal suspend fun FakeDrive.seedBase(
    id: String,
    dataset: DatasetId = DATASET_A,
    supersedes: List<String> = emptyList(),
) =
    create(
        ERASE_GRANT,
        id,
        properties(SyncFileKind.Base, dataset, supersedes = supersedes),
        SEED_BYTES,
    )

internal suspend fun FakeDrive.seedChange(id: String, dataset: DatasetId = DATASET_A) =
    create(ERASE_GRANT, id, properties(SyncFileKind.Change, dataset), SEED_BYTES)

internal suspend fun FakeDrive.seedRaw(
    id: String,
    kind: String,
    vararg more: Pair<String, String>,
) = view(0).createRaw(id, mapOf("tallybookKind" to kind, *more), SEED_BYTES)

internal suspend fun FakeDrive.seedUnreadable(id: String, vararg more: Pair<String, String>) =
    seedRaw(id, "change", *more)

internal suspend fun FakeDrive.seedAccessCheck(id: String) = seedRaw(id, "access-check")

internal suspend fun FakeDrive.seedUnknownKind(id: String) = seedRaw(id, "future-kind")

/** A marker of a newer format than this app reads: it classifies as `Unrecognized`. */
internal suspend fun FakeDrive.seedFutureMarker(id: String, dataset: DatasetId = DATASET_A) =
    seedRaw(
        id,
        ERASE_MARKER_KIND,
        "formatVersion" to FUTURE_FORMAT.toString(),
        "idCount" to "1",
        "i0" to dataset.value,
    )

/** A readable marker of an earlier erase that names [datasets]. */
internal suspend fun FakeDrive.seedMarker(id: String, datasets: Set<DatasetId>) =
    createEraseMarker(
        ERASE_GRANT,
        id,
        EraseMarkerData(datasets, Instant.parse("2026-01-01T00:00:00Z"), device = null),
    )

internal fun datasetOf(dataset: DatasetId) = "datasetId" to dataset.value

private fun properties(
    kind: SyncFileKind,
    dataset: DatasetId,
    formatVersion: Int = 1,
    supersedes: List<String> = emptyList(),
) =
    SyncFileProperties(
        kind = kind,
        datasetId = dataset,
        node = "node",
        formatVersion = formatVersion,
        sha256 = "0".repeat(64),
        contentHash = "content".takeIf { kind == SyncFileKind.Base },
        manifestSha256 = "manifest".takeIf { kind == SyncFileKind.Base },
        supersedes = supersedes,
    )

internal val FakeDrive.deletedIds: List<String>
  get() = audit.filterIsInstance<DriveEvent.Deleted>().map { it.id }

internal val FakeDrive.listCalls: Int
  get() = calls.count { it == "list" }

/** The IDs of the erase markers the drive was ever given, in creation order. */
internal val FakeDrive.createdMarkerIds: List<String>
  get() =
      audit
          .filterIsInstance<DriveEvent.Created>()
          .filter { it.tallybookKind == ERASE_MARKER_KIND }
          .map { it.id }

internal val DriveEvent.Created.isMarker: Boolean
  get() = tallybookKind == ERASE_MARKER_KIND

/** The erase markers an account's folder was ever given, in creation order. */
internal val FakeDrive.Account.createdMarkerIds: List<String>
  get() = audit.filterIsInstance<DriveEvent.Created>().filter { it.isMarker }.map { it.id }

/** What an account's folder holds besides erase markers. */
internal val FakeDrive.Account.dataFileIds: Set<String>
  get() = files.keys - createdMarkerIds.toSet()

/** What the drive holds besides erase markers: the files an erasure has to remove. */
internal val FakeDrive.dataFileIds: Set<String>
  get() = files.keys - createdMarkerIds.toSet()

/** The readable markers a raw listing shows right now. */
internal suspend fun FakeDrive.readableMarkers(): List<SyncFile.EraseMarker> =
    ((list(ERASE_GRANT) as GoogleApiResult.Success).value.files).filterIsInstance<
        SyncFile.EraseMarker
    >()
