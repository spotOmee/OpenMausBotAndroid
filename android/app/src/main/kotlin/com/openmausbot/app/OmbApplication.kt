package com.openmausbot.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.bridge.AndroidHostBridgeServer
import com.openmausbot.app.browser.BotWebViewManager
import com.openmausbot.app.discovery.NsdBridge
import com.openmausbot.app.runtime.AndroidRuntimeManager
import com.openmausbot.app.screen.ScreenCaptureManager
import com.openmausbot.app.security.AndroidKeystoreVault
import com.openmausbot.app.voice.AndroidSpeechBridge
import java.lang.ref.WeakReference
import java.security.SecureRandom
import java.util.Base64

class OmbApplication : Application() {
    lateinit var runtimeManager: AndroidRuntimeManager
        private set
    lateinit var keystoreVault: AndroidKeystoreVault
        private set
    lateinit var speechBridge: AndroidSpeechBridge
        private set
    lateinit var screenCaptureManager: ScreenCaptureManager
        private set
    lateinit var botWebViewManager: BotWebViewManager
        private set
    lateinit var nsdBridge: NsdBridge
        private set
    lateinit var bridgeServer: AndroidHostBridgeServer
        private set

    val desktopMutationToken: String by lazy { randomBase64UrlToken() }
    val companionMutationToken: String by lazy { randomBase64UrlToken() }
    val bridgeAuthToken: String by lazy { randomBase64UrlToken() }

    @Volatile
    var serverPort: Int = 8799

    @Volatile
    var webViewOwnerCookie: String? = null

    @Volatile
    var pendingPairingLink: String? = null

    @Volatile
    var pendingNotificationTargetJson: String? = null

    @Volatile
    var pendingSharedPaths: List<String> = emptyList()

    @Volatile
    var onPointCaptureListener: ((path: String, prompt: String, x: Int, y: Int, w: Int, h: Int) -> Unit)? = null

    @Volatile
    var activeActivity: WeakReference<MainActivity>? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannels()

        runtimeManager = AndroidRuntimeManager(this)
        keystoreVault = AndroidKeystoreVault(this)
        speechBridge = AndroidSpeechBridge(this)
        screenCaptureManager = ScreenCaptureManager(this)
        nsdBridge = NsdBridge(this)

        lateinit var bridgeRef: AndroidHostBridgeServer
        botWebViewManager = BotWebViewManager(
            context = this,
            postPaneEvent = { payload -> bridgeRef.sendParentMessage(payload) },
        )
        bridgeServer = AndroidHostBridgeServer(
            context = this,
            authToken = bridgeAuthToken,
            desktopMutationToken = desktopMutationToken,
            companionMutationToken = companionMutationToken,
            runtimeManager = runtimeManager,
            speechBridge = speechBridge,
            screenCaptureManager = screenCaptureManager,
            botWebViewManager = botWebViewManager,
        )
        bridgeRef = bridgeServer
        OmbAccessibilityService.connected.value
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel("omb_server", "OpenMausBot Engine", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Keeps the local OpenMausBot server and routines running." },
        )
        nm.createNotificationChannel(
            NotificationChannel("omb_alerts", "Bot Notifications", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Replies, approvals, and alerts from your bots." },
        )
        nm.createNotificationChannel(
            NotificationChannel("omb_capture", "Screen Capture", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Active while screen preview or capture is granted." },
        )
        nm.createNotificationChannel(
            NotificationChannel("omb_overlay", "Point & Ask Overlay", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Quick touchscreen annotation overlay." },
        )
    }

    companion object {
        @Volatile
        lateinit var instance: OmbApplication
            private set

        fun randomBase64UrlToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
