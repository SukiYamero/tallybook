# Backlog

Una fuente por ítem — se borra de acá en cuanto se resuelve. No es historial, es lo pendiente ahora.

## Orden de trabajo

Qué se ataca primero; el detalle de cada ítem vive en su sección de abajo.

1. Accesibilidad y verificaciones pendientes en Android → *Accounts acceptance gaps*, *Management
   and Statistics accessibility*, *Onboarding device check*, *Profile polish*, *Budgets follow-ups* (TalkBack).
2. Google + Drive (A y B ya están en `main`, [feature](features/google-drive-backup.md)) → *Sync follow-ups*,
   *Google linking follow-ups*.
3. Avisos de recurrentes por confirmar → *Producto*.
4. Vocabulario de la frase más rico en todos los idiomas → *Richer sentence vocabulary*.
5. Pulido chico → *Several movimientos follow-ups*, *Learning from corrections follow-ups*,
   *Budgets follow-ups*, *Statistics average*,
   *Sentence amount above the cap*,
   *`ioDispatcher` en iOS*, *Unified Custom date-range picker*, *Recurrentes copy*.
6. Resto de *Accounts follow-ups* (transferencias desde la frase, FX, inversiones, excluir del total).
7. Infra → *Taxonomía de errores* (con Drive), *Sync follow-ups* (después de Drive), *Detekt con Gradle 10*, *CI*.
8. Prueba completa en iPhone físico, en una sola pasada cuando Android esté terminado (Android es el
   objetivo primero; cada feature mantiene compilando iOS mientras tanto) → *iOS physical end-to-end*.

## Producto

