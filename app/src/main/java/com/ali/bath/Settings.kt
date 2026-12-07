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
    /** TMDB key for «بحث ذكي» (movie names in Arabic or English → the exact film). */
    fun tmdbKey(c: Context): String = prefs(c).getString("tmdb_key", "").orEmpty()
    fun setTmdbKey(c: Context, key: String) = prefs(c).edit().putString("tmdb_key", key.trim()).apply()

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
    /** Pick the Arabic audio track by itself when a video has one (dubbed copies). */
    fun arabicAudio(c: Context): Boolean = prefs(c).getBoolean("arabic_audio", true)
    fun setArabicAudio(c: Context, v: Boolean) = prefs(c).edit().putBoolean("arabic_audio", v).apply()

    /** Torrents nobody shares (the server found nothing): hidden from search for good. */
    fun dead(c: Context): Set<String> = prefs(c).getStringSet("dead_torrents", emptySet())!!
    fun addDead(c: Context, key: String) {
        val s = dead(c).toMutableSet(); s += key
        prefs(c).edit().putStringSet("dead_torrents", if (s.size > 3000) s.drop(s.size - 3000).toSet() else s).apply()
    }

    fun tgNotify(c: Context): Boolean = prefs(c).getBoolean("tg_notify", true)
    fun setTgNotify(c: Context, v: Boolean) = prefs(c).edit().putBoolean("tg_notify", v).apply()

    fun resume(c: Context): Boolean = prefs(c).getBoolean("resume", true)
    fun setResume(c: Context, v: Boolean) = prefs(c).edit().putBoolean("resume", v).apply()

    // Downloads
    /** KB/s, 0 = no limit. */
    fun rateLimitKb(c: Context): Int = prefs(c).getInt("rate_kb", 0)
    fun setRateLimitKb(c: Context, v: Int) = prefs(c).edit().putInt("rate_kb", v).apply()
    fun wifiOnly(c: Context): Boolean = prefs(c).getBoolean("wifi_only", false)
    fun setWifiOnly(c: Context, v: Boolean) = prefs(c).edit().putBoolean("wifi_only", v).apply()

    // Own TorrServer
    fun serverOn(c: Context): Boolean = prefs(c).getBoolean("server_on", false)
    fun setServerOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("server_on", v).apply()

    /** «توفير الباقة» when streaming from the server: "orig", "480" or "360". */
    /** «توفير في المتصفح»: the in-app browser goes through the server, which shrinks pages. */
    fun browserSaver(c: Context): Boolean = prefs(c).getBoolean("browser_saver", true)
    fun setBrowserSaver(c: Context, v: Boolean) = prefs(c).edit().putBoolean("browser_saver", v).apply()

    fun saverProfile(c: Context): String = prefs(c).getString("saver", "480")!!
    fun setSaverProfile(c: Context, v: String) = prefs(c).edit().putString("saver", v).apply()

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
