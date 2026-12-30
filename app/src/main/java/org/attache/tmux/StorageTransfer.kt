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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.attache.link.timingStep
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/** Runs `attache-host storage <args>` on the host and hands over each line
 * of its answer; false when it could not be asked at all. */
typealias StorageHost = suspend (args: List<String>, onLine: suspend (JSONObject) -> Unit) -> Boolean

/**
 * The encryption of a file in the storage, as attache-host does it
 * (`host/README.md`, "Cloud storage"): AES-256-GCM in pieces, each with its
 * number and whether it is the last in its nonce, so a piece moved, dropped
 * or cut off does not decrypt.
 */
internal class StorageSeal(key: ByteArray, private val chunk: Int, private val size: Long) {
    private val key = SecretKeySpec(key, "AES")
    val pieces: Int = ((size + chunk - 1) / chunk).coerceAtLeast(1).toInt()
    val sealedSize: Long = size + pieces.toLong() * TAG

    /** The bytes of piece [i] itself, and where it starts once sealed. */
    fun plainLength(i: Int): Int = minOf(chunk.toLong(), size - i.toLong() * chunk).toInt()
    fun sealedStart(i: Int): Long = i.toLong() * (chunk + TAG)

    fun seal(i: Int, piece: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, i).doFinal(piece)

    fun open(i: Int, piece: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, i).doFinal(piece)

    private fun cipher(mode: Int, i: Int): Cipher {
        val nonce = ByteBuffer.allocate(12).put(0, if (i == pieces - 1) 1 else 0).putInt(8, i).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(TAG * 8, nonce)) }
    }

    companion object {
        const val TAG = 16
    }
}

/**
 * Files through the cloud storage the host's person set up, for when the way
 * to the host is a relay slower than both ends' own internet:
 *
 * ```
 * to the phone:   the host encrypts and uploads, and answers with a link;
 *                 the phone downloads and decrypts; the host removes it
 * from the phone: the host answers with a link; the phone encrypts and
 *                 uploads; the host brings it into /tmp and removes it
 * anything goes wrong, or the host would rather not: over SSH, a download
 *                 carrying on from the last piece that was whole
 * ```
 *
 * The phone holds no storage key: a link is for one object and stops
 * working by itself. What to send this way is the host's to say (its
 * settings, 5 MB unless changed); the phone only knows about the relay.
 */
object StorageTransfer {
    /** Failures in a row, with nothing gained, before SSH takes over. */
    const val TRIES = 3
    private const val CONNECT_MS = 15_000
    private const val READ_MS = 30_000
    private const val TIDY_MS = 10_000L

    /** Below this an upload does not even ask the host: the question takes
     * longer than the file is worth. */
    const val ASK_FROM = 1_000_000L

    /** Whether [route] (TailscaleManager.pathTo) goes through someone in
     * the middle. "direct" away from home does not, and needs no storage:
     * the host's own upload is the limit either way. */
    fun isRelayed(route: String?): Boolean = route != null && (route.startsWith("peer relay") || route.startsWith("DERP"))

    /** What is left for SSH: everything after the first [from] bytes, which
     * are written; [size] is the file's as the storage's copy was made. */
    class Rest(val from: Long, val size: Long, val why: String)

