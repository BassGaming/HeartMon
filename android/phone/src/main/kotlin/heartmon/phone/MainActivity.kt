package heartmon.phone

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/** Shows the same page the PC browser gets. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private var visible = false

    @SuppressLint("SetJavaScriptEnabled", "BatteryLife")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        web = WebView(this).apply {
            setBackgroundColor(0xFF0B0B0B.toInt())
            settings.javaScriptEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                // The server may need a moment to come up.
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) view.postDelayed({ if (visible) load() }, 500)
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.host != "127.0.0.1"
            }
        }
        setContentView(web)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        // Without this exemption Samsung pauses the app and the PC loses the live feed. Asked once.
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    // Unloading the page while hidden closes its live feed, so the screen costs nothing in the background.
    override fun onStart() {
        super.onStart()
        visible = true
        LiveService.start(this)
        load()
    }

    override fun onStop() {
        visible = false
        web.loadUrl("about:blank")
        super.onStop()
    }

    private fun load() = web.loadUrl("http://127.0.0.1:${Server.PORT}/#${Hub.get(this).code}")
}
