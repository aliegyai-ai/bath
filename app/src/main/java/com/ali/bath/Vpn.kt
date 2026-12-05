package com.ali.bath

import android.content.Context
import android.os.Build
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

sealed interface VpnState {
    data object Off : VpnState
    data object Connecting : VpnState
    data object On : VpnState
    data class Failed(val reason: String) : VpnState
}

/**
 * A WireGuard VPN that carries ONLY this app's traffic (browser, torrents, subtitles).
 * By default it uses a free Cloudflare WARP account the app creates for itself;
 * a WireGuard config from any provider can be pasted in Settings instead.
 */
object Vpn {
    val state = MutableStateFlow<VpnState>(VpnState.Off)
    @Volatile var activityAlive = false

    private var backend: GoBackend? = null
    private val tunnel = object : Tunnel {
        override fun getName() = "bath"
        override fun onStateChange(newState: Tunnel.State) {
            // "On" is only set after a real handshake; here we just notice it going down.
            if (newState == Tunnel.State.DOWN && state.value == VpnState.On) state.value = VpnState.Off
        }
    }

    /** Emulators (used for automatic tests) don't get the automatic VPN. */
    val isEmulator: Boolean
        get() = Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emu") ||
            Build.MODEL.contains("sdk_gphone") || Build.HARDWARE.contains("ranchu")

    /** Which endpoint/port worked, or why it failed — shown in Settings. */
    val info = MutableStateFlow("")

    // WARP answers on several ports; some networks block 2408, so we try others.
    private val WARP_PORTS = listOf(2408, 500, 1701, 4500, 854, 894)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdog: Job? = null

    suspend fun up(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (state.value == VpnState.On) return@withContext true
        if (state.value == VpnState.Connecting) { awaitDone(); return@withContext state.value == VpnState.On }
        state.value = VpnState.Connecting
        try {
            val b = backend ?: GoBackend(context.applicationContext).also { backend = it }
            val custom = Settings.wgConfig(context)
            val base = onlyThisApp(if (custom.isNotBlank()) custom else warpConfig(context), context.packageName)
            val candidates: List<Pair<String, String>> = if (custom.isNotBlank()) listOf("إعداداتك" to base) else {
                val saved = Settings.warpPort(context)
                (listOfNotNull(saved.takeIf { it > 0 }) + WARP_PORTS).distinct().map { port ->
                    "بورت $port" to base.replace(Regex("""(?im)^(\s*Endpoint\s*=\s*[^:\s]+):\d+"""), "$1:$port")
                }
            }
            for ((label, text) in candidates) {
                info.value = "بيجرّب $label…"
                val cfg = Config.parse(BufferedReader(StringReader(text)))
                b.setState(tunnel, Tunnel.State.UP, cfg)
                if (waitForHandshake(b, 5_000)) {
                    if (custom.isBlank()) label.removePrefix("بورت ").toIntOrNull()?.let { Settings.setWarpPort(context, it) }
                    info.value = "متصل (${if (custom.isBlank()) "WARP — $label" else label})"
                    state.value = VpnState.On
                    startWatchdog(context)
                    return@withContext true
                }
            }
            // Nothing answered: never leave the app without internet.
            runCatching { b.setState(tunnel, Tunnel.State.DOWN, null) }
            val why = "الـ VPN مش متاح على الشبكة دي — التطبيق شغال من غيره"
            info.value = why
            state.value = VpnState.Failed(why)
            false
        } catch (e: Exception) {
            runCatching { backend?.setState(tunnel, Tunnel.State.DOWN, null) }
            info.value = e.message ?: e.javaClass.simpleName
            state.value = VpnState.Failed(e.message ?: e.javaClass.simpleName)
            false
        }
    }

    private suspend fun awaitDone() {
        withTimeoutOrNull(40_000) { while (state.value == VpnState.Connecting) delay(200) }
    }

