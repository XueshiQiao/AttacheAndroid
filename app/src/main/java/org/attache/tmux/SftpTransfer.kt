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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.attache.link.timingStep
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A file on the host, open for reading or writing by offset. */
interface RemoteFile {
    suspend fun size(): Long

    /** Up to [len] bytes at [offset]; empty at the end of the file. */
    suspend fun read(offset: Long, len: Int): ByteArray
    suspend fun write(offset: Long, data: ByteArray)
    suspend fun close()
}

/** What a transfer needs of one SFTP session. */
interface RemoteFiles {
    suspend fun openRead(path: String): RemoteFile

    /** [fresh]: the file is emptied first; else what is there stays, for a
     * transfer that carries on. */
    suspend fun openWrite(path: String, fresh: Boolean): RemoteFile
}

private class FileChanged : IOException("the file changed")

class TransferFailed(message: String, val done: Long, cause: Throwable? = null) : IOException(message, cause)

/**
 * Files to and from the host over SFTP (attache-host's own server, on the
 * second connection; docs/phone-connection.md, "Files on B"):
 *
 * ```
 * WINDOW requests of CHUNK bytes in flight at once, answered in order
 * (a reply per chunk would cost a round trip each: the perl upload before
 * this did 8 KB a round trip, 0.64 MB/s for a photo on the owner's phone)
 * a session that fails: a new one, carrying on from the last byte the
 * host confirmed; given up after TRIES failures in a row that moved
 * nothing (a session that got further starts the count again: on a bad
 * link a big file may need many)
 *     download: from the bytes already written out
 *     upload: the chunks not yet confirmed are kept and sent again
 * ```
 */
object SftpTransfer {
    const val CHUNK = 32 * 1024
    const val WINDOW = 16
    const val TRIES = 3

    /**
     * Writes [path] on the host to [out]; its byte count. [open] gives a
     * session (a new one each try). Throws [TransferFailed], with how far it
     * got, when every try failed. With [from], that many bytes are in [out]
     * already, of a file that was [size] bytes long: one that is not any
     * more is another file, and the two must not be joined.
     */
    suspend fun download(
        open: suspend () -> RemoteFiles,
        path: String,
        out: OutputStream,
        from: Long = 0,
        size: Long = 0,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Long {
        var written = from
        var tries = 0
        var lastFailedAt = -1L
        while (true) {
            try {
                val file = open().openRead(path)
                timingStep("file open")
                try {
                    val total = file.size()
                    if (from > 0 && total != size) throw FileChanged()
                    onProgress(written, total)
                    coroutineScope {
                        // Each request keeps its own failure until it is
                        // its turn: a later one failing must not cancel the
                        // ones before it, which carry bytes to keep.
                        val inFlight = ArrayDeque<Triple<Long, Int, Deferred<Result<ByteArray>>>>()
                        var next = written
                        fun fill() {
                            while (inFlight.size < WINDOW && next < total) {
                                val offset = next
                                val len = minOf(CHUNK.toLong(), total - offset).toInt()
                                inFlight += Triple(offset, len, async { runCatching { file.read(offset, len) } })
                                next += len
                            }
                        }
                        fill()
                        var first = written == 0L
                        while (inFlight.isNotEmpty()) {
                            val (offset, len, reply) = inFlight.removeFirst()
                            val bytes = reply.await().getOrThrow()
                            if (bytes.isEmpty()) throw IOException("the file ended at $offset of $total")
                            if (first) timingStep("first bytes")
                            first = false
                            withContext(Dispatchers.IO) { out.write(bytes) }
                            written = offset + bytes.size
                            onProgress(written, total)
                            if (bytes.size < len) {
                                // A short read: what was asked after it
                                // starts at the wrong place; ask again.
                                inFlight.forEach { it.third.cancel() }
                                inFlight.clear()
                                next = written
                            }
                            fill()
                        }
                    }
                    withContext(Dispatchers.IO) { out.flush() }
                    return written
                } finally {
                    runCatching { file.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FileChanged) {
                throw TransferFailed("the file changed", written, e)
            } catch (e: Exception) {
                tries = if (written > lastFailedAt) 1 else tries + 1
                lastFailedAt = written
                if (tries >= TRIES) throw TransferFailed(e.message ?: "download failed", written, e)
                timingStep("again from byte $written")
            }
        }
    }

    /**
     * Writes [input] ([total] bytes, or -1 when not known) to [path] on the
     * host; its byte count. Throws [TransferFailed] when every try failed.
     */
    suspend fun upload(
        open: suspend () -> RemoteFiles,
        path: String,
        input: InputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Long {
        // Sent and not yet confirmed, by offset: sent again on the next try.
        val unconfirmed = java.util.TreeMap<Long, ByteArray>()
        var readTo = 0L
        var ended = false
        var tries = 0
        var lastFailedAt = -1L
        var fresh = true
        while (true) {
            try {
                val file = open().openWrite(path, fresh)
                fresh = false
                timingStep("file open")
                try {
                    coroutineScope {
                        val inFlight = ArrayDeque<Pair<Long, Deferred<Result<Unit>>>>()
                        for ((offset, data) in unconfirmed) inFlight += offset to async { runCatching { file.write(offset, data) } }
                        var first = true
                        while (true) {
                            while (inFlight.size < WINDOW && !ended) {
                                val data = withContext(Dispatchers.IO) { readChunk(input) }
                                if (data == null) {
                                    ended = true
                                    break
                                }
                                val offset = readTo
                                readTo += data.size
                                unconfirmed[offset] = data
                                inFlight += offset to async { runCatching { file.write(offset, data) } }
                            }
                            if (inFlight.isEmpty()) break
                            val (offset, reply) = inFlight.removeFirst()
                            reply.await().getOrThrow()
                            unconfirmed.remove(offset)
                            if (first) timingStep("first bytes confirmed")
                            first = false
                            onProgress(unconfirmed.lowestKey() ?: readTo, total)
                        }
                    }
                    timingStep("all bytes confirmed")
                    return readTo
                } finally {
                    runCatching { file.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val done = unconfirmed.lowestKey() ?: readTo
                tries = if (done > lastFailedAt) 1 else tries + 1
                lastFailedAt = done
                if (tries >= TRIES) throw TransferFailed(e.message ?: "upload failed", done, e)
                timingStep("again from byte $done")
            }
        }
    }

    private fun java.util.TreeMap<Long, ByteArray>.lowestKey(): Long? = firstEntry()?.key

    /** Up to CHUNK bytes; null at the end. */
    private fun readChunk(input: InputStream): ByteArray? {
        val buf = ByteArray(CHUNK)
        var got = 0
        while (got < CHUNK) {
            val n = input.read(buf, got, CHUNK - got)
            if (n < 0) break
            got += n
        }
        return if (got == 0) null else buf.copyOf(got)
    }
}
