package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import rikka.shizuku.Shizuku

/**
 * App-side entry point for the kernel-chroot launch. It binds the Shizuku root UserService
 * ([KernelChrootService], real uid 0) of this app only, asks it to run the fixed in-package
 * helper with an already-approved guest argv, and returns a [java.lang.Process] whose stdio
 * are the helper's real pipes and whose exit code arrives on a dedicated status pipe.
 *
 * No `su` / phone-shell / rootd / shared directory is involved. Binding is on the main thread;
 * the returned Process owns the binding until it exits, then releases it. A binding generation
 * guards teardown so a late unbind never removes a newer service with the same tag.
 */
object KernelChrootHost {
    private val guard = Any()
    private val main = Handler(Looper.getMainLooper())
    private var current: Binding? = null
    private var generation = 0L

    private class Binding(val gen: Long, val wanted: () -> Boolean, val args: Shizuku.UserServiceArgs) {
        val latch = CountDownLatch(1)
        var valid = true
        var bound = false
        var binder: IBinder? = null
        lateinit var listener: ServiceConnection
        lateinit var link: KernelChrootLink
    }

    /**
     * Pure readiness probe: helper packaged, Shizuku installed/running/granted, and the manager
     * actually root (uid 0)? Never requests permission and never starts a service. Returns a
     * stable code, or null when [start] may proceed.
     */
    fun unavailable(context: Context): String? {
        val library = File(context.applicationInfo.nativeLibraryDir, KernelChrootWire.LIBRARY)
        if (!library.isFile) return KernelChrootWire.NOT_BUNDLED
        if (android.os.Build.VERSION.SDK_INT < 29) return "chrootApiTooOld"
        // The live Binder, not the manager app's display name/package, is authoritative for Sui too.
        if (!runCatching { Shizuku.getBinder()?.isBinderAlive == true }.getOrDefault(false))
            return KernelChrootWire.SERVICE_UNAVAILABLE
        if (!runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false))
            return KernelChrootWire.PERMISSION_REQUIRED
        return if (runCatching { Shizuku.getUid() }.getOrDefault(-1) == 0) null else KernelChrootWire.ROOT_REQUIRED
    }

    /**
     * Starts one helper launch off the main thread. Throws [IOException] with a stable code on
     * any permission, connection, or identity error (never replays). The returned Process owns
     * the binding until it exits.
     */
    fun start(context: Context, guestArgv: List<String>, stillWanted: () -> Boolean): Process {
        unavailable(context)?.let { throw IOException(it) }
        KernelChrootWire.argvError(guestArgv)?.let { throw IllegalArgumentException(it) }
        if (!stillWanted()) throw IOException(KernelChrootWire.CANCELLED)
        val binding = bind(context, stillWanted)
        var handedOff = false
        val received = ArrayList<ParcelFileDescriptor>(4)
        try {
            val probe = binding.link.call(Bundle().apply { putString("op", "probe") })
            if (!binding.link.probeAccept(probe)) throw IOException(KernelChrootWire.ROOT_REQUIRED)
            if (!stillWanted()) throw IOException(KernelChrootWire.CANCELLED)
            val owner = Binder()
            val request = Bundle().apply {
                putString("op", "start")
                putStringArrayList("argv", ArrayList(guestArgv))
                putBinder("owner", owner)
            }
            val reply = binding.link.call(request)
            if (!reply.getBoolean("ok", false)) {
                throw IOException(reply.getString("errorCode") ?: KernelChrootWire.HELPER_START_FAILED)
            }
            val handle = reply.getString("handle") ?: throw IOException(KernelChrootWire.HELPER_START_FAILED)
            fun take(key: String): ParcelFileDescriptor {
                @Suppress("DEPRECATION")
                val pfd = reply.getParcelable<ParcelFileDescriptor>(key)
                    ?: throw IOException(KernelChrootWire.HELPER_START_FAILED)
                received.add(pfd)
                return pfd
            }
            val stdout = take("stdout")
            val stderr = take("stderr")
            val stdin = take("stdin")
            val exit = take("exit")
            val process = KernelChrootProcess(binding.link, handle, stdout, stderr, stdin, exit, owner) {
                release(binding)
            }
            handedOff = true
            received.clear()
            if (!stillWanted()) {
                process.destroy()
                throw IOException(KernelChrootWire.CANCELLED)
            }
            return process
        } catch (error: Exception) {
            // Rollback: release every PFD that has not been handed to a live Process.
            if (!handedOff) for (pfd in received) runCatching { pfd.close() }
            throw if (error is IOException) error else IOException(KernelChrootWire.HELPER_START_FAILED)
        } finally {
            if (!handedOff) release(binding)
        }
    }

    private fun bind(context: Context, wanted: () -> Boolean): Binding {
        @Suppress("DEPRECATION")
        val serviceVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        val args = Shizuku.UserServiceArgs(ComponentName(context, KernelChrootService::class.java))
            .tag(KernelChrootWire.TAG)
            .processNameSuffix(KernelChrootWire.PROCESS_SUFFIX)
            .version(serviceVersion)
            .daemon(false)
        val binding = synchronized(guard) {
            if (!wanted()) throw IOException(KernelChrootWire.CANCELLED)
            if (current != null) throw IOException(KernelChrootWire.BUSY)
            Binding(++generation, wanted, args).also { current = it }
        }
        binding.listener = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                synchronized(guard) {
                    if (current !== binding || !binding.valid) return
                    binding.binder = binder
                    binding.latch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(guard) {
                    binding.valid = false
                    binding.latch.countDown()
                }
            }
        }
        val posted = main.post {
            var shouldBind = false
            synchronized(guard) {
                if (binding.valid && binding.wanted()) {
                    binding.bound = true
                    shouldBind = true
                } else {
                    binding.latch.countDown()
                }
            }
            if (shouldBind) {
                runCatching { Shizuku.bindUserService(binding.args, binding.listener) }
                    .onFailure { binding.latch.countDown() }
            }
        }
        if (!posted) {
            abandon(binding)
            throw IOException(KernelChrootWire.SERVICE_UNAVAILABLE)
        }
        val connected = try {
            binding.latch.await(KernelChrootWire.BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            abandon(binding)
            throw IOException(KernelChrootWire.CANCELLED)
        }
        if (!connected) {
            abandon(binding)
            throw IOException(KernelChrootWire.SERVICE_UNAVAILABLE)
        }
        val binder = synchronized(guard) { if (binding.valid) binding.binder else null }
        if (binder == null) {
            abandon(binding)
            throw IOException(if (!wanted()) KernelChrootWire.CANCELLED else KernelChrootWire.SERVICE_UNAVAILABLE)
        }
        binding.link = KernelChrootLink(IKernelChroot.remote(binder), binder)
        return binding
    }

    /** Clear the slot only after the main-thread unbind runs, so an old tag never removes a new one. */
    private fun release(binding: Binding) {
        synchronized(guard) { binding.valid = false }
        runCatching { binding.link.close() }
        val posted = main.post {
            runCatching { Shizuku.unbindUserService(binding.args, binding.listener, false) }
            runCatching { Shizuku.unbindUserService(binding.args, binding.listener, true) }
            synchronized(guard) { if (current === binding) current = null }
        }
        if (!posted) synchronized(guard) { if (current === binding) current = null }
    }

    private fun abandon(binding: Binding) {
        val bound = synchronized(guard) {
            binding.valid = false
            binding.latch.countDown()
            binding.bound
        }
        if (!bound) {
            synchronized(guard) { if (current === binding) current = null }
            return
        }
        val posted = main.post {
            runCatching { Shizuku.unbindUserService(binding.args, binding.listener, false) }
            runCatching { Shizuku.unbindUserService(binding.args, binding.listener, true) }
            synchronized(guard) { if (current === binding) current = null }
        }
        if (!posted) synchronized(guard) { if (current === binding) current = null }
    }
}

