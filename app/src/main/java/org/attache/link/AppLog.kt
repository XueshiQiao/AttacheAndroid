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
 * It is read from this process's own `logcat` (an app may read its own
 * lines without any permission), not planted as a Timber tree: that way
 * the system's lines about this process (a crash's stack trace, Compose and
 * the framework's warnings) come too. In a build without Timber's debug
 * tree the app's own Timber lines do not reach logcat, and so not here.
 */
class AppLog(private val capacity: Int = 5000) {
    private val entries = ArrayDeque<LogEntry>()
    private var nextSeq = 1L
    private val _latest = MutableStateFlow(0L)

    /** The [LogEntry.seq] of the newest line; 0 before the first. */
    val latest: StateFlow<Long> = _latest.asStateFlow()

    fun add(t: Long, level: Char, tag: String, msg: String) {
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

        @Volatile
        private var started = false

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
                readLogcat(arrayOf("logcat", "-v", "epoch", "--pid=$pid"))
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
                        app.add(t, lt.first, lt.second, msg)
                        newest = maxOf(newest, t)
                    }
                }
                if (newest > seen) prefs.edit().putLong("crash_seen_ms", newest).apply()
            } catch (_: Exception) {
            }
        }

        private fun readLogcat(command: Array<String>) {
            try {
                val p = ProcessBuilder(*command).redirectErrorStream(true).start()
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.startsWith("--------- beginning of")) continue
                        val (t, lt, msg) = parse(line, System.currentTimeMillis())
                        app.add(t, lt.first, lt.second, msg)
                    }
                }
            } catch (e: Exception) {
                app.add(System.currentTimeMillis(), 'E', "AppLog", "logcat could not be read: ${e.message}")
            }
        }
    }
}
