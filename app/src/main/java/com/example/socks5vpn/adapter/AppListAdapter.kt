package com.example.socks5vpn.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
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

    /** 排序规则：已选 → 置顶，同组内按名称字母序 */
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

    private fun applyFilter(query: String) {
        val source = if (query.isEmpty()) allApps else allApps.filter {
            it.name.contains(query, ignoreCase = true) ||
            it.packageName.contains(query, ignoreCase = true)
        }
        displayApps = sorted(source)
        notifyDataSetChanged()
    }

    /** toggle 后重排，让新勾选的应用浮到顶部 */
    private fun reSort() {
        allApps = sorted(allApps)
        applyFilter(currentQuery)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return AppViewHolder(view)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        val app = displayApps[position]
        holder.bind(app)
        // 只有点击 CheckBox 才切换状态，避免点应用名/包名时误操作
        holder.cbSelect.setOnClickListener {
            app.isSelected = holder.cbSelect.isChecked
            onItemClick(app)
            reSort() // 切换后立即重排，已选置顶
        }
    }

    override fun getItemCount(): Int = displayApps.size

    override fun onViewRecycled(holder: AppViewHolder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val ivIcon: ImageView = itemView.findViewById(R.id.iv_app_icon)
        val tvName: TextView = itemView.findViewById(R.id.tv_app_name)
        val tvPackage: TextView = itemView.findViewById(R.id.tv_package_name)
        val cbSelect: CheckBox = itemView.findViewById(R.id.cb_select)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var iconJob: Job? = null
        private var boundPackage: String? = null

        fun bind(app: AppInfo) {
            boundPackage = app.packageName
            tvName.text = app.name
            tvPackage.text = app.packageName
            cbSelect.isChecked = app.isSelected
            if (app.icon != null) {
                ivIcon.setImageDrawable(app.icon)
            } else {
                ivIcon.setImageResource(android.R.drawable.sym_def_app_icon)
                iconJob?.cancel()
                iconJob = scope.launch {
                    val icon = withContext(Dispatchers.IO) {
                        runCatching {
                            itemView.context.packageManager.getApplicationIcon(app.packageName)
                        }.getOrNull()
                    }
                    if (boundPackage == app.packageName && icon != null) {
                        ivIcon.setImageDrawable(icon)
                    }
                }
            }
        }

        fun recycle() {
            boundPackage = null
            iconJob?.cancel()
            iconJob = null
        }
    }
}
