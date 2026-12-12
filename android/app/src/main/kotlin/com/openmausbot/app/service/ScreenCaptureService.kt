package com.openmausbot.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.R
import com.openmausbot.app.screen.ScreenCaptureManager

class ScreenCaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            OmbApplication.instance.screenCaptureManager.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val code = ScreenCaptureManager.pendingResultCode
        val data = ScreenCaptureManager.pendingResultData
        ScreenCaptureManager.pendingResultCode = null
        ScreenCaptureManager.pendingResultData = null
        if (code != null && data != null) {
            OmbApplication.instance.screenCaptureManager.startWithGrant(code, data)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, "omb_capture")
            .setSmallIcon(R.drawable.ic_maus_mark)
            .setContentTitle("Screen preview active")
            .setContentText("Tap to return to OpenMausBot")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        const val NOTIF_ID = 1002
        const val ACTION_STOP = "com.openmausbot.app.STOP_CAPTURE"
    }
}
