package com.openmausbot.app.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream

data class RuntimeManifest(
    val appVersion: String,
    val builtAt: String,
    val nodeVersion: String,
    val abi: String,
    val prootAvailable: Boolean,
    val resvgAvailable: Boolean,
)

class AndroidRuntimeManager(private val context: Context) {
    val runtimeDir: File = File(context.filesDir, "omb-runtime")
    val homeDir: File = File(context.filesDir, "home")
    val dataDir: File = File(homeDir, ".openmausbot")
    val downloadsDir: File = File(homeDir, "Downloads")
    val sharedInboxDir: File = File(dataDir, "shared-inbox")
    val pointCapturesDir: File = File(dataDir, "point-captures")
    val logsDir: File = File(dataDir, "logs")
    val binDir: File = File(context.filesDir, "bin")
    val tmpDir: File = File(context.cacheDir, "tmp")
    val caCertFile: File = File(runtimeDir, "tls/ca-bundle.crt")
    val nativeLibDir: File = File(context.applicationInfo.nativeLibraryDir)

    val nodeBinary: File get() = File(nativeLibDir, "libomb_node.so")
    val prootBinary: File get() = File(nativeLibDir, "libomb_proot.so")
    val prootLoaderBinary: File get() = File(nativeLibDir, "libomb_proot_loader.so")
    val resvgBinary: File get() = File(nativeLibDir, "libomb_resvg.so")

    fun ensurePrepared(): RuntimeManifest {
        homeDir.mkdirs()
        dataDir.mkdirs()
        downloadsDir.mkdirs()
        sharedInboxDir.mkdirs()
        pointCapturesDir.mkdirs()
        logsDir.mkdirs()
        binDir.mkdirs()
        tmpDir.mkdirs()

        val packagedStamp = runCatching {
            context.assets.open("omb-runtime/runtime-manifest.json").bufferedReader().use { it.readText() }
        }.getOrNull()

        val stampFile = File(runtimeDir, "runtime-manifest.json")
        val needsExtract = !runtimeDir.exists() || !File(runtimeDir, "dist-server/index.js").isFile ||
            (packagedStamp != null && (!stampFile.isFile || stampFile.readText() != packagedStamp))

        if (needsExtract) {
            val staging = File(context.filesDir, "omb-runtime.staging")
            staging.deleteRecursively()
            staging.mkdirs()
            copyAssetDir("omb-runtime", staging)
            if (File(staging, "dist-server/index.js").isFile) {
                runtimeDir.deleteRecursively()
                if (!staging.renameTo(runtimeDir)) {
                    staging.copyRecursively(runtimeDir, overwrite = true)
                    staging.deleteRecursively()
                }
            }
        }

        ensureBinSymlink("node", nodeBinary)
        ensureBinSymlink("proot", prootBinary)

        return currentManifest()
    }

    fun currentManifest(): RuntimeManifest {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val raw = runCatching { File(runtimeDir, "runtime-manifest.json").readText() }
            .recoverCatching { context.assets.open("omb-runtime/runtime-manifest.json").bufferedReader().use { it.readText() } }
            .getOrNull()
        val parsed = parseManifestJson(raw, abi)
        return parsed.copy(
            prootAvailable = parsed.prootAvailable && prootBinary.exists(),
            resvgAvailable = parsed.resvgAvailable && resvgBinary.exists(),
        )
    }

