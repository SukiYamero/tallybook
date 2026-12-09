package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.cycleDigestsOf
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.DriveFileDto
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.toDriveProperties
import com.kurobello.tallybook.core.network.google.toSyncFile
import kotlin.random.Random
import kotlin.time.Instant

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
 * another device knows counts as proof.
 */
internal class DeleteEvidence(
    val device: Int,
    val stagedId: String?,
    val verifiedBase: String?,
    val manifest: Set<String>,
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
  ) : DriveEvent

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
private class Stored(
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

/** A file Drive deleted that one device's listings keep showing for a few more calls. */
private class Ghost(val file: SyncFile, var remaining: Int)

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
 * Everything random draws from [random], so a seed replays the same Drive.
 */
internal class FakeDrive(private val random: Random, private val serverNow: () -> Instant) :
    SyncRemote {
  var checksums = ChecksumMode.Md5AndSize

  /** Every create fails with `StorageFull` until cleared: the account's quota is shared. */
  var full = false

  /** Whether responses carry a `Date` header. */
  var sendsDate = true

  val audit = mutableListOf<DriveEvent>()

  /** How many times each fault was applied, as `op:fault`. */
  val injected = sortedMapOf<String, Int>()

  private val stored = linkedMapOf<String, Stored>()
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
    get() = stored.mapValues { it.value.bytes }

  val propertiesById: Map<String, SyncFileProperties>
    get() = stored.mapValues { it.value.properties }

  fun hasFile(id: String): Boolean = id in stored

  /**
   * Whether some listing of one of the [devices] still hides a created file or shows a deleted one.
   */
  fun listingLags(devices: Iterable<Int> = views.keys): Boolean = devices.any {
    view(it).listingLags()
  }

  /** Makes every file vanish without an audit entry, the damage a test checks is noticed. */
  fun loseCurrentFiles() {
    stored.clear()
  }

  /** Makes the file [id] vanish without an audit entry, as if someone deleted it in Drive. */
  fun lose(id: String) {
    check(stored.remove(id) != null) { "$id is not on Drive" }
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

  override suspend fun metadata(grant: DriveAccessGrant, id: String) = single.metadata(grant, id)

  override suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long) =
      single.download(grant, id, maxBytes)

  override suspend fun delete(grant: DriveAccessGrant, id: String) = single.delete(grant, id)

  /** The kinds of the files Drive holds right now, in creation order. */
  fun kinds(): List<SyncFileKind> = stored.values.map { it.properties.kind }

  /**
   * One device's connection: the [SyncRemote] its production graph gets. The calls, the lag
   * counters, the faults and the network state are its own; the files are the drive's.
   */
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
        stored.values.any { (it.hiddenListings[device] ?: 0) > 0 } || ghosts.isNotEmpty()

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
      calls += "list"
      (faultFor(DriveOp.List) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      val visible =
          stored
              .filterValues { (it.hiddenListings[device] ?: 0) == 0 }
              .map { (id, file) -> classify(id, file) } +
              ghosts.filter { it.remaining > 0 }.map { it.file }
      stored.values.forEach { file ->
        file.hiddenListings.computeIfPresent(device) { _, left -> maxOf(left - 1, 0) }
      }
      ghosts.forEach { it.remaining-- }
      ghosts.removeAll { it.remaining <= 0 }
      return GoogleApiResult.Success(Listing(visible, date()), date())
    }

    override suspend fun generateIds(
        grant: DriveAccessGrant,
        count: Int,
    ): GoogleApiResult<List<String>> {
      hooksBefore(DriveOp.GenerateIds)
      calls += "generateIds"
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
      calls += "create:$id:${properties.kind.name.lowercase()}"
      val fault = faultFor(DriveOp.Create)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      if (id in stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
      val corrupt = fault == DriveFault.CorruptUpload
      val lags = views.mapValuesTo(mutableMapOf()) { it.value.createLag }
      val file = Stored(properties, if (corrupt) bytes + 1 else bytes, lags)
      stored[id] = file
      audit +=
          DriveEvent.Created(audit.size, id, properties, file.bytes, corrupt, serverNow(), device)
      return if (fault == DriveFault.TimeoutAfterEffect) {
        GoogleApiResult.Failure(GoogleApiError.Network)
      } else {
        GoogleApiResult.Success(describe(id, file), date())
      }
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
    ): GoogleApiResult<Unit> {
      hooksBefore(DriveOp.Create)
      calls += "create:$id:raw"
      val fault = faultFor(DriveOp.Create)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      if (id in stored) return GoogleApiResult.Failure(GoogleApiError.Conflict)
      val read = readableProperties(properties)
      val lags = views.mapValuesTo(mutableMapOf()) { it.value.createLag }
      stored[id] = Stored(read, bytes, lags, raw = properties)
      audit += DriveEvent.Created(audit.size, id, read, bytes, false, serverNow(), device)
      return GoogleApiResult.Success(Unit, date())
    }

    override suspend fun metadata(
        grant: DriveAccessGrant,
        id: String,
    ): GoogleApiResult<SyncFile?> {
      hooksBefore(DriveOp.Metadata)
      calls += "metadata:$id"
      (faultFor(DriveOp.Metadata) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      return GoogleApiResult.Success(stored[id]?.let { classify(id, it) }, date())
    }

    override suspend fun download(
        grant: DriveAccessGrant,
        id: String,
        maxBytes: Long,
    ): GoogleApiResult<ByteArray> {
      hooksBefore(DriveOp.Download)
      calls += "download:$id"
      (faultFor(DriveOp.Download) as? DriveFault.Fail)?.let {
        return GoogleApiResult.Failure(it.error)
      }
      val file = stored[id] ?: return GoogleApiResult.Failure(GoogleApiError.NotFound)
      return if (file.bytes.size > maxBytes) {
        GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
      } else {
        GoogleApiResult.Success(file.bytes, date())
      }
    }

    override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
      hooksBefore(DriveOp.Delete)
      calls += "delete:$id"
      val fault = faultFor(DriveOp.Delete)
      if (fault is DriveFault.Fail) return GoogleApiResult.Failure(fault.error)
      val file = stored[id]
      if (file != null) {
        audit += DriveEvent.Deleted(audit.size, id, deleteProbe(), device)
        views.values.forEach { view ->
          if (view.deleteLag > 0) view.ghosts += Ghost(classify(id, file), view.deleteLag)
        }
        stored.remove(id)
      }
      return if (fault == DriveFault.TimeoutAfterEffect) {
        GoogleApiResult.Failure(GoogleApiError.Network)
      } else {
        GoogleApiResult.Success(Unit, date())
      }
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
