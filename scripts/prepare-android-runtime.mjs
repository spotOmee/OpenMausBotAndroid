// Stages the Android runtime assets (dist/, dist-server/, skills/, minimal server node_modules,
// CA certificates) and patched Android Bionic Node.js 24.23.0 + PRoot + resvg binaries into
// android/app/src/main/jniLibs/<abi>/ and android/app/src/main/assets/omb-runtime/.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { copyFileSync, cpSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, readlinkSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { gunzipSync } from "node:zlib";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const ANDROID_MAIN = join(ROOT, "android", "app", "src", "main");
const ASSETS_RUNTIME = join(ANDROID_MAIN, "assets", "omb-runtime");
const JNILIBS = join(ANDROID_MAIN, "jniLibs");
const TERMUX_MIRRORS = [
  "https://packages-cf.termux.dev/apt/termux-main",
  "https://packages.termux.dev/apt/termux-main",
  "https://grimler.se/termux/termux-main",
];
const TERMUX_PACKAGES = [
  "nodejs-lts",
  "libc++",
  "openssl",
  "c-ares",
  "libicu",
  "libsqlite",
  "zlib",
  "proot",
  "libtalloc",
  "libandroid-shmem",
  "ca-certificates",
];
const SYSTEM_LIBS = new Set(["libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"]);
const ABIS = [
  { abi: "arm64-v8a", termuxArch: "aarch64", resvgPkg: "@resvg/resvg-js-android-arm64", resvgFile: "resvgjs.android-arm64.node" },
  { abi: "x86_64", termuxArch: "x86_64", resvgPkg: null, resvgFile: null },
];

const skipBuild = process.argv.includes("--skip-build");
const skipNative = process.argv.includes("--skip-native");

function run(command, args, cwd = ROOT) {
  execFileSync(command, args, { cwd, stdio: "inherit" });
}

function capture(command, args, cwd = ROOT) {
  return execFileSync(command, args, { cwd, encoding: "utf8" });
}

function parsePackagesIndex(text) {
  const map = new Map();
  for (const block of text.split("\n\n")) {
    let pkg = null;
    let filename = null;
    let version = null;
    let sha256 = null;
    for (const line of block.split("\n")) {
      if (line.startsWith("Package: ")) pkg = line.slice(9).trim();
      else if (line.startsWith("Filename: ")) filename = line.slice(10).trim();
      else if (line.startsWith("Version: ")) version = line.slice(9).trim();
      else if (line.startsWith("SHA256: ")) sha256 = line.slice(8).trim();
    }
    if (pkg && filename) map.set(pkg, { pkg, filename, version, sha256 });
  }
  return map;
}

async function fetchBuffer(relPath) {
  let lastError;
  for (const base of TERMUX_MIRRORS) {
    const url = `${base}/${relPath}`;
    try {
      const res = await fetch(url, { signal: AbortSignal.timeout(45_000) });
      if (!res.ok) throw new Error(`Download failed (${res.status}): ${url}`);
      return Buffer.from(await res.arrayBuffer());
    } catch (error) {
      lastError = error;
    }
  }
  throw lastError ?? new Error(`All Termux mirrors failed for ${relPath}`);
}

function copyDereferencedFile(src, dest) {
  let current = src;
  const seen = new Set();
  while (lstatSync(current).isSymbolicLink()) {
    if (seen.has(current)) throw new Error(`Symlink loop: ${src}`);
    seen.add(current);
    const target = readlinkSync(current);
    current = isAbsolute(target) ? target : resolve(dirname(current), target);
  }
  copyFileSync(current, dest);
}

function readNeeded(elfPath) {
  const out = capture("readelf", ["-d", elfPath]);
  const needed = [];
  for (const line of out.split("\n")) {
    const match = /\(NEEDED\)\s+Shared library: \[([^\]]+)\]/.exec(line);
    if (match) needed.push(match[1]);
  }
  return needed;
}

function safeLibName(soname) {
  // Collapse versioned sonames (libssl.so.3 -> libomb_ssl.so) so Android PackageManager extracts them
  // and Bionic never shadows them with /system/lib64/*.
  if (soname === "libc++_shared.so") return "libomb_cpp.so";
  const base = soname.replace(/\.so(?:\.[0-9]+)*$/, "");
  const clean = base.startsWith("lib") ? base.slice(3) : base;
  return `libomb_${clean.replace(/[^A-Za-z0-9_]/g, "_")}.so`;
}

