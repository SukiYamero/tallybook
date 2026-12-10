# Stage 4 / Task 5 — `GuestErasure` (offline, confirmation only)

> **Superseded or reworked:** Simplified by [task32](../task32/task.md): the claim is `None | Moved`, so no claim can exist when the guest is erased. See [erasure-redesign.md](../erasure-redesign.md).

Blocks: task14. Blocked by: task3.

## Goal

The guest dataset and its local artifacts can be erased with no connectivity, no authentication and no
Drive call, and the app then starts again like a first launch (the account link is `Undecided`, the welcome
screen shows). A kill anywhere in the erase is finished by the next start.

## Context

- Product rule: "Guest/local-only erasure can run offline after confirmation." The confirmation itself
  is UI (task14). User decision (2026-12-10): "si sale bien debe tratarse como entrar por primera vez y
  quedarías en la pantalla del login".
- What a guest's data leaves on the phone: `tallybook.db` with its sidecars, the newest CSV export (task3
  `LocalArtifacts`), and ViewModel state of the open session (cleared with the session key). Not erased, by
  design: device preferences, the installation node ID, the problem-report counter, every account's retained
  Google dataset and record, and Android's Auto Backup snapshot of the old guest file. The account link **is**
  cleared (the same `AccountLinkRepository.signOut` path, which also clears the platform credential state; it
  needs no network). `guestPendingErase` is cleared on whichever record carries it, because the guest copy it
  waited to erase is gone.

## Behavior

- `GuestDataWipe` (`run()`), idempotent in every step, in this order: `storage.delete(Guest)` (sidecars first),
  release the claim, `artifacts.clearExports()`, `accountLinks.signOut()`, then forget the owed flag.
- `GuestErasure.erase(): Deferred<Unit?>` through `DatasetTransitions.runTransition(EraseGuest)`:
  1. set `retained_guest_erase_owed` (device store, outside the retained document) — the first step, before
     anything is deleted; a failed write fails the erase with nothing changed;
  2. register a cleanup that forgets the flag on failure: a failed run owes nothing, because its person sees the
     failure and decides whether to retry (a kill is not a failure and leaves the flag);
  3. close the guest session when it is the open one (two-phase; completes at the next foreground, so it is only
     started from the person's tap);
  4. `GuestDataWipe.run()`;
  5. reopen the guest (`ensureOpen(Guest)`: bootstraps a fresh dataset).
- `TransitionKind.EraseGuest` draws nothing in `DatasetTransitionHost` (its caller, the dialog, owns progress and
  failure), and a failure leaves the transition `Idle` after the guest is reopened: no `Failed` state blocks the
  app, and the retry is simply calling `erase()` again.
- Startup: `OwedGuestErase` (a decorator of `DatasetRecovery`, bound in `datasetModule`) runs before anything else;
  when the flag is owed it runs `GuestDataWipe.run()`, so the guest is erased by the time it opens, the link is
  `Undecided` and selection gives the welcome screen. An unreadable flag or a failing step leaves it owed for the
  next start and never stops the rest of recovery.
- Crash safety by step: killed before the flag is set, nothing changed; killed after it, at any step, the restart
  finishes the erase and lands on the welcome screen; killed after the flag is forgotten, the state is the final one.
- No Drive, network monitor or Google sign-in/authorization: the only Google-side effect is the credential-state
  clear of the sign-out path. If the link was `Google(X)` while a guest session was open (reachable: X without a
  record yet, or a hidden retained dataset), it is cleared too. A Google session open at the time (not reachable
  from the UI) ends on the guest after the link clear; its dataset and record stay.

## Tests (androidHostTest, real controller and file-backed driver factory)

- Erase with data: fresh bootstrapped guest, region currency, no export, link `Undecided`, `Onboarding`, other
  accounts' records and files unchanged, no sign-in or connect call.
- Kill at every step (before the flag: unchanged; owed, after the delete, after the claim release, before the link
  clear, after it) then a restart: `Onboarding`, `Undecided`, guest already erased, claim released, other records
  and files untouched, the flag forgotten.
- Failures (claim release, file delete, link clear): `Idle`, guest reopened, nothing owed, the next `erase()`
  completes; the iOS delete semantics included.
- A Google session open: its dataset and record stay, the link is cleared.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
