package com.openmausbot.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

enum class ServerBootStage { PREPARING, STARTING, READY, ERROR, STOPPED }

data class ServerBootState(
    val stage: ServerBootStage,
    val detail: String,
    val port: Int = 8799,
)

class OmbServerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var supervisorJob: Job? = null
    private var nodeProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        updateWakeLocks()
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

    private suspend fun runSupervisorLoop() {
        val app = OmbApplication.instance
        val bridgePort = app.bridgeServer.start()
        val bridgeUrl = "http://127.0.0.1:$bridgePort"

        var failures = 0
        while (serviceScope.isActive) {
            try {
                state.value = ServerBootState(ServerBootStage.PREPARING, "Preparing Node 24 runtime & certificates...")
                val manifest = app.runtimeManager.ensurePrepared()
                val nodeBin = app.runtimeManager.nodeBinary
                val entryJs = File(app.runtimeManager.runtimeDir, "dist-server/index.js")
                if (!nodeBin.exists()) {
                    state.value = ServerBootState(ServerBootStage.ERROR, "Missing bundled Node binary (${manifest.abi})")
                    delay(5000)
                    continue
                }
                if (!entryJs.isFile) {
                    state.value = ServerBootState(ServerBootStage.ERROR, "Missing bundled server entrypoint")
                    delay(5000)
                    continue
                }

                state.value = ServerBootState(ServerBootStage.STARTING, "Starting OpenMausBot server...", app.serverPort)
                val logFile = File(app.runtimeManager.logsDir, "android-server.log")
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
                    state.value = ServerBootState(ServerBootStage.READY, "Running on 127.0.0.1:${app.serverPort}", app.serverPort)
                }

                val exitCode = proc.waitFor()
                nodeProcess = null
                if (!serviceScope.isActive) break
                failures++
                state.value = ServerBootState(
                    ServerBootStage.ERROR,
                    "Engine exited ($exitCode); restarting...",
                    app.serverPort,
                )
                delay((1000L * failures).coerceAtMost(8000L))
            } catch (err: Throwable) {
                failures++
                state.value = ServerBootState(
                    ServerBootStage.ERROR,
                    err.message ?: "Server launch error",
                    app.serverPort,
                )
                delay(3000)
            }
        }
    }

    private suspend fun waitUntilHealthy(port: Int, proc: Process): Boolean {
        val deadline = System.currentTimeMillis() + 35_000L
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) return false
            val ok = runCatching {
                val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
                conn.connectTimeout = 600
                conn.readTimeout = 600
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                code in 200..499
            }.getOrDefault(false)
            if (ok) return true
            delay(250)
        }
        return false
    }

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

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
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
        const val NOTIF_ID = 1001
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
    }
}
