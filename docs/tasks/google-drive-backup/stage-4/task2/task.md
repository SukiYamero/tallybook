# Stage 4 / Task 2 — Per-subject retained store and migration

> **Superseded (user decision 2026-12-09):** the retained store no longer has a last-active pointer. `setLastActive`,
> the `last` invariant and its writes were removed; a stored `last` still parses and is ignored. Startup recovery
> finishes a former file only for the linked account. The text below is the original plan.

Blocks: task3, task6, task7, task8. Blocked by: task1 (it edits the same call sites in wave A).

## Goal

The device keeps one retained dataset **per Google account** instead of a single slot, so signing in as B
never touches A's local data. This task changes the store, migrates installs that hold the stage-2/3 single
record, and re-points every existing caller at the subject it already has; the app behaves exactly as before
for one account.

## Context

- Product model (decided by the user): several Google accounts can each keep their own dataset on the phone.
  Signing in as B never deletes A's local data, protected copies or unsent changes; A's dataset stays hidden
  and resumes (publishing its unsent changes) when A signs in again. For B: open B's local dataset if one
  exists, otherwise join B's Drive dataset (stage-3 join), otherwise create B as a new dataset (the D2 guest
  offer still applies). Replacement does not exist.
- Today: `RetainedDatasetRepository`/`RetainedDatasetRepositoryImpl` hold a single record in the device
  DataStore under `retained_dataset_id`, `retained_dataset_subject`, `retained_dataset_guest_pending_erase`
  and (stage 3) `retained_dataset_converged_from`; stage 3's `convergeTo`/`clearConvergedFrom`; the stage-4
  erase marker (task8) and sign-out-pending flag (task8) are not shipped yet but a dev install may hold them
  (see migration). Callers (stage 2 and 3): `DatasetAssociation` (`retain`, `markGuestPendingErase`,
  `openRetained`), stage-3 join and convergence, `DatasetRecovery`, `GuestEraser`/`GuestEraseTrigger`,
  `DatasetTransitions` (`select`, `forgetRetainedWithoutFile`), `StartupSources`, `AssociationInspector`,
  `GoogleDataErasure`, `AccountLinkRepositoryImpl.retainedConflict` (removed in task6), the D3 gateway, tests
  and `FakeRetainedDatasetRepository`.
- Where `PreferencesDataStoreFactory.create(PreferencesFile.DEVICE)` builds the device file
  (`di/PreferencesModule.kt`).
- External-API gate: the migration uses androidx DataStore's `DataMigration<Preferences>` (runs before the first
  read or write, `shouldMigrate`/`migrate`/`cleanUp`); resolve the DataStore version from the dependency graph
  and read its migration contract for KMP `PreferenceDataStoreFactory` (does the factory take `migrations`;
  atomicity of `migrate` with the first edit). Record the version and source in As built. If the resolved
  version cannot run a migration atomically for the device file, fall back to the read-time conversion plus
  write-time persist described below, which needs no library feature.

## Behavior

- Model (`core/data/dataset`):
  ```kotlin
  enum class GuestClaim { None, Moved, Diverged }  // Moved = the guest was moved into THIS account's dataset and waits
                                                   // for its first verified base; Diverged = it then gained data of
                                                   // its own and still holds the moved rows (task7)
  data class RetainedRecord(
    val dataset: Dataset.Google,            // subject + dataset ID
    val guestClaim: GuestClaim,             // replaces the stage-2 boolean `guestPendingErase` (true = Moved)
    val convergedFrom: DatasetId?,          // stage 3
    val googleErasePending: Boolean,        // task8 adds the writes; the field is stored from now on
  )
  data class RetainedState(val records: List<RetainedRecord>, val lastActive: String?)  // lastActive = subject
  interface RetainedDatasetRepository {
    val state: Flow<DataOutcome<RetainedState>>
    fun record(subject): Flow<DataOutcome<RetainedRecord?>>   // derived from state
    suspend fun retain(dataset: Dataset.Google, guestPendingErase: Boolean): DataOutcome<Unit>
    suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit>   // claim = Moved
    suspend fun markGuestDiverged(subject: String): DataOutcome<Unit>       // claim = Diverged (task7)
    suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit>  // claim = None
    suspend fun convergeTo(from: Dataset.Google, to: Dataset.Google): DataOutcome<Unit>
    suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit>
    suspend fun setLastActive(subject: String?): DataOutcome<Unit>
    suspend fun clear(subject: String): DataOutcome<Unit>      // removes that subject's record only
  }
  ```
  (names and the stage-3 methods keep their meaning; each gains the subject it needs; task8 adds the marker and
  sign-out flag operations and the `clear` authority.) `Dataset.Google` already carries the subject, so
  `retain`, `convergeTo` take it from the dataset.