    fun activeDnsServers(): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return defaultDnsServers()
        val active = cm.activeNetwork ?: return defaultDnsServers()
        val props = cm.getLinkProperties(active) ?: return defaultDnsServers()
        val servers = props.dnsServers.mapNotNull { it.hostAddress }.filter { it.isNotBlank() }
        return if (servers.isNotEmpty()) servers else defaultDnsServers()
    }

    fun serverEnvironment(
        port: Int,
        bridgeUrl: String,
        bridgeToken: String,
        manifest: RuntimeManifest,
    ): Map<String, String> = linkedMapOf(
        "LD_LIBRARY_PATH" to nativeLibDir.absolutePath,
        "HOME" to homeDir.absolutePath,
        "OMB_DATA_DIR" to dataDir.absolutePath,
        "TMPDIR" to tmpDir.absolutePath,
        "SHELL" to "/system/bin/sh",
        "OMB_PORT" to port.toString(),
        "OMB_DESKTOP_PARENT" to "1",
        "OMB_RESOURCES_PATH" to runtimeDir.absolutePath,
        "OMB_APP_VERSION" to manifest.appVersion,
        "OMB_ANDROID_BIN_DIR" to binDir.absolutePath,
        "OMB_ANDROID_BRIDGE_URL" to bridgeUrl,
        "OMB_ANDROID_BRIDGE_TOKEN" to bridgeToken,
        "OMB_ANDROID_DNS_SERVERS" to activeDnsServers().joinToString(","),
        "PROOT_NO_SECCOMP" to "1",
    ).apply {
        if (caCertFile.isFile) {
            put("SSL_CERT_FILE", caCertFile.absolutePath)
            put("NODE_EXTRA_CA_CERTS", caCertFile.absolutePath)
        }
        if (resvgBinary.exists()) {
            put("OMB_RESVG_NODE_PATH", resvgBinary.absolutePath)
        }
        if (prootLoaderBinary.exists()) {
            put("PROOT_LOADER", prootLoaderBinary.absolutePath)
        }
    }

    private fun ensureBinSymlink(name: String, target: File) {
        if (!target.exists()) return
        val link = File(binDir, name)
        runCatching {
            if (link.exists()) link.delete()
            Os.symlink(target.absolutePath, link.absolutePath)
        }
    }

    private fun copyAssetDir(assetPath: String, targetDir: File) {
        val entries = context.assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            runCatching {
                context.assets.open(assetPath).use { input ->
                    targetDir.parentFile?.mkdirs()
                    FileOutputStream(targetDir).use { output -> input.copyTo(output) }
                }
            }.onFailure { targetDir.mkdirs() }
            return
        }
        targetDir.mkdirs()
        for (entry in entries) {
            copyAssetDir("$assetPath/$entry", File(targetDir, entry))
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun defaultDnsServers(): List<String> = listOf("8.8.8.8", "1.1.1.1")

        fun parseManifestJson(raw: String?, currentAbi: String): RuntimeManifest {
            if (raw.isNullOrBlank()) {
                return RuntimeManifest(
                    appVersion = "1.0.0",
                    builtAt = "",
                    nodeVersion = "24.23.0",
                    abi = currentAbi,
                    prootAvailable = false,
                    resvgAvailable = false,
                )
            }
            return runCatching {
                val root = json.parseToJsonElement(raw).jsonObject
                val appVersion = root["appVersion"]?.jsonPrimitive?.content ?: "1.0.0"
                val builtAt = root["builtAt"]?.jsonPrimitive?.content ?: ""
                var nodeVer = "24.23.0"
                var hasProot = false
                var hasResvg = false
                val abis = root["abis"] as? kotlinx.serialization.json.JsonArray
                val matched = abis?.firstOrNull {
                    it.jsonObject["abi"]?.jsonPrimitive?.content == currentAbi
                }?.jsonObject ?: abis?.firstOrNull()?.jsonObject
                if (matched != null) {
                    nodeVer = matched["nodeVersion"]?.jsonPrimitive?.content?.substringBefore("-") ?: nodeVer
                    hasProot = matched["prootAvailable"]?.jsonPrimitive?.content == "true"
                    hasResvg = matched["resvgAvailable"]?.jsonPrimitive?.content == "true"
                }
                RuntimeManifest(appVersion, builtAt, nodeVer, currentAbi, hasProot, hasResvg)
            }.getOrElse {
                RuntimeManifest("1.0.0", "", "24.23.0", currentAbi, false, false)
            }
        }
    }
}
