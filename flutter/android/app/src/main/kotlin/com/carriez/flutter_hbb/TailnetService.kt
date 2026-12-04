package com.carriez.flutter_hbb

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the bundled arm64 sing-box binary as a Tailscale endpoint.
 *
 * The binary is installed by Android into nativeLibraryDir (as libsing_box.so)
 * because executing a binary from the app's writable filesDir is blocked on
 * modern Android (EACCES). The endpoint registers this device on the tailnet,
 * exposes a local mixed (SOCKS5/HTTP) inbound for outgoing tailnet connections,
 * and serves the gRPC API that the Tailnet tab reads peer status from.
 */
object TailnetService {
    private const val TAG = "TailnetService"
    private const val LIB_NAME = "libsing_box.so"
    private const val RESTART_DELAY_MS = 10_000L

    @Volatile
    private var process: Process? = null
    @Volatile
    private var currentKey: String? = null
    @Volatile
    private var desiredKey: String? = null
    @Volatile
    private var restartThread: Thread? = null
    @Volatile
    private var mixedPort = 0
    @Volatile
    private var apiPort = 0
    @Volatile
    private var lastError = ""
    private val starting = AtomicBoolean(false)

    fun isSupported(): Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun getLastError(): String = lastError

    fun isRunning(): Boolean = process?.let { p ->
        try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    } ?: false

