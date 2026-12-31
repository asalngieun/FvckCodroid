---
name: android-crash
description: Diagnosing Android runtime crashes from a logcat stack trace - AndroidRuntime, NullPointerException, WindowLeaked, NetworkOnMainThreadException, foreground service and inflate errors, and the fix for each.
---

# Android crash playbook

Use this when the app crashes, misbehaves at launch, or the user pastes a stack trace / logcat excerpt.

## Reading a stack trace

1. Find the first `FATAL EXCEPTION: main` block. The line right after it is the exception class and
   message (`java.lang.NullPointerException: Attempt to invoke virtual method ... on a null object reference`).
2. Look at the FIRST `Caused by:` if there is one - that is the real cause; the outer exception is
   usually a wrapper (`RuntimeException`, `IllegalStateException`).
3. The topmost frame in your own package (`com.example.app...`) is where it went wrong. Frames above it
   are framework or library code that called you.
4. Note the thread: `main` means UI thread work (network, disk, view access); a background thread crash
   usually comes from a coroutine, a WorkManager worker, or a callback after the screen closed.
5. Map the line number to the source with `read_file` (with `start_line`/`end_line` around it) and
   `get_diagnostics` on the file.

## Common crashes and fixes

- **NullPointerException** on a view or lateinit: the view is not inflated yet, the ID is missing from
  the layout, or the property was never initialised. Check the layout has the `android:id`, initialise
  in `onCreate` after `setContentView`, and avoid `!!` on nullable results (`findViewById` can be null).
- **WindowLeaked / "Activity has leaked window"**: a dialog, popup or ProgressDialog was shown and the
  Activity finished or rotated before it was dismissed. Dismiss in `onDestroy`/`onStop`, or use a
  lifecycle-aware dialog (Compose `Dialog` inside the composition).
- **NetworkOnMainThreadException**: a network call (OkHttp, HttpURLConnection, Retrofit synchronous) ran
  on the main thread. Move it to a coroutine on `Dispatchers.IO`, a ViewModel `viewModelScope`, or a
  WorkManager job. In Compose, never call the network from a composable body.
- **Resources$NotFoundException**: a resource ID is 0 or a string was passed where a resource ID is
  expected, or the resource does not exist in the current qualifier. Check `R.string.x`/`R.drawable.x`
  exists and the layout reference is `@string/...`.
- **ClassNotFoundException / NoClassDefFoundError** for an activity or receiver: the class is not in
  the APK (wrong module, removed), the manifest name is misspelled, or a release build was stripped by
  R8 - add a `-keep` rule.
- **InflateException / Binary XML file line #**: a layout has an unknown attribute, a custom view class
  cannot be constructed (needs a `(Context, AttributeSet)` constructor), or a referenced resource is
  missing. Read the nested `Caused by` for the real error.
- **IllegalStateException: Fragment ... not attached to a context** or `ViewLifecycleOwner`: you touched
  views after `onDestroyView`. Access views in `onViewCreated`..`onDestroyView`, or use
  `viewLifecycleOwner.lifecycleScope`.
- **ForegroundServiceStartNotAllowedException / MissingForegroundServiceTypeException**: on Android 12+
  a foreground service cannot start from the background; on Android 14+ every foreground service must
  declare a `foregroundServiceType` and the matching permission in the manifest. Start it from a
  visible activity or a user-visible notification.
- **SecurityException: Permission Denial / exported**: a component is not exported and another app
  tried to start it, or a runtime permission was not requested. Check `android:exported` and request
  dangerous permissions at runtime before use.
- **ANR (Application Not Responding)**: the main thread was blocked > 5s (network, database, big file
  I/O, `Thread.sleep`, a tight loop). Move the work off the main thread.
- **TransactionTooLargeException**: an Intent extra or saved state is too large (bitmap, big list). Pass
  an ID or a URI and load the data on the other side.
- **State lost after process death**: the process was killed in the background and the Activity was
  recreated with saved state. Keep durable data in a ViewModel + repository/database; only small UI
  state in `onSaveInstanceState`/`rememberSaveable`.

## Launch-time checklist

When an app crashes right after launch, check in this order:

1. The launcher activity exists in the manifest with `android:exported="true"` and the MAIN/LAUNCHER
   intent-filter; the class name matches its package (`.MainActivity` resolves against the namespace).
2. The theme referenced by `<application android:theme>` exists in `res/values/themes.xml`.
3. The icon and label resources referenced by `<application>` exist (`@mipmap/ic_launcher`,
   `@string/app_name`).
4. The `Application` class (if declared) extends `android.app.Application` and is not stripped.
5. Any `android:name` of a component is a real class in the module's sources or a library.
6. Run `validate_manifest` - it checks most of the manifest points above.

## Verifying a fix

- Rebuild with `run_task` (or `run_tests` for unit tests), then read the failure with
  `read_build_log` if the build fails.
- Explain the root cause in one sentence before the fix, and keep the change minimal: fix the cause,
  not the symptom (do not wrap everything in `try/catch` or add `!!`).
