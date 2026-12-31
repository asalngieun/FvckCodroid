package dev.ide.agent.impl

import dev.ide.agent.PathGlobs
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathGlobsTest {
    @Test
    fun `star stays within one segment`() {
        assertTrue(PathGlobs.matches("*.kt", "app/src/Main.kt"))
        assertTrue(PathGlobs.matches("src/*.kt", "src/Main.kt"))
        assertFalse(PathGlobs.matches("src/*.kt", "src/deep/Main.kt"))
    }

    @Test
    fun `double star crosses segments`() {
        assertTrue(PathGlobs.matches("app/**", "app/src/deep/Main.kt"))
        assertTrue(PathGlobs.matches("**/build/**", "app/build/tmp/Main.kt"))
        assertFalse(PathGlobs.matches("**/build/**", "app/src/Main.kt"))
    }

    @Test
    fun `include and exclude combine`() {
        val include = listOf("*.kt")
        val exclude = listOf("**/build/**")
        assertTrue(PathGlobs.allows("app/src/Main.kt", include, exclude))
        assertFalse(PathGlobs.allows("app/src/Main.java", include, exclude))
        assertFalse(PathGlobs.allows("app/build/Generated.kt", include, exclude))
        assertTrue(PathGlobs.allows("anything.json", emptyList(), emptyList()))
    }

    @Test
    fun `question mark matches one character`() {
        assertTrue(PathGlobs.matches("A?.kt", "AB.kt"))
        assertFalse(PathGlobs.matches("A?.kt", "ABC.kt"))
    }
}
