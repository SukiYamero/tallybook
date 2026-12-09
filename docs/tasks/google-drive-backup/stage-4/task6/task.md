# Stage 4 / Task 6 — Local-access setting, multi-account startup selection, explicit signed-out state

> **Superseded (user decision 2026-12-09):** the local-access setting (`LocalAccessRepository`, its key, operations and
> tests), the `last` mirror and the `SignedOut` selection were removed. `AccountLinkRepositoryImpl.signOut()` clears the
> link to `Undecided`; selection opens a Google dataset only for the linked account. The multi-account selection,
> per-record file-missing and claim-suppression rules below stay.

Blocks: task3, task7, task8, task13. Blocked by: task1, task2.

## Goal

Startup opens the right dataset for the signed-in account among the several the phone may hold, signed out it
either reopens the last active account's dataset (setting on) or the guest, an account's own local data always
wins over Drive, and no account is ever blocked by another's data. The decision comes from persisted state
alone: startup never asks the Google SDK whether a credential exists and makes no token request before it.

## Context

- Product rules (Access, association and backup): local access after sign-out is a setting; when enabled the
  retained dataset stays open and editable and backup waits for the same account; when disabled it stays
  inaccessible until authentication and the guest opens. New (user decision): several accounts keep their own
  datasets; for the signed-in account B the order is **B's local dataset if it exists, else join B's Drive
  dataset, else create B as new** (with the D2 guest offer); A's dataset is hidden and never deleted by B's
  presence.
- Signed-out state stays what stage 2 made it: `AccountLinkRepositoryImpl.signOut()` stores mode `guest` even when
  `client.signOut()` fails; the stored link is the single source. "Not signed in" always means *link is not
  `Google`*, never "the SDK has no credential". No new `AccountLink` variant.
- `StartupSelection`/`selectStartup` (stage-2 task20), `DatasetTransitions` (task21), `StartupSources`, device
  DataStore, the per-subject store (task2), `AccountLinkRepositoryImpl.retainedConflict` and
  `GoogleAccessError.AnotherAccountRetained` (stage-2 task20's mismatch guard).

## Behavior

- `core/data/auth/LocalAccessRepository.kt`: `val enabled: Flow<DataOutcome<Boolean>>` and `suspend fun
  set(enabled: Boolean): DataOutcome<Unit>`; Impl over the device DataStore, key `local_access_after_sign_out`.
  Absent is `false`; a wrongly typed raw value is a failure; a read failure is a failure, never `false`.
  Operation keys `LOCAL_ACCESS_OBSERVE` / `LOCAL_ACCESS_SET` (registry lines). Device-scoped, survives erasing any
  dataset.
- **Selection** (pure, `selectStartup(link, store: DataOutcome<RetainedState>, guestHasUserData, localAccess:
  DataOutcome<Boolean>)`; task8 adds the sign-out-pending input and `ErasePending`):

  | link | store | selection |
  | --- | --- | --- |
  | Google(X) | record for X, its dataset file exists | `OpenGoogle(X's dataset, Linked, offerMergeGuest = guestHasUserData && (no record holds a guest claim, or X's own claim is `Diverged`))` |
  | Google(X) | record for X, its file is gone | `GuestWithError(RetainedDatasetFileMissing(X's dataset))` |
  | Google(X) | no record for X (any records of other subjects) | `OpenGuest(offerAssociation = true)`; the association decides join or new (below) |
  | Guest | `last` names a record, setting true, its file exists | `OpenGoogle(last's dataset, SignedOut, offerMergeGuest = false)` |
  | Guest | `last` names a record, setting true, its file is gone | `GuestWithError(RetainedDatasetFileMissing(last's dataset))` |
  | Guest | any, setting false, or `last` null or not naming a record | `OpenGuest(false)` |
  | Guest | records, setting read failure | `GuestWithError(reason)` (only when a record could open: `last` names one) |
  | Undecided | any | `OpenGuest(false)` |
  | link read failure, or store read failure | | `GuestWithError` as today |

  Records of other subjects never open and **never block**: the stage-2 `Blocked` selection, its host screen
  (`BlockedMessage`), its strings (`dataset_blocked_*`) and its branch in `AssociationViewModel.offerTarget()` are
  removed (the view model is in this task's files for that reason). A merge offer never appears signed out. A claim
  (`Moved`/`Diverged`) that belongs to another account suppresses the offer: only the claimant, and only while its
  claim is `Diverged` (task7), is offered the merge.
- **A store that cannot be read locks every account's dataset** (one invalid field makes the whole document a
  failure, by design): the `GuestWithError` dialog for a store failure gets its own copy that says so and names the
  reset: "No pudimos leer las cuentas guardadas en este teléfono. Lo que registraste sigue ahí, pero no podemos
  abrirlo. Si sigue pasando, borra los datos de la app en Ajustes de Android (Ajustes → Apps → Tallybook →
  Almacenamiento → Borrar datos); eso también borra los datos de todas las cuentas y del modo invitado de este
  teléfono." plus Retry (strings in `dataset_strings.xml`, four locales, owned by this task). A debug-only repair
  (a debug Sync tools action that discards an unreadable document) is task11's.
- **Claim suppression in the association** (reachability starts with this task, so the rule starts with it): while any
  record holds a guest claim **of another account**, `DatasetAssociation.inspect` reports no offerable guest data
  (`guestCounts == null`), `createFromSeeds`/`join` skip the guest move and retain with no claim, and
  `mergeGuestInto` is refused for the linked account. D2's offer and `mergeGuestInto` always target the **linked
  account's** record. Task7 adds the explanation on top (there is no way for another account to take the claim).
- `StartupSources` carries the setting; `DatasetTransitions.select()` reads it only when the link is `Guest`, so a
  broken setting cannot block a linked device. `observeChanges` combines link, store **and** setting, so toggling
  the setting while signed out re-runs selection (on: opens the signed-out dataset; off: closes it and opens the
  guest). Every selection passes its access to `ensureOpen(dataset, access)` (task1: required parameter).
- **`last` (the last active pointer) mirrors the linked account while linked**: whenever selection runs with link
  `Google(X)`, `last` is set to `X` if X has a record and to `null` otherwise (one edit, only when it differs), and
  `retain` of the linked account's dataset also sets it (task2: a no-op `retain` rewrites `last` only when it
  differs). Signing out never changes it (it is written while linked, so a Profile sign-out that bypasses
  `DatasetTransitions.signOut()` is covered), hence the setting reopens exactly the account that was active, and an
  account linked **without** a dataset (declined or pending association) leaves `last` null, so signing out of it
  opens the guest and never a previous account's data. It never names an account without a record (task2
  invariant). With several accounts and the setting on, only `last`'s dataset ever opens signed out. A failed
  `setLastActive` is reported and **never fails or delays the open**.
