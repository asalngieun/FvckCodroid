package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.resources.ResourceType
import dev.ide.core.IdeServices
import dev.ide.model.ContentRole
import dev.ide.model.contentRootsFor
import java.nio.file.Files

/**
 * The agent's Android-specific read tools: the project's facts in structured form (`android_project_facts`) and
 * a check of its manifests and `res/` files (`validate_manifest`). Both read only.
 *
 * They live in ide-core rather than the engine's built-ins because the facts come from the IDE's own model
 * (facets, manifest parser, merged resource repository), which the generic workspace contract does not expose.
 */
internal object AndroidTools {

    fun tools(engine: () -> IdeServices?): List<AgentTool> = listOf(
        object : AgentTool {
            override val spec = ToolSpec(
                name = "android_project_facts",
                description = "Report the open Android project's facts: each module's type, namespace and " +
                    "applicationId, compileSdk/minSdk/targetSdk, build features (Compose, viewBinding, KSP), build " +
                    "types and flavors, manifest permissions and components, and dependencies; plus the main " +
                    "libraries detected and the AGP/Kotlin/Compose versions. Use it instead of reading build files " +
                    "and the manifest by hand.",
                parameters = toolSchema { },
            )

            override fun summarize(args: ToolArgs) = "android project facts"

            override suspend fun execute(args: ToolArgs): ToolExecutionResult {
                val svc = engine() ?: return ToolExecutionResult.error("No project is open.")
                return ToolExecutionResult.ok(AndroidProjectFacts.full(svc))
            }
        },
        object : AgentTool {
            override val spec = ToolSpec(
                name = "validate_manifest",
                description = "Validate the Android module's AndroidManifest.xml and res/ files and report " +
                    "problems with file and line: a component with an <intent-filter> missing android:exported " +
                    "(required on targetSdk 31+), a provider without android:authorities, duplicate permissions or " +
                    "authorities, @type/name references that do not resolve, duplicate value resources for the same " +
                    "qualifier, malformed XML, and invalid resource file names. Run it after editing a manifest or " +
                    "a resource file.",
                parameters = toolSchema {
                    string("module", "Only validate this module (default: every Android module).", required = false)
                },
            )

            override fun summarize(args: ToolArgs) =
                "validate manifest" + (args.optString("module")?.takeIf { it.isNotBlank() }?.let { " of $it" } ?: "")

            override suspend fun execute(args: ToolArgs): ToolExecutionResult {
                val svc = engine() ?: return ToolExecutionResult.error("No project is open.")
                val all = AndroidProjectFacts.androidModules(svc)
                if (all.isEmpty()) {
                    return ToolExecutionResult.error("This project has no Android module to validate.")
                }
                val filter = args.optString("module")?.takeIf { it.isNotBlank() }
                val targets = if (filter == null) all else all.filter { it.name == filter }
                if (targets.isEmpty()) {
                    return ToolExecutionResult.error("No Android module \"$filter\". Android modules: ${all.joinToString { it.name }}.")
                }
                val unresolved = svc.dependencies.depsState.value.unresolved.isNotEmpty()
                var errors = 0
                var warnings = 0
                val report = StringBuilder()
                for (m in targets) {
                    val facet = m.facets.get(AndroidFacet.KEY)!!
                    val issues = ArrayList<AndroidValidator.Issue>()
                    val manifestPath = svc.manifestPath(m)
                    if (manifestPath == null || !Files.isRegularFile(manifestPath)) {
                        // A library module may legitimately ship no manifest; an app module cannot.
                        if (facet.isApplication) {
                            issues += AndroidValidator.Issue(
                                AndroidValidator.Issue.Severity.ERROR,
                                "${m.name}: AndroidManifest.xml not found at ${manifestPath ?: "(no manifest path)"}.",
                            )
                        }
                    } else {
                        val xml = runCatching { svc.readCurrentText(manifestPath) }.getOrNull()
                        if (xml == null) {
                            issues += AndroidValidator.Issue(AndroidValidator.Issue.Severity.ERROR, "${m.name}: could not read $manifestPath.")
                        } else {
                            issues += AndroidValidator.validateManifest(
                                xml = xml,
                                module = m.name,
                                namespace = facet.namespace.takeIf { it.isNotBlank() },
                                targetSdk = facet.targetSdk,
                                resources = resourcesFor(svc, m.name, unresolved),
                            )
                        }
                    }
                    val resDirs = runCatching { m.contentRootsFor(ContentRole.ANDROID_RES) }.getOrDefault(emptyList())
                    issues += AndroidValidator.validateResources(resDirs, m.name) { path ->
                        runCatching { svc.readCurrentText(path) }.getOrNull()
                    }
                    errors += issues.count { it.severity == AndroidValidator.Issue.Severity.ERROR }
                    warnings += issues.count { it.severity == AndroidValidator.Issue.Severity.WARNING }
                    report.append(m.name).append(" (").append(facet.namespace).append("):\n")
                    if (issues.isEmpty()) {
                        report.append("  No problems found.\n")
                    } else {
                        issues.forEach { report.append("  ").append(it.render()).append('\n') }
                    }
                }
                val header = if (errors == 0 && warnings == 0) {
                    "No problems found in ${targets.size} Android module(s)."
                } else {
                    "Found $errors error(s) and $warnings warning(s) in ${targets.size} Android module(s)."
                }
                val note = if (unresolved) "\nNote: some libraries are not resolved, so missing resource references are reported as warnings." else ""
                val text = "$header\n\n$report$note"
                return ToolExecutionResult(text.trimEnd(), isError = errors > 0)
            }
        },
    )

    /** The merged resource repository of [moduleName] as a reference checker, or null when it cannot be read. */
    private fun resourcesFor(svc: IdeServices, moduleName: String, unresolved: Boolean): AndroidValidator.Resources? {
        val module = svc.modules().firstOrNull { it.name == moduleName } ?: return null
        val repo = runCatching { svc.resourceRepo(module) }.getOrNull() ?: return null
        return AndroidValidator.Resources(
            exists = { type, name ->
                val rt = ResourceType.byRClass(type)
                // The repository keys names by their R field (`Theme.App` is `Theme_App`), as aapt2 does.
                if (rt == null) true else repo.has(rt, name.replace('.', '_').replace('-', '_'))
            },
            complete = !unresolved,
        )
    }
}
