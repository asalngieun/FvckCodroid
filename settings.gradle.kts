rootProject.name = "codeassist"

pluginManagement {
    // build-logic hosts plugins that depend on AGP (the `dev.ide.kotlinc-art` Kotlin-compiler-on-ART
    // instrumentation) — they must share AGP's classloader, which buildSrc can't provide.
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    // Build-wide AGP settings; used here only for how R8 runs (below). Same version as AGP in libs.versions.toml.
    id("com.android.settings") version "9.2.1"
}

// R8 runs in its own JVM with its own heap, so the Gradle daemon keeps its 3 GB (gradle.properties) and the
// extra memory exists only while a minified build shrinks. R8 reads the whole app, bundled toolchain
// included, and gets 9 GB. (Dexing the toolchain outside R8 held it in 5 GB and 154s, but shipped a `j$`
// library missing what the toolchain needed, so it was switched off in 3.48.2 and later removed; the
// plugin is in history at 6d119afbc, and bringing it back means getting D8's desugared-library keep rules
// to L8 first.) The root build script turns
// horizontal class merging off with a system property of the daemon, which a separate JVM never sees, so
// it is passed again here.
android {
    execution {
        profiles {
            create("isolatedR8") {
                r8 {
                    runInSeparateProcess = true
                    jvmOptions += listOf("-Xmx9g", "-Dcom.android.tools.r8.disableHorizontalClassMerging=true")
                }
            }
        }
        defaultProfile = "isolatedR8"
    }
}

dependencyResolutionManagement {
    // Modules must not declare their own repositories; all resolution flows through here.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google() // Compose Multiplatform / AndroidX artifacts
        // :kotlin-compiler-deps only: the unshaded `-for-ide` compiler and the un-relocated IntelliJ platform
        // it needs. Not on Maven Central; JetBrains-only repos. Scoped so normal resolution never consults them.
        maven("https://redirector.kotlinlang.org/maven/kotlin-ide-plugin-dependencies") {
            content { includeGroup("org.jetbrains.kotlin") }
        }
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") {
            content {
                includeGroupByRegex("org\\.jetbrains\\.intellij.*")
                includeGroup("org.jetbrains.kotlin")
                includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm") // JB coroutines fork (…-intellij-N)
                // The syntax-tree builder the Kotlin compiler's multiplatform parser is written against,
                // vendored into :kotlin-syntax. Not on Maven Central, and one of the few IntelliJ artifacts
                // published for Apple targets, which is what lets that parser reach iOS at all. The regex
                // also admits its per-target siblings (syntax-api-jvm, -iosarm64, -iossimulatorarm64): a
                // multiplatform artifact publishes each variant as its own module, so a filter naming only
                // the root coordinate resolves the metadata and then finds no jar.
                includeModuleByRegex("org\\.jetbrains", "syntax-api.*")
                // The wasm variant of syntax-api (the browser Playground) depends on this sibling module.
                includeModuleByRegex("org\\.jetbrains", "multiplatform.*")
            }
        }
        maven("https://cache-redirector.jetbrains.com/intellij-repository/releases") {
            content {
                includeGroupByRegex("com\\.jetbrains\\.intellij.*")
                includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm") // JB coroutines fork
            }
        }
        // AdMob mediation (:ide-android only). The Google-Maven adapter artifacts (com.google.ads.mediation:*)
        // pull each network's underlying SDK, and Pangle/Mintegral host theirs in their OWN Maven repos (not on
        // Maven Central or Google Maven — per Google's mediation setup docs). Scoped by group so normal
        // resolution never consults them. (Meta's SDK IS on Maven Central, so it needs no extra repo.)
        maven("https://artifact.bytedance.com/repository/pangle") {
            content { includeGroupByRegex("com\\.pangle\\..*") }
        }
        maven("https://dl-maven-android.mintegral.com/repository/mbridge_android_sdk_oversea") {
            content { includeGroupByRegex("com\\.mbridge\\..*") }
        }
    }
}

// Self-hosting: `generateNativeModel` exports this build for CodeAssist's own build system, and the
// repositories it must record live here rather than on any project (`FAIL_ON_PROJECT_REPOS`), where a
// project-level task cannot read them. Hand them to the root project as `name|url` pairs.
gradle.rootProject {
    extra["nativeModelRepositories"] = dependencyResolutionManagement.repositories
        .filterIsInstance<MavenArtifactRepository>()
        .map { "${it.name}|${it.url}" }
}


// Dependency direction points downward only (acyclic) — see README.md / docs.
//   platform-core  <- vfs-api <- project-model-api <- { build-api, language-api }
//   project-model-api <- deps-api
//   language-api <- { index-api, analysis-api } ; index-api <- analysis-api (diagnostics/analyzers/fixes)
//   language-api <- block-api ; block-api <- block-impl (projectional/block editor)
//   ide-ui (Compose Multiplatform UI) <- { ide-desktop (JVM launcher), ide-android (Android launcher) }

