package io.github.ccch1mneyyy.dsh_app.runtime.chroot

import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.io.IOException

/**
 * Minimal Bundle request/response Binder for the kernel-chroot helper channel. It is
 * separate from the phone-shell and virtual-display Binders; the reply can also carry
 * [android.os.ParcelFileDescriptor]s (the helper's stdio and exit pipes) back to the app.
 */
interface IKernelChroot : IInterface {
    fun execute(request: Bundle): Bundle

    companion object {
        const val DESCRIPTOR = "io.github.ccch1mneyyy.dsh_app.runtime.chroot.IKernelChroot"

        /** Shizuku API 13.1.5 UserService reserved destroy transaction (also used by Sui). */
        const val DESTROY_TRANSACTION = 16777115

        fun remote(binder: IBinder): IKernelChroot = object : IKernelChroot {
            override fun asBinder(): IBinder = binder

            override fun execute(request: Bundle): Bundle {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeBundle(request)
                    if (!binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)) {
                        throw IOException(KernelChrootWire.PROTOCOL_MISMATCH)
                    }
                    reply.readException()
                    return reply.readBundle(javaClass.classLoader)
                        ?: throw IOException(KernelChrootWire.PROTOCOL_MISMATCH)
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
        }
    }
}
