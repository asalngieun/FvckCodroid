package dev.ide.core.agent

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecretBoxTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `seal and open round-trip`() {
        val box = SecretBox(dir.resolve("agent-secret.key"))
        val sealed = box.seal("sk-ant-secret-123")
        assertNotEquals("sk-ant-secret-123", sealed)
        assertTrue(sealed.startsWith("enc:v1:"))
        assertEquals("sk-ant-secret-123", box.open(sealed))
        // A fresh instance over the same key file decrypts the same value.
        assertEquals("sk-ant-secret-123", SecretBox(dir.resolve("agent-secret.key")).open(sealed))
    }

    @Test
    fun `plaintext legacy values pass through`() {
        val box = SecretBox(dir.resolve("agent-secret.key"))
        assertEquals("sk-legacy", box.open("sk-legacy"))
    }

    @Test
    fun `fresh iv per value`() {
        val box = SecretBox(dir.resolve("agent-secret.key"))
        assertNotEquals(box.seal("same"), box.seal("same"))
    }
}
