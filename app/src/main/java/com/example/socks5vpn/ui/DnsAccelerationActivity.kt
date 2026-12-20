package com.example.socks5vpn.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.socks5vpn.R
import com.example.socks5vpn.protocol.DnsProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.NumberFormat

class DnsAccelerationActivity : AppCompatActivity() {
    private val adapter = DnsHotListAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dns_acceleration)

        findViewById<View>(R.id.btn_dns_back).setOnClickListener { finish() }
        findViewById<RecyclerView>(R.id.rv_dns_acceleration).apply {
            layoutManager = LinearLayoutManager(this@DnsAccelerationActivity)
            adapter = this@DnsAccelerationActivity.adapter
            setHasFixedSize(true)
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                DnsProcessor.getHotEntries(File(filesDir, "dns_hot_stats.tsv"))
            }
            adapter.submit(entries)
            findViewById<TextView>(R.id.tv_dns_acceleration_count).text =
                getString(R.string.item_count, entries.size)
            findViewById<TextView>(R.id.tv_dns_acceleration_empty).visibility =
                if (entries.isEmpty()) View.VISIBLE else View.GONE
        }
    }
}

private class DnsHotListAdapter : RecyclerView.Adapter<DnsHotListAdapter.ViewHolder>() {
    private var entries: List<DnsProcessor.HotEntry> = emptyList()
    private val numberFormat = NumberFormat.getIntegerInstance()

    fun submit(items: List<DnsProcessor.HotEntry>) {
        entries = items
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_dns_acceleration, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entry = entries[position]
        holder.domain.text = entry.domain
        holder.type.text = queryTypeLabel(entry.qType)
        holder.hits.text =
            holder.itemView.context.getString(R.string.dns_accel_hits, numberFormat.format(entry.hitCount))
    }

    override fun getItemCount(): Int = entries.size

    private fun queryTypeLabel(qType: Int): String = when (qType) {
        1 -> "A"
        28 -> "AAAA"
        5 -> "CNAME"
        15 -> "MX"
        16 -> "TXT"
        33 -> "SRV"
        64 -> "SVCB"
        65 -> "HTTPS"
        else -> "TYPE $qType"
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val domain: TextView = view.findViewById(R.id.tv_dns_domain)
        val type: TextView = view.findViewById(R.id.tv_dns_type)
        val hits: TextView = view.findViewById(R.id.tv_dns_hits)
    }
}
