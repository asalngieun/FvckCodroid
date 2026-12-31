package dev.ide.core.agent

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static checks for an Android module's manifest and `res/` files: the mistakes that make a build fail (or an
 * app misbehave at launch) and that a plain text edit cannot catch — a component missing `android:exported`
 * with an intent-filter, a provider without authorities, a `@type/name` reference to nothing, duplicate
 * resources for the same qualifier, a malformed XML file, an invalid resource file name.
 *
 * Pure (text + a resource-existence callback in, issues out), so it is unit-testable without an engine. It is
 * deliberately conservative: unknown or library-provided resources are only reported as warnings when the
 * project's libraries could not be fully resolved.
 */
internal object AndroidValidator {

    data class Issue(val severity: Severity, val message: String, val line: Int = 0) {
        enum class Severity { ERROR, WARNING }

        fun render(): String = (if (severity == Severity.ERROR) "ERROR" else "WARNING") +
            (if (line > 0) " line $line" else "") + ": " + message
    }

    /**
     * Whether `@<type>/<name>` exists in the module's merged resources. [complete] is false when library
     * resources could not be fully resolved (some dependencies unresolved / not yet downloaded): a missing
     * reference is then only a warning, because the library may provide it.
     */
    class Resources(val exists: (type: String, name: String) -> Boolean, val complete: Boolean)

    private val COMPONENT_TAGS = setOf("activity", "activity-alias", "service", "receiver", "provider")
    private val REFERENCE = Regex("""^@([A-Za-z0-9_]+)/([A-Za-z0-9_.]+)$""")

    // --- manifest ------------------------------------------------------------------------------

    fun validateManifest(
        xml: String,
        module: String,
        namespace: String?,
        targetSdk: Int?,
        resources: Resources?,
    ): List<Issue> {
        val doc = runCatching { documentBuilder().parse(InputSource(StringReader(xml))) }.getOrElse { e ->
            return listOf(Issue(Issue.Severity.ERROR, "$module: AndroidManifest.xml is not well-formed XML: ${e.message ?: e.javaClass.simpleName}"))
        }
        val root = doc.documentElement
            ?: return listOf(Issue(Issue.Severity.ERROR, "$module: AndroidManifest.xml has no root element."))
        if (root.tagName != "manifest") {
            return listOf(Issue(Issue.Severity.ERROR, "$module: the root element must be <manifest>, found <${root.tagName}>."))
        }
        val issues = ArrayList<Issue>()
        val seenPermissions = HashMap<String, Int>()
        val seenAuthorities = HashMap<String, Int>()

        fun visit(el: Element) {
            when (el.tagName) {
                "uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m" -> {
                    val name = androidAttr(el, "name")
                    if (name == null) {
                        issues += Issue(Issue.Severity.ERROR, "$module: <${el.tagName}> has no android:name.", lineOf(xml, "<${el.tagName}"))
                    } else {
                        val line = lineOf(xml, name)
                        val first = seenPermissions.putIfAbsent(name, line)
                        if (first != null) {
                            issues += Issue(Issue.Severity.WARNING, "$module: permission $name is declared more than once.", line)
                        }
                    }
                }
                in COMPONENT_TAGS -> checkComponent(el, xml, module, namespace, targetSdk, issues) { authorities ->
                    val line = lineOf(xml, authorities)
                    val first = seenAuthorities.putIfAbsent(authorities, line)
                    if (first != null) {
                        issues += Issue(Issue.Severity.ERROR, "$module: provider authority \"$authorities\" is declared more than once (the manifest merger rejects it).", line)
                    }
                }
            }
            val children = el.childNodes
            for (i in 0 until children.length) (children.item(i) as? Element)?.let(::visit)
        }
        visit(root)

        if (resources != null) {
            visitElements(root) { el ->
                val attrs = el.attributes
                for (i in 0 until attrs.length) {
                    val attr = attrs.item(i) as? org.w3c.dom.Attr ?: continue
                    val value = attr.value?.trim().orEmpty()
                    val m = REFERENCE.matchEntire(value) ?: continue
                    val type = m.groupValues[1]
                    val name = m.groupValues[2]
                    if (type == "android" || type == "id") continue
                    if (resources.exists(type, name)) continue
                    val what = "<${el.tagName} ${attr.name}=\"$value\">"
                    if (resources.complete) {
                        issues += Issue(Issue.Severity.ERROR, "$module: $what references @$type/$name, which is not declared in the project or its libraries.", lineOf(xml, value))
                    } else {
                        issues += Issue(Issue.Severity.WARNING, "$module: $what references @$type/$name, which was not found in project resources (some libraries may still be unresolved).", lineOf(xml, value))
                    }
                }
            }
        }
        return issues.distinct()
    }

