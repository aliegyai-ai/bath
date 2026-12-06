package com.ali.bath

import android.content.Context
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * «توفير في المتصفح»: the in-app browser goes through the user's server (port 8093, reachable only
 * inside the VPN), which shrinks images and compresses text before they reach the phone.
 *
 * To shrink HTTPS pages the server re-signs them with its own certificate. Only this browser trusts
 * it, and only pages whose certificate really is signed by that key (checked here, not just by name).
 */
object BrowserSaver {
    const val PORT = 8093

    /** On = the browser is going through the server right now. */
    var active by mutableStateOf(false)
        private set

    private var caKey: PublicKey? = null
    private var appliedHost: String? = null

    private fun host(): String? = Uri.parse(ServerApi.url).host

    fun wanted(c: Context) = Settings.serverOn(c) && Settings.browserSaver(c) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    private suspend fun reachable(h: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { Socket().use { it.connect(InetSocketAddress(h, PORT), 3_000) }; true }.getOrDefault(false)
    }

    /** The server's certificate: from the server (inside the VPN), remembered for next time. */
    private suspend fun loadCa(c: Context): PublicKey? {
        caKey?.let { return it }
        val prefs = c.getSharedPreferences("browser_saver", Context.MODE_PRIVATE)
        var pem = prefs.getString("ca", null)
        if (pem == null) {
            pem = withContext(Dispatchers.IO) {
                runCatching {
                    val u = Uri.parse(ServerApi.url).let { "${it.scheme ?: "http"}://${it.host}:8091/ca" }
                    val conn = URL(u).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5_000; conn.readTimeout = 10_000
                    conn.setRequestProperty("Authorization", ServerApi.authHeader)
                    try { if (conn.responseCode == 200) conn.inputStream.use { String(it.readBytes()) } else null } finally { conn.disconnect() }
                }.getOrNull()
            }
            if (pem != null) prefs.edit().putString("ca", pem).apply()
        }
        caKey = pem?.let { p ->
            runCatching {
                (CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(p.toByteArray())) as X509Certificate).publicKey
            }.getOrNull()
        }
        return caKey
    }

    /** Turns the server route on or off to match the setting and whether the server answers. */
    suspend fun refresh(c: Context) {
        val h = host()
        val on = wanted(c) && h != null && reachable(h) && loadCa(c) != null
        withContext(Dispatchers.Main) {
            if (on && appliedHost != h) {
                ProxyController.getInstance().setProxyOverride(
                    ProxyConfig.Builder().addProxyRule("http://$h:$PORT").addDirect().build(),
                    { it.run() }, {},
                )
                appliedHost = h
            } else if (!on && appliedHost != null) {
                ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
                appliedHost = null
            }
            active = on
        }
    }

    /** The server's certificate changed (e.g. reinstalled): fetch it again. */
    fun forgetCa(c: Context) {
        caKey = null
        c.getSharedPreferences("browser_saver", Context.MODE_PRIVATE).edit().remove("ca").apply()
    }

    /**
     * A page's certificate isn't trusted by the phone. Accept it only if our server signed it
     * (a real signature check against the server's key), and only while going through the server.
     */
    fun trusts(error: SslError?): Boolean {
        val key = caKey ?: return false
        if (!active || error == null || Build.VERSION.SDK_INT < 29) return false
        // Only "unknown issuer": a wrong name or a bad date is never accepted.
        if (!error.hasError(SslError.SSL_UNTRUSTED)) return false
        if (error.hasError(SslError.SSL_IDMISMATCH) || error.hasError(SslError.SSL_EXPIRED) ||
            error.hasError(SslError.SSL_NOTYETVALID) || error.hasError(SslError.SSL_DATE_INVALID)) return false
        val cert = error.certificate?.x509Certificate ?: return false
        return runCatching { cert.verify(key); cert.checkValidity(); true }.getOrDefault(false)
    }

    /** Today's numbers from the server: (bytes the sites sent, bytes that reached the phone). */
    suspend fun todayStats(): Pair<Long, Long>? = withContext(Dispatchers.IO) {
        runCatching {
            val u = Uri.parse(ServerApi.url).let { "${it.scheme ?: "http"}://${it.host}:8091/pstats" }
            val conn = URL(u).openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000; conn.readTimeout = 8_000
            conn.setRequestProperty("Authorization", ServerApi.authHeader)
            try {
                val o = JSONObject(conn.inputStream.use { String(it.readBytes()) })
                o.optLong("in") to o.optLong("out")
            } finally { conn.disconnect() }
        }.getOrNull()
    }
}
