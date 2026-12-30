package com.example.c506bridge

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ListView that caps its height at 360dp while shrinking gracefully above the IME or in landscape.
 */
class MaxHeightListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ListView(context, attrs, defStyleAttr) {
    private val maxHeightPx: Int = (360f * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val bounded = if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else minOf(maxHeightPx, size)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(bounded, MeasureSpec.AT_MOST))
    }
}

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

    fun show(context: Context, onDismiss: ((AlertDialog) -> Unit)? = null): AlertDialog {
        val appCtx = context.applicationContext
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_choose_apps, null)
        val etSearch = view.findViewById<EditText>(R.id.etSearchApps)
        val tvCount = view.findViewById<TextView>(R.id.tvAppCount)
        val btnAll = view.findViewById<MaterialButton>(R.id.btnAppsEnableAll)
        val btnNone = view.findViewById<MaterialButton>(R.id.btnAppsMuteAll)
        val listView = view.findViewById<ListView>(R.id.listChooseApps)

        val allEntries = mutableListOf<AppEntry>()
        val filtered = mutableListOf<AppEntry>()
        var currentQuery = ""
        var isLoading = true

        btnAll.isEnabled = false
        btnNone.isEnabled = false

        fun updateCount() {
            if (isLoading) {
                tvCount.text = "Loading apps..."
                return
            }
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

                holder.cb.isChecked = entry.allowed
                ViewCompat.setAccessibilityDelegate(rowView, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.isCheckable = true
                        info.isChecked = entry.allowed
                        info.contentDescription = "${entry.label}, ${entry.packageName}"
                    }
                })
                rowView.setOnClickListener {
                    val newVal = !entry.allowed
                    entry.allowed = newVal
                    holder.cb.isChecked = newVal
                    C506BleManager.setAppMuted(appCtx, entry.packageName, !newVal)
                    updateCount()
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
        etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = v.context.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else {
                false
            }
        }

        btnAll.setOnClickListener {
            if (isLoading || filtered.isEmpty()) return@setOnClickListener
            for (e in filtered) e.allowed = true
            C506BleManager.setAppsMuted(appCtx, filtered.map { it.packageName }, false)
            adapter.notifyDataSetChanged()
            updateCount()
        }

        btnNone.setOnClickListener {
            if (isLoading || filtered.isEmpty()) return@setOnClickListener
            for (e in filtered) e.allowed = false
            C506BleManager.setAppsMuted(appCtx, filtered.map { it.packageName }, true)
            adapter.notifyDataSetChanged()
            updateCount()
        }

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "c506-apps-loader").apply { isDaemon = true }
        }
        val cancelled = AtomicBoolean(false)

        val dialog = AlertDialog.Builder(context)
            .setTitle("Choose Apps")
            .setView(view)
            .setPositiveButton("Done", null)
            .create()
        dialog.setOnDismissListener {
            cancelled.set(true)
            executor.shutdownNow()
            onDismiss?.invoke(dialog)
        }
        dialog.show()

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
            val loaded = ArrayList<AppEntry>(pkgSet.size)
            for (pkg in pkgSet) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) return@execute
                val label = NotificationFormatter.getAppLabel(appCtx, pkg).ifBlank { pkg }
                val icon = try { pm.getApplicationIcon(pkg) } catch (_: Exception) { null }
                loaded.add(AppEntry(pkg, label, icon, allowed = !muted.contains(pkg)))
            }
            if (cancelled.get() || Thread.currentThread().isInterrupted) return@execute
            loaded.sortWith(compareByDescending<AppEntry> { it.allowed }.thenBy { it.label.lowercase() })

            listView.post {
                if (cancelled.get() || !dialog.isShowing) return@post
                isLoading = false
                btnAll.isEnabled = loaded.isNotEmpty()
                btnNone.isEnabled = loaded.isNotEmpty()
                allEntries.clear()
                allEntries.addAll(loaded)
                applyFilter()
            }
        }

        return dialog
    }
}
