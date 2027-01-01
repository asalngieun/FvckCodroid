# FvckCodroid (source)

FvckCodroid is a modified fork of [CodeAssist](https://github.com/tyron12233/CodeAssist), the Android-only
IDE that runs on Android. It keeps every feature of the upstream Android tree and adds its own branding,
theme, welcome flow and device/agent features. This tree carries the modules the Android app (`:ide-android`)
needs; the desktop, iOS, embedded, command-line and browser Playground shells are not included.

FvckCodroid lets you write Kotlin and Java, preview Compose and XML layouts, and build, sign and install
APKs on the phone itself, without a computer or a remote build server.

> **License / attribution.** CodeAssist is free software under the GNU General Public License v3.0 or
> later (see [LICENSE](LICENSE)). This tree is a modified copy: the license and copyright notices are kept,
> and the source is offered here under the same terms. The **name "CodeAssist", its logo and app icon, and
> the application id `com.tyron.code`** are not part of that license — see [TRADEMARKS.md](TRADEMARKS.md).
> FvckCodroid uses its own name, icon and application id (`com.asalngieun.fvckcodroid`).

## Features

- Kotlin and Java editing: completion, auto-import, errors as you type with quick fixes, go to
  definition/implementation, reformat and optimize imports.
- Android XML completion and validation for layouts, manifests and resource files.
- Compose `@Preview` functions render next to the code and update as you edit. XML layouts preview too,
  including your own custom views.
- Builds run on the device: aapt2, kotlinc, ecj, D8/R8 and apksigner. Builds are incremental. Output can
  be a debug APK, or a release APK or App Bundle signed with your own key.
- Multi-module projects, build variants, ViewBinding, AIDL, KSP (Room, Hilt) and Firebase's
  `google-services.json`.
- Dependencies from Maven Central, Google's Maven repository, and local JAR and AAR files.
- Import an existing Gradle project, or export a project as a Gradle project to open in Android Studio.
- Git: clone, commit, branch, merge, stash and push. With a GitHub sign-in you can clone private
  repositories and open pull requests.
- An optional AI coding agent that uses your own API key (Anthropic, Gemini, OpenAI or OpenRouter).
  The app ships with no built-in AI provider or free tier; you bring your own key.
- Device tools through [Shizuku](https://shizuku.rikka.app/) (an adb shell at uid 2000): silent APK
  install, a shell console, live app logcat, launch smoke tests, runtime permission and battery
  allowlist control, private app-data browsing for debuggable builds, RAM/memory monitoring and
  trimming, thermal status, and animation-scale/stay-awake toggles. The AI agent can also use
  `device_shell` and `device_ui` when Shizuku is granted.
- Plugins can add languages, build steps, tool windows and project templates. The MCP relay activity
  log is no longer built in; it is available as the MCVlogger plugin.

## Limitations

- CodeAssist does not run Gradle. Build scripts are read when a project is imported (dependencies,
  version catalogs, the common `android {}` options), but Gradle plugins and custom build logic are not
  executed.
- Only the bundled Kotlin compiler plugins are available: Compose, kotlinx.serialization and Parcelize.
- Kotlin support is newer than Java support and has more rough edges.
- Large projects are slow to index and build on phones with little RAM.

## How it works

Gradle is too heavy to run on a phone, so CodeAssist keeps its own project model. Each module's build is a
graph of tasks with up-to-date checks, much like Gradle's, and the tasks call the Android tools directly
instead of going through the Android Gradle Plugin. Changing one file only re-runs the tasks that depend
on it.

Java analysis uses Eclipse JDT. Kotlin uses the Kotlin compiler's parser with CodeAssist's own analysis on
top, so completion doesn't have to start a full compiler session on every keystroke. Symbol indexes for
libraries and the Android SDK are stored on disk and read in place, which keeps memory use flat as
projects grow.

Compose previews don't install anything. The project's compiled code runs in a bytecode interpreter
inside the IDE, against the real Compose runtime.

## Building from source

You need **JDK 21** (the daemon toolchain is pinned to 21 in `gradle/gradle-daemon-jvm.properties`) and the
**Android SDK** with `platforms;android-36`, `platforms;android-36.1` and `build-tools;36.0.0`.

```sh
# Build the Android app (debug variant)
./gradlew :ide-android:assembleDebug

# Optional: run the pure-Kotlin/JVM framework tests
./gradlew test
```

The debug APK is written to `app/ide-android/build/outputs/apk/debug/`.

A release build needs a keystore (`keystore.properties`, see `keystore.properties.example`) and real AdMob
ids (`ads.properties`, see `ads.properties.example`) — a signed release refuses to build without real ad
ids unless you pass `-Pcodeassist.testAdsInRelease=true`. Debug and profile builds always use Google's test
ad ids.

## Project layout

```
platform/      core services with no IDE-specific knowledge; everything depends on it
lang/          the language SPI, indexes, analysis, and the Java/Kotlin/XML backends
build-system/  the incremental task engine and the JVM build pipelines
run/           running project code on device: interpreter, bytecode VM, AWT/Swing
android/       Android support: facets, variants, layout preview, ART shims
services/      dependencies, version control, the project store, analytics, the AI agent
plugins/       the plugin SPI and the host that loads plugins
app/           the Compose UI, the IDE core and the Android launcher (:ide-android)
tools/         test harnesses and small build utilities
```

Gradle project paths are flat (`:lang-kotlin` lives in `lang/lang-kotlin`); `settings.gradle.kts` maps
them.

## Remote services and ads

The app talks to a hosted backend (Projects Store, push notifications, analytics, the
daily-challenge judge). Those services are run by the upstream project for its own releases and are not
part of the source license. Every endpoint is a build property in `app/ide-android/build.gradle.kts` —
point a fork at services of its own or leave them blank. The AdMob ids of the official app are not in this
repository, and a fork must not use them.

## License

CodeAssist is licensed under the GNU General Public License v3.0 or later. See [LICENSE](LICENSE).

The plugin SPI modules (`plugin-api`, `plugin-ui-api`, `platform-core`, `vfs-api`, `project-model-api`,
`language-api`, `index-api`, `analysis-api` and `build-api`, published under `io.github.tyron12233`) also
carry the Classpath exception (see [LICENSE-EXCEPTION](LICENSE-EXCEPTION)), so a plugin compiled against
them can use any license.

The license covers the code, not the name. A modified build needs its own name, icon and application id: see
[TRADEMARKS.md](TRADEMARKS.md).

## Credits

Based on CodeAssist by tyron12233 — <https://github.com/tyron12233/CodeAssist>.
