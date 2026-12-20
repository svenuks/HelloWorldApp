package com.example.socks5vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.socks5vpn.R
import com.example.socks5vpn.prefs.PrefsManager
import com.example.socks5vpn.data.HysteriaConfig
import com.example.socks5vpn.protocol.DnsProcessor
import com.example.socks5vpn.protocol.IpPacket
import com.example.socks5vpn.protocol.Ipv4CidrUtils
import com.example.socks5vpn.protocol.TcpPacket
import com.example.socks5vpn.protocol.TcpSession
import com.example.socks5vpn.service.HysteriaService
import kotlinx.coroutines.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class Socks5VpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var isRunning = false
    private var vpnThread: Thread? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    private val sessions = ConcurrentHashMap<String, TcpSession>()
    private var serviceScope = createServiceScope()
    private lateinit var prefsManager: PrefsManager
    private var sessionCleanupJob: Job? = null

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    @Volatile private var isIdleDirty = false
    @Volatile private var lastRestartTime = 0L
    private var idleReceiver: android.content.BroadcastReceiver? = null

    private fun createServiceScope(): CoroutineScope {
        return CoroutineScope(Dispatchers.Default + SupervisorJob())
    }

    private fun ensureServiceScope() {
        if (!serviceScope.isActive) {
            serviceScope = createServiceScope()
        }
    }

    private fun registerIdleAndScreenReceiver() {
        idleReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: Intent) {
                val action = intent.action
                val powerManager = getSystemService(POWER_SERVICE) as? android.os.PowerManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && powerManager != null) {
                    val isIdle = powerManager.isDeviceIdleMode
                    if (isIdle) {
                        isIdleDirty = true
                        Log.d(TAG, "System entered Idle / Doze mode. Set isIdleDirty = true")
                    } else {
                        checkRestartOnNetworkConnected()
                    }
                }
                if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                    checkRestartOnNetworkConnected()
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                addAction(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try { registerReceiver(idleReceiver, filter) } catch (e: Exception) {}
    }

    private fun unregisterIdleAndScreenReceiver() {
        try {
            idleReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {}
        idleReceiver = null
    }

    fun checkRestartOnNetworkConnected() {
        if (!isRunning || !isIdleDirty) return
        val powerManager = getSystemService(POWER_SERVICE) as? android.os.PowerManager ?: return
        val isInteractive = powerManager.isInteractive
        val isNotIdle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            !powerManager.isDeviceIdleMode
        } else true

        if (isInteractive && isNotIdle) {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val activeNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm?.activeNetwork
            } else null

            val hasInternet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && activeNetwork != null) {
                val caps = cm?.getNetworkCapabilities(activeNetwork)
                caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else true

            if (hasInternet) {
                val now = System.currentTimeMillis()
                if (now - lastRestartTime > 3000) {
                    lastRestartTime = now
                    Log.d(TAG, "System notified network connected & device interactive after idle. Triggering silent HY2 restart...")
                    isIdleDirty = false
                    restartHysteriaService()
                }
            }
        }
    }

    private fun restartHysteriaService() {
        val restartIntent = Intent(this, HysteriaService::class.java).apply {
            action = HysteriaService.ACTION_RESTART
        }
        startService(restartIntent)
    }

    companion object {
        private const val TAG = "Socks5VpnService"
        const val ACTION_START = "com.example.socks5vpn.START"
        const val ACTION_STOP = "com.example.socks5vpn.STOP"
        private const val NOTIFICATION_ID = 99
        private const val CHANNEL_ID = "Socks5VpnChannel"
        private const val SESSION_IDLE_TIMEOUT_MS = 180_000L
        private const val SESSION_CLEANUP_INTERVAL_MS = 60_000L
        
        @Volatile
        var isServiceRunning = false

        @Volatile
        var instance: Socks5VpnService? = null

        val totalBytesSent = java.util.concurrent.atomic.AtomicLong(0)
        val totalBytesReceived = java.util.concurrent.atomic.AtomicLong(0)

        @Volatile
        var currentUploadSpeed = 0L

        @Volatile
        var currentDownloadSpeed = 0L

        fun resetTraffic() {
            totalBytesSent.set(0)
            totalBytesReceived.set(0)
            currentUploadSpeed = 0L
            currentDownloadSpeed = 0L
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefsManager = PrefsManager(this)
        prefsManager.migrateSelectedAppsToBypassModeIfNeeded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_START) {
            startVpn()
        } else if (action == ACTION_STOP) {
            stopVpn()
        }
        return START_STICKY
    }


    override fun onDestroy() {
        stopVpn()
        instance = null
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "onTaskRemoved called. Keeping VPN running in background (Termux mode).")
        super.onTaskRemoved(rootIntent)
    }

    private fun startVpn() {
        if (isRunning) return
        ensureServiceScope()
        isRunning = true
        isServiceRunning = true
        resetTraffic()
        createNotificationChannel()
        val notification = createNotification()
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            // 每次开启 VPN 时，强制重启 Native 进程，确保 1088 本地端口与核心干净无锁
            val hyIntent = Intent(this, HysteriaService::class.java).apply {
                action = HysteriaService.ACTION_RESTART
            }
            startService(hyIntent)

            establishVpn()
            startPacketLoop()
            DnsProcessor.startHotStatsPersistence(dnsHotStatsFile())
            registerNetworkCallback()
            initTrafficBaseline()
            startSessionCleanup()
            registerIdleAndScreenReceiver()
            serviceScope.launch {
                val deadline = System.currentTimeMillis() + 3000L
                while (isRunning && System.currentTimeMillis() < deadline) {
                    val ready = try {
                        java.net.Socket().use {
                            it.connect(java.net.InetSocketAddress("127.0.0.1", 1088), 150)
                            true
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (ready) break
                    delay(100)
                }
                if (isRunning) {
                    DnsProcessor.preheatFromSavedStats(dnsHotStatsFile())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN: ${e.message}")
            stopVpn()
        }
    }

    private fun stopVpn() {
        if (!isRunning) return
        isRunning = false
        isServiceRunning = false
        Log.d(TAG, "Stopping VPN Service...")
        unregisterIdleAndScreenReceiver()
        resetLiveTraffic()
        stopSessionCleanup()
        unregisterNetworkCallback()
        DnsProcessor.stopHotStatsPersistence(dnsHotStatsFile())
        
        serviceScope.cancel()
        
        for (session in sessions.values) {
            try { session.close() } catch (e: Exception) {}
        }
        sessions.clear()

        // 停止底层 Native 进程，及时释放端口 1088
        try {
            val hyIntent = Intent(this, HysteriaService::class.java).apply {
                action = HysteriaService.ACTION_STOP
            }
            startService(hyIntent)
        } catch (e: Exception) {}

        val packetThread = vpnThread
        vpnThread = null
        try {
            vpnInterface?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to close PFD: ${e.message}")
        }
        vpnInterface = null
        if (packetThread != null && packetThread !== Thread.currentThread()) {
            try {
                packetThread.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun dnsHotStatsFile(): java.io.File {
        return java.io.File(filesDir, "dns_hot_stats.tsv")
    }

    private fun establishVpn() {
        val builder = Builder()
            .setMtu(1400)
            .addAddress("10.0.0.1", 24)
            .setSession(getString(R.string.vpn_session_name))

        builder.addDnsServer("1.1.1.1")
        builder.addDnsServer("8.8.8.8")

        if (prefsManager.bypassLan) {
            addGlobalRouteExcludingLocalNetworks(builder)
        } else {
            try {
                builder.addRoute("0.0.0.0", 0)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add global route: ${e.message}")
            }
        }

        val bypassPackages = prefsManager.selectedApps + packageName
        for (pkg in bypassPackages) {
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to bypass app $pkg: ${e.message}")
            }
        }

        vpnInterface = builder.setBlocking(true).establish()
    }

    private fun addGlobalRouteExcludingLocalNetworks(builder: Builder) {
        val excludedSubnets = listOf(
            "10.0.0.0/8",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.168.0.0/16"
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                builder.addRoute("0.0.0.0", 0)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add global route: ${e.message}")
            }
            for (subnet in excludedSubnets) {
                // Android 13+ rejects loopback in excludeRoute and excludes it automatically.
                if (subnet == "127.0.0.0/8") continue
                try {
                    builder.excludeRoute(toIpPrefix(subnet))
                    Log.d(TAG, "Bypass local route: $subnet")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to exclude local route $subnet: ${e.message}")
                }
            }
        } else {
            val publicRoutes = Ipv4CidrUtils.excludeSubnets(excludedSubnets)
            for ((addr, prefix) in publicRoutes) {
                try {
                    builder.addRoute(addr, prefix)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to add public route $addr/$prefix: ${e.message}")
                }
            }
            Log.d(TAG, "Bypass LAN on API < 33 using ${publicRoutes.size} public CIDR routes")
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun toIpPrefix(cidr: String): IpPrefix {
        val parts = cidr.split("/", limit = 2)
        val prefixLength = if (parts.size == 2) parts[1].toInt() else 32
        return IpPrefix(InetAddress.getByName(parts[0]), prefixLength)
    }

    private fun startPacketLoop() {
        val pfd = vpnInterface ?: return
        val inputStream = FileInputStream(pfd.fileDescriptor)
        val outputStream = FileOutputStream(pfd.fileDescriptor)

        val packetThread = Thread({
            val buffer = ByteArray(32767)
            while (isRunning && vpnThread === Thread.currentThread()) {
                try {
                    val length = inputStream.read(buffer)
                    if (length < 0) break
                    if (length > 0) {
                        if (IpPacket.isIPv4(buffer, length)) {
                            val ipPacket = IpPacket(buffer)
                            if (ipPacket.protocol == 6) { // TCP Protocol
                                val tcpPacket = TcpPacket(ipPacket)
                                processTcpPacket(tcpPacket, outputStream)
                            } else if (ipPacket.protocol == 17) { // UDP Protocol
                                val udpOffset = ipPacket.ihl
                                if (length >= udpOffset + 4) {
                                    val dstPort = ((buffer[udpOffset + 2].toInt() and 0xFF) shl 8) or (buffer[udpOffset + 3].toInt() and 0xFF)
                                    if (dstPort == 53) {
                                        val tunWriter: (ByteArray) -> Unit = { data: ByteArray ->
                                            synchronized(outputStream) {
                                                try {
                                                    outputStream.write(data)
                                                } catch (e: Exception) {}
                                            }
                                        }
                                        DnsProcessor.processDnsPacket(buffer, length, tunWriter)
                                    } else {
                                        // TCP-only mode: keep DNS on UDP/53, drop other UDP so apps fall back to TCP.
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isRunning && e is IOException) break
                }
            }
        }, "VpnPacketLoopThread")
        vpnThread = packetThread
        packetThread.start()
    }

    private fun processTcpPacket(packet: TcpPacket, outputStream: FileOutputStream) {
        val key = "${packet.ipPacket.sourceIpInt}:${packet.sourcePort}->${packet.ipPacket.destinationIpInt}:${packet.destinationPort}"
        
        var session = sessions[key]
        if (session == null) {
            // Ignore stray non-SYN packets (e.g., stale FIN/ACK) to avoid zombie sessions
            if (!packet.isSYN) return
            val socksHost = "127.0.0.1"
            val socksPort = 1088

            val tunWriter: (ByteArray) -> Unit = { data: ByteArray ->
                synchronized(outputStream) {
                    try {
                        outputStream.write(data)
                    } catch (e: Exception) {}
                }
            }

            session = TcpSession(
                key = key,
                clientIp = packet.ipPacket.sourceIpInt,
                clientPort = packet.sourcePort,
                remoteIp = packet.ipPacket.destinationIpInt,
                remotePort = packet.destinationPort,
                socksHost = socksHost,
                socksPort = socksPort,
                socksUser = "",
                socksPass = "",
                scope = serviceScope,
                tunWriter = tunWriter,
                onClose = { sessions.remove(key) }
            )
            sessions[key] = session
        }
        session.handlePacket(packet)
    }

    private fun startSessionCleanup() {
        stopSessionCleanup()
        sessionCleanupJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(SESSION_CLEANUP_INTERVAL_MS)
                cleanupIdleSessions()
            }
        }
    }

    private fun stopSessionCleanup() {
        sessionCleanupJob?.cancel()
        sessionCleanupJob = null
    }

    fun cleanupIdleSessions() {
        val now = System.currentTimeMillis()
        for ((_, session) in sessions) {
            if (now - session.lastActiveMs > SESSION_IDLE_TIMEOUT_MS) {
                try { session.close() } catch (_: Exception) {}
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(true)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, Socks5VpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("hello world")
            .setContentText(getString(R.string.status_online))
            .setSmallIcon(R.drawable.ic_logo)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setNumber(1)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.vpn_action_disconnect),
                stopPendingIntent
            )
            .build()
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                super.onAvailable(network)
                cleanupSessions()
                checkRestartOnNetworkConnected()
            }
            override fun onCapabilitiesChanged(network: android.net.Network, networkCapabilities: android.net.NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                if (networkCapabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    checkRestartOnNetworkConnected()
                }
            }
        }
        try { cm.registerDefaultNetworkCallback(networkCallback!!) } catch (e: Exception) {}
    }

    private fun unregisterNetworkCallback() {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        try { networkCallback?.let { cm.unregisterNetworkCallback(it) } } catch (e: Exception) {}
        networkCallback = null
    }

    private fun cleanupSessions() {
        for (session in sessions.values) {
            try { session.close() } catch (e: Exception) {}
        }
        sessions.clear()

        val restartIntent = android.content.Intent(this, HysteriaService::class.java).apply {
            action = HysteriaService.ACTION_RESTART
        }
        startService(restartIntent)
    }

    private fun getTunRxBytes(): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val bytes = android.net.TrafficStats.getRxBytes("tun0")
            if (bytes != android.net.TrafficStats.UNSUPPORTED.toLong() && bytes >= 0) {
                return bytes
            }
        }
        try {
            java.io.File("/proc/net/dev").useLines { lines ->
                for (line in lines) {
                    if (line.contains("tun0:")) {
                        val parts = line.split(":", limit = 2)[1].trim().split("\\s+".toRegex())
                        return parts[0].toLong()
                    }
                }
            }
        } catch (e: Exception) {}
        return 0L
    }

    private fun getTunTxBytes(): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val bytes = android.net.TrafficStats.getTxBytes("tun0")
            if (bytes != android.net.TrafficStats.UNSUPPORTED.toLong() && bytes >= 0) {
                return bytes
            }
        }
        try {
            java.io.File("/proc/net/dev").useLines { lines ->
                for (line in lines) {
                    if (line.contains("tun0:")) {
                        val parts = line.split(":", limit = 2)[1].trim().split("\\s+".toRegex())
                        return parts[8].toLong()
                    }
                }
            }
        } catch (e: Exception) {}
        return 0L
    }

    private var baseRxBytes = 0L
    private var baseTxBytes = 0L
    private var lastSent = 0L
    private var lastReceived = 0L
    private var lastSampleTime = 0L

    private fun initTrafficBaseline() {
        baseRxBytes = getTunRxBytes()
        baseTxBytes = getTunTxBytes()
        lastSent = 0L
        lastReceived = 0L
        lastSampleTime = 0L
    }

    fun sampleTraffic() {
        if (!isRunning) {
            resetLiveTraffic()
            return
        }
        val now = System.currentTimeMillis()
        val sent = (getTunTxBytes() - baseTxBytes).coerceAtLeast(0L)
        val received = (getTunRxBytes() - baseRxBytes).coerceAtLeast(0L)
        totalBytesSent.set(sent)
        totalBytesReceived.set(received)

        val timeDiffSec = (now - lastSampleTime) / 1000.0
        if (lastSampleTime == 0L || timeDiffSec > 3.0) {
            currentUploadSpeed = 0L
            currentDownloadSpeed = 0L
        } else if (timeDiffSec >= 0.5) {
            val instantUp = ((sent - lastSent) / timeDiffSec).toLong().coerceAtLeast(0)
            val instantDown = ((received - lastReceived) / timeDiffSec).toLong().coerceAtLeast(0)
            currentUploadSpeed = if (currentUploadSpeed == 0L) instantUp else (0.7 * instantUp + 0.3 * currentUploadSpeed).toLong()
            currentDownloadSpeed = if (currentDownloadSpeed == 0L) instantDown else (0.7 * instantDown + 0.3 * currentDownloadSpeed).toLong()
        }

        lastSent = sent
        lastReceived = received
        lastSampleTime = now
    }

    private fun resetLiveTraffic() {
        currentUploadSpeed = 0L
        currentDownloadSpeed = 0L
        lastSampleTime = 0L
    }
}
