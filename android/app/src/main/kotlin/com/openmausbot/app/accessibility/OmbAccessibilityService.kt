package com.openmausbot.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class OmbAccessibilityService : AccessibilityService() {
    private val elementBounds = ConcurrentHashMap<String, Rect>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.set(this)
        connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive inspection on demand.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance.get() === this) {
            instance.set(null)
            connected.value = false
        }
        super.onDestroy()
    }

    fun getWindowState(): JsonObject {
        val root = rootInActiveWindow
        val dm = resources.displayMetrics
        val pkg = root?.packageName?.toString().orEmpty()
        elementBounds.clear()

        val nodes = mutableListOf<JsonObject>()
        if (root != null) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var counter = 0
            while (queue.isNotEmpty() && nodes.size < 220) {
                val node = queue.removeFirst()
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val visible = rect.width() > 0 && rect.height() > 0
                val text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) "" else node.text?.toString().orEmpty()
                val desc = node.contentDescription?.toString().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfterLast("/") ?: ""
                val interesting = visible && (
                    node.isClickable || node.isEditable || node.isScrollable || node.isCheckable ||
                        node.isFocused || text.isNotBlank() || desc.isNotBlank()
                    )
                if (interesting) {
                    val token = "el_${++counter}"
                    elementBounds[token] = rect
                    nodes.add(buildJsonObject {
                        put("token", JsonPrimitive(token))
                        put("class", JsonPrimitive(node.className?.toString()?.substringAfterLast(".") ?: ""))
                        if (viewId.isNotBlank()) put("id", JsonPrimitive(viewId))
                        if (text.isNotBlank()) put("text", JsonPrimitive(text.take(200)))
                        if (desc.isNotBlank()) put("contentDescription", JsonPrimitive(desc.take(200)))
                        put("clickable", JsonPrimitive(node.isClickable))
                        put("editable", JsonPrimitive(node.isEditable))
                        put("scrollable", JsonPrimitive(node.isScrollable))
                        put("focused", JsonPrimitive(node.isFocused))
                        if (node.isCheckable) put("checked", JsonPrimitive(node.isChecked))
                        put("center", buildJsonObject {
                            put("x", JsonPrimitive(rect.centerX()))
                            put("y", JsonPrimitive(rect.centerY()))
                        })
                        put("bounds", buildJsonArray {
                            add(JsonPrimitive(rect.left))
                            add(JsonPrimitive(rect.top))
                            add(JsonPrimitive(rect.right))
                            add(JsonPrimitive(rect.bottom))
                        })
                    })
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
        }

        return buildJsonObject {
            put("packageName", JsonPrimitive(pkg))
            put("screenWidth", JsonPrimitive(dm.widthPixels))
            put("screenHeight", JsonPrimitive(dm.heightPixels))
            put("density", JsonPrimitive(dm.density))
            put("nodeCount", JsonPrimitive(nodes.size))
            put("nodes", JsonArray(nodes))
        }
    }

    suspend fun tap(x: Float, y: Float, token: String? = null): Boolean {
        val target = resolveCoords(x, y, token) ?: return false
        val path = Path().apply { moveTo(target.first, target.second) }
        return dispatchGestureBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
                .build(),
        )
    }

    suspend fun doubleTap(x: Float, y: Float): Boolean {
        val p1 = Path().apply { moveTo(x, y) }
        val p2 = Path().apply { moveTo(x, y) }
        return dispatchGestureBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p1, 0L, 40L))
                .addStroke(GestureDescription.StrokeDescription(p2, 95L, 40L))
                .build(),
        )
    }

    suspend fun longPress(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchGestureBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 650L))
                .build(),
        )
    }

    suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        return dispatchGestureBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 4000L)))
                .build(),
        )
    }

    suspend fun scroll(direction: String, amount: Int, cx: Float?, cy: Float?): Boolean {
        val dm = resources.displayMetrics
        val c = computeScrollCoords(
            direction = direction,
            amount = amount,
            centerX = cx ?: (dm.widthPixels / 2f),
            centerY = cy ?: (dm.heightPixels / 2f),
            width = dm.widthPixels.toFloat(),
            height = dm.heightPixels.toFloat(),
        )
        return swipe(c[0], c[1], c[2], c[3], 280L)
    }

    suspend fun typeText(text: String, token: String?): Boolean {
        if (!token.isNullOrBlank()) {
            val rect = elementBounds[token]
            if (rect != null) {
                tap(rect.centerX().toFloat(), rect.centerY().toFloat(), token)
            }
        }
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false

        focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focused.isShowingHintText) {
            ""
        } else {
            focused.text?.toString().orEmpty()
        }
        val nextText = existing + text
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
        }
        if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            return true
        }
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenMausBot", text))
        return focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    fun pressKey(key: String): Boolean {
        return when (key.lowercase()) {
            "back", "escape", "esc" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents", "overview" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "power" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "enter", "return" -> {
                val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused != null) {
                    if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                        return true
                    }
                }
                val actionNode = rootInActiveWindow?.let(::findSubmitButton)
                actionNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
            }
            "copy" -> focusedOrNull()?.performAction(AccessibilityNodeInfo.ACTION_COPY) ?: false
            "paste" -> focusedOrNull()?.performAction(AccessibilityNodeInfo.ACTION_PASTE) ?: false
            "cut" -> focusedOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CUT) ?: false
            "select_all" -> {
                val node = focusedOrNull() ?: return false
                val len = node.text?.length ?: 0
                val bundle = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, bundle)
            }
            "delete", "backspace" -> {
                val node = focusedOrNull() ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) return true
                val cur = node.text?.toString().orEmpty()
                if (cur.isEmpty()) return true
                val bundle = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cur.dropLast(1))
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
            }
            else -> false
        }
    }

    fun hotkey(keys: List<String>): Boolean {
        val norm = keys.map { it.lowercase() }.toSet()
        if (norm == setOf("alt", "tab")) return performGlobalAction(GLOBAL_ACTION_RECENTS)
        if ("c" in norm && ("ctrl" in norm || "control" in norm || "meta" in norm)) return pressKey("copy")
        if ("v" in norm && ("ctrl" in norm || "control" in norm || "meta" in norm)) return pressKey("paste")
        if ("x" in norm && ("ctrl" in norm || "control" in norm || "meta" in norm)) return pressKey("cut")
        if ("a" in norm && ("ctrl" in norm || "control" in norm || "meta" in norm)) return pressKey("select_all")
        if (keys.size == 1) return pressKey(keys.first())
        return false
    }

    suspend fun takeScreenshotPng(): Triple<ByteArray, Int, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val done = CompletableDeferred<Triple<ByteArray, Int, Int>?>()
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    runCatching {
                        val hb = screenshot.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                        hb.close()
                        val sw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        if (sw == null) {
                            done.complete(null)
                        } else {
                            val w = sw.width
                            val h = sw.height
                            val out = ByteArrayOutputStream()
                            sw.compress(Bitmap.CompressFormat.PNG, 100, out)
                            sw.recycle()
                            done.complete(Triple(out.toByteArray(), w, h))
                        }
                    }.onFailure { done.complete(null) }
                }

                override fun onFailure(errorCode: Int) {
                    done.complete(null)
                }
            },
        )
        return withTimeoutOrNull(5_000) { done.await() }
    }

    private fun resolveCoords(x: Float, y: Float, token: String?): Pair<Float, Float>? {
        if (x > 0f || y > 0f) return Pair(x, y)
        val rect = if (!token.isNullOrBlank()) elementBounds[token] else null
        return rect?.let { Pair(it.centerX().toFloat(), it.centerY().toFloat()) }
    }

    private suspend fun dispatchGestureBlocking(gesture: GestureDescription): Boolean {
        val done = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { done.complete(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { done.complete(false) }
        }, null)
        if (!dispatched) return false
        return withTimeoutOrNull(6_000) { done.await() } ?: false
    }

    private fun focusedOrNull(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun findFirstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return null
    }

    private fun findSubmitButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val keywords = setOf("send", "search", "go", "submit", "done", "next")
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            val text = node.text?.toString()?.lowercase().orEmpty()
            if (node.isClickable && (desc in keywords || text in keywords)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return null
    }

    companion object {
        val instance = AtomicReference<OmbAccessibilityService?>(null)
        val connected = MutableStateFlow(false)

        fun computeScrollCoords(
            direction: String,
            amount: Int,
            centerX: Float,
            centerY: Float,
            width: Float,
            height: Float,
        ): FloatArray {
            val step = (amount.coerceIn(1, 10) * 140f).coerceAtMost(minOf(width, height) * 0.45f)
            return when (direction.lowercase()) {
                "down" -> floatArrayOf(centerX, centerY + step / 2f, centerX, centerY - step / 2f)
                "up" -> floatArrayOf(centerX, centerY - step / 2f, centerX, centerY + step / 2f)
                "right" -> floatArrayOf(centerX + step / 2f, centerY, centerX - step / 2f, centerY)
                "left" -> floatArrayOf(centerX - step / 2f, centerY, centerX + step / 2f, centerY)
                else -> floatArrayOf(centerX, centerY + step / 2f, centerX, centerY - step / 2f)
            }
        }
    }
}
