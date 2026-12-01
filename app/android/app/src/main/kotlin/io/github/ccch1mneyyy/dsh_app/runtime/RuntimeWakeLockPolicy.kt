package io.github.ccch1mneyyy.dsh_app.runtime

/** Keep the old runtime policy unless the user opts in; always protect install and startup. */
internal object RuntimeWakeLockPolicy {
    fun shouldHold(installing: Boolean, running: Boolean, starting: Boolean, allowCpuSleep: Boolean): Boolean =
        installing || (running && (starting || !allowCpuSleep))
}
