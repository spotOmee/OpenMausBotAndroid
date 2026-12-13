package com.openmausbot.app.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class BotWebViewManager(
    private val context: Context,
    private val postPaneEvent: (JsonObject) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabCounter = AtomicInteger(0)
    private val browsers = ConcurrentHashMap<String, BrowserState>()
    private val tabs = ConcurrentHashMap<String, TabState>()
    private val holds = ConcurrentHashMap<String, Boolean>()

    data class PaneLayoutRequest(
        val botId: String,
        val threadId: String?,
        val profile: String?,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val visible: Boolean,
    )

    @Volatile
    private var activeTabId: String? = null

    @Volatile
    private var pendingPaneLayout: PaneLayoutRequest? = null

    @Volatile
    var paneHostHandler: ((webView: WebView?, x: Int, y: Int, width: Int, height: Int, visible: Boolean) -> Unit)? = null

    private data class BrowserState(
        val id: String,
        val partition: String,
        val tabIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private inner class TabState(
        val browser: String,
        val tab: String,
        val target: String,
        val webView: WebView,
    ) {
        @Volatile var currentUrl: String = "about:blank"
        @Volatile var currentTitle: String = ""
        @Volatile var pendingDialogResult: JsResult? = null
        @Volatile var pendingPromptResult: JsPromptResult? = null
        @Volatile var screencastActive: Boolean = false
        val initScripts = mutableListOf<String>()
    }

    fun systemUserAgent(): String = WebSettings.getDefaultUserAgent(context)

    fun handlePaneCommand(msg: JsonObject) {
        val op = msg["op"]?.jsonPrimitive?.content ?: return
        when (op) {
            "hello" -> postHello()
            "open" -> {
                val browser = msg["browser"]?.jsonPrimitive?.content ?: return
                val partition = msg["partition"]?.jsonPrimitive?.content ?: return
                browsers[browser] = BrowserState(browser, partition)
                postPaneEvent(buildJsonObject {
                    put("type", JsonPrimitive(PANE_MESSAGE))
                    put("op", JsonPrimitive("opened"))
                    put("browser", JsonPrimitive(browser))
                    put("version", JsonPrimitive("131.0.0.0"))
                    put("userAgent", JsonPrimitive(systemUserAgent()))
                })
            }
            "create" -> {
                val browser = msg["browser"]?.jsonPrimitive?.content ?: return
                val req = msg["req"]?.jsonPrimitive?.intOrNull ?: return
                val url = msg["url"]?.jsonPrimitive?.content ?: "about:blank"
                mainHandler.post { createTab(browser, req, url) }
            }
            "cdp" -> {
                val browser = msg["browser"]?.jsonPrimitive?.content ?: return
                val req = msg["req"]?.jsonPrimitive?.intOrNull ?: return
                val tab = msg["tab"]?.jsonPrimitive?.content ?: return
                val method = msg["method"]?.jsonPrimitive?.content ?: return
                val params = msg["params"]?.jsonObject ?: buildJsonObject { }
                mainHandler.post { handleCdp(browser, req, tab, method, params) }
            }
            "front" -> {
                val tab = msg["tab"]?.jsonPrimitive?.content ?: return
                mainHandler.post {
                    activeTabId = tab
                    applyPendingPaneLayout()
                }
            }
            "close-tab" -> {
                val browser = msg["browser"]?.jsonPrimitive?.content ?: return
                val tab = msg["tab"]?.jsonPrimitive?.content ?: return
                mainHandler.post { destroyTab(browser, tab) }
            }
            "close" -> {
                val browser = msg["browser"]?.jsonPrimitive?.content ?: return
                mainHandler.post { closeBrowser(browser) }
            }
            "erase" -> mainHandler.post {
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
            }
            "set-cookies" -> {
                val req = msg["req"]?.jsonPrimitive?.intOrNull ?: return
                val cookies = msg["cookies"]?.jsonArray ?: JsonArray(emptyList())
                mainHandler.post {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    var written = 0
                    var refused = 0
                    for (entry in cookies) {
                        val obj = entry.jsonObject
                        val url = obj["url"]?.jsonPrimitive?.content
                        val name = obj["name"]?.jsonPrimitive?.content
                        val value = obj["value"]?.jsonPrimitive?.content
                        if (url.isNullOrBlank() || name.isNullOrBlank() || value == null) {
                            refused++
                        } else {
                            cm.setCookie(url, "$name=$value; Path=${obj["path"]?.jsonPrimitive?.content ?: "/"}")
                            written++
                        }
                    }
                    cm.flush()
                    postPaneEvent(buildJsonObject {
                        put("type", JsonPrimitive(PANE_MESSAGE))
                        put("op", JsonPrimitive("cookies-set"))
                        put("req", JsonPrimitive(req))
                        put("written", JsonPrimitive(written))
                        put("refused", JsonPrimitive(refused))
                    })
                }
            }
        }
    }

    fun postHello() {
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("hello"))
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTab(browser: String, req: Int, initialUrl: String) {
        val bState = browsers[browser] ?: BrowserState(browser, "persist:$browser").also { browsers[browser] = it }
        val tabId = "p${tabCounter.incrementAndGet()}"
        val targetId = UUID.randomUUID().toString()

        val wv = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.userAgentString = systemUserAgent()
            layout(0, 0, 1280, 800)
        }
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                val safeProfile = bState.partition.replace(Regex("[^A-Za-z0-9_-]"), "_")
                WebViewCompat.setProfile(wv, safeProfile)
            }
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        val state = TabState(browser, tabId, targetId, wv)
        tabs[tabId] = state
        bState.tabIds.add(tabId)
        activeTabId = tabId

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                state.currentUrl = url ?: "about:blank"
                for (script in state.initScripts) {
                    view.evaluateJavascript(script, null)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                state.currentUrl = url ?: state.currentUrl
                state.currentTitle = view.title.orEmpty()
                emitCdpEvent(tabId, "Page.frameNavigated", buildJsonObject {
                    put("frame", buildJsonObject {
                        put("id", JsonPrimitive(targetId))
                        put("url", JsonPrimitive(state.currentUrl))
                        put("loaderId", JsonPrimitive(targetId))
                    })
                })
                emitCdpEvent(tabId, "Page.loadEventFired", buildJsonObject {
                    put("timestamp", JsonPrimitive(SystemClock.elapsedRealtime() / 1000.0))
                })
                emitCdpEvent(tabId, "Page.lifecycleEvent", buildJsonObject {
                    put("frameId", JsonPrimitive(targetId))
                    put("loaderId", JsonPrimitive(targetId))
                    put("name", JsonPrimitive("load"))
                    put("timestamp", JsonPrimitive(SystemClock.elapsedRealtime() / 1000.0))
                })
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                state.currentTitle = title.orEmpty()
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                state.pendingDialogResult = result
                emitDialog(tabId, "alert", message.orEmpty(), "", url.orEmpty())
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                state.pendingDialogResult = result
                emitDialog(tabId, "confirm", message.orEmpty(), "", url.orEmpty())
                return true
            }

            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                state.pendingPromptResult = result
                emitDialog(tabId, "prompt", message.orEmpty(), defaultValue.orEmpty(), url.orEmpty())
                return true
            }
        }

        if (initialUrl.isNotBlank() && initialUrl != "about:blank") {
            state.currentUrl = initialUrl
            wv.loadUrl(initialUrl)
        } else {
            wv.loadUrl("about:blank")
        }

        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("created"))
            put("browser", JsonPrimitive(browser))
            put("req", JsonPrimitive(req))
            put("tab", JsonPrimitive(tabId))
            put("target", JsonPrimitive(targetId))
            put("url", JsonPrimitive(state.currentUrl))
            put("title", JsonPrimitive(state.currentTitle))
        })
        applyPendingPaneLayout()
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("tab"))
            put("browser", JsonPrimitive(browser))
            put("tab", JsonPrimitive(tabId))
            put("target", JsonPrimitive(targetId))
            put("url", JsonPrimitive(state.currentUrl))
            put("title", JsonPrimitive(state.currentTitle))
        })
    }

    private fun handleCdp(browser: String, req: Int, tabId: String, method: String, params: JsonObject) {
        val state = tabs[tabId]
        if (state == null || state.browser != browser) {
            postAnswerError(browser, req, "No target with given id found")
            return
        }
        val wv = state.webView
        when (method) {
            "Page.enable", "Page.setLifecycleEventsEnabled", "Network.enable", "Log.enable",
            "Target.setAutoAttach", "Emulation.setFocusEmulationEnabled", "Page.setInterceptFileChooserDialog",
            "Runtime.releaseObject", "Runtime.releaseObjectGroup", "Runtime.runIfWaitingForDebugger",
            "Runtime.terminateExecution", "Emulation.clearDeviceMetricsOverride",
            "Page.screencastFrameAck" -> postAnswer(browser, req, buildJsonObject { })

            "Network.setUserAgentOverride", "Emulation.setUserAgentOverride" -> {
                val ua = params["userAgent"]?.jsonPrimitive?.content
                if (!ua.isNullOrBlank()) wv.settings.userAgentString = ua
                postAnswer(browser, req, buildJsonObject { })
            }

            "Page.addScriptToEvaluateOnNewDocument" -> {
                val src = params["source"]?.jsonPrimitive?.content.orEmpty()
                if (src.isNotBlank()) state.initScripts.add(src)
                postAnswer(browser, req, buildJsonObject { put("identifier", JsonPrimitive(UUID.randomUUID().toString())) })
            }

            "Page.navigate" -> {
                val url = params["url"]?.jsonPrimitive?.content ?: "about:blank"
                state.currentUrl = url
                wv.loadUrl(url)
                postAnswer(browser, req, buildJsonObject {
                    put("frameId", JsonPrimitive(state.target))
                    put("loaderId", JsonPrimitive(state.target))
                })
            }

            "Page.reload" -> {
                wv.reload()
                postAnswer(browser, req, buildJsonObject { })
            }

            "Page.getFrameTree" -> postAnswer(browser, req, buildJsonObject {
                put("frameTree", buildJsonObject {
                    put("frame", buildJsonObject {
                        put("id", JsonPrimitive(state.target))
                        put("url", JsonPrimitive(state.currentUrl))
                        put("loaderId", JsonPrimitive(state.target))
                    })
                    put("childFrames", buildJsonArray { })
                })
            })

            "Page.getLayoutMetrics" -> postAnswer(browser, req, buildJsonObject {
                put("cssLayoutViewport", buildJsonObject { put("pageX", JsonPrimitive(0)); put("pageY", JsonPrimitive(0)); put("clientWidth", JsonPrimitive(1280)); put("clientHeight", JsonPrimitive(800)) })
                put("cssVisualViewport", buildJsonObject { put("pageX", JsonPrimitive(0)); put("pageY", JsonPrimitive(0)); put("clientWidth", JsonPrimitive(1280)); put("clientHeight", JsonPrimitive(800)); put("scale", JsonPrimitive(1)) })
                put("cssContentSize", buildJsonObject { put("x", JsonPrimitive(0)); put("y", JsonPrimitive(0)); put("width", JsonPrimitive(1280)); put("height", JsonPrimitive(800)) })
            })

            "Page.getNavigationHistory" -> {
                val list = wv.copyBackForwardList()
                val entries = buildJsonArray {
                    for (i in 0 until list.size) {
                        val item = list.getItemAtIndex(i)
                        add(buildJsonObject {
                            put("id", JsonPrimitive(i))
                            put("url", JsonPrimitive(item?.url.orEmpty()))
                            put("title", JsonPrimitive(item?.title.orEmpty()))
                        })
                    }
                }
                postAnswer(browser, req, buildJsonObject {
                    put("currentIndex", JsonPrimitive(list.currentIndex.coerceAtLeast(0)))
                    put("entries", entries)
                })
            }

            "Page.navigateToHistoryEntry" -> {
                val entryId = params["entryId"]?.jsonPrimitive?.intOrNull ?: 0
                val list = wv.copyBackForwardList()
                val steps = entryId - list.currentIndex
                if (steps != 0 && wv.canGoBackOrForward(steps)) wv.goBackOrForward(steps)
                postAnswer(browser, req, buildJsonObject { })
            }

            "Page.captureScreenshot" -> {
                val format = params["format"]?.jsonPrimitive?.content ?: "png"
                val quality = params["quality"]?.jsonPrimitive?.intOrNull ?: 85
                val data = renderWebViewBase64(wv, format, quality)
                postAnswer(browser, req, buildJsonObject { put("data", JsonPrimitive(data)) })
            }

            "Page.startScreencast" -> {
                state.screencastActive = true
                scheduleScreencast(state)
                postAnswer(browser, req, buildJsonObject { })
            }

            "Page.stopScreencast" -> {
                state.screencastActive = false
                postAnswer(browser, req, buildJsonObject { })
            }

            "Page.handleJavaScriptDialog" -> {
                val accept = params["accept"]?.jsonPrimitive?.booleanOrNull ?: true
                val promptText = params["promptText"]?.jsonPrimitive?.content
                state.pendingPromptResult?.let {
                    if (accept) it.confirm(promptText.orEmpty()) else it.cancel()
                }
                state.pendingDialogResult?.let {
                    if (accept) it.confirm() else it.cancel()
                }
                state.pendingPromptResult = null
                state.pendingDialogResult = null
                emitCdpEvent(tabId, "Page.javascriptDialogClosed", buildJsonObject { put("result", JsonPrimitive(accept)) })
                postAnswer(browser, req, buildJsonObject { })
            }

            "Input.dispatchMouseEvent" -> {
                val type = params["type"]?.jsonPrimitive?.content ?: "mouseMoved"
                val x = params["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val y = params["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                if (type == "mouseWheel") {
                    val dy = params["deltaY"]?.jsonPrimitive?.intOrNull ?: 0
                    val dx = params["deltaX"]?.jsonPrimitive?.intOrNull ?: 0
                    wv.scrollBy(dx, dy)
                } else {
                    val action = when (type) {
                        "mousePressed" -> MotionEvent.ACTION_DOWN
                        "mouseReleased" -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val now = SystemClock.uptimeMillis()
                    val ev = MotionEvent.obtain(now, now, action, x, y, 0)
                    wv.dispatchTouchEvent(ev)
                    ev.recycle()
                }
                postAnswer(browser, req, buildJsonObject { })
            }

            "Input.insertText" -> {
                val text = params["text"]?.jsonPrimitive?.content.orEmpty()
                val q = org.json.JSONObject.quote(text)
                val js = "(()=>{const e=document.activeElement;if(!e)return false;if('value'in e){e.value=(e.value||'')+$q;e.dispatchEvent(new Event('input',{bubbles:true}));return true;}if(e.isContentEditable){document.execCommand('insertText',false,$q);return true;}return false;})()"
                wv.evaluateJavascript(js) { postAnswer(browser, req, buildJsonObject { }) }
            }

            "Input.dispatchKeyEvent" -> {
                val key = params["key"]?.jsonPrimitive?.content.orEmpty()
                val type = params["type"]?.jsonPrimitive?.content ?: "keyDown"
                if (type == "keyDown" && key.length == 1) {
                    val q = org.json.JSONObject.quote(key)
                    wv.evaluateJavascript("(()=>{const e=document.activeElement;if(e&&'value'in e){e.value+=$q;e.dispatchEvent(new Event('input',{bubbles:true}));}})()", null)
                } else if (type == "keyDown" && key == "Enter") {
                    wv.evaluateJavascript("(()=>{const e=document.activeElement;if(e&&e.form&&e.form.requestSubmit)e.form.requestSubmit();})()", null)
                }
                postAnswer(browser, req, buildJsonObject { })
            }

            "Accessibility.getFullAXTree" -> {
                val js = "(()=>{window.__ombNodes=window.__ombNodes||new Map();let n=window.__ombNextId||1;const o=[];const w=(el,d)=>{if(!el||d>12||o.length>300)return;let id=el.__ombId;if(!id){id=n++;el.__ombId=id;window.__ombNodes.set(id,el);}const t=(el.tagName||'').toLowerCase();const r=el.getAttribute?.('role')||(t==='a'?'link':t==='button'?'button':t==='input'?'textbox':'generic');const nm=(el.getAttribute?.('aria-label')||el.innerText||el.value||'').trim().slice(0,180);o.push({nodeId:String(id),backendDOMNodeId:id,role:{value:r},name:{value:nm},value:{value:String(el.value||'')}});for(const c of(el.children||[]))w(c,d+1);};w(document.body,0);window.__ombNextId=n;return o;})()"
                wv.evaluateJavascript(js) { raw ->
                    val arr = runCatching {
                        Json.parseToJsonElement(raw ?: "[]").jsonArray
                    }.getOrElse { JsonArray(emptyList()) }
                    postAnswer(browser, req, buildJsonObject { put("nodes", arr) })
                }
            }

            "DOM.getBoxModel", "DOM.getContentQuads" -> {
                val nodeId = params["backendNodeId"]?.jsonPrimitive?.intOrNull ?: 0
                wv.evaluateJavascript(
                    "(()=>{const el=window.__ombNodes?.get($nodeId);if(!el)return null;const r=el.getBoundingClientRect();return [r.left,r.top,r.right,r.top,r.right,r.bottom,r.left,r.bottom];})()",
                ) { raw ->
                    val arr = runCatching { Json.parseToJsonElement(raw ?: "[]").jsonArray }.getOrNull()
                    if (arr == null || arr.size < 8) {
                        postAnswerError(browser, req, "Could not compute box model")
                    } else if (method == "DOM.getContentQuads") {
                        postAnswer(browser, req, buildJsonObject { put("quads", buildJsonArray { add(arr) }) })
                    } else {
                        postAnswer(browser, req, buildJsonObject { put("model", buildJsonObject { put("content", arr) }) })
                    }
                }
            }

            "Runtime.evaluate" -> {
                val expr = params["expression"]?.jsonPrimitive?.content ?: "undefined"
                wv.evaluateJavascript("(()=>{try{return{ok:true,value:($expr)};}catch(e){return{ok:false,error:String(e)};}})()") { raw ->
                    val el = runCatching { Json.parseToJsonElement(raw ?: "{}").jsonObject }.getOrNull()
                    val v = el?.get("value")
                    postAnswer(browser, req, buildJsonObject {
                        put("result", buildJsonObject {
                            put("type", JsonPrimitive(if (v == null) "undefined" else "object"))
                            if (v != null) put("value", v)
                        })
                    })
                }
            }

            "Network.getCookies" -> {
                val url = state.currentUrl.takeIf { it.startsWith("http") }
                val rawCookie = if (url != null) CookieManager.getInstance().getCookie(url).orEmpty() else ""
                val list = buildJsonArray {
                    for (pair in rawCookie.split(";")) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            add(buildJsonObject {
                                put("name", JsonPrimitive(pair.substring(0, eq).trim()))
                                put("value", JsonPrimitive(pair.substring(eq + 1).trim()))
                            })
                        }
                    }
                }
                postAnswer(browser, req, buildJsonObject { put("cookies", list) })
            }

            else -> postAnswer(browser, req, buildJsonObject { })
        }
    }

    private fun scheduleScreencast(state: TabState) {
        if (!state.screencastActive) return
        mainHandler.postDelayed({
            if (!state.screencastActive || !tabs.containsKey(state.tab)) return@postDelayed
            val data = renderWebViewBase64(state.webView, "jpeg", 70)
            emitCdpEvent(state.tab, "Page.screencastFrame", buildJsonObject {
                put("data", JsonPrimitive(data))
                put("sessionId", JsonPrimitive(1))
                put("metadata", buildJsonObject {
                    put("deviceWidth", JsonPrimitive(1280))
                    put("deviceHeight", JsonPrimitive(800))
                    put("pageScaleFactor", JsonPrimitive(1))
                    put("offsetTop", JsonPrimitive(0))
                    put("scrollOffsetX", JsonPrimitive(0))
                    put("scrollOffsetY", JsonPrimitive(0))
                })
            })
            scheduleScreencast(state)
        }, 450L)
    }

    private fun renderWebViewBase64(wv: WebView, format: String, quality: Int): String {
        val w = wv.width.coerceAtLeast(360)
        val h = wv.height.coerceAtLeast(640)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        wv.draw(canvas)
        val out = ByteArrayOutputStream()
        val cf = if (format == "jpeg") Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
        bmp.compress(cf, quality.coerceIn(10, 100), out)
        bmp.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun emitDialog(tab: String, type: String, message: String, defaultPrompt: String, url: String) {
        emitCdpEvent(tab, "Page.javascriptDialogOpening", buildJsonObject {
            put("type", JsonPrimitive(type))
            put("message", JsonPrimitive(message))
            put("defaultPrompt", JsonPrimitive(defaultPrompt))
            put("url", JsonPrimitive(url))
        })
    }

    private fun emitCdpEvent(tabId: String, method: String, params: JsonObject) {
        val state = tabs[tabId] ?: return
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("event"))
            put("browser", JsonPrimitive(state.browser))
            put("tab", JsonPrimitive(tabId))
            put("method", JsonPrimitive(method))
            put("params", params)
        })
    }

    private fun postAnswer(browser: String, req: Int, result: JsonObject) {
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("answer"))
            put("browser", JsonPrimitive(browser))
            put("req", JsonPrimitive(req))
            put("result", result)
        })
    }

    private fun postAnswerError(browser: String, req: Int, message: String) {
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("answer"))
            put("browser", JsonPrimitive(browser))
            put("req", JsonPrimitive(req))
            put("error", buildJsonObject { put("message", JsonPrimitive(message)) })
        })
    }

    private fun destroyTab(browser: String, tabId: String) {
        val state = tabs.remove(tabId) ?: return
        state.screencastActive = false
        browsers[browser]?.tabIds?.remove(tabId)
        state.webView.destroy()
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("tab-gone"))
            put("browser", JsonPrimitive(browser))
            put("tab", JsonPrimitive(tabId))
        })
    }

    private fun closeBrowser(browser: String) {
        val b = browsers.remove(browser) ?: return
        for (tabId in b.tabIds.toList()) destroyTab(browser, tabId)
        postPaneEvent(buildJsonObject {
            put("type", JsonPrimitive(PANE_MESSAGE))
            put("op", JsonPrimitive("closed"))
            put("browser", JsonPrimitive(browser))
            put("reason", JsonPrimitive("closed"))
        })
    }

    fun showPane(
        botId: String,
        threadId: String?,
        profile: String?,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        visible: Boolean,
    ): Boolean {
        val req = PaneLayoutRequest(botId, threadId, profile, x, y, width, height, visible)
        pendingPaneLayout = if (visible && width > 0 && height > 0) req else null
        var mounted = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                mounted = applyPaneLayoutNow(req)
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(400, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return mounted
    }

    fun setPaneHold(botId: String, held: Boolean): Boolean {
        holds[botId] = held
        return held
    }

    private fun resolveTabForPane(req: PaneLayoutRequest): TabState? {
        activeTabId?.let { id -> tabs[id] }?.let { tab ->
            if (req.profile.isNullOrBlank() || tab.browser.contains(req.profile) || browsers[tab.browser]?.partition?.contains(req.profile) == true) {
                return tab
            }
        }
        val candidates = tabs.values.toList()
        if (!req.profile.isNullOrBlank()) {
            candidates.lastOrNull { it.browser.contains(req.profile) || browsers[it.browser]?.partition?.contains(req.profile) == true }?.let { return it }
        }
        return candidates.lastOrNull { it.browser.contains(req.botId) } ?: candidates.lastOrNull()
    }

    private fun applyPendingPaneLayout() {
        val req = pendingPaneLayout ?: return
        applyPaneLayoutNow(req)
    }

    private fun applyPaneLayoutNow(req: PaneLayoutRequest): Boolean {
        val handler = paneHostHandler ?: return false
        if (!req.visible || req.width <= 0 || req.height <= 0) {
            handler(null, 0, 0, 0, 0, false)
            return false
        }
        val tab = resolveTabForPane(req)
        if (tab == null) {
            handler(null, 0, 0, 0, 0, false)
            return false
        }
        handler(tab.webView, req.x, req.y, req.width, req.height, true)
        return true
    }

    companion object {
        const val PANE_MESSAGE = "openmausbot:browser-pane"
    }
}
