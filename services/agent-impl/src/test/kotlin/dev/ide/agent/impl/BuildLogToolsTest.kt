package dev.ide.agent.impl

import dev.ide.agent.AgentWorkspace
import dev.ide.agent.BuildLog
import dev.ide.agent.TaskRunResult
import dev.ide.agent.ToolExecutionResult
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `read_build_log` over the full log of the last task, and the task result's own notes: the truncation
 * pointer to the log tool and the likely-cause hints for the usual build failures.
 */
class BuildLogToolsTest {

    private class WithLog(
        private val result: TaskRunResult = TaskRunResult(false, "failed", ""),
        private val log: BuildLog? = null,
    ) : AgentWorkspace by FakeWorkspace() {
        override suspend fun runTask(id: String): TaskRunResult = result
        override suspend fun buildLog(): BuildLog? = log
    }

    private fun call(ws: AgentWorkspace, name: String, json: String = "{}"): ToolExecutionResult =
        runBlocking { builtinTools(ws).single { it.spec.name == name }.execute(JsonToolArgs(parseArgsObject(json))) }

    private val lines = (1..300).map { i ->
        when (i) {
            10 -> "e: Unresolved reference: Foo"
            120 -> "> Task :app:compileDebugKotlin FAILED"
            200 -> "error: resource mipmap/ic_launcher (aka com.example.app:mipmap/ic_launcher) not found."
            299 -> "BUILD FAILED in 4s"
            else -> "line $i: routine build output"
        }
    }

    @Test
    fun `reads the whole log, pages it, and greps with line numbers`() {
        val ws = WithLog(log = BuildLog("assemble:app:debug", lines))

        val all = call(ws, "read_build_log", """{"limit":3}""")
        assertFalse(all.isError, all.content)
        assertTrue("Build log of task assemble:app:debug (300 lines)" in all.content, all.content)
        assertTrue("1: line 1: routine build output" in all.content)
        assertTrue("offset=4" in all.content, "tells how to continue: ${all.content}")

        val page = call(ws, "read_build_log", """{"offset":298,"limit":10}""")
        assertTrue("298: " in page.content && "299: BUILD FAILED in 4s" in page.content, page.content)
        assertFalse("offset=" in page.content, "last page has no continuation: ${page.content}")

        val grep = call(ws, "read_build_log", """{"grep":"unresolved reference"}""")
        assertTrue("10: e: Unresolved reference: Foo" in grep.content, grep.content)
        assertTrue("1 line(s) matching" in grep.content, grep.content)
        assertTrue("routine build output" !in grep.content)

        val regex = call(ws, "read_build_log", """{"grep":"Task :app:\\w+ FAILED","regex":true}""")
        assertTrue("120: > Task :app:compileDebugKotlin FAILED" in regex.content, regex.content)

        val none = call(ws, "read_build_log", """{"grep":"no-such-text-anywhere"}""")
        assertFalse(none.isError)
        assertTrue("No line of the log" in none.content, none.content)

        assertTrue(call(ws, "read_build_log", """{"grep":"[","regex":true}""").isError, "an invalid regex is reported")
    }

    @Test
    fun `without a log it says to run a task first`() {
        val out = call(WithLog(), "read_build_log")
        assertTrue(out.isError)
        assertTrue("run_task" in out.content, out.content)
    }

    @Test
    fun `a trimmed run_task result points at read_build_log and lists likely causes`() {
        val tail = lines.takeLast(200).joinToString("\n")
        val result = TaskRunResult(
            success = false,
            status = "failed",
            log = tail,
            diagnostics = listOf("e: Unresolved reference: Foo"),
            logLines = lines.size,
        )
        val out = call(WithLog(result = result), "run_task", """{"id":"assemble:app:debug"}""")
        assertTrue(out.isError)
        assertTrue("showing the last 200 of 300 lines" in out.content, out.content)
        assertTrue("read_build_log" in out.content, out.content)
        assertTrue("--- likely causes ---" in out.content, out.content)
        assertTrue("A name or import is unresolved" in out.content, out.content)
    }

    @Test
    fun `build error hints match the common signatures and stay empty for a clean log`() {
        assertTrue(BuildErrorHints.hints(emptyList(), "BUILD SUCCESSFUL").isEmpty())
        assertTrue(BuildErrorHints.hints(emptyList(), "Duplicate resources in values/strings.xml").any { "declared twice" in it })
        assertTrue(BuildErrorHints.hints(emptyList(), "Manifest merger failed with multiple errors").any { "validate_manifest" in it })
        assertTrue(BuildErrorHints.hints(emptyList(), "Unresolved reference: R").any { "namespace" in it })
        assertTrue(BuildErrorHints.hints(emptyList(), "Cannot fit requested classes in a single dex file").any { "64K" in it })
        assertEquals(1, BuildErrorHints.hints(emptyList(), "Execution failed for task ':app:mergeDebugResources'.").size)
    }
}
