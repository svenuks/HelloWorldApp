package com.example.socks5vpn.prefs

import android.content.Context
import android.util.Log
import com.example.socks5vpn.data.HysteriaConfig
import com.example.socks5vpn.data.HysteriaProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class PrefsManager(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getHysteriaProfiles(): MutableList<HysteriaProfile> {
        val profiles = mutableListOf<HysteriaProfile>()
        val json = prefs.getString(KEY_HYSTERIA_PROFILES, null)
        if (!json.isNullOrEmpty()) {
            try {
                val array = JSONArray(json)
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    profiles += HysteriaProfile(
                        id = item.optString("id", UUID.randomUUID().toString()),
                        name = item.optString("name", context.getString(com.example.socks5vpn.R.string.default_profile_name)),
                        server = item.optString("server", ""),
                        auth = item.optString("auth", ""),
                        sni = item.optString("sni", ""),
                        insecure = item.optBoolean("insecure", true)
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse profiles: ${e.message}")
            }
        }
        if (profiles.isEmpty()) {
            val profile = HysteriaProfile(
                id = "default-1",
                name = "vps-us-la",
                server = prefs.getString(KEY_HYSTERIA_SERVER, "").orEmpty(),
                auth = prefs.getString(KEY_HYSTERIA_AUTH, "").orEmpty()
            )
            profiles += profile
            saveHysteriaProfiles(profiles)
            setActiveProfileId(profile.id)
        }
        return profiles
    }

    fun saveHysteriaProfiles(profiles: List<HysteriaProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject().apply {
                put("id", profile.id)
                put("name", profile.name)
                put("server", profile.server)
                put("auth", profile.auth)
                put("sni", profile.sni)
                put("insecure", profile.insecure)
            })
        }
        prefs.edit().putString(KEY_HYSTERIA_PROFILES, array.toString()).apply()
    }

    fun getActiveProfileId(): String {
        val profiles = getHysteriaProfiles()
        val saved = prefs.getString(KEY_ACTIVE_PROFILE_ID, null)
        if (saved != null && profiles.any { it.id == saved }) return saved
        return profiles.firstOrNull()?.id.orEmpty().also(::setActiveProfileId)
    }

    fun setActiveProfileId(id: String) {
        prefs.edit().putString(KEY_ACTIVE_PROFILE_ID, id).apply()
    }

    fun getActiveProfile(): HysteriaProfile {
        val profiles = getHysteriaProfiles()
        return profiles.firstOrNull { it.id == getActiveProfileId() } ?: profiles.first()
    }

    fun saveHysteriaConfig(config: HysteriaConfig) {
        val active = getActiveProfile().apply {
            server = config.server
            auth = config.auth
        }
        val profiles = getHysteriaProfiles()
        val index = profiles.indexOfFirst { it.id == active.id }
        if (index >= 0) profiles[index] = active else profiles += active
        saveHysteriaProfiles(profiles)
        prefs.edit()
            .putString(KEY_HYSTERIA_SERVER, config.server)
            .putString(KEY_HYSTERIA_AUTH, config.auth)
            .putString(KEY_HYSTERIA_SOCKS5, config.socks5Listen)
            .putString(KEY_HYSTERIA_HTTP, config.httpListen)
            .apply()
    }

    fun getHysteriaConfig(): HysteriaConfig {
        val active = getActiveProfile()
        val socks5 = normalizeLoopbackListen(
            prefs.getString(KEY_HYSTERIA_SOCKS5, "127.0.0.1:1088") ?: "127.0.0.1:1088",
            "127.0.0.1:1088"
        )
        val http = normalizeLoopbackListen(
            prefs.getString(KEY_HYSTERIA_HTTP, "127.0.0.1:8118") ?: "127.0.0.1:8118",
            "127.0.0.1:8118"
        )
        return HysteriaConfig(
            server = active.server,
            auth = active.auth,
            socks5Listen = socks5,
            httpListen = http,
            sni = active.sni,
            insecure = active.insecure
        )
    }

    private fun normalizeLoopbackListen(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        return if (trimmed.startsWith("0.0.0.0:")) {
            "127.0.0.1:" + trimmed.removePrefix("0.0.0.0:")
        } else {
            trimmed
        }
    }

    var routeDns: Boolean
        get() = prefs.getBoolean(KEY_ROUTE_DNS, true)
        set(value) { prefs.edit().putBoolean(KEY_ROUTE_DNS, value).apply() }

    var bypassLan: Boolean
        get() = prefs.getBoolean(KEY_BYPASS_LAN, true)
        set(value) { prefs.edit().putBoolean(KEY_BYPASS_LAN, value).apply() }

    var selectedApps: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED_APPS, emptySet()) ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_SELECTED_APPS, value).apply() }

    fun migrateSelectedAppsToBypassModeIfNeeded() {
        if (prefs.getInt(KEY_APP_SPLIT_MODE_VERSION, 1) >= APP_SPLIT_MODE_BYPASS_VERSION) return
        prefs.edit()
            .remove(KEY_SELECTED_APPS)
            .putInt(KEY_APP_SPLIT_MODE_VERSION, APP_SPLIT_MODE_BYPASS_VERSION)
            .apply()
    }

    fun addApp(packageName: String) {
        selectedApps = selectedApps.toMutableSet().apply { add(packageName) }
    }

    fun removeApp(packageName: String) {
        selectedApps = selectedApps.toMutableSet().apply { remove(packageName) }
    }

    companion object {
        private const val TAG = "PrefsManager"
        private const val PREFS_NAME = "socks5_vpn_prefs"
        private const val KEY_SELECTED_APPS = "proxy_selected_apps"
        private const val KEY_ROUTE_DNS = "route_dns"
        private const val KEY_BYPASS_LAN = "bypass_lan"
        private const val KEY_HYSTERIA_SERVER = "hysteria_server"
        private const val KEY_HYSTERIA_AUTH = "hysteria_auth"
        private const val KEY_HYSTERIA_SOCKS5 = "hysteria_socks5"
        private const val KEY_HYSTERIA_HTTP = "hysteria_http"
        private const val KEY_HYSTERIA_PROFILES = "hysteria_profiles"
        private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
        private const val KEY_APP_SPLIT_MODE_VERSION = "app_split_mode_version"
        private const val APP_SPLIT_MODE_BYPASS_VERSION = 3
    }
}
