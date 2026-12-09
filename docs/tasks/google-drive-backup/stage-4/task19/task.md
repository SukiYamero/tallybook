# Stage 4 / Task 19 — Documentation sync

Blocks: stage-4 exit. Blocked by: task1–task18.

## Goal

The product docs and the backlog describe what stage 4 shipped, so `docs/business-logic.md` stays the single
reference for rules.

## Behavior (documentation only; this task is the only one that edits these files)

- `docs/business-logic.md`, section "Access, association and backup":
  - local access setting: exact states (signed out + setting on: dataset open, editable, no backup, writes
    queue and publish after the same account signs in; off: hidden, guest opens), device-scoped, default off,
    the signed-out card;
  - replacement: the precise "protected" rule from task4 (association ready, a base known to Drive via
    `hasBase`, no missing-base streak, nothing staged, empty outbox, no pause; decided from the stored state at
    the last contact, no network; the date shown is the last contact, "se respaldaron el …", never a promise they
    are still there; residual risk if Drive data was deleted since), the refusal reasons, that the flagged guest
    copy is deleted with the account when it holds nothing more and refuses the replacement when it diverged,
    that this phone's protected copies are deleted (the confirmation says so), that A's Drive files are
    untouched and A's data returns by signing in again (stage-3 join), the explicit destructive exit
    ("Quitar de este teléfono") and what it loses;
  - erasure: guest erase contents and what it never touches (device preferences, link, retained dataset, shared
    exports, Android's system backup until its next run); Google erasure boundary (every Tallybook file of the
    account, of every dataset and device; never other Drive files, the Google account or Moneta), the order
    (gate, marker, stop, Drive bases first, staged IDs, two-listing verification, local deletion of every
    Google database, protected copies and the flagged guest copy, sign-out), the persisted pending state, no
    automatic re-upload while pending, other devices' D3 choice, **the Drive grant is not revoked** (account-wide;
    other devices would get a permission prompt instead of D3; where the person can remove it by hand), the limit
    that a concurrent upload can leave a file and a repeat removes it, that the sign-out after an erase is crash-safe (a persisted sign-out-pending flag written with the record
    clear, finished by startup before any association offer), that other phones linked to the account keep their
    own copy and show the D3 choice (one erase does not wipe every phone), and that the erasure verifies zero
    Tallybook-tagged files (check files included; files without `tallybookKind` are never touched).
- `docs/features/profile.md`: the new rows, cards and entries; `docs/features/error-reporting.md`: the new event
  and the new steps and reason code (counts and enums only).
- `docs/wording.md`: nothing unless a new rule emerged from the copy; strings stay the source.
- `docs/backlog.md`: remove "iOS guest `deleteDatabase`"; add, each with its trigger: show a masked email hint for
  the retained account (needs storing a display hint; today only the subject is kept); erase the account's Drive
  data from a phone that has no retained dataset (needs an owner without a dataset ID); an optional, explicit
  "revoke Tallybook's Drive access" action with its account-wide warning; the production deletion page for Play
  readiness reusing this pathway; native-speaker review of the new es-AR and pt-BR copy.
- `docs/tasks/google-drive-backup/README.md`: stage 4 row status and the Observability event list; the
  `DatasetAccess` and erase-marker notes in Dataset session / Sync coordinator; no other architecture edit unless
  implementation changed a decision (record it).
- `AGENTS.md` only if a convention changed (expected: none).
- Each earlier task's "As built" (added by the orchestrator at integration) is the source; this task reconciles
  the docs with what was actually built, not with these specs.

## Checks

`git diff --stat` touches only the files above; links resolve (`rg` for the moved anchors); no code is changed.
