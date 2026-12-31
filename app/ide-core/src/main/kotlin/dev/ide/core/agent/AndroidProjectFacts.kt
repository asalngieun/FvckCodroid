package dev.ide.core.agent

import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.resources.AndroidManifestInfo
import dev.ide.android.support.resources.AndroidManifestParser
import dev.ide.core.IdeServices
import dev.ide.core.gradle.GradleVersionCatalog
import dev.ide.model.LibraryDependency
import dev.ide.model.Module
import dev.ide.model.ModuleDependency
import java.nio.file.Files
import java.nio.file.Path

/**
 * A compact, structured picture of the open Android project for the agent: SDK levels, namespace/applicationId,
 * build features and variants, the manifest's permissions and components, the main dependencies, and the
 * detected build-tool versions.
 *
 * Two views come out of the same facts:
 * - [context] is a short summary folded into the session context every turn (cached by project state), so the
 *   model knows the SDK levels and Compose/flavor setup without spending a tool call.
 * - [full] backs the `android_project_facts` tool when the model wants the complete, structured list.
 */
internal object AndroidProjectFacts {

    private data class ModuleFacts(
        val name: String,
        val type: String,
        val facet: AndroidFacet,
        val applicationId: String,
        val manifest: AndroidManifestInfo?,
        val manifestPath: Path?,
        val libraries: List<String>,
        val moduleDeps: List<String>,
    )

    private data class Facts(
        val modules: List<ModuleFacts>,
        val versions: Map<String, String>,
        val libraries: List<String>,
    )

    fun androidModules(engine: IdeServices): List<Module> =
        engine.modules().filter { it.facets.get(AndroidFacet.KEY) != null }

    fun hasAndroid(engine: IdeServices): Boolean = androidModules(engine).isNotEmpty()

    /** The short summary for the session context, or null for a project with no Android module. */
    fun context(engine: IdeServices): String? {
        if (!hasAndroid(engine)) return null
        val key = stamp(engine)
        cache?.let { (stamp, text) -> if (stamp == key) return text }
        val text = runCatching { renderContext(collect(engine)) }.getOrNull()
        cache = key to text
        return text
    }

    /** The full structured facts, for the `android_project_facts` tool. */
    fun full(engine: IdeServices): String {
        if (!hasAndroid(engine)) return "This project has no Android module (no module has an Android facet)."
        return renderFull(collect(engine), engine.workspaceRoot)
    }

    // --- caching -------------------------------------------------------------------------------

    @Volatile
    private var cache: Pair<String, String?>? = null

    /** What the facts depend on: the modules' facets and dependencies, the manifests, and the Gradle files. */
    private fun stamp(engine: IdeServices): String = buildString {
        val root = engine.workspaceRoot
        append(root)
        for (m in engine.modules()) {
            append('|').append(m.id.value).append(':').append(m.type.id).append(':').append(m.facets.get(AndroidFacet.KEY))
            append(':').append(m.dependencies.joinToString(","))
            val manifest = engine.manifestPath(m)
            append(':').append(manifest?.let { mtime(it) })
        }
        for (name in GRADLE_FILES) append('|').append(name).append('=').append(mtime(root.resolve(name)))
    }

    private val GRADLE_FILES = listOf(
        "build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle",
        "gradle.properties", "gradle/libs.versions.toml", "libs.versions.toml",
    )

    private fun mtime(file: Path): String =
        runCatching { if (Files.isRegularFile(file)) Files.getLastModifiedTime(file).toMillis().toString() else "-" }.getOrDefault("-")

    // --- collecting ----------------------------------------------------------------------------

    private fun collect(engine: IdeServices): Facts {
        val modules = androidModules(engine).map { m ->
            val facet = m.facets.get(AndroidFacet.KEY)!!
            val manifestPath = engine.manifestPath(m)
            val manifest = manifestPath?.takeIf { Files.isRegularFile(it) }?.let { AndroidManifestParser.parse(it) }
            ModuleFacts(
                name = m.name,
                type = m.type.id,
                facet = facet,
                applicationId = facet.applicationId ?: facet.namespace,
                manifest = manifest,
                manifestPath = manifestPath,
                libraries = m.dependencies.filterIsInstance<LibraryDependency>().map { it.library.name },
                moduleDeps = m.dependencies.filterIsInstance<ModuleDependency>().map { it.target.value },
            )
        }
        val root = engine.workspaceRoot
        return Facts(modules, buildVersions(root), detectLibraries(modules.flatMap { it.libraries }))
    }

    /** The main libraries a coordinate list names (Compose, Room, Hilt, …), in first-seen order. */
    private fun detectLibraries(coordinates: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (c in coordinates) {
            val sign = LIBRARY_SIGNS.firstOrNull { (prefix, _) -> c.startsWith(prefix) } ?: continue
            out += sign.second
        }
        return out.toList()
    }

