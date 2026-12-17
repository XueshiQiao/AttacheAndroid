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
import kotlinx.coroutines.flow.map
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
 *     each of [sources] (the log's warnings and errors, the timings):
 *         what came after [sentUpTo] for its kind goes up as
 *         post {kind, body}, one batch at a time; [sentUpTo] moves on
 *         as each post is written, so a reconnect carries on where this
 *         one stopped; nothing is posted while [enabled] says no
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
    private val sources: List<PostSource>,
    /** By kind: the last of each source this host has been sent. */
    val sentUpTo: MutableMap<String, Long> = java.util.concurrent.ConcurrentHashMap(),
    private val enabled: () -> Boolean = { true },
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
            var moved = false
            if (enabled()) {
                for (source in sources) {
                    val (last, body) = source.batch(sentUpTo[source.kind] ?: 0L) ?: continue
                    if (body != null) send(LinkFrame.control(0, JSONObject().put("op", "post").put("kind", source.kind).put("body", body)))
                    sentUpTo[source.kind] = last
                    moved = true
                }
            }
            if (moved) continue
            // Wait for any source to have more, or for the switch to change.
            val seen = sources.map { sentUpTo[it.kind] ?: 0L }
            val flows = sources.map { it.latest } + Diagnostics.enabled.map { if (it) 1L else 0L }.let { listOf(it) }
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.first { now ->
                enabled() && sources.indices.any { now[it] > seen[it] }
            }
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
                            if (!enabled()) throw IllegalStateException("diagnostics are turned off on this phone (Settings)")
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
        const val MAX_MESSAGE = AppLog.MAX_MESSAGE
    }
}
