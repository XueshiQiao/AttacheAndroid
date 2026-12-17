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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** DeviceLink against a stand-in daemon: frames in, frames out. */
@RunWith(AndroidJUnit4::class)
class DeviceLinkTest {
    private val device = DeviceInfo("p1", "Pixel", "Attaché 1.8.1 (b152)")

    private class Daemon {
        val toDevice = Channel<ByteArray>(Channel.UNLIMITED)
        val fromDevice = Channel<LinkFrame>(Channel.UNLIMITED)
        private val reader = LinkFrameReader()
        val output: suspend (ByteArray) -> Unit = { bytes -> reader.push(bytes).forEach { fromDevice.send(it) } }

        fun send(f: LinkFrame) {
            toDevice.trySend(f.encode())
        }

        fun hello(protocol: JSONArray = JSONArray().put(1).put(1)) =
            send(LinkFrame.control(0, JSONObject().put("op", "hello").put("protocol", protocol).put("instance", "x")))

        suspend fun next(): LinkFrame = withTimeout(5_000) { fromDevice.receive() }

        suspend fun nextOp(op: String): LinkFrame {
            while (true) {
                val f = next()
                if (f.op() == op) return f
            }
        }
    }

    private fun linkWith(log: AppLog = AppLog(), sentUpTo: Long = 0, enabled: () -> Boolean = { true }) =
        DeviceLink(device, listOf(log), java.util.concurrent.ConcurrentHashMap(mapOf("log" to sentUpTo)), enabled)

    @Test
    fun itAnswersHelloAsADevice() = runBlocking<Unit> {
        val d = Daemon()
        val link = linkWith()
        val run = async { link.run(d.toDevice, d.output) }
        d.hello()
        val hello = d.next().message()!!
        assertEquals("hello", hello.getString("op"))
        assertEquals("[1,1]", hello.getJSONArray("protocol").toString())
        val dev = hello.getJSONObject("device")
        assertEquals(listOf("p1", "Pixel", "Attaché 1.8.1 (b152)"), listOf(dev.getString("id"), dev.getString("name"), dev.getString("app")))
        d.send(LinkFrame.control(0, JSONObject().put("op", "bye").put("why", "protocol")))
        assertEquals("bye: protocol", withTimeout(5_000) { run.await() })
    }

    @Test
    fun aDaemonThatSaysSomethingElseFirstOrNoSharedRevisionIsLeft() = runBlocking<Unit> {
        for ((first, why) in listOf(
            LinkFrame.control(0, JSONObject().put("op", "pong")) to "the daemon's first message was not hello",
            LinkFrame.control(0, JSONObject().put("op", "hello").put("protocol", JSONArray().put(2).put(3))) to "no protocol in common",
            LinkFrame.control(0, JSONObject().put("op", "hello")) to "no protocol in common",
        )) {
            val d = Daemon()
            d.send(first)
            assertEquals(why, linkWith().run(d.toDevice, d.output))
        }
        val d = Daemon()
        d.toDevice.close()
        assertEquals("closed before hello", linkWith().run(d.toDevice, d.output))
        val bad = Daemon()
        bad.hello()
        bad.toDevice.trySend(byteArrayOf(0, 0, 0, 5, 7, 0, 0, 0, 0))
        assertTrue(linkWith().run(bad.toDevice, bad.output).startsWith("bad frame kind"))
    }

    @Test
    fun theLogGoesUpFromWhereTheLastConnectionStopped() = runBlocking<Unit> {
        val log = AppLog()
        for (i in 1..3) log.add(1_000L + i, 'W', "T", "m$i")
        val d = Daemon()
        val link = linkWith(log, sentUpTo = 1)
        val run = async { link.run(d.toDevice, d.output) }
        d.hello()
        val post = d.nextOp("post").message()!!
        assertEquals("log", post.getString("kind"))
        val lines = post.getJSONObject("body").getJSONArray("lines")
        assertEquals(2, lines.length())
        assertEquals("m2", lines.getJSONObject(0).getString("msg"))
        assertEquals(1_002L, lines.getJSONObject(0).getLong("t"))
        assertEquals("W", lines.getJSONObject(0).getString("l"))
        assertEquals("T", lines.getJSONObject(0).getString("tag"))
        // A line written later goes up when it comes.
        log.add(2_000, 'E', "X", "later")
        val next = d.nextOp("post").message()!!.getJSONObject("body").getJSONArray("lines")
        assertEquals("later", next.getJSONObject(0).getString("msg"))
        assertEquals(4L, link.sentUpTo["log"])
        d.toDevice.close()
        assertEquals("closed", withTimeout(5_000) { run.await() })
    }