    /** Specific prefixes first: a coordinate takes the first label that matches it. */
    private val LIBRARY_SIGNS = listOf(
        "androidx.compose.material3" to "Compose Material 3",
        "androidx.compose.material" to "Compose Material",
        "androidx.compose.ui" to "Jetpack Compose",
        "androidx.compose.foundation" to "Jetpack Compose",
        "androidx.compose.runtime" to "Jetpack Compose",
        "androidx.compose" to "Jetpack Compose",
        "androidx.activity:activity-compose" to "Activity Compose",
        "androidx.navigation" to "Navigation",
        "androidx.room" to "Room",
        "androidx.lifecycle" to "Lifecycle/ViewModel",
        "androidx.work" to "WorkManager",
        "androidx.paging" to "Paging",
        "androidx.datastore" to "DataStore",
        "androidx.hilt" to "Hilt (AndroidX)",
        "com.google.dagger" to "Hilt/Dagger",
        "com.squareup.retrofit2" to "Retrofit",
        "com.squareup.okhttp3" to "OkHttp",
        "com.squareup.moshi" to "Moshi",
        "com.google.code.gson" to "Gson",
        "org.jetbrains.kotlinx:kotlinx-serialization" to "kotlinx.serialization",
        "org.jetbrains.kotlinx:kotlinx-coroutines" to "Coroutines",
        "io.coil-kt" to "Coil",
        "com.google.android.material" to "Material Components",
        "com.google.firebase" to "Firebase",
        "io.ktor" to "Ktor",
        "androidx.test" to "AndroidX Test",
        "junit" to "JUnit",
    )

