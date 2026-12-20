package com.example.socks5vpn.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import com.example.socks5vpn.update.ReleaseInfo
import com.example.socks5vpn.update.UpdateCheckResult
import com.example.socks5vpn.update.UpdateChecker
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
        if (UpdateChecker.shouldAutoCheck(this)) {
            checkForUpdates(manual = false)
        }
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

    override fun onDestroy() {
        appAdapter.clear()
        super.onDestroy()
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
        val etSearch = findViewById<EditText>(R.id.et_search)
        val btnClearSearch = findViewById<View>(R.id.btn_clear_search)
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                btnClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                appAdapter.filter(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        btnClearSearch.setOnClickListener { etSearch.text.clear() }
        findViewById<TextView>(R.id.tv_app_version).text =
            getString(R.string.update_current_version, currentVersionName())
    }

    private fun setupListeners() {
        findViewById<View>(R.id.layout_tab_btn_service).setOnClickListener { selectTab(TAB_SERVICE) }
        findViewById<View>(R.id.layout_tab_btn_apps).setOnClickListener { selectTab(TAB_APPS) }
        findViewById<View>(R.id.layout_tab_btn_settings).setOnClickListener { selectTab(TAB_SETTINGS) }
        powerButton.setOnClickListener { toggleVpn() }
        findViewById<Button>(R.id.btn_save_config).setOnClickListener { saveConfig() }
        findViewById<Button>(R.id.btn_apply_routing).setOnClickListener {
            findViewById<EditText>(R.id.et_search).text.clear()
            applyConfigTransition()
            updateOverview()
            Toast.makeText(this, getString(R.string.toast_routing_applied), Toast.LENGTH_SHORT).show()
        }
        findViewById<CheckBox>(R.id.cb_selected_only).setOnCheckedChangeListener { _, checked ->
            appAdapter.setSelectedOnly(checked)
        }
        findViewById<Button>(R.id.btn_add_profile).setOnClickListener { showProfileDialog(null) }
        findViewById<Button>(R.id.btn_edit_profile).setOnClickListener { showProfileDialog(prefs.getActiveProfile()) }
        findViewById<Button>(R.id.btn_delete_profile).setOnClickListener { showDeleteProfileDialog() }
        findViewById<Button>(R.id.btn_hysteria_test).setOnClickListener { testHysteria() }
        findViewById<Button>(R.id.btn_test_dns).setOnClickListener { testDns() }
        findViewById<Button>(R.id.btn_check_update).setOnClickListener { checkForUpdates(manual = true) }
        findViewById<View>(R.id.row_dns_acceleration).setOnClickListener {
            startActivity(Intent(this, DnsAccelerationActivity::class.java))
        }
        findViewById<View>(R.id.row_bypass_list).setOnClickListener {
            selectTab(TAB_APPS)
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
            Toast.makeText(this, getString(R.string.toast_active_profile_empty), Toast.LENGTH_SHORT).show()
            return
        }
        prefs.bypassLan = bypassSwitch.isChecked
        prefs.saveHysteriaConfig(
            HysteriaConfig(active.server, active.auth, "127.0.0.1:1088", "0.0.0.0:8118")
        )
        applyConfigTransition()
        updateOverview()
        Toast.makeText(this, getString(R.string.toast_config_saved), Toast.LENGTH_SHORT).show()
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
        val turningOn = !Socks5VpnService.isServiceRunning
        powerButton.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        playPowerToggleEffect(turningOn)
        if (Socks5VpnService.isServiceRunning) {
            startService(Intent(this, Socks5VpnService::class.java).apply { action = Socks5VpnService.ACTION_STOP })
            powerButton.postDelayed(::updateVpnUi, 250)
            return
        }
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) startActivityForResult(prepareIntent, REQUEST_VPN_PERMISSION) else startVpnService()
    }

    private fun playPowerToggleEffect(turningOn: Boolean) {
        // Gentle spring press feedback on the main dial
        powerButton.animate().cancel()
        powerButton.scaleX = 0.92f
        powerButton.scaleY = 0.92f
        powerButton.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.3f))
            .start()

        // Concentric water-ripple wave effect behind the dial
        findViewById<WaterRippleView>(R.id.view_water_ripple).let { water ->
            if (turningOn) water.triggerOn() else water.triggerOff()
        }

        // Gentle fade on status and hint text
        listOf(R.id.tv_power_state, R.id.tv_tap_hint, R.id.tv_status_text).forEach { id ->
            findViewById<View>(id).apply {
                animate().cancel()
                alpha = 0.35f
                animate().alpha(1f).setDuration(280L).start()
            }
        }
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
            if (running) getString(R.string.tap_to_stop) else getString(R.string.tap_to_start)
        findViewById<TextView>(R.id.tv_status_text).apply {
            text = if (running) getString(R.string.status_online) else getString(R.string.status_offline)
            setTextColor(if (running) COLOR_CYAN else COLOR_MUTED)
        }
        powerButton.setBackgroundResource(if (running) R.drawable.circle_glow else R.drawable.circle_glow_off)
        updateHysteriaStatusUi()
    }

    private fun updateOverview() {
        val active = prefs.getActiveProfile()
        findViewById<TextView>(R.id.tv_overview_proxy).text = "Hysteria 2"
        findViewById<TextView>(R.id.tv_overview_server).text = active.server.ifBlank { getString(R.string.not_configured) }
        findViewById<TextView>(R.id.tv_overview_dns).apply {
            text = getString(R.string.enabled)
            setTextColor(android.graphics.Color.WHITE)
        }
        findViewById<TextView>(R.id.tv_overview_dns_acceleration).apply {
            val count = DnsProcessor.getHotEntries(dnsHotStatsFile()).size
            text = getString(R.string.item_count_arrow, count)
            setTextColor(COLOR_CYAN)
        }
        findViewById<TextView>(R.id.tv_overview_mode).apply {
            text = getString(R.string.bypass_priority)
            setTextColor(android.graphics.Color.WHITE)
        }
        findViewById<TextView>(R.id.tv_overview_apps).apply {
            text = getString(R.string.item_count_arrow, prefs.selectedApps.size)
            setTextColor(COLOR_CYAN)
        }
    }

    private fun dnsHotStatsFile() = java.io.File(filesDir, "dns_hot_stats.tsv")

    private fun updateModeText() {
        findViewById<TextView>(R.id.tv_mode_title).apply {
            text = getString(R.string.app_mode_bypass_title)
            setTextColor(COLOR_CYAN)
        }
        findViewById<TextView>(R.id.tv_mode_desc).text = getString(R.string.app_mode_bypass_desc)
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
            text = if (running) getString(R.string.state_online) else getString(R.string.state_offline)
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
                    portReady -> getString(R.string.process_port_ok)
                    running -> getString(R.string.process_ok_port_bad)
                    else -> getString(R.string.process_stopped_port_dash)
                }
                setTextColor(android.graphics.Color.WHITE)
            }
            findViewById<TextView>(R.id.tv_hy_s5_listen).text = "S5 1088  |  HTTP 8118"
            if (activatingProfileId == null) {
                setLineStatus(if (portReady) getString(R.string.profile_active) else getString(R.string.profile_inactive))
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
        result.text = getString(R.string.testing)
        latency.text = "—"
        lifecycleScope.launch {
            val value = measureGoogleLatency()
            result.text = if (value != null) getString(R.string.test_ok) else getString(R.string.test_failed)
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
        button.text = getString(R.string.testing)
        directView.text = getString(R.string.testing)
        secureView.text = getString(R.string.testing)
        lifecycleScope.launch {
            val directResult = withContext(Dispatchers.IO) {
                runCatching {
                    java.net.InetAddress.getAllByName(domain)
                        .mapNotNull { it.hostAddress }
                        .firstOrNull()
                        ?: error(getString(R.string.dns_no_address))
                }
            }
            val secureResult = withContext(Dispatchers.IO) {
                var result: Result<String> = Result.failure(IllegalStateException(getString(R.string.dns_no_ipv4)))
                for (dnsServer in listOf("1.1.1.1", "8.8.8.8")) {
                    val attempt = runCatching {
                        Socks5Client.resolveDomainOverSocks(
                            "127.0.0.1",
                            1088,
                            domain,
                            dnsServer,
                            timeoutMs = 5000
                        ).firstOrNull() ?: error(getString(R.string.dns_no_ipv4))
                    }
                    result = attempt
                    if (attempt.isSuccess) break
                }
                result
            }
            directView.text = directResult.getOrElse { getString(R.string.dns_resolve_failed) }
            secureView.text = secureResult.getOrElse { getString(R.string.dns_resolve_failed) }
            button.text = getString(R.string.btn_test)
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
        setLineStatus(getString(R.string.profile_activating))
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
                    setLineStatus(getString(R.string.profile_active))
                } else {
                    setLineStatus(getString(R.string.profile_activation_failed))
                    setLineLatency(null)
                }
                updateOverview()
            }
            if (activatingProfileId == profile.id) activatingProfileId = null
        }
    }

    private fun updateActiveProfileDisplay() {
        setLineStatus(if (HysteriaService.isRunning) getString(R.string.profile_active) else getString(R.string.profile_inactive))
    }

    private fun showProfileDialog(existing: HysteriaProfile?) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 0)
        }
        val name = EditText(this).apply { hint = getString(R.string.hint_profile_name); setText(existing?.name.orEmpty()) }
        val server = EditText(this).apply {
            hint = getString(R.string.hint_server_address)
            setText(existing?.server.orEmpty().replace(Regex(":\\d+$"), ""))
        }
        val auth = EditText(this).apply { hint = getString(R.string.hint_auth_info); setText(existing?.auth.orEmpty()) }
        val sni = EditText(this).apply { hint = getString(R.string.hint_tls_sni); setText(existing?.sni.orEmpty()) }
        val insecure = CheckBox(this).apply {
            text = getString(R.string.label_allow_insecure_tls)
            isChecked = existing?.insecure ?: true
        }
        container.addView(name); container.addView(server); container.addView(auth)
        container.addView(sni); container.addView(insecure)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) getString(R.string.dialog_add_profile) else getString(R.string.dialog_edit_profile))
            .setView(container)
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .setPositiveButton(getString(R.string.btn_save)) { _, _ ->
                if (name.text.isBlank() || server.text.isBlank()) return@setPositiveButton
                val serverAddress = server.text.toString().trim().replace(Regex(":\\d+$"), "") + ":443"
                val profiles = prefs.getHysteriaProfiles()
                val profile = existing?.copy(
                    name = name.text.toString().trim(),
                    server = serverAddress,
                    auth = auth.text.toString(),
                    sni = sni.text.toString().trim(),
                    insecure = insecure.isChecked
                ) ?: HysteriaProfile(
                    id = UUID.randomUUID().toString(),
                    name = name.text.toString().trim(),
                    server = serverAddress,
                    auth = auth.text.toString(),
                    sni = sni.text.toString().trim(),
                    insecure = insecure.isChecked
                )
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
            Toast.makeText(this, getString(R.string.toast_keep_one_profile), Toast.LENGTH_SHORT).show()
            return
        }
        val active = prefs.getActiveProfile()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_delete_profile))
            .setMessage(getString(R.string.dialog_delete_profile_msg, active.name))
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .setPositiveButton(getString(R.string.btn_delete)) { _, _ ->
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
                val installed = packageManager.getInstalledApplications(0)
                val installedPkgs = installed.mapTo(mutableSetOf()) { it.packageName }
                // Prune ghost/uninstalled packages so Bypass List count stays accurate.
                val ghosts = selected.filter { it !in installedPkgs }
                ghosts.forEach { prefs.removeApp(it) }
                val activeSelected = selected - ghosts.toSet()

                installed.asSequence()
                    .filter { it.packageName != packageName }
                    .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null || it.packageName in activeSelected }
                    .map { AppInfo(it.packageName, packageManager.getApplicationLabel(it).toString(), null, it.packageName in activeSelected) }
                    .toList()
            }
            appAdapter.setApps(apps)
            updateOverview()
        }
    }

    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
    } catch (_: Exception) {
        "0.0.0"
    }

    private fun checkForUpdates(manual: Boolean) {
        val button = findViewById<Button>(R.id.btn_check_update)
        if (manual) {
            button.isEnabled = false
            button.text = getString(R.string.update_checking)
        }
        val currentVersion = currentVersionName()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                UpdateChecker.checkLatestRelease(currentVersion)
            }
            UpdateChecker.markChecked(this@MainActivity)
            if (manual) {
                button.isEnabled = true
                button.text = getString(R.string.update_btn_check)
            }
            when (result) {
                is UpdateCheckResult.Available -> showUpdateDialog(result.release)
                is UpdateCheckResult.UpToDate -> {
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_up_to_date, result.currentVersion),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_check_failed, result.message),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        val message = release.notes.ifBlank { getString(R.string.update_available_fallback) }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, release.version))
            .setMessage(message)
            .setNegativeButton(getString(R.string.update_btn_later), null)
            .setPositiveButton(getString(R.string.update_btn_download)) { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
            }
            .show()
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
