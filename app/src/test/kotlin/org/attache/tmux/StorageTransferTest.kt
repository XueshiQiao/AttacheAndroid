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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.attache.chat.RealAttacheHost
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.random.Random

/** A stand-in for the cloud: objects by path, kept in memory. */
private class Cloud : AutoCloseable {
    val objects = ConcurrentHashMap<String, ByteArray>()
    val seen = CopyOnWriteArrayList<String>()

    /** Bytes of a body sent before the connection is dropped; -1: all. */
    @Volatile var cutAfter = -1

    /** Nothing is answered to a GET, and the connection stays open. */
    @Volatile var stalls = false
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    init {
        Thread {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                Thread { runCatching { s.use(::answer) } }.start()
            }
        }.start()
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) return out.toString().trimEnd('\r')
            out.append(c.toChar())
        }
    }

    private fun answer(s: Socket) {
        val input = BufferedInputStream(s.getInputStream())
        val (method, target) = line(input).split(' ')
        val headers = generateSequence { line(input).ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val out = s.getOutputStream()
        if (headers["expect"] != null) out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
        var got = 0
        while (got < body.size) got += input.read(body, got, body.size - got).also { check(it > 0) }
        val path = target.substringBefore('?')
        seen += "$method $path ${headers["range"].orEmpty()}".trim()
        fun reply(status: String, bytes: ByteArray = ByteArray(0)) {
            out.write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes, 0, if (cutAfter in 0 until bytes.size) cutAfter else bytes.size)
            out.flush()
        }
        when (method) {
            "PUT" -> {
                objects[path] = body
                reply("200 OK")
            }

            "DELETE" -> {
                objects.remove(path)
                reply("204 No Content")
            }

            else -> {
                if (stalls) Thread.sleep(20_000)
                val whole = objects[path] ?: return reply("404 Not Found")
                val from = headers["range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                if (from == null) reply("200 OK", whole) else reply("206 Partial Content", whole.copyOfRange(from, whole.size))
            }
        }
    }

    override fun close() = server.close()
}

@RunWith(AndroidJUnit4::class)
class StorageTransferTest {
    private val cloud = Cloud()
    private val chunk = 1000
    private val key = ByteArray(32) { it.toByte() }
    private val data = Random(5).nextBytes(chunk * 7 + 321)
    private val asked = CopyOnWriteArrayList<List<String>>()

    @After
    fun close() = cloud.close()

    private fun sealed(bytes: ByteArray): ByteArray {
        val seal = StorageSeal(key, chunk, bytes.size.toLong())
        return (0 until seal.pieces).map { seal.seal(it, bytes.copyOfRange(it * chunk, it * chunk + seal.plainLength(it))) }.reduce(ByteArray::plus)
    }

    private fun ready() = listOf(
        """{"via":"storage","size":${data.size}}""",
        """{"sent":4000}""",
        """{"ready":{"id":"abc","url":"http://127.0.0.1:${cloud.port}/files/abc?sig=x","key":"${Base64.encode(key)}","size":${data.size},"chunk":$chunk}}""",
    )

    private fun host(vararg lines: String): StorageHost = { args, onLine ->
        asked += args
        if (args[0] != "done") lines.forEach { onLine(JSONObject(it)) }
        true
    }

