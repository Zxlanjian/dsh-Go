package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeWakeLockPolicyTest {
    @Test fun defaultKeepsTheRunningServiceAwake() {
        assertTrue(RuntimeWakeLockPolicy.shouldHold(installing = false, running = true, starting = false, allowCpuSleep = false))
    }

    @Test fun optInKeepsInstallAndStartupAwakeButReleasesWhenReady() {
        assertTrue(RuntimeWakeLockPolicy.shouldHold(installing = true, running = false, starting = false, allowCpuSleep = true))
        assertTrue(RuntimeWakeLockPolicy.shouldHold(installing = false, running = true, starting = true, allowCpuSleep = true))
        assertFalse(RuntimeWakeLockPolicy.shouldHold(installing = false, running = true, starting = false, allowCpuSleep = true))
    }

    @Test fun stoppedServiceNeverHoldsTheRuntimeLock() {
        for (allowCpuSleep in listOf(true, false)) {
            assertFalse(RuntimeWakeLockPolicy.shouldHold(installing = false, running = false, starting = true, allowCpuSleep = allowCpuSleep))
        }
    }
}
