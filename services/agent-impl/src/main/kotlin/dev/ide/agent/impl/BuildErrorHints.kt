package dev.ide.agent.impl

/**
 * Maps the common build-failure signatures (AGP, aapt2, the Kotlin/Java compilers, the Android manifest
 * merger) to a short, actionable hint. The model sees the raw diagnostics and the log tail too; these only
 * point at the usual cause so a long log does not bury it. Every rule is a substring/regex match on the
 * combined diagnostics + log, and the order is the order the hints are printed in.
 */
object BuildErrorHints {

    private class Rule(val pattern: Regex, val hint: String)

    private val RULES = listOf(
        Rule(
            Regex("""Duplicate resources|duplicate value for resource|Duplicate file|already defined""", RegexOption.IGNORE_CASE),
            "A resource is declared twice for the same type and qualifier. Find both declarations (search_text on the resource name under res/) and remove or rename one; then validate_manifest.",
        ),
        Rule(
            Regex("""Manifest merger failed|manifest merger""", RegexOption.IGNORE_CASE),
            "The manifest merger rejected a declaration. Read the line it reports: usual causes are a component missing android:exported, a duplicate authority/permission, or a library attribute needing tools:replace. Run validate_manifest on the module.",
        ),
        Rule(
            Regex("""android:exported|exported attribute|android:name=\"[^\"]+\".*exported""", RegexOption.IGNORE_CASE),
            "A component with an intent-filter must set android:exported explicitly on targetSdk 31+. Add android:exported=\"true\" (launcher activity) or \"false\" (internal component).",
        ),
        Rule(
            Regex("""Unresolved reference: R\b|Unresolved reference: R$""", RegexOption.MULTILINE),
            "R is missing: a resource XML failed to compile or the module has no Android namespace. Check the res/ XML diagnostics first, then the module's namespace.",
        ),
        Rule(
            Regex("""Unresolved reference|Cannot resolve symbol|cannot find symbol"""),
            "A name or import is unresolved. Check the exact spelling and import, and that the library is a dependency of this module (search_dependency then add_dependency). Then get_diagnostics on the file.",
        ),
        Rule(
            Regex("""resource .* not found|AAPT: error: resource|No resource found that matches|resource \S+ not found""", RegexOption.IGNORE_CASE),
            "A @type/name reference points at a resource that does not exist. Check the res/ folder and the spelling, or add the resource; validate_manifest reports missing manifest references.",
        ),
        Rule(
            Regex("""Cannot fit requested classes|too many methods|method ID not in|multidex""", RegexOption.IGNORE_CASE),
            "The app exceeds the 64K method limit. Enable multidex (minSdk 21+ already has native multidex) or remove unused dependencies.",
        ),
        Rule(
            Regex("""Module was compiled with an incompatible version of Kotlin|language version .* is not compatible|Incompatible Kotlin""", RegexOption.IGNORE_CASE),
            "Kotlin version mismatch between the compiler and a library. Align the Kotlin plugin/compiler version with the dependency (check the version catalog or build file).",
        ),
        Rule(
            Regex("""failed to find target|compileSdk.*not found|SDK.*not installed|android\.jar.*missing""", RegexOption.IGNORE_CASE),
            "The compile SDK for this module is not installed. Lower compileSdk or install the matching Android platform in the SDK manager.",
        ),
        Rule(
            Regex("""OutOfMemoryError|Java heap space|GC overhead limit""", RegexOption.IGNORE_CASE),
            "The build ran out of memory. Build fewer modules at once, or close unused projects; a huge generated file or resource can also cause it.",
        ),
        Rule(
            Regex("""Execution failed for task '[^']+'"""),
            "Read the FIRST error above the task summary, not the last line: the 'Execution failed for task' line only names the task that failed.",
        ),
    )

    /** The hints that match [diagnostics] and [log], de-duplicated, in rule order. */
    fun hints(diagnostics: List<String>, log: String): List<String> {
        val text = (diagnostics + log).joinToString("\n")
        if (text.isBlank()) return emptyList()
        return RULES.filter { it.pattern.containsMatchIn(text) }.map { it.hint }.distinct()
    }
}
