package com.openmausbot.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class ServerBootStage { PREPARING, STARTING, READY, ERROR, STOPPED }

data class ServerBootState(
    val stage: ServerBootStage,
    val detail: String,
    val port: Int = 8799,
    val errorLog: String? = null,
    val attempt: Int = 0,
)

class OmbServerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var supervisorJob: Job? = null
    @Volatile private var nodeProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var retrySignal = CompletableDeferred<Unit>()
    @Volatile private var unreadBadge: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        updateWakeLocks()
        when (intent?.action) {
            ACTION_RETRY -> {
                retrySignal.complete(Unit)
            }
            ACTION_UNREAD -> {
                unreadBadge = intent.getIntExtra(EXTRA_UNREAD_COUNT, 0).coerceAtLeast(0)
                if (state.value.stage == ServerBootStage.READY) {
                    val base = "Running on 127.0.0.1:${state.value.port}"
                    updateNotification(if (unreadBadge > 0) "$base · $unreadBadge unread" else base)
                }
            }
        }
        if (supervisorJob == null || supervisorJob?.isActive != true) {
            supervisorJob = serviceScope.launch { runSupervisorLoop() }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notif = buildNotification("Starting local engine...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun updateWakeLocks() {
        val keepAwake = OmbApplication.instance.keystoreVault.getKeepAwake()
        if (keepAwake) {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenMausBot::ServerWake")
                    ?.apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenMausBot::WifiWake")
                    ?.apply { setReferenceCounted(false); acquire() }
            }
        } else {
            runCatching { wakeLock?.release() }
            runCatching { wifiLock?.release() }
            wakeLock = null
            wifiLock = null
        }
    }

    private suspend fun waitWithRetry(ms: Long) {
        val sig = retrySignal
        withTimeoutOrNull(ms) { sig.await() }
        if (retrySignal.isCompleted) retrySignal = CompletableDeferred()
    }

    private suspend fun runSupervisorLoop() {
        val app = OmbApplication.instance
        val bridgePort = app.bridgeServer.start()
        val bridgeUrl = "http://127.0.0.1:$bridgePort"

        var failures = 0
        while (serviceScope.isActive) {
            try {
                state.value = ServerBootState(ServerBootStage.PREPARING, "Preparing Node 24 runtime & certificates...", app.serverPort, attempt = failures)
                val manifest = app.runtimeManager.ensurePrepared()
                val nodeBin = app.runtimeManager.nodeBinary
                val entryJs = app.runtimeManager.serverEntryFile
                val uiIndex = File(app.runtimeManager.staticDistDir, "index.html")
                if (!nodeBin.exists()) {
                    val msg = "Missing bundled Node binary (${manifest.abi})"
                    state.value = ServerBootState(ServerBootStage.ERROR, msg, app.serverPort, msg, failures)
                    updateNotification(msg)
                    waitWithRetry(5000)
                    continue
                }
                if (!entryJs.isFile) {
                    val msg = "Missing bundled server entrypoint"
                    state.value = ServerBootState(ServerBootStage.ERROR, msg, app.serverPort, msg, failures)
                    updateNotification(msg)
                    waitWithRetry(5000)
                    continue
                }
                if (!uiIndex.isFile) {
                    val msg = "Missing bundled dashboard web assets (dist/index.html)"
                    state.value = ServerBootState(ServerBootStage.ERROR, msg, app.serverPort, msg, failures)
                    updateNotification(msg)
                    waitWithRetry(5000)
                    continue
                }

                state.value = ServerBootState(ServerBootStage.STARTING, "Starting OpenMausBot server...", app.serverPort, attempt = failures)
                app.runtimeManager.trimServerLogIfNeeded()
                val logFile = app.runtimeManager.serverLogFile()
                val logStartOffset = logFile.length().coerceAtLeast(0L)
                val env = app.runtimeManager.serverEnvironment(
                    port = app.serverPort,
                    bridgeUrl = bridgeUrl,
                    bridgeToken = app.bridgeAuthToken,
                    manifest = manifest,
                )

                val pb = ProcessBuilder(nodeBin.absolutePath, entryJs.absolutePath)
                    .directory(app.runtimeManager.runtimeDir)
                    .redirectErrorStream(true)
                pb.environment().putAll(env)
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))

                val proc = pb.start()
                nodeProcess = proc

                val healthy = waitUntilHealthy(app.serverPort, proc)
                if (healthy) {
                    failures = 0
                    hydrateVaultCredentials(app.serverPort, app.desktopMutationToken)
                    ensureWebViewOwnerCookie(app.serverPort, app.desktopMutationToken)
                    val readyDetail = "Running on 127.0.0.1:${app.serverPort}"
                    state.value = ServerBootState(ServerBootStage.READY, readyDetail, app.serverPort)
                    updateNotification(if (unreadBadge > 0) "$readyDetail · $unreadBadge unread" else readyDetail)
                } else if (proc.isAlive) {
                    runCatching { proc.destroy() }
                    runCatching { proc.waitFor(3, TimeUnit.SECONDS) }
                    if (proc.isAlive) runCatching { proc.destroyForcibly() }
                }

                val exitCode = proc.waitFor()
                nodeProcess = null
                if (!serviceScope.isActive) break
                failures++
                val recentLog = app.runtimeManager.readRecentServerLog(fromOffset = logStartOffset)
                val lastMeaningfulLine = recentLog.lineSequence().lastOrNull { it.isNotBlank() }?.take(140)
                val summary = if (!healthy && lastMeaningfulLine != null) {
                    "Engine exited ($exitCode): $lastMeaningfulLine"
                } else {
                    "Engine exited ($exitCode); restarting..."
                }
                if (recentLog.isNotBlank()) {
                    Log.e(TAG, "Server exited ($exitCode):\n$recentLog")
                }
                state.value = ServerBootState(
                    stage = ServerBootStage.ERROR,
                    detail = summary,
                    port = app.serverPort,
                    errorLog = recentLog.ifBlank { null },
                    attempt = failures,
                )
                updateNotification("Engine exited ($exitCode); retrying...")
                waitWithRetry((1500L * failures).coerceAtMost(8000L))
            } catch (err: Throwable) {
                failures++
                val recentLog = runCatching { app.runtimeManager.readRecentServerLog() }.getOrDefault("")
                val msg = err.message ?: "Server launch error"
                Log.e(TAG, "Server launch error", err)
                state.value = ServerBootState(
                    stage = ServerBootStage.ERROR,
                    detail = msg,
                    port = app.serverPort,
                    errorLog = recentLog.ifBlank { msg },
                    attempt = failures,
                )
                waitWithRetry(3000)
            }
        }
    }

    private suspend fun waitUntilHealthy(port: Int, proc: Process): Boolean {
        val deadline = System.currentTimeMillis() + 40_000L
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) return false
            val healthOk = probeHttp(port, "/api/health") == 200
            val uiOk = healthOk && probeHttp(port, "/") == 200
            if (uiOk) return true
            delay(250)
        }
        return false
    }

    private fun probeHttp(port: Int, path: String): Int = runCatching {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 800
        conn.readTimeout = 800
        conn.requestMethod = "GET"
        val code = conn.responseCode
        conn.disconnect()
        code
    }.getOrDefault(0)

    private fun hydrateVaultCredentials(port: Int, mutationToken: String) {
        val creds = OmbApplication.instance.keystoreVault.getCredentials()
        if (creds.isEmpty()) return
        runCatching {
            val payload = buildJsonObject {
                for ((k, v) in creds) put(k, JsonPrimitive(v))
            }.toString()
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/api/config?secretStorage=external")
                .header("X-OpenMausBot-Desktop-Owner", mutationToken)
                .put(payload.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().close()
        }
    }

    private fun ensureWebViewOwnerCookie(port: Int, mutationToken: String) {
        val origin = "http://127.0.0.1:$port"
        val existingCookie = OmbApplication.instance.webViewOwnerCookie
        if (!existingCookie.isNullOrBlank()) {
            val stillValid = runCatching {
                val check = Request.Builder()
                    .url("$origin/api/auth/session")
                    .header("Cookie", existingCookie)
                    .get()
                    .build()
                http.newCall(check).execute().use { resp ->
                    resp.isSuccessful && (resp.body?.string()?.contains("\"kind\":\"session\"") == true)
                }
            }.getOrDefault(false)
            if (stillValid) {
                syncCookieToWebView(origin, listOf(existingCookie))
                return
            }
        }

        repeat(2) { attempt ->
            val ok = runCatching {
                val pairingBody = buildJsonObject {
                    put("label", JsonPrimitive("OpenMausBot Android"))
                    put("scopes", buildJsonArray {
                        add(JsonPrimitive("admin"))
                        add(JsonPrimitive("client"))
                    })
                }.toString()
                val pairingReq = Request.Builder()
                    .url("$origin/api/auth/pairing")
                    .header("X-OpenMausBot-Desktop-Owner", mutationToken)
                    .post(pairingBody.toRequestBody("application/json".toMediaType()))
                    .build()
                val code = http.newCall(pairingReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("pairing code ${resp.code}: $raw")
                    Json.parseToJsonElement(raw).jsonObject["code"]?.jsonPrimitive?.content
                        ?: error("missing pairing code")
                }

                val pairBody = buildJsonObject {
                    put("code", JsonPrimitive(code))
                    put("label", JsonPrimitive("OpenMausBot Android"))
                    put("cookie", JsonPrimitive(true))
                    put("attemptId", JsonPrimitive(UUID.randomUUID().toString()))
                }.toString()
                val pairReq = Request.Builder()
                    .url("$origin/api/auth/pair")
                    .post(pairBody.toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(pairReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("pair ${resp.code}: $raw")
                    val setCookies = resp.headers("Set-Cookie")
                    if (setCookies.isEmpty()) error("missing Set-Cookie header")
                    val cookiePair = (setCookies.firstOrNull { it.startsWith("omb_session=") } ?: setCookies.first())
                        .substringBefore(";")
                        .trim()
                    if (cookiePair.isBlank()) error("empty session cookie")
                    OmbApplication.instance.webViewOwnerCookie = cookiePair
                    syncCookieToWebView(origin, setCookies)
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to mint WebView owner cookie (attempt ${attempt + 1}): ${err.message}")
            }.isSuccess
            if (ok) return
        }
    }

    private fun syncCookieToWebView(origin: String, setCookieHeaders: List<String>) {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            for (header in setCookieHeaders) {
                cm.setCookie(origin, header)
            }
            cm.flush()
        }.onFailure { err ->
            Log.w(TAG, "CookieManager sync failed: ${err.message}")
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "omb_server")
            .setSmallIcon(R.drawable.ic_maus_mark)
            .setContentTitle("OpenMausBot")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    override fun onDestroy() {
        supervisorJob?.cancel()
        runCatching { nodeProcess?.destroy() }
        nodeProcess = null
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        state.value = ServerBootState(ServerBootStage.STOPPED, "Stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OmbServerService"
        const val NOTIF_ID = 1001
        const val ACTION_RETRY = "com.openmausbot.app.ACTION_RETRY_SERVER"
        const val ACTION_UNREAD = "com.openmausbot.app.ACTION_UPDATE_UNREAD"
        const val EXTRA_UNREAD_COUNT = "unread_count"
        val state = MutableStateFlow(ServerBootState(ServerBootStage.PREPARING, "Initializing..."))
        private val http = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).build()

        fun ensureStarted(context: Context) {
            val intent = Intent(context, OmbServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun retry(context: Context) {
            val intent = Intent(context, OmbServerService::class.java).setAction(ACTION_RETRY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun updateUnreadBadge(context: Context, count: Int) {
            val intent = Intent(context, OmbServerService::class.java)
                .setAction(ACTION_UNREAD)
                .putExtra(EXTRA_UNREAD_COUNT, count)
            runCatching { context.startService(intent) }
        }
    }
}
