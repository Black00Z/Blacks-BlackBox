package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import androidx.preference.PreferenceManager

internal object AdBlockPreferences {
    const val KEY_ENABLED = "ad_block_dns"

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (enabled) {
            AdBlockFilterUpdateScheduler.onEnabled(context)
        } else {
            AdBlockFilterUpdateScheduler.onDisabled(context)
        }
    }

    fun start(context: Context) {
        val intent = Intent(context, AdBlockDnsVpnService::class.java)
            .setAction(AdBlockDnsVpnService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, AdBlockDnsVpnService::class.java))
    }

    fun hasActiveVpn(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }
}
