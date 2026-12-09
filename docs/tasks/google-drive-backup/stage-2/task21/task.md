# Stage 2 / Task 21 — `DatasetTransitions`: app-level dataset switching

Blocks: task22, task24, task25. Blocked by: task20, stage-1/task9.

## Goal

One app-level owner opens and switches datasets — at startup and whenever the link or the retained
record changes — and hosts any work or UI that must outlive a session, so closing a session never
cancels the operation that closed it.

## Files

- `core/data/dataset/DatasetTransitions.kt` (app-level single, on an injected app-level
  `CoroutineScope`, serialized by one `Mutex`):
  ```kotlin
  class DatasetTransitions(...) {
    val state: StateFlow<TransitionState> // Idle(selection) | Working(kind, progress) | Failed(kind, retry)
    fun start()                                 // replaces the stage-1 startup path; observes link + record
    fun <T> runTransition(kind: TransitionKind, block: suspend TransitionScope.() -> T): Job // used by task22/task25
  }
  ```
  - Inputs from task20: `selectStartup(link, retained, guestHasUserData: Boolean)` and
    `TallybookDatabase.hasUserData(...)`: a failed guest-data read counts as `false` (it only decides
    `offerMergeGuest` and must never block opening the Google dataset), and is reported.
  - `start()` runs recovery (task24 adds it), then `StartupSelection`, then opens the dataset through
    `ActiveDatasetController`; it keeps collecting the link and the record and re-runs selection on
    every change: sign-out closes the Google session and opens the guest; a link without a record
    sets `offerAssociation`; a record change opens the right dataset.
  - `runTransition` runs a block on the app-level scope (never `viewModelScope`), publishing
    `Working` while it runs. If it fails after the previous session was closed, it reopens the guest
    dataset, and the block's cleanup handler (task22) removes any `building` file; the state becomes
    `Failed` with Retry.
- Shell host (`App.kt`): renders `TransitionState` and the startup selection states (`Blocked` with
  sign out, `GuestWithError` with retry, blocking progress for `Working`, error with Retry for
  `Failed`) **above** `key(sessionKey)`, so they survive the session switch.
  Strings in a new `composeResources/values{,-en,-es-rAR,-pt-rBR}/dataset_strings.xml` following
  [wording](../../../../wording.md).
- `AppStartupViewModel` keeps only what still belongs to it (onboarding decision display); its link
  observation moves here.
- A close completes only when the shell leaves composition, and on Android the window recomposer is
  paused while the Activity is stopped (checked at stage-1 checkpoint (b)): a close requested in the
  background finishes at the next start. `Working` therefore shows progress with no timeout and never
  turns into an error while it waits; and no background path (ON_STOP flush, connectivity, a
  coordinator cycle) ever starts a dataset close or switch — only startup, a link or record change
  observed in the foreground, and the user's own actions do. A link change observed in the
  background is applied on the next foreground.
- Tests (androidHostTest, real controller with test driver factory): a switch requested while the
  shell's frame clock is paused (Activity stopped) completes after resume, shows `Working` meanwhile
  and never `Failed`; sign-out while a Google session
  is open closes it and opens the guest; linking without a record offers association; a transition
  survives the shell's disposal (no cancellation when the session closes); a failure after closing
  reopens the guest and reports `Failed`; concurrent link changes serialize; startup with each
  selection outcome.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi: today's guest flows unchanged; sign in and out in onboarding.

## As built

- `DatasetTransitions(datasets, accountLinks, sources: StartupSources, foreground: AppForeground,
  scope, recovery: StartupRecovery = None)`; `TransitionRunner` owns the lock and the published state.
  `TransitionKind` is `Startup | Switch | SignOut` (task22/25 add theirs with their copy).
  `runTransition` returns `Deferred<T?>` (`null` when it failed); `TransitionScope` offers
  `reportProgress` and `onFailure(cleanup)`. `signOut()` and `retrySelection()` serve the host.
- Recovery seam for task24: bind a `StartupRecovery` in `datasetModule`; it runs inside the startup
  transition, before the first selection, and a throw becomes `Failed(Startup)`.
- Foreground gate: `App` feeds `AppForeground` from `LifecycleStartEffect`; observed link/record
  changes wait for it and re-check it after taking the lock. `runTransition`, `signOut` and Retry are
  user actions and are not gated. Working has no timeout.
- `GuestUserDataSource` reads the open guest session, or a short-lived private driver when another
  dataset is open; it is read only when the selection is `OpenGoogle`.
- The host (`DatasetTransitionHost`) draws opaque blocking screens over the still-composed content:
  Startup `Working` is the plain loading frame, other kinds add a message; `Failed` and `Blocked` show
  a message with Retry / Sign out; `GuestWithError` is a dismissible dialog with Retry. `OpenGuest`
  (association offer) and `OpenGoogle` (merge offer) render nothing until task23.
- `AppStartupViewModel` only maps onboarding / loading / `Ready(sessionKey)`; `AppStartupActions` and
  `AppStartupUiState.Error` are gone (the error is `Failed(Startup)`).
