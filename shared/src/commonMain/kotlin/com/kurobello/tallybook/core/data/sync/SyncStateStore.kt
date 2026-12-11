package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.TransactionWithoutReturn
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.kurobello.tallybook.core.database.Sync_state
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncFailure
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncState
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private const val PLAN_MANIFEST = "manifest"
private const val PLAN_SUPERSEDES = "supersedes"
private const val PLAN_CLEANUP = "cleanup"
private const val ALERT_2_MIB = 2
private const val ALERT_4_MIB = 4
private const val BYTES_PER_MIB = 1024L * 1024
private val BASE_SIZE_ALERT_LEVELS = setOf(ALERT_2_MIB, ALERT_4_MIB)
private val idListSerializer = ListSerializer(String.serializer())

/**
 * What [SyncStateStore.settleStaged] settled; [crossedLevel] is the base-size level newly raised.
 */
data class Settlement(val file: StagedFile?, val crossedLevel: Int?)

/** One quarantine to record; [maxStampMillis] is required exactly for a future stamp. */
data class QuarantineEntry(
    val fileId: String,
    val reason: QuarantineReason,
    val maxStampMillis: Long? = null,
)

private fun StagedFile.baseSizeLevel(): Int? =
    when {
      kind != SyncFileKind.Base -> null
      digests.size >= ALERT_4_MIB * BYTES_PER_MIB -> ALERT_4_MIB
      digests.size >= ALERT_2_MIB * BYTES_PER_MIB -> ALERT_2_MIB
      else -> null
    }

/**
 * The only code that writes the sync tables of one dataset, over the dataset's own database so the
 * association can use it on a privately opened one.
 *
 * Every transition exists twice: a plain function with a [TransactionWithoutReturn] receiver, to be
 * composed inside a caller's transaction (a stage, an acknowledgement and a base-size alert commit
 * together or not at all), and a suspend function of the same name that runs it in its own. Inside
 * `with(store)` the suspend form shadows the receiver one, so call the latter on the transaction
 * explicitly: `database.transaction { with(store) { this@transaction.acknowledgeStaged(now) } }`.
 * Plain reads may run on any thread inside a caller's transaction; [read] and [readTransaction] are
 * their suspend forms. A storage failure throws, and a transition on a dataset without a
 * `sync_state` row is an [IllegalStateException].
 */
