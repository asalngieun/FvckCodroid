package dev.ide.android.device

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import dev.ide.ui.backend.DeviceService
import dev.ide.ui.backend.UiAppPermission
import dev.ide.ui.backend.UiDeviceMemory
import dev.ide.ui.backend.UiMemoryTrim
import dev.ide.ui.backend.UiShellResult
import dev.ide.ui.backend.UiShizukuStatus
import dev.ide.ui.backend.UiSmokeResult
import dev.ide.ui.backend.UiThermal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The Android [DeviceService]: runs shell commands through Shizuku (an adb shell, uid 2000) and parses
 * their text into the screen's small value types.
 *
 * Shizuku 13 keeps `newProcess` private in its API class, so the process is opened on the service binder
 * directly ([IShizukuService.newProcess]) — the same call the library's own `ShizukuRemoteProcess` wraps.
 * Every entry point checks [status] first: without a running Shizuku and the granted permission each call
 * returns a "not available" result instead of throwing.
 */
class ShizukuDevice(context: Context) : DeviceService {

    private val app: Context = context.applicationContext

    init {
        // The Shizuku provider lives in the main process; the `:build` daemon (where the installer runs
        // under build-process isolation) is not that process, so it asks the provider for the binder once.
        // In the main process this returns at once (isProviderProcess is true there).
        runCatching { rikka.shizuku.ShizukuProvider.requestBinderForNonProviderProcess(app) }
    }

    override val supported: Boolean get() = true