    /** Writes the host's [path] to [out]; null when all of it is there.
     * [onProgress] counts the host's upload as the first half. */
    suspend fun download(
        host: StorageHost,
        path: String,
        out: OutputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Rest? {
        var why = "the host did not answer"
        var size = 0L
        var ready: JSONObject? = null
        host(listOf("give", "--path", Base64.encode(path.encodeToByteArray()))) { line ->
            when {
                line.optString("via") == "ssh" -> why = line.optString("why")

                line.optString("via") == "storage" -> {
                    size = line.getLong("size")
                    why = "the host's upload stopped"
                    onProgress(0, size)
                }

                line.has("sent") -> onProgress(line.getLong("sent") / 2, size)

                line.has("failed") -> why = line.getString("failed")

                line.has("ready") -> ready = line.getJSONObject("ready")
            }
        }
        val r = ready ?: return Rest(0, size, why)
        timingStep("in the storage")
        var written = 0L
        try {
            val seal = StorageSeal(Base64.decode(r.getString("key")), r.getInt("chunk"), size)
            var piece = 0
            var failures = 0
            while (piece < seal.pieces) {
                val before = piece
                try {
                    get(r.getString("url"), seal.sealedStart(piece)) { input ->
                        while (piece < seal.pieces) {
                            val sealed = ByteArray(seal.plainLength(piece) + StorageSeal.TAG)
                            input.readFully(sealed)
                            val plain = seal.open(piece, sealed)
                            out.write(plain)
                            written += plain.size
                            piece += 1
                            currentCoroutineContext().ensureActive()
                            onProgress((size + written) / 2, size)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures = if (piece > before) 1 else failures + 1
                    if (failures >= TRIES) return Rest(written, size, e.message ?: "download failed")
                    timingStep("again from byte $written")
                }
            }
            withContext(Dispatchers.IO) { out.flush() }
            return null
        } finally {
            tidy(host, r.getString("id"))
        }
    }

    /** Sends [source] to `/tmp` on the host; its path there, or null when
     * SSH is to do it, from the start. */
    suspend fun upload(host: StorageHost, source: UploadSource, onProgress: (Long, Long) -> Unit = { _, _ -> }): String? {
        if (source.size < ASK_FROM) return null
        var answer: JSONObject? = null
        host(listOf("take", "--name", Base64.encode(source.remoteName.encodeToByteArray()), "--size", source.size.toString())) { answer = it }
        val a = answer?.takeIf { it.optString("via") == "storage" } ?: return null
        val id = a.getString("id")
        var path: String? = null
        try {
            val seal = StorageSeal(Base64.decode(a.getString("key")), a.getInt("chunk"), source.size)
            for (attempt in 1..TRIES) {
                try {
                    put(a.getString("url"), source, seal, onProgress)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt == TRIES) return null
                    timingStep("again: ${e.message}")
                }
            }
            timingStep("in the storage")
            host(listOf("fetch", id)) { path = it.optString("path").ifEmpty { null } }
            return path
        } finally {
            if (path == null) tidy(host, id)
        }
    }

    /** Has the host remove the object, cancelled or not. Not waited for long:
     * what is missed here the host removes itself, hours later. */
    private suspend fun tidy(host: StorageHost, id: String) {
        withContext(NonCancellable) { withTimeoutOrNull(TIDY_MS) { runCatching { host(listOf("done", id)) {} } } }
    }

    private suspend fun put(url: String, source: UploadSource, seal: StorageSeal, onProgress: (Long, Long) -> Unit) = connected(url) { c ->
        c.requestMethod = "PUT"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.setFixedLengthStreamingMode(seal.sealedSize)
        val input = DataInputStream((source.open() ?: throw IOException("the file cannot be opened")).buffered())
        input.use {
            c.outputStream.use { out ->
                var sent = 0L
                for (i in 0 until seal.pieces) {
                    val plain = ByteArray(seal.plainLength(i))
                    it.readFully(plain)
                    out.write(seal.seal(i, plain))
                    sent += plain.size
                    currentCoroutineContext().ensureActive()
                    onProgress(sent, source.size)
                }
            }
        }
        if (c.responseCode !in 200..299) throw IOException("the storage answered ${c.responseCode}")
    }

    private suspend fun get(url: String, from: Long, read: suspend (DataInputStream) -> Unit) = connected(url) { c ->
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        // A storage that ignored the range would send the start again.
        val wanted = if (from > 0) HttpURLConnection.HTTP_PARTIAL else HttpURLConnection.HTTP_OK
        if (c.responseCode != wanted) throw IOException("the storage answered ${c.responseCode}")
        DataInputStream(c.inputStream.buffered(1 shl 16)).use { read(it) }
    }

    /** [block] with a connection that a cancel closes at once: a blocked
     * read or write hears nothing else, for up to [READ_MS]. The link never
     * gets into a message: an exception of HttpURLConnection may quote it. */
    private suspend fun connected(url: String, block: suspend (HttpURLConnection) -> Unit) = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = CONNECT_MS
        c.readTimeout = READ_MS
        c.useCaches = false
        c.setRequestProperty("Accept-Encoding", "identity")
        try {
            coroutineScope {
                val closer = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        c.disconnect()
                    }
                }
                try {
                    block(c)
                } finally {
                    closer.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw IOException(e.message?.takeUnless { "://" in it } ?: e.javaClass.simpleName)
        }
    }
}
