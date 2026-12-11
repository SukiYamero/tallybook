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
