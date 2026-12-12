package com.openmausbot.app.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.screen.ScreenFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class PointOverlayService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (rootView == null) showOverlay()
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java) ?: return
        windowManager = wm

        var lastPointX = resources.displayMetrics.widthPixels / 2f
        var lastPointY = resources.displayMetrics.heightPixels / 2f
        val drawPath = Path()
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34C759")
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(72, 0, 0, 0))
        }

        val drawCanvas = object : View(this) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                canvas.drawPath(drawPath, strokePaint)
                canvas.drawCircle(lastPointX, lastPointY, 20f, strokePaint)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        drawPath.reset()
                        drawPath.moveTo(event.x, event.y)
                        lastPointX = event.x
                        lastPointY = event.y
                        invalidate()
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        drawPath.lineTo(event.x, event.y)
                        lastPointX = event.x
                        lastPointY = event.y
                        invalidate()
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        invalidate()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }
        container.addView(drawCanvas, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        val promptBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#EE16181D"))
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
        }
        val input = EditText(this).apply {
            hint = "Point or circle anything, then ask..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.TRANSPARENT)
        }
        val askBtn = Button(this).apply {
            text = "Ask"
            setOnClickListener {
                captureAndSend(input.text.toString(), lastPointX.toInt(), lastPointY.toInt())
            }
        }
        val closeBtn = Button(this).apply {
            text = "Cancel"
            setOnClickListener { removeAndStop() }
        }
        promptBar.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        promptBar.addView(askBtn)
        promptBar.addView(closeBtn)

        val barParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        )
        container.addView(promptBar, barParams)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        wm.addView(container, params)
        rootView = container
    }

    private fun captureAndSend(prompt: String, x: Int, y: Int) {
        val view = rootView ?: return
        view.visibility = View.GONE
        mainHandler.postDelayed({
            scope.launch(Dispatchers.IO) {
                val app = OmbApplication.instance
                val frame = app.screenCaptureManager.capturePng()
                    ?: OmbAccessibilityService.instance.get()?.takeScreenshotPng()?.let { (bytes, w, h) ->
                        ScreenFrame(bytes, w, h)
                    }
                if (frame != null) {
                    app.runtimeManager.pointCapturesDir.mkdirs()
                    val out = File(app.runtimeManager.pointCapturesDir, "${UUID.randomUUID()}.png")
                    out.writeBytes(frame.pngBytes)
                    app.onPointCaptureListener?.invoke(out.absolutePath, prompt, x, y, frame.width, frame.height)
                }
                mainHandler.post {
                    removeAndStop()
                    val bringFront = Intent(this@PointOverlayService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(bringFront)
                }
            }
        }, 90L)
    }

    private fun removeAndStop() {
        rootView?.let { v -> runCatching { windowManager?.removeView(v) } }
        rootView = null
        stopSelf()
    }

    override fun onDestroy() {
        rootView?.let { v -> runCatching { windowManager?.removeView(v) } }
        rootView = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        fun isPermitted(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