function pruneNonAndroidBinaries(dir) {
  if (!existsSync(dir)) return;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    const lower = entry.name.toLowerCase();
    if (entry.isDirectory()) {
      if (/(?:darwin|win32|windows|linux-x64|linux-arm64|ia32)/.test(lower) && !lower.includes("android")) {
        rmSync(full, { recursive: true, force: true });
      } else {
        pruneNonAndroidBinaries(full);
      }
    } else if (/\.(?:exe|dll|dylib)$/.test(lower) || (lower.endsWith(".node") && !lower.includes("android"))) {
      rmSync(full, { force: true });
    }
  }
}

function findExtractedLibs(libDir) {
  const byName = new Map();
  if (!existsSync(libDir)) return byName;
  const entries = readdirSync(libDir, { withFileTypes: true });
  for (const entry of entries) {
    const full = join(libDir, entry.name);
    if (entry.isFile() || entry.isSymbolicLink()) {
      byName.set(entry.name, full);
    }
  }
  return byName;
}

async function stageTermuxAbi({ abi, termuxArch, resvgPkg, resvgFile }, workDir) {
  const indexGz = await fetchBuffer(`dists/stable/main/binary-${termuxArch}/Packages.gz`);
  const index = parsePackagesIndex(gunzipSync(indexGz).toString("utf8"));
  const extractDir = join(workDir, `extract-${abi}`);
  mkdirSync(extractDir, { recursive: true });

  for (const pkgName of TERMUX_PACKAGES) {
    const info = index.get(pkgName);
    if (!info) throw new Error(`Missing Termux package ${pkgName} for ${termuxArch}`);
    const debBytes = await fetchBuffer(info.filename);
    if (info.sha256) {
      const actual = createHash("sha256").update(debBytes).digest("hex");
      if (actual !== info.sha256) throw new Error(`SHA-256 mismatch for ${pkgName} (${termuxArch})`);
    }
    const debPath = join(workDir, `${pkgName}-${abi}.deb`);
    writeFileSync(debPath, debBytes);
    run("dpkg-deb", ["-x", debPath, extractDir]);
  }

  const prefix = join(extractDir, "data", "data", "com.termux", "files", "usr");
  const binDir = join(prefix, "bin");
  const libDir = join(prefix, "lib");
  const libexecDir = join(prefix, "libexec");
  const tlsCert = join(prefix, "etc", "tls", "cert.pem");
  if (existsSync(tlsCert) && !existsSync(join(ASSETS_RUNTIME, "tls", "ca-bundle.crt"))) {
    mkdirSync(join(ASSETS_RUNTIME, "tls"), { recursive: true });
    cpSync(tlsCert, join(ASSETS_RUNTIME, "tls", "ca-bundle.crt"));
  }

  const abiOut = join(JNILIBS, abi);
  mkdirSync(abiOut, { recursive: true });
  const availableLibs = findExtractedLibs(libDir);

  const nodeSrc = join(binDir, "node");
  const prootSrc = join(binDir, "proot");
  const loaderSrc = join(libexecDir, "proot", "loader");

  // BFS closure of DT_NEEDED starting from node and proot
  const queue = [];
  const visitedLibs = new Map(); // soname -> renamed filename
  for (const rootBin of [nodeSrc, prootSrc]) {
    if (!existsSync(rootBin)) throw new Error(`Missing extracted binary: ${rootBin}`);
    for (const dep of readNeeded(rootBin)) {
      if (!SYSTEM_LIBS.has(dep) && !visitedLibs.has(dep)) {
        visitedLibs.set(dep, safeLibName(dep));
        queue.push(dep);
      }
    }
  }

  while (queue.length > 0) {
    const dep = queue.shift();
    const src = availableLibs.get(dep);
    if (!src) throw new Error(`Missing Termux shared library ${dep} for ${abi}`);
    const dest = join(abiOut, visitedLibs.get(dep));
    copyDereferencedFile(src, dest);
    for (const childDep of readNeeded(dest)) {
      if (!SYSTEM_LIBS.has(childDep) && !visitedLibs.has(childDep)) {
        visitedLibs.set(childDep, safeLibName(childDep));
        queue.push(childDep);
      }
    }
  }

  const patchBinary = (filePath, ownSoname = null) => {
    const deps = readNeeded(filePath);
    const args = ["--set-rpath", "$ORIGIN"];
    if (ownSoname) args.push("--set-soname", ownSoname);
    for (const dep of deps) {
      const mapped = visitedLibs.get(dep);
      if (mapped && mapped !== dep) {
        args.push("--replace-needed", dep, mapped);
      }
    }
    args.push(filePath);
    run("patchelf", args);
  };

  for (const newName of visitedLibs.values()) {
    patchBinary(join(abiOut, newName), newName);
  }

  const nodeOut = join(abiOut, "libomb_node.so");
  copyDereferencedFile(nodeSrc, nodeOut);
  patchBinary(nodeOut);

  const prootOut = join(abiOut, "libomb_proot.so");
  copyDereferencedFile(prootSrc, prootOut);
  patchBinary(prootOut);

  if (existsSync(loaderSrc)) {
    const loaderOut = join(abiOut, "libomb_proot_loader.so");
    copyDereferencedFile(loaderSrc, loaderOut);
  }

  if (resvgPkg && resvgFile) {
    const resvgWork = join(workDir, `resvg-${abi}`);
    mkdirSync(resvgWork, { recursive: true });
    const rootPkg = JSON.parse(readFileSync(join(ROOT, "package.json"), "utf8"));
    const resvgVersion = rootPkg.dependencies["@resvg/resvg-js"] || "2.6.2";
    run("npm", ["pack", `${resvgPkg}@${resvgVersion}`], resvgWork);
    const tgz = readdirSync(resvgWork).find((f) => f.endsWith(".tgz"));
    if (tgz) {
      run("tar", ["-xzf", tgz], resvgWork);
      const nodeFile = join(resvgWork, "package", resvgFile);
      if (existsSync(nodeFile)) {
        const resvgOut = join(abiOut, "libomb_resvg.so");
        cpSync(nodeFile, resvgOut);
        patchBinary(resvgOut, "libomb_resvg.so");
      }
    }
  }

  const nodeInfo = index.get("nodejs-lts");
  return { abi, nodeVersion: nodeInfo?.version ?? "24.23.0", prootAvailable: existsSync(prootOut), resvgAvailable: existsSync(join(abiOut, "libomb_resvg.so")) };
}

