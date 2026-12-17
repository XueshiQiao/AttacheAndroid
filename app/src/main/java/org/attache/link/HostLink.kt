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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * The chat mode's one channel to a host: `attache-host connect`, the
 * daemon's protocol on it (XueshiQiao/Attache host/README.md, "The
 * daemon"), every watch and every question a stream of it. Before this,
 * each watch was an SSH channel of its own (3 round trips to open, at most
 * 10 per connection) and each question a tmux run-shell and two buffer
 * round trips (docs/phone-connection.md, step 1).
 *
 * ```
 * run(): the daemon's hello, ours, then frames until the channel ends;
 *        every stream still open then ends with exit {why: "the link closed"}
 * stream(args, bulk, onChunk): open {args, bulk} on a free stream number,
 *        its data to onChunk, its exit returned; cancelled, it sends cancel,
 *        and the number stays taken until the daemon's exit for it comes
 *        (the daemon refuses a number still in use)
 * call(args): stream() with the output gathered
 * ```
 */
class HostLink {
    /** What a stream ended with: the daemon's exit message. */
    class Exit(val message: JSONObject) {
        val code: Int? get() = if (message.has("code")) message.optInt("code") else null
        val why: String? get() = message.optString("why").ifEmpty { null }
    }

    private sealed interface Event {
        class Data(val bytes: ByteArray) : Event
        class Ended(val exit: Exit) : Event
    }

    private class Stream(val events: Channel<Event>) {
        @Volatile var cancelled = false
    }

    private val _ready = MutableStateFlow(false)

    /** Whether the hello is done and streams can be opened. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val streams = HashMap<Long, Stream>()
    private var nextStream = 1L
    private val writeLock = Mutex()
    private var output: (suspend (ByteArray) -> Unit)? = null

    /** The link over one channel; returns how it ended. */
    suspend fun run(input: ReceiveChannel<ByteArray>, output: suspend (ByteArray) -> Unit): String {
        val reader = LinkFrameReader()
        val pending = ArrayDeque<LinkFrame>()
        suspend fun next(): LinkFrame? {
            while (pending.isEmpty()) {
                val chunk = input.receiveCatching().getOrNull() ?: return null
                pending.addAll(reader.push(chunk))
            }
            return pending.removeFirst()
        }
        val why = try {
            val hello = next() ?: return "closed before hello"
            if (hello.op() != "hello") return "the daemon's first message was not hello"
            val theirs = hello.message()?.optJSONArray("protocol")
            if (theirs == null || theirs.optInt(0, Int.MAX_VALUE) > 1 || theirs.optInt(1, -1) < 1) return "no protocol in common"
            this.output = output
            send(LinkFrame.control(0, JSONObject().put("op", "hello").put("protocol", JSONArray().put(1).put(1))))
            _ready.value = true
            timingStep("ready")
            readLoop(::next)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        } finally {
            _ready.value = false
            this.output = null
            val left = synchronized(streams) { streams.values.toList().also { streams.clear() } }
            for (s in left) s.events.trySend(Event.Ended(Exit(JSONObject().put("op", "exit").put("why", "the link closed"))))
        }
        return why
    }

    private suspend fun readLoop(next: suspend () -> LinkFrame?): String {
        while (true) {
            val f = next() ?: return "closed"
            val s = synchronized(streams) { streams[f.stream] }
            if (f.kind == LinkFrame.DATA) {
                if (s != null && !s.cancelled) s.events.send(Event.Data(f.bytes))
                continue
            }
            val m = f.message() ?: continue
            when (m.optString("op")) {
                "exit" -> {
                    synchronized(streams) { streams.remove(f.stream) }
                    s?.events?.trySend(Event.Ended(Exit(m)))
                }
                "bye" -> return "bye: " + m.optString("why")
            }
        }
    }

    private suspend fun send(f: LinkFrame) {
        val out = output ?: throw IllegalStateException("the link is not up")
        writeLock.withLock { out(f.encode()) }
    }

    /** Waits up to [ms] for the link to be up. */
    suspend fun awaitReady(ms: Long): Boolean = _ready.value || withTimeoutOrNull(ms) { _ready.first { it } } == true

    /**
     * Runs `attache-host <args>` as a stream; [onChunk] gets its output as
     * it comes. Null when the link is not up (the caller goes another way);
     * else the exit, "the link closed" among them.
     */
    suspend fun stream(args: List<String>, bulk: Boolean = false, onChunk: suspend (ByteArray) -> Unit): Exit? {
        if (!_ready.value) return null
        val s = Stream(Channel(Channel.UNLIMITED))
        val id = synchronized(streams) {
            var n = nextStream
            while (n in streams) n = if (n >= MAX_STREAM) 1 else n + 1
            nextStream = if (n >= MAX_STREAM) 1 else n + 1
            streams[n] = s
            n
        }
        val open = JSONObject().put("op", "open").put("args", JSONArray(args)).put("bulk", bulk)
        try {
            send(LinkFrame.control(id, open))
        } catch (e: Exception) {
            synchronized(streams) { streams.remove(id) }
            if (e is CancellationException) throw e
            return null
        }
        timingStep("stream opened")
        var first = true
        try {
            for (event in s.events) {
                when (event) {
                    is Event.Data -> {
                        if (first) timingStep("first bytes")
                        first = false
                        onChunk(event.bytes)
                    }
                    is Event.Ended -> return event.exit
                }
            }
            return Exit(JSONObject().put("op", "exit").put("why", "the link closed"))
        } catch (e: CancellationException) {
            // The page went away: the daemon stops the command; the number
            // stays taken until its exit comes.
            s.cancelled = true
            withContext(NonCancellable) { runCatching { send(LinkFrame.control(id, JSONObject().put("op", "cancel"))) } }
            throw e
        }
    }

    /** A question: `attache-host <args>`, its whole output and its exit;
     * null when the link is not up. */
    suspend fun call(args: List<String>): Pair<ByteArray, Exit>? {
        val out = java.io.ByteArrayOutputStream()
        val exit = stream(args) { out.write(it) } ?: return null
        return out.toByteArray() to exit
    }

    companion object {
        /** A client's stream numbers stay below 2^31: the daemon's are above. */
        const val MAX_STREAM = 0x7fff_ffffL

        /**
         * The words of a command line the app itself wrote for attache-host:
         * words split at spaces, a word in single quotes kept whole (with
         * `'\''` for a quote inside it). Nothing else of the shell is used.
         */
        fun words(line: String): List<String> {
            val out = mutableListOf<String>()
            val word = StringBuilder()
            var inWord = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    c == '\'' -> {
                        inWord = true
                        val end = line.indexOf('\'', i + 1).takeIf { it >= 0 } ?: line.length
                        word.append(line, i + 1, end)
                        i = end
                    }
                    c == '\\' && i + 1 < line.length -> {
                        inWord = true
                        word.append(line[i + 1])
                        i++
                    }
                    c == ' ' || c == '\t' -> if (inWord) {
                        out += word.toString()
                        word.clear()
                        inWord = false
                    }
                    else -> {
                        inWord = true
                        word.append(c)
                    }
                }
                i++
            }
            if (inWord) out += word.toString()
            return out
        }
    }
}