    /** AGP / Kotlin / Compose versions from the version catalog or the root build scripts, when present. */
    private fun buildVersions(root: Path): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val catalogFile = listOf("gradle/libs.versions.toml", "libs.versions.toml").map { root.resolve(it) }
            .firstOrNull { Files.isRegularFile(it) }
        if (catalogFile != null) {
            val catalog = runCatching { GradleVersionCatalog.parse(Files.readString(catalogFile)) }.getOrNull()
            if (catalog != null) {
                val versions = catalog.versions
                fun pick(predicate: (String) -> Boolean): String? = versions.entries.firstOrNull { predicate(it.key) }?.value
                pick { it == "agp" || it == "android.gradle.plugin" || it == "androidGradlePlugin" || (it.contains("android") && it.contains("gradle")) }
                    ?.let { out["AGP"] = it }
                pick { it == "kotlin" || (it.startsWith("kotlin") && !it.startsWith("kotlinx")) }?.let { out["Kotlin"] = it }
                pick { it.contains("compose") && it.contains("bom") }?.let { out["Compose BOM"] = it }
                pick { it == "compose.compiler" || it == "composeCompiler" }?.let { out["Compose compiler"] = it }
            }
        }
        for (name in listOf("build.gradle.kts", "build.gradle")) {
            val file = root.resolve(name)
            if (!Files.isRegularFile(file)) continue
            val text = runCatching { Files.readString(file) }.getOrNull() ?: continue
            if ("AGP" !in out) {
                firstVersion(
                    text,
                    """id\(\s*["']com\.android\.(?:application|library)["']\s*\)\s*version\s*["']([\d.]+)["']""",
                    """com\.android\.tools\.build:gradle:([\d.]+)""",
                    """com\.android\.(?:application|library)["'][^\n]*?version\s*["']([\d.]+)["']""",
                )?.let { out["AGP"] = it }
            }
            if ("Kotlin" !in out) {
                firstVersion(
                    text,
                    """id\(\s*["']org\.jetbrains\.kotlin\.[\w.]+["']\s*\)\s*version\s*["']([\d.]+)["']""",
                    """org\.jetbrains\.kotlin:kotlin-gradle-plugin:([\d.]+)""",
                )?.let { out["Kotlin"] = it }
            }
        }
        return out
    }

    private fun firstVersion(text: String, vararg patterns: String): String? {
        for (p in patterns) Regex(p).find(text)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    // --- rendering -----------------------------------------------------------------------------

    private fun features(f: AndroidFacet): List<String> = buildList {
        if (f.buildFeatures.compose) add("Compose")
        if (f.buildFeatures.viewBinding) add("viewBinding")
        if (f.buildFeatures.serialization) add("kotlinx.serialization")
        if (f.buildFeatures.parcelize) add("parcelize")
        if (f.buildFeatures.kspProcessors.isNotEmpty()) add("KSP: " + f.buildFeatures.kspProcessors.joinToString(", "))
    }

    private fun variants(f: AndroidFacet): String = buildString {
        val types = f.buildTypes.map { it.name }.ifEmpty { listOf("debug", "release") }
        append("build types: ").append(types.joinToString(", "))
        if (f.productFlavors.isNotEmpty()) {
            append("; flavors: ").append(f.productFlavors.joinToString(", ") { fl ->
                fl.dimension?.let { "${fl.name} ($it)" } ?: fl.name
            })
        }
        if (f.flavorDimensions.isNotEmpty()) append("; dimensions: ").append(f.flavorDimensions.joinToString(", "))
    }

    private fun renderContext(f: Facts): String = buildString {
        append("Android project (CodeAssist builds it natively; no Gradle daemon):\n")
        for (m in f.modules) {
            val a = m.facet
            append("- ").append(m.name).append(" [").append(m.type).append("]")
            append(" namespace=").append(a.namespace)
            if (m.applicationId != a.namespace) append(" applicationId=").append(m.applicationId)
            append(" compileSdk=").append(a.compileSdk).append(" minSdk=").append(a.minSdk).append(" targetSdk=").append(a.targetSdk)
            val feats = features(a)
            if (feats.isNotEmpty()) append(" features=").append(feats.joinToString("+"))
            if (a.productFlavors.isNotEmpty() || a.buildTypes.any { it.name != "debug" && it.name != "release" }) {
                append(" (").append(variants(a)).append(")")
            }
            append('\n')
            m.manifest?.let { man ->
                if (man.permissions.isNotEmpty()) {
                    append("  permissions: ").append(man.permissions.joinToString(", ").take(240)).append('\n')
                }
                if (man.components.isNotEmpty()) {
                    append("  components: ").append(
                        man.components.joinToString(", ") { "${it.kind} ${it.name.substringAfterLast('.')}" }.take(240),
                    ).append('\n')
                }
            }
            if (m.libraries.isNotEmpty()) {
                append("  dependencies: ").append(m.libraries.joinToString(", ").take(300)).append('\n')
            }
        }
        if (f.libraries.isNotEmpty()) append("Libraries detected: ").append(f.libraries.joinToString(", ")).append(".\n")
        if (f.versions.isNotEmpty()) {
            append("Build tool versions: ").append(f.versions.entries.joinToString(", ") { "${it.key} ${it.value}" }).append(".\n")
        }
        append("Tools: android_project_facts (full structured facts), validate_manifest (check manifests and res/ after edits), read_build_log (search the full build log after run_task).")
    }

    private fun renderFull(f: Facts, root: Path): String = buildString {
        append("Android project facts (root: ").append(root).append(")\n")
        append("Modules (").append(f.modules.size).append("):\n")
        for (m in f.modules) {
            val a = m.facet
            append("\n- ").append(m.name).append(" [").append(m.type).append("] (").append(if (a.isApplication) "application" else "library").append(")\n")
            append("  namespace: ").append(a.namespace).append('\n')
            append("  applicationId: ").append(m.applicationId).append('\n')
            append("  compileSdk: ").append(a.compileSdk).append(", minSdk: ").append(a.minSdk).append(", targetSdk: ").append(a.targetSdk).append('\n')
            append("  ").append(variants(a)).append('\n')
            val feats = features(a)
            if (feats.isNotEmpty()) append("  features: ").append(feats.joinToString(", ")).append('\n')
            if (a.versionName != AndroidFacet.DEFAULT_VERSION_NAME || a.versionCode != AndroidFacet.DEFAULT_VERSION_CODE) {
                append("  versionName: ").append(a.versionName).append(", versionCode: ").append(a.versionCode).append('\n')
            }
            if (m.moduleDeps.isNotEmpty()) append("  module dependencies: ").append(m.moduleDeps.joinToString(", ")).append('\n')
            append("  manifest: ").append(m.manifestPath ?: "(none)").append('\n')
            m.manifest?.let { man ->
                if (man.packageName != null) append("    package: ").append(man.packageName).append('\n')
                if (man.permissions.isNotEmpty()) append("    permissions: ").append(man.permissions.joinToString(", ")).append('\n')
                if (man.components.isNotEmpty()) {
                    append("    components:\n")
                    man.components.forEach { append("      - ").append(it.kind).append(' ').append(it.name).append('\n') }
                }
                if (man.applicationName != null) append("    application class: ").append(man.applicationName).append('\n')
            }
            if (m.libraries.isNotEmpty()) {
                append("  libraries (").append(m.libraries.size).append("):\n")
                m.libraries.forEach { append("    - ").append(it).append('\n') }
            }
        }
        if (f.libraries.isNotEmpty()) append("\nLibraries detected: ").append(f.libraries.joinToString(", ")).append(".\n")
        if (f.versions.isNotEmpty()) {
            append("\nBuild tool versions: ").append(f.versions.entries.joinToString(", ") { "${it.key} ${it.value}" }).append(".\n")
        }
        append("\nRun validate_manifest after editing a manifest or res/ file.")
    }
}