    /** True once the server has really answered (a WireGuard handshake happened). */
    private suspend fun waitForHandshake(b: GoBackend, timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val ok = runCatching {
                val st = b.getStatistics(tunnel)
                st.peers().any { k -> (st.peer(k)?.latestHandshakeEpochMillis() ?: 0L) > 0L }
            }.getOrDefault(false)
            if (ok) return true
            delay(400)
        }
        return false
    }

    /** If the tunnel goes quiet (network changed, port blocked later), reconnect or step aside. */
    private fun startWatchdog(context: Context) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (true) {
                delay(30_000)
                if (state.value != VpnState.On) break
                val b = backend ?: break
                val last = runCatching {
                    val st = b.getStatistics(tunnel)
                    st.peers().maxOfOrNull { k -> st.peer(k)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L
                }.getOrDefault(0L)
                if (last > 0 && System.currentTimeMillis() - last > 200_000) {
                    state.value = VpnState.Off
                    runCatching { b.setState(tunnel, Tunnel.State.DOWN, null) }
                    up(context)
                    break
                }
            }
        }
    }

    fun down() {
        watchdog?.cancel()
        runCatching { backend?.setState(tunnel, Tunnel.State.DOWN, null) }
        info.value = ""
        state.value = VpnState.Off
    }

    /** Called when the app closes or background work ends: stop unless something still needs it. */
    fun downIfIdle() {
        if (!activityAlive && TorrentEngine.background.value.isEmpty() && !Downloads.hasActive()) down()
    }

    /** Waits (a few seconds at most) for a connecting VPN, so torrents don't start outside it. */
    suspend fun awaitReady(context: Context) {
        if (!Settings.vpnAuto(context) || isEmulator) return
        withTimeoutOrNull(40_000) {
            while (state.value == VpnState.Connecting) delay(200)
        }
    }

    /** Makes sure the tunnel only carries this app, whatever config was pasted. */
    private fun onlyThisApp(conf: String, pkg: String): String {
        val lines = conf.lines().filterNot {
            val k = it.substringBefore('=').trim().lowercase()
            k == "includedapplications" || k == "excludedapplications"
        }.toMutableList()
        val i = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        if (i >= 0) lines.add(i + 1, "IncludedApplications = $pkg")
        return lines.joinToString("\n")
    }

    fun resetWarp(context: Context) { Settings.setWarpConfig(context, ""); Settings.setWarpPort(context, 0) }

    /** Registers a free WARP device once and keeps its WireGuard config. */
    private fun warpConfig(context: Context): String {
        Settings.warpConfig(context).takeIf { it.isNotBlank() }?.let { return it }
        val keys = KeyPair()
        val tos = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val body = JSONObject()
            .put("key", keys.publicKey.toBase64())
            .put("install_id", "").put("fcm_token", "")
            .put("tos", tos).put("model", "Android").put("serial_number", "").put("locale", "en_US")
            .toString()
        val c = URL("https://api.cloudflareclient.com/v0a2158/reg").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        c.setRequestProperty("User-Agent", "okhttp/3.12.1")
        c.setRequestProperty("CF-Client-Version", "a-6.10-2158")
        c.outputStream.use { it.write(body.toByteArray()) }
        val res = try {
            if (c.responseCode !in 200..299) throw IllegalStateException("WARP رفض التسجيل (${c.responseCode})")
            JSONObject(c.inputStream.use { String(it.readBytes()) })
        } finally {
            c.disconnect()
        }
        val cfg = res.getJSONObject("config")
        val peer = cfg.getJSONArray("peers").getJSONObject(0)
        val addr = cfg.getJSONObject("interface").getJSONObject("addresses")
        val v4 = peer.optJSONObject("endpoint")?.optString("v4").orEmpty().substringBeforeLast(':').ifBlank { "162.159.192.1" }
        val conf = """
            [Interface]
            PrivateKey = ${keys.privateKey.toBase64()}
            Address = ${addr.getString("v4")}/32, ${addr.getString("v6")}/128
            DNS = 1.1.1.1, 1.0.0.1
            MTU = 1280

            [Peer]
            PublicKey = ${peer.getString("public_key")}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = $v4:2408
            PersistentKeepalive = 25
        """.trimIndent()
        Settings.setWarpConfig(context, conf)
        return conf
    }
}
