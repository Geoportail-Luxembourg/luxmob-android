package lu.geoportail.map

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.webkit.*
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import lu.geoportail.map.download.WebViewDownloadHandler


class MainActivity : Activity() {
    private val websiteUrl = "https://map.geoportail.lu?localforage=android&applogin=yes&embeddedserver=127.0.0.1:8766&embeddedserverprotocol=http&version=3"

    // Since Android 12, FINE must be requested together with COARSE (the user may grant only COARSE)
    private val locationPermissions = arrayOf(
        android.Manifest.permission.ACCESS_FINE_LOCATION,
        android.Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private val myPermissionsRequestLocation = 1
    private var mGeoLocationRequestOrigin: String? = null
    private var mGeoLocationCallback: GeolocationPermissions.Callback? = null
    private lateinit var downloadHandler: WebViewDownloadHandler
    /**
     * Only enabled for debuggable builds.
     * See https://developers.google.com/web/tools/chrome-devtools/remote-debugging/webviews
     */
    private fun allowWebviewDebugging() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
    }

    private fun hasLocationPermission(): Boolean = locationPermissions.any {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Since targetSdk 35 the app is drawn edge-to-edge: keep the web content out of the
     * system bars and display cutout by padding the container with the window insets.
     */
    private fun wrapInInsetContainer(view: WebView): CoordinatorLayout {
        // a CoordinatorLayout so that download snackbars are shown inside the padded area,
        // above the navigation bar, instead of in the edge-to-edge window content
        val container = CoordinatorLayout(this)
        container.setBackgroundColor(getColor(R.color.colorPrimaryDark))
        container.addView(
            view, CoordinatorLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bars =
                insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        return container
    }

    /**
     * See https://developer.android.com/guide/webapps/webview#kotlin
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndConfigureWebView() : WebView {
        val view = WebView(this)
        val settings = view.settings
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.javaScriptEnabled = true
        view.addJavascriptInterface(JsObject(view), "ngeoHost")

        settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
        settings.setGeolocationEnabled(true)

        // without a DownloadListener the WebView ignores every download button of the page
        downloadHandler = WebViewDownloadHandler(this, view).also { it.install() }

        // Without a WebViewClient, every navigation started by the page (e.g. location.reload()
        // in the "App reload needed" modal) is handed to Android and opens the browser.
        val appHost = websiteUrl.toUri().host
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host
                // the map itself and the embedded tile server stay inside the app
                if (host == appHost || host == "127.0.0.1" || host == "localhost") {
                    return false
                }
                // everything else (external links, mailto:, ...) keeps opening outside the app, as before
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: ActivityNotFoundException) {
                    // no app can handle this URL: ignore it
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                downloadHandler.injectPageHooks(view)
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? =
                if (request.url.host == appHost) downloadHandler.interceptSingleUseDownload(request) else null
        }
        // the map's service worker fetches requests itself: they do not go through the WebViewClient
        ServiceWorkerController.getInstance()
            .setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                    if (request.url.host == appHost) downloadHandler.interceptSingleUseDownload(
                        request
                    ) else null
            })

        view.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                mGeoLocationRequestOrigin = null
                mGeoLocationCallback = null

                if (!hasLocationPermission()) {
                    if (ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, android.Manifest.permission.ACCESS_FINE_LOCATION)) {
                        AlertDialog.Builder(this@MainActivity)
                            .setMessage(R.string.permission_location)
                            .setNeutralButton(
                                android.R.string.ok
                            ) { _, _ ->
                                mGeoLocationRequestOrigin = origin
                                mGeoLocationCallback = callback
                                ActivityCompat.requestPermissions(
                                    this@MainActivity,
                                    locationPermissions,
                                    myPermissionsRequestLocation
                                )
                            }
                            .show()
                    } else {
                        mGeoLocationRequestOrigin = origin
                        mGeoLocationCallback = callback
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            locationPermissions,
                            myPermissionsRequestLocation
                        )
                    }
                } else {
                    callback.invoke(origin, true, true)
                }
            }
        }

        return view
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        when (requestCode) {
            myPermissionsRequestLocation -> {
                // If request is cancelled, the result arrays are empty.
                // Either FINE or COARSE (approximate) location is enough for the map.
                if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
                    // permission was granted, yay! Do the
                    // contacts-related task you need to do.

                    if (mGeoLocationCallback != null) {
                        mGeoLocationCallback?.invoke(mGeoLocationRequestOrigin, true, true)
                    }
                } else {
                    // permission denied, boo! Disable the
                    // functionality that depends on this permission.

                    if (mGeoLocationCallback != null) {
                        mGeoLocationCallback?.invoke(mGeoLocationRequestOrigin, false, false)
                    }
                }
                return
            }

            WebViewDownloadHandler.PERMISSIONS_REQUEST_STORAGE -> {
                downloadHandler.onStoragePermissionResult(grantResults)
            }

            // Add other 'when' lines to check for other
            // permissions this app might request.
            else -> {
                // Ignore all other requests.
            }
        }

    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        allowWebviewDebugging()
        val view = createAndConfigureWebView()
        setContentView(wrapInInsetContainer(view))

        // the server lives as long as the app process: start it only once, even if the
        // activity is recreated (otherwise the new server cannot bind port 8766)
        if (tileServer == null) {
            tileServer = LuxTileServer(this.filesDir).also { it.start() }
        }

        view.loadUrl(websiteUrl)
    }

    override fun onDestroy() {
        // the controller is process-wide: its client would otherwise keep this destroyed activity
        // (through downloadHandler) in memory
        ServiceWorkerController.getInstance().setServiceWorkerClient(null)
        downloadHandler.dispose()
        super.onDestroy()
    }

    companion object {
        private var tileServer: LuxTileServer? = null
    }
}
