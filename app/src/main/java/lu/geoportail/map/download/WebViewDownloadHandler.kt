package lu.geoportail.map.download

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import android.view.ContextThemeWrapper
import com.google.android.material.color.DynamicColors
import com.google.android.material.snackbar.Snackbar
import lu.geoportail.map.R
import org.apache.commons.text.StringEscapeUtils
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * A WebView silently drops every download (Content-Disposition: attachment, <a download>,
 * blob: and data: URLs) unless a DownloadListener handles it. This class is that listener:
 *  - http(s) URLs are handed to the system DownloadManager (with the page's cookies),
 *  - blob: and data: URLs only exist inside the page, so they are read by injected JS,
 *    sent back base64-encoded through [saveBase64] and written to the Downloads folder.
 * Once a file is saved, a snackbar offers to open it.
 */
class WebViewDownloadHandler(private val activity: Activity, private val webView: WebView) {
    private val tag = "Downloads"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadManager = activity.getSystemService(DownloadManager::class.java)

    // read on the main thread: WebSettings may not be used from shouldInterceptRequest's thread
    private var userAgent: String? = null

    // On Android 8/9 writing to the public Downloads folder needs WRITE_EXTERNAL_STORAGE:
    // the download waits here while the permission is requested
    private var pendingDownload: (() -> Unit)? = null

    // DownloadManager downloads started by this app, with their file name
    private val runningDownloads = mutableMapOf<Long, String>()

    private val downloadCompleteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            val requestedName = runningDownloads.remove(id) ?: return
            val uri = downloadManager.getUriForDownloadedFile(id)
            if (uri == null) {
                // the URL and raw reason are logged by DownloadCompleteReceiver
                val failure = DownloadNotifications.failure(activity, downloadManager, id)
                    ?: return // cancelled
                downloadFailed(failure.message)
            } else {
                val name =
                    DownloadNotifications.downloadedFileName(activity, downloadManager, id, uri)
                        ?: requestedName
                showSavedMessage(name, uri, downloadManager.getMimeTypeForDownloadedFile(id))
            }
        }
    }

    fun install() {
        userAgent = webView.settings.userAgentString
        webView.addJavascriptInterface(this, JS_INTERFACE)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            requestNotificationPermission()
            runWithStoragePermission { startDownload(url, userAgent, contentDisposition, mimeType) }
        }

        // the broadcast comes from the DownloadProvider, another app: the receiver must be exported,
        // and only accepts senders holding the system-only permission so other apps cannot fake it
        ContextCompat.registerReceiver(
            activity,
            downloadCompleteReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            SEND_DOWNLOAD_COMPLETED_INTENTS,
            null,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    /** To call from Activity.onDestroy. */
    fun dispose() {
        activity.unregisterReceiver(downloadCompleteReceiver)
    }

    /**
     * To call when a page has loaded. Remembers the `download` attribute of clicked links (the
     * WebView does not always pass it on) and delays URL.revokeObjectURL, which pages often call
     * right after the click, before the app had the time to read the blob.
     */
    fun injectPageHooks(view: WebView) {
        view.evaluateJavascript(PAGE_HOOKS_JS, null)
    }

    private fun startDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        when {
            url.startsWith("blob:") || url.startsWith("data:") -> {
                val fallbackName = URLUtil.guessFileName(url, contentDisposition, mimeType)

                val js = BLOB_DOWNLOAD_JS
                    .replace("%URL%", StringEscapeUtils.escapeEcmaScript(url))
                    .replace("%NAME%", StringEscapeUtils.escapeEcmaScript(fallbackName))
                    .replace("%MIME%", StringEscapeUtils.escapeEcmaScript(mimeType ?: ""))
                    .replace(
                        "%ERR_GONE%",
                        StringEscapeUtils.escapeEcmaScript(activity.getString(R.string.download_error_blob_gone))
                    )
                    .replace(
                        "%ERR_READ%",
                        StringEscapeUtils.escapeEcmaScript(activity.getString(R.string.download_error_blob_read))
                    )
                    .replace(
                        "%ERR_SAVE%",
                        StringEscapeUtils.escapeEcmaScript(activity.getString(R.string.download_error_storage))
                    )

                webView.evaluateJavascript(js, null)
            }

            url.startsWith("http://") || url.startsWith("https://") -> {
                val fileName = sanitize(URLUtil.guessFileName(url, contentDisposition, mimeType))
                try {
                    // the system notification shows the progress; the app then posts its own
                    // "Download complete" notification (DownloadCompleteReceiver), unless it may
                    // not post notifications: then the system one stays when it is done
                    val appNotifies = DownloadNotifications.canNotify(activity)

                    val request = DownloadManager.Request(url.toUri())
                        .setMimeType(mimeType)
                        .addRequestHeader("User-Agent", userAgent)
                        .setTitle(fileName)
                        .setNotificationVisibility(
                            if (appNotifies) DownloadManager.Request.VISIBILITY_VISIBLE
                            else DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        .setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            fileName
                        )

                    CookieManager.getInstance().getCookie(url)
                        ?.let { request.addRequestHeader("Cookie", it) }
                    val id = downloadManager.enqueue(request)
                    Log.i(tag, "Download $id started: $url")

                    if (!appNotifies) DownloadNotifications.markSystemNotified(activity, id)
                    runningDownloads[id] = fileName
                    showMessage(activity.getString(R.string.download_started, fileName))
                } catch (e: Exception) {
                    Log.e(tag, "Cannot download $url", e)
                    downloadFailed(e.message ?: e.javaClass.simpleName)
                }
            }

            else -> {
                Log.e(tag, "Unsupported download URL: $url")
                downloadFailed(activity.getString(R.string.download_error_unsupported))
            }
        }
    }

    /**
     * To call from WebViewClient.shouldInterceptRequest (background thread).
     *
     * Some download URLs can be fetched only once: the print proxy deletes a report as soon as it
     * has been served. The WebView requests the URL itself before calling the DownloadListener,
     * so the DownloadManager's second request gets a 404. For those URLs the app makes the one
     * request itself, like a browser saves the response it received, and answers the WebView with
     * "204 No Content" so the map stays displayed and nothing is requested again.
     */
    fun interceptSingleUseDownload(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        if (request.method != "GET" || SINGLE_USE_DOWNLOAD_PATHS.none { url.path?.startsWith(it) == true }) {
            return null
        }
        Log.i(tag, "Downloading single-use URL: $url")

        try {
            val connection = URL(url.toString()).openConnection() as HttpURLConnection
            try {
                // the same request the WebView would have made: its headers, cookies and user agent
                request.requestHeaders.forEach { (name, value) ->
                    connection.setRequestProperty(
                        name,
                        value
                    )
                }
                CookieManager.getInstance().getCookie(url.toString())
                    ?.let { connection.setRequestProperty("Cookie", it) }
                userAgent?.let { connection.setRequestProperty("User-Agent", it) }

                val status = connection.responseCode
                if (status !in 200..299) {
                    Log.e(tag, "Download of $url failed: HTTP $status")
                    downloadFailed(activity.getString(R.string.download_error_http, status))
                } else {
                    val mime = connection.contentType?.substringBefore(';')?.trim()
                    val name = sanitize(
                        URLUtil.guessFileName(
                            url.toString(),
                            connection.getHeaderField("Content-Disposition"),
                            mime
                        )
                    )

                    // a print is usually read in a fraction of a second: showing "Downloading..."
                    // right away would only flash it under the "saved" Snackbar that replaces it
                    val startedMessage = Runnable {
                        showMessage(
                            activity.getString(
                                R.string.download_started,
                                name
                            )
                        )
                    }

                    mainHandler.postDelayed(startedMessage, STARTED_MESSAGE_DELAY_MS)
                    val bytes = try {
                        connection.inputStream.use { it.readBytes() }
                    } finally {
                        mainHandler.removeCallbacks(startedMessage)
                    }

                    mainHandler.post {
                        requestNotificationPermission()
                        runWithStoragePermission {
                            Thread {
                                saveBytes(
                                    bytes,
                                    name,
                                    mime ?: ""
                                )
                            }.start()
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.e(tag, "Download of $url failed", e)
            downloadFailed(e.message ?: e.javaClass.simpleName)
        }

        return WebResourceResponse(
            null,
            null,
            204,
            "No Content",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    /** Called by [BLOB_DOWNLOAD_JS] with the content of a blob: or data: URL. */
    @JavascriptInterface
    @Keep
    fun saveBase64(dataUrl: String, fileName: String, mimeType: String) {
        try {
            val base64 = dataUrl.substringAfter("base64,", "")
            saveBytes(Base64.decode(base64, Base64.DEFAULT), fileName, mimeType)
        } catch (e: Exception) {
            Log.e(tag, "Cannot decode $fileName", e)
            downloadFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Saves a file the app already has in memory to Downloads, then notifies like a DownloadManager download. */
    private fun saveBytes(bytes: ByteArray, fileName: String, mimeType: String) {
        try {
            val name = sanitize(fileName)
            val mime = mimeType.ifBlank { "application/octet-stream" }

            writeToDownloads(bytes, name, mime) { uri, savedName ->
                if (uri != null) {
                    // ids above Int.MAX_VALUE / 2 cannot collide with DownloadManager ids
                    val notificationId =
                        (Int.MAX_VALUE / 2) + (System.currentTimeMillis() % (Int.MAX_VALUE / 2)).toInt()
                    DownloadNotifications.notifyComplete(
                        activity,
                        notificationId,
                        savedName,
                        uri,
                        mime
                    )
                }
                mainHandler.post { showSavedMessage(savedName, uri, mime) }
            }
        } catch (e: Exception) {
            Log.e(tag, "Cannot save $fileName", e)
            downloadFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * The one place every failed download ends up, with a reason the user can act on:
     * called from Kotlin (DownloadManager errors, storage, unsupported URLs...) and from the
     * page's JavaScript by [BLOB_DOWNLOAD_JS] (blob no longer available...). Safe from any thread.
     */
    @JavascriptInterface
    @Keep
    fun downloadFailed(reason: String) {
        Log.e(tag, "Download failed: $reason")
        mainHandler.post {
            snackbar(
                activity.getString(R.string.download_failed_reason, reason),
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Writes the file, then calls [onSaved] with a content:// URI other apps can open (or null)
     * and the name the file really got: if [name] is already taken, Android saves it as
     * "name (1).ext" instead of overwriting it.
     */
    private fun writeToDownloads(
        bytes: ByteArray,
        name: String,
        mime: String,
        onSaved: (Uri?, String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")

            try {
                resolver.openOutputStream(uri).use { out ->
                    (out ?: throw IllegalStateException("Cannot open $uri")).write(bytes)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                // do not leave a hidden, half-written pending entry in Downloads
                resolver.delete(uri, null, null)
                throw e
            }
            onSaved(uri, DownloadNotifications.displayName(activity, uri) ?: name)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()

            // writing to the folder directly would overwrite a previous download with the same name
            val file = uniqueFile(dir, name)
            file.writeBytes(bytes)

            // file:// URIs cannot be shared with other apps: the media scanner gives a content:// one
            MediaScannerConnection.scanFile(
                activity,
                arrayOf(file.absolutePath),
                arrayOf(mime)
            ) { _, uri ->
                onSaved(uri, file.name)
            }
        }
    }

    /** [name] in [dir], or "base (1).ext", "base (2).ext"... like Android does, if it exists. */
    private fun uniqueFile(dir: File, name: String): File {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val extension = name.substring(dot)
        var file = File(dir, name)
        var counter = 1

        while (file.exists()) {
            file = File(dir, "$base ($counter)$extension")
            counter++
        }

        return file
    }

    private fun showSavedMessage(name: String, uri: Uri?, mime: String?) {
        val snackbar =
            snackbar(activity.getString(R.string.download_saved, name), OPEN_SNACKBAR_DURATION_MS)
        if (uri != null) {
            snackbar.setAction(R.string.download_open) { openFile(uri, mime) }
        }
        snackbar.show()
    }

    private fun openFile(uri: Uri, mime: String?) {
        try {
            activity.startActivity(DownloadNotifications.viewIntent(activity, uri, mime))
        } catch (e: ActivityNotFoundException) {
            Log.e(tag, "Cannot open $uri", e)
            showMessage(activity.getString(R.string.download_no_app))
        }
    }

    /** Android 13+: "Download complete" notifications need the user's permission. */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // the download does not wait for the answer; after two refusals Android stops asking
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                PERMISSIONS_REQUEST_NOTIFICATIONS
            )
        }
    }

    private fun showMessage(text: String) = snackbar(text, Snackbar.LENGTH_SHORT).show()

    /**
     * The app theme is the legacy AppCompat one, with which a Snackbar looks out of place:
     * style it with Material 3 and, on Android 12+, the system's dynamic (wallpaper) colours.
     * The context is built for each Snackbar so it follows light/dark mode changes.
     */
    private fun snackbar(text: String, duration: Int): Snackbar {
        val context = DynamicColors.wrapContextIfAvailable(
            ContextThemeWrapper(
                activity,
                R.style.DownloadSnackbarTheme
            )
        )

        return Snackbar.make(context, webView, text, duration)
    }

    private fun runWithStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            action()

            return
        }
        
        pendingDownload = action
        activity.requestPermissions(
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            PERMISSIONS_REQUEST_STORAGE
        )
    }

    /** To forward from Activity.onRequestPermissionsResult. */
    fun onStoragePermissionResult(grantResults: IntArray) {
        val action = pendingDownload
        pendingDownload = null
        if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            action?.invoke()
        } else {
            downloadFailed(activity.getString(R.string.download_error_permission))
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().ifEmpty { "download" }

    companion object {
        const val PERMISSIONS_REQUEST_STORAGE = 2
        const val PERMISSIONS_REQUEST_NOTIFICATIONS = 3
        private const val JS_INTERFACE = "androidDownloader"

        // held by the system DownloadProvider only; not in android.Manifest.permission (hidden API)
        private const val SEND_DOWNLOAD_COMPLETED_INTENTS =
            "android.permission.SEND_DOWNLOAD_COMPLETED_INTENTS"
        private const val OPEN_SNACKBAR_DURATION_MS = 8000

        // single-use downloads only say "Downloading..." when they take longer than this
        private const val STARTED_MESSAGE_DELAY_MS = 1000L

        /**
         * Paths (on the map's host) of downloads the server serves only once, see
         * [interceptSingleUseDownload]. Print reports are deleted by the print proxy once fetched.
         */
        private val SINGLE_USE_DOWNLOAD_PATHS = listOf("/printproxy/report/")

        private val PAGE_HOOKS_JS = """
            (function() {
              if (window.__androidDownloadHooks) return;
              window.__androidDownloadHooks = true;
              window.__androidDownloadNames = {};
              function remember(a) {
                if (a && a.href && a.hasAttribute && a.hasAttribute('download')) {
                  window.__androidDownloadNames[a.href] = a.getAttribute('download');
                }
              }
              var click = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function() { remember(this); return click.apply(this, arguments); };
              document.addEventListener('click', function(e) {
                remember(e.target && e.target.closest ? e.target.closest('a') : null);
              }, true);
              var revoke = URL.revokeObjectURL;
              URL.revokeObjectURL = function(url) { setTimeout(function() { revoke.call(URL, url); }, 60000); };
            })();
        """.trimIndent()

        private val BLOB_DOWNLOAD_JS = """
            (function() {
              function fail(what, e) {
                $JS_INTERFACE.downloadFailed(what + (e ? ' (' + (e.message || e) + ')' : ''));
              }
              try {
                var url = '%URL%';
                var names = window.__androidDownloadNames || {};
                var name = names[url] || '%NAME%';
                fetch(url).then(function(r) { return r.blob(); }).then(function(blob) {
                  var reader = new FileReader();
                  reader.onloadend = function() {
                    if (reader.error) return;
                    try {
                      $JS_INTERFACE.saveBase64(reader.result, name, blob.type || '%MIME%');
                    } catch (e) { fail('%ERR_SAVE%', e); }
                  };
                  reader.onerror = function() { fail('%ERR_READ%', reader.error); };
                  reader.readAsDataURL(blob);
                }).catch(function(e) { fail('%ERR_GONE%', e); });
              } catch (e) { fail('%ERR_READ%', e); }
            })();
        """.trimIndent()
    }
}
