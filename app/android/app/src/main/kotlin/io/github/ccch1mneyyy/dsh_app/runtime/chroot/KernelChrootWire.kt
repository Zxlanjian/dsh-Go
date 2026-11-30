package io.github.ccch1mneyyy.dsh_app.runtime.chroot

/**
 * Pure protocol logic: no Android types, so it is unit-testable on the JVM. It carries the
 * fixed bound/identity checks and the exit-code framing used by the helper channel. The
 * Android layer ([KernelChrootProtocol], service, host) delegates here for decisions.
 */
object KernelChrootWire {
    const val REVISION = "dsh.kernel-chroot.v1"
    const val TAG = "dsh.kernel-chroot"
    const val PROCESS_SUFFIX = "chroot"

    /** The only program the UserService runs: a fixed, in-package, ABI-matching entry. */
    const val LIBRARY = "libdshchroot.so"

    const val RPC_TIMEOUT_MS = 15_000L
    const val BIND_TIMEOUT_MS = 15_000L
    const val GRACE_KILL_MS = 2_000L
    const val PUMP_JOIN_MS = 2_000L

    /** A fixed 4-byte big-endian exit frame on the dedicated status pipe; EOF = transport lost. */
    const val EXIT_FRAME_BYTES = 4

    const val MAX_ARGS = 2_048
    const val MAX_ARG_BYTES = 16 * 1024
    const val MAX_TOTAL_BYTES = 512 * 1024

    // Stable codes; the caller presents them, this layer never localizes.
    const val NOT_BUNDLED = "chrootNotBundled"
    const val SERVICE_UNAVAILABLE = "chrootServiceUnavailable"
    const val PERMISSION_REQUIRED = "chrootPermissionRequired"
    const val ROOT_REQUIRED = "chrootRootRequired"
    const val CONTEXT_UNAVAILABLE = "chrootCallerContextUnavailable"
    const val IDENTITY_CHANGED = "chrootIdentityChanged"
    const val PROTOCOL_MISMATCH = "chrootProtocolMismatch"
    const val INVALID_ARGUMENTS = "chrootInvalidArguments"
    const val BUSY = "chrootBusy"
    const val HELPER_START_FAILED = "chrootHelperStartFailed"
    const val TRANSPORT_LOST = "chrootTransportLost"
    const val JOB_NOT_FOUND = "chrootJobNotFound"
    const val CANCELLED = "chrootCancelled"

    /** Only the app domain is a trusted caller identity; any root/su/magisk label is rejected. */
    private val APP_SELINUX = Regex("^u:r:untrusted_app(?:_[0-9]+)?:s0(:[^\\s]*)?$")

    /** Guest argv must already be `env -i <command…>` and stay within fixed bounds. */
    fun argvError(argv: List<String>): String? {
        if (argv.size < 3) return INVALID_ARGUMENTS
        if (argv[0] != "/usr/bin/env" || argv[1] != "-i") return INVALID_ARGUMENTS
        if (argv.size > MAX_ARGS) return INVALID_ARGUMENTS
        var total = 0
        for (arg in argv) {
            if (arg.isEmpty() || arg.indexOf('\u0000') >= 0) return INVALID_ARGUMENTS
            val bytes = arg.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_ARG_BYTES) return INVALID_ARGUMENTS
            total += bytes
            if (total > MAX_TOTAL_BYTES) return INVALID_ARGUMENTS
        }
        return null
    }

    /** Strip the trailing NUL/CR/LF a `/proc` read adds, then reject any control character. */
    fun normalizeSelinux(raw: String): String? {
        val trimmed = raw.trimEnd('\u0000', '\n', '\r')
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7f }) return null
        return trimmed
    }

    /** A real app label (`u:r:untrusted_app…:s0…`), never a root/su/magisk domain. */
    fun isTrustedAppSelinux(context: String): Boolean = APP_SELINUX.matches(context)

    fun encodeExit(code: Int): ByteArray = byteArrayOf(
        (code ushr 24).toByte(), (code ushr 16).toByte(), (code ushr 8).toByte(), code.toByte(),
    )

    fun decodeExit(frame: ByteArray, offset: Int = 0): Int =
        ((frame[offset].toInt() and 0xff) shl 24) or
            ((frame[offset + 1].toInt() and 0xff) shl 16) or
            ((frame[offset + 2].toInt() and 0xff) shl 8) or
            (frame[offset + 3].toInt() and 0xff)
}