    @Test
    fun aLongBacklogGoesInPostsOfAtMostFiveHundredLinesAndLongLinesAreCut() = runBlocking<Unit> {
        val log = AppLog(capacity = 2000, perSecond = 10_000, burst = 10_000)
        for (i in 1..1200) log.add(i.toLong(), 'E', "T", "x")
        log.add(0, 'E', "T", "y".repeat(DeviceLink.MAX_MESSAGE + 10))
        val d = Daemon()
        val run = async { linkWith(log).run(d.toDevice, d.output) }
        d.hello()
        val sizes = (1..3).map { d.nextOp("post").message()!!.getJSONObject("body").getJSONArray("lines") }
        assertEquals(listOf(500, 500, 201), sizes.map { it.length() })
        val long = sizes[2].getJSONObject(200).getString("msg")
        assertEquals(DeviceLink.MAX_MESSAGE + 1, long.length)
        assertTrue(long.endsWith("…"))
        d.toDevice.close()
        run.await()
    }

    @Test
    fun aCallIsAnsweredOnItsStreamThenEnds() = runBlocking<Unit> {
        LinkKinds.register("echo") { args, write -> write(("got " + args.toString()).toByteArray()) }
        LinkKinds.register("big") { _, write -> write(ByteArray(40_000)) }
        LinkKinds.register("fails") { _, _ -> throw IllegalStateException("no tmux") }
        val d = Daemon()
        val run = async { linkWith().run(d.toDevice, d.output) }
        d.hello()
        d.nextOp("hello")
        val m = 0x8000_0005L
        d.send(LinkFrame.control(m, JSONObject().put("op", "call").put("kind", "echo").put("args", JSONObject().put("a", 1))))
        val data = d.next()
        assertEquals(LinkFrame.DATA, data.kind)
        assertEquals(m, data.stream)
        assertEquals("got {\"a\":1}", String(data.bytes))
        assertEquals("{\"op\":\"exit\",\"code\":0}", d.next().message().toString())

        d.send(LinkFrame.control(m + 1, JSONObject().put("op", "call").put("kind", "big")))
        val pieces = mutableListOf<Int>()
        while (true) {
            val f = d.next()
            if (f.kind == LinkFrame.DATA) pieces += f.bytes.size else break
        }
        assertEquals(listOf(16_384, 16_384, 7_232), pieces)

        d.send(LinkFrame.control(m + 2, JSONObject().put("op", "call").put("kind", "fails")))
        assertEquals("no tmux", d.nextOp("exit").message()!!.getString("why"))
        d.send(LinkFrame.control(m + 3, JSONObject().put("op", "call").put("kind", "nothing")))
        assertEquals("unknown kind nothing", d.nextOp("exit").message()!!.getString("why"))

        d.send(LinkFrame.control(m + 4, JSONObject().put("op", "call").put("kind", "state")))
        val state = JSONObject(String(d.next().bytes))
        assertTrue(state.toString(), state.length() >= 0)
        assertEquals(0, d.nextOp("exit").message()!!.getInt("code"))
        d.toDevice.close()
        run.await()
    }

    @Test
    fun aCancelledCallStopsAndStillSaysSo() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        LinkKinds.register("forever") { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val d = Daemon()
        val run = async { linkWith().run(d.toDevice, d.output) }
        d.hello()
        d.nextOp("hello")
        d.send(LinkFrame.control(0x8000_0001L, JSONObject().put("op", "call").put("kind", "forever")))
        withTimeout(5_000) { started.await() }
        d.send(LinkFrame.control(0x8000_0001L, JSONObject().put("op", "cancel")))
        val exit = d.nextOp("exit")
        assertEquals(0x8000_0001L, exit.stream)
        assertEquals("cancelled", exit.message()!!.getString("why"))
        d.toDevice.close()
        run.await()
    }

