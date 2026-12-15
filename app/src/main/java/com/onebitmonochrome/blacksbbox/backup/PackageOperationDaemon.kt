package com.onebitmonochrome.blacksbbox.backup

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import top.niunaijun.blackbox.core.system.DaemonService

/** Keeps BlackBox's Binder service out of the cached-app freezer during document-picker work. */
internal object PackageOperationDaemon {
    private const val TAG = "PackageOperationDaemon"

    /** Returns true when the temporary foreground service should be stopped after the operation. */
    @Suppress("DEPRECATION")
    fun acquire(context: Context, keepEnabledByUser: Boolean): Boolean {
        val running = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.getRunningServices(Int.MAX_VALUE)
            ?.any { it.service.className == DaemonService::class.java.name }
            ?: false
        if (running) return false

        ContextCompat.startForegroundService(context, Intent(context, DaemonService::class.java))
        Log.i(TAG, "Started BlackBox daemon for a package operation")
        return !keepEnabledByUser
    }

    fun release(context: Context, stopTemporaryDaemon: Boolean) {
        if (!stopTemporaryDaemon) return
        val stopped = context.stopService(Intent(context, DaemonService::class.java))
        Log.i(TAG, "Stopped temporary BlackBox daemon: $stopped")
    }
}
