# Stage 4 / Task 31 — Exports scoped to their owner

Blocks: task23. Blocked by: —. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 12.

## Goal

A CSV export is attributable to the dataset owner that wrote it, so an account erasure, the reaction or D3 never deletes the guest's export or another account's, and the guest erase never deletes an account's. No visible behavior changes for the person.

## Context

- `LocalArtifacts.clearExports()` (global), `AndroidLocalArtifacts` (deletes everything under `cacheDir/exports`), `IosLocalArtifacts` (deletes `tallybook-*.csv` in `NSTemporaryDirectory()`), `AndroidMovimientoExportSharer.writeExport` (keeps only one file for the whole app:
  `directory.listFiles()?.forEach { it.delete() }`), `IosMovimientoExportSharer`, `MovimientoExportSharer.share(fileName, csv)`, `invalidExportFileName`, `RetainedDatasetEraser` (calls `artifacts.clearExports()`), `GuestDataWipe`, the export call site (find with grep; it runs inside a dataset session),
  `androidApp/src/main/res/xml/exports_paths.xml` (`cache-path` `exports/`, which covers subdirectories), `ProtectedCopyStore` (the owner-tag function: first 16 hex of `SHA-256(UTF-8 subject)`).

## Behavior

- `ExportOwner` (`core/data/export`): `Guest` and `Account(subject)`, with `ExportOwner.of(dataset: Dataset)` and `val key: String` (`guest` or the 16-hex owner tag, from the one shared tag function; extract it from the protected-copy store into a small `OwnerTag` helper both use, no behavior change there).
- `MovimientoExportSharer.share(owner: ExportOwner, fileName, csv)`. Android writes `cacheDir/exports/<key>/<fileName>`; the "only the newest copy" rule applies **per owner directory**, and a `Guest` write also removes legacy files directly under `exports/`. iOS writes `NSTemporaryDirectory()/tallybook-exports/<key>/<fileName>` (the
  Account branch compiles and is unreachable: iOS is guest-only). The file-name validation is unchanged.
- `LocalArtifacts.clearExports(owner: ExportOwner)`: `Guest` clears `exports/guest/` **and every legacy file or directory directly under `exports/` that is not an owner directory** (before increment B every dataset was the guest's), and on iOS legacy `tallybook-*.csv` in the temp root; `Account(subject)` clears only
  its own directory (a missing directory is success). Every entry is still tried (a stubborn file does not keep the rest), a failure is reported and returned as before.
- Callers: `RetainedDatasetEraser.eraseLocal` passes `ExportOwner.Account(subject)` (this covers D3, the reaction and the Profile erase); `GuestDataWipe` passes `Guest`; the export call site passes `ExportOwner.of(session.dataset)`.
- No other behavior changes; the FileProvider configuration needs no edit (a test reads the XML and asserts the `exports/` path).

## Tests (failing first)

- Android sharer and artifacts with a temp directory: A's export, B's export and the guest's coexist (three directories); each owner keeps its newest copy only; `clearExports(Account(A))` leaves the guest's and B's files byte-identical; `clearExports(Guest)` clears the guest directory and a legacy root file and leaves A's and B's directories; a missing directory is
  success; one undeletable file does not stop the rest and is reported.
- `RetainedDatasetEraser` (task3's tests extended): erasing A with B's export and the guest's export present leaves both; the existing "exports cleared" assertions now assert A's only. `GuestDataWipe`: the guest erase leaves A's export.
- `ExportOwner.key` equals the protected-copy tag for the same subject; no subject appears in a path (only the hash).
- iOS: the code compiles; the owner directory helper is covered in `commonTest` where it is pure.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64` and the iOS test-source compile. Device: export a CSV as guest and share it; the chooser still opens (the FileProvider path).
