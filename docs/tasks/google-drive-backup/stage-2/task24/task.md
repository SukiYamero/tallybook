# Stage 2 / Task 24 — Association crash recovery

Blocks: task25. Blocked by: task21, task22.

## Goal

A crash or failure at any association step ends, after the next start, in exactly one consistent
state with no data loss and no second dataset.

## Behavior

Startup recovery, run by `DatasetTransitions.start()` (task21) before `StartupSelection` opens
anything, and again after each verified upload while `guestPendingErase` is set:

- `guestPendingErase` with a record → open the Google dataset; delete the guest database and clear
  the flag only when it bootstraps, its `sync_state.association` is `ready` and it has a verified
  base; otherwise keep the guest file (hidden: the Google dataset is the open one). Never delete the
  guest on a failed read.
- A `tallybook-<id>.db` that no record names: deleted only if its `sync_state.association` is
  `building`; with `ready` (or unreadable) it is kept and reported. Sidecars are deleted before the
  main file (stage-1/task7).
- A record whose file is missing → `GuestWithError` (task20), never a silent new dataset.

Tests: failure injection after each association step 1–6 (task22), using its `SyncCheckpoints`, followed by a simulated restart
(reopen every store and driver), asserting the resulting state, the row counts and that exactly one
dataset holds the user's data; the orphan-file table (`building`, `ready`, unreadable); a missing
file for an existing record.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: kill the app during the move (after the progress UI appears) and reopen → one dataset with the
data.
