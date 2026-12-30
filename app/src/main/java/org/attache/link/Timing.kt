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
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * What the second connection sends a host on its own: one kind of post,
 * numbered so each host is sent what it has not had.
 */
interface PostSource {
    val kind: String
    val latest: StateFlow<Long>

    /** What came after [after], at most one post's worth: the number of the
     * last thing looked at, and the post's body, or null when none of it is
     * to be sent. Null altogether when nothing came after [after]. */
    fun batch(after: Long): Pair<Long, JSONObject?>?
}

/**
 * Interactions timed step by step, for the owner to read on the computer
 * (`attache-host device timings`), as asked on 2026-12-17: from a tap to
 * what it shows, with each step's share, and how fast files go.
 *
 * ```
 * start(key, name)   a flow begins: a host opened, a chat page opened, a
 *                    message sent, a file received or sent; a flow already
 *                    under that key ends as "replaced"
 * mark(key, step)    a step of it happened now (nothing if no flow is open)
 * attr(key, k, v)    something about it: bytes, agents, how it went
 * end(key, outcome)  it is over: kept, and sent to every connected host
 * a flow open for 2 minutes ends as "abandoned" when the next one starts
 * ```
 *
 * Keys name the thing: `host:<host id>`, `chat:<host id>:<pane>`.
 */
object Timing : PostSource {
    private class Flow(val name: String, val label: String?, val startWall: Long, val startNs: Long) {
        val steps = mutableListOf<Pair<String, Long>>()
        val attrs = LinkedHashMap<String, Any>()
    }

    private val open = HashMap<String, Flow>()
    private val finished = ArrayDeque<Pair<Long, JSONObject>>()
    private var nextSeq = 1L
    private val _latest = MutableStateFlow(0L)

    /** Clocks, replaceable in tests. */
    var wallMs: () -> Long = System::currentTimeMillis
    var monoNs: () -> Long = System::nanoTime

    override val kind = "timing"
    override val latest: StateFlow<Long> = _latest.asStateFlow()

    private const val KEPT = 500
    private const val ABANDON_MS = 120_000L

    fun start(key: String, name: String, label: String? = null) {
        val replaced = synchronized(open) {
            sweep()
            open.put(key, Flow(name, label, wallMs(), monoNs()))
        }
        replaced?.let { finish(it, "replaced") }
    }

    /** Starts a flow unless one is open under [key]: for a step that can
     * begin a flow of its own (a reconnect nobody tapped for). */
    fun ensure(key: String, name: String, label: String? = null) {
        synchronized(open) {
            if (open.containsKey(key)) return
        }
        start(key, name, label)
    }

    fun isOpen(key: String): Boolean = synchronized(open) { open.containsKey(key) }

    /** The name of the flow open under [key] ("open host", "reconnect host"), or null. */
    fun nameOf(key: String): String? = synchronized(open) { open[key]?.name }

    fun mark(key: String, step: String) {
        synchronized(open) {
            val f = open[key] ?: return
            f.steps += step to (monoNs() - f.startNs) / 1_000_000
        }
    }

    /** [mark], unless the step is already there: for code that runs again. */
    fun markOnce(key: String, step: String) {
        synchronized(open) {
            val f = open[key] ?: return
            if (f.steps.none { it.first == step }) f.steps += step to (monoNs() - f.startNs) / 1_000_000
        }
    }

    /** A step that happened at [wallMs] (another clock's event: tsnet's),
     * placed by its time; before the flow's start it is negative. */
    fun markAt(key: String, step: String, wallMs: Long) {
        synchronized(open) {
            val f = open[key] ?: return
            f.steps += step to (wallMs - f.startWall)
        }
    }

    /** When the flow under [key] started, by the wall clock; null if none is open. */
    fun startWall(key: String): Long? = synchronized(open) { open[key]?.startWall }

    fun attr(key: String, name: String, value: Any) {
        synchronized(open) { open[key]?.attrs?.put(name, value) }
    }