    @Test
    fun aWriteThatFailsEndsTheLinkSayingWhy() = runBlocking<Unit> {
        val d = Daemon()
        d.hello()
        val why = linkWith().run(d.toDevice) { throw java.io.IOException("connection reset") }
        assertEquals("connection reset", why)
    }

    @Test
    fun stateHasOnePartPerName() {
        StateParts.put("zz_test") { 7 }
        StateParts.put("zz_null") { null }
        StateParts.put("zz_fails") { error("gone") }
        val s = StateParts.snapshot()
        assertEquals(7, s.getInt("zz_test"))
        assertTrue(s.isNull("zz_null"))
        assertEquals("failed: gone", s.getString("zz_fails"))
    }

    @Test
    fun onlyWarningsAndErrorsGoUpByThemselves() = runBlocking<Unit> {
        val log = AppLog()
        log.add(1, 'I', "T", "info")
        log.add(2, 'D', "T", "debug")
        log.add(3, 'W', "T", "warning")
        log.add(4, 'E', "T", "error")
        val d = Daemon()
        val link = linkWith(log)
        val run = async { link.run(d.toDevice, d.output) }
        d.hello()
        val lines = d.nextOp("post").message()!!.getJSONObject("body").getJSONArray("lines")
        assertEquals(listOf("warning", "error"), (0 until lines.length()).map { lines.getJSONObject(it).getString("msg") })
        // An info line alone sends nothing, but is counted as looked at.
        log.add(5, 'I', "T", "quiet")
        log.add(6, 'E', "T", "loud")
        val next = d.nextOp("post").message()!!.getJSONObject("body").getJSONArray("lines")
        assertEquals(listOf("loud"), (0 until next.length()).map { next.getJSONObject(it).getString("msg") })
        assertEquals(6L, link.sentUpTo["log"])
        d.toDevice.close()
        run.await()
    }

    @Test
    fun switchedOffNothingIsPostedAndCallsAreRefused() = runBlocking<Unit> {
        val log = AppLog()
        log.add(1, 'E', "T", "error")
        val d = Daemon()
        val run = async { linkWith(log, enabled = { false }).run(d.toDevice, d.output) }
        d.hello()
        d.nextOp("hello")
        d.send(LinkFrame.control(0x8000_0001L, JSONObject().put("op", "call").put("kind", "state")))
        val exit = d.next()
        assertEquals("exit", exit.op())
        assertTrue(exit.message().toString(), exit.message()!!.getString("why").startsWith("diagnostics are turned off"))
        d.toDevice.close()
        run.await()
    }

    @Test
    fun timingsGoUpAsTheirOwnKind() = runBlocking<Unit> {
        Timing.reset()
        Timing.start("t:1", "open host")
        Timing.mark("t:1", "dialling")
        Timing.end("t:1")
        val d = Daemon()
        val link = DeviceLink(device, listOf(AppLog(), Timing))
        val run = async { link.run(d.toDevice, d.output) }
        d.hello()
        val post = d.nextOp("post").message()!!
        assertEquals("timing", post.getString("kind"))
        val flow = post.getJSONObject("body").getJSONArray("flows").getJSONObject(0)
        assertEquals("open host", flow.getString("name"))
        assertEquals("dialling", flow.getJSONArray("steps").getJSONObject(0).getString("step"))
        d.toDevice.close()
        run.await()
    }

    @Test
    fun theLogsCallGivesTheFullLogAsText() = runBlocking<Unit> {
        AppLog.app.add(1_700_000_000_000, 'D', "Probe", "only here")
        val d = Daemon()
        val run = async { linkWith().run(d.toDevice, d.output) }
        d.hello()
        d.nextOp("hello")
        d.send(LinkFrame.control(0x8000_0002L, JSONObject().put("op", "call").put("kind", "logs").put("args", JSONObject().put("n", 5))))
        val text = String(d.next().bytes)
        assertTrue(text, text.trimEnd().endsWith("D Probe: only here"))
        d.toDevice.close()
        run.await()
    }
}
