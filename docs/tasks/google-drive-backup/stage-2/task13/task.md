# Stage 2 / Task 13 — Association crash recovery

Blocks: stage-2 exit. Blocked by: task12. Parallel with task14 (disjoint files).

## Goal

A crash or failure at any association step ends, after the next start, in exactly one consistent
state with no data loss and no second dataset.

## Behavior

Startup recovery, run by the startup path (task11) before `StartupSelection` opens anything:

- `guestPendingErase` with a record → open the Google dataset; only if it bootstraps and its counts
  match the `backup_state` association journal, delete the guest database and clear the flag;
  otherwise keep the guest file and show the error state. Never delete the guest on a failed read.
- A `tallybook-<id>.db` that no record names: deleted only if its `backup_state.association` is
  `building`; with `ready` (or unreadable) it is kept and reported. Sidecars are deleted before the
  main file (stage-1/task7).
- A record whose file is missing → `GuestWithError` (task11), never a silent new dataset.

Tests: failure injection after each association step 1–6 (task12) followed by a simulated restart
(reopen every store and driver), asserting the resulting state, the row counts and that exactly one
dataset holds the user's data; the orphan-file table (`building`, `ready`, unreadable); a missing
file for an existing record.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: kill the app during the move (after the progress UI appears) and reopen → one dataset with the
data.
