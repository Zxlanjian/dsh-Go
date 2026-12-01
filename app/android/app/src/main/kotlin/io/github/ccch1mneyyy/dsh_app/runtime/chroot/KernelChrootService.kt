package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.system.exitProcess

/**
 * The Shizuku root UserService (real uid 0) that runs exactly one fixed in-package helper,
 * `libdshchroot.so`, per launch. It never runs a shell, never trusts client-supplied paths,
 * uids or environment, and never uses `su` / phone-shell / rootd / shared directories.
 *
 * Every path and identity is derived here from the package context Shizuku hands in:
 *  - library = <context nativeLibraryDir>/libdshchroot.so
 *  - dataDir = <context ApplicationInfo.dataDir>
 *  - appUid  = <context ApplicationInfo.uid>  (uid the helper permanently drops to)
 *  - selinux = /proc/<caller pid>/attr/current of the real caller, validated as an app label
 * Only this app's uid may call it; the check runs before any caller-supplied Bundle is read.
 */
@androidx.annotation.Keep
class KernelChrootService(context: Context) : Binder(), IKernelChroot {
    // Shizuku may hand a package context whose applicationContext is null; use it directly.
    private val appUid = context.applicationInfo.uid
    private val host = KernelChrootServiceHost(context)

    init {
        attachInterface(this, IKernelChroot.DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    override fun execute(request: Bundle): Bundle = host.handle(request, Binder.getCallingPid())

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IKernelChroot.DESTROY_TRANSACTION) {
            // Official UserService lifecycle stop, not a command receipt: reap the tree, then exit.
            val caller = Binder.getCallingUid()
            if (caller != appUid && caller != Process.myUid()) throw SecurityException(KernelChrootWire.IDENTITY_CHANGED)
            data.enforceInterface(IKernelChroot.DESCRIPTOR)
            host.destroy()
            exitProcess(0)
        }
        if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
        // Identity is checked on the original Binder thread BEFORE reading any caller Bundle.
        if (Binder.getCallingUid() != appUid) throw SecurityException(KernelChrootWire.IDENTITY_CHANGED)
        data.enforceInterface(IKernelChroot.DESCRIPTOR)
        val request = data.readBundle(javaClass.classLoader) ?: Bundle()
        val result = try {
            host.handle(request, Binder.getCallingPid())
        } catch (error: Exception) {
            reply?.writeException(error)
            return true
        }
        try {
            reply?.writeNoException()
            reply?.writeBundle(result)
        } finally {
            // The Parcel owns any copies it took; always close our originals.
            closeTransferred(result)
        }
        return true
    }

    private fun closeTransferred(result: Bundle) {
        @Suppress("DEPRECATION")
        for (key in TRANSFER_KEYS) {
            val pfd = result.getParcelable<ParcelFileDescriptor>(key) ?: continue
            runCatching { pfd.close() }
        }
    }

    private companion object {
        val TRANSFER_KEYS = arrayOf("stdout", "stderr", "stdin", "exit")
    }
}

/**
 * Service-process side of one launch. It reserves the single launch slot atomically before
 * spawning, owns the root child and the app-facing pipes, and reports the exit code over a
 * dedicated status pipe (no Binder polling). No argv, environment or guest output is logged.
 */
internal class KernelChrootServiceHost(private val context: Context) {
    private val guard = Any()
    private val libraryPath = File(context.applicationInfo.nativeLibraryDir, KernelChrootWire.LIBRARY).absolutePath
    // Some Android versions alias /data/user/0. Resolve only the OS-owned parent;
    // the helper opens the package directory and everything below it with O_NOFOLLOW.
    private val dataDir = File(context.applicationInfo.dataDir).let { dir ->
        File(requireNotNull(dir.parentFile).canonicalFile, dir.name).absolutePath
    }
    private val appUid = context.applicationInfo.uid
    private val instance = UUID.randomUUID().toString()

    private class Job(val handle: String) {
        @Volatile var child: java.lang.Process? = null
        @Volatile var finished = false
        @Volatile var exitCode: Int? = null
        @Volatile var error: String? = null
        var owner: IBinder? = null
        var deathRecipient: IBinder.DeathRecipient? = null
        var outPump: Thread? = null
        var errPump: Thread? = null
    }

    private var job: Job? = null
    @Volatile private var closed = false

