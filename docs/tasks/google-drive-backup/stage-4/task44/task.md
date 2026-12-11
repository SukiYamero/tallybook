# Stage 4 / Task 44 — Back and keyboard focus are blocked behind a blocking screen

From the final review of increment B (J7). Same scope as task38. No visual change, no new copy.

## Behavior

- While `DatasetTransitionHost` shows a `BlockingScreen` (`showsBlockingScreen`), Back must not navigate, close or
  dismiss anything in `content()`. Consume it with a `BackHandler`/`NavigationEventHandler` (whatever this
  Compose MP version uses), registered above content's handlers and enabled only while blocking. The working
  screen itself has no Back action. The failure screen's Back does nothing; Retry stays the action.
- Keyboard focus (hardware keyboard, D-pad, switch access) must not reach `content()` while blocking: e.g.
  `focusProperties { canFocus = false }` on the content wrapper, or `Modifier.focusGroup()` with focus moved to
  the blocking screen. Check that the property applies to descendants in Compose 1.11.
- When the blocking screen goes away, Back and focus behave exactly as before. Content state is kept, and the
  content is not recomposed into a new tree (task38's single-composition guarantee holds).

## Tests (failing first, host Robolectric like task38's DatasetTransitionHostSemanticsHostTest)

- While Working (a kind that blocks): a Back press does not reach a `BackHandler` inside the content (counter
  stays 0). Once Idle, it does.
- While blocking, a focus request on a content element fails or focus stays out of the content. Tab/arrow key
  events don't move focus into the content. Once Idle, focus works.
- A Working kind that owns its progress (EraseGuest) leaves Back and focus unchanged.
- Confirm the Back test fails before the fix.

## As built

- **Back**: while `showsBlockingScreen`, `ConsumeBack` registers a `NavigationEventHandler` (navigationevent 1.0.x)
  with `PRIORITY_OVERLAY` that completes Back as a no-op. The Compose `NavigationBackHandler` has no priority
  parameter and ranks by registration order, so a content handler that composes while the screen is up would
  outrank it; overlay priority does not depend on order. Only the test where the content registers after the screen
  appeared guards the priority; the others pass with either.
- **Focus**: `focusProperties { canFocus = false }` on the content wrapper only reaches the first nested focus
  target; scroll containers (`verticalScroll`, `LazyColumn`) and `focusGroup()` are boundaries, and writing `true`
  while idle would also override `Focusability.SystemDefined` on clickables in touch mode. It is not used. Instead:
  - `BlockingScreen` is a focus trap: root `focusGroup()` with `onExit = { cancelFocusChange() }`, and a
    `FocusRequester` on it that a `LaunchedEffect` requests when the screen appears. That moves focus (and the IME)
    out of the content. The working screen has nothing focusable, so its content sits in a `focusable()` anchor; the
    failure screen's group hands focus to Retry.
  - The content wrapper has `onPreviewKeyEvent { blocking }`, a second guard so Enter or Space cannot activate a
    content node that still has focus for a frame.
  - Idle writes nothing to the content's focus properties, so touch-mode focus is exactly as without the host.
- Focus that was inside the content is cleared, not restored, when the blocking screen goes away.
- Content stays in the same `Box`; the compositions count remains 1 (task38).
- Tests: `DatasetTransitionHostInputHostTest` (Robolectric): Back (5), Tab/direct request/Enter/text-field focus over
  a plain, a `verticalScroll` and a `focusGroup()` container with an idle positive control, own-progress kinds
  unchanged, and touch-mode focus unchanged while idle. The scroll-container, text-field and touch-mode tests fail on
  the first version of this task (`canFocus` on the wrapper).
- Known limit: a `Dialog`/modal window that is already open (its own `ComponentDialog` window) is not covered by the
  overlay handler, the focus trap or the content's semantics hiding, because it is not a child of the content tree.
  Hosts checked: `AssociationSheet`, `WholeCopyChoiceSheet` and `BackupsMissing` hide their sheet while their
  transition runs (`isSheetVisible = ... && !isWorking`). `ErasureDialogHost` keeps its final-confirmation dialog up
  with `busy = true` while the Google erasure runs (`asksFinal = ConfirmFinal || isBusy`), so it stays above the
  working screen by design. A transition that starts in the background (convergence, a resumed erasure, a sync-driven
  whole-copy replace) while an unrelated sheet or dialog of the content is open does not close it. Not changed here.
- Needs a device check: the real OS Back callback path (gesture and 3-button) reaching the overlay handler, and
  TalkBack/keyboard focus landing on the blocking screen. The host tests dispatch through
  `OnBackPressedDispatcher.onBackPressed()`.