async function main() {
  if (!skipBuild) {
    run("pnpm", ["build"]);
    run("pnpm", ["build:server"]);
  }

  rmSync(ASSETS_RUNTIME, { recursive: true, force: true });
  mkdirSync(ASSETS_RUNTIME, { recursive: true });
  cpSync(join(ROOT, "dist"), join(ASSETS_RUNTIME, "dist"), { recursive: true });
  cpSync(join(ROOT, "dist-server"), join(ASSETS_RUNTIME, "dist-server"), { recursive: true });
  if (existsSync(join(ROOT, "skills"))) {
    cpSync(join(ROOT, "skills"), join(ASSETS_RUNTIME, "skills"), { recursive: true });
  }

  // Stage external runtime node_modules required by dist-server (excluding desktop native binaries)
  const rootPkg = JSON.parse(readFileSync(join(ROOT, "package.json"), "utf8"));
  const depsWork = mkdtempSync(join(tmpdir(), "omb-android-deps-"));
  try {
    writeFileSync(join(depsWork, "package.json"), JSON.stringify({
      name: "omb-android-runtime-deps",
      private: true,
      dependencies: {
        "@1password/sdk": rootPkg.dependencies["@1password/sdk"],
        "@anthropic-ai/claude-agent-sdk": rootPkg.dependencies["@anthropic-ai/claude-agent-sdk"],
        "@cursor/sdk": rootPkg.dependencies["@cursor/sdk"],
      },
    }, null, 2));
    run("npm", ["install", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund"], depsWork);
    cpSync(join(depsWork, "node_modules"), join(ASSETS_RUNTIME, "node_modules"), { recursive: true });
    pruneNonAndroidBinaries(join(ASSETS_RUNTIME, "node_modules"));
  } finally {
    rmSync(depsWork, { recursive: true, force: true });
  }

  const abiSummary = [];
  if (!skipNative) {
    rmSync(JNILIBS, { recursive: true, force: true });
    mkdirSync(JNILIBS, { recursive: true });
    const nativeWork = mkdtempSync(join(tmpdir(), "omb-android-native-"));
    try {
      for (const target of ABIS) {
        abiSummary.push(await stageTermuxAbi(target, nativeWork));
      }
    } finally {
      rmSync(nativeWork, { recursive: true, force: true });
    }
  }

  const manifest = {
    appVersion: rootPkg.version,
    builtAt: new Date().toISOString(),
    abis: abiSummary,
  };
  writeFileSync(join(ASSETS_RUNTIME, "runtime-manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
  console.log("Staged Android runtime:", JSON.stringify(manifest));
}

await main();
