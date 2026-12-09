# Stage 3 / Task 10 — Merge repairs

Blocks: task11, task14, task19. Blocked by: stage 2.

## Goal

When two devices together break a rule that each enforces alone, the apply transaction turns the
merged deletion into the alternative the local rules offer. Each repair is a pure function of the
merged rows plus a stamped write, so devices that repair concurrently converge.

## Context

- [README — Merge](../../README.md#merge) (repairs, accepted outcomes, the incomplete-view limit) and
  the boundary matrix rows "Cuenta deleted on A while B adds a movimiento", "Custom categoría
  deleted on A while B uses it", "Tag deleted on A while B links it", "Budget … created on both".
  The local rules: a cuenta referenced by a live movimiento or transferencia is archived, not deleted;
  a custom categoría in use is hidden, not deleted; deleting a tag unlinks it; one live budget per
  `(categoria, moneda)`; at least one non-archived cuenta.
- Repairs run inside the apply transaction (task9 passes `repairs(database, clock)`); they write with
  `clock.next()` after `observe`, so their stamps are above everything merged.

## Behavior

- `core/data/sync/RepairRules.kt` (pure) and `core/data/sync/SyncRepairs.kt` (reads with small
  queries in a new `SyncRepair.sq`, writes through the raw upserts). `SyncRepairs.run(database, clock):
  Int` returns the number of rows it rewrote and is the function bound for task9's `repairs`.
- Rules, in this order. Rules 1–4 are decided from the rows as the merge left them; rule 5 from the
  cuentas as rule 1 would leave them, computed in memory, so the whole repair is a pure function of
  the pre-repair rows and every device reaches the same content:
  1. **Cuenta revived archived**: every tombstoned cuenta referenced by a live movimiento
     (`cuenta_id`) or a live transferencia (`cuenta_origen_id`, `cuenta_destino_id`) gets `deleted_at =
     NULL`, `archivada = 1`, a new stamp; its fields stay as the tombstone kept them.
  2. **Custom categoría revived hidden**: a tombstoned categoría with `origen = 'usuario'` referenced by
     a live movimiento or a live presupuesto gets `deleted_at = NULL`, `oculta = 1`, a new stamp. (A
     live recurrencia referencing a deleted cuenta or categoría is already a valid state and is left
     alone.)
  3. **Links to a tombstoned etiqueta removed**: the child rows of every live movimiento and live
     recurrencia pointing at a tombstoned etiqueta are deleted and the root's stamp is bumped (the
     aggregate is rewritten whole).
  4. **Duplicate presupuesto**: among live presupuestos with the same `(categoria_id, moneda)` the one
     with the highest stamp stays; the others become tombstones (`deleted_at = updated_at = new
     stamp`).
  5. **Last active cuenta**: if no live cuenta would be non-archived once rule 1 is applied: when live archived cuentas exist, the one with the
     highest stamp is unarchived; when no cuenta is live at all, the tombstoned one with the highest
     stamp is revived active. The second case is not in the README (two devices each deleted a
     different cuenta while the other was the last non-archived); it keeps the app's invariant of
     at least one usable cuenta.
  Ties are impossible (stamps carry the node); where stamps are compared the larger string wins.
- Convergence: two devices running the same rules over the same pre-repair rows write the same
  content with different stamps; whichever stamp is higher wins and the content is equal, so their
  hashes converge (cover with a test that merges two devices' repaired outputs). The README's limit
  is documented in the KDoc: repairs see what has been applied so far, so a file hidden by listing lag
  can make a repair revive a row a later file would have left deleted; the next deletion settles it.
- A rule that finds nothing writes nothing (no stamp consumed); `run` with nothing wrong returns 0
  and leaves every `updated_at` as it was. The repairs never touch `SEED` system rows.
- Each repaired aggregate's root stamp is higher than every merged row; the repairs' own keys stay in
  the outbox and publish as a change file in the same cycle (task13 orders publish before compaction).
- **When they run**: once per apply step, in the transaction of the last batch (task9/task11); and, through
  `SyncLocalStore.runRepairs`, after the guest or former-dataset rows of a join, a convergence or
  `mergeGuestInto` are merged in (tasks 14 and 19) — those rows can bring a duplicate budget or a deleted
  cuenta that the dataset's own rows reference. A repair's rewrite carries a newer stamp and therefore beats
  an older concurrent edit of the same row; this is deliberate and is stated in the KDoc.
- Registry: `DataOperation.SYNC_REPAIR` (write) — line for the orchestrator.

Tests (file-backed, rows inserted through the raw writers to build the post-merge state): one fixture
per boundary-matrix row (including a cuenta deleted on A while B adds a movimiento **and** a
transferencia, and the balance of the revived cuenta unchanged); the none-live case of rule 5 and the
all-archived case; two devices repairing the same state concurrently → merge of both outputs hashes
equal to either; rules not interfering (a categoría revived by rule 2 does not change rule 4's
choice); idempotence (a second `run` writes nothing); a recurrencia referencing a tombstoned cuenta
is left alone; the revived rows are in the outbox with the clock's node; no repair on the guest
dataset path; a duplicate presupuesto (same `(categoria, moneda)`) arriving through `runRepairs` is resolved,
and repairs run once at the end of a multi-batch apply, not after each batch (a budget pair split across
batches is not tombstoned wrongly).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change (nothing calls `run` yet).
