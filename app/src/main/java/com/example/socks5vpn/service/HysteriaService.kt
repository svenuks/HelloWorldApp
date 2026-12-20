package com.example.socks5vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.socks5vpn.R
import com.example.socks5vpn.prefs.PrefsManager
import kotlinx.coroutines.*

class HysteriaService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var hysteriaJob: Job? = null
    private lateinit var prefsManager: PrefsManager

    companion object {
        private const val TAG = "HysteriaService"
        const val ACTION_START   = "com.example.socks5vpn.HYSTERIA_START"
        const val ACTION_STOP    = "com.example.socks5vpn.HYSTERIA_STOP"
        const val ACTION_RESTART = "com.example.socks5vpn.HYSTERIA_RESTART"
        private const val NOTIFICATION_ID = 88
        private const val CHANNEL_ID = "HysteriaChannel"

        @Volatile var isRunning = false
            private set

        // 暴露给 VPN 服务使用
        @Volatile private var hysteriaProcess: Process? = null
        @Volatile private var ssLocalProcess: Process? = null
        @Volatile var usingNativeSocks5 = false
            private set
        private val brutalRtt = Regex("""\brtt=(\d+)\)""")
        @Volatile private var lineRttMs: Long? = null

        fun currentLineRttMs(): Long? = if (isProcessAlive()) lineRttMs else null

        fun isProcessAlive(): Boolean {
            val hyAlive = hysteriaProcess?.isAlive == true
            return if (usingNativeSocks5) hyAlive else hyAlive && ssLocalProcess?.isAlive == true
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefsManager = PrefsManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            hysteriaJob?.cancel()
            stopHysteria()
            isRunning = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        } else if (action == ACTION_RESTART) {
            Log.d(TAG, "Received ACTION_RESTART. Re-launching Hysteria process...")
            startHysteria()
        } else {
            // 无论是 ACTION_START 还是系统自动重启 (intent 为 null)
            if (!isRunning) {
                startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.hy_notif_running_init)))
                startHysteria()
            } else {
                Log.d(TAG, "Already running, ignoring start request")
            }
        }
        return START_STICKY  // 让系统自动重启，保证服务高可用
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        hysteriaJob?.cancel()
        serviceScope.cancel()
        stopHysteria()
    }

    private fun killExistingHysteriaProcesses() {
        for (processName in listOf("libhysteria.so", "libss-local.so")) {
            try {
                Runtime.getRuntime().exec(arrayOf("pkill", "-f", processName)).waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pkill $processName: ${e.message}")
            }
            try {
                Runtime.getRuntime().exec(arrayOf("killall", processName)).waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to killall $processName: ${e.message}")
            }
        }
    }

    // ── 核心：启动 Hysteria 子进程 ──────────────────────────────────────────
    private fun startHysteria() {
        hysteriaJob?.cancel()
        stopHysteria()
        val config = prefsManager.getHysteriaConfig()

        val configFile = java.io.File(filesDir, "hysteria.json")
        val binaryPath = java.io.File(applicationInfo.nativeLibraryDir, "libhysteria.so").absolutePath
        val ssBinaryPath = java.io.File(applicationInfo.nativeLibraryDir, "libss-local.so").absolutePath
        if (!java.io.File(binaryPath).exists()) {
            Log.e(TAG, "Binary NOT FOUND: $binaryPath")
            updateNotification(getString(R.string.hy_notif_bin_missing))
            isRunning = false
            stopSelf()
            return
        }
        val ssBinaryExists = java.io.File(ssBinaryPath).exists()
        if (!ssBinaryExists) {
            Log.w(TAG, "ss-local binary not found; using native Hysteria2 SOCKS5 on 127.0.0.1:1088")
        }

        hysteriaJob?.cancel()
        hysteriaJob = serviceScope.launch {
            // Default to ss-local mode when binary exists; auto-fallback to native Hy2 SOCKS5 if remote SS is absent.
            var useNativeSocks5 = !ssBinaryExists
            while (isActive) {
                var hy: Process? = null
                var ss: Process? = null
                val fallbackTriggered = java.util.concurrent.atomic.AtomicBoolean(false)
                try {
                    if (!writeHysteriaConfig(configFile, config, useNativeSocks5)) {
                        updateNotification(getString(R.string.hy_notif_config_write_failed))
                        isRunning = false
                        return@launch
                    }
                    Log.d(TAG, "Launching (nativeSocks5=$useNativeSocks5): $binaryPath -c ${configFile.absolutePath} client")
                    killExistingHysteriaProcesses()
                    delay(200)
                    usingNativeSocks5 = useNativeSocks5
                    val env = arrayOf(
                        "LD_LIBRARY_PATH=${applicationInfo.nativeLibraryDir}",
                        "HYSTERIA_BRUTAL_DEBUG=true"
                    )
                    val proc = Runtime.getRuntime().exec(
                        arrayOf(binaryPath, "-c", configFile.absolutePath, "client"),
                        env,
                        filesDir
                    )
                    hy = proc
                    hysteriaProcess = proc
                    isRunning = true

                    val monitorStartAtMs = System.currentTimeMillis() + 1500L

                    fun isHysteria18388ForwardError(line: String): Boolean {
                        val lower = line.lowercase()
                        // Do NOT treat QUIC stateless reset / normal close as "missing remote ss".
                        if (lower.contains("stateless reset") || lower.contains("connection closed")) {
                            return false
                        }
                        if (!lower.contains("tcp forwarding error") && !lower.contains("udp forwarding error")) {
                            return false
                        }
                        return lower.contains("connection refused") ||
                            lower.contains("dial tcp") ||
                            lower.contains("unreachable")
                    }

                    fun triggerNativeFallback(reason: String) {
                        if (useNativeSocks5 || !fallbackTriggered.compareAndSet(false, true)) return
                        Log.w(TAG, "$reason; switching to native Hysteria2 SOCKS5 on 127.0.0.1:1088")
                        useNativeSocks5 = true
                    }

                    // 读 Hysteria stdout
                    val stdoutThread = Thread {
                        try {
                            proc.inputStream.bufferedReader().use { r ->
                                r.forEachLine { line ->
                                    if (line.startsWith("[BrutalSender]")) {
                                        if (hysteriaProcess === proc) {
                                            brutalRtt.find(line)?.groupValues?.get(1)?.toLongOrNull()
                                                ?.takeIf { it > 0 }?.let { lineRttMs = it }
                                        }
                                    } else {
                                        Log.d("HysteriaStdout", line)
                                        if (!useNativeSocks5 &&
                                            System.currentTimeMillis() >= monitorStartAtMs &&
                                            isHysteria18388ForwardError(line)
                                        ) {
                                            triggerNativeFallback("Hysteria 18388 forward error: $line")
                                        }
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            Log.d(TAG, "Stdout stream closed: ${e.message}")
                        }
                    }
                    stdoutThread.start()

                    // 读 Hysteria stderr（关键错误信息在这里）
                    val stderrThread = Thread {
                        try {
                            proc.errorStream.bufferedReader().use { r ->
                                r.forEachLine { line ->
                                    Log.e("HysteriaStderr", line)
                                    if (!useNativeSocks5 &&
                                        System.currentTimeMillis() >= monitorStartAtMs &&
                                        isHysteria18388ForwardError(line)
                                    ) {
                                        triggerNativeFallback("Hysteria 18388 forward error: $line")
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            Log.d(TAG, "Stderr stream closed: ${e.message}")
                        }
                    }
                    stderrThread.start()

                    // Wait briefly for Hysteria to open 127.0.0.1:18388 before launching ss-local
                    // to avoid startup race returning SOCKS5 status 5 (connection refused).
                    var port18388Ready = useNativeSocks5
                    if (!useNativeSocks5) {
                        val deadlineMs = System.currentTimeMillis() + 1500L
                        while (proc.isAlive && !fallbackTriggered.get() && System.currentTimeMillis() < deadlineMs) {
                            if (isLocalPortListening(18388)) {
                                port18388Ready = true
                                break
                            }
                            delay(50)
                        }
                        if (proc.isAlive && !fallbackTriggered.get() && port18388Ready) {
                            ss = ProcessBuilder(ssBinaryPath, "-s", "127.0.0.1:18388", "-l", "1088")
                                .directory(filesDir)
                                .redirectErrorStream(true)
                                .start()
                            ssLocalProcess = ss
                            val ssProc = ss
                            Thread {
                                try {
                                    ssProc.inputStream.bufferedReader().use { r ->
                                        r.forEachLine { line ->
                                            Log.d("SsLocal", line)
                                            if (!useNativeSocks5 && line.contains("Failed to listen on", ignoreCase = true)) {
                                                triggerNativeFallback("ss-local failed to listen: $line")
                                            }
                                        }
                                    }
                                } catch (e: Throwable) {
                                    Log.d(TAG, "ss-local stream closed: ${e.message}")
                                }
                            }.start()
                        }
                    } else {
                        ssLocalProcess = null
                    }

                    // 读 ss-local 输出（已完成）；等待进程稳定
                    if (!useNativeSocks5 && !port18388Ready && proc.isAlive) {
                        triggerNativeFallback("Local 127.0.0.1:18388 is not listening")
                    } else {
                        delay(if (useNativeSocks5) 1500 else 300)
                    }
                    if (isProcessAlive()) {
                        if (!useNativeSocks5) {
                            // 主动轻触本地 18388，触发 Hysteria 向服务端 dial 18388；若服务端无 ss，Hysteria 会打印 TCP forwarding error
                            try {
                                java.net.Socket().use {
                                    it.connect(java.net.InetSocketAddress("127.0.0.1", 18388), 300)
                                    it.soTimeout = 400
                                    it.getInputStream().read()
                                }
                            } catch (_: Exception) {}
                        }
                        if (!fallbackTriggered.get()) {
                            Log.d(TAG, "Hysteria running (nativeSocks5=$useNativeSocks5)")
                            updateNotification(getString(R.string.hy_notif_running_ok))
                        }
                    } else if (!useNativeSocks5 && proc.isAlive && ss?.isAlive == false) {
                        triggerNativeFallback("ss-local exited while Hysteria is alive")
                    } else {
                        val exitCode = try { proc.exitValue() } catch (e: Exception) { -1 }
                        Log.e(TAG, "Hysteria exited early (nativeSocks5=$useNativeSocks5), code=$exitCode")
                        updateNotification(getString(R.string.hy_notif_start_failed, exitCode))
                        isRunning = false
                    }

                    // 运行中持续监测：如果 ss-local 挂掉或触发回退，立即切原生 Hy2 SOCKS5
                    while (!fallbackTriggered.get() && proc.isAlive) {
                        if (!useNativeSocks5 && ss?.isAlive == false) {
                            triggerNativeFallback("ss-local exited during runtime")
                            break
                        }
                        delay(500)
                    }
                } catch (e: CancellationException) {
                    Log.d(TAG, "Hysteria loop cancelled, exiting.")
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Exception running Hysteria: ${e.message}")
                } finally {
                    ss?.destroy()
                    hy?.destroy()
                    if (hysteriaProcess === hy && (ssLocalProcess === ss || useNativeSocks5)) {
                        isRunning = false
                        lineRttMs = null
                        hysteriaProcess = null
                        ssLocalProcess = null
                    }
                }

                if (isActive && !fallbackTriggered.get()) {
                    Log.d(TAG, "Hysteria died. Auto-restarting in 3 seconds...")
                    delay(3000)
                }
            }
        }
    }

    private fun writeHysteriaConfig(
        configFile: java.io.File,
        config: com.example.socks5vpn.data.HysteriaConfig,
        nativeSocks5: Boolean
    ): Boolean {
        return try {
            val httpListen = config.httpListen.trim().let { raw ->
                when {
                    raw.isEmpty() -> "127.0.0.1:8118"
                    raw.startsWith("0.0.0.0:") -> "127.0.0.1:" + raw.removePrefix("0.0.0.0:")
                    else -> raw
                }
            }
            val tlsJson = org.json.JSONObject().apply {
                put("insecure", config.insecure)
                if (config.sni.isNotBlank()) {
                    put("sni", config.sni.trim())
                }
            }
            val configJson = org.json.JSONObject().apply {
                put("server", config.server.trim())
                put("auth", config.auth)
                put("tls", tlsJson)
                put("bandwidth", org.json.JSONObject().apply {
                    put("up", "100 mbps")
                    put("down", "100 mbps")
                })
                put("transport", org.json.JSONObject().apply {
                    put("type", "udp")
                })
                put("masquerade", org.json.JSONObject().apply {
                    put("type", "proxy")
                    put("proxy", org.json.JSONObject().apply {
                        put("url", "https://www.bing.com/")
                        put("rewriteHost", true)
                    })
                })
                if (nativeSocks5) {
                    put("socks5", org.json.JSONObject().apply {
                        put("listen", "127.0.0.1:1088")
                    })
                } else {
                    val forwardEntry = org.json.JSONObject().apply {
                        put("listen", "127.0.0.1:18388")
                        put("remote", "127.0.0.1:18388")
                    }
                    put("tcpForwarding", org.json.JSONArray().put(forwardEntry))
                    put("udpForwarding", org.json.JSONArray().put(org.json.JSONObject(forwardEntry.toString())))
                }
                put("quic", org.json.JSONObject().apply {
                    put("maxIdleTimeout", "120s")
                    put("keepAlivePeriod", "60s")
                })
                put("lazy", false)
                put("http", org.json.JSONObject().apply {
                    put("listen", httpListen)
                })
            }
            // org.json escapes "/" as "\/", which breaks YAML parsers; writing clean JSON to .json avoids all YAML quirks.
            configFile.writeText(configJson.toString(2).replace("\\/", "/"))
            Log.d(TAG, "Config written (nativeSocks5=$nativeSocks5): ${configFile.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write config: ${e.message}")
            false
        }
    }

    private fun isLocalPortListening(port: Int): Boolean = try {
        java.net.Socket().use {
            it.connect(java.net.InetSocketAddress("127.0.0.1", port), 300)
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun stopHysteria() {
        Log.d(TAG, "Stopping Hysteria process…")
        try { ssLocalProcess?.destroy() } catch (_: Exception) {}
        try {
            hysteriaProcess?.destroy()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping: ${e.message}")
        }
        killExistingHysteriaProcesses()
        ssLocalProcess = null
        hysteriaProcess = null
        usingNativeSocks5 = false
        lineRttMs = null
        isRunning = false
    }

    // ── 通知 ────────────────────────────────────────────────────────────────
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.hy_channel_name), NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.hy_channel_desc) }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Hello World · Hysteria")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_logo)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
