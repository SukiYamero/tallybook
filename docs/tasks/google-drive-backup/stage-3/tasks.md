# Stage 3 — Multi-device sync

Gated: detailed `taskN/task.md` files are written before this stage executes (same granularity as
stage 2), because their interfaces build on what stage 2 proves on the device. Architecture:
[README](../README.md#architecture), especially [Merge](../README.md#merge),
[Compaction and cleanup](../README.md#compaction-and-cleanup) and [Sync cycle](../README.md#sync-cycle).

Planned tasks (each one boundary with its own tests):

- **`ChangeClock.observe(stamp, bound)`** — HLC receive: advance to a merged stamp before the merge
  commits, never beyond Google's time + 24 h; a file holding a stamp beyond that bound is quarantined
  (not applied, not deleted, reported). Tests: a local write after a merge is stamped above every
  merged row; a poisoned file cannot drag the clock forward.
- **Apply files** — replaces stage 2's `NotYetMergeable` pause: download each unapplied file of this
  dataset (current bases first, then uncovered changes; never the protection base), verify `sha256`,
  decode, and merge them in one write transaction (`SyncMerge` per aggregate, root upsert, child set
  replaced), `observe` first, then the repairs, drop outbox keys whose row now carries another node's
  stamp, record the files (and base manifests) as applied. A 404 re-lists. An unreadable change file
  is quarantined and blocks compaction; an unreadable base pauses. Tests: interleaving with local
  writes; a local unpublished edit that loses is not published; screens observe one change.
- **Merge repairs** — in the same transaction, the repairs of the README (cuenta revived archived,
  custom categoría used by a movimiento or presupuesto revived hidden, links to a tombstoned etiqueta
  removed, duplicate presupuesto keeps the higher stamp, last active cuenta unarchived), each a pure
  function of the merged rows plus a stamped write; tests that two devices repairing concurrently
  converge, and the incomplete-view limit documented in the README.
- **Duplicate tolerance** — uniqueness lookups (`findDuplicate` and friends) tolerate several matches
  (first by ID); an edit that keeps the name skips the duplicate check; every read that assumed one
  live budget per `(categoria, moneda)` picks the higher-stamped one; creation still refuses a
  duplicate.
- **Deterministic occurrence IDs** — Pagado creates the movimiento with an ID derived from
  `(recurrencia_id, fecha_ancla, occurrence date)`; confirming an occurrence whose movimiento is live
  only advances the template; a tombstone with that ID is revived; Undo unchanged. Business logic
  updated in [Recurrentes](../../../business-logic.md#recurrentes) in the same task.
- **Cuenta currency and type lock (pending decision P1)** — in a Google dataset a cuenta's currency
  and type cannot change once it exists; the edit form disables them with the reason; a repository
  test refuses the change. Business logic updated in the same task. Must land before the join task.
- **Join an existing dataset** — association that finds this account's dataset: adopt its
  `DatasetId`, create the local dataset, apply every file (including this device's own earlier files:
  the applied set belongs to the database, so a rejoin with a new database downloads them again), then
  move the guest's rows in with `restampForSync` + `mergeIn` (D2 move semantics: guest emptied after
  the next verified base) and publish them as a change file. Replaces task22's `BackupsFound` stop.
- **Dataset convergence (pending decision P2)** — two datasets created by an association race: the
  lower `DatasetId` wins; the other device adopts it, merges its rows in and publishes them; its former
  dataset's files are deleted only after its rows are verified in the winner's next base. Simulation
  scenario with two devices associating at once.
- **Concurrent compaction** — two current bases folded by the next plan; a protection base per current
  base; cleanup sets stay disjoint; simulation scenarios with two compacting devices.
- **Multi-device simulation** — stage-2 harness with two and three devices, concurrent edits and
  deletions, offline devices that return after compactions, clock skew within the tolerance, kills at
  every step; invariants: every device converges to the same canonical hash, no row lost beyond
  last-writer-wins, no deleted file outside a verified manifest.
- **Exceptional whole-copy choice** — unreadable bases or files of a different owner (and, if P2 is
  rejected, another dataset's files): preview (account, capture date, source device, counts,
  currencies), choose the complete copy to keep, protect the other (a local artifact for this device's
  copy; Drive files of the losing dataset are kept, never deleted by the choice), then `replaceWith` +
  epoch bump + `ChangeClock.prepare`.
- **Update required** — the status and the Play Store hint for a file of a newer format.
- **Exit** — Xiaomi and an Android tablet linked to the same account: join, concurrent edits and
  deletions on both, offline edits merged after reconnect, a compaction on one while the other
  uploads; both show the same data (IDs, amounts, dates, categories, cuentas, primary currency,
  balances) and the same canonical hash in the task26 debug readout.
