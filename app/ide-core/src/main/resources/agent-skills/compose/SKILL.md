---
name: compose
description: Jetpack Compose UI work - state hoisting, remember/rememberSaveable, recomposition pitfalls, LazyColumn keys, Material 3, edge-to-edge and previews. Load before building or changing a Compose screen.
---

# Jetpack Compose

Use this when writing or changing a `@Composable` screen, a theme, or a Compose preview.

## State

- Keep composables stateless where possible: pass the value and an `onChange` lambda in, own the
  state higher up (state hoisting). A screen-level composable reads the `ViewModel` state and passes
  plain values down.
- `remember { mutableStateOf(...) }` survives recomposition, not configuration change or process death.
  Use `rememberSaveable { mutableStateOf(...) }` for user input that must survive rotation and restore.
  `rememberSaveable` needs a `Saver` for custom types; primitives, `String`, `Parcelable` and `Serializable`
  work out of the box.
- For a list held in state use `mutableStateListOf<T>()`, or assign a NEW list
  (`items = items + newItem`). Mutating a plain `List` in place does not trigger recomposition.
- Derive computed state with `derivedStateOf` only when the input changes more often than the result
  (e.g. a scroll position -> "show scroll-to-top button"); otherwise compute it directly in the body.
- Collect a `StateFlow` with `collectAsStateWithLifecycle()` (needs `androidx.lifecycle:lifecycle-runtime-compose`)
  so collection stops when the screen is not visible. Plain `collectAsState()` keeps collecting in the background.
- One-shot events (navigate, show a snackbar) belong in a `Channel`/`SharedFlow` consumed in a
  `LaunchedEffect`, not in state that re-fires after recomposition.

## Recomposition rules

- Never do side effects directly in a composable body (network, database, logging, starting a coroutine
  without a scope). Use `LaunchedEffect(key)`, `rememberCoroutineScope()`, or `DisposableEffect`.
- `LaunchedEffect(key)` restarts when `key` changes; pass the smallest key that should restart it.
  `LaunchedEffect(Unit)` runs once per composition.
- Lambdas passed to children should be stable: pass `onClick = { viewModel.onClick() }` or a method
  reference; avoid capturing changing state in a lambda that is recreated every recomposition if the
  child is expensive. `Modifier` should be the first optional parameter and default to `Modifier`.
- Modifier order matters: `padding` before `background` pads the background too; `clickable` after
  `padding` shrinks the click area. Put size/clickable/padding in the order the layout needs.
- `key(id) { ... }` inside a loop preserves per-item state when the list reorders.

## Lists

- `LazyColumn` / `LazyRow`: use `items(list, key = { it.id })` so item state follows the item.
  Add `contentType` when rows have different layouts. Never put a `LazyColumn` inside a vertically
  scrolling `Column` (it crashes with an infinite height); give it a fixed height or use a single list.
- Do not nest a `LazyColumn` inside another `LazyColumn`; use one list with different item types.

## Material 3 and edge-to-edge

- Wrap the app in `MaterialTheme` (or a custom `AppTheme`) with `colorScheme`, `typography`, `shapes`.
  Use `MaterialTheme.colorScheme.primary` etc. instead of hardcoded colors so dark theme works.
- Use `Scaffold` for top bars, bottom bars and snackbars; consume its `innerPadding` on the content.
- Edge-to-edge: call `enableEdgeToEdge()` in the Activity, and apply `Modifier.windowInsetsPadding(WindowInsets.safeDrawing)`
  or `Scaffold` insets so content is not drawn under the status/navigation bars.
- Prefer `Text` with `MaterialTheme.typography.*` styles over raw `fontSize`/`fontWeight`.

## Previews

- Keep `@Preview` functions small, stateless and parameterised: `@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES)`,
  `@Preview(widthDp = 360, heightDp = 640)`, `@Preview(fontScale = 1.3f)` to check dark mode, small screens
  and large fonts.
- A preview must not touch the network or a ViewModel; pass sample data as defaults.
- After a UI change, render the preview with `screenshot_preview` (give the file path and the preview name
  when there are several) and check the layout instead of assuming it looks right.

## Common failures

- "Composable invocations can only happen from the context of a @Composable function": you called a
  composable from a lambda that is not `@Composable` (e.g. inside `onClick`) - move the call into the body
  or the lambda's composable wrapper.
- "Unresolved reference: Composable" or "Cannot find a parameter with this name": check the imports
  (`androidx.compose.runtime.Composable`, `androidx.compose.foundation.layout.*`) and that the Compose
  dependency is on the module's classpath.
- Endless recomposition / frozen UI: state is written during composition. Move the write into a
  `LaunchedEffect`, `remember` initialisation, or an event handler.
- State lost on rotation: it was `remember` instead of `rememberSaveable`, or it lived in a composable
  that was removed from composition.
- Mixing Views: embed an `AndroidView(factory = { ... })`; do not call `findViewById` on Compose views.
