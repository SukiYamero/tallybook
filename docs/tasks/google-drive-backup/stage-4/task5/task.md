# Stage 4 / Task 5 — `GuestErasure` (offline, confirmation only)

Blocks: task14. Blocked by: task3.

## Goal

The guest dataset and its local artifacts can be erased with no connectivity, no authentication and no
Drive call, leaving a fresh empty guest dataset open.

## Context

- Product rule: "Guest/local-only erasure can run offline after confirmation." The confirmation itself
  is UI (task14).
- What a guest's data leaves on the phone: `tallybook.db` with its sidecars (`movimiento` … rows, learned
  `correccion_frase` rules, `dataset_preference` primary currency), the newest CSV export
  (task3 `LocalArtifacts`), and ViewModel state of the open session (cleared with the session key).
  Not erased, by design: device preferences (theme, language, error-report switch), the installation
  node ID, the problem-report counter, the account link and every account's retained Google dataset, and Android's
  Auto Backup snapshot of the old guest file in Google's backup service (the next backup replaces it;
  copy must not promise otherwise). `guestPendingErase` is cleared on whichever record carries it (at most one, task2's invariant: the guest was
  moved into one specific account) because the guest copy it waited to erase is gone; other accounts' records
  and datasets are never touched.
- `AssociationStorage.delete`, `RetainedDatasetRepository.clearGuestPendingErase`.

## Behavior

- `core/data/dataset/GuestErasure.kt` (app-level, bound in `datasetModule`), `fun erase(): Deferred<Unit?>`
  through `DatasetTransitions.runTransition(EraseGuest)`:
  1. remember whether the guest session is the open one; if so `datasets.close()` (two-phase; completes
     at the next foreground when the Activity is stopped, so it is started only from the person's tap);
     an open Google session is **never** closed or reopened by a guest erase;
  2. `storage.delete(Dataset.Guest)` (sidecars first);
  3. `retained.clearGuestPendingErase(subject)` for the flagged record, if any (a failure throws → `Failed(EraseGuest)` with Retry; the file is
     already gone and the retry is safe);
  4. `artifacts.clearExports()` best effort (reported, never blocks);
  5. if step 1 closed the guest, `datasets.ensureOpen(Dataset.Guest, Linked)` bootstraps a fresh dataset (default
     cash cuenta, seeded categorías, the region default primary currency; the legacy DataStore currency
     key is already gone after its one-time seed, so it cannot resurrect the old value).
- Crash safety: killed after step 2 and before step 5, the next start opens the guest through
  selection, which creates and bootstraps it; killed before step 2 nothing changed. The post-erase
  guest-data read never recreates an unbootstrapped file (stage-2 review finding 3 stays fixed).
- No dependency on Drive, the network monitor, the account link or the Google client: the class takes none.
- Available whenever the guest dataset exists, including with a Google link and no retained record, and
  while a retained Google dataset is hidden behind the guest (setting off). Selection and offers are
  unaffected: after an erase `guestHasUserData` is false, so a pending merge offer disappears.

## Tests (androidHostTest, real controller and file-backed driver factory)

- Guest with movimientos, tags, a learned correction, a non-default primary currency and a CSV in the
  export cache → after erase: the open guest has only seeds (`hasUserData` false), region primary currency,
  cache empty, `guestPendingErase` false; the Google record and its file untouched; the link unchanged.
- Offline: built with fakes for network, client and remote that fail the test when touched.
- Open Google session (no guest open): the Google session stays open, same epoch.
- Killed at each step (checkpoint-style hook or driver failure injection after steps 1–4) then a restart
  (new controller over the same files): ends in an empty guest, never a stale row, never an unbootstrapped
  file; running `erase` again is safe.
- Step 3 failing → `Failed(EraseGuest)`, guest reopened, Retry completes; also with a test driver factory that
  copies the iOS factory's opened-flag semantics (task5): step 2 deleted the file, step 3 failed, the retry's
  second delete succeeds instead of throwing for an absent file.
- `guestPendingErase` true with the Google dataset not yet backed up: the guest copy is removed (the
  moved rows are complete in the Google dataset) and the later `GuestEraser` check is a no-op.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
