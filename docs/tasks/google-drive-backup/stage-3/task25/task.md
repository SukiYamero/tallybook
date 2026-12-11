# Stage 3 / Task 25 — Multi-device simulation: the write log and the world invariants

Blocks: task26, task27. Blocked by: task23.

## Goal

The checks that say whether the protocol is right, independent of the code under test: every device
converges to the same canonical hash, no write is lost beyond last-writer-wins, and no deleted file is
outside a verified manifest — each tested against hand-damaged worlds so the checker is known to fail.

## Context

- [task23](../task23/task.md) (`SimWorld`, per-device views and evidence); the stage-2 `SimInvariants`
  (single device, untouched) and `DriveReader` (decodes Drive's bytes through the production codec).
- Rules checked: [tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules).

## Behavior

- **`WriteLog`**: after every local step of a device the world reads the device's rows whose stamp carries
  its node and records `(device, key, stamp, canonical line)`. It keeps the **latest own write per key and
  re-logs a key whose stamp changed**, so a row the clock guard restamped (task14 of stage 2) is logged under
  its new stamp rather than failing invariant 2 against its old one.
- **`WorldInvariants`** (after quiesce; each failure prints the seed, step log, per-device state and Drive's
  history):
  1. **Convergence**: every device's `localHash` equals every other's and equals the canonical hash of the
     merge of the files Drive holds that a device would apply — that is, **excluding quarantined and
     declined files** (the poison and declined files of scenarios 6 and 10 are in Drive but in no merge);
     outboxes empty.
  2. **No write lost beyond LWW**: for every `WriteLog` entry, the final aggregate of its key has a stamp ≥
     the logged one, and equal stamps imply the logged canonical line. Repairs and merges add writes the log
     does not know; they only raise stamps.
  3. **No unproven delete**, in two parts. *Provenance*: every `Deleted` event is the staged upload of the
     deleting device, or a file in the manifest — read back from Drive's stored bytes — of a base that device
     created, verified and acknowledged before the delete, excluding that base and the bases it superseded,
     with the manifest digest on Drive matching. *Content* (the provenance part alone is circular, because
     the manifest is the thing under test): decoding the deleted file with the production codec, **every
     aggregate of it has a stamp ≤ the same key's stamp in the deleting base's decoded content** (a key
     missing from the base is a violation, `SEED` excepted). Includes files of other devices and, after a
     convergence, former-dataset files.
  4. **A foreign change survives**: a change file created by another device between a compaction's
     listing and its cleanup (via a gate or `onCall`) is never in that compaction's deletes.
  5. **Bounds**: after each device compacts once more, at most one current base remains and Drive holds only
     it and its protection bases, **ignoring quarantined and declined files**; no stamp in any file other than
     a deliberately injected poison file is more than 10 minutes ahead of Google's time at its creation (the
     check skips files the scenario marks as poison); the listing at rest holds fewer than the compaction
     threshold of changes.
  6. **Repairs hold on every device**: no live movimiento or transferencia references a tombstoned or missing
     cuenta; at least one live non-archived cuenta; no live movimiento/recurrencia link to a tombstoned
     etiqueta; at most one live presupuesto per `(categoria, moneda)`; no live movimiento or presupuesto
     references a tombstoned custom categoría.
  7. **Occurrences**: an occurrence confirmed on several devices exists once (one movimiento with the
     derived ID) and the template advanced consistently.
  8. **Clean data layer**: no `DataFailureReporter` failure on any device, no `MERGE_INVARIANT` event, no
     `HASH_MISMATCH` event except in seeds that injected a listing lag on purpose (`CouldNotVerify` allowed
     there only if it clears by Back up now).
- **Checker self-tests** (`WorldInvariantsTest`, hand-damaged worlds): a lost write, a diverged device, an
  unproven delete (a file outside every manifest deleted by a test double), a delete whose manifest names a
  file the base does not actually contain (the content check fires while provenance passes), a restamped row
  (log re-logged, no false alarm), a quarantined poison file in Drive (convergence and bounds still hold), an
  occurrence confirmed into two rows, each missing repair are detected.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
