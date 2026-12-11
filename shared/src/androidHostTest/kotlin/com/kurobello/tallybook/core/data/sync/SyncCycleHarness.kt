package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereEvidence
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

internal val CYCLE_OWNER = Dataset.Google(checkNotNull(DatasetId.parse("dataset-1")), "subject-A")

/**
 * Ten minutes' worth of tolerance after the stamps [ownStamp] issues, so rows are never "future".
 */
internal val CYCLE_NOW: Instant = Instant.fromEpochMilliseconds(1_767_261_600_000 + 60_000)

/** [elapsed] lets a virtual-time test move the clock along with its scheduler. */
internal class WallClock(
    var instant: Instant = CYCLE_NOW,
    var elapsed: () -> Duration = { Duration.ZERO },
) : Clock {
  override fun now(): Instant = instant + elapsed()
}

internal class RecordingSyncTelemetry : SyncTelemetry {
  val events = mutableListOf<SyncReport>()
  val crumbs = mutableListOf<SyncBreadcrumb>()

  override fun event(report: SyncReport) {
    events += report
  }

  override fun breadcrumb(crumb: SyncBreadcrumb) {
    crumbs += crumb
  }

  fun text(): String = (events.map { "$it ${it.tags()}" } + crumbs.map { it.message() }).toString()
}

internal class FakeDriveClient : GoogleAccessClient {
  val queue = ArrayDeque<GoogleAccessResult<DriveAccessGrant>>()
  val invalidated = mutableListOf<String>()
  var issued = 0
    private set

  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = error("not used")

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> = error("The sync path must never present UI")

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      queue.removeFirstOrNull()
          ?: GoogleAccessResult.Success(
              DriveAccessGrant("secret-token-${++issued}", GoogleScopes.driveAccess)
          )

  override suspend fun invalidate(grant: DriveAccessGrant) {
    invalidated += grant.accessToken
  }

  override suspend fun signOut(): GoogleAccessResult<Unit> = error("not used")
}

/** What the local database held the moment a delete took effect. */
internal class DeleteAudit(
    val id: String,
    val stagedId: String?,
    val verifiedBase: String?,
    val verifiedManifest: Set<String>,
)

internal class StoredFile(val properties: SyncFileProperties, val bytes: ByteArray)

/** A [SyncRemote] that keeps real bytes and records every request, with injectable failures. */
internal class AuditedRemote : SyncRemote {
  val log = mutableListOf<String>()
  val stored = linkedMapOf<String, StoredFile>()
  val listedOnly = mutableListOf<SyncFile>()
  val unlisted = mutableSetOf<String>()

  /** The erase markers on Drive, in creation order; they list and delete like any other file. */
  val markers = linkedMapOf<String, SyncFile.EraseMarker>()

  /** Files that are gone from Drive but that a lagging listing still shows; by ID they are 404. */
  val staleListed = mutableListOf<SyncFile>()

  /** Makes every delete leave its file in the listing, as a lagging listing does. */
  var listingLagsOnDelete = false
  var serverTime: Instant? = CYCLE_NOW
  var onCreate: suspend () -> Unit = {}

  /** Runs when a listing starts, before Drive answers; the listing then shows what it added. */
  var onList: suspend () -> Unit = {}

  /** Runs when a download starts, before Drive answers for the ID. */
  var onDownload: suspend (String) -> Unit = {}

  /** Runs right before a delete takes effect; a failed delete never reaches it. */
  var onDelete: (String) -> Unit = {}

  /** The IDs of the files downloaded, in order. */
  val downloaded = mutableListOf<String>()

  /** The ID and kind of every create that took effect, in order. */
  val createdLog = mutableListOf<Pair<String, SyncFileKind>>()

  /** The IDs of the delete calls that took effect, in order. */
  val deleted = mutableListOf<String>()
  var corruptNextCreate = false
  private val queued = mutableMapOf<String, ArrayDeque<GoogleApiError>>()
  private val persistent = mutableMapOf<String, GoogleApiError>()
  private var generated = 0

