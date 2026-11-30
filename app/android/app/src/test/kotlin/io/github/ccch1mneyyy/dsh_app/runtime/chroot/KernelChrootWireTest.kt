package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure protocol tests for [KernelChrootWire]. They need no Android runtime: argv bounds,
 * exit-frame framing, and the trusted-caller SELinux identity checks.
 */
class KernelChrootWireTest {
    @Test
    fun guestArgvMustStartWithEnvMinusI() {
        assertNull(KernelChrootWire.argvError(listOf("/usr/bin/env", "-i", "/bin/sh")))
        assertNull(KernelChrootWire.argvError(listOf("/usr/bin/env", "-i", "node", "--version")))
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS, KernelChrootWire.argvError(emptyList()))
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS, KernelChrootWire.argvError(listOf("/usr/bin/env", "-i")))
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS, KernelChrootWire.argvError(listOf("/bin/sh", "-i", "x")))
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS, KernelChrootWire.argvError(listOf("/usr/bin/env", "", "x")))
    }

    @Test
    fun guestArgvRejectsNulEmptyAndOversized() {
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS,
            KernelChrootWire.argvError(listOf("/usr/bin/env", "-i", "a\u0000b")))
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS,
            KernelChrootWire.argvError(listOf("/usr/bin/env", "-i", "")))
        val huge = "x".repeat(KernelChrootWire.MAX_ARG_BYTES + 1)
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS,
            KernelChrootWire.argvError(listOf("/usr/bin/env", "-i", huge)))
        val many = ArrayList<String>()
        many.add("/usr/bin/env")
        many.add("-i")
        repeat(KernelChrootWire.MAX_ARGS) { many.add("x") }
        assertEquals(KernelChrootWire.INVALID_ARGUMENTS, KernelChrootWire.argvError(many))
    }

    @Test
    fun exitFrameRoundTripsBigEndian() {
        for (code in listOf(0, 1, 2, 127, 128, 255, -1, 0x01020304)) {
            val frame = KernelChrootWire.encodeExit(code)
            assertEquals(KernelChrootWire.EXIT_FRAME_BYTES, frame.size)
            assertEquals(code, KernelChrootWire.decodeExit(frame))
        }
        val frame = KernelChrootWire.encodeExit(0x01020304)
        assertEquals(0x01, frame[0].toInt() and 0xff)
        assertEquals(0x02, frame[1].toInt() and 0xff)
        assertEquals(0x03, frame[2].toInt() and 0xff)
        assertEquals(0x04, frame[3].toInt() and 0xff)
    }

    @Test
    fun selinuxNormalizationStripsTrailingAndRejectsControl() {
        assertEquals("u:r:untrusted_app:s0", KernelChrootWire.normalizeSelinux("u:r:untrusted_app:s0\n"))
        assertEquals("u:r:untrusted_app:s0", KernelChrootWire.normalizeSelinux("u:r:untrusted_app:s0\u0000\r\n"))
        assertNull(KernelChrootWire.normalizeSelinux(""))
        assertNull(KernelChrootWire.normalizeSelinux("\n\r\u0000"))
        assertNull(KernelChrootWire.normalizeSelinux("u:r:untrusted_app\u0001:s0"))
        assertNull(KernelChrootWire.normalizeSelinux("u:r:untrusted_app\u007f:s0"))
    }

    @Test
    fun onlyRealAppSelinuxLabelsAreTrusted() {
        assertTrue(KernelChrootWire.isTrustedAppSelinux("u:r:untrusted_app:s0"))
        assertTrue(KernelChrootWire.isTrustedAppSelinux("u:r:untrusted_app_27:s0"))
        assertTrue(KernelChrootWire.isTrustedAppSelinux("u:r:untrusted_app:s0:c123,c256,c512,c768"))
        // Root / privileged domains are never accepted as the caller identity.
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:su:s0"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:magisk:s0"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:init:s0"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:root:s0"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:untrusted_app:s0x"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("u:r:untrusted_app"))
        assertFalse(KernelChrootWire.isTrustedAppSelinux("untrusted_app"))
        assertNotNull(KernelChrootWire.normalizeSelinux("u:r:untrusted_app_27:s0:c1,c2"))
    }
}
