package com.ytaudio.offline.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.ytaudio.offline.App
import com.ytaudio.offline.bridge.NativeAudioBridge
import com.ytaudio.offline.data.network.YouTubeExtractor
import com.ytaudio.offline.ota.OtaUiUpdater
import java.io.File
import java.io.FileInputStream
import java.net.URLConnection

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var bridge: NativeAudioBridge? = null
    private val otaVerifyHandler = Handler(Looper.getMainLooper())
    private val otaVerifyTimeoutRunnable = Runnable {
        val ota = (application as App).otaUpdater
        if (ota.isPendingVerification() && ota.rollbackFailedBundle()) {
            webView.clearCache(true)
            webView.loadUrl(APP_ENTRY_URL)
        }
    }
    private var topInsetDp = 24
    private var bottomInsetDp = 16

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val localAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> bridge?.importLocalAudioUris(uris) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0A0C"))
            overScrollMode = WebView.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(webView) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val density = resources.displayMetrics.density
            topInsetDp = (sys.top / density).toInt()
            bottomInsetDp = (sys.bottom / density).toInt()
            injectSafeAreaInsets()
            insets
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/app/", HybridUiPathHandler(this))
            .addPathHandler("/thumbs/", LocalThumbsPathHandler(this))
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                // The JavaScript bridge is privileged; keep top-level navigation on the app origin.
                return uri.scheme != "https" || uri.host != "appassets.androidplatform.net"
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectSafeAreaInsets()
                bridge?.pushCurrentState()
                scheduleOtaVerificationCheck()
            }
        }

        val nativeBridge = NativeAudioBridge(
            context = this,
            webView = webView,
            onReloadWebUi = {
                webView.post {
                    scheduleOtaVerificationCheck()
                    webView.clearCache(true)
                    webView.loadUrl(APP_ENTRY_URL)
                }
            },
            onRequestNotificationPermission = ::ensureNotificationPermission,
            onRequestLocalAudioImport = { runOnUiThread { localAudioLauncher.launch(arrayOf("audio/*")) } },
            onApplySystemTheme = { bgHex, isLight ->
                runOnUiThread {
                    val parsed = runCatching { Color.parseColor(bgHex) }.getOrNull() ?: Color.parseColor("#0A0A0C")
                    webView.setBackgroundColor(parsed)
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = isLight
                        isAppearanceLightNavigationBars = isLight
                    }
                }
            }
        )
        bridge = nativeBridge

        webView.addJavascriptInterface(nativeBridge, "NativeAudio")
        setContentView(webView)
        webView.loadUrl(APP_ENTRY_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.__onAndroidBack ? window.__onAndroidBack() : false; })()"
                ) { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        handleShareIntent(intent)
    }

    private fun scheduleOtaVerificationCheck() {
        otaVerifyHandler.removeCallbacks(otaVerifyTimeoutRunnable)
        val ota = (application as App).otaUpdater
        if (ota.isPendingVerification()) {
            otaVerifyHandler.postDelayed(otaVerifyTimeoutRunnable, OtaUiUpdater.OTA_VERIFY_TIMEOUT_MS)
        }
    }

    private fun injectSafeAreaInsets() {
        val js = "document.documentElement.style.setProperty('--sat', '${topInsetDp}px');" +
            "document.documentElement.style.setProperty('--sab', '${bottomInsetDp}px');"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runOnUiThread {
                val granted = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val urlMatch = Regex("https?://\\S+").find(sharedText)?.value
            if (!urlMatch.isNullOrBlank() && YouTubeExtractor.isSupportedYouTubeUrl(urlMatch)) {
                bridge?.importLink(urlMatch)
            }
        }
    }

    override fun onDestroy() {
        otaVerifyHandler.removeCallbacks(otaVerifyTimeoutRunnable)
        bridge?.release()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val APP_ENTRY_URL = "https://appassets.androidplatform.net/app/index.html"
    }
}

private class HybridUiPathHandler(context: Context) : WebViewAssetLoader.PathHandler {
    private val appContext = context.applicationContext
    private val otaDir = File(appContext.filesDir, "ui_bundle")

    override fun handle(path: String): WebResourceResponse? {
        val cleanPath = path.trimStart('/').ifEmpty { "index.html" }
        val mime = guessMime(cleanPath)

        // 1. Prefer downloaded OTA UI bundle if valid and inside ui_bundle/
        if (File(otaDir, "index.html").isFile) {
            val target = File(otaDir, cleanPath)
            val canonicalOta = otaDir.canonicalPath + File.separator
            if (target.canonicalPath.startsWith(canonicalOta) && target.isFile) {
                return WebResourceResponse(mime, "UTF-8", FileInputStream(target))
            }
        }

        // 2. Fallback to APK-bundled offline assets/ui/
        return runCatching {
            val stream = appContext.assets.open("ui/$cleanPath")
            WebResourceResponse(mime, "UTF-8", stream)
        }.getOrNull()
    }

    private fun guessMime(path: String): String = when {
        path.endsWith(".html", true) -> "text/html"
        path.endsWith(".css", true) -> "text/css"
        path.endsWith(".js", true) -> "application/javascript"
        path.endsWith(".json", true) -> "application/json"
        path.endsWith(".svg", true) -> "image/svg+xml"
        path.endsWith(".png", true) -> "image/png"
        path.endsWith(".jpg", true) || path.endsWith(".jpeg", true) -> "image/jpeg"
        else -> URLConnection.guessContentTypeFromName(path) ?: "application/octet-stream"
    }
}

private class LocalThumbsPathHandler(context: Context) : WebViewAssetLoader.PathHandler {
    private val thumbDir = File(context.applicationContext.filesDir, "offline_thumbs")

    override fun handle(path: String): WebResourceResponse? {
        val fileName = path.trimStart('/').substringAfterLast('/')
        if (fileName.isBlank()) return null
        val target = File(thumbDir, fileName)
        val canonicalRoot = thumbDir.canonicalPath + File.separator
        if (!target.canonicalPath.startsWith(canonicalRoot) || !target.isFile) return null
        return WebResourceResponse("image/jpeg", null, FileInputStream(target))
    }
}