    private fun checkComponent(
        el: Element,
        xml: String,
        module: String,
        namespace: String?,
        targetSdk: Int?,
        issues: MutableList<Issue>,
        onAuthorities: (String) -> Unit,
    ) {
        val rawName = androidAttr(el, "name")
        val label = if (rawName != null) "<${el.tagName} android:name=\"$rawName\">" else "<${el.tagName}>"
        val line = if (rawName != null) lineOf(xml, "android:name=\"$rawName\"") else lineOf(xml, "<${el.tagName}")
        if (rawName.isNullOrBlank()) {
            issues += Issue(Issue.Severity.ERROR, "$module: $label has no android:name.", line)
            return
        }
        if (rawName.startsWith(".") && namespace.isNullOrBlank()) {
            issues += Issue(Issue.Severity.WARNING, "$module: $label uses a relative name but the module has no namespace to resolve it against.", line)
        }
        val hasIntentFilter = childElements(el).any { it.tagName == "intent-filter" }
        val exported = androidAttr(el, "exported")
        if (exported != null && exported != "true" && exported != "false") {
            issues += Issue(Issue.Severity.ERROR, "$module: $label has android:exported=\"$exported\"; it must be \"true\" or \"false\".", line)
        }
        if (hasIntentFilter && exported == null) {
            if (targetSdk != null && targetSdk >= 31) {
                issues += Issue(
                    Issue.Severity.ERROR,
                    "$module: $label has an <intent-filter> but no android:exported. targetSdk is $targetSdk (31+), so the build fails without an explicit android:exported=\"true\" or \"false\".",
                    line,
                )
            } else {
                issues += Issue(
                    Issue.Severity.WARNING,
                    "$module: $label has an <intent-filter> but no android:exported. Set it explicitly (\"true\" for a launcher/public component, \"false\" otherwise); targetSdk 31+ requires it.",
                    line,
                )
            }
        }
        val isLauncher = childElements(el).any { filter ->
            filter.tagName == "intent-filter" && childElements(filter).any { it.tagName == "action" && androidAttr(it, "name") == "android.intent.action.MAIN" } &&
                childElements(filter).any { it.tagName == "category" && androidAttr(it, "name") == "android.intent.category.LAUNCHER" }
        }
        if (isLauncher && exported == "false") {
            issues += Issue(Issue.Severity.WARNING, "$module: $label is the launcher activity but android:exported=\"false\"; the launcher cannot start it.", line)
        }
        if (el.tagName == "provider") {
            val authorities = androidAttr(el, "authorities")
            if (authorities.isNullOrBlank()) {
                issues += Issue(Issue.Severity.ERROR, "$module: $label has no android:authorities; the manifest merger rejects a provider without authorities.", line)
            } else {
                onAuthorities(authorities)
            }
        }
    }

    // --- resources -----------------------------------------------------------------------------

