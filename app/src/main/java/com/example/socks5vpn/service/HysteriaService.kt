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
        private val brutalRtt = Regex("""\brtt=(\d+)\)""")
        @Volatile private var lineRttMs: Long? = null

        fun currentLineRttMs(): Long? = if (isProcessAlive()) lineRttMs else null

        fun isProcessAlive(): Boolean {
            return hysteriaProcess?.isAlive == true && ssLocalProcess?.isAlive == true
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
                startForeground(NOTIFICATION_ID, buildNotification("Hysteria 运行中…"))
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

        // 写配置文件
        val configFile = java.io.File(filesDir, "hysteria.yaml")
        try {
            val yaml = buildString {
                appendLine("server: ${config.server}")
                appendLine("auth: ${config.auth}")
                appendLine("tls:")
                appendLine("  insecure: true")
                appendLine("bandwidth:")
                appendLine("  up: 100 mbps")
                appendLine("  down: 100 mbps")
                appendLine("transport:")
                appendLine("  type: udp")
                appendLine("masquerade:")
                appendLine("  type: proxy")
                appendLine("  proxy:")
                appendLine("    url: https://www.bing.com/")
                appendLine("    rewriteHost: true")
                appendLine("tcpForwarding:")
                appendLine("  - listen: 127.0.0.1:18388")
                appendLine("    remote: 127.0.0.1:18388")
                appendLine("udpForwarding:")
                appendLine("  - listen: 127.0.0.1:18388")
                appendLine("    remote: 127.0.0.1:18388")
                appendLine("quic:")
                appendLine("  maxIdleTimeout: 120s")
                appendLine("  keepAlivePeriod: 60s")
                appendLine("lazy: false")
                appendLine("http:")
                appendLine("  listen: ${config.httpListen}")
            }
            configFile.writeText(yaml)
            Log.d(TAG, "Config written: ${configFile.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write config: ${e.message}")
            updateNotification("配置写入失败")
            isRunning = false
            return
        }

        val binaryPath = java.io.File(applicationInfo.nativeLibraryDir, "libhysteria.so").absolutePath
        val ssBinaryPath = java.io.File(applicationInfo.nativeLibraryDir, "libss-local.so").absolutePath
        if (!java.io.File(binaryPath).exists()) {
            Log.e(TAG, "Binary NOT FOUND: $binaryPath")
            updateNotification("❌ 找不到 Hysteria 二进制文件")
            isRunning = false
            stopSelf()
            return
        }
        if (!java.io.File(ssBinaryPath).exists()) {
            Log.e(TAG, "Binary NOT FOUND: $ssBinaryPath")
            updateNotification("找不到 ss-local 二进制文件")
            isRunning = false
            stopSelf()
            return
        }

        Log.d(TAG, "Launching: $binaryPath -c ${configFile.absolutePath} client")

        hysteriaJob?.cancel()
        hysteriaJob = serviceScope.launch {
            while (isActive) {
                var hy: Process? = null
                var ss: Process? = null
                try {
                    killExistingHysteriaProcesses()
                    delay(200)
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
                    ss = ProcessBuilder(ssBinaryPath, "-s", "127.0.0.1:18388", "-l", "1088")
                        .directory(filesDir)
                        .redirectOutput(java.io.File("/dev/null"))
                        .redirectError(java.io.File("/dev/null"))
                        .start()
                    ssLocalProcess = ss
                    isRunning = true

                    // 读 stdout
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
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            Log.d(TAG, "Stdout stream closed: ${e.message}")
                        }
                    }
                    stdoutThread.start()

                    // 读 stderr（关键错误信息在这里）
                    val stderrThread = Thread {
                        try {
                            proc.errorStream.bufferedReader().use { r ->
                                r.forEachLine { line -> Log.e("HysteriaStderr", line) }
                            }
                        } catch (e: Throwable) {
                            Log.d(TAG, "Stderr stream closed: ${e.message}")
                        }
                    }
                    stderrThread.start()

                    // 等待 1.5s 判断进程是否正常存活
                    delay(1500)
                    if (isProcessAlive()) {
                        Log.d(TAG, "Hysteria and ss-local are running")
                        updateNotification("✅ 运行中 · SOCKS5 127.0.0.1:1088")
                    } else {
                        val exitCode = try { proc.exitValue() } catch (e: Exception) { -1 }
                        Log.e(TAG, "Hysteria or ss-local exited early, Hysteria code=$exitCode")
                        updateNotification("❌ 启动失败 (code=$exitCode)，请检查配置")
                        isRunning = false
                    }

                    // 等待进程自然结束
                    while (proc.isAlive && ss.isAlive) delay(1000)
                } catch (e: CancellationException) {
                    Log.d(TAG, "Hysteria loop cancelled, exiting.")
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Exception running Hysteria: ${e.message}")
                } finally {
                    ss?.destroy()
                    hy?.destroy()
                    if (hysteriaProcess === hy && ssLocalProcess === ss) {
                        isRunning = false
                        lineRttMs = null
                        hysteriaProcess = null
                        ssLocalProcess = null
                    }
                }

                if (isActive) {
                    Log.d(TAG, "Hysteria died. Auto-restarting in 3 seconds...")
                    delay(3000)
                }
            }
        }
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
        lineRttMs = null
        isRunning = false
    }

    // ── 通知 ────────────────────────────────────────────────────────────────
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Hysteria 代理服务", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Hysteria SOCKS5 代理运行状态" }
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
