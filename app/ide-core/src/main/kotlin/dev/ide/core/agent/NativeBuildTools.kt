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
 * Actions: `start` (ensure builder, prepare inputs, dispatch, wait for the run id), `status` (run state and
 * the tail of a failed job's log), `fetch` (download the artifact, verify each ELF, install into
 * `src/main/jniLibs/<abi>/`, write provenance, delete the temporary branch).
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
                "ndk-build, autotools). status takes job_id (the run id from start) and shows a failed job's " +
                "log tail. fetch downloads the artifact, verifies each ELF for its ABI, installs into " +
                "src/main/jniLibs/<abi>/ and writes .codeassist/native-provenance.json. It uses the GitHub " +
                "sign-in from the Git screen; never ask the user for a token.",
            parameters = toolSchema {
                string("action", "What to do.", enum = listOf("start", "status", "fetch"))
                string("mode", "For start: thirdParty or project.", required = false, enum = listOf("thirdParty", "project"))
                string("url", "For start, thirdParty: repository URL (https://github.com/owner/name or owner/name).", required = false)
                string("sha", "For start, thirdParty: the exact commit to build (required; not a branch).", required = false)
                string("recipe", "For start: auto, cmake, ndk-build or autotools. Default auto.", required = false, enum = listOf("auto", "cmake", "ndk-build", "autotools"))
                string("abi", "The Android ABI: arm64-v8a, armeabi-v7a, x86_64, x86, or all. Default arm64-v8a.", required = false)
                string("targets", "For start: comma-separated CMake targets (blank = default).", required = false)
                string("source_dir", "For start: subdirectory of the repository with the build files (blank = root).", required = false)
                string("job_id", "For status and fetch: the run id returned by start.", required = false)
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
                    else -> ToolExecutionResult.error("Unknown action. Use start, status or fetch.")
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
        val sha = args.optString("sha")?.trim().orEmpty()
        if (mode == "thirdParty") {
            if (url.isBlank()) return ToolExecutionResult.error("url is required for thirdParty (https://github.com/owner/name or owner/name).")
            if (sha.isBlank()) return ToolExecutionResult.error("sha is required for thirdParty: pass the exact commit, not a branch.")
        }

        val login = access.githubLogin() ?: return ToolExecutionResult.error("Sign in to GitHub first (Git screen).")
        var refBranch = ""
        var cleanupBranch: String? = null
        val (client, token) = access.gitHubAccount { c, t -> c to t }
        val baseBranch = ensureBuilder(client, token, login)

        if (mode == "project") {
            val root = projectRoot() ?: return ToolExecutionResult.error("No project is open.")
            val nativeDir = findNativeFolder(root) ?: return ToolExecutionResult.error(
                "No native folder found: expected src/main/cpp (or app/src/main/cpp, or jni) with CMakeLists.txt or Android.mk.",
            )
            val files = Files.walk(nativeDir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            if (files.isEmpty()) return ToolExecutionResult.error("${nativeDir.fileName} holds no files to build.")
            val baseHead = client.branchHead(token, login, BUILDER_REPO, baseBranch)
                ?: return ToolExecutionResult.error(NO_BRANCH)
            refBranch = "native-build/${System.currentTimeMillis()}"
            cleanupBranch = refBranch
            if (!client.createBranch(token, login, BUILDER_REPO, refBranch, baseHead)) {
                return ToolExecutionResult.error("Could not create the build branch $refBranch in $login/$BUILDER_REPO.")
            }
            for (file in files) {
                val rel = nativeDir.relativize(file).toString().replace('\\', '/')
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

        val run = waitForRun(client, token, login, baseBranch, sha)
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
            if (mode == "project") append("\nThe builder branch $refBranch is temporary and is deleted after fetch.")
        }
        return ToolExecutionResult.ok(text)
    }

    /**
     * The builder repository in the signed-in account, created on first use. The workflow file is written
     * through the contents API, creating the file when missing. Returns the branch it was written to.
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
        val sha = client.fileSha(token, login, BUILDER_REPO, WORKFLOW_PATH, branch)
        val content = Base64.getEncoder().encodeToString(workflowBytes())
        // The contents API requires the old blob sha to replace a file; a fresh repository has none.
        client.putFile(
            token, login, BUILDER_REPO, WORKFLOW_PATH, branch,
            if (sha == null) "Add native build workflow" else "Sync native build workflow",
            content, sha,
        )
        return branch
    }

    private fun workflowBytes(): ByteArray =
        NativeBuildTools::class.java.getResourceAsStream("/agent-skills/native-build/native.yml")?.use { it.readBytes() }
            ?: throw IllegalStateException("The native build workflow resource is missing from the app package.")

    private fun waitForRun(client: GitHubClient, token: String, login: String, branch: String, sha: String): GitHubRun? {
        repeat(10) {
            val runs = runCatching { client.workflowRuns(token, login, BUILDER_REPO, WORKFLOW, branch, 5) }.getOrElse { emptyList() }
            val match = if (sha.isNotBlank()) runs.firstOrNull { it.sha.startsWith(sha.take(7)) } else null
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
            val installed = ArrayList<Path>()
            val report = StringBuilder()
            for (artifact in artifacts) {
                val zip = tmp.resolve("${artifact.id}.zip")
                client.downloadArtifact(token, login, BUILDER_REPO, artifact.id, zip)
                val abi = artifact.name.removePrefix("native-")
                val outDir = tmp.resolve(artifact.id.toString())
                for (file in unzip(zip, outDir).filter { it.fileName.toString().endsWith(".so") }) {
                    val elf = ElfChecker.inspect(file)
                    if (elf.abi == null) {
                        report.append("- ${file.fileName}: not an ELF or not an Android machine; skipped\n")
                        continue
                    }
                    if (abi !in ABIS || abi == "all") {
                        report.append("- ${file.fileName}: artifact name did not carry one ABI; skipped\n")
                        continue
                    }
                    val destDir = root.resolve("src/main/jniLibs").resolve(abi).also { Files.createDirectories(it) }
                    val dest = destDir.resolve(file.fileName.toString())
                    Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
                    installed.add(dest)
                    report.append(
                        "- $abi/${file.fileName} (${Files.size(dest)} bytes, ${if (elf.is16KbAligned) "16 KB aligned" else "4 KB page only"}, ${elf.abi})${
                            if (elf.needed.isNotEmpty()) ", needs ${elf.needed.joinToString(", ")}" else ""
                        }\n",
                    )
                }
            }
            if (installed.isEmpty()) return ToolExecutionResult.error("The artifact held no usable .so.\n$report")
            recordProvenance(root, run, installed)
            if (run.branch.startsWith(NATIVE_BRANCH_PREFIX)) runCatching { client.deleteBranch(token, login, BUILDER_REPO, run.branch) }
            ToolExecutionResult.ok(
                "Installed ${installed.size} native libraries into src/main/jniLibs:\n$report\n" +
                    "Provenance: .codeassist/native-provenance.json. Rebuild the project to package them.",
            )
        } finally {
            runCatching { deleteTree(tmp) }
        }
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

    /** Appends this build's record, keyed by run, to `native-provenance.json` so a rebuild is reproducible. */
    private fun recordProvenance(root: Path, run: GitHubRun, installed: List<Path>) {
        val file = root.resolve(".codeassist").resolve("native-provenance.json")
        Files.createDirectories(file.parent)
        val previous = if (Files.isRegularFile(file)) {
            runCatching { json.parseToJsonElement(Files.readString(file)) as? JsonObject }.getOrNull()
        } else null
        val builds = previous?.get("builds") as? JsonArray
        val files = installed.joinToString(",\n") { path ->
            val rel = root.relativize(path).toString().replace('\\', '/')
            "    {\"path\":\"$rel\",\"size\":${Files.size(path)},\"sha256\":\"${sha256(path)}\"}"
        }
        val entry = buildString {
            append("    {\n")
            append("      \"run_id\": ${run.id},\n")
            append("      \"run_url\": \"${esc(run.webUrl)}\",\n")
            append("      \"branch\": \"${esc(run.branch)}\",\n")
            append("      \"commit\": \"${esc(run.sha)}\",\n")
            append("      \"built_at_ms\": ${System.currentTimeMillis()},\n")
            append("      \"files\": [\n$files\n      ]\n")
            append("    }")
        }
        val kept = builds?.filter { (it as? JsonObject)?.get("run_id")?.toString() != run.id.toString() }?.takeLast(19)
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
        const val WORKFLOW_PATH = ".github/workflows/native.yml"
        const val NATIVE_SRC_PREFIX = "src/main/cpp/"
        const val NATIVE_BRANCH_PREFIX = "native-build/"
        private const val NO_BRANCH =
            "The builder repository exists but has no branch yet. Open it on GitHub, add a README to create the first commit, then run native_build start again."
        private val MODES = setOf("thirdParty", "project")
        private val ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "all")
        private val RECIPES = listOf("auto", "cmake", "ndk-build", "autotools")
        private val FAILED = setOf("failure", "timed_out", "cancelled", "startup_failure")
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
