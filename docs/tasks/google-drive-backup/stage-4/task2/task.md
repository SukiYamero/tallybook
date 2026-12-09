# Stage 4 / Task 2 — Local-access setting, startup selection and the explicit signed-out state

Blocks: task7, task13. Blocked by: task1.

## Goal

After an explicit sign-out the device either keeps the retained Google dataset open and editable with
backup stopped (setting on) or hides it behind the guest dataset (setting off, the default and
today's behavior). The decision comes from persisted state alone: startup never asks the Google SDK
whether a credential exists and makes no token request before it.

## Context

- Product rule (Access, association and backup): "A Google-account setting controls local access after
  explicit sign-out. When enabled, the same retained account dataset remains locally readable and
  editable without login. Backup requires signing in again to the same account. When disabled,
  Google-owned data stays inaccessible until authentication; entering guest mode opens separate local
  data."
- Today `AccountLinkRepositoryImpl.signOut()` calls `client.signOut()` (its failure is tolerated:
  "the stored link is what the app honors") and then stores mode `guest`; that stored mode is the
  explicit signed-out state. Decision: keep it as the single source, and make "not signed in" mean
  *link is not `Google`* in every decision, never "the SDK has no credential". No new `AccountLink`
  variant: the pair (link is `Guest`, a retained record exists) is the signed-out state, and the
  setting decides what opens. `Undecided` (first launch) with a record never opens the dataset
  (onboarding shows).
- `StartupSelection`/`selectStartup` (stage-2 task20), `DatasetTransitions` (task21), device DataStore
  (`PreferencesFile.DEVICE`).

## Behavior

- `core/data/auth/LocalAccessRepository.kt`: `val enabled: Flow<DataOutcome<Boolean>>` and
  `suspend fun set(enabled: Boolean): DataOutcome<Unit>`; Impl over the device DataStore, key
  `local_access_after_sign_out`. An absent key is `false`; a wrongly typed raw value is a
  `DataOutcome.Failure` (same raw-value pattern as `RetainedDatasetRepositoryImpl`); a read failure is a
  failure, never `false`. Operation keys `LOCAL_ACCESS_OBSERVE` / `LOCAL_ACCESS_SET` (registry lines).
  Device-scoped (the product has one retained dataset), not part of the dataset: it survives erasing it.
- `StartupSelection.OpenGoogle` gains `access: DatasetAccess`; `selectStartup(link, retained,
  guestHasUserData, localAccess: DataOutcome<Boolean>)`:

  | link | record | setting | selection |
  | --- | --- | --- | --- |
  | Google(s) | of s | any (not read) | `OpenGoogle(Linked, offerMergeGuest)` as today |
  | Google(s) | of another subject | any | `Blocked` as today |
  | Google | none | any | `OpenGuest(offerAssociation = true)` |
  | Guest | present | true | `OpenGoogle(SignedOut, offerMergeGuest = false)` |
  | Guest | present | false | `OpenGuest(false)` |
  | Guest | present | read failure | `GuestWithError(reason)`; nothing opens, nothing is erased |
  | Guest | none | any | `OpenGuest(false)` |
  | Undecided | any | any | `OpenGuest(false)` |
  | read failure of link or record | | | `GuestWithError` as today |

  A merge offer never appears signed out (no account to merge into).
- Every selection passes its access to `ensureOpen(dataset, access)` (task1: required parameter), including
  the retry and the rollback paths.
- `StartupSources` carries the `LocalAccessRepository`; `DatasetTransitions.select()` reads it only
  when the link is `Guest` and a record exists (otherwise no read, so a broken setting cannot block a
  linked device). `observeChanges` combines link, record **and** setting, so toggling the setting while
  signed out re-runs selection (on: opens the signed-out dataset; off: closes it and opens the guest).
- Target comparison includes access: `open == target` compares (dataset, access). Opening goes through
  `ensureOpen(dataset, access)`. Transition kind: a Google session that is open `Linked` and whose
  target is the guest or the same dataset `SignedOut` is `SignOut`; `SignedOut` → `Linked` is `Switch`.
- Honors it before any token request: with link `Guest`, startup, foreground, connectivity and ON_STOP
  produce zero calls on `GoogleAccessClient` and `VerifiedDriveTokens`, whatever the SDK holds.
  `AccountLinkRepositoryImpl.signOut()` keeps storing `guest` when `client.signOut()` fails; a failed
  DataStore write keeps the link and surfaces the error (existing behavior, tested here).
- The foreground gate leaves a window: a sign-out made while the Activity is stopped stores `guest` at once,
  but the switch waits for the next foreground, so for that time a still-open `Linked` session has a
  stored link that is not `Google`. Its coordinator already rejects that state before any client call
  (`VerifiedDriveTokens.linkedAccount`); the task asserts it. The setting is read inside `select()` under
  the transition lock, so a toggle racing a sign-out resolves by whichever the lock sees last.
- Signing in again with the same account: `connectDrive` stores the link, selection becomes
  `OpenGoogle(Linked)`, the session reopens with its coordinator and the dirty dataset (edits made
  signed out are in the outbox) publishes.

## Tests

- `StartupSelectionTest`: the table above, every row and both failure sources, including: a setting read
  failure with a Google link does not matter; with a guest link and a record it gives `GuestWithError`.
- `LocalAccessRepositoryTest`: default false, round trip, wrong type is a failure, unrelated device keys
  do not re-emit.
- `DatasetTransitionsTest` (real controller, test driver factory, fake client that fails on any call):
  - sign-out with the setting on: the session re-keys to `SignedOut`, same file, rows intact, no
    coordinator, `SignOut` working state shown; with the setting off: guest opens and the Google file is
    untouched;
  - the stored link is `guest` while the fake client still reports a valid credential: selection
    ignores the credential and the client is never called;
  - cold start (new controller over the same files) in each of the four combinations lands in the same
    state with zero client calls;
  - toggling the setting while signed out switches in both directions; a write made signed out is in
    `sync_outbox` and survives;
  - sign-in with the same account reopens `Linked` and the first cycle publishes the signed-out edit (use
    the stage-2 `SimDevice`/fake Drive); sign-in with another account is not handled here (task8 and task15);
  - a switch requested while the Activity is stopped completes at the next foreground (existing gate), and
    in the meantime the still-open linked coordinator makes zero client calls with the stored link `guest`;
  - sign-out followed at once by the setting turned off lands on the guest, not on a stale signed-out
    session.
- Upgrade: a stage-2 device state (link guest, record, no setting key) behaves exactly as before.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
