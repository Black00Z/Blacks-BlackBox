package com.onebitmonochrome.blacksbbox.backup

import android.os.RemoteException
import android.util.Log
import java.io.IOException
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.system.pm.IBPackageManagerService

/** Reacquires the virtual package service if Android freezes it while a document picker is open. */
internal object PackageServiceAccess {
    private const val TAG = "PackageServiceAccess"
    private const val MAX_ATTEMPTS = 3

    fun <T> call(operation: (IBPackageManagerService) -> T): T {
        val manager = BlackBoxCore.getBPackageManager()
        var lastError: RemoteException? = null

        for (attempt in 1..MAX_ATTEMPTS) {
            val service = manager.getServiceWithFallback()
            if (service != null) {
                try {
                    return operation(service)
                } catch (error: RemoteException) {
                    lastError = error
                    Log.w(TAG, "Package service transaction failed (attempt $attempt/$MAX_ATTEMPTS)", error)
                    manager.clearServiceCache()
                }
            } else {
                lastError = RemoteException("BlackBox package service is unavailable")
                manager.clearServiceCache()
            }

            if (attempt < MAX_ATTEMPTS) {
                try {
                    Thread.sleep(250L * attempt)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while reconnecting to the BlackBox package service", interrupted)
                }
            }
        }

        throw IOException("BlackBox package service could not complete the operation", lastError)
    }
}
