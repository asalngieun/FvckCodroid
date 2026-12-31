package dev.ide.agent

/**
 * Minimal glob matching for workspace-relative paths (forward slashes): `*` matches within one path segment,
 * `**` matches across segments, and `?` matches one character. A pattern without a slash also matches a file's
 * base name, so `*.kt` behaves as it does in a `.gitignore`.
 */
object PathGlobs {
    fun matches(pattern: String, path: String): Boolean {
        val p = pattern.trim().replace('\\', '/')
        if (p.isEmpty()) return true
        val normalized = path.replace('\\', '/').removePrefix("./")
        val candidate = if ('/' in p) normalized else normalized.substringAfterLast('/')
        return Regex(globToRegex(p)).matches(candidate)
    }

    /** Whether [path] passes [include]/[exclude]; an empty [include] allows everything. */
    fun allows(path: String, include: List<String>, exclude: List<String>): Boolean {
        val normalized = path.replace('\\', '/')
        if (include.isNotEmpty() && include.none { matches(it, normalized) }) return false
        return exclude.none { matches(it, normalized) }
    }

    private fun globToRegex(glob: String): String {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val c = glob[i]) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.*/)?")
                            i += 2
                        } else {
                            sb.append(".*")
                            i += 1
                        }
                    } else {
                        sb.append("[^/]*")
                    }
                }
                '?' -> sb.append("[^/]")
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '[', ']', '\\' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
            i++
        }
        sb.append('$')
        return sb.toString()
    }
}
