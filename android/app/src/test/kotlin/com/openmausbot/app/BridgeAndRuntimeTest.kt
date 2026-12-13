package com.openmausbot.app

import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.bridge.AndroidHostBridgeServer
import com.openmausbot.app.runtime.AndroidRuntimeManager
import com.openmausbot.app.runtime.RuntimeManifest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeAndRuntimeTest {
    @Test
    fun parsesRuntimeManifestAndSelectsAbi() {
        val raw = "{\"appVersion\":\"0.1.204\",\"builtAt\":\"2026-12-12T00:00:00Z\",\"abis\":[{\"abi\":\"arm64-v8a\",\"nodeVersion\":\"24.23.0-1\",\"prootAvailable\":true,\"resvgAvailable\":true}]}"
        val arm = AndroidRuntimeManager.parseManifestJson(raw, "arm64-v8a")
        assertEquals("0.1.204", arm.appVersion)
        assertEquals("24.23.0", arm.nodeVersion)
        assertTrue(arm.prootAvailable)
        assertTrue(arm.resvgAvailable)
    }

    @Test
    fun computesRfc6455WebSocketAcceptHeader() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            AndroidHostBridgeServer.computeWebSocketAccept("dGhlIHNhbXBsZSBub25jZQ=="),
        )
    }

    @Test
    fun roundTripsWebSocketTextFrame() {
        val payload = "{\"type\":\"openmausbot:desktop-mutation-token\",\"token\":\"abc\"}"
        val frame = AndroidHostBridgeServer.encodeWebSocketTextFrame(payload)
        val (opcode, decoded) = AndroidHostBridgeServer.decodeSingleServerFrame(frame)
        assertEquals(0x1, opcode)
        assertEquals(payload, decoded.toString(Charsets.UTF_8))
    }

    @Test
    fun computesScrollGestureOppositeFingerDrag() {
        val downCoords = OmbAccessibilityService.computeScrollCoords("down", 3, 500f, 900f, 1080f, 2400f)
        assertTrue(downCoords[1] > downCoords[3])

        val upCoords = OmbAccessibilityService.computeScrollCoords("up", 3, 500f, 900f, 1080f, 2400f)
        assertTrue(upCoords[1] < upCoords[3])
    }

    @Test
    fun buildsAndroidServerEnvironmentWithStaticDirAndCompileCache() {
        val manifest = RuntimeManifest("0.1.204", "2026-12-12T00:00:00Z", "24.23.0", "arm64-v8a", true, true)
        val env = AndroidRuntimeManager.buildServerEnvironment(
            nativeLibPath = "/app/lib/arm64",
            binPath = "/data/files/bin",
            existingPath = "/system/bin",
            homePath = "/data/files/home",
            dataPath = "/data/files/home/.openmausbot",
            tmpPath = "/data/cache/tmp",
            port = 8799,
            resourcesPath = "/data/files/omb-runtime",
            staticDistPath = "/data/files/omb-runtime/dist",
            compileCachePath = "/data/cache/node-compile",
            manifest = manifest,
            bridgeUrl = "http://127.0.0.1:9001",
            bridgeToken = "tok",
            dnsServers = listOf("8.8.8.8", "1.1.1.1"),
            caCertPath = "/data/files/omb-runtime/tls/ca-bundle.crt",
        )
        assertEquals("/data/files/omb-runtime/dist", env["OMB_STATIC_DIR"])
        assertEquals("/data/files/omb-runtime", env["OMB_RESOURCES_PATH"])
        assertEquals("/data/cache/node-compile", env["OMB_SERVER_COMPILE_CACHE"])
        assertEquals("/data/files/bin:/system/bin", env["PATH"])
        assertEquals("/system/bin/sh", env["SHELL"])
        assertEquals("/data/files/omb-runtime/tls/ca-bundle.crt", env["SSL_CERT_FILE"])
        assertFalse(env.containsKey("PROOT_LOADER"))
    }

    @Test
    fun trimsAndReadsTailOfAndroidServerLog() {
        val dir = Files.createTempDirectory("omb-log-test").toFile()
        try {
            val logFile = dir.resolve("android-server.log")
            val content = (1..20).joinToString("\n") { "line-$it boot event payload" } + "\n"
            logFile.writeText(content)
            AndroidRuntimeManager.trimLogFile(logFile, maxBytes = 64L, keepBytes = 80)
            assertTrue(logFile.length() <= 80L)
            val tail = AndroidRuntimeManager.readLogTail(logFile, fromOffset = 0L, maxLines = 3)
            assertTrue(tail.contains("line-20 boot event payload"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildsTrustedApprovalRequestPayloads() {
        val threadOpts = buildJsonObject {
            put("threadId", JsonPrimitive("t-1"))
            put("threadOnly", JsonPrimitive(true))
            put("refreshPermissions", JsonPrimitive(true))
        }
        val req = AndroidHostBridgeServer.buildTrustedApprovalRequestJson("11111111-1111-4111-8111-111111111111", "bot-a", "ask", threadOpts)
        assertEquals("approval-trusted-mode-set", req["type"]?.jsonPrimitive?.content)
        assertEquals("bot-a", req["botId"]?.jsonPrimitive?.content)
        assertEquals("ask", req["mode"]?.jsonPrimitive?.content)
        assertEquals("t-1", req["threadId"]?.jsonPrimitive?.content)
        assertEquals(true, req["threadOnly"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, req["refreshPermissions"]?.jsonPrimitive?.booleanOrNull)

        val elevated = AndroidHostBridgeServer.buildTrustedApprovalRequestJson(
            "22222222-2222-4222-8222-222222222222",
            "bot-a",
            "full",
            buildJsonObject { put("allThreads", JsonPrimitive(true)) },
        )
        assertEquals("full", elevated["mode"]?.jsonPrimitive?.content)
        assertEquals(true, elevated["allThreads"]?.jsonPrimitive?.booleanOrNull)
    }
}