    fun handle(request: Bundle, callerPid: Int): Bundle {
        if (request.getString("revision") != KernelChrootWire.REVISION) {
            return KernelChrootProtocol.failure(KernelChrootWire.PROTOCOL_MISMATCH)
        }
        val op = request.getString("op") ?: return KernelChrootProtocol.failure(KernelChrootWire.INVALID_ARGUMENTS)
        if (op == "probe") {
            return Bundle().apply {
                putBoolean("ok", true)
                putString("revision", KernelChrootWire.REVISION)
                putString("instance", instance)
                putInt("uid", Process.myUid())
            }
        }
        if (request.getString("instance") != instance) {
            return KernelChrootProtocol.failure(KernelChrootWire.IDENTITY_CHANGED)
        }
        return when (op) {
            "start" -> start(request, callerPid)
            "stop" -> stop(request.getString("handle").orEmpty())
            "kill" -> kill(request.getString("handle").orEmpty())
            else -> KernelChrootProtocol.failure(KernelChrootWire.INVALID_ARGUMENTS)
        }
    }

    private fun start(request: Bundle, callerPid: Int): Bundle {
        if (Process.myUid() != 0) return KernelChrootProtocol.failure(KernelChrootWire.ROOT_REQUIRED)
        if (!File(libraryPath).isFile) return KernelChrootProtocol.failure(KernelChrootWire.NOT_BUNDLED)
        @Suppress("DEPRECATION")
        val rawArgv = request.getStringArrayList("argv")
            ?: return KernelChrootProtocol.failure(KernelChrootWire.INVALID_ARGUMENTS)
        val guestArgv = rawArgv.toList()
        KernelChrootWire.argvError(guestArgv)?.let { return KernelChrootProtocol.failure(it) }
        // Trusted identity, all derived from the real caller, never from the request:
        if (readPidUid(callerPid) != appUid) return KernelChrootProtocol.failure(KernelChrootWire.IDENTITY_CHANGED)
        val callerSelinux = readTrustedSelinux(callerPid)
            ?: return KernelChrootProtocol.failure(KernelChrootWire.CONTEXT_UNAVAILABLE)
        val owner = request.getBinder("owner")
            ?: return KernelChrootProtocol.failure(KernelChrootWire.INVALID_ARGUMENTS)

        val newJob = Job(UUID.randomUUID().toString())
        synchronized(guard) {
            if (closed) return KernelChrootProtocol.failure(KernelChrootWire.SERVICE_UNAVAILABLE)
            val existing = job
            if (existing != null && !existing.finished) return KernelChrootProtocol.failure(KernelChrootWire.BUSY)
            job = newJob // reserve the single slot before any spawn so destroy can see it
        }

        val created = ArrayList<Array<ParcelFileDescriptor>>(4)
        try {
            val out = ParcelFileDescriptor.createPipe().also { created.add(it) }
            val err = ParcelFileDescriptor.createPipe().also { created.add(it) }
            val life = ParcelFileDescriptor.createPipe().also { created.add(it) }
            val exit = ParcelFileDescriptor.createPipe().also { created.add(it) }
            synchronized(guard) { if (closed || job !== newJob) throw Reject(KernelChrootWire.CANCELLED) }

            val helperArgv = ArrayList<String>(4 + guestArgv.size)
            helperArgv.add(libraryPath)
            helperArgv.add(dataDir)
            helperArgv.add(appUid.toString())
            helperArgv.add(callerSelinux)
            helperArgv.addAll(guestArgv)
            // Fixed absolute entry; host environment cleared entirely (no PATH / LD_* / guests').
            val child = ProcessBuilder(helperArgv).apply { environment().clear() }.start()
            newJob.child = child

            val recipient = IBinder.DeathRecipient { forceKill(newJob, KernelChrootWire.CANCELLED) }
            try {
                owner.linkToDeath(recipient, 0)
            } catch (_: Exception) {
                throw Reject(KernelChrootWire.CANCELLED) // owner already gone: stop, do not start
            }
            newJob.owner = owner
            newJob.deathRecipient = recipient

            synchronized(guard) { if (closed || job !== newJob) throw Reject(KernelChrootWire.CANCELLED) }
            newJob.outPump = pump(child.inputStream, out[1], "out")
            newJob.errPump = pump(child.errorStream, err[1], "err")
            startLifetime(newJob, life[0], child)
            startSupervisor(newJob, child, exit[1])

            return Bundle().apply {
                putBoolean("ok", true)
                putString("handle", newJob.handle)
                putInt("uid", Process.myUid())
                putParcelable("stdout", out[0])
                putParcelable("stderr", err[0])
                putParcelable("stdin", life[1])
                putParcelable("exit", exit[0])
            }
        } catch (error: Exception) {
            // Rollback: release the slot, the child and every pipe end we created.
            synchronized(guard) { if (job === newJob) job = null }
            runCatching { newJob.child?.outputStream?.close() }
            runCatching { newJob.child?.destroyForcibly() }
            unlinkOwner(newJob)
            for (pipe in created) closeAll(pipe)
            val code = (error as? Reject)?.code ?: KernelChrootWire.HELPER_START_FAILED
            return KernelChrootProtocol.failure(code)
        }
    }

