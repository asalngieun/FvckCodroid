package dev.ide.core.agent

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The Android skills bundled with the app: packaged `SKILL.md` files under `resources/agent-skills/`, installed
 * into the app's shared skills folder (`<shared>/agent/builtin-skills/`) so they go through the same scan, the
 * same `skill` tool and the same enable/disable switch as a user-installed skill.
 *
 * They are app-managed: each load refreshes a bundled skill whose file changed with an app update, so editing
 * the installed copy is not durable. A project skill or a user skill with the same name shadows it (the scan
 * keeps the first root's skill), and a disabled built-in stays disabled in the preferences by its path.
 */
internal object BuiltinSkills {

    /** Bundled skill folder names (each holds a `SKILL.md` in the app resources). */
    private val NAMES = listOf("compose", "gradle", "android-resources", "android-crash", "android-architecture")

    private const val ROOT = "agent-skills"

    fun names(): List<String> = NAMES

    /**
     * Writes the bundled skills under [dir], rewriting only a file whose content differs. Returns [dir] when at
     * least one skill was installed, null when the resources are missing (e.g. a stripped test classpath).
     */
    fun install(dir: Path): Path? {
        var any = false
        for (name in NAMES) {
            val text = resource(name) ?: continue
            any = true
            val target = dir.resolve(name).resolve("SKILL.md")
            runCatching {
                if (Files.isRegularFile(target) && target.readText() == text) return@runCatching
                target.parent.createDirectories()
                target.writeText(text)
            }
        }
        return if (any) dir else null
    }

    private fun resource(name: String): String? {
        val path = "$ROOT/$name/SKILL.md"
        val loader = BuiltinSkills::class.java.classLoader
        return runCatching { loader?.getResourceAsStream(path)?.use { it.readBytes().decodeToString() } }.getOrNull()
            ?: runCatching { BuiltinSkills::class.java.getResourceAsStream("/$path")?.use { it.readBytes().decodeToString() } }.getOrNull()
    }
}
