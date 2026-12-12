import type { AndroidHostStatus } from "../shared/android-capabilities.ts";

export interface AndroidBridgeConfig {
  url: string;
  token: string;
}

export interface AndroidSystemVoice {
  id: string;
  label: string;
  description?: string;
}

export function androidBridgeConfig(env: NodeJS.ProcessEnv = process.env): AndroidBridgeConfig | null {
  const url = env.OMB_ANDROID_BRIDGE_URL?.trim().replace(/\/+$/, "");
  const token = env.OMB_ANDROID_BRIDGE_TOKEN?.trim();
  if (!url || !token) return null;
  try {
    const parsed = new URL(url);
    if (!["http:", "https:"].includes(parsed.protocol)) return null;
    if (!["127.0.0.1", "localhost", "[::1]"].includes(parsed.hostname)) return null;
  } catch {
    return null;
  }
  return { url, token };
}

export function isAndroidBridgeConfigured(env: NodeJS.ProcessEnv = process.env): boolean {
  return androidBridgeConfig(env) !== null;
}

export async function androidBridgeJson<T = unknown>(
  path: string,
  options: { method?: "GET" | "POST"; body?: unknown; timeoutMs?: number; env?: NodeJS.ProcessEnv } = {},
): Promise<T> {
  const config = androidBridgeConfig(options.env);
  if (!config) throw new Error("Android host bridge is not configured");
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), options.timeoutMs ?? 15_000);
  try {
    const response = await fetch(`${config.url}${path}`, {
      method: options.method ?? (options.body === undefined ? "GET" : "POST"),
      headers: {
        Authorization: `Bearer ${config.token}`,
        ...(options.body === undefined ? {} : { "Content-Type": "application/json" }),
      },
      ...(options.body === undefined ? {} : { body: JSON.stringify(options.body) }),
      signal: controller.signal,
    });
    if (!response.ok) {
      const detail = await response.text().catch(() => "");
      throw new Error(detail.trim() || `Android host bridge HTTP ${response.status}`);
    }
    return (await response.json()) as T;
  } finally {
    clearTimeout(timer);
  }
}

export async function androidBridgeBytes(
  path: string,
  options: { method?: "GET" | "POST"; body?: unknown; timeoutMs?: number; env?: NodeJS.ProcessEnv } = {},
): Promise<Uint8Array> {
  const config = androidBridgeConfig(options.env);
  if (!config) throw new Error("Android host bridge is not configured");
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), options.timeoutMs ?? 30_000);
  try {
    const response = await fetch(`${config.url}${path}`, {
      method: options.method ?? (options.body === undefined ? "GET" : "POST"),
      headers: {
        Authorization: `Bearer ${config.token}`,
        ...(options.body === undefined ? {} : { "Content-Type": "application/json" }),
      },
      ...(options.body === undefined ? {} : { body: JSON.stringify(options.body) }),
      signal: controller.signal,
    });
    if (!response.ok) {
      const detail = await response.text().catch(() => "");
      throw new Error(detail.trim() || `Android host bridge HTTP ${response.status}`);
    }
    return new Uint8Array(await response.arrayBuffer());
  } finally {
    clearTimeout(timer);
  }
}

export async function androidSystemVoices(env: NodeJS.ProcessEnv = process.env): Promise<AndroidSystemVoice[]> {
  try {
    const data = await androidBridgeJson<{ voices?: unknown[] }>("/tts/voices", { env, timeoutMs: 8_000 });
    if (!Array.isArray(data.voices)) return [];
    return data.voices.flatMap((entry) => {
      if (!entry || typeof entry !== "object") return [];
      const row = entry as Record<string, unknown>;
      const id = typeof row.id === "string" ? row.id.trim() : "";
      if (!id) return [];
      const label = typeof row.label === "string" && row.label.trim() ? row.label.trim() : id;
      const description = typeof row.description === "string" && row.description.trim() ? row.description.trim() : undefined;
      return [{ id, label, ...(description ? { description } : {}) }];
    });
  } catch {
    return [];
  }
}

export async function androidSpeakWav(
  text: string,
  voiceId: string | undefined,
  env: NodeJS.ProcessEnv = process.env,
): Promise<Uint8Array> {
  return androidBridgeBytes("/tts/speak", {
    method: "POST",
    body: { text, ...(voiceId?.trim() ? { voice: voiceId.trim() } : {}) },
    timeoutMs: 30_000,
    env,
  });
}

export async function androidBridgeStatus(env: NodeJS.ProcessEnv = process.env): Promise<AndroidHostStatus | null> {
  try {
    return await androidBridgeJson<AndroidHostStatus>("/status", { env, timeoutMs: 5_000 });
  } catch {
    return null;
  }
}