    override fun status(): UiShizukuStatus {
        val installed = runCatching {
            app.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
        }.getOrDefault(false)
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) return UiShizukuStatus(installed = installed, running = false, granted = false)
        val granted = runCatching { service()?.checkSelfPermission() == true }
            .getOrElse { runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false) }
        val version = runCatching { service()?.version?.toString() }.getOrNull()
        return UiShizukuStatus(installed = installed, running = true, granted = granted, version = version)
    }

    override fun requestPermission() {
        if (!status().running) return
        runCatching {
            if (service()?.checkSelfPermission() != true) Shizuku.requestPermission(REQUEST_CODE)
        }
    }

    // --- A1: silent install -----------------------------------------------------------------------

    override suspend fun installApk(apkPath: String): UiShellResult = withContext(Dispatchers.IO) {
        val file = File(apkPath)
        if (!file.isFile) return@withContext UiShellResult(stderr = "APK tidak ditemukan: $apkPath")
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        // `pm install -S <size>` reads the APK from stdin — the same way `adb install` does, so nothing is
        // copied to shared storage and no path has to be readable by the shell user.
        val size = file.length()
        val viaStdin = exec(
            command = "pm install -r -d -S $size",
            stdin = { out -> Files.newInputStream(file.toPath()).use { it.copyTo(out, 1 shl 16) } },
            timeoutMs = 120_000,
        )
        if (viaStdin.ok) return@withContext viaStdin
        // Fallback for a shell whose pm does not take stdin: stage the APK in the app's external files
        // directory (readable by uid 2000) and install it by path.
        val staged = stageForShell(file)
        if (staged != null) {
            val viaPath = exec("pm install -r -d ${q(staged.absolutePath)}", timeoutMs = 120_000)
            staged.delete()
            if (viaPath.ok) return@withContext viaPath
        }
        viaStdin
    }

    /** Copies [file] to the app's external files directory, which the shell user can read. */
    private fun stageForShell(file: File): File? = runCatching {
        val dir = app.getExternalFilesDir("shizuku") ?: return null
        dir.mkdirs()
        val target = File(dir, "install.apk")
        file.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
        target
    }.getOrNull()

    // --- A2: app logcat ---------------------------------------------------------------------------

    override suspend fun appLog(packageName: String, lines: Int): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        val pid = exec("pidof ${q(packageName)}").stdout.trim().split(' ').firstOrNull { it.isNotBlank() }
            ?: return@withContext UiShellResult(
                ok = false,
                stdout = "$packageName sedang tidak berjalan, jadi belum ada log aplikasi.",
            )
        val log = exec("logcat -d -v time --pid=$pid -t ${lines.coerceIn(20, 2000)}")
        // The crash buffer is separate from the main log: a crash is the first thing one looks for here.
        val crash = exec("logcat -d -v time -b crash -t 80")
        val crashText = crash.stdout.lineSequence()
            .filter { it.contains(packageName) || it.contains("FATAL EXCEPTION") }
            .joinToString("\n")
            .trim()
        val out = buildString {
            append(log.stdout.trim())
            if (crashText.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("— crash —\n").append(crashText)
            }
        }
        UiShellResult(ok = log.ok, exitCode = log.exitCode, stdout = out, stderr = log.stderr)
    }

    // --- A3: smoke test ---------------------------------------------------------------------------

    override suspend fun smokeTest(packageName: String): UiSmokeResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiSmokeResult(message = NOT_READY)
        val resolved = exec("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${q(packageName)}")
        val component = resolved.stdout.lineSequence().map { it.trim() }.lastOrNull { it.contains("/") }
            ?: return@withContext UiSmokeResult(message = "Tidak menemukan activity peluncur untuk $packageName.")
        exec("am force-stop ${q(packageName)}")
        val startEpoch = System.currentTimeMillis() / 1000
        val start = exec("am start -W -n ${q(component)}")
        delay(3500)
        val pid = exec("pidof ${q(packageName)}").stdout.trim()
        val crashLog = exec("logcat -d -v epoch -b crash -t 200")
        val crashText = crashLog.stdout.lineSequence().filter { line ->
            val ts = line.substringBefore(' ').toDoubleOrNull() ?: 0.0
            ts >= startEpoch - 1 && (line.contains(packageName) || line.contains("FATAL EXCEPTION"))
        }.joinToString("\n").trim().ifEmpty { null }
        val shot = captureScreenshot()
        val launched = start.ok && pid.isNotEmpty()
        val crashed = crashText != null || (start.ok && pid.isEmpty())
        val message = when {
            crashed -> "Aplikasi berhenti setelah dibuka." + (crashText?.lineSequence()?.firstOrNull()?.let { " ($it)" } ?: "")
            launched -> "Aplikasi berjalan normal (pid $pid)."
            else -> "Gagal membuka aplikasi: ${start.output.ifBlank { "tidak ada respons" }}"
        }
        UiSmokeResult(
            launched = launched,
            crashed = crashed,
            message = message,
            crashText = crashText,
            screenshotPath = shot,
        )
    }

    private fun captureScreenshot(): String? = runCatching {
        val dir = app.getExternalFilesDir("shizuku") ?: return null
        dir.mkdirs()
        val target = File(dir, "smoke.png")
        target.delete()
        val r = exec("screencap -p ${q(target.absolutePath)}", timeoutMs = 15_000)
        if (r.ok && target.isFile && target.length() > 0) target.absolutePath else null
    }.getOrNull()

    // --- B2: permissions + battery ----------------------------------------------------------------

    override suspend fun permissions(packageName: String): List<UiAppPermission> = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext emptyList()
        val dump = exec("dumpsys package ${q(packageName)}").stdout
        parseRuntimePermissions(dump)
    }

    override suspend fun setPermission(packageName: String, permission: String, granted: Boolean): UiShellResult =
        withContext(Dispatchers.IO) {
            if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
            val verb = if (granted) "grant" else "revoke"
            exec("pm $verb ${q(packageName)} ${q(permission)}")
        }

    override suspend fun setAllRuntimePermissions(packageName: String, granted: Boolean): UiShellResult =
        withContext(Dispatchers.IO) {
            if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
            val perms = permissions(packageName)
            if (perms.isEmpty()) return@withContext UiShellResult(stderr = "Tidak ada izin runtime yang bisa diubah.")
            val verb = if (granted) "grant" else "revoke"
            val changed = ArrayList<String>()
            val failed = ArrayList<String>()
            for (p in perms) {
                if (p.granted == granted) continue
                val r = exec("pm $verb ${q(packageName)} ${q(p.name)}")
                if (r.ok) changed += p.name else failed += p.name
            }
            UiShellResult(
                ok = failed.isEmpty(),
                stdout = if (changed.isEmpty()) "Tidak ada perubahan." else "${changed.size} izin di${if (granted) "beri" else "cabut"}: " +
                    changed.joinToString(", ") { it.substringAfterLast('.') },
                stderr = if (failed.isEmpty()) "" else "Gagal: ${failed.joinToString(", ") { it.substringAfterLast('.') }}",
            )
        }

    override suspend fun isBatteryUnrestricted(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext false
        val out = exec("dumpsys deviceidle whitelist").stdout
        out.lineSequence().any { it.trim().endsWith(",$packageName,") || it.contains(",${packageName},") }
    }

    override suspend fun setBatteryUnrestricted(packageName: String, unrestricted: Boolean): UiShellResult =
        withContext(Dispatchers.IO) {
            if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
            val sign = if (unrestricted) "+" else "-"
            exec("cmd deviceidle whitelist $sign$packageName")
        }

    // --- B3: app data -----------------------------------------------------------------------------

    override suspend fun appDataList(packageName: String, path: String): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        exec("run-as ${q(packageName)} sh -c ${q("ls -la ${q(path)}")}")
    }

    override suspend fun appDataRead(packageName: String, path: String, maxBytes: Int): UiShellResult =
        withContext(Dispatchers.IO) {
            if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
            val r = exec("run-as ${q(packageName)} sh -c ${q("head -c $maxBytes ${q(path)}")}")
            if (!r.ok) r else r.copy(stdout = r.stdout.take(maxBytes))
        }

    override suspend fun clearAppData(packageName: String): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        exec("pm clear ${q(packageName)}")
    }

    // --- C1/C2: memory ----------------------------------------------------------------------------

    override suspend fun memory(packageName: String?): UiDeviceMemory = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiDeviceMemory()
        val meminfo = exec("cat /proc/meminfo").stdout
        val totalKb = Regex("MemTotal:\\s+(\\d+)").find(meminfo)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val availKb = Regex("MemAvailable:\\s+(\\d+)").find(meminfo)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val self = exec("dumpsys meminfo ${q(app.packageName)}").stdout
        val target = packageName?.takeIf { it.isNotBlank() && it != app.packageName }
        val targetOut = target?.let { exec("dumpsys meminfo ${q(it)}").stdout }
        UiDeviceMemory(
            totalRamMb = totalKb / 1024,
            availableRamMb = availKb / 1024,
            idePssMb = parseTotalPssKb(self)?.div(1024),
            appPssMb = targetOut?.let { parseTotalPssKb(it)?.div(1024) },
            appPackage = target,
        )
    }

    override suspend fun trimMemory(): UiMemoryTrim = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiMemoryTrim(0, 0, NOT_READY)
        val before = availableMb()
        val r = exec("am kill-all; pm trim-caches 999999999999; sync")
        val after = availableMb()
        UiMemoryTrim(beforeAvailableMb = before, afterAvailableMb = after, output = r.output.ifBlank { "Selesai." })
    }

    private fun availableMb(): Long {
        val text = exec("cat /proc/meminfo").stdout
        val kb = Regex("MemAvailable:\\s+(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return kb / 1024
    }

    // --- C4: thermal ------------------------------------------------------------------------------

    override suspend fun thermal(): UiThermal = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiThermal(raw = NOT_READY)
        val raw = exec("dumpsys thermalservice").stdout
        val status = Regex("Thermal Status:\\s*(\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val temps = Regex("mValue=([0-9.]+)").findAll(raw).mapNotNull { it.groupValues[1].toFloatOrNull() }.toList()
        UiThermal(
            status = thermalLabel(status),
            temperatureC = temps.maxOrNull(),
            raw = raw.trim().take(4000),
        )
    }

    private fun thermalLabel(status: Int?): String = when (status) {
        null -> "Tidak diketahui"
        0 -> "Normal"
        1 -> "Ringan"
        2 -> "Sedang"
        3 -> "Berat"
        4 -> "Kritis"
        5 -> "Darurat"
        else -> "Sangat darurat"
    }

    // --- C5: system settings ----------------------------------------------------------------------

    override suspend fun setAnimations(scale: Float): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        val v = if (scale == scale.toInt().toFloat()) scale.toInt().toString() else scale.toString()
        exec(
            "settings put global window_animation_scale $v; " +
                "settings put global transition_animation_scale $v; " +
                "settings put global animator_duration_scale $v; " +
                "settings get global animator_duration_scale",
        )
    }

    override suspend fun setStayAwake(on: Boolean): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        exec("svc power stayon ${if (on) "true" else "false"}")
    }

    // --- B1: shell --------------------------------------------------------------------------------

    override suspend fun shell(command: String, timeoutMs: Long): UiShellResult = withContext(Dispatchers.IO) {
        if (!status().usable) return@withContext UiShellResult(stderr = NOT_READY)
        exec(command, timeoutMs = timeoutMs)
    }

    // --- the process bridge -----------------------------------------------------------------------

    private fun service(): IShizukuService? = runCatching {
        val binder = Shizuku.getBinder() ?: return null
        if (!binder.pingBinder()) return null
        IShizukuService.Stub.asInterface(binder)
    }.getOrNull()

    /**
     * Runs [command] under `sh -c` as the shell user, feeding [stdin] (if any) to the process and
     * collecting stdout/stderr. A command still alive after [timeoutMs] is destroyed and marked timed out.
     */
    private fun exec(command: String, stdin: ((OutputStream) -> Unit)? = null, timeoutMs: Long = 20_000): UiShellResult {
        val svc = service() ?: return UiShellResult(stderr = "Shizuku tidak berjalan.")
        val remote: IRemoteProcess = runCatching {
            svc.newProcess(arrayOf("sh", "-c", command), null, null)
        }.getOrNull() ?: return UiShellResult(stderr = "Gagal menjalankan perintah: tidak ada proses dari Shizuku.")

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        var exit = -1
        var timedOut = false
        var outReader: Thread? = null
        var errReader: Thread? = null
        var writer: Thread? = null
        try {
            val inStream = ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)
            val errStream = ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)
            outReader = drain(inStream, out).also { it.start() }
            errReader = drain(errStream, err).also { it.start() }
            if (stdin != null) {
                val outStream = ParcelFileDescriptor.AutoCloseOutputStream(remote.outputStream)
                writer = Thread {
                    runCatching { outStream.use { stdin(it) } }
                }.also { it.start() }
            } else {
                // Close stdin so a command that reads it sees EOF instead of hanging.
                runCatching { ParcelFileDescriptor.AutoCloseOutputStream(remote.outputStream).close() }
            }
            val waiter = Thread { exit = runCatching { remote.waitFor() }.getOrDefault(-1) }.also { it.start() }
            waiter.join(timeoutMs)
            if (waiter.isAlive) {
                timedOut = true
                runCatching { remote.destroy() }
                waiter.join(1500)
            }
            writer?.join(3000)
            outReader.join(1500)
            errReader.join(1500)
        } catch (t: Throwable) {
            runCatching { remote.destroy() }
            return UiShellResult(stderr = t.message ?: t.javaClass.simpleName)
        }
        val stdout = out.toString(Charsets.UTF_8.name())
        val stderr = err.toString(Charsets.UTF_8.name())
        return UiShellResult(
            ok = !timedOut && exit == 0,
            exitCode = exit,
            stdout = stdout,
            stderr = if (timedOut) (stderr + "\nPerintah dihentikan setelah ${timeoutMs / 1000} dtk.").trim() else stderr,
            timedOut = timedOut,
        )
    }

    private fun drain(stream: InputStream, sink: ByteArrayOutputStream): Thread = Thread {
        runCatching {
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                synchronized(sink) { sink.write(buf, 0, n) }
            }
        }
        runCatching { stream.close() }
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE = 4321
        private const val NOT_READY = "Shizuku belum aktif atau izin belum diberikan. Buka Shizuku lalu beri izin."

        /** Single-quotes a string for `sh`. */
        internal fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

        /** The "TOTAL PSS" number (KB) from `dumpsys meminfo` output, either layout. */
        internal fun parseTotalPssKb(dump: String): Long? {
            Regex("TOTAL PSS:\\s*(\\d+)").find(dump)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
            Regex("(?m)^\\s*TOTAL\\s+(\\d+)\\s+\\d+").find(dump)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
            return null
        }

        /** The "runtime permissions:" block of `dumpsys package`: one entry per declared runtime permission. */
        internal fun parseRuntimePermissions(dump: String): List<UiAppPermission> {
            val lines = dump.lines()
            val start = lines.indexOfFirst { it.trim().startsWith("runtime permissions:") }
            val out = ArrayList<UiAppPermission>()
            if (start >= 0) {
                for (i in start + 1 until lines.size) {
                    val line = lines[i]
                    if (line.isBlank() || line.trimEnd().endsWith(":")) break
                    val m = Regex("^\\s+(android\\.permission\\.[A-Za-z0-9_]+):\\s*granted=(true|false)").find(line) ?: continue
                    out += UiAppPermission(m.groupValues[1], m.groupValues[2] == "true")
                }
            }
            return out
        }
    }
}
