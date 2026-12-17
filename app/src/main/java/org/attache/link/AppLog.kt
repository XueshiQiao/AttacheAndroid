/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.attache.link

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One line of the app's log. [seq] counts up from 1 for the life of the process. */
data class LogEntry(val seq: Long, val t: Long, val level: Char, val tag: String, val msg: String)

/**
 * The app's recent log, kept in memory so each host's second connection
 * (`DeviceLink`) can send what it has not sent yet, including what happened
 * before that connection was up.
 *
 * Two sources. The app's own Timber lines come straight in ([AppLogTree],
 * [addOwn]): on the owner's vivo phone (2026-12-17, b152) logcat gave this
 * process only the system's lines from its first 0.2 s and none of the
 * app's own, as some phone makers' systems drop an ordinary app's log
 * lines, and a build without Timber's debug tree writes none to logcat
 * anyway. The process's own `logcat` (an app may read its own lines
 * without a permission) brings the rest where the system lets it: the
 * framework's warnings about this process, a crash's stack trace
 * ([addFromLogcat], which skips a line the app already put in itself).
 */
class AppLog(private val capacity: Int = 5000, private val perSecond: Int = 50, private val burst: Int = 500) : PostSource {
    override val kind = "log"

    private val entries = ArrayDeque<LogEntry>()
    private var nextSeq = 1L
    private val _latest = MutableStateFlow(0L)

    /** The [LogEntry.seq] of the newest line; 0 before the first. */
    override val latest: StateFlow<Long> = _latest.asStateFlow()

    /**
     * Only warnings and errors go to a host by themselves (the owner, 2026-12-17:
     * what helps judge and diagnose, not every line); the rest stays here
     * for `attache-host device call logs`.
     */
    override fun batch(after: Long): Pair<Long, org.json.JSONObject?>? {
        val entries = since(after, POST_LINES)
        if (entries.isEmpty()) return null
        val lines = org.json.JSONArray()
        var bytes = 0
        var last = after
        for (e in entries) {
            last = e.seq
            if (e.level !in SENT_LEVELS) continue
            val msg = if (e.msg.length > MAX_MESSAGE) e.msg.take(MAX_MESSAGE) + "…" else e.msg
            lines.put(org.json.JSONObject().put("t", e.t).put("l", e.level.toString()).put("tag", e.tag).put("msg", msg))
            bytes += msg.length + e.tag.length + 40
            if (bytes >= POST_BYTES) break
        }
        return last to if (lines.length() == 0) null else org.json.JSONObject().put("lines", lines)
    }

    /** The newest [n] lines as text, oldest first, at [minLevel] or above. */
    fun text(n: Int, minLevel: Char = 'V'): String {
        val rank = "VDIWEF"
        val floor = rank.indexOf(minLevel).coerceAtLeast(0)
        val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        val kept = synchronized(entries) { entries.filter { rank.indexOf(it.level) < 0 || rank.indexOf(it.level) >= floor }.takeLast(n) }
        return kept.joinToString("") { "${fmt.format(java.util.Date(it.t))} ${it.level} ${it.tag}: ${it.msg}\n" }
    }

    /** Lines the app put in itself, by tag and line, until logcat brings
     * each back once (or it falls out, oldest first). */
    private val own = LinkedHashMap<String, Int>()

    fun addOwn(t: Long, level: Char, tag: String, msg: String) {
        synchronized(own) {
            for (line in msg.lineSequence()) {
                val key = tag + '\u0000' + line
                own[key] = (own[key] ?: 0) + 1
            }
            while (own.size > OWN_REMEMBERED) own.remove(own.keys.first())
        }
        add(t, level, tag, msg)
    }

    /** A line logcat gave; let go when it is one the app put in itself. */
    fun addFromLogcat(t: Long, level: Char, tag: String, msg: String) {
        val mine = synchronized(own) {
            val key = tag + '\u0000' + msg
            val n = own[key] ?: 0
            when {
                n > 1 -> own[key] = n - 1
                n == 1 -> own.remove(key)
            }
            n > 0
        }
        if (!mine) add(t, level, tag, msg)
    }

    /** Lines that may be kept now: up to [burst], refilled at [perSecond]. */
    private var allowance = burst.toDouble()
    private var lastRefill = -1L
    private var dropped = 0

    /**
     * Keeps a line, [perSecond] a second over time with [burst] at once:
     * anything that logs once per packet it sends would otherwise feed its
     * own link. That happened in b153 — sshlib's debug lines, about 800 a
     * second, each sent to the host as more packets. A flat 50 a second
     * (b154) also cut the hundred lines of a connection being opened, so
     * a burst is allowed. What is let go is counted, and the count is kept
     * as a line of its own once lines are kept again.
     */
    fun add(t: Long, level: Char, tag: String, msg: String, now: Long = System.currentTimeMillis()) {
        val note = synchronized(entries) {
            if (lastRefill >= 0) allowance = minOf(burst.toDouble(), allowance + (now - lastRefill) * perSecond / 1000.0)
            lastRefill = now
            if (allowance < 1) {
                dropped++
                return
            }
            allowance -= 1
            dropped.takeIf { it > 0 }.also { dropped = 0 }
        }
        if (note != null) keep(now, 'W', "AppLog", "$note lines over $perSecond a second were not kept")
        keep(t, level, tag, msg)
    }

