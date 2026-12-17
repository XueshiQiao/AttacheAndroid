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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Who this phone is to a host: [id] a random name kept across restarts. */
data class DeviceInfo(val id: String, val name: String, val app: String)

/**
 * This phone as a device on one host's daemon, over the second connection
 * (XueshiQiao/Attache `docs/phone-connection.md`, "The second connection"):
 *
 * ```
 * the daemon says hello; this answers hello {protocol, device}
 * then, until the connection ends:
 *     the log: every line of [log] after [sentUpTo] goes up as
 *         post {kind: "log", body: {lines: [{t, l, tag, msg}]}},
 *         at most POST_LINES lines or POST_BYTES bytes a post;
 *         [sentUpTo] moves on as each post is written, so a reconnect
 *         carries on where this one stopped
 *     call {kind, args} on stream M: LinkKinds' answer for the kind,
 *         as data on M, then exit {code: 0}, or exit {why} if it failed
 *         or the kind is unknown
 *     cancel on M: that answer is stopped; exit {why: "cancelled"}
 *     bye: the connection ends, saying why
 * ```
 *
 * Every frame goes out under one lock, so a post and an answer never
 * interleave inside a frame.
 */
class DeviceLink(
    private val device: DeviceInfo,
    private val log: AppLog,
    @Volatile var sentUpTo: Long = 0L,
) {
    /** How the connection ended: "closed", the daemon's bye, or what was wrong. */
    suspend fun run(input: ReceiveChannel<ByteArray>, output: suspend (ByteArray) -> Unit): String = try {
        runOnce(input, output)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A frame that could not be read, or written to a connection that
        // has gone.
        e.message ?: e.javaClass.simpleName
    }

    private suspend fun runOnce(input: ReceiveChannel<ByteArray>, output: suspend (ByteArray) -> Unit): String {
        val reader = LinkFrameReader()
        val pending = ArrayDeque<LinkFrame>()
        suspend fun next(): LinkFrame? {
            while (pending.isEmpty()) {
                val chunk = input.receiveCatching().getOrNull() ?: return null
                pending.addAll(reader.push(chunk))
            }
            return pending.removeFirst()
        }

        val hello = next() ?: return "closed before hello"
        if (hello.op() != "hello") return "the daemon's first message was not hello"
        val theirs = hello.message()?.optJSONArray("protocol")
        if (theirs == null || theirs.optInt(0, Int.MAX_VALUE) > 1 || theirs.optInt(1, -1) < 1) return "no protocol in common"

        val writeLock = Mutex()
        suspend fun send(f: LinkFrame) = writeLock.withLock { output(f.encode()) }

        send(
            LinkFrame.control(
                0,
                JSONObject()
                    .put("op", "hello")
                    .put("protocol", JSONArray().put(1).put(1))
                    .put("device", JSONObject().put("id", device.id).put("name", device.name).put("app", device.app)),
            ),
        )

        return coroutineScope {
            val answers = ConcurrentHashMap<Long, Job>()
            val pump = launch { pumpLog(::send) }
            val why = readLoop(::next, ::send, answers, this)
            pump.cancel()
            answers.values.forEach { it.cancel() }
            why
        }
    }

    private suspend fun pumpLog(send: suspend (LinkFrame) -> Unit) {
        while (true) {
            val entries = log.since(sentUpTo, POST_LINES)
            if (entries.isEmpty()) {
                val after = sentUpTo
                log.latest.first { it > after }
                continue
            }
            val lines = JSONArray()
            var bytes = 0
            var last = sentUpTo
            for (e in entries) {
                val msg = if (e.msg.length > MAX_MESSAGE) e.msg.take(MAX_MESSAGE) + "…" else e.msg
                lines.put(JSONObject().put("t", e.t).put("l", e.level.toString()).put("tag", e.tag).put("msg", msg))
                last = e.seq
                bytes += msg.length + e.tag.length + 40
                if (bytes >= POST_BYTES) break
            }
            send(LinkFrame.control(0, JSONObject().put("op", "post").put("kind", "log").put("body", JSONObject().put("lines", lines))))
            sentUpTo = last
        }
    }

    private suspend fun readLoop(
        next: suspend () -> LinkFrame?,
        send: suspend (LinkFrame) -> Unit,
        answers: ConcurrentHashMap<Long, Job>,
        scope: kotlinx.coroutines.CoroutineScope,
    ): String {
        while (true) {
            val f = next() ?: return "closed"
            val m = f.message() ?: continue
            when (m.optString("op")) {
                "bye" -> return "bye: " + m.optString("why")
                "call" -> {
                    val stream = f.stream
                    val kind = m.optString("kind")
                    val args = m.opt("args").takeUnless { it == JSONObject.NULL }
                    // Started only once it is in the table, so its own
                    // remove below can never come first.
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        val exit = try {
                            val call = LinkKinds.find(kind) ?: throw IllegalArgumentException("unknown kind $kind")
                            call.answer(args) { bytes ->
                                var at = 0
                                while (at < bytes.size) {
                                    val end = minOf(bytes.size, at + LinkFrame.CHUNK)
                                    send(LinkFrame.data(stream, bytes.copyOfRange(at, end)))
                                    at = end
                                }
                            }
                            JSONObject().put("op", "exit").put("code", 0)
                        } catch (e: CancellationException) {
                            JSONObject().put("op", "exit").put("why", "cancelled")
                        } catch (e: Exception) {
                            JSONObject().put("op", "exit").put("why", e.message ?: e.javaClass.simpleName)
                        }
                        // Said even when cancelled: the daemon keeps the
                        // call's route until its exit comes.
                        withContext(NonCancellable) { runCatching { send(LinkFrame.control(stream, exit)) } }
                        answers.remove(stream)
                    }
                    answers[stream] = job
                    job.start()
                }
                "cancel" -> answers[f.stream]?.cancel()
            }
        }
    }

    companion object {
        const val POST_LINES = 500
        const val POST_BYTES = 256 * 1024
        const val MAX_MESSAGE = 16 * 1024
    }
}
