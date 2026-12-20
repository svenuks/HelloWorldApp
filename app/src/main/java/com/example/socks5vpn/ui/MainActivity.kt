package com.example.socks5vpn.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.graphics.Typeface
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.socks5vpn.R
import com.example.socks5vpn.adapter.AppListAdapter
import com.example.socks5vpn.data.AppInfo
import com.example.socks5vpn.data.HysteriaConfig
import com.example.socks5vpn.data.HysteriaProfile
import com.example.socks5vpn.prefs.PrefsManager
import com.example.socks5vpn.protocol.DnsProcessor
import com.example.socks5vpn.protocol.Socks5Client
import com.example.socks5vpn.service.HysteriaService
import com.example.socks5vpn.service.Socks5VpnService
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: PrefsManager
    private lateinit var appAdapter: AppListAdapter
    private var currentTab = TAB_SERVICE
    private var trafficJob: Job? = null
    private var statusJob: Job? = null
    private var profileActivationJob: Job? = null
    private var lineRttJob: Job? = null
    private var activatingProfileId: String? = null
    private var updatingSpinner = false

    private val serviceTab by lazy { findViewById<View>(R.id.layout_tab_service) }
    private val appsTab by lazy { findViewById<View>(R.id.layout_tab_apps) }
    private val settingsTab by lazy { findViewById<View>(R.id.layout_tab_settings) }
    private val powerButton by lazy { findViewById<FrameLayout>(R.id.btn_power_dial) }
    private val bypassSwitch by lazy { findViewById<Switch>(R.id.switch_bypass_lan) }
    private val profileSpinner by lazy { findViewById<Spinner>(R.id.spinner_profiles) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = PrefsManager(this)
        prefs.migrateSelectedAppsToBypassModeIfNeeded()
        initViews()
        setupListeners()
        loadConfig()
        setupProfilesSpinner()
        loadInstalledApps()
        checkNotificationPermission()
        startService(Intent(this, HysteriaService::class.java).apply { action = HysteriaService.ACTION_START })
        selectTab(TAB_SERVICE)
    }

    override fun onResume() {
        super.onResume()
        updateVpnUi()
        updateOverview()
        loadInstalledApps()
        startVisibleJobs()
    }

    override fun onPause() {
        stopVisibleJobs()
        super.onPause()
    }

    private fun initViews() {
        appAdapter = AppListAdapter { app ->
            if (app.isSelected) prefs.addApp(app.packageName) else prefs.removeApp(app.packageName)
            updateModeText()
            updateOverview()
        }
        findViewById<RecyclerView>(R.id.rv_apps).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = appAdapter
            setHasFixedSize(true)
        }
        findViewById<EditText>(R.id.et_search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                appAdapter.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun setupListeners() {
        findViewById<View>(R.id.layout_tab_btn_service).setOnClickListener { selectTab(TAB_SERVICE) }
        findViewById<View>(R.id.layout_tab_btn_apps).setOnClickListener { selectTab(TAB_APPS) }
        findViewById<View>(R.id.layout_tab_btn_settings).setOnClickListener { selectTab(TAB_SETTINGS) }
        powerButton.setOnClickListener { toggleVpn() }
        findViewById<Button>(R.id.btn_save_config).setOnClickListener { saveConfig() }
        findViewById<Button>(R.id.btn_add_profile).setOnClickListener { showProfileDialog(null) }
        findViewById<Button>(R.id.btn_edit_profile).setOnClickListener { showProfileDialog(prefs.getActiveProfile()) }
        findViewById<Button>(R.id.btn_delete_profile).setOnClickListener { showDeleteProfileDialog() }
        findViewById<Button>(R.id.btn_hysteria_test).setOnClickListener { testHysteria() }
        findViewById<Button>(R.id.btn_test_dns).setOnClickListener { testDns() }
        findViewById<View>(R.id.row_dns_acceleration).setOnClickListener {
            startActivity(Intent(this, DnsAccelerationActivity::class.java))
        }
    }

    private fun selectTab(tab: Int) {
        currentTab = tab
        serviceTab.visibility = if (tab == TAB_SERVICE) View.VISIBLE else View.GONE
        appsTab.visibility = if (tab == TAB_APPS) View.VISIBLE else View.GONE
        settingsTab.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        listOf(
            Triple(R.id.iv_tab_service, R.id.tv_tab_service, tab == TAB_SERVICE),
            Triple(R.id.iv_tab_apps, R.id.tv_tab_apps, tab == TAB_APPS),
            Triple(R.id.iv_tab_settings, R.id.tv_tab_settings, tab == TAB_SETTINGS)
        ).forEach { (iconId, textId, selected) ->
            findViewById<ImageView>(iconId).alpha = if (selected) 1f else 0.5f
            findViewById<TextView>(textId).apply {
                setTextColor(if (selected) COLOR_CYAN else COLOR_MUTED)
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
        }
        when (tab) {
            TAB_SERVICE -> updateOverview()
            TAB_APPS -> {
                updateModeText()
                loadInstalledApps()
            }
            TAB_SETTINGS -> loadConfig()
        }
        stopVisibleJobs()
        startVisibleJobs()
    }

    private fun loadConfig() {
        bypassSwitch.isChecked = prefs.bypassLan
        findViewById<View>(R.id.card_hysteria_config).visibility = View.VISIBLE
    }

    private fun saveConfig() {
        val active = prefs.getActiveProfile()
        if (active.server.isBlank()) {
            Toast.makeText(this, "当前激活线路配置为空，请点击编辑设置", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.bypassLan = bypassSwitch.isChecked
        prefs.saveHysteriaConfig(
            HysteriaConfig(active.server, active.auth, "127.0.0.1:1088", "127.0.0.1:8118")
        )
        applyConfigTransition()
        updateOverview()
        Toast.makeText(this, "配置已保存并应用", Toast.LENGTH_SHORT).show()
    }

    private fun applyConfigTransition() {
        val vpnWasRunning = Socks5VpnService.isServiceRunning
        startService(Intent(this, HysteriaService::class.java).apply { action = HysteriaService.ACTION_RESTART })
        if (vpnWasRunning) {
            startService(Intent(this, Socks5VpnService::class.java).apply { action = Socks5VpnService.ACTION_STOP })
            powerButton.postDelayed({ startVpnService() }, 800)
        }
    }

    private fun toggleVpn() {
        if (Socks5VpnService.isServiceRunning) {
            startService(Intent(this, Socks5VpnService::class.java).apply { action = Socks5VpnService.ACTION_STOP })
            powerButton.postDelayed(::updateVpnUi, 250)
            return
        }
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) startActivityForResult(prepareIntent, REQUEST_VPN_PERMISSION) else startVpnService()
    }

    private fun startVpnService() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, Socks5VpnService::class.java).apply { action = Socks5VpnService.ACTION_START }
        )
        powerButton.postDelayed(::updateVpnUi, 300)
    }

    private fun updateVpnUi() {
        val running = Socks5VpnService.isServiceRunning
        findViewById<TextView>(R.id.tv_power_state).apply {
            text = if (running) "ON" else "OFF"
            setTextColor(if (running) COLOR_CYAN else COLOR_MUTED)
        }
        findViewById<TextView>(R.id.tv_tap_hint).text =
            if (running) "点击关闭世界之窗" else "点击开启世界之窗"
        findViewById<TextView>(R.id.tv_status_text).apply {
            text = if (running) "-  世界已上线  ·  Hello World  -" else "-  世界已离线  ·  Hello Myself  -"
            setTextColor(if (running) COLOR_CYAN else COLOR_MUTED)
        }
        powerButton.setBackgroundResource(if (running) R.drawable.circle_glow else R.drawable.circle_glow_off)
        updateHysteriaStatusUi()
    }

    private fun updateOverview() {
        val active = prefs.getActiveProfile()
        findViewById<TextView>(R.id.tv_overview_proxy).text = "Hysteria 2"
        findViewById<TextView>(R.id.tv_overview_server).text = active.server.ifBlank { "未配置" }
        findViewById<TextView>(R.id.tv_overview_dns).apply {
            text = "启用"
            setTextColor(android.graphics.Color.WHITE)
        }
        findViewById<TextView>(R.id.tv_overview_dns_acceleration).apply {
            val count = DnsProcessor.getHotEntries(dnsHotStatsFile()).size
            text = "$count 项  ›"
            setTextColor(COLOR_CYAN)
        }
        findViewById<TextView>(R.id.tv_overview_mode).apply {
            text = "绕过优先"
            setTextColor(android.graphics.Color.WHITE)
        }
        findViewById<TextView>(R.id.tv_overview_apps).apply {
            text = "${prefs.selectedApps.size} 项"
            setTextColor(android.graphics.Color.WHITE)
        }
    }

    private fun dnsHotStatsFile() = java.io.File(filesDir, "dns_hot_stats.tsv")

    private fun updateModeText() {
        findViewById<TextView>(R.id.tv_mode_title).apply {
            text = "勾选绕过模式"
            setTextColor(COLOR_CYAN)
        }
        findViewById<TextView>(R.id.tv_mode_desc).text = "勾选的应用直连绕过，未勾选走代理"
    }

    private fun startVisibleJobs() {
        if (currentTab == TAB_SERVICE) {
            trafficJob = lifecycleScope.launch {
                while (isActive) {
                    Socks5VpnService.instance?.sampleTraffic()
                    updateTrafficUi()
                    delay(1000)
                }
            }
        }
        if (currentTab == TAB_SETTINGS) {
            lineRttJob = lifecycleScope.launch {
                while (isActive) {
                    if (activatingProfileId == null) {
                        setLineLatency(HysteriaService.currentLineRttMs())
                    }
                    delay(3000)
                }
            }
            statusJob = lifecycleScope.launch {
                while (isActive) {
                    updateHysteriaStatusUi()
                    delay(1000)
                }
            }
        }
    }

    private fun stopVisibleJobs() {
        lineRttJob?.cancel()
        lineRttJob = null
        trafficJob?.cancel(); trafficJob = null
        statusJob?.cancel(); statusJob = null
    }

    private fun updateTrafficUi() {
        val running = Socks5VpnService.isServiceRunning
        val uploadSpeed = if (running) formatSpeed(Socks5VpnService.currentUploadSpeed) else "0.0 B/s"
        val downloadSpeed = if (running) formatSpeed(Socks5VpnService.currentDownloadSpeed) else "0.0 B/s"
        findViewById<TextView>(R.id.tv_traffic_upload).text = buildTrafficText(
            formatBytes(Socks5VpnService.totalBytesSent.get()), uploadSpeed
        )
        findViewById<TextView>(R.id.tv_traffic_download).text = buildTrafficText(
            formatBytes(Socks5VpnService.totalBytesReceived.get()), downloadSpeed
        )
        findViewById<TextView>(R.id.tv_traffic_status).apply {
            text = if (running) "在线" else "离线"
            setTextColor(if (running) COLOR_CYAN else COLOR_MUTED)
        }
        findViewById<View>(R.id.view_live_dot).apply {
            setBackgroundResource(if (running) R.drawable.circle_glow_green else R.drawable.circle_glow_red)
            alpha = 1f
        }
    }

    private fun buildTrafficText(bytes: String, speed: String): SpannableStringBuilder =
        SpannableStringBuilder().apply {
            append(bytes)
            val slashStart = length
            append("  /  ")
            val speedStart = length
            append(speed)
            setSpan(ForegroundColorSpan(android.graphics.Color.WHITE), 0, slashStart, 0)
            setSpan(ForegroundColorSpan(COLOR_FAINT), slashStart, speedStart, 0)
            setSpan(ForegroundColorSpan(COLOR_CYAN), speedStart, length, 0)
        }

    private fun formatSpeed(bytes: Long): String = formatValue(bytes, arrayOf("B/s", "KB/s", "MB/s", "GB/s"))

    private fun formatBytes(bytes: Long): String = formatValue(bytes, arrayOf("B", "KB", "MB", "GB", "TB"))

    private fun formatValue(value: Long, units: Array<String>): String {
        if (value <= 0) return "0.0 ${units[0]}"
        var scaled = value.toDouble()
        var index = 0
        while (scaled >= 1024 && index < units.lastIndex) {
            scaled /= 1024
            index++
        }
        return String.format(java.util.Locale.US, "%.1f %s", scaled, units[index])
    }

    private fun updateHysteriaStatusUi() {
        val running = HysteriaService.isRunning
        lifecycleScope.launch {
            val portReady = running && withContext(Dispatchers.IO) { isLocalPortListening(1088) }
            findViewById<TextView>(R.id.tv_hysteria_status).apply {
                text = when {
                    portReady -> "进程:正常  |  端口:正常"
                    running -> "进程:正常  |  端口:异常"
                    else -> "进程:未启动  |  端口:—"
                }
                setTextColor(android.graphics.Color.WHITE)
            }
            findViewById<TextView>(R.id.tv_hy_s5_listen).text = "S5 1088  |  HTTP 8118"
            if (activatingProfileId == null) {
                setLineStatus(if (portReady) "已激活" else "未激活")
            }
        }
    }

    private fun isLocalPortListening(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300); true }
    } catch (_: Exception) { false }

    private suspend fun measureGoogleLatency(): Long? = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            val host = "www.google.com"
            val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            Socks5Client.establishTunnel("127.0.0.1", 1088, host, 443, timeoutMs = 2500).use { socket ->
                (factory.createSocket(socket, host, 443, true) as javax.net.ssl.SSLSocket).use { tls ->
                    tls.soTimeout = 2500
                    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    tls.startHandshake()
                    tls.outputStream.write(
                        "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    )
                    tls.outputStream.flush()
                    if (tls.inputStream.read() == -1) return@withContext null
                }
            }
            (System.nanoTime() - start) / 1_000_000
        } catch (_: Exception) { null }
    }

    private fun setLineStatus(status: String) {
        findViewById<TextView>(R.id.tv_active_profile_status).apply {
            text = status
            setTextColor(android.graphics.Color.WHITE)
        }
    }

    private fun setLineLatency(latency: Long?) {
        findViewById<TextView>(R.id.tv_active_profile_latency).apply {
            text = latency?.let { "$it ms" } ?: "—"
            setTextColor(android.graphics.Color.WHITE)
        }
    }

    private fun testHysteria() {
        val button = findViewById<Button>(R.id.btn_hysteria_test)
        val result = findViewById<TextView>(R.id.tv_hysteria_test_result)
        val latency = findViewById<TextView>(R.id.tv_hysteria_latency_result)
        button.isEnabled = false
        result.text = "测试中"
        latency.text = "—"
        lifecycleScope.launch {
            val value = measureGoogleLatency()
            result.text = if (value != null) "正常" else "失败"
            latency.text = value?.let { "$it ms" } ?: "--"
            button.isEnabled = true
        }
    }

    private fun testDns() {
        val domain = findViewById<EditText>(R.id.et_test_domain).text.toString().trim().ifBlank { "google.com" }
        val button = findViewById<Button>(R.id.btn_test_dns)
        val directView = findViewById<TextView>(R.id.tv_dns_direct_result)
        val secureView = findViewById<TextView>(R.id.tv_dns_socks_result)
        button.isEnabled = false
        button.text = "测试中"
        directView.text = "测试中"
        secureView.text = "测试中"
        lifecycleScope.launch {
            val directResult = withContext(Dispatchers.IO) {
                runCatching {
                    java.net.InetAddress.getAllByName(domain)
                        .mapNotNull { it.hostAddress }
                        .firstOrNull()
                        ?: error("未返回地址")
                }
            }
            val secureResult = withContext(Dispatchers.IO) {
                var result: Result<String> = Result.failure(IllegalStateException("未返回 IPv4 地址"))
                for (dnsServer in listOf("1.1.1.1", "8.8.8.8")) {
                    val attempt = runCatching {
                        Socks5Client.resolveDomainOverSocks(
                            "127.0.0.1",
                            1088,
                            domain,
                            dnsServer,
                            timeoutMs = 5000
                        ).firstOrNull() ?: error("未返回 IPv4 地址")
                    }
                    result = attempt
                    if (attempt.isSuccess) break
                }
                result
            }
            directView.text = directResult.getOrElse { "解析失败" }
            secureView.text = secureResult.getOrElse { "解析失败" }
            button.text = "测试"
            button.isEnabled = true
        }
    }

    private fun setupProfilesSpinner() {
        val profiles = prefs.getHysteriaProfiles()
        updatingSpinner = true
        profileSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, profiles.map { it.name })
        profileSpinner.setSelection(profiles.indexOfFirst { it.id == prefs.getActiveProfileId() }.coerceAtLeast(0), false)
        updatingSpinner = false
        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingSpinner || position !in profiles.indices) return
                val profile = profiles[position]
                if (profile.id == prefs.getActiveProfileId()) return
                activateProfile(profile)
            }
        }
        updateActiveProfileDisplay()
    }

    private fun activateProfile(profile: HysteriaProfile) {
        profileActivationJob?.cancel()
        activatingProfileId = profile.id
        prefs.setActiveProfileId(profile.id)
        loadConfig()
        updateOverview()
        setLineStatus("激活中")
        setLineLatency(null)

        startService(Intent(this, HysteriaService::class.java).apply {
            action = if (HysteriaService.isRunning) HysteriaService.ACTION_RESTART else HysteriaService.ACTION_START
        })

        profileActivationJob = lifecycleScope.launch {
            var verifiedLatency: Long? = null
            for (attempt in 0 until PROFILE_ACTIVATION_ATTEMPTS) {
                if (prefs.getActiveProfileId() != profile.id) return@launch
                delay(PROFILE_ACTIVATION_RETRY_MS)
                verifiedLatency = measureGoogleLatency()
                if (verifiedLatency != null) break
            }
            if (prefs.getActiveProfileId() == profile.id) {
                if (verifiedLatency != null) {
                    setLineStatus("已激活")
                } else {
                    setLineStatus("激活失败")
                    setLineLatency(null)
                }
                updateOverview()
            }
            if (activatingProfileId == profile.id) activatingProfileId = null
        }
    }

    private fun updateActiveProfileDisplay() {
        setLineStatus(if (HysteriaService.isRunning) "已激活" else "未激活")
    }

    private fun showProfileDialog(existing: HysteriaProfile?) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 0)
        }
        val name = EditText(this).apply { hint = "线路名称"; setText(existing?.name.orEmpty()) }
        val server = EditText(this).apply {
            hint = "服务器地址"
            setText(existing?.server.orEmpty().replace(Regex(":\\d+$"), ""))
        }
        val auth = EditText(this).apply { hint = "认证信息"; setText(existing?.auth.orEmpty()) }
        container.addView(name); container.addView(server); container.addView(auth)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加线路" else "编辑线路")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                if (name.text.isBlank() || server.text.isBlank()) return@setPositiveButton
                val serverAddress = server.text.toString().trim().replace(Regex(":\\d+$"), "") + ":443"
                val profiles = prefs.getHysteriaProfiles()
                val profile = existing?.copy(
                    name = name.text.toString().trim(),
                    server = serverAddress,
                    auth = auth.text.toString()
                ) ?: HysteriaProfile(UUID.randomUUID().toString(), name.text.toString().trim(), serverAddress, auth.text.toString())
                val index = profiles.indexOfFirst { it.id == profile.id }
                if (index >= 0) profiles[index] = profile else profiles += profile
                prefs.saveHysteriaProfiles(profiles)
                prefs.setActiveProfileId(profile.id)
                setupProfilesSpinner()
                updateOverview()
            }.show()
    }

    private fun showDeleteProfileDialog() {
        val profiles = prefs.getHysteriaProfiles()
        if (profiles.size <= 1) {
            Toast.makeText(this, "至少保留一条线路", Toast.LENGTH_SHORT).show()
            return
        }
        val active = prefs.getActiveProfile()
        AlertDialog.Builder(this)
            .setTitle("删除线路")
            .setMessage("确定删除“${active.name}”吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val remaining = profiles.filterNot { it.id == active.id }
                prefs.saveHysteriaProfiles(remaining)
                prefs.setActiveProfileId(remaining.first().id)
                setupProfilesSpinner()
                updateOverview()
            }.show()
    }

    private fun loadInstalledApps() {
        lifecycleScope.launch {
            val selected = prefs.selectedApps
            val apps = withContext(Dispatchers.IO) {
                packageManager.getInstalledApplications(0).asSequence()
                    .filter { it.packageName != packageName }
                    .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null || it.packageName in selected }
                    .map { AppInfo(it.packageName, packageManager.getApplicationLabel(it).toString(), null, it.packageName in selected) }
                    .toList()
            }
            appAdapter.setApps(apps)
        }
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION_PERMISSION)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_PERMISSION && resultCode == RESULT_OK) startVpnService()
    }

    companion object {
        private const val TAB_SERVICE = 1
        private const val TAB_APPS = 2
        private const val TAB_SETTINGS = 3
        private const val REQUEST_VPN_PERMISSION = 2026
        private const val REQUEST_NOTIFICATION_PERMISSION = 2027
        private const val PROFILE_ACTIVATION_ATTEMPTS = 6
        private const val PROFILE_ACTIVATION_RETRY_MS = 700L
        private const val COLOR_CYAN = 0xFF00E5FF.toInt()
        private const val COLOR_MUTED = 0x88FFFFFF.toInt()
        private const val COLOR_FAINT = 0x44FFFFFF
    }
}