- **DataStore shape.** One string key `retained_datasets` in the device file holds a versioned JSON document
  (kotlinx.serialization, already a dependency): `{"v":2,"records":[{"s":"<subject>","d":"<datasetId>",
  "g":"moved|diverged|absent","c":"<datasetId>?","e":bool}],"last":"<subject>?"}`. One key, because Preferences keys are string names and
  subjects are arbitrary provider strings (a per-subject key family would need escaping and a scan); a single
  value makes every change one atomic `DataStore.edit` (read-modify-write inside the edit). A handful of
  accounts keeps it tiny.
- **Invariants checked on every read and write** (a violation is an invalid store, see below): subjects are
  unique; dataset IDs are unique across records, including `convergedFrom` values and the other records'
  datasets; `d` and `c` are valid non-guest `DatasetId`s and `c != d`; at most one record has a
  guest claim other than `None` (the guest is claimed by one account at a time; task7 explains why);
  `last`, when present, names a record.
- **Read-failure behavior.** A DataStore read failure, a document that is not valid JSON, an unknown version or
  an invariant violation is a `DataOutcome.Failure`, never "no records" (as today: an unreadable record is never
  an empty slot). Per-field leniency is deliberately absent: a store that cannot be trusted whole is not trusted
  in part. Selection (task6) maps it to `GuestWithError`; nothing is opened as Google, nothing is erased.
- Atomic edits (each is exactly one `edit` call, no second write): `retain` (adds the record; the same subject
  with the same dataset ID is a no-op for the record's flags (never re-arms or clears a claim, marker or
  `convergedFrom`) **but still sets `last` to that subject**, writing only when `last` differs; the same subject
  with another ID or a dataset ID already used by another record fails with `RetainedDatasetConflict`;
  `guestPendingErase = true` fails with `RetainedDatasetConflict` when **another subject's** record already holds a
  claim (there is no override and no transfer: while A holds the claim only A can finish passing the guest data on,
  by its backup verifying or by erasing); a newly retained dataset becomes `last`); `markGuestPendingErase` and
  `markGuestDiverged` follow the same claimed-elsewhere refusal; `convergeTo` (as stage 3 specifies, per subject:
  replaces that record's dataset, keeps its flags, sets `convergedFrom`, idempotent retry; the new ID must not
  collide with another record); `clear(subject)` removes the record and, when `last == subject`, `last`.
