# Stage 3 / Task 7 — Duplicate tolerance

Blocks: task26. Blocked by: task3.

## Goal

The same name created on two devices (categoría, etiqueta, cuenta) or two budgets for one
`(categoría, moneda)` must never crash a lookup or block an edit: reads tolerate several matches and
pick deterministically; creating a third with that name is still refused.

## Context

- [README — Merge, accepted outcomes](../../README.md#merge) and the boundary matrix rows "Same name
  created on two devices" and "Budget for the same categoría and moneda created on both".
- The lookups today: `CategoriaQueries.findDuplicate`, `EtiquetaQueries.findDuplicate` and
  `CuentaQueries.findDuplicate` return `firstOrNull` of an unordered list (so "first" is not
  stable); `update` excludes the row itself, so editing one of two same-named rows without renaming
  it reports `Duplicate` against the other. `PresupuestoRepositoryImpl.create` and the
  `selectLiveByCategoriaMoneda` caller use `executeAsOneOrNull()`, which throws on two rows. The
  merge repairs (task10) leave at most one live budget after an apply, but a lookup must not depend
  on that.

## Behavior

- Every duplicate lookup returns the match with the lowest `id` (a stable order shared by all
  devices), via an explicit ordered list or an `ORDER BY` in the query, in `CategoriaRepositoryImpl`,
  `EtiquetaRepositoryImpl`, `CuentaRepositoryImpl` and `PresupuestoRepositoryImpl`.
- An edit that keeps the name's key (`CategoriaRules.nombreKey`, `CuentaRules.nombreKey(nombre,
  moneda)`) skips the duplicate check: renaming one of two same-named rows to something else works,
  saving a field other than the name works, and renaming to a name another row holds still returns
  `Duplicate`. Creation keeps refusing a duplicate (a third is refused while two exist).
- Presupuestos: every read that assumed one live budget per `(categoria_id, moneda)` picks the one
  with the highest `updated_at` (stamp order) — `selectLiveByCategoriaMoneda` becomes a list query
  ordered by stamp descending and the repository takes the first; `create` still returns
  `Duplicate(existing)` for the highest-stamped one; `observeStatuses` keeps listing every live
  budget (the repair, not the read, removes the extra).
- Any other `executeAsOne`/`executeAsOneOrNull` over a name or a `(categoria, moneda)` key in
  `core/data` and `feature/*/viewmodel` is audited and fixed the same way; the audit result (each call
  site and its verdict) goes in "As built".
- Business logic: nothing new (the accepted outcome is already written in Access and in each
  entity's section); fix only wording that contradicts this.

Tests (file-backed): two live rows of each kind with the same key, inserted through the raw writers
(as a merge would): lookups do not throw and return the lowest id; editing either one without
renaming succeeds; renaming one to another existing name returns `Duplicate`; creating a third
returns `Duplicate` with the lowest id; two live budgets for one key: `create`, `updateMonto`,
`delete`, `history`, `suggestion`, `notice` and `observeStatuses` do not throw and act on the
highest-stamped one; the selection pickers and the sentence matchers (`CuentaMatcher`,
`EtiquetaMatcher`) keep working with duplicates.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change in a single-device dataset.

## As built

- `findDuplicate` of categoría, etiqueta and cuenta filter every live match and return the lowest `id`
  (`minByOrNull`), not the first row scanned. `update` skips the lookup when the name's key is
  unchanged (for cuenta, `nombreKey(nombre, moneda)` of the stored row against the draft's), so a
  cuenta whose currency changes still hits the duplicate check before the currency lock, as before.
- `selectLiveByCategoriaMoneda` is `ORDER BY updated_at DESC, id` (stamps compare as text) and
  `PresupuestoRepositoryImpl.create` takes `executeAsList().firstOrNull()`.
- Audit of `executeAsOne`/`executeAsOneOrNull` in `core/data` and `feature/*/viewmodel` (`feature`
  has none): by id (`selectXById`, `selectStoredXById`, `selectLiveById`) — safe, primary key; counts
  and aggregates (`count*`, `sum*`, `selectMaxChangeStamp`, `hasUserData`, `selectSyncState`,
  `selectDatasetPreference`) — always one row; `selectLiveByCategoriaMoneda` — the only key lookup,
  fixed. Other collection reads over names (`associateBy(Cuenta::id)`, `Categoria::id`, `Etiqueta::id`,
  `categoriasById`) are keyed by id. `CuentaMatcher` returns every same-named account for one span;
  `resolveSentenceCuenta` leaves a same-name same-currency pair undecided and offers both ids
  (nothing throws, the person picks). `EtiquetaMatcher` returns only the lowest id of
  same-named tags, so the person does not see duplicate chips.
- Tests: `DuplicateToleranceTest` (file-backed, rows inserted through the raw writers; five of its
  six tests fail without the fix) and duplicate cases in `CuentaMatcherTest`, `EtiquetaMatcherTest` and
  `SentenceSelectionTest`.
