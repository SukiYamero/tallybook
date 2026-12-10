# Google + Drive — increment B: backup and multi-device sync

Status: planning. Increment A (Google sign-in, Drive `appDataFolder` consent, onboarding, Profile
account card) is on `main` (merge `eb282f98`). This folder is the single active spec for increment B.
Product rules live in
[Business logic — Access, association and backup](../../business-logic.md#access-association-and-backup)
and [Change stamps and tombstones](../../business-logic.md#change-stamps-and-tombstones); workflow, the
external-API gate and verification policy live in [docs/README.md](../../README.md). Nothing here is
implemented until a stage says so.

## Context

A linked Google account today only proves Drive access: movimientos stay in one unowned
`tallybook.db` and Profile says they "will be backed up soon". Increment B makes linking meaningful:
the Google-owned data lives in its own dataset, every local change is published to the hidden Drive
`appDataFolder` as a small immutable change file on top of a compressed base, and every device linked
to the account merges the others' changes row by row. There is no primary device and no whole-copy
choice in normal use. Guest data never uploads before an explicit association.

Observable acceptance for B as a whole: on the Xiaomi, link Google, move this device's data into the
account, create / edit / delete a movimiento, see Profile report a verified backup; link a second
Android device, which joins the same dataset; edits on either device appear on the other (IDs, exact
amounts, dates, categories, cuentas, primary currency, balances), including concurrent edits and
deletions resolved by the merge rules below.

## Scope

In B (staged, see [Stages](#stages)):

- Dataset isolation: guest dataset and one retained Google dataset, each its own SQLite file and its
  own session-scoped object graph; only the active one is exposed.
- Row model of every persisted table (rows, stamps, tombstones, child links, primary currency), a
  canonical content hash, and a pure row-level merge (last writer wins per aggregate by
  `ChangeStamp`).
- An outbox fed by SQL triggers; publication of change files; a compressed base; compaction that
  deletes only what a verified base provably contains.
- Drive client for `appDataFolder`: list, pre-generated IDs, multipart create, verify, download,
  delete.
- Sync coordinator: local-first, coalesced and throttled, foreground/connectivity/ON_STOP/manual
  triggers, verified acknowledgement, merge of other devices' files in one transaction.
- Association (guest → Google, moving the data), joining an existing dataset from another device,
  the "backups disappeared" choice (D3), whole-copy choice only for exceptional states.
- Several Google accounts per device, sign-out to the welcome screen, guest and Google erasure; a Drive erase
  marker so the account's other devices erase their own data too.

Out of B: a profile registry or switcher, the iOS runtime (iOS stays guest-only and must keep
compiling), background scheduling (WorkManager), end-to-end encryption, Moneta data, per-year
archives, tombstone compaction, resumable upload, the rename to "Tallyki" and Google branding
verification (both Play readiness). Backlog entries record each with its trigger.

## Decisions (taken)

The user decided D1–D4, P1 and P2 on 2026-12-08; the product rules are in
[Business logic — Access, association and backup](../../business-logic.md#access-association-and-backup).

- **D1** Row-level merge, no primary device, base + change files from the start, compaction with
  manifest-only cleanup and a canonical-hash check (this README).
- **D2** Linking moves this device's data into the Google dataset after confirmation; the guest
  dataset is emptied.
- **D3** When this device's backups disappeared from Drive and no erase marker names its dataset, ask:
  back up again, not now, or erase from this phone (second confirmation; never refused). An erasure leaves
  an erase marker ([Drive layout](#drive-layout)), so D3 is only for backups that vanish without one.
- **D4** First slice = stages 1–2; stages re-cut for the merge model below.
- **P1** In a Google dataset a cuenta's currency and type are locked once it exists ([Merge](#merge)).
- **P2** Two datasets created by an association race converge into the lower `DatasetId`
  ([Sync cycle](#sync-cycle)).

## Architecture

### Dataset identity and storage

- `core.model.dataset`: `DatasetId` (validated `[a-z0-9-]{1,64}`) and a sealed `Dataset`:
  `Guest` (fixed ID `guest`) or `Google(id, subject)`. Invalid pairs (a guest ID with a Google owner)
  cannot be built. The owner is a stable Google subject, never an email.
- Guest dataset: file `tallybook.db` in its current location, so existing installs need no file
  migration and existing data stays guest-owned. It keeps today's OS backup; after D2's move it is
  empty, so a reinstall restored from an OS backup taken before the move can bring old guest data back
  as guest data (accepted: it never becomes Google-owned without a new association).
- Google dataset: random ID generated at association (or adopted when joining an existing dataset), file
  `tallybook-<id>.db` opened through `SupportSQLiteOpenHelper.Configuration.noBackupDirectory(true)`
  on Android, so OS backup and device transfer never resurrect a Google dataset whose Drive state they
  cannot know. iOS opens only the guest dataset until its own increment.
- Device DataStore (`PreferencesFile.DEVICE`) holds one retained record per Google account (the
  dataset, `convergedFrom`, the guest claim `None | Moved`, the erase plan and the reaction's intent) in a
  single versioned document, so one edit changes any of them atomically, next to the account link, the
  sign-out and credential-clear flags and the persisted notices. A failed read, or a document that breaks
  its invariants, is a failure, never "no record". There is no account switcher: the link selects the
  record; a profile registry would sit above it. Protected copies carry the owner tag in their name
  (`<ownerTag>-<datasetId>-<timestamp>.tallybook.gz`, 16 hex of SHA-256 of the subject), and CSV exports
  live under a per-owner folder, so an erasure deletes only its own account's files.

### Dataset-scoped state lives in the dataset's database

- `moneda_principal` moves from the APP DataStore into a stamped single-row SQL table
  (`dataset_preference`), so one SQLite transaction covers every synced row. Theme, language and
  error-report consent stay device preferences. The legacy DataStore value seeds only the guest
  dataset, once, and is then removed; other datasets take the region default (new) or the merged value.
- Sync bookkeeping (`sync_state`, `sync_outbox`, `sync_staged`, `sync_staged_plan`,
  `sync_applied_file`, `sync_base_manifest`, `sync_cleanup`, `sync_quarantine`) lives in
  dataset-scoped, unstamped SQL tables, never synced and allowlisted by the coverage tests.
  `SyncStateStore` is the only code that writes them.
- Schema today is version 14. The released app is at 13, and one migration, `13.sqm` (→14), adds
  `dataset_preference`, the sync tables and the outbox triggers; `databases/13.db` is its starting
  snapshot for `verifyMigrations` and `databases/14.db` the current one. Builds that stopped at the
  intermediate versions 14 to 16 of development are not upgradable.

### Dataset session

- `DatasetSession` owns everything bound to one open dataset: driver/`TallybookDatabase`,
  repositories, bootstrapper, sync store and (Google only) the sync coordinator, plus a
  `CoroutineScope` for its jobs. It is a Koin scope created by the controller with the `Dataset`
  declared in it; dataset-bound definitions and the shell's ViewModels are declared in that scope.
  App-level singletons stay global: dispatchers, clock, `ChangeClock` (installation node), DataStores
  and device preferences, account link, Google client, Drive remote, reporting.
- Screens resolve ViewModels with the stable `koinViewModel(scope = LocalDatasetScope.current)`;
  `LocalDatasetScope` is our own `CompositionLocal` (the Koin `KoinScope` composables are
  experimental in 4.2.2).
- `ActiveDatasetController` (app-level) is the only owner that opens and closes sessions:
  `None` → `Open(session)` → `Closing(session)` → … Closing is two-phase: the shell leaves composition
  first (it attaches during composition through a `RememberObserver` and releases when forgotten),
  then jobs are cancelled and joined, then the scope and driver close, then the next session opens and bootstraps. No composable can touch a closed scope.
- The shell composes under `key(sessionKey)` (dataset ID + epoch) inside a
  `rememberViewModelStoreOwner` (as `ManageMovimientoOwner` already does), so every ViewModel,
  draft and Undo of the session is cleared with it. The primary navigation's per-entry stores already
  nest under the current owner.
- Remote changes are merged in place in one transaction; screens are reactive, so no epoch bump is
  needed. A whole-copy replacement (exceptional states only) is `replaceWith` in one transaction, then
  an epoch bump (new shell, drafts and Undo gone) and `ChangeClock.prepare`.
- Switching datasets (startup, sign-out, linking, association, erasure) is owned by one app-level
  `DatasetTransitions` running on an app-level scope, never by a session ViewModel: closing a session
  disposes the shell, so work and progress UI that outlive it live above `key(sessionKey)`. It keeps
  observing the account link and the retained record and re-runs startup selection when they change
  (sign-out clears the link, closes the Google session and opens the guest behind the welcome screen;
  a new link offers association). The signed-out account's dataset stays on the phone, hidden: no
  setting, card or text exposes it, and only a sign-in of the same account opens it again. A failure
  after the guest session was closed reopens the guest, deletes a `building` dataset file and offers
  Retry.
- A silent erase completion (the person stayed on the guest while the erase waited offline) makes the
  link a guest link and records, in the write that clears the record, the notice for the account's next
  sign-in and that the platform credential clear is owed; startup recovery retries that local-only clear
  until it succeeds or a new sign-in replaces the platform state. The open guest session is never
  closed or reopened.
- Another device's erase is a persisted intent on the record (`ErasedElsewhere`), recorded by the sync
  cycle and finished by one finisher shared by startup recovery and the transitions: close the session,
  open the guest, erase locally, clear the record with the sign-out and the notice owed. A kill at any
  step resumes it. The Google erase's `Moved` guest copy is deleted early in the erase, and by every
  other erasure ([Business logic](../../business-logic.md#access-association-and-backup)).
- The guest claim is `None | Moved`. While `Moved`, `DatasetTransitions.signOut` and
  `AccountLinkRepositoryImpl.connectDrive` for another account refuse (`MigrationPending`), and no path
  opens the guest as a usable one except the data-safe fallbacks (a missing dataset file, a transition's
  failure behind its blocking screen).
- `AppDisplayViewModel` keeps only display settings; seeded-category localization runs as a session
  effect keyed by locale and session.

### Rows, aggregates and canonical form

- Synced tables (schema 14): `movimiento`, `movimiento_etiqueta`, `categoria`, `etiqueta`, `cuenta`,
  `transferencia`, `recurrencia`, `recurrencia_etiqueta`, `presupuesto`, `correccion_frase`,
  `dataset_preference`. Each has a `@Serializable` row type mirroring every column as stored.
  Coverage is enforced by tests: tables in `sqlite_master` minus the allowlist equal the synced
  tables; each table's `PRAGMA table_info` equals its row type; every stamped table is in
  `selectMaxChangeStamp` and has outbox triggers.
- An aggregate is a root row (stamped table, keyed by `(table, id)`) plus the child rows it owns
  (`movimiento_etiqueta` with its movimiento, `recurrencia_etiqueta` with its recurrencia). The
  repositories already bump the root's stamp on any child change (stage-1/task1 locks this in), so the
  root stamp versions the whole aggregate.
- `SEED` is reserved, in a Google dataset, for app-provided rows every installation creates
  identically by ID: the system (`origen = 'sistema'`) categorías. Every other row stamped `SEED` —
  default cash cuentas, the seeded `dataset_preference`, and user rows that migration 6 stamped `SEED`
  (legacy custom categorías, movimientos with an unparseable `created_at`) — is restamped with a real
  stamp when it enters a Google dataset (association, merge-in of guest data), and a Google dataset's
  bootstrap writes its default cash cuenta and preference with real stamps (a join skips the default
  cash, which the merged data provides). So outside the system categorías, every synced row has a real
  stamp and converges by last writer wins.
- Rows stamped `SEED` are never published and are excluded from the canonical hash (an app update may
  add system categorías on one device first; reads already tolerate a missing categoría).
- Canonical form: non-`SEED` aggregates sorted by `(table, id)` (SQL `ORDER BY` locally, a sorted
  map for folded content), children sorted by key, fields in declaration order, one fixed JSON
  encoding streamed into SHA-256. A system categoría contributes every field but `nombre` (localized
  per device, never stamped).

### Merge

`merge(local, incoming)` is a pure function over aggregates, used for applying files to the database
and for building bases; its result does not depend on how rows are grouped into files or on the order
files are applied.

- Per `(table, id)`, the aggregate with the higher root `ChangeStamp` wins whole (root fields and its
  child set). Tombstones are aggregates like any other: an edit stamped after a deletion revives the
  row, a deletion stamped after an edit removes it. Stamps from different installations never tie
  (the node is part of the stamp); equal stamps mean the same write. `SEED` rows never travel; if one
  arrives anyway (an older file), the receiver keeps its own row (insert if absent). A system
  categoría keeps the receiver's localized `nombre` whatever wins.
- Laws, property-tested on generated aggregates and compared through the canonical hash:
  commutative, associative, idempotent, independent of grouping.
- Applying to the database (stage 3): one write transaction per batch of files (a batch is at most
  12 MiB of stored bytes; a normal cycle is one batch, and merge being idempotent keeps each commit
  consistent): `ChangeClock.observe(maxIncomingStamp)` first (bounded, see clock limits), so repair stamps
  and every later local write are above what was merged (an edit made after seeing a row always beats
  it); write each winning aggregate (root upsert, replace its child set); drop from the outbox the key of
  every aggregate the merge **wrote** (the row now equals an aggregate Drive holds, whichever node stamped
  it, which also covers this device's own earlier files read again after a rejoin; a local unpublished edit
  that lost is thereby dropped, one that won keeps its key); in the **last batch** of an apply step, the
  repairs below (once per step, never after an earlier batch, so a repair never sees half of the files); mark
  the files and base manifests applied. Screens observe SQL, so they update once, after commit. Merges
  made outside an apply (a join, a convergence, the merge of guest data created after a sign-out) run the
  repairs after the merge-in and its verification.
- Repairs keep the local invariants that two devices can break together. Each writes content fully
  determined by the merged rows, so devices that repair concurrently converge even though their repair
  stamps differ. They turn a merged deletion that the local rules would have refused into the
  alternative those rules offer:
  - a tombstoned cuenta still referenced by a live movimiento or transferencia is revived archived;
  - a tombstoned custom categoría still used by a live movimiento or presupuesto is revived hidden;
  - links from live movimientos/recurrencias to a tombstoned etiqueta are removed (deleting a tag
    unlinks it locally too), bumping the root;
  - two live presupuestos for the same `(categoria, moneda)`: the one with the higher stamp stays, the
    others are tombstoned;
  - no live, non-archived cuenta left (two devices archived the last two): the most recently stamped
    archived cuenta is unarchived; if no cuenta is live at all (two devices each deleted a different one
    while the other was the last non-archived), the most recently stamped tombstoned cuenta is revived
    active.
  A repair's rewrite carries a newer stamp, so it beats an older concurrent edit of the same row by design.
  Limit: repairs see what has been applied so far; if listing lag hides a file, a repair may revive a
  row that a later file would have left deleted. The user's next deletion settles it.
- Accepted outcomes (no repair):
  - the same name created on two devices (categoría, etiqueta, cuenta) gives two live rows with
    different IDs; both keep their movimientos and the user may rename or delete one. Uniqueness
    lookups tolerate several matches, an edit that keeps the name skips the duplicate check, and
    creating a third with that name is still refused;
  - edit vs. delete on different devices: the later stamp wins (above);
  - a live recurrencia referencing a tombstoned cuenta or categoría: already a valid local state
    (confirming it fails with the template-problem message);
  - a recurrencia occurrence confirmed on two devices produces one movimiento, because its ID is
    derived from `(recurrencia_id, fecha_ancla, occurrence date)` (the anchor keeps a re-dated series
    from colliding with an earlier confirm); confirming an occurrence whose movimiento is already live
    only advances the template; Pagado and Saltar of the same occurrence → Pagado (a movimiento exists).
- Decision P1: in a Google dataset a cuenta's currency
  and type are locked once it exists. Movimientos, transferencias and recurrencias take their currency
  from the cuenta and their medio was validated against its type, so a currency or type change merged
  with another device's new movimiento would silently reinterpret an amount; no repair can recover it.
  Today the lock applies only while the cuenta is referenced, which one device cannot know for others.
  A different currency or type means a new cuenta.
- Clock limits. Stamps are hybrid logical clocks: causality is respected (observe on merge), and
  concurrent edits are ordered by device wall clocks, so a device whose clock runs ahead by less than
  the tolerance wins concurrent conflicts. A wrong clock is kept out of Drive by three rules:
  - a device whose clock differs from Google's `Date` header by more than 10 minutes does not publish
    and shows "Check this phone's date and time";
  - once the clock is right, own unpublished rows stamped more than 10 minutes ahead of Google's time
    (written while it was wrong) are restamped before capture: the clock is reset to Google's time
    plus the tolerance and those rows get fresh stamps in one transaction. This is safe because such
    stamps never left the device (the first rule blocked them), and the reset is above every stamp
    this device ever published (each was at most the tolerance ahead of Google's time when it left),
    so a restamped edit still beats the version it replaced;
  - stage 3: a received file with a stamp more than 15 minutes ahead of Google's time is quarantined
    (not applied, reported, never deleted), and `observe` never advances past that bound, so one bad
    device can neither drag every clock into the future nor push a stamp toward the format's maximum.
    An honest stamp is at most the sender's server time + 10 minutes at upload and the receiver's server
    time is later, so 15 minutes never rejects an honest file; every margin minute is a minute a receiving
    device could be kept from publishing (it cannot publish stamps above the 10-minute limit after
    observing a higher one). The quarantine releases itself: the listing step of every cycle releases the
    files whose recorded maximum stamp is now within the bound (a number stored with the entry, no
    content), so a file that was merely early is applied as soon as the time has passed it. A quarantined
    base is pending, never a Choice.

### Outbox and publication

- `AFTER INSERT` and `AFTER UPDATE` triggers on every stamped table insert `(table, id)` into
  `sync_outbox` (ignore if present). Triggers run inside the writing transaction, so a write can never
  commit outside the outbox, whatever order transactions commit in (a max-stamp watermark would miss a
  transaction that issued its stamp first and committed last). Dirty = outbox not empty, or no base yet
  (`hasBase = verifiedBaseFileId != null || lastKnownBases` not empty: an associated dataset before its
  first upload has none, a joined device has one as soon as a base is listed; `verifiedBaseFileId` stays
  the base this device uploaded and verified, the authority of the cleanup).
- A change file holds the current aggregates of **every** outbox key whose row exists and is not `SEED`,
  whoever stamped the row; capture deletes only `SEED` writes and keys whose row vanished. There is no
  "stamp is from this installation" filter: the keys a merge wrote were removed by the apply, so every
  other key is a local unpublished write — a repository write, a repair, or a row merged in from guest
  data or a former dataset, including rows an Auto Backup restore stamped with an old installation ID
  (a node filter would strand them: the guest would be erased and every compaction would stop). Capture reads the outbox and the
  rows in one read transaction and stages `(table, id, stamp)` in `sync_staged`; acknowledgement
  deletes each staged key from the outbox only if the row still has the staged stamp, so an edit made
  during the upload stays dirty and publishes next.
- A base holds every aggregate of the dataset (tombstones included) and is the first file of every
  dataset (association, "back up again"). After a base is acknowledged, every outbox key captured with
  it is cleared the same way.

### Drive layout

- Every file is immutable, in `appDataFolder`, created with a pre-generated ID, gzip-compressed JSON
  (mandatory: okio common if it provides it, else `expect`/`actual` with `java.util.zip` on Android;
  iOS unsupported while guest-only). `appProperties`: `tallybookKind=base|change`, `format`,
  `formatVersion`, `datasetId`, `node` (publishing installation), `sha256` (of the stored bytes); a
  base adds `contentHash` (canonical hash of its content), `manifestSha256` and `sup0`…`sup7` (the
  bases it supersedes). The base payload carries its manifest: the IDs of every file whose content it
  includes. Listing reads all of `appDataFolder` and filters on `tallybookKind` client-side (the
  key-only `has` query is rejected, stage-1/task13); it never touches other files, including Moneta's.
- **Erase marker** (`tallybookKind=erase-marker`, `formatVersion` 1): one file per Google erase, created
  through the same multipart path with a pre-generated ID (a retried create answers `Conflict`, already
  there). Everything is in `appProperties`, which the listing already carries, so it costs no request:
  `erasedAt` (Google's server time), `idCount` (1 to 60), the dataset IDs packed into `i0…i{k-1}`
  (comma-separated, key plus value at most 124 bytes, at most 20 properties) and an optional `device`
  (at most 40 characters and 100 UTF-8 bytes). The body is the fixed bytes `{}`. It is **never deleted**
  by an erasure, a sweep or a compaction; only the debug "Wipe Drive" removes it. More than 60 datasets
  refuse the erase before anything changes. A marker of a newer `formatVersion` pauses the device like any
  unrecognized file (it might name this dataset); older builds read the kind as unknown and pause too, so
  nothing uploads in a mixed fleet. An unreadable marker (`idCount` outside 1–60, chunks that do not add up,
  an invalid, repeated or `guest` ID, a bad `erasedAt`) names no dataset: it never erases, never pauses
  sync and is reported once per process.
- A readable marker hides every file whose `datasetId` names a marked dataset, whatever its kind or
  format, from every listing consumer (`OwnerDrive.listing()`; only the owner's drive wrapper, the
  erasure and the debug tools call the raw list). So a marked dataset is never joined, offered, converged
  into, compacted or counted as another dataset's files. Files of marked datasets that appear after the
  erase ("strays") are swept by whichever device lists next: bases first, at most 20 deletes per cycle,
  never a marker.
- Current bases = bases no listed base supersedes; the protection base = a base superseded by a
  current one. Uncovered changes = change files not in any read manifest. A device has applied a file
  when it is in `sync_applied_file` (its own files are recorded at acknowledgement; a base's manifest
  marks every file it includes as applied).
- Forward compatibility: any listed Tallybook file with a newer `formatVersion` or an unknown
  `tallybookKind` pauses the device with "Update the app": it never publishes, compacts or deletes.
  Any schema change that adds synced data bumps `formatVersion`, so an older app never rewrites a base
  without it.
- Integrity: `sha256` checked on every download; an upload is verified by the first available of:
  response `md5Checksum` + `size`, response `sha256Checksum` + `size`, or a metadata `size` re-read
  plus download and SHA-256 (the device probe in [stage-1/task13](stage-1/task13/task.md) selects the
  branch). Neither is encryption or tamper proof.
- Size: Drive documents the multipart limit as 5 MB, so a stored file is capped at 5,000,000 bytes
  minus a 64 KiB margin for the multipart metadata. The user's local estimate was about 75 B per
  gzipped movimiento; the generated 10k/20k/50k run of [stage-2/task6](stage-2/task6/task.md) measured
  about 91 B: 10k ≈ 0.92 MB, 50k ≈ 4.54 MB, the cap ≈ 54k movimientos
  (not 65k or 70k). Over the cap the status
  is Too large and data stays local; resumable upload is a backlog item triggered when a measured base
  passes 4 MiB.
- Decode validates every enum-like column against this app's known values (including categoría
  `icono` and `color`, whose mappers would otherwise throw); an unknown value means a newer app wrote
  it → Update required.
- Unreadable files: a change file whose download fails its `sha256` or decode is quarantined
  (`sync_quarantine`: not applied, never in a manifest, never deleted, reported) and syncing goes on;
  an unreadable base, or a quarantined file this device needs for compaction, pauses with "Couldn't
  verify the backup" until Back up now retries it. A file with bad `appProperties` is listed as
  unreadable and handled the same way.

### Compaction and cleanup

The riskiest step: the only one that deletes data from Drive. Invariants: a file is deleted only if it
is in the manifest of a base that this device uploaded and verified; never by age or order; the
previous base survives until the next one is verified.

- Trigger, checked after a successful publish: uncovered changes ≥ 50, or their total bytes ≥
  max(256 KiB, half the current base). Why: a joining device downloads the base plus one request per
  uncovered change (≈ 0.3–1 s each on mobile), so 50 bounds the first sync to under a minute and the
  byte rule keeps it under 1.5× the base; with the upload throttle a heavy day produces about 30
  change files, so compaction runs every few days and costs one base download and upload.
- Preconditions, checked on a fresh listing taken at the start of compaction (never the one the cycle
  published against, which lacks the file just uploaded): the device is caught up (every listed file
  of the dataset applied, none quarantined), its outbox is empty, no pause. More than 8 current bases do not
  block it: a base file lists at most eight superseded bases (`sup0`…`sup7`), so the plan supersedes eight,
  folds and keeps all of them, and compaction is also due while more than 8 are listed (each round removes
  at least seven). Compaction never runs on the ON_STOP flush.
- Steps; the plan is persisted with the staged base (`sync_staged_plan`), so a crash resumes or
  abandons safely:
  1. Manifest M = every listed file of the dataset that is not quarantined or declined (current and
     protection bases, changes — this device's and other devices' alike, all applied by the caught-up
     precondition) plus, after a convergence (P2), the *absorbed* files of the former dataset (files of
     another dataset that this database applied). It never names a file this database has not applied.
  2. Download each current base and uncovered change in M (a protection base is not downloaded: a
     current base already contains it), check its `sha256`, decode, and fold them with `merge` into
     the new content (from Drive's bytes, not from the local database). A 404 aborts (another device
     compacted; the next cycle applies its base).
  3. Verify: `canonicalHash(new content)` must equal `canonicalHash(local database)` read in one
     transaction with an empty outbox. On a mismatch, re-list once after a short delay (listing lag)
     and retry from step 1; a second mismatch pauses with "Couldn't verify the backup", reports the
     event (counts only) and deletes nothing.
  4. Encode, self-decode, stage with its plan, upload as a base with `sup` = the current bases in M
     and the manifest M; verify the upload with the integrity chain; acknowledge it, which in one
     transaction records the base and its manifest as applied, sets the verified base and installs
     the cleanup set from the plan.
  5. Cleanup set = M minus the bases that were current at step 1 (they become the protection); delete
     each; failed deletes stay in the set and are retried; 404 counts as done.
- Concurrency: two devices compacting at once produce two current bases; their cleanup sets overlap
  (both manifests name the files both saw, and the second delete gets 404, which counts as done), and what
  holds is that each delete is covered by the deleting device's own verified base. A change uploaded
  meanwhile is in neither manifest, so it survives. Both bases are valid (merge is commutative); other devices apply both; the next compaction
  folds them (its `sup` lists both). A device that downloads a file just deleted gets 404 and re-lists.
- Why two checks, not more: the canonical hash at step 3 is the runtime guard (the only check that
  sees real data, catching a merge, codec or capture bug before anything is deleted); a deterministic
  multi-device simulation (fake Drive, two or three devices, seeded random edits, deletions, offline
  periods, kills at every step, listing lag, concurrent compaction) is the test-time guard for protocol
  races no unit test enumerates. It asserts convergence of every device's canonical hash, no row lost
  beyond last-writer-wins, and no deleted file outside a verified manifest. A separate periodic audit
  is not added: it would download everything, and step 3 already compares remote and local state at
  every compaction.

### Sync cycle

One cycle at a time for the open Google dataset; exact steps in
[stage-2/task16](stage-2/task16/task.md) (publish), [stage-2/task15](stage-2/task15/task.md)
(upload verification and reconcile), [stage-2/task13](stage-2/task13/task.md) (listing analysis),
[stage-2/task17](stage-2/task17/task.md) (compaction) and stage 3 (apply):

1. Link is Google with `subject == owner.subject`; token for the dataset owner (silent, `sub`
   checked against the owner, not the live link).
2. Reconcile a staged upload: metadata of the staged ID; integrity match → acknowledge (with its
   persisted plan); 404 → discard; mismatch → delete it, clear staged only after the delete is
   confirmed.
3. List every Tallybook file (all pages) and classify:
   - a newer format or unknown kind → Update required;
   - another dataset's files → Choice required in stage 2; converged by decision P2 in stage 3;
   - Backups missing (D3) only when no readable marker names the dataset, this device has applied a base of this dataset (its own or
     another device's, recorded as the last known bases of its last successful listing), no base of
     this dataset is listed, every last known base answers 404 by ID, and the same holds on the next
     cycle too (listing lag cannot fake it twice);
   - clock check against the `Date` header, then the stamp repair if needed.
   Right after the listing and before the clock check and the analysis, the **erase marker check** runs:
   strays of marked datasets are swept, and a marker naming this device's dataset records the reaction's
   intent and ends the cycle as `ErasedElsewhere` (the analysis could otherwise converge the erased data
   into a lower dataset). Every re-list of a cycle (the 404 re-list of the apply, compaction's, cleanup's)
   goes through the same check and propagates the stop, and so does **one** re-list after an upload is
   acknowledged: a marker that landed in between deletes the file just uploaded and stops the cycle.
   Future-stamp quarantines whose stamp is now within the bound are released after it.
   A dataset paused as too large or unverifiable runs a `MarkersOnly` cycle on foreground (at most every 5
   minutes): it lists, checks markers and nothing else, and otherwise returns the persisted pause
   unchanged.
4. Apply every unapplied file of this dataset (current bases first, then uncovered changes; never a
   protection base) in merge transactions as described under Merge (stage 3; an unreadable current base is
   quarantined and pauses with Choice required, an unreadable change is quarantined and skipped). A 404
   re-lists. Without a server time the apply is skipped.
5. If dirty and the trigger allows publishing: capture the change file, or the first base when the
   dataset has none (its manifest may name only files this database applied, so it never claims
   another device's edits, and it is not built while any file is unapplied), stage, re-check link and
   session epoch, upload, verify, acknowledge.
6. Compaction if its trigger and preconditions hold (not on the ON_STOP flush); then pending cleanup.

- Normal cycle budget: list, generateIds, create, at most one delete = 3–4 Drive requests, plus one
  UserInfo subject check per issued token, plus one download per file from another device (the probe confirmed
  `md5Checksum` + `size` on create, so verification costs no extra request).
- Errors: 401 invalidates the token and retries once; 429/5xx/`rateLimitExceeded` back off with
  jitter (bounded attempts, then Failed with Retry); `storageQuotaExceeded` is its own state, Drive
  full (no retry loop and no free-space pre-check, since `about.storageQuota` is not guaranteed with
  `drive.appdata` only); permission and configuration errors are not retried automatically. Failure
  never reverts or relabels a local save.
- Decision P2 (stage 3): two devices that associate with an empty Drive at
  the same moment each create a dataset (Drive has no conditional write). Instead of a whole-copy
  choice, the dataset with the lower ID wins deterministically: the other device adopts that ID, merges
  its own rows into it (merge ignores dataset boundaries), repairs, and publishes them. Its former
  dataset's files are deleted **through the winner's manifest**: the files its database applied become
  *absorbed* files of the winner dataset, enter the next compaction's manifest and download set, and are
  deleted by the same verified cleanup, so only after a verified winner base holds their rows; no second
  deletion authority exists. The device's local former database is deleted at the end of the convergence,
  and the retained record carries `convergedFrom` so a crash between the record switch and that delete is
  finished by startup recovery. Startup recovery never deletes a `ready` dataset file (it keeps and reports
  it once); the first of two exceptions is a convergence rebuilding a stale `ready` file of its own winner, killed
  before the record switched, inside a run that has just revalidated the loser, the record and a fresh
  listing, and only if that file has no verified base, nothing staged and the same owner. It was never
  opened as a session, so it holds only rows still on Drive or in the retained, untouched loser. The
  second and last is a join rebuilding its own stale `ready` build (killed before the record was
  written) from Drive alone, because guest data goes to exactly one account: only inside a join run
  whose fresh listing still names that dataset, when no record of any account names its ID, the file
  has the joining owner, no verified base and nothing staged, and another account holds the guest
  claim or the guest database is gone. Otherwise the join adopts it (guest still claimable by this
  account) or refuses. Nothing exists only in that file: Drive holds its Drive rows and the guest file
  or the other account holds the guest rows. A
  pending convergence shows its own status ("Uniendo tus datos"); one that keeps failing shows the transition's failure with Retry and a repeated-failure event, never a loop.
  A lower dataset this device can never apply (an unreadable or foreign-owner base, one too large, a
  newer format or schema) must not freeze it either: the third such failure in a row is persisted in the
  loser's `sync_state` (`convergence_blocked_by`, `convergence_blocked_streak`), and from then on the
  cycle stops short-circuiting on that dataset. It publishes, compacts and cleans up its **own**
  dataset H as usual (the one deliberate exception to "a loser publishes nothing while a lower
  dataset exists"), treats the lower dataset's files as foreign files (never in H's manifest,
  download set or cleanup set, never deleted), ends as `ConvergenceBlocked` (Profile: "backed up to
  its own copy", with Back up now), and keeps asking for the convergence at every foreground and Back
  up now. Only a permanent reason counts; a network, Drive, storage or cancellation failure neither
  counts nor releases the hold. When the convergence finally succeeds, everything H published
  meanwhile is among the loser's applied files, so it is absorbed and deleted through the winner's
  verified manifest exactly as above. The whole-copy choice then remains only for unreadable bases and
  files of a different owner.
  A lower dataset whose files **need a newer app** (a base or change written with a higher schema) is
  the one permanent reason that is held **at once**: retrying cannot succeed until the app is updated,
  so no failure screen with a Retry is shown. The convergence ends held (the loser reopened, the
  winner's file deleted, no failure report; the `NEWER_FORMAT` event is the telemetry), the loser keeps
  publishing to its own files as above, and the cycle ends as `UpdateRequired` ("update Tallybook")
  instead of `ConvergenceBlocked`. That status is **not** a persisted pause: it comes from an
  in-memory finding of the convergence (`DatasetConvergence.newerAppWinner`), shown only while the
  hold persists, and an edit returns it to `Pending` like the blocked one. A transient failure of a
  later attempt leaves the finding as it was; a convergence that builds, or another permanent failure,
  ends it. The convergence trigger does not repeat the attempt on a foreground while the finding stands,
  only on Back up now; a new process (an app update included) starts without the finding, shows
  `ConvergenceBlocked` until its first attempt, and learns it again from that attempt. A **join** into
  such a dataset ends on the association sheet "update Tallybook to join your data" instead of the
  transition failure, with the building file deleted, no record written and the guest kept.

### Sync coordinator

- One coordinator per Google dataset session (a `SessionLifecycleListener`); guest sessions have
  none. It debounces the dataset's table-change notifications (5 s after the last one) before reading
  the outbox, so a burst of edits costs one query and zero Drive requests.
- Triggers come from a SQLDelight query that reads every stamped table (so SQLDelight notifies it on
  any repository write; triggers' own inserts into `sync_outbox` are invisible to SQLDelight's
  listeners), started by the session's `onOpen` hook.
- Throttle: at most one upload every 5 minutes from change triggers. Why: each upload is 3–4 requests
  and one change file; 5 minutes keeps an active session to about 12 files an hour (bounded battery,
  data and compaction frequency) while a phone left idle still converges quickly through the flush
  rules. Back up now and the ON_STOP flush bypass the throttle; foreground runs a cycle that applies
  remote files and publishes only if the throttle allows.
- Connectivity regained runs a cycle only if the dataset is dirty, the last cycle ended `Offline` or
  `Drive full`, or the last successful listing is more than 5 minutes old. Why: a network flapping
  between Wi-Fi and mobile data would otherwise cost a listing on every switch for nothing; a clean
  dataset loses nothing by waiting, and foreground pulls remote changes anyway (stage 3).
- ON_STOP: a dirty dataset or a pending debounce is flushed at once, publish only, no compaction
  (best effort; if the process dies, the next foreground cycle uploads), except when an upload
  completed less than 60 s ago and the dataset is dirty only through new outbox rows (it has a
  verified base and nothing staged): then one `PublishOnly` is scheduled for the 60 s mark, which
  runs if the process is still alive, and otherwise the next foreground uploads. Why 60 s: copying
  amounts between apps switches every 10–30 s, so one minute turns such a session into one change
  file instead of one per switch, while the edits exposed to a process death stay at most one minute
  old and are still on the device.
- Foreground and ON_STOP are app-level events: Android's process lifecycle (`ProcessLifecycleOwner`,
  whose stop is delayed so an Activity recreation never reports one) sets `AppForeground`, and
  `SessionForegroundRelay` turns its edges into the open session's `onForeground`/`onBackground`
  from the application scope. Why: a rotation recreates the Activity, and driving the callbacks from
  the shell's composition ran a listing (or a full cycle) and an ON_STOP flush on every rotation and
  re-offered the D3 sheet; the relay also still delivers a background that arrives after the last
  Activity is gone.
- Pauses (Update required, Choice required, Backups missing, Too large, Couldn't verify, Check the
  date, Drive full) are persisted and block automatic triggers. Back up now re-evaluates all of them;
  foreground re-evaluates Update required, Choice required, Backups missing, Check the date and
  Drive full, and Drive full is also re-evaluated when connectivity returns, so backups resume by
  themselves once space exists. Too large and Couldn't verify are cleared only by Back up now or
  "Volver a respaldar". Why: their re-evaluation is the expensive part (Couldn't verify downloads the
  whole base and changes again, Too large re-encodes about 4 MB) and nothing a foreground can observe
  changes their cause, so retrying on every foreground would repeat the same cost and the same
  pause. Profile offers "Liberar espacio", opening Google's storage page through Compose's
  `LocalUriHandler`.

### Observability

Through the existing consent-aware error reporting ([Error reporting](../../features/error-reporting.md));
no new backend or analytics ([stage-2/task19](stage-2/task19/task.md)).

- Events (bugs or data-safety signals): content-hash mismatch, compaction aborted, merge invariant
  violation, upload verification failure, unreadable file (digest or decode), a newer-format file, a
  base first crossing 2 MiB and 4 MiB, the same non-retryable failure in three consecutive cycles,
  Drive full, an incomplete erase, an unreadable erase marker (`sync.erase.markerUnreadable`, reason
  `marker_invalid` and a `count.markers`, once per process) and stray files removed by a sweep
  (`sync.erase.strayRemoved`, a file count). The erase's incomplete event adds the reasons `marker_missing`
  and `drive_full`.
- Breadcrumbs (travel with events, never sent alone): cycle start/end with the step reached,
  compaction start/verified/cleanup counts, pause reasons, `sync:erased.elsewhere` when a marker names
  this dataset (the cycle outcome is `erased_elsewhere`).
- Payloads are built only from enums, buckets and small integers (reason codes, counts, size and
  duration buckets, `formatVersion`/`schemaVersion`); the types cannot hold row content, amounts,
  names, emails, subjects, tokens or Drive file IDs, and the Android scrub allow-lists the tag keys.
  The device name, subjects, dataset IDs and file IDs never enter a payload, and the `toString` of every
  erasure type omits them. The report switch, the hold-until-consent queue and per-process dedupe apply.
- No local sync log for "Report a problem": breadcrumbs already travel with events and with reports
  sent while reporting is on; a persisted log is a backlog item triggered by a sync problem report the
  breadcrumbs could not explain.

### Platform boundaries

- `GoogleAccessClient` gains a silent `driveToken(account)` (no Activity, fails with
  `ConsentRequired` when consent UI would be needed) and `invalidate(grant)`, reusing
  `DriveAccessGrant` (already safe in `toString`). Android implements it with `AuthorizationClient`
  on the application context; iOS stays `Unsupported`.
- `NetworkMonitor` (commonMain interface, Android `ConnectivityManager` callback, iOS always
  available) feeds the coordinator and is unregistered when its collector stops.
- Ktor stays the only HTTP stack through one `GoogleApiTransport`: bearer only to
  `https://www.googleapis.com`, no redirects, per-call body caps and size-scaled timeouts; it exposes the
  response `Date` header for the clock check. Tokens never
  reach DataStore, SQL, sync files, logs or reports; `DataOperation` keys name only the operation.

### Extension points (not built now)

- Multiple profiles: `DatasetId` + scoped session + per-file storage; a registry replaces the single
  retained-dataset slot.
- iOS: all contracts are in commonMain; iOS adds a `GoogleAccessClient`, a Darwin Ktor engine, a
  `NetworkMonitor` and its gzip `actual`.
- Per-year archive bases (past years in their own base, still mergeable) and tombstone compaction are
  backlog items; merge stays a pure function independent of file grouping, so neither changes it.

## Boundary matrix

| Input or failure | Required outcome | Owner / verification |
| --- | --- | --- |
| Mutation in a Google dataset while offline, token expired or consent revoked | Local commit stands; outbox keeps it; status Pending / Reconnect Drive; zero Drive requests per mutation | Coordinator / fake client request count |
| A transaction that issued its stamp first commits last | Its row is in the outbox (trigger in the same transaction) and is published | Outbox / two interleaved transactions on a file-backed DB |
| Edit committed during an upload | Acknowledgement keeps it (stamp differs from staged); it publishes next | Publish / suspended fake upload + real SQL write |
| Timeout or process death after Drive accepted the upload | Next cycle reconciles the staged ID: ack on integrity match, re-upload on 404; no duplicate | Publish + Drive client / MockEngine + reopened DB |
| Same row edited on two devices | Higher stamp wins on both; canonical hashes converge | Merge / property tests + simulation |
| Edit on one device, delete on another | Later stamp wins (revive or remove) on both | Merge / fixtures |
| Cuenta deleted on A while B adds a movimiento to it | Cuenta revived archived on both; balance intact | Repairs / fixture + simulation |
| Custom categoría deleted on A while B uses it | Revived hidden; movimiento keeps its category | Repairs / fixture |
| Tag deleted on A while B links it | Link removed on both, root bumped | Repairs / fixture |
| Budget for the same categoría and moneda created on both | One stays (higher stamp), the other tombstoned | Repairs / fixture |
| Same name created on two devices | Two live rows; lookups do not crash; creation of a third is refused | Repositories / duplicate fixtures |
| Same recurrencia occurrence confirmed on two devices | One movimiento (derived ID); template advanced once | Recurrencia / fixture |
| Local unpublished edit loses to a newer merged row | Outbox entry dropped; nothing stale is published | Apply / fixture |
| Device clock off by more than 10 minutes from Google | No publish; "Check this phone's date and time" | Publish / `Date` header fixture |
| Rows stamped in the future while the clock was wrong, clock now right | Restamped before capture; nothing future-stamped reaches Drive | Clock guard / fixture with a future HLC |
| Received stamp more than 15 minutes ahead (stage 3) | File quarantined (never applied or deleted), `observe` bounded; no device's clock jumps; released by the listing step once Google's time passes it | Apply + cycle / fixtures |
| Cuenta currency or type changed on A while B adds a movimiento to it | Cannot happen: locked in Google datasets (P1) | Repositories / lock test |
| App update adds a system categoría on one device first | Not published, not hashed; reads tolerate it missing elsewhere | Canonical hash / SEED fixture |
| Two devices with different region currencies join | Preference rows carry real stamps; one primary currency wins on both | Association + merge / fixture |
| Compaction right after publishing in the same cycle | Fresh listing includes the just-uploaded file; hashes match | Compaction / fixture |
| A change file fails its digest or decode | Quarantined, reported, never deleted; syncing continues; compaction pauses until retried | Apply + compaction / corrupted fixture |
| Device erased locally, rejoins later (stage 3) | Its old files are downloaded (applied set is per database), not skipped | Listing analysis / fixture |
| Empty listing once because of lag | Not Backups missing: needs a 404 for every last known base on two consecutive cycles | Listing analysis / fixture |
| Compaction while another device uploads a change | The change is outside the manifest and survives | Compaction / simulation |
| Two devices compact at once | Two current bases, both valid; each delete is covered by the deleting device's own verified base (overlapping deletes are 404 = done); folded next time | Compaction / simulation |
| Kill during compaction at any step | Resumes or abandons; no file deleted before the new base is verified | Compaction / failure injection |
| Reconstructed base hash ≠ local hash | Pause "Couldn't verify the backup"; no delete; reported without content | Compaction / corrupted fixture |
| Download of a file deleted by another device's cleanup | 404 → re-list; its content is in a listed base | Apply / simulation |
| File with a newer format, a newer schema or an unknown kind | Update required; no publish, compaction or delete of the dataset's own files. A lower dataset's files held by a convergence: held at once, status Update required, the loser keeps publishing; a join ends on the update sheet | Listing analysis / fixtures; `DatasetJoinUpdateRequiredTest`, `DatasetConvergenceUpdateRequiredTest` |
| Another dataset's files or an unreadable file in the account | Choice required (exceptional); nothing deleted | Listing analysis / fixtures |
| This device's backups disappeared without an erase marker (hidden data deleted) | Ask: back up again / not now / erase from this phone (second confirmation, never refused) (D3) | Listing analysis + D3 flow |
| An erase marker names this device's dataset | The cycle ends `ErasedElsewhere` before the analysis; the device erases its own data, signs the account out and shows the notice; D3 is never reached | Cycle + reaction / fixtures + multi-device simulation |
| Another device uploads after the erase's last check (marker race) | The uploader's one re-list sees the marker and deletes its file; otherwise the stray is hidden and swept by the next device that lists; residual: killed or offline uploader and no later device | Publisher + sweeper / simulation; the residual is documented, not tested away |
| Erase marker unreadable | Reported once per process, never erases, sync continues; fallback is D3 | Listing / fixtures |
| An old marker, then the same account starts a new dataset or joins one | The marker names only the old IDs: no reaction, no offer of the new dataset as erased, either id order | Listing + association / multi-device simulation |
| Moved guest copy while the account's first backup is unverified | Sign-out and another account's sign-in refused; every erasure of the account deletes the copy, unreadable included | Transitions + erasure / fixtures |
| Erase interrupted at any of its nine checkpoints, online or offline | Resumes from the persisted plan with no second marker; offline it finishes silently on the guest | Erasure matrix + simulation |
| Sign-out or sign-in as another account mid-cycle | Token `sub` checked against the owner; link and epoch re-checked before create | Publish / suspended fake |
| Device record unreadable, or a dataset file no record names | Never treated as absent; only a file marked `association = building` is deleted automatically | Session + association / failure injection |
| Listing fails / paginates | Failure is not empty; all pages are read | Drive client / MockEngine multi-page and 5xx |
| 401, 403 by reason, 429, 5xx | Classified: refresh once / no retry / bounded backoff | Drive client / MockEngine reason table |
| Base over 5 MiB | Too large; data stays local; backlog trigger recorded | Codec / 10k/20k/50k size test |
| Drive storage full (`storageQuotaExceeded`) | Drive full status with "Liberar espacio"; no retry loop; resumes on foreground, connectivity or Back up now; one event | Cycle + coordinator / MockEngine 403 reason |
| A sync event or breadcrumb is reported | Only enum, bucket and integer tags; nothing with content, amounts, names, emails, subjects, tokens or file IDs; switch respected | Telemetry / privacy assertions + scrub test |
| Malformed, wrong owner, future format, bad digest | Rejected before any write; local data intact | Codec / fixtures + rollback |
| Long extremes, CLP vs two-decimal currencies, tombstones, child links, legacy missing categoría | Round trip reproduces every row exactly | Codec / domain-derived fixtures |
| Session switch while a job or ViewModel is mid-operation | Shell leaves composition first; jobs joined before the driver closes; late results cannot write the next dataset | Session / suspended job test |
| Fresh install links during onboarding (guest has only seeds) | No move prompt; the Google dataset is created directly | Association / seeds-only fixture (by row identity, not stamp) |
| Association, then the first upload fails (too large, offline, Drive full) | The guest file is kept until the Google dataset has a verified base; a too-large dataset is caught by a dry-run encode before the move is offered | Association / failure injection |
| Guest data created after signing out, then the same account signs in | Offered to move into the retained Google dataset (merge); nothing stranded silently | Dataset transitions / fixture |
| Sign-out while a Google session is open | The link is cleared, the Google session closes and the guest opens behind the welcome screen; no Google screen survives and no Google dataset opens until an account signs in | Dataset transitions / restart tests |
| App upgrade with existing data and a link from increment A | Data stays guest; linking asks before moving it (D2) | Startup selection / migration test |
| OS backup / device transfer | Google datasets and the device file are never restored by the OS | Platform / exclusion check on device |

## Stages

| Stage | Objective | Exit | Review |
| --- | --- | --- | --- |
| [1 — Dataset boundary](stage-1/tasks.md) (13 tasks) | Moneda in SQL, dataset identity and per-dataset files, `DatasetSession` + `ActiveDatasetController`, session-scoped DI and shell, Drive contract probe on the device. Behavior unchanged for the user (guest dataset only). | Host tests prove isolation and clean switching; app behaves as today on the Xiaomi. | Sonnet boundary review, then the parent session's stage-diff review |
| [2 — Backup engine on this device](stage-2/tasks.md) (28 tasks) | Row model, canonical hash, pure merge, codec with gzip, outbox, Drive client, tokens, network, listing analysis, clock guard, upload verification, publish cycle, compaction and cleanup, coordinator, telemetry, startup selection and dataset transitions, association (move) and its UI, recovery, D3 choice, debug sync tools, Profile status, single-device simulation. | Verified base + change files on the Xiaomi; compaction verified and cleaned; request counts asserted. | Sonnet boundary review, then the parent session's stage-diff review |
| [3 — Multi-device sync](stage-3/tasks.md) (27 tasks) | Apply other devices' files (merge transaction, repairs, clock observe), deterministic occurrence IDs, duplicate tolerance, joining an existing dataset, dataset convergence, concurrent compaction, multi-device simulation, exceptional whole-copy choice, update-required hint. | Two Android devices converge, including concurrent edits and compaction. | Sonnet boundary review, then the parent session's stage-diff review |
| [4 — Access and erasure](stage-4/tasks.md) (33 tasks; [erasure redesign](stage-4/erasure-redesign.md)) | Several accounts per device, sign-out to the welcome screen, the migration lock, guest erasure, online-only Google erasure with a Drive erase marker, auto-resume, and other devices reacting to the marker. | Sign-out, sign-in again, erasure, resume and the other device's reaction verified on device. | Final independent Sonnet review, then the parent session's pre-merge review |

First slice: stages 1–2 (D4). Stages 3–4 get per-task files (same granularity) before their execution
starts.

### Size and estimate

101 tasks: 13 + 28 + 27 + 33 (stage 3 grew from the
planned 15 to 27, and stage 4 from 4 to 33, when the apply, join, convergence, simulation and erasure tasks were split to one boundary each and the erasure was redesigned around the Drive marker).
Estimate as a range of active orchestration time (subagents working, checks, reviews, fixes, device
steps), then calendar time:

| Scope | Waves | Active time | Calendar, ~7 h a day | Calendar, ~3 h a day |
| --- | --- | --- | --- | --- |
| Stage 1 | 7 | 7–13 h | 1–2 days | 3–5 days |
| Stage 2 | 11 | 15–31 h | 2–5 days | 1–2 weeks |
| First slice (1–2) | 18 | 22–44 h | 3–7 days | 1.5–3 weeks |
| Stage 3 | 8 | 20–40 h | 3–6 days | 1–2.5 weeks |
| Stage 4 | 7 | 12–24 h | 2–4 days | 1–1.5 weeks |
| All of B | 33 | 54–108 h | 1.5–3.5 weeks | 3.5–7 weeks |

Assumptions: calibrated on budgets and error reporting (about 8 implementation tasks each, 1.5–3 h
from plan to merge), with sync tasks counted at 1.5–3× those because of concurrency and fault tests;
each wave 40–100 minutes (parallel subagents, then the full host suite and the iOS compile); one
review-and-fix round per stage (1–4 h); the user available within a day for checkpoints and for the
device steps (about 30 minutes in stage 1, 1.5–3 h in stage 2, and a tablet plus the Xiaomi in
stage 3). The upper end assumes the 200-seed simulation finds real merge or compaction bugs (likely
the largest single unknown), the stage-1 probe selects the download-and-hash fallback, or Google
consent and MIUI need extra device rounds. Stage 3 is the riskiest stage: two devices, listing lag
and concurrent compaction are where the simulation and the device runs disagree first.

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
  `MockEngine` → acknowledgement, and back through merge into a fresh database. MockEngine proves our
  side of the contract only; Drive behavior is proved on the device.
- Device (Xiaomi, confirmed before each install): stage 1 smoke of today's flows; stage 2 base and change files,
  offline edit then reconnect, kill during upload, compaction, revoked consent; stage 3 two devices
  (Xiaomi + Android tablet) converging; stage 4 several accounts, the migration lock, erasure and the other device's reaction. Google consent is done by the user by hand.
  Testing OAuth grants expire after 7 days; a Permission required status after that is expected.
- External-API gate (docs/README.md): resolved versions and primary contracts recorded in the task
  that first uses them (Drive v3, `AuthorizationClient`, Koin scopes, lifecycle ViewModel stores,
  androidx.sqlite `noBackupDirectory`, okio digests/gzip, SQLite triggers in SQLDelight migrations), from the resolved artifacts, not memory.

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
