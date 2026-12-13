package com.openmausbot.app.bridge

import android.Manifest
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.R
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.overlay.PointOverlayService
import com.openmausbot.app.screen.ScreenFrame
import com.openmausbot.app.service.OmbServerService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OgbWebViewBridge(
    private val activity: MainActivity,
    private val webView: WebView,
) {
    private val app = OmbApplication.instance
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private val notifIds = AtomicInteger(2000)

    private data class WorkspaceRecord(
        val id: String,
        val name: String,
        val kind: String, // "local" | "server"
        val origin: String? = null,
        val color: String? = null,
        val localPath: String? = null,
    )

    init {
        app.speechBridge.onTranscript = { partial, text, error ->
            val payload = buildJsonObject {
                put("partial", JsonPrimitive(partial))
                if (text.isNotBlank()) put("text", JsonPrimitive(text))
                error?.let { put("error", JsonPrimitive(it)) }
            }
            emitToJs("__ombDispatchSpeechTranscript", payload.toString())
        }
        app.speechBridge.onSpeechEnd = { code, reason, message ->
            val payload = buildJsonObject {
                if (code != null) put("code", JsonPrimitive(code)) else put("code", JsonNull)
                reason?.let { put("reason", JsonPrimitive(it)) }
                message?.let { put("message", JsonPrimitive(it)) }
            }
            emitToJs("__ombDispatchSpeechEnd", payload.toString())
        }
        app.onPointCaptureListener = { path, prompt, _, _, _, _ ->
            val payload = buildJsonObject {
                put("id", JsonPrimitive(UUID.randomUUID().toString()))
                put("path", JsonPrimitive(path))
                put("prompt", JsonPrimitive(prompt))
            }
            emitToJs("__ombDispatchPointCapture", payload.toString())
        }
    }

    fun pushCapabilitiesUpdate() {
        emitToJs("__ombDispatchCapabilities", capabilitiesJson().toString())
    }

    fun pushWorkspacesChanged() {
        emitToJs("__ombDispatchWorkspacesChanged", "null")
    }

    fun notifyMaximizedChanged(maximized: Boolean) {
        emitToJs("__ombDispatchMaximizedChanged", maximized.toString())
    }

    fun notifyDesktopViewerState(open: Boolean, contextId: String?) {
        val payload = buildJsonObject {
            put("open", JsonPrimitive(open))
            if (contextId != null) put("contextId", JsonPrimitive(contextId)) else put("contextId", JsonNull)
        }
        emitToJs("__ombDispatchDesktopViewerState", payload.toString())
    }

    fun pushNotificationOpen(botId: String, threadId: String) {
        val payload = buildJsonObject {
            put("botId", JsonPrimitive(botId))
            put("threadId", JsonPrimitive(threadId))
        }
        emitToJs("__ombDispatchNotificationOpen", payload.toString())
    }

    fun pushDeepLink(url: String) {
        val q = JSONObject.quote(url)
        when {
            url.startsWith("openmausbot://install") -> emitToJs("__ombDispatchPackageInstall", q)
            url.startsWith("openmausbot://cloud") -> emitToJs("__ombDispatchOpenSettings", "\"cloud\"")
            url.startsWith("openmausbot://") -> emitToJs("__ombDispatchChatLink", q)
        }
    }

    private fun emitToJs(fnName: String, jsonArg: String) {
        mainHandler.post {
            webView.evaluateJavascript("if (window.$fnName) window.$fnName($jsonArg);", null)
        }
    }

    private suspend fun isCurrentPageLocal(): Boolean {
        val d = CompletableDeferred<String?>()
        mainHandler.post { d.complete(webView.url) }
        val current = d.await() ?: return true
        return current.startsWith(activity.localOrigin())
    }

    private fun requireLocalPage(isLocal: Boolean, method: String) {
        if (!isLocal) throw SecurityException("Remote page is not allowed to call $method")
    }

    @JavascriptInterface
    fun getLanguageChoiceSync(): String? = app.keystoreVault.getLanguage()

    @JavascriptInterface
    fun getAnalyticsEnabledSync(): Boolean = app.keystoreVault.getAnalyticsEnabled()

    @JavascriptInterface
    fun getAnalyticsIdSync(): String = app.keystoreVault.getOrCreateInstallId()

    @JavascriptInterface
    fun reportPageReady() {
        activity.markWebViewRendered()
    }

    @JavascriptInterface
    fun reportPageError(message: String) {
        activity.showWebBootError(message)
    }

    @JavascriptInterface
    fun invoke(callId: String, method: String, argsJson: String) {
        ioScope.launch {
            val args = runCatching { Json.parseToJsonElement(argsJson) }.getOrNull()
            runCatching { handleCall(method, args) }
                .onSuccess { resultJson -> resolveCall(callId, true, resultJson) }
                .onFailure { err ->
                    val msg = JSONObject.quote(err.message ?: "Bridge error")
                    resolveCall(callId, false, msg)
                }
        }
    }

    private fun resolveCall(callId: String, ok: Boolean, payloadJson: String) {
        val escapedId = JSONObject.quote(callId)
        mainHandler.post {
            webView.evaluateJavascript("window.__ombResolve($escapedId, $ok, $payloadJson);", null)
        }
    }

    fun exportDiagnosticsSync(): String {
        val logTail = runCatching { app.runtimeManager.readRecentServerLog(maxLines = 200, maxChars = 64_000).ifBlank { "No logs." } }.getOrDefault("No logs.")
        val f = File(activity.cacheDir, "shared-transcripts/openmausbot-diagnostics.txt").apply {
            parentFile?.mkdirs()
            writeText("OpenMausBot Android Diagnostics\nStatus: ${app.bridgeServer.statusJson()}\n\n$logTail")
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
        mainHandler.post {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(share, "Export diagnostics"))
        }
        return f.absolutePath
    }

    private suspend fun handleCall(method: String, args: kotlinx.serialization.json.JsonElement?): String {
        val arr = args as? JsonArray
        val first = arr?.firstOrNull()
        val isLocal = isCurrentPageLocal()

        return when (method) {
            "getCapabilities" -> capabilitiesJson().toString()
            "windowFrame.state" -> buildJsonObject {
                put("on", JsonPrimitive(app.keystoreVault.getWindowFrame()))
                put("restart", JsonPrimitive(false))
            }.toString()
            "windowFrame.set" -> {
                val on = first?.jsonPrimitive?.booleanOrNull ?: true
                app.keystoreVault.setWindowFrame(on)
                pushCapabilitiesUpdate()
                buildJsonObject {
                    put("on", JsonPrimitive(on))
                    put("restart", JsonPrimitive(false))
                }.toString()
            }
            "windowControls.minimize", "windowControls.close" -> {
                activity.runOnUiThread { activity.moveTaskToBack(true) }
                "true"
            }
            "windowControls.toggleMaximize" -> activity.toggleMaximizeFullscreen().toString()
            "windowControls.state" -> buildJsonObject {
                put("maximized", JsonPrimitive(activity.isWindowMaximized))
            }.toString()
            "applySkin" -> {
                activity.applySkinTheme(first?.jsonPrimitive?.content.orEmpty())
                "true"
            }
            "setUnreadCount" -> {
                val count = first?.jsonPrimitive?.intOrNull ?: 0
                OmbServerService.updateUnreadBadge(activity, count)
                "null"
            }
            "relaunch" -> {
                activity.runOnUiThread { activity.recreate() }
                "true"
            }
            "openLogsFolder" -> {
                val path = exportDiagnosticsSync()
                buildJsonObject {
                    put("folder", JsonPrimitive(File(path).parentFile?.absolutePath ?: app.runtimeManager.logsDir.absolutePath))
                    put("opened", JsonPrimitive(true))
                }.toString()
            }
            "desktopNotices.state" -> {
                val seen = runCatching { JSONArray(app.keystoreVault.getSeenNoticesJson()) }.getOrNull() ?: JSONArray()
                buildJsonObject {
                    put("seen", buildJsonArray {
                        for (i in 0 until seen.length()) add(JsonPrimitive(seen.optString(i)))
                    })
                    put("cloud", JsonPrimitive(true))
                }.toString()
            }
            "desktopNotices.seen" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                if (id.isNotBlank()) {
                    val arrSeen = runCatching { JSONArray(app.keystoreVault.getSeenNoticesJson()) }.getOrNull() ?: JSONArray()
                    val existing = (0 until arrSeen.length()).map { arrSeen.optString(it) }
                    if (id !in existing) {
                        arrSeen.put(id)
                        app.keystoreVault.setSeenNoticesJson(arrSeen.toString())
                    }
                }
                "null"
            }
            "updatesConsent.state" -> {
                val raw = app.keystoreVault.getUpdatesConsentJson()
                val obj = runCatching { raw?.let { Json.parseToJsonElement(it).jsonObject } }.getOrNull()
                buildJsonObject {
                    put("available", JsonPrimitive(false))
                    put("due", JsonPrimitive(false))
                    put("signedIn", JsonPrimitive(false))
                    put("status", JsonPrimitive(obj?.get("status")?.jsonPrimitive?.contentOrNull ?: "unasked"))
                    obj?.get("email")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                        put("email", JsonPrimitive(it))
                    }
                }.toString()
            }
            "updatesConsent.choose" -> {
                val obj = first as? JsonObject
                val status = obj?.get("status")?.jsonPrimitive?.contentOrNull ?: "declined"
                val email = obj?.get("email")?.jsonPrimitive?.contentOrNull
                val saved = buildJsonObject {
                    put("available", JsonPrimitive(false))
                    put("due", JsonPrimitive(false))
                    put("signedIn", JsonPrimitive(false))
                    put("status", JsonPrimitive(status))
                    if (!email.isNullOrBlank()) put("email", JsonPrimitive(email))
                }.toString()
                app.keystoreVault.setUpdatesConsentJson(saved)
                saved
            }
            "desktopNotifications.status" -> {
                val granted = notificationsGranted()
                buildJsonObject {
                    put("state", JsonPrimitive(if (granted) "on" else "blocked"))
                    put("settings", JsonPrimitive(true))
                }.toString()
            }
            "desktopNotifications.openSettings" -> {
                activity.openNotificationSettings()
                "true"
            }
            "desktopNotifications.show" -> {
                val obj = first as? JsonObject ?: return "false"
                showNativeNotification(obj, isTest = false).first.toString()
            }
            "desktopNotifications.test" -> {
                val obj = first as? JsonObject ?: JsonObject(emptyMap())
                val (ok, detail) = showNativeNotification(obj, isTest = true)
                buildJsonObject {
                    put("tested", JsonPrimitive(if (ok) "shown" else "failed"))
                    if (!detail.isNullOrBlank()) put("detail", JsonPrimitive(detail))
                }.toString()
            }
            "browserPane.show" -> {
                requireLocalPage(isLocal, method)
                val obj = first as? JsonObject ?: return "{\"shown\":false}"
                val botId = obj["botId"]?.jsonPrimitive?.content.orEmpty()
                val threadId = obj["threadId"]?.jsonPrimitive?.content
                val profile = obj["profile"]?.jsonPrimitive?.content
                val visible = obj["visible"]?.jsonPrimitive?.booleanOrNull == true
                val b = obj["bounds"] as? JsonObject
                val x = b?.get("x")?.jsonPrimitive?.intOrNull ?: 0
                val y = b?.get("y")?.jsonPrimitive?.intOrNull ?: 0
                val w = b?.get("width")?.jsonPrimitive?.intOrNull ?: 0
                val h = b?.get("height")?.jsonPrimitive?.intOrNull ?: 0
                val shown = app.botWebViewManager.showPane(botId, threadId, profile, x, y, w, h, visible)
                buildJsonObject { put("shown", JsonPrimitive(shown)) }.toString()
            }
            "browserPane.hold" -> {
                requireLocalPage(isLocal, method)
                val obj = first as? JsonObject ?: return "{\"held\":false}"
                val botId = obj["botId"]?.jsonPrimitive?.content.orEmpty()
                val held = obj["held"]?.jsonPrimitive?.booleanOrNull == true
                val res = app.botWebViewManager.setPaneHold(botId, held)
                buildJsonObject { put("held", JsonPrimitive(res)) }.toString()
            }
            "desktopViewer.open" -> {
                requireLocalPage(isLocal, method)
                val url = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val title = arr?.getOrNull(1)?.jsonPrimitive?.content.orEmpty()
                val contextId = arr?.getOrNull(2)?.jsonPrimitive?.content ?: UUID.randomUUID().toString()
                if (!url.startsWith("http://") && !url.startsWith("https://")) return "false"
                activity.openDesktopViewer(url, title, contextId).toString()
            }
            "desktopViewer.close" -> {
                requireLocalPage(isLocal, method)
                val contextId = first?.jsonPrimitive?.content
                activity.closeDesktopViewer(contextId).toString()
            }
            "desktopViewer.currentState" -> {
                val (open, cid) = activity.currentViewerState()
                buildJsonObject {
                    put("open", JsonPrimitive(open))
                    if (cid != null) put("contextId", JsonPrimitive(cid)) else put("contextId", JsonNull)
                }.toString()
            }
            "localApps.openWindow" -> {
                requireLocalPage(isLocal, method)
                val id = first?.jsonPrimitive?.content.orEmpty()
                if (id.isBlank()) return "false"
                activity.openDesktopViewer("${activity.localOrigin()}/apps/$id", "App", "app:$id").toString()
            }
            "localApps.openChat" -> {
                val link = first?.jsonPrimitive?.content.orEmpty()
                if (link.isNotBlank()) pushDeepLink(link)
                "true"
            }
            "rail.state", "rail.setHidden" -> {
                if (method == "rail.setHidden") {
                    app.keystoreVault.setRailHidden(first?.jsonPrimitive?.booleanOrNull == true)
                }
                buildJsonObject {
                    // Android draws the workspace rail and switcher directly inside the responsive shell.
                    put("available", JsonPrimitive(false))
                    put("hidden", JsonPrimitive(app.keystoreVault.getRailHidden()))
                }.toString()
            }
            "workspaces.state" -> currentWorkspaceStateJson().toString()
            "workspaces.line" -> "null"
            "workspaces.places" -> railPlacesJson().toString()
            "workspaces.look" -> buildJsonObject {
                val active = activeWorkspace()
                val c = active.color
                if (c != null) put("color", JsonPrimitive(c)) else put("color", JsonNull)
            }.toString()
            "workspaces.open" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                openWorkspaceById(id).toString()
            }
            "workspaces.thisComputer" -> {
                openWorkspaceById("local")
                "{\"outcome\":\"opened\"}"
            }
            "workspaces.color" -> {
                val swatch = first?.jsonPrimitive?.content
                val activeId = app.keystoreVault.getActiveWorkspaceId()
                saveWorkspaceColor(activeId, swatch)
                pushWorkspacesChanged()
                "{\"outcome\":\"saved\"}"
            }
            "workspaces.recolor" -> {
                val id = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val swatch = arr?.getOrNull(1)?.jsonPrimitive?.content
                saveWorkspaceColor(id, swatch)
                pushWorkspacesChanged()
                "{\"outcome\":\"saved\"}"
            }
            "workspaces.rename" -> {
                val id = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val name = arr?.getOrNull(1)?.jsonPrimitive?.content?.trim().orEmpty()
                renameSavedWorkspace(id, name).toString()
            }
            "workspaces.remove" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                removeSavedWorkspace(id).toString()
            }
            "workspaces.local.create" -> {
                val name = arr?.getOrNull(0)?.jsonPrimitive?.content?.trim().orEmpty()
                val color = arr?.getOrNull(1)?.jsonPrimitive?.content
                createLocalWorkspace(name, color).toString()
            }
            "workspaces.local.edit" -> {
                val id = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val changes = arr?.getOrNull(1) as? JsonObject
                editLocalWorkspace(id, changes).toString()
            }
            "workspaces.local.remove" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                removeSavedWorkspace(id).toString()
            }
            "workspaces.probe" -> {
                val address = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                probeRemoteAddress(address).toString()
            }
            "workspaces.add" -> {
                val choice = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val link = arr?.getOrNull(1)?.jsonPrimitive?.content
                val code = arr?.getOrNull(2)?.jsonPrimitive?.content
                addWorkspace(choice, link, code).toString()
            }
            "workspaces.menu" -> {
                openWorkspaceSwitcherDialog()
                "null"
            }
            "workspaces.homeOffers", "workspaces.settingsPlaces" -> "[]"
            "workspaces.settingsMenu" -> {
                openWorkspaceSwitcherDialog()
                "null"
            }
            "workspaces.together" -> "false"
            "environments.state" -> environmentsStateJson().toString()
            "environments.switch" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                val opened = openWorkspaceById(id)
                buildJsonObject { put("ok", JsonPrimitive(opened["outcome"]?.jsonPrimitive?.content == "opened")) }.toString()
            }
            "environments.forget" -> {
                val id = first?.jsonPrimitive?.content.orEmpty()
                val res = removeSavedWorkspace(id)
                buildJsonObject { put("ok", JsonPrimitive(res["outcome"]?.jsonPrimitive?.content == "removed")) }.toString()
            }
            "environments.status" -> environmentsStatusJson().toString()
            "environments.retry" -> environmentsStatusJson().toString()
            "environments.pickDir" -> activity.pickFolderBlocking()?.let { JSONObject.quote(it) } ?: "null"
            "environments.create" -> {
                val name = arr?.getOrNull(0)?.jsonPrimitive?.content?.trim().orEmpty()
                createLocalWorkspace(name, null).toString()
            }
            "environments.addFromLink" -> {
                val link = arr?.getOrNull(0)?.jsonPrimitive?.content
                addWorkspace("link", link, null).toString()
            }

            // Local device hardware / runtime controls (strictly guarded to local page!)
            "androidHost.status" -> { requireLocalPage(isLocal, method); app.bridgeServer.statusJson().toString() }
            "androidHost.openAccessibilitySettings" -> { requireLocalPage(isLocal, method); activity.openAccessibilitySettings(); "null" }
            "androidHost.openOverlaySettings" -> { requireLocalPage(isLocal, method); activity.openOverlaySettings(); "null" }
            "androidHost.openBatterySettings" -> { requireLocalPage(isLocal, method); activity.openBatterySettings(); "null" }
            "androidHost.requestScreenCapture" -> { requireLocalPage(isLocal, method); activity.requestScreenCaptureBlocking().toString() }
            "androidHost.capturePreviewFrame" -> {
                requireLocalPage(isLocal, method)
                val frame = captureScreenPreview()
                if (frame == null) "null" else buildJsonObject {
                    put("dataUrl", JsonPrimitive(frame.toDataUrl()))
                    put("width", JsonPrimitive(frame.width))
                    put("height", JsonPrimitive(frame.height))
                }.toString()
            }
            "androidHost.startPointOverlay" -> {
                requireLocalPage(isLocal, method)
                if (PointOverlayService.isPermitted(activity)) {
                    activity.startService(Intent(activity, PointOverlayService::class.java))
                } else {
                    activity.openOverlaySettings()
                }
                "null"
            }
            "androidHost.scanQr" -> {
                requireLocalPage(isLocal, method)
                val value = activity.scanQrBlocking()
                if (value == null) "null" else JSONObject.quote(value)
            }
            "screenFrame" -> {
                requireLocalPage(isLocal, method)
                val frame = captureScreenPreview()
                if (frame == null) "null" else JSONObject.quote(frame.toDataUrl())
            }
            "localControl.status" -> { requireLocalPage(isLocal, method); localControlStatusJson().toString() }
            "localControl.enable", "localControl.retry" -> {
                requireLocalPage(isLocal, method)
                if (!OmbAccessibilityService.connected.value) activity.openAccessibilitySettings()
                localControlStatusJson().toString()
            }
            "localControl.disable" -> { requireLocalPage(isLocal, method); localControlStatusJson().toString() }
            "speechStart" -> {
                requireLocalPage(isLocal, method)
                val obj = first as? JsonObject
                val endpointMs = obj?.get("endpointMs")?.jsonPrimitive?.longOrNull
                val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (!hasMic && !activity.requestMicPermissionBlocking()) {
                    throw IllegalStateException("Microphone permission denied")
                }
                app.speechBridge.startDictation(endpointMs)
                "null"
            }
            "speechFinish" -> { requireLocalPage(isLocal, method); app.speechBridge.finishDictation(); "null" }
            "speechStop" -> { requireLocalPage(isLocal, method); app.speechBridge.stopDictation(); "null" }
            "permStatus" -> {
                val mic = if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "granted" else "not-determined"
                "{\"mic\":\"$mic\",\"pageMic\":\"${if (isLocal) "allowed" else "refused"}\"}"
            }
            "permRequestMic" -> { requireLocalPage(isLocal, method); activity.requestMicPermissionBlocking().toString() }
            "permOpenSettings" -> {
                when (first?.jsonPrimitive?.content) {
                    "accessibility" -> activity.openAccessibilitySettings()
                    "screen" -> activity.requestScreenCaptureBlocking()
                    else -> activity.openAppSettings()
                }
                "null"
            }
            "copyText" -> {
                val text = first?.jsonPrimitive?.content.orEmpty()
                mainHandler.post {
                    activity.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("OpenMausBot", text))
                }
                "true"
            }
            "confirm" -> activity.showConfirmBlocking(first?.jsonPrimitive?.content ?: "Confirm?").toString()
            "openExternal" -> {
                val url = first?.jsonPrimitive?.content.orEmpty()
                mainHandler.post {
                    runCatching { CustomTabsIntent.Builder().build().launchUrl(activity, Uri.parse(url)) }
                        .onFailure { runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
                }
                "true"
            }
            "openHtmlInBrowser" -> {
                requireLocalPage(isLocal, method)
                val html = first?.jsonPrimitive?.content.orEmpty()
                val f = File(activity.cacheDir, "file-previews/preview.html").apply { parentFile?.mkdirs(); writeText(html) }
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
                mainHandler.post {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                }
                "true"
            }
            "pickFolder" -> { requireLocalPage(isLocal, method); activity.pickFolderBlocking()?.let { JSONObject.quote(it) } ?: "null" }
            "saveFile" -> { requireLocalPage(isLocal, method); activity.saveFileBlocking(first?.jsonPrimitive?.content.orEmpty())?.let { JSONObject.quote(it) } ?: "null" }
            "exportDiagnostics" -> { requireLocalPage(isLocal, method); JSONObject.quote(exportDiagnosticsSync()) }
            "alwaysOnHome.state" -> alwaysOnHomeJson().toString()
            "alwaysOnHome.set" -> {
                requireLocalPage(isLocal, method)
                app.keystoreVault.setAlwaysOn(first?.jsonPrimitive?.booleanOrNull ?: false)
                alwaysOnHomeJson().toString()
            }
            "openAtLogin.state" -> buildJsonObject { put("available", JsonPrimitive(true)); put("on", JsonPrimitive(app.keystoreVault.getAlwaysOn())) }.toString()
            "openAtLogin.set" -> {
                requireLocalPage(isLocal, method)
                val on = first?.jsonPrimitive?.booleanOrNull ?: false
                app.keystoreVault.setAlwaysOn(on)
                buildJsonObject { put("available", JsonPrimitive(true)); put("on", JsonPrimitive(on)) }.toString()
            }
            "routines.wakeState" -> routineWakeJson().toString()
            "routines.keepAwake" -> {
                requireLocalPage(isLocal, method)
                app.keystoreVault.setKeepAwake(first?.jsonPrimitive?.booleanOrNull ?: false)
                OmbServerService.ensureStarted(activity)
                routineWakeJson().toString()
            }
            "setCredential" -> {
                requireLocalPage(isLocal, method)
                val name = arr?.getOrNull(0)?.jsonPrimitive?.content.orEmpty()
                val value = arr?.getOrNull(1)?.jsonPrimitive?.content.orEmpty()
                if (name.isBlank()) throw IllegalArgumentException("Credential name required")
                app.keystoreVault.setCredential(name, value)
                val body = buildJsonObject { put(name, JsonPrimitive(value.trim())) }.toString()
                val req = Request.Builder()
                    .url("http://127.0.0.1:${app.serverPort}/api/config?secretStorage=external")
                    .header("X-OpenMausBot-Desktop-Owner", app.desktopMutationToken)
                    .put(body.toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp -> resp.body?.string() ?: "{\"ok\":true}" }
            }
            "credentialStore.unreadable" -> { requireLocalPage(isLocal, method); app.keystoreVault.storeUnreadable.toString() }
            "credentialStore.reset" -> {
                requireLocalPage(isLocal, method)
                if (activity.showConfirmBlocking("Reset saved credentials in Android Keystore?")) {
                    app.keystoreVault.resetUnreadable()
                    "\"reset\""
                } else "\"cancelled\""
            }
            "desktopProfile.systemName" -> JSONObject.quote(Build.MODEL ?: "Android")
            "desktopAnalytics.enabled" -> app.keystoreVault.getAnalyticsEnabled().toString()
            "desktopAnalytics.set" -> {
                requireLocalPage(isLocal, method)
                app.keystoreVault.setAnalyticsEnabled(first?.jsonPrimitive?.booleanOrNull ?: true)
                "null"
            }
            "desktopAnalytics.id" -> {
                requireLocalPage(isLocal, method)
                JSONObject.quote(app.keystoreVault.getOrCreateInstallId())
            }
            "desktopLanguage.choice" -> app.keystoreVault.getLanguage()?.let { JSONObject.quote(it) } ?: "null"
            "desktopLanguage.set" -> {
                val lang = first?.jsonPrimitive?.content
                app.keystoreVault.setLanguage(lang)
                emitToJs("__ombDispatchLanguageChanged", JSONObject.quote(lang.orEmpty()))
                "null"
            }
            "desktopLanguage.shown" -> "null"
            "desktopNotices.shown" -> "false"
            "approvals.setMode" -> {
                requireLocalPage(isLocal, method)
                val botId = arr?.getOrNull(0)?.jsonPrimitive?.contentOrNull.orEmpty()
                val mode = arr?.getOrNull(1)?.jsonPrimitive?.contentOrNull.orEmpty()
                val options = arr?.getOrNull(2) as? JsonObject
                app.bridgeServer.requestTrustedApprovalMode(botId, mode, options).toString()
            }
            else -> "null"
        }
    }

    private fun notificationsGranted(): Boolean {
        val enabled = NotificationManagerCompat.from(activity).areNotificationsEnabled()
        if (!enabled) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun showNativeNotification(note: JsonObject, isTest: Boolean): Pair<Boolean, String?> {
        if (!notificationsGranted()) {
            return false to "Notifications are turned off in Android settings."
        }
        val title = note["title"]?.jsonPrimitive?.content?.take(200) ?: "OpenMausBot"
        val body = note["body"]?.jsonPrimitive?.content?.take(1000).orEmpty()
        val silent = note["silent"]?.jsonPrimitive?.booleanOrNull == true
        val botId = note["botId"]?.jsonPrimitive?.content
        val threadId = note["threadId"]?.jsonPrimitive?.content

        val launch = Intent(activity, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!botId.isNullOrBlank()) putExtra(MainActivity.EXTRA_NOTIF_BOT_ID, botId)
            if (!threadId.isNullOrBlank()) putExtra(MainActivity.EXTRA_NOTIF_THREAD_ID, threadId)
        }
        val reqCode = if (isTest) 1999 else notifIds.incrementAndGet()
        val pi = PendingIntent.getActivity(activity, reqCode, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(activity, "omb_alerts")
            .setSmallIcon(R.drawable.ic_maus_mark)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setSilent(silent)
            .setPriority(if (isTest) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        return runCatching {
            NotificationManagerCompat.from(activity).notify(reqCode, notification)
            true to null
        }.getOrElse { err ->
            false to err.message
        }
    }

    private fun loadSavedWorkspaces(): MutableList<WorkspaceRecord> {
        val list = mutableListOf<WorkspaceRecord>()
        runCatching {
            val arr = JSONArray(app.keystoreVault.getSavedWorkspacesJson())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val name = o.optString("name")
                val kind = o.optString("kind", "server")
                if (id.isNotBlank() && id != "local" && name.isNotBlank()) {
                    list.add(
                        WorkspaceRecord(
                            id = id,
                            name = name,
                            kind = kind,
                            origin = o.optString("origin").ifBlank { null },
                            color = o.optString("color").ifBlank { null },
                            localPath = o.optString("localPath").ifBlank { null },
                        ),
                    )
                }
            }
        }
        return list
    }

    private fun saveWorkspacesList(list: List<WorkspaceRecord>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("kind", item.kind)
                if (item.origin != null) put("origin", item.origin)
                if (item.color != null) put("color", item.color)
                if (item.localPath != null) put("localPath", item.localPath)
            })
        }
        app.keystoreVault.setSavedWorkspacesJson(arr.toString())
        activity.refreshDocumentStartScripts()
    }

    private fun activeWorkspace(): WorkspaceRecord {
        val activeId = app.keystoreVault.getActiveWorkspaceId()
        if (activeId != "local") {
            loadSavedWorkspaces().firstOrNull { it.id == activeId }?.let { return it }
        }
        return WorkspaceRecord(
            id = "local",
            name = Build.MODEL ?: "This device",
            kind = "local",
            color = app.keystoreVault.getLocalColor(),
        )
    }

    private fun currentWorkspaceStateJson(): JsonObject {
        val active = activeWorkspace()
        return buildJsonObject {
            put("local", JsonPrimitive(active.kind == "local"))
            put("name", JsonPrimitive(active.name))
            if (active.origin != null) put("origin", JsonPrimitive(active.origin))
            if (active.color != null) put("color", JsonPrimitive(active.color))
            if (active.localPath != null) put("localPath", JsonPrimitive(active.localPath))
            if (active.id != "local" && active.kind == "local") {
                put("profile", JsonPrimitive(active.id))
                put("profileName", JsonPrimitive(active.name))
            }
        }
    }

    private fun railPlacesJson(): JsonObject {
        val activeId = app.keystoreVault.getActiveWorkspaceId()
        val saved = loadSavedWorkspaces()
        val localColor = app.keystoreVault.getLocalColor()
        val places = buildJsonArray {
            add(buildJsonObject {
                put("id", JsonPrimitive("local"))
                put("name", JsonPrimitive("This computer"))
                if (localColor != null) put("color", JsonPrimitive(localColor)) else put("color", JsonNull)
                put("kind", JsonPrimitive("computer"))
                put("opens", JsonPrimitive(true))
                if (activeId == "local") put("active", JsonPrimitive(true))
            })
            for (item in saved) {
                add(buildJsonObject {
                    put("id", JsonPrimitive(item.id))
                    put("name", JsonPrimitive(item.name))
                    if (item.color != null) put("color", JsonPrimitive(item.color)) else put("color", JsonNull)
                    put("kind", JsonPrimitive(if (item.kind == "local") "computer" else "server"))
                    put("opens", JsonPrimitive(true))
                    put("removable", JsonPrimitive(true))
                    if (item.kind == "server") {
                        put("server", JsonPrimitive(true))
                        put("renames", JsonPrimitive(true))
                    } else {
                        put("profile", JsonPrimitive(item.id))
                        put("named", JsonPrimitive(true))
                    }
                    if (item.id == activeId) put("active", JsonPrimitive(true))
                })
            }
        }
        return buildJsonObject {
            put("places", places)
            put("add", buildJsonObject {
                put("cloud", JsonPrimitive(false))
                put("link", JsonPrimitive(true))
                put("address", JsonPrimitive(true))
                put("local", JsonPrimitive(true))
            })
            put("beside", JsonPrimitive(false))
            put("tabs", JsonPrimitive(false))
        }
    }

    private fun openWorkspaceById(id: String): JsonObject {
        if (id == "local" || id.isBlank()) {
            app.keystoreVault.setActiveWorkspaceId("local")
            activity.loadWorkspaceUrl("${activity.localOrigin()}/")
            pushWorkspacesChanged()
            return buildJsonObject { put("outcome", JsonPrimitive("opened")) }
        }
        val target = loadSavedWorkspaces().firstOrNull { it.id == id }
            ?: return buildJsonObject { put("outcome", JsonPrimitive("not-found")) }
        app.keystoreVault.setActiveWorkspaceId(target.id)
        val url = target.origin?.trimEnd('/') ?: activity.localOrigin()
        activity.loadWorkspaceUrl("$url/")
        pushWorkspacesChanged()
        return buildJsonObject { put("outcome", JsonPrimitive("opened")) }
    }

    private fun saveWorkspaceColor(id: String, swatch: String?) {
        if (id == "local" || id.isBlank()) {
            app.keystoreVault.setLocalColor(swatch)
            return
        }
        val list = loadSavedWorkspaces()
        val updated = list.map { if (it.id == id) it.copy(color = swatch) else it }
        saveWorkspacesList(updated)
    }

    private fun renameSavedWorkspace(id: String, name: String): JsonObject {
        if (name.isBlank() || name.length > 60) return buildJsonObject { put("outcome", JsonPrimitive("name")) }
        val list = loadSavedWorkspaces()
        if (list.none { it.id == id }) return buildJsonObject { put("outcome", JsonPrimitive("failed")) }
        saveWorkspacesList(list.map { if (it.id == id) it.copy(name = name) else it })
        pushWorkspacesChanged()
        return buildJsonObject { put("outcome", JsonPrimitive("saved")) }
    }

    private fun removeSavedWorkspace(id: String): JsonObject {
        if (id == "local") return buildJsonObject { put("outcome", JsonPrimitive("refused")) }
        val list = loadSavedWorkspaces()
        val kept = list.filterNot { it.id == id }
        if (kept.size == list.size) return buildJsonObject { put("outcome", JsonPrimitive("gone")) }
        saveWorkspacesList(kept)
        if (app.keystoreVault.getActiveWorkspaceId() == id) {
            openWorkspaceById("local")
        } else {
            pushWorkspacesChanged()
        }
        return buildJsonObject { put("outcome", JsonPrimitive("removed")) }
    }

    private fun createLocalWorkspace(name: String, color: String?): JsonObject {
        val clean = name.trim().take(60)
        if (clean.isBlank()) return buildJsonObject { put("outcome", JsonPrimitive("name")) }
        val list = loadSavedWorkspaces()
        if (list.any { it.name.equals(clean, ignoreCase = true) }) {
            return buildJsonObject { put("outcome", JsonPrimitive("taken")) }
        }
        val id = "profile:${UUID.randomUUID().toString().take(8)}"
        list.add(WorkspaceRecord(id = id, name = clean, kind = "local", origin = activity.localOrigin(), color = color))
        saveWorkspacesList(list)
        app.keystoreVault.setActiveWorkspaceId(id)
        pushWorkspacesChanged()
        return buildJsonObject { put("outcome", JsonPrimitive("made")); put("id", JsonPrimitive(id)) }
    }

    private fun editLocalWorkspace(id: String, changes: JsonObject?): JsonObject {
        val list = loadSavedWorkspaces()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return buildJsonObject { put("outcome", JsonPrimitive("failed")) }
        val newName = changes?.get("name")?.jsonPrimitive?.content?.trim()
        if (newName != null) {
            if (newName.isBlank() || newName.length > 60) return buildJsonObject { put("outcome", JsonPrimitive("name")) }
            if (list.any { it.id != id && it.name.equals(newName, ignoreCase = true) }) return buildJsonObject { put("outcome", JsonPrimitive("taken")) }
            list[idx] = list[idx].copy(name = newName)
        }
        if (changes != null && changes.containsKey("color")) {
            list[idx] = list[idx].copy(color = changes["color"]?.jsonPrimitive?.content)
        }
        saveWorkspacesList(list)
        pushWorkspacesChanged()
        return buildJsonObject { put("outcome", JsonPrimitive("saved")) }
    }

    private fun normalizeOriginUrl(raw: String): String? {
        val candidate = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        return runCatching {
            val u = Uri.parse(candidate.trim())
            val scheme = u.scheme?.lowercase() ?: return@runCatching null
            val auth = u.encodedAuthority ?: return@runCatching null
            if (scheme !in setOf("http", "https") || auth.isBlank()) null else "$scheme://$auth"
        }.getOrNull()
    }

    private fun probeRemoteAddress(address: String): JsonObject {
        val origin = normalizeOriginUrl(address) ?: return buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive("Enter a valid server address (e.g. http://192.168.1.20:8799 or https://host)"))
        }
        return runCatching {
            val req = Request.Builder().url("$origin/.well-known/openmausbot/environment").get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                val parsed = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                val label = parsed?.get("label")?.jsonPrimitive?.content ?: Uri.parse(origin).host ?: "Server"
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("origin", JsonPrimitive(origin))
                    put("name", JsonPrimitive(label))
                }
            }
        }.getOrElse { err ->
            buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive(err.message ?: "Unreachable"))
            }
        }
    }

    private fun addWorkspace(choice: String, link: String?, @Suppress("UNUSED_PARAMETER") code: String?): JsonObject {
        val rawUrl = link?.trim().orEmpty()
        if (rawUrl.isBlank()) {
            emitToJs("__ombDispatchOpenSettings", "\"desktopWorkspaces\"")
            return buildJsonObject { put("outcome", JsonPrimitive("settings")) }
        }
        val parsedUri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val address = when {
            rawUrl.startsWith("openmausbot://") -> parsedUri?.getQueryParameter("url") ?: parsedUri?.getQueryParameter("origin") ?: rawUrl
            else -> rawUrl
        }
        val origin = normalizeOriginUrl(address) ?: return buildJsonObject {
            put("outcome", JsonPrimitive("invalid"))
            put("error", JsonPrimitive("Invalid server address"))
        }
        val probed = probeRemoteAddress(origin)
        val serverName = probed["name"]?.jsonPrimitive?.content ?: Uri.parse(origin).host ?: "Remote server"
        val list = loadSavedWorkspaces()
        val existing = list.firstOrNull { it.origin == origin }
        val targetId = existing?.id ?: "srv:${UUID.randomUUID().toString().take(8)}"
        if (existing == null) {
            list.add(WorkspaceRecord(id = targetId, name = serverName, kind = "server", origin = origin))
            saveWorkspacesList(list)
        }
        openWorkspaceById(targetId)
        return buildJsonObject {
            put("outcome", JsonPrimitive("added"))
            put("id", JsonPrimitive(targetId))
            put("choice", JsonPrimitive(choice))
        }
    }

    private suspend fun openWorkspaceSwitcherDialog() {
        val list = loadSavedWorkspaces()
        val labels = mutableListOf("This computer (Android)")
        val ids = mutableListOf("local")
        for (entry in list) {
            labels.add(if (entry.kind == "server") "${entry.name} (${entry.origin})" else entry.name)
            ids.add(entry.id)
        }
        val chosen = activity.showChoiceListBlocking("Switch computer or workspace", labels)
        if (chosen in ids.indices) {
            openWorkspaceById(ids[chosen])
        }
    }

    private fun environmentsStateJson(): JsonObject {
        val activeId = app.keystoreVault.getActiveWorkspaceId()
        val list = loadSavedWorkspaces()
        return buildJsonObject {
            put("activeId", JsonPrimitive(activeId))
            put("packaged", JsonPrimitive(true))
            put("environments", buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive("local"))
                    put("name", JsonPrimitive("This computer"))
                    put("kind", JsonPrimitive("local"))
                })
                for (entry in list) {
                    add(buildJsonObject {
                        put("id", JsonPrimitive(entry.id))
                        put("name", JsonPrimitive(entry.name))
                        put("kind", JsonPrimitive(entry.kind))
                        if (entry.origin != null) put("origin", JsonPrimitive(entry.origin))
                        if (entry.color != null) put("color", JsonPrimitive(entry.color))
                    })
                }
            })
        }
    }

    private fun environmentsStatusJson(): JsonArray = buildJsonArray {
        for (entry in loadSavedWorkspaces()) {
            if (entry.kind != "server" || entry.origin.isNullOrBlank()) continue
            val ok = runCatching {
                val req = Request.Builder().url("${entry.origin.trimEnd('/')}/api/health").get().build()
                http.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            add(buildJsonObject {
                put("id", JsonPrimitive(entry.id))
                put("state", JsonPrimitive(if (ok) "connected" else "cantReach"))
                put("since", JsonPrimitive(System.currentTimeMillis()))
            })
        }
    }

    private suspend fun captureScreenPreview(): ScreenFrame? {
        app.screenCaptureManager.capturePng()?.let { return it }
        val shot = OmbAccessibilityService.instance.get()?.takeScreenshotPng() ?: return null
        return ScreenFrame(shot.first, shot.second, shot.third)
    }

    private fun alwaysOnHomeJson() = buildJsonObject {
        put("available", JsonPrimitive(true))
        put("on", JsonPrimitive(app.keystoreVault.getAlwaysOn()))
        put("platform", JsonPrimitive("android"))
        put("openAtLogin", JsonPrimitive(app.keystoreVault.getAlwaysOn()))
        put("awake", JsonPrimitive(if (app.keystoreVault.getKeepAwake()) "holding" else "off"))
        put("updates", JsonPrimitive("package"))
    }

    private fun routineWakeJson() = buildJsonObject {
        val hold = app.keystoreVault.getKeepAwake()
        put("keepAwake", JsonPrimitive(hold))
        put("hold", JsonPrimitive(hold))
        put("reason", JsonPrimitive(if (hold) "due" else "off"))
        put("at", JsonNull)
        put("onBattery", JsonPrimitive(false))
    }

    private fun localControlStatusJson() = buildJsonObject {
        val acc = OmbAccessibilityService.connected.value
        put("enabled", JsonPrimitive(true))
        put("status", JsonPrimitive(if (acc) "ready" else "error"))
        if (!acc) {
            put("reasonCode", JsonPrimitive("accessibility-required"))
            put("message", JsonPrimitive("Enable OpenMausBot Accessibility Service in Android Settings."))
        }
        put("driverPath", JsonPrimitive("AccessibilityService"))
        put("driverSource", JsonPrimitive("bundled"))
        put("session", JsonPrimitive("unknown"))
    }

    fun capabilitiesJson(): JsonObject {
        val dictationAvailable = app.speechBridge.isDictationAvailable()
        val windowFrameOn = app.keystoreVault.getWindowFrame()
        return buildJsonObject {
            put("host", buildJsonObject {
                put("platform", JsonPrimitive("android"))
                put("homeDir", JsonPrimitive(app.runtimeManager.homeDir.absolutePath))
                put("label", JsonPrimitive(Build.MODEL?.takeIf { it.isNotBlank() } ?: "This Android device"))
                put("session", JsonPrimitive("unknown"))
                put("packaged", JsonPrimitive(true))
            })
            put("windowChrome", JsonPrimitive("win-caption"))
            put("windowFrame", JsonPrimitive(windowFrameOn))
            put("screenPreview", buildJsonObject {
                put("available", JsonPrimitive(true))
                put("interaction", JsonPrimitive("media-projection"))
            })
            put("dictation", buildJsonObject {
                put("available", JsonPrimitive(dictationAvailable))
                put("engine", JsonPrimitive("android-speech"))
                put("onDevice", JsonPrimitive(true))
            })
            put("localComputer", localControlStatusJson().toMutableMap().apply {
                put("available", JsonPrimitive(OmbAccessibilityService.connected.value))
                put("support", JsonPrimitive("supported"))
            }.let(::JsonObject))
        }
    }

    fun buildDocumentStartScript(): String {
        val version = JSONObject.quote(app.runtimeManager.currentManifest().appVersion)
        val localOrig = JSONObject.quote(activity.localOrigin())
        val lines = listOf(
            "(() => {",
            "  if (window.ogb && window.ogb.platform === 'android') return;",
            "  if (!window.__ombBootErrorGuard) {",
            "    window.__ombBootErrorGuard = true;",
            "    const reportUnmounted = (reason) => {",
            "      try {",
            "        const r = typeof document !== 'undefined' ? document.getElementById('root') : null;",
            "        if (!r || r.childElementCount === 0) {",
            "          const msg = reason instanceof Error ? (reason.stack || reason.message) : String(reason || 'Boot error');",
            "          window.__ombAndroid && window.__ombAndroid.reportPageError && window.__ombAndroid.reportPageError(msg);",
            "        }",
            "      } catch {}",
            "    };",
            "    window.addEventListener('error', (ev) => reportUnmounted(ev && (ev.error || ev.message)));",
            "    window.addEventListener('unhandledrejection', (ev) => reportUnmounted(ev && ev.reason));",
            "  }",
            "  let cachedLang, cachedAnalytics;",
            "  const localOrigin = $localOrig;",
            "  const isLocalPage = typeof location !== 'undefined' && location.origin === localOrigin;",
            "  const pending = new Map(); let seq = 0;",
            "  const call = (method, ...args) => new Promise((resolve, reject) => {",
            "    const id = String(++seq); pending.set(id, { resolve, reject });",
            "    window.__ombAndroid.invoke(id, method, JSON.stringify(args));",
            "  });",
            "  window.__ombResolve = (id, ok, value) => {",
            "    const e = pending.get(id); if (!e) return; pending.delete(id);",
            "    if (ok) e.resolve(value); else e.reject(new Error(typeof value === 'string' ? value : 'Android bridge error'));",
            "  };",
            "  const capL = new Set(), stL = new Set(), seL = new Set(), chatL = new Set(), pkgL = new Set(), setL = new Set();",
            "  const maxL = new Set(), notifL = new Set(), wsL = new Set(), envStL = new Set(), envSetL = new Set(), viewL = new Set(), langL = new Set(), ptL = new Set(), railL = new Set();",
            "  let pendingNotif = null;",
            "  const reg = (s) => (cb) => { s.add(cb); return () => s.delete(cb); };",
            "  window.__ombDispatchCapabilities = (c) => { for (const f of capL) try { f(c); } catch {} };",
            "  window.__ombDispatchSpeechTranscript = (l) => { for (const f of stL) try { f(l); } catch {} };",
            "  window.__ombDispatchSpeechEnd = (i) => { for (const f of seL) try { f(i); } catch {} };",
            "  window.__ombDispatchChatLink = (u) => { for (const f of chatL) try { f(u); } catch {} };",
            "  window.__ombDispatchPackageInstall = (u) => { for (const f of pkgL) try { f(u); } catch {} };",
            "  window.__ombDispatchOpenSettings = (s) => { if (s === 'desktopWorkspaces') { for (const f of envSetL) try { f(null); } catch {} } else { for (const f of setL) try { f(s); } catch {} } };",
            "  window.__ombDispatchMaximizedChanged = (m) => { for (const f of maxL) try { f(m); } catch {} };",
            "  window.__ombDispatchNotificationOpen = (t) => { if (!notifL.size) { pendingNotif = t; return; } for (const f of notifL) try { f(t); } catch {} };",
            "  window.__ombDispatchWorkspacesChanged = () => { for (const f of wsL) try { f(); } catch {} };",
            "  window.__ombDispatchDesktopViewerState = (s) => { for (const f of viewL) try { f(s); } catch {} };",
            "  window.__ombDispatchLanguageChanged = (l) => { cachedLang = typeof l === 'string' && l.length ? l : null; for (const f of langL) try { f(l); } catch {} };",
            "  window.__ombDispatchPointCapture = (v) => { for (const f of ptL) try { f({ kind: 'capture', value: v }); } catch {} };",
            "  window.__ombHandleAndroidBack = () => {",
            "    const closeBtn = document.querySelector('[data-dialog-close], [aria-label=Close], [data-drawer-backdrop]');",
            "    if (closeBtn instanceof HTMLElement) { closeBtn.click(); return true; }",
            "    return false;",
            "  };",
            "  const full = {",
            "    platform: 'android',",
            "    app: { version: $version, ownPage: isLocalPage },",
            "    getCapabilities: () => call('getCapabilities'),",
            "    onCapabilitiesChanged: reg(capL),",
            "    windowFrame: { state: () => call('windowFrame.state'), set: (on) => call('windowFrame.set', on === true) },",
            "    windowControls: { minimize: () => call('windowControls.minimize'), toggleMaximize: () => call('windowControls.toggleMaximize'), close: () => call('windowControls.close'), state: () => call('windowControls.state'), onMaximizedChanged: reg(maxL) },",
            "    workspaces: {",
            "      state: () => call('workspaces.state'), menu: (o) => call('workspaces.menu', o || {}), line: () => call('workspaces.line'), places: () => call('workspaces.places'),",
            "      open: (id) => call('workspaces.open', String(id)), add: (c, l, k) => call('workspaces.add', c, l, k), probe: (a, k) => call('workspaces.probe', a, k),",
            "      thisComputer: () => call('workspaces.thisComputer'), look: () => call('workspaces.look'), color: (s) => call('workspaces.color', s),",
            "      recolor: (id, s) => call('workspaces.recolor', id, s), remove: (id) => call('workspaces.remove', id), rename: (id, n) => call('workspaces.rename', id, n),",
            "      makeHome: () => Promise.resolve(), homeOffers: () => call('workspaces.homeOffers'), settingsPlaces: () => call('workspaces.settingsPlaces'),",
            "      settingsMenu: (p) => call('workspaces.settingsMenu', p), together: (on) => call('workspaces.together', on), onChanged: reg(wsL),",
            "      local: { create: (n, c) => call('workspaces.local.create', n, c), edit: (id, ch) => call('workspaces.local.edit', id, ch), remove: (id) => call('workspaces.local.remove', id) },",
            "    },",
            "    environments: {",
            "      state: () => call('environments.state'), switch: (id) => call('environments.switch', id), newBotThere: (id) => call('environments.switch', id),",
            "      addFromLink: (l, n) => call('environments.addFromLink', l, n), create: (n, d) => call('environments.create', n, d),",
            "      pickDir: () => call('environments.pickDir'), forget: (id, p) => call('environments.forget', id, p),",
            "      status: () => call('environments.status'), retry: (id) => call('environments.retry', id), onStatus: reg(envStL), onOpenSettings: reg(envSetL),",
            "    },",
            "    rail: {",
            "      state: () => call('rail.state'), drawsFrame: () => Promise.resolve(), setHidden: (h) => call('rail.setHidden', h),",
            "      onState: reg(railL), setUnread: () => Promise.resolve(), showLook: () => {}, onAct: () => () => {},",
            "    },",
            "    desktopNotifications: {",
            "      show: (n) => call('desktopNotifications.show', n || {}), status: () => call('desktopNotifications.status'),",
            "      test: (n) => call('desktopNotifications.test', n || {}), openSettings: () => call('desktopNotifications.openSettings'),",
            "      onOpen: (cb) => { notifL.add(cb); if (pendingNotif) { const t = pendingNotif; pendingNotif = null; try { cb(t); } catch {} } return () => notifL.delete(cb); },",
            "    },",
            "    desktopNotices: { state: () => call('desktopNotices.state'), seen: (id) => call('desktopNotices.seen', id), shown: () => Promise.resolve(false) },",
            "    updatesConsent: { state: () => call('updatesConsent.state'), choose: (c) => call('updatesConsent.choose', c || {}) },",
            "    setUnreadCount: (c) => { void call('setUnreadCount', Number(c) || 0); },",
            "    applySkin: (s) => call('applySkin', s || ''),",
            "    relaunch: () => call('relaunch'),",
            "    openLogsFolder: () => call('openLogsFolder'),",
            "    browserPane: { show: (i) => call('browserPane.show', i || {}), hold: (i) => call('browserPane.hold', i || {}) },",
            "    desktopViewer: { open: (u, t, id) => call('desktopViewer.open', u, t, id), close: (id) => call('desktopViewer.close', id), currentState: () => call('desktopViewer.currentState'), onState: reg(viewL) },",
            "    localApps: { openWindow: (id) => call('localApps.openWindow', id), openChat: (l) => call('localApps.openChat', l) },",
            "    pointCaptures: reg(ptL),",
            "    localControl: { status: () => call('localControl.status'), enable: () => call('localControl.enable'), disable: () => call('localControl.disable'), retry: () => call('localControl.retry') },",
            "    androidHost: { status: () => call('androidHost.status'), openAccessibilitySettings: () => call('androidHost.openAccessibilitySettings'), openOverlaySettings: () => call('androidHost.openOverlaySettings'), openBatterySettings: () => call('androidHost.openBatterySettings'), requestScreenCapture: () => call('androidHost.requestScreenCapture'), capturePreviewFrame: () => call('androidHost.capturePreviewFrame'), startPointOverlay: () => call('androidHost.startPointOverlay'), scanQr: () => call('androidHost.scanQr') },",
            "    beginScreenPreviewIntent: () => true,",
            "    screenFrame: () => call('screenFrame'),",
            "    speechStart: (o) => call('speechStart', o || {}), speechFinish: () => call('speechFinish'), speechStop: () => call('speechStop'),",
            "    onSpeechTranscript: reg(stL), onSpeechEnd: reg(seL),",
            "    onChatLink: reg(chatL), onPackageInstall: reg(pkgL), onOpenAppSettings: reg(setL),",
            "    permStatus: () => call('permStatus'), permRequestMic: () => call('permRequestMic'), permOpenSettings: (p) => call('permOpenSettings', p),",
            "    copyText: (t) => call('copyText', t), confirm: (m) => call('confirm', m),",
            "    openExternal: (u) => call('openExternal', u), openHtmlInBrowser: (s, n) => call('openHtmlInBrowser', s, n),",
            "    pickFolder: () => call('pickFolder'), saveFile: (p) => call('saveFile', p), exportDiagnostics: () => call('exportDiagnostics'),",
            "    setCredential: (n, v, o) => call('setCredential', n, v, o || {}),",
            "    credentialStore: { unreadable: () => call('credentialStore.unreadable'), reset: () => call('credentialStore.reset') },",
            "    alwaysOnHome: { state: () => call('alwaysOnHome.state'), set: (o) => call('alwaysOnHome.set', o) },",
            "    openAtLogin: { state: () => call('openAtLogin.state'), set: (o) => call('openAtLogin.set', o) },",
            "    routines: { wakeState: () => call('routines.wakeState'), keepAwake: (o) => call('routines.keepAwake', o) },",
            "    desktopProfile: { systemName: () => call('desktopProfile.systemName') },",
            "    approvals: { setMode: (botId, mode, options) => call('approvals.setMode', botId, mode, options || {}) },",
            "    desktopAnalytics: {",
            "      enabled: () => { if (cachedAnalytics !== undefined) return cachedAnalytics; try { const v = window.__ombAndroid.getAnalyticsEnabledSync(); cachedAnalytics = typeof v === 'boolean' ? v : null; return cachedAnalytics; } catch { return null; } },",
            "      ...(isLocalPage ? {",
            "        set: (o) => { cachedAnalytics = o === true; return call('desktopAnalytics.set', cachedAnalytics); },",
            "        id: () => { try { const v = window.__ombAndroid.getAnalyticsIdSync(); return typeof v === 'string' && v.length ? v : null; } catch { return null; } }",
            "      } : {})",
            "    },",
            "    desktopLanguage: {",
            "      choice: () => { if (cachedLang !== undefined) return cachedLang; try { const v = window.__ombAndroid.getLanguageChoiceSync(); cachedLang = typeof v === 'string' && v.length ? v : null; return cachedLang; } catch { return null; } },",
            "      set: (l) => { cachedLang = typeof l === 'string' && l.length ? l : null; return call('desktopLanguage.set', l); },",
            "      onChange: reg(langL),",
            "      shown: (l) => { void call('desktopLanguage.shown', l); }",
            "    }",
            "  };",
            "  const REMOTE_SAFE = new Set(['platform', 'app', 'getCapabilities', 'onCapabilitiesChanged', 'applySkin', 'setUnreadCount', 'permStatus', 'workspaces', 'rail', 'desktopNotices', 'desktopNotifications', 'desktopAnalytics', 'desktopLanguage', 'updatesConsent', 'windowControls', 'onOpenAppSettings', 'windowFrame']);",
            "  window.ogb = isLocalPage ? full : Object.fromEntries(Object.entries(full).filter(([k]) => REMOTE_SAFE.has(k)));",
            "})();"
        )
        return lines.joinToString("\n")
    }
}
