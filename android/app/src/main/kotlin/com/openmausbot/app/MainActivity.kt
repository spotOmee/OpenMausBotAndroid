package com.openmausbot.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.bridge.OgbWebViewBridge
import com.openmausbot.app.screen.ScreenCaptureManager
import com.openmausbot.app.service.OmbServerService
import com.openmausbot.app.service.ScreenCaptureService
import com.openmausbot.app.service.ServerBootStage
import com.openmausbot.app.ui.QrScannerActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private lateinit var bootOverlay: LinearLayout
    private lateinit var bootLabel: TextView
    private lateinit var bridge: OgbWebViewBridge
    private var loadedServer = false

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var micDeferred: CompletableDeferred<Boolean>? = null
    private var projectionDeferred: CompletableDeferred<Boolean>? = null
    private var folderDeferred: CompletableDeferred<String?>? = null
    private var saveDeferred: CompletableDeferred<String?>? = null
    private var qrDeferred: CompletableDeferred<String?>? = null
    private var saveSourcePath: String? = null

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        fileChooserCallback?.onReceiveValue(uris)
        fileChooserCallback = null
    }

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micDeferred?.complete(granted)
        micDeferred = null
    }

    private val notifPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val ok = res.resultCode == RESULT_OK && res.data != null
        if (ok) {
            ScreenCaptureManager.pendingResultCode = res.resultCode
            ScreenCaptureManager.pendingResultData = res.data
            val svc = Intent(this, ScreenCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        }
        projectionDeferred?.complete(ok)
        projectionDeferred = null
        bridge.pushCapabilitiesUpdate()
    }

    private val qrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val value = if (res.resultCode == RESULT_OK) res.data?.getStringExtra(QrScannerActivity.EXTRA_QR_VALUE) else null
        qrDeferred?.complete(value)
        qrDeferred = null
    }

    private val folderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        folderDeferred?.complete(uri?.toString())
        folderDeferred = null
    }

    private val saveLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val src = saveSourcePath
        saveSourcePath = null
        if (uri != null && !src.isNullOrBlank()) {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out -> File(src).inputStream().use { it.copyTo(out) } }
                saveDeferred?.complete(uri.toString())
            }.onFailure { saveDeferred?.complete(null) }
        } else {
            saveDeferred?.complete(null)
        }
        saveDeferred = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#111317")) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
        }
        bridge = OgbWebViewBridge(this, webView)
        webView.addJavascriptInterface(bridge, "__ombAndroid")

        val allowedOrigin = "http://127.0.0.1:${OmbApplication.instance.serverPort}"
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_JAVASCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(webView, bridge.buildDocumentStartScript(), setOf(allowedOrigin))
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                if (url.toString().startsWith(allowedOrigin)) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url?.startsWith(allowedOrigin) == true) {
                    view.evaluateJavascript(bridge.buildDocumentStartScript(), null)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return runCatching { fileChooserLauncher.launch(intent); true }.getOrDefault(false)
            }
        }

        bootOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#111317"))
            setPadding(48, 48, 48, 48)
        }
        val spinner = ProgressBar(this)
        bootLabel = TextView(this).apply {
            text = "Starting OpenMausBot..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }
        bootOverlay.addView(spinner)
        bootOverlay.addView(bootLabel)

        root.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bootOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        OmbServerService.ensureStarted(this)
        OmbApplication.instance.nsdBridge.startDiscovery()
        handleIncomingIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (this@MainActivity::webView.isInitialized && webView.canGoBack()) webView.goBack()
                else moveTaskToBack(true)
            }
        })

        lifecycleScope.launch {
            OmbServerService.state.collectLatest { st ->
                bootLabel.text = st.detail
                if (st.stage == ServerBootStage.READY) {
                    bootOverlay.visibility = View.GONE
                    if (!loadedServer) {
                        loadedServer = true
                        webView.loadUrl("http://127.0.0.1:${st.port}/")
                    }
                } else if (!loadedServer) {
                    bootOverlay.visibility = View.VISIBLE
                }
            }
        }
        lifecycleScope.launch {
            OmbAccessibilityService.connected.collectLatest { bridge.pushCapabilitiesUpdate() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.startsWith("openmausbot://")) bridge.pushDeepLink(data)
    }

    override fun onResume() {
        super.onResume()
        bridge.pushCapabilitiesUpdate()
    }

    override fun onDestroy() {
        OmbApplication.instance.nsdBridge.stopDiscovery()
        webView.destroy()
        super.onDestroy()
    }

    fun openAccessibilitySettings() { runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }
    fun openOverlaySettings() { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } }
    fun openBatterySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }
    fun openAppSettings() { runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } }

    suspend fun requestMicPermissionBlocking(): Boolean {
        val d = CompletableDeferred<Boolean>(); micDeferred = d
        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        return d.await()
    }

    suspend fun requestScreenCaptureBlocking(): Boolean {
        val d = CompletableDeferred<Boolean>(); projectionDeferred = d
        projectionLauncher.launch(OmbApplication.instance.screenCaptureManager.createCaptureIntent())
        return d.await()
    }

    suspend fun scanQrBlocking(): String? {
        val d = CompletableDeferred<String?>(); qrDeferred = d
        qrLauncher.launch(Intent(this, QrScannerActivity::class.java))
        return d.await()
    }

    suspend fun pickFolderBlocking(): String? {
        val d = CompletableDeferred<String?>(); folderDeferred = d
        folderLauncher.launch(null)
        return d.await()
    }

    suspend fun saveFileBlocking(srcPath: String): String? {
        val d = CompletableDeferred<String?>(); saveDeferred = d; saveSourcePath = srcPath
        saveLauncher.launch(File(srcPath).name.ifBlank { "download.bin" })
        return d.await()
    }

    suspend fun showConfirmBlocking(message: String): Boolean {
        val d = CompletableDeferred<Boolean>()
        runOnUiThread {
            AlertDialog.Builder(this)
                .setMessage(message)
                .setPositiveButton("Continue") { _, _ -> d.complete(true) }
                .setNegativeButton("Cancel") { _, _ -> d.complete(false) }
                .setOnCancelListener { d.complete(false) }
                .show()
        }
        return d.await()
    }
}