    @Test
    fun theBytesAttacheHostIsTestedWith() {
        // host/src/storage/files.rs, VECTOR.
        val sealed = StorageSeal(key, 1 shl 20, 7).seal(0, "attache".toByteArray())
        assertEquals("8358f65ec7c7897b5b6299cca6bdfeae0bffc0ce0b07cd", sealed.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun onlyARelayIsInTheWay() {
        assertTrue(StorageTransfer.isRelayed("peer relay bj"))
        assertTrue(StorageTransfer.isRelayed("DERP nue"))
        for (r in listOf("direct", "no tailscale", null)) assertFalse("$r", StorageTransfer.isRelayed(r))
    }

    @Test
    fun aFileArrivesAndIsTidiedAway() = runBlocking {
        cloud.objects["/files/abc"] = sealed(data)
        val out = ByteArrayOutputStream()
        val steps = mutableListOf<Long>()
        assertNull(
            StorageTransfer.download(host(*ready().toTypedArray()), "/f", out) { d, t ->
                assertEquals(data.size.toLong(), t)
                steps += d
            },
        )
        assertArrayEquals(data, out.toByteArray())
        assertEquals(steps.sorted(), steps)
        assertEquals(data.size.toLong(), steps.last())
        assertEquals(listOf("done", "abc"), asked.last())
    }

    @Test
    fun aDroppedDownloadCarriesOnFromTheLastWholePiece() = runBlocking {
        cloud.objects["/files/abc"] = sealed(data)
        cloud.cutAfter = 2 * (chunk + 16) + 500
        val out = ByteArrayOutputStream()
        assertNull(StorageTransfer.download(host(*ready().toTypedArray()), "/f", out))
        assertArrayEquals(data, out.toByteArray())
        assertEquals(listOf("", " bytes=2032-", " bytes=4064-", " bytes=6096-"), cloud.seen.map { it.removePrefix("GET /files/abc") })
    }

    @Test
    fun whatTheStorageCannotFinishIsLeftForSsh() = runBlocking {
        // The fourth piece never decrypts: three whole ones are kept.
        cloud.objects["/files/abc"] = sealed(data).also { it[3 * (chunk + 16) + 9] = (it[3 * (chunk + 16) + 9] + 1).toByte() }
        val out = ByteArrayOutputStream()
        val rest = StorageTransfer.download(host(*ready().toTypedArray()), "/f", out)!!
        assertEquals(3L * chunk, rest.from)
        assertEquals(data.size.toLong(), rest.size)
        assertArrayEquals(data.copyOf(3 * chunk), out.toByteArray())
        assertEquals(listOf("done", "abc"), asked.last())
    }

    @Test
    fun aHostThatWouldRatherNotCostsNothing() = runBlocking {
        for (lines in listOf(listOf("""{"via":"ssh","why":"small"}"""), listOf(), listOf("""{"via":"storage","size":9}""", """{"failed":"no"}"""))) {
            val out = ByteArrayOutputStream()
            assertEquals(0L, StorageTransfer.download(host(*lines.toTypedArray()), "/f", out)!!.from)
            assertEquals(0, out.size())
        }
        assertEquals(0L, StorageTransfer.download({ _, _ -> false }, "/f", ByteArrayOutputStream())!!.from)
        val big = UploadSource("a.bin", 2_000_000) { throw AssertionError("not to be read") }
        assertNull(StorageTransfer.upload(host("""{"via":"ssh","why":"off"}"""), big))
        asked.clear()
        assertNull(StorageTransfer.upload(host(), UploadSource("a.bin", 5_000) { null }))
        assertTrue("a small file was asked about", asked.isEmpty())
        assertTrue(cloud.seen.isEmpty())
    }

    @Test
    fun aCancelIsHeardWhileTheStorageSaysNothing() = runBlocking {
        cloud.stalls = true
        val job = launch(Dispatchers.Default) { StorageTransfer.download(host(*ready().toTypedArray()), "/f", ByteArrayOutputStream()) }
        while (asked.isEmpty()) delay(10)
        delay(500)
        val began = System.nanoTime()
        job.cancelAndJoin()
        val ms = (System.nanoTime() - began) / 1_000_000
        assertTrue("$ms ms", ms < 3000)
        assertEquals(listOf("done", "abc"), asked.last())
    }

    /** Both directions with the real attache-host, a scratch HOME and the
     * stand-in cloud. */
    @Test
    fun againstAttacheHost() = runBlocking<Unit> {
        val bin = RealAttacheHost.file
        assumeTrue(System.getProperty("os.name").startsWith("Mac") && bin != null)
        val version = JSONObject(String(ProcessBuilder(bin!!.absolutePath, "version").start().inputStream.readBytes())).optString("version")
        assumeTrue("an attache-host with storage", !AttacheHostFinder.older(version, "0.5.3"))
        val home = Files.createTempDirectory("storage").toFile()
        try {
            File(home, ".config/attache").mkdirs()
            File(home, ".config/attache/config.toml").writeText(
                "[storage]\ntype = \"s3\"\nendpoint = \"http://127.0.0.1:${cloud.port}\"\nregion = \"auto\"\nbucket = \"b\"\npath_style = true\n",
            )
            File(home, ".local/state/attache/storage").mkdirs()
            File(home, ".local/state/attache/storage/keys.json").writeText("{\"access_key_id\":\"made-up\",\"secret_access_key\":\"made-up\"}")
            val host: StorageHost = { args, onLine ->
                val lines = withContext(Dispatchers.IO) {
                    val b = ProcessBuilder(listOf(bin.absolutePath, "storage") + args)
                    b.environment().clear()
                    b.environment()["HOME"] = home.absolutePath
                    val p = b.start()
                    p.inputStream.bufferedReader().readLines().also { p.waitFor() }
                }
                lines.forEach { onLine(JSONObject(it)) }
                true
            }
            val big = Random(9).nextBytes(6_000_123)
            File(home, "to phone.bin").writeBytes(big)
            val out = ByteArrayOutputStream()
            assertNull(StorageTransfer.download(host, "~/to phone.bin", out))
            assertArrayEquals(big, out.toByteArray())
            val path = StorageTransfer.upload(host, UploadSource("from phone.bin", big.size.toLong()) { ByteArrayInputStream(big) })
            assertNotNull(path)
            assertArrayEquals(big, File(path!!).readBytes())
            File(path).delete()
            assertTrue("left in the storage: ${cloud.objects.keys}", cloud.objects.isEmpty())
        } finally {
            home.deleteRecursively()
        }
    }
}
