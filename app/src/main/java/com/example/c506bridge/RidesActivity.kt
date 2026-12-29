package com.example.c506bridge

import android.bluetooth.BluetoothDevice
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator

class RidesActivity : AppCompatActivity(), C506BleManager.Listener {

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
    private val selectedKeys = linkedSetOf<String>()
    private lateinit var adapter: RideAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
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
        val baseBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            toolbar.setPadding(toolbar.paddingLeft, bars.top, toolbar.paddingRight, toolbar.paddingBottom)
            bottomBar.setPadding(bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, baseBottom + bars.bottom)
            insets
        }

        toolbar.setNavigationOnClickListener { finish() }

        adapter = RideAdapter()
        listView.adapter = adapter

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
            val downloadable = visibleRows.mapNotNull { it.remoteKey }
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
                Toast.makeText(this, "Connect to your C506 first (or wait for current transfer)", Toast.LENGTH_SHORT).show()
            }
        }

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        localFiles = C506FitDownloader.listDownloadedFiles(this)
        rebuildVisibleRows()
        C506BleManager.addListener(this)
    }

    override fun onStop() {
        C506BleManager.removeListener(this)
        super.onStop()
    }

    private fun refreshAll() {
        localFiles = C506FitDownloader.listDownloadedFiles(this)
        rebuildVisibleRows()

        if (C506BleManager.state != C506BleManager.ConnState.READY) {
            if (visibleRows.isEmpty()) {
                tvEmpty.text = "Connect to your C506 to load device rides."
                tvEmpty.visibility = View.VISIBLE
            }
            return
        }

        tvEmpty.text = "Loading rides from C506..."
        if (visibleRows.isEmpty()) tvEmpty.visibility = View.VISIBLE

        C506BleManager.requestRideList(SrapProtocol.FILE_TYPE_FIT) { files ->
            if (isFinishing || isDestroyed) return@requestRideList
            remoteFiles = C506FitDownloader.sortRidesNewestFirst(files)
            localFiles = C506FitDownloader.listDownloadedFiles(this)
            rebuildVisibleRows()
        }
    }

    private fun rebuildVisibleRows() {
        val byLocalName = linkedMapOf<String, RideRow>()
        for (key in C506FitDownloader.sortRidesNewestFirst(remoteFiles)) {
            val localName = C506FitDownloader.normalizeFitName(key)
            val uri = localFiles[localName]
            byLocalName[localName] = RideRow(
                remoteKey = key,
                localFileName = localName,
                displayTitle = C506FitDownloader.formatRideDisplayName(localName),
                savedUri = uri
            )
        }
        // Include locally saved files that may no longer be on the C506
        for (localName in C506FitDownloader.sortRidesNewestFirst(localFiles.keys.toList())) {
            if (!byLocalName.containsKey(localName)) {
                byLocalName[localName] = RideRow(
                    remoteKey = null,
                    localFileName = localName,
                    displayTitle = C506FitDownloader.formatRideDisplayName(localName),
                    savedUri = localFiles[localName]
                )
            }
        }

        val allRows = byLocalName.values.toList()
        visibleRows = when (filterMode) {
            FilterMode.NEW -> allRows.filter { !it.isSaved }
            FilterMode.SAVED -> allRows.filter { it.isSaved }
            FilterMode.ALL -> allRows
        }

        if (visibleRows.isEmpty()) {
            tvEmpty.text = when (filterMode) {
                FilterMode.NEW -> "All caught up — no new rides to download."
                FilterMode.SAVED -> "No downloaded rides saved yet."
                FilterMode.ALL -> "No rides found."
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
        val hasDownloadable = visibleRows.any { it.remoteKey != null }
        btnSelectAll.isEnabled = hasDownloadable
    }

    private fun shareRide(row: RideRow) {
        val uri = row.savedUri ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, row.localFileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Share ${row.displayTitle}"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app available to share: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStateChanged(state: C506BleManager.ConnState, detail: String) {
        toolbar.subtitle = when (state) {
            C506BleManager.ConnState.READY -> "Connected"
            C506BleManager.ConnState.DISCONNECTED -> "Not connected"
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

    override fun onTransferComplete(label: String, savedUri: Uri?, savedName: String?) {
        cardProgress.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        progressBar.visibility = View.GONE
        tvProgress.text = label
        localFiles = C506FitDownloader.listDownloadedFiles(this)
        rebuildVisibleRows()
    }

    override fun onTransferError(error: String) {
        cardProgress.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        progressBar.visibility = View.GONE
        tvProgress.text = "Transfer failed: $error"
    }

    private inner class RideAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleRows.size
        override fun getItem(position: Int): RideRow = visibleRows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_ride, parent, false)
            val row = getItem(position)

            val cb = view.findViewById<CheckBox>(R.id.cbRideSelect)
            val tvTitle = view.findViewById<TextView>(R.id.tvRideTitle)
            val tvSub = view.findViewById<TextView>(R.id.tvRideSubtitle)
            val btnAction = view.findViewById<MaterialButton>(R.id.btnRideAction)

            tvTitle.text = row.displayTitle
            tvSub.text = if (row.isSaved) "Saved • ${row.localFileName}" else row.localFileName

            cb.setOnCheckedChangeListener(null)
            cb.visibility = if (row.remoteKey != null && !row.isSaved) View.VISIBLE else View.INVISIBLE
            cb.isChecked = row.remoteKey != null && selectedKeys.contains(row.remoteKey)
            cb.setOnCheckedChangeListener { _, isChecked ->
                row.remoteKey?.let { key ->
                    if (isChecked) selectedKeys.add(key) else selectedKeys.remove(key)
                    updateDownloadButton()
                }
            }

            if (row.isSaved) {
                btnAction.text = "Share"
                btnAction.setOnClickListener { shareRide(row) }
            } else {
                btnAction.text = "Get"
                btnAction.setOnClickListener {
                    row.remoteKey?.let { key ->
                        if (!C506BleManager.downloadRide(key, SrapProtocol.FILE_TYPE_FIT)) {
                            Toast.makeText(this@RidesActivity, "Connect to your C506 first", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            return view
        }
    }
}
