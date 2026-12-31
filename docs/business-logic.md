# Business logic — Tallybook

Única referencia de reglas de negocio del dominio, compartidas por Android e iOS vía `shared/commonMain`.
Se actualiza en el lugar a medida que la lógica cambia — no se duplica en otro `.md` ni se versiona por
decisión histórica (eso lo cubre git).

## Qué es la app

App de finanzas personales tipo budget/wallet para Android e iOS. El objetivo es que el usuario entienda
mejor sus finanzas — en qué gastó, cuánto ingresó, cómo queda su balance — no reemplaza un banco ni
sincroniza cuentas bancarias reales.

## Movimiento (gasto o ingreso)

Un **movimiento** registra un gasto o un ingreso.

- **Obligatorios**: tipo (gasto / ingreso), monto, fecha, cuenta, medio de pago y exactamente una
  categoría. La moneda es la de la [cuenta](#cuentas): el movimiento no guarda una moneda propia. El
  monto es positivo y no supera `Money.MAX_MINOR_UNITS` (10^15 unidades menores), el mismo tope de las
  transferencias y del saldo inicial de una cuenta (en ambos signos).
- **Opcionales**: tags (ver [Category and tags](#category-and-tags)), título y descripción, de hasta
  180 caracteres cada uno. El título nombra el
  movimiento (en la creación por frase es la frase escrita); la descripción agrega contexto extra si
  el usuario quiere. `createdAt` es metadata técnica para ordenar de forma estable, no un campo
  solicitado al usuario.
- **Tarjetas**: toda tarjeta de movimiento (Inicio, Historial, Buscar) muestra el título, o el nombre
  de la categoría si no hay título, en hasta dos líneas, debajo la descripción en una línea con un
  tamaño menor (sin descripción esa línea no aparece) y al final el monto, precedido por el ícono del
  [medio de pago](#medio-de-pago), que se anuncia con su nombre. La tarjeta no muestra la fecha (Historial
  y Buscar ya agrupan por día), la cuenta ni los tags. El texto completo se ve al abrir la tarjeta.
- **Signo del monto**: el signo va antes del símbolo de la moneda (`-$ 25,00`, `+$ 5.000,00`), el orden
  de CLDR que siguen las apps bancarias y de finanzas.
- La categoría es obligatoria en el dato, no en la interacción: si el usuario guarda una creación sin
  elegir ninguna, el movimiento queda en la categoría de sistema **Otros** y se marca como pendiente
  de completar (ver [Categorías](#categorías)).

### Natural-language entry

Creation starts from one sentence that describes the movimiento ("Gasté 20.000 en cine ayer"). The
app derives the draft from it and the user confirms or refines it; the manual form stays available.

- The entry is a centered modal dialog anchored near the top, so the keyboard never moves it. It
  opens without focus or keyboard: the user sees the input, whose placeholder is a localized example
  with an amount formatted for the primary currency, and taps it to type. The sentence respects the
  title length limit.
- Below the input, a "Detected" area appears once the sentence has text and goes away if it is
  cleared. It shows tipo and fecha (their defaults, gasto and today, until the sentence says
  otherwise), the amount when found (otherwise a note that it was not detected), the Medio and
  Account sections, a "Category" section and an optional "Tags" section below it. Values update while typing; nothing is persisted
  until Save. While the user has not touched the category, the sentence owns it: the high-confidence
  category shows selected and the other suggestions stay visible but dimmed. Tapping a dimmed
  suggestion switches to it; the × on the selected one clears it. The first manual choice hands the
  category to the user, and later sentences or Continue no longer replace it. Tags follow the same
  ownership: tags the sentence detected stay owned by it until the user adds or removes a tag. Medio
  and account have their own owners (see [Selection in entry and editing](#selection-in-entry-and-editing)).
- The Continue action is pinned in a footer under the scrolling content, so it stays visible with
  the keyboard open. Inside the scrolling area, below the Detected card, an "or" divider introduces
  voice dictation, followed by a secondary "fill manually" action that opens the empty form. Fill
  manually drops everything the sentence derived but keeps the category and tags the user picked by
  hand in the dialog.
- **Voice dictation** fills the same sentence, so everything below applies to dictated text too.
  - Recognition runs only on the device (Android's on-device `SpeechRecognizer`, iOS
    `SFSpeechRecognizer` with on-device recognition required): the sentence describes the user's
    money and never reaches a speech server. Without an on-device recognizer the microphone shows as
    not available on this device.
  - Language models ship separately (a phone set to English may only have en-US). On Android 13+
    the app checks them before listening: another installed region of the same language is used
    as is; a missing one is requested from the system, which asks the user to confirm the download,
    and the app says to try again once it finishes. A language the device cannot recognize offline
    says so.
  - The recognizer's language follows the app language with one fixed variant each: Spanish (es and
    es-AR) dictates es-ES, English en-US and Portuguese pt-BR, the variants most offline recognizers
    can install. An installed model of another region of that language is used instead when present.
  - The microphone is held to talk: pressing it starts listening and letting go ends it, keeping what
    was heard. Sliding the finger off it does not end it, nor does the dialog scroll under it; 30
    seconds does. The app asks the recognizer to wait through pauses of up to 10 seconds, but some
    devices may still end listening sooner. Recognizers that restart their text after a pause
    (Google's on-device one does, and on Android 13+ it is asked to report each stretch) still
    produce one sentence: every stretch of the press is joined in order. When it is unclear whether
    new words replace or follow the previous ones, the previous ones are kept, so a pause never
    loses words. Listening goes on 0.7 seconds after the finger lifts,
    because people let go while saying the last word. The disc turns green, and the caption asks to
    speak, only once the microphone is open; until then it says to wait. Screen readers, which
    cannot hold a press, toggle listening with their activation instead.
  - Sliding the held microphone 96 dp to the left cancels at once, as in messaging apps. While it
    can be cancelled, a guide left of the disc shows "Slide to cancel" with chevrons lighting up
    toward the left; the caption under the disc keeps saying to let go to finish. The disc follows
    the finger and fades, the phone vibrates, listening stops and the sentence returns to what was
    typed before the press, without a notice; lifting the finger afterwards does nothing. A shorter
    or sideways drift keeps listening. Screen readers get a "Cancel dictation" action while
    listening, and the guide is hidden from them. Once the finger has lifted, what was said is the
    user's text: neither the release tail nor an ended dictation can be cancelled.
  - The first press asks for permission (on iOS, speech recognition and then the microphone) and
    does not listen; after granting it, the next press does. A refusal explains why it is needed; a
    second refusal, or a denial iOS already remembers, offers the app settings instead.
  - Dictated words extend whatever was already typed and appear in the sentence while the user
    speaks. The Detected card keeps the visibility it had when the press began, so the microphone
    never slides from under the finger; it updates once the final result arrives. Hearing nothing,
    as after a quick tap, asks to hold the microphone while speaking; a failure keeps the text and
    says it can be retried.
  - Typing, Continue, Fill manually, Discard, closing the dialog or leaving the app stops listening at
    once.
- Line breaks typed or pasted into the sentence become single spaces. Clearing the sentence also
  clears what it derived (tipo, amount, fecha, título, descripción, the sentence-owned category and
  tags, and a sentence-owned medio and account, which return to the default selection), so the dialog
  counts as clean again even after a Continue and Back; a category, tags, medio and account picked by
  hand remain.
- Tapping outside or the Back gesture closes the dialog directly while the sentence is blank;
  otherwise it asks to discard first. Continue parses the sentence once, writes tipo, monto, fecha,
  medio, cuenta, categoría and tags (each unless the user took it over) and título into the draft (replacing earlier
  derived values), closes the dialog and opens the summary. A description typed in the form is
  kept.
- **Tipo**: expense and income verbs in every supported language decide it (`gasté`, `pagué`,
  `me cobraron` → gasto; `recibí`, `me pagaron`, `cobré`, `vendí` → ingreso). Without a verb, an
  income category suggestion selects ingreso; otherwise gasto.
- **Monto**: digits with the draft currency's group/decimal separators (a space, as dictation writes
  "50 000", groups only before exactly three digits), a currency symbol,
  multipliers (`k`, `mil`, `millón`/`millones`, regional slang such as `lucas` or `palos`) and basic
  number words. A separator followed by exactly three digits groups; any other separator is decimal.
  The draft currency is the selected account's: the sentence is read again in another currency when
  the account it names is in one. While the amount is sentence-owned, choosing another account
  re-derives it from the sentence in that account's currency; a typed amount keeps its value,
  reformatted for the new currency, and Save validates it against that currency's scale (CLP has no
  decimals). When several candidates remain, the largest one wins and the summary flags the amount
  for review. No amount leaves the field empty and required; the dialog and the summary say it was not
  detected, and the summary points to Edit movimiento. The parser does not apply the amount cap; Save
  routes an amount above it to the form's amount error.
- **Fecha**: today, yesterday, the day before yesterday, a weekday (its most recent occurrence, today
  included) and explicit day/month dates (day-first except in English). A day without month resolves
  to its most recent past occurrence. Future expressions are ignored and the date stays today.
- **Frecuencia**: a stated cadence turns Repetir on with the matching frecuencia when the sentence
  continues, unless the user already switched Repetir or picked a frecuencia, which then stays theirs.
  - 7 days, a week or a weekday ("todos los lunes", "every monday", "toda segunda") → Semanal;
    28–31 days, 4 weeks or a month ("cada 30 días", "todos los meses", "al mes", "per month",
    "todo mês") → Mensual; 365–366 days, 52 weeks, 12 months or a year → Anual. Adjectives
    ("mensual", "weekly", "anual") count too, but the first stated interval wins over them
    ("compra semanal cada mes" is Mensual). A bare number before "every month" is the amount;
    only a marked day ("el 5 de cada mes", "the 1st of every month") is the day of the month.
  - A weekday or a day of every month ("el 5 de cada mes") also sets the fecha to its most recent
    occurrence when the sentence names no date.
  - Any other cadence ("cada 15 días", "quincenal", "trimestral") leaves Repetir off and the summary
    says that Repetir only works weekly, monthly or yearly.
  - Interval phrases leave the subject, so their numbers are never the amount or a date; a lone
    adjective stays in it because category keywords use it ("compra semanal").
  - A price per day ("200000 por día") and a duration ("curso de 12 meses") are not recurrences.
- **Título**: the sentence as typed, trimmed and with repeated whitespace collapsed, like every
  optional text. Parsing never rewrites what the user wrote. The
  description starts empty; it is optional extra context the user adds in the form.
- **Categoría**: the suggestion engine below runs on the sentence without its verb, amount, date
  and stop words. A high-confidence result is preselected; other results appear as dimmed
  suggestions that replace the selected category when tapped. Without a selection at Save, the
  movimiento falls back to Otros.
- **Tags**: the sentence selects existing tags whose full name appears in it as whole words, compared
  with the shared search normalization. Detection never creates a tag.
- **Medio and account**: detected in every supported language, with the vocabulary owned by
  `PhraseLexicon` (`medioWords`) and compared after the shared search normalization.
  - Method phrases ("en efectivo", "con débito", "tarjeta de crédito", "por transferencia", "pix",
    "credit card", "cartão de débito"…) select their medio.
  - A card without its kind ("con tarjeta", "with my card", "no cartão") decides no medio and offers
    Débito and Crédito. Two different explicit methods in one sentence decide none and offer both.
    A phrase naming the kind wins over a generic card mention that overlaps it.
  - A method mention directly after a negation ("no", "sin", "not", "without", "sem", "não") decides
    nothing and leaves the subject, as do "sin tarjeta" and "sem cartão".
  - A card that is the thing being paid is not a method: one preceded by "de", "pago", "pagar", "pay",
    "fatura", "factura" or "cuota", by a determiner with no method preposition ("pagué la tarjeta de
    crédito") or followed by "bill", "payment" or "statement" stays in the subject for the category
    suggestion. Category phrases that contain a method word ("cash back", "petty cash",
    "transferencia recibida") are never methods.
  - A live, non-archived account whose full name appears as whole words is selected. Where names
    overlap the earliest, then the longest, owns the words; the earliest named account wins and other
    named accounts are offered. A name shared across currencies resolves to the primary-currency
    account, otherwise it stays undecided and offers the candidates. An account name never becomes a
    date or an amount and leaves the subject.
  - A named account outranks method words: its type implies the medio (`TipoCuenta.defaultMedio`:
    Efectivo, Crédito, and for a bank account Débito on a gasto and Transferencia on an ingreso),
    except that a transfer word with a bank account selects Transferencia. A contradicting method word
    is dropped. Every result is adapted to the final tipo.
  - Words are consumed in a fixed order: tipo verbs, method phrases (before account names, so "en
    efectivo" is not split by the seeded "Efectivo" account), account names, recurrence, fecha,
    monto; the rest is the subject. Quantities are decided while the monto is read, among the
    numbers the earlier steps left free.
- **Quantities** (single and split sentences): a whole number below 100 written without separator,
  symbol, decimals or multiplier, directly followed by a word that is not a stop word ("en", "de",
  "por", "on", "for", "no"…), a multiplier, a currency or a part connector, is a quantity when the
  sentence has at least one amount candidate that is not quantity-shaped. A quantity is not an
  amount and stays in the título and subject ("compré 2 hamburguesas por 20 mil" → 20.000, no
  flag). It raises the ambiguous-amount flag only when its value is at least the chosen amount's
  ("paid 45 dinner, 5 dollars tip" → 5, flagged): it may have been the amount. A sentence whose
  candidates are all quantity-shaped keeps the largest as the amount.
- The summary is a tall bottom sheet titled as a review-and-confirm step. It only reviews: labeled
  sections show tipo and fecha (prominent), the amount and the title, and the only choices it offers
  are medio and account, the category with its suggestions and the optional tags. It has no text
  input; the description lives in the form. Its two
  equal-level actions, separated from the content by generous space, are Edit movimiento (left),
  which opens the complete form with the same draft, and Save (right). Save with an invalid required
  value opens the form with that field's error and focus instead of persisting. Back returns from
  the form to the summary (when reached through it); Back from the summary reopens the sentence
  dialog, preserving the draft and the typed text.
- A non-empty sentence counts as an unsaved change for the existing dismissal guard. Editing an
  existing movimiento keeps opening the form directly.

### Learning from corrections

Every field the user sets by hand between Continue and Save of a sentence-created movimiento is
recorded on the device, and a correction repeated for the same words becomes a personal rule.

- A correction is a difference between what the sentence derived at the last Continue and what Save
  persisted, for a single movimiento or each part of a split sentence. Compared fields: tipo, monto,
  fecha, categoría, medio, cuenta, frecuencia, the título's words and, for split sentences, the
  structure (parts joined or removed). Only fields the user set by hand count: a default (default
  cuenta and medio, Otros) or a value another change overwrote as a side effect (a medio pick that
  swaps the cuenta, a cuenta or tipo change that adapts the medio) is not a correction. A hand pick
  counts even when it equals what the app proposed, because it confirms the value; picking a dimmed
  category suggestion or a medio the sentence left undecided is a correction.
- Only the add flow records. Editing a saved movimiento, confirming a recurrencia occurrence, Fill
  manually and a form opened without a sentence record nothing. A título rewritten beyond recognition
  (more than half of its words changed) records no título correction.
- A record holds the sentence's subject words (normalized like category suggestions, never the
  amount or the whole sentence), the field, the parser's own reading (`leido`), what the app proposed
  after rules (`propuesto`), the saved value (`guardado`), whether the sentence was dictated or typed,
  and the creation time. Values are stable identifiers (enum names, category and cuenta ids, minor
  units with currency, ISO dates). Records are written after a successful save, in their own
  transaction; a failed record write never affects the save. They are a stamped root entity, excluded
  from CSV export and every user-facing count, and never pruned; rules ignore records older than 180
  days. Records stay on the device and are never sent to a Tallybook server; like all app data, they
  are included in Android's own backup and device transfer.
- Learned fields: tipo, categoría, medio, cuenta and frecuencia; the rest are only recorded. A rule is
  (word, field, value) and exists when, among the live records of the last 180 days containing the
  word for that field, at least 2 have `guardado` = value and the most recent one does too (a later
  contradiction suspends the rule until two newer agreeing records). Records written by one save
  count once, so a word repeated across the parts of a split sentence is not a rule after one save.
  Words shorter than 3 characters never form rules.
- With one agreeing record the value is only offered: categoría as a dimmed suggestion chip and
  cuenta among the suggested accounts. Tipo, medio and frecuencia have no offered state; they are
  applied from the second consistent correction.
- When words of one sentence have rules with different values for a field, none applies and their
  values are offered (categoría, cuenta); the same value on several words still applies.
- A rule fills a field the parser left undecided. It overrides an explicit reading only when its
  agreeing records corrected that same reading, so "con débito" is never overridden by a habit.
  Categoría is gated the same way on the confident suggestion it would replace. A reading kept by
  this gate still gets the rule's value offered (categoría, cuenta).
- Order: tipo first (it depends on no other learned value), then categoría, cuenta, medio and
  frecuencia. A learned medio adapts to a learned or named cuenta when that cuenta's type accepts it;
  otherwise the cuenta's implied medio stays. A cuenta rule whose cuenta is archived or deleted is
  ignored, and rule values adapt to the final tipo like detected ones.
- Applied values are sentence-owned: a hand pick wins, and changing it records a new correction,
  which is how a rule is unlearned.
- Rules are computed in memory from the records and refresh when records change.

### Several movimientos

A sentence with several amounts offers one movimiento per amount, reviewed together and saved with
one tap.

- **Splitting.** Connectors are "y", "e", "and", "más"/"mas", "plus", "mais", "también"/"also"/
  "também", "+" and a comma that is its own token (a comma inside "1.500,50" is a decimal
  separator). Two consecutive amounts with a connector between them are cut there; two with no
  connector do not split. Text before the first amount belongs to the first part ("pan y leche 5
  mil" is one part). "y", "e" and "and" inside a spelled number are number connectors, never part
  connectors.
- **Cut.** Adjacent connectors ("y también", ", y") act as one. With several connector runs between
  two amounts, the cut is the run right before the next amount when only stop words, a tipo verb or
  shared words (medio, account, date, cadence) sit between them ("20 mil en cine y palomitas y 40
  mil en comida", "… y palomitas y con débito 40 mil"), otherwise the first run ("cine 20 mil y
  comida y bebida 40 mil").
- **Shared tail.** After the last amount, the first connector whose own chunk (up to the next
  connector) names a medio, account, date or cadence with only stop words, tipo verbs or charging
  words ("cargué", "carguei", "charged", "it", "them") before it starts the shared tail ("más lo
  cargué con la tarjeta de crédito"); it belongs to no part. Other trailing text stays in the last
  part ("… 40 mil en comida y bebida ayer"), and the date or medio it names is still shared. A
  connector run that ends the sentence ("… 30 mil y") is dropped.
- **Limits.** The sentence splits only into 2 to 10 parts. Otherwise, and when every amount
  candidate is quantity-shaped, it stays one movimiento ("cine y comida 60 mil", "2 hamburguesas y 3
  gaseosas por 50 mil").
- **Per part**: monto, título and categoría. The título is the part's own text with edge connectors
  and punctuation removed; the category comes from the suggestion engine on the part's subject. A
  part's amount is always re-read from its original segment, so editing its título never changes it.
  Tipo, fecha, medio, cuenta, frecuencia and tags are read from the whole sentence and shared.
- **Category by hand.** A category picked in the single Category section is not applied while the
  sentence is split; it returns if the draft goes back to one movimiento.
- **Detected card.** While split, it shows "N movimientos" with the total, the shared tipo and fecha
  and one row per part (amount, título, category; Otros reads as "no category"). Medio and Account
  stay and apply to all parts; the single Category and Tags sections are hidden.
- **Review.** Continue opens a review instead of the summary: the parts with their total (signed
  amounts in the shared currency; parts in another currency are excluded and the label says so),
  and the shared tipo, fecha, medio, account, tags and Repetir. A part's row shows amount, título and
  category (Otros reads as "no category"); an ambiguous part amount shows the amount-review hint and
  a diverged tipo shows under the título. The category tag opens a small sheet with that part's
  suggestions, clear and "Elegir" for the full picker; a manual pick hands the category to the user.
  Tapping the row opens the form for that part, whose primary action is Done: it validates and
  returns to the review without saving. A part may diverge (another fecha, cuenta, medio or tipo);
  later shared changes no longer touch the fields it changed, and a tipo-only edit does not freeze
  its cuenta.
- **Remove and join.** × removes a part; with one left the review becomes the normal summary. Join
  merges the parts into one draft: monto = sum, título = the whole sentence (after a removal, the
  remaining títulos joined with ", "), category = the shared one when all parts agree, otherwise none
  with the sentence's suggestions; per-part overrides are dropped. Join is disabled while a part has
  another tipo or currency. Join and remove-to-one keep the single hand-picked category and the
  parts' hand picks, restored on Back.
- **Save.** Save validates every part; the first invalid one opens its form with the field error.
  Valid parts are written atomically: all movimientos, or all recurrencias with their first
  movimiento, in one transaction, so a failure saves none and keeps the review. Repetir is shared:
  with it on, each part becomes a recurrencia. Parts are saved with `createdAt` 1 ms apart so History
  lists them in sentence order.
- **Back** from the review returns to the sentence dialog with its text; Continue rebuilds the parts
  and keeps a hand-picked category for a part with the same título.

### Category suggestions

Suggestions are computed on the device from the user's own history and a built-in keyword
dictionary. No text leaves the device and no separate learning store exists: saved movimientos are
the training data, so correcting a suggestion teaches the next one.

- Text is compared after the shared search normalization (case and supported accent folding), stop
  word removal and basic plural reduction.
- Signals, strongest first: an exact match with a previous title's subject; word-to-category
  associations learned from history, weighted by frequency and recency; dictionary phrases; then
  dictionary words and brands. Phrases outweigh their words ("cambio de aceite" → Transporte).
- Ambiguous words ("aceite", "oil", "óleo", "ticket", "gas") point at several categories and never
  produce a high-confidence result on their own; when unsure, the app offers up to three of them as
  suggestions instead of guessing.
- Learned word rules (see [Learning from corrections](#learning-from-corrections)) rank after the
  exact-subject history match and before the dictionary. A confident dictionary or word-history
  match is kept, with the learned category offered beside it, unless the rule was learned by
  correcting that same suggestion.
- Each past movimiento is one full vote for its category. When a clear majority of the past
  movimientos with exactly the same subject share a category, that category is the high-confidence
  suggestion.
- The dictionary covers every seeded category in all supported languages, with regional variants
  and common local brands, and points at the most specific category.
- High confidence means an exact history match or one strong dictionary match without a competing
  category. At most three suggestions are shown besides the selected category. Clearing a category
  the sentence suggested dismisses it: it is not offered again for the same subject, and a
  different subject starts clean. Otros is never suggested.

### Editing and deletion

Home, History and Search open the current persisted movimiento by ID. Missing records cannot be
edited or deleted; failed reads require Retry before mutation actions become available.

- Editing permits type, positive exact amount, civil date, medio, account, category, tags, optional
  title and optional description. The account can change only to one in the stored currency, so the
  currency, ID and `createdAt` remain fixed; an archived account stays valid while untouched. Amount
  input round-trips through the stored currency's scale and decimal separator without grouping or a
  currency symbol.
- Creation's validation and title/description normalization also apply to editing. Civil today/timezone
  is captured at editor entry and again on Save; future dates are rejected without silently changing
  the draft when the clock moves backward.
- The category picker selects exactly one existing category, parent or child, except Otros; choosing
  one replaces the current category and closes the picker. The editor always keeps one category and
  offers no way to clear it. An existing Otros or missing category remains visible and valid when
  untouched; a replacement must exist in the loaded catalog. Category and tag updates cannot
  overwrite typed input or clear an unretried save failure.
- Unsaved-change guarding compares input with its opening baseline. A valid normalized no-op performs
  no database update and closes the editor without saved feedback. A changed successful Save closes
  management; failure retains the draft for explicit retry. Saving a missing ID never inserts it.
- Selecting a movement opens its prefilled editor directly after the read succeeds. Cancel or Back
  closes the editor. Changed input first requires Continue or Discard; Continue preserves the draft,
  while Discard closes without saving. Scrim/drag uses the same draft guard. Nested selection surfaces
  close first; submission cannot be dismissed or repeated.
- Delete requires confirmation from the editor and commits immediately against the persisted row,
  without saving the draft first. Cancelling deletion retains all unsaved input. Invalid drafts and
  unavailable category catalogs do not block deletion. Pending confirmations and submission reject
  competing edits or mutations. The transaction validates that
  its captured row can be restored before deleting it; an ineligible legacy record stays intact.
  Failure keeps the editor and draft for retry. An already-missing record produces informational feedback.
- Deleting leaves a tombstone (see [Change stamps and tombstones](#change-stamps-and-tombstones)).
  Only the exact row captured by the delete transaction is eligible for Undo. Restore revives the
  tombstone with the same ID, all captured fields and a new stamp. An identical live row counts as
  restored without writing; a different or unreadable same-ID row, or a tombstone with different
  content, is a terminal conflict and is preserved.
- Restoring into an archived account is allowed and leaves it archived. An account that no longer
  exists gives `RestoreResult.MissingCuenta`: its own warning message, without Retry, releases the
  snapshot, and the money never moves to another account. An account whose currency changed, or whose
  type no longer takes the captured medio, is a conflict. Transfers share the same outcomes.
- Each feedback token owns at most one deleted snapshot, a movimiento or a transfer. Completed
  management outcomes wait in arrival order without replacing an earlier Undo. Only the visible token can claim its snapshot;
  Close or expiry releases that token's snapshot, while a fresh process or disposal of the owner
  releases the whole queue. The committed deletion remains applied until its own Undo succeeds.
  There is no user-visible trash or Undo for edits.
- Undo claims the token once before restoration starts. Late action/timeout callbacks cannot consume
  a claimed operation. Restore failure retains the snapshot for Retry; success or conflict releases
  it. Primary tabs can change during restoration, but new modal sessions wait until it finishes.
- SQLDelight emissions refresh list membership, counts and balances. Mutations preserve History
  selection and Search input/filters; normal list clamping may occur when rows disappear.

Presentation, feedback windows and lifecycle ownership live in
[UI architecture](ui/architecture.md#movimiento-management-and-feedback).

## Cuentas

A **cuenta** is where the money of a movimiento came from or went to. Balances are derived, never
stored (see [Balances and credit-card estimate](#balances-and-credit-card-estimate)).

- Fields: `id`, `nombre`, `tipo`, `moneda`, `saldoInicial`, optional `diaCorte`, `color`,
  `archivada`, `createdAt` and change stamps.
- `color` is a `CategoryTint` storage key, the same theme-token palette as categories, so it reads in
  light and dark. A new account starts with its type's color (`EFECTIVO` emerald, `BANCO` blue,
  `CREDITO` purple) until the user picks another; in-place creation from entry keeps that default.
  Changing it is a normal account update; upgrading existing data gave each account its type's color
  without a new stamp. Accounts rows and the account sheet show the account's icon
  in its color, and the entry selector and picker tint the type icon with it; movimiento rows do not
  show the account.
- Types: `EFECTIVO`, `BANCO` (bank or wallet: Nequi, Daviplata, Mercado Pago, debit cards) and
  `CREDITO` (credit card). An account has only a name: no card numbers or other sensitive data.
- `nombre` is trimmed, up to 30 characters and unique per currency among live accounts, archived
  included, ignoring case and supported accents. Creating a name that already exists offers the
  existing account. A tombstoned name can be reused and gets a new ID. Account names are not
  translated.
- `saldoInicial` is a signed exact `Money` in the account's currency. The form asks for an unsigned
  amount; for a credit card it is the opening debt, which the form state stores negated (the only
  place that conversion happens).
- `diaCorte` (1–31) is the statement day of a credit card and is accepted only on that type.
- Pickers, selectors and rows add the currency code to accounts outside the primary currency, so
  same-named accounts stay distinguishable.
- The default cash account has the deterministic ID `cuenta_efectivo_<moneda in lowercase>` and the
  name localized at creation ("Efectivo", "Cash", "Dinheiro"). Bootstrap creates one in the primary
  currency only while no live account exists (a fresh install); changing the primary currency never
  creates an account. If a tombstone holds that ID, the seed takes a generated ID instead.
- Locks, checked after the duplicate name: the currency is locked while any live movimiento or
  transfer references the account, and always for a default cash account, whose ID names its currency
  (`CuentaWrite.CurrencyLocked`); the type is locked while referenced, because stored medios were
  validated against it (`CuentaWrite.TypeLocked`). The account sheet shows locked type and currency as
  read-only before Save. In a Google account's data both are locked from creation, referenced or not:
  another device may already have recorded movimientos against them, and a merged change would
  reinterpret their amounts. The repository refuses the change (`CurrencyLocked`, `TypeLocked`) and the
  sheet shows both read-only before Save with a reason that does not mention movimientos, since it holds
  for an unused account too. A different currency or type means a new account. Everything else
  (name, opening balance, statement day, color, archiving, deletion) edits as before.
- Archiving removes the account from pickers and sentence detection; its balance still counts in
  totals and it stays under Archived in Accounts. Unarchiving is allowed. The last non-archived
  account cannot be archived or deleted.
- Deletion tombstones an account no live movimiento or transfer references; otherwise the sheet offers
  archiving, like custom categories. Being the last active account is reported before being in use.
- Upgrading existing data assigned every movimiento to the "Efectivo" account of its currency with
  medio Efectivo. A currency whose movimientos were all deleted got its cash account as a tombstone,
  so Undo of those rows is `MissingCuenta`.

### Accounts screen

Profile → Accounts, also opened from Home's balance card.

- A search by name, one total per currency with a live account, then the accounts grouped by type,
  each with its balance. Credit cards show the estimated debt (or a positive balance as credit in the
  user's favour) and this cycle's spending with the cycle's dates. Archived accounts sit in a
  collapsible Archived group. Without a search, the five most recent transfers follow.
- An account opens its sheet: edit, archive or unarchive, delete, "View movements" (Search with that
  account's currency and the account filter), "Move between accounts" and, for a credit card, "Pay
  card".

## Medio de pago

How a movimiento was paid or received (`MedioPago`):

| Medio | Compatible account types | Allowed for |
| --- | --- | --- |
| `EFECTIVO` | `EFECTIVO` | gasto, ingreso |
| `DEBITO` | `BANCO` | gasto |
| `TRANSFERENCIA` (paying or receiving from someone else) | `BANCO` | gasto, ingreso |
| `CREDITO` | `CREDITO` | gasto, ingreso (refund) |

- The repository rejects an incompatible medio/account/tipo combination, an archived newly chosen
  account and an account in another currency on edit; the UI never offers them.
- Changing a draft from gasto to ingreso while the medio is `DEBITO` changes it to `TRANSFERENCIA`
  on the same account.
- `TRANSFERENCIA` as a medio (money sent to or received from a third party) is distinct from a
  [transfer between own accounts](#transferencias); copy keeps them apart following
  [wording](wording.md#7-glosario-cuentas-medios-de-pago-y-transferencias).

### Selection in entry and editing

- Every creation and editing surface shows a Medio section followed by an Account section. Medio is a
  single choice among the medios the tipo allows. The account selector lists live, non-archived
  accounts compatible with the medio (in the editor, only in the stored currency); with one it shows
  it without a picker, with none it offers creating one in place: name, type preset by the medio,
  currency defaulting to the primary one and fixed to the stored one in the editor. An undecided medio
  blocks Save with a field error.
- Preselection without sentence evidence has one producer,
  `MovimientoRepository.defaultSelection(primary, tipo, medio?)`: one SQL read, no stored preference,
  returning a `CuentaSelection` (account, medio and the account's currency). The fallback order,
  restricted to accounts compatible with `medio` when given: with a medio only, the account of the
  newest live movimiento with that medio if it is live and active → the primary cash account → the
  first active cash-type account in the primary currency → the first active account in the primary
  currency → the first active account. Without a medio the newest movimiento is not used, so entry
  defaults to cash. The given medio is kept; otherwise the account gets
  `TipoCuenta.defaultMedio(tipo)`. The result is null only when no active account fits the given
  medio. The editor passes the stored currency as `primary` and drops a default in another currency.
- Ownership follows the tags model with three owners: `DEFAULT` follows the repository's selection,
  `SENTENCE` is replaced by every interpretation and `USER` survives both. Clearing the sentence or
  discarding returns to `DEFAULT`. Choosing a medio keeps a compatible account or takes that medio's
  default; choosing an account keeps a compatible medio or takes the type's default.
- If Save fails because the repository no longer takes the account, that becomes the account field's
  error; any other failure stays the shared save error.

## Transferencias

A **transferencia** moves money between two of the user's own accounts.

- Fields: `id`, `cuentaOrigenId`, `cuentaDestinoId` (different), `montoOrigen` (positive, origin
  currency), `montoDestino` (positive, destination currency; equal to `montoOrigen` and not asked when
  both accounts share the currency), `fecha` (civil date, not future), optional `descripcion` (up to
  180 characters), `createdAt` and change stamps. No category, tags or medio. Different currencies
  are allowed with a sent and a received amount; there is no exchange rate.
- A transfer is neither income nor expense: it never enters ingresos/gastos, category totals,
  suggestions or budgets. It changes the two account balances only.
- An archived account is rejected as a newly chosen side (insert, or an edit that changes that side);
  an edit keeps an unchanged archived side, and Undo restores into it.
- Transfers are created from Accounts ("Move between accounts" or "Pay card"), never from the
  sentence. Editing may change every field; currency rules apply per side. Deletion asks for
  confirmation and offers Undo through the same feedback queue as movimientos, with the outcomes in
  [Editing and deletion](#editing-and-deletion).
- The origin defaults to the newest live transfer's origin when it is active and not a credit card,
  else the primary cash account, else the first active non-credit account in the primary currency,
  then in any currency. With only credit cards there is no default.
- "Pay card" opens a transfer with the card as destination and the estimated debt as `montoDestino`.
  With a same-currency origin that is the only amount; with another currency `montoOrigen` starts
  empty. Paying a card is never an expense: its purchases were already recorded as gastos.
- Rows are neutral (no sign or income/expense color), show the route ("Nequi → NU") and the amount of
  the side being viewed.

## Balances and credit-card estimate

- `saldo(cuenta) = saldoInicial + Σ ingresos − Σ gastos + Σ montoDestino of incoming transfers −
  Σ montoOrigen of outgoing transfers`, over live rows of every date.
- The total balance of a currency is the Σ saldo of every live account in it, archived included.
- Credit card: `deuda = max(0, −saldo)`; a positive balance is shown as a credit in the user's favour.
- Cycle spending is the card's gastos minus ingresos (refunds) inside the current cycle. With
  `diaCorte = d` the cycle runs from the day after the previous statement date through the next one,
  today included when it is the statement date; a statement day past the month's end falls on its last
  day (31 → 30 April, 28/29 February). Without `diaCorte` the cycle is the calendar month. Debt and
  cycle spending are labelled as estimates, since the user may not record every purchase.
- All arithmetic is exact `Long` minor units in SQL `SUM()`; currencies are never added together.

## Moneda e idioma

Multi-moneda: COP, MXN, ARS, CLP, BRL, USD, DOP, PEN. Moneta hoy soporta COP, MXN, ARS, BRL, USD, PEN —
al portar, agregar CLP y DOP a la tabla de mapeo.

**Mecanismo** (portado de moneta, `src/lib/i18n/regionCurrency.ts` + `detectLocale.ts`): se lee el
locale del sistema una sola vez; idioma y región salen del mismo tag (`es-CO` → idioma `es`, región
`CO`); la región mapea a moneda por tabla fija (default `COP` si no matchea); el idioma determina los
strings de la UI. No hay selector de moneda al inicio — es inferido y se cambia después desde Perfil.
Cambiar la moneda principal no convierte montos ni crea cuentas: cada cuenta conserva su moneda, y
Home, la moneda inicial de Historial y Búsqueda y la preselección de un movimiento nuevo pasan a usar
la moneda elegida.

El idioma sigue al dispositivo salvo que se fije desde Perfil (`es`, `es-AR`, `en`, `pt-BR`). Los
nombres de las categorías predefinidas siguen el idioma activo; la moneda inferida no cambia con él.

## Home

- The balance card shows this civil month's balance in the primary currency, ingresos minus gastos, with
  those two as secondary values. Opening balances, transfers and other months never enter it. Its footer
  shows today's gastos in the primary currency: the same sum as the month's gastos over the single civil
  day, shown even when zero. Tapping it opens Accounts, which owns the total balance (see
  [Balances](#balances-and-credit-card-estimate)).
- Recent movimientos are the six newest whose account is in the primary currency, filtered before the
  limit and ordered by `fecha DESC, created_at DESC, id DESC`, so newer foreign-currency rows cannot
  hide eligible ones. Transfers are not listed on Home.
- "Your month in numbers" sits between the balance and the recent movimientos while this month has
  gasto in the primary currency: the three largest root categories of the month's
  [distribution](#statistics), every other one as a single rest share, and the month's pace when it
  applies. Tapping it opens Statistics with its retained selection. A failed read hides the card
  instead of becoming a Home error.
- While any [recurrente](#recurrentes) occurrence is pending, a compact row "N recurrentes por
  confirmar" sits under the balance card and opens Recurrentes. N counts occurrences, not
  recurrencias. It never changes the balance, the month's totals or the recent movimientos, and a
  failed read hides only the row.
- While any [budget](#presupuestos) is not fine, a compact row "N presupuestos para revisar" sits
  with the recurrentes row and opens Presupuestos. It never changes the balance, the month's totals
  or the recent movimientos, and a failed read hides only the row.

## Recurrentes

Rent, bills, salary and subscriptions repeat: the user registers one once and confirms each due date
with the real amount. An unconfirmed occurrence is never money that moved, so it counts in no saldo,
Home total, History, Search, Statistics or CSV export until it becomes a movimiento.

- **Template.** A `recurrencia` holds the movimiento fields (tipo, monto, cuenta, medio, categoría,
  tags, título, descripción), `frecuencia` (`SEMANAL`, `MENSUAL`, `ANUAL`), `fechaAncla`,
  `proximaFecha` and `createdAt`, with change stamps and tombstone like every root entity (see
  [Change stamps and tombstones](#change-stamps-and-tombstones)); `recurrencia_etiqueta` is its child
  table. `movimiento.recurrencia_id` (nullable) links a confirmed movimiento to its recurrencia.
- **Creating.** The creation form and the sentence summary offer Repetir (Mensual by default,
  Semanal, Anual); a sentence that states a cadence turns it on (see
  [Natural-language entry](#natural-language-entry)). Saving with it on creates the movimiento as
  usual plus its recurrencia in one write: `fechaAncla` is the movimiento's fecha and
  `proximaFecha` the first occurrence strictly after both that fecha and today. The editor of an existing movimiento never offers it.
- **Occurrences.** Occurrence n is `fechaAncla + n` periods, always counted from the anchor so it
  never drifts; a monthly or annual day past the month's end falls on its last day, like `diaCorte`
  (31 → 30 April → 31 May; 29 February → 28 February in non-leap years). Pending means every
  occurrence from `proximaFecha` through today, read from the injected civil day, never the clock.
- **Recurrentes (Profile, or the Home row).** Pending occurrences come first, oldest due date first
  across recurrencias, headed by their count; then every live recurrencia by next date. Only a
  recurrencia's oldest pending date can be acted on; later ones wait for it. With no recurrencia the
  section shows an empty state.
- **Pagado** confirms the oldest pending occurrence: the movimiento is created with
  `recurrencia_id`, the amount prefilled with the template's and the fecha with the due date, both
  editable (fecha up to today). A different amount also becomes the template's amount. Confirming late
  does not move it into another month, because its fecha starts at the due date, not today. **Todavía no** closes and leaves
  it pending. **Saltar** skips that occurrence without money. Pagado and Saltar each advance
  `proximaFecha` by one occurrence in one transaction and one stamp, and offer Undo.
- **Occurrence identity.** Pagado gives the movimiento an ID derived from the occurrence:
  `occ-` plus the first 32 hex characters of SHA-256 over `recurrencia_id`, `fechaAncla` and the
  occurrence date. Every device confirming the same occurrence writes the same row, so a merge keeps
  one movimiento; the anchor keeps a re-dated series from colliding with an earlier confirm. The
  derivation is fixed across devices, platforms and releases. If that ID already belongs to a live
  movimiento (another device confirmed first), Pagado writes nothing to it: the first writer's amount
  and fecha stay, the amount typed here is not applied (nor made the template's), only `proximaFecha`
  advances, a neutral notice says the date was already confirmed, and there is no Undo (it would
  delete the other device's entry). If it belongs to a tombstone (deleted on another device, or
  undone), Pagado revives it with the content confirmed here and offers Undo as usual. Pagado on one
  device and Saltar on another merge to the Pagado's movimiento. Movimientos confirmed before this
  rule keep their random IDs.
- **Stale confirm from an offline device (accepted limit).** `proximaFecha` follows the last write,
  not the furthest date: if one device confirmed several occurrences while another was offline, and
  the offline one then confirms an occurrence that is already paid, its later write moves the template
  back on every device and an occurrence already paid shows as pending again. Confirming it again is
  harmless: it is `AlreadyConfirmed`, adds no movimiento and advances the date. No movimiento is lost
  or duplicated.
- **Undo** of Pagado or Saltar restores `proximaFecha` and the amount and tombstones the created
  movimiento, only while neither the recurrencia nor that movimiento changed since (compared by
  stamp); otherwise nothing is written and the conflict feedback says so.
- **Template problems.** Pagado only takes amount and fecha. An archived or deleted cuenta, or a
  hidden or deleted category, makes the confirm fail with a message that offers the recurrencia's
  sheet, where the template is fixed first.
- **Editing.** A recurrencia opens in the movimiento form, its date replaced by frecuencia and next
  date. Those two are locked, with the reason shown, while any occurrence is pending; saving a new
  frecuencia or next date re-anchors `fechaAncla` and `proximaFecha` on that date. Every other field
  can always change and applies to pending and future occurrences. Past movimientos never change.
- **Deleting** asks first and has no Undo. It tombstones the recurrencia; its movimientos keep
  `recurrencia_id`. Deleting or re-dating a confirmed movimiento does not bring its occurrence back.

## Presupuestos

A budget is a monthly amount the user assigns to a category. The goal is awareness, never
restriction: the app never blocks, delays or asks to confirm a save because of a budget, and its copy
is calm (no "alerta", exclamation marks or warning icons; see [wording](wording.md)).

- **Data.** `presupuesto` is a stamped root table (see
  [Change stamps and tombstones](#change-stamps-and-tombstones)) with `categoria_id`, `moneda` and
  `monto_minor` (> 0, capped by `Money.MAX_MINOR_UNITS`). At most one live budget per
  `(categoria, moneda)`, checked by the repository; creating one that exists offers the existing
  budget instead of a duplicate. A merge can leave two until its repair keeps the later one; reads
  and the creation check use the later-stamped one meanwhile. A budget exists on any category except Otros: predefined roots and
  children and custom categories. The currency is chosen at creation (the primary one by default; the
  selector appears only while live accounts exist in more than one currency) and is locked
  afterwards. A hidden category keeps its budget and keeps counting; deleting a custom category
  tombstones its budgets (see [Custom categories](#custom-categories)).
- **Spent** is the sum of live gastos in the budget's currency whose category is the budget's
  category or one of its children (a parent includes its children, a child only itself), with `fecha`
  from the first day of the current month through today. Ingresos, transfers and recurrente
  occurrences not yet confirmed do not count. Every read uses the injected civil day, never the
  clock, and sums are exact minor units. Parent and child budgets coexist and are evaluated on their
  own.
- **Remaining** is monto minus spent. **Per day** is remaining over the days left including today,
  rounded down to the minor unit, shown only while remaining is above zero.
- **States**, the first that applies: `OVER` (spent above monto); `NEAR` (spent at least 80% of
  monto; spent equal to monto is NEAR with nothing left); `PACE` (from day 8 of the month, spent
  above zero and spent over elapsed days times the month's days above monto; the day it would be
  reached is the first day `d` with spent over elapsed times `d` above monto, at most the month's last
  day); `FINE` otherwise.
- **Order** on screen: state (OVER, NEAR, PACE, FINE), then share spent descending, then category
  name.
- **Suggested amount** when creating: the average monthly gasto of that category (children included)
  in the chosen currency over up to the three latest whole months with any gasto in that currency
  among the previous five, the window [Statistics](#statistics) uses for pace; a month the category had
  no gasto counts as zero. Rounded up to two significant digits (420.337 becomes 430.000). No
  suggestion without such a month or when the average is zero. It is a tappable hint, never prefilled.

### Presupuestos screen (Profile, Home row, "Ver")

- Profile lists Presupuestos next to Categories and Tags. The header shows the month and the days
  left; a summary card says "Vas bien en X de N" (X counts FINE budgets). Each row is the category,
  "spent of monto" (amounts through the app-wide `Money.format()`), a progress bar colored by state
  (neutral, amber for NEAR and PACE, soft red for OVER) and one line:
  OVER "$ 20.000 por encima de tu presupuesto"; NEAR "Te quedan $ 30.000", or, with nothing left,
  "Ya usaste todo tu presupuesto de este mes"; PACE "A este ritmo llegarías al tope el día 22"; FINE
  "Te quedan $ 110.000 · $ 9.000 por día". Rows of a currency other than the primary show its code.
  Without budgets the screen invites creating the first one; a failed read shows a retryable error.
- Creating opens a sheet: category (the single-select picker, without Otros), the currency when
  applicable and the amount with the suggestion hint. Saving an existing `(categoria, moneda)` offers
  its budget to edit.
- A row opens its sheet: the amount (editable), delete with confirmation and no Undo (it tombstones
  the budget; movimientos do not change), "Ver movimientos" and the last six months as bars of
  monthly gasto with the current amount drawn as a dashed line. Past months are compared with the
  current amount because amounts are not versioned, and the caption "Dentro del tope en X de los
  últimos N meses" counts only closed months in which the user recorded some gasto in that currency (the running month
  is shown but not counted); with none, the caption is hidden. "Ver
  movimientos" opens Search filtered by the category (children included), the currency, type gasto
  and the current month (a [filter request](#search-and-filters)).
- The sheet keeps the shell covered until it is hidden, so the screen behind never flashes between
  sheet and navigation.
- "Ver" (from the notice) and the Home row open Presupuestos over the selected primary tab when the
  shell allows a secondary destination there, otherwise over Home, replacing an open secondary; Back
  returns to that primary's root.

### Notice after saving

- Raised after any successful save of a gasto: single creation, several movimientos, edit, and Pagado
  on a recurrente. Never after Undo, on transfers or on ingresos.
- Candidates are the budgets whose category subtree contains a saved gasto's category, in that gasto's
  currency, evaluated after the write, only for gastos whose `fecha` is in the current month (a
  backdated gasto, or Pagado on last month's due date, does not touch this month's budgets). A budget
  an edit moved the gasto out of is not a candidate. Only non-FINE candidates count; the most severe
  wins, ties go to the more specific category (child), then the higher share spent. Exactly one notice
  or none.
- Copy, with the category as prefix: OVER "Comida: ya estás por encima de tu presupuesto este mes";
  NEAR "Comida: te quedan $ 30.000 este mes", or, with nothing left, "Comida: ya usaste todo tu
  presupuesto de este mes"; PACE "Comida: a este ritmo llegarías al tope el día 22".
- One snackbar per save. Creation enqueues only the budget notice, a standalone informational (Short)
  snackbar with the action "Ver". Edit and Pagado already enqueue their own snackbar (`Saved`,
  `Confirmed` with Undo): the budget line is merged into its message. Edit's `Saved` has no action, so
  with a budget line it gains "Ver" and becomes Long; Pagado keeps Undo, which wins over "Ver", so
  Undo removes the notice together with the save. It shows every time a save
  touches a non-FINE budget, not only on the first crossing.

## CSV export

The export from Profile reads every live movimiento, transfer, account, category and tag in one
snapshot and writes all currencies, newest first (`fecha`, `createdAt`, `id`). Exporting does not
modify data.

- **Where the file goes.** Android saves it to the Downloads folder, without a share sheet, and Profile
  says "Archivo guardado en Descargas". A second export adds a file and never replaces the first. That
  file belongs to the person: the app never deletes it. iOS has no Downloads folder and opens the share
  sheet, keeping in the app only the newest copy per owner (the guest and each Google account have their
  own), so erasing one owner's data deletes that owner's copy and never another's.
- **Separators follow the phone's region**, not the app's language: where the region's decimal mark is a
  comma, fields are separated by `;` and amounts use `,`; otherwise `,` and `.`. The currency's own
  decimal separator plays no part.

- Columns: fecha, tipo, categoría, categoría principal (a root category repeats its own name), tags
  joined by " · ", título, descripción, monto, moneda, then cuenta, medio, cuenta destino, monto
  destino and moneda destino. The account columns follow the original nine so spreadsheets built on
  earlier exports keep lining up.
- Amounts are unsigned plain decimals with the currency's scale and no grouping: the tipo carries the
  direction.
- A transfer is one row of type "Transferencia entre cuentas": its origin fills the monto, moneda and
  cuenta columns, its destination the last three; categoría, tags, título and medio stay empty.

## Categorías

Lista predefinida portada de moneta — no se retipea acá para no tener una segunda copia que se
desincronice; fuente real: `web/moneta/src/lib/schema.ts` (`CATEGORIAS_SEMILLA`). Las categorías
personalizadas son alcance aceptado en una fase posterior (abajo).

- 12 categorías padre, 58 en total (cada padre con 3–6 hijas). Estructura por entrada: `{id, nombre,
  padreId?, icono, color}`.
- `icono` es un nombre de Lucide — compatible directo con `icons-lucide`, ya elegido.
- `color` es un tinte con nombre (`CategoryTint`: esmeralda, turquesa, azul, índigo, morado, rosa,
  rojo, naranja, ámbar, gris), no un hex — se resuelve contra los tonos de gráfico del tema
  (`docs/stack.md`), así cada tinte se distingue de los demás en claro y oscuro. La clave guardada no
  cambia si el tinte se renombra.
- Los ingresos son una categoría padre más (`cat_ingresos`, con `cat_sueldo`/`cat_freelance`/
  `cat_ventas`/`cat_regalo`/`cat_reembolso` como hijas) — no hay un campo `tipo` en la categoría, el
  tipo (gasto/ingreso) lo determina el movimiento, no la categoría.
- Nombres de categoría traducidos por idioma en moneta (`src/lib/seedConfig.ts`,
  `SEED_CATEGORY_NAMES`) — mismo criterio a portar, ver `docs/wording.md`.

### Otros and pending movimientos

- **Otros** (`cat_otros`) is a seeded, localized system root with a neutral tint. It only exists as
  the creation fallback: pickers and suggestions never offer it, while Search filters list it so
  pending movimientos can be found.
- A movimiento in Otros is pending. Rows and the editor show a subtle pending treatment (dashed
  avatar and a muted "to complete" label) without blocking any action. Choosing a real category in
  the editor resolves it.

### Hierarchy and filtering

- Parents and children are both selectable. A parent means the general case ("transport, not more
  specific"); a child is the specific case.
- Filtering by a parent includes the parent and all its children. Filtering by a child includes only
  that child. Roll-up never goes upward.
- Children keep their parent's tint, so the family stays recognizable; parents and children have
  the same visual weight in chips. The hierarchy is shown as grouped families on a single level in
  the picker and in the Search filters: each family is a block with the parent first and its
  children after, every chip responds to one tap and nothing drills in. Searching flattens the
  blocks into one list of matches.

### Category and tags

- A movimiento has exactly one category: what the money was for. Category totals therefore add up to
  the overall total, and a category breakdown can be read as parts of a whole.
- A movimiento has zero to six **tags**: user-created labels that group movimientos across
  categories ("Gastos cubiertos", "Viaje Chile"). Tags are flat, have a name and an optional description, and
  keep the user's order on the movimiento for display. A tag can share its name with a category; they are different concepts.
- Every creation and editing surface shows a "Category" section followed by a "Tags" section whose
  header carries a barely perceptible "optional" marker. A category shows its icon and tint; a tag is a neutral chip with a tag icon and no icon or
  tint of its own.
- The category picker keeps the current category visible: a pinned row between the search field and
  the results shows it, and the results open scrolled to it.
- The tags section shows the selected tags, each removable, and an "Add" tag that opens a
  multi-select tag picker with search; the Add tag disappears at six. The tag picker opens at the same
  tall height as the category picker, so its search field stays above the keyboard, and its Done
  action stays reachable while typing. Without any tag it shows an empty state that invites typing a
  name to create the first one; a search without results offers to create a tag with the typed name
  in one tap, and the created tag becomes selected while the limit allows.
- Choosing a real category resolves the Otros fallback. Movimiento rows show the category only, never
  tags.

### Tags

- A tag name is trimmed, up to 30 characters and unique among tags ignoring case and supported
  accents. A tag may have an optional description of up to 140 characters, edited from its sheet in
  the Tags screen; quick creation from the picker sets only the name. Creating a name that already exists offers the existing tag instead of a duplicate;
  renaming to an existing name is rejected with an inline error. Tag names are not translated.
- Profile links to a Tags screen modeled on Categories: search, a create action, and the tags sorted
  by name, each with its movimiento count in the primary currency. Tapping a tag opens its sheet with
  name and description, "View movements" (opens Search filtered by that tag) and delete.
- Tags are never hidden. Deleting a tag asks for confirmation showing how many movimientos use it,
  then unlinks it from those movimientos, bumping their change stamps, and tombstones it in the same
  transaction; the movimientos themselves stay and no Undo is offered.
- Undoing a movimiento deletion restores the tags that still exist; if its custom category was
  deleted meanwhile, the movimiento is restored in Otros.

### Custom categories

- The user creates root categories with a required name (trimmed, up to 30 characters, unique among
  all categories ignoring case and supported accents), an icon preselected by default and suggested
  from the name, an optional tint (suggested with the icon) and an optional description of up to 340
  characters. Custom names are not translated.
- Creating a name that already exists offers the existing category instead of a duplicate.
- From the movimiento picker, a search without results offers a non-intrusive action to create a
  category with the typed name; the quick form shows name and icon, with tint and description behind
  "More options", and the created category becomes the movimiento's category.
  Custom categories come first in pickers, sorted by name.
- Profile links to a dedicated Categories screen that shows chips, like the picker: search, the
  user's categories first, then the predefined ones grouped by parent, each with its movimiento count
  in the primary currency. Tapping a chip opens its sheet: the editor for a custom category, a
  read-only view for a predefined one. Both offer hide/show and "View movements", which opens Search
  filtered by that category; the custom editor also offers delete.
- Any category except Otros can be hidden. Hidden categories leave the movimiento pickers and
  suggestions but stay on existing movimientos, History and Search, and remain filterable.
- A custom category is deleted only while no movimiento in any currency uses it; when in use, the
  sheet offers hiding it instead, and no movimiento is rewritten. Deleting one also tombstones its
  [budgets](#presupuestos) in the same transaction; a hidden category keeps its budget.

## Tracking and History

History browses movimientos and transfers with three scopes: Day, Week and Month. A year selector supplies
calendar context; Year is not a fourth scope. Text search and non-date filters belong to
[Search](#search-and-filters), a separate destination; charts belong to [Statistics](#statistics), not
to History selection.

- Fresh History entry selects Day at today. Scope and one civil-date anchor own selection; context,
  selected chips, options and read range are derived.
- Week uses month-bound blocks 1–7, 8–14, 15–21, 22–28 and 29–month end. Blocks never cross months.
  Current-month Day and Week options stop at today; historical months are complete. Month chips
  represent full calendar months, while History's current-month read range ends at today.
- Scope changes preserve anchor. Choosing a different Week chip anchors at that block's start;
  choosing the selected chip preserves its interior anchor. A Day chip selects its exact date.
  Year/month changes and Month-chip selection preserve day-of-month where valid, clamp month-end
  and leap dates, and clamp future dates. A future month in the current year uses the current month.
- Allowed years include every year from the shared `FIRST_SELECTABLE_YEAR` (2019) through the current
  year, descending. Earlier years with a movimiento or a transfer side in the viewed currency or a
  selected/restored anchor remain available, so the selection floor never hides existing records.
  Selected/restored past years remain available for the retained entry even after their last row
  disappears and another year is selected. Future years are excluded after backward date refresh.
  Fresh entries derive years again; metadata changes never reset selection.
- Each date refresh captures the clock and timezone once. An anchor equal to the previous today
  follows the new today; historical anchors stay fixed unless they become future, then clamp to
  today. Resume refresh makes newly available years visible without a background midnight timer.
- History shows one currency, the primary one by default. While live accounts (archived included)
  exist in more than one currency, a selector offers those currencies; a selected currency left
  without accounts falls back to the primary one.
- Reads use inclusive civil dates in `fecha`, with no UTC-instant conversion. Movimientos in the
  viewed currency and transfers with a side in it are read in one transaction, so rows, totals and
  years share a snapshot. Group by `fecha`, preserving `fecha DESC, created_at DESC, id DESC`;
  `createdAt` is only the secondary order. Transfers appear in their day as neutral rows with the
  viewed side's amount.
- Period income, expense and balance describe every movimiento in the selected date/currency range,
  derived from the same bounded snapshot; transfers never enter them. Period balance is income minus
  expense. The count line reads "N movimientos · M transferencias entre cuentas" and omits the second
  part when M is 0. History presents only the selected period; Accounts owns the total balance.
- Saved selection contains only schema version, scope, ISO anchor and the selected currency. Unknown
  versions/scopes or malformed/future anchors recover to Day/today; valid inputs recompute derived
  state against current today/currency. Repository rows and query state are never saved. Android supported saved-owner
  recreation and iOS retained-controller/saveable recreation define restoration; fresh cold launches
  use normal defaults, with no iOS cross-process persistence bridge.

## Search and filters

Search is a separate destination over one currency, chosen with the same selector rules as
[History](#tracking-and-history). Its implementation contract lives in [Search](features/search.md);
this section owns agreed product rules, not delivery status.

- A fresh entry has the primary currency, an empty query, All history, all types and no selected
  medios, accounts, categories or tags. All history removes the date predicate; it never imposes a
  year floor or result limit.
- Text matches one contiguous substring in a movimiento's title, description, displayed category name
  or any tag name, and in a transfer's description or either account's name. Trim and
  lowercase with the existing supported-locale accent folding; preserve `ñ` versus `n`. Blank text
  matches everything. Internal spaces are literal; no token/fuzzy/amount/date/category-ID search.
  Unknown-category display labels are searchable.
- Nonblank text settles after 250 ms without another edit; clearing or whitespace-only text settles
  immediately. Text edits do not resubscribe to the database. Clear text keeps filters; Clear filters
  keeps raw text.
- Inclusive date presets: All; today minus six days through today; today minus 29 days through today;
  first of this month through today; January 1 through today; Custom. Relative presets resolve from
  one captured civil today/timezone on resume and Apply. Custom remains absolute.
- Custom starts with today/today. Preserve its last valid endpoints when choosing another preset.
  Interactive selection keeps From on or before To: From is capped at To/today, and To starts at
  From and is capped at today. Same-day ranges are valid. Reversed legacy inputs still normalize
  on Apply/restoration as a compatibility safeguard. Future input cannot apply.
  Restored malformed/future Custom input recovers to default filters. If the clock moves backward,
  keep an existing now-future Custom selection visible with an invalid-range error until corrected;
  never silently clamp it or run its invalid query.
- Date/type/medio/account/category/tag dimensions compose AND; selected IDs within a dimension
  compose OR. No IDs means no restriction in that dimension; selecting a parent category matches the
  parent and its children (see
  [Hierarchy and filtering](#hierarchy-and-filtering)). All real categories, including children, remain
  selectable regardless of type. The tags dimension appears only when the user has tags. Missing
  selected category IDs remain visible with a localized fallback and explicit remove action; a deleted
  tag leaves the applied filters.
- The type dimension is all, gasto, ingreso or "Entre cuentas" (`SearchTipo`; `TipoMovimiento` stays
  gasto/ingreso). Transfers match only while the type is all or Entre cuentas and no medio, category
  or tag is selected; an account filter matches either side of a transfer.
- The account dimension lists the viewed currency's accounts, archived included, plus selected
  accounts of another currency and a localized fallback for selected IDs no account holds. A missing
  selected account stays applied until removed.
- A filter request from another surface ("View movements" in a category, tag or account sheet, or a
  [Statistics](#statistics) drill-down) clears the text and replaces the filters with exactly the
  requested IDs, switching to the requested currency (an account's own one) when given. A Statistics
  request also sets type gasto and the period as a Custom range; the others keep All history and
  every type.
- Filter edits form a draft. Apply atomically commits and closes; Back, scrim or drag discards and
  closes. Clear atomically commits default filters and closes, resetting Custom endpoints to current
  today and preserving raw search text. Apply is available for
  valid unchanged filters and zero results; its label/accessibility name contains no quantity.
- Removing an applied chip commits just that dimension. Draft edits never update results, applied
  chips or count. Closing sheets accept no edits or repeated commits.
- Rows use `fecha DESC, created_at DESC, id DESC`, grouped under one full-date header per day that
  has results. Movimiento rows follow the shared card rule (title with category fallback, then
  description) and show signed exact amounts; transfer rows are neutral. A real row opens its
  management; Search has no global balance.
- Count derives from the exact settled result list. Pending/stale/failed work never reports an old
  count as current. No-data means no stored movimientos or transfers in this currency; no-results
  means currency data exists but criteria/text match none. Currency presence metadata and structural rows come from
  the same database read snapshot.
- Applied filters, raw text and the selected currency survive supported saved-owner recreation. Results, categories, loading,
  jobs, focus, keyboard and open/closing drafts are not saved. Leaving Search retains the entry and
  scroll.
  Raw text never enters preferences, analytics or logs. Restoration follows the existing platform
  scope; no iOS cross-process persistence bridge is added.

## Statistics

Statistics answers where the money went, whether a period is unusual and how the trend looks, over
one currency at a time. Presentation lives in
[UI architecture](ui/architecture.md#statistics-presentation).

- **Scopes.** Month (default) and Year; there is no Week, because History's week blocks have
  different lengths. A fresh entry selects the current month. A period in progress ends today. Month
  chips are the selected year's months up to today, with a year menu; Year chips are the selectable
  years under [History's rule](#tracking-and-history). Changing year keeps the month and the
  day-of-month where valid, clamped to month end and to today. On resume a selection in the period in
  progress follows today; a historical one stays fixed.
- **Retention.** Scope, anchor, selected currency and distribution dimension survive like History's
  selection; unknown or malformed values recover to the current month, the primary currency and
  Categories.
- **Comparison.** A period in progress is compared with the same stretch of the previous period:
  October 1–24 against September 1–24, and a year through October 24 against the previous year
  through October 24. A day the previous period lacks moves to its last day (31 → 30, February 29 →
  28). A historical period is compared whole against the whole previous one. Without gasto in the
  comparison no variation is shown. A variation is the size of the change relative to the previous
  amount, rounded half away from zero; above 999% it reads ">999%".
- **Currency.** One currency, with the same selector rule as History; no FX conversion.
- **What counts.** Live movimientos in the currency, each on its `fecha` whatever its medio (a credit
  purchase counts when it was made). Transfers are neither gasto nor ingreso. Otros counts like any
  other category. A movimiento whose category is hidden, deleted or missing still counts; a missing
  one groups under its own ID with History's unknown-category label, so category totals always add
  up to the period's gasto. All sums are exact minor units in SQL.
- **Summary.** The period's gasto with its variation and the compared amount, plus ingresos and
  balance (ingresos − gastos).
- **Distribution.** Gastos only, grouped by Categories (summed into their root through `padre_id`),
  Tags, Accounts or Medios. Rows list every group with gasto in the period, by amount descending then
  ID, each with its variation, amount and share.
  - Categories, Accounts and Medios are exclusive: shares are measured against their own sum and add
    up to exactly 100%, the largest absorbing the rounding remainder. The donut shows at most six
    slices: with more than six groups, the five largest plus "Otras". The list keeps every group;
    the ones folded into Otras take its color.
  - Tags overlap: a movimiento counts whole under each of its tags, so each share is measured against
    the period's gasto, there is no donut, and a note says the shares do not add up to 100%.
  - A share that rounds below 1% reads "<1%".
  - Tapping a category row opens its detail; a tag or account row opens Search on that group's gastos
    in the period (a [filter request](#search-and-filters)); a medio row does nothing.
- **Evolution.** Monthly gastos and ingresos with the balance as a line. Month shows the six months
  ending in the selected one; Year shows the selected year's months through the period's end. A
  month in progress is marked partial with its last counted day. The last month starts selected, and
  selecting a month shows its values.
- **Pace.** Only for the current month with gasto. Daily cumulative gasto is compared against the
  average of up to the three latest whole months with gasto among the previous five. Projection =
  gasto to date ÷ elapsed days × days in the month; its variation against that average is the pace.
  Without any previous whole month with gasto there is no pace.
- **What changed.** Up to three deterministic findings, in this order: the category that rose the
  most and the one that fell the most, by amount, each only when its variation is at least 10% and
  the difference reaches 5% of the period's gasto (a category that fell to zero qualifies); and the
  day with the most gasto when at least two days had gasto. Without findings the section is hidden.
- **Without gasto in the period.** The distribution shows a brief empty message; pace and "What
  changed" are hidden; the summary and evolution stay.
- **Category detail.** A sheet for a root category: total, its share of the period's gasto,
  movimiento count and variation; the evolution months with the average of the complete ones (a month
  in progress is excluded); subcategories with the root's own movimientos as "General", when there is
  more than one group; and the three largest gastos (monto, then `fecha`, descending). "View N
  movements" appears while N > 0 and, once the sheet has closed, opens Search filtered by the root
  (children included), the currency, type gasto and the period. N equals Search's count for that
  filter.
- **States.** A refresh keeps the previous content (`RetainedLoadState`). A failed read shows an
  error card with retry, keeping any previous content marked as previous data. With no movimiento at
  all in the currency, a single empty state offers to add one through the same creation flow as the
  centered add action.

## Change stamps and tombstones

Every persisted root entity is ready for the future Drive backup and sync engine without another data
migration.

- `movimiento`, `categoria`, `etiqueta`, `cuenta`, `transferencia`, `recurrencia`, `presupuesto` and
  `correccion_frase` have
  `updated_at` (non-null) and `deleted_at` (null while live). Both hold a `ChangeStamp`: a hybrid
  logical clock value encoded as sortable text,
  `<13-digit epoch millis>-<4 hex counter>-<16 hex node>`, whose text order equals stamp order. A
  stamp is never read back as a wall-clock time for business logic.
- One `ChangeClock` per process issues stamps: `next = max(wallClock, last.millis)`, with the counter
  incremented on ties or when the wall clock moves backward. Bootstrap prepares it from the maximum
  stored stamp of every stamped table before the first mutation, so stamps never go backward across
  restarts; preparing again only ever advances it (to be repeated after a dataset replacement).
- The node is a random per-installation ID in a device-scoped DataStore file, separate from the
  financial preferences, excluded from Android auto backup/device transfer and from iOS backups. It
  appears in data only inside stamps.
- An aggregate is a root row plus the child rows it owns (`movimiento_etiqueta` belongs to its
  movimiento, `recurrencia_etiqueta` to its recurrencia). A change to a child bumps the root's
  `updated_at`; child rows carry no stamps.
- Every successful insert, update, hide/show, rename, delete and restore issues one stamp per
  transaction, shared by every row it writes. A normalized no-op writes nothing. Renaming seeded
  categories for the active language is presentation and issues no stamp. Seeded rows (predefined
  categories, default cash accounts) use the constant `ChangeStamp.SEED`
  (`0000000000000-0000-0000000000000000`) so every installation agrees on their first version.
- Stamps stay in the persistence layer; domain models do not carry them, so content equality (Undo)
  ignores them.
- Deleting sets `deleted_at = updated_at = next stamp`; the row keeps its fields and owned child rows
  are removed. Every read, count, aggregate, uniqueness check, export and suggestion source excludes
  tombstones. Tombstones are never purged (tombstone compaction is a backlog item).
- Inserts are strict: an ID that exists, live or tombstoned, fails instead of reviving the row. Only
  Undo revives, on the tombstone it captured (see [Editing and deletion](#editing-and-deletion)), plus
  the sync merge and its repairs (see [Access, association and backup](#access-association-and-backup)).

## Error reporting

The team learns about crashes and unexpected storage failures instead of the person suffering them in
silence, and a person can report a problem in their own words. Integration and verification:
[Error reporting](features/error-reporting.md).

### What is reported

- **Crashes** (Android; see the known gaps).
- **Unexpected storage failures**: every `DataError.Local` and `DataError.Unknown` a repository
  produces, named by the operation (`movimiento.create`, `presupuesto.history`) and whether it was a
  read or a write. Failing to write a movimiento or a transferencia (create, edit, delete, Undo,
  recurrence confirm or skip) is tagged critical so it can be alerted on first.
- **Backup and sync signals**: a content check that fails before old backups are replaced, an
  aborted compaction, a merge rule violation, an upload that fails verification, an unreadable or
  newer-format backup file, a base growing past 2 MiB and 4 MiB, the same failure three times in a
  row and Drive full. They carry reason codes, counts and size or duration ranges only, with
  breadcrumbs of the sync steps reached; never data, names, emails, account identifiers or file IDs.
- **Not reported**: expected outcomes (`DataError.InvalidInput`, an amount above the cap, a duplicate
  budget, an unknown categoria, a rejected cuenta, cancellation).
- **Breadcrumbs** are the screen names and the operation names of writes, never their arguments.
- The same operation failing with the same exception type is reported once per app session.

### Privacy

A report never carries a monto, título, description, category or account name, dictated or typed
sentence, learned rule, the installation node id or any stored value. It keeps the exception type, the
stack frames, the operation and the contexts the SDK collects itself (app, device, OS, runtime, GPU and
trace), plus the SDK's anonymous install id as the user id. Exception messages are replaced by the
operation name because storage messages can quote values; no request, extras, screenshot or view
hierarchy is sent. The device context keeps only its stable traits (model, family, manufacturer, brand,
architectures, memory and storage size, screen, locale, timezone); battery, free memory and storage,
boot time and the low-memory flag are dropped as fingerprinting surface.
- The Sentry project must keep "Prevent Storing of IP Addresses" on: the app never sends an IP, but
  Sentry otherwise derives a location from the connection's.

### The switch

- "Enviar reportes de errores" is on by default and persisted with the app preferences. It takes effect
  at once, without restarting the app.
- Off means nothing leaves the device and reports not yet sent are discarded. An envelope the SDK
  already queued before the person turned it off may still leave.
- Events raised before the stored choice is known are held, then sent or dropped once it is. A
  preference read that fails counts as off; an absent choice counts as on. While the choice is loading
  or unreadable, the switch shows off.

### Report a problem

- "Reportar un problema" in Profile opens a sheet: a message (required, up to 1,000 characters) and an
  optional email for a reply (validated as an email; the error shows once the person leaves the field). The row is hidden where reports cannot leave the device: iOS for now, and Android
  builds with a blank DSN or debug builds without the opt-in.
- The text is sent as user feedback. It works with the switch off, carrying the text, the email and
  the same SDK contexts and anonymous install id as an error, without breadcrumbs.
- Two reports per device per calendar day (the device's civil day when the send is handed to the SDK,
  offline included). At the limit the sheet says another can be sent tomorrow and Send is disabled.
  The sheet is disabled while preferences are unavailable.
- The confirmation says the report was received, not that it arrived.

### Known gaps

- Crashes before the stored choice resolves (startup) are not reported, and neither are sessions whose
  preference read fails.
- iOS sends nothing yet: its reporter is a no-op until the iOS end-to-end pass.

## Tema

Sistema (default), claro u oscuro, elegido en Perfil y aplicado también a las barras del sistema.
De dónde salen los colores/tokens concretos: ver `docs/stack.md`.

## Alcance del MVP

The MVP includes a local-only guest mode and an optional Google-connected mode. Cloud backup requires
Google authentication and explicit Drive permission; guest data never uploads before association.
The connected acceptance flow is sign in, grant Drive, create a movimiento, and verify local plus
Drive persistence; a second device linked to the same account merges the same data.

### Access, association and backup

- **No primary device.** Every device linked to the account publishes its own changes and merges
  everyone else's. Retained Google-owned data can be created, edited, deleted and restored with Undo
  locally without connectivity. Upload requires connectivity, authentication as the owner and Drive
  permission. Cloud failure never reverses a successful local mutation or reports a false backup
  success.
- **Merge by row.** For each entity (a row with the child rows it owns), the version with the later
  change stamp wins on every device, deletions included: an edit made after a deletion brings the row
  back, a deletion made after an edit removes it. There is no whole-copy choice in normal use. When
  two devices together break a rule one device enforces, the merge applies what that rule offers
  locally: a deleted account still used by a movimiento or transfer comes back archived; a deleted
  custom category still used by a movimiento or a budget comes back hidden; links to a deleted tag
  are removed; of two budgets for the same category and currency, the later one stays; if no active
  account is left, the most recently changed archived one is unarchived. The same name created on
  two devices gives two entries the user can rename or delete. A recurrencia occurrence confirmed on
  two devices creates one movimiento; editing a same-named entry without renaming it is allowed. A device whose clock differs from Google's by more than ten
  minutes does not publish and asks to check the date and time.
- **Declining Drive.** After choosing a Google account, "Ahora no, continuar como invitado" on the
  Drive screen links nothing: the app stays a guest (from Profile the screen just closes). The chosen
  account is remembered on this phone only as a suggestion, never as a signed-in account. With a
  suggestion, "Conectar Google Drive" in Profile opens the Drive screen for that account directly, and
  Back returns to Profile. The Drive screen shows the account's email and "Usar otra cuenta", which
  opens the account picker; cancelling it keeps the current account. The suggestion is forgotten when an
  account is linked, on sign-out, when that account is erased and when "Continuar como invitado" is
  chosen on the welcome screen.
- **Connection confirmed.** After Drive is connected from the welcome screen or from Profile, "Google
  Drive conectado. Tus movimientos se respaldarán automáticamente." shows once, and only when that
  account's data is what is open and no switch is running. After "Ahora no" to the move or join question
  it waits, while the app stays open, until the data is moved. Reconnecting a linked account shows
  nothing, and nothing reports the outcome of the first backup here: Profile shows the states that need
  attention.
- **Association moves the data.** When a guest links Google and the account has no Tallybook backup,
  a guest with only predefined data gets the Google dataset directly; otherwise the app asks
  "¿Pasar tus datos a tu cuenta de Google?" — "Tus movimientos, cuentas y categorías de este teléfono
  pasan a {email} y se respaldan en tu Google Drive. El modo invitado queda vacío." — "Pasar a mi cuenta" /
  "Ahora no". Moving empties the guest dataset once the account has its first verified backup (until
  then the guest copy is kept as a safety copy, see the migration lock below); "Ahora no" changes nothing and the move stays available from
  Profile. A dataset too large to back up is not offered the move. Guest data created after signing
  out is offered to move into the retained account data when the same account signs in again.
- **Joining an account that already has data.** When the account already has a Tallybook dataset, the
  device joins it and its guest data is moved into it by the same merge. A guest with only predefined
  data joins directly, with no question. Otherwise the app asks "¿Unir este teléfono a tu cuenta de
  Google?" — "{email} ya tiene datos de Tallybook. Los movimientos, cuentas y categorías de este
  teléfono se suman a esos datos y se respaldan en tu Google Drive. El modo invitado queda vacío." — "Unir a
  mi cuenta" / "Ahora no", and shows what would move. "Ahora no" leaves the guest data untouched and the
  join stays available from Profile. Joining empties the guest dataset only once the moved rows are in
  an acknowledged change file. A guest too large to back up is not offered the join. If the account's
  files were written by a newer app the sheet says "Actualiza Tallybook para unir tus datos" with the
  store action; if they cannot be read it says so, keeps the guest data and offers "Reintentar" — a
  joining device never gets the whole-copy choice.
- **Several accounts on one phone.** Each Google account that has signed in on this phone keeps its own
  local dataset: its own file, protected copies and unsent changes. Signing in with another account never
  deletes, merges or shows the first account's data: it stays hidden and, when that account signs in
  again, it reopens and publishes its unsent changes. There is no account switcher and no account
  replacement: the signed-in account decides which dataset opens, and signed out the welcome screen shows
  with the guest dataset behind it. Guest data and each account's data are isolated.
- **What opens when an account signs in.** In this order: that account's own local dataset, if this phone
  has one; otherwise the dataset in its Drive, which the device joins (its guest data is moved in by the
  same merge); otherwise a new empty dataset for that account, with the guest offer when the guest holds
  data. A fresh start with an account that was erased is a new dataset: the old erase marker (below) never
  affects it, and the app never offers it as erased.
- **Signing out.** "Cerrar sesión" always lands on the welcome screen, with "Continuar con Google" and
  "Continuar como invitado". The account's data stays on this phone, hidden and untouched, and the
  app does not show it or mention it; it is back when the same account signs in again, with nothing
  uploaded twice. No other account and no guest session opens it. Signing out never deletes anything.
  A completed Google erasure lands on the same screen (after an offline wait it ends differently, see
  below), and so does a restart that interrupted either sign-out. "Continuar como invitado" opens the
  existing guest data, or a fresh empty one when it was erased.
- **Guest data moved into an account: the migration lock.** When guest data moves into an account's
  dataset, the guest copy stays only as a safety copy of that account's data until its first backup is
  verified. The claim is either none or moved; there is no in-between state. While a claim is held,
  "Cerrar sesión" and signing in with another account are refused and nothing changes, and the guest
  cannot be used, so new guest data never mixes with the safety copy. The message is chosen when the person
  taps: offline, "Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar
  sesión."; any other cause (Drive full, file too large, update required), "Todavía no terminamos de pasar
  tus datos a tu cuenta. Revisa el respaldo en Perfil; después podrás cerrar sesión." (Profile already shows
  the cause and its action), and an online refusal also tries the backup at once; signing in with another
  account shows the first message. When the first backup verifies, the claim clears and the guest copy is deleted.
  The lock never blocks a manual "Reintentar" or an erasure of the account. No other account is offered the moved
  data. If the account's dataset file is gone, the guest copy is the only copy: it opens as the guest and
  the claim goes with the record, losing nothing.

- Eligible connected sessions back up as soon as an account's data is created or joined, and once right
  after guest data is merged into it (unless its backup is paused). They then back up changes a few
  seconds after the last edit (at most once every few minutes), when the app leaves the foreground, when
  connectivity returns while it is open, on reopen and on "Reintentar"; guest mode and the welcome
  screen never upload. No closed-app upload is promised. Backing up needs no action from the person:
  Profile offers "Reintentar" only where an automatic trigger cannot clear the problem (too large to
  back up, could not verify the latest backup, unreadable files, a failed merge, a retryable failure).
- **Backups disappeared (no erase marker).** Only when this device's backups are no longer in Drive
  and no erase marker names its data (for example the person deleted the app's hidden data in Google's
  settings), it asks: "Volver a respaldar", "No por ahora" or "Borrar de este teléfono"; erasing asks
  again: "Esto borra tus datos de este teléfono y no se puede deshacer". It never uploads again on its
  own. "Borrar de este teléfono" is never refused: it deletes this account's data from this phone only,
  and the guest copy of moved data too, if one exists.
- **Drive full.** When Google Drive has no space, Profile says "Tu Google Drive no tiene espacio.
  Tus datos siguen guardados en este teléfono." with "Liberar espacio", which opens Google's storage
  page. The app does not retry in a loop or check free space in advance; it tries again when it
  returns to the foreground and when connectivity returns.
- **Two copies from the same moment.** If two devices link the same empty Drive at the same moment,
  each creates its own copy; the one with the lower identifier wins on both, the other device moves
  its data into it with the same merge, and its own copy in Drive is deleted only after the winner's
  next verified backup holds that data.
- **Exceptional whole-copy choice.** Only for unreadable files or files of another owner in the
  account: the sheet "No pudimos leer una copia en Google Drive" shows both complete copies (when each
  was updated, how many movimientos, cuentas and categorías, its currencies and, for Drive's, the
  last four characters of the writing phone's installation ID, "····ab12") and the user picks the
  one to keep; nothing is merged additively across the unreadable boundary. "Conservar este
  teléfono" is the primary, default action and asks nothing more: this phone's data stays and
  syncing resumes, and the unreadable files stay in Drive, ignored from then on. "Usar la copia de
  Google Drive" is secondary and asks again — "Se reemplazarán los datos de este teléfono por los de Google Drive.
  Tu copia actual se queda guardada dentro de la app, pero no podrás abrirla ni recuperarla tú.":
  that copy is kept in an internal file that nothing in the app opens, exports or restores (there is
  no export step and the sheet never says the user saved anything), and the data is then replaced by
  the readable files of Drive. When no Drive copy can be read only "Conservar este teléfono" is
  offered; if Drive cannot be read or this phone's copy cannot be kept first, nothing changes and the
  sheet says so. "Ahora no"
  closes the sheet until the next time the app opens, and Profile offers "Elegir copia" while the
  dataset is paused. A file written by a newer app version stops this device until it is updated; it
  never publishes over it.
- Drive copies use hidden app-specific storage: a compressed base plus small change files. A base
  replaces older files only after it is verified to contain exactly what they held; the previous base
  is kept until the next one is verified.
- **Erasing the guest data.** Profile offers "Borrar datos de invitado" in guest use. The confirmation
  says "Borrar datos de invitado" — "Se borrará todo lo que registraste como invitado. No se puede
  deshacer." — "Borrar" / "Cancelar"; it mentions neither other accounts nor what the erase cannot
  reach, and it works offline. Erasing deletes the guest data and clears the account link, so the app
  starts again like a first launch, on the welcome screen with "Continuar con Google" and "Continuar
  como invitado". Retained Google data and records stay untouched and hidden. CSV files the person
  saved to Downloads or shared, and the system's own copies (Android's backup service), are outside the
  app and are not erased. While it runs the dialog stays open with its button busy and cannot be
  dismissed; a failure keeps the dialog open and says "No pudimos borrar los datos de invitado.
  Inténtalo de nuevo." A restart at any point once the erase has started finishes it and lands on the
  welcome screen; the old guest data never comes back.
- **Erasing Google data.** "Borrar datos" in Profile, on a linked account whose dataset is on this phone,
  erases only that account's data. It needs the network: offline the row is not a button but an
  information icon with "Para borrar tus datos se requiere conexión a internet". It asks "¿Borrar tus datos de Google Drive y de este
  teléfono?" — "Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que
  guardamos." — "Continuar" / "Cancelar", then "Esta acción no se puede deshacer. ¿Estás seguro?" —
  "Borrar" / "Cancelar", then a fresh sign-in with that account (a different account is refused and
  nothing changes). The confirmations name nothing else. Then, in this order: it checks Drive and the
  owner first and changes nothing if that fails (a connection that dropped says "Requiere conexión a
  internet para borrar tus datos."; an account with more than 60 datasets in Drive says "No pudimos
  empezar el borrado. No se borró nada y tus respaldos siguen funcionando."); it stops that account's
  backups; it deletes the guest copy of data that was moved into the account and not yet backed up, even
  an unreadable one, because it is account data; it writes the erase marker in the hidden Drive folder
  (below); it deletes every Tallybook backup it can find in that account's Drive (all its devices and
  datasets, never other Drive files, the Google account or Moneta) and checks none is left; it deletes
  that account's data on this phone (its dataset, former-dataset leftovers, protected copies and the
  app's own copy of its CSV export); and it signs out onto the welcome screen, with no completion message. A failure on the
  first run shows "No pudimos terminar de borrar tus datos. Inténtalo de nuevo." as a snackbar and leaves
  "Borrar" available. Tallybook's Drive permission is not revoked (it covers the whole account, and the
  person can remove it in their Google account's permissions page).
- **An interrupted erase finishes by itself.** After a kill or a dropped connection the app resumes the
  erase from where it stopped, with no question and no account chooser, once the network is up and the
  app is in the foreground. Reopened online it shows "Estamos borrando tus datos de este teléfono y de tu
  Google Drive." and ends on the welcome screen. If the phone is offline, nothing is shown: the guest opens and
  works normally, the account's dataset does not open or sync, and when the network returns the erase
  finishes silently in the background without leaving the guest; the link then becomes a guest link (no
  welcome screen), and the next time the person signs in with that same account, before Drive access, a
  notice says "Tus datos fueron borrados" — "Terminamos de borrar tus datos de este teléfono y de tu
  Google Drive." — "Entendido". It stays until "Entendido", even across restarts, and never shows for another
  account. A resume that fails for another reason shows a snackbar "No pudimos terminar de borrar tus
  datos. Inténtalo de nuevo." with "Reintentar", which may ask for the account once; in the silent case it
  shows nothing and retries at the next foreground with the network. An erase of an account that is not
  the linked one waits until that account signs in; other accounts are unaffected. During the offline wait
  "Cerrar sesión" stays allowed (user decision, 2026-12-10): signing out leaves the erase pending, so the
  account's Drive backups stay until that account signs in on this phone again, and the erase then resumes
  in its visible form ("Estamos borrando…", then the welcome screen). Nothing of the account opens or syncs
  meanwhile, and no other account is affected.
- **The erase marker.** Before deleting anything from Drive the erase leaves a small file in the hidden
  folder that says which datasets were erased on purpose. It holds no data, only the dataset identifiers,
  the time and the erasing device's name (at most 40 characters: the name set in the device's settings,
  or its manufacturer and model; "iPhone" on iOS), and it is kept forever: an offline phone may return
  after months and must still find it. Only deleting the app's hidden data in Google's settings removes
  it, and phones that missed it then fall back to "Backups disappeared". A marker that cannot be read is
  reported once per process (counts and a reason code only) and never erases anything, and sync goes on.
- **Other devices with the same account.** The next time another phone or tablet with that account syncs
  or opens its data (a hidden account's data reacts when that account signs in), it finds the marker,
  erases its own data for that account, including unsent edits, which are lost, signs the account out and
  shows, on the welcome screen, "Tus datos fueron borrados" — "Se borraron desde tu otro dispositivo
  ({device})." ("Se borraron desde otro de tus dispositivos." when the device has no name) — "Entendido",
  until the person taps it, even across restarts. Meanwhile Profile says "Actualizando tus datos." and no
  progress screen shows. A phone that was offline does this whenever it comes back. If the erase fails it
  says "No pudimos terminar de borrar tus datos. Inténtalo de nuevo." with "Reintentar" and tries again
  at the next start. Other accounts on that phone are untouched; so is the guest data, except a guest copy
  of moved data, which is account data. The notice does not name the account, and a second one replaces
  the first. Signing in again with the same account starts a new dataset (or joins one another device
  created): the old marker never affects it.
- **What an erasure never touches.** CSV files the person saved to Downloads or shared; the system's own
  copies (Android's backup service); other Drive files; other accounts, their data and their exports; the
  Google account itself; phones that are offline (until they return); and the OAuth grant, which is not
  revoked. The confirmations do not mention these. The app's own CSV copies belong to their owner: an
  erasure or reaction deletes only that account's, never the guest's or another account's.
- **What the erase guarantees.** It removes every Tallybook backup it can find and checks that none is
  left; Drive cannot lock a folder, so there is a residual: a device that was uploading at the very
  moment of the erase can have its file accepted after the last check. That file is invisible to every
  device, cannot bring data back, and is deleted by the next device of the account that syncs. If that
  device is killed or offline and no other device of the account ever syncs again, the file stays. There
  is no guarantee beyond that.
- **No local exit.** The app offers no way to remove an account's data from this phone except erasing it
  while signed in with that account or, when its backups disappeared, "Borrar de este teléfono". An account
  the person can no longer sign in to keeps its hidden data until they clear the app's data in Android
  settings (Settings → Apps → Tallybook → Storage → Clear data), which also removes every other account's
  data and the guest data from this phone; Drive is not touched.

How the engine implements these rules, its verification boundaries and known limits live in
[Google access and Drive backup](features/google-drive-backup.md).
