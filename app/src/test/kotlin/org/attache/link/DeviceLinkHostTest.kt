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
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/**
 * DeviceLink against the attache-host this app carries (its assets), run as
 * `attache-host connect` with a HOME of its own, the way the second SSH
 * connection runs it on a host. Only on a Mac, which can run the macOS
 * builds the assets hold.
 */
@RunWith(AndroidJUnit4::class)
class DeviceLinkHostTest {
    private val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x86_64"
    private val bin = File("src/main/assets/attache-host/darwin-$arch/attache-host")

    private fun run(home: File, vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(bin.absolutePath, *args).redirectErrorStream(true)
        p.environment()["HOME"] = home.absolutePath
        val proc = p.start()
        val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        return proc.waitFor() to out
    }

    @Test
    fun theLogReachesTheHostAndTheHostCanAskTheDevice() = runBlocking<Unit> {
        assumeTrue(System.getProperty("os.name").startsWith("Mac") && bin.canExecute())
        // Short: a socket's path has a limit (104 bytes on macOS), and the
        // usual temporary folder there is too deep for it.
        val home = Files.createTempDirectory(java.nio.file.Paths.get("/tmp"), "dl").toFile()
        try {
            val pb = ProcessBuilder(bin.absolutePath, "connect")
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
            val log = AppLog()
            log.add(1_700_000_000_000, 'W', "Test", "before the link")
            StateParts.put("zz_e2e") { "here" }
            Timing.reset()
            Timing.start("e2e", "open host")
            Timing.mark("e2e", "dialling")
            Timing.end("e2e")
            val link = DeviceLink(DeviceInfo("e2e1", "Test phone", "Attaché test"), listOf(log, Timing))
            val ended = async(kotlinx.coroutines.Dispatchers.IO) {
                link.run(stdout) { bytes ->
                    connect.outputStream.write(bytes)
                    connect.outputStream.flush()
                }
            }

            val file = File(home, ".local/state/attache/devices/e2e1/log")
            suspend fun waitFor(what: String, ok: () -> Boolean) {
                try {
                    withTimeout(10_000) { while (!ok()) delay(50) }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    val link = if (ended.isCompleted) ended.await() else "running"
                    val err = if (connect.isAlive) "running" else connect.errorStream.readBytes().toString(Charsets.UTF_8)
                    throw AssertionError("no $what: the link: $link; connect: $err")
                }
            }
            waitFor("the first line") { file.exists() && file.readText().contains("W Test: before the link") }
            log.add(1_700_000_000_500, 'W', "Test", "after")
            waitFor("the second line") { file.readText().contains("W Test: after") }

            val (listCode, list) = run(home, "device", "list")
            assertEquals(0, listCode)
            val device = JSONArray(list.trim()).getJSONObject(0)
            assertEquals("e2e1", device.getString("id"))
            assertEquals("Test phone", device.getString("name"))

            val (stateCode, state) = run(home, "device", "call", "state")
            assertEquals(state, 0, stateCode)
            assertEquals("here", JSONObject(state).getString("zz_e2e"))

            val (unknownCode, unknown) = run(home, "device", "call", "nothing")
            assertEquals(1, unknownCode)
            assertTrue(unknown, unknown.contains("unknown kind nothing"))

            val timings = File(home, ".local/state/attache/devices/e2e1/timing.jsonl")
            waitFor("the timing") { timings.exists() }
            val (tCode, t) = run(home, "device", "timings", "-n", "1")
            assertEquals(t, 0, tCode)
            assertTrue(t, t.lines()[0].contains(" open host — ") && t.contains("dialling"))

            val (logsCode, logs) = run(home, "device", "logs", "-n", "1")
            assertEquals(0, logsCode)
            assertTrue(logs, logs.trim().endsWith("W Test: after"))

            run(home, "daemon", "stop")
            assertEquals("closed", withTimeout(10_000) { ended.await() })
            connect.waitFor()
        } finally {
            run(home, "daemon", "stop")
            home.deleteRecursively()
        }
    }
}
