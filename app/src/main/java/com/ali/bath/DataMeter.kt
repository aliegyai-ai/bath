package com.ali.bath

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Counts what the app pulls from the user's server (playback + saving), per month. */
object DataMeter {
    private var prefs: SharedPreferences? = null
    private val pending = AtomicLong(0)

    /** Bytes since the app started; screens subtract a starting value to get "this video". */
    val total = MutableStateFlow(0L)

    fun init(c: Context) {
        if (prefs == null) prefs = c.applicationContext.getSharedPreferences("meter", Context.MODE_PRIVATE)
    }

    private fun monthKey(monthsAgo: Int = 0): String {
        val cal = Calendar.getInstance().apply { add(Calendar.MONTH, -monthsAgo) }
        return String.format(Locale.US, "m:%04d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    }

    fun add(n: Long) {
        if (n <= 0) return
        total.update { it + n }
        if (pending.addAndGet(n) > 1_000_000) flush()
    }

    @Synchronized
    fun flush() {
        val p = prefs ?: return
        val n = pending.getAndSet(0)
        if (n <= 0) return
        val k = monthKey()
        p.edit().putLong(k, p.getLong(k, 0) + n).apply()
    }

    /** Total for this month (0) or an earlier one. */
    fun month(monthsAgo: Int = 0): Long {
        flush()
        return prefs?.getLong(monthKey(monthsAgo), 0) ?: 0
    }

    fun reset() {
        pending.set(0)
        prefs?.edit()?.clear()?.apply()
    }
}
