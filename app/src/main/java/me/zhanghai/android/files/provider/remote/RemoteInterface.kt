/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.IBinder.DeathRecipient
import android.os.IInterface
import android.os.Looper
import android.os.RemoteException
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class RemoteInterface<T : IInterface>(
    // @Throws(RemoteFileSystemException::class)
    private val creator: () -> T
) {
    @Volatile
    private var value: T? = null

    private val lock = ReentrantLock()

    private val deathRecipient = WeakDeathRecipient(this)

    fun has(): Boolean = value != null

    @Throws(RemoteFileSystemException::class)
    fun get(): T {
        value?.let { return it }
        lockForLaunch()
        try {
            var value = value
            if (value == null) {
                value = creator()
                this.value = value
                try {
                    value.asBinder().linkToDeath(deathRecipient, 0)
                } catch (e: RemoteException) {
                    // RemoteException is thrown if remote has already died.
                    this.value = null
                    throw RemoteFileSystemException(e)
                }
            }
            return value
        } finally {
            lock.unlock()
        }
    }

    /**
     * Another thread may be starting the service, which can take many seconds. The screen does not
     * wait for all of them: Android offers to close an app that stops for five.
     */
    private fun lockForLaunch() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            lock.lock()
        } else if (!lock.tryLock(MAIN_THREAD_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            throw RemoteFileSystemException("The file service is still starting")
        }
    }

    private fun binderDied() {
        // Without the lock: this can be the main thread, and the new service may be starting.
        val dead = value ?: return
        value = null
        unlink(dead)
    }

    protected fun finalize() {
        // We have to do this or JavaBinder will complain about BinderProxy being destroyed
        // without unlinkToDeath() being called first.
        value?.let { unlink(it) }
        value = null
    }

    private fun unlink(value: T) {
        try {
            value.asBinder().unlinkToDeath(deathRecipient, 0)
        } catch (_: NoSuchElementException) {
            // It died before it was linked: nothing catches this here, and the app would close.
        }
    }

    // Avoid a strong reference to the BinderProxy so that it can be garbage collected.
    private class WeakDeathRecipient<T : IInterface>(
        remoteInterface: RemoteInterface<T>
    ) : DeathRecipient {
        private val weakRemoteInterface = WeakReference(remoteInterface)

        override fun binderDied() {
            weakRemoteInterface.get()?.binderDied()
        }
    }

    private companion object {
        const val MAIN_THREAD_WAIT_MILLIS = 3000L
    }
}
