package dev.ide.core.agent

import dev.ide.core.backend.GitHubAccess
import dev.ide.testkit.withTempDir
import dev.ide.vcs.impl.GitHubClient
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.sun.net.httpserver.HttpServer
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [NativeBuildTools] over a local stand-in for GitHub: builder creation, dispatch, status, and artifact install. */
class NativeBuildToolsTest {

    private var dispatched = false

    private class FakeGitHub(val client: GitHubClient, val token: String, val login: String) : GitHubAccess {
        override suspend fun <T> gitHub(body: (GitHubClient, String, String, String) -> T): T = body(client, token, "o", "r")
        override suspend fun <T> gitHubAccount(body: (GitHubClient, String) -> T): T = body(client, token)
        override suspend fun githubLogin(): String? = login
    }

    @Test
    fun `start creates the builder, dispatches, and status reads the run`(): Unit = LocalServer { method, path, body ->
        when {
            path.startsWith("/repos/ann/codeassist-native-builder/actions/workflows/native.yml/runs") -> {
                200 to """{"workflow_runs":${if (dispatched) "[{\"id\":77,\"name\":\"Native build\",\"display_title\":\"Native build-abcdef123456-arm64-v8a\",\"status\":\"queued\",\"conclusion\":\"\",\"head_branch\":\"main\",\"head_sha\":\"abcdef123456\",\"event\":\"workflow_dispatch\",\"html_url\":\"https://github.com/ann/codeassist-native-builder/actions/runs/77\"}]" else "[]"}}"""
            }
            path == "/repos/ann/codeassist-native-builder" && method == "GET" ->
                200 to """{"full_name":"ann/codeassist-native-builder","name":"codeassist-native-builder","owner":{"login":"ann"},"default_branch":"main","private":true}"""
            path == "/user/repos" && method == "POST" -> 422 to """{"message":"name already exists on this account"}"""
            path == "/repos/ann/codeassist-native-builder/branches/main" -> 200 to """{"commit":{"sha":"head1"}}"""
            path == "/repos/ann/codeassist-native-builder/contents/.github/workflows/native.yml?ref=main" -> 404 to "{}"
            path.startsWith("/repos/ann/codeassist-native-builder/contents/") && method == "PUT" ->
                201 to """{"commit":{"sha":"c1"}}"""
            path == "/repos/ann/codeassist-native-builder/actions/workflows/native.yml/dispatches" && method == "POST" -> { dispatched = true; 204 to "" }
            path == "/repos/ann/codeassist-native-builder/actions/runs/77" ->
                200 to """{"id":77,"name":"Native build","status":"completed","conclusion":"success","head_branch":"main","head_sha":"abcdef123456","html_url":"https://github.com/ann/codeassist-native-builder/actions/runs/77"}"""
            path.startsWith("/repos/ann/codeassist-native-builder/actions/runs/77/jobs") -> 200 to """{"jobs":[{"id":3,"name":"build","status":"completed","conclusion":"success"}]}"""
            else -> 404 to """{"message":"Not Found"}"""
        }
    }.use { server ->
        runBlocking {
            val client = GitHubClient(apiBase = server.url)
            val access = FakeGitHub(client, "secret-token", "ann")
            withTempDir("native-build") { root ->
                val tools = NativeBuildTools({ access }, { root }).tools
                val started = tools.call(
                    "native_build", "action" to "start", "mode" to "thirdParty",
                    "url" to "https://github.com/madler/zlib", "sha" to "abcdef123456", "abi" to "arm64-v8a",
                )
                assertFalse(started.isError, started.content + " || " + server.requests.joinToString(" | "))
                assertTrue("run_id=77" in started.content, started.content)
                assertTrue(server.requests.any { it.startsWith("PUT /repos/ann/codeassist-native-builder/contents/.github/workflows/native.yml") })
                assertTrue(server.requests.any { it.startsWith("POST /repos/ann/codeassist-native-builder/actions/workflows/native.yml/dispatches") })

                val status = tools.call("native_build", "action" to "status", "job_id" to "77")
                assertFalse(status.isError, status.content)
                assertTrue("completed (success)" in status.content, status.content)
            }
        }
    }

