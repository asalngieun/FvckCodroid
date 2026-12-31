package dev.ide.android

/**
 * Formerly held activity launches behind a full-screen ad (the install confirmation and the launch of the
 * just-built app after a Run). Ads are gone from this build, so nothing is ever held: every action runs
 * immediately, on the main thread, exactly as before but without the gate.
 *
 * Kept as a no-op so the call sites ([ApkInstallerImpl], [dev.ide.android.daemon.RemoteBuildRunner]) stay
 * untouched: an install/run in `:build` is forwarded to the UI process, and both still call [runWhenClear].
 */
object FullScreenAdGate {
    /** No ads exist; kept for call-site compatibility. */
    fun adShown() = Unit

    /** No ads exist; kept for call-site compatibility. */
    fun adClosed() = Unit

    /** Run [action] now. */
    fun runWhenClear(action: () -> Unit) = action()
}
