package com.example.c506bridge

import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator

class RidesActivity : AppCompatActivity(), C506BleManager.Listener {

    private companion object {
        private const val KEY_FILTER_MODE = "filter_mode"
        private const val KEY_SELECTED_KEYS = "selected_keys"
        private const val KEY_REMOTE_FILES = "remote_files"
        private const val KEY_HAS_LOADED_REMOTE = "has_loaded_remote"
    }

    private enum class FilterMode { NEW, SAVED, ALL }

    private data class RideRow(
        val remoteKey: String?,
        val localFileName: String,
        val displayTitle: String,
        val savedUri: Uri?
    ) {
        val isSaved: Boolean get() = savedUri != null
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var cardProgress: MaterialCardView
    private lateinit var tvProgress: TextView
    private lateinit var btnCancel: MaterialButton
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var chipGroup: ChipGroup
    private lateinit var tvEmpty: TextView
    private lateinit var listView: ListView
    private lateinit var btnSelectAll: MaterialButton
    private lateinit var btnDownloadSelected: MaterialButton

    private var filterMode = FilterMode.NEW
    private var remoteFiles: List<String> = emptyList()
    private var localFiles: Map<String, Uri> = emptyMap()
    private var visibleRows: List<RideRow> = emptyList()
    private var isLoadingRemote = false
    private var hasLoadedRemote = false
    private var initialRefreshDone = false
    private val selectedKeys = linkedSetOf<String>()
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "c506-rides-ui-io").apply { isDaemon = true }
    }
    private lateinit var adapter: RideAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_rides)
        C506BleManager.init(applicationContext)

        toolbar = findViewById(R.id.ridesToolbar)
        cardProgress = findViewById(R.id.cardRidesProgress)
        tvProgress = findViewById(R.id.tvRidesProgress)
        btnCancel = findViewById(R.id.btnRidesCancel)
        progressBar = findViewById(R.id.progressRides)
        chipGroup = findViewById(R.id.chipGroupFilter)
        tvEmpty = findViewById(R.id.tvRidesEmpty)
        listView = findViewById(R.id.listRides)
        btnSelectAll = findViewById(R.id.btnSelectAll)
        btnDownloadSelected = findViewById(R.id.btnDownloadSelected)

        val root = findViewById<View>(R.id.ridesRoot)
        val bottomBar = findViewById<View>(R.id.layoutRidesBottomBar)
        val baseToolbarTop = toolbar.paddingTop
        val baseToolbarMinHeight = toolbar.minimumHeight
        val baseBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            toolbar.minimumHeight = baseToolbarMinHeight + bars.top
            toolbar.setPadding(
                toolbar.paddingLeft,
                baseToolbarTop + bars.top,
                toolbar.paddingRight,
                toolbar.paddingBottom
            )
            bottomBar.setPadding(bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, baseBottom + bars.bottom)
            insets
        }

        toolbar.setNavigationOnClickListener { finish() }

        adapter = RideAdapter()
        listView.adapter = adapter

        if (savedInstanceState != null) {
            filterMode = savedInstanceState.getString(KEY_FILTER_MODE)?.let {
                try { FilterMode.valueOf(it) } catch (_: Exception) { FilterMode.NEW }
            } ?: FilterMode.NEW
            remoteFiles = savedInstanceState.getStringArrayList(KEY_REMOTE_FILES)?.toList().orEmpty()
            hasLoadedRemote = savedInstanceState.getBoolean(KEY_HAS_LOADED_REMOTE, false)
            savedInstanceState.getStringArrayList(KEY_SELECTED_KEYS)?.let {
                selectedKeys.addAll(it)
            }
            val chipId = when (filterMode) {
                FilterMode.NEW -> R.id.chipNew
                FilterMode.SAVED -> R.id.chipSaved
                FilterMode.ALL -> R.id.chipAll
            }
            chipGroup.check(chipId)
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            filterMode = when (checkedIds.firstOrNull()) {
                R.id.chipSaved -> FilterMode.SAVED
                R.id.chipAll -> FilterMode.ALL
                else -> FilterMode.NEW
            }
            rebuildVisibleRows()
        }

        findViewById<MaterialButton>(R.id.btnRefreshRides).setOnClickListener {
            refreshAll()
        }

        btnCancel.setOnClickListener {
            C506BleManager.cancelTransfer()
        }

        btnSelectAll.setOnClickListener {
            val downloadable = visibleRows.filter { !it.isSaved }.mapNotNull { it.remoteKey }
            if (downloadable.isEmpty()) return@setOnClickListener
            if (selectedKeys.containsAll(downloadable)) {
                selectedKeys.removeAll(downloadable.toSet())
            } else {
                selectedKeys.addAll(downloadable)
            }
            adapter.notifyDataSetChanged()
            updateDownloadButton()
        }

        btnDownloadSelected.setOnClickListener {
            if (selectedKeys.isEmpty()) return@setOnClickListener
            val ordered = C506FitDownloader.sortRidesNewestFirst(selectedKeys.toList())
            val ok = C506BleManager.downloadRideQueue(ordered, SrapProtocol.FILE_TYPE_FIT)
            if (ok) {
                selectedKeys.clear()
                adapter.notifyDataSetChanged()
                updateDownloadButton()
            } else {
                val msg = if (C506BleManager.state != C506BleManager.ConnState.READY) {
                    "Connect to your C506 first"
                } else {
                    "Another transfer is already in progress"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }

        if (savedInstanceState == null || (remoteFiles.isEmpty() && !C506BleManager.isTransferBusy)) {
            refreshAll()
        } else {
            reloadLocalFiles { initialRefreshDone = true }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_FILTER_MODE, filterMode.name)
        outState.putStringArrayList(KEY_SELECTED_KEYS, ArrayList(selectedKeys))
        outState.putStringArrayList(KEY_REMOTE_FILES, ArrayList(remoteFiles))
        outState.putBoolean(KEY_HAS_LOADED_REMOTE, hasLoadedRemote)
    }

    override fun onStart() {
        super.onStart()
        if (initialRefreshDone) {
            reloadLocalFiles()
        }
        C506BleManager.addListener(this)
    }

    override fun onStop() {
        C506BleManager.removeListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun reloadLocalFiles(onDone: (() -> Unit)? = null) {
        val ctx = applicationContext
        ioExecutor.execute {
            val loaded = C506FitDownloader.listDownloadedFiles(ctx)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                localFiles = loaded
                rebuildVisibleRows()
                onDone?.invoke()
            }
        }
    }

    private fun refreshAll() {
        reloadLocalFiles {
            initialRefreshDone = true
            if (C506BleManager.state != C506BleManager.ConnState.READY) {
                isLoadingRemote = false
                rebuildVisibleRows()
                return@reloadLocalFiles
            }

            isLoadingRemote = true
            rebuildVisibleRows()

            val started = C506BleManager.requestRideList(SrapProtocol.FILE_TYPE_FIT) { files ->
                if (isFinishing || isDestroyed) return@requestRideList
                isLoadingRemote = false
                hasLoadedRemote = true
                remoteFiles = C506FitDownloader.sortRidesNewestFirst(files)
                reloadLocalFiles()
            }
            if (!started) {
                isLoadingRemote = false
                val msg = if (C506BleManager.state != C506BleManager.ConnState.READY) {
                    "Connect to your C506 first"
                } else {
                    "Another transfer is already in progress"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                rebuildVisibleRows()
            }
        }
    }

    private fun rebuildVisibleRows() {
        val rows = mutableListOf<RideRow>()
        val matchedLocalNames = mutableSetOf<String>()
        val downloadableRemoteKeys = mutableSetOf<String>()

        for (key in remoteFiles) {
            val localName = C506FitDownloader.normalizeFitName(key)
            val uri = localFiles[localName]
            if (uri != null) {
                matchedLocalNames.add(localName)
            } else {
                downloadableRemoteKeys.add(key)
            }
            rows.add(
                RideRow(
                    remoteKey = key,
                    localFileName = localName,
                    displayTitle = C506FitDownloader.formatRideDisplayName(this, localName),
                    savedUri = uri
                )
            )
        }
        // Include locally saved files that may no longer be on the C506
        for ((localName, uri) in localFiles) {
            if (!matchedLocalNames.contains(localName)) {
                rows.add(
                    RideRow(
                        remoteKey = null,
                        localFileName = localName,
                        displayTitle = C506FitDownloader.formatRideDisplayName(this, localName),
                        savedUri = uri
                    )
                )
            }
        }

        // Re-sort the merged remote + local list chronologically (newest first)
        val allRows = rows.sortedWith(
            compareByDescending<RideRow> {
                C506FitDownloader.extractRideTimestampMillis(it.localFileName) ?: Long.MIN_VALUE
            }.thenByDescending { it.localFileName }
        )

        selectedKeys.retainAll(downloadableRemoteKeys)

        visibleRows = when (filterMode) {
            FilterMode.NEW -> allRows.filter { !it.isSaved }
            FilterMode.SAVED -> allRows.filter { it.isSaved }
            FilterMode.ALL -> allRows
        }

        if (visibleRows.isEmpty()) {
            tvEmpty.text = when {
                isLoadingRemote -> "Loading rides from C506..."
                filterMode == FilterMode.NEW && !hasLoadedRemote &&
                    C506BleManager.state != C506BleManager.ConnState.READY ->
                    "Connect to your C506 to load device rides."
                filterMode == FilterMode.NEW -> "All caught up — no new rides to download."
                filterMode == FilterMode.SAVED -> "No downloaded rides saved yet."
                !hasLoadedRemote && C506BleManager.state != C506BleManager.ConnState.READY ->
                    "Connect to your C506 to load device rides."
                else -> "No rides found."
            }
            tvEmpty.visibility = View.VISIBLE
            listView.visibility = View.GONE
        } else {
            tvEmpty.visibility = View.GONE
            listView.visibility = View.VISIBLE
        }

        adapter.notifyDataSetChanged()
        updateDownloadButton()
    }

    private fun updateDownloadButton() {
        val count = selectedKeys.size
        btnDownloadSelected.isEnabled = count > 0
        btnDownloadSelected.text = if (count > 0) "Download ($count)" else "Download"
        val visibleDownloadable = visibleRows.filter { !it.isSaved }.mapNotNull { it.remoteKey }
        btnSelectAll.isEnabled = visibleDownloadable.isNotEmpty()
        btnSelectAll.text = if (visibleDownloadable.isNotEmpty() && selectedKeys.containsAll(visibleDownloadable)) {
            "Deselect All"
        } else {
            "Select All"
        }
    }

    private fun shareRide(row: RideRow) {
        val uri = row.savedUri ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, row.localFileName)
            clipData = ClipData.newRawUri(row.localFileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share ${row.displayTitle}").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(this, "No app available to share: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStateChanged(state: C506BleManager.ConnState, detail: String) {
        toolbar.subtitle = when (state) {
            C506BleManager.ConnState.READY -> "Connected"
            C506BleManager.ConnState.DISCONNECTED -> {
                if (isLoadingRemote) {
                    isLoadingRemote = false
                    rebuildVisibleRows()
                }
                "Not connected"
            }
            else -> detail
        }
    }

    override fun onLogLine(line: String) = Unit

    override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) = Unit

    override fun onTransferProgress(label: String, current: Int, total: Int) {
        cardProgress.visibility = View.VISIBLE
        btnCancel.visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE
        tvProgress.text = if (total > 1) "$label ($current/$total)" else label
        if (total > 1) {
            progressBar.isIndeterminate = false
            progressBar.max = total
            progressBar.setProgressCompat(current.coerceIn(0, total), true)
        } else {
            progressBar.isIndeterminate = true
        }
    }

    override fun onTransferComplete(label: String, savedUri: Uri?, savedName: String?, isReplay: Boolean) {
        cardProgress.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        progressBar.visibility = View.GONE
        tvProgress.text = label
        if (!isReplay) reloadLocalFiles()
    }

    override fun onTransferError(error: String, isReplay: Boolean) {
        isLoadingRemote = false
        cardProgress.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        progressBar.visibility = View.GONE
        tvProgress.text = "Transfer failed: $error"
        if (!isReplay) reloadLocalFiles() else rebuildVisibleRows()
    }

    private class ViewHolder(view: View) {
        val cb: CheckBox = view.findViewById(R.id.cbRideSelect)
        val tvTitle: TextView = view.findViewById(R.id.tvRideTitle)
        val tvSub: TextView = view.findViewById(R.id.tvRideSubtitle)
        val btnAction: MaterialButton = view.findViewById(R.id.btnRideAction)
    }

    private inner class RideAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleRows.size
        override fun getItem(position: Int): RideRow = visibleRows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View
            val holder: ViewHolder
            if (convertView == null) {
                view = LayoutInflater.from(parent.context).inflate(R.layout.item_ride, parent, false)
                holder = ViewHolder(view)
                view.tag = holder
            } else {
                view = convertView
                holder = view.tag as ViewHolder
            }
            val row = getItem(position)

            holder.tvTitle.text = row.displayTitle
            holder.tvSub.text = if (row.isSaved) "Saved • ${row.localFileName}" else row.localFileName

            val canSelect = row.remoteKey != null && !row.isSaved
            holder.cb.setOnCheckedChangeListener(null)
            holder.cb.visibility = if (canSelect) View.VISIBLE else View.INVISIBLE
            holder.cb.contentDescription = "Select ${row.displayTitle}"
            holder.cb.isChecked = canSelect && selectedKeys.contains(row.remoteKey)
            holder.cb.setOnCheckedChangeListener { _, isChecked ->
                row.remoteKey?.let { key ->
                    if (isChecked) selectedKeys.add(key) else selectedKeys.remove(key)
                    updateDownloadButton()
                }
            }

            if (canSelect) {
                view.setOnClickListener { holder.cb.isChecked = !holder.cb.isChecked }
                view.isClickable = true
            } else {
                view.setOnClickListener(null)
                view.isClickable = false
            }

            if (row.isSaved) {
                holder.btnAction.text = "Share"
                holder.btnAction.contentDescription = "Share ${row.displayTitle}"
                holder.btnAction.setOnClickListener { shareRide(row) }
            } else {
                holder.btnAction.text = "Get"
                holder.btnAction.contentDescription = "Download ${row.displayTitle}"
                holder.btnAction.setOnClickListener {
                    row.remoteKey?.let { key ->
                        if (!C506BleManager.downloadRide(key, SrapProtocol.FILE_TYPE_FIT)) {
                            val msg = if (C506BleManager.state != C506BleManager.ConnState.READY) {
                                "Connect to your C506 first"
                            } else {
                                "Another transfer is already in progress"
                            }
                            Toast.makeText(this@RidesActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            return view
        }
    }
}
