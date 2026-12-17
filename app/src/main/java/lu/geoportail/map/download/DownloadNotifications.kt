package lu.geoportail.map.download

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.provider.OpenableColumns
import androidx.core.net.toUri
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import lu.geoportail.map.R

/**
 * Chrome-like download notifications: "Download complete" (tap or "Open" opens the file in its
 * own window) and "Download failed". Progress while downloading is shown by the system
 * DownloadManager notification.
 */
object DownloadNotifications {
    private const val CHANNEL_ID = "downloads"
    private const val PREFS = "downloads"
    private const val KEY_SYSTEM_NOTIFIED = "system_notified_ids"

    fun canNotify(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED)

    /**
     * Intent opening [uri] in the app registered for its type, as a separate task (own window in
     * the recent apps) instead of on top of the map. Falls back to the system chooser, which
     * explains that no app can open it.
     */
    fun viewIntent(context: Context, uri: Uri, mime: String?): Intent {
        val type = mime?.takeIf { it.isNotBlank() } ?: context.contentResolver.getType(uri)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val intent =
            if (view.resolveActivity(context.packageManager) != null) view else Intent.createChooser(
                view,
                null
            )

        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
    }

    /** The name a content:// file is listed under (e.g. "map (1).pdf"), or null if unknown. */
    fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
    } catch (_: Exception) {
        null
    }

    /**
     * The name the DownloadManager really saved download [id] under: when the requested name is
     * taken it picks another one ("map (1).pdf" or "map-1.pdf" depending on the Android version).
     */
    fun downloadedFileName(
        context: Context,
        downloadManager: DownloadManager,
        id: Long,
        uri: Uri
    ): String? {
        val localUri = try {
            downloadManager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(
                    cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_LOCAL_URI
                    )
                ) else null
            }
        } catch (_: Exception) {
            null
        }

        return localUri?.toUri()?.lastPathSegment?.takeIf { it.isNotBlank() }
            ?: displayName(context, uri)
    }

    /** A failed DownloadManager download: its URL, the raw DownloadManager reason and a readable message. */
    data class Failure(val url: String?, val reason: Int, val message: String)

    /** Why DownloadManager download [id] failed, or null if it did not fail (or was cancelled). */
    fun failure(context: Context, downloadManager: DownloadManager, id: Long): Failure? = try {
        downloadManager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_FAILED) return@use null
            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val url = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI))
            Failure(url, reason, describeReason(context, reason))
        }
    } catch (_: Exception) {
        null
    }

    /** COLUMN_REASON of a failed download: an HTTP status code or one of the ERROR_* constants. */
    private fun describeReason(context: Context, reason: Int): String = when (reason) {
        in 100..599 -> context.getString(R.string.download_error_http, reason)
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> context.getString(R.string.download_error_space)
        DownloadManager.ERROR_HTTP_DATA_ERROR,
        DownloadManager.ERROR_CANNOT_RESUME -> context.getString(R.string.download_error_network)

        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> context.getString(R.string.download_error_redirects)
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> context.getString(R.string.download_error_unhandled_http)
        DownloadManager.ERROR_FILE_ERROR,
        DownloadManager.ERROR_DEVICE_NOT_FOUND,
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> context.getString(R.string.download_error_storage)

        else -> context.getString(R.string.download_error_unknown, reason)
    }

    fun notifyComplete(
        context: Context,
        notificationId: Int,
        name: String,
        uri: Uri,
        mime: String?
    ) {
        if (!canNotify(context)) return

        val open = PendingIntent.getActivity(
            context, notificationId, viewIntent(context, uri, mime),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, channel(context))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(name)
            .setContentText(context.getString(R.string.download_complete))
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.download_open), open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        post(context, notificationId, notification)
    }

    fun notifyFailed(context: Context, notificationId: Int, name: String, reason: String) {
        if (!canNotify(context)) return

        val text = context.getString(R.string.download_failed_reason, reason)
        val notification = NotificationCompat.Builder(context, channel(context))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(name)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        post(context, notificationId, notification)
    }

    /**
     * When the app may not post notifications, a download is enqueued with the system's own
     * completion notification instead: remember it so the app does not add a second one if the
     * permission is granted while it runs.
     */
    fun markSystemNotified(context: Context, downloadId: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_SYSTEM_NOTIFIED, emptySet())!!.toMutableSet()
        ids.add(downloadId.toString())
        prefs.edit { putStringSet(KEY_SYSTEM_NOTIFIED, ids) }
    }

    /** Returns whether the system already notifies the completion of [downloadId], and forgets it. */
    fun consumeSystemNotified(context: Context, downloadId: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_SYSTEM_NOTIFIED, emptySet())!!.toMutableSet()
        val found = ids.remove(downloadId.toString())
        if (found) prefs.edit { putStringSet(KEY_SYSTEM_NOTIFIED, ids) }
        
        return found
    }

    private fun post(context: Context, id: Int, notification: android.app.Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // notification permission revoked in between: nothing to show
        }
    }

    private fun channel(context: Context): String {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.download_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return CHANNEL_ID
    }
}
