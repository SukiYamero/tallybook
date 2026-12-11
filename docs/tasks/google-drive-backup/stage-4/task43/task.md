# Stage 4 / Task 43 — Erasure concurrency: the resumer's offline flag and owned erasure holds

From the final review of increment B (J5, J6, J9 in part). No new user copy; existing strings only.

## Behavior

- **J5.** `PendingErasureResumer.retry()` launches `resume()` on the app scope (Dispatchers.Default), concurrently
  with the `observe()` collector. Both read and write `waitedOffline`. A lost write flips silent and visible
  completion.
  - Make every resume run through one serialized path: e.g. route retries into the collector via a conflated
    channel, or confine all state to one injected single-thread dispatcher or a Mutex.
  - `waitedOffline` is only ever read and written under that serialization.
- **J6, owned holds.** `ErasureGate` is a set of held ids, not owner-aware. A Profile erase racing an
  ErasedElsewhere reaction:
  - `lockAndClose`'s `gate.hold` is a no-op;
  - `markGoogleErasePending` fails on the intent (RetainedEdits), so the erase returns LocalStorage;
  - its `finally` (GoogleAccountErasure) releases the reaction's hold.
  - Make holds owned: `hold` returns a token, or the gate counts per id, and only the owner's release lifts its
    own hold. A second party's hold attempt on a held id is visible to it: it fails or returns null, so the erase
    knows it didn't get the hold and doesn't proceed as if it had.
- **J6, preflight.** `GoogleAccountErasure.preflight()` returns Ready for a record that carries `erasedElsewhere`.
  - Refuse there, or no-op, so the ErasedElsewhere finisher's own notice is what the person sees. No misleading
    storage refusal.
  - Use only existing `ErasureMessage` and strings. If none fits, no-op (step stays Idle, no snackbar), since the
    finisher's notice follows.
- **J9 (part).** Add `@OptIn(ExperimentalCoroutinesApi::class)` where the compiler warns in
  `EraseNoticePersistenceTest`, `GoogleAccountErasureBed` and `RetainedDatasetRepositoryTest`.

## Tests (failing first)

- J5: a deterministic test (test dispatcher) where `retry()` and a network-driven resume interleave. The
  `waitedOffline` outcome (silent vs visible) is the correct one, and resume runs once at a time. It fails on the
  current code; use real concurrency or a dispatcher setup that exposes the race.
- J6:
  - A reaction holds D, then a Profile erase of D races it. The erase does not release the reaction's hold, and
    the reaction finishes. The erase ends with the no-op or refusal chosen above, not LocalStorage.
  - A token released twice, or by a non-owner, changes nothing.
- J6 preflight: a record with erasedElsewhere → preflight is not Ready.
- Sims at 200 (world).

## As built

- Known UX limit (J5): a Retry tap can wait with no visible progress while the resumer's collector holds its
  serial lock inside `resumeSilently()`. The tap runs once that call returns; it is a wait, not a deadlock.
