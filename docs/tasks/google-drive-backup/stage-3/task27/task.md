# Stage 3 / Task 27 — Directed multi-device scenarios

Blocks: stage-3 exit. Blocked by: task4, task5, task16, task18, task19, task21, task24, task25.

## Goal

The situations the protocol must survive, written as named, deterministic, readable scenarios on the
multi-device harness — chiefly the ones a random generator may not hit on demand — each asserting the
invariants of task25 plus its own expectation. The case the parent review asked for (a change another
device uploads between this device's listing and its cleanup) is in this list, in the simulation, not only
in unit tests.

## Context

- Harness and invariants: [task23](../task23/task.md), [task24](../task24/task.md) (gates with an exact
  `nth`, `onCall`), [task25](../task25/task.md) (`WorldInvariants`, reused; this task adds scenarios in its
  own files and may add assertions only there).
- Rules: [tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules); boundary matrix rows of the README.

## Behavior

`DirectedWorldScenarios.kt` + `DirectedWorldTest.kt` (androidHostTest), fixed virtual times, fixed dataset
IDs, no randomness; each scenario prints its log on failure. "The nth hit" always means the nth time that
device reaches the checkpoint **after the gate is armed** (task24).

1. **Change between listing and cleanup** — device A is gated at the **1st** `AfterAcknowledge` after
   arming at the start of its compaction cycle, where the first acknowledgement is the compaction base
   (acknowledged, cleanup not started); device B edits and uploads change `F`; A is released. Assert: Drive
   still holds `F`; A deleted exactly its plan's set (every delete passes the provenance and content checks
   of invariant 3); the next cycle of A and of B apply `F`; `F` disappears only after a later compaction
   whose manifest names it; hashes equal. Repeat with the hold at (a) A's `AfterAcknowledge` of the
   *publish* that precedes the compaction (arm so that it is the 1st hit; the compaction's own is the 2nd),
   (b) the compaction base's `AfterCreate`, (c) the first `AfterCleanupDelete` (mid-cleanup), (d) a cleanup
   set containing a file B has already deleted (404 = done), and with `onCall` (e) `F` created before A's 1st
   `download` of the fold, (f) `F` created before the 1st `metadata` re-read of the cleanup.
2. **Two devices compact at once** — both gated at the compaction base's 1st `AfterStage`, both released:
   two current bases, each deleting its own manifest (overlap tolerated, 404 = done), a third cycle folds
   both, one current base remains with its protection; invariants hold in both release orders.
3. **Association race (P2)** — A and B inspect an empty Drive and both create a dataset (A gated at
   association step 5, B finishes); both publish; the loser (higher ID) converges on its next foreground,
   publishes, compacts, and the former dataset's files are deleted only after the winner's verified base
   holds them (invariant 3, including the content check on `X` files); both devices hold the union; run
   **with each device holding the lower ID in turn**; with three devices the lowest wins and the other two
   converge; a device killed at each of steps 21–27 recovers; a winner that applied the loser's base
   absorbs and deletes the `X` files only through a verified fold.
4. **Offline device returns** — C goes offline holding an unpublished edit; A and B edit and compact three
   times (deleting every file C ever applied); C returns: applies the current base and changes, its edit is
   merged by LWW (wins or loses by stamp), no row lost, hashes equal.
5. **Clock skew** — A +9 min and B −9 min edit the same row concurrently: the higher stamp wins on both and
   the result is the same after any order of uploads; A at +12 min is blocked (`CheckDate`) and publishes
   nothing; its edits made meanwhile are restamped after the clock is fixed and still beat the version B
   published; no stamp more than 10 minutes ahead is ever in Drive (the write log re-logs the restamped
   rows).
6. **Poisoned file** — a change stamped thirty minutes ahead (above `StampBound.RECEIVE_TOLERANCE`, written by the
   harness as a foreign node) is quarantined `FutureStamp` by every device; no clock jumps (the next edit's
   stamp is within the tolerance of Google's time); compaction is blocked while it is listed and nothing
   deletes it; Back up now re-fetches it and it stays quarantined; **once virtual time passes `stamp −
   tolerance` (about fifteen minutes later) the next foreground cycle releases and applies it with no user action** — also when the
   poisoned file is a *base* (no `choice_required` pause at any point, the other files apply meanwhile); one just inside the
   tolerance applies at once. Invariants merge only non-quarantined, non-declined files and skip the poison
   file in the stamp bound (task25).
7. **Rejoin** — B erases its Google data locally (D3) and rejoins: it downloads its own earlier files,
   publishes nothing for them, its clock is above its earlier stamps, hashes equal.
8. **Repairs** — one scenario per repair with two devices: cuenta deleted on A while B adds a movimiento and
   a transferencia; custom categoría deleted on A while B uses it and creates a budget on it; tag deleted on
   A while B links it; the same budget created on both; the last two cuentas each archived or deleted on one
   device. Both devices converge to the same repaired rows and invariant 6 holds; plus a join whose guest
   brings a duplicate budget, repaired before the session opens.
9. **Occurrence confirmed on two devices** — both confirm the same occurrence offline; after sync there is
   one movimiento; Saltar on one and Pagado on the other leaves the Pagado's movimiento.
10. **Unreadable and newer files** — an unreadable base (created through the raw transport path of task17 in
    the harness) pauses both devices with `choice_required` (no publish, compaction or delete); a newer-format
    file pauses with `update_required` and nothing is deleted over it; removing the offending file and a
    foreground resumes.
11. **Whole-copy choice** — with the unreadable base of scenario 10, device A takes "Keep this phone's copy"
    (declined file, first base published if it was the only base, compaction not blocked) and device B takes
    "Use Drive's copy" (protected file exists, rows replaced by the readable fold, epoch bumped); a declined
    base that claims to supersede `b1` leaves `b1` current in the listing, the fold and the plan; both end
    with the same hash and the unreadable file still on Drive.
12. **Kill matrix over two devices** — one fixed two-device flow (join, concurrent edits, compaction on one,
    upload on the other) killed once on each device at every checkpoint (`AfterStage` … `AfterCleanupDelete`,
    `AfterApplyFetch`, `AfterApply`, association 11–17 and 21–27): each run converges with no unproven delete
    and no lost write.
13. **Old-installation guest rows** — a joining device whose guest rows carry an unrelated node stamp (an Auto
    Backup restore) publishes them in its first change file, its guest is erased only after that file is
    acknowledged, and the other device receives them.

## Checks

Full host suite (this class runs in under a minute), detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`. No device; the device equivalents are the stage exit.

## As built

- Files (`androidHostTest/.../sync/simulation/`): `Directed*Test.kt` per theme (`World` = scenario 1, `Compaction` =
  2 and the superseded verified base, `Race` = 3, `Devices` = 4, 5, 7 and 9, `Repair` = 8, `Choice` = 10 and 11,
  `Poison` = 6, `KillMatrix` = 12, `Guest` = 13) over `Directed*Scenarios.kt` fixtures (`Scene`: every edit goes
  through the `WriteLog`, `check()` runs `WorldInvariants`). Scenario 1 also has a replay test (log, Drive
  history and hashes repeat).
- `nth` is 1-based and counts hits after arming, in any process incarnation; a scenario arms right before the
  cycle under test. Compaction windows start from a device holding three own uploads that lowers its thresholds
  at the start of the cycle: with nothing to publish the 1st `AfterAcknowledge` is the compaction base's, with an
  edit waiting it is the publish that precedes it. Every hold asserts where the cycle is (what Drive holds).
  A change uploaded after that publish is in the compaction's re-listing unapplied, so the compaction waits one
  cycle; it is then not watched as a window, and the next compaction names it legitimately.
- The compaction thresholds of the scenarios use a large `minBytes`: the bytes rule (`minBytes` 1) would make any
  change due and hide the count rule.
- Poison files: the debug `PoisonFiles` runs over the device's own drive access (a seeded `Random`, new optional
  constructor parameter) and the fake Drive gained `View.createRaw` plus the production classification of files
  it cannot read as typed (a newer format or a missing property listed as unrecognized or unreadable). The
  harness binds a file-backed `ProtectedCopyStore` per device. "Delete poison files" is a delete no manifest
  covers, so the scenarios run `check()` first and then assert that the only violations left are those removals.
- Stamp bound (`WorldInvariants`, invariant 5): per created file, a stamp of the publishing device's own node is at
  most 10 minutes ahead of Google's time at the upload, with no allowance; a stamp of another node (received, then
  folded or republished) may be up to `StampBound.RECEIVE_TOLERANCE` ahead. A device never holds a row beyond the
  receive bound, and a marked poison file still beyond it is neither applied nor folded. So compaction no longer has
  to be kept off after a release: `a compaction folding a released row at the edge of the receive bound passes`
  folds a row 12-15 minutes ahead, and `WorldInvariantsTest` damages a world with an own stamp 11 minutes ahead.
  A final compaction on a device that applied such a stamp still needs Google's time to pass it first (it writes a
  row, which the device may only publish within the publish tolerance of the stamp).
- "The unreadable base was the only base" before the first base was published is one scenario; the other is a first
  base lost on Drive (`FakeDrive.lose`) behind an unreadable base. The listing rules put the unreadable base before
  the missing-bases check: both devices ask for the choice and never probe the lost base. Keeping a phone declines the
  unreadable file, two cycles of 404s on the lost base then pause it with Backups missing, and "back up again"
  publishes a new first base the other device receives after its own choice. With no readable file left on Drive,
  `useDriveCopy` is refused (`DriveUnreadable`) and nothing changes.
- Stale confirms are accepted: a device whose template is behind confirms an occurrence another already confirmed,
  and under last-writer-wins its template write moves the schedule back (the later occurrence shows pending again;
  confirming it is an `AlreadyConfirmed` that only advances the template). The random worlds generate them
  (`WorldFacts.staleConfirms`), and invariant 7 keeps one live movimiento per occurrence, no lost confirmed
  occurrence and one template value on every device, without requiring the template to sit past every confirmed
  occurrence. `a stale offline confirm moves the template back without duplicating an occurrence` pins it: the
  offline device's confirm is `Done` (it cannot see the movimiento yet) and both devices derive the same ID, so the
  rows merge into one.
