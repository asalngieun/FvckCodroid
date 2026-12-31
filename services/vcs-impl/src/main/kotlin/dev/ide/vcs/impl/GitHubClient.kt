package dev.ide.vcs.impl

import dev.ide.vcs.DeviceAuthPoll
import dev.ide.vcs.DeviceAuthorization
import dev.ide.vcs.ForgeClient
import dev.ide.vcs.ForgePullRequest
import dev.ide.vcs.ForgeRepo
import dev.ide.vcs.VcsAccount
import dev.ide.vcs.VcsAuthException
import dev.ide.vcs.VcsAuthor
import dev.ide.vcs.VcsException
import dev.ide.vcs.VcsMessage
import dev.ide.vcs.VcsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * GitHub, as the IDE's [ForgeClient]. Sign-in runs the OAuth device-authorization grant, which is the only
 * browser flow that works without a client secret or a redirect the app can receive, and it degrades to a
 * pasted personal access token when this build carries no client id.
 *
 * [apiBase] and [webBase] are separate so an enterprise server works: github.com serves the OAuth pages from
 * the web host and the REST API from `api.github.com`, while GitHub Enterprise serves both from one host.
 */
class GitHubClient(
    private val clientId: String = "",
    private val apiBase: String = DEFAULT_API_BASE,
    private val webBase: String = DEFAULT_WEB_BASE,
    private val http: OkHttpClient = defaultHttpClient(),
) : ForgeClient {

    override val id: String = VcsAccount.FORGE_GITHUB

    override val displayName: String = "GitHub"

    override val host: String = apiBase.substringAfter("://").substringBefore('/')

    override val deviceAuthSupported: Boolean get() = clientId.isNotBlank()

    // ---- sign-in -------------------------------------------------------------------------------

    override fun startDeviceAuth(): DeviceAuthorization {
        validateClientId(clientId)
        val body = form("client_id" to clientId, "scope" to SCOPES)
        val json = postToOAuth("$webBase/login/device/code", body)
        json.errorMessage()?.let { throw VcsException(it) }
        return DeviceAuthorization(
            deviceCode = json.str("device_code") ?: throw VcsException(msg(VcsMessage.GH_NO_DEVICE_CODE)),
            userCode = json.str("user_code").orEmpty(),
            verificationUri = json.str("verification_uri") ?: "$webBase/login/device",
            intervalSeconds = json.int("interval") ?: 5,
            expiresInSeconds = json.int("expires_in") ?: 900,
        )
    }

    override fun pollDeviceAuth(deviceCode: String): DeviceAuthPoll {
        val body = form(
            "client_id" to clientId,
            "device_code" to deviceCode,
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
        )
        val json = postToOAuth("$webBase/login/oauth/access_token", body)
        json.str("access_token")?.takeIf { it.isNotBlank() }?.let { return DeviceAuthPoll.Authorized(it) }
        return when (val error = json.str("error")) {
            "authorization_pending" -> DeviceAuthPoll.Pending
            "slow_down" -> DeviceAuthPoll.SlowDown(json.int("interval") ?: 10)
            "expired_token" -> DeviceAuthPoll.Failed(msg(VcsMessage.SIGN_IN_CODE_EXPIRED))
            "access_denied" -> DeviceAuthPoll.Failed(msg(VcsMessage.SIGN_IN_DENIED))
            null -> DeviceAuthPoll.Failed(msg(VcsMessage.GH_UNEXPECTED))
            else -> DeviceAuthPoll.Failed(json.str("error_description") ?: error)
        }
    }

    override fun verifyToken(token: String): VcsAccount {
        val json = getForJson("$apiBase/user", token) as? JsonObject
            ?: throw VcsException(msg(VcsMessage.GH_UNEXPECTED_USER))
        val login = json.str("login") ?: throw VcsAuthException(msg(VcsMessage.GH_TOKEN_REJECTED))
        return VcsAccount(
            id = VcsAccount.idOf(VcsAccount.FORGE_GITHUB, host, login),
            forgeId = VcsAccount.FORGE_GITHUB,
            host = host,
            login = login,
            name = json.str("name")?.takeIf { it.isNotBlank() } ?: login,
            email = json.str("email").orEmpty(),
            avatarUrl = json.str("avatar_url").orEmpty(),
        )
    }

    /**
     * The name and email commits made as the account behind [token] should carry, or null on a GitHub Enterprise
     * server, whose private address differs per server.
     *
     * The email is GitHub's private no-reply address, never the account's public one: GitHub links a commit
     * signed with it to the account, and it is the address a push is allowed to carry when the account has
     * "Block command line pushes that expose my email" on.
     */
    fun commitIdentity(token: String): VcsAuthor? {
        if (host != DEFAULT_API_HOST) return null
        val json = getForJson("$apiBase/user", token) as? JsonObject ?: return null
        return commitIdentityOf(json)
    }

    // ---- repositories --------------------------------------------------------------------------

    override fun repositories(token: String, query: String, page: Int, perPage: Int): List<ForgeRepo> {
        val url = if (query.isBlank()) {
            "$apiBase/user/repos?sort=pushed&per_page=$perPage&page=$page&affiliation=owner,collaborator,organization_member"
        } else {
            // The search endpoint scopes to what the token can see; `fork:true` keeps forks in the results.
            "$apiBase/search/repositories?q=${encode("$query fork:true")}&per_page=$perPage&page=$page"
        }
        val json = getForJson(url, token)
        val items = when (json) {
            is JsonArray -> json
            is JsonObject -> json["items"] as? JsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return items.filterIsInstance<JsonObject>().map { it.toRepo() }
    }

    override fun createRepository(token: String, name: String, description: String, private: Boolean): ForgeRepo {
        if (name.isBlank()) throw VcsException(msg(VcsMessage.REPO_NAME_REQUIRED))
        val payload = buildString {
            append("{")
            append("\"name\":").append(quote(name))
            append(",\"description\":").append(quote(description))
            append(",\"private\":").append(private)
            // The IDE pushes an existing history, so the remote must start empty.
            append(",\"auto_init\":false")
            append("}")
        }
        val json = postForJson("$apiBase/user/repos", payload.toRequestBody(JSON_MEDIA), token)
        json.errorMessage()?.let { throw VcsException(it) }
        return json.toRepo()
    }

    override fun repository(token: String, owner: String, name: String): ForgeRepo? {
        // The API answers 404 for a repository the token cannot see; that is "missing", not a failure.
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name").get().apply { apiHeaders(token) }.build(),
        )
        response.use {
            if (it.code == 404) return null
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
            val json = parseBody(text) as? JsonObject ?: return null
            return json.takeIf { it.str("name") != null }?.toRepo()
        }
    }

    // ---- pull requests -------------------------------------------------------------------------

    override fun pullRequests(token: String, owner: String, name: String): List<ForgePullRequest> {
        val json = getForJson("$apiBase/repos/$owner/$name/pulls?state=open&sort=updated&direction=desc", token)
        val items = json as? JsonArray ?: return emptyList()
        return items.filterIsInstance<JsonObject>().map { it.toPullRequest() }
    }

    override fun createPullRequest(
        token: String,
        owner: String,
        name: String,
        title: String,
        body: String,
        head: String,
        base: String,
    ): ForgePullRequest {
        val payload = buildString {
            append("{")
            append("\"title\":").append(quote(title))
            append(",\"body\":").append(quote(body))
            append(",\"head\":").append(quote(head))
            append(",\"base\":").append(quote(base))
            append("}")
        }
        val json = postForJson("$apiBase/repos/$owner/$name/pulls", payload.toRequestBody(JSON_MEDIA), token)
        json.errorMessage()?.let { throw VcsException(it) }
        return json.toPullRequest()
    }

    fun pullRequest(token: String, owner: String, name: String, number: Int): GitHubPullRequest {
        val json = getObject("$apiBase/repos/$owner/$name/pulls/$number", token)
        return GitHubPullRequest(
            number = json.int("number") ?: number,
            title = json.str("title").orEmpty(),
            state = if (json.bool("merged") == true) "merged" else json.str("state").orEmpty(),
            author = json.login(),
            body = json.str("body").orEmpty(),
            headBranch = (json["head"] as? JsonObject)?.str("ref").orEmpty(),
            headSha = (json["head"] as? JsonObject)?.str("sha").orEmpty(),
            baseBranch = (json["base"] as? JsonObject)?.str("ref").orEmpty(),
            webUrl = json.str("html_url").orEmpty(),
        )
    }

    /** The first hundred files pull request [number] changes. */
    fun pullRequestFiles(token: String, owner: String, name: String, number: Int): List<GitHubFile> =
        getList("$apiBase/repos/$owner/$name/pulls/$number/files?per_page=100", token).map {
            GitHubFile(
                it.str("filename").orEmpty(), it.str("status").orEmpty(),
                it.int("additions") ?: 0, it.int("deletions") ?: 0, it.str("patch").orEmpty(),
            )
        }

    /** What reviewers wrote on pull request [number]: each review's summary, then the comments on its lines. */
    fun reviewComments(token: String, owner: String, name: String, number: Int): List<GitHubComment> {
        val base = "$apiBase/repos/$owner/$name/pulls/$number"
        val reviews = getList("$base/reviews?per_page=100", token).mapNotNull {
            val body = it.str("body").orEmpty()
            val state = it.str("state").orEmpty()
            if (body.isBlank() && state == "COMMENTED") null else GitHubComment(it.login(), "[$state] $body".trim())
        }
        return reviews + getList("$base/comments?per_page=100", token).map {
            GitHubComment(it.login(), it.str("body").orEmpty(), it.str("path"), it.int("line") ?: it.int("original_line"))
        }
    }

    // ---- issues --------------------------------------------------------------------------------

    /**
     * Issues of `owner/name`, latest activity first, or those matching [query]. [state] is `open`, `closed` or
     * `all`. GitHub's issue list holds pull requests too; they are left out.
     */
    fun issues(token: String, owner: String, name: String, query: String = "", state: String = "open", perPage: Int = 30): List<GitHubIssue> {
        val items = if (query.isBlank()) {
            getList("$apiBase/repos/$owner/$name/issues?state=$state&sort=updated&direction=desc&per_page=100", token)
        } else {
            val q = "$query repo:$owner/$name is:issue" + if (state == "all") "" else " state:$state"
            val found = getObject("$apiBase/search/issues?q=${encode(q)}&per_page=$perPage", token)["items"]
            (found as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        }
        return items.filter { "pull_request" !in it }.take(perPage).map { it.toIssue() }
    }

    fun issue(token: String, owner: String, name: String, number: Int): GitHubIssue =
        getObject("$apiBase/repos/$owner/$name/issues/$number", token).toIssue()

    /** The conversation under issue or pull request [number]. */
    fun comments(token: String, owner: String, name: String, number: Int): List<GitHubComment> =
        getList("$apiBase/repos/$owner/$name/issues/$number/comments?per_page=100", token)
            .map { GitHubComment(it.login(), it.str("body").orEmpty()) }

    fun createIssue(token: String, owner: String, name: String, title: String, body: String): GitHubIssue {
        val payload = """{"title":${quote(title)},"body":${quote(body)}}"""
        return postForJson("$apiBase/repos/$owner/$name/issues", payload.toRequestBody(JSON_MEDIA), token).toIssue()
    }

    /** Comment on issue or pull request [number]; returns the comment's address. */
    fun comment(token: String, owner: String, name: String, number: Int, body: String): String {
        val payload = """{"body":${quote(body)}}"""
        return postForJson("$apiBase/repos/$owner/$name/issues/$number/comments", payload.toRequestBody(JSON_MEDIA), token)
            .str("html_url").orEmpty()
    }

    /** Close issue [number], or open it again. */
    fun setIssueOpen(token: String, owner: String, name: String, number: Int, open: Boolean): GitHubIssue {
        val body = """{"state":"${if (open) "open" else "closed"}"}""".toRequestBody(JSON_MEDIA)
        val request = Request.Builder().url("$apiBase/repos/$owner/$name/issues/$number").patch(body).apply { apiHeaders(token) }.build()
        return (execute(request) as? JsonObject ?: JsonObject(emptyMap())).toIssue()
    }

    // ---- actions -------------------------------------------------------------------------------

    /** The latest workflow runs, of one [branch] or commit [sha] when given. */
    fun runs(token: String, owner: String, name: String, branch: String = "", sha: String = "", perPage: Int = 15): List<GitHubRun> {
        val filter = (if (branch.isBlank()) "" else "&branch=${encode(branch)}") + if (sha.isBlank()) "" else "&head_sha=${encode(sha)}"
        val json = getObject("$apiBase/repos/$owner/$name/actions/runs?per_page=$perPage$filter", token)
        return (json["workflow_runs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { it.toRun() }
    }

    /** The runs of one workflow file (for example `native.yml`), newest first. */
    fun workflowRuns(token: String, owner: String, name: String, workflow: String, branch: String = "", perPage: Int = 10): List<GitHubRun> {
        val filter = if (branch.isBlank()) "" else "&branch=${encode(branch)}"
        val json = getObject("$apiBase/repos/$owner/$name/actions/workflows/${encode(workflow)}/runs?per_page=$perPage$filter", token)
        return (json["workflow_runs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { it.toRun() }
    }

    /** Start a workflow's `workflow_dispatch` trigger with [inputs]. The run id it returns is 0 when the API
     *  answers only with the dispatch status (a fresh run is not visible in the list for a moment). */
    fun dispatchWorkflow(token: String, owner: String, name: String, workflow: String, ref: String, inputs: Map<String, String>): Long {
        val payload = buildString {
            append("{\"ref\":").append(quote(ref)).append(",\"inputs\":{")
            inputs.entries.forEachIndexed { i, (k, v) ->
                if (i > 0) append(',')
                append(quote(k)).append(':').append(quote(v))
            }
            append("}}")
        }
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/actions/workflows/${encode(workflow)}/dispatches")
                .post(payload.toRequestBody(JSON_MEDIA)).apply { apiHeaders(token) }.build(),
        )
        response.use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
        }
        return 0L
    }

    /** The artifacts of run [id], newest first. */
    fun runArtifacts(token: String, owner: String, name: String, id: Long): List<GitHubArtifact> {
        val json = getObject("$apiBase/repos/$owner/$name/actions/runs/$id/artifacts?per_page=100", token)
        return (json["artifacts"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map {
            GitHubArtifact(
                id = it.long("id") ?: 0L,
                name = it.str("name").orEmpty(),
                sizeInBytes = it.long("size_in_bytes") ?: 0L,
                expired = it.bool("expired") ?: false,
                archiveDownloadUrl = it.str("archive_download_url").orEmpty(),
            )
        }
    }

    /** Download a run artifact (a zip) to [out]. The archive URL redirects to storage where the token is not sent. */
    fun downloadArtifact(token: String, owner: String, name: String, artifactId: Long, out: java.nio.file.Path) {
        val request = Request.Builder()
            .url("$apiBase/repos/$owner/$name/actions/artifacts/$artifactId/zip").get().apply { apiHeaders(token) }.build()
        call(request).use { response ->
            if (!response.isSuccessful) throw failure(response.code, response.body?.string().orEmpty())
            val body = response.body ?: throw VcsException(msg(VcsMessage.GH_UNREADABLE))
            java.nio.file.Files.newOutputStream(out).use { output ->
                body.byteStream().use { it.copyTo(output) }
            }
        }
    }

    // ---- repository contents and branches ------------------------------------------------------

    /** The commit sha at the head of branch [branch], or null when the branch does not exist. */
    fun branchHead(token: String, owner: String, name: String, branch: String): String? {
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/branches/${branch.split('/').joinToString("/") { encode(it) }}")
                .get().apply { apiHeaders(token) }.build(),
        )
        response.use {
            if (it.code == 404) return null
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
            val json = parseBody(text) as? JsonObject ?: return null
            return (json["commit"] as? JsonObject)?.str("sha")
        }
    }

    /** Create branch [branch] at [sha] on the remote. */
    fun createBranch(token: String, owner: String, name: String, branch: String, sha: String): Boolean {
        val payload = "{\"ref\":${quote("refs/heads/$branch")},\"sha\":${quote(sha)}}"
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/git/refs")
                .post(payload.toRequestBody(JSON_MEDIA)).apply { apiHeaders(token) }.build(),
        )
        response.use {
            val text = it.body?.string().orEmpty()
            if (it.isSuccessful) return true
            // 422: the branch already exists.
            if (it.code == 422) return false
            throw failure(it.code, text)
        }
    }

    /** Delete branch [branch] on the remote. */
    fun deleteBranch(token: String, owner: String, name: String, branch: String) {
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/git/refs/heads/${branch.split('/').joinToString("/") { encode(it) }}")
                .delete().apply { apiHeaders(token) }.build(),
        )
        response.use {
            if (it.isSuccessful || it.code == 404) return
            throw failure(it.code, it.body?.string().orEmpty())
        }
    }
    /**
     * Put [content] at [path] on branch [branch], creating [path] when it does not exist. [sha] is the blob's current
     * sha when updating an existing file; null when creating it. Returns the commit sha GitHub reports.
     */
    fun putFile(
        token: String,
        owner: String,
        name: String,
        path: String,
        branch: String,
        message: String,
        contentBase64: String,
        sha: String?,
    ): String {
        val payload = buildString {
            append("{\"message\":").append(quote(message)).append(",\"branch\":").append(quote(branch))
            append(",\"content\":").append(quote(contentBase64))
            if (sha != null) append(",\"sha\":").append(quote(sha))
            append('}')
        }
        val encoded = path.split('/').joinToString("/") { encode(it) }
        val json = putForJson("$apiBase/repos/$owner/$name/contents/$encoded", payload, token)
        json.errorMessage()?.let { throw VcsException(it) }
        return ((json["commit"] as? JsonObject)?.str("sha")).orEmpty()
    }

    /** The blob sha of [path] on [branch], or null when the file does not exist there. */
    fun fileSha(token: String, owner: String, name: String, path: String, branch: String): String? {
        val encoded = path.split('/').joinToString("/") { encode(it) }
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/contents/$encoded?ref=${encode(branch)}")
                .get().apply { apiHeaders(token) }.build(),
        )
        response.use {
            if (it.code == 404) return null
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
            val json = parseBody(text) as? JsonObject ?: return null
            return json.str("sha")
        }
    }

    /**
     * Recent commits of a repository on [branch] (empty = the default branch). [path] limits them to a file or
     * directory. Each entry carries the full sha, for pinning a third-party build to an exact revision.
     */
    fun repositoryCommits(token: String, owner: String, name: String, branch: String = "", path: String = "", perPage: Int = 20): List<GitHubCommit> {
        val query = buildString {
            append("?per_page=$perPage")
            if (branch.isNotBlank()) append("&sha=").append(encode(branch))
            if (path.isNotBlank()) append("&path=").append(encode(path))
        }
        val json = getForJson("$apiBase/repos/$owner/$name/commits$query", token)
        val items = when (json) {
            is JsonArray -> json
            is JsonObject -> json["items"] as? JsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return items.filterIsInstance<JsonObject>().map { item ->
            val commit = item["commit"] as? JsonObject
            val author = commit?.get("author") as? JsonObject
            GitHubCommit(
                sha = item.str("sha").orEmpty(),
                message = commit?.str("message")?.lineSequence()?.firstOrNull().orEmpty(),
                author = author?.str("name") ?: (item["author"] as? JsonObject)?.str("login").orEmpty(),
                date = author?.str("date").orEmpty(),
            )
        }
    }

    // ---- Actions caches -----------------------------------------------------------------------

    /** The repository's Actions caches, optionally only the entries of [key] on [branch]. Newest first. */
    fun actionsCaches(token: String, owner: String, name: String, key: String = "", branch: String = "", perPage: Int = 100): List<GitHubCache> {
        val query = buildString {
            append("?per_page=$perPage")
            if (key.isNotBlank()) append("&key=").append(encode(key))
            if (branch.isNotBlank()) append("&ref=").append(encode("refs/heads/$branch"))
        }
        val json = getObject("$apiBase/repos/$owner/$name/actions/caches$query", token)
        return (json["actions_caches"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { item ->
            GitHubCache(
                id = item.long("id") ?: 0L,
                key = item.str("key").orEmpty(),
                ref = item.str("ref").orEmpty(),
                version = item.str("version").orEmpty(),
                sizeInBytes = item.long("size_in_bytes") ?: 0L,
                createdAt = item.str("created_at").orEmpty(),
                lastAccessedAt = item.str("last_accessed_at").orEmpty(),
            )
        }
    }

    /**
     * Ask the cache service for a signed download URL of the cache holding [key] (or, with [branch] set, only the
     * cache saved from that branch). Returns null when there is no such cache or the service refuses it. The
     * signed URL is what [downloadCacheArchive] fetches.
     */
    fun cacheDownloadUrl(token: String, owner: String, name: String, key: String, branch: String = ""): String? {
        val entry = actionsCaches(token, owner, name, key, branch).firstOrNull { it.key == key } ?: return null
        return cacheDownloadUrl(token, key, entry.version)
    }

    /**
     * Ask the cache service for the signed download URL of [key] at [version] (the opaque version the repository
     * cache listing reports for the entry). This is the `GetCacheEntryDownloadURL` call of the Actions cache
     * service's twirp API, which is where the Actions toolkit itself gets cache download URLs from. An error
     * answer (scope, unknown key) only means "no cache to reuse", not a failed build.
     */
    fun cacheDownloadUrl(token: String, key: String, version: String): String? {
        // github.com serves the cache service on the Actions pipelines host; an enterprise server serves it from
        // its API host.
        val hosts = if (apiBase == DEFAULT_API_BASE) listOf(CACHE_SERVICE_BASE) else listOf(apiBase)
        val payload = "{\"key\":${quote(key)},\"version\":${quote(version)}}"
        for (host in hosts) {
            val request = Request.Builder()
                .url("$host/twirp/github.actions.results.api.v1.CacheService/GetCacheEntryDownloadURL")
                .post(payload.toRequestBody(JSON_MEDIA))
                .apply { apiHeaders(token) }
                .build()
            val json = runCatching {
                call(request).use {
                    val text = it.body?.string().orEmpty()
                    if (!it.isSuccessful) return@use null
                    parseBody(text) as? JsonObject
                }
            }.getOrNull() ?: continue
            if (json.bool("ok") == false) continue
            json.str("signed_download_url")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /** Delete the cache entry [cacheId] of the repository. */
    fun deleteCache(token: String, owner: String, name: String, cacheId: Long) {
        val response = call(
            Request.Builder().url("$apiBase/repos/$owner/$name/actions/caches/$cacheId")
                .delete().apply { apiHeaders(token) }.build(),
        )
        response.use {
            if (it.isSuccessful || it.code == 404) return
            throw failure(it.code, it.body?.string().orEmpty())
        }
    }


    /**
     * Download a cache archive (a tar.gz) from [url] to [out]. The signed URL carries its own credential, so no
     * token is sent: it points at storage, not the API.
     */
    fun downloadCacheArchive(url: String, out: java.nio.file.Path) {
        val request = Request.Builder().url(url).get().header("User-Agent", USER_AGENT).build()
        call(request).use { response ->
            if (!response.isSuccessful) throw VcsException(msg(VcsMessage.GH_HTTP_ERROR, response.code))
            val body = response.body ?: throw VcsException(msg(VcsMessage.GH_UNREADABLE))
            java.nio.file.Files.newOutputStream(out).use { output ->
                body.byteStream().use { it.copyTo(output) }
            }
        }
    }

    // ---- search --------------------------------------------------------------------------------

    /** Repositories matching a GitHub search query ([query] is the raw GitHub search syntax). */
    fun searchRepositories(token: String, query: String, perPage: Int = 20): List<ForgeRepo> {
        val json = getObject("$apiBase/search/repositories?q=${encode(query)}&per_page=$perPage", token)
        return (json["items"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { it.toRepo() }
    }

    /** Code hits for [query]; [repo] limits the search to `owner/name`. Needs a token that can read code search. */
    fun searchCode(token: String, query: String, repo: String = "", perPage: Int = 20): List<GitHubCodeHit> {
        val q = if (repo.isBlank()) query else "$query repo:$repo"
        val json = getObject("$apiBase/search/code?q=${encode(q)}&per_page=$perPage", token)
        return (json["items"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map {
            val r = it["repository"] as? JsonObject
            GitHubCodeHit(
                repo = r?.str("full_name").orEmpty(),
                path = it.str("path").orEmpty(),
                fragment = "",
                url = it.str("html_url").orEmpty(),
            )
        }
    }


    fun run(token: String, owner: String, name: String, id: Long): GitHubRun =
        getObject("$apiBase/repos/$owner/$name/actions/runs/$id", token).toRun()

    /** The jobs of the latest attempt of run [id]. */
    fun jobs(token: String, owner: String, name: String, id: Long): List<GitHubJob> {
        val json = getObject("$apiBase/repos/$owner/$name/actions/runs/$id/jobs?per_page=100", token)
        return (json["jobs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { job ->
            GitHubJob(
                id = job.long("id") ?: 0L,
                name = job.str("name").orEmpty(),
                status = job.str("status").orEmpty(),
                conclusion = job.str("conclusion").orEmpty(),
                failedSteps = (job["steps"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .filter { it.str("conclusion") == "failure" }.mapNotNull { it.str("name") },
            )
        }
    }

    /**
     * The last [maxBytes] of job [id]'s log, which is where a failure is. The log can run to many megabytes, so it
     * is read through without being held. GitHub answers with a redirect to its storage host, where the token is
     * not sent.
     */
    fun jobLogTail(token: String, owner: String, name: String, id: Long, maxBytes: Int = 64 * 1024): String {
        val request = Request.Builder().url("$apiBase/repos/$owner/$name/actions/jobs/$id/logs").get().apply { apiHeaders(token) }.build()
        val response = call(request)
        response.use {
            if (!it.isSuccessful) throw failure(it.code, it.body?.string().orEmpty())
            val input = it.body?.byteStream() ?: return ""
            val ring = ByteArray(maxBytes)
            var total = 0L
            val chunk = ByteArray(8 * 1024)
            try {
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    for (i in 0 until n) ring[((total + i) % maxBytes).toInt()] = chunk[i]
                    total += n
                }
            } catch (e: IOException) {
                throw VcsException(msg(VcsMessage.WITH_REASON, msg(VcsMessage.GH_UNREACHABLE), VcsText.literal(e.reason())), e)
            }
            if (total <= maxBytes) return String(ring, 0, total.toInt(), Charsets.UTF_8)
            val start = (total % maxBytes).toInt()
            val tail = String(ring, start, maxBytes - start, Charsets.ISO_8859_1) + String(ring, 0, start, Charsets.ISO_8859_1)
            // Decoded as one piece, and from the next line on: the cut may fall inside a character.
            return String(tail.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).substringAfter('\n')
        }
    }

    // ---- wire ----------------------------------------------------------------------------------

    private fun getObject(url: String, token: String): JsonObject =
        getForJson(url, token) as? JsonObject ?: throw VcsException(msg(VcsMessage.GH_UNREADABLE))

    private fun getList(url: String, token: String): List<JsonObject> =
        (getForJson(url, token) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun getForJson(url: String, token: String?): JsonElement {
        val request = Request.Builder().url(url).get().apply { apiHeaders(token) }.build()
        return execute(request)
    }

    private fun postForJson(url: String, body: okhttp3.RequestBody, token: String?): JsonObject {
        val request = Request.Builder().url(url).post(body).apply { apiHeaders(token) }.build()
        return execute(request) as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun putForJson(url: String, payload: String, token: String?): JsonObject {
        val request = Request.Builder().url(url).put(payload.toRequestBody(JSON_MEDIA)).apply { apiHeaders(token) }.build()
        return execute(request) as? JsonObject ?: JsonObject(emptyMap())
    }

    /**
     * POST to one of the OAuth endpoints on the web host. Those are not the REST API: they answer
     * `application/x-www-form-urlencoded` unless the request asks for `application/json` by that exact name,
     * so they get their own Accept header rather than the API media type.
     */
    private fun postToOAuth(url: String, body: okhttp3.RequestBody): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(body)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()
        return execute(request) as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun Request.Builder.apiHeaders(token: String?) {
        header("Accept", "application/vnd.github+json")
        header("X-GitHub-Api-Version", "2022-11-28")
        header("User-Agent", USER_AGENT)
        if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
    }

    private fun call(request: Request): Response = try {
        http.newCall(request).execute()
    } catch (e: IOException) {
        // A DNS miss or a dead connection is the user's to fix, so say so rather than passing along the
        // platform's wording (Android's is `android_getaddrinfo failed: EAI_NODATA`).
        throw VcsException(
            networkFailureText(e, request.url.host)
                ?: msg(VcsMessage.WITH_REASON, msg(VcsMessage.GH_UNREACHABLE), VcsText.literal(e.reason())),
            e,
        )
    }

    /** The error for a refused request, in GitHub's own words when its [body] gives any. */
    private fun failure(code: Int, body: String): Exception {
        val said = parseBody(body)?.errorMessage()?.let(VcsText::literal)
        return if (code == 401 || code == 403) VcsAuthException(said ?: msg(VcsMessage.GH_CREDENTIALS_REJECTED, code))
        else VcsException(said ?: msg(VcsMessage.GH_HTTP_ERROR, code))
    }

    private fun execute(request: Request): JsonElement {
        call(request).use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
            if (text.isBlank()) return JsonObject(emptyMap())
            return parseBody(text)
                ?: throw VcsException(msg(VcsMessage.GH_UNREADABLE))
        }
    }

    // ---- mapping -------------------------------------------------------------------------------

    private fun JsonObject.toRepo(): ForgeRepo {
        val owner = (this["owner"] as? JsonObject)?.str("login")
            ?: str("full_name")?.substringBefore('/').orEmpty()
        return ForgeRepo(
            owner = owner,
            name = str("name").orEmpty(),
            description = str("description").orEmpty(),
            private = bool("private") ?: false,
            fork = bool("fork") ?: false,
            defaultBranch = str("default_branch") ?: "main",
            cloneUrl = str("clone_url").orEmpty(),
            webUrl = str("html_url").orEmpty(),
            stars = int("stargazers_count") ?: 0,
            language = str("language").orEmpty(),
            updatedMs = timestamp(str("pushed_at") ?: str("updated_at")),
        )
    }

    private fun JsonObject.toPullRequest(): ForgePullRequest = ForgePullRequest(
        number = int("number") ?: 0,
        title = str("title").orEmpty(),
        author = (this["user"] as? JsonObject)?.str("login").orEmpty(),
        headBranch = (this["head"] as? JsonObject)?.str("ref").orEmpty(),
        baseBranch = (this["base"] as? JsonObject)?.str("ref").orEmpty(),
        webUrl = str("html_url").orEmpty(),
        draft = bool("draft") ?: false,
        updatedMs = timestamp(str("updated_at")),
    )

    private fun JsonObject.login(): String = (this["user"] as? JsonObject)?.str("login").orEmpty()

    private fun JsonObject.toIssue(): GitHubIssue = GitHubIssue(
        number = int("number") ?: 0,
        title = str("title").orEmpty(),
        state = str("state").orEmpty(),
        author = login(),
        body = str("body").orEmpty(),
        labels = (this["labels"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { it.str("name") },
        webUrl = str("html_url").orEmpty(),
    )

    private fun JsonObject.toRun(): GitHubRun = GitHubRun(
        id = long("id") ?: 0L,
        name = str("name").orEmpty(),
        title = str("display_title").orEmpty(),
        branch = str("head_branch").orEmpty(),
        sha = str("head_sha").orEmpty(),
        event = str("event").orEmpty(),
        status = str("status").orEmpty(),
        conclusion = str("conclusion").orEmpty(),
        webUrl = str("html_url").orEmpty(),
    )

    companion object {
        const val DEFAULT_API_BASE: String = "https://api.github.com"
        const val DEFAULT_WEB_BASE: String = "https://github.com"

        /** The Actions cache service; see [cacheDownloadUrl]. */
        private const val CACHE_SERVICE_BASE: String = "https://pipelines.actions.githubusercontent.com"

        /** [host] for github.com itself. */
        const val DEFAULT_API_HOST: String = "api.github.com"

        /**
         * The OAuth App client id this build signs in with, or empty to offer only token sign-in. A client id
         * is public by design (every distributed client carries one), and the device grant uses no secret.
         *
         * It must come from an **OAuth App** with device flow enabled, not a GitHub App: a GitHub App ignores
         * the requested scopes, issues an eight-hour token that needs refreshing, only sees repositories it
         * is installed on, and cannot create one for a user account. [validateClientId] rejects that case.
         */
        const val DEFAULT_CLIENT_ID: String = "Ov23liPbVwkJD3CoAwOo"

        /**
         * What the device grant asks for: `repo` covers clone, push, and pull requests over private
         * repositories; `read:user` identifies the signed-in account for the UI.
         */
        const val SCOPES: String = "repo read:user workflow"

        private const val USER_AGENT = "CodeAssist"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FORM_MEDIA = "application/x-www-form-urlencoded".toMediaType()

        private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        private fun form(vararg fields: Pair<String, String>) =
            fields.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }.toRequestBody(FORM_MEDIA)

        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun quote(value: String): String = buildString {
            append('"')
            for (c in value) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                }
            }
            append('"')
        }

        /**
         * Fail before the first request when the configured id cannot work. A GitHub App id passes the device
         * grant and then degrades silently (an empty repository list, a failed publish, a session that ends
         * after eight hours), so it is worth naming the mistake here rather than letting the user discover it
         * one broken feature at a time.
         */
        internal fun validateClientId(clientId: String) {
            if (clientId.isBlank()) {
                throw VcsException(
                    "This build has no GitHub OAuth client id. Sign in with a personal access token instead.",
                )
            }
            if (GITHUB_APP_PREFIXES.any { clientId.startsWith(it, ignoreCase = false) }) {
                throw VcsException(
                    "That is a GitHub App client id. Register an OAuth App instead (its id starts with \"Ov\"), " +
                        "enable device flow on it, and use that id.",
                )
            }
        }

        /** Client-id prefixes GitHub issues to GitHub Apps rather than OAuth Apps. */
        private val GITHUB_APP_PREFIXES = listOf("Iv1.", "Iv23li")

        /**
         * Read a response body as JSON, falling back to `application/x-www-form-urlencoded`. The OAuth
         * endpoints answer in that form when the Accept header is not honoured, and a silent parse failure
         * there would surface to the user as an error they cannot act on. Returns null when it is neither.
         */
        internal fun parseBody(text: String): JsonElement? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                return runCatching { JSON.parseToJsonElement(trimmed) }.getOrNull()
            }
            if ('=' !in trimmed) return null
            val fields = trimmed.split('&').mapNotNull { pair ->
                val name = pair.substringBefore('=', "")
                if (name.isEmpty()) return@mapNotNull null
                val value = pair.substringAfter('=', "")
                runCatching { decode(name) to JsonPrimitive(decode(value)) }.getOrNull()
            }
            return if (fields.isEmpty()) null else JsonObject(fields.toMap())
        }

        /**
         * [commitIdentity] from a `/user` body: the profile name (the login when there is none) and the
         * `<id>+<login>@users.noreply.github.com` address, the form GitHub gives every account made since July 2017
         * (older ones get it once they turn private email off and on again).
         */
        internal fun commitIdentityOf(user: JsonObject): VcsAuthor? {
            val login = user.str("login")?.takeIf { it.isNotBlank() } ?: return null
            val id = (user["id"] as? JsonPrimitive)?.longOrNull ?: return null
            val name = user.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: login
            return VcsAuthor(name, "$id+$login@users.noreply.github.com")
        }

        private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")

        private fun timestamp(iso: String?): Long =
            iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
    }
}

// ---- JSON tree helpers -------------------------------------------------------------------------

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content?.takeIf { it != "null" }

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

/** The human-readable failure GitHub puts in an error body, if there is one. */
private fun JsonElement.errorMessage(): String? {
    val obj = this as? JsonObject ?: return null
    val message = obj.str("message") ?: obj.str("error_description") ?: obj.str("error") ?: return null
    val errors = (obj["errors"] as? JsonArray)
        ?.filterIsInstance<JsonObject>()
        ?.mapNotNull { it.str("message") ?: it.str("field")?.let { field -> "$field ${it.str("code").orEmpty()}".trim() } }
        ?.filter { it.isNotBlank() }
        .orEmpty()
    return if (errors.isEmpty()) message else "$message: ${errors.joinToString("; ")}"
}
