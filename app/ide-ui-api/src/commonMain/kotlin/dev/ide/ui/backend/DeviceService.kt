package dev.ide.ui.backend

/**
 * Device-level tools that need elevated privileges — on Android, the Shizuku bridge (an adb shell, uid
 * 2000). The Device screen is built on this; on a host without Shizuku every call returns the default
 * "not available" value and [supported] stays false, so the screen says so instead of failing.
 *
 * Everything here is deliberately small and command-shaped: the implementation runs shell commands and
 * parses their text, so a new tool is one method and one parser rather than a new protocol.
 */
interface DeviceService {

    /** Whether this host can do device tools at all (Android with Shizuku installed). */
    val supported: Boolean get() = false

    /** The current Shizuku state. Cheap; safe to call from the UI thread. */
    fun status(): UiShizukuStatus = UiShizukuStatus()

    /** Show Shizuku's permission prompt (no-op when already granted or Shizuku is not running). */
    fun requestPermission() {}

    /** Run one shell command and capture its output. [timeoutMs] kills a command that hangs. */
    suspend fun shell(command: String, timeoutMs: Long = 20_000): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** Install an APK silently (`pm install -r`), the file fed through the command's stdin. */
    suspend fun installApk(apkPath: String): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** The recent logcat lines of [packageName], or a note explaining why there are none. */
    suspend fun appLog(packageName: String, lines: Int = 300): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** Launch [packageName], wait a few seconds, and report whether it stayed up. A screenshot is left in
     *  the app's external files directory when it did. */
    suspend fun smokeTest(packageName: String): UiSmokeResult = UiSmokeResult(message = NOT_AVAILABLE)

    /** The runtime permissions [packageName] declares, with whether each is currently granted. */
    suspend fun permissions(packageName: String): List<UiAppPermission> = emptyList()

    /** Grant or revoke one runtime permission of [packageName]. */
    suspend fun setPermission(packageName: String, permission: String, granted: Boolean): UiShellResult =
        UiShellResult(stderr = NOT_AVAILABLE)

    /** Grant or revoke every runtime permission [packageName] declares. */
    suspend fun setAllRuntimePermissions(packageName: String, granted: Boolean): UiShellResult =
        UiShellResult(stderr = NOT_AVAILABLE)

    /** Whether [packageName] is on the battery-optimisation allowlist (exempt from Doze). */
    suspend fun isBatteryUnrestricted(packageName: String): Boolean = false

    /** Add or remove [packageName] from the battery-optimisation allowlist. */
    suspend fun setBatteryUnrestricted(packageName: String, unrestricted: Boolean): UiShellResult =
        UiShellResult(stderr = NOT_AVAILABLE)

    /** List one directory inside [packageName]'s private data via `run-as` (debuggable builds only). */
    suspend fun appDataList(packageName: String, path: String = "."): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** Read a text file inside [packageName]'s private data via `run-as`. */
    suspend fun appDataRead(packageName: String, path: String, maxBytes: Int = 64_000): UiShellResult =
        UiShellResult(stderr = NOT_AVAILABLE)

    /** `pm clear` — wipe [packageName]'s data. */
    suspend fun clearAppData(packageName: String): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** RAM and PSS numbers from `/proc/meminfo` and `dumpsys meminfo`. [packageName] is the app under test. */
    suspend fun memory(packageName: String?): UiDeviceMemory = UiDeviceMemory()

    /** Kill background apps and trim caches; reports free RAM before and after. */
    suspend fun trimMemory(): UiMemoryTrim = UiMemoryTrim(0, 0, NOT_AVAILABLE)

    /** The thermal service's current status and the highest reported temperature. */
    suspend fun thermal(): UiThermal = UiThermal(raw = NOT_AVAILABLE)

    /** Set the three system animation scales (0 = off, 1 = normal). */
    suspend fun setAnimations(scale: Float): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    /** `svc power stayon` — keep the screen on while charging (useful during long builds). */
    suspend fun setStayAwake(on: Boolean): UiShellResult = UiShellResult(stderr = NOT_AVAILABLE)

    companion object {
        const val NOT_AVAILABLE = "Device tools are not available on this host."

        /** The stand-in for a host without Shizuku: every method keeps its default. */
        val Unsupported: DeviceService = object : DeviceService {}
    }
}

/** Shizuku's state, as the Device screen shows it. */
data class UiShizukuStatus(
    val installed: Boolean = false,
    val running: Boolean = false,
    val granted: Boolean = false,
    val version: String? = null,
) {
    /** Permission granted and the service alive: shell commands will work. */
    val usable: Boolean get() = running && granted
}

/** One shell command's outcome. */
data class UiShellResult(
    val ok: Boolean = false,
    val exitCode: Int = -1,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
) {
    /** stdout and stderr joined, trimmed — what the console shows. */
    val output: String
        get() = listOf(stdout.trim(), stderr.trim()).filter { it.isNotEmpty() }.joinToString("\n")
}

data class UiAppPermission(val name: String, val granted: Boolean)

data class UiDeviceMemory(
    val totalRamMb: Long = 0,
    val availableRamMb: Long = 0,
    val idePssMb: Long? = null,
    val appPssMb: Long? = null,
    val appPackage: String? = null,
)

data class UiMemoryTrim(val beforeAvailableMb: Long, val afterAvailableMb: Long, val output: String)

data class UiThermal(val status: String = "", val temperatureC: Float? = null, val raw: String = "")

data class UiSmokeResult(
    val launched: Boolean = false,
    val crashed: Boolean = false,
    val message: String = "",
    val crashText: String? = null,
    val screenshotPath: String? = null,
)
