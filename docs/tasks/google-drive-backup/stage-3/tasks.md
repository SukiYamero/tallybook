# Stage 3 — Discovery and restore

Gated: detailed `taskN/task.md` files are written after the first slice (stages 1–2) is accepted,
because their interfaces depend on what stage 2 proves on the device. Architecture:
[README](../README.md#architecture).

Planned tasks:

- **Discovery and preview** — list every Tallybook dataset/head in the account (all pages), download
  and validate candidates before offering them (a broken candidate is shown as unreadable, never
  silently skipped in favor of another), preview account, capture date, source device, counts and
  currencies. Empty Drive is a confirmed state distinct from a failed listing.
- **Whole-copy choice** — one flow for: association with existing backups (This device vs Drive
  copy), divergence (`choice_required`), `baseline_missing` (upload this copy again or erase), and
  `unknown` baseline. The choice is bound to the captured local revision and the observed heads;
  either changing invalidates it. Resolution mechanism (fixed now so stage 2's pauses have an exit):
  the chosen copy becomes the only head by publishing a child of the chosen head (local choice) or by
  restoring it (Drive choice); every other head is re-kinded with a metadata PATCH
  (`setKind`) to `protected` (the single protective copy of the losing data) or `retired`. Neither
  kind counts as a head, so the next cycle sees one head. Retired files are deleted by retention
  once the new head is verified; the protected one survives until a newer protected copy is verified.
  A device whose acknowledged file became `retired`/`protected` pauses with `choice_required` and
  keeps its local data; it never uploads over the choice.
- **Protected copy** — before replacing nonempty data: a guest or signed-out losing copy stays a local
  artifact owned by its source dataset; a Google losing copy is marked `protected` in Drive (one at a
  time, replaced only after the new one is verified). Failed protection blocks replacement.
- **Restore** — `replaceWith` inside the active dataset (or a new dataset on a fresh install that
  adopts the snapshot's `datasetId`), `backup_state` baseline = the restored file, session `reopen()`
  (new epoch: drafts and Undo disposed), `ChangeClock` prepared again. Choosing "this device" publishes
  a child of the chosen head and retires the other heads under the retention rule.
- **Exit** — Xiaomi fresh install (or second authorized Android device) restores the backup made in
  stage 2; IDs, exact amounts, dates, categories, cuentas, primary currency, balances and counts match.
  A two-head fixture and a stale-choice test pass on host.
