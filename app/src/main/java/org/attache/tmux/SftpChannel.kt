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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The SFTP client the transfers use: version 3, the five requests they
 * need (open, read, write, fstat, close), over any byte channel — here
 * `attache-host sftp` on a channel of the second connection.
 *
 * Ours rather than the SSH library's: its client is internal to it, and
 * the public way in (`openSftp`) asks sshd for its SFTP subsystem, which is
 * the very thing attache-host's own server is there not to need
 * (docs/phone-connection.md, "Files on B").
 *
 * Requests are numbered; any number may be in flight, each waiting for the
 * answer with its id ([SftpTransfer] keeps a window of them).
 */
class SftpChannel private constructor(
    private val write: suspend (ByteArray) -> Unit,
    private val onClose: () -> Unit,
) : RemoteFiles {
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Packet>>()
    private val ids = AtomicInteger(1)
    private val writeLock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var closedWhy: String? = null

    class Packet(val type: Int, val body: ByteArray)

    private class Fields(private val b: ByteArray, var at: Int = 0) {
        fun u32(): Long {
            if (at + 4 > b.size) throw IOException("a short SFTP packet")
            val v = ((b[at].toLong() and 0xff) shl 24) or ((b[at + 1].toLong() and 0xff) shl 16) or
                ((b[at + 2].toLong() and 0xff) shl 8) or (b[at + 3].toLong() and 0xff)
            at += 4
            return v
        }
        fun u64(): Long = (u32() shl 32) or u32()
        fun bytes(): ByteArray {
            val n = u32().toInt()
            if (n < 0 || at + n > b.size) throw IOException("a short SFTP packet")
            return b.copyOfRange(at, at + n).also { at += n }
        }
    }

    private fun out(type: Int, build: ByteArrayOutputStream.() -> Unit): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(type)
            build()
        }.toByteArray()
        return u32(body.size.toLong()) + body
    }

    private suspend fun request(type: Int, fields: ByteArrayOutputStream.() -> Unit): Packet {
        closedWhy?.let { throw IOException(it) }
        val id = ids.getAndIncrement()
        val reply = CompletableDeferred<Packet>()
        pending[id] = reply
        try {
            writeLock.withLock {
                write(
                    out(type) {
                        write(u32(id.toLong()))
                        fields()
                    },
                )
            }
            return reply.await()
        } finally {
            pending.remove(id)
        }
    }

    /** The status of a STATUS answer; an exception for anything but OK
     * (and EOF, when [eofOk]). */
    private fun status(p: Packet, what: String, eofOk: Boolean = false): Long {
        if (p.type != STATUS) throw IOException("$what: an answer of type ${p.type}")
        val f = Fields(p.body, 4)
        val code = f.u32()
        if (code == OK || (eofOk && code == EOF)) return code
        val msg = runCatching { String(f.bytes(), Charsets.UTF_8) }.getOrDefault("")
        throw IOException("$what: ${statusName(code)}${if (msg.isNotEmpty()) " ($msg)" else ""}")
    }

    private suspend fun open(path: String, flags: Int): ByteArray {
        val p = request(OPEN) {
            write(str(path.toByteArray(Charsets.UTF_8)))
            write(u32(flags.toLong()))
            write(u32(0))
        }
        if (p.type == HANDLE) return Fields(p.body, 4).bytes()
        status(p, "open $path")
        throw IOException("open $path: no handle")
    }

    private inner class File(private val handle: ByteArray) : RemoteFile {
        override suspend fun size(): Long {
            val p = request(FSTAT) { write(str(handle)) }
            if (p.type != ATTRS) status(p, "fstat")
            val f = Fields(p.body, 4)
            val flags = f.u32()
            if (flags and 1L == 0L) throw IOException("fstat: no size")
            return f.u64()
        }

        override suspend fun read(offset: Long, len: Int): ByteArray {
            val p = request(READ) {
                write(str(handle))
                write(u64(offset))
                write(u32(len.toLong()))
            }
            if (p.type == DATA) return Fields(p.body, 4).bytes()
            status(p, "read", eofOk = true)
            return ByteArray(0)
        }

        override suspend fun write(offset: Long, data: ByteArray) {
            status(
                request(WRITE) {
                    write(str(handle))
                    write(u64(offset))
                    write(str(data))
                },
                "write",
            )
        }

        override suspend fun close() {
            status(request(CLOSE) { write(str(handle)) }, "close")
        }
    }

    override suspend fun openRead(path: String): RemoteFile = File(open(path, OPEN_READ))

    override suspend fun openWrite(path: String, fresh: Boolean): RemoteFile =
        File(open(path, OPEN_WRITE or OPEN_CREAT or if (fresh) OPEN_TRUNC else 0))

    /** Ends the session: every request still waiting fails. */
    fun close(why: String = "closed") {
        if (closedWhy != null) return
        closedWhy = why
        pending.values.forEach { it.completeExceptionally(IOException(why)) }
        scope.cancel()
        onClose()
    }

    companion object {
        const val OPEN = 3
        const val CLOSE = 4
        const val READ = 5
        const val WRITE = 6
        const val FSTAT = 8
        const val STATUS = 101
        const val HANDLE = 102
        const val DATA = 103
        const val ATTRS = 105
        const val OK = 0L
        const val EOF = 1L
        const val OPEN_READ = 1
        const val OPEN_WRITE = 2
        const val OPEN_CREAT = 8
        const val OPEN_TRUNC = 0x10
        private const val MAX_PACKET = 512 * 1024

        private fun statusName(code: Long) = when (code) {
            1L -> "end of file"
            2L -> "no such file"
            3L -> "permission denied"
            4L -> "failure"
            5L -> "bad message"
            8L -> "unsupported"
            else -> "status $code"
        }

        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun u64(v: Long) = u32(v ushr 32) + u32(v and 0xffffffffL)
        fun str(b: ByteArray) = u32(b.size.toLong()) + b

        /**
         * A session over a channel already running an SFTP server: INIT
         * sent, VERSION read (within [helloMs]), then answers read off
         * [input] until it ends. [onClose] closes the channel.
         */
        suspend fun start(
            input: ReceiveChannel<ByteArray>,
            write: suspend (ByteArray) -> Unit,
            onClose: () -> Unit = {},
            helloMs: Long = 15_000,
        ): SftpChannel {
            val c = SftpChannel(write, onClose)
            var buf = ByteArray(0)
            fun take(): Packet? {
                if (buf.size < 4) return null
                val n = Fields(buf).u32().toInt()
                if (n <= 0 || n > MAX_PACKET) throw IOException("an SFTP packet of $n bytes")
                if (buf.size < 4 + n) return null
                val body = buf.copyOfRange(5, 4 + n)
                val p = Packet(buf[4].toInt() and 0xff, body)
                buf = buf.copyOfRange(4 + n, buf.size)
                return p
            }
            write(c.out(1) { this.write(u32(3)) })
            try {
                withTimeout(helloMs) {
                    while (true) {
                        val p = take()
                        if (p != null) {
                            if (p.type != 2) throw IOException("the server did not answer INIT with VERSION")
                            break
                        }
                        buf += input.receiveCatching().getOrNull() ?: throw IOException("the channel closed before VERSION")
                    }
                }
            } catch (e: Exception) {
                c.close(e.message ?: "no VERSION")
                throw e
            }
            c.scope.launch {
                val why = try {
                    while (true) {
                        var p = take()
                        while (p != null) {
                            val id = Fields(p.body).u32().toInt()
                            c.pending[id]?.complete(p)
                            p = take()
                        }
                        buf += input.receiveCatching().getOrNull() ?: break
                    }
                    "the channel closed"
                } catch (e: Exception) {
                    e.message ?: "the channel failed"
                }
                c.close(why)
            }
            return c
        }
    }
}
