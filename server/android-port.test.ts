import { describe, expect, it } from "vitest";
import { defaultAndroidPermissions, isAndroidPlatform } from "../shared/android-capabilities.ts";
import { androidShellExecutable, parseAndroidDnsServers } from "./android-bootstrap.ts";
import { androidBridgeConfig, isAndroidBridgeConfigured } from "./android-bridge.ts";
import { decodeServerWebSocketFrames, encodeClientWebSocketFrame } from "./android-parent.ts";
import { ANDROID_CUA_TOOLS, callAndroidCuaTool, handleAndroidMcpRequest } from "./android-cua-mcp.ts";
import { browserEngineKind, browserPaneWanted } from "./browser/config.ts";
import { decodeCuaConnection } from "./local-computer.ts";
import { systemVoicesAvailable } from "./tts/system-voices.ts";

describe("Android server port", () => {
  it("recognizes Android platform and default permission state", () => {
    expect(isAndroidPlatform("android")).toBe(true);
    expect(isAndroidPlatform("linux")).toBe(false);
    expect(defaultAndroidPermissions()).toEqual({
      accessibility: false,
      screenCapture: false,
      overlay: false,
      microphone: false,
      notifications: false,
      batteryUnrestricted: false,
    });
  });

  it("validates loopback-only Android bridge configuration", () => {
    expect(isAndroidBridgeConfigured({})).toBe(false);
    expect(androidBridgeConfig({ OMB_ANDROID_BRIDGE_URL: "https://evil.example", OMB_ANDROID_BRIDGE_TOKEN: "abc" })).toBeNull();
    expect(androidBridgeConfig({ OMB_ANDROID_BRIDGE_URL: "http://127.0.0.1:8899/", OMB_ANDROID_BRIDGE_TOKEN: "secret" })).toEqual({
      url: "http://127.0.0.1:8899",
      token: "secret",
    });
    expect(parseAndroidDnsServers("8.8.8.8, 1.1.1.1; 2001:4860:4860::8888")).toEqual([
      "8.8.8.8",
      "1.1.1.1",
      "2001:4860:4860::8888",
    ]);
    expect(androidShellExecutable("android")).toBe("/system/bin/sh");
  });

  it("enables Android system TTS voices only when bridge is active", () => {
    expect(systemVoicesAvailable("android", {})).toBe(false);
    expect(systemVoicesAvailable("android", { OMB_ANDROID_BRIDGE_URL: "http://127.0.0.1:8899", OMB_ANDROID_BRIDGE_TOKEN: "tok" })).toBe(true);
  });

  it("defaults browser engine on Android to built-in WebView pane", () => {
    expect(browserEngineKind({}, "android")).toBe("chrome");
    expect(browserPaneWanted({}, "android")).toBe(true);
    expect(browserPaneWanted({ browserEngine: { engine: "chrome", surface: "stream" } }, "android")).toBe(false);
  });

  it("decodes valid android-bridge local computer descriptors", () => {
    expect(decodeCuaConnection({
      mode: "android-bridge",
      status: "ready",
      mcpCommand: process.execPath,
      mcpArgs: ["server/android-cua-mcp.ts"],
      mcpEnv: { OMB_ANDROID_BRIDGE_URL: "http://127.0.0.1:8899", OMB_ANDROID_BRIDGE_TOKEN: "tok" },
    }, { platform: "android" })).toEqual({
      command: process.execPath,
      args: ["server/android-cua-mcp.ts"],
      env: { OMB_ANDROID_BRIDGE_URL: "http://127.0.0.1:8899", OMB_ANDROID_BRIDGE_TOKEN: "tok" },
      platform: "android",
      scope: "local-computer",
    });
    expect(decodeCuaConnection({ mode: "android-bridge", status: "unavailable" }, { platform: "android" })).toBeNull();
  });

  it("handles MCP JSON-RPC tool listing and calls for Android CUA", async () => {
    const listResp = await handleAndroidMcpRequest({ id: 1, method: "tools/list" });
    expect(listResp).toBeTruthy();
    expect((listResp!.result as { tools: unknown[] }).tools).toHaveLength(ANDROID_CUA_TOOLS.length);

    const shotResp = await callAndroidCuaTool("screenshot", {}, async () => ({
      imageBase64: "iVBORw0KGgo=",
      mimeType: "image/png",
      width: 1080,
      height: 2400,
    }));
    expect(shotResp.content[0]).toEqual({ type: "image", data: "iVBORw0KGgo=", mimeType: "image/png" });
  });

  it("encodes and decodes RFC 6455 parent-port WebSocket frames without ws dependency", () => {
    const raw = JSON.stringify({ type: "openmausbot:browser-pane", op: "hello" });
    const frame = encodeClientWebSocketFrame(0x1, Buffer.from(raw, "utf8"), Buffer.from([1, 2, 3, 4]));
    const { frames, remainder } = decodeServerWebSocketFrames(frame);
    expect(remainder.length).toBe(0);
    expect(frames).toHaveLength(1);
    expect(frames[0]?.opcode).toBe(0x1);
    expect(frames[0]?.payload.toString("utf8")).toBe(raw);
  });
});
