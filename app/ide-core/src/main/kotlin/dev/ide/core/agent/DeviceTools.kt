package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import dev.ide.ui.backend.DeviceService

/**
 * Device tools for the agent, backed by [DeviceService] (Shizuku on Android): run a shell command as the
 * shell user, and drive the app under test through `input`/`am`/`pm`. Both change device state, so both are
 * mutating and go through the permission gate; a host without a DeviceService (desktop, or Android without
 * Shizuku) gets an explanatory error instead of a crash.
 *
 * The tools are only added to the chat's tool list, never to the MCP server's: an external client reaching
 * the phone through the relay must not get shell access as a side effect.
 */
internal class DeviceTools(private val device: () -> DeviceService?) {

    val tools: List<AgentTool> = listOf(shell(), ui())

    private fun shell(): AgentTool = object : AgentTool {
        override val spec = ToolSpec(
            name = "device_shell",
            description = "Run a shell command on the Android device as the adb shell user (uid 2000) through " +
                "Shizuku. For dumpsys, pm, am, getprop, logcat and similar. Needs Shizuku running with permission " +
                "granted; otherwise the call returns an error explaining that.",
            parameters = toolSchema {
                string("command", "The shell command to run, passed to `sh -c`.")
                integer("timeout_seconds", "How long to wait before stopping the command (default 20).", required = false)
            },
        )
        override val mutating = true
        override fun summarize(args: ToolArgs): String = "run on device: ${args.string("command").take(80)}"
        override suspend fun execute(args: ToolArgs): ToolExecutionResult {
            val d = device()?.takeIf { it.supported } ?: return ToolExecutionResult.error(NO_DEVICE)
            if (!d.status().usable) return ToolExecutionResult.error(NO_SHIZUKU)
            val timeout = (args.optInt("timeout_seconds") ?: 20).coerceIn(1, 120) * 1000L
            val r = d.shell(args.string("command"), timeout)
            val text = buildString {
                if (r.stdout.isNotBlank()) append(r.stdout.trim())
                if (r.stderr.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(r.stderr.trim())
                }
                if (isEmpty()) append(if (r.ok) "(no output)" else "exit code ${r.exitCode}")
            }
            return if (r.ok) ToolExecutionResult.ok(bounded(text)) else ToolExecutionResult(text, isError = true)
        }
    }

    private fun ui(): AgentTool = object : AgentTool {
        override val spec = ToolSpec(
            name = "device_ui",
            description = "Drive the app on the device through the shell: tap(x,y), swipe(x,y,x2,y2), text (type " +
                "into the focused field), key (back/home/enter), start (launch the app), stop (force-stop it), " +
                "clear (wipe its data). For smoke-testing a screen flow on the device. Needs Shizuku.",
            parameters = toolSchema {
                string("action", "What to do.", enum = listOf("tap", "swipe", "text", "key", "start", "stop", "clear"))
                string("package", "The app's package name, for start/stop/clear.", required = false)
                integer("x", "Screen X in pixels, for tap/swipe.", required = false)
                integer("y", "Screen Y in pixels, for tap/swipe.", required = false)
                integer("x2", "End X, for swipe.", required = false)
                integer("y2", "End Y, for swipe.", required = false)
                string("text", "Text to type, for text.", required = false)
                string("key", "Key name: back, home or enter.", required = false)
            },
        )
        override val mutating = true
        override fun summarize(args: ToolArgs): String {
            val a = args.string("action")
            return when (a) {
                "tap" -> "tap (${args.optInt("x")}, ${args.optInt("y")})"
                "swipe" -> "swipe (${args.optInt("x")}, ${args.optInt("y")}) → (${args.optInt("x2")}, ${args.optInt("y2")})"
                "text" -> "type \"${args.optString("text").orEmpty().take(40)}\""
                "key" -> "press ${args.optString("key").orEmpty()}"
                "start" -> "open ${args.optString("package").orEmpty()}"
                "stop" -> "force-stop ${args.optString("package").orEmpty()}"
                "clear" -> "clear data of ${args.optString("package").orEmpty()}"
                else -> "device $a"
            }
        }
        override suspend fun execute(args: ToolArgs): ToolExecutionResult {
            val d = device()?.takeIf { it.supported } ?: return ToolExecutionResult.error(NO_DEVICE)
            if (!d.status().usable) return ToolExecutionResult.error(NO_SHIZUKU)
            val pkg = args.optString("package")?.trim().orEmpty()
            val command: String = when (args.string("action")) {
                "tap" -> "input tap ${args.optInt("x") ?: return badArg("tap needs x and y")} ${args.optInt("y") ?: return badArg("tap needs x and y")}"
                "swipe" -> {
                    val x = args.optInt("x") ?: return badArg("swipe needs x, y, x2, y2")
                    val y = args.optInt("y") ?: return badArg("swipe needs x, y, x2, y2")
                    val x2 = args.optInt("x2") ?: return badArg("swipe needs x, y, x2, y2")
                    val y2 = args.optInt("y2") ?: return badArg("swipe needs x, y, x2, y2")
                    "input swipe $x $y $x2 $y2 300"
                }
                "text" -> {
                    val text = args.optString("text") ?: return badArg("text needs text")
                    // `input text` takes %s for a space and is picky about shell metacharacters.
                    "input text " + shellQuote(text.replace(" ", "%s"))
                }
                "key" -> {
                    val key = when (args.optString("key")?.lowercase()) {
                        "back" -> "KEYCODE_BACK"
                        "home" -> "KEYCODE_HOME"
                        "enter" -> "KEYCODE_ENTER"
                        else -> return badArg("key must be back, home or enter")
                    }
                    "input keyevent $key"
                }
                "start" -> if (pkg.isBlank()) return badArg("start needs package") else
                    "monkey -p ${shellQuote(pkg)} -c android.intent.category.LAUNCHER 1"
                "stop" -> if (pkg.isBlank()) return badArg("stop needs package") else "am force-stop ${shellQuote(pkg)}"
                "clear" -> if (pkg.isBlank()) return badArg("clear needs package") else "pm clear ${shellQuote(pkg)}"
                else -> return badArg("unknown action")
            }
            val r = d.shell(command, 20_000)
            val text = listOf(r.stdout.trim(), r.stderr.trim()).filter { it.isNotEmpty() }.joinToString("\n")
            return if (r.ok) ToolExecutionResult.ok(bounded(text.ifEmpty { "ok" })) else ToolExecutionResult(text.ifEmpty { "failed" }, isError = true)
        }
    }

    private fun badArg(message: String) = ToolExecutionResult.error(message)

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun bounded(text: String, max: Int = 8_000): String =
        if (text.length <= max) text else text.take(max) + "\n(cut; ${text.length - max} more characters)"

    companion object {
        private const val NO_DEVICE = "Device tools are not available on this host (Shizuku is Android-only)."
        private const val NO_SHIZUKU =
            "Shizuku is not running or CodeAssist has no Shizuku permission. Ask the user to open Shizuku and grant it in the Device tools screen."
    }
}