// Android-only tree: this repository carries the modules the Android app (:ide-android) builds from.
// The desktop, iOS, embedded, CLI, Playground and sample-plugin shells are not included here.
include(
    ":platform-core",
    ":platform-json",
    ":vfs-api",
    ":project-model-api",
    ":project-model-impl",
    ":build-api",
    ":build-engine",
    ":android-support",
    ":applog-runtime",

    ":language-api",
    ":index-api",
    ":index-impl",
    ":analysis-api",
    ":analysis-impl",
    ":lang-jdt",
    ":lang-java",
    ":lang-xml",
    ":lsp-api",
    ":lsp-client",
    ":lang-kotlin-index",
    ":kotlin-compiler-deps",
    ":intellij-psi-host",
    ":lang-kotlin",
    ":lang-ksp",

    ":decompiler",
    ":jvm-build",
    ":interp-core",
    ":interp-api",
    ":interp-impl",
    ":jvm-interp",
    ":jvm-vm",
    ":jvm-vm-fixtures",
    ":jdwp-client",
    ":deps-api",
    ":deps-impl",
    ":vcs-api",
    ":vcs-impl",
    ":analytics-api",
    ":analytics-impl",
    ":store-api",
    ":store-impl",
    ":block-api",
    ":block-impl",
    ":plugin-api",
    ":plugin-ui-api",
    ":plugin-bom",
    ":plugin-impl",
    ":agent-api",
    ":agent-impl",
    ":agent-mcp",
    ":layout-preview-api",
    ":layout-preview-impl",
    ":android-layout-api",
    ":model-api",
    ":project-templates",
    ":kotlin-classfile",
    ":awt-toolkit",
    ":bench-support",
    ":test-support",
    ":kotlin-syntax",
    ":interp-compose",
    ":ide-ui-api",
    ":store-bridge",
    ":model-bridge",
    ":ide-ui-resources",
    ":ide-ui-core",
    ":ide-ui-components",
    ":ide-ui-editor",
    ":ide-ui-screens",
    ":ide-ui-testing",
    ":ide-ui",
    ":agent-ui",
    ":vcs-ui",
    ":layout-editor",
    ":ide-core",
    ":art-compat",
    ":ide-android",
)

// ---------------------------------------------------------------------------------------------------
// Where each module lives on disk.
//
// Modules are grouped into layer directories, but their Gradle paths stay FLAT: the Kotlin editor
// backend is `:lang-kotlin` at `lang/lang-kotlin`, never `:lang:kotlin`. Every `project(":x")`
// dependency, `./gradlew :x:test` invocation, CI task path and published coordinate therefore reads
// the same before and after the grouping. This block is the only place the two are tied together.
//
// A module listed in the `include(...)` calls above but missing here is still expected at the repo
// root; the `require` below turns that into a clear message rather than a missing-directory error.
val layers = mapOf(
    // The framework's foundation: services, the virtual file system, the project/module model.
    "platform" to listOf(
        "model-api", "platform-core", "platform-json", "vfs-api", "project-model-api",
        "project-model-impl", "project-templates",
    ),
    // Everything that reads source: the language SPI, indexes, analysis, the per-language backends,
    // the compiler/PSI hosts they parse against, and the block (projectional) editor over them.
    "lang" to listOf(
        "kotlin-classfile", "kotlin-syntax",
        "language-api", "index-api", "index-impl", "analysis-api", "analysis-impl",
        "lang-jdt", "lang-java", "lang-kotlin", "lang-kotlin-index", "lang-ksp", "lang-xml", "lsp-api", "lsp-client",
        "kotlin-compiler-deps", "intellij-psi-host", "decompiler", "block-api", "block-impl",
    ),
    // The build system. Named `build-system` rather than `build` because `build/` is the root
    // project's own Gradle output directory.
    "build-system" to listOf("build-api", "build-engine", "jvm-build"),
    // Executing project code on device: the source interpreter, the bytecode VM, and the AWT/Swing
    // surface an interpreted program draws into.
    "run" to listOf("interp-api", "interp-core", "interp-impl", "interp-compose", "jvm-interp", "jvm-vm", "jvm-vm-fixtures", "awt-toolkit", "jdwp-client"),
    // Android as a target platform: the facet/variant model, the XML layout preview, the ART
    // compatibility shims and the bundled app-log runtime.
    "android" to listOf(
        "android-support", "art-compat",
        "layout-preview-api", "layout-preview-impl", "applog-runtime", "android-layout-api", "layout-editor",
    ),
    // Cross-cutting services, each an api/impl pair (plus its own Compose UI where it has one):
    // dependency resolution, version control, the Projects Store, analytics, the AI agent.
    "services" to listOf(
        "deps-api", "deps-impl", "vcs-api", "vcs-impl", "vcs-ui",
        "store-api", "store-impl", "store-bridge",
        "analytics-api", "analytics-impl", "agent-api", "agent-impl", "agent-mcp", "agent-ui",
    ),
    // The plugin SPI a third-party plugin compiles against, and the host that resolves it.
    "plugins" to listOf("plugin-api", "plugin-ui-api", "plugin-bom", "plugin-impl"),
    // The IDE itself: the Compose UI, its backend port, and the Android shell.
    "app" to listOf(
        "ide-ui-api", "ide-ui-resources", "ide-ui-core", "ide-ui-components", "ide-ui-editor",
        "ide-ui-screens", "ide-ui-testing", "ide-ui", "model-bridge", "ide-core",
        "ide-android",
    ),
    // Test-only harnesses, consumed via testImplementation.
    "tools" to listOf("test-support", "bench-support"),
)

val unlayered = rootProject.children.map { it.name } - layers.values.flatten().toSet()
require(unlayered.isEmpty()) {
    "settings.gradle.kts: $unlayered are included but not assigned a layer directory, so Gradle would " +
        "look for them at the repo root. Add each to the `layers` map above."
}

val included = rootProject.children.map { it.name }.toSet()
layers.forEach { (layer, modules) ->
    modules.filter { it in included }.forEach { project(":$it").projectDir = file("$layer/$it") }
}
