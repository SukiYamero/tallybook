# Profile and preferences

Profile is the fifth bottom-navigation position (Home, History, Add, Statistics, Profile): a retained
primary destination whose root Back returns to Home. The user accepted the Android flow; the reviewed
implementation is integrated into `main`. [Business logic](../business-logic.md#moneda-e-idioma) owns
currency, language and theme rules and the [CSV export](../business-logic.md#csv-export); [UI architecture](../ui/architecture.md#tallybook-destination-rule)
owns the destination set and modal admission.

## Sections

- **Your data.** The account card (a guest sees the title "Cuenta de invitado" and that records stay on the phone, with
  "Conectar Google Drive" where Google is available, which goes straight to the Drive screen of a remembered
  account), the Accounts, Categories and Tags
  cards (secondary destinations described in [Accounts](accounts.md),
  [Custom categories](custom-categories.md) and [Tags](tags.md)), and CSV export.
- **Account and backup.** The card shows the guest, or the linked Google account as "Google Drive conectado"
  with the Drive logo and the email under the description (rules in
  [Access, association and backup](../business-logic.md#access-association-and-backup); the engine in the
  [Google access and Drive backup](google-drive-backup.md)). Backups run on their own, so routine states
  (backed up, waiting, backing up, offline) show nothing; a state that needs the person shows its message and
  its fix ("Reconectar Google Drive", "Liberar espacio", "Reintentar"…). Its actions sit at the end of the card,
  "Cerrar sesión" last. The erase card is the last element of the screen, below the error-report switch: a
  guest sees "Borrar datos de invitado", a linked account "Borrar datos".
  - "Cerrar sesión" goes to the welcome screen. While moved guest data has no verified backup it is refused with a
    message chosen from the network at the tap ("Conéctate a internet para terminar de pasar tus datos a tu cuenta…"
    offline, "Todavía no terminamos de pasar tus datos a tu cuenta…" otherwise), and an online refusal also tries a
    backup.
  - "Borrar datos" is a button while the phone is online; offline it is a non-interactive row with an information icon
    and "Requiere conexión a internet" (read by TalkBack as one text). It opens two confirmation dialogs, then the
    account chooser. A failure shows a snackbar and leaves "Borrar" available. A finished erase ends on the welcome screen
    and an interrupted one resumes by itself, with nothing to press (see the rules).
  - While this phone reacts to an erase made from another device, the backup status reads "Actualizando tus datos.".
- **Preferences.** Main currency and language open one shared option sheet; theme (System, Light,
  Dark) is an inline segmented control. All three persist in DataStore and the screen renders the
  stored values, never an optimistic copy. A failed write shows an error under its own row; a read
  failure disables editing and offers Retry.
- **About.** The platform app version and the "Reportar un problema" row, then `ErrorReportsSwitch`, the
  error-report switch, followed only by the erase card. Both are described in [Error reporting](error-reporting.md).

## Integration

- `ProfileViewModel` owns one sheet state (kind, opening snapshot, closing) admitted through
  `PrimaryModalCoordinator` via the shared `DestinationModalController` seam that Search filters also
  use. Tabs, new modals and shell feedback such as Undo wait until the sheet reports it is hidden.
- `AppDisplayViewModel` resolves theme and language at the root before the first frame.
  `TallybookTheme` receives the resolved theme; the platform entry aligns system bars (Android
  `enableEdgeToEdge` styles, iOS `overrideUserInterfaceStyle`).
- Language uses the Compose Multiplatform `LocalAppLocale` workaround
  (<https://kotlinlang.org/docs/multiplatform/compose-resource-environment.html>) behind
  `ProvideAppLocale`. Android updates the process default and provided `Configuration` in place, keeping
  navigation and screen state; iOS writes `AppleLanguages` and recreates the subtree, returning to Home.
  After each applied locale, `CategoriaRepository.localizeSeeded` rewrites seeded category names and
  skips the write when nothing changed. Region-based currency inference reads the device locale, not
  the override.
- CSV export reads one database snapshot and builds an RFC 4180 document (UTF-8 BOM, CRLF,
  formula-injection guard, unsigned amounts with `Moneda.scale` decimals, localized headers) on the
  computation dispatcher. `CsvFormat` picks `;` and decimal commas when the device region's decimal
  separator (`DeviceDecimalSeparatorProvider`, read at export time) is a comma. `MovimientoExporter`
  delivers it: Android inserts a pending `MediaStore.Downloads` row, writes it and publishes it (a
  failure deletes the row), then Profile shows the "saved to Downloads" snackbar; iOS writes
  `exports/<owner>/` (the newest copy per owner, `guest` or the account's tag) and opens a
  `UIActivityViewController`.

## Verification boundaries

The final tree passed 435 shared host tests with zero failures, Detekt, ktfmtCheck, the Android debug
APK and Native production compilation. Two independent reviews ran; confirmed findings (modal admission,
a sheet stuck closing after a read failure, unknown display values hiding the currency) were fixed and
covered by tests. Manual checks on a physical Xiaomi covered currency switching across Home/History/
Search, theme with status-bar icons, in-place language switching including category names, restart
persistence, CSV content, and tab navigation after sheets close.

Not covered: iOS runtime (tracked in the [backlog](../backlog.md)), a comma-decimal export opened in a
spreadsheet, TalkBack and enlarged-text passes on this screen.

## Pending in Profile

Biometric/PIN lock is deferred. First day of week was rejected because History weeks are month-bound.