- Target comparison includes access: `open == target` compares (dataset, access). Transition kind: a Google
  session open `Linked` whose target is the guest or the same dataset `SignedOut` is `SignOut`; `SignedOut` →
  `Linked`, or a switch from A's dataset to B's, is `Switch`.
- **`RetainedDatasetFileMissing` carries the dataset** (`RetainedDatasetFileMissing(dataset: Dataset.Google)` in
  `DataError`, so the selection and its dialog know which record): `forgetRetainedWithoutFile` (the `retrySelection`
  path) clears **exactly that record**, after re-reading the store and the file and checking that the file is still
  gone and the record is unmarked (task8: a marked record is refused). With several records it never guesses and
  never clears another subject's record. Authority `LocalErase` once task8 adds it.
- **Signing in as B while A's data is on the phone** is just a link change: `connectDrive` no longer consults the
  store. `AccountLinkRepositoryImpl` loses its `RetainedDatasetRepository` dependency, `retainedConflict` and the
  `GoogleAccessError.AnotherAccountRetained` value, its string (`google_access_error_*`), its mapping in
  `GoogleAccessErrorText` and its tests; a failed store read no longer rejects a link (selection reports it).
  After the link, selection opens B's record, or offers the association (join / new), and A's dataset is untouched,
  hidden and kept; when A signs in again selection opens A's dataset `Linked` and its coordinator publishes A's
  unsent changes (dirty dataset) like any reopen.
- Honors it before any token request: with link `Guest`, startup, foreground, connectivity and ON_STOP produce zero
  calls on `GoogleAccessClient` and `VerifiedDriveTokens`, whatever the SDK holds. A sign-out made while the
  Activity is stopped stores `guest` at once and the switch waits for the next foreground; the still-open `Linked`
  coordinator already rejects that state before any client call (`VerifiedDriveTokens.linkedAccount`) and the task
  asserts it. The setting is read inside `select()` under the transition lock.

## Tests

- `StartupSelectionTest`: the table, every row and both failure sources; records of other subjects present in
  every row (never opened, never blocking); `last` pointing at a record vs null vs a stale subject (invariant
  forbids; a store that violates it is a failure).
- `LocalAccessRepositoryTest`: default false, round trip, wrong type is a failure, unrelated device keys do not
  re-emit.
- `DatasetTransitionsTest` (real controller, test driver factory, fake client that fails on any call):
  - sign-out with the setting on opens `SignedOut` on `last`'s dataset (same file, rows intact, no coordinator);
    off: guest opens and the Google file is untouched; with two accounts the setting reopens only `last`;
  - the stored link is `guest` while the fake client reports a valid credential: selection ignores it, zero calls;
    cold start in each combination lands in the same state with zero client calls;
  - toggling the setting while signed out switches both ways; a write made signed out is in `sync_outbox` and
    survives;
  - **B links while A's data is on the phone**: with A's dataset holding unsent changes and a retained record for
    A, `connectDrive(B)` succeeds (guard gone), selection offers B's association, A's database file and outbox are byte-identical and A's parsed record is equal; B creates or joins; sign out, sign in as A: A's dataset opens `Linked`, the first
    cycle publishes A's unsent change files; B's dataset stays untouched and hidden;
  - sign-in as B with B's record already present opens B's local dataset and never lists Drive for a join;
  - the still-open linked coordinator with the stored link `guest` (Activity stopped) makes zero client calls;
  - sign-out followed at once by the setting turned off lands on the guest;
  - **`last` mirror**: setting on, A active (data) → link B with no record (A's `last` becomes null) → "Ahora no" on
    B's offer → B signs out → the **guest** opens, never A's dataset; B then associates (`retain` sets `last` = B) and
    signs out → B's dataset opens signed out; a no-op `retain` for an already-last subject writes nothing; a failing
    `setLastActive` still opens the dataset;
  - **file missing with two records**: A's file gone → `GuestWithError(RetainedDatasetFileMissing(A))`; Retry's forget
    clears only A's record (B's untouched), refuses a marked record and a record whose file reappeared;
  - **claim suppression**: A holds a claim; B links → no guest offer, B's `createFromSeeds`/`join` leave the guest
    untouched and retain B without a claim; `mergeGuestInto` refused for B; A linked with a `Diverged` claim →
    `offerMergeGuest` true; with a `Moved` claim → false;
  - the store-failure dialog shows the reset copy.
- Upgrade: a stage-2 device state (link guest, one record, no setting key) behaves as before (task2's migration
  gives `last` = that subject; the setting defaults off).
- `AccountLinkRepositoryTest`: the mismatch-guard tests are removed; `connectDrive` stores the link for any account
  and never reads the store.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
