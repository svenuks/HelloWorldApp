package com.example.socks5vpn.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.socks5vpn.R
import com.example.socks5vpn.adapter.AppListAdapter
import com.example.socks5vpn.data.AppInfo
import com.example.socks5vpn.prefs.PrefsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppSelectorActivity : AppCompatActivity() {
    private lateinit var prefs: PrefsManager
    private lateinit var adapter: AppListAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_selector)
        prefs = PrefsManager(this)

        findViewById<TextView>(R.id.tv_mode_title).text = getString(R.string.app_mode_bypass_title)
        findViewById<TextView>(R.id.tv_mode_desc).text = getString(R.string.app_mode_bypass_desc_detail)
        findViewById<android.view.View>(R.id.btn_back).setOnClickListener { finish() }

        adapter = AppListAdapter { app ->
            if (app.isSelected) prefs.addApp(app.packageName) else prefs.removeApp(app.packageName)
            setResult(RESULT_OK, Intent())
        }
        findViewById<RecyclerView>(R.id.rv_apps).apply {
            layoutManager = LinearLayoutManager(this@AppSelectorActivity)
            adapter = this@AppSelectorActivity.adapter
            setHasFixedSize(true)
        }
        findViewById<EditText>(R.id.et_search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    override fun onResume() {
        super.onResume()
        loadInstalledApps()
    }

    private fun loadInstalledApps() {
        lifecycleScope.launch {
            val selected = prefs.selectedApps
            val apps = withContext(Dispatchers.IO) {
                packageManager.getInstalledApplications(0)
                    .asSequence()
                    .filter { it.packageName != packageName }
                    .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null || it.packageName in selected }
                    .map { info ->
                        AppInfo(
                            packageName = info.packageName,
                            name = packageManager.getApplicationLabel(info).toString(),
                            icon = null,
                            isSelected = info.packageName in selected
                        )
                    }
                    .toList()
            }
            adapter.setApps(apps)
        }
    }
}
