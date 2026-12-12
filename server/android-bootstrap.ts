import dns from "node:dns";
import { existsSync } from "node:fs";
import { join } from "node:path";

let bootstrapped = false;

export function androidShellExecutable(platform: NodeJS.Platform = process.platform): string {
  return platform === "android" ? "/system/bin/sh" : "/bin/sh";
}

export function parseAndroidDnsServers(raw: string | undefined): string[] {
  if (!raw) return [];
  return raw
    .split(/[\s,;]+/)
    .map((entry) => entry.trim())
    .filter((entry) => /^[0-9a-fA-F:.]+$/.test(entry));
}

export function initAndroidBootstrap(env: NodeJS.ProcessEnv = process.env, platform: NodeJS.Platform = process.platform): void {
  if (bootstrapped) return;
  bootstrapped = true;
  if (platform !== "android") return;

  const servers = parseAndroidDnsServers(env.OMB_ANDROID_DNS_SERVERS);
  if (servers.length > 0) {
    try {
      dns.setServers(servers);
    } catch {
    }
  } else if (!existsSync("/etc/resolv.conf")) {
    try {
      const current = dns.getServers();
      if (current.length === 0 || current.every((server) => server === "127.0.0.1" || server === "::1")) {
        dns.setServers(["8.8.8.8", "1.1.1.1"]);
      }
    } catch {
    }
  }

  if (!env.SHELL) {
    env.SHELL = androidShellExecutable(platform);
  }
  if (!env.TMPDIR && env.HOME) {
    env.TMPDIR = join(env.HOME, ".cache", "tmp");
  }
}

initAndroidBootstrap();
