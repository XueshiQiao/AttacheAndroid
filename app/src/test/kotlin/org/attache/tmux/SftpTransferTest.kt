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

package org.attache.tmux

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.attache.chat.RealAttacheHost
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class SftpTransferTest {
    /** Files in memory, served by sessions that can be made to fail after
     * a number of requests. */
    private class Host(var failAfter: Int = Int.MAX_VALUE) {
        val files = HashMap<String, ByteArray>()
        val sessions = AtomicInteger()
        val inFlight = AtomicInteger()
        var mostInFlight = 0

        fun session(): RemoteFiles {
            sessions.incrementAndGet()
            val left = AtomicInteger(failAfter)
            suspend fun <T> req(block: () -> T): T {
                if (left.decrementAndGet() < 0) throw IOException("the session dropped")
                val now = inFlight.incrementAndGet()
                synchronized(this) { mostInFlight = maxOf(mostInFlight, now) }
                try {
                    delay(1)
                    return block()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            return object : RemoteFiles {
                override suspend fun openRead(path: String): RemoteFile = req {
                    val data = files[path] ?: throw IOException("no such file")
                    object : RemoteFile {
                        override suspend fun size() = req { data.size.toLong() }
                        override suspend fun read(offset: Long, len: Int) = req {
                            if (offset >= data.size) ByteArray(0) else data.copyOfRange(offset.toInt(), minOf(data.size, (offset + len).toInt()))
                        }
                        override suspend fun write(offset: Long, data: ByteArray) = throw IOException("read only")
                        override suspend fun close() = Unit
                    }
                }

                override suspend fun openWrite(path: String, fresh: Boolean): RemoteFile = req {
                    if (fresh || path !in files) files[path] = ByteArray(0)
                    object : RemoteFile {
                        override suspend fun size() = req { files[path]!!.size.toLong() }
                        override suspend fun read(offset: Long, len: Int) = throw IOException("write only")
                        override suspend fun write(offset: Long, data: ByteArray) = req {
                            synchronized(files) {
                                val old = files[path]!!
                                val grown = if (old.size < offset + data.size) old.copyOf((offset + data.size).toInt()) else old
                                data.copyInto(grown, offset.toInt())
                                files[path] = grown
                            }
                        }
                        override suspend fun close() = Unit
                    }
                }
            }
        }
    }

    private val data = Random(7).nextBytes(SftpTransfer.CHUNK * 40 + 123)

    @Test
    fun aFileComesDownWholeWithAWindowOfRequestsInFlight() = runBlocking<Unit> {
        val host = Host()
        host.files["/f"] = data
        val out = ByteArrayOutputStream()
        var last = 0L to 0L
        assertEquals(data.size.toLong(), SftpTransfer.download({ host.session() }, "/f", out) { d, t -> last = d to t })
        assertArrayEquals(data, out.toByteArray())
        assertEquals(data.size.toLong() to data.size.toLong(), last)
        assertTrue("several in flight: ${host.mostInFlight}", host.mostInFlight in 2..SftpTransfer.WINDOW)
        assertEquals(1, host.sessions.get())
    }

    @Test
    fun aDroppedSessionCarriesOnFromTheBytesWrittenOut() = runBlocking<Unit> {
        val host = Host(failAfter = 15)
        host.files["/f"] = data
        val out = ByteArrayOutputStream()
        SftpTransfer.download({ host.session() }, "/f", out)
        assertArrayEquals(data, out.toByteArray())
        // 41 chunks, 15 requests a session: more sessions than TRIES, each
        // getting further, so it carries on.
        assertTrue("${host.sessions.get()} sessions", host.sessions.get() > SftpTransfer.TRIES)
    }

    @Test
    fun aFileGoesUpWholeAndAfterADropTheUnconfirmedChunksAreSentAgain() = runBlocking<Unit> {
        val host = Host()
        assertEquals(data.size.toLong(), SftpTransfer.upload({ host.session() }, "/up", ByteArrayInputStream(data), data.size.toLong()))
        assertArrayEquals(data, host.files["/up"])
        val flaky = Host(failAfter = 12)
        SftpTransfer.upload({ flaky.session() }, "/up", ByteArrayInputStream(data), data.size.toLong())
        assertArrayEquals(data, flaky.files["/up"])
        assertTrue(flaky.sessions.get() >= 2)
    }

    @Test
    fun triesThatMoveNothingGiveUpAndSaySo() = runBlocking<Unit> {
        // Each session opens the file and reads its size, then drops:
        // nothing comes down, and after TRIES of that it gives up.
        val host = Host(failAfter = 2)
        host.files["/f"] = data
        try {
            SftpTransfer.download({ host.session() }, "/f", ByteArrayOutputStream())
            fail("it should not have finished")
        } catch (e: TransferFailed) {
            assertEquals(0L, e.done)
            assertEquals(SftpTransfer.TRIES, host.sessions.get())
        }
        // A little each time is not nothing: it finishes.
        val slow = Host(failAfter = 5)
        slow.files["/f"] = data
        val out = ByteArrayOutputStream()
        SftpTransfer.download({ slow.session() }, "/f", out)
        assertArrayEquals(data, out.toByteArray())
        try {
            SftpTransfer.download({ host.session() }, "/missing", ByteArrayOutputStream())
            fail("a missing file is a failure")
        } catch (e: TransferFailed) {
            assertEquals(0L, e.done)
        }
    }

    /** What the cloud storage did not finish (StorageTransfer). */
    @Test
    fun carriesOnAfterBytesThatCameAnotherWay() = runBlocking {
        val host = Host()
        host.files["/f"] = data
        val out = ByteArrayOutputStream()
        val had = 3 * 1000 * 1000 / 7
        out.write(data, 0, had)
        val steps = mutableListOf<Long>()
        assertEquals(data.size.toLong(), SftpTransfer.download({ host.session() }, "/f", out, had.toLong(), data.size.toLong()) { d, _ -> steps += d })
        assertArrayEquals(data, out.toByteArray())
        assertEquals(had.toLong(), steps.first())

        // The file is not the one those bytes are from: not joined, not retried.
        val sessions = host.sessions.get()
        try {
            SftpTransfer.download({ host.session() }, "/f", ByteArrayOutputStream(), had.toLong(), data.size + 1L)
            fail("joined two files")
        } catch (e: TransferFailed) {
            assertEquals("the file changed", e.message)
            assertEquals(had.toLong(), e.done)
        }
        assertEquals(sessions + 1, host.sessions.get())
    }

    /** Our SFTP client against attache-host's own server. */
    @Test
    fun againstAttacheHostsServer() = runBlocking<Unit> {
        val bin = RealAttacheHost.file
        assumeTrue(System.getProperty("os.name").startsWith("Mac") && bin != null)
        val version = String(ProcessBuilder(bin!!.absolutePath, "version").start().inputStream.readBytes())
        assumeTrue("an attache-host with sftp", !AttacheHostFinder.older(org.json.JSONObject(version).optString("version"), "0.5.0"))
        val dir = Files.createTempDirectory("sftp").toFile()
        val servers = mutableListOf<Process>()
        try {
            val open: suspend () -> RemoteFiles = {
                val p = ProcessBuilder(bin.absolutePath, "sftp").directory(dir).start()
                servers += p
                val stdout = Channel<ByteArray>(Channel.UNLIMITED)
                Thread {
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = p.inputStream.read(buf)
                        if (n < 0) break
                        stdout.trySend(buf.copyOf(n))
                    }
                    stdout.close()
                }.start()
                SftpChannel.start(stdout, { b ->
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        p.outputStream.write(b)
                        p.outputStream.flush()
                    }
                }, onClose = { p.destroy() })
            }
            val big = Random(3).nextBytes(3 * 1024 * 1024 + 7)
            SftpTransfer.upload(open, "up.bin", ByteArrayInputStream(big), big.size.toLong())
            assertArrayEquals(big, File(dir, "up.bin").readBytes())
            val out = ByteArrayOutputStream()
            SftpTransfer.download(open, File(dir, "up.bin").absolutePath, out)
            assertArrayEquals(big, out.toByteArray())
            try {
                SftpTransfer.download(open, "nothing.bin", ByteArrayOutputStream())
                fail("missing")
            } catch (e: TransferFailed) {
                assertTrue(e.message, e.message!!.contains("no such file"))
            }
        } finally {
            servers.forEach { it.destroy() }
            dir.deleteRecursively()
        }
    }
}
