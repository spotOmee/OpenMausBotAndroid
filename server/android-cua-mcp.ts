import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";
import { androidBridgeJson, isAndroidBridgeConfigured } from "./android-bridge.ts";

export interface McpToolDefinition {
  name: string;
  description: string;
  inputSchema: Record<string, unknown>;
}

export const ANDROID_CUA_TOOLS: readonly McpToolDefinition[] = [
  { name: "start_session", description: "Check or initialize device control on this Android device.", inputSchema: { type: "object", properties: {}, additionalProperties: false } },
  { name: "get_screen_size", description: "Return the Android screen dimensions in pixels and display density.", inputSchema: { type: "object", properties: {}, additionalProperties: false } },
  { name: "screenshot", description: "Capture the current Android screen as an image.", inputSchema: { type: "object", properties: {}, additionalProperties: false } },
  { name: "get_window_state", description: "Inspect the active Android window and interactive UI nodes via Accessibility.", inputSchema: { type: "object", properties: {}, additionalProperties: false } },
  { name: "list_apps", description: "List launchable apps installed on this Android device.", inputSchema: { type: "object", properties: {}, additionalProperties: false } },
  {
    name: "launch_app",
    description: "Launch an Android app by package name or open a URL.",
    inputSchema: { type: "object", properties: { app_name: { type: "string" }, package_name: { type: "string" }, urls: { type: "array", items: { type: "string" } } } },
  },
  { name: "click", description: "Tap a coordinate or UI element on the Android screen.", inputSchema: { type: "object", properties: { x: { type: "number" }, y: { type: "number" }, element_token: { type: "string" } } } },
  { name: "double_click", description: "Double-tap a coordinate on the Android screen.", inputSchema: { type: "object", properties: { x: { type: "number" }, y: { type: "number" } }, required: ["x", "y"] } },
  { name: "right_click", description: "Long-press a coordinate on the Android touchscreen.", inputSchema: { type: "object", properties: { x: { type: "number" }, y: { type: "number" } }, required: ["x", "y"] } },
  { name: "drag", description: "Swipe or drag between two coordinates on the Android screen.", inputSchema: { type: "object", properties: { from_x: { type: "number" }, from_y: { type: "number" }, to_x: { type: "number" }, to_y: { type: "number" }, duration_ms: { type: "number" } }, required: ["from_x", "from_y", "to_x", "to_y"] } },
  { name: "scroll", description: "Scroll the Android screen in a direction.", inputSchema: { type: "object", properties: { direction: { type: "string", enum: ["up", "down", "left", "right"] }, amount: { type: "number" }, x: { type: "number" }, y: { type: "number" } } } },
  { name: "type_text", description: "Type text into the focused Android input field.", inputSchema: { type: "object", properties: { text: { type: "string" }, element_token: { type: "string" } }, required: ["text"] } },
  { name: "press_key", description: "Trigger an Android key or navigation action (enter, back, home, recents, delete).", inputSchema: { type: "object", properties: { key: { type: "string" } }, required: ["key"] } },
  { name: "hotkey", description: "Execute a key combination or Android global action.", inputSchema: { type: "object", properties: { keys: { type: "array", items: { type: "string" } } }, required: ["keys"] } },
];

export interface AndroidToolResponse {
  content: Array<{ type: "text"; text: string } | { type: "image"; data: string; mimeType: string }>;
  isError?: boolean;
}

export async function callAndroidCuaTool(
  name: string,
  args: Record<string, unknown>,
  invoke: (path: string, body: unknown) => Promise<Record<string, unknown>> = (path, body) =>
    androidBridgeJson<Record<string, unknown>>(path, { method: "POST", body, timeoutMs: 20_000 }),
): Promise<AndroidToolResponse> {
  if (!ANDROID_CUA_TOOLS.some((tool) => tool.name === name)) {
    return { isError: true, content: [{ type: "text", text: `Unsupported Android tool: ${name}` }] };
  }
  const result = await invoke("/cua/tool", { name, arguments: args });
  if (typeof result.error === "string" && result.error) {
    return { isError: true, content: [{ type: "text", text: result.error }] };
  }
  if (name === "screenshot" && typeof result.imageBase64 === "string" && result.imageBase64.length > 0) {
    return {
      content: [
        { type: "image", data: result.imageBase64, mimeType: typeof result.mimeType === "string" ? result.mimeType : "image/png" },
        { type: "text", text: JSON.stringify({ width: result.width, height: result.height }) },
      ],
    };
  }
  return { content: [{ type: "text", text: typeof result.text === "string" ? result.text : JSON.stringify(result) }] };
}

export async function handleAndroidMcpRequest(
  request: { id?: unknown; method?: string; params?: unknown },
  callTool: typeof callAndroidCuaTool = callAndroidCuaTool,
): Promise<Record<string, unknown> | null> {
  const { id, method, params } = request;
  if (method === "notifications/initialized" || id === undefined) return null;
  if (method === "initialize") {
    return {
      jsonrpc: "2.0",
      id,
      result: {
        protocolVersion: "2025-06-18",
        capabilities: { tools: {} },
        serverInfo: { name: "openmausbot-android-cua", version: "1.0.0" },
      },
    };
  }
  if (method === "ping") return { jsonrpc: "2.0", id, result: {} };
  if (method === "tools/list") return { jsonrpc: "2.0", id, result: { tools: ANDROID_CUA_TOOLS } };
  if (method === "tools/call") {
    const payload = (params && typeof params === "object" ? params : {}) as { name?: unknown; arguments?: unknown };
    const name = typeof payload.name === "string" ? payload.name : "";
    const args = payload.arguments && typeof payload.arguments === "object" && !Array.isArray(payload.arguments)
      ? (payload.arguments as Record<string, unknown>)
      : {};
    try {
      const result = await callTool(name, args);
      return { jsonrpc: "2.0", id, result };
    } catch (error) {
      return {
        jsonrpc: "2.0",
        id,
        result: { isError: true, content: [{ type: "text", text: error instanceof Error ? error.message : String(error) }] },
      };
    }
  }
  return { jsonrpc: "2.0", id, error: { code: -32601, message: `Method not found: ${String(method)}` } };
}

function isMain(): boolean {
  const entry = process.argv[1];
  return Boolean(entry) && import.meta.url === pathToFileURL(entry!).href;
}

if (isMain()) {
  if (!isAndroidBridgeConfigured()) {
    process.stderr.write("Android host bridge environment is missing\n");
    process.exit(2);
  }
  const rl = createInterface({ input: process.stdin, crlfDelay: Infinity });
  rl.on("line", (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    let parsed: { id?: unknown; method?: string; params?: unknown };
    try {
      parsed = JSON.parse(trimmed) as { id?: unknown; method?: string; params?: unknown };
    } catch {
      return;
    }
    void handleAndroidMcpRequest(parsed).then((response) => {
      if (response) process.stdout.write(`${JSON.stringify(response)}\n`);
    });
  });
}
