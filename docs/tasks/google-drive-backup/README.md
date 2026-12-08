# Google + Drive — increment B: backup and restore

Status: planning. Increment A (Google sign-in, Drive `appDataFolder` consent, onboarding, Profile
account card) is on `main` (merge `eb282f98`). This folder is the single active spec for increment B.
Product rules live in
[Business logic — Alcance del MVP](../../business-logic.md#alcance-del-mvp) and
[Change stamps and tombstones](../../business-logic.md#change-stamps-and-tombstones); workflow, the
external-API gate and verification policy live in [docs/README.md](../../README.md). Nothing here is
implemented until a stage says so.

## Context

A linked Google account today only proves Drive access: movimientos stay in one unowned
`tallybook.db` and Profile says they "will be backed up soon". Increment B makes linking meaningful:
the Google-owned data lives in its own dataset, every local change is backed up to the hidden Drive
`appDataFolder` as an immutable, verified snapshot, and a fresh installation can restore it. Guest
data never uploads before an explicit association.

Observable acceptance for B as a whole: on the Xiaomi, link Google, keep this device's data, create /
edit / delete a movimiento, see Profile report a verified backup; reinstall (or use a second Android
device), sign in, preview and restore the same data (IDs, exact amounts, dates, categories, cuentas,
primary currency, balances).

## Scope

In B (staged, see [Stages](#stages)):

- Dataset isolation: guest dataset and one retained Google dataset, each its own SQLite file and its
  own session-scoped object graph; only the active one is exposed.
- Full-fidelity snapshot of every persisted table (rows, stamps, tombstones, child links, primary
  currency), versioned JSON, digest-checked.
- Drive client for `appDataFolder` snapshots: list, pre-generated IDs, multipart create, verify,
  download, delete, retention.
- Backup coordinator: local-first, coalesced, foreground/connectivity/manual retry, head-chain
  divergence detection, verified acknowledgement, two normal backups plus one protected copy.
- Association (guest → Google), discovery and restore with whole-copy choice and protected copy.
- Sign-out local-access setting, account mismatch, guest and Google erasure.

Out of B: the HLC/outbox/merge sync engine ([backlog](../../backlog.md) "Sync engine"), a profile
registry or switcher, the iOS runtime (iOS stays guest-only and must keep compiling), background
scheduling, end-to-end encryption, Moneta data, the rename to "Tallyki" and Google branding
verification (both Play readiness).

## Decisions pending the user

These change product behavior or data-loss trade-offs. The spec is written with the recommended
option; tasks that depend on a decision say so and stay gated until it is taken.
Once taken, the accepted rules are written into
[Business logic — Access, association and backup](../../business-logic.md#access-association-and-backup)
(which still describes the primary-device role) and this table is removed.

| ID | Decision | Recommendation | Consequence if rejected |
| --- | --- | --- | --- |
| D1 | Replace the explicit "primary device + Become primary" role with head-chain divergence detection: any device linked to the account publishes only when its last acknowledged snapshot is still the only head in Drive; otherwise it stops and asks which complete copy to keep. | Accept. Drive v3 has no conditional write, so a primary marker is advisory last-writer-wins anyway; the head chain gives the same protection (nothing uploads over unseen data) with one fewer concept, screen and control file. | Add a `control` file, a takeover journal and a Become primary flow (stage 3), and a live race proof that cannot show atomicity. |
| D2 | When a guest links Google and keeps this device's data, the data **moves** into the Google dataset and the guest dataset is emptied. | Move. Two live copies of the same money on one device diverge silently. | Guest keeps its own copy; sign-out to guest shows the old data. |
| D3 | After Drive erasure from another device (or from Google's "Delete hidden app data"), a device whose acknowledged snapshot disappeared **asks** before uploading its copy again; there is no cross-device erasure record. Known limits, true of either design: a device already between listing and upload when the erasure runs can land one snapshot afterwards (the eraser re-lists after a short delay and deletes it), and another device's local copy stays on that device until its owner erases it there. | Accept. No automatic resurrection in the normal case, no extra control file. | Add a minimal erasure-generation file and quarantine flow (stage 4); the in-flight window still exists. |
| D4 | Slicing: first slice = stages 1–2 (dataset boundary + backup from this device, including first association when Drive has no Tallybook backup). Restore/copy choice is stage 3, sign-out access setting and erasure stage 4, Play readiness a separate increment. | Accept. | Re-plan the slice. |

## Architecture

### Dataset identity and storage

- `core.model.dataset`: `DatasetId` (validated `[a-z0-9-]{1,64}`) and a sealed `Dataset`:
  `Guest` (fixed ID `guest`) or `Google(id, subject)`. Invalid pairs (a guest ID with a Google owner)
  cannot be built. The owner is a stable Google subject, never an email.
- Guest dataset: file `tallybook.db` in its current location, so existing installs need no file
  migration and existing data stays guest-owned. It keeps today's OS backup; after D2's move it is
  empty, so a reinstall restored from an OS backup taken before the move can bring old guest data back
  as guest data (accepted: it never becomes Google-owned without a new association).
- Google dataset: random ID generated at association (or adopted from a restored snapshot), file
  `tallybook-<id>.db` opened through `SupportSQLiteOpenHelper.Configuration.noBackupDirectory(true)`
  on Android, so OS backup and device transfer never resurrect a Google dataset whose Drive state they
  cannot know. iOS opens only the guest dataset until its own increment.
- Device DataStore (`PreferencesFile.DEVICE`) holds the single retained-Google-dataset record next to
  the account link, plus the `guestPendingErase` flag written in the same edit. A failed read is a
  failure, never "no record". One slot now; a profile registry replaces the slot later without
  touching dataset internals.

### Dataset-scoped state lives in the dataset's database

- `moneda_principal` moves from the APP DataStore into a stamped single-row SQL table
  (`dataset_preference`). A snapshot and a restore then touch one store inside one SQLite
  transaction, with no cross-store handoff journal. Theme, language and error-report consent stay
  device preferences. The legacy DataStore value seeds only the guest dataset, once, and is then
  removed; other datasets take the region default (new) or the snapshot value (restore).
- The local data revision is the dataset's maximum `ChangeStamp` (`selectMaxChangeStamp`, extended to
  `dataset_preference`). The canonical stamp rules guarantee that every real mutation issues a new
  stamp and no-ops none, so no new counter, trigger or repository change is needed. Dirty = local
  revision ≠ acknowledged revision. Writes that stamp `SEED` (seeding) and seeded-name localization
  (presentation) do not raise it, by design: every installation recreates them at bootstrap.
- Backup bookkeeping (`backup_state`) is a dataset-scoped, unstamped SQL table, excluded from
  snapshots and from `selectMaxChangeStamp`.
- Schema today is version 13; `dataset_preference` is migration `13.sqm` (→14), `backup_state`
  `14.sqm` (→15), each with its generated `databases/N.db` for `verifyMigrations`.

### Dataset session

- `DatasetSession` owns everything bound to one open dataset: driver/`TallybookDatabase`,
  repositories, bootstrapper, snapshot store and (Google only) the backup coordinator, plus a
  `CoroutineScope` for its jobs. It is a Koin scope created by the controller with the `Dataset`
  declared in it; dataset-bound definitions and the shell's ViewModels are declared in that scope.
  App-level singletons stay global: dispatchers, clock, `ChangeClock` (installation node), DataStores
  and device preferences, account link, Google client, Drive remote, reporting.
- Screens resolve ViewModels with the stable `koinViewModel(scope = LocalDatasetScope.current)`;
  `LocalDatasetScope` is our own `CompositionLocal` (the Koin `KoinScope` composables are
  experimental in 4.2.2).
- `ActiveDatasetController` (app-level) is the only owner that opens and closes sessions:
  `None` → `Open(session)` → `Closing(session)` → … Closing is two-phase: the shell leaves composition
  first (its `DisposableEffect` acknowledges), then jobs are cancelled and joined, then the scope and
  driver close, then the next session opens and bootstraps. No composable can touch a closed scope.
- The shell composes under `key(sessionKey)` (dataset ID + epoch) inside a
  `rememberViewModelStoreOwner` (as `ManageMovimientoOwner` already does), so every ViewModel,
  draft and Undo of the session is cleared with it. The primary navigation's per-entry stores already
  nest under the current owner.
- Restore into the open dataset is in place: `replaceWith` in one transaction, then an epoch bump
  (new shell, drafts and Undo gone) and `ChangeClock.prepare`; the driver stays open. Only association
  and sign-out switch datasets.
- `AppDisplayViewModel` keeps only display settings; seeded-category localization runs as a session
  effect keyed by locale and session.

### Snapshot

- Envelope v1 (UTF-8 JSON, gzip when the common okio supports it on both targets): `format`,
  `formatVersion`, `schemaVersion`, `datasetId`, `ownerSubject`, `sourceNode` (installation node,
  already public inside stamps), `parentFileId`, `revision` (max stamp), `capturedAt` (display only),
  `counts` per table, `preferences` and `tables` with every row of every snapshot table — `movimiento`,
  `movimiento_etiqueta`, `categoria`, `etiqueta`, `cuenta`, `transferencia`, `recurrencia`,
  `recurrencia_etiqueta`, `presupuesto`, `correccion_frase`, `dataset_preference` — stamps and
  tombstones included. A raw dump is simpler than re-synthesizing stamps, restore needs them for the
  revision and `ChangeClock.prepare`, and the future sync engine can merge per entity by stamp.
- Coverage is enforced by tests, not discipline: tables in `sqlite_master` minus an allowlist equal
  the snapshot tables; each table's `PRAGMA table_info` columns equal its row DTO's serial names; every
  table with `updated_at` appears in `selectMaxChangeStamp`.
- A newer `schemaVersion` or `formatVersion` is rejected ("update the app"); an older one decodes with
  each added column's migration default, tested per migration.
- Capture: one SQLite read transaction (WAL, so writers are not blocked). Restore: validate the whole
  payload as the database would accept it (types, NOT NULL, CHECK, unique keys, counts, owner, digest;
  not creation-form rules, not referential integrity the schema does not enforce), then replace every
  table in one write transaction. Encode decodes its own output before anything is uploaded.
- Integrity: SHA-256 in the file's `appProperties`, checked on download. An upload is verified by the
  first available of: response `md5Checksum` + `size`, response `sha256Checksum` + `size`, or a
  metadata `size` re-read plus download and SHA-256 (the device probe in
  [stage-1/task13](stage-1/task13/task.md) selects the branch). Neither is encryption or tamper proof.
- Size cap 5 MiB on the stored bytes (multipart limit); oversize stays local with status
  `TooLarge`. Resumable upload is a backlog item, measured first.

### Drive layout and head chain

- Each snapshot is one immutable file in `appDataFolder`, created with a pre-generated ID and
  `appProperties`: `tallybookKind=snapshot|protected|retired`, `format`, `datasetId`, `parent`
  (file ID or `none`), `revision`, `sha256`. Only `tallybookKind` ever changes afterwards (metadata
  PATCH). Listing filters on `tallybookKind` and never touches other files, including Moneta's.
- Every cycle lists all Tallybook files of the account (normally a handful). Heads = `snapshot` files
  that no other `snapshot` names as `parent`. A device may publish only when the heads are exactly its
  acknowledged snapshot and no other dataset exists in the account (or there is no Tallybook file at
  all and its baseline is the confirmed `Empty`). Each upload names that snapshot as `parent`.
- A device whose local data is clean (revision == acknowledged) and that sees exactly one head of its
  own dataset, other than its acknowledged one, reports Newer copy in Drive, even if its acknowledged
  file was pruned by another device's retention: it has nothing to lose, so it is never asked to
  choose. Choice required is only for a dirty device, several heads or another dataset's files
  (exact table in [stage-2/task8](stage-2/task8/task.md)). A
  whole-copy choice (stage 3) leaves one head by re-kinding the others `protected`/`retired`.
- A listing that lacks the acknowledged file is confirmed with a get-by-ID before concluding anything:
  found means listing lag (retry later), 404 means it is really gone.
- Two devices racing between list and upload both create children of the same parent: two heads.
  Both files survive (immutable), the next check sees the fork and pauses for an explicit whole-copy
  choice (D1). Nothing is overwritten; there is no claim of mutual exclusion.
- Retention after a verified upload: keep the new head and its parent as the two normal backups,
  delete older ancestors on this chain only. Other heads are never pruned automatically. At most one
  `protected` copy survives until a newer one is verified. Leftover ancestors (a failed delete) are
  simply found and deleted by the next cycle's listing.

### Backup coordinator

- One coordinator per Google dataset session; guest sessions have none. It debounces the dataset's
  table-change notifications (about five seconds after the last one) before reading the revision, so
  a burst of edits costs one query and zero Drive requests. It also runs on shell resume
  (`LifecycleResumeEffect`), connectivity regained and Back up now. When the shell stops (ON_STOP) a
  dirty dataset or a pending debounce is flushed at once (best effort; if the process dies, the next
  foreground cycle uploads). Connectivity callbacks are hints;
  only a Google response proves availability.
- Cycle (serialized by a mutex, cancellable with the session; exact steps in
  [stage-2/task9](stage-2/task9/task.md), triggers and status in
  [stage-2/task10](stage-2/task10/task.md)): token for the dataset owner (silent, `sub` checked against
  the owner, not the live link) → reconcile staged → list → head analysis → capture → persist staged
  `(fileId, revision, digests)` → re-check link and session epoch → upload → verify (checksum chain) → acknowledge
  `(fileId, revision)` in one SQL write → prune. Revision R+1 committed during the upload stays dirty;
  only R is acknowledged. Every pause is re-evaluated by Back up now.
- Unknown outcome (timeout, crash after upload): the persisted staged ID is reconciled on the next
  cycle with a metadata read; a matching checksum acknowledges, 404 discards it, a mismatch is deleted (staged
  is cleared only after the delete is confirmed).
- Normal cycle budget: list, generateIds, create (returns md5/size), at most one delete = 3–4 Drive
  requests, plus one UserInfo subject check per issued token; +2 (metadata, download) only if the
  device probe shows Drive returns no checksum for `appDataFolder` files.
- Errors: 401 invalidates the token and retries once; 429/5xx/`rateLimitExceeded` back off with
  jitter (bounded attempts, then Failed with Retry); `storageQuotaExceeded`, permission and
  configuration errors are not retried automatically. Failure never reverts or relabels a local save.

### Platform boundaries

- `GoogleAccessClient` gains a silent `driveToken(account)` (no Activity, fails with
  `ConsentRequired` when consent UI would be needed) and `invalidate(grant)`, reusing
  `DriveAccessGrant` (already safe in `toString`). Android implements it with `AuthorizationClient`
  on the application context; iOS stays `Unsupported`.
- `NetworkMonitor` (commonMain interface, Android `ConnectivityManager` callback, iOS always
  available) feeds the coordinator and is unregistered when its collector stops.
- Ktor stays the only HTTP stack through one `GoogleApiTransport`: bearer only to
  `https://www.googleapis.com`, no redirects, per-call body caps and size-scaled timeouts. Tokens never
  reach DataStore, SQL, snapshots, logs or reports; `DataOperation` keys name only the operation.

### Extension points (not built now)

- Sync engine: snapshots already carry every stamp and tombstone, and `sourceNode`/`parent` give
  lineage; the engine can replace the coordinator's publish step without a data migration.
- Multiple profiles: `DatasetId` + scoped session + per-file storage; a registry replaces the single
  retained-dataset slot.
- iOS: all contracts are in commonMain; iOS adds a `GoogleAccessClient`, a Darwin Ktor engine and a
  `NetworkMonitor`.

## Boundary matrix

| Input or failure | Required outcome | Owner / verification |
| --- | --- | --- |
| Mutation in a Google dataset while offline, token expired or consent revoked | Local commit stands; status Pending / Permission required; zero Drive requests per mutation | Coordinator / fake client request count |
| Revision R+1 committed during upload of R | Acknowledge R only; R+1 stays dirty and uploads next | Coordinator / suspended fake upload + real SQL write |
| Timeout or process death after Drive accepted the upload | Next cycle reconciles the staged ID: ack on md5 match, re-upload on 404; no duplicate data | Coordinator + Drive client / MockEngine + reopened DB |
| Another device published (two heads, or head ≠ acknowledged) | Pause with Choice required (or Newer copy in Drive when local is clean); no upload, no prune | Coordinator / table-driven head fixtures |
| Idle device whose acknowledged file was pruned by another device's retention | Clean + one newer head of this dataset → Newer copy in Drive, never Choice required; dirty → Choice required after a get-by-ID 404 | Head analysis / pruned-ancestor fixtures |
| App sent to background with unsent edits | ON_STOP flushes at once; a killed process uploads on the next foreground | Coordinator / virtual-time trigger test + device run |
| Drive returns no checksum, no 409 on retry, no `appProperties` query, or `clearToken` gives no fresh token | Fallback recorded in the device probe applies (download verification, metadata before retry, client-side filter, Reconnect) | Probe on the Xiaomi before stage 2 / stage-2 tests per branch |
| Two devices associate with an empty Drive at different times | The second sees the first's files (whole-account listing) and pauses instead of creating a second dataset | Coordinator / baseline-empty fixture |
| Sign-out or sign-in as another account mid-cycle | Token `sub` checked against the dataset owner; link and epoch re-checked before create; nothing reaches another account | Coordinator / suspended fake |
| Device record unreadable, or a dataset file no record names | Never treated as absent; only a file marked `association = building` is ever deleted automatically | Session + association / failure-injection tests |
| Acknowledged snapshot missing from Drive (erased or hidden data deleted) | Pause and ask before uploading (D3); never treat as Empty | Coordinator / 404 + empty listing fixtures |
| No Tallybook backups and baseline confirmed Empty (first association) | Upload the first snapshot with `parent=none` | Coordinator |
| Listing fails / paginates | Failure is not Empty; all pages are read | Drive client / MockEngine multi-page and 5xx |
| 401, 403 by reason, 429, 5xx | Classified: refresh once / no retry / bounded backoff | Drive client / MockEngine reason table |
| Snapshot over 5 MiB, malformed, wrong owner, future format, bad digest | Rejected before any write; local data intact | Codec / fixtures + transaction rollback |
| Long extremes, CLP vs two-decimal currencies, tombstones, child links, legacy missing categoría | Round trip reproduces every row exactly | Codec / domain-derived fixtures |
| Session switch while a job or ViewModel is mid-operation | Shell leaves composition first; old jobs cancelled and joined before the driver closes; old ViewModels and saved filter state cleared; late results cannot write the new dataset | Session / suspended job + store clear test |
| Listing lags behind a just-acknowledged create | Get-by-ID confirms the file; treated as lag, no false pause | Coordinator / listing-without-file fixture |
| Fresh install links during onboarding (guest has only seeds) | No "keep this device's data" prompt; the Google dataset is created directly | Association / revision == SEED fixture |
| App upgrade with existing data and a link from increment A | Data stays guest; linking asks before moving it (D2) | Session / migration test |
| Moneda change | Stamped SQL write; marks the dataset dirty; captured in snapshots | Data / repository + revision test |
| OS backup / device transfer | Google datasets and the device file are never restored by the OS | Platform / exclusion check on device |

## Stages

| Stage | Objective | Exit | Review |
| --- | --- | --- | --- |
| [1 — Dataset boundary](stage-1/tasks.md) (13 tasks) | Moneda in SQL, dataset identity and per-dataset files, `DatasetSession` + `ActiveDatasetController`, session-scoped DI and shell, Drive contract probe on the device. Behavior unchanged for the user (guest dataset only). | Host tests prove isolation and clean switching; app behaves as today on the Xiaomi. | Sonnet boundary review, then the parent session's stage-diff review |
| [2 — Backup from this device](stage-2/tasks.md) (14 tasks) | Snapshot model/codec/store, Google transport and Drive client, silent token, network signal, backup state and head analysis, backup cycle, coordinator, startup selection, association and its recovery, Profile status and wording. | Verified backups on the Xiaomi; round trip into a fresh DB; request counts asserted. | Sonnet boundary review, then the parent session's stage-diff review |
| [3 — Discovery and restore](stage-3/tasks.md) | Fresh-install discovery, preview, whole-copy choice (association and divergence), protected copy, restore. | Restore on a fresh installation or second Android device. | Parent stage-diff review |
| [4 — Access and erasure](stage-4/tasks.md) | Sign-out local-access setting, account replacement, guest and Google erasure. | Both setting modes and erasure verified on device. | Final independent Sonnet review, then the parent session's pre-merge review |

First slice to agree with the user: stages 1–2 (D4). Stages 3–4 get per-task files (same granularity)
before their execution starts.

## Execution rules

- Every subagent, implementer or reviewer, runs on Sonnet with high effort (`model: "sonnet"`,
  `effort: "high"`), as the user asked. One task per subagent; each task is one boundary or component
  with its own tests and checks.
- Checkpoints: the parent session reviews this spec before any implementation, the branch diff at the
  end of each stage, and the final diff before merge. Nothing is dispatched past a checkpoint without
  its review.
- Reviewers get the spec and the code, not the orchestrator's conclusions, and challenge both. Every
  finding is resolved by a fix or a rejection with a reason in the task file it affects.

## Verification

- Every task: `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest` (targeted first),
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
- Integration contract: real file-backed SQLDelight → production codec → production Ktor client with
  `MockEngine` → acknowledgement, and back through restore into a fresh database. MockEngine proves our
  side of the contract only; Drive behavior is proved on the device.
- Device (Xiaomi, confirmed before each install): stage 1 smoke of today's flows; stage 2 backup,
  offline edit then reconnect, kill during upload, revoked consent; stage 3 restore on a fresh
  install; stage 4 both setting modes and erasure. Google consent is done by the user by hand.
  Testing OAuth grants expire after 7 days; a Permission required status after that is expected.
- External-API gate (docs/README.md): resolved versions and primary contracts recorded in the task
  that first uses them (Drive v3, `AuthorizationClient`, Koin scopes, lifecycle ViewModel stores,
  androidx.sqlite `noBackupDirectory`, okio digests/gzip), from the resolved artifacts, not memory.

## Google Cloud, platform configuration and Play readiness

Pending outside the first slice:

- Development project: Drive API v3 enabled, Testing audience with the Xiaomi account, Android debug
  client (package `com.kurobello.tallybook`, SHA-1 of `~/.android/debug.keystore`) and the web client
  ID in `gradle.properties` (`tallybook.google.webClientId`). Scopes: `openid` +
  `https://www.googleapis.com/auth/drive.appdata` only.
- Production readiness (separate increment): branding/verification (unverified-app warning and 7-day
  Testing grants until then), public home/privacy/terms and a working account-deletion pathway on the
  existing domain, Play App Signing certificate registered as an OAuth client, Data safety answers
  matching shipped behavior, closed-testing eligibility. A support email alone does not prove the
  developer can delete hidden Drive files; the deletion pathway must be operable.
- `appDataFolder` is hidden from Drive browsing; users can delete it from Drive's app management.
  It is not end-to-end encrypted.
- Moneta (`/Users/sukiyamero/Desktop/programacion/web/moneta`) is a read-only reference. Its
  `src/lib/profiles` isolation and auth-generation checks inform this design; its email identity
  fallback, additive guest adoption and op-log sync are not ported. Discovery filters on
  `tallybookKind`, so Moneta files in a reused project are never read or pruned.