/**
 * Serialized, bounded RPC to the UserService Binder. A timed-out or dead exchange retires the
 * link; its late response can never become a later reply. No polling: exit is delivered on a
 * dedicated PFD (see [KernelChrootProcess]).
 */
internal class KernelChrootLink(private val remote: IKernelChroot, private val binder: IBinder) {
    private val closed = AtomicBoolean(false)
    private val serial = Any()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dsh-chroot-rpc").apply { isDaemon = true }
    }
    @Volatile private var instance: String? = null
    @Volatile var uid: Int = -1
        private set

    fun probeAccept(probe: Bundle): Boolean {
        val actualUid = probe.getInt("uid", -1)
        val peer = probe.getString("instance") ?: return false
        if (!probe.getBoolean("ok", false)) return false
        if (probe.getString("revision") != KernelChrootWire.REVISION) return false
        if (actualUid != 0 || peer.isBlank()) return false
        uid = actualUid
        instance = peer
        return true
    }

    fun call(request: Bundle): Bundle = synchronized(serial) {
        if (!alive()) throw IOException(KernelChrootWire.TRANSPORT_LOST)
        val body = Bundle(request)
        body.putString("revision", KernelChrootWire.REVISION)
        instance?.let { body.putString("instance", it) }
        val future = worker.submit<Bundle> { remote.execute(body) }
        try {
            future.get(KernelChrootWire.RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            future.cancel(true)
            close()
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw IOException(KernelChrootWire.TRANSPORT_LOST)
        }
    }

    fun alive(): Boolean = !closed.get() && binder.isBinderAlive

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.shutdownNow()
    }
}
