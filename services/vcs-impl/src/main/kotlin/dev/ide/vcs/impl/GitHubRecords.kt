package dev.ide.vcs.impl

/** An issue, or the conversation half of a pull request. */
data class GitHubIssue(
    val number: Int,
    val title: String,
    val state: String,
    val author: String,
    val body: String = "",
    val labels: List<String> = emptyList(),
    val webUrl: String = "",
)

/** A comment on an issue or pull request. [path] and [line] are set for one made on a line of a diff. */
data class GitHubComment(val author: String, val body: String, val path: String? = null, val line: Int? = null)

data class GitHubPullRequest(
    val number: Int,
    val title: String,
    val state: String,
    val author: String,
    val body: String,
    val headBranch: String,
    val headSha: String,
    val baseBranch: String,
    val webUrl: String,
)

/** A file a pull request changes; [patch] is empty for a binary or very large one. */
data class GitHubFile(val path: String, val status: String, val additions: Int, val deletions: Int, val patch: String)

/** One run of a GitHub Actions workflow. [conclusion] is empty until it has finished. */
data class GitHubRun(
    val id: Long,
    val name: String,
    val title: String,
    val branch: String,
    val sha: String,
    val event: String,
    val status: String,
    val conclusion: String,
    val webUrl: String,
)

/** One job of a run, with the names of the steps that failed. */
data class GitHubJob(val id: Long, val name: String, val status: String, val conclusion: String, val failedSteps: List<String>)

/** A code-search hit: the repository, the file, and a fragment of the matching lines. */
data class GitHubCodeHit(
    val repo: String,
    val path: String,
    val fragment: String,
    val url: String = "",
)

/** One commit of a repository, for choosing an exact revision to build. */
data class GitHubCommit(
    val sha: String,
    val message: String,
    val author: String,
    val date: String = "",
)

/** One Actions cache entry of a repository. [version] is the opaque id of this entry's content. */
data class GitHubCache(
    val id: Long,
    val key: String,
    val ref: String,
    val version: String,
    val sizeInBytes: Long,
    val createdAt: String = "",
    val lastAccessedAt: String = "",
)

/** A workflow artifact: the label and the size, for listing before downloading. */
data class GitHubArtifact(
    val id: Long,
    val name: String,
    val sizeInBytes: Long,
    val expired: Boolean,
    val archiveDownloadUrl: String,
)
