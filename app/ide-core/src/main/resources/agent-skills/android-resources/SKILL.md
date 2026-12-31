---
name: android-resources
description: Android resources and AndroidManifest.xml - strings, colors, themes, dimens, qualifiers, references, exported/intent-filters/deep links, adaptive icons, avoiding duplicates and validating with validate_manifest.
---

# Android resources and manifest

Load this before adding or changing files under `res/`, `AndroidManifest.xml`, a theme, or the app icon.

## Layout of res/

- `res/values/strings.xml` - `<string name="...">`; `colors.xml` - `<color>`; `dimens.xml` - `<dimen>`;
  `themes.xml`/`styles.xml` - `<style>`; `attrs.xml` - custom `<declare-styleable>` attributes.
- `res/values-night/`, `res/values-<lang>/` (e.g. `values-id`), `res/values-sw600dp/` - qualifier variants
  of the same resource names. The base `values/` file should still define every name, or the app has no
  value for other configurations.
- `res/layout/`, `res/drawable/`, `res/mipmap-*/`, `res/xml/`, `res/menu/`, `res/navigation/` - file
  resources. One file = one resource named after the file.
- File names must be lowercase letters, digits and underscores, starting with a letter
  (`ic_launcher`, not `IcLauncher` or `ic-launcher`). The same rule applies to resource `name` values.

## References and avoiding duplicates

- Reference syntax: `@string/app_name`, `@color/primary`, `@dimen/spacing`, `@style/Theme.App`,
  `@drawable/ic_add`, `@mipmap/ic_launcher`. Theme attributes use `?attr/colorPrimary` or `?colorPrimary`.
  Framework resources use the `@android:` prefix (`@android:color/white`).
- Before adding a resource, search for the name (`search_text` with `include: ["res/**"]`): a second
  `<string name="app_name">` in the same qualifier is a build error ("Duplicate resources"). Reuse the
  existing name, or pick a new, specific one (`login_title`, not `title`).
- Do not create a new colors file when `colors.xml` exists; add to the existing file so the theme keeps
  one palette.
- Format strings: `%1$s`/`%1$d` for positional arguments; escape an apostrophe as `\'` or wrap the string
  in double quotes; `@string/x` inside another string works only in XML (`@string/x`), not in code.
- Use `<plurals>` for counts (`getQuantityString`), and `translatable="false"` for brand names.

## Themes

- The app theme lives in `values/themes.xml` and is referenced from `<application android:theme="@style/Theme.App">`.
  Provide `values-night/themes.xml` with the same style name for dark mode, using a `DayNight` parent
  (e.g. `Theme.Material3.DayNight.NoActionBar`) or a `values-night` color override.
- Compose apps still need an XML theme for the Activity: a `Theme.Material3.DayNight.NoActionBar` (or
  `Theme.AppCompat`) parent, with the status bar handled by edge-to-edge.
- Keep `colors.xml` tokens (`primary`, `on_primary`, `surface`, ...) and use them from both XML and
  Compose; do not hardcode hex values in layouts.

## AndroidManifest.xml

- `<manifest>` needs the `android` namespace; the package/namespace comes from the module's namespace
  (do not add a `package` attribute unless the project already has one).
- `<application>`: `android:label="@string/app_name"`, `android:icon="@mipmap/ic_launcher"`,
  `android:theme="@style/Theme.App"`, `android:supportsRtl="true"`, `android:allowBackup="true"`.
- Every `<activity>`, `<service>`, `<receiver>`, `<provider>` needs `android:name`. If the component has
  an `<intent-filter>`, `android:exported` must be set explicitly on `targetSdk` 31+ (`"true"` for the
  launcher activity and other public entry points, `"false"` for internal components).
- The launcher activity has `<intent-filter>` with `android.intent.action.MAIN` and
  `android.intent.category.LAUNCHER` and `android:exported="true"`.
- `<provider>` requires `android:authorities` (unique across the app and its libraries) and usually
  `android:exported="false"` plus `android:grantUriPermissions` for a FileProvider.
- `<uses-permission>` declares normal permissions; dangerous ones (camera, location, notifications,
  storage) must also be requested at runtime, and `POST_NOTIFICATIONS` is required on Android 13+.
- Deep links: an `<intent-filter>` with `<action android:name="android.intent.action.VIEW"/>`,
  `<category android:name="android.intent.category.DEFAULT"/>`, `<category android:name="android.intent.category.BROWSABLE"/>`
  and `<data android:scheme="https" android:host="example.com" android:pathPrefix="/open"/>`; set
  `android:autoVerify="true"` for App Links. A library's activity needs a full class name or the
  module's own namespace.
- `<queries>` (Android 11+) is needed to see another app's package or handle an intent with
  `queryIntentActivities`/`resolveActivity`.

## Icons

- Adaptive icon: `res/mipmap-anydpi-v26/ic_launcher.xml` with `<adaptive-icon>` pointing at a
  `<foreground>` drawable and a `<background>` color/drawable; keep a PNG `mipmap-*/ic_launcher.png`
  fallback for older launchers. `android:roundIcon` is optional but should exist if declared.
- Use `@mipmap/ic_launcher` for launcher icons and `@drawable/...` for in-app images; do not put
  launcher icons under `drawable/`.

## Validate before building

- Run `validate_manifest` after editing a manifest or any `res/` file: it reports missing
  `android:exported`, provider authorities, duplicate permissions/authorities, unresolved
  `@type/name` references, duplicate resources per qualifier, malformed XML and invalid file names,
  with module, file and line.
- Then build with `run_task` (or check a single file with `get_diagnostics`).