    private fun stop(handle: String): Bundle {
        val target = synchronized(guard) { job?.takeIf { it.handle == handle } }
        if (target != null) {
            if (target.error == null) target.error = KernelChrootWire.CANCELLED
            // Closing the helper's stdin end (fd0) requests teardown of its owned process group.
            runCatching { target.child?.outputStream?.close() }
            graceKill(target)
        }
        return KernelChrootProtocol.ok()
    }

    private fun kill(handle: String): Bundle {
        val target = synchronized(guard) { job?.takeIf { it.handle == handle } }
        if (target != null) forceKill(target, KernelChrootWire.CANCELLED)
        return KernelChrootProtocol.ok()
    }

    private fun forceKill(target: Job, reason: String) {
        if (target.error == null) target.error = reason
        runCatching { target.child?.outputStream?.close() }
        runCatching { target.child?.destroyForcibly() }
    }

    private fun graceKill(target: Job) {
        if (target.finished) return
        Thread({
            try {
                Thread.sleep(KernelChrootWire.GRACE_KILL_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!target.finished) runCatching { target.child?.destroyForcibly() }
        }, "dsh-chroot-grace").apply { isDaemon = true; start() }
    }

    private fun pump(input: InputStream, write: ParcelFileDescriptor, tag: String): Thread {
        val output = ParcelFileDescriptor.AutoCloseOutputStream(write)
        return Thread({
            try {
                input.copyTo(output)
            } catch (_: Exception) {
                // Child exit or cancellation closes these pipes; expected.
            } finally {
                runCatching { output.close() }
                runCatching { input.close() }
            }
        }, "dsh-chroot-$tag").apply { isDaemon = true; start() }
    }

    private fun startLifetime(target: Job, read: ParcelFileDescriptor, child: java.lang.Process) {
        val input = ParcelFileDescriptor.AutoCloseInputStream(read)
        Thread({
            val buffer = ByteArray(512)
            try {
                // Supervisor lifetime only: NOT guest stdin (guest stdin is /dev/null in the helper).
                while (input.read(buffer) >= 0) { /* discard */ }
            } catch (_: Exception) {
            } finally {
                runCatching { input.close() }
                runCatching { child.outputStream.close() } // EOF: request process-group teardown
                graceKill(target)
            }
        }, "dsh-chroot-life").apply { isDaemon = true; start() }
    }

    private fun startSupervisor(target: Job, child: java.lang.Process, exitWrite: ParcelFileDescriptor) {
        val output = ParcelFileDescriptor.AutoCloseOutputStream(exitWrite)
        Thread({
            val code = try {
                child.waitFor()
            } catch (_: InterruptedException) {
                -1
            }
            // Let the stdout/stderr pumps drain the remaining child output first, so the app
            // read ends reach EOF with all data already in their pipe before we report exit.
            runCatching { target.outPump?.join(KernelChrootWire.PUMP_JOIN_MS) }
            runCatching { target.errPump?.join(KernelChrootWire.PUMP_JOIN_MS) }
            runCatching { output.write(KernelChrootWire.encodeExit(code)); output.flush() }
            runCatching { output.close() } // EOF for the app's exit reader
            target.exitCode = code
            target.finished = true
            unlinkOwner(target)
        }, "dsh-chroot-super").apply { isDaemon = true; start() }
    }

    private fun unlinkOwner(target: Job) {
        val owner = target.owner ?: return
        val recipient = target.deathRecipient ?: return
        runCatching { owner.unlinkToDeath(recipient, 0) }
        target.owner = null
        target.deathRecipient = null
    }

    private fun readPidUid(pid: Int): Int? = try {
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("Uid:") }
                ?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
        }
    } catch (_: Exception) {
        null
    }

    private fun readTrustedSelinux(pid: Int): String? {
        val raw = try {
            File("/proc/$pid/attr/current").readText()
        } catch (_: Exception) {
            return null
        }
        val normalized = KernelChrootWire.normalizeSelinux(raw) ?: return null
        return if (KernelChrootWire.isTrustedAppSelinux(normalized)) normalized else null
    }

    private fun closeAll(pipe: Array<ParcelFileDescriptor>) {
        for (pfd in pipe) runCatching { pfd.close() }
    }

    fun destroy() {
        closed = true
        val target = synchronized(guard) { job }
        if (target != null) forceKill(target, KernelChrootWire.CANCELLED)
    }

    private class Reject(val code: String) : Exception(code)
}