    fun start(context: Context, authKey: String) {
        if (authKey.isEmpty() || !isSupported()) {
            Log.w(TAG, "start skipped: keyEmpty=${authKey.isEmpty()} supported=${isSupported()}")
            stop()
            return
        }
        if (isRunning() && currentKey == authKey) {
            Log.i(TAG, "sing-box already running with the current key")
            return
        }
        if (!starting.compareAndSet(false, true)) {
            Log.i(TAG, "sing-box start already in progress")
            return
        }
        desiredKey = authKey
        val appContext = context.applicationContext
        Thread {
            try {
                if (isRunning()) {
                    Log.i(TAG, "restarting sing-box with a new key")
                    stop()
                    desiredKey = authKey
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                restartThread?.let { if (it !== Thread.currentThread()) it.interrupt() }
                restartThread = null
                lastError = ""
                val workDir = File(context.filesDir, "tailnet")
                val stateDir = File(workDir, "state")
                if (!stateDir.exists() && !stateDir.mkdirs()) {
                    throw IllegalStateException("Unable to create tailnet state directory")
                }
                val binary = File(context.applicationInfo.nativeLibraryDir, LIB_NAME)
                Log.i(TAG, "binary: ${binary.absolutePath} size=${binary.length()} exec=${binary.canExecute()}")
                if (!binary.isFile || !binary.canExecute()) {
                    throw IllegalStateException(
                        "sing-box binary is missing or not executable at ${binary.absolutePath}"
                    )
                }
                val hostName = hostname(context)
                val proxyPort = freePort()
                var api = freePort()
                while (api == proxyPort) {
                    api = freePort()
                }
                mixedPort = proxyPort
                apiPort = api
                val config = File(workDir, "config.json")
                config.writeText(buildConfig(context, authKey, stateDir, hostName, proxyPort, api))
                Log.i(TAG, "config: ${config.absolutePath} state: ${stateDir.absolutePath} host: $hostName ports: $proxyPort/$api")
                val builder = ProcessBuilder(
                    binary.absolutePath,
                    "run",
                    "-c",
                    config.absolutePath,
                    "-D",
                    workDir.absolutePath
                )
                builder.redirectErrorStream(true)
                val started = builder.start()
                if (desiredKey != authKey) {
                    started.destroy()
                    return@Thread
                }
                process = started
                currentKey = authKey
                Log.i(TAG, "sing-box process started: $started")
                val logFile = File(workDir, "sing-box.log")
                Thread {
                    try {
                        started.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "")
                                logFile.appendText("$clean\n")
                                Log.i(TAG, clean)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Unable to read sing-box log", e)
                    }
                }.start()
                val code = started.waitFor()
                lastError = "sing-box exited with code $code"
                Log.e(TAG, lastError)
                if (process == started) {
                    process = null
                    currentKey = null
                    mixedPort = 0
                    apiPort = 0
                    if (desiredKey == authKey) {
                        scheduleRestart(appContext, authKey)
                    }
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
                Log.e(TAG, "Unable to start sing-box: $lastError", e)
                if (process == null) {
                    mixedPort = 0
                    apiPort = 0
                }
            } finally {
                starting.set(false)
            }
        }.start()
    }

    fun stop() {
        desiredKey = null
        restartThread?.let { if (it !== Thread.currentThread()) it.interrupt() }
        restartThread = null
        process?.let { p ->
            try {
                p.exitValue()
            } catch (_: IllegalThreadStateException) {
                Log.i(TAG, "stopping sing-box")
                p.destroy()
            }
        }
        process = null
        currentKey = null
        mixedPort = 0
        apiPort = 0
        lastError = ""
    }

    fun getMixedPort(): Int = mixedPort

    fun getApiPort(): Int = apiPort

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun scheduleRestart(context: Context, key: String) {
        restartThread?.let { if (it !== Thread.currentThread()) it.interrupt() }
        val thread = Thread {
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            if (desiredKey == key) {
                Log.i(TAG, "restarting sing-box after unexpected exit")
                start(context, key)
            }
        }
        restartThread = thread
        thread.start()
    }

    private fun hostname(context: Context): String {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, "device_name")
        }.getOrNull() ?: Build.MODEL
        val clean = raw.trim().replace(Regex("[^A-Za-z0-9-]"), "-").take(32).trim('-')
        return "rustdesk-${clean.ifEmpty { "android" }}"
    }

    private fun systemDnsServers(context: Context): List<String> {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return emptyList()
        val servers = manager.allNetworks
            .mapNotNull { manager.getLinkProperties(it) }
            .flatMap { it.dnsServers }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && !it.startsWith("127.") }
            .distinct()
        val resolved = servers.ifEmpty { listOf("223.5.5.5") }
        Log.i(TAG, "system dns: $resolved")
        return resolved
    }

    private fun buildConfig(
        context: Context,
        authKey: String,
        stateDir: File,
        hostname: String,
        proxyPort: Int,
        apiPort: Int,
    ): String {
        val endpoint = JSONObject().apply {
            put("type", "tailscale")
            put("tag", "tailscale")
            put("auth_key", authKey)
            put("hostname", hostname)
            put("state_directory", stateDir.absolutePath)
            put("accept_routes", false)
            put("system_interface", false)
            put("domain_resolver", "tailscale-hosts")
        }
        val mixedInbound = JSONObject().apply {
            put("type", "mixed")
            put("tag", "mixed-in")
            put("listen", "127.0.0.1")
            put("listen_port", proxyPort)
        }
        val directOutbound = JSONObject().apply {
            put("type", "direct")
            put("tag", "direct")
        }
        val route = JSONObject().apply {
            put("final", "direct")
            put(
                "rules",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("action", "route")
                        put("inbound", "mixed-in")
                        put("ip_cidr", JSONArray().put("fd7a:115c:a1e0::/48"))
                        put("outbound", "tailscale")
                    })
                }
            )
        }
        val apiService = JSONObject().apply {
            put("type", "api")
            put("listen", "127.0.0.1")
            put("listen_port", apiPort)
            put("dashboard", JSONObject().apply { put("enabled", false) })
        }
        // An app UID cannot reach the netd resolver at 127.0.0.1:53, which is
        // what /etc/resolv.conf points to. Use the system DNS reported by
        // ConnectivityManager. The tailscale endpoint resolves the control
        // plane through its own tagged hosts server so the dialer always has a
        // single resolver even when more than one DNS transport exists.
        val dns = JSONObject().apply {
            put(
                "servers",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "hosts")
                        put("tag", "tailscale-hosts")
                        put("predefined", JSONObject().apply {
                            put("controlplane.tailscale.com", JSONArray().apply {
                                listOf(
                                    "192.200.0.101",
                                    "192.200.0.252",
                                    "192.200.0.114",
                                    "192.200.0.103",
                                    "192.200.0.106",
                                    "192.200.0.111",
                                    "192.200.0.110",
                                    "192.200.0.107",
                                    "192.200.0.105",
                                    "2606:b740:49::113",
                                    "2606:b740:49::101",
                                    "2606:b740:49::109",
                                    "2606:b740:49::102",
                                    "2606:b740:49::115",
                                    "2606:b740:49::111",
                                    "2606:b740:49::107",
                                    "2606:b740:49::103",
                                ).forEach { put(it) }
                            })
                        })
                    })
                    systemDnsServers(context).take(1).forEach { server ->
                        put(JSONObject().apply {
                            put("type", "udp")
                            put("server", server)
                        })
                    }
                },
            )
        }
        return JSONObject().apply {
            put("dns", dns)
            put("endpoints", JSONArray().put(endpoint))
            put("inbounds", JSONArray().put(mixedInbound))
            put("outbounds", JSONArray().put(directOutbound))
            put("route", route)
            put("services", JSONArray().put(apiService))
        }.toString(2)
    }
}
