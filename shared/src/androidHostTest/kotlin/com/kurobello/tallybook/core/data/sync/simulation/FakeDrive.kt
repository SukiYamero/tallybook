package com.kurobello.tallybook.core.data.sync.simulation

import androidx.compose.runtime.Stable
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.cycleDigestsOf
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.sanitizeDeviceName
import com.kurobello.tallybook.core.network.google.DriveFileDto
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.map
import com.kurobello.tallybook.core.network.google.toDriveProperties
import com.kurobello.tallybook.core.network.google.toSyncFile
import kotlin.random.Random
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** The calls a [FakeDrive] answers, the unit a fault is aimed at. */
internal enum class DriveOp {
  List,
  GenerateIds,
  Create,
  Metadata,
  Download,
  Delete,
}

/**
 * What a call can suffer. Everything but [TimeoutAfterEffect] and [CorruptUpload] leaves Drive as
 * it was; those two apply the call and then lie about it or store other bytes than were sent.
 */
internal sealed interface DriveFault {
  data class Fail(val error: GoogleApiError) : DriveFault

  /** The create or delete happened and the response never arrived. */
  data object TimeoutAfterEffect : DriveFault

  /** The create stored bytes other than the ones sent; its checksums describe the stored ones. */
  data object CorruptUpload : DriveFault
}

/**
 * The branches of the upload verification chain (stage-1/task13): `md5Checksum` + `size` on the
 * response, else `sha256Checksum` + `size`, else a size-only response that forces a download.
 */
internal enum class ChecksumMode {
  Md5AndSize,
  Sha256AndSize,
  SizeOnly,
}

/**
 * What the database of the deleting [device] said at the moment a delete took effect: nothing
 * another device knows counts as proof. [erasing] marks a delete the device's account erasure made,
 * which no manifest covers: its own rules are checked apart.
 */
internal class DeleteEvidence(
    val device: Int,
    val stagedId: String?,
    val verifiedBase: String?,
    val manifest: Set<String>,
    val erasing: Boolean = false,
)

internal sealed interface DriveEvent {
  val seq: Int

  /** The index of the device whose call took effect. */
  val device: Int

  class Created(
      override val seq: Int,
      val id: String,
      val properties: SyncFileProperties,
      val storedBytes: ByteArray,
      val corrupted: Boolean,
      val serverTime: Instant,
      override val device: Int = 0,
      private val rawKind: String? = null,
      /** The datasets an erase marker names; empty for every other file. */
      val erasedDatasets: Set<DatasetId> = emptySet(),
  ) : DriveEvent {
    /**
     * The `tallybookKind` Drive stored: for a raw file, the one it was created with, which no typed
     * [SyncFileKind] may express (`access-check`).
     */
    val tallybookKind: String
      get() = rawKind ?: properties.kind.wireName

    val isSyncFile: Boolean
      get() =
          tallybookKind == SyncFileKind.Base.wireName ||
              tallybookKind == SyncFileKind.Change.wireName
  }

  class Deleted(
      override val seq: Int,
      val id: String,
      val evidence: DeleteEvidence?,
      override val device: Int = 0,
  ) : DriveEvent
}

/**
 * [hiddenListings] counts, per device, the listings that still omit this file. [raw] is the exact
 * `appProperties` of a file no typed create could express (a missing key); [properties] then holds
 * what could be read of it.
 */
internal class Stored(
    val properties: SyncFileProperties,
    val bytes: ByteArray,
    val hiddenListings: MutableMap<Int, Int>,
    val raw: Map<String, String>? = null,
)

/**
 * A hook that runs before the [nth] call of [op] of one view, counted from the moment it was armed.
 */
private class CallHook(val op: DriveOp, val nth: Int, val action: suspend () -> Unit) {
  var seen = 0
}

/** One call a device made to Drive, as the account's folder received it. */
internal class DriveCallRecord(val device: Int, val call: String)

/** A file Drive deleted that one device's listings keep showing for a few more calls. */
private class Ghost(val account: FakeDrive.Account, val file: SyncFile, var remaining: Int)

