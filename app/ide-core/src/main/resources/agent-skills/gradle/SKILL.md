---
name: gradle
description: Gradle and Android Gradle Plugin in CodeAssist - dependencies and version catalogs, KSP vs kapt, build variants and flavors, R8, SDK levels, and fixing build failures with run_task/read_build_log.
---

# Gradle, AGP and builds

CodeAssist builds Android projects natively (in-process resource processing, dexing and compilation),
not by talking to a Gradle daemon. The project model still mirrors Gradle's: modules, dependencies,
variants, flavors and Android facets.

## Dependencies

- Find a library with `search_dependency` (Maven Central and Google Maven, judged for compatibility with
  the module), then add it with `add_dependency` (choose the scope: `implementation`, `api`,
  `testImplementation`, ...). Do not hand-write a dependency line into a build script when the tool can
  add it.
- Prefer a version catalog (`gradle/libs.versions.toml`) in projects that already have one: add the
  version under `[versions]`, the coordinate under `[libraries]`, then reference `libs.<alias>` in the
  module's build script. Keep the alias style the project already uses.
- `androidx.compose:compose-bom:<version>` pins all Compose artifacts: declare it once with
  `platform(...)` and omit versions from the Compose libraries.
- After changing dependencies or a build file, call `reload_project` so the IDE re-reads the model, then
  `get_diagnostics` or `run_task` to confirm.

## KSP vs kapt

- Use KSP for Room, Moshi, Hilt and other modern processors; kapt is deprecated for new code and slower.
- The KSP plugin version must match the Kotlin version (`<kotlinVersion>-<kspVersion>`). A mismatch is a
  build failure before any code runs.
- In CodeAssist, enabling a bundled processor on the module (Room, Hilt, Moshi, Glide) adds its runtime
  and runs KSP for it; do not add a second processor artifact by hand.
- Annotations alone do nothing: Room needs `@Entity`/`@Dao`/`@Database` plus the KSP processor, Hilt needs
  `@HiltAndroidApp` on the Application and `@AndroidEntryPoint` on the Activity.

## SDK levels and variants

- `compileSdk` is what the module compiles against (the `android.jar`); `minSdk` is the lowest device that
  can install the app; `targetSdk` changes runtime behaviour (Android 12+ requires explicit
  `android:exported` on components with intent-filters; Android 13+ needs runtime notification permission).
- Keep `minSdk`/`targetSdk` in the module's Android facet (or Gradle `defaultConfig`); a `<uses-sdk>` in
  the manifest is legacy and ignored by AGP.
- Build variants are the cross-product of build types (`debug`, `release`) and product flavors. A flavor
  can override `applicationId`, `applicationIdSuffix`, `versionName` and manifest placeholders; a
  placeholder is written `${key}` in the manifest and resolved from `manifestPlaceholders`.
- Debug builds are signed with the debug key automatically. Release builds need a signing config;
  R8/minify is off unless enabled (`isMinifyEnabled`/`minifyEnabled`).

## Build tasks and logs

- `list_tasks` shows the runnable tasks (`assemble:<module>:<variant>`, `test:<module>`, ...).
- `run_task` waits for the build and returns the status, diagnostics, and the last 200 log lines. When
  the log was cut, call `read_build_log` with `grep` (e.g. `error:`, `Unresolved reference`,
  `FAILURE`) or `offset`/`limit` to search the whole log. The first error is the cause; the last
  "Execution failed for task" line only names the task.
- `run_tests` runs JVM unit tests and reports each failure with its message.

## Common build failures

- **Duplicate resources**: the same resource name is declared twice for one qualifier (two
  `values*/strings.xml`, or `values/strings.xml` and `values/colors.xml` both defining it). Remove or
  rename one; `validate_manifest` reports duplicates.
- **Manifest merger failed**: a component lacks `android:exported`, a provider lacks
  `android:authorities`, an authority or permission is declared twice, or a library attribute needs
  `tools:replace="android:..."`. Run `validate_manifest` and read the reported line.
- **Unresolved reference / cannot find symbol**: wrong name or import, a missing dependency on this
  module, or generated code (R, BuildConfig, KSP output) that did not generate because its input failed.
  Check the first error, not the last.
- **Unresolved reference: R**: a resource XML failed to compile (malformed XML, invalid file name, bad
  attribute) or the module has no namespace. Fix the resource error first.
- **Incompatible Kotlin version**: a library was compiled with a newer Kotlin than the project's plugin.
  Align the Kotlin plugin version with the library, or use an older library version.
- **Too many methods / cannot fit requested classes**: the 64K method limit. Remove unused dependencies
  or enable multidex (native on minSdk 21+).
- **compileSdk / android.jar not found**: the platform for the module's `compileSdk` is not installed;
  lower it or install that platform.

## R8 and release

- R8 shrinks, optimizes and obfuscates. Keep rules go in `proguard-rules.pro` (or the module's
  `proguardFiles`); reflection, serialization models and JNI-called classes usually need `-keep` rules.
- `shrinkResources` requires minify; it removes unused resources and can break resources looked up by
  name at runtime unless kept.
- If a release-only crash appears, suspect R8: keep the class or add the library's consumer rules.
