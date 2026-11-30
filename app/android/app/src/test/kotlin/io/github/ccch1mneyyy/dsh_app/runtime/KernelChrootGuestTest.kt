package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class KernelChrootGuestTest {
    @Test fun kernelLauncherReceivesOnlyGuestArgv() {
        val guest = listOf("/usr/bin/env", "-i", "HOME=/root", DshProcess.GUEST_ENV, "/bin/sh", "-c", "exec /usr/local/bin/dsh web")
        // Spaces are significant; the manifest's fixed command remains one argv element.
        val template = listOf("{NATIVE_LIB_DIR}/libproot.so", "--rootfs={ROOTFS}", "-b", "/storage") + guest
        assertEquals(guest, DshProcess.kernelGuestTemplate(template))
        for (invalid in listOf(emptyList(), listOf("/usr/bin/env", "/bin/bash"), listOf("/usr/bin/env", "-i", "/bin/bash"))) {
            assertThrows(IllegalArgumentException::class.java) { DshProcess.kernelGuestTemplate(invalid) }
        }
    }

    @Test fun kernelGuestBriefingIsReversibleAndDoesNotAdvertiseHostRootOrStorage() {
        val root = Files.createTempDirectory("kernel-chroot-home").toFile()
        try {
            val file = File(root, "root/.dsh/AGENTS.md")
            for (locale in listOf("en", "zh-CN")) {
                GuestSetup.writeAgentsMd(root, true, nativeLocale = locale)
                val before = file.readBytes()
                GuestSetup.writeAgentsMd(root, true, nativeLocale = locale, chrootEngine = true)
                val kernel = file.readText()
                assertTrue("chroot" in kernel && "UID" in kernel)
                assertFalse("apt-get install -y" in kernel)
                assertFalse("/sdcard/Download/DSH-Go/" in kernel)
                GuestSetup.writeAgentsMd(root, true, nativeLocale = locale)
                assertArrayEquals(before, file.readBytes())
            }
        } finally { root.deleteRecursively() }
    }
}
