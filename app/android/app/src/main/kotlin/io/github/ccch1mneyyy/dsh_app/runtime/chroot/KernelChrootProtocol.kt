package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import android.os.Bundle

/** Android Bundle helpers for the helper channel; every protocol decision lives in [KernelChrootWire]. */
internal object KernelChrootProtocol {
    fun failure(code: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putString("errorCode", code)
    }

    fun ok(): Bundle = Bundle().apply { putBoolean("ok", true) }
}
