# Stage 4 / Task 7 — Recovery, guest claim and association rules with several accounts

Blocks: task8. Blocked by: task2, task6.

## Goal

The stage-2/3 rules that assumed one retained dataset are rewritten for several: recovery never mistakes
another account's dataset for an orphan, the guest's moved data is claimed by exactly one account at a time, and
the association (join or new) and the guest offer target the account that is signing in.

## Context

- `DatasetRecovery` (stage-2 task24, stage-3 tasks 2, 12, 15): deletes an abandoned `building` file no record
  names, reports kept orphans once (`OrphanReportLedger`), deletes a `convergedFrom` leftover, then runs
  `GuestEraser`. `GuestEraser`/`GuestEraseTrigger` delete the guest file once the record's dataset backs it up.
  `DatasetAssociation` (`inspect`, `createFromSeeds`, `move`, `mergeGuestInto`, stage-3 `join`),
  `AssociationInspector`, `AssociationViewModel.offerTarget()`. Task2 gave them the per-subject API; this task
  changes their rules.
- **The guest is claimed by at most one account.** `guestPendingErase` means "the guest's rows were moved into this
  account's dataset and the guest file waits for that dataset's first verified, empty-outbox base". While any
  record carries it, the guest file holds that account's rows (stage 2 keeps it visible as the guest copy). If
  another account B then linked and were offered "move my guest data", A's rows would be duplicated into B; and if
  the guest were erased on B's evidence, A's unbacked rows could be lost. So: task2's invariant (at most one
  flagged record) is enforced, and a flagged record **claims the guest**.

## Behavior

- **Which record the guest offers target.** Both guest offers target the **record of the subject whose link is
  active**: the D2 move/offer (`inspect` → `Offer`, `move`) creates a new dataset for the linked subject only when
  that subject has **no** record; `mergeGuestInto` (guest data created after a sign-out, same account signs in)
  merges into the linked subject's own record's dataset. Neither ever targets another account's dataset. Both are
  **suppressed while any record, of any subject, is flagged** (the guest is claimed): `inspect` reports the guest
  as having no offerable data (`guestCounts == null`), `createFromSeeds`/`join` skip the guest move and retain with
  `guestPendingErase = false`, `mergeGuestInto` is not offered, and `selectStartup`'s `offerMergeGuest` is already
  false (task6). Why suppress rather than ask: the person can finish the claim by signing in as the flagged account
  (its first verified base erases the guest, clearing the claim); until then B simply starts from its own local
  dataset, its Drive dataset or an empty one.
- **Association order for the signed-in account without a record** (unchanged in substance, now explicit): stage-3
  `inspect` → `Join(datasetId, …)` when the account's Drive holds a dataset (the guest offer folded into the join
  as stage 3 specifies, unless claimed), `SeedsOnly`/`Offer` when Drive is empty, `UpdateRequired`/`Unreadable`
  otherwise. B's local dataset, when it exists, was already chosen by selection (task6).
- **Flag invariant at the writes**: `retain(..., guestPendingErase = true)` and `markGuestPendingErase` fail with the
  typed `RetainedDatasetConflict` when another record is flagged (task2); `DatasetAssociation` checks the claim
  first so the failure never surfaces to the person.
- **`DatasetRecovery`** per record, any subject:
  1. an orphan is a `tallybook-<id>.db` whose ID **no record of any subject names**, neither as `dataset` nor as
     `convergedFrom`; every recorded dataset counts as named, so another account's database is never discarded,
     reported as an orphan, or touched. The `building` abandoned-file rule is unchanged for true orphans (guest file
     exists, `sync_state` building, no verified base, nothing staged — stage-3's relaxed rule);
  2. `convergedFrom` leftovers are processed for **every** record (delete the file sidecars first, then
     `clearConvergedFrom(subject)`), never for an ID equal to that record's own dataset;
  3. a failed read of the store deletes nothing;
  4. the report-once ledger (stage-3 task2) keys on the orphan's ID as before; a recorded dataset is never in it.
- **`GuestEraser`/`GuestEraseTrigger`** act on the **flagged** record only (at most one): `eraseIfBackedUp` evaluates
  that record's dataset (`backsUp`, `guestHoldsMoreThan`) and clears that record's flag; with no flagged record it
  is a no-op and never takes the transition lock. `hasPendingErase()` = some record is flagged. A flagged record
  whose account is not the linked one still waits (its dataset is hidden; its evidence is read through a private
  driver as stage 2 does), so a hidden account whose first base verified earlier erases the guest at the next
  start.
- `AssociationViewModel.offerTarget()` maps the selections of task6 (no variant for another subject).

## Tests

- Recovery: with records A (`dataset = a1`, `convergedFrom = a0`) and B (`b1`), files `a0`, `a1`, `b1` and an
  unrecorded building file `x`: only `x` is deleted (by the stage-3 rule) and only `a0` is deleted as a leftover;
  `a1` and `b1` are never reported or touched; a failing store read deletes nothing; B's `convergedFrom` leftover
  is cleaned independently of A's.
- Guest claim: A flagged; B links (no record) → no offer, `inspect` reports no guest data, `createFromSeeds`/`join`
  retain B with `guestPendingErase = false`, the guest file untouched; A signs in and its first verified base
  erases the guest and clears A's flag; then a **new** B-type association offers the guest again only if the guest
  holds data of its own.
- `GuestEraser`: with A flagged and B's dataset also present, only A's evidence is used; B's flag is never set; a
  diverged guest for A keeps the guest and clears A's flag (stage-2 behavior); no flagged record → no lock, no read.
- `mergeGuestInto` targets the linked subject's record and is refused (not offered) when another record is flagged.
- Single-account behavior of every stage-2/3 association, join, convergence and recovery test is unchanged.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
