package com.openmausbot.app.screen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream

data class ScreenFrame(
    val pngBytes: ByteArray,
    val width: Int,
    val height: Int,
) {
    fun toDataUrl(): String = "data:image/png;base64," + Base64.encodeToString(pngBytes, Base64.NO_WRAP)
}

class ScreenCaptureManager(private val context: Context) {
    val active = MutableStateFlow(false)

    private val lock = Any()
    private val captureThread = HandlerThread("omb-screen-capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0

    @Volatile
    private var lastFrame: ScreenFrame? = null

    fun createCaptureIntent(): Intent {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        return mpm.createScreenCaptureIntent()
    }

    fun startWithGrant(resultCode: Int, data: Intent) {
        synchronized(lock) {
            stopLocked()
            val mpm = context.getSystemService(MediaProjectionManager::class.java) ?: return
            val proj = mpm.getMediaProjection(resultCode, data) ?: return
            val dm = context.resources.displayMetrics
            captureWidth = (dm.widthPixels / 2).coerceAtLeast(360)
            captureHeight = (dm.heightPixels / 2).coerceAtLeast(640)
            val densityDpi = dm.densityDpi

            val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r -> readLatestImage(r) }, captureHandler)

            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(lock) { stopLocked() }
                }
            }, captureHandler)

            val vd = proj.createVirtualDisplay(
                "OpenMausBotScreen",
                captureWidth,
                captureHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler,
            )

            projection = proj
            imageReader = reader
            virtualDisplay = vd
            active.value = true
        }
    }

    fun capturePng(): ScreenFrame? {
        synchronized(lock) {
            imageReader?.let { readLatestImage(it) }
        }
        return lastFrame
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        imageReader = null
        projection = null
        lastFrame = null
        active.value = false
    }

    private fun readLatestImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val plane = image.planes.firstOrNull() ?: return
            val w = image.width
            val h = image.height
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * w
            val rawBmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
            rawBmp.copyPixelsFromBuffer(plane.buffer)
            val cleanBmp = if (rowPadding == 0) rawBmp else Bitmap.createBitmap(rawBmp, 0, 0, w, h)
            if (cleanBmp !== rawBmp) rawBmp.recycle()

            val out = ByteArrayOutputStream()
            cleanBmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            cleanBmp.recycle()
            lastFrame = ScreenFrame(out.toByteArray(), w, h)
        } catch (_: Throwable) {
        } finally {
            image.close()
        }
    }

    companion object {
        @Volatile
        var pendingResultCode: Int? = null

        @Volatile
        var pendingResultData: Intent? = null
    }
}
