# Stage 4 / Task 6 — Local-access setting, multi-account startup selection, explicit signed-out state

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
  | Google(X) | record for X | `OpenGoogle(X's dataset, Linked, offerMergeGuest = guestHasUserData && no record is flagged)` |
  | Google(X) | no record for X (any records of other subjects) | `OpenGuest(offerAssociation = true)`; the association decides join or new (below) |
  | Guest | `last` names a record, setting true | `OpenGoogle(last's dataset, SignedOut, offerMergeGuest = false)` |
  | Guest | any, setting false, or `last` null or not naming a record | `OpenGuest(false)` |
  | Guest | records, setting read failure | `GuestWithError(reason)` (only when a record could open: `last` names one) |
  | Undecided | any | `OpenGuest(false)` |
  | link read failure, or store read failure | | `GuestWithError` as today |

  Records of other subjects never open and **never block**: the stage-2 `Blocked` selection, its host screen
  (`BlockedMessage`) and strings (`dataset_blocked_*`) are removed. A merge offer never appears signed out.
- `StartupSources` carries the setting; `DatasetTransitions.select()` reads it only when the link is `Guest`, so a
  broken setting cannot block a linked device. `observeChanges` combines link, store **and** setting, so toggling
  the setting while signed out re-runs selection (on: opens the signed-out dataset; off: closes it and opens the
  guest). Every selection passes its access to `ensureOpen(dataset, access)` (task1: required parameter).
- **`last` (the last active pointer)**: written when a Google dataset opens `Linked` (`applySelection`, only if it
  differs from the stored value; one edit) and by `retain`; cleared with its record. Signing out never changes it,
  so the setting reopens the account that was active. It does not name an account that has no record
  (task2 invariant). With several accounts and the setting on, only `last`'s dataset ever opens signed out.
- Target comparison includes access: `open == target` compares (dataset, access). Transition kind: a Google
  session open `Linked` whose target is the guest or the same dataset `SignedOut` is `SignOut`; `SignedOut` →
  `Linked`, or a switch from A's dataset to B's, is `Switch`.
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
    A, `connectDrive(B)` succeeds (guard gone), selection offers B's association, A's database file, record and
    outbox are byte-identical; B creates or joins; sign out, sign in as A: A's dataset opens `Linked`, the first
    cycle publishes A's unsent change files; B's dataset stays untouched and hidden;
  - sign-in as B with B's record already present opens B's local dataset and never lists Drive for a join;
  - the still-open linked coordinator with the stored link `guest` (Activity stopped) makes zero client calls;
  - sign-out followed at once by the setting turned off lands on the guest.
- Upgrade: a stage-2 device state (link guest, one record, no setting key) behaves as before (task2's migration
  gives `last` = that subject; the setting defaults off).
- `AccountLinkRepositoryTest`: the mismatch-guard tests are removed; `connectDrive` stores the link for any account
  and never reads the store.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
