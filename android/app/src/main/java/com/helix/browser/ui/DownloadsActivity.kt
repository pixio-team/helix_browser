package com.helix.browser.ui

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.recyclerview.widget.LinearLayoutManager
import com.helix.browser.databinding.ActivityDownloadsBinding
import com.helix.browser.ui.adapter.DownloadsAdapter
import com.helix.browser.R

class DownloadsActivity : BaseActivity() {

    private lateinit var binding: ActivityDownloadsBinding
    private lateinit var adapter: DownloadsAdapter
    private var refreshJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        overridePendingTransitionCompat(R.anim.slide_in_right, R.anim.fade_out)

        binding.toolbar.setNavigationOnClickListener { finish() }

        adapter = DownloadsAdapter(
            onItemClick = { downloadId -> openDownloadedFile(downloadId) },
            onItemLongClick = { item -> confirmRemove(item) }
        )

        binding.recyclerView.apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = this@DownloadsActivity.adapter
        }

    }

    override fun finish() {
        super.finish()
        overrideCloseTransitionCompat(R.anim.fade_in, R.anim.slide_out_left)
    }

    override fun onStart() {
        super.onStart()
        refreshJob = lifecycleScope.launch {
            // Poll only while visible; DownloadManager has no change callback
            // for byte progress.
            while (isActive) {
                loadDownloads()
                delay(REFRESH_MS)
            }
        }
    }

    override fun onStop() {
        refreshJob?.cancel()
        refreshJob = null
        super.onStop()
    }

    private suspend fun loadDownloads() {
        val items = withContext(Dispatchers.IO) { queryDownloads() }
        adapter.submitList(items)
        binding.emptyView.visibility = if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun queryDownloads(): List<DownloadItem> {
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val items = mutableListOf<DownloadItem>()
        try {
            dm.query(DownloadManager.Query())?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                val titleCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)
                val statusCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                val uriCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
                val totalCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val doneCol = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                while (cursor.moveToNext()) {
                    items.add(
                        DownloadItem(
                            cursor.getLong(idCol),
                            cursor.getString(titleCol) ?: getString(R.string.downloads),
                            cursor.getInt(statusCol),
                            cursor.getString(uriCol),
                            cursor.getLong(totalCol),
                            cursor.getLong(doneCol)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("DownloadsActivity", "Could not query downloads", e)
        }
        return items.sortedByDescending { it.id }
    }

    private fun openDownloadedFile(downloadId: Long) {
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        try {
            val uri = dm.getUriForDownloadedFile(downloadId)
            val mime = dm.getMimeTypeForDownloadedFile(downloadId)
            if (uri == null || mime == null) {
                Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.download_no_app, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmRemove(item: DownloadItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setMessage(R.string.download_remove_message)
            .setPositiveButton(R.string.download_remove) { _, _ ->
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).remove(item.id)
                lifecycleScope.launch { loadDownloads() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private companion object {
        const val REFRESH_MS = 1000L
    }
}

data class DownloadItem(
    val id: Long,
    val title: String,
    val status: Int,
    val localUri: String?,
    val totalBytes: Long,
    val downloadedBytes: Long
)
