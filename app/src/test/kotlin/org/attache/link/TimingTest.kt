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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimingTest {
    private var now = 0L

    @Before
    fun clock() {
        Timing.reset()
        Timing.wallMs = { 1_700_000_000_000 + now }
        Timing.monoNs = { now * 1_000_000 }
    }

    @After
    fun realClock() {
        Timing.wallMs = System::currentTimeMillis
        Timing.monoNs = System::nanoTime
        Timing.reset()
    }

    private fun flows(after: Long = 0) = Timing.batch(after)?.second?.getJSONArray("flows")

    @Test
    fun aFlowKeepsItsStepsFromItsStartAndEndsOnce() {
        Timing.start("host:1", "open host", label = "Dev")
        now = 550
        Timing.mark("host:1", "dialling")
        Timing.markOnce("host:1", "dialling")
        now = 1310
        Timing.markOnce("host:1", "connected")
        Timing.attr("host:1", "agents", 19)
        now = 2000
        Timing.end("host:1")
        Timing.end("host:1")
        Timing.mark("host:1", "too late")
        val all = flows()!!
        assertEquals(1, all.length())
        val f = all.getJSONObject(0)
        assertEquals(listOf("open host", "Dev", "done", 2000L, 1_700_000_000_000L),
            listOf(f.getString("name"), f.getString("label"), f.getString("outcome"), f.getLong("total_ms"), f.getLong("start")))
        val steps = f.getJSONArray("steps")
        assertEquals(listOf("dialling" to 550L, "connected" to 1310L), (0 until steps.length()).map { steps.getJSONObject(it).let { s -> s.getString("step") to s.getLong("ms") } })
        assertEquals(19, f.getJSONObject("attrs").getInt("agents"))
        assertNull(Timing.batch(Timing.latest.value))
    }

    @Test
    fun startingAgainReplacesEnsureKeepsAndOldOnesAreAbandoned() {
        Timing.start("k", "open host")
        Timing.ensure("k", "reconnect host")
        assertTrue(Timing.isOpen("k"))
        Timing.start("k", "open host")
        assertEquals("replaced", flows()!!.getJSONObject(0).getString("outcome"))
        Timing.start("old", "send file")
        now = 121_000
        Timing.start("new", "open chat")
        assertFalse(Timing.isOpen("old"))
        val outcomes = flows()!!.let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("outcome") } }
        assertTrue(outcomes.toString(), "abandoned" in outcomes)
        Timing.fail("new", "no tmux")
        assertEquals("failed: no tmux", flows()!!.let { it.getJSONObject(it.length() - 1).getString("outcome") })
    }

    @Test
    fun aSpeedIsMegabytesASecond() {
        assertEquals("2.50 MB/s", Timing.speed(5_000_000, 2_000))
        assertEquals("?", Timing.speed(1, 0))
    }

    @Test
    fun anotherClocksEventsArePlacedByTheirTime() {
        Timing.start("host:1", "open host")
        now = 100
        Timing.mark("host:1", "ssh: dialling")
        now = 900
        Timing.mark("host:1", "ssh: connected (handshake done)")
        val start = Timing.startWall("host:1")!!
        Timing.markAt("host:1", "tsnet: tsnet started", start - 1500)
        Timing.markAt("host:1", "tsnet: dial done in 600 ms", start + 850)
        Timing.end("host:1")
        val steps = flows()!!.getJSONObject(0).getJSONArray("steps")
        val got = (0 until steps.length()).map { steps.getJSONObject(it).let { s -> s.getString("step") to s.getLong("ms") } }
        assertEquals(
            listOf("tsnet: tsnet started" to -1500L, "ssh: dialling" to 100L, "tsnet: dial done in 600 ms" to 850L, "ssh: connected (handshake done)" to 900L),
            got,
        )
        assertNull(Timing.startWall("host:1"))
    }
}
