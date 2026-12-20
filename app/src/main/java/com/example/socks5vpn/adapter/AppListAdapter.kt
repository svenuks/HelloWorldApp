package com.example.socks5vpn.adapter

import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.socks5vpn.R
import com.example.socks5vpn.data.AppInfo
import kotlinx.coroutines.*

class AppListAdapter(
    private var allApps: List<AppInfo> = emptyList(),
    private val onItemClick: (AppInfo) -> Unit
) : RecyclerView.Adapter<AppListAdapter.AppViewHolder>() {

    private var displayApps: List<AppInfo> = allApps
    private var currentQuery: String = ""
    private var selectedOnly: Boolean = false
    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val iconCache = LruCache<String, Drawable>(128)

    private fun sorted(list: List<AppInfo>): List<AppInfo> =
        list.sortedWith(compareByDescending<AppInfo> { it.isSelected }.thenBy { it.name.lowercase() })

    fun setApps(apps: List<AppInfo>) {
        allApps = sorted(apps)
        applyFilter(currentQuery)
    }

    fun filter(query: String) {
        currentQuery = query
        applyFilter(query)
    }

    fun setSelectedOnly(enabled: Boolean) {
        if (selectedOnly == enabled) return
        selectedOnly = enabled
        applyFilter(currentQuery)
    }

    fun clear() {
        adapterScope.cancel()
        iconCache.evictAll()
    }

    private fun applyFilter(query: String) {
        val oldList = displayApps
        val filtered = allApps.asSequence()
            .filter { !selectedOnly || it.isSelected }
            .filter {
                query.isEmpty() ||
                    it.name.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
            .toList()
        val newList = sorted(filtered)
        displayApps = newList

        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = newList.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldList[oldPos].packageName == newList[newPos].packageName

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldList[oldPos].isSelected == newList[newPos].isSelected &&
                    oldList[oldPos].name == newList[newPos].name
        })
        diff.dispatchUpdatesTo(this)
    }

    private fun reSort() {
        allApps = sorted(allApps)
        applyFilter(currentQuery)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return AppViewHolder(view, adapterScope, iconCache)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        val app = displayApps[position]
        holder.bind(app)
        holder.cbSelect.setOnClickListener {
            app.isSelected = holder.cbSelect.isChecked
            onItemClick(app)
            reSort()
        }
    }

    override fun getItemCount(): Int = displayApps.size

    override fun onViewRecycled(holder: AppViewHolder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    class AppViewHolder(
        itemView: View,
        private val scope: CoroutineScope,
        private val iconCache: LruCache<String, Drawable>
    ) : RecyclerView.ViewHolder(itemView) {
        val ivIcon: ImageView = itemView.findViewById(R.id.iv_app_icon)
        val tvName: TextView = itemView.findViewById(R.id.tv_app_name)
        val tvPackage: TextView = itemView.findViewById(R.id.tv_package_name)
        val cbSelect: CheckBox = itemView.findViewById(R.id.cb_select)
        private var iconJob: Job? = null
        private var boundPackage: String? = null

        fun bind(app: AppInfo) {
            boundPackage = app.packageName
            tvName.text = app.name
            tvPackage.text = app.packageName
            cbSelect.isChecked = app.isSelected

            val cached = app.icon ?: iconCache.get(app.packageName)
            if (cached != null) {
                iconJob?.cancel()
                ivIcon.setImageDrawable(cached)
            } else {
                ivIcon.setImageResource(android.R.drawable.sym_def_app_icon)
                iconJob?.cancel()
                iconJob = scope.launch {
                    val icon = withContext(Dispatchers.IO) {
                        runCatching {
                            itemView.context.packageManager.getApplicationIcon(app.packageName)
                        }.getOrNull()
                    }
                    if (icon != null) {
                        iconCache.put(app.packageName, icon)
                        if (boundPackage == app.packageName) {
                            ivIcon.setImageDrawable(icon)
                        }
                    }
                }
            }
        }

        fun recycle() {
            iconJob?.cancel()
            iconJob = null
            boundPackage = null
            cbSelect.setOnClickListener(null)
        }
    }
}
