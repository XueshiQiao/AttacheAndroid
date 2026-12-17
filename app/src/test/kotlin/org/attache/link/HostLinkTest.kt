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

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.attache.chat.RealAttacheHost
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class HostLinkTest {
    @Test
    fun theAppsOwnCommandLinesSplitIntoWords() {
        assertEquals(listOf("agents", "--watch", "--pane", "%3"), HostLink.words("agents --watch --pane %3"))
        assertEquals(listOf("follow", "claude", "/a b/c.jsonl"), HostLink.words("follow claude '/a b/c.jsonl'"))
        assertEquals(listOf("/x/attache-host", "project", "open", "p1", "--session", "\$2"), HostLink.words("'/x/attache-host' project open p1 --session '\$2'"))
        assertEquals(listOf("it's"), HostLink.words("'it'\\''s'"))
        assertEquals(listOf("a", "b"), HostLink.words("  a   b  "))
        assertEquals(emptyList<String>(), HostLink.words(""))
    }

    /** The daemon's side: frames from the link, frames to it. */
    private class Daemon {
        val toLink = Channel<ByteArray>(Channel.UNLIMITED)
        val fromLink = Channel<LinkFrame>(Channel.UNLIMITED)
        private val reader = LinkFrameReader()
        val output: suspend (ByteArray) -> Unit = { reader.push(it).forEach { f -> fromLink.send(f) } }
        fun send(f: LinkFrame) {
            toLink.trySend(f.encode())
        }
        fun hello() = send(LinkFrame.control(0, JSONObject().put("op", "hello").put("protocol", JSONArray().put(1).put(1))))
        fun exit(stream: Long, m: JSONObject) = send(LinkFrame.control(stream, m.put("op", "exit")))
        suspend fun next(): LinkFrame = withTimeout(5_000) { fromLink.receive() }
    }

    private suspend fun up(link: HostLink, d: Daemon) {
        d.hello()
        assertEquals("hello", d.next().op())
        assertTrue(link.awaitReady(5_000))
    }

    @Test
    fun aStreamGetsItsDataAndItsExit() = runBlocking<Unit> {
        val d = Daemon()
        val link = HostLink()
        assertNull("not up: the caller goes another way", link.stream(listOf("version")) {})
        val run = launch(Dispatchers.Default) { link.run(d.toLink, d.output) }
        up(link, d)
        val got = java.io.ByteArrayOutputStream()
        val exit = async { link.stream(listOf("follow", "agy", "/t.jsonl"), bulk = true) { got.write(it) } }
        val open = d.next()
        assertEquals("open", open.op())
        val sent = open.message()!!.getJSONArray("args")
        assertEquals(listOf("follow", "agy", "/t.jsonl"), (0 until sent.length()).map { sent.getString(it) })
        assertTrue(open.message()!!.getBoolean("bulk"))
        d.send(LinkFrame.data(open.stream, "ab".toByteArray()))
        d.send(LinkFrame.data(open.stream, "c".toByteArray()))
        d.exit(open.stream, JSONObject().put("code", 0))
        assertEquals(0, withTimeout(5_000) { exit.await() }!!.code)
        assertEquals("abc", got.toString())
        // A question gathers its answer.
        val answer = async { link.call(listOf("version")) }
        val q = d.next()
        d.send(LinkFrame.data(q.stream, "{\"version\":\"0.5.0\"}\n".toByteArray()))
        d.exit(q.stream, JSONObject().put("code", 0))
        val (out, qExit) = withTimeout(5_000) { answer.await() }!!
        assertEquals("{\"version\":\"0.5.0\"}\n", String(out))
        assertNull(qExit.why)
        d.toLink.close()
        run.join()
        assertFalse(link.ready.value)
    }

    @Test
    fun aCancelledStreamSaysSoAndItsNumberWaitsForItsExit() = runBlocking<Unit> {
        val d = Daemon()
        val link = HostLink()
        val run = launch(Dispatchers.Default) { link.run(d.toLink, d.output) }
        up(link, d)
        val watch = launch { link.stream(listOf("agents", "--watch")) {} }
        val open = d.next()
        watch.cancel()
        val cancel = d.next()
        assertEquals("cancel", cancel.op())
        assertEquals(open.stream, cancel.stream)
        // Its number is not handed out again before its exit came.
        val second = async { link.call(listOf("version")) }
        val next = d.next()
        assertTrue(next.stream != open.stream)
        d.exit(open.stream, JSONObject().put("signal", 15))
        d.exit(next.stream, JSONObject().put("code", 0))
        assertEquals(0, withTimeout(5_000) { second.await() }!!.second.code)
        d.toLink.close()
        run.join()
    }

    @Test
    fun theLinkClosingEndsEveryStreamItHad() = runBlocking<Unit> {
        val d = Daemon()
        val link = HostLink()
        val run = async(Dispatchers.Default) { link.run(d.toLink, d.output) }
        up(link, d)
        val watch = async { link.stream(listOf("usage", "--watch")) {} }
        d.next()
        d.send(LinkFrame.control(0, JSONObject().put("op", "bye").put("why", "protocol")))
        assertEquals("the link closed", withTimeout(5_000) { watch.await() }!!.why)
        assertEquals("bye: protocol", withTimeout(5_000) { run.await() })
        // A daemon that does not say hello first is left.
        val d2 = Daemon()
        d2.send(LinkFrame.control(0, JSONObject().put("op", "pong")))
        assertEquals("the daemon's first message was not hello", HostLink().run(d2.toLink, d2.output))
    }

    /** The real `attache-host connect`, a HOME of its own. */
    @Test
    fun againstTheRealDaemon() = runBlocking<Unit> {
        val bin = RealAttacheHost.file
        assumeTrue(System.getProperty("os.name").startsWith("Mac") && bin != null)
        val home = Files.createTempDirectory(java.nio.file.Paths.get("/tmp"), "hl").toFile()
        try {
            val pb = ProcessBuilder(bin!!.absolutePath, "connect")
            pb.environment()["HOME"] = home.absolutePath
            val connect = pb.start()
            val stdout = Channel<ByteArray>(Channel.UNLIMITED)
            Thread {
                val buf = ByteArray(8192)
                while (true) {
                    val n = connect.inputStream.read(buf)
                    if (n < 0) break
                    stdout.trySend(buf.copyOf(n))
                }
                stdout.close()
            }.start()
            val link = HostLink()
            val run = async(Dispatchers.IO) {
                link.run(stdout) { b ->
                    connect.outputStream.write(b)
                    connect.outputStream.flush()
                }
            }
            assertTrue(link.awaitReady(10_000))
            val (out, exit) = link.call(listOf("version"))!!
            assertEquals(0, exit.code)
            assertTrue(String(out), JSONObject(String(out).trim()).has("protocol"))
            val (_, bad) = link.call(listOf("no-such-command"))!!
            assertEquals(2, bad.code)
            val (_, refused) = link.call(listOf("daemon"))!!
            assertTrue(refused.message.toString(), refused.why != null)
            // A watch that does not end by itself is stopped by cancelling it.
            val seen = CompletableDeferred<Unit>()
            val transcript = File(home, "t.jsonl").apply { writeText("{\"step_index\":0,\"type\":\"USER_INPUT\",\"status\":\"DONE\",\"content\":\"hi\"}\n") }
            val watch = launch { link.stream(listOf("follow", "agy", transcript.absolutePath), bulk = true) { seen.complete(Unit) } }
            withTimeout(10_000) { seen.await() }
            watch.cancel()
            delay(300)
            assertEquals(0, link.call(listOf("version"))!!.second.code)
            ProcessBuilder(bin.absolutePath, "daemon", "stop").apply { environment()["HOME"] = home.absolutePath }.start().waitFor()
            withTimeout(10_000) { run.await() }
            connect.waitFor()
        } finally {
            ProcessBuilder(bin!!.absolutePath, "daemon", "stop").apply { environment()["HOME"] = home.absolutePath }.start().waitFor()
            home.deleteRecursively()
        }
    }
}
