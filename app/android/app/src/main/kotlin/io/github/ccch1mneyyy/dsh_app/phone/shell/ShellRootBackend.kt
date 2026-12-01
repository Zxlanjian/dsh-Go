package io.github.ccch1mneyyy.dsh_app.phone.shell

import android.content.Context
import java.io.IOException

/**
 * Direct root channel: `su -c` starts the same app_process shell server as self-ADB, but as
 * UID 0. The device must be rooted (Magisk / KernelSU / APatch); the root manager's own prompt
 * authorizes the child. This never retries su, never escalates beyond the manager's decision,
 * and the guest still runs the unchanged [ShellProtocol].
 */
internal class ShellRootBackend(private val context: Context, private val onChanged: () -> Unit) {
    private val guard = Any()
    @Volatile private var channel: ShellLink? = null

    fun status(): Map<String, Any?> = mapOf("connected" to (channel?.alive() == true))

    fun connect(wanted: () -> Boolean): ShellConnection {
        channel?.takeIf { it.alive() && wanted() }?.let { return ShellConnection(it) }
        if (!wanted()) return ShellConnection(errorCode = "cancelled")
        val info = context.applicationInfo
        val classpath = (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).joinToString(":")
        require(classpath.isNotBlank() && '\u0000' !in classpath)
        val quoted = "'" + classpath.replace("'", "'\\''") + "'"
        val command = "CLASSPATH=$quoted exec /system/bin/app_process /system/bin " +
            AndroidShellMain::class.java.name
        val process = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (_: Exception) {
            return ShellConnection(errorCode = "rootStartFailed")
        }
        val candidate = ShellLink.root(process)
        val verified = try { candidate.probe() } catch (_: IOException) { false }
        if (!verified) {
            candidate.close()
            return ShellConnection(errorCode = if (wanted()) "rootStartFailed" else "cancelled")
        }
        synchronized(guard) {
            if (!wanted()) { candidate.close(); return ShellConnection(errorCode = "cancelled") }
            channel = candidate
        }
        onChanged()
        return ShellConnection(candidate)
    }

    fun disconnect() {
        val current = synchronized(guard) { channel.also { channel = null } }
        current?.close()
        onChanged()
    }
}
