# Stage 4 / Task 7 — Guest claim: diverged state, explanation and explicit transfer

Blocks: task8. Blocked by: task2, task6.

## Goal

The guest's moved data stays attributed to the one account it was moved into, even after the guest gained data of its
own; every other account is told why the guest offer is not made, and a person whose claiming account is unreachable
has an explicit, non-destructive way to take the guest data to the account they are using.

## Context

- Tasks 2 and 6 already hold the base rules: at most one record holds a guest claim (`GuestClaim { None, Moved,
  Diverged }`), recovery names every recorded dataset, `GuestEraser` evaluates only the claimed record, and the
  association suppresses the guest offer, `createFromSeeds`/`join` guest moves and `mergeGuestInto` while **another**
  account holds the claim. This task adds the part stage 2 got wrong for several accounts and the explanation.
- **Why the claim must survive "diverged"**: stage 2's `GuestEraser` clears `guestPendingErase` when the guest "holds
  more" than the account's dataset (data created after a sign-out), so the next selection can offer the merge. With
  one account that is fine. With two, the guest still contains A's moved rows, so clearing the flag releases the
  guest: B is then offered A's rows (the duplication the claim exists to prevent) and A's later erasure no longer
  knows the guest holds its data. The claim therefore stays; only its state changes.
- `GuestEraser`/`GuestEraseTrigger`, `DatasetAssociation` (`inspect`, `move`, `join`, `mergeGuestInto`),
  `AssociationInspector`, `AssociationViewModel`/sheets (stage-2 task23, stage-3 join UI), `association_strings.xml`.

## Behavior

- **`GuestEraser`** (stage-2/3 code change):
  - when the claimed record's dataset backs up the data (ready, owner's subject, `hasBase`, nothing staged, empty
    outbox) and the guest holds nothing the dataset would still change → delete the guest file and clear the claim
    (`clearGuestPendingErase`), as today;
  - when it holds more → **do not clear the claim**: `markGuestDiverged(subject)` (claim `Diverged`), report as today
    (`KeptDivergedGuestException`), keep the file. Selection then offers the merge **to the claimant only** (task6:
    `offerMergeGuest` is true for the linked account whose own claim is `Diverged`);
  - `mergeGuestInto` by the claimant merges the guest into its dataset and then sets the claim to `Moved`
    (`markGuestPendingErase`), so the guest is erased after the next verified base, exactly once; a merge that changes
    nothing is the `Moved` case above.
- **Erasure of the claimant** (task11) deletes the guest copy whenever its record's claim is not `None`
  (`Moved` or `Diverged`), so A's rows are never left behind.
- **`AssociationInspection` carries the claim**: `Join`, `Offer`, `SeedsOnly` and the "account already has a local
  dataset" case gain `guestClaimedByAnother: Boolean` (true when another record holds a claim and the guest has data).
  `inspect` still reports `guestCounts == null` in that case (the guest is not offered silently); the flag makes the
  sheet explain it. `AssociationViewModel` maps it to a one-time line in the Join/Offer sheets and to the Profile
  entry's sheet: the entry (`LocalAssociationOfferEntry`) is available while the guest has user data and the linked
  account has no claim of its own to wait for, and when the guest is claimed by another account it opens the
  explanation instead of silently doing nothing.
  Proposed es copy (en, es-AR, pt-BR adapted per [wording](../../../wording.md)), in `association_strings.xml`:
  - explanation: "Los datos del modo invitado de este teléfono ya pasaron a otra cuenta de Google que todavía no
    terminó de respaldarlos, así que no se ofrecen aquí. Inicia sesión con esa cuenta para terminar.";
  - secondary action: "Pasarlos igual a esta cuenta";
  - its confirmation: "Se copian a esta cuenta datos que también pertenecen a otra cuenta de este teléfono. No se borra
    nada." / "Pasar" / "Cancelar".
- **Explicit transfer (USER decision, recommended default)**: "Pasarlos igual a esta cuenta" runs the normal move/merge
  for the linked account with the claim transferred atomically (`retain(..., takeGuestClaim = true)` for an account with
  no dataset yet, `mergeGuestInto(takeClaim = true)` → `markGuestPendingErase(subject, takeGuestClaim = true)` for one
  that has it): the other account's claim is cleared in the same edit and the claim moves to the linked account. It
  **never deletes anything**: the other account's dataset keeps all its rows (so nothing is lost if it never returns),
  the guest file waits for the new claimant's verified base. The cost is that a copy of data that also belongs to the
  other account now lives in this account's dataset and Drive, which the confirmation says. This is the only way out
  when the claiming account is unreachable (there is no local exit); the alternative is no way out except signing in
  as the claiming account.
- Accepted behavior, recorded: while B is linked and A holds the claim, the guest copy of A's moved rows stays visible
  as the guest dataset (signed out with the setting off, or after B's account is unlinked); stage 2 already showed it
  as the guest copy and nothing deletes it until A's backup verifies, A erases, or the claim is transferred.
- Flag invariants stay in task2's store: at most one claim; `markGuestDiverged` fails if another record holds one.

## Tests

- `GuestEraser`: claimed record backed up and the guest equals the dataset → guest deleted, claim cleared; guest holds
  more → claim becomes `Diverged`, file kept, reported, **B is still not offered the guest** and B's flag operations
  are refused; the claimant is offered the merge, merges, claim returns to `Moved`, the next verified base erases the
  guest once; hidden claimant (not linked) is evaluated through a private driver as before.
- Erasure interplay (against task11's `alsoGuestCopy`): A `Diverged` then A erased → guest copy gone.
- Inspection: B linked with A's claim → `guestClaimedByAnother = true` in `Join`, `Offer` and `SeedsOnly`, `guestCounts`
  still null; the sheets map it (view-model tests for every sheet variant); the Profile entry opens the explanation;
  no claim → the flag is false and nothing changes.
- Transfer: B with no dataset takes the claim (`retain` + guest move), A's claim cleared in the same edit, A's dataset
  rows untouched, the guest file kept until B's base verifies and then erased once; B with a dataset (merge) likewise;
  cancelling the confirmation changes nothing; a crash between the two writes cannot happen (one edit; tested with a
  failing DataStore: neither claim changes).
- Single-account stage-2/3 behavior unchanged apart from the Diverged state (the old "flag cleared, merge offered" test
  becomes "claim Diverged, merge offered to the claimant").

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`; Xiaomi (two
accounts): the Exit sequence "Guest claim".
