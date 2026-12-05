package com.ali.bath

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** All app settings, stored on the phone only (never in the public code). */
object Settings {
    private lateinit var p: SharedPreferences
    fun init(c: Context) {
        if (!::p.isInitialized) p = c.applicationContext.getSharedPreferences("bath", Context.MODE_PRIVATE)
    }
    private fun prefs(c: Context): SharedPreferences { init(c); return p }

    // Subtitles from the internet
    fun subdlKey(c: Context): String = prefs(c).getString("subdl_key", "").orEmpty()
    fun setSubdlKey(c: Context, key: String) = prefs(c).edit().putString("subdl_key", key.trim()).apply()
    fun osKey(c: Context): String = prefs(c).getString("os_key", "").orEmpty()
    fun setOsKey(c: Context, key: String) = prefs(c).edit().putString("os_key", key.trim()).apply()
    fun autoSubs(c: Context): Boolean = prefs(c).getBoolean("auto_subs", true)
    fun setAutoSubs(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto_subs", on).apply()

    // Subtitle look
    /** "ar", "en" or "off". */
    fun subLang(c: Context): String = prefs(c).getString("sub_lang", "ar")!!
    fun setSubLang(c: Context, v: String) = prefs(c).edit().putString("sub_lang", v).apply()
    fun subScale(c: Context): Float = prefs(c).getFloat("sub_scale", 1f)
    fun setSubScale(c: Context, v: Float) = prefs(c).edit().putFloat("sub_scale", v).apply()
    /** "white" or "yellow". */
    fun subColor(c: Context): String = prefs(c).getString("sub_color", "white")!!
    fun setSubColor(c: Context, v: String) = prefs(c).edit().putString("sub_color", v).apply()
    fun subBackground(c: Context): Boolean = prefs(c).getBoolean("sub_bg", true)
    fun setSubBackground(c: Context, v: Boolean) = prefs(c).edit().putBoolean("sub_bg", v).apply()

    // Playback
    /** "ask", "best" or "smallest" when a torrent has several qualities. */
    fun qualityPref(c: Context): String = prefs(c).getString("quality", "ask")!!
    fun setQualityPref(c: Context, v: String) = prefs(c).edit().putString("quality", v).apply()
    fun smoothDefault(c: Context): Boolean = prefs(c).getBoolean("smooth", false)
    fun setSmoothDefault(c: Context, v: Boolean) = prefs(c).edit().putBoolean("smooth", v).apply()
    fun defaultSpeed(c: Context): Float = prefs(c).getFloat("speed", 1f)
    fun setDefaultSpeed(c: Context, v: Float) = prefs(c).edit().putFloat("speed", v).apply()
    fun resume(c: Context): Boolean = prefs(c).getBoolean("resume", true)
    fun setResume(c: Context, v: Boolean) = prefs(c).edit().putBoolean("resume", v).apply()

    // Downloads
    /** KB/s, 0 = no limit. */
    fun rateLimitKb(c: Context): Int = prefs(c).getInt("rate_kb", 0)
    fun setRateLimitKb(c: Context, v: Int) = prefs(c).edit().putInt("rate_kb", v).apply()
    fun wifiOnly(c: Context): Boolean = prefs(c).getBoolean("wifi_only", false)
    fun setWifiOnly(c: Context, v: Boolean) = prefs(c).edit().putBoolean("wifi_only", v).apply()

    // VPN
    fun vpnAuto(c: Context): Boolean = prefs(c).getBoolean("vpn_auto", true)
    fun setVpnAuto(c: Context, v: Boolean) = prefs(c).edit().putBoolean("vpn_auto", v).apply()
    fun wgConfig(c: Context): String = prefs(c).getString("wg_conf", "").orEmpty()
    fun setWgConfig(c: Context, v: String) = prefs(c).edit().putString("wg_conf", v.trim()).apply()
    fun warpConfig(c: Context): String = prefs(c).getString("warp_conf", "").orEmpty()
    fun setWarpConfig(c: Context, v: String) = prefs(c).edit().putString("warp_conf", v).apply()

    fun warpPort(c: Context): Int = prefs(c).getInt("warp_port", 0)
    fun setWarpPort(c: Context, v: Int) = prefs(c).edit().putInt("warp_port", v).apply()

    // Browser
    fun sitesJson(c: Context): String? = prefs(c).getString("sites", null)
    fun setSitesJson(c: Context, v: String) = prefs(c).edit().putString("sites", v).apply()
    fun desktopMode(c: Context): Boolean = prefs(c).getBoolean("desktop", false)
    fun setDesktopMode(c: Context, v: Boolean) = prefs(c).edit().putBoolean("desktop", v).apply()
    fun stayOnSite(c: Context): Boolean = prefs(c).getBoolean("stay_on_site", true)
    fun setStayOnSite(c: Context, v: Boolean) = prefs(c).edit().putBoolean("stay_on_site", v).apply()

    // Resume positions, keyed by file name + size
    fun position(c: Context, key: String): Long = prefs(c).getLong("pos:$key", 0L)
    fun duration(c: Context, key: String): Long = prefs(c).getLong("dur:$key", 0L)
    fun savePosition(c: Context, key: String, pos: Long, dur: Long) {
        val e = prefs(c).edit()
        // Finished (or nearly)? forget it so it starts from the beginning next time.
        if (dur > 0 && pos > dur - 15_000) e.remove("pos:$key") else e.putLong("pos:$key", pos)
        if (dur > 0) e.putLong("dur:$key", dur)
        e.apply()
    }

    fun isMetered(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}

fun videoKey(name: String, size: Long) = "$name|$size"
