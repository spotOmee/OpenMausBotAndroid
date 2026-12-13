package com.openmausbot.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceResponse
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ScriptHandler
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
import org.json.JSONArray
import java.io.File
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var browserPaneHost: FrameLayout
    private lateinit var viewerOverlay: LinearLayout
    private lateinit var viewerTitle: TextView
    private lateinit var viewerWebView: WebView
    private lateinit var bootOverlay: LinearLayout
    private lateinit var bootSpinner: ProgressBar
    private lateinit var bootLabel: TextView
    private lateinit var bootLogScroll: ScrollView
    private lateinit var bootLogText: TextView
    private lateinit var bootActionsRow: LinearLayout
    private lateinit var bridge: OgbWebViewBridge

    private var scriptHandler: ScriptHandler? = null
    private var loadedServer = false
    @Volatile private var pageRendered = false
    private val recentWebErrors = ArrayDeque<String>(24)
    private val bootWatchdogRunnable = Runnable {
        if (!pageRendered && OmbServerService.state.value.stage == ServerBootStage.READY) {
            checkRootMountedAndReveal(attempt = 4)
        }
    }
    private var activeViewerContextId: String? = null
    private var viewerOpen = false
    @Volatile var isWindowMaximized: Boolean = false
        private set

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
        OmbApplication.instance.activeActivity = WeakReference(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarAppearance(darkIcons = false)

        rootLayout = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#111317")) }
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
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
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        bridge = OgbWebViewBridge(this, webView)
        webView.addJavascriptInterface(bridge, "__ombAndroid")
        refreshDocumentStartScripts()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                if (isAllowedAppUrl(url.toString())) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url != null && isAllowedAppUrl(url)) {
                    view.evaluateJavascript(bridge.buildDocumentStartScript(), null)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!pageRendered && url != null && url != "about:blank") {
                    view?.postDelayed({
                        if (!pageRendered) checkRootMountedAndReveal(attempt = 0)
                    }, 250L)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                val status = errorResponse?.statusCode ?: return
                val u = request?.url?.toString().orEmpty()
                if (status >= 500 || (request?.isForMainFrame == true && status >= 400)) {
                    recordWebError("HTTP $status $u")
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    val url = request.url?.toString().orEmpty()
                    if (url.startsWith(localOrigin())) {
                        view.postDelayed({
                            if (OmbServerService.state.value.stage == ServerBootStage.READY) {
                                view.loadUrl(url)
                            } else {
                                loadedServer = false
                                bootOverlay.visibility = View.VISIBLE
                            }
                        }, 600L)
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                loadedServer = false
                if (OmbServerService.state.value.stage == ServerBootStage.READY) {
                    webView.post { webView.loadUrl("${localOrigin()}/") }
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    recordWebError("JS[${consoleMessage.lineNumber()}]: ${consoleMessage.message()}")
                }
                return super.onConsoleMessage(consoleMessage)
            }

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

        browserPaneHost = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        OmbApplication.instance.botWebViewManager.paneHostHandler = { paneView, xDp, yDp, wDp, hDp, visible ->
            attachBrowserPaneView(paneView, xDp, yDp, wDp, hDp, visible)
        }

        viewerOverlay = buildViewerOverlay()
        bootOverlay = buildBootOverlay()

        rootLayout.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootLayout.addView(browserPaneHost, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootLayout.addView(viewerOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootLayout.addView(bootOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(rootLayout)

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
                if (viewerOpen) {
                    closeDesktopViewer(activeViewerContextId)
                    return
                }
                if (bootOverlay.visibility == View.VISIBLE) {
                    moveTaskToBack(true)
                    return
                }
                webView.evaluateJavascript("(function(){try{return window.__ombHandleAndroidBack?Boolean(window.__ombHandleAndroidBack()):false;}catch(e){return false;}})()") { raw ->
                    if (raw == "true") return@evaluateJavascript
                    if (webView.canGoBack()) webView.goBack()
                    else moveTaskToBack(true)
                }
            }
        })

        lifecycleScope.launch {
            OmbServerService.state.collectLatest { st ->
                bootLabel.text = st.detail
                when (st.stage) {
                    ServerBootStage.READY -> {
                        refreshDocumentStartScripts()
                        if (!loadedServer) {
                            loadedServer = true
                            pageRendered = false
                            val targetUrl = initialWorkspaceUrl()
                            syncOwnerCookieForUrl(targetUrl)
                            bootSpinner.visibility = View.VISIBLE
                            bootLabel.text = "Loading dashboard..."
                            bootLogScroll.visibility = View.GONE
                            bootActionsRow.visibility = View.GONE
                            bootOverlay.visibility = View.VISIBLE
                            webView.removeCallbacks(bootWatchdogRunnable)
                            webView.postDelayed(bootWatchdogRunnable, 12_000L)
                            webView.loadUrl(targetUrl)
                        } else if (pageRendered) {
                            bootOverlay.visibility = View.GONE
                        }
                    }
                    ServerBootStage.ERROR -> {
                        bootSpinner.visibility = View.GONE
                        val excerpt = st.errorLog
                        if (!excerpt.isNullOrBlank()) {
                            bootLogText.text = excerpt
                            bootLogScroll.visibility = View.VISIBLE
                            bootLogScroll.post { bootLogScroll.fullScroll(View.FOCUS_DOWN) }
                        } else {
                            bootLogScroll.visibility = View.GONE
                        }
                        bootActionsRow.visibility = View.VISIBLE
                        if (!loadedServer) bootOverlay.visibility = View.VISIBLE
                    }
                    else -> {
                        bootSpinner.visibility = View.VISIBLE
                        bootLogScroll.visibility = View.GONE
                        bootActionsRow.visibility = View.GONE
                        if (!loadedServer) bootOverlay.visibility = View.VISIBLE
                    }
                }
            }
        }
        lifecycleScope.launch {
            OmbAccessibilityService.connected.collectLatest { bridge.pushCapabilitiesUpdate() }
        }
    }

    private fun buildBootOverlay(): LinearLayout {
        val density = resources.displayMetrics.density
        val pad = (24 * density).roundToInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#111317"))
            setPadding(pad, pad, pad, pad)
        }
        bootSpinner = ProgressBar(this)
        bootLabel = TextView(this).apply {
            text = "Starting OpenMausBot..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).roundToInt(), 0, (12 * density).roundToInt())
        }
        bootLogText = TextView(this).apply {
            setTextColor(Color.parseColor("#E6EDF3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((12 * density).roundToInt(), (10 * density).roundToInt(), (12 * density).roundToInt(), (10 * density).roundToInt())
        }
        bootLogScroll = ScrollView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#1B1F27"))
            addView(bootLogText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val btnMinHeight = (48 * density).roundToInt()
        val btnHPad = (18 * density).roundToInt()
        val retryBtn = Button(this).apply {
            text = "Retry Now"
            minimumHeight = btnMinHeight
            setPadding(btnHPad, (10 * density).roundToInt(), btnHPad, (10 * density).roundToInt())
            setOnClickListener {
                bootSpinner.visibility = View.VISIBLE
                bootLogScroll.visibility = View.GONE
                bootActionsRow.visibility = View.GONE
                bootLabel.text = "Retrying startup..."
                if (OmbServerService.state.value.stage == ServerBootStage.READY) {
                    pageRendered = false
                    loadedServer = true
                    val targetUrl = initialWorkspaceUrl()
                    syncOwnerCookieForUrl(targetUrl)
                    refreshDocumentStartScripts()
                    webView.removeCallbacks(bootWatchdogRunnable)
                    webView.postDelayed(bootWatchdogRunnable, 12_000L)
                    webView.loadUrl(targetUrl)
                } else {
                    loadedServer = false
                    OmbServerService.retry(this@MainActivity)
                }
            }
        }
        val exportBtn = Button(this).apply {
            text = "Share Log"
            minimumHeight = btnMinHeight
            setPadding(btnHPad, (10 * density).roundToInt(), btnHPad, (10 * density).roundToInt())
            setOnClickListener { bridge.exportDiagnosticsSync() }
        }
        bootActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, (14 * density).roundToInt(), 0, 0)
            addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (12 * density).roundToInt()
            })
            addView(exportBtn)
        }
        layout.addView(bootSpinner)
        layout.addView(bootLabel)
        layout.addView(bootLogScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (220 * density).roundToInt()))
        layout.addView(bootActionsRow)
        return layout
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildViewerOverlay(): LinearLayout {
        val density = resources.displayMetrics.density
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#181B22"))
            setPadding((14 * density).roundToInt(), (8 * density).roundToInt(), (10 * density).roundToInt(), (8 * density).roundToInt())
        }
        viewerTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = Button(this).apply {
            text = "Close"
            minimumHeight = (48 * density).roundToInt()
            setPadding((16 * density).roundToInt(), (8 * density).roundToInt(), (16 * density).roundToInt(), (8 * density).roundToInt())
            setOnClickListener { closeDesktopViewer(activeViewerContextId) }
        }
        header.addView(viewerTitle)
        header.addView(closeBtn)

        viewerWebView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = WebViewClient()
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#111317"))
            addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(viewerWebView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun attachBrowserPaneView(paneView: WebView?, xDp: Int, yDp: Int, wDp: Int, hDp: Int, visible: Boolean) {
        if (!visible || paneView == null || wDp <= 0 || hDp <= 0) {
            browserPaneHost.removeAllViews()
            browserPaneHost.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        val left = (xDp * density).roundToInt()
        val top = (yDp * density).roundToInt()
        val width = (wDp * density).roundToInt().coerceAtLeast(1)
        val height = (hDp * density).roundToInt().coerceAtLeast(1)
        (paneView.parent as? ViewGroup)?.let { parent ->
            if (parent !== browserPaneHost) parent.removeView(paneView)
        }
        val lp = FrameLayout.LayoutParams(width, height).apply {
            leftMargin = left
            topMargin = top
        }
        if (paneView.parent !== browserPaneHost) {
            browserPaneHost.removeAllViews()
            browserPaneHost.addView(paneView, lp)
        } else {
            paneView.layoutParams = lp
        }
        browserPaneHost.visibility = View.VISIBLE
    }

    fun openDesktopViewer(url: String, title: String, contextId: String): Boolean {
        runOnUiThread {
            activeViewerContextId = contextId
            viewerOpen = true
            viewerTitle.text = title.ifBlank { "Live Desktop" }
            viewerOverlay.visibility = View.VISIBLE
            viewerWebView.loadUrl(url)
            bridge.notifyDesktopViewerState(true, contextId)
        }
        return true
    }

    fun closeDesktopViewer(contextId: String?): Boolean {
        val current = activeViewerContextId
        if (!viewerOpen) return false
        if (contextId != null && current != null && contextId != current) return false
        runOnUiThread {
            viewerOpen = false
            activeViewerContextId = null
            viewerWebView.loadUrl("about:blank")
            viewerOverlay.visibility = View.GONE
            bridge.notifyDesktopViewerState(false, current)
        }
        return true
    }

    fun currentViewerState(): Pair<Boolean, String?> = viewerOpen to activeViewerContextId

    fun toggleMaximizeFullscreen(): Boolean {
        isWindowMaximized = !isWindowMaximized
        runOnUiThread {
            val ctrl = WindowInsetsControllerCompat(window, rootLayout)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (isWindowMaximized) ctrl.hide(WindowInsetsCompat.Type.systemBars())
            else ctrl.show(WindowInsetsCompat.Type.systemBars())
            bridge.notifyMaximizedChanged(isWindowMaximized)
        }
        return true
    }

    fun applySkinTheme(skin: String) {
        val light = skin in setOf("daylight", "linen", "paper", "sand", "warm", "ivory", "light", "morning")
        runOnUiThread {
            applySystemBarAppearance(darkIcons = light)
            val bg = if (light) Color.parseColor("#F5F4F0") else Color.parseColor("#111317")
            rootLayout.setBackgroundColor(bg)
            bootOverlay.setBackgroundColor(bg)
        }
    }

    private fun applySystemBarAppearance(darkIcons: Boolean) {
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.isAppearanceLightStatusBars = darkIcons
        ctrl.isAppearanceLightNavigationBars = darkIcons
    }

    fun localOrigin(): String = "http://127.0.0.1:${OmbApplication.instance.serverPort}"

    private fun savedOrigins(): Set<String> {
        val out = linkedSetOf(localOrigin())
        runCatching {
            val arr = JSONArray(OmbApplication.instance.keystoreVault.getSavedWorkspacesJson())
            for (i in 0 until arr.length()) {
                val origin = arr.optJSONObject(i)?.optString("origin")?.trim().orEmpty()
                if (origin.startsWith("http://") || origin.startsWith("https://")) out.add(origin.trimEnd('/'))
            }
        }
        return out
    }

    private fun isAllowedAppUrl(url: String): Boolean {
        val normalized = runCatching {
            val u = Uri.parse(url)
            "${u.scheme}://${u.encodedAuthority}".trimEnd('/')
        }.getOrNull() ?: return false
        return normalized in savedOrigins()
    }

    private fun initialWorkspaceUrl(): String {
        val activeId = OmbApplication.instance.keystoreVault.getActiveWorkspaceId()
        if (activeId == "local") return "${localOrigin()}/"
        runCatching {
            val arr = JSONArray(OmbApplication.instance.keystoreVault.getSavedWorkspacesJson())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == activeId) {
                    val origin = obj.optString("origin").trim().trimEnd('/')
                    if (origin.startsWith("http://") || origin.startsWith("https://")) return "$origin/"
                }
            }
        }
        return "${localOrigin()}/"
    }

    fun refreshDocumentStartScripts() {
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                scriptHandler?.remove()
                scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    bridge.buildDocumentStartScript(),
                    savedOrigins(),
                )
            }
        }
    }

    private fun recordWebError(line: String) {
        synchronized(recentWebErrors) {
            if (recentWebErrors.size >= 24) recentWebErrors.removeFirst()
            recentWebErrors.addLast(line.take(400))
        }
    }

    private fun syncOwnerCookieForUrl(url: String) {
        val cookie = OmbApplication.instance.webViewOwnerCookie ?: return
        if (!url.startsWith(localOrigin())) return
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setCookie(localOrigin(), "$cookie; Path=/; HttpOnly; SameSite=Lax")
            cm.flush()
        }
    }

    fun markWebViewRendered() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            pageRendered = true
            webView.removeCallbacks(bootWatchdogRunnable)
            bootOverlay.visibility = View.GONE
        }
    }

    private fun checkRootMountedAndReveal(attempt: Int) {
        if (isFinishing || isDestroyed || pageRendered) return
        webView.evaluateJavascript("(function(){try{var r=document.getElementById('root');return r?r.childElementCount:-1;}catch(e){return -2;}})()") { raw ->
            val count = raw?.trim()?.toIntOrNull() ?: -1
            if (count > 0) {
                markWebViewRendered()
            } else if (attempt < 4 && !pageRendered) {
                webView.postDelayed({ checkRootMountedAndReveal(attempt + 1) }, 350L)
            } else if (!pageRendered) {
                val url = webView.url ?: initialWorkspaceUrl()
                showWebBootError("Dashboard UI rendered blank (#root children=$count) at $url")
            }
        }
    }

    fun showWebBootError(message: String) {
        recordWebError(message)
        runOnUiThread {
            if (isFinishing || isDestroyed || pageRendered) return@runOnUiThread
            webView.removeCallbacks(bootWatchdogRunnable)
            bootSpinner.visibility = View.GONE
            bootLabel.text = "Unable to open OpenMausBot dashboard"
            val webEvents = synchronized(recentWebErrors) { recentWebErrors.joinToString("\n") }
            val srvTail = runCatching { appServerTail() }.getOrDefault("")
            val combined = buildString {
                append(message)
                if (webEvents.isNotBlank()) {
                    append("\n\nWeb events:\n").append(webEvents)
                }
                if (srvTail.isNotBlank()) {
                    append("\n\nServer tail:\n").append(srvTail)
                }
            }
            bootLogText.text = combined
            bootLogScroll.visibility = View.VISIBLE
            bootLogScroll.post { bootLogScroll.fullScroll(View.FOCUS_DOWN) }
            bootActionsRow.visibility = View.VISIBLE
            bootOverlay.visibility = View.VISIBLE
        }
    }

    private fun appServerTail(): String =
        OmbApplication.instance.runtimeManager.readRecentServerLog(maxLines = 40, maxChars = 6_000)

    fun loadWorkspaceUrl(url: String) {
        refreshDocumentStartScripts()
        runOnUiThread {
            pageRendered = false
            syncOwnerCookieForUrl(url)
            bootSpinner.visibility = View.VISIBLE
            bootLabel.text = "Loading workspace..."
            bootLogScroll.visibility = View.GONE
            bootActionsRow.visibility = View.GONE
            bootOverlay.visibility = View.VISIBLE
            webView.removeCallbacks(bootWatchdogRunnable)
            webView.postDelayed(bootWatchdogRunnable, 12_000L)
            webView.loadUrl(url)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val botId = intent?.getStringExtra(EXTRA_NOTIF_BOT_ID)
        val threadId = intent?.getStringExtra(EXTRA_NOTIF_THREAD_ID)
        if (!botId.isNullOrBlank() && !threadId.isNullOrBlank()) {
            bridge.pushNotificationOpen(botId, threadId)
        }
        val data = intent?.dataString ?: return
        if (data.startsWith("openmausbot://")) bridge.pushDeepLink(data)
    }

    override fun onResume() {
        super.onResume()
        OmbApplication.instance.activeActivity = WeakReference(this)
        bridge.pushCapabilitiesUpdate()
    }

    override fun onDestroy() {
        if (OmbApplication.instance.activeActivity?.get() === this) {
            OmbApplication.instance.activeActivity = null
        }
        OmbApplication.instance.botWebViewManager.paneHostHandler = null
        OmbApplication.instance.nsdBridge.stopDiscovery()
        runCatching { viewerWebView.destroy() }
        webView.destroy()
        super.onDestroy()
    }

    fun openAccessibilitySettings() { runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }
    fun openOverlaySettings() { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } }
    fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        runCatching { startActivity(intent) }
    }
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

    suspend fun showChoiceListBlocking(title: String, labels: List<String>): Int {
        val d = CompletableDeferred<Int>()
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels.toTypedArray()) { _, which -> d.complete(which) }
                .setNegativeButton("Cancel") { _, _ -> d.complete(-1) }
                .setOnCancelListener { d.complete(-1) }
                .show()
        }
        return d.await()
    }

    companion object {
        const val EXTRA_NOTIF_BOT_ID = "omb_notif_bot_id"
        const val EXTRA_NOTIF_THREAD_ID = "omb_notif_thread_id"
    }
}
