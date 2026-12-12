package com.openmausbot.app.bridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import androidx.core.content.ContextCompat
import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.browser.BotWebViewManager
import com.openmausbot.app.overlay.PointOverlayService
import com.openmausbot.app.runtime.AndroidRuntimeManager
import com.openmausbot.app.screen.ScreenCaptureManager
import com.openmausbot.app.screen.ScreenFrame
import com.openmausbot.app.voice.AndroidSpeechBridge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class AndroidHostBridgeServer(
    private val context: Context,
    private val authToken: String,
    private val desktopMutationToken: String,
    private val companionMutationToken: String,
    private val runtimeManager: AndroidRuntimeManager,
    private val speechBridge: AndroidSpeechBridge,
    private val screenCaptureManager: ScreenCaptureManager,
    private val botWebViewManager: BotWebViewManager,
) {
    private val executor = Executors.newCachedThreadPool()
    private val wsClients = CopyOnWriteArrayList<WsClient>()
    private var serverSocket: ServerSocket? = null

    val port: Int get() = serverSocket?.localPort ?: 0
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private class WsClient(val out: OutputStream) {
        val lock = Any()
        fun sendText(payload: String): Boolean = runCatching {
            synchronized(lock) {
                out.write(encodeWebSocketTextFrame(payload))
                out.flush()
            }
            true
        }.getOrDefault(false)
    }

    fun start(): Int {
        serverSocket?.let { if (!it.isClosed) return it.localPort }
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        executor.execute {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                executor.execute { handleClient(client) }
            }
        }
        return ss.localPort
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        wsClients.clear()
    }

    fun sendParentMessage(payload: JsonObject) {
        val encoded = payload.toString()
        for (client in wsClients) {
            if (!client.sendText(encoded)) wsClients.remove(client)
        }
    }

    fun statusJson(): JsonObject {
        val manifest = runtimeManager.currentManifest()
        val pm = context.getSystemService(PowerManager::class.java)
        val batteryUnrestricted = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        val accessibility = OmbAccessibilityService.connected.value
        val screenCapture = screenCaptureManager.active.value
        val overlay = PointOverlayService.isPermitted(context)
        val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        return buildJsonObject {
            put("platform", JsonPrimitive("android"))
            put("permissions", buildJsonObject {
                put("accessibility", JsonPrimitive(accessibility))
                put("screenCapture", JsonPrimitive(screenCapture))
                put("overlay", JsonPrimitive(overlay))
                put("microphone", JsonPrimitive(mic))
                put("notifications", JsonPrimitive(notif))
                put("batteryUnrestricted", JsonPrimitive(batteryUnrestricted))
            })
            put("runtime", buildJsonObject {
                put("nodeVersion", JsonPrimitive(manifest.nodeVersion))
                put("prootAvailable", JsonPrimitive(manifest.prootAvailable))
                put("resvgAvailable", JsonPrimitive(manifest.resvgAvailable))
                put("abi", JsonPrimitive(manifest.abi))
            })
            put("localControlReady", JsonPrimitive(accessibility))
            put("screenPreviewReady", JsonPrimitive(screenCapture || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && accessibility)))
            put("browserPaneReady", JsonPrimitive(true))
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val input = s.getInputStream()
            val out = s.getOutputStream()
            val headerBytes = readHeaderBlock(input) ?: return
            val lines = headerBytes.toString(Charsets.ISO_8859_1).split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 2) return
            val method = requestLine[0].uppercase()
            val path = requestLine[1].substringBefore("?")
            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }

            if (headers["authorization"] != "Bearer $authToken") {
                writeHttp(out, 401, "application/json", "{\"error\":\"Unauthorized\"}".toByteArray())
                return
            }

            if (path == "/parent-port" && headers["upgrade"]?.lowercase() == "websocket") {
                val wsKey = headers["sec-websocket-key"] ?: return
                val accept = computeWebSocketAccept(wsKey)
                val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                out.write(handshake.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                serveWebSocket(input, out)
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 8 * 1024 * 1024) ?: 0
            val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)

            when {
                method == "GET" && path == "/status" -> {
                    writeHttp(out, 200, "application/json", statusJson().toString().toByteArray())
                }
                method == "GET" && path == "/tts/voices" -> runBlocking {
                    val voices = speechBridge.listVoices()
                    val payload = buildJsonObject {
                        put("voices", JsonArray(voices.map { v ->
                            buildJsonObject {
                                put("id", JsonPrimitive(v.id))
                                put("label", JsonPrimitive(v.label))
                                v.description?.let { put("description", JsonPrimitive(it)) }
                            }
                        }))
                    }
                    writeHttp(out, 200, "application/json", payload.toString().toByteArray())
                }
                method == "POST" && path == "/tts/speak" -> runBlocking {
                    val req = Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)).jsonObject
                    val text = req["text"]?.jsonPrimitive?.content.orEmpty()
                    val voice = req["voice"]?.jsonPrimitive?.content
                    if (text.isBlank()) {
                        writeHttp(out, 400, "application/json", "{\"error\":\"Missing text\"}".toByteArray())
                    } else {
                        runCatching { speechBridge.synthesizeWav(text, voice) }
                            .onSuccess { wav -> writeHttp(out, 200, "audio/wav", wav) }
                            .onFailure { err ->
                                writeHttp(out, 500, "application/json", buildJsonObject {
                                    put("error", JsonPrimitive(err.message ?: "TTS synthesis failed"))
                                }.toString().toByteArray())
                            }
                    }
                }
                method == "POST" && path == "/cua/tool" -> runBlocking {
                    val req = Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)).jsonObject
                    val name = req["name"]?.jsonPrimitive?.content.orEmpty()
                    val args = req["arguments"]?.jsonObject ?: buildJsonObject { }
                    val res = dispatchCuaTool(name, args)
                    writeHttp(out, 200, "application/json", res.toString().toByteArray())
                }
                else -> writeHttp(out, 404, "application/json", "{\"error\":\"Not found\"}".toByteArray())
            }
        }
    }

    private fun serveWebSocket(input: InputStream, out: OutputStream) {
        val client = WsClient(out)
        wsClients.add(client)
        try {
            client.sendText(buildJsonObject {
                put("type", JsonPrimitive("openmausbot:desktop-mutation-token"))
                put("token", JsonPrimitive(desktopMutationToken))
                put("companionToken", JsonPrimitive(companionMutationToken))
            }.toString())

            client.sendText(buildJsonObject {
                put("type", JsonPrimitive("openmausbot:local-computer"))
                put("connection", buildJsonObject {
                    put("mode", JsonPrimitive("android-bridge"))
                    put("status", JsonPrimitive(if (OmbAccessibilityService.connected.value) "ready" else "error"))
                    put("mcpCommand", JsonPrimitive(runtimeManager.nodeBinary.absolutePath))
                    put("mcpArgs", buildJsonArray {
                        add(JsonPrimitive("${runtimeManager.runtimeDir.absolutePath}/dist-server/android-cua-mcp.js"))
                    })
                    put("mcpEnv", buildJsonObject {
                        put("LD_LIBRARY_PATH", JsonPrimitive(runtimeManager.nativeLibDir.absolutePath))
                        put("OMB_ANDROID_BRIDGE_URL", JsonPrimitive(baseUrl))
                        put("OMB_ANDROID_BRIDGE_TOKEN", JsonPrimitive(authToken))
                    })
                })
            }.toString())

            botWebViewManager.postHello()

            while (true) {
                val frame = readWebSocketFrame(input) ?: break
                if (frame.first == 0x8) break
                if (frame.first == 0x9) {
                    synchronized(client.lock) {
                        out.write(encodeWebSocketFrame(0xA, frame.second))
                        out.flush()
                    }
                    continue
                }
                if (frame.first == 0x1 || frame.first == 0x0) {
                    val obj = runCatching {
                        Json.parseToJsonElement(frame.second.toString(Charsets.UTF_8)).jsonObject
                    }.getOrNull() ?: continue
                    if (obj["type"]?.jsonPrimitive?.content == BotWebViewManager.PANE_MESSAGE) {
                        botWebViewManager.handlePaneCommand(obj)
                    }
                }
            }
        } finally {
            wsClients.remove(client)
        }
    }

    private suspend fun dispatchCuaTool(name: String, args: JsonObject): JsonObject {
        val acc = OmbAccessibilityService.instance.get()
        val dm = context.resources.displayMetrics
        return when (name) {
            "start_session" -> buildJsonObject {
                put("text", JsonPrimitive(buildJsonObject {
                    put("ok", JsonPrimitive(acc != null))
                    put("accessibility", JsonPrimitive(acc != null))
                    put("screenCapture", JsonPrimitive(screenCaptureManager.active.value))
                    put("overlay", JsonPrimitive(PointOverlayService.isPermitted(context)))
                    put("width", JsonPrimitive(dm.widthPixels))
                    put("height", JsonPrimitive(dm.heightPixels))
                    put("densityDpi", JsonPrimitive(dm.densityDpi))
                }.toString()))
            }
            "get_screen_size" -> buildJsonObject {
                put("text", JsonPrimitive(buildJsonObject {
                    put("width", JsonPrimitive(dm.widthPixels))
                    put("height", JsonPrimitive(dm.heightPixels))
                    put("density", JsonPrimitive(dm.density))
                    put("densityDpi", JsonPrimitive(dm.densityDpi))
                }.toString()))
            }
            "screenshot" -> {
                val shot = screenCaptureManager.capturePng()
                    ?: acc?.takeScreenshotPng()?.let { ScreenFrame(it.first, it.second, it.third) }
                if (shot == null) {
                    buildJsonObject {
                        put("error", JsonPrimitive("Screen capture is not active. Grant Screen Capture or enable Accessibility on Android 11+."))
                    }
                } else {
                    buildJsonObject {
                        put("imageBase64", JsonPrimitive(Base64.encodeToString(shot.pngBytes, Base64.NO_WRAP)))
                        put("mimeType", JsonPrimitive("image/png"))
                        put("width", JsonPrimitive(shot.width))
                        put("height", JsonPrimitive(shot.height))
                    }
                }
            }
            "get_window_state" -> {
                if (acc == null) buildJsonObject { put("error", JsonPrimitive("Accessibility service is not enabled.")) }
                else buildJsonObject { put("text", JsonPrimitive(acc.getWindowState().toString())) }
            }
            "list_apps" -> {
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val list = pm.queryIntentActivities(intent, 0)
                    .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                    .distinctBy { it.second }
                    .sortedBy { it.first.lowercase() }
                val jsonArr = JsonArray(list.map { (label, pkg) ->
                    buildJsonObject {
                        put("name", JsonPrimitive(label))
                        put("packageName", JsonPrimitive(pkg))
                    }
                })
                buildJsonObject { put("text", JsonPrimitive(jsonArr.toString())) }
            }
            "launch_app" -> {
                val url = args["urls"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content
                if (!url.isNullOrBlank()) {
                    val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(view)
                    buildJsonObject { put("text", JsonPrimitive("Opened URL: $url")) }
                } else {
                    val pkgArg = args["package_name"]?.jsonPrimitive?.content
                    val nameArg = args["app_name"]?.jsonPrimitive?.content
                    val pm = context.packageManager
                    val resolvedPkg = pkgArg?.takeIf { it.isNotBlank() } ?: run {
                        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        pm.queryIntentActivities(main, 0).firstOrNull {
                            val label = it.loadLabel(pm).toString()
                            nameArg != null && (label.equals(nameArg, ignoreCase = true) || label.contains(nameArg, ignoreCase = true))
                        }?.activityInfo?.packageName
                    }
                    val launch = resolvedPkg?.let { pm.getLaunchIntentForPackage(it) }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launch != null) {
                        context.startActivity(launch)
                        buildJsonObject { put("text", JsonPrimitive("Launched $resolvedPkg")) }
                    } else {
                        buildJsonObject { put("error", JsonPrimitive("App not found: ${pkgArg ?: nameArg ?: "unknown"}")) }
                    }
                }
            }
            "click" -> requireAccessibility(acc) { service ->
                val x = args["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val y = args["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val token = args["element_token"]?.jsonPrimitive?.content
                if (service.tap(x, y, token)) okText("Tapped") else errText("Tap failed")
            }
            "double_click" -> requireAccessibility(acc) { service ->
                val x = args["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val y = args["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                if (service.doubleTap(x, y)) okText("Double-tapped") else errText("Double-tap failed")
            }
            "right_click" -> requireAccessibility(acc) { service ->
                val x = args["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val y = args["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                if (service.longPress(x, y)) okText("Long-pressed") else errText("Long-press failed")
            }
            "drag" -> requireAccessibility(acc) { service ->
                val fx = args["from_x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val fy = args["from_y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val tx = args["to_x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val ty = args["to_y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                val dur = args["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 320L
                if (service.swipe(fx, fy, tx, ty, dur)) okText("Swiped") else errText("Swipe failed")
            }
            "scroll" -> requireAccessibility(acc) { service ->
                val dir = args["direction"]?.jsonPrimitive?.content ?: "down"
                val amount = args["amount"]?.jsonPrimitive?.intOrNull ?: 3
                val x = args["x"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                val y = args["y"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                if (service.scroll(dir, amount, x, y)) okText("Scrolled $dir") else errText("Scroll failed")
            }
            "type_text" -> requireAccessibility(acc) { service ->
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val token = args["element_token"]?.jsonPrimitive?.content
                if (service.typeText(text, token)) okText("Typed ${text.length} chars") else errText("No focused text field")
            }
            "press_key" -> requireAccessibility(acc) { service ->
                val key = args["key"]?.jsonPrimitive?.content.orEmpty()
                if (service.pressKey(key)) okText("Pressed $key") else errText("Unsupported or failed key: $key")
            }
            "hotkey" -> requireAccessibility(acc) { service ->
                val keys = args["keys"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                if (service.hotkey(keys)) okText("Executed ${keys.joinToString("+")}") else errText("Unsupported hotkey")
            }
            else -> errText("Unsupported tool: $name")
        }
    }

    private suspend inline fun requireAccessibility(
        acc: OmbAccessibilityService?,
        block: (OmbAccessibilityService) -> JsonObject,
    ): JsonObject = if (acc == null) errText("OpenMausBot Accessibility Service is not enabled in Android Settings.") else block(acc)

    private fun okText(msg: String) = buildJsonObject { put("text", JsonPrimitive(msg)) }
    private fun errText(msg: String) = buildJsonObject { put("error", JsonPrimitive(msg)) }

    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (buf.size() < 32768) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == 13 -> matched + 1
                matched == 1 && b == 10 -> 2
                matched == 3 && b == 10 -> 4
                b == 13 -> 1
                else -> 0
            }
            if (matched == 4) return buf.toByteArray()
        }
        return null
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n < 0) throw EOFException("Unexpected EOF")
            offset += n
        }
        return buf
    }

    private fun readWebSocketFrame(input: InputStream): Pair<Int, ByteArray>? {
        val b1 = input.read()
        val b2 = input.read()
        if (b1 < 0 || b2 < 0) return null
        val opcode = b1 and 0x0F
        val masked = (b2 and 0x80) != 0
        var length = (b2 and 0x7F).toLong()
        if (length == 126L) {
            val ext = readExact(input, 2)
            length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (length == 127L) {
            val ext = readExact(input, 8)
            length = 0L
            for (i in 0 until 8) length = (length shl 8) or (ext[i].toLong() and 0xFF)
        }
        if (length < 0 || length > 32 * 1024 * 1024) return null
        val mask = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return opcode to payload
    }

    private fun writeHttp(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val header = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    companion object {
        fun computeWebSocketAccept(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            return java.util.Base64.getEncoder().encodeToString(digest)
        }

        fun encodeWebSocketTextFrame(text: String): ByteArray = encodeWebSocketFrame(0x1, text.toByteArray(Charsets.UTF_8))

        fun encodeWebSocketFrame(opcode: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> out.write(len)
                len <= 65535 -> {
                    out.write(126)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) out.write(((l ushr shift) and 0xFF).toInt())
                }
            }
            out.write(payload)
            return out.toByteArray()
        }

        fun decodeSingleServerFrame(frameBytes: ByteArray): Pair<Int, ByteArray> {
            var pos = 0
            val opcode = frameBytes[pos++].toInt() and 0x0F
            val b2 = frameBytes[pos++].toInt() and 0xFF
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                len = (((frameBytes[pos++].toInt() and 0xFF) shl 8) or (frameBytes[pos++].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                len = 0L
                repeat(8) { len = (len shl 8) or (frameBytes[pos++].toLong() and 0xFF) }
            }
            val mask = if (masked) frameBytes.copyOfRange(pos, pos + 4).also { pos += 4 } else null
            val payload = frameBytes.copyOfRange(pos, pos + len.toInt())
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            return opcode to payload
        }
    }
}
