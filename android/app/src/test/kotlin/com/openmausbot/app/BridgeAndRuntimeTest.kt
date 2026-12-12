package com.openmausbot.app

import com.openmausbot.app.accessibility.OmbAccessibilityService
import com.openmausbot.app.bridge.AndroidHostBridgeServer
import com.openmausbot.app.runtime.AndroidRuntimeManager
import org.junit.Assert.assertEquals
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
}
