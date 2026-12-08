# Stage 2 / Task 20 — `StartupSelection` and the account-mismatch guard

Blocks: task21. Blocked by: stage 1.

## Goal

A pure decision of which dataset to open from the link and the retained record, where a read failure
is never mistaken for "nothing retained", and a second Google account refused before anything is
stored.

## Context

- Increment A: `feature/onboarding` (Welcome → native account → Drive explanation → consent →
  `AccountLinkRepository.connectDrive` verifies and stores the link).
- Stage 1: `RetainedDatasetRepository` (task6).

## Behavior

- `core/data/dataset/StartupSelection.kt`, a pure function of (link outcome, retained record outcome,
  guest has user data) → `OpenGoogle(dataset, offerMergeGuest: Boolean)` | `OpenGuest(offerAssociation:
  Boolean)` | `Blocked(retainedOwner)` | `GuestWithError(reason)`:
  - Google(s) + record of s → `OpenGoogle`, with `offerMergeGuest` when the guest dataset holds user
    data (created after a sign-out);
  - Google(s) + record of another subject → `Blocked` (sign out is the only action until stage 4);
  - Google(s) + no record → `OpenGuest(offerAssociation = true)`;
  - Guest/Undecided → `OpenGuest(false)`;
  - any read **failure** → `GuestWithError`, backup off; never treated as "no record", never followed
    by cleanup.
- "Guest has user data" is decided by row identity, not stamp: any movimiento, transferencia,
  recurrencia, presupuesto, etiqueta, correccion_frase or custom categoría (live or tombstoned), or a
  cuenta other than a default cash cuenta. It is read cheaply (counts) by a guest-scoped query.
- Mismatch guard where the link is written: `connectDrive` reads the retained record first and rejects
  a subject different from the retained owner before storing the link
  (`GoogleAccessError.AnotherAccountRetained`); a failed record read rejects too.
- Tests: the selection table (every row, both failure sources, guest data present/absent); the
  user-data predicate per table (including a migration-6 `SEED` custom categoría, which counts); a
  mismatched `connectDrive` stores nothing; a record read failure during `connectDrive` stores
  nothing.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