// One cohesive writer: splitting it would scatter the invariants the transitions keep together.
@Suppress("TooManyFunctions")
class SyncStateStore(
    private val database: TallybookDatabase,
    private val dispatcher: CoroutineDispatcher,
) {

  private val queries
    get() = database.syncQueries

  fun current(): SyncState? = queries.selectSyncState().executeAsOneOrNull()?.toState()

  suspend fun read(): SyncState? = withContext(dispatcher) { current() }

  /** Runs [block] over one consistent snapshot of the sync tables. */
  suspend fun <T> readTransaction(block: SyncStateStore.() -> T): T =
      withContext(dispatcher) { database.transactionWithResult { block() } }

  fun observe(): Flow<SyncState?> =
      queries.selectSyncState().asFlow().mapToOneOrNull(dispatcher).map { it?.toState() }

  /**
   * One emission per write to any stamped table made after collection starts. The query is never
   * executed: SQLDelight notifies it on any repository write, while the outbox triggers' own
   * inserts notify nobody, so the signal says "something changed" and the outbox says what.
   */
  fun changes(): Flow<Unit> = queries.changeSignal().asFlow().drop(1).map {}

  fun outboxKeys(): List<AggregateKey> =
      queries.selectOutboxKeys().executeAsList().map { AggregateKey(it.table_name, it.row_id) }

  fun outboxSize(): Int = queries.countOutbox().executeAsOne().toInt()

  fun stagedKeys(): Map<AggregateKey, ChangeStamp> =
      queries.selectStagedKeys().executeAsList().associate {
        AggregateKey(it.table_name, it.row_id) to ChangeStamp.parse(it.stamp)
      }

  fun stagedPlan(): StagedPlan {
    val entries = queries.selectPlanEntries().executeAsList()
    return StagedPlan(
        manifest =
            entries
                .filter { it.role == PLAN_MANIFEST }
                .associate { it.file_id to kindOf(requireNotNull(it.kind)) },
        supersedes = entries.filter { it.role == PLAN_SUPERSEDES }.map { it.file_id }.toSet(),
        cleanup = entries.filter { it.role == PLAN_CLEANUP }.map { it.file_id }.toSet(),
    )
  }

  fun appliedFiles(): Map<String, SyncFileKind> =
      queries.selectAppliedFiles().executeAsList().associate { it.file_id to kindOf(it.kind) }

  fun baseManifest(baseId: String): Set<String> =
      queries.selectBaseManifest(baseId).executeAsList().toSet()

  fun cleanupIds(): Set<String> = queries.selectCleanup().executeAsList().toSet()

  fun quarantined(): Map<String, QuarantineReason> =
      queries.selectQuarantine().executeAsList().associate {
        it.file_id to parseQuarantine(it.reason).first
      }

  /** The recorded maximum stamp millis of every [QuarantineReason.FutureStamp] entry. */
  fun quarantinedStamps(): Map<String, Long> =
      queries
          .selectQuarantine()
          .executeAsList()
          .mapNotNull { row -> parseQuarantine(row.reason).second?.let { row.file_id to it } }
          .toMap()

  /**
   * Starts the dataset's sync bookkeeping; a second call fails, so a live association is never
   * overwritten.
   */
  fun TransactionWithoutReturn.create(ownerSubject: String, association: AssociationState) {
    check(queries.selectSyncState().executeAsOneOrNull() == null) { "Sync state already exists" }
    queries.insertSyncState(ownerSubject, association.code)
  }

  fun TransactionWithoutReturn.markAssociationReady(counts: AssociationCounts) {
    check(requireState().association == AssociationState.Building.code) {
      "Association is not building"
    }
    queries.updateAssociationReady(Json.encodeToString(AssociationCounts.serializer(), counts))
  }

  /**
   * Persists the file about to be created and the keys it captured. A base carries its [plan]; a
   * change must not. Only one file is staged at a time.
   */
  fun TransactionWithoutReturn.stage(
      file: StagedFile,
      keys: Map<AggregateKey, ChangeStamp>,
      plan: StagedPlan? = null,
  ) {
    check(requireState().staged_file_id == null) { "A file is already staged" }
    require((file.kind == SyncFileKind.Base) == (plan != null)) {
      "Only a base is staged with a plan"
    }
    queries.updateStagedFile(
        file.fileId,
        file.kind.wireName,
        file.digests.sha256,
        file.digests.md5,
        file.digests.size,
    )
    keys.forEach { (key, stamp) -> queries.insertStagedKey(key.table, key.id, stamp.value) }
    plan?.let { stagePlan(it) }
  }

  /**
   * Settles the staged file as uploaded and verified, all in the caller's transaction: its keys
   * leave the outbox unless their row changed since staging, the file (and for a base its manifest)
   * joins the applied set, a base becomes the verified base and installs the plan's cleanup set,
   * and the staged state and plan are cleared. Returns the settled file, or `null` when nothing was
   * staged.
   *
   * A base also joins the known bases (less those it supersedes) in the same transaction: a listing
   * that has not caught up with it is then told apart from a missing one by asking Drive for its
   * ID, rather than read as a dataset with no base.
   */
  fun TransactionWithoutReturn.acknowledgeStaged(publishedAt: Instant): StagedFile? {
    val staged = requireState().toStagedFile() ?: return null
    queries.deleteStagedKeysFromOutbox()
    queries.insertAppliedFile(staged.fileId, staged.kind.wireName)
    if (staged.kind == SyncFileKind.Base) {
      val plan = stagedPlan()
      plan.manifest.forEach { (fileId, kind) ->
        queries.insertBaseManifestEntry(staged.fileId, fileId)
        queries.insertAppliedFile(fileId, kind.wireName)
      }
      plan.cleanup.forEach { queries.insertCleanup(it) }
      queries.updateVerifiedBase(staged.fileId)
      val known = Json.decodeFromString(idListSerializer, requireState().last_known_bases)
      this.recordListing(known.filterNot { it in plan.supersedes } + staged.fileId)
      queries.updateCompactionPhase(
          if (queries.selectCleanup().executeAsList().isEmpty()) CompactionPhase.None.code
          else CompactionPhase.Cleaning.code
      )
    }
    clearStagedRows()
    queries.updateLastPublishAt(publishedAt.toString())
    return staged
  }

  /**
   * [acknowledgeStaged] and, for a base whose size first crosses 2 or 4 MiB, [raiseBaseSizeAlert],
   * in the caller's transaction so the alert is raised exactly when the acknowledgement commits.
   */
  fun TransactionWithoutReturn.settleStaged(publishedAt: Instant): Settlement {
    val file = this.acknowledgeStaged(publishedAt)
    val level = file?.baseSizeLevel()?.takeIf { this.raiseBaseSizeAlert(it) }
    return Settlement(file, level)
  }

  /** Abandons the staged file; an unfinished compaction upload ends with it. */
  fun TransactionWithoutReturn.clearStaged() {
    val state = requireState()
    clearStagedRows()
    if (state.compaction_phase == CompactionPhase.Uploading.code) {
      queries.updateCompactionPhase(CompactionPhase.None.code)
    }
  }

  fun TransactionWithoutReturn.pause(reason: SyncPause, detail: String? = null) {
    requireState()
    queries.updatePause(reason.code, detail)
  }

  fun TransactionWithoutReturn.clearPause() {
    requireState()
    queries.updatePause(NO_PAUSE, null)
  }

  /** Remembers the current bases of the last successful listing. */
  fun TransactionWithoutReturn.recordListing(baseIds: Collection<String>) {
    requireState()
    queries.updateLastKnownBases(Json.encodeToString(idListSerializer, baseIds.toList()))
  }

  /** Counts one more consecutive confirmation that the known bases are gone; returns the streak. */
  fun TransactionWithoutReturn.missingObserved(): Int {
    requireState()
    queries.updateMissingStreakIncrement()
    return requireState().missing_streak.toInt()
  }

  fun TransactionWithoutReturn.missingCleared() {
    requireState()
    queries.updateMissingStreakReset()
  }

  /**
   * The D3 "back up again" write: forgets the verified base and the listing, keeps the applied set.
   */
  fun TransactionWithoutReturn.forgetVerifiedBase() {
    requireState()
    queries.forgetVerifiedBase()
  }

  fun TransactionWithoutReturn.removeCleanup(fileId: String) {
    queries.deleteCleanup(fileId)
    if (queries.selectCleanup().executeAsList().isEmpty()) {
      endCleaningPhase()
    }
  }

  fun TransactionWithoutReturn.setCompactionPhase(phase: CompactionPhase) {
    requireState()
    queries.updateCompactionPhase(phase.code)
  }

  /**
   * Quarantines [fileId]. A [QuarantineReason.FutureStamp] requires [maxStampMillis], the highest
   * stamp the file carries, stored as `future_stamp@<millis>` so [releaseFutureStamps] can free it;
   * no other reason takes one.
   */
  fun TransactionWithoutReturn.quarantine(
      fileId: String,
      reason: QuarantineReason,
      maxStampMillis: Long? = null,
  ) {
    require((reason == QuarantineReason.FutureStamp) == (maxStampMillis != null)) {
      "Only a future-stamp quarantine records a maximum stamp, and it must"
    }
    val stored = maxStampMillis?.let { "${reason.code}$STAMP_SEPARATOR$it" } ?: reason.code
    queries.upsertQuarantine(fileId, stored)
  }

  /** Quarantines every entry of [entries], with the rules of [quarantine] for each one. */
  fun TransactionWithoutReturn.quarantineMany(entries: Collection<QuarantineEntry>) {
    entries.forEach { this.quarantine(it.fileId, it.reason, it.maxStampMillis) }
  }

  /**
   * Leaves [fileIds] out for good: each is quarantined as [QuarantineReason.Declined], which every
   * later listing analysis removes before it computes anything. A declined file is no longer a base
   * this database knows or relies on, so it leaves the known bases, and when it was the verified
   * base the verification and the cleanup it installed go too: a base the person cannot read is no
   * authority for a delete.
   */
  fun TransactionWithoutReturn.decline(fileIds: Collection<String>) {
    val state = requireState()
    this.quarantineMany(fileIds.map { QuarantineEntry(it, QuarantineReason.Declined) })
    if (state.verified_base_file_id in fileIds) {
      this.forgetVerifiedBase()
      queries.selectCleanup().executeAsList().forEach { this.removeCleanup(it) }
    }
    val known = Json.decodeFromString(idListSerializer, requireState().last_known_bases)
    if (known.any { it in fileIds }) this.recordListing(known.filterNot { it in fileIds })
  }

  /** Lifts the quarantine of [fileIds]; an ID that is not quarantined is ignored. */
  fun TransactionWithoutReturn.clearQuarantine(fileIds: Collection<String>) {
    fileIds.forEach { queries.deleteQuarantine(it) }
  }

  /**
   * Deletes the [QuarantineReason.FutureStamp] entries whose recorded maximum is at or below
   * [limitMillis] and returns how many; every other reason stays.
   */
  fun TransactionWithoutReturn.releaseFutureStamps(limitMillis: Long): Int {
    val due = quarantinedStamps().filterValues { it <= limitMillis }.keys
    due.forEach { queries.deleteQuarantine(it) }
    return due.size
  }

  /**
   * Raises the reported base-size threshold to [level] (2 or 4); `true` when it was newly crossed.
   */
  fun TransactionWithoutReturn.raiseBaseSizeAlert(level: Int): Boolean {
    require(level in BASE_SIZE_ALERT_LEVELS) { "Unknown base size alert level" }
    if (level <= requireState().base_size_alert) return false
    queries.updateBaseSizeAlert(level.toLong())
    return true
  }

  /** Counts a failure; the streak grows only while [reason] repeats. Returns the streak. */
  fun TransactionWithoutReturn.recordFailure(reason: String): Int {
    requireState()
    queries.updateFailure(reason)
    return requireState().failure_streak.toInt()
  }

  fun TransactionWithoutReturn.clearFailure() {
    requireState()
    queries.clearFailure()
  }

  /** Counts a failed convergence into [winner]; the streak restarts when the winner changes. */
  fun TransactionWithoutReturn.recordConvergenceBlock(winner: DatasetId): ConvergenceBlock {
    requireState()
    queries.recordConvergenceBlock(winner.value)
    return checkNotNull(requireState().toConvergenceBlock())
  }

  /**
   * Records [files] as applied, with their kinds: files whose rows were merged and the files a
   * received base's manifest covers.
   */
  fun TransactionWithoutReturn.recordApplied(files: Map<String, SyncFileKind>) {
    requireState()
    files.forEach { (fileId, kind) -> queries.insertAppliedFile(fileId, kind.wireName) }
  }

  /**
   * Replaces the applied set and every recorded base manifest with exactly [files] and [manifests]:
   * for a database whose rows were just replaced, a file it applied before holds rows it no longer
   * has, and a stale entry would make every later compaction fold files the rows do not contain.
   */
  fun TransactionWithoutReturn.replaceApplied(
      files: Map<String, SyncFileKind>,
      manifests: Map<String, Collection<String>>,
  ) {
    requireState()
    queries.deleteAllAppliedFiles()
    queries.deleteAllBaseManifests()
    this.recordApplied(files)
    manifests.forEach { (baseId, manifest) -> this.recordBaseManifest(baseId, manifest) }
  }

  /** Records the [manifest] of a received base, the files its content provably includes. */
  fun TransactionWithoutReturn.recordBaseManifest(baseId: String, manifest: Collection<String>) {
    requireState()
    manifest.forEach { queries.insertBaseManifestEntry(baseId, it) }
  }

  /**
   * Drops [keys] from the outbox: the keys of rows a merge wrote (the row now equals a file Drive
   * holds), `SEED` writes and rows that vanished, none of which is published.
   */
  fun TransactionWithoutReturn.dropFromOutbox(keys: Collection<AggregateKey>) {
    keys.forEach { queries.deleteOutboxKey(it.table, it.id) }
  }

  fun TransactionWithoutReturn.clearOutbox() {
    queries.deleteAllOutbox()
  }

  suspend fun create(ownerSubject: String, association: AssociationState) = inTransaction {
    this.create(ownerSubject, association)
  }

  suspend fun markAssociationReady(counts: AssociationCounts) = inTransaction {
    this.markAssociationReady(counts)
  }

  suspend fun stage(file: StagedFile, keys: Map<AggregateKey, ChangeStamp>, plan: StagedPlan?) =
      inTransaction {
        this.stage(file, keys, plan)
      }

  suspend fun acknowledgeStaged(publishedAt: Instant): StagedFile? = inTransaction {
    this.acknowledgeStaged(publishedAt)
  }

  suspend fun settleStaged(publishedAt: Instant): Settlement = inTransaction {
    this.settleStaged(publishedAt)
  }

  suspend fun clearStaged() = inTransaction { this.clearStaged() }

  suspend fun pause(reason: SyncPause, detail: String? = null) = inTransaction {
    this.pause(reason, detail)
  }

  suspend fun clearPause() = inTransaction { this.clearPause() }

  suspend fun recordListing(baseIds: Collection<String>) = inTransaction {
    this.recordListing(baseIds)
  }

  suspend fun missingObserved(): Int = inTransaction { this.missingObserved() }

  suspend fun missingCleared() = inTransaction { this.missingCleared() }

  suspend fun forgetVerifiedBase() = inTransaction { this.forgetVerifiedBase() }

  suspend fun removeCleanup(fileId: String) = inTransaction { this.removeCleanup(fileId) }

  suspend fun setCompactionPhase(phase: CompactionPhase) = inTransaction {
    this.setCompactionPhase(phase)
  }

  suspend fun quarantine(
      fileId: String,
      reason: QuarantineReason,
      maxStampMillis: Long? = null,
  ) = inTransaction { this.quarantine(fileId, reason, maxStampMillis) }

  suspend fun quarantineMany(entries: Collection<QuarantineEntry>) = inTransaction {
    this.quarantineMany(entries)
  }

  /** [decline] and lifting the pause the declined files raised, in one transaction. */
  suspend fun declineAndResume(fileIds: Collection<String>) = inTransaction {
    this.decline(fileIds)
    this.clearPause()
  }

  suspend fun clearQuarantine(fileIds: Collection<String>) = inTransaction {
    this.clearQuarantine(fileIds)
  }

  suspend fun releaseFutureStamps(limitMillis: Long): Int = inTransaction {
    this.releaseFutureStamps(limitMillis)
  }

  suspend fun raiseBaseSizeAlert(level: Int): Boolean = inTransaction {
    this.raiseBaseSizeAlert(level)
  }

  suspend fun recordFailure(reason: String): Int = inTransaction { this.recordFailure(reason) }

  suspend fun clearFailure() = inTransaction { this.clearFailure() }

  suspend fun recordConvergenceBlock(winner: DatasetId): ConvergenceBlock = inTransaction {
    this.recordConvergenceBlock(winner)
  }

  private suspend fun <T> inTransaction(block: TransactionWithoutReturn.() -> T): T =
      withContext(dispatcher) {
        val result = mutableListOf<T>()
        database.transaction { result += block() }
        result.single()
      }

  private fun requireState(): Sync_state =
      checkNotNull(queries.selectSyncState().executeAsOneOrNull()) {
        "The dataset has no sync state"
      }

  private fun stagePlan(plan: StagedPlan) {
    plan.manifest.forEach { (fileId, kind) ->
      queries.insertPlanEntry(PLAN_MANIFEST, fileId, kind.wireName)
    }
    plan.supersedes.forEach { queries.insertPlanEntry(PLAN_SUPERSEDES, it, null) }
    plan.cleanup.forEach { queries.insertPlanEntry(PLAN_CLEANUP, it, null) }
  }

  private fun clearStagedRows() {
    queries.clearStagedFile()
    queries.deleteAllStagedKeys()
    queries.deleteAllPlanEntries()
  }

  private fun endCleaningPhase() {
    if (requireState().compaction_phase == CompactionPhase.Cleaning.code) {
      queries.updateCompactionPhase(CompactionPhase.None.code)
    }
  }

  private fun Sync_state.toStagedFile(): StagedFile? = staged_file_id?.let { fileId ->
    StagedFile(
        fileId = fileId,
        kind = kindOf(requireNotNull(staged_kind)),
        digests =
            Digests(
                sha256 = requireNotNull(staged_sha256),
                md5 = requireNotNull(staged_md5),
                size = requireNotNull(staged_size),
            ),
    )
  }

  private fun Sync_state.toState(): SyncState =
      SyncState(
          ownerSubject = owner_subject,
          association =
              AssociationState.entries.firstOrNull { it.code == association }
                  ?: error("Unknown association state"),
          associationCounts =
              association_counts?.let { Json.decodeFromString(AssociationCounts.serializer(), it) },
          verifiedBaseFileId = verified_base_file_id,
          lastKnownBases = Json.decodeFromString(idListSerializer, last_known_bases),
          missingStreak = missing_streak.toInt(),
          staged = toStagedFile(),
          pause = SyncPause.entries.firstOrNull { it.code == pause },
          pauseDetail = pause_detail,
          lastPublishAt = last_publish_at?.let(Instant::parse),
          compactionPhase =
              CompactionPhase.entries.firstOrNull { it.code == compaction_phase }
                  ?: error("Unknown compaction phase"),
          baseSizeAlert = base_size_alert.toInt(),
          failure = failure_reason?.let { SyncFailure(it, failure_streak.toInt()) },
          convergenceBlock = toConvergenceBlock(),
      )

  private fun Sync_state.toConvergenceBlock(): ConvergenceBlock? =
      convergence_blocked_by?.let(DatasetId::parse)?.let {
        ConvergenceBlock(it, convergence_blocked_streak.toInt())
      }

  private fun kindOf(wireName: String): SyncFileKind =
      SyncFileKind.fromWireName(wireName) ?: error("Unknown sync file kind")

  /** The stored text is the reason's code, plus `@<millis>` for a future stamp. */
  private fun parseQuarantine(stored: String): Pair<QuarantineReason, Long?> {
    val code = stored.substringBefore(STAMP_SEPARATOR)
    val reason =
        QuarantineReason.entries.firstOrNull { it.code == code }
            ?: error("Unknown quarantine reason")
    val maxStamp =
        if (reason == QuarantineReason.FutureStamp) {
          stored.substringAfter(STAMP_SEPARATOR, "").toLongOrNull()
        } else {
          null
        }
    return reason to maxStamp
  }

  private companion object {
    const val NO_PAUSE = "none"
    const val STAMP_SEPARATOR = '@'
  }
}
