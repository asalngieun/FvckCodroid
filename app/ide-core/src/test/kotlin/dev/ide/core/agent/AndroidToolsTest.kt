package dev.ide.core.agent

import dev.ide.core.IdeServices
import dev.ide.core.IdeServicesBackend
import dev.ide.testkit.withTempDir
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Android-aware half of the agent: the project facts in the session context and the
 * `android_project_facts` tool, plus `validate_manifest` catching the manifest/resource mistakes that break a
 * build (missing `exported`, provider without authorities, unresolved references, duplicates, bad XML).
 */
class AndroidToolsTest {

    private fun call(ide: IdeServices, name: String, vararg args: Pair<String, Any?>): dev.ide.agent.ToolExecutionResult =
        runBlocking { AndroidTools.tools({ ide }).call(name, *args) }

    @Test
    fun `facts describe the Android modules and feed the session context`(): Unit = withTempDir("android-facts") { dir ->
        IdeServices.bootstrapDemo(dir).use { ide ->
            val facts = call(ide, "android_project_facts")
            assertFalse(facts.isError, facts.content)
            assertTrue("app [android-app]" in facts.content, facts.content)
            assertTrue("feature [android-lib]" in facts.content, facts.content)
            assertTrue("compileSdk: 34, minSdk: 24, targetSdk: 34" in facts.content, facts.content)
            assertTrue("namespace: com.example.app" in facts.content, facts.content)
            assertTrue("activity com.example.app.MainActivity" in facts.content, facts.content)
            assertTrue("module dependencies: feature" in facts.content, facts.content)

            val context = AndroidProjectFacts.context(ide)
            assertTrue(context != null, "an Android project has a context summary")
            assertTrue("Android project" in context && "compileSdk=34" in context, context)
            assertTrue("activity MainActivity" in context, context)
        }
        dir.toFile().deleteRecursively()
        Unit
    }

    @Test
    fun `a Java-only project has no Android facts and the tool says so`(): Unit = withTempDir("android-facts-java") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            assertNull(AndroidProjectFacts.context(ide))
            val out = call(ide, "android_project_facts")
            assertTrue("no Android module" in out.content, out.content)
            assertTrue(call(ide, "validate_manifest").isError, "nothing to validate")
        }
        dir.toFile().deleteRecursively()
        Unit
    }

    @Test
    fun `validate_manifest passes the sample and reports the common manifest and resource errors`(): Unit = withTempDir("android-validate") { dir ->
        IdeServices.bootstrapDemo(dir).use { ide ->
            val clean = call(ide, "validate_manifest")
            assertFalse(clean.isError, clean.content)
            assertTrue("No problems found" in clean.content, clean.content)

            // 1) A component with an intent-filter loses android:exported: an error on targetSdk 34.
            val manifest = dir.resolve("app/src/main/AndroidManifest.xml")
            var xml = Files.readString(manifest).replace(""" android:exported="true"""", "")
            // 2) A provider with no authorities: rejected by the manifest merger.
            xml = xml.replace(
                "</application>",
                """    <provider android:name=".MyProvider" android:exported="false"/>
                </application>""",
            )
            // 3) A reference to a resource that does not exist.
            xml = xml.replace("@mipmap/ic_launcher_round", "@mipmap/ic_launcher_missing")
            Files.writeString(manifest, xml)

            // 4) A duplicate string in the same qualifier, 5) malformed layout XML, 6) an invalid file name.
            val strings = dir.resolve("app/src/main/res/values/strings.xml")
            Files.writeString(strings, Files.readString(strings).replace("</resources>", """    <string name="app_name">Again</string>\n</resources>"""))
            Files.writeString(dir.resolve("app/src/main/res/layout/broken.xml"), "<LinearLayout><TextView></LinearLayout>")
            Files.writeString(dir.resolve("app/src/main/res/drawable/Bad-Name.xml"), "<shape/>")

            val out = call(ide, "validate_manifest")
            assertTrue(out.isError, out.content)
            val text = out.content
            assertTrue("android:exported" in text && "targetSdk is 34" in text, text)
            assertTrue("android:authorities" in text, text)
            assertTrue("@mipmap/ic_launcher_missing" in text, text)
            assertTrue("duplicate string \"app_name\"" in text, text)
            assertTrue("broken.xml is not well-formed XML" in text, text)
            assertTrue("invalid resource file name \"Bad-Name.xml\"" in text, text)
            assertTrue("app (com.example.app):" in text, text)
            assertTrue("feature (com.example.feature):" in text, text)

            // Restricting to one module only reports that module.
            val onlyFeature = call(ide, "validate_manifest", "module" to "feature")
            assertFalse(onlyFeature.isError, onlyFeature.content)
            assertTrue("app (com.example.app)" !in onlyFeature.content, onlyFeature.content)
        }
        dir.toFile().deleteRecursively()
        Unit
    }

    @Test
    fun `the session context sent with a chat request carries the Android facts`(): Unit = withTempDir("android-session") { dir ->
        IdeServices.bootstrapDemo(dir).use { ide ->
            val bodies = java.util.Collections.synchronizedList(ArrayList<String>())
            LocalServer { _, _, body ->
                bodies += body
                200 to """data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
            }.use { server ->
                val manager = dev.ide.core.project.ProjectManager.desktop(dir.resolve("pm"))
                val backend = IdeServicesBackend(ide, manager)
                backend.agent.selectProvider("gateway")
                backend.agent.setGateway(server.url, "main", "test-key")
                runBlocking {
                    backend.agent.send("hello")
                    try {
                        withTimeout(20_000) { backend.agent.chatState.first { it.messages.size > 1 && !it.busy } }
                    } catch (e: Exception) {
                        val s = backend.agent.chatState.value
                        throw AssertionError("chat did not finish: busy=${s.busy} messages=${s.messages.map { it.role.name + ":" + it.text.take(200) }} bodies=${bodies.size}", e)
                    }
                }
            }
            assertTrue(bodies.isNotEmpty(), "a request was sent")
            val body = bodies.first()
            assertTrue("Android project" in body, body.take(600))
            assertTrue("compileSdk=34" in body && "minSdk=24" in body && "targetSdk=34" in body, "Android facts missing from the session context")
            assertTrue("android_project_facts" in body && "validate_manifest" in body, "Android tools are advertised")
        }
        dir.toFile().deleteRecursively()
        Unit
    }
}
