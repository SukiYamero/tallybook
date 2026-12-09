# Stage 4 / Task 18 — Documentation sync

Blocks: stage-4 exit. Blocked by: task1–task17.

## Goal

The product docs and the backlog describe what stage 4 shipped, so `docs/business-logic.md` stays the single
reference for rules, including the multi-account model.

## Behavior (documentation only; this task is the only one that edits these files)

- `docs/business-logic.md`, section "Access, association and backup". **Replace** the bullet "Guest data and retained
  Google-owned data are isolated. The MVP exposes no multiple-account/profile switcher…" and the local-access bullet,
  **amend** the association bullet and the erasure bullet, and **add** the bullets below. Text (adapt only for
  tone and the markdown already used there):
  1. *Several accounts on one phone.* "Each Google account that has signed in on this phone keeps its own local
     dataset: its own file, its own protected copies and its own unsent changes. Signing in with another account
     never deletes, merges or shows the first account's data: it stays hidden and, when that account signs in
     again, it reopens and publishes its unsent changes. There is no account switcher: the signed-in account decides
     which dataset opens; signed out, the guest dataset opens, or the last active account's dataset when local
     access is enabled. Guest data and each account's data are isolated."
  2. *What opens when an account signs in.* "In this order: (a) that account's own local dataset, if this phone has
     one; (b) otherwise the dataset in that account's Drive, which the device joins (its guest data is moved in by
     the same merge); (c) otherwise a new dataset starts for that account, empty, with the guest offer when the
     guest holds data. Guest data that was moved into one account and waits for that account's first verified
     backup belongs to that account: no other account is offered it until that backup is verified or that account
     erases its data."
  3. *Local access after sign-out* (replaces the old bullet): "A device setting, off by default, controls local access
     after explicit sign-out. When enabled, the dataset of the account that was last active stays open and editable
     without login; its changes are kept and backed up when the same account signs in again, and no upload happens
     signed out. When disabled, every account's data stays inaccessible until its account signs in and the guest
     dataset opens. Signing out never deletes anything."
  4. *Erasure* (amends the existing bullet): "Guest erasure runs offline after one confirmation: it deletes the guest
     dataset and the last CSV export, and never an account's data, preferences or link. Google erasure erases only
     the signed-in account's data: it needs fresh authentication as that account, Drive access, connectivity and two
     confirmations; it stops that account's backups, deletes every Tallybook file in that account's Drive (all its
     devices and datasets; never other Drive files, the Google account, or Moneta), verifies none remains, then
     deletes that account's dataset, its protected copies, its former-dataset leftovers and, if the guest data was
     moved into it and not yet erased, that guest copy, and signs the phone out. Other accounts' data on the phone is
     never touched. If it cannot finish it stays visibly pending (also after a restart), that account's backups stay
     stopped and it is finished by signing in as that account; other accounts keep working. Other phones with the
     account keep their own copy and show 'Tus respaldos ya no están en Drive' with their own choice: one erase does
     not wipe every phone. Tallybook's Drive permission is not revoked (revoking applies to the whole account and
     would make the other phones ask for permission instead of offering that choice); the completion message says
     where to remove it by hand. The system's own backup of the old guest file is not erased until its next run."
  5. *Backups disappeared* (amend): "'Borrar de este teléfono' deletes that account's dataset from this phone only;
     it is refused while guest data that was moved into the account has not finished passing to it ('Hay datos del
     modo invitado que todavía no pasaron a tu cuenta. Vuelve a respaldar para terminar de pasarlos.')."
  6. *No local exit* (new): "The app offers no way to remove an account's data from this phone except erasing it
     while signed in with that account ('Borrar mis datos de Google') or, when its backups disappeared, 'Borrar de este
     teléfono'. An account the person can no longer sign in to keeps its hidden data on this phone until they clear
     the app's data in Android settings (Settings → Apps → Tallybook → Storage → Clear data). That also removes every
     other account's data, the guest data and the app's settings from this phone; backups in Drive are not touched."
  7. *Guest data moved into an account* (amends the association bullet): "The guest data that moved into an account
     stays attributed to it until that account's first verified backup erases the guest copy, even if the guest then
     gained data of its own (that data is offered to that account to merge). Other accounts are not offered it: they are
     told it belongs to another account on this phone, and there is no way for them to take it: only the claiming account
     can finish passing it on (its first backup verifies, or it erases its data). A claim held by an account the person
     can no longer sign in to keeps the guest data unoffered to every other account until Android's Clear data (Settings →
     Apps → Tallybook → Storage → Clear data), which also removes every account's and the guest's local data."
  8. *Last active account* (with bullet 3): "Signed out with local access on, the account that was signed in last
     reopens; an account that never had data on this phone leaves nothing to reopen, so signing out of it opens the
     guest."
  Remove every mention of replacing an account, of the retained account mismatch, and of a single retained slot.
- `docs/tasks/google-drive-backup/README.md`: *Scope* ("Out of B: a profile registry or switcher" → "no account switcher
  UI; the account link selects the dataset; one dataset per account"), *Dataset identity and storage* (protected copies carry an owner tag; the device
  DataStore holds one retained record **per account** in a single versioned document plus the last-active pointer, the
  sign-out-pending flag and the erase marker per record; replaces "the single retained-Google-dataset record"),
  *Dataset session* (`DatasetAccess`; `OpenPolicy` and the per-account `ErasureGate`), the boundary-matrix rows that
  mention the single record or the account mismatch ("Sign-out or sign-in as another account mid-cycle" stays; "Device
  record unreadable…" becomes the store), the Observability event list (the new event, steps and reason code), and the
  stage 4 row. Record in the stage-2 findings that `AnotherAccountRetained` and the `Blocked` startup screen were
  removed by decision.
- `docs/features/profile.md`: the setting row, the signed-out card, the erase entry and the pending status;
  `docs/features/error-reporting.md`: the new event, steps and reason code (counts and enums only).
- `docs/wording.md`: nothing unless a new rule emerged from the copy; strings stay the source.
- `docs/backlog.md`: remove "iOS guest `deleteDatabase`"; add, each with its trigger: a "data on this phone" screen
  listing hidden accounts' datasets with a per-account local removal (trigger: a person with a hidden account they
  cannot sign in to, or storage growth: size per dataset is about 91 B per movimiento, 10k movimientos ≈ 0.9 MB); show
  a masked email hint for each retained account (today only the subject is kept); erase an account's Drive data from a
  phone that has no local dataset for it; an optional explicit "revoke Tallybook's Drive access" action with its
  account-wide warning; the production deletion page for Play readiness reusing this pathway; native-speaker review of
  the new es-AR and pt-BR copy.
- `AGENTS.md` only if a convention changed (expected: none).
- Each earlier task's "As built" (added by the orchestrator at integration) is the source; this task reconciles the
  docs with what was actually built, not with these specs.

## Checks

`git diff --stat` touches only the files above; links resolve (`rg` for the moved anchors, and for any remaining
"replace"/"mismatch"/"single retained" wording in the docs); no code is changed.
