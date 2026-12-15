package com.onebitmonochrome.blacksbbox.network.adblock

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.app.AppManager
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** DNS-only, per-BlackBox-package VPN. It never routes general app traffic through the TUN. */
class AdBlockDnsVpnService : VpnService() {

    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }
    private val resolverExecutor = Executors.newSingleThreadExecutor()
    private val pendingQuerySlots = Semaphore(MAX_PENDING_QUERIES)
    private val isClosing = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val outputLock = Any()

    @Volatile private var running = false
    @Volatile private var upstreamNetwork: Network? = null
    private var tun: ParcelFileDescriptor? = null
    private var input: FileInputStream? = null
    private var output: FileOutputStream? = null
    private var readerThread: Thread? = null
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshUnderlyingNetwork()

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            refreshUnderlyingNetwork()

        override fun onLost(network: Network) = refreshUnderlyingNetwork()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (isClosing.get()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running) return START_STICKY

        try {
            startAsForegroundService()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                throw IllegalStateException("DNS filtering requires Android 10 or later")
            }
            if (!AdBlockPreferences.isEnabled(this)) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            AdBlockDomainFilter.loadDownloadedDomains(this)
            if (AppManager.mBlackBoxLoader.useVpnNetwork()) {
                throw IllegalStateException("The legacy BlackBox VPN mode is enabled")
            }
            if (VpnService.prepare(this) != null) {
                throw SecurityException("VPN consent is not available")
            }

            val network = findUnderlyingNetwork()
                ?: throw IOException("No non-VPN internet network is available")
            upstreamNetwork = network

            val builder = Builder()
                .setSession(getString(R.string.ad_block_dns_title))
                .setMtu(TUN_MTU)
                .addAddress(TUN_ADDRESS, 32)
                .addDnsServer(DNS_GATEWAY_ADDRESS)
                .addRoute(DNS_GATEWAY_ADDRESS, 32)
                .allowFamily(OsConstants.AF_INET6)
                .addAllowedApplication(packageName)

            tun = builder.establish() ?: throw IOException("Could not establish DNS tunnel")
            if (!setUnderlyingNetworks(arrayOf(network))) {
                throw IOException("Could not attach the underlying network")
            }
            val descriptor = tun ?: throw IOException("DNS tunnel descriptor is unavailable")
            input = FileInputStream(descriptor.fileDescriptor)
            output = FileOutputStream(descriptor.fileDescriptor)
            running = true
            activeInstance = true
            registerNetworkCallback()
            startPacketReader()
            return START_STICKY
        } catch (error: Exception) {
            Log.w(TAG, "DNS filtering could not start (${error.javaClass.simpleName})")
            disableAndStop(startId)
            return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        AdBlockPreferences.setEnabled(this, false)
        closeTunnel()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeTunnel()
        stopForeground(true)
        super.onDestroy()
    }

    private fun startAsForegroundService() {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle(getString(R.string.ad_block_dns_notification_title))
            .setContentText(getString(R.string.ad_block_dns_notification_summary))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.ad_block_dns_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.ad_block_dns_notification_summary)
            setShowBadge(false)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?.createNotificationChannel(channel)
    }

    private fun findUnderlyingNetwork(): Network? {
        val manager = connectivity ?: return null
        return manager.allNetworks
            .mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) return@mapNotNull null
                network to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            .maxByOrNull { (_, validated) -> if (validated) 1 else 0 }
            ?.first
    }

    @SuppressLint("MissingPermission")
    private fun registerNetworkCallback() {
        val manager = connectivity ?: return
        try {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                networkCallback
            )
            networkCallbackRegistered = true
        } catch (error: Exception) {
            Log.w(TAG, "Could not monitor the upstream network (${error.javaClass.simpleName})")
        }
    }

    private fun refreshUnderlyingNetwork() {
        mainHandler.post {
            if (!running || isClosing.get()) return@post
            val nextNetwork = findUnderlyingNetwork()
            if (nextNetwork == null) {
                // Removing the local VPN restores the device's ordinary DNS configuration.
                disableAndStop()
                return@post
            }
            if (nextNetwork == upstreamNetwork) return@post
            try {
                if (!setUnderlyingNetworks(arrayOf(nextNetwork))) {
                    disableAndStop()
                    return@post
                }
                upstreamNetwork = nextNetwork
            } catch (_: Exception) {
                disableAndStop()
            }
        }
    }

    private fun startPacketReader() {
        readerThread = Thread(::readPackets, "BlackBox-DNS-TUN").apply {
            isDaemon = true
            start()
        }
    }

    private fun readPackets() {
        val buffer = ByteArray(MAX_PACKET_BYTES)
        try {
            while (running && !isClosing.get()) {
                val count = input?.read(buffer) ?: break
                if (count <= 0) continue
                val packet = buffer.copyOf(count)
                val query = DnsPacketCodec.parseIpv4UdpQuery(packet, DNS_GATEWAY_BYTES)
                if (query == null) {
                    if (DnsPacketCodec.isPacketForAddress(packet, DNS_GATEWAY_BYTES)) {
                        // Unsupported DNS transport, fragments, and malformed packets must
                        // not disappear silently. Stop the VPN to restore Android DNS.
                        disableAndStop()
                    }
                    continue
                }
                handleQuery(query)
            }
        } catch (_: IOException) {
            if (running && !isClosing.get()) disableAndStop()
        } catch (error: Exception) {
            Log.w(TAG, "DNS packet processing stopped (${error.javaClass.simpleName})")
            disableAndStop()
        }
    }

    private fun handleQuery(query: DnsUdpQuery) {
        if (query.questionName?.let(AdBlockDomainFilter::isBlocked) == true) {
            writeResponse(query, DnsPacketCodec.blockedResponse(query))
            return
        }

        val network = upstreamNetwork
        if (network == null) {
            disableAndStop()
            return
        }
        if (!pendingQuerySlots.tryAcquire()) {
            writeResponse(query, DnsPacketCodec.serverFailureResponse(query))
            return
        }

        val cancellationSignal = CancellationSignal()
        try {
            DnsResolverApi29.rawQuery(
                network,
                query.dnsMessage,
                resolverExecutor,
                cancellationSignal,
                object : DnsResolverApi29.Callback {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        try {
                            val response = DnsPacketCodec.normalizeResponseId(query, answer, rcode)
                                ?: return disableAndStop()
                            writeResponse(query, response)
                        } finally {
                            pendingQuerySlots.release()
                        }
                    }

                    override fun onError() {
                        pendingQuerySlots.release()
                        // Stop the VPN on resolver errors so system DNS resumes instead of
                        // leaving BlackBox guests stuck behind a failed local DNS tunnel.
                        disableAndStop()
                    }
                }
            )
        } catch (_: Exception) {
            pendingQuerySlots.release()
            disableAndStop()
        }
    }

    private fun writeResponse(query: DnsUdpQuery, dnsMessage: ByteArray) {
        val packets = DnsPacketCodec.buildIpv4UdpResponse(query, dnsMessage, TUN_MTU)
        if (packets == null) {
            disableAndStop()
            return
        }
        try {
            synchronized(outputLock) {
                if (!running || isClosing.get()) return
                packets.forEach { packet -> output?.write(packet) ?: throw IOException("TUN output closed") }
            }
        } catch (_: IOException) {
            if (running && !isClosing.get()) disableAndStop()
        }
    }

    private fun disableAndStop(startId: Int? = null) {
        AdBlockPreferences.setEnabled(this, false)
        closeTunnel()
        if (startId == null) stopSelf() else stopSelf(startId)
    }

    @Synchronized
    private fun closeTunnel() {
        if (!isClosing.compareAndSet(false, true)) return
        running = false
        activeInstance = false
        if (networkCallbackRegistered) {
            try {
                connectivity?.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            networkCallbackRegistered = false
        }
        synchronized(outputLock) {
            try {
                tun?.close()
            } catch (_: IOException) {
            }
            tun = null
            input = null
            output = null
        }
        resolverExecutor.shutdownNow()
    }

    companion object {
        const val ACTION_START = "com.onebitmonochrome.blacksbbox.adblock.START"
        const val ACTION_STOP = "com.onebitmonochrome.blacksbbox.adblock.STOP"

        private const val TAG = "BlackBoxDnsFilter"
        private const val CHANNEL_ID = "blackbox_dns_filter"
        private const val NOTIFICATION_ID = 2407
        private const val TUN_ADDRESS = "10.77.0.1"
        private const val DNS_GATEWAY_ADDRESS = "10.77.0.2"
        private const val TUN_MTU = 1500
        private const val MAX_PACKET_BYTES = 65_535
        private const val MAX_PENDING_QUERIES = 32
        private val DNS_GATEWAY_BYTES = byteArrayOf(10, 77, 0, 2)

        @Volatile private var activeInstance = false

        fun isActive(): Boolean = activeInstance
    }
}
