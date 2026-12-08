# Stage 2 / Task 11 — Startup selection and account-mismatch guard

Blocks: task12, task13. Blocked by: stage 1. Parallel with task10 (disjoint files).

## Goal

Startup opens the right dataset from the link and the retained record, a read failure is never
mistaken for "nothing retained", and a second Google account is refused before anything is stored.

## Context

- Increment A: `feature/onboarding` (Welcome → native account → Drive explanation → consent →
  `AccountLinkRepository.connectDrive` verifies and stores the link).
- Stage 1: `RetainedDatasetRepository` (task6), the startup path through `ActiveDatasetController`
  (task9).

## Behavior

- `core/data/dataset/StartupSelection.kt`, a pure function of (link outcome, retained record outcome)
  → `OpenGoogle(dataset)` | `OpenGuest(offerAssociation: Boolean)` | `Blocked(retainedOwner)` |
  `GuestWithError(reason)`:
  - Google(s) + record of s → `OpenGoogle`;
  - Google(s) + record of another subject → `Blocked` (sign out is the only action until stage 4);
  - Google(s) + no record → `OpenGuest(offerAssociation = true)` (the prompt itself is task12);
  - Guest/Undecided → `OpenGuest(false)`;
  - any read **failure** → `GuestWithError`, backup off; never treated as "no record", never followed
    by cleanup.
- The startup path calls it before opening; `Blocked` and `GuestWithError` render a small state in
  the shell (sign out / retry), localized in the four locales.
- Mismatch guard where the link is written: `connectDrive` reads the retained record first and rejects
  a subject different from the retained owner before storing the link
  (`GoogleAccessError.AnotherAccountRetained`); a failed record read rejects too.
- Tests: the selection table (every row, both failure sources); a mismatched `connectDrive` stores
  nothing; a record read failure during `connectDrive` stores nothing.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: the existing install still opens the guest dataset with its data.
