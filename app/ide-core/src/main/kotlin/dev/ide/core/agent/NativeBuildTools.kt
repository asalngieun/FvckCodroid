package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import dev.ide.core.backend.GitHubAccess
import dev.ide.vcs.VcsException
import dev.ide.vcs.impl.GitHubArtifact
import dev.ide.vcs.impl.GitHubClient
import dev.ide.vcs.impl.GitHubRun
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Builds native libraries (`.so`) on GitHub Actions instead of on the device.
 *
 * The phone is a fine compiler for a small C/C++ file; it is a poor one for a library with a build system and
 * dependencies: the build takes minutes to tens of minutes and competes for the same battery and memory as
 * the editor. This tool asks a private builder repository in the signed-in GitHub account (created on first
 * use, holding one workflow file) to cross-compile on a runner with the NDK pre-installed, and fetches the
 * resulting `.so` files back into the project's `src/main/jniLibs/<abi>/`.
 *
 * Two modes:
 * - `thirdParty`: a repository and an exact commit on GitHub are cloned on the runner and built.
 * - `project`: the project's own native folder (`src/main/cpp`, or `app/src/main/cpp`, or `jni`) is copied to a
 *   temporary branch of the builder repository and built there. Only that folder travels, not the project.
 *
 * A build is keyed by (source, ABI, recipe) in the same expression the workflow uses for its concurrency group
 * and its cache key, so repeated requests for the same library stay cheap:
 * - A run that is still queued or running for the same group is adopted rather than dispatched again.
 * - The workflow saves its `out/` directory as an Actions cache under `native-<source>-<abi>-<recipe>`.
 *   `start` looks that cache up first and installs from it without dispatching anything, so a library for the
 *   same commit is compiled once per account, not once per request. `cache` drops an entry.
 *
 * Actions: `start`, `status`, `fetch`, `commits`, `cache`.
 */