/**
 * An in-memory Drive `appDataFolder` for the simulation. Files are immutable and keep real bytes;
 * [audit] records every create and delete in order, with the device that made it. Each device talks
 * to its own [View]: listings lag behind creates and deletes by a number of listings per view, so
 * one device can see a stale listing while another sees the new one; a deleted file answers 404 by
 * ID at once; and calls fail as the view's faults plan.
 *
 * The drive itself is the single-device [SyncRemote]: it forwards to view 0 and exposes that view's
 * knobs, which is how the single-device simulation uses it.
 *
 * Every Google account has its own `appDataFolder` and audit log ([account]); a call lands in the
 * folder of the account whose token it carries (see [SimAccounts.subjectOf]). A token that names no
 * account, the by-hand grants of unit tests, lands in the [SIM_ACCOUNT_A] account's, and so do the
 * members below that are not about one account: they are the single-account API every existing
 * caller uses.
 *
 * Everything random draws from [random], so a seed replays the same Drive.
 */
internal class FakeDrive(private val random: Random, private val serverNow: () -> Instant) :
    SyncRemote {
  /**
   * One account's `appDataFolder`: its files, its history and the calls it received.
   *
   * `@Stable` because the Compose compiler gives an inner class no `$stable` field, yet a class
   * compiled in a later incremental pass reads the field through the binary class and fails with
   * `NoSuchFieldError`; the annotation makes the stability known without it.
   */
  @Stable
  inner class Account internal constructor(val subject: String) {
    internal val stored = linkedMapOf<String, Stored>()
    val audit = mutableListOf<DriveEvent>()
    val calls = mutableListOf<String>()

    /** [calls] with the device that made each, in the order Drive received them. */
    val callsByDevice = mutableListOf<DriveCallRecord>()

    val files: Map<String, ByteArray>
      get() = stored.mapValues { it.value.bytes }

    /**
     * The properties of the files a typed create wrote: an erase marker's are not a sync file's.
     */
    val propertiesById: Map<String, SyncFileProperties>
      get() = (stored - markerIds().toSet()).mapValues { it.value.properties }

    fun hasFile(id: String): Boolean = id in stored

    /** The kinds of the sync files this folder holds right now, in creation order. */
    fun kinds(): List<SyncFileKind> = propertiesById.values.map { it.kind }

    /** The ids of the files whose `tallybookKind` is the erase marker's, whatever their state. */
    fun markerIds(): List<String> =
        stored.filterValues { it.raw?.get(KIND_KEY) == ERASE_MARKER_KIND }.keys.toList()

    /** The erase markers the folder holds, classified as a listing classifies them. */
    fun markers(): List<SyncFile> = markerIds().map { classify(it, stored.getValue(it)) }

    /** The files of the folder with or without the erase markers. */
    fun files(excludingMarkers: Boolean): Map<String, ByteArray> =
        if (excludingMarkers) files - markerIds().toSet() else files

    /** The sync files (kind `base` or `change`) created from audit entry [seq] on, in order. */
    fun syncFilesCreatedSince(seq: Int): List<DriveEvent.Created> =
        audit.drop(seq).filterIsInstance<DriveEvent.Created>().filter { it.isSyncFile }

    /** Every file created from audit entry [seq] on, whatever its kind. */
    fun createdSince(seq: Int): List<DriveEvent.Created> =
        audit.drop(seq).filterIsInstance<DriveEvent.Created>()
  }

  private val accounts = linkedMapOf<String, Account>()

  /** The folder of the account [subject]; it exists, empty, from the first time it is asked for. */
  fun account(subject: String): Account = accounts.getOrPut(subject) { Account(subject) }

  private val primary = account(SIM_ACCOUNT_A.subject)

  private fun accountOf(grant: DriveAccessGrant): Account =
      SimAccounts.subjectOf(grant.accessToken)?.let(::account) ?: primary

  var checksums = ChecksumMode.Md5AndSize

  /** Every create fails with `StorageFull` until cleared: the account's quota is shared. */
  var full = false

  /** Whether responses carry a `Date` header. */
  var sendsDate = true

  val audit: MutableList<DriveEvent>
    get() = primary.audit

  /** How many times each fault was applied, as `op:fault`. */
  val injected = sortedMapOf<String, Int>()

  private val views = sortedMapOf<Int, View>()
  private var generated = 0

  /** The connection of the device with this [device] index; created on first use. */
  fun view(device: Int): View = views.getOrPut(device) { View(device) }

  private val single = view(0)

  /** A file created now appears in the listing after this many listings without it. */
  var createLag: Int by single::createLag

  /** A file deleted now keeps appearing in this many more listings. */
  var deleteLag: Int by single::deleteLag

  /** No call reaches Drive: the network is down. */
  var down: Boolean by single::down

  /** The chance that any call fails by itself, while a run is in its chaotic phase. */
  var chaosRate: Double by single::chaosRate

  /** Reads the device's database when a delete takes effect. */
  var deleteProbe: () -> DeleteEvidence? by single::deleteProbe

  val calls: List<String>
    get() = single.calls

  val files: Map<String, ByteArray>
    get() = primary.files

  val propertiesById: Map<String, SyncFileProperties>
    get() = primary.propertiesById

  fun hasFile(id: String): Boolean = primary.hasFile(id)

  /**
   * Whether some listing of one of the [devices] still hides a created file or shows a deleted one.
   */
  fun listingLags(devices: Iterable<Int> = views.keys): Boolean = devices.any {
    view(it).listingLags()
  }

  /** Makes every file vanish without an audit entry, the damage a test checks is noticed. */
  fun loseCurrentFiles() {
    primary.stored.clear()
  }

  /** Makes the file [id] vanish without an audit entry, as if someone deleted it in Drive. */
  fun lose(id: String) {
    check(primary.stored.remove(id) != null) { "$id is not on Drive" }
  }

  /** The next call of [op] of the first device fails with [fault], once. */
  fun failNext(op: DriveOp, fault: DriveFault) = single.failNext(op, fault)

  /** The next call of [op] by [device] fails with [fault], once. */
  fun failNext(device: Int, op: DriveOp, fault: DriveFault) = view(device).failNext(op, fault)

  /**
   * Runs [action] before the [nth] call of [op] by [device] proceeds, counting from now, once. It
   * is for what no checkpoint reaches, such as a file another device creates between a compaction's
   * listing and its download. [action] may write to Drive directly or run another device, whose
   * calls go through their own views.
   */
  fun onCall(device: Int, op: DriveOp, nth: Int, action: suspend () -> Unit) =
      view(device).onCall(op, nth, action)

  /** [onCall] for the first device, the one the single-device simulation uses. */
  fun onCall(op: DriveOp, nth: Int, action: suspend () -> Unit) = single.onCall(op, nth, action)

  /** Everything normal again, for every device. */
  fun clearFaults() {
    views.values.forEach(View::clearFaults)
    full = false
  }

  /** The time Drive reports; truncated to seconds like an HTTP `Date` header. */
  fun serverTime(): Instant = Instant.fromEpochSeconds(serverNow().epochSeconds)

  private fun date(): Instant? = if (sendsDate) serverTime() else null

  /**
   * What a real listing says of [file]: a file this app cannot read as a typed one (a missing
   * property, or a newer format) comes back as the production mapping of its properties would
   * classify it, not as a recognized file.
   */
  private fun classify(id: String, file: Stored): SyncFile {
    val readable = file.raw == null && file.properties.formatVersion <= SYNC_FILE_FORMAT_VERSION
    if (readable) return describe(id, file)
    val digests = cycleDigestsOf(file.bytes)
    val dto =
        DriveFileDto(
            id = id,
            appProperties = file.raw ?: file.properties.toDriveProperties(),
            size = digests.size.toString(),
            md5Checksum = digests.md5.takeIf { checksums == ChecksumMode.Md5AndSize },
            sha256Checksum = digests.sha256.takeIf { checksums == ChecksumMode.Sha256AndSize },
        )
    return checkNotNull(dto.toSyncFile(SYNC_FILE_FORMAT_VERSION))
  }

  private fun describe(id: String, file: Stored): SyncFile.Recognized {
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
        md5Checksum = digests.md5.takeIf { checksums == ChecksumMode.Md5AndSize },
        sha256Checksum = digests.sha256.takeIf { checksums == ChecksumMode.Sha256AndSize },
    )
  }

  override suspend fun list(grant: DriveAccessGrant) = single.list(grant)

  override suspend fun generateIds(grant: DriveAccessGrant, count: Int) =
      single.generateIds(grant, count)

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ) = single.create(grant, id, properties, bytes)

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = single.createEraseMarker(grant, id, data)

  override suspend fun metadata(grant: DriveAccessGrant, id: String) = single.metadata(grant, id)

  override suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long) =
      single.download(grant, id, maxBytes)

  override suspend fun delete(grant: DriveAccessGrant, id: String) = single.delete(grant, id)

  /** The kinds of the files Drive holds right now, in creation order. */
  fun kinds(): List<SyncFileKind> = primary.kinds()

  /**
   * One device's connection: the [SyncRemote] its production graph gets. The calls, the lag
   * counters, the faults and the network state are its own; the files are the drive's.
   */
  @Stable // See [Account].
  inner class View internal constructor(val device: Int) : SyncRemote {
    /** A file created now appears in this view's listings after this many listings without it. */
    var createLag = 0

    /** A file deleted now keeps appearing in this many more of this view's listings. */
    var deleteLag = 0

    /** No call of this view reaches Drive: its network is down. */
    var down = false

    /** The chance that any call of this view fails by itself. */
    var chaosRate = 0.0

    /** Reads this device's database when a delete of this view takes effect. */
    var deleteProbe: () -> DeleteEvidence? = { null }

    val calls = mutableListOf<String>()

    /** The create the next call of this view holds, until its test lets it through. */
    private var heldCreate: HeldCreate? = null

    private val queued = mutableMapOf<DriveOp, ArrayDeque<DriveFault>>()
    private val hooks = mutableListOf<CallHook>()
    private val ghosts = mutableListOf<Ghost>()

    /** The next call of [op] by this view fails with [fault], once. */
    fun failNext(op: DriveOp, fault: DriveFault) {
      queued.getOrPut(op) { ArrayDeque() }.addLast(fault)
    }

    /** See [FakeDrive.onCall]. */
    fun onCall(op: DriveOp, nth: Int, action: suspend () -> Unit) {
      require(nth >= 1) { "nth counts from 1" }
      hooks += CallHook(op, nth, action)
    }

    /**
     * A hook that fires is spent first, so an action that calls Drive again cannot re-trigger it.
     */
    private suspend fun hooksBefore(op: DriveOp) {
      val due = hooks.filter { it.op == op && ++it.seen == it.nth }
      hooks.removeAll(due)
      due.forEach { it.action() }
    }

    fun clearFaults() {
      queued.clear()
      chaosRate = 0.0
      down = false
    }

    fun listingLags(): Boolean =
        accounts.values.any { account ->
          account.stored.values.any { (it.hiddenListings[device] ?: 0) > 0 }
        } || ghosts.isNotEmpty()

    /**
     * The next create of this view reaches Drive and waits there: whoever sent it is suspended, and
     * if it is cancelled meanwhile (the session was closed), [HeldCreate.release] still lets Drive
     * accept it late, as a request already on the wire is.
     */
    fun holdNextCreate(): HeldCreate = HeldCreate().also { heldCreate = it }

    private fun faultFor(op: DriveOp): DriveFault? {
      val fault = nextFault(op)
      if (fault != null) injected.merge("$op:$fault", 1, Int::plus)
      return fault
    }

    private fun nextFault(op: DriveOp): DriveFault? {
      if (down) return DriveFault.Fail(GoogleApiError.Network)
      queued[op]?.removeFirstOrNull()?.let {
        return it
      }
      if (op == DriveOp.Create && full) return DriveFault.Fail(GoogleApiError.StorageFull)
      return if (chaosRate > 0.0 && random.nextDouble() < chaosRate) {
        chaosFaults.getValue(op).let { it[random.nextInt(it.size)] }
      } else {
        null
      }
    }

    override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> {
      hooksBefore(DriveOp.List)
      val account = accountOf(grant)
      record(account, "list")
      (faultFor(DriveOp.List) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      val mine = ghosts.filter { it.account === account }
      val visible =
          account.stored
              .filterValues { (it.hiddenListings[device] ?: 0) == 0 }
              .map { (id, file) -> classify(id, file) } +
              mine.filter { it.remaining > 0 }.map { it.file }
      account.stored.values.forEach { file ->
        file.hiddenListings.computeIfPresent(device) { _, left -> maxOf(left - 1, 0) }
      }
      mine.forEach { it.remaining-- }
      ghosts.removeAll { it.remaining <= 0 }
      return GoogleApiResult.Success(Listing(visible, date()), date())
    }

    override suspend fun generateIds(
        grant: DriveAccessGrant,
        count: Int,
    ): GoogleApiResult<List<String>> {
      hooksBefore(DriveOp.GenerateIds)
      record(accountOf(grant), "generateIds")
      (faultFor(DriveOp.GenerateIds) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      return GoogleApiResult.Success(
          List(count) { "f-${(++generated).toString().padStart(4, '0')}" },
          date(),
      )
    }

    override suspend fun create(
        grant: DriveAccessGrant,
        id: String,
        properties: SyncFileProperties,
        bytes: ByteArray,
    ): GoogleApiResult<SyncFile.Recognized> {
      hooksBefore(DriveOp.Create)
      val account = accountOf(grant)
      record(account, "create:$id:${properties.kind.name.lowercase()}")
      val fault = faultFor(DriveOp.Create)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      if (id in account.stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
      heldCreate?.let { held ->
        heldCreate = null
        held.wait { accept(account, id, properties, bytes, fault == DriveFault.CorruptUpload) }
      }
      if (id in account.stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
      val file = accept(account, id, properties, bytes, fault == DriveFault.CorruptUpload)
      return if (fault == DriveFault.TimeoutAfterEffect) {
        GoogleApiResult.Failure(GoogleApiError.Network)
      } else {
        GoogleApiResult.Success(describe(id, file), date())
      }
    }

    private fun record(account: Account, call: String) {
      calls += call
      account.calls += call
      account.callsByDevice += DriveCallRecord(device, call)
    }

    /** The create takes effect: Drive stores the file and the history says who made it. */
    private fun accept(
        account: Account,
        id: String,
        properties: SyncFileProperties,
        bytes: ByteArray,
        corrupt: Boolean,
    ): Stored {
      val lags = views.mapValuesTo(mutableMapOf()) { it.value.createLag }
      val file = Stored(properties, if (corrupt) bytes + 1 else bytes, lags)
      account.stored[id] = file
      account.audit +=
          DriveEvent.Created(
              account.audit.size,
              id,
              properties,
              file.bytes,
              corrupt,
              serverNow(),
              device,
          )
      return file
    }

    /**
     * Creates a file with exactly [properties] as its `appProperties`, the way the debug poison
     * tool plants a file no production writer can produce. It is attributed and audited like a
     * create; [DriveEvent.Created.properties] holds what could be read of the map, with an empty
     * `sha256` when the map has none, so no decoder will accept the bytes.
     */
    suspend fun createRaw(
        id: String,
        properties: Map<String, String>,
        bytes: ByteArray,
        account: Account = primary,
        erased: Set<DatasetId> = emptySet(),
    ): GoogleApiResult<Unit> {
      hooksBefore(DriveOp.Create)
      record(account, "create:$id:raw")
      val fault = faultFor(DriveOp.Create)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      if (id in account.stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
      val read = readableProperties(properties)
      val lags = views.mapValuesTo(mutableMapOf()) { it.value.createLag }
      account.stored[id] = Stored(read, bytes, lags, raw = properties)
      account.audit +=
          DriveEvent.Created(
              account.audit.size,
              id,
              read,
              bytes,
              false,
              serverNow(),
              device,
              rawKind = properties[KIND_KEY],
              erasedDatasets = erased,
          )
      return GoogleApiResult.Success(Unit, date())
    }

    /** The marker is stored as the properties the production writer sends, with the `{}` body. */
    override suspend fun createEraseMarker(
        grant: DriveAccessGrant,
        id: String,
        data: EraseMarkerData,
    ): GoogleApiResult<SyncFile.EraseMarker> =
        createRaw(id, data.toDriveProperties(), MARKER_BODY, accountOf(grant), data.datasetIds)
            .map {
              SyncFile.EraseMarker(
                  id,
                  data.datasetIds,
                  data.erasedAt,
                  sanitizeDeviceName(data.device),
              )
            }

    override suspend fun metadata(
        grant: DriveAccessGrant,
        id: String,
    ): GoogleApiResult<SyncFile?> {
      hooksBefore(DriveOp.Metadata)
      val account = accountOf(grant)
      record(account, "metadata:$id")
      (faultFor(DriveOp.Metadata) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      return GoogleApiResult.Success(account.stored[id]?.let { classify(id, it) }, date())
    }

    override suspend fun download(
        grant: DriveAccessGrant,
        id: String,
        maxBytes: Long,
    ): GoogleApiResult<ByteArray> {
      hooksBefore(DriveOp.Download)
      val account = accountOf(grant)
      record(account, "download:$id")
      (faultFor(DriveOp.Download) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      val file = account.stored[id] ?: return GoogleApiResult.Failure(GoogleApiError.NotFound)
      return if (file.bytes.size > maxBytes) {
        GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
      } else {
        GoogleApiResult.Success(file.bytes, date())
      }
    }

    override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
      hooksBefore(DriveOp.Delete)
      val account = accountOf(grant)
      record(account, "delete:$id")
      val fault = faultFor(DriveOp.Delete)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      val file = account.stored[id]
      if (file != null) {
        account.audit += DriveEvent.Deleted(account.audit.size, id, deleteProbe(), device)
        views.values.forEach { view ->
          if (view.deleteLag > 0) {
            view.ghosts += Ghost(account, classify(id, file), view.deleteLag)
          }
        }
        account.stored.remove(id)
      }
      return if (fault == DriveFault.TimeoutAfterEffect) {
        GoogleApiResult.Failure(GoogleApiError.Network)
      } else {
        GoogleApiResult.Success(Unit, date())
      }
    }
  }

  /**
   * A create that reached Drive and has not been answered. A caller that was cancelled while it
   * waited has gone, but its request still lands on [release].
   */
  class HeldCreate internal constructor() {
    private val open = CompletableDeferred<Unit>()
    private var late: (() -> Unit)? = null
    private var callerGone = false

    /** The request is on Drive's side and the caller waits for the answer. */
    var isSent = false
      private set

    internal suspend fun wait(lateEffect: () -> Unit) {
      isSent = true
      late = lateEffect
      try {
        open.await()
      } catch (error: CancellationException) {
        callerGone = true
        throw error
      }
    }

    /** Answers a waiting caller, or lets Drive accept the request of one that has gone. */
    fun release() {
      open.complete(Unit)
      if (callerGone) late?.invoke()
      late = null
    }
  }

  private fun readableProperties(raw: Map<String, String>): SyncFileProperties =
      SyncFileProperties(
          kind = raw[KIND_KEY]?.let(SyncFileKind::fromWireName) ?: SyncFileKind.Change,
          datasetId = raw[DATASET_KEY]?.let(DatasetId::parse) ?: UNKNOWN_DATASET,
          node = raw[NODE_KEY].orEmpty(),
          formatVersion = raw[FORMAT_KEY]?.toIntOrNull() ?: SYNC_FILE_FORMAT_VERSION,
          sha256 = raw[SHA256_KEY].orEmpty(),
          contentHash = raw[CONTENT_HASH_KEY],
          manifestSha256 = raw[MANIFEST_KEY],
          supersedes = (0 until MAX_SUPERSEDES).mapNotNull { raw["sup$it"] },
      )

  private companion object {
    val MARKER_BODY = "{}".encodeToByteArray()
    const val KIND_KEY = "tallybookKind"
    const val DATASET_KEY = "datasetId"
    const val NODE_KEY = "node"
    const val FORMAT_KEY = "formatVersion"
    const val SHA256_KEY = "sha256"
    const val CONTENT_HASH_KEY = "contentHash"
    const val MANIFEST_KEY = "manifestSha256"
    const val MAX_SUPERSEDES = 8
    val UNKNOWN_DATASET = checkNotNull(DatasetId.parse("raw-file"))

    val transient = DriveFault.Fail(GoogleApiError.Transient)
    val unauthorized = DriveFault.Fail(GoogleApiError.Unauthorized)
    val network = DriveFault.Fail(GoogleApiError.Network)
    val rateLimited = DriveFault.Fail(GoogleApiError.RateLimited)

    val chaosFaults: Map<DriveOp, List<DriveFault>> =
        mapOf(
            DriveOp.List to listOf(transient, unauthorized, network, rateLimited),
            DriveOp.GenerateIds to listOf(transient, network),
            DriveOp.Create to
                listOf(
                    transient,
                    unauthorized,
                    network,
                    DriveFault.Fail(GoogleApiError.StorageFull),
                    DriveFault.TimeoutAfterEffect,
                    DriveFault.CorruptUpload,
                ),
            DriveOp.Metadata to listOf(transient, network, unauthorized),
            DriveOp.Download to listOf(transient, network, unauthorized),
            DriveOp.Delete to
                listOf(transient, network, unauthorized, DriveFault.TimeoutAfterEffect),
        )
  }
}