  fun count(op: String): Int = log.count { it == op || it.startsWith("$op:") }

  fun failOnce(op: String, error: GoogleApiError) {
    queued.getOrPut(op) { ArrayDeque() }.addLast(error)
  }

  fun failAlways(op: String, error: GoogleApiError?) {
    if (error == null) persistent.remove(op) else persistent[op] = error
  }

  private fun failure(op: String): GoogleApiResult.Failure? =
      (queued[op]?.removeFirstOrNull() ?: persistent[op])?.let { GoogleApiResult.Failure(it) }

  fun describe(id: String, file: StoredFile): SyncFile.Recognized {
    val digests = cycleDigestsOf(file.bytes)
    val p = file.properties
    return SyncFile.Recognized(
        fileId = id,
        kind = p.kind,
        datasetId = p.datasetId,
        node = p.node,
        formatVersion = p.formatVersion,
        sha256 = p.sha256,
        contentHash = p.contentHash,
        manifestSha256 = p.manifestSha256,
        supersedes = p.supersedes,
        size = digests.size,
        md5Checksum = digests.md5,
        sha256Checksum = digests.sha256,
    )
  }

  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> {
    log += "list"
    onList()
    failure("list")?.let {
      return it
    }
    val files =
        stored.filterKeys { it !in unlisted }.map { (id, file) -> describe(id, file) } +
            listedOnly.filter { it.fileId !in unlisted } +
            markers.filterKeys { it !in unlisted }.values +
            staleListed
    return GoogleApiResult.Success(Listing(files, serverTime), serverTime)
  }

  override suspend fun generateIds(
      grant: DriveAccessGrant,
      count: Int,
  ): GoogleApiResult<List<String>> {
    log += "generateIds"
    failure("generateIds")?.let {
      return it
    }
    return GoogleApiResult.Success(List(count) { "gen-${++generated}" }, null)
  }

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> {
    log += "create"
    onCreate()
    failure("create")?.let {
      return it
    }
    if (id in stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
    val file = StoredFile(properties, if (corruptNextCreate) bytes + 1 else bytes)
    corruptNextCreate = false
    stored[id] = file
    createdLog += id to properties.kind
    return GoogleApiResult.Success(describe(id, file), null)
  }

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> {
    log += "createMarker"
    failure("createMarker")?.let {
      return it
    }
    if (id in markers) return GoogleApiResult.Failure(GoogleApiError.Conflict)
    val marker = SyncFile.EraseMarker(id, data.datasetIds, data.erasedAt, data.device)
    markers[id] = marker
    return GoogleApiResult.Success(marker, null)
  }

  override suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> {
    log += "metadata"
    failure("metadata")?.let {
      return it
    }
    val file =
        stored[id]?.let { describe(id, it) }
            ?: listedOnly.firstOrNull { it.fileId == id }
            ?: markers[id]
    return GoogleApiResult.Success(file, null)
  }

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> {
    log += "download"
    downloaded += id
    onDownload(id)
    failure("download")?.let {
      return it
    }
    return stored[id]?.let { GoogleApiResult.Success(it.bytes, null) }
        ?: GoogleApiResult.Failure(GoogleApiError.NotFound)
  }

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
    log += "delete"
    failure("delete")?.let {
      return it
    }
    onDelete(id)
    deleted += id
    markers.remove(id)
    listedOnly.removeAll { it.fileId == id }
    val removed = stored.remove(id)
    if (listingLagsOnDelete && removed != null) staleListed += describe(id, removed)
    return GoogleApiResult.Success(Unit, null)
  }

  /** The kinds of the created files, in creation order. */
  fun createdKinds(): List<SyncFileKind> = stored.values.map { it.properties.kind }
}

internal fun cycleDigestsOf(value: ByteArray) =
    com.kurobello.tallybook.core.model.sync.Digests(
        sha256 = sha256Digest().also { it.update(value) }.hex(),
        md5 = md5Digest().also { it.update(value) }.hex(),
        size = value.size.toLong(),
    )