internal class NativeBuildTools(
    private val gitHub: () -> GitHubAccess?,
    private val projectRoot: () -> Path?,
) {
    private val json = Json { ignoreUnknownKeys = true }

    val tools: List<AgentTool> = listOf(nativeBuild())

    private fun nativeBuild() = object : AgentTool {
        override val spec = ToolSpec(
            name = "native_build",
            description = "Build native Android libraries (.so) on a GitHub Actions runner instead of the device. " +
                "Use it when a native build (CMake, ndk-build, autotools) is heavy for the phone: many sources, " +
                "dependencies, or long compile times. start needs mode (thirdParty: url + exact commit sha; " +
                "project: the open project's native folder), abi (arm64-v8a default), recipe (auto, cmake, " +
                "ndk-build, autotools). start is idempotent: a build still running for the same inputs is adopted, " +
                "and a build saved by an earlier run is installed without compiling. commits lists a repository's " +
                "recent commits to choose sha from. status takes job_id (the run id from start) and shows a " +
                "failed job's log tail. fetch downloads the artifact, verifies each ELF for its ABI, installs " +
                "into src/main/jniLibs/<abi>/ and writes .codeassist/native-provenance.json. cache (key) drops " +
                "a saved build. It uses the GitHub sign-in from the Git screen; never ask the user for a token.",
            parameters = toolSchema {
                string("action", "What to do.", enum = listOf("start", "status", "fetch", "commits", "cache"))
                string("mode", "For start: thirdParty or project.", required = false, enum = listOf("thirdParty", "project"))
                string("url", "For start, thirdParty (and commits): repository URL or owner/name.", required = false)
                string("repo", "For commits: owner/name of the repository to list.", required = false)
                string("sha", "For start, thirdParty: the exact commit to build (required; not a branch).", required = false)
                string("branch", "For commits: the branch to list (blank = default branch).", required = false)
                string("path", "For commits: limit to commits touching this path.", required = false)
                string("recipe", "For start: auto, cmake, ndk-build or autotools. Default auto.", required = false, enum = listOf("auto", "cmake", "ndk-build", "autotools"))
                string("abi", "The Android ABI: arm64-v8a, armeabi-v7a, x86_64, x86, or all. Default arm64-v8a.", required = false)
                string("targets", "For start: comma-separated CMake targets (blank = default).", required = false)
                string("source_dir", "For start: subdirectory of the repository with the build files (blank = root).", required = false)
                string("job_id", "For status and fetch: the run id returned by start.", required = false)
                string("key", "For cache (clean up): the saved build key to drop.", required = false)
            },
        )

        override val mutating: Boolean = true
        override val requiresApproval: Boolean = true

        override fun summarize(args: ToolArgs): String =
            "native build ${args.optString("action").orEmpty()} ${args.optString("mode")?.orEmpty().orEmpty()} ${args.optString("abi")?.orEmpty().orEmpty()}".trim()

        override suspend fun execute(args: ToolArgs): ToolExecutionResult {
            val access = gitHub() ?: return ToolExecutionResult.error("GitHub is not available (no project is open, or the Git plugin is off).")
            return try {
                when (args.optString("action").orEmpty()) {
                    "start" -> start(access, args)
                    "status" -> status(access, args)
                    "fetch" -> fetch(access, args)
                    "commits" -> commits(access, args)
                    "cache" -> cache(access, args)
                    else -> ToolExecutionResult.error("Unknown action. Use start, status, fetch, commits or cache.")
                }
            } catch (e: VcsException) {
                ToolExecutionResult.error(e.message ?: "GitHub request failed.")
            } catch (e: Exception) {
                ToolExecutionResult.error("native_build failed: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    // ---- start -----------------------------------------------------------------------------

    private suspend fun start(access: GitHubAccess, args: ToolArgs): ToolExecutionResult {
        val mode = args.optString("mode")?.trim().orEmpty().ifBlank { "thirdParty" }
        if (mode !in MODES) return ToolExecutionResult.error("mode must be thirdParty or project.")
        val abi = args.optString("abi")?.trim().orEmpty().ifBlank { "arm64-v8a" }
        if (abi !in ABIS) return ToolExecutionResult.error("abi must be one of ${ABIS.joinToString(", ")}.")
        val recipe = args.optString("recipe")?.trim().orEmpty().ifBlank { "auto" }
        if (recipe !in RECIPES) return ToolExecutionResult.error("recipe must be one of ${RECIPES.joinToString(", ")}.")
        val targets = args.optString("targets")?.trim().orEmpty()
        val sourceDir = args.optString("source_dir")?.trim().orEmpty()
        val url = normalizeRepo(args.optString("url")?.trim().orEmpty())
        val sha = args.optString("sha")?.trim().orEmpty().lowercase()
        if (mode == "thirdParty") {
            if (url.isBlank()) return ToolExecutionResult.error("url is required for thirdParty (https://github.com/owner/name or owner/name).")
            if (sha.isBlank()) {
                return ToolExecutionResult.error(
                    "sha is required for thirdParty: pass the exact commit, not a branch. " +
                        "List recent commits with native_build action=commits repo=$url.",
                )
            }
            if (!SHA_PATTERN.matches(sha)) {
                return ToolExecutionResult.error("sha \"$sha\" is not a commit id (7 to 40 hex characters). List recent commits with native_build action=commits repo=$url.")
            }
        }

        val login = access.githubLogin() ?: return ToolExecutionResult.error("Sign in to GitHub first (Git screen).")
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val baseBranch = ensureBuilder(client, token, login)
        val root = if (mode == "project") projectRoot() ?: return ToolExecutionResult.error("No project is open.") else null
        val nativeDir = root?.let { findNativeFolder(it) }
        if (mode == "project") {
            val dir = nativeDir ?: return ToolExecutionResult.error(
                "No native folder found: expected src/main/cpp (or app/src/main/cpp, or jni) with CMakeLists.txt or Android.mk.",
            )
            val files = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            if (files.isEmpty()) return ToolExecutionResult.error("${dir.fileName} holds no files to build.")
        }

        // The workflow decides `auto` on the runner, so a pending run's group and cache key must be resolved here
        // the same way: from the build files the tool can see.
        val resolvedRecipe = if (recipe == "auto" && mode == "thirdParty") resolveRecipe(client, token, url, sha, sourceDir) ?: "auto" else recipe
        // A project build is staged on a fresh branch per start: its group is the branch, which is unique.
        // The branch name carries a hash of the native folder's contents, so an unchanged project maps to the
        // same cache key (and the same run group) on every start, and an edit maps to a new one.
        val fingerprint = if (mode == "project") {
            val dir = checkNotNull(nativeDir)
            val files = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            contentFingerprint(dir, files)
        } else ""
        val refBranch = if (mode == "project") "$NATIVE_BRANCH_PREFIX$fingerprint" else ""
        val sourceKey = if (mode == "thirdParty") sha else refBranch
        val group = groupFor(sourceKey, abi)
        val cacheKey = cacheKeyFor(sourceKey, abi, resolvedRecipe)

        // 1. A run already building these inputs is adopted rather than queued again. The builder workflow is
        // dispatched on the main branch for thirdParty builds and on the project branch for project builds.
        pendingRunFor(
            client, token, login,
            // The run list can be filtered by the branch the workflow was dispatched on; a run that never
            // reached the queue is simply not there.
            if (mode == "project") refBranch else baseBranch, group, sha,
        )?.let { run ->
            return ToolExecutionResult.ok(
                "A build for these inputs is already ${run.status}: run_id=${run.id}, ${run.webUrl}\n" +
                    "Waiting for it instead of dispatching another.\n" +
                    "Next: native_build action=status job_id=${run.id} until it completes, then native_build action=fetch job_id=${run.id}.",
            )
        }

        // 2. A build these inputs saved before is installed as-is, without a runner.
        cachedBinaries(client, token, login, cacheKey)?.let { binaries ->
            val result = installBinaries(root!!, binaries, abi, cacheKey, 0L, if (mode == "thirdParty") url else "", if (mode == "project") refBranch else "", sha, "cache")
            if (result != null) return result
        }

        // 3. Prepare the inputs. A project build stages its native folder on a temporary branch first.
        var cleanupBranch: String? = null
        if (mode == "project") {
            val dir = checkNotNull(nativeDir)
            val files = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            val baseHead = client.branchHead(token, login, BUILDER_REPO, baseBranch)
                ?: return ToolExecutionResult.error(NO_BRANCH)
            cleanupBranch = refBranch
            // A branch left behind by an earlier run of the same fingerprint is reused, not an error.
            if (client.branchHead(token, login, BUILDER_REPO, refBranch) == null) {
                if (!client.createBranch(token, login, BUILDER_REPO, refBranch, baseHead)) {
                    return ToolExecutionResult.error("Could not create the build branch $refBranch in $login/$BUILDER_REPO.")
                }
            }
            for (file in files) {
                val rel = dir.relativize(file).toString().replace('\\', '/')
                val path = NATIVE_SRC_PREFIX + rel
                val content = Base64.getEncoder().encodeToString(Files.readAllBytes(file))
                client.putFile(token, login, BUILDER_REPO, path, refBranch, "Native files to build", content, null)
            }
        }

        val inputs = linkedMapOf(
            "mode" to mode,
            "url" to if (mode == "thirdParty") url else "",
            "sha" to if (mode == "thirdParty") sha else "",
            "recipe" to recipe,
            "abi" to abi,
            "targets" to targets,
            "source_dir" to sourceDir,
            "ref" to if (mode == "project") refBranch else baseBranch,
        )
        try {
            client.dispatchWorkflow(token, login, BUILDER_REPO, WORKFLOW, if (mode == "project") refBranch else baseBranch, inputs)
        } catch (e: Exception) {
            // A branch created for a dispatch that never happened would otherwise linger on the builder.
            cleanupBranch?.let { runCatching { client.deleteBranch(token, login, BUILDER_REPO, it) } }
            throw e
        }

        val run = waitForRun(client, token, login, if (mode == "project") refBranch else baseBranch, group)
        val runId = run?.id ?: 0L
        val text = buildString {
            append("Dispatched native build: ")
            append(if (mode == "thirdParty") "thirdParty $url @ ${sha.take(10)}" else "project $refBranch")
            append(" ($abi, recipe $recipe).\n")
            if (run != null) {
                append("run_id=${run.id}, status=${run.status}${if (run.conclusion.isNotBlank()) " (${run.conclusion})" else ""}, ${run.webUrl}\n")
            } else {
                append("The run is queued and not listed yet. Call status with job_id=0 in a moment.\n")
            }
            append("Next: native_build action=status job_id=$runId until the run completes, then native_build action=fetch job_id=$runId.")
            if (mode == "project") append("\nThe builder branch $refBranch holds only this project's native files; it is kept for reuse and deleted after fetch.")
        }
        return ToolExecutionResult.ok(text)
    }

    /**
     * The build system a thirdParty build will use, read from the repository's root listing: enough to compute
     * the cache key and group before dispatching. Null when the listing fails (the dispatch then reports it).
     */
    private fun resolveRecipe(client: GitHubClient, token: String, url: String, sha: String, sourceDir: String): String? {
        val owner = url.substringBefore('/')
        val name = url.substringAfter('/')
        if (owner.isBlank() || name.isBlank()) return null
        val base = if (sourceDir.isBlank()) "" else sourceDir.trim('/') + "/"
        fun exists(path: String): Boolean = runCatching { client.fileSha(token, owner, name, base + path, sha) != null }.getOrElse { false }
        return when {
            exists("Android.mk") || exists("jni/Android.mk") -> "ndk-build"
            exists("CMakeLists.txt") -> "cmake"
            exists("configure") || exists("configure.ac") -> "autotools"
            else -> null
        }
    }

    /**
     * The builder repository in the signed-in account, created on first use. The workflow file is written
     * through the contents API when it is missing or differs from the one this app carries, so a changed
     * workflow (or a new cache key formula) reaches the runner before the next dispatch. Returns the branch
     * the workflow lives on.
     */
    private fun ensureBuilder(client: GitHubClient, token: String, login: String): String {
        val repo = runCatching { client.repository(token, login, BUILDER_REPO) }.getOrNull()
            ?: client.createRepository(
                token, BUILDER_REPO,
                "Native library builder for CodeAssist. Created by the IDE agent; holds only the build workflow.",
                private = true,
            )
        val branch = repo.defaultBranch.ifBlank { "main" }
        if (client.branchHead(token, login, BUILDER_REPO, branch) == null) throw VcsException(NO_BRANCH)
        val bytes = workflowBytes()
        val remoteSha = client.fileSha(token, login, BUILDER_REPO, WORKFLOW_PATH, branch)
        val current = remoteSha == blobSha(bytes)
        if (!current) {
            // A matching workflow costs one contents lookup and no commit; the blob sha is git's own id of the
            // file bytes, which is what the contents API reports as the file's sha.
            client.putFile(
                token, login, BUILDER_REPO, WORKFLOW_PATH, branch,
                if (remoteSha == null) "Add native build workflow" else "Sync native build workflow",
                Base64.getEncoder().encodeToString(bytes), remoteSha,
            )
        }
        return branch
    }

    /** Git's blob object id: sha1 of "blob <length>\u0000" plus the content. */
    private fun blobSha(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${bytes.size}\u0000".toByteArray())
        digest.update(bytes)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }


    private fun workflowBytes(): ByteArray =
        NativeBuildTools::class.java.getResourceAsStream("/agent-skills/native-build/native.yml")?.use { it.readBytes() }
            ?: throw IllegalStateException("The native build workflow resource is missing from the app package.")

    /**
     * A run of the builder workflow that is still queued or running for [group]. A run's display title is its
     * concurrency group (`<workflow>-<sha or ref>-<abi>`), so the same commit and ABI has exactly one pending run.
     */
    private fun pendingRunFor(client: GitHubClient, token: String, login: String, branch: String, group: String, sha: String): GitHubRun? {
        val runs = runCatching { client.workflowRuns(token, login, BUILDER_REPO, WORKFLOW, "", 30) }.getOrElse { emptyList() }
        return runs.firstOrNull {
            // The display title is the concurrency group; a run without one is matched by its commit instead.
            it.status in PENDING && (it.group() == group || (it.title.isBlank() && sha.isNotBlank() && it.sha == sha)) &&
                (branch.isBlank() || it.branch == branch)
        }
    }

    /** The run's display title is the concurrency group the workflow was dispatched with. */
    private fun GitHubRun.group(): String = title

    private fun waitForRun(client: GitHubClient, token: String, login: String, branch: String, group: String): GitHubRun? {
        repeat(10) {
            val runs = runCatching { client.workflowRuns(token, login, BUILDER_REPO, WORKFLOW, "", 20) }.getOrElse { emptyList() }
            // The display title is the concurrency group, but an older server or a list response without it leaves
            // the title blank, so a run without a title is matched by its commit instead.
            val match = runs.firstOrNull { it.group() == group && it.event == "workflow_dispatch" } ?: runs.firstOrNull {
                it.title.isBlank() && it.event == "workflow_dispatch" && it.sha.isNotBlank() &&
                    group.endsWith("-${it.sha.take(12)}") && (branch.isBlank() || it.branch == branch)
            }
            match?.let { return it }
            Thread.sleep(1_000)
        }
        return null
    }

    // ---- status ----------------------------------------------------------------------------

    private suspend fun status(access: GitHubAccess, args: ToolArgs): ToolExecutionResult {
        val login = access.githubLogin() ?: return ToolExecutionResult.error("Sign in to GitHub first (Git screen).")
        val runId = runIdOf(args) ?: return ToolExecutionResult.error("job_id (the run id from start) is required.")
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val run = client.run(token, login, BUILDER_REPO, runId)
        val jobs = client.jobs(token, login, BUILDER_REPO, runId)
        val sb = StringBuilder()
        sb.append("Run ${run.id}: ${run.status}${if (run.conclusion.isNotBlank()) " (${run.conclusion})" else ""} on ${run.branch} ${run.webUrl}\n")
        for (job in jobs) {
            sb.append("- ${job.name}: ${job.status}${if (job.conclusion.isNotBlank()) " / ${job.conclusion}" else ""}")
            if (job.failedSteps.isNotEmpty()) sb.append(", failed at: ${job.failedSteps.joinToString(", ")}")
            sb.append('\n')
        }
        val failed = jobs.firstOrNull { it.conclusion in FAILED }
        if (failed != null) {
            val log = runCatching { client.jobLogTail(token, login, BUILDER_REPO, failed.id, 32 * 1024) }
                .getOrElse { "(log not available: ${it.message})" }
            sb.append("\n--- end of the log of ${failed.name} ---\n").append(log.takeLast(6_000))
        }
        return ToolExecutionResult.ok(sb.toString())
    }

    // ---- fetch -----------------------------------------------------------------------------

    private suspend fun fetch(access: GitHubAccess, args: ToolArgs): ToolExecutionResult {
        val login = access.githubLogin() ?: return ToolExecutionResult.error("Sign in to GitHub first (Git screen).")
        val runId = runIdOf(args) ?: return ToolExecutionResult.error("job_id (the run id from start) is required.")
        val root = projectRoot() ?: return ToolExecutionResult.error("No project is open.")
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val run = client.run(token, login, BUILDER_REPO, runId)
        val state = run.conclusion.ifBlank { run.status }
        if (state != "success") return ToolExecutionResult.error("Run $runId is not successful: $state. Use action=status to see why.")
        val artifacts = client.runArtifacts(token, login, BUILDER_REPO, runId).filter { !it.expired && it.name.startsWith("native-") }
        if (artifacts.isEmpty()) return ToolExecutionResult.error("Run $runId has no native artifact (or it expired).")
        val tmp = Files.createTempDirectory("native-artifact")
        return try {
            val installedFiles = ArrayList<Path>()
            val report = StringBuilder()
            for (artifact in artifacts) {
                val zip = tmp.resolve("${artifact.id}.zip")
                client.downloadArtifact(token, login, BUILDER_REPO, artifact.id, zip)
                val abi = artifact.name.removePrefix("native-")
                val outDir = tmp.resolve(artifact.id.toString())
                val files = unzip(zip, outDir).filter { it.fileName.toString().endsWith(".so") }
                installSoFiles(files, abi, root, report, installedFiles)
            }
            if (installedFiles.isEmpty()) return ToolExecutionResult.error("The artifact held no usable .so.\n$report")
            recordProvenance(root, run.id, run.webUrl, run.branch, run.sha, "artifact", installedFiles)
            if (run.branch.startsWith(NATIVE_BRANCH_PREFIX)) runCatching { client.deleteBranch(token, login, BUILDER_REPO, run.branch) }
            ToolExecutionResult.ok(
                "Installed ${installedFiles.size} native libraries into src/main/jniLibs:\n$report\n" +
                    "Provenance: .codeassist/native-provenance.json. Rebuild the project to package them.",
            )
        } finally {
            runCatching { deleteTree(tmp) }
        }
    }

    /** Reports the installed files and writes provenance, or returns null when nothing usable was installed. */
    private fun installBinaries(
        root: Path,
        files: List<Path>,
        abi: String,
        kind: String,
        runId: Long,
        runUrl: String,
        branch: String,
        commit: String,
        label: String,
    ): ToolExecutionResult? {
        val report = StringBuilder()
        val installedFiles = ArrayList<Path>()
        installSoFiles(files, abi, root, report, installedFiles)
        if (installedFiles.isEmpty()) return null
        recordProvenance(root, runId, runUrl, branch, commit, kind, installedFiles)
        val lead = if (kind == "cache") {
            "These inputs were built before: installed ${installedFiles.size} native libraries from the saved build ($label), no new run:\n$report"
        } else {
            "Installed ${installedFiles.size} native libraries into src/main/jniLibs:\n$report"
        }
        return ToolExecutionResult.ok(
            "$lead\nProvenance: .codeassist/native-provenance.json. Rebuild the project to package them.",
        )
    }

    /** Verifies each `.so` for [abi] and copies it into `src/main/jniLibs/<abi>/`; appends what happened to [report]. */
    private fun installSoFiles(files: List<Path>, abi: String, root: Path, report: StringBuilder, installedFiles: MutableList<Path>) {
        for (file in files) {
            val elf = ElfChecker.inspect(file)
            if (elf.abi == null) {
                report.append("- ${file.fileName}: not an ELF or not an Android machine; skipped\n")
                continue
            }
            if (abi !in ABIS || abi == "all") {
                report.append("- ${file.fileName}: artifact name did not carry one ABI; skipped\n")
                continue
            }
            if (elf.abi != abi) {
                report.append("- ${file.fileName}: built for ${elf.abi}, not $abi; skipped\n")
                continue
            }
            val destDir = root.resolve("src/main/jniLibs").resolve(abi).also { Files.createDirectories(it) }
            val dest = destDir.resolve(file.fileName.toString())
            Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
            installedFiles.add(dest)
            report.append(
                "- $abi/${file.fileName} (${Files.size(dest)} bytes, ${if (elf.is16KbAligned) "16 KB aligned" else "4 KB page only"}, ${elf.abi})${
                    if (elf.needed.isNotEmpty()) ", needs ${elf.needed.joinToString(", ")}" else ""
                }\n",
            )
        }
    }

    // ---- cache -----------------------------------------------------------------------------

    /**
     * Looks up the saved build for [cacheKey] in the builder repository's Actions caches, downloads its archive
     * (the tar.gz the runner saved) and returns the `.so` files it holds. Null when there is no cache, the
     * service refuses it, or the archive is unreadable: the caller then dispatches a build as usual.
     */
    private fun cachedBinaries(client: GitHubClient, token: String, login: String, cacheKey: String): List<Path>? {
        val url = runCatching { client.cacheDownloadUrl(token, login, BUILDER_REPO, cacheKey) }.getOrNull() ?: return null
        val tmp = Files.createTempDirectory("native-cache")
        return try {
            val archive = tmp.resolve("cache.tgz")
            client.downloadCacheArchive(url, archive)
            val files = untarGz(archive, tmp.resolve("out")).filter { it.fileName.toString().endsWith(".so") && Files.isRegularFile(it) }
            files.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            runCatching { deleteTree(tmp) }
            null
        }
    }

    /** Drops the saved build(s) matching [key] so the next `start` compiles again. */
    private suspend fun cache(access: GitHubAccess, args: ToolArgs): ToolExecutionResult {
        val login = access.githubLogin() ?: return ToolExecutionResult.error("Sign in to GitHub first (Git screen).")
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val key = args.optString("key")?.trim().orEmpty()
        val entries = client.actionsCaches(token, login, BUILDER_REPO, key)
        if (entries.isEmpty()) return ToolExecutionResult.ok("No saved build matches.")
        for (entry in entries) runCatching { client.deleteCache(token, login, BUILDER_REPO, entry.id) }
        return ToolExecutionResult.ok("Dropped ${entries.size} saved build(s): ${entries.joinToString(", ") { it.key }}.")
    }

    // ---- commits ---------------------------------------------------------------------------

    private suspend fun commits(access: GitHubAccess, args: ToolArgs): ToolExecutionResult {
        val repo = normalizeRepo((args.optString("repo")?.takeIf { it.isNotBlank() } ?: args.optString("url").orEmpty()).trim())
        if (repo.isBlank() || '/' !in repo) return ToolExecutionResult.error("commits needs repo as owner/name (or the repository URL).")
        val owner = repo.substringBefore('/')
        val name = repo.substringAfter('/')
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val branch = args.optString("branch")?.trim().orEmpty()
        val path = args.optString("path")?.trim().orEmpty()
        val list = client.repositoryCommits(token, owner, name, branch, path, 20)
        if (list.isEmpty()) return ToolExecutionResult.ok("No commits found for $repo${if (branch.isNotBlank()) " on $branch" else ""}.")
        return ToolExecutionResult.ok(
            list.joinToString("\n") { "${it.sha.take(12)} ${it.date.take(10)} ${it.author}: ${it.message.take(70)}" } +
                "\n\nPass one of these as sha to native_build start (mode=thirdParty, url=$repo).",
        )
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun runIdOf(args: ToolArgs): Long? =
        args.optString("job_id")?.trim()?.toLongOrNull() ?: args.optString("run_id")?.trim()?.toLongOrNull()

    private fun findNativeFolder(root: Path): Path? {
        val candidates = listOf(
            root.resolve("src/main/cpp"),
            root.resolve("app/src/main/cpp"),
            root.resolve("jni"),
            root.resolve("app/src/main/jni"),
        )
        return candidates.firstOrNull {
            Files.isDirectory(it) && (Files.isRegularFile(it.resolve("CMakeLists.txt")) || Files.isRegularFile(it.resolve("Android.mk")))
        }
    }

    /** A content hash of the native folder (relative paths and bytes), so editing a source file misses the cache. */
    private fun contentFingerprint(dir: Path, files: List<Path>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (file in files.sortedBy { dir.relativize(it).toString() }) {
            digest.update(dir.relativize(file).toString().replace('\\', '/').toByteArray())
            digest.update(0)
            Files.newInputStream(file).use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * The workflow's concurrency group / run title for these inputs: `<workflow name>-<sha or ref>-<abi>`, using
     * the commit, or the temporary branch for a project build.
     */
    internal fun groupFor(source: String, abi: String): String = "$WORKFLOW_NAME-$source-$abi"

    /**
     * The Actions cache key the workflow computes for these inputs: `native-<sha or ref>-<abi>-<recipe>`, with
     * `auto` resolved to the detected recipe. Keep in step with the "Cache key" step of `native.yml`.
     */
    internal fun cacheKeyFor(source: String, abi: String, recipe: String): String = "native-$source-$abi-$recipe"

    private fun unzip(zip: Path, out: Path): List<Path> {
        val result = ArrayList<Path>()
        ZipInputStream(Files.newInputStream(zip)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.isDirectory) continue
                val clean = entry.name.replace('\\', '/').removePrefix("/")
                if (".." in clean.split('/')) continue
                val target = out.resolve(clean).normalize()
                if (!target.startsWith(out)) continue
                Files.createDirectories(target.parent)
                Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
                result.add(target)
            }
        }
        return result
    }

    /**
     * Extracts a gzipped tar (the archive `actions/cache` saves) into [out]. Handles regular files and
     * directories, including the GNU long-name and PAX path records, and skips links and anything that would
     * escape [out].
     */
    private fun untarGz(archive: Path, out: Path): List<Path> {
        val result = ArrayList<Path>()
        Files.createDirectories(out)
        GZIPInputStream(Files.newInputStream(archive)).use { input ->
            val header = ByteArray(512)
            var longName: String? = null
            while (true) {
                var read = 0
                while (read < 512) {
                    val n = input.read(header, read, 512 - read)
                    if (n < 0) break
                    read += n
                }
                if (read < 512 || header.all { it == 0.toByte() }) break
                val name = String(header, 0, 100).substringBefore('\u0000')
                val sizeField = String(header, 124, 12).trim { it <= ' ' || it == '\u0000' }
                val size = sizeField.toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val data = if (size > 0) input.readNBytes(size.toInt()) else ByteArray(0)
                val rest = (size + 511) / 512 * 512 - size
                if (rest > 0) input.skip(rest)
                if (type == 'L') {
                    longName = String(data).trimEnd('\u0000')
                    continue
                }
                if (type == 'x' || type == 'g') {
                    val pathLine = String(data).lineSequence().firstOrNull { it.startsWith("path=") }
                    if (pathLine != null) longName = pathLine.removePrefix("path=")
                    continue
                }
                val entryName = (longName ?: name).removePrefix("./")
                longName = null
                if (type != '0' && type != '\u0000' && type != '5') continue
                if (entryName.isBlank()) continue
                val clean = entryName.replace('\\', '/').removePrefix("/")
                if (".." in clean.split('/')) continue
                val target = out.resolve(clean).normalize()
                if (!target.startsWith(out)) continue
                if (type == '5') {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.write(target, data)
                    result.add(target)
                }
            }
        }
        return result
    }

    /**
     * Appends this build's record, keyed by run (or by cache key for a cache install, [runId] 0), to
     * `native-provenance.json` so a rebuild is reproducible.
     */
    private fun recordProvenance(root: Path, runId: Long, runUrl: String, branch: String, commit: String, kind: String, installedFiles: List<Path>) {
        val file = root.resolve(".codeassist").resolve("native-provenance.json")
        Files.createDirectories(file.parent)
        val previous = if (Files.isRegularFile(file)) {
            runCatching { json.parseToJsonElement(Files.readString(file)) as? JsonObject }.getOrNull()
        } else null
        val builds = previous?.get("builds") as? JsonArray
        val files = installedFiles.joinToString(",\n") { path ->
            val rel = root.relativize(path).toString().replace('\\', '/')
            "    {\"path\":\"$rel\",\"size\":${Files.size(path)},\"sha256\":\"${sha256(path)}\"}"
        }
        val identity = if (kind == "cache") "cache:$commit" else runId.toString()
        fun entryIdentity(o: JsonObject): String =
            if ((o["kind"]?.toString() ?: "").contains("cache")) "cache:${o["commit"]?.toString()?.trim('"')}" else (o["run_id"]?.toString() ?: "")
        val entry = buildString {
            append("    {\n")
            append("      \"run_id\": $runId,\n")
            append("      \"kind\": \"$kind\",\n")
            append("      \"run_url\": \"${esc(runUrl)}\",\n")
            append("      \"branch\": \"${esc(branch)}\",\n")
            append("      \"commit\": \"${esc(commit)}\",\n")
            append("      \"built_at_ms\": ${System.currentTimeMillis()},\n")
            append("      \"files\": [\n$files\n      ]\n")
            append("    }")
        }
        val kept = builds?.filter { (it as? JsonObject)?.let { o -> entryIdentity(o) } != identity }?.takeLast(19)
        val all = ((kept ?: emptyList()) + entry).joinToString(",\n")
        Files.writeString(file, "{\n  \"builds\": [\n$all\n  ]\n}\n")
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private fun normalizeRepo(url: String): String =
        url.removePrefix("https://github.com/").removePrefix("http://github.com/").removePrefix("github.com/")
            .removeSuffix(".git").trim('/')

    companion object {
        const val BUILDER_REPO = "codeassist-native-builder"
        const val WORKFLOW = "native.yml"
        const val WORKFLOW_NAME = "Native build"
        const val WORKFLOW_PATH = ".github/workflows/native.yml"
        const val NATIVE_SRC_PREFIX = "src/main/cpp/"
        const val NATIVE_BRANCH_PREFIX = "native-build/"
        private const val NO_BRANCH =
            "The builder repository exists but has no branch yet. Open it on GitHub, add a README to create the first commit, then run native_build start again."
        private val SHA_PATTERN = Regex("^[0-9a-f]{7,40}$")
        private val MODES = setOf("thirdParty", "project")
        private val ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "all")
        private val RECIPES = listOf("auto", "cmake", "ndk-build", "autotools")
        private val FAILED = setOf("failure", "timed_out", "cancelled", "startup_failure")
        private val PENDING = setOf("queued", "in_progress", "waiting", "requested", "pending")
    }
}

/** Reads just enough of an ELF file to check its machine and page alignment. */
internal object ElfChecker {
    data class Info(val abi: String?, val is16KbAligned: Boolean, val needed: List<String>, val summary: String)

    fun inspect(file: Path): Info {
        val bytes = Files.readAllBytes(file)
        if (bytes.size < 52 || bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return Info(null, false, emptyList(), "not ELF")
        val little = bytes[5].toInt() == 1
        fun u16(off: Int): Int = if (little) (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
        else ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
        fun u32(off: Int): Long = if (little) (0 until 4).fold(0L) { acc, i -> acc or ((bytes[off + i].toLong() and 0xFF) shl (8 * i)) }
        else (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (bytes[off + i].toLong() and 0xFF) }
        fun u64(off: Int): Long = if (little) (0 until 8).fold(0L) { acc, i -> acc or ((bytes[off + i].toLong() and 0xFF) shl (8 * i)) }
        else (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (bytes[off + i].toLong() and 0xFF) }
        val is64 = bytes[4].toInt() == 2
        val abi = when (u16(18)) {
            183 -> "arm64-v8a"
            40 -> "armeabi-v7a"
            62 -> "x86_64"
            3 -> "x86"
            else -> null
        }
        val phOff = if (is64) u64(32).toInt() else u32(28).toInt()
        val phEntSize = if (is64) u16(54) else u16(42)
        val phNum = if (is64) u16(56) else u16(44)
        var aligned = false
        var needed = emptyList<String>()
        if (phOff > 0 && phEntSize > 0 && phNum in 1..64) {
            for (i in 0 until phNum) {
                val off = phOff + i * phEntSize
                if (off + phEntSize > bytes.size) break
                if (u32(off).toInt() == 1) { // PT_LOAD
                    val align = if (is64) u64(off + 48) else u32(off + 28)
                    if (align >= 16384L) aligned = true
                }
            }
        }
        return Info(abi, aligned, needed, "ELF${if (is64) 64 else 32} machine=${u16(18)}")
    }
}
