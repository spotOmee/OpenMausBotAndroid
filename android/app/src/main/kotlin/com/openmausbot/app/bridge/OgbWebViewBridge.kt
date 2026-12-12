package com.openmausbot.app.bridge

import android.Manifest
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
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.overlay.PointOverlayService
import com.openmausbot.app.screen.ScreenFrame
import com.openmausbot.app.service.OmbServerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

class OgbWebViewBridge(
    private val activity: MainActivity,
    private val webView: WebView,
) {
    private val app = OmbApplication.instance
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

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
            val escapedPath = org.json.JSONObject.quote(path)
            val escapedPrompt = org.json.JSONObject.quote(prompt)
            emitToJs("__ombDispatchPointCapture", "{\"path\":$escapedPath,\"prompt\":$escapedPrompt}")
        }
    }

    fun pushCapabilitiesUpdate() {
        emitToJs("__ombDispatchCapabilities", capabilitiesJson().toString())
    }

    fun pushDeepLink(url: String) {
        val q = org.json.JSONObject.quote(url)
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

    @JavascriptInterface
    fun invoke(callId: String, method: String, argsJson: String) {
        ioScope.launch {
            val args = runCatching { Json.parseToJsonElement(argsJson) }.getOrNull()
            runCatching { handleCall(method, args) }
                .onSuccess { resultJson -> resolveCall(callId, true, resultJson) }
                .onFailure { err ->
                    val msg = org.json.JSONObject.quote(err.message ?: "Bridge error")
                    resolveCall(callId, false, msg)
                }
        }
    }

    private fun resolveCall(callId: String, ok: Boolean, payloadJson: String) {
        val escapedId = org.json.JSONObject.quote(callId)
        mainHandler.post {
            webView.evaluateJavascript("window.__ombResolve($escapedId, $ok, $payloadJson);", null)
        }
    }

    private suspend fun handleCall(method: String, args: kotlinx.serialization.json.JsonElement?): String {
        val arr = args as? JsonArray
        val first = arr?.firstOrNull()
        return when (method) {
            "getCapabilities" -> capabilitiesJson().toString()
            "androidHost.status" -> app.bridgeServer.statusJson().toString()
            "androidHost.openAccessibilitySettings" -> { activity.openAccessibilitySettings(); "null" }
            "androidHost.openOverlaySettings" -> { activity.openOverlaySettings(); "null" }
            "androidHost.openBatterySettings" -> { activity.openBatterySettings(); "null" }
            "androidHost.requestScreenCapture" -> activity.requestScreenCaptureBlocking().toString()
            "androidHost.capturePreviewFrame" -> {
                val frame = captureScreenPreview()
                if (frame == null) "null" else buildJsonObject {
                    put("dataUrl", JsonPrimitive(frame.toDataUrl()))
                    put("width", JsonPrimitive(frame.width))
                    put("height", JsonPrimitive(frame.height))
                }.toString()
            }
            "androidHost.startPointOverlay" -> {
                if (PointOverlayService.isPermitted(activity)) {
                    activity.startService(Intent(activity, PointOverlayService::class.java))
                } else {
                    activity.openOverlaySettings()
                }
                "null"
            }
            "androidHost.scanQr" -> {
                val value = activity.scanQrBlocking()
                if (value == null) "null" else org.json.JSONObject.quote(value)
            }
            "screenFrame" -> {
                val frame = captureScreenPreview()
                if (frame == null) "null" else org.json.JSONObject.quote(frame.toDataUrl())
            }
            "localControl.status" -> localControlStatusJson().toString()
            "localControl.enable", "localControl.retry" -> {
                if (!OmbAccessibilityService.connected.value) activity.openAccessibilitySettings()
                localControlStatusJson().toString()
            }
            "localControl.disable" -> localControlStatusJson().toString()
            "speechStart" -> {
                val obj = first as? JsonObject
                val endpointMs = obj?.get("endpointMs")?.jsonPrimitive?.longOrNull
                val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (!hasMic && !activity.requestMicPermissionBlocking()) {
                    throw IllegalStateException("Microphone permission denied")
                }
                app.speechBridge.startDictation(endpointMs)
                "null"
            }
            "speechFinish" -> { app.speechBridge.finishDictation(); "null" }
            "speechStop" -> { app.speechBridge.stopDictation(); "null" }
            "permStatus" -> {
                val mic = if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "granted" else "not-determined"
                "{\"mic\":\"$mic\",\"pageMic\":\"allowed\"}"
            }
            "permRequestMic" -> activity.requestMicPermissionBlocking().toString()
            "permOpenSettings" -> {
                when (first?.jsonPrimitive?.content) {
                    "accessibility" -> activity.openAccessibilitySettings()
                    "screen" -> { activity.requestScreenCaptureBlocking() }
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
                val html = first?.jsonPrimitive?.content.orEmpty()
                val f = File(activity.cacheDir, "file-previews/preview.html").apply { parentFile?.mkdirs(); writeText(html) }
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
                mainHandler.post {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                }
                "true"
            }
            "pickFolder" -> activity.pickFolderBlocking()?.let { org.json.JSONObject.quote(it) } ?: "null"
            "saveFile" -> activity.saveFileBlocking(first?.jsonPrimitive?.content.orEmpty())?.let { org.json.JSONObject.quote(it) } ?: "null"
            "exportDiagnostics" -> {
                val logTail = runCatching { File(app.runtimeManager.logsDir, "android-server.log").readText().takeLast(64_000) }.getOrDefault("No logs.")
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
                org.json.JSONObject.quote(f.absolutePath)
            }
            "alwaysOnHome.state" -> alwaysOnHomeJson().toString()
            "alwaysOnHome.set" -> {
                app.keystoreVault.setAlwaysOn(first?.jsonPrimitive?.booleanOrNull ?: false)
                alwaysOnHomeJson().toString()
            }
            "openAtLogin.state" -> buildJsonObject { put("available", JsonPrimitive(true)); put("on", JsonPrimitive(app.keystoreVault.getAlwaysOn())) }.toString()
            "openAtLogin.set" -> {
                val on = first?.jsonPrimitive?.booleanOrNull ?: false
                app.keystoreVault.setAlwaysOn(on)
                buildJsonObject { put("available", JsonPrimitive(true)); put("on", JsonPrimitive(on)) }.toString()
            }
            "routines.wakeState" -> routineWakeJson().toString()
            "routines.keepAwake" -> {
                app.keystoreVault.setKeepAwake(first?.jsonPrimitive?.booleanOrNull ?: false)
                OmbServerService.ensureStarted(activity)
                routineWakeJson().toString()
            }
            "setCredential" -> {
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
            "credentialStore.unreadable" -> app.keystoreVault.storeUnreadable.toString()
            "credentialStore.reset" -> {
                if (activity.showConfirmBlocking("Reset saved credentials in Android Keystore?")) {
                    app.keystoreVault.resetUnreadable()
                    "\"reset\""
                } else "\"cancelled\""
            }
            "desktopProfile.systemName" -> org.json.JSONObject.quote(Build.MODEL ?: "Android")
            "desktopAnalytics.enabled" -> app.keystoreVault.getAnalyticsEnabled().toString()
            "desktopAnalytics.set" -> { app.keystoreVault.setAnalyticsEnabled(first?.jsonPrimitive?.booleanOrNull ?: true); "null" }
            "desktopLanguage.choice" -> app.keystoreVault.getLanguage()?.let { org.json.JSONObject.quote(it) } ?: "null"
            "desktopLanguage.set" -> { app.keystoreVault.setLanguage(first?.jsonPrimitive?.content); "null" }
            else -> "null"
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
        return buildJsonObject {
            put("host", buildJsonObject {
                put("platform", JsonPrimitive("android"))
                put("homeDir", JsonPrimitive(app.runtimeManager.homeDir.absolutePath))
                put("label", JsonPrimitive("This Android device"))
                put("session", JsonPrimitive("unknown"))
                put("packaged", JsonPrimitive(true))
            })
            put("windowChrome", JsonPrimitive("native"))
            put("windowFrame", JsonPrimitive(false))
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
                put("available", JsonPrimitive(true))
                put("support", JsonPrimitive("supported"))
            }.let(::JsonObject))
        }
    }

    fun buildDocumentStartScript(): String {
        val version = org.json.JSONObject.quote(app.runtimeManager.currentManifest().appVersion)
        val lines = listOf(
            "(() => {",
            "  if (window.ogb && window.ogb.platform === 'android') return;",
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
            "  const reg = (s) => (cb) => { s.add(cb); return () => s.delete(cb); };",
            "  window.__ombDispatchCapabilities = (c) => { for (const f of capL) try { f(c); } catch {} };",
            "  window.__ombDispatchSpeechTranscript = (l) => { for (const f of stL) try { f(l); } catch {} };",
            "  window.__ombDispatchSpeechEnd = (i) => { for (const f of seL) try { f(i); } catch {} };",
            "  window.__ombDispatchChatLink = (u) => { for (const f of chatL) try { f(u); } catch {} };",
            "  window.__ombDispatchPackageInstall = (u) => { for (const f of pkgL) try { f(u); } catch {} };",
            "  window.__ombDispatchOpenSettings = (s) => { for (const f of setL) try { f(s); } catch {} };",
            "  window.ogb = {",
            "    platform: 'android',",
            "    app: { version: " + version + ", ownPage: true },",
            "    getCapabilities: () => call('getCapabilities'),",
            "    onCapabilitiesChanged: reg(capL),",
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
            "    desktopAnalytics: { enabled: () => call('desktopAnalytics.enabled'), set: (o) => call('desktopAnalytics.set', o) },",
            "    desktopLanguage: { choice: () => call('desktopLanguage.choice'), set: (l) => call('desktopLanguage.set', l), onChange: () => () => {} }",
            "  };",
            "})();"
        )
        return lines.joinToString("\n")
    }
}