    private fun keep(t: Long, level: Char, tag: String, msg: String) {
        val seq = synchronized(entries) {
            val e = LogEntry(nextSeq++, t, level, tag, msg)
            entries.addLast(e)
            while (entries.size > capacity) entries.removeFirst()
            e.seq
        }
        _latest.value = seq
    }

    /** Lines after [seq], oldest first, at most [max]. Lines already pushed
     * out of the buffer are gone: what comes back starts at the oldest kept. */
    fun since(seq: Long, max: Int): List<LogEntry> = synchronized(entries) {
        entries.asSequence().filter { it.seq > seq }.take(max).toList()
    }

    fun size(): Int = synchronized(entries) { entries.size }

    companion object {
        /** The process's log. Started once, from the Application. */
        val app = AppLog()

        private const val OWN_REMEMBERED = 2000
        const val POST_LINES = 500
        const val POST_BYTES = 256 * 1024
        const val MAX_MESSAGE = 16 * 1024
        private val SENT_LEVELS = setOf('W', 'E', 'F', 'A')

        /** How the logcat reader is doing, for `state`. */
        @Volatile
        var logcatLines = 0L
            private set

        @Volatile
        var logcatStatus = "off"
            private set

        @Volatile
        private var started = false

        /** Whether the process's own logcat is read beside the app's lines. */
        private const val READ_LOGCAT = false

        private val EPOCH_LINE = Regex("""^\s*(\d+)\.(\d{1,6})\s+\d+\s+\d+\s+([VDIWEFAS])\s+(.*?)\s*: (.*)$""")

        /**
         * One line of `logcat -v epoch`: `1700000000.123  1234  1250 I Tag: message`.
         * A line in no form logcat writes keeps its text, at [now], level '?'.
         */
        fun parse(line: String, now: Long): Triple<Long, Pair<Char, String>, String> {
            val m = EPOCH_LINE.matchEntire(line) ?: return Triple(now, '?' to "", line)
            val (secs, frac, level, tag, msg) = m.destructured
            val ms = frac.padEnd(3, '0').take(3).toLong()
            return Triple(secs.toLong() * 1000 + ms, level[0] to tag, msg)
        }

        /** Starts reading this process's logcat into [app], once. */
        fun start(context: Context) {
            if (started) return
            started = true
            val pid = android.os.Process.myPid()
            val prefs = context.applicationContext.getSharedPreferences("attache_app_log", Context.MODE_PRIVATE)
            Thread({
                readEarlierCrashes(prefs)
                // The system's own lines about this process (logcat) are
                // not read any more: the owner asked (2026-12-17) for what
                // helps diagnose, and those were graphics drivers' dumps.
                // A crash's stack trace is the one kept, above.
                if (!READ_LOGCAT) return@Thread
                var wait = 5_000L
                while (true) {
                    logcatStatus = "running"
                    val why = readLogcat(arrayOf("logcat", "-v", "epoch", "--pid=$pid"))
                    logcatStatus = "ended ($why), again in ${wait / 1000} s"
                    Thread.sleep(wait)
                    wait = minOf(wait * 2, 300_000L)
                }
            }, "AppLog").apply {
                isDaemon = true
                start()
            }
        }

        /**
         * A crash ended the process before: its stack trace is in logcat's
         * crash buffer (an app sees only its own there), under the old pid.
         * The lines newer than the last ones taken are added once.
         */
        private fun readEarlierCrashes(prefs: android.content.SharedPreferences) {
            try {
                val seen = prefs.getLong("crash_seen_ms", 0L)
                val p = ProcessBuilder("logcat", "-d", "-b", "crash", "-v", "epoch").redirectErrorStream(true).start()
                var newest = seen
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.startsWith("--------- beginning of")) continue
                        val (t, lt, msg) = parse(line, 0L)
                        if (t <= seen) continue
                        app.addFromLogcat(t, lt.first, lt.second, msg)
                        newest = maxOf(newest, t)
                    }
                }
                if (newest > seen) prefs.edit().putLong("crash_seen_ms", newest).apply()
            } catch (_: Exception) {
            }
        }

        /** Reads logcat until it ends; says how it ended. */
        private fun readLogcat(command: Array<String>): String = try {
            val p = ProcessBuilder(*command).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("--------- beginning of")) continue
                    val (t, lt, msg) = parse(line, System.currentTimeMillis())
                    app.addFromLogcat(t, lt.first, lt.second, msg)
                    logcatLines++
                }
            }
            "exit ${p.waitFor()}"
        } catch (e: Exception) {
            app.addOwn(System.currentTimeMillis(), 'E', "AppLog", "logcat could not be read: ${e.message}")
            e.message ?: e.javaClass.simpleName
        }
    }
}

/**
 * Puts the app's Timber lines into [AppLog.app] as they are written. A
 * DebugTree only for the tag it works out from the caller; it prints
 * nothing itself.
 */
class AppLogTree : timber.log.Timber.DebugTree() {
    /** Info and above, as LocalTree keeps: sshlib's debug lines (one per
     * packet) and the app's own are left out. */
    override fun isLoggable(tag: String?, priority: Int): Boolean = priority >= android.util.Log.INFO

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val level = when (priority) {
            android.util.Log.VERBOSE -> 'V'
            android.util.Log.DEBUG -> 'D'
            android.util.Log.INFO -> 'I'
            android.util.Log.WARN -> 'W'
            android.util.Log.ERROR -> 'E'
            else -> 'F'
        }
        AppLog.app.addOwn(System.currentTimeMillis(), level, tag.orEmpty(), message)
    }
}
