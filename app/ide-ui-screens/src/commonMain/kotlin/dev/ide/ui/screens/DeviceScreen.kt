package dev.ide.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiAppPermission
import dev.ide.ui.backend.UiDeviceMemory
import dev.ide.ui.backend.UiMemoryTrim
import dev.ide.ui.backend.UiShizukuStatus
import dev.ide.ui.backend.UiSmokeResult
import dev.ide.ui.backend.UiThermal
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.icons.CaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Device tools backed by Shizuku (an adb shell, uid 2000): silent install, the app's own logcat, a shell
 * console, permissions and battery allowlist, app data via `run-as`, dumpsys memory and thermal, system
 * animation/stay-awake settings, and simple UI control. Every action is a shell command on
 * [IdeBackend.device]; without Shizuku the screen says what to install and the buttons report why they
 * cannot run.
 */
@Composable
fun DeviceScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
    /** Sends text to the AI chat and opens it; null hides the "Ask AI" buttons. */
    onAskAi: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val device = backend.device
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var status by remember { mutableStateOf(device.status()) }
    var pkg by remember { mutableStateOf("") }
    var pkgEdited by remember { mutableStateOf(false) }

    LaunchedEffect(device) {
        while (true) {
            status = runCatching { withContext(Dispatchers.Default) { device.status() } }
                .getOrDefault(UiShizukuStatus())
            delay(1500)
        }
    }
    LaunchedEffect(backend) {
        val detected = runCatching {
            backend.modules.configurableModules().firstNotNullOfOrNull { m ->
                backend.modules.appIdentity(m.name)?.applicationId
            }
        }.getOrNull()
        if (!pkgEdited && detected != null) pkg = detected
    }

    var smoke by remember { mutableStateOf<UiSmokeResult?>(null) }
    var logText by remember { mutableStateOf("") }
    var shellInput by remember { mutableStateOf("") }
    var shellOutput by remember { mutableStateOf("") }
    var uiText by remember { mutableStateOf("") }
    var perms by remember { mutableStateOf<List<UiAppPermission>>(emptyList()) }
    var batteryFree by remember { mutableStateOf(false) }
    var dataPath by remember { mutableStateOf(".") }
    var dataOutput by remember { mutableStateOf("") }
    var mem by remember { mutableStateOf<UiDeviceMemory?>(null) }
    var trim by remember { mutableStateOf<UiMemoryTrim?>(null) }
    var thermal by remember { mutableStateOf<UiThermal?>(null) }
    var systemOut by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            note = ""
            try {
                block()
            } catch (t: Throwable) {
                note = t.message ?: t.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    fun requirePkg(): String? {
        val p = pkg.trim()
        if (p.isEmpty()) note = "Enter the app's package name first (for example com.example.app)."
        return p.ifEmpty { null }
    }

    ExpressiveScaffold(
        title = "Device tools",
        modifier = modifier,
        onBack = onBack,
        actions = {
            IconButton(onClick = { status = runCatching { device.status() }.getOrDefault(UiShizukuStatus()) }) {
                Icon(CaIcons.refresh, "Refresh")
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // --- Shizuku status ---
            SectionCard("Shizuku") {
                Text(
                    text = statusLine(status),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (status.usable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!status.usable) {
                    Text(
                        text = "Install the Shizuku app, start it over wireless debugging (adb), then grant " +
                            "CodeAssist permission here. Until then every tool below reports that it cannot run.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (status.running && !status.granted) {
                    Button(onClick = { device.requestPermission() }) { Text("Grant Shizuku permission") }
                }
            }

            OutlinedTextField(
                value = pkg,
                onValueChange = { pkg = it; pkgEdited = true },
                label = { Text("App package (the app under test)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (note.isNotBlank()) {
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            // --- A1 + A3: install / smoke test ---
            SectionCard("Install & run") {
                Text(
                    text = "Silent install is a toggle in Settings → Build Runtime (\"Install silently through " +
                        "Shizuku\"), used automatically by Run while Shizuku is granted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@Button
                        run { smoke = device.smokeTest(p) }
                    }) { Text("Smoke test") }
                    OutlinedButton(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@OutlinedButton
                        run { shellOutput = device.clearAppData(p).output.ifBlank { "Done." } }
                    }) { Text("Clear app data") }
                }
                smoke?.let { s ->
                    Text(s.message, style = MaterialTheme.typography.bodyMedium)
                    s.crashText?.takeIf { it.isNotBlank() }?.let { OutputBox(it) }
                    s.screenshotPath?.takeIf { it.isNotBlank() }?.let {
                        Text("Screenshot: $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            // --- A2: app logcat ---
            SectionCard("App log (logcat)") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@Button
                        run { logText = device.appLog(p).let { r -> r.output.ifBlank { "No log yet." } } }
                    }) { Text("Load log") }
                    if (logText.isNotBlank()) {
                        TextButton(onClick = { clipboard.setText(AnnotatedString(logText)) }) { Text("Copy") }
                        if (onAskAi != null) {
                            TextButton(onClick = { onAskAi("Explain this app log and what to fix:\n\n" + logText.take(6000)) }) {
                                Text("Ask AI")
                            }
                        }
                    }
                }
                OutputBox(logText)
            }

            // --- A4: UI control ---
            SectionCard("UI control") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = { run { shellOutput = device.shell("input keyevent KEYCODE_BACK").output } }) { Text("Back") }
                    OutlinedButton(enabled = !busy, onClick = { run { shellOutput = device.shell("input keyevent KEYCODE_HOME").output } }) { Text("Home") }
                    OutlinedButton(enabled = !busy, onClick = { run { shellOutput = device.shell("input keyevent KEYCODE_ENTER").output } }) { Text("Enter") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = uiText,
                        onValueChange = { uiText = it },
                        label = { Text("Type into focused field") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(enabled = !busy, onClick = {
                        val t = uiText.replace(" ", "%s").replace("'", "")
                        run { shellOutput = device.shell("input text '${t}'").output; uiText = "" }
                    }) { Text("Type") }
                }
                OutlinedButton(enabled = !busy, onClick = {
                    val p = requirePkg() ?: return@OutlinedButton
                    run { shellOutput = device.shell("monkey -p '$p' -c android.intent.category.LAUNCHER 1").output }
                }) { Text("Launch app") }
            }

            // --- B1: shell console ---
            SectionCard("Shell console") {
                OutlinedTextField(
                    value = shellInput,
                    onValueChange = { shellInput = it },
                    label = { Text("Command (runs as the shell user)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = {
                        val c = shellInput.trim()
                        if (c.isEmpty()) return@Button
                        run {
                            val r = device.shell(c)
                            shellOutput = r.output.ifBlank { if (r.ok) "(no output)" else "exit code ${r.exitCode}" }
                        }
                    }) { Text("Run") }
                    if (shellOutput.isNotBlank()) {
                        TextButton(onClick = { clipboard.setText(AnnotatedString(shellOutput)) }) { Text("Copy") }
                    }
                }
                OutputBox(shellOutput)
            }

            // --- B2: permissions + battery ---
            SectionCard("Permissions & battery") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@Button
                        run {
                            perms = device.permissions(p)
                            batteryFree = device.isBatteryUnrestricted(p)
                            if (perms.isEmpty()) note = "No runtime permissions found (or the app is not installed)."
                        }
                    }) { Text("Load") }
                    TextButton(enabled = !busy && perms.isNotEmpty(), onClick = {
                        val p = requirePkg() ?: return@TextButton
                        run {
                            shellOutput = device.setAllRuntimePermissions(p, true).output.ifBlank { "Done." }
                            perms = device.permissions(p)
                        }
                    }) { Text("Grant all") }
                    TextButton(enabled = !busy && perms.isNotEmpty(), onClick = {
                        val p = requirePkg() ?: return@TextButton
                        run {
                            shellOutput = device.setAllRuntimePermissions(p, false).output.ifBlank { "Done." }
                            perms = device.permissions(p)
                        }
                    }) { Text("Revoke all") }
                }
                perms.forEach { perm ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = perm.name.substringAfterLast('.'),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (perm.granted) "granted" else "denied",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (perm.granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(enabled = !busy, onClick = {
                            val p = requirePkg() ?: return@TextButton
                            run {
                                device.setPermission(p, perm.name, !perm.granted)
                                perms = device.permissions(p)
                            }
                        }) { Text(if (perm.granted) "Revoke" else "Grant") }
                    }
                }
                if (perms.isNotEmpty() || batteryFree) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Battery optimisation: " + if (batteryFree) "unrestricted" else "optimised",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(enabled = !busy, onClick = {
                            val p = requirePkg() ?: return@TextButton
                            run {
                                val target = !batteryFree
                                device.setBatteryUnrestricted(p, target)
                                batteryFree = device.isBatteryUnrestricted(p)
                            }
                        }) { Text(if (batteryFree) "Optimise" else "Unrestrict") }
                    }
                }
            }

            // --- B3: app data ---
            SectionCard("App data (debug builds)") {
                OutlinedTextField(
                    value = dataPath,
                    onValueChange = { dataPath = it },
                    label = { Text("Path inside app data (e.g. shared_prefs)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@OutlinedButton
                        run { dataOutput = device.appDataList(p, dataPath.ifBlank { "." }).output }
                    }) { Text("List") }
                    OutlinedButton(enabled = !busy, onClick = {
                        val p = requirePkg() ?: return@OutlinedButton
                        run { dataOutput = device.appDataRead(p, dataPath.ifBlank { "." }).output }
                    }) { Text("Read file") }
                }
                OutputBox(dataOutput)
            }

            // --- C1 + C2: memory ---
            SectionCard("Memory") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = {
                        val p = pkg.trim().ifEmpty { null }
                        run {
                            mem = device.memory(p)
                            trim = null
                        }
                    }) { Text("Refresh") }
                    OutlinedButton(enabled = !busy, onClick = {
                        run { trim = device.trimMemory() }
                    }) { Text("Free RAM") }
                }
                mem?.let { m ->
                    Text(
                        text = "RAM: ${m.availableRamMb} MB free of ${m.totalRamMb} MB",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = buildString {
                            append("CodeAssist PSS: ").append(m.idePssMb?.let { "$it MB" } ?: "–")
                            if (m.appPackage != null) {
                                append(" · ").append(m.appPackage).append(" PSS: ")
                                append(m.appPssMb?.let { "$it MB" } ?: "not running")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                trim?.let { t ->
                    Text(
                        text = "Free RAM: ${t.beforeAvailableMb} MB → ${t.afterAvailableMb} MB",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            // --- C4: thermal ---
            SectionCard("Temperature") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy, onClick = { run { thermal = device.thermal() } }) { Text("Check") }
                    thermal?.let { t ->
                        Text(
                            text = "Status: ${t.status}" + (t.temperatureC?.let { " · ${it} °C" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            // --- C5: system settings ---
            SectionCard("System settings") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = !busy, onClick = {
                        run { systemOut = device.setAnimations(0f).output.ifBlank { "Animations off." } }
                    }) { Text("Animations off") }
                    OutlinedButton(enabled = !busy, onClick = {
                        run { systemOut = device.setAnimations(1f).output.ifBlank { "Animations on." } }
                    }) { Text("Animations on") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = !busy, onClick = {
                        run { systemOut = device.setStayAwake(true).output.ifBlank { "Screen stays on while charging." } }
                    }) { Text("Stay awake") }
                    OutlinedButton(enabled = !busy, onClick = {
                        run { systemOut = device.setStayAwake(false).output.ifBlank { "Screen normal." } }
                    }) { Text("Normal") }
                }
                OutputBox(systemOut)
            }
        }
    }
}

private fun statusLine(s: UiShizukuStatus): String = when {
    s.usable -> "Shizuku is running and permitted" + (s.version?.let { " (v$it)" } ?: "")
    !s.installed -> "Shizuku is not installed"
    !s.running -> "Shizuku is installed but not running"
    else -> "Shizuku is running; permission not granted yet"
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun OutputBox(text: String) {
    if (text.isBlank()) return
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(10.dp).heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
        )
    }
}