- **Avisos de recurrentes por confirmar** — Notificaciones locales programadas para la próxima fecha
  de cada recurrencia (sin trabajo en segundo plano), que abren Recurrentes. Hoy los pendientes solo
  se ven al abrir la app (fila de Inicio). Ver [Recurrentes](business-logic.md#recurrentes).

- **Richer sentence vocabulary** — The dictionary and the sentence lexicon miss many everyday
  words, so common sentences end without a category or keep words in the título. Grow them in
  every supported language and regional variant (es, es-AR, other Spanish-speaking countries, en,
  pt-BR):
  - Category keywords: dishes, drinks, groceries, services, local brands and slang.
  - Tipo verbs for expenses and income.
  - Charge verbs that open the shared tail ("lo pasé", "lo puse", "debité"…).
  - Medio phrases, amount slang and recurrence phrasings.
  Each addition goes with corpus tests and keeps the dictionary rules: ambiguous words only as weak
  hints, no repeated normalized keys. Real dictated sentences that the parser misses are the best
  source. See [Category suggestions](business-logic.md#category-suggestions) and
  [Natural-language entry](business-logic.md#natural-language-entry).

- **Dictation on other Android brands** — Pauses while the microphone is held were verified only on
  the Xiaomi (Google on-device recognizer, Android 13, segmented session). Dictate a sentence with
  two pauses on 2–3 other brands (a Samsung first, which may ship its own recognizer) and on an
  Android 12 device, which has no segmented session and relies on the pause guess.

- **Several movimientos follow-ups** — Save all maps a rejected cuenta to the generic save error
  instead of opening the part on it, as the single save does. Every keystroke in the review or a
  part form re-ranks every part's suggestions on the main thread. The shared tail recognizes only a
  short list of charge words ("cargué", "charged"…), so phrasings like "lo pasé con débito" keep
  their words in the last título. A cleared part category stays among that part's suggestions,
  unlike the single sentence's dismissal. See
  [Several movimientos](business-logic.md#natural-language-entry).

- **Learning from corrections follow-ups** — Fill manually, then Back and Continue, records nothing
  for a cuenta the user had already picked by hand. After removing parts and joining the rest, the
  título is compared with the whole sentence's words. No screen shows or forgets learned rules. With
  the Drive and sync work: a database read error stops the rules from refreshing until the screen
  reopens, and records written by a newer app version (an unknown field) fail to load. See
  [Learning from corrections](business-logic.md#learning-from-corrections).

- **Budgets follow-ups** — TalkBack: a budget row's nested merged semantics may split its focus, and
  the progress bar has no progress semantics. A notice names the category without its moneda, which is
  ambiguous when the same category has budgets in two monedas. Copy: pt-BR "Ver movimentações" differs
  from the sibling "Ver movimentos", and en "On track in 5 of 7" reads better as "5 of 7 on track".
  Picking a moneda or category while a suggestion is loading can show the previous one's suggestion,
  and creating with no primary moneda loaded does nothing silently. `HomeBudgetsRow` duplicates
  `HomeRecurrentesRow` (extract a shared row on a third one). See [Budgets](features/budgets.md).

- **Statistics average** — The category detail averages every complete month shown, so months
  before the first movimiento count as zero: with only the current month recorded it reads
  "Promedio $ 0,00". Budgets already count only months with records; the detail could do the same, or
  hide the average when no complete month has any. See
  [Statistics](business-logic.md#statistics).

- **Recurrentes copy** — A pending row reads "Pendiente desde el 15 de noviembre" for a single due
  date ("Vence el …" reads better), and the second pending row of a recurrence truncates its
  "confirm the earlier date first" note.

## Al cierre de Android

- **iOS physical end-to-end** — Shared production/test sources compile for Native, but physical
  iPhone runtime validation remains pending and was explicitly deferred for History. Before the first
  build, install the iOS 26.5 platform in Xcode › Settings › Components (Xcode 26 ships without it
  and refuses every iOS destination, including a physical iPhone; it bundles the simulator runtime,
  about 8 GB). Check first that the static Kotlin framework links Speech and AVFAudio: a missing
  link fails the whole app build, not only dictation (fix with `OTHER_LDFLAGS` in
  `iosApp/Configuration/Config.xcconfig`). Confirm the authorized connected iPhone and developer
  services, then run the app from Xcode using the existing shared `TEAM_ID`. Deferred here by the user
  (2026-12-09) from increment B stage 4: run `NativeDatabasePathTest` (iosTest; needs the simulator runtime the
  iOS 26.5 platform bundles), then on the iPhone add guest data, erase it from Profile ("Borrar datos de
  invitado"), check Xcode › Devices and Simulators › Download Container shows no `tallybook.db`, `-wal` or
  `-shm` before the reopen and one fresh `tallybook.db` after, and that the relaunch shows an empty guest. Validate Home/History/Search, filters, creation (sentence dialog keyboard
  placement, review sheet, the Category section switch and single-select
  picker, the Tags section and tag picker with create), lifecycle and safe areas,
  including management scene teardown, edit/delete/Undo and VoiceOver action-window usability, and
  Profile: theme with status-bar style, the Categories screen (chips, category sheets, keyboard
  scrolling in the category form) and quick-create from the picker, the Tags screen (create, rename,
  delete, View movements), the Search tag filter, in-app language switch (`AppleLanguages`; the subtree reset returns to Home and drops retained
  screen state — hoist navigation state if that is not acceptable) and
  CSV share sheet presentation. Accounts surfaces too: the upgrade to schema 9 over existing data,
  Accounts and the account sheet (locked fields, archive, delete, View movements), the transfer form
  and Pay card with transfer Undo, the Medio and Account sections with the account picker and in-place
  creation, sentence medio/account detection, History/Search currency selector and transfer rows, the
  Search medio/account/type filters, VoiceOver announcement of a row's medio, and the installation
  node's exclusion from iOS backups. Statistics too: tab, Home card, scopes, dimensions, category sheet
  with View movements, and the Vico charts' animation and column taps. Voice dictation too, with its
  own plan in [tasks/voice-dictation.md](tasks/voice-dictation.md), including a sentence with a
  3-second pause: `IosVoiceDictation` sends no `Pause` or `Segment` yet, so if the on-device
  recognizer restarts its transcription after a pause, map its per-pause results to those events.
  Precise management evidence lives in [Manage movimientos](features/manage-movimientos.md#verification-boundaries).
  Error reporting too: link Sentry Cocoa through Xcode (the user's step), replace the iOS no-op sink
  (`ReportingModule.ios.kt`) with the real one and upload dSYMs; see
  [Error reporting](features/error-reporting.md). The iOS sink must reproduce `ReportScrub`, the
  consent gate in `beforeSend` and the cached-envelope purge, which live in `androidMain` today, with
  the same tests.
  Compilation does not establish runtime behavior; follow the physical-device policy in `AGENTS.md`.

## Media

- **Legal links are placeholders** — The welcome screen's Terms and Privacy Policy open
  `https://example.com/tallybook/...` (`LegalLinks` in `LegalNotice.kt`). Publish both pages and set the
  real URLs before any release.

- **Onboarding device check** — On the Xiaomi, signed out: the guest account card, the Drive screen with
  its loading button, the neutral Google button, a remembered account opened from Profile, and the "Google
  Drive connected" snackbar, in light and dark, with enlarged text and TalkBack. Watch whether that
  snackbar flashes before the sheet that offers to add guest data to an account already on the phone. See
  [Access, association and backup](business-logic.md#access-association-and-backup).

- **Search scale budgets** — The instrumented suite runs on the Xiaomi (runner recipe in
  [AGENTS.md](../AGENTS.md#2-comandos--exactos-con-flags)): 1228/1228 pass. `SearchVolumeDeviceTest`
  seeds 2,000 movimientos and 200 transfers in test-owned storage and asserts complete row counts,
  scroll checkpoints, bottom-bar clearance and subscription start/stop counts. It only records latency
  and memory (last run: reads 14–67 ms, filter settle 154–268 ms, rapid text 2.7 ms on the main queue,
  Java heap 38–49 MB, PSS 199–243 MB); pending is agreeing on budgets for them and asserting them.

- **Accounts acceptance gaps on Android** — On the confirmed Xiaomi, check the CSV export of
  accounts, medio and transfers. TalkBack (a row's medio, `CuentaBalanceRow`, the medio
  control) and enlarged-text/dark-theme passes on Accounts and the medio control are pending. The
  installation node's exclusion from auto backup and device transfer is covered only by host tests of
  the extraction rules. See [Accounts](features/accounts.md#verification-boundaries).

- **Management and Statistics accessibility on Android** — Verify TalkBack announcements/focus and
  enlarged-text snackbar, Undo, Close and sheet-action reachability on a confirmed physical device.
  Manual Xiaomi main-flow checks do not establish these cases; see
  [Manage movimientos](features/manage-movimientos.md#verification-boundaries). Statistics needs the
  same passes: TalkBack on the chart summaries and the category sheet, and enlarged text on its cards
  and rows. TalkBack reads change labels like "▲ 12%" literally.

- **Taxonomía detallada de errores** — `DataError` arranca con `Local`/`Unknown` en
  `docs/tasks/fundacion/wave-1/task1/task.md`; falta expandirlo (causas de red granulares, mapeo a
  mensajes localizados para el usuario) cuando exista una pantalla real que muestre errores — primera
  feature con red (Auth+Drive) o la primera con estados de error en UI (movimientos).

- **El `actual` de `ioDispatcher` en iOS no está testeado** — `DispatcherModuleTest` vive en
  `androidHostTest` y afirma `assertNotEquals(io, default)`, que en iOS es falso (ahí `ioDispatcher` es
  `Dispatchers.Default`). Mover el test a `commonTest` requiere reescribir esa aserción.

## Baja

- **Google linking follow-ups** — `AndroidGoogleAccessClient` has no unit tests beyond the silent
  authorization mapping; its flows were verified only by hand on the Xiaomi. The Testing OAuth client shows Google's unverified-app
  warning and expires test-user grants after seven days until branding is verified at Play readiness.

- **Error reporting follow-ups** — Production repositories default `failures` to
  `DataFailureReporter.None`, so a DI binding that drops `failures = get()` silently stops reporting
  (the Koin test covers Movimiento, Transferencia and Recurrencia only). The "Enviar reportes de
  errores" switch still shows where the sink is a no-op (iOS, builds without a DSN). Events beyond the
  50-event hold queue during a slow first start are dropped. See [Error reporting](features/error-reporting.md).

- **Flaky `AccountsViewModelTest`** — Failed once in a full host run and passed on rerun; the failure
  pointed at a Koin scope leaking from `LocalDataBootstrapper`. Seen again once (`UncaughtExceptionsBeforeTest`)
  during Drive increment B stage 1, never reproduced.

- **Filtered host runs mixing Robolectric and JDBC tests** — A `--tests` filter that runs a plain-JVM
  JDBC test after a Robolectric class can fail with "No suitable driver found for jdbc:sqlite:"
  (`DriverManager` under Robolectric's class loader); the full suite is green. Register the driver
  explicitly in the JDBC test helpers or isolate the Robolectric classes.

- **Search query-change scroll** — `SearchRoute` resets the list with `scrollToItem(0)` when the
  query changes; like the first-entry focus bug, it can wait forever if the list was never measured
  (a restored Search showing a changed query). Switch it to `requestScrollToItem(0)`.

- **Smart entry polish** — The iOS microphone and speech-recognition prompts are English only: localizing
  them needs an InfoPlist string catalog added to the target in Xcode. The sentence step's root is
  focusable to keep Android from auto-focusing the input, which adds an unlabeled focus stop;
  replace it during the TalkBack pass. A sheet session left open across midnight resets Fill manually
  and Discard to the session's opening date. Native-speaker review of es-AR and pt-BR entry copy is
  pending. See [Add movimiento](features/add-movimiento.md#verification-boundaries).


- **Profile polish** — A Dark/Light override on the opposite system theme shows default status-bar
  icons until the first composed frame; language options do not expose their locale to TalkBack;
  the Android save to Downloads has a host test against a fake provider and was checked on the Xiaomi;
  opening a comma-decimal export in a spreadsheet and exporting transfers are still unchecked on a device.
  TalkBack and enlarged-text passes on Profile are pending. See [Profile](features/profile.md).

- **Unified Custom date-range picker** — Deferred by the user. Replace Search's two labeled date
  controls with a reusable range selector when prioritized. Existing API and compilation evidence,
  adaptation requirements and runtime limits live in the
  [range-picker analysis](features/search.md#custom-range-picker-feasibility).

- **Accounts follow-ups** — Not in the delivered scope, still wanted:
  - Exchange rates and FX conversion between currencies.
  - Transfers between own accounts from the sentence dialog.
  - Investment and asset accounts.
  - Excluding an account from totals.

- **Sync follow-ups** — After the Google + Drive increment B
  ([feature](features/google-drive-backup.md)), which built the outbox and row-level merge:
  - Tombstone compaction (tombstones are never purged today).
  - Per-year archive bases, without locking past years (merge stays independent of file grouping).
  - Resumable upload for bases; trigger: a measured base above 4 MiB (the multipart cap is 5 MB;
    the generated 10k/20k/50k run measured about 91 B per movimiento, so 4 MiB is about 46k
    movimientos and the cap about 54k).
  - Background upload with WorkManager (today: foreground, ON_STOP flush and reopen).
  - A local redacted sync log for "Report a problem"; trigger: a sync problem report that the
    breadcrumbs could not explain.
  - Erase marker housekeeping. Markers are never deleted (about 600 bytes each, so an offline phone can
    return after months and still find one); trigger: a measured account with more than a few hundred
    markers. Never delete before then.
  - A closed-app Drive erase (WorkManager) so an interrupted erase does not wait for the app to reopen;
    trigger: people interrupting erases often.
  - A "data on this phone" screen listing hidden accounts' datasets with a per-account local removal, and a
    masked email hint for each retained account (only the subject is kept today); trigger: a person with
    a hidden account they cannot sign in to, or storage growth (about 91 B per movimiento, 10k movimientos
    about 0.9 MB per account).
  - Erasing an account's Drive data from a phone that has no local dataset for it (not offered today).
  - An optional, explicit "revoke Tallybook's Drive access" action with its account-wide warning (the erase
    never revokes it); the production deletion page for Play readiness reusing the erase pathway.
  - Native-speaker review of the new es-AR and pt-BR copy of the erasure, the notices and the lock messages.
  - Device check of Back on the bare "Estamos borrando…" screen of a resumed erase (host-tested only; a
    user-started erase keeps the busy final dialog on top, which ignores Back). Low risk: the plan is
    persisted and resumes on the next open.
  - A sheet or dialog window already open when a blocking screen appears (a background convergence, resume
    or whole-copy replace) stays above it and is not covered by its Back, focus or semantics blocking.
  - A Retry tap can wait without visible progress while a silent erase resume holds the resumer.
  - A newer-app join stays remembered if the failing file appeared after the recorded listing and is later
    removed without a compaction (unreachable today: no path deletes a change file without compacting).
  - The iPhone's user-assigned device name needs an entitlement, so the notice on other devices reads
    "iPhone"; trigger: that proves too vague.
  - Low priority — recurrencia template moving back after a stale offline confirm (accepted in
    stage 3; see [Recurrentes](business-logic.md#recurrentes)). Proposed fix: a merge repair
    "`proximaFecha` ≥ the day after the latest occurrence whose derived movimiento exists (live or
    tombstoned)", deterministic from merged rows like the other repairs; trigger: a person confused by
    a paid occurrence asking to be paid again.

- **Sentence amount above the cap** — The phrase parser still detects amounts above
  `Money.MAX_MINOR_UNITS`; only Save routes them to the form's amount error. Reject or flag them at
  detection so the dialog and the review do not show an amount that cannot be saved.

- **Compatibilidad de Detekt con Gradle 10** — Detekt 1.23.8 no produce hallazgos, pero su plugin
  invoca `ReportingExtension.file(String)`, API deprecada por Gradle 9 y eliminada en Gradle 10. La
  siguiente línea de Detekt todavía es 2.0 alpha; migrar cuando publique una versión estable compatible,
  antes de actualizar el wrapper a Gradle 10. Referencia:
  <https://github.com/detekt/detekt#requirements>.

- **CI (GitHub Actions)** — build + test en cada push. Se implementa cuando haya valor real que
  proteger (colaboradores o releases reales), no antes.
