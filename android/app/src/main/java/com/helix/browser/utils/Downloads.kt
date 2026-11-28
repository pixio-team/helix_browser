package com.helix.browser.utils

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.annotation.WorkerThread
import com.helix.browser.R
import java.io.File

/** Starting downloads through the system DownloadManager. */
object Downloads {

    fun fileName(url: String, contentDisposition: String?, mimeType: String?): String {
        val name = if (url.startsWith("data:", ignoreCase = true)) {
            val mime = dataUrlMimeType(url) ?: mimeType
            val extension = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            if (extension != null) "download.$extension" else "download"
        } else {
            URLUtil.guessFileName(url, contentDisposition, mimeType)
        }
        // The name ends up in a public directory path: no separators, no dot-files.
        return name.replace(Regex("[/\\\\:*?\"<>|\\u0000-\\u001f]"), "_").trimStart('.').ifBlank { "download" }
    }

    /**
     * Hands [url] to DownloadManager with the session's cookies, the page as
     * Referer and the tab's User-Agent, so downloads behind a login or a
     * hotlink check fetch the file rather than an error page.
     */
    fun enqueue(
        context: Context,
        url: String,
        userAgent: String,
        mimeType: String?,
        fileName: String,
        referer: String?,
        cookie: String?
    ): Long {
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(fileName)
            setDescription(context.getString(R.string.downloading_via_helix))
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
            if (userAgent.isNotEmpty()) addRequestHeader("User-Agent", userAgent)
            if (!cookie.isNullOrEmpty()) addRequestHeader("Cookie", cookie)
            if (referer != null) addRequestHeader("Referer", referer)
        }
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }

    /** Decodes a `data:` URL and writes it to the public Downloads folder. */
    @WorkerThread
    fun saveDataUrl(context: Context, url: String, fileName: String): Boolean {
        return try {
            val comma = url.indexOf(',')
            if (comma < 0) return false
            val header = url.substring(5, comma)
            val payload = url.substring(comma + 1)
            val bytes = if (header.endsWith(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                Uri.decode(payload).toByteArray(Charsets.UTF_8)
            }
            val mime = dataUrlMimeType(url) ?: "application/octet-stream"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val item = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                try {
                    resolver.openOutputStream(item)?.use { it.write(bytes) } ?: throw java.io.IOException("No stream")
                } catch (e: Exception) {
                    resolver.delete(item, null, null)
                    throw e
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(item, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, fileName).outputStream().use { it.write(bytes) }
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("Downloads", "Could not save data: URL", e)
            false
        }
    }

    private fun dataUrlMimeType(url: String): String? {
        val comma = url.indexOf(',')
        if (comma < 5) return null
        return url.substring(5, comma).substringBefore(';').trim().lowercase().takeIf { it.contains('/') }
    }
}
