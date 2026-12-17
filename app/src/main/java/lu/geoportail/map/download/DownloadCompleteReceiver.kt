package lu.geoportail.map.download

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import lu.geoportail.map.R

/**
 * Declared in the manifest so the "Download complete" notification is posted even when the app
 * was closed while the DownloadManager was still downloading. The DownloadProvider sends this
 * broadcast explicitly to the app that enqueued the download.
 */
class DownloadCompleteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
        if (id < 0 || DownloadNotifications.consumeSystemNotified(context, id)) return

        val downloadManager = context.getSystemService(DownloadManager::class.java)
        // no row: the download was cancelled (e.g. from its notification)
        val result = downloadManager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val title = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE))
            status to (title ?: "download")
        } ?: return

        val (status, title) = result
        val uri = downloadManager.getUriForDownloadedFile(id)
        // the title is the requested name: the file may have been saved as "name (1).ext"
        val name = uri?.let { DownloadNotifications.downloadedFileName(context, downloadManager, id, it) } ?: title
        if (status == DownloadManager.STATUS_SUCCESSFUL && uri != null) {
            DownloadNotifications.notifyComplete(context, id.toInt(), name, uri, downloadManager.getMimeTypeForDownloadedFile(id))
        } else {
            val failure = DownloadNotifications.failure(context, downloadManager, id)
            Log.e("Downloads", "Download $id failed: ${failure?.url} (status $status, reason ${failure?.reason})")
            val reason = failure?.message ?: context.getString(R.string.download_error_unknown, status)
            DownloadNotifications.notifyFailed(context, id.toInt(), name, reason)
        }
    }
}