- **Migration** of the single-record keys (`retained_dataset_id`, `_subject`, `_guest_pending_erase`,
  `_converged_from`). No build ever wrote an erase-marker or sign-out-pending key, so none is migrated; the
  sign-out-pending flag is task8's own key `retained_sign_out_pending` (a string holding the erased subject), kept
  outside the document:
  - runs as a `DataMigration` on the device file (before any read or write); `shouldMigrate` is true iff **any**
    old key is present; `migrate` does one atomic write: when the `retained_datasets` key is absent it builds the
    document from the valid old keys (one record, `last` = its subject, `guestPendingErase` true → claim `Moved`);
    when the new key is already present it leaves the document alone; in both cases it **removes every old key in
    that same write** (so the migration, not any later reader or writer, owns old-key cleanup, and "both old and
    new present" ends with the new document and no old key). `cleanUp` does nothing. Idempotent: a second run
    finds no old key. Crash-safe: DataStore applies a migration as one atomic write, so a kill leaves either the
    old keys or the finished state, never both half;
  - old keys that are not a valid record (an ID without a subject, a guest ID, a wrongly typed flag) are **not
    migrated and not deleted**: while an invalid old key exists and the new key is absent, the store reads as a
    failure exactly as the old repository did **and every write fails** with the same typed error, so a later
    `retain` can never silently drop an unrepaired record. The stage-3 `convergedFrom` key is migrated with its
    record; an invalid one is the same invalid-old-key case;
  - a document whose record carries the erase marker (`e = true`) is read back and resumed like any other (the
    marker is part of the shape from the start; no old-key mid-erase upgrade exists); an install upgraded
    **mid-convergence** (`convergedFrom` set) keeps it and recovery still finishes it.
  If the library fallback is needed (gate above): every read converts in memory from the old keys when the new
  key is absent, and every write persists the document and removes the old keys in the same edit; a one-shot
  `migrateNow()` at startup recovery performs the first write.
- **Callers re-pointed, behavior unchanged for one account** (mechanical; list every call site in As built):
  `DatasetAssociation.move/createFromSeeds/join` → `retain(dataset, flag)` with the new dataset (the subject is
  the owner); `mergeGuestInto` → `markGuestPendingErase(subject)`; `openRetained(subject)`; stage-3 join and
  convergence (`convergeTo`, `clearConvergedFrom(subject)`); `DatasetRecovery` names **every** recorded dataset of any subject (as `dataset` or `convergedFrom`) when deciding
  what is an orphan, and `GuestEraser`/`GuestEraseTrigger` act on the **record that holds the guest claim** (at
  most one); both rules must be in place before task6 makes a second record reachable (task7 adds the Diverged
  claim on top); `DatasetTransitions.select()` and
  `StartupSources` read the record of the linked subject (task6 rewrites the selection); `GoogleDataErasure`
  and the D3 gateway act on the open session's subject; `FakeRetainedDatasetRepository` and every test.
  Where a caller needs "the" record today and the answer is ambiguous, this task keeps the single-account
  meaning: the record of the linked subject, or of the only record.
- **Convergence's single exception to "ready is never deleted"** (stage-3 `DatasetConvergence.discardEarlierAttempt`,
  which deletes a stale unrecorded `ready` winner file W inside a validated Converge run): with several records
  it must also require that **no record of any subject names W** (as `dataset` or `convergedFrom`) before
  deleting it — today the single record makes that implicit. If any record names W, fail with
  `EarlierAttemptKept` and touch nothing. Test: two subjects, B's record names W, A's convergence finds a stale
  `ready` W → kept, A's run fails `EarlierAttemptKept`, B's dataset intact (fails before the change).
- `lastActive` is written by `retain` (a newly retained dataset becomes active) and read by nothing yet (task6).

## Tests (androidHostTest, real DataStore on a temp file, like `RetainedDatasetRepositoryTest`)

- Store: round trip of two records; unique-subject, unique-ID, `c != d`, one-flagged and `last`-names-a-record
  invariants each rejected on write and read; garbage JSON, unknown version and a duplicate subject → failure,
  never empty; unrelated device keys do not re-emit; every operation is a single edit (counting wrapper) and a
  simulated failure leaves the previous document.
- `retain` idempotence (flags untouched), conflicts (other ID, used ID), **`retain(..., guestPendingErase = true)` and
  `markGuestPendingErase`/`markGuestDiverged` for another subject are refused while a claim is held (the claim and both
  records unchanged), and allowed again once the claim is cleared**, `convergeTo` per subject (replace, retry no-op, collision refused, other subject untouched),
  `clear(A)` leaves B and clears `last` only when it named A.
- **Migration**: a stage-2 record (3 keys) → one record with the same fields and `last` = its subject, old keys
  gone; a stage-3 record with `convergedFrom`; a document with `e = true` round-trips and resumes (there is no
  old-key mid-erase install); **mid-convergence** → `convergedFrom` preserved and a `DatasetRecovery` run deletes the
  former file; flag true and false preserved; running the migration twice, and a kill between "build" and
  "write" (the write is atomic, so the old keys survive intact), is idempotent; invalid old keys are neither
  migrated nor removed, read as a failure, and **every write fails** while the new key is absent (a `retain`
  cannot drop the unrepaired record); both old and new keys present → the migration keeps the new document and
  removes the old keys in its own write; the claim round-trips (`Moved`, `Diverged`, none); a no-op `retain` sets
  `last` only when it differs.
- Recovery with two records: another account's database and its `convergedFrom` leftover are never discarded or
  reported as orphans; `GuestEraser` with two records evaluates only the claimed one.
- Callers: the existing stage-2/3 association, join, convergence, recovery, guest-erase and D3 tests pass
  unchanged in meaning with the new API (single account).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