    /**
     * Checks one module's own `res/` roots: malformed XML, duplicate value resources in the same qualifier,
     * and invalid resource file names. [readText] supplies a file's current text (overlay-aware).
     */
    fun validateResources(resDirs: List<Path>, module: String, readText: (Path) -> String?): List<Issue> {
        val issues = ArrayList<Issue>()
        for (resDir in resDirs) {
            if (!Files.isDirectory(resDir)) continue
            val folders = runCatching { Files.list(resDir).use { s -> s.filter { Files.isDirectory(it) }.toList() } }.getOrDefault(emptyList())
            for (folder in folders.sortedBy { it.fileName.toString() }) {
                val folderName = folder.fileName.toString()
                val base = folderName.substringBefore('-')
                val qualifier = folderName.substringAfter('-', "")
                val files = runCatching { Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) }.toList() } }.getOrDefault(emptyList())
                    .sortedBy { it.fileName.toString() }
                if (base == "values") {
                    val seen = HashMap<String, Pair<Path, Int>>()
                    for (file in files) {
                        if (!file.fileName.toString().endsWith(".xml")) continue
                        val text = readText(file) ?: continue
                        val doc = runCatching { documentBuilder().parse(InputSource(StringReader(text))) }.getOrElse { e ->
                            issues += Issue(Issue.Severity.ERROR, "$module: ${rel(resDir, file)} is not well-formed XML: ${e.message ?: e.javaClass.simpleName}")
                            continue
                        }
                        val resources = doc.documentElement ?: continue
                        if (resources.tagName != "resources") {
                            issues += Issue(Issue.Severity.ERROR, "$module: ${rel(resDir, file)} must have <resources> as its root element.")
                            continue
                        }
                        for (el in childElements(resources)) {
                            val (type, name) = valueResource(el) ?: continue
                            val key = "$type/$name"
                            val line = lineOf(text, "name=\"$name\"")
                            val first = seen.putIfAbsent(key, file to line)
                            if (first != null) {
                                val where = if (first.first == file) "${rel(resDir, file)} line ${first.second}" else "${rel(resDir, first.first)} and ${rel(resDir, file)}"
                                issues += Issue(Issue.Severity.ERROR, "$module: duplicate $type \"$name\" in values${if (qualifier.isEmpty()) "" else "-$qualifier"} ($where).", line)
                            }
                        }
                    }
                } else {
                    for (file in files) {
                        val fileName = file.fileName.toString()
                        val stem = fileName.substringBefore('.')
                        if (!Regex("""^[a-z][a-z0-9_]*$""").matches(stem)) {
                            issues += Issue(Issue.Severity.ERROR, "$module: invalid resource file name \"$fileName\" in $folderName/ (must start with a lowercase letter and contain only lowercase letters, digits and underscores).")
                        }
                        if (fileName.endsWith(".xml")) {
                            val text = readText(file) ?: continue
                            runCatching { documentBuilder().parse(InputSource(StringReader(text))) }.onFailure { e ->
                                issues += Issue(Issue.Severity.ERROR, "$module: ${rel(resDir, file)} is not well-formed XML: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }
                    }
                }
            }
        }
        return issues
    }

    /** The (type, name) a `<resources>` child declares, or null for an element that declares none. */
    private fun valueResource(el: Element): Pair<String, String>? {
        val name = el.getAttribute("name").ifEmpty { null } ?: return null
        val type = when (el.tagName) {
            "item" -> el.getAttribute("type").ifEmpty { null } ?: return null
            "string-array", "integer-array" -> "array"
            "declare-styleable" -> "styleable"
            else -> el.tagName
        }
        return type to name
    }

    private fun rel(root: Path, file: Path): String = runCatching { root.relativize(file).toString().replace('\\', '/') }.getOrDefault(file.fileName.toString())

    // --- DOM helpers ---------------------------------------------------------------------------

    private fun androidAttr(el: Element, local: String): String? =
        (el.getAttribute("android:$local").ifEmpty { el.getAttribute(local) }).ifEmpty { null }

    private fun childElements(el: Element): List<Element> {
        val out = ArrayList<Element>()
        val children = el.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) out += node as Element
        }
        return out
    }

    private fun visitElements(root: Element, visit: (Element) -> Unit) {
        visit(root)
        for (child in childElements(root)) visitElements(child, visit)
    }

    /** The 1-based line of the first occurrence of [needle] in [text], or 0 when not found. */
    private fun lineOf(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        val index = text.indexOf(needle)
        if (index < 0) return 0
        var line = 1
        var i = 0
        while (i < index) {
            if (text[i] == '\n') line++
            i++
        }
        return line
    }

    private fun documentBuilder() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        isExpandEntityReferences = false
    }.newDocumentBuilder()
}
