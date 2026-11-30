package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [java.lang.Process] for one helper launch. The helper's stdout/stderr are real pipes carried
 * over Binder; the output stream is supervisor lifetime only (writing is ignored, closing ends
 * the helper's PID namespace and reaps the tree). The real exit code arrives on a dedicated
 * status pipe: a blocking 4-byte read with EOF meaning transport lost, so there is no polling.
 * On exit the Shizuku binding is released. waitFor propagates [InterruptedException].
 */
internal class KernelChrootProcess(
    private val link: KernelChrootLink,
    private val handle: String,
    stdout: ParcelFileDescriptor,
    stderr: ParcelFileDescriptor,
    stdin: ParcelFileDescriptor,
    exit: ParcelFileDescriptor,
    @Suppress("unused") private val owner: IBinder,
    private val release: () -> Unit,
) : Process() {
    private val stdoutStream = ParcelFileDescriptor.AutoCloseInputStream(stdout)
    private val stderrStream = ParcelFileDescriptor.AutoCloseInputStream(stderr)
    private val stdinStream = LifetimeStdin(stdin)
    private val exitStream = ParcelFileDescriptor.AutoCloseInputStream(exit)
    private val exitLatch = CountDownLatch(1)
    private val stateLock = Any()
    @Volatile private var exitCode = -1
    @Volatile private var finished = false
    private val released = AtomicBoolean(false)

    init {
        Thread({ awaitExit() }, "dsh-chroot-wait").apply { isDaemon = true }.start()
    }

    override fun getOutputStream(): OutputStream = stdinStream

    override fun getInputStream(): InputStream = stdoutStream

    override fun getErrorStream(): InputStream = stderrStream

    @Throws(InterruptedException::class)
    override fun waitFor(): Int {
        exitLatch.await()
        return exitCode
    }

    @Throws(InterruptedException::class)
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exitLatch.await(timeout, unit)

    override fun exitValue(): Int {
        if (!finished) throw IllegalThreadStateException("process has not exited")
        return exitCode
    }

    override fun isAlive(): Boolean = !finished

    override fun destroy() {
        // Closing our supervisor-lifetime stdin end exits the helper's PID namespace (reaps tree).
        runCatching { stdinStream.close() }
        runCatching { link.call(Bundle().apply { putString("op", "stop"); putString("handle", handle) }) }
    }

    override fun destroyForcibly(): Process {
        runCatching { stdinStream.close() }
        runCatching { link.call(Bundle().apply { putString("op", "kill"); putString("handle", handle) }) }
        return this
    }

    override fun toString(): String = "KernelChrootProcess[$handle]"

    /** Blocking read of the exit frame: a full frame is the code, EOF is transport loss (-1). */
    private fun awaitExit() {
        var code = -1
        try {
            val frame = ByteArray(KernelChrootWire.EXIT_FRAME_BYTES)
            var read = 0
            while (read < frame.size) {
                val n = exitStream.read(frame, read, frame.size - read)
                if (n < 0) break
                read += n
            }
            if (read == frame.size) code = KernelChrootWire.decodeExit(frame)
        } catch (_: Exception) {
            // Transport lost; report an exit so waiters never hang.
        } finally {
            runCatching { exitStream.close() }
            // Release our supervisor-lifetime write end now that the helper has exited.
            runCatching { stdinStream.close() }
            finish(code)
            releaseOnce()
        }
    }

    private fun finish(code: Int) {
        synchronized(stateLock) {
            if (!finished) {
                exitCode = code
                finished = true
                exitLatch.countDown()
            }
        }
    }

    private fun releaseOnce() {
        if (released.compareAndSet(false, true)) runCatching { release() }
    }

    /** Supervisor lifetime only: writes are discarded, close() ends the helper PID namespace. */
    private class LifetimeStdin(pfd: ParcelFileDescriptor) : OutputStream() {
        private val sink = ParcelFileDescriptor.AutoCloseOutputStream(pfd)

        override fun write(b: Int) { /* guest stdin is /dev/null inside the helper */ }

        override fun write(b: ByteArray, off: Int, len: Int) { /* discarded */ }

        override fun flush() {}

        override fun close() {
            runCatching { sink.close() }
        }
    }
}
