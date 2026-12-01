package io.github.ccch1mneyyy.dsh_app.companion

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.time.LocalDate

/**
 * Calendar-day counters and a package's last observed system post time bound replay across process death.
 *
 * Counters are summed in memory and written at most every [FLUSH_MS]: a download's progress
 * notification can post every second and each write rewrites the whole file. A process death
 * loses at most the last [FLUSH_MS] of counts and the newest replay bound, never an older day.
 * Main thread, like its only owner.
 */
internal class NoticeStatistics(context: Context) {
    private val prefs = context.getSharedPreferences("companion_notice_counts", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, Int>()
    /** Newest post time per `last` key not yet written; the replay bound reads the newer of the two. */
    private val pendingLast = HashMap<String, Long>()
    private var scheduled = false
    private val flushTask = Runnable { scheduled = false; write() }
    private var lastPruned: Long? = null
    private val previousProcess = prefs.all.filterKeys { "/last/" in it }.mapValues { it.value as Long }.toMutableMap()

    private fun today(): Long {
        val day = LocalDate.now().toEpochDay()
        if (day != lastPruned) {
            val edit = prefs.edit()
            for (key in prefs.all.keys) {
                val entryDay = key.substringBefore('/').toLong()
                if (entryDay !in day - 6..day) {
                    edit.remove(key)
                    previousProcess.remove(key)
                }
            }
            edit.apply()
            lastPruned = day
        }
        return day
    }

    private fun add(key: String, count: Int) {
        if (count <= 0) return
        pending[key] = (pending[key] ?: 0) + count
        if (scheduled) return
        scheduled = true
        handler.postDelayed(flushTask, FLUSH_MS)
    }

    /** Writes what has been counted so far, e.g. when the listener disconnects or the switch goes off. */
    fun flush() {
        handler.removeCallbacks(flushTask)
        scheduled = false
        write()
    }

    private fun write() {
        if (pending.isEmpty() && pendingLast.isEmpty()) return
        val edit = prefs.edit()
        for ((key, count) in pending) edit.putInt(key, prefs.getInt(key, 0) + count)
        for ((key, value) in pendingLast) if (value > prefs.getLong(key, Long.MIN_VALUE)) edit.putLong(key, value)
        pending.clear()
        pendingLast.clear()
        edit.apply()
    }

    fun observed(pkg: String, postedMs: Long, replay: Boolean) {
        val today = today()
        val day = java.time.Instant.ofEpochMilli(postedMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()
        if (day !in today - 6..today) return
        val last = "$day/last/$pkg"
        if (replay && postedMs <= (previousProcess[last] ?: Long.MIN_VALUE)) return
        if (postedMs > maxOf(prefs.getLong(last, Long.MIN_VALUE), pendingLast[last] ?: Long.MIN_VALUE)) {
            pendingLast[last] = postedMs
        }
        add("$day/pkg/$pkg", 1)
    }

    fun record(received: Int = 0, judged: Int = 0, said: Int = 0) {
        val day = today()
        add("$day/received", received)
        add("$day/judged", judged)
        add("$day/said", said)
    }

    fun status(): Map<String, Int> {
        val day = today()
        return listOf("received", "judged", "said").associateWith {
            prefs.getInt("$day/$it", 0) + (pending["$day/$it"] ?: 0)
        }
    }

    fun recent(): Map<String, Int> {
        today()
        val sums = mutableMapOf<String, Int>()
        for ((key, value) in prefs.all) {
            val pkg = key.substringAfter("/pkg/", "")
            if (pkg.isNotEmpty()) sums[pkg] = (sums[pkg] ?: 0) + (value as Int)
        }
        for ((key, count) in pending) {
            val pkg = key.substringAfter("/pkg/", "")
            if (pkg.isNotEmpty()) sums[pkg] = (sums[pkg] ?: 0) + count
        }
        return sums
    }

    fun clearRecent() {
        handler.removeCallbacks(flushTask)
        scheduled = false
        pending.clear()
        pendingLast.clear()
        previousProcess.clear()
        val edit = prefs.edit()
        prefs.all.keys.filter { "/pkg/" in it || "/last/" in it }.forEach { edit.remove(it) }
        edit.apply()
    }

    companion object {
        /** One write per half minute at most: long enough to skip a progress bar's updates. */
        private const val FLUSH_MS = 30_000L
    }
}