    @Test
    fun `status shows a failed job's log tail`(): Unit = LocalServer { _, path, _ ->
        when (path) {
            "/repos/ann/codeassist-native-builder/actions/runs/9" ->
                200 to """{"id":9,"name":"Native build","status":"completed","conclusion":"failure","head_branch":"main","head_sha":"a","html_url":"u"}"""
            "/repos/ann/codeassist-native-builder/actions/runs/9/jobs?per_page=100" ->
                200 to """{"jobs":[{"id":2,"name":"build","status":"completed","conclusion":"failure","steps":[{"name":"Build (CMake)","conclusion":"failure"}]}]}"""
            "/repos/ann/codeassist-native-builder/actions/jobs/2/logs" -> 200 to "line1\nCMake Error: nope\n"
            else -> 404 to "{}"
        }
    }.use { server ->
        runBlocking {
            val access = FakeGitHub(GitHubClient(apiBase = server.url), "t", "ann")
            withTempDir("native-build") { root ->
                val result = NativeBuildTools({ access }, { root }).tools.call("native_build", "action" to "status", "job_id" to "9")
                assertTrue("failed at: Build (CMake)" in result.content, result.content)
                assertTrue("CMake Error: nope" in result.content, result.content)
            }
        }
    }

    @Test
    fun `fetch installs a verified library from the artifact and writes provenance`(): Unit {
        val zip = zipOf(
            "arm64-v8a/libdemo.so" to elf64(machine = 183, align = 16384L),
            "arm64-v8a/notes.txt" to "hello".toByteArray(),
        )
        val server = HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.toString()
            val (code, bytes) = when {
                path == "/repos/ann/codeassist-native-builder/actions/runs/12" ->
                    200 to """{"id":12,"name":"Native build","status":"completed","conclusion":"success","head_branch":"native-build/1","head_sha":"sha1","html_url":"u"}""".toByteArray()
                path.startsWith("/repos/ann/codeassist-native-builder/actions/runs/12/artifacts") ->
                    200 to """{"artifacts":[{"id":5,"name":"native-arm64-v8a","size_in_bytes":100,"expired":false,"archive_download_url":"x"}]}""".toByteArray()
                path == "/repos/ann/codeassist-native-builder/actions/artifacts/5/zip" -> 200 to zip
                path == "/repos/ann/codeassist-native-builder/git/refs/heads/native-build/1" -> 204 to ByteArray(0)
                else -> 404 to "{}".toByteArray()
            }
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) } else exchange.close()
        }
        server.start()
        try {
            runBlocking {
                val access = FakeGitHub(GitHubClient(apiBase = "http://127.0.0.1:${server.address.port}"), "t", "ann")
                withTempDir("native-fetch") { root ->
                    val fetched = NativeBuildTools({ access }, { root }).tools.call("native_build", "action" to "fetch", "job_id" to "12")
                    assertFalse(fetched.isError, fetched.content)
                    assertTrue("arm64-v8a/libdemo.so" in fetched.content, fetched.content)
                    assertTrue("notes.txt" !in fetched.content, fetched.content)
                    val installed = root.resolve("src/main/jniLibs/arm64-v8a/libdemo.so")
                    assertTrue(Files.isRegularFile(installed) && Files.size(installed) > 0)
                    val prov = Files.readString(root.resolve(".codeassist/native-provenance.json"))
                    assertTrue("\"run_id\": 12" in prov && "libdemo.so" in prov, prov)
                }
            }
        } finally {
            server.stop(0)
        }
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** A minimal ELF64 header with one PT_LOAD, the given e_machine and alignment. */
    private fun elf64(machine: Int, align: Long): ByteArray {
        val b = ByteArray(0x100)
        b[0] = 0x7F; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = 2; b[5] = 1
        fun w16(off: Int, v: Int) { b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte() }
        fun w32(off: Int, v: Long) { for (i in 0 until 4) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte() }
        fun w64(off: Int, v: Long) { for (i in 0 until 8) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte() }
        w16(18, machine)
        w64(32, 0x40L)
        w16(54, 56)
        w16(56, 1)
        w32(0x40, 1L)
        w64(0x40 + 48, align)
        return b
    }
}
