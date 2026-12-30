package com.example.c506bridge

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * Searchable per-app notification filter dialog.
 * Loads installed/seen apps and icons off the main thread.
 */
object ChooseAppsDialog {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        var allowed: Boolean
    )

    private class ViewHolder(view: View) {
        val icon: ImageView = view.findViewById(R.id.ivAppIcon)
        val name: TextView = view.findViewById(R.id.tvAppName)
        val pkg: TextView = view.findViewById(R.id.tvAppPkg)
        val cb: CheckBox = view.findViewById(R.id.cbAppAllowed)
    }

    fun show(context: Context, onDismiss: (() -> Unit)? = null): AlertDialog {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_choose_apps, null)
        val etSearch = view.findViewById<EditText>(R.id.etSearchApps)
        val tvCount = view.findViewById<TextView>(R.id.tvAppCount)
        val btnAll = view.findViewById<MaterialButton>(R.id.btnAppsEnableAll)
        val btnNone = view.findViewById<MaterialButton>(R.id.btnAppsMuteAll)
        val listView = view.findViewById<ListView>(R.id.listChooseApps)

        val allEntries = mutableListOf<AppEntry>()
        val filtered = mutableListOf<AppEntry>()
        var currentQuery = ""

        fun updateCount() {
            val allowedTotal = allEntries.count { it.allowed }
            tvCount.text = if (allEntries.isEmpty()) {
                "No apps found"
            } else if (currentQuery.isBlank()) {
                "$allowedTotal of ${allEntries.size} allowed"
            } else {
                "Showing ${filtered.size} • $allowedTotal of ${allEntries.size} allowed"
            }
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): AppEntry = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val rowView: View
                val holder: ViewHolder
                if (convertView == null) {
                    rowView = LayoutInflater.from(parent.context)
                        .inflate(R.layout.item_app_filter, parent, false)
                    holder = ViewHolder(rowView)
                    rowView.tag = holder
                } else {
                    rowView = convertView
                    holder = rowView.tag as ViewHolder
                }

                val entry = getItem(position)
                holder.name.text = entry.label
                holder.pkg.text = entry.packageName
                if (entry.icon != null) {
                    holder.icon.setImageDrawable(entry.icon)
                } else {
                    holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
                }

                holder.cb.setOnCheckedChangeListener(null)
                holder.cb.isChecked = entry.allowed
                holder.cb.contentDescription = "Allow notifications from ${entry.label}"
                val toggle = { newVal: Boolean ->
                    entry.allowed = newVal
                    C506BleManager.setAppMuted(context, entry.packageName, !newVal)
                    updateCount()
                }
                holder.cb.setOnCheckedChangeListener { _, isChecked ->
                    toggle(isChecked)
                }
                rowView.setOnClickListener {
                    holder.cb.isChecked = !holder.cb.isChecked
                }
                return rowView
            }
        }
        listView.adapter = adapter

        fun applyFilter() {
            filtered.clear()
            val q = currentQuery.trim().lowercase()
            if (q.isEmpty()) {
                filtered.addAll(allEntries)
            } else {
                for (e in allEntries) {
                    if (e.label.lowercase().contains(q) || e.packageName.lowercase().contains(q)) {
                        filtered.add(e)
                    }
                }
            }
            adapter.notifyDataSetChanged()
            updateCount()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                currentQuery = s?.toString().orEmpty()
                applyFilter()
            }
        })

        btnAll.setOnClickListener {
            for (e in filtered) {
                e.allowed = true
                C506BleManager.setAppMuted(context, e.packageName, false)
            }
            adapter.notifyDataSetChanged()
            updateCount()
        }

        btnNone.setOnClickListener {
            for (e in filtered) {
                e.allowed = false
                C506BleManager.setAppMuted(context, e.packageName, true)
            }
            adapter.notifyDataSetChanged()
            updateCount()
        }

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "c506-apps-loader").apply { isDaemon = true }
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Choose Apps")
            .setView(view)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                executor.shutdownNow()
                onDismiss?.invoke()
            }
            .show()

        val appCtx = context.applicationContext
        val selfPkg = context.packageName
        executor.execute {
            val pm = appCtx.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val pkgSet = linkedSetOf<String>()
            pkgSet.addAll(C506BleManager.getSeenApps(appCtx))
            pkgSet.addAll(C506BleManager.getMutedApps(appCtx))
            pm.queryIntentActivities(launcherIntent, 0).forEach { ri ->
                ri.activityInfo?.packageName?.let { pkgSet.add(it) }
            }
            pkgSet.remove(selfPkg)

            val muted = C506BleManager.getMutedApps(appCtx)
            val loaded = pkgSet.map { pkg ->
                val label = NotificationFormatter.getAppLabel(appCtx, pkg).ifBlank { pkg }
                val icon = try { pm.getApplicationIcon(pkg) } catch (_: Exception) { null }
                AppEntry(pkg, label, icon, allowed = !muted.contains(pkg))
            }.sortedWith(compareByDescending<AppEntry> { it.allowed }.thenBy { it.label.lowercase() })

            listView.post {
                if (!dialog.isShowing) return@post
                allEntries.clear()
                allEntries.addAll(loaded)
                applyFilter()
            }
        }

        return dialog
    }
}
