package dev.ide.core.agent

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * At-rest encryption for the AI provider keys kept in the preferences file. The key is a random 32-byte value
 * generated on first use and kept beside the preferences with owner-only permissions, so an API key never sits
 * in a readable backup or a plain-text copy of the app's data directory.
 *
 * This protects the file, not the process: anything running as the app can read the key. On Android the key and
 * preferences live in app-private storage, which is the boundary that actually separates apps.
 */
internal class SecretBox(private val keyFile: Path) {

    private val key: SecretKeySpec by lazy { SecretKeySpec(loadOrCreateKey(), "AES") }

    /** Encrypts [plain]; the result carries a version prefix so [open] can tell it from legacy plaintext. */
    fun seal(plain: String): String {
        val iv = ByteArray(IV_BYTES).also { RANDOM.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + ENCODER.encodeToString(iv) + ":" + ENCODER.encodeToString(encrypted)
    }

    /** Decrypts a value written by [seal]; a value without the prefix is returned as-is (legacy plaintext). */
    fun open(stored: String): String {
        if (!stored.startsWith(PREFIX)) return stored
        val parts = stored.removePrefix(PREFIX).split(':', limit = 2)
        if (parts.size != 2) return ""
        return runCatching {
            val iv = DECODER.decode(parts[0])
            val payload = DECODER.decode(parts[1])
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(payload).toString(Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun loadOrCreateKey(): ByteArray {
        if (Files.exists(keyFile)) {
            // A read that fails with an I/O error propagates rather than falling through to a fresh key: that
            // would make every stored key undecryptable for good, where the read may well succeed next time.
            // Only a key whose contents are themselves damaged is replaced, since nothing can decrypt with it.
            val bytes = Files.readAllBytes(keyFile)
            val existing = runCatching { DECODER.decode(bytes) }.getOrNull()
            if (existing != null && existing.size == KEY_BYTES) return existing
            Files.delete(keyFile)
        }
        val fresh = ByteArray(KEY_BYTES).also { RANDOM.nextBytes(it) }
        Files.createDirectories(keyFile.parent)
        // Narrowed before the key is written, so it is never readable by anyone else even briefly.
        Files.createFile(keyFile)
        runCatching {
            Files.setPosixFilePermissions(keyFile, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        }
        Files.write(keyFile, ENCODER.encode(fresh))
        return fresh
    }

    private companion object {
        const val PREFIX = "enc:v1:"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BITS = 128

        val RANDOM = SecureRandom()
        val ENCODER: Base64.Encoder = Base64.getEncoder()
        val DECODER: Base64.Decoder = Base64.getDecoder()
    }
}
