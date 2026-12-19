package com.streamindex.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import com.getcapacitor.BridgeActivity
import com.getcapacitor.BridgeWebViewClient
import org.json.JSONObject

class MainActivity : BridgeActivity() {

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    @Volatile
    private var lastNotifiedStreamUrl: String? = null

    public override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(NativePlayerPlugin::class.java)
        registerPlugin(DownloadServicePlugin::class.java)
        super.onCreate(savedInstanceState)

        val webView = bridge?.webView ?: return

        // 1. HARDEN WEBVIEW STORAGE & COOKIES
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        val settings = webView.settings
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        // Never let an https page load plain-http resources (cleartext is also blocked in the manifest).
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)
        val webViewUserAgent = settings.userAgentString

        // 2. NATIVE WEBCHROMECLIENT (Ad Blocker + Fullscreen Support)
        webView.webChromeClient = object : WebChromeClient() {

            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?
            ): Boolean {
                Log.d("StreamIndexNative", "Blocked popup window request")
                return false
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    onHideCustomView()
                    return
                }

                customView = view
                customViewCallback = callback

                val decorView = window.decorView as ViewGroup
                decorView.addView(customView, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ))

                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
            }

            override fun onHideCustomView() {
                val decorView = window.decorView as ViewGroup
                decorView.removeView(customView)
                customView = null
                customViewCallback?.onCustomViewHidden()

                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }

        // 3. CATCH VIDEO STREAMS & BLOCK SNEAKY REDIRECTS
        webView.webViewClient = object : BridgeWebViewClient(bridge) {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                lastNotifiedStreamUrl = null
                super.onPageStarted(view, url, favicon)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()
                if (url != null &&
                    (url.startsWith("intent://") || url.startsWith("market://") || url.contains("adsystem"))
                ) {
                    Log.d("StreamIndexNative", "Blocked sneaky ad redirect:$url")
                    return true
                }
                return super.shouldOverrideUrlLoading(view, request)
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString()
                if (url != null && !url.startsWith("blob:") && !url.startsWith("data:")) {
                    val lowerCaseUrl = url.lowercase()
                    val pathOnly = lowerCaseUrl.substringBefore('?')
                    val rawHeaders = request.requestHeaders ?: emptyMap()
                    val accept = rawHeaders.entries
                        .firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value ?: ""

                    // Reset deduplication when navigating to a new embed iframe/episode across all servers
                    if (accept.contains("text/html", ignoreCase = true) &&
                        (lowerCaseUrl.contains("/embed/") ||
                            lowerCaseUrl.contains("vidlink.pro/") ||
                            lowerCaseUrl.contains("vidsrc.") ||
                            lowerCaseUrl.contains("vsrc.su/") ||
                            lowerCaseUrl.contains("smashystream") ||
                            lowerCaseUrl.contains("playere.php"))
                    ) {
                        lastNotifiedStreamUrl = null
                    }

                    val isHlsManifest = lowerCaseUrl.contains(".m3u8") ||
                        accept.contains("mpegurl", ignoreCase = true) ||
                        ((pathOnly.contains("/pl/") || pathOnly.contains("/plp/")) && lowerCaseUrl.contains("token="))

                    val isDirectMp4 = pathOnly.endsWith(".mp4")

                    if (isHlsManifest || isDirectMp4) {
                        if (url != lastNotifiedStreamUrl) {
                            lastNotifiedStreamUrl = url
                            val streamType = if (isHlsManifest) "HLS" else "MP4"
                            Log.d("StreamIndexNative", "Intercepted $streamType stream: $url")

                            val headerObj = JSONObject()
                            val skipHeaders = setOf(
                                "host",
                                "connection",
                                "content-length",
                                "accept-encoding",
                                "range"
                            )

                            for ((k, v) in rawHeaders) {
                                if (!k.isNullOrBlank() && !v.isNullOrBlank() && k.lowercase() !in skipHeaders) {
                                    headerObj.put(k, v)
                                }
                            }
                            if (!rawHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) } && !webViewUserAgent.isNullOrBlank()) {
                                headerObj.put("User-Agent", webViewUserAgent)
                            }
                            val cookies = try { CookieManager.getInstance().getCookie(url) } catch (e: Exception) { null }
                            if (!cookies.isNullOrBlank() && !rawHeaders.keys.any { it.equals("Cookie", ignoreCase = true) }) {
                                headerObj.put("Cookie", cookies)
                            }

                            val safeUrl = JSONObject.quote(url)
                            val safeHeaders = JSONObject.quote(headerObj.toString())
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    val js = "if (typeof window.onNativeM3u8Found === 'function') { " +
                                        "window.onNativeM3u8Found($safeUrl, JSON.parse($safeHeaders)); " +
                                        "}"
                                    view?.evaluateJavascript(js, null)
                                }
                            }
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        // 4. BATTERY OPTIMIZATION EXEMPTION (asked once; the user can still change it in system settings)
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val appPrefs = getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !appPrefs.getBoolean("battery_prompt_shown", false) &&
            !powerManager.isIgnoringBatteryOptimizations(packageName)) {
            appPrefs.edit().putBoolean("battery_prompt_shown", true).apply()
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                Log.w("StreamIndex", "Battery optimization request failed: ${e.message}")
            }
        }
    }

    // 5. FORCE JAVASCRIPT ENGINE TO STAY AWAKE IN BACKGROUND
    override fun onPause() {
        super.onPause()
        bridge?.webView?.resumeTimers()
    }
}