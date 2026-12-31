package dev.ide.agent.impl

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolApprovalTest {
    @Test
    fun `web fetch needs approval without being a file mutation`() {
        val tools = builtinTools(FakeWorkspace())
        val fetch = tools.first { it.spec.name == "web_fetch" }
        assertTrue(fetch.requiresApproval)
        assertFalse(fetch.mutating)

        val read = tools.first { it.spec.name == "read_file" }
        assertFalse(read.requiresApproval)
        assertFalse(read.mutating)
    }

    @Test
    fun `search_text exposes include and exclude filters`() {
        val spec = builtinTools(FakeWorkspace()).first { it.spec.name == "search_text" }.spec
        assertTrue("\"include\"" in spec.parameters)
        assertTrue("\"exclude\"" in spec.parameters)
    }
}