    fun end(key: String, outcome: String = "done") {
        val f = synchronized(open) { open.remove(key) } ?: return
        finish(f, outcome)
    }

    /** Ends the flow under [key] the way an error ends it. */
    fun fail(key: String, why: String) = end(key, "failed: $why")

    /** Bytes in [ms] as megabytes a second, two decimals. */
    fun speed(bytes: Long, ms: Long): String = if (ms <= 0) "?" else "%.2f MB/s".format(bytes / 1_000_000.0 / (ms / 1000.0))

    private fun sweep() {
        val now = monoNs()
        val old = open.filterValues { (now - it.startNs) / 1_000_000 > ABANDON_MS }
        for ((k, f) in old) {
            open.remove(k)
            // finish takes no lock of open's; called with it held here only
            // to keep the sweep simple.
            finish(f, "abandoned")
        }
    }

    private fun finish(f: Flow, outcome: String) {
        val total = (monoNs() - f.startNs) / 1_000_000
        val steps = JSONArray()
        // In time order: events of another clock are added after the fact.
        for ((step, ms) in f.steps.sortedBy { it.second }) steps.put(JSONObject().put("step", step).put("ms", ms))
        val flow = JSONObject().put("name", f.name).put("start", f.startWall).put("outcome", outcome).put("total_ms", total).put("steps", steps)
        f.label?.let { flow.put("label", it) }
        if (f.attrs.isNotEmpty()) flow.put("attrs", JSONObject(f.attrs as Map<*, *>))
        val seq = synchronized(finished) {
            val seq = nextSeq++
            finished.addLast(seq to flow)
            while (finished.size > KEPT) finished.removeFirst()
            seq
        }
        _latest.value = seq
        Timber.i("timing: %s %d ms, %s; %s", f.name, total, outcome, f.steps.joinToString { "${it.first} ${it.second}" })
    }

    override fun batch(after: Long): Pair<Long, JSONObject?>? {
        val flows = synchronized(finished) { finished.filter { it.first > after }.take(50) }
        if (flows.isEmpty()) return null
        return flows.last().first to JSONObject().put("flows", JSONArray().apply { flows.forEach { put(it.second) } })
    }

    /** For tests: forget every flow. */
    fun reset() {
        synchronized(open) { open.clear() }
        synchronized(finished) { finished.clear() }
    }
}

/**
 * Says, for the code under it, which flow and which part of it a step
 * belongs to: `withContext(TimingContext("host:<id>", "agents")) { … }`.
 * What lies under it — an SSH channel opened, a command started, its first
 * bytes, everything written — is marked as "<part>: channel open" and so
 * on, once each (see [step]), so the steps every path shares are timed
 * without each caller marking them.
 */
class TimingContext(val flow: String, val part: String) : kotlin.coroutines.AbstractCoroutineContextElement(TimingContext) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<TimingContext>
}

/** Marks "<part>: [what]" in the flow the running coroutine is timing, if any. */
suspend fun timingStep(what: String) {
    kotlinx.coroutines.currentCoroutineContext()[TimingContext]?.let { Timing.markOnce(it.flow, "${it.part}: $what") }
}

/** Notes [name] on the flow the running coroutine is timing, if any. */
suspend fun timingAttr(name: String, value: Any) {
    kotlinx.coroutines.currentCoroutineContext()[TimingContext]?.let { Timing.attr(it.flow, name, value) }
}

/**
 * Whether this phone sends diagnostics (timings, warnings, errors) to the
 * computers it is connected to. On unless switched off in Settings; off,
 * nothing is posted and a host's calls are answered that it is off.
 */
object Diagnostics {
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun load(context: Context) {
        _enabled.value = prefs(context).getBoolean("send", true)
    }

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("send", on).apply()
        _enabled.value = on
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("attache_diagnostics", Context.MODE_PRIVATE)
}
