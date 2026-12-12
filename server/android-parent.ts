import { createHash, randomBytes } from "node:crypto";
import http from "node:http";
import type { Socket } from "node:net";
import { androidBridgeConfig } from "./android-bridge.ts";
import type { ParentMessageListener, ParentPortLike } from "./parent-port.ts";

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

export function encodeClientWebSocketFrame(opcode: number, payload: Buffer, maskKey: Buffer = randomBytes(4)): Buffer {
  const len = payload.length;
  const headerLen = len < 126 ? 2 : len <= 65535 ? 4 : 10;
  const frame = Buffer.allocUnsafe(headerLen + 4 + len);
  frame[0] = 0x80 | (opcode & 0x0f);
  if (len < 126) {
    frame[1] = 0x80 | len;
  } else if (len <= 65535) {
    frame[1] = 0x80 | 126;
    frame.writeUInt16BE(len, 2);
  } else {
    frame[1] = 0x80 | 127;
    frame.writeBigUInt64BE(BigInt(len), 2);
  }
  maskKey.copy(frame, headerLen);
  for (let i = 0; i < len; i++) {
    frame[headerLen + 4 + i] = payload[i]! ^ maskKey[i % 4]!;
  }
  return frame;
}

export function decodeServerWebSocketFrames(buffer: Buffer): { frames: Array<{ fin: boolean; opcode: number; payload: Buffer }>; remainder: Buffer } {
  const frames: Array<{ fin: boolean; opcode: number; payload: Buffer }> = [];
  let offset = 0;
  while (offset + 2 <= buffer.length) {
    const b1 = buffer[offset]!;
    const b2 = buffer[offset + 1]!;
    const fin = (b1 & 0x80) !== 0;
    const opcode = b1 & 0x0f;
    const masked = (b2 & 0x80) !== 0;
    let length = b2 & 0x7f;
    let cursor = offset + 2;
    if (length === 126) {
      if (cursor + 2 > buffer.length) break;
      length = buffer.readUInt16BE(cursor);
      cursor += 2;
    } else if (length === 127) {
      if (cursor + 8 > buffer.length) break;
      length = Number(buffer.readBigUInt64BE(cursor));
      cursor += 8;
    }
    const maskLen = masked ? 4 : 0;
    if (cursor + maskLen + length > buffer.length) break;
    const payload = Buffer.allocUnsafe(length);
    if (masked) {
      const mask = buffer.subarray(cursor, cursor + 4);
      cursor += 4;
      for (let i = 0; i < length; i++) {
        payload[i] = buffer[cursor + i]! ^ mask[i % 4]!;
      }
    } else {
      buffer.copy(payload, 0, cursor, cursor + length);
    }
    offset = cursor + length;
    frames.push({ fin, opcode, payload });
  }
  return { frames, remainder: offset === 0 ? buffer : Buffer.from(buffer.subarray(offset)) };
}

export function createAndroidParentPort(env: NodeJS.ProcessEnv = process.env): ParentPortLike | undefined {
  const config = androidBridgeConfig(env);
  if (!config) return undefined;

  const target = new URL(config.url);
  const listeners = new Set<ParentMessageListener>();
  const pendingOutbound: string[] = [];
  let activeSocket: Socket | null = null;
  let closed = false;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;

  const connect = () => {
    if (closed) return;
    const key = randomBytes(16).toString("base64");
    const expectedAccept = createHash("sha1").update(`${key}${WS_GUID}`).digest("base64");
    const req = http.request({
      hostname: target.hostname,
      port: Number(target.port) || 80,
      path: "/parent-port",
      method: "GET",
      headers: {
        Upgrade: "websocket",
        Connection: "Upgrade",
        "Sec-WebSocket-Key": key,
        "Sec-WebSocket-Version": "13",
        Authorization: `Bearer ${config.token}`,
      },
    });

    const scheduleReconnect = () => {
      activeSocket = null;
      if (closed || reconnectTimer) return;
      reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        connect();
      }, 750);
      reconnectTimer.unref?.();
    };

    req.on("upgrade", (res, socket, head) => {
      if (res.headers["sec-websocket-accept"] !== expectedAccept) {
        socket.destroy();
        scheduleReconnect();
        return;
      }
      activeSocket = socket;
      while (pendingOutbound.length > 0 && !socket.destroyed) {
        const frame = pendingOutbound.shift()!;
        socket.write(encodeClientWebSocketFrame(0x1, Buffer.from(frame, "utf8")));
      }

      let rx: Buffer = head.length > 0 ? Buffer.from(head) : Buffer.alloc(0);
      let fragments: Buffer[] = [];

      const handleChunk = (chunk: Buffer) => {
        rx = rx.length === 0 ? chunk : Buffer.concat([rx, chunk]);
        const decoded = decodeServerWebSocketFrames(rx);
        rx = decoded.remainder;
        for (const frame of decoded.frames) {
          if (frame.opcode === 0x8) {
            socket.end();
            return;
          }
          if (frame.opcode === 0x9) {
            socket.write(encodeClientWebSocketFrame(0xA, frame.payload));
            continue;
          }
          if (frame.opcode === 0x1 || frame.opcode === 0x0) {
            fragments.push(frame.payload);
            if (!frame.fin) continue;
            const text = Buffer.concat(fragments).toString("utf8");
            fragments = [];
            let parsed: unknown;
            try {
              parsed = JSON.parse(text);
            } catch {
              continue;
            }
            for (const listener of Array.from(listeners)) {
              try {
                listener({ data: parsed });
              } catch (error) {
                console.error(`[android-parent] listener failed: ${error instanceof Error ? error.message : String(error)}`);
              }
            }
          }
        }
      };

      if (rx.length > 0) handleChunk(Buffer.alloc(0));
      socket.on("data", handleChunk);
      socket.on("close", () => {
        if (activeSocket === socket) scheduleReconnect();
      });
      socket.on("error", () => {
        socket.destroy();
        if (activeSocket === socket) scheduleReconnect();
      });
    });

    req.on("error", scheduleReconnect);
    req.end();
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
      if (activeSocket && !activeSocket.destroyed && activeSocket.writable) {
        activeSocket.write(encodeClientWebSocketFrame(0x1, Buffer.from(encoded, "utf8")));
      } else {
        if (pendingOutbound.length > 512) pendingOutbound.shift();
        pendingOutbound.push(encoded);
      }
    },
  };
}
