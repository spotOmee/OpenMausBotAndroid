import WebSocket from "ws";
import { androidBridgeConfig } from "./android-bridge.ts";
import type { ParentMessageListener, ParentPortLike } from "./parent-port.ts";

export function createAndroidParentPort(env: NodeJS.ProcessEnv = process.env): ParentPortLike | undefined {
  const config = androidBridgeConfig(env);
  if (!config) return undefined;

  const wsUrl = config.url.replace(/^http:/, "ws:").replace(/^https:/, "wss:") + "/parent-port";
  const listeners = new Set<ParentMessageListener>();
  const pendingOutbound: string[] = [];
  let socket: WebSocket | null = null;
  let closed = false;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;

  const connect = () => {
    if (closed) return;
    const ws = new WebSocket(wsUrl, {
      headers: { Authorization: `Bearer ${config.token}` },
    });
    socket = ws;

    ws.on("open", () => {
      while (pendingOutbound.length > 0 && ws.readyState === WebSocket.OPEN) {
        const frame = pendingOutbound.shift()!;
        ws.send(frame);
      }
    });

    ws.on("message", (raw) => {
      const text = typeof raw === "string" ? raw : raw.toString("utf8");
      let parsed: unknown;
      try {
        parsed = JSON.parse(text);
      } catch {
        return;
      }
      for (const listener of Array.from(listeners)) {
        try {
          listener({ data: parsed });
        } catch (error) {
          console.error(`[android-parent] listener failed: ${error instanceof Error ? error.message : String(error)}`);
        }
      }
    });

    const scheduleReconnect = () => {
      if (socket === ws) socket = null;
      if (closed || reconnectTimer) return;
      reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        connect();
      }, 750);
      reconnectTimer.unref?.();
    };

    ws.on("close", scheduleReconnect);
    ws.on("error", () => {
      try {
        ws.close();
      } catch {
      }
      scheduleReconnect();
    });
  };

  connect();

  return {
    on(event, listener) {
      if (event === "message") listeners.add(listener);
    },
    postMessage(message) {
      let encoded: string;
      try {
        encoded = JSON.stringify(message);
      } catch {
        return;
      }
      if (socket && socket.readyState === WebSocket.OPEN) {
        socket.send(encoded);
      } else {
        if (pendingOutbound.length > 512) pendingOutbound.shift();
        pendingOutbound.push(encoded);
      }
    },
  };
}
