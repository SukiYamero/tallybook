# Stage 3 / Task 4 — Deterministic occurrence IDs for recurrencia confirms

Blocks: task26, task27. Blocked by: stage 2.

## Goal

An occurrence of a recurrencia confirmed on two devices produces one movimiento. Pagado creates the
movimiento with an ID derived from the occurrence, so both devices write the same row and the merge
keeps one.

## Context

- [README — Merge, accepted outcomes](../../README.md#merge): ID derived from `(recurrencia_id,
  fecha_ancla, occurrence date)`; the anchor keeps a re-dated series from colliding with an earlier
  confirm; confirming an occurrence whose movimiento is live only advances the template; Pagado and
  Saltar of the same occurrence → Pagado.
- `RecurrenciaRepositoryImpl.confirm` today inserts with `idGenerator.next()`, writes the
  movimiento and advances the template with one stamp, and returns an Undo token
  (`OccurrenceUndo`). Inserts are strict (an existing ID fails); only Undo revives a tombstone
  ([Change stamps and tombstones](../../../../business-logic.md#change-stamps-and-tombstones)).
- The occurrence being confirmed is `current.proximaFecha` and the anchor is `current.fechaAncla`.

## Behavior

- `core/data/OccurrenceIds.kt` (internal): `fun occurrenceMovimientoId(recurrenciaId: String,
  fechaAncla: LocalDate, occurrence: LocalDate): String` = `"occ-"` + the first 32 hex characters of
  SHA-256 over `"occ\n$recurrenciaId\n$fechaAncla\n$occurrence"` (`sha256Digest()` from
  `core/data/sync`). Stable across devices, platforms and releases; documented as such at the
  function (changing it would break the one-movimiento rule).
- `confirm`, inside the same transaction, looks the derived ID up in `movimiento` and:
  - no row → today's path (insert with the derived ID, children, advance the template with the same
    stamp, Undo token as today);
  - a **live** row → write nothing to the movimiento, advance the template only (`proximaFecha` to
    the next occurrence; the template's `monto` is not overwritten with the amount typed here), and
    return the new `OccurrenceResult.AlreadyConfirmed` (no Undo: undoing would delete another
    device's entry). Fecha and monto the person typed are not applied; the existing movimiento stays
    as the first writer made it;
  - a **tombstone** → revive it with the new content (deleted_at cleared, fields and tags from the
    confirm, a fresh stamp), advance the template, Undo token as today. A new `MovimientoWrites`
    method (`reviveTombstone`) owns the write; plain inserts stay strict.
- Saltar is unchanged (it creates nothing); a Saltar on one device and a Pagado on another merge to
  the Pagado's movimiento because the template's later stamp wins and the movimiento exists.
- `RecurrentesViewModel` maps `AlreadyConfirmed` to a neutral snackbar (new string
  `recurrente_already_confirmed` in `strings_recurrentes.xml`, four locales, e.g. "Esa fecha ya estaba
  confirmada en otro dispositivo."), no Undo.
- Business logic: [Recurrentes](../../../../business-logic.md#recurrentes) — Pagado states the derived
  ID, the live and the tombstoned case, and that the first writer's amount and fecha stay; Undo
  unchanged (edits in the Recurrentes section only).

Tests: same inputs give the same ID, any of the three inputs changing changes it, a golden value
pins the algorithm; confirming twice on two databases that then merge (`SyncMerge`) leaves one
movimiento and the template advanced once; a live row → `AlreadyConfirmed`, template advanced, no
second row, no Undo; a tombstoned row (deleted on the other device) revived with the new content;
re-dated series (new `fechaAncla`) never collides with the earlier confirm; Undo after a normal
confirm still tombstones exactly its movimiento; the Undo-after-merge conflict still reports
`Conflict`; view model snackbar.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi: Pagado on a pending recurrencia still creates one movimiento and Undo still removes it.