private object OwnNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/** Builds [SyncCycle]s over a file-backed dataset, a fake Drive and real token verification. */
internal class CycleHarness(
    val fixture: SyncLocalStoreFixture,
    private val codec: SyncCodec = SyncCodec(),
    private val remote: SyncRemote = AuditedRemote(),
    userInfoEngine: MockEngine? = null,
    val owner: Dataset.Google = CYCLE_OWNER,
) {
  val audited: AuditedRemote
    get() = remote as AuditedRemote

  val wall = WallClock()
  val deleteAudit = mutableListOf<DeleteAudit>()
  val client = FakeDriveClient()
  val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
  val telemetry = RecordingSyncTelemetry()
  private val markerReports = EraseMarkerReportGate()

  /** What the cycle asked the erased-elsewhere sink for, in order. */
  val erasures = mutableListOf<ErasedElsewhereEvidence>()
  val backoffPauses = mutableListOf<Duration>()
  var userInfoSubject = owner.subject
  var userInfoCalls = 0
    private set

  var sessionCurrent = true
  var sessionGuard: () -> Boolean = { sessionCurrent }
  var compaction: CompactionHook = CompactionHook.None

  /** Wires the real [SyncCompactor] in place of [compaction]. */
  var realCompaction = false

  /** The compactor the last [cycle] built when [realCompaction] is on. */
  var compactor: SyncCompactor? = null
  val relistDelays = mutableListOf<Duration>()
  var beforeRelist: () -> Unit = {}
  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}
  var tuning: CompactionTuning = CompactionTuning.Default
  val applyDelays = mutableListOf<Duration>()
  private lateinit var inspector: ListingInspector
  val convergenceRequests = mutableListOf<DatasetId>()
  val listings = mutableListOf<List<SyncFile>>()
  var newerAppWinners: Set<DatasetId> = emptySet()

  /** The real consumer of the requests, when a test wires one; the lists above still record. */
  var convergenceCheck: ConvergenceCheck = ConvergenceCheck.None
  val failures = CycleFailures()
  var repairs: (TallybookDatabase, ChangeClock) -> Int = SyncRepairs::run

  /** Runs after the cycle decided to publish and before it captures the rows. */
  var beforeCapture: suspend () -> Unit = {}

  val stateStore: SyncStateStore
    get() = fixture.stateStore

  init {
    (remote as? AuditedRemote)?.onDelete = ::auditDelete
  }

  /** Records what this device's database held when [id] was deleted from Drive. */
  fun auditDelete(id: String) {
    val state = fixture.stateStore.current()
    val verified = state?.verifiedBaseFileId
    deleteAudit +=
        DeleteAudit(
            id = id,
            stagedId = state?.staged?.fileId,
            verifiedBase = verified,
            verifiedManifest = verified?.let(fixture.stateStore::baseManifest).orEmpty(),
        )
  }

  private val userInfo: HttpClient =
      createGoogleHttpClient(
          userInfoEngine
              ?: MockEngine {
                userInfoCalls++
                respond(
                    """{"sub":"$userInfoSubject"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
              }
      )
  private val tokens = VerifiedDriveTokens(client, links, GoogleApiTransport(userInfo))

  suspend fun associate() {
    stateStore.create(owner.subject, AssociationState.Ready)
  }

  suspend fun cycle(): SyncCycle {
    val checkpoints = SyncCheckpoints { atCheckpoint(it) }
    val context =
        CycleContext(
            stateStore = stateStore,
            telemetry = telemetry,
            checkpoints = checkpoints,
            clock = wall,
            sessionIsCurrent = { sessionGuard() },
            compaction = compaction,
            erasedElsewhere = { o, ids, device ->
              erasures += ErasedElsewhereEvidence(o, ids, device)
            },
        )
    val drive =
        OwnerDrive(
            owner,
            tokens,
            remote,
            pause = { backoffPauses += it },
            telemetry = telemetry,
            markerReports = markerReports,
        )
    val verifier = UploadVerifier(remote, stateStore, telemetry, checkpoints, wall)
    val changeClock = HybridChangeClock(wall, OwnNode)
    changeClock.prepare { DataOutcome.Success(fixture.maxStamp()) }
    inspector =
        ListingInspector(
            drive,
            context,
            object : ConvergenceCheck {
              override fun requested(winner: DatasetId) {
                convergenceRequests += winner
                convergenceCheck.requested(winner)
              }

              override fun needsNewerApp(winner: DatasetId) =
                  winner in newerAppWinners || convergenceCheck.needsNewerApp(winner)

              override fun listed(files: List<SyncFile>) {
                listings += files
                convergenceCheck.listed(files)
              }
            },
        )
    val applier =
        SyncApplier(
            fetcher = SyncFileFetcher(drive, codec),
            localStore = fixture.store,
            stateStore = stateStore,
            clock = changeClock,
            checkpoints = checkpoints,
            telemetry = telemetry,
            failures = failures,
            repairs = { database, repairClock -> repairs(database, repairClock) },
        )
    val preparer =
        PublicationPreparer(
            owner,
            fixture.store,
            stateStore,
            codec,
            {
              beforeCapture()
              OwnNode.nodeId()
            },
            wall,
        )
    val publisher = CyclePublisher(drive, preparer, verifier, context)
    if (realCompaction) {
      val real =
          SyncCompactor(
              drive,
              inspector,
              CompactionFold(drive, codec, fixture.store, context, tuning),
              CompactionUpload(preparer, publisher, context),
              context,
              pause = {
                relistDelays += it
                beforeRelist()
              },
          )
      compactor = real
      context.compaction = real
    }
    return SyncCycle(
        checks =
            CycleChecks(drive, ClockGuard(wall, changeClock, fixture.store), verifier, context),
        inspector = inspector,
        apply = CycleApply(drive, applier, inspector, context, pause = { applyDelays += it }),
        publisher = publisher,
        maintenance = CycleMaintenance(drive, inspector, context, tuning),
        context = context,
    )
  }

  suspend fun run(mode: CycleMode = CycleMode.Full): SyncStatus = cycle().run(mode)

  /** What the analysis decides on the files Drive holds now, with no request and no side effect. */
  suspend fun decision(): ListingDecision {
    val files = audited.stored.map { (id, file) -> audited.describe(id, file) } + audited.listedOnly
    return inspector.decide(Listing(files, audited.serverTime))
  }
}

internal class CycleFailures : DataFailureReporter {
  val operations = mutableListOf<DataOperation>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    operations += operation
  }
}

internal fun accountOf(subject: String): GoogleAccount = TEST_GOOGLE_ACCOUNT.copy(subject = subject)

/** A listed file this device never wrote: it exists in Drive's listing only. */
internal fun listedFile(
    id: String,
    dataset: String = CYCLE_OWNER.id.value,
    kind: SyncFileKind = SyncFileKind.Change,
    formatVersion: Int = 1,
    size: Long? = 10,
): SyncFile.Recognized =
    SyncFile.Recognized(
        fileId = id,
        kind = kind,
        datasetId = checkNotNull(DatasetId.parse(dataset)),
        node = FOREIGN_NODE,
        formatVersion = formatVersion,
        sha256 = "0".repeat(64),
        contentHash = "1".repeat(64).takeIf { kind == SyncFileKind.Base },
        manifestSha256 = "2".repeat(64).takeIf { kind == SyncFileKind.Base },
        supersedes = emptyList(),
        size = size,
        md5Checksum = null,
        sha256Checksum = null,
    )

internal fun withCycle(codec: SyncCodec = SyncCodec(), block: suspend (CycleHarness) -> Unit) =
    withLocalStore { fixture ->
      val harness = CycleHarness(fixture, codec)
      harness.associate()
      block(harness)
    }
